#!/usr/bin/env python3
"""Headless Colab training script for Sonata Mix Model v2 (5-7 MB budget).

Upgrades over v1:
  - Backbone: EfficientAT mn10_as (MIT, width_mult=1.0, ~3.4M params w/o 527-class head)
    -> ~6.8 MB FP16 / ~3.8-4.5 MB INT8
  - Ensemble Teacher:
      1) laion/larger_clap_music (music-specialized CLAP, 512-d + zero-shot mood & 20-genre)
      2) m-a-p/MERT-v1-95M (music SSL harmony/groove/timbre, 768-d; auto-fallback if unsupported)
  - Dataset (~12,000-14,000 balanced multi-genre, multi-language tracks):
      1) MTG-Jamendo targeted shards (boosts metal, punk, lofi, hiphop, world/eastern, etc.)
      2) FMA Medium (balanced across all 16 genres incl. International, Hip-Hop, Pop, Rock, Jazz...)
  - Multi-task 3 heads (single pass, same dsp.rs 22050 Hz 128-bin Slaney log-Mel):
      - embedding:    [1, 64] L2-normalized
      - mood_scores:  [1, 4]  [energy, valence, chill, acousticness]
      - genre_scores: [1, 20] multi-label probabilities
  - Parallel ffmpeg decoding (uses all vCPUs on L4/A100!)
  - Benchmarks FP16, dynamic INT8 (Conv+MatMul+Gemm), and static/MatMul-only INT8.
"""

from __future__ import annotations

import ast
import csv
import hashlib
import inspect
import json
import math
import os
import random
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import zipfile
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchaudio

# ---- CONFIG ----
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_mix_v2"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path("/content/tmp_v2")
EFFICIENTAT_DIR = Path("/content/EfficientAT")

BACKBONE_NAME = os.environ.get("SONATA_BACKBONE", "mn10_as")
WIDTH_MULT = float(os.environ.get("SONATA_WIDTH_MULT", "1.0"))
MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "7.5"))

USE_MERT = os.environ.get("SONATA_USE_MERT", "1") == "1"
USE_FMA = os.environ.get("SONATA_USE_FMA", "1") == "1"

# Exact match to crates/sonata-core/src/automix/dsp.rs
SAMPLE_RATE_SONATA = 22050
SAMPLE_RATE_CLAP = 48000
SAMPLE_RATE_MERT = 24000
N_FFT = 1024
HOP_LENGTH = 441
N_MELS = 128
F_MIN_HZ = 30.0
F_MAX_HZ = 11000.0
CLIP_SECS = 30.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_SONATA / HOP_LENGTH))  # 1500
EMBED_DIM = 64

JAMENDO_TRAIN_TARGET = int(os.environ.get("SONATA_JAMENDO_TRAIN", "7500"))
JAMENDO_VAL_TARGET = int(os.environ.get("SONATA_JAMENDO_VAL", "600"))
FMA_TRAIN_TARGET = int(os.environ.get("SONATA_FMA_TRAIN", "6000"))
FMA_VAL_TARGET = int(os.environ.get("SONATA_FMA_VAL", "500"))
MAX_PER_ARTIST_TRAIN = 6
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22

TEACHER_BATCH_SIZE = int(os.environ.get("SONATA_TEACHER_BS", "16"))
MERT_BATCH_SIZE = int(os.environ.get("SONATA_MERT_BS", "8"))
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "40"))
BATCH_SIZE = int(os.environ.get("SONATA_BS", "64"))
LR = float(os.environ.get("SONATA_LR", "1.5e-3"))
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
FMA_META_URL = "https://os.unil.cloud.switch.ch/fma/fma_metadata.zip"
FMA_MED_URL = "https://os.unil.cloud.switch.ch/fma/fma_medium.zip"

DECODE_WORKERS = min(10, max(2, (os.cpu_count() or 2)))

OUT_DIR.mkdir(parents=True, exist_ok=True)
CACHE_DIR.mkdir(parents=True, exist_ok=True)
TMP_DIR.mkdir(parents=True, exist_ok=True)

_hf_tok_path = Path("/content/.hf_token")
if not os.environ.get("HF_TOKEN") and _hf_tok_path.is_file():
    _tok = _hf_tok_path.read_text(encoding="utf-8").strip()
    if _tok:
        os.environ["HF_TOKEN"] = _tok
        os.environ["HUGGING_FACE_HUB_TOKEN"] = _tok

if str(EFFICIENTAT_DIR) not in sys.path:
    sys.path.insert(0, str(EFFICIENTAT_DIR))

random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)
if torch.cuda.is_available():
    torch.cuda.manual_seed_all(SEED)

DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")


def log(msg: str) -> None:
    print(msg, flush=True)


def _as_tensor(out):
    if isinstance(out, torch.Tensor):
        return out
    if hasattr(out, "pooler_output") and out.pooler_output is not None:
        return out.pooler_output
    if hasattr(out, "last_hidden_state") and out.last_hidden_state is not None:
        return out.last_hidden_state
    if isinstance(out, (tuple, list)) and len(out) > 0:
        return out[0]
    raise TypeError(f"Unsupported model output type: {type(out)}")


# ---- SONATA EXACT MEL SPECTROGRAM (dsp.rs parity) ----
def hz_to_mel_slaney(freq_hz: float) -> float:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = math.log(6.4) / 27.0
    if freq_hz >= min_log_hz:
        return min_log_mel + math.log(freq_hz / min_log_hz) / logstep
    return freq_hz / f_sp


def mel_to_hz_slaney(mel: float) -> float:
    f_sp = 200.0 / 3.0
    min_log_hz = 1000.0
    min_log_mel = min_log_hz / f_sp
    logstep = math.log(6.4) / 27.0
    if mel >= min_log_mel:
        return min_log_hz * math.exp(logstep * (mel - min_log_mel))
    return f_sp * mel


def build_sonata_mel_filterbank(
    sample_rate: int = SAMPLE_RATE_SONATA,
    n_fft: int = N_FFT,
    n_mels: int = N_MELS,
    f_min_hz: float = F_MIN_HZ,
    f_max_hz: float = F_MAX_HZ,
) -> np.ndarray:
    n_freqs = n_fft // 2 + 1
    nyquist = sample_rate * 0.5
    f_lo = max(0.0, f_min_hz)
    f_hi = max(f_lo + 1.0, min(f_max_hz, nyquist))

    mel_lo = hz_to_mel_slaney(f_lo)
    mel_hi = hz_to_mel_slaney(f_hi)
    mel_points = np.array(
        [mel_to_hz_slaney(mel_lo + (mel_hi - mel_lo) * i / (n_mels + 1)) for i in range(n_mels + 2)],
        dtype=np.float64,
    )
    fft_freqs = np.arange(n_freqs, dtype=np.float64) * sample_rate / n_fft

    bank = np.zeros((n_mels, n_freqs), dtype=np.float32)
    for m in range(n_mels):
        f_left, f_center, f_right = mel_points[m], mel_points[m + 1], mel_points[m + 2]
        width_l = max(f_center - f_left, 1e-12)
        width_r = max(f_right - f_center, 1e-12)
        enorm = 2.0 / max(f_right - f_left, 1e-12)
        lower = (fft_freqs - f_left) / width_l
        upper = (f_right - fft_freqs) / width_r
        bank[m] = (np.maximum(0.0, np.minimum(lower, upper)) * enorm).astype(np.float32)
    return bank


SONATA_HANN = np.array(
    [0.5 * (1.0 - math.cos(2.0 * math.pi * i / N_FFT)) for i in range(N_FFT)],
    dtype=np.float32,
)
SONATA_MEL_BANK = build_sonata_mel_filterbank()  # [128, 513]


def compute_sonata_mel(mono_22050: np.ndarray) -> np.ndarray:
    x = np.asarray(mono_22050, dtype=np.float32)
    if x.size == 0:
        return np.zeros((0, N_MELS), dtype=np.float32)
    pad = N_FFT // 2
    padded = np.pad(x, (pad, pad), mode="constant", constant_values=0.0)
    num_frames = (padded.shape[0] - N_FFT) // HOP_LENGTH + 1
    frames = np.lib.stride_tricks.sliding_window_view(padded, N_FFT)[::HOP_LENGTH][:num_frames]
    windowed = frames * SONATA_HANN[None, :]
    mags = np.abs(np.fft.rfft(windowed, n=N_FFT, axis=-1)).astype(np.float32)
    mel = mags @ SONATA_MEL_BANK.T
    return np.log1p(1000.0 * np.maximum(mel, 0.0)).astype(np.float32)


def crop_or_pad(audio: np.ndarray, target_len: int) -> np.ndarray:
    if audio.shape[0] == target_len:
        return audio
    if audio.shape[0] < target_len:
        out = np.zeros(target_len, dtype=np.float32)
        out[: audio.shape[0]] = audio
        return out
    start = max(0, (audio.shape[0] - target_len) // 2)
    return audio[start : start + target_len]


# ---- LABELS: 4 MOODS + 20 GENRES ----
MOOD_NAMES = ["energy", "valence", "chill", "acousticness"]
MOOD_PROMPTS = {
    "energy": (
        ["high energy energetic workout dance upbeat intense driving music", "fast tempo loud drums pumping bass energetic song"],
        ["slow calm quiet soft gentle low energy music", "sleepy ambient peaceful minimal soft track"],
    ),
    "valence": (
        ["happy joyful cheerful sunny uplifting positive feel good music", "bright major key optimistic smile song"],
        ["sad melancholic dark depressing heartbroken gloomy minor key music", "somber tragic lonely sorrowful song"],
    ),
    "chill": (
        ["chill relaxing lo-fi study focus calm mellow ambient music", "smooth laid back cozy late night relaxing song"],
        ["aggressive heavy metal harsh frantic loud chaotic intense music", "fast high intensity shouting pounding drums track"],
    ),
    "acousticness": (
        ["acoustic guitar solo piano unplugged organic natural live folk music", "soft vocal and acoustic instrument intimate recording"],
        ["electronic synthesizer edm techno heavily produced digital bass music", "distorted electric guitar synthetic beats club track"],
    ),
}

GENRE_NAMES = [
    "rock",
    "metal",
    "punk",
    "indie_alt",
    "pop",
    "kpop_jpop",
    "hiphop_rap",
    "trap_phonk",
    "lofi_chill",
    "electronic_edm",
    "ambient",
    "jazz",
    "blues",
    "soul_rnb",
    "classical",
    "acoustic_folk",
    "country",
    "latin",
    "world_eastern",
    "soundtrack",
]

GENRE_PROMPTS = {
    "rock": ["classic rock alternative rock electric guitar drums song", "hard rock melodic rock band track"],
    "metal": ["heavy metal thrash metalcore distorted guitars double kick drums", "extreme dark metal screaming electric guitar riff"],
    "punk": ["punk rock pop punk fast aggressive guitar power chords", "skate punk garage punk raw energetic band"],
    "indie_alt": ["indie rock alternative dream pop shoegaze moody guitars", "indie band mellow alternative vocals"],
    "pop": ["catchy mainstream pop polished vocals upbeat chorus", "modern radio pop dance pop song"],
    "kpop_jpop": ["k-pop j-pop bright korean japanese idol dance pop synths", "anime j-rock k-pop energetic polished vocal production"],
    "hiphop_rap": ["hip hop rap boom bap rhythmic vocals drum beat", "turkish rap english rap hip-hop beat verse flow"],
    "trap_phonk": ["trap beat 808 sub bass hi-hat rolls dark rap instrumental", "phonk drift phonk distorted cowbell heavy bass beat"],
    "lofi_chill": ["lo-fi hip hop chill beats study music warm vinyl crackle", "chillhop mellow dusty drums relaxing jazzy chords"],
    "electronic_edm": ["electronic dance music edm house techno trance synth drop", "club dance synthesizer four on the floor electronic beat"],
    "ambient": ["ambient drone atmospheric ethereal soundscape pads no drums", "space ambient meditative minimal evolving texture"],
    "jazz": ["jazz saxophone upright bass brushed drums swing improvisation", "smooth jazz bebop brass piano chords"],
    "blues": ["blues electric guitar bends harmonica soulful slow groove", "delta blues rock blues twelve bar progression"],
    "soul_rnb": ["r&b soul smooth emotional vocals warm electric piano groove", "neo-soul contemporary rnb slow jam"],
    "classical": ["classical orchestra symphony violin piano concerto baroque", "chamber music strings orchestral composition"],
    "acoustic_folk": ["acoustic folk singer-songwriter strummed acoustic guitar organic", "indie folk intimate wooden guitar natural vocals"],
    "country": ["country music acoustic guitar twang pedal steel americana", "modern country storytelling band"],
    "latin": ["latin music reggaeton salsa bachata latin percussion guitar", "bossa nova spanish guitar rhythmic latin dance"],
    "world_eastern": ["middle eastern turkish arabesque oud saz baglama darbukka music", "world music oriental traditional ethnic melody"],
    "soundtrack": ["cinematic film score soundtrack epic orchestral trailer music", "video game soundtrack dramatic instrumental theme"],
}

TAG_MOOD_HINTS = {
    "energy": {
        "pos": {"energetic", "party", "action", "sport", "fast", "upbeat", "powerful", "dance", "driving", "epic"},
        "neg": {"calm", "relaxing", "slow", "meditative", "sleep", "soft", "ambient", "quiet"},
    },
    "valence": {
        "pos": {"happy", "fun", "uplifting", "cheerful", "optimistic", "summer", "sunny", "positive", "joy"},
        "neg": {"sad", "melancholic", "dark", "depressing", "gloomy", "dramatic", "horror", "heavy"},
    },
    "chill": {
        "pos": {"relaxing", "chill", "calm", "meditative", "ambient", "soft", "mellow", "dream", "background", "lounge"},
        "neg": {"aggressive", "energetic", "party", "heavy", "metal", "hard", "fast", "intense", "action"},
    },
    "acousticness": {
        "pos": {"acoustic", "acousticguitar", "piano", "folk", "classical", "cello", "violin", "harp", "strings"},
        "neg": {"electronic", "edm", "techno", "house", "trance", "synth", "synthesizer", "dubstep", "drumcomputer"},
    },
}

TAG_GENRE_HINTS = {
    "rock": {"rock", "classicrock", "hardrock", "alternativerock", "poprock", "postrock", "progressiverock", "softrock", "garage"},
    "metal": {"metal", "heavymetal", "blackmetal", "deathmetal", "thrash", "metalcore", "doom", "industrial"},
    "punk": {"punk", "punkrock", "poppunk", "hardcore", "postpunk"},
    "indie_alt": {"indie", "indierock", "indiepop", "alternative", "altrock", "shoegaze", "dreampop"},
    "pop": {"pop", "dancepop", "synthpop", "electropop", "britpop"},
    "kpop_jpop": {"kpop", "jpop", "jrock", "anime", "korean", "japanese"},
    "hiphop_rap": {"hiphop", "rap", "boombap", "oldschoolhiphop", "hip-hop"},
    "trap_phonk": {"trap", "phonk", "drill", "dubstep"},
    "lofi_chill": {"lofi", "chillout", "chill", "chillhop", "downtempo", "lounge", "triphop"},
    "electronic_edm": {"electronic", "edm", "house", "techno", "trance", "dnb", "drumandbass", "electro", "dance", "club", "synthwave"},
    "ambient": {"ambient", "drone", "atmospheric", "newage", "meditative", "space"},
    "jazz": {"jazz", "smoothjazz", "swing", "fusion", "bebop", "acidjazz"},
    "blues": {"blues", "bluesrock", "rhythm"},
    "soul_rnb": {"soul", "rnb", "soulrnb", "funk", "neosoul", "groove", "disco"},
    "classical": {"classical", "orchestral", "symphony", "baroque", "chamber", "choral", "opera", "piano"},
    "acoustic_folk": {"folk", "acoustic", "singersongwriter", "indiefolk", "celtic"},
    "country": {"country", "americana", "bluegrass", "oldtime"},
    "latin": {"latin", "salsa", "reggaeton", "bossanova", "samba", "tango", "flamenco", "bachata"},
    "world_eastern": {"world", "international", "oriental", "ethno", "ethnic", "middleeastern", "turkish", "arabic", "indian", "african", "reggae"},
    "soundtrack": {"soundtrack", "film", "cinematic", "epic", "movie", "game", "trailer", "score"},
}

BOOST_TAGS = {
    "metal", "heavymetal", "punk", "punkrock", "hiphop", "rap", "trap",
    "chillout", "lofi", "downtempo", "lounge", "ambient", "world", "oriental",
    "ethnic", "latin", "reggaeton", "jazz", "blues", "soul", "rnb", "funk",
    "classical", "folk", "country", "indie", "soundtrack", "pop",
}


def norm_tag(t: str) -> str:
    return str(t).lower().replace("-", "").replace("_", "").replace(" ", "").replace("/", "")


def parse_tag_list(raw: str) -> list[str]:
    if not raw:
        return []
    raw = raw.strip()
    if raw.startswith("[") and raw.endswith("]"):
        try:
            vals = ast.literal_eval(raw)
            if isinstance(vals, list):
                return [str(v) for v in vals]
        except Exception:
            pass
    return [p.strip() for p in raw.split(",") if p.strip()]


def tag_mood_hint(tags: list[str], axis: str) -> float | None:
    norm = {norm_tag(t) for t in tags}
    pos = len(norm & TAG_MOOD_HINTS[axis]["pos"])
    neg = len(norm & TAG_MOOD_HINTS[axis]["neg"])
    if pos == 0 and neg == 0:
        return None
    return float(np.clip(0.5 + 0.35 * (pos - neg), 0.0, 1.0))


def tag_genre_vector(tags: list[str]) -> tuple[np.ndarray, np.ndarray]:
    norm = {norm_tag(t) for t in tags}
    vec = np.zeros(len(GENRE_NAMES), dtype=np.float32)
    mask = np.zeros(len(GENRE_NAMES), dtype=np.float32)
    for i, g in enumerate(GENRE_NAMES):
        if norm & TAG_GENRE_HINTS[g]:
            vec[i] = 1.0
            mask[i] = 1.0
    return vec, mask


def download_file(url: str, dst: Path, retries: int = 3) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".part")
    hf_tok = os.environ.get("HF_TOKEN", "").strip()
    use_hf_auth = bool(hf_tok) and url.startswith("https://huggingface.co/")
    for attempt in range(1, retries + 1):
        try:
            # Prefer curl if available for faster resumed downloads
            cmd = ["curl", "-fsSL", "--retry", "3"]
            run_kwargs: dict = {"timeout": 2400, "check": False}
            if use_hf_auth:
                cmd += ["-K", "-"]
                run_kwargs["input"] = f'header = "Authorization: Bearer {hf_tok}"\n'.encode("utf-8")
            cmd += ["-o", str(tmp), url]
            res = subprocess.run(cmd, **run_kwargs)
            if res.returncode == 0 and tmp.exists() and tmp.stat().st_size > 0:
                tmp.replace(dst)
                return
            raise RuntimeError(f"curl exited {res.returncode}")
        except Exception as e:
            tmp.unlink(missing_ok=True)
            if attempt == retries:
                raise
            log(f"[RETRY {attempt}/{retries}] {url}: {e}")
            time.sleep(2 * attempt)


def decode_audio_center_48k(path: Path, duration_sec: float | None = None) -> np.ndarray | None:
    cmd = ["ffmpeg", "-nostdin", "-v", "error"]
    if duration_sec is not None and duration_sec > CLIP_SECS + 1.0:
        start_sec = max(0.0, (duration_sec - CLIP_SECS) * 0.5)
        cmd += ["-ss", f"{start_sec:.2f}"]
    cmd += [
        "-t", f"{CLIP_SECS:.2f}",
        "-i", str(path),
        "-f", "f32le",
        "-ac", "1",
        "-ar", str(SAMPLE_RATE_CLAP),
        "-",
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, timeout=30)
    except Exception:
        return None
    if res.returncode != 0 or len(res.stdout) < 4:
        return None
    wav = np.frombuffer(res.stdout, dtype=np.float32).copy()
    if wav.size < SAMPLE_RATE_CLAP * 15 or not np.isfinite(wav).all():
        return None
    wav = crop_or_pad(wav, int(CLIP_SECS * SAMPLE_RATE_CLAP))
    if float(np.max(np.abs(wav))) < 1e-4:
        return None
    return wav


# ---- TEACHERS: larger_clap_music + optional MERT-v1-95M ----
class EnsembleTeacher:
    def __init__(self, use_mert: bool = True):
        from transformers import ClapModel, ClapProcessor

        clap_id = "laion/larger_clap_music"
        log(f"[TEACHER] Loading {clap_id}...")
        self.clap_proc = ClapProcessor.from_pretrained(clap_id)
        self.clap = ClapModel.from_pretrained(clap_id).to(DEVICE).eval()

        # Precompute text embeddings for moods and 20 genres
        self.mood_text = {}
        self.genre_text = {}
        with torch.no_grad():
            for axis, (pos_list, neg_list) in MOOD_PROMPTS.items():
                pi = {k: v.to(DEVICE) for k, v in self.clap_proc(text=pos_list, padding=True, return_tensors="pt").items()}
                ni = {k: v.to(DEVICE) for k, v in self.clap_proc(text=neg_list, padding=True, return_tensors="pt").items()}
                pe = F.normalize(_as_tensor(self.clap.get_text_features(**pi)), p=2, dim=-1).cpu().numpy()
                ne = F.normalize(_as_tensor(self.clap.get_text_features(**ni)), p=2, dim=-1).cpu().numpy()
                self.mood_text[axis] = (pe, ne)
            for g in GENRE_NAMES:
                gi = {k: v.to(DEVICE) for k, v in self.clap_proc(text=GENRE_PROMPTS[g], padding=True, return_tensors="pt").items()}
                ge = F.normalize(_as_tensor(self.clap.get_text_features(**gi)), p=2, dim=-1).cpu().numpy()
                self.genre_text[g] = ge.mean(axis=0)
                self.genre_text[g] /= max(np.linalg.norm(self.genre_text[g]), 1e-8)
        self.genre_mat = np.stack([self.genre_text[g] for g in GENRE_NAMES], axis=0).astype(np.float32)  # [20, 512]

        # Optional MERT-v1-95M
        self.mert = None
        self.mert_proc = None
        self.resampler_24k = None
        if use_mert:
            try:
                from transformers import AutoModel, Wav2Vec2FeatureExtractor

                mert_id = "m-a-p/MERT-v1-95M"
                log(f"[TEACHER] Loading {mert_id}...")
                self.mert_proc = Wav2Vec2FeatureExtractor.from_pretrained(mert_id, trust_remote_code=True)
                self.mert = AutoModel.from_pretrained(mert_id, trust_remote_code=True).to(DEVICE).eval()
                self.resampler_24k = torchaudio.transforms.Resample(SAMPLE_RATE_CLAP, SAMPLE_RATE_MERT)
                # Quick smoke test
                with torch.no_grad():
                    dummy = np.zeros(SAMPLE_RATE_MERT * 2, dtype=np.float32)
                    mi = self.mert_proc(dummy, sampling_rate=SAMPLE_RATE_MERT, return_tensors="pt")
                    mi = {k: v.to(DEVICE) for k, v in mi.items()}
                    mo = self.mert(**mi, return_dict=True)
                    hs = self._pool_mert(mo)
                    assert hs.shape[-1] == 768
                log("[TEACHER] MERT-v1-95M OK! Ensemble = CLAP_music (512-d) + MERT-95M (768-d)")
            except Exception as e:
                log(f"[WARN] MERT-v1-95M unavailable ({e}); continuing with larger_clap_music only.")
                self.mert = None
                self.mert_proc = None

        self.resampler_22k = torchaudio.transforms.Resample(SAMPLE_RATE_CLAP, SAMPLE_RATE_SONATA)

    @staticmethod
    def _pool_mert(mo) -> torch.Tensor:
        if getattr(mo, "hidden_states", None):
            hs = torch.stack([h.float() for h in mo.hidden_states[-6:]], dim=0).mean(dim=(0, 2))
        else:
            hs = mo.last_hidden_state.float().mean(dim=1)
        return F.normalize(hs, p=2, dim=-1)

    @property
    def has_mert(self) -> bool:
        return self.mert is not None

    def extract_batch(self, wavs_48k: list[np.ndarray]) -> tuple[np.ndarray, np.ndarray | None, np.ndarray, np.ndarray]:
        # CLAP embeddings
        inputs = self.clap_proc(audio=wavs_48k, sampling_rate=SAMPLE_RATE_CLAP, return_tensors="pt")
        inputs = {k: v.to(DEVICE) for k, v in inputs.items()}
        with torch.no_grad(), torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
            c_emb = F.normalize(_as_tensor(self.clap.get_audio_features(**inputs)).float(), p=2, dim=-1)
        c_np = c_emb.cpu().numpy().astype(np.float32)  # [B, 512]

        # Mood zero-shot raw scores
        raw_moods = np.zeros((len(wavs_48k), 4), dtype=np.float32)
        for i, axis in enumerate(MOOD_NAMES):
            pe, ne = self.mood_text[axis]
            raw_moods[:, i] = (c_np @ pe.T).mean(axis=1) - (c_np @ ne.T).mean(axis=1)

        # Genre zero-shot raw cosine scores
        raw_genres = (c_np @ self.genre_mat.T).astype(np.float32)  # [B, 20]

        # Optional MERT embeddings (top-6 transformer layer mean over layers & time)
        m_np = None
        if self.mert is not None:
            m_chunks = []
            for start in range(0, len(wavs_48k), MERT_BATCH_SIZE):
                sub = wavs_48k[start : start + MERT_BATCH_SIZE]
                w24 = [self.resampler_24k(torch.from_numpy(w)).numpy() for w in sub]
                # Use 15s center for MERT to keep memory/time tight (480k -> 360k samples)
                half_len = SAMPLE_RATE_MERT * 15
                w24 = [crop_or_pad(w, half_len) for w in w24]
                mi = self.mert_proc(w24, sampling_rate=SAMPLE_RATE_MERT, return_tensors="pt", padding=True)
                mi = {k: v.to(DEVICE) for k, v in mi.items()}
                with torch.no_grad(), torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                    mo = self.mert(**mi, return_dict=True)
                    hs = self._pool_mert(mo)
                m_chunks.append(hs.cpu().numpy().astype(np.float32))
            m_np = np.concatenate(m_chunks, axis=0)

        return c_np, m_np, raw_moods, raw_genres

    def mel_from_48k(self, wav_48k: np.ndarray) -> np.ndarray:
        target_len = int(CLIP_SECS * SAMPLE_RATE_SONATA)
        w22 = self.resampler_22k(torch.from_numpy(wav_48k)).numpy()
        w22 = crop_or_pad(w22, target_len)
        mel = compute_sonata_mel(w22)
        if mel.shape[0] < CLIP_FRAMES:
            mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)), mode="constant")
        return mel[:CLIP_FRAMES].astype(np.float16)

    def release(self) -> None:
        del self.clap, self.clap_proc
        if self.mert is not None:
            del self.mert, self.mert_proc
        torch.cuda.empty_cache()


# ---- EXTRACTION HELPERS ----
def process_items_into_arrays(
    items: list[tuple[Path, float | None, str, list[str]]],
    teacher: EnsembleTeacher,
    store: dict[str, list],
    pool: ThreadPoolExecutor,
) -> int:
    def _decode(item):
        path, dur, artist_key, tags = item
        wav = decode_audio_center_48k(path, dur)
        if wav is None:
            return None
        mel = teacher.mel_from_48k(wav)
        return wav, mel, artist_key, tags

    decoded = [r for r in pool.map(_decode, items) if r is not None]
    if not decoded:
        return 0

    for start in range(0, len(decoded), TEACHER_BATCH_SIZE):
        batch = decoded[start : start + TEACHER_BATCH_SIZE]
        wavs = [b[0] for b in batch]
        mels = [b[1] for b in batch]
        c_np, m_np, raw_m, raw_g = teacher.extract_batch(wavs)
        for i, (_, mel, artist_key, tags) in enumerate(batch):
            t_mood = np.zeros(4, dtype=np.float32)
            t_mood_mask = np.zeros(4, dtype=np.float32)
            for ax_i, ax in enumerate(MOOD_NAMES):
                sc = tag_mood_hint(tags, ax)
                if sc is not None:
                    t_mood[ax_i] = sc
                    t_mood_mask[ax_i] = 1.0
            t_genre, t_genre_mask = tag_genre_vector(tags)

            store["mels"].append(mel)
            store["clap_embs"].append(c_np[i].astype(np.float16))
            if m_np is not None:
                store["mert_embs"].append(m_np[i].astype(np.float16))
            store["raw_moods"].append(raw_m[i])
            store["tag_moods"].append(t_mood)
            store["tag_mood_masks"].append(t_mood_mask)
            store["raw_genres"].append(raw_g[i])
            store["tag_genres"].append(t_genre)
            store["tag_genre_masks"].append(t_genre_mask)
    return len(decoded)


def new_store() -> dict[str, list]:
    return {
        "mels": [],
        "clap_embs": [],
        "mert_embs": [],
        "raw_moods": [],
        "tag_moods": [],
        "tag_mood_masks": [],
        "raw_genres": [],
        "tag_genres": [],
        "tag_genre_masks": [],
    }


def save_store(path: Path, store: dict[str, list]) -> None:
    assert len(store["mels"]) > 0, f"No tracks collected for {path.name}"
    kwargs = {
        "mels": np.stack(store["mels"], axis=0),
        "clap_embs": np.stack(store["clap_embs"], axis=0),
        "raw_moods": np.stack(store["raw_moods"], axis=0).astype(np.float32),
        "tag_moods": np.stack(store["tag_moods"], axis=0).astype(np.float32),
        "tag_mood_masks": np.stack(store["tag_mood_masks"], axis=0).astype(np.float32),
        "raw_genres": np.stack(store["raw_genres"], axis=0).astype(np.float32),
        "tag_genres": np.stack(store["tag_genres"], axis=0).astype(np.float32),
        "tag_genre_masks": np.stack(store["tag_genre_masks"], axis=0).astype(np.float32),
    }
    if store["mert_embs"]:
        kwargs["mert_embs"] = np.stack(store["mert_embs"], axis=0)
    np.savez(path, **kwargs)
    log(f"[SAVED] {path} ({len(store['mels'])} tracks, {path.stat().st_size / 1e6:.1f} MB)")


# ---- SOURCE 1: MTG-JAMENDO (GENRE-TARGETED SHARDS) ----
def extract_jamendo(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_tracks: int,
    max_per_artist: int,
    teacher: EnsembleTeacher,
    pool: ThreadPoolExecutor,
) -> Path:
    suffix = "mert" if teacher.has_mert else "clap"
    out_path = CACHE_DIR / f"jamendo_{split_name}_{target_tracks}_{suffix}.npz"
    if out_path.exists():
        log(f"[CACHE] {out_path} exists.")
        return out_path

    tsv_path = TMP_DIR / tsv_name
    download_file(f"{HF_JAMENDO}/raw/main/{tsv_name}", tsv_path)
    meta = {}
    chunk_score: Counter[int] = Counter()
    with open(tsv_path, "r", encoding="utf-8") as f:
        reader = csv.DictReader(f, delimiter="\t")
        for row in reader:
            try:
                tid = int(row["id"])
                dur = float(row["durationInSec"])
                chunk = int(row["chunk_nr"])
                aid = int(row["artist_id"])
            except Exception:
                continue
            if dur < 32.0:
                continue
            tags = parse_tag_list(row.get("moods", "")) + parse_tag_list(row.get("genres", "")) + parse_tag_list(row.get("instruments", ""))
            meta[tid] = (dur, f"jm:{aid}", tags)
            if chunk < shard_pool:
                ntags = {norm_tag(t) for t in tags}
                chunk_score[chunk] += 1 + 2 * len(ntags & BOOST_TAGS)

    # Sort shards by rare-genre richness with mild randomness
    rng = random.Random(SEED + (10 if split_name == "train" else 20))
    shard_ids = list(range(shard_pool))
    shard_ids.sort(key=lambda c: chunk_score[c] + rng.uniform(0, 40), reverse=True)

    store = new_store()
    artist_counts: Counter[str] = Counter()
    t0 = time.time()
    for idx, shard_id in enumerate(shard_ids, start=1):
        if len(store["mels"]) >= target_tracks:
            break
        tar_path = TMP_DIR / f"{tar_subdir}_{shard_id}.tar"
        ext_dir = TMP_DIR / f"ext_{tar_subdir}_{shard_id}"
        t_s = time.time()
        try:
            download_file(f"{HF_JAMENDO}/resolve/main/data/{tar_subdir}/{shard_id}.tar", tar_path)
            shutil.rmtree(ext_dir, ignore_errors=True)
            ext_dir.mkdir(parents=True, exist_ok=True)
            with tarfile.open(tar_path, "r") as tf:
                tf.extractall(ext_dir)
            tar_path.unlink(missing_ok=True)
        except Exception as e:
            log(f"[WARN] Jamendo {tar_subdir}/{shard_id}.tar failed: {e}")
            tar_path.unlink(missing_ok=True)
            shutil.rmtree(ext_dir, ignore_errors=True)
            continue

        opus_files = list(ext_dir.rglob("*.opus"))
        rng.shuffle(opus_files)
        items = []
        for p in opus_files:
            if len(store["mels"]) + len(items) >= target_tracks:
                break
            try:
                tid = int(p.stem)
            except ValueError:
                continue
            info = meta.get(tid)
            if info is None:
                continue
            dur, akey, tags = info
            if artist_counts[akey] >= max_per_artist:
                continue
            artist_counts[akey] += 1
            items.append((p, dur, akey, tags))

        added = process_items_into_arrays(items, teacher, store, pool)
        shutil.rmtree(ext_dir, ignore_errors=True)
        log(
            f"[Jamendo/{split_name}] shard #{idx} ({shard_id}.tar) +{added} "
            f"| total={len(store['mels'])}/{target_tracks} | artists={len(artist_counts)} "
            f"| {time.time()-t_s:.1f}s | elapsed={(time.time()-t0)/60:.1f}m"
        )

    save_store(out_path, store)
    return out_path


# ---- SOURCE 2: FMA MEDIUM (BALANCED ACROSS ALL 16 GENRES) ----
def parse_fma_tracks_csv(csv_path: Path) -> dict[int, tuple[str, str, list[str]]]:
    """Returns track_id -> (artist_key, split, tags) from FMA's 3-row multi-header tracks.csv."""
    result = {}
    with open(csv_path, "r", encoding="utf-8", errors="ignore") as f:
        reader = csv.reader(f)
        h0 = next(reader)
        h1 = next(reader)
        _h2 = next(reader)
        col_artist = col_subset = col_split = col_genre_top = col_genres = None
        for idx, (a, b) in enumerate(zip(h0, h1)):
            if a == "artist" and b == "id":
                col_artist = idx
            elif a == "set" and b == "subset":
                col_subset = idx
            elif a == "set" and b == "split":
                col_split = idx
            elif a == "track" and b == "genre_top":
                col_genre_top = idx
            elif a == "track" and b == "genres_all":
                col_genres = idx
        if None in (col_artist, col_subset, col_split, col_genre_top):
            raise RuntimeError("Unexpected FMA tracks.csv header")
        for row in reader:
            if not row or len(row) <= max(col_artist, col_subset, col_split, col_genre_top):
                continue
            subset = row[col_subset].strip()
            if subset not in ("small", "medium"):
                continue
            try:
                tid = int(row[0])
            except ValueError:
                continue
            genre_top = row[col_genre_top].strip()
            if not genre_top:
                continue
            artist_id = row[col_artist].strip()
            split = row[col_split].strip()
            tags = [genre_top]
            result[tid] = (f"fma:{artist_id}", split, tags)
    return result


def extract_fma(
    train_target: int,
    val_target: int,
    teacher: EnsembleTeacher,
    pool: ThreadPoolExecutor,
) -> tuple[Path, Path]:
    suffix = "mert" if teacher.has_mert else "clap"
    tr_out = CACHE_DIR / f"fma_train_{train_target}_{suffix}.npz"
    va_out = CACHE_DIR / f"fma_val_{val_target}_{suffix}.npz"
    if tr_out.exists() and va_out.exists():
        log(f"[CACHE] FMA caches exist: {tr_out}, {va_out}")
        return tr_out, va_out

    meta_zip = TMP_DIR / "fma_metadata.zip"
    med_zip = TMP_DIR / "fma_medium.zip"
    tracks_csv = TMP_DIR / "fma_metadata" / "tracks.csv"
    if not tracks_csv.exists():
        log("[FMA] Downloading fma_metadata.zip (342 MB)...")
        download_file(FMA_META_URL, meta_zip)
        with zipfile.ZipFile(meta_zip, "r") as zf:
            zf.extract("fma_metadata/tracks.csv", TMP_DIR)
        meta_zip.unlink(missing_ok=True)

    meta = parse_fma_tracks_csv(tracks_csv)
    log(f"[FMA] Parsed {len(meta)} small/medium tracks from tracks.csv")

    # Group by top genre for balanced selection
    rng = random.Random(SEED + 77)
    by_split_genre: dict[tuple[str, str], list[tuple[int, str, list[str]]]] = defaultdict(list)
    for tid, (akey, split, tags) in meta.items():
        s = "train" if split in ("training", "train") else "val"
        by_split_genre[(s, tags[0])].append((tid, akey, tags))

    def select_balanced(split_key: str, target: int, max_per_artist: int) -> dict[int, tuple[str, list[str]]]:
        genres = sorted({g for (s, g) in by_split_genre if s == split_key})
        for g in genres:
            rng.shuffle(by_split_genre[(split_key, g)])
        selected = {}
        artist_counts: Counter[str] = Counter()
        # Round-robin across genres until target reached
        ptrs = {g: 0 for g in genres}
        while len(selected) < target:
            progressed = False
            for g in genres:
                if len(selected) >= target:
                    break
                lst = by_split_genre[(split_key, g)]
                while ptrs[g] < len(lst):
                    tid, akey, tags = lst[ptrs[g]]
                    ptrs[g] += 1
                    if artist_counts[akey] < max_per_artist:
                        artist_counts[akey] += 1
                        selected[tid] = (akey, tags)
                        progressed = True
                        break
            if not progressed:
                break
        log(f"[FMA/{split_key}] Selected {len(selected)} balanced tracks across {len(genres)} genres, {len(artist_counts)} artists")
        return selected

    tr_sel = select_balanced("train", train_target, MAX_PER_ARTIST_TRAIN)
    va_sel = select_balanced("val", val_target, MAX_PER_ARTIST_VAL)
    all_needed = set(tr_sel.keys()) | set(va_sel.keys())

    log("[FMA] Downloading fma_medium.zip (22 GB; only selected MP3s will be extracted)...")
    t_dl = time.time()
    download_file(FMA_MED_URL, med_zip)
    log(f"[FMA] Downloaded in {(time.time()-t_dl)/60:.1f}m")

    ext_dir = TMP_DIR / "fma_sel"
    shutil.rmtree(ext_dir, ignore_errors=True)
    ext_dir.mkdir(parents=True, exist_ok=True)
    tr_items, va_items = [], []
    with zipfile.ZipFile(med_zip, "r") as zf:
        for info in zf.infolist():
            if not info.filename.endswith(".mp3"):
                continue
            stem = Path(info.filename).stem
            try:
                tid = int(stem)
            except ValueError:
                continue
            if tid not in all_needed:
                continue
            out_file = ext_dir / f"{tid:06d}.mp3"
            try:
                with zf.open(info) as src, open(out_file, "wb") as dst:
                    shutil.copyfileobj(src, dst)
            except Exception:
                continue
            if tid in tr_sel:
                akey, tags = tr_sel[tid]
                tr_items.append((out_file, None, akey, tags))
            elif tid in va_sel:
                akey, tags = va_sel[tid]
                va_items.append((out_file, None, akey, tags))
    med_zip.unlink(missing_ok=True)
    log(f"[FMA] Extracted {len(tr_items)} train + {len(va_items)} val MP3s; removed zip.")

    for split_name, items, out_path in [("train", tr_items, tr_out), ("val", va_items, va_out)]:
        if out_path.exists():
            continue
        store = new_store()
        t0 = time.time()
        chunk_sz = 256
        for start in range(0, len(items), chunk_sz):
            sub = items[start : start + chunk_sz]
            added = process_items_into_arrays(sub, teacher, store, pool)
            log(
                f"[FMA/{split_name}] +{added} | total={len(store['mels'])}/{len(items)} "
                f"| elapsed={(time.time()-t0)/60:.1f}m"
            )
        save_store(out_path, store)

    shutil.rmtree(ext_dir, ignore_errors=True)
    return tr_out, va_out


def concat_npz(paths: list[Path]) -> dict[str, np.ndarray]:
    loaded = [np.load(p) for p in paths]
    keys = set(loaded[0].files)
    for d in loaded[1:]:
        keys &= set(d.files)
    return {k: np.concatenate([d[k] for d in loaded], axis=0) for k in sorted(keys)}


# ---- MODEL: EfficientAT mn10_as (3 heads) ----
class SonataMixV2Model(nn.Module):
    def __init__(self, pretrained_name: str = "mn10_as", width_mult: float = 1.0, embed_dim: int = 64):
        super().__init__()
        self.input_norm = nn.BatchNorm2d(1)
        prev_cwd = os.getcwd()
        os.chdir(str(EFFICIENTAT_DIR))
        try:
            from models.mn.model import get_model as get_mn

            backbone = get_mn(width_mult=width_mult, pretrained_name=pretrained_name, head_type="mlp")
        finally:
            os.chdir(prev_cwd)
        self.features = backbone.features

        with torch.no_grad():
            feat = self.features(torch.zeros(1, 1, N_MELS, 250))
            feat_dim = int(feat.shape[1])

        hidden = 256
        self.shared_fc = nn.Sequential(
            nn.Linear(feat_dim * 2, hidden),
            nn.Hardswish(),
            nn.Dropout(0.20),
        )
        self.head_emb = nn.Linear(hidden, embed_dim)
        self.head_mood = nn.Linear(hidden, len(MOOD_NAMES))
        self.head_genre = nn.Linear(hidden, len(GENRE_NAMES))

    def forward(self, mel: torch.Tensor):
        # mel: [B, T, 128] -> [B, 1, 128, T]
        x = mel.transpose(1, 2).unsqueeze(1)
        x = self.input_norm(x)
        fmap = self.features(x)
        flat = fmap.flatten(2)
        pooled = torch.cat([flat.mean(dim=2), flat.max(dim=2).values], dim=1)
        h = self.shared_fc(pooled)

        emb = self.head_emb(h)
        emb = emb / torch.sqrt((emb * emb).sum(dim=1, keepdim=True).clamp(min=1e-12))
        mood = torch.sigmoid(self.head_mood(h))
        genre = torch.sigmoid(self.head_genre(h))
        return emb, mood, genre


def l2_norm_np(x: np.ndarray, eps: float = 1e-8) -> np.ndarray:
    return x / np.maximum(np.linalg.norm(x, axis=-1, keepdims=True), eps)


def main() -> None:
    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | vCPUs={os.cpu_count()} | decode_workers={DECODE_WORKERS}")
    log(f"Config v2: backbone={BACKBONE_NAME} (w={WIDTH_MULT}), use_mert={USE_MERT}, use_fma={USE_FMA}, epochs={EPOCHS}, bs={BATCH_SIZE}, max_mb={MAX_MODEL_MB}")

    # Quick Mel sanity check
    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_SONATA), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_sonata_mel(_sine)
    log(f"Mel check shape={_mel_check.shape} min={_mel_check.min():.4f} max={_mel_check.max():.4f} mean={_mel_check.mean():.4f}")

    # ---- PHASE 1: DATA + ENSEMBLE TEACHER EXTRACTION ----
    suffix_hint = "mert" if USE_MERT else "clap"
    jm_tr_expect = CACHE_DIR / f"jamendo_train_{JAMENDO_TRAIN_TARGET}_{suffix_hint}.npz"
    jm_va_expect = CACHE_DIR / f"jamendo_validation_{JAMENDO_VAL_TARGET}_{suffix_hint}.npz"
    fma_tr_expect = CACHE_DIR / f"fma_train_{FMA_TRAIN_TARGET}_{suffix_hint}.npz"
    fma_va_expect = CACHE_DIR / f"fma_val_{FMA_VAL_TARGET}_{suffix_hint}.npz"

    need_extract = not (jm_tr_expect.exists() and jm_va_expect.exists() and (not USE_FMA or (fma_tr_expect.exists() and fma_va_expect.exists())))

    tr_paths, va_paths = [], []
    teacher_used = "laion/larger_clap_music"
    if need_extract:
        teacher = EnsembleTeacher(use_mert=USE_MERT)
        if teacher.has_mert:
            teacher_used = "laion/larger_clap_music + m-a-p/MERT-v1-95M"
        with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
            tr_paths.append(extract_jamendo("train", "train", "train.tsv", SHARDS_TRAIN_POOL, JAMENDO_TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teacher, pool))
            va_paths.append(extract_jamendo("validation", "val", "valid.tsv", SHARDS_VAL_POOL, JAMENDO_VAL_TARGET, MAX_PER_ARTIST_VAL, teacher, pool))
            if USE_FMA:
                try:
                    ftr, fva = extract_fma(FMA_TRAIN_TARGET, FMA_VAL_TARGET, teacher, pool)
                    tr_paths.append(ftr)
                    va_paths.append(fva)
                except Exception as e:
                    log(f"[WARN] FMA extraction failed ({e}); continuing with MTG-Jamendo only.")
        teacher.release()
    else:
        log("[CACHE] All v2 caches already present; skipping teacher extraction.")
        tr_paths.append(jm_tr_expect)
        va_paths.append(jm_va_expect)
        if USE_FMA and fma_tr_expect.exists() and fma_va_expect.exists():
            tr_paths.append(fma_tr_expect)
            va_paths.append(fma_va_expect)
        if USE_MERT:
            teacher_used = "laion/larger_clap_music + m-a-p/MERT-v1-95M"

    train_data = concat_npz(tr_paths)
    val_data = concat_npz(va_paths)
    has_mert_data = "mert_embs" in train_data and "mert_embs" in val_data
    log(f"Combined TRAIN={train_data['mels'].shape[0]} | VAL={val_data['mels'].shape[0]} | MERT={has_mert_data}")

    # ---- PHASE 2: ENSEMBLE PCA (64-d) + CALIBRATED MOOD & GENRE TARGETS ----
    from sklearn.decomposition import PCA

    tr_c = l2_norm_np(train_data["clap_embs"].astype(np.float32))
    va_c = l2_norm_np(val_data["clap_embs"].astype(np.float32))
    if has_mert_data:
        tr_m = l2_norm_np(train_data["mert_embs"].astype(np.float32))
        va_m = l2_norm_np(val_data["mert_embs"].astype(np.float32))
        # Balanced 60% CLAP (semantics/genre/mood) + 40% MERT (harmony/groove/timbre)
        tr_feat = np.concatenate([0.60 * tr_c, 0.40 * tr_m], axis=1)
        va_feat = np.concatenate([0.60 * va_c, 0.40 * va_m], axis=1)
    else:
        tr_feat, va_feat = tr_c, va_c

    pca = PCA(n_components=EMBED_DIM, random_state=SEED)
    tr_emb64 = l2_norm_np(pca.fit_transform(tr_feat)).astype(np.float32)
    va_emb64 = l2_norm_np(pca.transform(va_feat)).astype(np.float32)
    log(f"Ensemble PCA (64-d) explained variance: {pca.explained_variance_ratio_.sum():.3f}")
    np.savez_compressed(OUT_DIR / "pca_64_v2.npz", components=pca.components_, mean=pca.mean_)

    # Mood calibration
    m_mean = train_data["raw_moods"].mean(axis=0, keepdims=True)
    m_std = np.maximum(train_data["raw_moods"].std(axis=0, keepdims=True), 1e-5)

    def cal_mood(raw, tags, masks):
        z = np.clip((raw - m_mean) / m_std, -3.5, 3.5)
        prob = 1.0 / (1.0 + np.exp(-1.35 * z))
        return np.clip(np.where(masks > 0.5, 0.70 * prob + 0.30 * tags, prob), 0.0, 1.0).astype(np.float32)

    tr_mood = cal_mood(train_data["raw_moods"], train_data["tag_moods"], train_data["tag_mood_masks"])
    va_mood = cal_mood(val_data["raw_moods"], val_data["tag_moods"], val_data["tag_mood_masks"])
    ec_teacher = float(np.corrcoef(va_mood[:, 0], va_mood[:, 2])[0, 1])
    log(f"Teacher val energy vs chill corr: {ec_teacher:.3f}")

    # Genre calibration (per-genre z-score -> sigmoid + blend with real dataset genre tags)
    g_mean = train_data["raw_genres"].mean(axis=0, keepdims=True)
    g_std = np.maximum(train_data["raw_genres"].std(axis=0, keepdims=True), 1e-5)

    def cal_genre(raw, tags, masks):
        z = np.clip((raw - g_mean) / g_std, -3.5, 3.5)
        # Centered so typical non-matching track is low (~0.18), strong match is high (~0.85+)
        prob = 1.0 / (1.0 + np.exp(-1.6 * (z - 0.9)))
        return np.clip(np.where(masks > 0.5, 0.55 * prob + 0.45 * tags, prob), 0.0, 1.0).astype(np.float32)

    tr_genre = cal_genre(train_data["raw_genres"], train_data["tag_genres"], train_data["tag_genre_masks"])
    va_genre = cal_genre(val_data["raw_genres"], val_data["tag_genres"], val_data["tag_genre_masks"])
    log(f"Genre target mean={tr_genre.mean():.3f} | std={tr_genre.std():.3f} | tag_cov={(train_data['tag_genre_masks'].sum(axis=1)>0).mean():.3f}")

    # ---- DATASET & DATALOADER ----
    class MixV2Dataset(torch.utils.data.Dataset):
        def __init__(self, mels_f16, emb64, mood4, genre20, train: bool = False):
            self.mels = mels_f16
            self.emb64 = emb64
            self.mood4 = mood4
            self.genre20 = genre20
            self.train = train

        def __len__(self):
            return self.mels.shape[0]

        def __getitem__(self, idx):
            mel = torch.from_numpy(self.mels[idx].astype(np.float32))
            if self.train:
                if random.random() < 0.7:
                    crop_t = random.randint(int(CLIP_FRAMES * 0.72), CLIP_FRAMES)
                    start = random.randint(0, CLIP_FRAMES - crop_t)
                    sub = mel[start : start + crop_t]
                    mel = F.interpolate(
                        sub.transpose(0, 1).unsqueeze(0), size=CLIP_FRAMES, mode="linear", align_corners=False
                    ).squeeze(0).transpose(0, 1)
                if random.random() < 0.5:
                    mel = torch.clamp(mel + random.uniform(-0.18, 0.18), min=0.0)
                if random.random() < 0.55:
                    f = random.randint(4, 20)
                    f0 = random.randint(0, N_MELS - f)
                    mel[:, f0 : f0 + f] = 0.0
                if random.random() < 0.55:
                    t = random.randint(25, 120)
                    t0 = random.randint(0, CLIP_FRAMES - t)
                    mel[t0 : t0 + t, :] = 0.0
                if random.random() < 0.35:
                    mel = torch.clamp(mel + 0.03 * torch.randn_like(mel), min=0.0)
            return (
                mel,
                torch.from_numpy(self.emb64[idx]),
                torch.from_numpy(self.mood4[idx]),
                torch.from_numpy(self.genre20[idx]),
            )

    train_loader = torch.utils.data.DataLoader(
        MixV2Dataset(train_data["mels"], tr_emb64, tr_mood, tr_genre, train=True),
        batch_size=BATCH_SIZE, shuffle=True, num_workers=min(4, DECODE_WORKERS), pin_memory=True, drop_last=True,
    )
    val_loader = torch.utils.data.DataLoader(
        MixV2Dataset(val_data["mels"], va_emb64, va_mood, va_genre, train=False),
        batch_size=BATCH_SIZE, shuffle=False, num_workers=min(4, DECODE_WORKERS), pin_memory=True,
    )

    # ---- PHASE 3: TRAINING ----
    model = SonataMixV2Model(pretrained_name=BACKBONE_NAME, width_mult=WIDTH_MULT, embed_dim=EMBED_DIM).to(DEVICE)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student {BACKBONE_NAME} (w={WIDTH_MULT}): {n_params/1e6:.3f}M params (~FP32: {n_params*4/1e6:.2f} MB, ~FP16: {n_params*2/1e6:.2f} MB, ~INT8: {n_params/1e6:.2f} MB)")

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=2.5e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=EPOCHS, eta_min=1e-5)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda"))

    from scipy.stats import spearmanr

    best_score = -1e9
    best_ckpt = OUT_DIR / "sonata_mix_v2_best.pt"
    history = []

    def eval_epoch():
        model.eval()
        cos_sims, mp_list, mt_list, gp_list, gt_list = [], [], [], [], []
        with torch.no_grad():
            for mel, emb_t, mood_t, genre_t in val_loader:
                mel, emb_t = mel.to(DEVICE), emb_t.to(DEVICE)
                with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                    emb_p, mood_p, genre_p = model(mel)
                cos_sims.append((emb_p.float() * emb_t.float()).sum(dim=1).cpu().numpy())
                mp_list.append(mood_p.float().cpu().numpy())
                mt_list.append(mood_t.numpy())
                gp_list.append(genre_p.float().cpu().numpy())
                gt_list.append(genre_t.numpy())

        mean_cos = float(np.concatenate(cos_sims).mean())
        mp = np.concatenate(mp_list, axis=0)
        mt = np.concatenate(mt_list, axis=0)
        gp = np.concatenate(gp_list, axis=0)
        gt = np.concatenate(gt_list, axis=0)
        mood_mae = float(np.abs(mp - mt).mean())
        mood_rhos = [float(spearmanr(mp[:, i], mt[:, i]).statistic) for i in range(4)]
        mean_mood_rho = float(np.nanmean(mood_rhos))
        genre_rhos = [float(spearmanr(gp[:, i], gt[:, i]).statistic) for i in range(len(GENRE_NAMES))]
        mean_genre_rho = float(np.nanmean(genre_rhos))
        composite = mean_cos + mean_mood_rho + 0.6 * mean_genre_rho
        return mean_cos, mood_mae, mood_rhos, mean_mood_rho, genre_rhos, mean_genre_rho, composite

    t_train = time.time()
    for epoch in range(1, EPOCHS + 1):
        model.train()
        ep_loss = 0.0
        for mel, emb_t, mood_t, genre_t in train_loader:
            mel = mel.to(DEVICE)
            emb_t = emb_t.to(DEVICE)
            mood_t = mood_t.to(DEVICE)
            genre_t = genre_t.to(DEVICE)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                emb_p, mood_p, genre_p = model(mel)
            # Autocast-safe FP32 loss
            with torch.amp.autocast("cuda", enabled=False):
                ep, et = emb_p.float(), emb_t.float()
                mp, mt = mood_p.float(), mood_t.float()
                gp, gt = genre_p.float(), genre_t.float()
                loss_emb = (1.0 - (ep * et).sum(dim=1)).mean()
                loss_rel = F.mse_loss(ep @ ep.T, et @ et.T)
                loss_mood = F.mse_loss(mp, mt) + 0.25 * F.binary_cross_entropy(mp.clamp(1e-4, 1.0 - 1e-4), mt)
                loss_genre = F.binary_cross_entropy(gp.clamp(1e-4, 1.0 - 1e-4), gt) + 0.5 * F.mse_loss(gp, gt)
                loss = 1.0 * loss_emb + 2.0 * loss_rel + 1.4 * loss_mood + 1.2 * loss_genre
            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            scaler.step(optimizer)
            scaler.update()
            ep_loss += float(loss.item())

        scheduler.step()
        mean_cos, mood_mae, mood_rhos, mean_mood_rho, genre_rhos, mean_genre_rho, comp = eval_epoch()
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "loss": round(ep_loss, 4),
            "val_cos": round(mean_cos, 4),
            "val_mood_mae": round(mood_mae, 4),
            "val_mood_rho": round(mean_mood_rho, 4),
            "val_mood_rhos": [round(r, 3) for r in mood_rhos],
            "val_genre_rho": round(mean_genre_rho, 4),
            "val_genre_rhos": {GENRE_NAMES[i]: round(genre_rhos[i], 3) for i in range(len(GENRE_NAMES))},
        }
        history.append(row)
        marker = ""
        if comp > best_score:
            best_score = comp
            torch.save(model.state_dict(), best_ckpt)
            marker = " *BEST*"
        log(
            f"Ep {epoch:02d}/{EPOCHS} | loss={ep_loss:.4f} | cos={mean_cos:.3f} "
            f"| m_rho={mean_mood_rho:.3f} | g_rho={mean_genre_rho:.3f} | mae={mood_mae:.3f}{marker}"
        )

    log(f"Training completed in {(time.time()-t_train)/60:.2f}m.")
    with open(OUT_DIR / "train_history_v2.json", "w") as f:
        json.dump(history, f, indent=2)

    # ---- PHASE 4: ONNX EXPORT (FP32, FP16, INT8) & BENCHMARK ----
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model.load_state_dict(torch.load(best_ckpt, map_location="cpu", weights_only=True))
    model = model.to("cpu").eval()

    fp32_onnx = OUT_DIR / "sonata_mix_v2_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_mix_v2_fp16.onnx"
    q8_onnx = OUT_DIR / "sonata_mix_v2_q8.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_mix_v2_q8_matmul.onnx"

    dummy_mel = torch.randn(1, CLIP_FRAMES, N_MELS, dtype=torch.float32)
    export_kwargs = dict(
        input_names=["mel"],
        output_names=["embedding", "mood_scores", "genre_scores"],
        dynamic_axes={"mel": {1: "frames"}},
        opset_version=17,
        do_constant_folding=True,
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(model, dummy_mel, str(fp32_onnx), **export_kwargs)
    onnx.checker.check_model(onnx.load(str(fp32_onnx)))

    # FP16
    fp16_mb = None
    try:
        from onnxruntime.transformers.float16 import convert_float_to_float16

        onnx.save(convert_float_to_float16(onnx.load(str(fp32_onnx)), keep_io_types=True), str(fp16_onnx))
        fp16_mb = fp16_onnx.stat().st_size / (1024 * 1024)
    except Exception as e:
        log(f"[WARN] FP16 conversion failed: {e}")

    # Dynamic INT8 (all Conv+MatMul+Gemm)
    quantize_dynamic(str(fp32_onnx), str(q8_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["Conv", "MatMul", "Gemm"])
    # Dynamic INT8 (MatMul+Gemm only - fast on CPU!)
    quantize_dynamic(str(fp32_onnx), str(q8_mm_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"])

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def bench_variant(path: Path, x_np: np.ndarray, ref_e=None, ref_m=None, ref_g=None):
        if not path.exists():
            return None
        mb = path.stat().st_size / (1024 * 1024)
        s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
        for _ in range(3):
            s.run(None, {"mel": x_np})
        t0 = time.perf_counter()
        runs = 15
        for _ in range(runs):
            out = s.run(None, {"mel": x_np})
        ms = (time.perf_counter() - t0) * 1000.0 / runs
        info = {"file": path.name, "size_mb": round(mb, 3), "size_bytes": int(path.stat().st_size), "cpu_2t_ms": round(ms, 1)}
        if ref_e is not None:
            cs, md, gd = [], [], []
            for i in range(min(50, val_data["mels"].shape[0])):
                xi = val_data["mels"][i : i + 1].astype(np.float32)
                e, m, g = s.run(None, {"mel": xi})
                cs.append(float((e * ref_e[i]).sum()))
                md.append(float(np.abs(m - ref_m[i]).mean()))
                gd.append(float(np.abs(g - ref_g[i]).mean()))
            info["emb_cos_vs_fp32"] = round(float(np.mean(cs)), 5)
            info["mood_mae_vs_fp32"] = round(float(np.mean(md)), 5)
            info["genre_mae_vs_fp32"] = round(float(np.mean(gd)), 5)
        log(f"[BENCH] {info}")
        return info

    test_x = val_data["mels"][0:1].astype(np.float32)
    sess_fp32 = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])
    ref_e, ref_m, ref_g = [], [], []
    for i in range(min(50, val_data["mels"].shape[0])):
        e, m, g = sess_fp32.run(None, {"mel": val_data["mels"][i : i + 1].astype(np.float32)})
        ref_e.append(e)
        ref_m.append(m)
        ref_g.append(g)

    variants = {}
    for key, p in [("fp32", fp32_onnx), ("fp16", fp16_onnx), ("q8", q8_onnx), ("q8_matmul", q8_mm_onnx)]:
        try:
            res = bench_variant(p, test_x, ref_e if key != "fp32" else None, ref_m, ref_g)
            if res:
                variants[key] = res
        except Exception as e:
            log(f"[WARN] Benchmark failed for {key}: {e}")

    # Pick recommended variant <= MAX_MODEL_MB preferring speed + quality (FP16 first!)
    preferred = [k for k in ("fp16", "q8_matmul", "q8", "fp32") if k in variants and variants[k]["size_mb"] <= MAX_MODEL_MB]
    recommended = preferred[0] if preferred else min(variants, key=lambda k: variants[k]["size_mb"])
    rec_path = OUT_DIR / variants[recommended]["file"]

    sess_rec = ort.InferenceSession(str(rec_path), sess_opts, providers=["CPUExecutionProvider"])
    sha256_rec = hashlib.sha256(rec_path.read_bytes()).hexdigest()

    best_row = max(history, key=lambda r: r["val_cos"] + r["val_mood_rho"] + 0.6 * r["val_genre_rho"])
    manifest = {
        "model_version": 2,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "backbone": f"EfficientAT/{BACKBONE_NAME} (w={WIDTH_MULT}, MIT)",
        "teacher": teacher_used,
        "datasets": ["rkstgr/mtg-jamendo (CC / Apache-2.0)"] + (["FMA Medium (CC)"] if USE_FMA else []),
        "license_note": "Open-source / non-commercial (includes CC BY-NC music data in teacher/training)",
        "train_tracks": int(train_data["mels"].shape[0]),
        "val_tracks": int(val_data["mels"].shape[0]),
        "variants": variants,
        "input": {"name": "mel", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES},
        "outputs": {
            "embedding": {"dtype": "float32", "shape": [1, EMBED_DIM], "l2_normalized": True},
            "mood_scores": {"dtype": "float32", "shape": [1, len(MOOD_NAMES)], "labels": MOOD_NAMES},
            "genre_scores": {"dtype": "float32", "shape": [1, len(GENRE_NAMES)], "labels": GENRE_NAMES},
        },
        "mel_config": {
            "sample_rate": SAMPLE_RATE_SONATA,
            "n_fft": N_FFT,
            "hop_length": HOP_LENGTH,
            "n_mels": N_MELS,
            "f_min_hz": F_MIN_HZ,
            "f_max_hz": F_MAX_HZ,
            "window": "hann_periodic",
            "center_pad": "zero",
            "spectrum": "magnitude",
            "scale": "slaney",
            "compression": "ln(1 + 1000 * mel)",
        },
        "best_val": best_row,
    }
    with open(OUT_DIR / "sonata_mix_v2_manifest.json", "w") as f:
        json.dump(manifest, f, indent=2)

    se, sm, sg = sess_rec.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})
    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "test_audio_note": "440Hz sine 30s amp=0.25 -> compute_beat_this_mel",
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "sine_embedding": [round(float(v), 6) for v in se[0]],
        "sine_mood_scores": [round(float(v), 6) for v in sm[0]],
        "sine_genre_scores": [round(float(v), 6) for v in sg[0]],
    }
    with open(OUT_DIR / "mix_model_v2_parity.json", "w") as f:
        json.dump(parity, f, indent=2)

    log(f"=== V2 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
