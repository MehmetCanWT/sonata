#!/usr/bin/env python3
"""Headless Colab training script for Sonata Motif v3 (Embedding + Mood + 20-Genre).

Upgrades over Motif v2:
  - Teacher ensemble: laion/larger_clap_music (512-d) + m-a-p/MERT-v1-330M (1024-d,
    FIXED output_hidden_states=True, top-8 layer mean) -> 1536-d rich music embedding.
  - Data: 10,000 MTG-Jamendo + 8,000 FMA Medium (18,000 train / 1,600 val) with
    intro/center/outro multi-window sampling so Automix works across whole songs.
  - Chunk-resumable extraction (atomic .npz writes) + epoch-resumable training
    (latest.pt + best.pt + EMA).
  - Stronger student: EfficientAT mn20_as (width=1.0, fallback mn10_as w=1.3),
    hidden=384, 60 epochs, cosine LR + warmup, Pearson + cosine/relational + BCE/MSE.
  - Preserves exact Rust ONNX contract:
      input:  mel [1, frames, 128] (dsp.rs 22050 Hz Slaney log-Mel)
      output: embedding [1, 64] L2-norm, mood_scores [1, 4], genre_scores [1, 20]
"""

from __future__ import annotations

import argparse
import ast
import copy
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
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_motif_v3"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path(os.environ.get("SONATA_TMP_DIR", "/content/tmp_motif_v3"))
EFFICIENTAT_DIR = Path(os.environ.get("SONATA_EFFICIENTAT_DIR", "/content/EfficientAT"))

BACKBONE_NAME = os.environ.get("SONATA_BACKBONE", "mn20_as")
WIDTH_MULT = float(os.environ.get("SONATA_WIDTH_MULT", "1.0"))
MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "16.0"))

USE_MERT = os.environ.get("SONATA_USE_MERT", "1") == "1"
USE_FMA = os.environ.get("SONATA_USE_FMA", "1") == "1"
MERT_MODEL_ID = os.environ.get("SONATA_MERT_ID", "m-a-p/MERT-v1-330M")

SAMPLE_RATE_SONATA = 22050
SAMPLE_RATE_CLAP = 48000
SAMPLE_RATE_MERT = 24000
N_FFT = 1024
HOP_LENGTH = 441
N_MELS = 128
F_MIN_HZ = 30.0
F_MAX_HZ = 11000.0
CLIP_SECS = 30.0
MERT_CLIP_SECS = 20.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_SONATA / HOP_LENGTH))  # 1500
EMBED_DIM = 64

JAMENDO_TRAIN_TARGET = int(os.environ.get("SONATA_JAMENDO_TRAIN", "10000"))
JAMENDO_VAL_TARGET = int(os.environ.get("SONATA_JAMENDO_VAL", "800"))
FMA_TRAIN_TARGET = int(os.environ.get("SONATA_FMA_TRAIN", "8000"))
FMA_VAL_TARGET = int(os.environ.get("SONATA_FMA_VAL", "800"))
MAX_PER_ARTIST_TRAIN = 7
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22
CHUNK_SAVE_THRESHOLD = 500

TEACHER_BATCH_SIZE = int(os.environ.get("SONATA_TEACHER_BS", "24"))
MERT_BATCH_SIZE = int(os.environ.get("SONATA_MERT_BS", "6"))
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "60"))
WARMUP_EPOCHS = 3
BATCH_SIZE = int(os.environ.get("SONATA_BS", "64"))
LR = float(os.environ.get("SONATA_LR", "1.4e-3"))
EMA_DECAY = float(os.environ.get("SONATA_EMA_DECAY", "0.998"))
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
FMA_META_URL = "https://os.unil.cloud.switch.ch/fma/fma_metadata.zip"
FMA_MED_URL = "https://os.unil.cloud.switch.ch/fma/fma_medium.zip"

DECODE_WORKERS = min(12, max(2, (os.cpu_count() or 2)))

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
AMP_DTYPE = torch.bfloat16 if (DEVICE.type == "cuda" and torch.cuda.is_bf16_supported()) else torch.float16


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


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


def build_sonata_mel_filterbank() -> np.ndarray:
    n_freqs = N_FFT // 2 + 1
    nyquist = SAMPLE_RATE_SONATA * 0.5
    f_lo = max(0.0, F_MIN_HZ)
    f_hi = max(f_lo + 1.0, min(F_MAX_HZ, nyquist))
    mel_lo = hz_to_mel_slaney(f_lo)
    mel_hi = hz_to_mel_slaney(f_hi)
    mel_points = np.array(
        [mel_to_hz_slaney(mel_lo + (mel_hi - mel_lo) * i / (N_MELS + 1)) for i in range(N_MELS + 2)],
        dtype=np.float64,
    )
    fft_freqs = np.arange(n_freqs, dtype=np.float64) * SAMPLE_RATE_SONATA / N_FFT
    bank = np.zeros((N_MELS, n_freqs), dtype=np.float32)
    for m in range(N_MELS):
        f_left, f_center, f_right = mel_points[m], mel_points[m + 1], mel_points[m + 2]
        wl = max(f_center - f_left, 1e-12)
        wr = max(f_right - f_center, 1e-12)
        enorm = 2.0 / max(f_right - f_left, 1e-12)
        bank[m] = (np.maximum(0.0, np.minimum((fft_freqs - f_left) / wl, (f_right - fft_freqs) / wr)) * enorm).astype(np.float32)
    return bank


SONATA_HANN = np.array([0.5 * (1.0 - math.cos(2.0 * math.pi * i / N_FFT)) for i in range(N_FFT)], dtype=np.float32)
SONATA_MEL_BANK = build_sonata_mel_filterbank()


def compute_sonata_mel(mono_22050: np.ndarray) -> np.ndarray:
    x = np.asarray(mono_22050, dtype=np.float32)
    if x.size == 0:
        return np.zeros((0, N_MELS), dtype=np.float32)
    pad = N_FFT // 2
    padded = np.pad(x, (pad, pad), mode="constant", constant_values=0.0)
    num_frames = (padded.shape[0] - N_FFT) // HOP_LENGTH + 1
    frames = np.lib.stride_tricks.sliding_window_view(padded, N_FFT)[::HOP_LENGTH][:num_frames]
    mags = np.abs(np.fft.rfft(frames * SONATA_HANN[None, :], n=N_FFT, axis=-1)).astype(np.float32)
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


# ---- LABELS: 4 MOODS + 20 GENRES (exact v2 order for Rust parity) ----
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
    "rock", "metal", "punk", "indie_alt", "pop",
    "kpop_jpop", "hiphop_rap", "trap_phonk", "lofi_chill", "electronic_edm",
    "ambient", "jazz", "blues", "soul_rnb", "classical",
    "acoustic_folk", "country", "latin", "world_eastern", "soundtrack",
]

GENRE_PROMPTS = {
    "rock": ["classic rock alternative rock electric guitar drums song", "hard rock melodic rock band track", "guitar driven rock chorus with live drums"],
    "metal": ["heavy metal thrash metalcore distorted guitars double kick drums", "extreme dark metal screaming electric guitar riff"],
    "punk": ["punk rock pop punk fast aggressive guitar power chords", "skate punk garage punk raw energetic band"],
    "indie_alt": ["indie rock alternative dream pop shoegaze moody guitars", "indie band mellow alternative vocals"],
    "pop": ["catchy mainstream pop polished vocals upbeat chorus", "modern radio pop dance pop song", "bright pop hook synth vocal production"],
    "kpop_jpop": ["k-pop j-pop bright korean japanese idol dance pop synths", "anime j-rock k-pop energetic polished vocal production"],
    "hiphop_rap": ["hip hop rap boom bap rhythmic vocals drum beat", "turkish rap english rap hip-hop beat verse flow"],
    "trap_phonk": ["trap beat 808 sub bass hi-hat rolls dark rap instrumental", "phonk drift phonk distorted cowbell heavy bass beat"],
    "lofi_chill": ["lo-fi hip hop chill beats study music warm vinyl crackle", "chillhop mellow dusty drums relaxing jazzy chords"],
    "electronic_edm": ["electronic dance music edm house techno trance synth drop", "club dance synthesizer four on the floor electronic beat", "festival edm build up bass drop"],
    "ambient": ["ambient drone atmospheric ethereal soundscape pads no drums", "space ambient meditative minimal evolving texture"],
    "jazz": ["jazz saxophone upright bass brushed drums swing improvisation", "smooth jazz bebop brass piano chords"],
    "blues": ["blues electric guitar bends harmonica soulful slow groove", "delta blues rock blues twelve bar progression"],
    "soul_rnb": ["r&b soul smooth emotional vocals warm electric piano groove", "neo-soul contemporary rnb slow jam"],
    "classical": ["classical orchestra symphony violin piano concerto baroque", "chamber music strings orchestral composition"],
    "acoustic_folk": ["acoustic folk singer-songwriter strummed acoustic guitar organic", "indie folk intimate wooden guitar natural vocals"],
    "country": ["country music acoustic guitar twang pedal steel americana", "modern country storytelling band"],
    "latin": ["latin music reggaeton salsa bachata latin percussion guitar", "bossa nova spanish guitar rhythmic latin dance"],
    "world_eastern": ["middle eastern turkish arabesque oud saz baglama darbuka music", "world music oriental traditional ethnic melody"],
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
    "rock", "pop", "electronic", "edm", "metal", "heavymetal", "punk", "punkrock",
    "hiphop", "rap", "trap", "chillout", "lofi", "downtempo", "lounge", "ambient",
    "world", "oriental", "ethnic", "latin", "reggaeton", "jazz", "blues", "soul",
    "rnb", "funk", "classical", "folk", "country", "indie", "soundtrack", "acoustic",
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


def download_file(url: str, dst: Path, retries: int = 4) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".part")
    hf_tok = os.environ.get("HF_TOKEN", "").strip()
    use_hf_auth = bool(hf_tok) and url.startswith("https://huggingface.co/")
    for attempt in range(1, retries + 1):
        try:
            cmd = ["curl", "-fsSL", "--retry", "3", "-C", "-"]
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
            if attempt == retries:
                tmp.unlink(missing_ok=True)
                raise
            log(f"[RETRY {attempt}/{retries}] {url}: {e}")
            time.sleep(2 * attempt)


def pick_window_start(duration_sec: float | None, seed_val: int) -> float:
    if duration_sec is None or duration_sec <= CLIP_SECS + 4.0:
        return 0.0
    max_start = duration_sec - CLIP_SECS
    r = random.Random(seed_val)
    bucket = r.random()
    if bucket < 0.20:
        return r.uniform(0.0, min(max_start, max(4.0, duration_sec * 0.25)))
    if bucket > 0.80:
        return r.uniform(max(0.0, max_start - max(4.0, duration_sec * 0.25)), max_start)
    return max(0.0, (duration_sec - CLIP_SECS) * r.uniform(0.35, 0.65))


def decode_audio_window_48k(path: Path, duration_sec: float | None, seed_val: int) -> np.ndarray | None:
    cmd = ["ffmpeg", "-nostdin", "-v", "error"]
    if duration_sec is not None and duration_sec > CLIP_SECS + 1.0:
        start_sec = pick_window_start(duration_sec, seed_val)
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


# ---- TEACHERS: larger_clap_music + MERT-v1-330M (hidden states FIXED!) ----
class EnsembleTeacherV3:
    def __init__(self, use_mert: bool = True):
        from transformers import ClapModel, ClapProcessor

        clap_id = "laion/larger_clap_music"
        log(f"[TEACHER] Loading {clap_id}...")
        self.clap_proc = ClapProcessor.from_pretrained(clap_id)
        self.clap = ClapModel.from_pretrained(clap_id).to(DEVICE).eval()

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
                gv = ge.mean(axis=0)
                self.genre_text[g] = gv / max(np.linalg.norm(gv), 1e-8)
        self.genre_mat = np.stack([self.genre_text[g] for g in GENRE_NAMES], axis=0).astype(np.float32)

        self.mert = None
        self.mert_proc = None
        self.mert_dim = 0
        self.mert_id_loaded = None
        self.resampler_24k = None
        if use_mert:
            from transformers import AutoModel, Wav2Vec2FeatureExtractor

            for candidate in (MERT_MODEL_ID, "m-a-p/MERT-v1-95M"):
                try:
                    log(f"[TEACHER] Loading {candidate}...")
                    proc = Wav2Vec2FeatureExtractor.from_pretrained(candidate, trust_remote_code=True)
                    model = AutoModel.from_pretrained(candidate, trust_remote_code=True).to(DEVICE).eval()
                    with torch.no_grad():
                        dummy = np.zeros(SAMPLE_RATE_MERT * 2, dtype=np.float32)
                        mi = proc(dummy, sampling_rate=SAMPLE_RATE_MERT, return_tensors="pt")
                        mi = {k: v.to(DEVICE) for k, v in mi.items()}
                        mo = model(**mi, output_hidden_states=True, return_dict=True)
                        hs = self._pool_mert(mo)
                        assert hs.ndim == 2 and hs.shape[0] == 1
                        dim = int(hs.shape[-1])
                    self.mert_proc = proc
                    self.mert = model
                    self.mert_dim = dim
                    self.mert_id_loaded = candidate
                    self.resampler_24k = torchaudio.transforms.Resample(SAMPLE_RATE_CLAP, SAMPLE_RATE_MERT)
                    log(f"[TEACHER] {candidate} OK! dim={dim} | layers_pooled=last_8 | hidden_states={bool(getattr(mo, 'hidden_states', None))}")
                    break
                except Exception as e:
                    log(f"[WARN] {candidate} failed: {e}")

        self.resampler_22k = torchaudio.transforms.Resample(SAMPLE_RATE_CLAP, SAMPLE_RATE_SONATA)

    @staticmethod
    def _pool_mert(mo) -> torch.Tensor:
        hs_all = getattr(mo, "hidden_states", None)
        if hs_all:
            # Each layer is [B, T, D]; average last 8 layers and time dimension -> [B, D]
            stacked = torch.stack([h.float() for h in hs_all[-8:]], dim=0)  # [L, B, T, D]
            hs = stacked.mean(dim=(0, 2))
        else:
            hs = mo.last_hidden_state.float().mean(dim=1)
        return F.normalize(hs, p=2, dim=-1)

    @property
    def has_mert(self) -> bool:
        return self.mert is not None

    def extract_batch(self, wavs_48k: list[np.ndarray]) -> tuple[np.ndarray, np.ndarray | None, np.ndarray, np.ndarray]:
        inputs = self.clap_proc(audio=wavs_48k, sampling_rate=SAMPLE_RATE_CLAP, return_tensors="pt")
        inputs = {k: v.to(DEVICE) for k, v in inputs.items()}
        with torch.no_grad(), torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
            c_emb = F.normalize(_as_tensor(self.clap.get_audio_features(**inputs)).float(), p=2, dim=-1)
        c_np = c_emb.cpu().numpy().astype(np.float32)

        raw_moods = np.zeros((len(wavs_48k), 4), dtype=np.float32)
        for i, axis in enumerate(MOOD_NAMES):
            pe, ne = self.mood_text[axis]
            raw_moods[:, i] = (c_np @ pe.T).mean(axis=1) - (c_np @ ne.T).mean(axis=1)
        raw_genres = (c_np @ self.genre_mat.T).astype(np.float32)

        m_np = None
        if self.mert is not None:
            m_chunks = []
            mert_len = int(SAMPLE_RATE_MERT * MERT_CLIP_SECS)
            for start in range(0, len(wavs_48k), MERT_BATCH_SIZE):
                sub = wavs_48k[start : start + MERT_BATCH_SIZE]
                w24 = [crop_or_pad(self.resampler_24k(torch.from_numpy(w)).numpy(), mert_len) for w in sub]
                mi = self.mert_proc(w24, sampling_rate=SAMPLE_RATE_MERT, return_tensors="pt", padding=True)
                mi = {k: v.to(DEVICE) for k, v in mi.items()}
                with torch.no_grad(), torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                    mo = self.mert(**mi, output_hidden_states=True, return_dict=True)
                    hs = self._pool_mert(mo)
                m_chunks.append(hs.cpu().numpy().astype(np.float32))
            m_np = np.concatenate(m_chunks, axis=0)

        return c_np, m_np, raw_moods, raw_genres

    def mel_from_48k(self, wav_48k: np.ndarray) -> np.ndarray:
        target_len = int(CLIP_SECS * SAMPLE_RATE_SONATA)
        w22 = crop_or_pad(self.resampler_22k(torch.from_numpy(wav_48k)).numpy(), target_len)
        mel = compute_sonata_mel(w22)
        if mel.shape[0] < CLIP_FRAMES:
            mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)), mode="constant")
        return mel[:CLIP_FRAMES].astype(np.float16)

    def release(self) -> None:
        del self.clap, self.clap_proc
        if self.mert is not None:
            del self.mert, self.mert_proc
        torch.cuda.empty_cache()


# ---- ATOMIC CHUNK STORE ----
STORE_KEYS = (
    "mels", "clap_embs", "mert_embs",
    "raw_moods", "tag_moods", "tag_mood_masks",
    "raw_genres", "tag_genres", "tag_genre_masks",
)


def new_store() -> dict[str, list]:
    return {k: [] for k in STORE_KEYS}


def store_len(store: dict[str, list]) -> int:
    return len(store["mels"])


def flush_chunk(store: dict[str, list], split: str, source: str, chunk_idx: int) -> int:
    n = store_len(store)
    if n == 0:
        return 0
    out_path = CACHE_DIR / f"chunk_{split}_{source}_{chunk_idx:03d}.npz"
    tmp_path = out_path.with_name(f"{out_path.stem}.tmp.npz")
    arrays = {
        "mels": np.stack(store["mels"], axis=0).astype(np.float16),
        "clap_embs": np.stack(store["clap_embs"], axis=0).astype(np.float16),
        "raw_moods": np.stack(store["raw_moods"], axis=0).astype(np.float32),
        "tag_moods": np.stack(store["tag_moods"], axis=0).astype(np.float32),
        "tag_mood_masks": np.stack(store["tag_mood_masks"], axis=0).astype(np.float32),
        "raw_genres": np.stack(store["raw_genres"], axis=0).astype(np.float32),
        "tag_genres": np.stack(store["tag_genres"], axis=0).astype(np.float32),
        "tag_genre_masks": np.stack(store["tag_genre_masks"], axis=0).astype(np.float32),
    }
    if store["mert_embs"]:
        arrays["mert_embs"] = np.stack(store["mert_embs"], axis=0).astype(np.float16)
    # Write via binary file object so numpy never silently appends an extra ".npz".
    with open(tmp_path, "wb") as f:
        np.savez(f, **arrays)
    tmp_path.replace(out_path)
    for k in STORE_KEYS:
        store[k].clear()
    log(f"[CHUNK] Saved {out_path.name} ({n} tracks, {out_path.stat().st_size / (1024 * 1024):.1f} MB)")
    return n


def existing_chunk_count(split: str, source: str) -> tuple[int, int]:
    paths = sorted(CACHE_DIR.glob(f"chunk_{split}_{source}_*.npz"))
    total = 0
    for p in paths:
        try:
            with np.load(p) as d:
                total += int(d["mels"].shape[0])
        except Exception:
            p.unlink(missing_ok=True)
    return len(sorted(CACHE_DIR.glob(f"chunk_{split}_{source}_*.npz"))), total


def process_items_into_store(
    items: list[tuple[Path, float | None, str, list[str], int]],
    teacher: EnsembleTeacherV3,
    store: dict[str, list],
    pool: ThreadPoolExecutor,
) -> int:
    def _decode(item):
        path, dur, artist_key, tags, seed_val = item
        wav = decode_audio_window_48k(path, dur, seed_val)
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
        c_np, m_np, raw_m, raw_g = teacher.extract_batch(wavs)
        for i, (_, mel, _akey, tags) in enumerate(batch):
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


def extract_jamendo(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_tracks: int,
    max_per_artist: int,
    teacher: EnsembleTeacherV3,
    pool: ThreadPoolExecutor,
) -> int:
    done_flag = CACHE_DIR / f"{split_name}_jamendo_done.json"
    chunk_idx, total = existing_chunk_count(split_name, "jamendo")
    if done_flag.exists() and total >= min(target_tracks, 100):
        log(f"[CACHE] Jamendo/{split_name} done ({total} tracks, {chunk_idx} chunks).")
        return total

    tsv_path = TMP_DIR / tsv_name
    download_file(f"{HF_JAMENDO}/raw/main/{tsv_name}", tsv_path)
    meta = {}
    chunk_score: Counter[int] = Counter()
    with open(tsv_path, "r", encoding="utf-8") as f:
        for row in csv.DictReader(f, delimiter="\t"):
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

    rng = random.Random(SEED + (101 if split_name == "train" else 202))
    shard_ids = list(range(shard_pool))
    shard_ids.sort(key=lambda c: chunk_score[c] + rng.uniform(0, 40), reverse=True)
    # Skip shards already approximately covered when resuming
    skip_shards = max(0, int(total / 190)) if total > 0 else 0

    store = new_store()
    artist_counts: Counter[str] = Counter()
    t0 = time.time()
    for idx, shard_id in enumerate(shard_ids[skip_shards:], start=skip_shards + 1):
        if total + store_len(store) >= target_tracks:
            break
        tar_path = TMP_DIR / f"{tar_subdir}_{shard_id}.tar"
        ext_dir = TMP_DIR / f"ext_{tar_subdir}_{shard_id}"
        t_s = time.time()
        try:
            download_file(f"{HF_JAMENDO}/resolve/main/data/{tar_subdir}/{shard_id}.tar", tar_path)
            shutil.rmtree(ext_dir, ignore_errors=True)
            ext_dir.mkdir(parents=True, exist_ok=True)
            with tarfile.open(tar_path, "r") as tf:
                tf.extractall(ext_dir, filter="data") if sys.version_info >= (3, 12) else tf.extractall(ext_dir)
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
            if total + store_len(store) + len(items) >= target_tracks:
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
            items.append((p, dur, akey, tags, SEED + tid))

        added = process_items_into_store(items, teacher, store, pool)
        shutil.rmtree(ext_dir, ignore_errors=True)
        if store_len(store) >= CHUNK_SAVE_THRESHOLD:
            total += flush_chunk(store, split_name, "jamendo", chunk_idx)
            chunk_idx += 1
        log(
            f"[Jamendo/{split_name}] shard #{idx} ({shard_id}.tar) +{added} "
            f"| total={total + store_len(store)}/{target_tracks} | artists={len(artist_counts)} "
            f"| {time.time()-t_s:.1f}s | elapsed={(time.time()-t0)/60:.1f}m"
        )

    total += flush_chunk(store, split_name, "jamendo", chunk_idx)
    done_flag.write_text(json.dumps({"total": total, "mert": teacher.mert_id_loaded}), encoding="utf-8")
    return total


def parse_fma_tracks_csv(csv_path: Path) -> dict[int, tuple[str, str, list[str]]]:
    result = {}
    with open(csv_path, "r", encoding="utf-8", errors="ignore") as f:
        reader = csv.reader(f)
        h0, h1, _h2 = next(reader), next(reader), next(reader)
        col_artist = col_subset = col_split = col_genre_top = None
        for idx, (a, b) in enumerate(zip(h0, h1)):
            if a == "artist" and b == "id":
                col_artist = idx
            elif a == "set" and b == "subset":
                col_subset = idx
            elif a == "set" and b == "split":
                col_split = idx
            elif a == "track" and b == "genre_top":
                col_genre_top = idx
        if None in (col_artist, col_subset, col_split, col_genre_top):
            raise RuntimeError("Unexpected FMA tracks.csv header")
        for row in reader:
            if not row or len(row) <= max(col_artist, col_subset, col_split, col_genre_top):
                continue
            if row[col_subset].strip() not in ("small", "medium"):
                continue
            try:
                tid = int(row[0])
            except ValueError:
                continue
            gtop = row[col_genre_top].strip()
            if not gtop:
                continue
            result[tid] = (f"fma:{row[col_artist].strip()}", row[col_split].strip(), [gtop])
    return result


def extract_fma(
    train_target: int,
    val_target: int,
    teacher: EnsembleTeacherV3,
    pool: ThreadPoolExecutor,
) -> tuple[int, int]:
    tr_done = CACHE_DIR / "train_fma_done.json"
    va_done = CACHE_DIR / "val_fma_done.json"
    tr_cidx, tr_total = existing_chunk_count("train", "fma")
    va_cidx, va_total = existing_chunk_count("val", "fma")
    if tr_done.exists() and va_done.exists():
        log(f"[CACHE] FMA done (train={tr_total}, val={va_total}).")
        return tr_total, va_total

    tracks_csv = TMP_DIR / "fma_metadata" / "tracks.csv"
    if not tracks_csv.exists():
        meta_zip = TMP_DIR / "fma_metadata.zip"
        log("[FMA] Downloading fma_metadata.zip...")
        download_file(FMA_META_URL, meta_zip)
        with zipfile.ZipFile(meta_zip, "r") as zf:
            zf.extract("fma_metadata/tracks.csv", TMP_DIR)
        meta_zip.unlink(missing_ok=True)

    meta = parse_fma_tracks_csv(tracks_csv)
    rng = random.Random(SEED + 77)
    by_sg: dict[tuple[str, str], list[tuple[int, str, list[str]]]] = defaultdict(list)
    for tid, (akey, split, tags) in meta.items():
        s = "train" if split in ("training", "train") else "val"
        by_sg[(s, tags[0])].append((tid, akey, tags))

    def select_balanced(split_key: str, target: int, max_per_artist: int):
        genres = sorted({g for (s, g) in by_sg if s == split_key})
        for g in genres:
            rng.shuffle(by_sg[(split_key, g)])
        selected = {}
        ac: Counter[str] = Counter()
        ptrs = {g: 0 for g in genres}
        while len(selected) < target:
            progressed = False
            for g in genres:
                if len(selected) >= target:
                    break
                lst = by_sg[(split_key, g)]
                while ptrs[g] < len(lst):
                    tid, akey, tags = lst[ptrs[g]]
                    ptrs[g] += 1
                    if ac[akey] < max_per_artist:
                        ac[akey] += 1
                        selected[tid] = (akey, tags)
                        progressed = True
                        break
            if not progressed:
                break
        log(f"[FMA/{split_key}] Selected {len(selected)} balanced tracks across {len(genres)} genres")
        return selected

    tr_sel = select_balanced("train", train_target, MAX_PER_ARTIST_TRAIN)
    va_sel = select_balanced("val", val_target, MAX_PER_ARTIST_VAL)
    all_needed = set(tr_sel.keys()) | set(va_sel.keys())

    ext_dir = TMP_DIR / "fma_sel"
    if not ext_dir.is_dir() or len(list(ext_dir.glob("*.mp3"))) < int(0.8 * len(all_needed)):
        med_zip = TMP_DIR / "fma_medium.zip"
        log("[FMA] Downloading fma_medium.zip (22 GB)...")
        download_file(FMA_MED_URL, med_zip)
        shutil.rmtree(ext_dir, ignore_errors=True)
        ext_dir.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(med_zip, "r") as zf:
            for info in zf.infolist():
                if not info.filename.endswith(".mp3"):
                    continue
                try:
                    tid = int(Path(info.filename).stem)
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
        med_zip.unlink(missing_ok=True)

    tr_items = [(ext_dir / f"{tid:06d}.mp3", None, ak, tg, SEED + 900000 + tid) for tid, (ak, tg) in tr_sel.items() if (ext_dir / f"{tid:06d}.mp3").is_file()]
    va_items = [(ext_dir / f"{tid:06d}.mp3", None, ak, tg, SEED + 950000 + tid) for tid, (ak, tg) in va_sel.items() if (ext_dir / f"{tid:06d}.mp3").is_file()]

    for split_name, items, done_flag, cidx, tot in [
        ("train", tr_items, tr_done, tr_cidx, tr_total),
        ("val", va_items, va_done, va_cidx, va_total),
    ]:
        if done_flag.exists():
            continue
        store = new_store()
        t0 = time.time()
        start_offset = min(len(items), tot)
        for start in range(start_offset, len(items), 256):
            added = process_items_into_store(items[start : start + 256], teacher, store, pool)
            if store_len(store) >= CHUNK_SAVE_THRESHOLD:
                tot += flush_chunk(store, split_name, "fma", cidx)
                cidx += 1
            log(f"[FMA/{split_name}] +{added} | total={tot + store_len(store)}/{len(items)} | elapsed={(time.time()-t0)/60:.1f}m")
        tot += flush_chunk(store, split_name, "fma", cidx)
        done_flag.write_text(json.dumps({"total": tot}), encoding="utf-8")
        if split_name == "train":
            tr_total = tot
        else:
            va_total = tot

    shutil.rmtree(ext_dir, ignore_errors=True)
    return tr_total, va_total


def load_split_chunks(split: str) -> dict[str, np.ndarray]:
    paths = sorted(CACHE_DIR.glob(f"chunk_{split}_*.npz"))
    assert paths, f"No cache chunks found for split={split}"
    log(f"[LOAD] Loading {len(paths)} chunks for {split}...")
    loaded = [np.load(p) for p in paths]
    keys = set(loaded[0].files)
    for d in loaded[1:]:
        keys &= set(d.files)
    return {k: np.concatenate([d[k] for d in loaded], axis=0) for k in sorted(keys)}


# ---- MODEL: EfficientAT mn20_as (fallback mn10_as w=1.3) ----
def load_efficientat_backbone(requested: str, width_mult: float):
    prev_cwd = os.getcwd()
    os.chdir(str(EFFICIENTAT_DIR))
    try:
        from models.mn.model import get_model as get_mn

        for name, wm in ((requested, width_mult), ("mn10_as", 1.3), ("mn10_as", 1.0)):
            try:
                backbone = get_mn(width_mult=wm, pretrained_name=name, head_type="mlp")
                log(f"[BACKBONE] Loaded EfficientAT {name} (w={wm})")
                return backbone, name, wm
            except Exception as e:
                log(f"[WARN] EfficientAT {name} (w={wm}) failed: {e}")
        raise RuntimeError("No EfficientAT backbone could be loaded")
    finally:
        os.chdir(prev_cwd)


class SonataMotifV3Model(nn.Module):
    def __init__(self, pretrained_name: str = "mn20_as", width_mult: float = 1.0, embed_dim: int = 64):
        super().__init__()
        self.input_norm = nn.BatchNorm2d(1)
        backbone, used_name, used_wm = load_efficientat_backbone(pretrained_name, width_mult)
        self.backbone_name = used_name
        self.width_mult = used_wm
        self.features = backbone.features

        with torch.no_grad():
            feat = self.features(torch.zeros(1, 1, N_MELS, 250))
            feat_dim = int(feat.shape[1])

        hidden = 384
        self.shared_fc = nn.Sequential(
            nn.Linear(feat_dim * 2, hidden),
            nn.LayerNorm(hidden),
            nn.Hardswish(),
            nn.Dropout(0.20),
        )
        self.head_emb = nn.Sequential(
            nn.Linear(hidden, hidden // 2),
            nn.Hardswish(),
            nn.Linear(hidden // 2, embed_dim),
        )
        self.head_mood = nn.Linear(hidden, len(MOOD_NAMES))
        self.head_genre = nn.Linear(hidden, len(GENRE_NAMES))

    def forward(self, mel: torch.Tensor):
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


def batch_pearson_loss(pred: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    # pred, target: [B, C]
    px = pred - pred.mean(dim=0, keepdim=True)
    tx = target - target.mean(dim=0, keepdim=True)
    num = (px * tx).sum(dim=0)
    den = torch.sqrt((px.pow(2).sum(dim=0) + 1e-6) * (tx.pow(2).sum(dim=0) + 1e-6))
    return (1.0 - (num / den).clamp(-1.0, 1.0)).mean()


def run_preflight() -> None:
    log("=== MOTIF V3 PREFLIGHT START ===")
    teacher = EnsembleTeacherV3(use_mert=USE_MERT)
    dummy = np.random.randn(SAMPLE_RATE_CLAP * 5).astype(np.float32) * 0.05
    c_np, m_np, rm, rg = teacher.extract_batch([dummy])
    log(f"[PREFLIGHT] Teacher batch OK: clap={c_np.shape} mert={None if m_np is None else m_np.shape} mood={rm.shape} genre={rg.shape}")
    teacher.release()
    model = SonataMotifV3Model(BACKBONE_NAME, WIDTH_MULT, EMBED_DIM).to(DEVICE)
    n_p = sum(p.numel() for p in model.parameters())
    log(f"[PREFLIGHT] Student {model.backbone_name} (w={model.width_mult}) params={n_p/1e6:.3f}M (~FP16 {n_p*2/1e6:.2f} MB)")
    x = torch.randn(2, CLIP_FRAMES, N_MELS, device=DEVICE)
    with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
        e, m, g = model(x)
    log(f"[PREFLIGHT] Forward OK: emb={tuple(e.shape)} mood={tuple(m.shape)} genre={tuple(g.shape)}")
    log("=== MOTIF V3 PREFLIGHT OK ===")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--preflight", action="store_true")
    args = parser.parse_args()
    if args.preflight:
        run_preflight()
        return

    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | AMP={AMP_DTYPE} | vCPUs={os.cpu_count()}")
    log(f"Config Motif v3: backbone={BACKBONE_NAME} (w={WIDTH_MULT}) jamendo={JAMENDO_TRAIN_TARGET}/{JAMENDO_VAL_TARGET} fma={FMA_TRAIN_TARGET}/{FMA_VAL_TARGET} epochs={EPOCHS} bs={BATCH_SIZE} max_mb={MAX_MODEL_MB}")

    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_SONATA), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_sonata_mel(_sine)

    # ---- PHASE 1: TEACHER EXTRACTION ----
    meta_path = CACHE_DIR / "teacher_meta.json"
    jm_tr_flag = CACHE_DIR / "train_jamendo_done.json"
    jm_va_flag = CACHE_DIR / "val_jamendo_done.json"
    fma_tr_flag = CACHE_DIR / "train_fma_done.json"
    fma_va_flag = CACHE_DIR / "val_fma_done.json"
    all_done = jm_tr_flag.exists() and jm_va_flag.exists() and ((not USE_FMA) or (fma_tr_flag.exists() and fma_va_flag.exists()))

    teacher_used = "laion/larger_clap_music"
    if not all_done:
        teacher = EnsembleTeacherV3(use_mert=USE_MERT)
        if teacher.has_mert:
            teacher_used = f"laion/larger_clap_music + {teacher.mert_id_loaded}"
        meta_path.write_text(json.dumps({"teacher": teacher_used, "mert_dim": teacher.mert_dim}), encoding="utf-8")
        with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
            extract_jamendo("train", "train", "train.tsv", SHARDS_TRAIN_POOL, JAMENDO_TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teacher, pool)
            extract_jamendo("val", "val", "valid.tsv", SHARDS_VAL_POOL, JAMENDO_VAL_TARGET, MAX_PER_ARTIST_VAL, teacher, pool)
            if USE_FMA:
                try:
                    extract_fma(FMA_TRAIN_TARGET, FMA_VAL_TARGET, teacher, pool)
                except Exception as e:
                    log(f"[WARN] FMA extraction failed ({e}); continuing with MTG-Jamendo only.")
        teacher.release()
    elif meta_path.exists():
        teacher_used = json.loads(meta_path.read_text(encoding="utf-8")).get("teacher", teacher_used)

    train_data = load_split_chunks("train")
    val_data = load_split_chunks("val")
    has_mert_data = "mert_embs" in train_data and "mert_embs" in val_data
    log(f"Combined TRAIN={train_data['mels'].shape[0]} | VAL={val_data['mels'].shape[0]} | MERT={has_mert_data}")

    # ---- PHASE 2: ENSEMBLE PCA + CALIBRATED MOOD & GENRE ----
    from sklearn.decomposition import PCA

    tr_c = l2_norm_np(train_data["clap_embs"].astype(np.float32))
    va_c = l2_norm_np(val_data["clap_embs"].astype(np.float32))
    if has_mert_data:
        tr_m = l2_norm_np(train_data["mert_embs"].astype(np.float32))
        va_m = l2_norm_np(val_data["mert_embs"].astype(np.float32))
        tr_feat = np.concatenate([0.55 * tr_c, 0.45 * tr_m], axis=1)
        va_feat = np.concatenate([0.55 * va_c, 0.45 * va_m], axis=1)
    else:
        tr_feat, va_feat = tr_c, va_c

    pca = PCA(n_components=EMBED_DIM, random_state=SEED)
    tr_emb64 = l2_norm_np(pca.fit_transform(tr_feat)).astype(np.float32)
    va_emb64 = l2_norm_np(pca.transform(va_feat)).astype(np.float32)
    log(f"Ensemble PCA (64-d) explained variance: {pca.explained_variance_ratio_.sum():.3f}")
    np.savez_compressed(OUT_DIR / "pca_64_v3.npz", components=pca.components_, mean=pca.mean_)

    m_mean = train_data["raw_moods"].mean(axis=0, keepdims=True)
    m_std = np.maximum(train_data["raw_moods"].std(axis=0, keepdims=True), 1e-5)

    def cal_mood(raw, tags, masks):
        z = np.clip((raw - m_mean) / m_std, -3.5, 3.5)
        prob = 1.0 / (1.0 + np.exp(-1.35 * z))
        return np.clip(np.where(masks > 0.5, 0.72 * prob + 0.28 * tags, prob), 0.0, 1.0).astype(np.float32)

    tr_mood = cal_mood(train_data["raw_moods"], train_data["tag_moods"], train_data["tag_mood_masks"])
    va_mood = cal_mood(val_data["raw_moods"], val_data["tag_moods"], val_data["tag_mood_masks"])

    g_mean = train_data["raw_genres"].mean(axis=0, keepdims=True)
    g_std = np.maximum(train_data["raw_genres"].std(axis=0, keepdims=True), 1e-5)

    def cal_genre(raw, tags, masks):
        z = np.clip((raw - g_mean) / g_std, -3.5, 3.5)
        prob = 1.0 / (1.0 + np.exp(-1.6 * (z - 0.9)))
        return np.clip(np.where(masks > 0.5, 0.55 * prob + 0.45 * tags, prob), 0.0, 1.0).astype(np.float32)

    tr_genre = cal_genre(train_data["raw_genres"], train_data["tag_genres"], train_data["tag_genre_masks"])
    va_genre = cal_genre(val_data["raw_genres"], val_data["tag_genres"], val_data["tag_genre_masks"])

    # ---- DATASET ----
    class MotifV3Dataset(torch.utils.data.Dataset):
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
                    crop_t = random.randint(int(CLIP_FRAMES * 0.70), CLIP_FRAMES)
                    start = random.randint(0, CLIP_FRAMES - crop_t)
                    sub = mel[start : start + crop_t]
                    mel = F.interpolate(
                        sub.transpose(0, 1).unsqueeze(0), size=CLIP_FRAMES, mode="linear", align_corners=False
                    ).squeeze(0).transpose(0, 1)
                if random.random() < 0.5:
                    mel = torch.clamp(mel + random.uniform(-0.20, 0.20), min=0.0)
                if random.random() < 0.6:
                    for _ in range(random.randint(1, 2)):
                        f = random.randint(4, 22)
                        f0 = random.randint(0, N_MELS - f)
                        mel[:, f0 : f0 + f] = 0.0
                if random.random() < 0.55:
                    t = random.randint(25, 130)
                    t0 = random.randint(0, CLIP_FRAMES - t)
                    mel[t0 : t0 + t, :] = 0.0
                if random.random() < 0.35:
                    mel = torch.clamp(mel + 0.03 * torch.randn_like(mel), min=0.0)
            return mel, torch.from_numpy(self.emb64[idx]), torch.from_numpy(self.mood4[idx]), torch.from_numpy(self.genre20[idx])

    train_loader = torch.utils.data.DataLoader(
        MotifV3Dataset(train_data["mels"], tr_emb64, tr_mood, tr_genre, train=True),
        batch_size=BATCH_SIZE, shuffle=True, num_workers=min(4, DECODE_WORKERS), pin_memory=True, drop_last=True,
    )
    val_loader = torch.utils.data.DataLoader(
        MotifV3Dataset(val_data["mels"], va_emb64, va_mood, va_genre, train=False),
        batch_size=BATCH_SIZE, shuffle=False, num_workers=min(4, DECODE_WORKERS), pin_memory=True,
    )

    # ---- PHASE 3: TRAINING WITH EMA + RESUME ----
    model = SonataMotifV3Model(BACKBONE_NAME, WIDTH_MULT, EMBED_DIM).to(DEVICE)
    ema_model = copy.deepcopy(model).eval()
    for p in ema_model.parameters():
        p.requires_grad_(False)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student {model.backbone_name} (w={model.width_mult}): {n_params/1e6:.3f}M params (~FP16 {n_params*2/1e6:.2f} MB)")

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=3e-4)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda" and AMP_DTYPE == torch.float16))

    def get_lr(ep: int) -> float:
        if ep <= WARMUP_EPOCHS:
            return LR * (ep / max(1, WARMUP_EPOCHS))
        prog = (ep - WARMUP_EPOCHS) / max(1, EPOCHS - WARMUP_EPOCHS)
        return 1e-5 + 0.5 * (LR - 1e-5) * (1.0 + math.cos(math.pi * prog))

    latest_ckpt = OUT_DIR / "sonata_motif_v3_latest.pt"
    best_ckpt = OUT_DIR / "sonata_motif_v3_best.pt"
    history_path = OUT_DIR / "train_history_motif_v3.json"

    start_epoch = 1
    best_score = -1e9
    history: list[dict] = []
    if latest_ckpt.exists():
        ck = torch.load(str(latest_ckpt), map_location=DEVICE, weights_only=False)
        model.load_state_dict(ck["model"])
        ema_model.load_state_dict(ck["ema"])
        optimizer.load_state_dict(ck["optimizer"])
        start_epoch = int(ck["epoch"]) + 1
        best_score = float(ck.get("best_score", -1e9))
        if history_path.exists():
            history = json.loads(history_path.read_text(encoding="utf-8"))
        log(f"[RESUME] Resumed from epoch {start_epoch - 1} (best_score={best_score:.4f})")

    from scipy.stats import spearmanr

    def eval_model(net: nn.Module):
        net.eval()
        cos_sims, mp_list, mt_list, gp_list, gt_list = [], [], [], [], []
        with torch.no_grad():
            for mel, emb_t, mood_t, genre_t in val_loader:
                mel, emb_t = mel.to(DEVICE), emb_t.to(DEVICE)
                with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                    emb_p, mood_p, genre_p = net(mel)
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
        comp = mean_cos + mean_mood_rho + 0.7 * mean_genre_rho
        return mean_cos, mood_mae, mood_rhos, mean_mood_rho, genre_rhos, mean_genre_rho, comp

    t_train = time.time()
    for epoch in range(start_epoch, EPOCHS + 1):
        cur_lr = get_lr(epoch)
        for pg in optimizer.param_groups:
            pg["lr"] = cur_lr
        model.train()
        ep_loss = 0.0
        for mel, emb_t, mood_t, genre_t in train_loader:
            mel = mel.to(DEVICE, non_blocking=True)
            emb_t = emb_t.to(DEVICE, non_blocking=True)
            mood_t = mood_t.to(DEVICE, non_blocking=True)
            genre_t = genre_t.to(DEVICE, non_blocking=True)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                emb_p, mood_p, genre_p = model(mel)
            with torch.amp.autocast("cuda", enabled=False):
                ep, et = emb_p.float(), emb_t.float()
                mp, mt = mood_p.float(), mood_t.float()
                gp, gt = genre_p.float(), genre_t.float()
                loss_emb = (1.0 - (ep * et).sum(dim=1)).mean()
                loss_rel = F.mse_loss(ep @ ep.T, et @ et.T)
                loss_mood = F.mse_loss(mp, mt) + 0.25 * F.binary_cross_entropy(mp.clamp(1e-4, 1.0 - 1e-4), mt) + 0.25 * batch_pearson_loss(mp, mt)
                loss_genre = F.binary_cross_entropy(gp.clamp(1e-4, 1.0 - 1e-4), gt) + 0.5 * F.mse_loss(gp, gt) + 0.20 * batch_pearson_loss(gp, gt)
                loss = 1.0 * loss_emb + 2.2 * loss_rel + 1.5 * loss_mood + 1.4 * loss_genre
            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            scaler.step(optimizer)
            scaler.update()
            with torch.no_grad():
                for pe, p in zip(ema_model.parameters(), model.parameters()):
                    pe.data.mul_(EMA_DECAY).add_(p.data, alpha=1.0 - EMA_DECAY)
                for be, b in zip(ema_model.buffers(), model.buffers()):
                    be.data.copy_(b.data)
            ep_loss += float(loss.item())

        raw_res = eval_model(model)
        ema_res = eval_model(ema_model) if epoch >= 10 else raw_res
        chosen_src = "ema" if (epoch >= 10 and ema_res[-1] >= raw_res[-1]) else "raw"
        mean_cos, mood_mae, mood_rhos, mean_mood_rho, genre_rhos, mean_genre_rho, comp = ema_res if chosen_src == "ema" else raw_res
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "src": chosen_src,
            "lr": round(cur_lr, 6),
            "loss": round(ep_loss, 4),
            "val_cos": round(mean_cos, 4),
            "val_mood_mae": round(mood_mae, 4),
            "val_mood_rho": round(mean_mood_rho, 4),
            "val_mood_rhos": [round(r, 3) for r in mood_rhos],
            "val_genre_rho": round(mean_genre_rho, 4),
            "val_genre_rhos": {GENRE_NAMES[i]: round(genre_rhos[i], 3) for i in range(len(GENRE_NAMES))},
            "composite": round(comp, 4),
        }
        history.append(row)
        history_path.write_text(json.dumps(history, indent=2), encoding="utf-8")
        marker = ""
        if comp > best_score:
            best_score = comp
            torch.save((ema_model if chosen_src == "ema" else model).state_dict(), best_ckpt)
            marker = f" *BEST({chosen_src})*"
        torch.save(
            {
                "epoch": epoch,
                "model": model.state_dict(),
                "ema": ema_model.state_dict(),
                "optimizer": optimizer.state_dict(),
                "best_score": best_score,
            },
            latest_ckpt,
        )
        log(f"Ep {epoch:02d}/{EPOCHS} [{chosen_src}] | loss={ep_loss:.4f} | cos={mean_cos:.3f} | m_rho={mean_mood_rho:.3f} | g_rho={mean_genre_rho:.3f} | mae={mood_mae:.3f}{marker}")

    log(f"Training completed in {(time.time()-t_train)/60:.2f}m.")

    # ---- PHASE 4: ONNX EXPORT ----
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model_cpu = SonataMotifV3Model(model.backbone_name, model.width_mult, EMBED_DIM).to("cpu").eval()
    model_cpu.load_state_dict(torch.load(str(best_ckpt), map_location="cpu", weights_only=True))

    fp32_onnx = OUT_DIR / "sonata_motif_v3_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_motif_v3_fp16.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_motif_v3_q8_matmul.onnx"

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
    torch.onnx.export(model_cpu, dummy_mel, str(fp32_onnx), **export_kwargs)
    onnx.checker.check_model(onnx.load(str(fp32_onnx)))

    try:
        from onnxruntime.transformers.float16 import convert_float_to_float16

        onnx.save(convert_float_to_float16(onnx.load(str(fp32_onnx)), keep_io_types=True), str(fp16_onnx))
    except Exception as e:
        log(f"[WARN] FP16 conversion failed: {e}")

    quantize_dynamic(str(fp32_onnx), str(q8_mm_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"])

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def bench_variant(path: Path, ref_e=None, ref_m=None, ref_g=None):
        if not path.exists():
            return None
        mb = path.stat().st_size / (1024 * 1024)
        s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
        x_np = val_data["mels"][0:1].astype(np.float32)
        for _ in range(3):
            s.run(None, {"mel": x_np})
        t0 = time.perf_counter()
        runs = 15
        for _ in range(runs):
            s.run(None, {"mel": x_np})
        ms = (time.perf_counter() - t0) * 1000.0 / runs
        info = {"file": path.name, "size_mb": round(mb, 3), "size_bytes": int(path.stat().st_size), "cpu_2t_ms": round(ms, 1)}
        if ref_e is not None:
            cs, md, gd = [], [], []
            for i in range(min(50, val_data["mels"].shape[0])):
                e, m, g = s.run(None, {"mel": val_data["mels"][i : i + 1].astype(np.float32)})
                cs.append(float((e * ref_e[i]).sum()))
                md.append(float(np.abs(m - ref_m[i]).mean()))
                gd.append(float(np.abs(g - ref_g[i]).mean()))
            info["emb_cos_vs_fp32"] = round(float(np.mean(cs)), 5)
            info["mood_mae_vs_fp32"] = round(float(np.mean(md)), 5)
            info["genre_mae_vs_fp32"] = round(float(np.mean(gd)), 5)
        log(f"[BENCH] {info}")
        return info

    sess_fp32 = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])
    ref_e, ref_m, ref_g = [], [], []
    for i in range(min(50, val_data["mels"].shape[0])):
        e, m, g = sess_fp32.run(None, {"mel": val_data["mels"][i : i + 1].astype(np.float32)})
        ref_e.append(e); ref_m.append(m); ref_g.append(g)

    variants = {}
    for key, p in [("fp32", fp32_onnx), ("fp16", fp16_onnx), ("q8_matmul", q8_mm_onnx)]:
        try:
            res = bench_variant(p, ref_e if key != "fp32" else None, ref_m, ref_g)
            if res:
                variants[key] = res
        except Exception as e:
            log(f"[WARN] Benchmark failed for {key}: {e}")

    preferred = [k for k in ("fp16", "q8_matmul", "fp32") if k in variants and variants[k]["size_mb"] <= MAX_MODEL_MB]
    recommended = preferred[0] if preferred else min(variants, key=lambda k: variants[k]["size_mb"])
    rec_path = OUT_DIR / variants[recommended]["file"]
    sha256_rec = hashlib.sha256(rec_path.read_bytes()).hexdigest()
    sess_rec = ort.InferenceSession(str(rec_path), sess_opts, providers=["CPUExecutionProvider"])

    best_row = max(history, key=lambda r: r["composite"])
    manifest = {
        "model_name": "Sonata Motif",
        "model_version": 3,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "backbone": f"EfficientAT/{model_cpu.backbone_name} (w={model_cpu.width_mult}, MIT)",
        "teacher": teacher_used,
        "datasets": ["rkstgr/mtg-jamendo (CC / Apache-2.0)"] + (["FMA Medium (CC)"] if USE_FMA else []),
        "license_note": "Open-source / non-commercial",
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
            "sample_rate": SAMPLE_RATE_SONATA, "n_fft": N_FFT, "hop_length": HOP_LENGTH,
            "n_mels": N_MELS, "f_min_hz": F_MIN_HZ, "f_max_hz": F_MAX_HZ,
            "window": "hann_periodic", "center_pad": "zero", "spectrum": "magnitude",
            "scale": "slaney", "compression": "ln(1 + 1000 * mel)",
        },
        "best_val": best_row,
    }
    (OUT_DIR / "sonata_motif_v3_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")

    se, sm, sg = sess_rec.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})
    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "sine_embedding": [round(float(v), 6) for v in se[0]],
        "sine_mood_scores": [round(float(v), 6) for v in sm[0]],
        "sine_genre_scores": [round(float(v), 6) for v in sg[0]],
    }
    (OUT_DIR / "sonata_motif_v3_parity.json").write_text(json.dumps(parity, indent=2), encoding="utf-8")
    log(f"=== MOTIF V3 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
