#!/usr/bin/env python3
"""Headless Colab training script for Sonata Automix v2 (<= 5.0 MB ONNX).

Predicts from Sonata's exact `dsp.rs` 22050 Hz 128-bin Slaney log-Mel (`50 fps`):
  - vocal_activity: float32 [1, T]   (HDEMUCS 150..4500 Hz vocal-to-mix RMS ratio)
  - section_energy: float32 [1, T]   (smoothed normalized track energy envelope)
  - camelot_probs:  float32 [1, 24]  (Camelot wheel 1A..12A, 1B..12B key distribution)

Teachers (Colab GPU only):
  - torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS (vocal separation)
  - a1ex90/MusicalKeyCNN (MIT keynet.pt, Camelot 24-class key teacher)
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
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchaudio

# ---- CONFIG ----
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_cadence_v1"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path("/content/tmp_cadence_v1")
KEYNET_DIR = Path("/content/MusicalKeyCNN")

MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "5.0"))

# Exact match to crates/sonata-core/src/automix/dsp.rs (compute_beat_this_mel)
SAMPLE_RATE_SONATA = 22050
SAMPLE_RATE_TEACHER = 44100
N_FFT = 1024
HOP_LENGTH = 441  # 50 fps @ 22050 Hz
N_MELS = 128
F_MIN_HZ = 30.0
F_MAX_HZ = 11000.0
CLIP_SECS = 30.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_SONATA / HOP_LENGTH))  # 1500
VOCAL_BAND_MIN_HZ = 150.0
VOCAL_BAND_MAX_HZ = 4500.0
STFT_N_FFT = 4096
STFT_HOP = 1024

TRAIN_TARGET = int(os.environ.get("SONATA_AUTOMIX_TRAIN", "4000"))
VAL_TARGET = int(os.environ.get("SONATA_AUTOMIX_VAL", "400"))
MAX_PER_ARTIST_TRAIN = 5
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22

DEMUCS_BATCH_SIZE = int(os.environ.get("SONATA_DEMUCS_BS", "2"))
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "35"))
BATCH_SIZE = int(os.environ.get("SONATA_BS", "32"))
LR = float(os.environ.get("SONATA_LR", "1.5e-3"))
KEY_CONF_THRESH = 0.40
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
DECODE_WORKERS = min(8, max(2, (os.cpu_count() or 2)))

CAMELOT_LABELS = [f"{i}A" for i in range(1, 13)] + [f"{i}B" for i in range(1, 13)]
KEY_NAMES = [
    "Ab minor", "Eb minor", "Bb minor", "F minor", "C minor", "G minor",
    "D minor", "A minor", "E minor", "B minor", "F# minor", "C# minor",
    "B major", "F# major", "C# major", "Ab major", "Eb major", "Bb major",
    "F major", "C major", "G major", "D major", "A major", "E major",
]

OUT_DIR.mkdir(parents=True, exist_ok=True)
CACHE_DIR.mkdir(parents=True, exist_ok=True)
TMP_DIR.mkdir(parents=True, exist_ok=True)

_hf_tok_path = Path("/content/.hf_token")
if not os.environ.get("HF_TOKEN") and _hf_tok_path.is_file():
    _tok = _hf_tok_path.read_text(encoding="utf-8").strip()
    if _tok:
        os.environ["HF_TOKEN"] = _tok
        os.environ["HUGGING_FACE_HUB_TOKEN"] = _tok

random.seed(SEED)
np.random.seed(SEED)
torch.manual_seed(SEED)
if torch.cuda.is_available():
    torch.cuda.manual_seed_all(SEED)

DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")


def log(msg: str) -> None:
    print(msg, flush=True)


# ---- EXACT SONATA dsp.rs MEL FRONTEND ----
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
        fl, fc, fr = mel_points[m], mel_points[m + 1], mel_points[m + 2]
        wl = max(fc - fl, 1e-12)
        wr = max(fr - fc, 1e-12)
        enorm = 2.0 / max(fr - fl, 1e-12)
        bank[m] = (np.maximum(0.0, np.minimum((fft_freqs - fl) / wl, (fr - fft_freqs) / wr)) * enorm).astype(np.float32)
    return bank


SONATA_HANN = np.array(
    [0.5 * (1.0 - math.cos(2.0 * math.pi * i / N_FFT)) for i in range(N_FFT)],
    dtype=np.float32,
)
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


def crop_or_pad_stereo(wav: np.ndarray, target_len: int) -> np.ndarray:
    # wav: [2, N]
    if wav.shape[1] == target_len:
        return wav
    if wav.shape[1] < target_len:
        out = np.zeros((2, target_len), dtype=np.float32)
        out[:, : wav.shape[1]] = wav
        return out
    start = max(0, (wav.shape[1] - target_len) // 2)
    return wav[:, start : start + target_len]


def download_file(url: str, dst: Path, retries: int = 3) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".part")
    hf_tok = os.environ.get("HF_TOKEN", "").strip()
    use_hf_auth = bool(hf_tok) and url.startswith("https://huggingface.co/")
    for attempt in range(1, retries + 1):
        try:
            cmd = ["curl", "-fsSL", "--retry", "3"]
            run_kwargs: dict = {"timeout": 1200, "check": False}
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


def decode_stereo_center_44k(opus_path: Path, duration_sec: float) -> np.ndarray | None:
    start_sec = max(0.0, (duration_sec - CLIP_SECS) * 0.5)
    cmd = [
        "ffmpeg", "-nostdin", "-v", "error",
        "-ss", f"{start_sec:.2f}",
        "-t", f"{CLIP_SECS:.2f}",
        "-i", str(opus_path),
        "-f", "f32le",
        "-ac", "2",
        "-ar", str(SAMPLE_RATE_TEACHER),
        "-",
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, timeout=30)
    except Exception:
        return None
    if res.returncode != 0 or len(res.stdout) < 8:
        return None
    raw = np.frombuffer(res.stdout, dtype=np.float32).copy()
    if raw.size % 2 != 0:
        raw = raw[:-1]
    stereo = raw.reshape(-1, 2).T  # [2, N]
    if stereo.shape[1] < SAMPLE_RATE_TEACHER * 20 or not np.isfinite(stereo).all():
        return None
    stereo = crop_or_pad_stereo(stereo, int(CLIP_SECS * SAMPLE_RATE_TEACHER))
    if float(np.max(np.abs(stereo))) < 1e-4:
        return None
    return stereo


def compute_section_energy(mono_22k: np.ndarray, num_frames: int) -> np.ndarray:
    pad = N_FFT // 2
    padded = np.pad(mono_22k, (pad, pad), mode="constant", constant_values=0.0)
    n_avail = (padded.shape[0] - N_FFT) // HOP_LENGTH + 1
    frames = np.lib.stride_tricks.sliding_window_view(padded, N_FFT)[::HOP_LENGTH][:n_avail]
    rms = np.sqrt(np.mean(frames * frames, axis=-1) + 1e-12).astype(np.float32)
    # ~1s moving average (51 frames @ 50 fps)
    k = 51
    kernel = np.ones(k, dtype=np.float32) / k
    smooth = np.convolve(rms, kernel, mode="same")
    p95 = float(np.percentile(smooth, 95))
    if p95 < 1e-6:
        out = np.zeros_like(smooth)
    else:
        out = np.clip(smooth / p95, 0.0, 1.0)
    if out.shape[0] < num_frames:
        out = np.pad(out, (0, num_frames - out.shape[0]), mode="edge")
    return out[:num_frames].astype(np.float32)


# ---- KEY CHROMA FALLBACK (Krumhansl-Schmuckler mapped to Camelot 1A..12A, 1B..12B) ----
_KS_MAJOR = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88], dtype=np.float32)
_KS_MINOR = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17], dtype=np.float32)
# Pitch class (C=0..B=11) for Camelot 1A..12A (minor) and 1B..12B (major)
_CAMELOT_MINOR_PC = [8, 3, 10, 5, 0, 7, 2, 9, 4, 11, 6, 1]
_CAMELOT_MAJOR_PC = [11, 6, 1, 8, 3, 10, 5, 0, 7, 2, 9, 4]


def chroma_fallback_key_probs(mono_44k: np.ndarray) -> np.ndarray:
    import librosa

    chroma = librosa.feature.chroma_cqt(y=mono_44k, sr=SAMPLE_RATE_TEACHER, hop_length=2048).mean(axis=1)
    chroma = (chroma - chroma.mean()) / (chroma.std() + 1e-8)
    scores = np.zeros(24, dtype=np.float32)
    maj_n = (_KS_MAJOR - _KS_MAJOR.mean()) / _KS_MAJOR.std()
    min_n = (_KS_MINOR - _KS_MINOR.mean()) / _KS_MINOR.std()
    for i, pc in enumerate(_CAMELOT_MINOR_PC):
        scores[i] = float(np.dot(chroma, np.roll(min_n, pc)) / 12.0)
    for i, pc in enumerate(_CAMELOT_MAJOR_PC):
        scores[12 + i] = float(np.dot(chroma, np.roll(maj_n, pc)) / 12.0)
    e = np.exp((scores - scores.max()) * 8.0)
    return (e / e.sum()).astype(np.float32)


def mirex_weighted_score(pred_idx: np.ndarray, gt_idx: np.ndarray) -> tuple[float, float]:
    exact = 0.0
    weighted = 0.0
    n = len(gt_idx)
    if n == 0:
        return 0.0, 0.0
    for p, g in zip(pred_idx.tolist(), gt_idx.tolist()):
        if p == g:
            exact += 1.0
            weighted += 1.0
            continue
        tp, tg = p, g
        same_mode = (p < 12 and g < 12) or (p >= 12 and g >= 12)
        if same_mode:
            if tp >= 12:
                tp -= 12
                tg -= 12
            d = abs(tp - tg)
            if d in (1, 11):  # Fifth / adjacent Camelot wheel
                weighted += 0.5
        else:
            # Same Camelot wheel number = relative major/minor
            if (p % 12) == (g % 12):
                weighted += 0.3
            # Parallel major/minor: shifted by 3 on Camelot wheel (e.g., A minor=7A -> A major=10B)
            elif ((p % 12) - (g % 12)) % 12 in (3, 9):
                weighted += 0.2
    return exact / n, weighted / n


# ---- TEACHERS ----
class AutomixTeachers:
    def __init__(self) -> None:
        log("[TEACHER] Loading HDEMUCS_HIGH_MUSDB_PLUS...")
        bundle = torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS
        self.demucs = bundle.get_model().to(DEVICE).eval()
        self.vocal_idx = self.demucs.sources.index("vocals")
        self.resampler_22k = torchaudio.transforms.Resample(SAMPLE_RATE_TEACHER, SAMPLE_RATE_SONATA)
        self.stft_window = torch.hann_window(STFT_N_FFT, device=DEVICE)

        freqs = torch.fft.rfftfreq(STFT_N_FFT, d=1.0 / SAMPLE_RATE_TEACHER)
        self.bin_lo = int(torch.nonzero(freqs >= VOCAL_BAND_MIN_HZ, as_tuple=False)[0].item())
        self.bin_hi = int(torch.nonzero(freqs <= VOCAL_BAND_MAX_HZ, as_tuple=False)[-1].item())

        # Load MusicalKeyCNN (MIT)
        self.keynet = None
        if KEYNET_DIR.is_dir():
            ckpt = KEYNET_DIR / "checkpoints" / "keynet.pt"
            if ckpt.is_file():
                try:
                    prev_cwd = os.getcwd()
                    sys.path.insert(0, str(KEYNET_DIR))
                    os.chdir(str(KEYNET_DIR))
                    try:
                        from model import KeyNet

                        m = KeyNet(num_classes=24, in_channels=1, Nf=20).to(DEVICE)
                        try:
                            sd = torch.load(str(ckpt), map_location=DEVICE, weights_only=True)
                        except Exception:
                            sd = torch.load(str(ckpt), map_location=DEVICE, weights_only=False)
                        m.load_state_dict(sd)
                        m.eval()
                        self.keynet = m
                        log("[TEACHER] MusicalKeyCNN (MIT, 24 Camelot keys) OK!")
                    finally:
                        os.chdir(prev_cwd)
                except Exception as e:
                    log(f"[WARN] MusicalKeyCNN failed ({e}); using chroma template fallback.")
        if self.keynet is None:
            log("[WARN] KeyNet unavailable; using Krumhansl-Schmuckler CQT chroma fallback.")

    def compute_vocal_envelope_gpu(self, mix_st: torch.Tensor, voc_st: torch.Tensor) -> np.ndarray:
        # mix_st, voc_st: [B, 2, N] on DEVICE
        B = mix_st.shape[0]
        mix_mag = torch.stft(
            mix_st.reshape(B * 2, -1), n_fft=STFT_N_FFT, hop_length=STFT_HOP,
            window=self.stft_window, center=True, return_complex=True,
        ).abs()[:, self.bin_lo : self.bin_hi + 1, :]
        voc_mag = torch.stft(
            voc_st.reshape(B * 2, -1), n_fft=STFT_N_FFT, hop_length=STFT_HOP,
            window=self.stft_window, center=True, return_complex=True,
        ).abs()[:, self.bin_lo : self.bin_hi + 1, :]
        mix_e = (mix_mag * mix_mag).reshape(B, 2, -1, mix_mag.shape[-1]).sum(dim=(1, 2))
        voc_e = (voc_mag * voc_mag).reshape(B, 2, -1, voc_mag.shape[-1]).sum(dim=(1, 2))
        ratio = torch.sqrt(voc_e / torch.clamp(mix_e, min=1e-12)).clamp(0.0, 1.0)  # [B, T_stft]
        # Interpolate cleanly to exact CLIP_FRAMES (50 fps)
        ratio_50 = F.interpolate(ratio.unsqueeze(1), size=CLIP_FRAMES, mode="linear", align_corners=False).squeeze(1)
        return ratio_50.cpu().numpy().astype(np.float32)

    def predict_key_probs(self, mono_44k: np.ndarray) -> np.ndarray:
        if self.keynet is None:
            return chroma_fallback_key_probs(mono_44k)
        import librosa

        try:
            cqt = librosa.cqt(mono_44k, sr=SAMPLE_RATE_TEACHER, hop_length=8820, n_bins=105, bins_per_octave=24, fmin=65)
            spec = np.log1p(np.abs(cqt))[:, :-2]
            t = torch.from_numpy(spec.astype(np.float32)).unsqueeze(0).unsqueeze(0).to(DEVICE)
            with torch.no_grad():
                logits = self.keynet(t)
                probs = torch.softmax(logits, dim=-1)[0].cpu().numpy().astype(np.float32)
            if np.isfinite(probs).all() and abs(float(probs.sum()) - 1.0) < 0.05:
                return probs
        except Exception:
            pass
        return chroma_fallback_key_probs(mono_44k)

    def extract_batch(self, stereos_44k: list[np.ndarray]) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
        # Returns (mels [B, 1500, 128], vocals [B, 1500], energies [B, 1500], key_probs [B, 24])
        mels, energies, keys = [], [], []
        for st in stereos_44k:
            mono_44 = st.mean(axis=0)
            mono_22 = self.resampler_22k(torch.from_numpy(mono_44)).numpy()
            target_len = int(CLIP_SECS * SAMPLE_RATE_SONATA)
            if mono_22.shape[0] < target_len:
                mono_22 = np.pad(mono_22, (0, target_len - mono_22.shape[0]))
            else:
                mono_22 = mono_22[:target_len]
            mel = compute_sonata_mel(mono_22)
            if mel.shape[0] < CLIP_FRAMES:
                mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)))
            mels.append(mel[:CLIP_FRAMES].astype(np.float16))
            energies.append(compute_section_energy(mono_22, CLIP_FRAMES))
            keys.append(self.predict_key_probs(mono_44))

        vocal_envs = []
        for start in range(0, len(stereos_44k), DEMUCS_BATCH_SIZE):
            sub = np.stack(stereos_44k[start : start + DEMUCS_BATCH_SIZE], axis=0)
            x = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                sources = self.demucs(x)  # [B, 4, 2, N]
            voc = sources[:, self.vocal_idx].float()
            env = self.compute_vocal_envelope_gpu(x.float(), voc)
            vocal_envs.append(env)

        return (
            np.stack(mels, axis=0),
            np.concatenate(vocal_envs, axis=0).astype(np.float16),
            np.stack(energies, axis=0).astype(np.float16),
            np.stack(keys, axis=0).astype(np.float32),
        )

    def release(self) -> None:
        del self.demucs
        if self.keynet is not None:
            del self.keynet
        torch.cuda.empty_cache()


def extract_jamendo_split(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_tracks: int,
    max_per_artist: int,
    teachers: AutomixTeachers,
    pool: ThreadPoolExecutor,
) -> Path:
    out_path = CACHE_DIR / f"automix_{split_name}_{target_tracks}_v2.npz"
    if out_path.exists():
        log(f"[CACHE] {out_path} exists.")
        return out_path

    tsv_path = TMP_DIR / tsv_name
    download_file(f"{HF_JAMENDO}/raw/main/{tsv_name}", tsv_path)
    meta = {}
    with open(tsv_path, "r", encoding="utf-8") as f:
        for row in csv.DictReader(f, delimiter="\t"):
            try:
                tid = int(row["id"])
                dur = float(row["durationInSec"])
                aid = int(row["artist_id"])
            except Exception:
                continue
            if dur >= 32.0:
                meta[tid] = (dur, aid)

    rng = random.Random(SEED + (101 if split_name == "train" else 202))
    shard_ids = list(range(shard_pool))
    rng.shuffle(shard_ids)

    all_mels, all_voc, all_eng, all_key = [], [], [], []
    artist_counts: Counter[int] = Counter()
    total = 0
    t0 = time.time()

    for idx, shard_id in enumerate(shard_ids, start=1):
        if total >= target_tracks:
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
            log(f"[WARN] Shard {tar_subdir}/{shard_id}.tar failed: {e}")
            tar_path.unlink(missing_ok=True)
            shutil.rmtree(ext_dir, ignore_errors=True)
            continue

        opus_files = list(ext_dir.rglob("*.opus"))
        rng.shuffle(opus_files)
        jobs = []
        for p in opus_files:
            if total + len(jobs) >= target_tracks:
                break
            try:
                tid = int(p.stem)
            except ValueError:
                continue
            info = meta.get(tid)
            if info is None:
                continue
            dur, aid = info
            if artist_counts[aid] >= max_per_artist:
                continue
            artist_counts[aid] += 1
            jobs.append((p, dur))

        decoded = [w for w in pool.map(lambda it: decode_stereo_center_44k(it[0], it[1]), jobs) if w is not None]
        added = 0
        for s in range(0, len(decoded), 16):
            batch = decoded[s : s + 16]
            mels, vocs, engs, keys = teachers.extract_batch(batch)
            all_mels.append(mels)
            all_voc.append(vocs)
            all_eng.append(engs)
            all_key.append(keys)
            added += len(batch)
            total += len(batch)

        shutil.rmtree(ext_dir, ignore_errors=True)
        log(
            f"[Automix/{split_name}] shard #{idx} ({shard_id}.tar) +{added} "
            f"| total={total}/{target_tracks} | artists={len(artist_counts)} "
            f"| {time.time()-t_s:.1f}s | elapsed={(time.time()-t0)/60:.1f}m"
        )

    assert total > 0, f"No tracks extracted for {split_name}"
    np.savez(
        out_path,
        mels=np.concatenate(all_mels, axis=0),
        vocals=np.concatenate(all_voc, axis=0),
        energies=np.concatenate(all_eng, axis=0),
        key_probs=np.concatenate(all_key, axis=0),
    )
    log(f"[SAVED] {out_path} ({total} tracks, {out_path.stat().st_size / 1e6:.1f} MB)")
    return out_path


# ---- STUDENT MODEL (~1.2-1.6M params, dynamic T, opset-17 universal) ----
class DWConvTCNBlock(nn.Module):
    def __init__(self, channels: int, dilation: int, dropout: float = 0.1):
        super().__init__()
        self.net = nn.Sequential(
            nn.Conv1d(channels, channels, kernel_size=3, padding=dilation, dilation=dilation, groups=channels, bias=False),
            nn.BatchNorm1d(channels),
            nn.Hardswish(),
            nn.Conv1d(channels, channels, kernel_size=1, bias=False),
            nn.BatchNorm1d(channels),
            nn.Dropout(dropout),
        )
        self.act = nn.Hardswish()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.act(x + self.net(x))


class SonataAutomixV2Model(nn.Module):
    def __init__(self, tcn_channels: int = 192):
        super().__init__()
        self.input_norm = nn.BatchNorm2d(1)
        # Collapse frequency 128 -> 64 -> 32 -> 16 -> 8 -> 4 -> 1 while preserving exact time T!
        ch_seq = [(1, 32), (32, 64), (64, 96), (96, 128), (128, 160), (160, tcn_channels)]
        blocks = []
        for idx, (cin, cout) in enumerate(ch_seq):
            stride = (4, 1) if idx == len(ch_seq) - 1 else (2, 1)
            pad = (1, 1)
            blocks.append(
                nn.Sequential(
                    nn.Conv2d(cin, cout, kernel_size=(3, 3), stride=stride, padding=pad, bias=False),
                    nn.BatchNorm2d(cout),
                    nn.Hardswish(),
                )
            )
        self.freq_encoder = nn.Sequential(*blocks)
        self.tcn = nn.Sequential(
            *[DWConvTCNBlock(tcn_channels, dilation=d, dropout=0.10) for d in (1, 2, 4, 8, 16)]
        )
        self.head_vocal = nn.Conv1d(tcn_channels, 1, kernel_size=1)
        self.head_energy = nn.Conv1d(tcn_channels, 1, kernel_size=1)
        self.head_key = nn.Sequential(
            nn.Linear(tcn_channels * 2, 192),
            nn.Hardswish(),
            nn.Dropout(0.20),
            nn.Linear(192, 24),
        )

    def forward(self, mel: torch.Tensor):
        # mel: [B, T, 128] -> [B, 1, 128, T]
        x = mel.transpose(1, 2).unsqueeze(1)
        x = self.input_norm(x)
        f = self.freq_encoder(x)          # [B, C, 1, T]
        h = f.mean(dim=2)                 # [B, C, T] (safe even if F'=1)
        h = self.tcn(h)                   # [B, C, T]
        vocal = torch.sigmoid(self.head_vocal(h).squeeze(1))    # [B, T]
        energy = torch.sigmoid(self.head_energy(h).squeeze(1))  # [B, T]
        pooled = torch.cat([h.mean(dim=2), h.max(dim=2).values], dim=1)
        camelot = torch.softmax(self.head_key(pooled), dim=-1)  # [B, 24]
        return vocal, energy, camelot


def main() -> None:
    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | vCPUs={os.cpu_count()} | workers={DECODE_WORKERS}")
    log(f"Config Sonata Cadence v1: train={TRAIN_TARGET}, val={VAL_TARGET}, epochs={EPOCHS}, bs={BATCH_SIZE}, max_mb={MAX_MODEL_MB}")

    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_SONATA), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_sonata_mel(_sine)
    log(f"Mel check shape={_mel_check.shape} min={_mel_check.min():.4f} max={_mel_check.max():.4f} mean={_mel_check.mean():.4f}")

    tr_cache = CACHE_DIR / f"automix_train_{TRAIN_TARGET}_v2.npz"
    va_cache = CACHE_DIR / f"automix_validation_{VAL_TARGET}_v2.npz"
    key_teacher_name = "a1ex90/MusicalKeyCNN (MIT)"
    if not (tr_cache.exists() and va_cache.exists()):
        teachers = AutomixTeachers()
        if teachers.keynet is None:
            key_teacher_name = "Krumhansl-Schmuckler CQT chroma fallback"
        with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
            tr_cache = extract_jamendo_split("train", "train", "train.tsv", SHARDS_TRAIN_POOL, TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teachers, pool)
            va_cache = extract_jamendo_split("validation", "val", "valid.tsv", SHARDS_VAL_POOL, VAL_TARGET, MAX_PER_ARTIST_VAL, teachers, pool)
        teachers.release()
    else:
        log("[CACHE] Automix v2 caches ready; skipping teacher extraction.")

    tr = np.load(tr_cache)
    va = np.load(va_cache)
    log(f"Loaded train={tr['mels'].shape[0]}, val={va['mels'].shape[0]}")
    key_conf_tr = tr["key_probs"].max(axis=1)
    log(f"Train vocal mean={float(tr['vocals'].mean()):.3f} | key conf>=0.40: {float((key_conf_tr>=KEY_CONF_THRESH).mean()):.3f}")

    class AutomixDataset(torch.utils.data.Dataset):
        def __init__(self, d, train: bool = False):
            self.mels = d["mels"]
            self.vocals = d["vocals"]
            self.energies = d["energies"]
            self.key_probs = d["key_probs"]
            self.train = train

        def __len__(self):
            return self.mels.shape[0]

        def __getitem__(self, idx):
            mel = torch.from_numpy(self.mels[idx].astype(np.float32))
            voc = torch.from_numpy(self.vocals[idx].astype(np.float32))
            eng = torch.from_numpy(self.energies[idx].astype(np.float32))
            kp = torch.from_numpy(self.key_probs[idx].astype(np.float32))
            if self.train:
                if random.random() < 0.5:
                    mel = torch.clamp(mel + random.uniform(-0.15, 0.15), min=0.0)
                if random.random() < 0.4:
                    f = random.randint(4, 14)
                    f0 = random.randint(0, N_MELS - f)
                    mel[:, f0 : f0 + f] = 0.0
                if random.random() < 0.3:
                    mel = torch.clamp(mel + 0.02 * torch.randn_like(mel), min=0.0)
            return mel, voc, eng, kp

    train_loader = torch.utils.data.DataLoader(
        AutomixDataset(tr, train=True), batch_size=BATCH_SIZE, shuffle=True, num_workers=2, pin_memory=True, drop_last=True
    )
    val_loader = torch.utils.data.DataLoader(
        AutomixDataset(va, train=False), batch_size=BATCH_SIZE, shuffle=False, num_workers=2, pin_memory=True
    )

    model = SonataAutomixV2Model(tcn_channels=192).to(DEVICE)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student SonataAutomixV2Model: {n_params/1e6:.3f}M params (~FP32: {n_params*4/1e6:.2f} MB, ~FP16: {n_params*2/1e6:.2f} MB, ~INT8: {n_params/1e6:.2f} MB)")

    with torch.no_grad():
        for T in [400, CLIP_FRAMES]:
            v, e, k = model(torch.zeros(1, T, N_MELS, device=DEVICE))
            assert v.shape == (1, T) and e.shape == (1, T) and k.shape == (1, 24), (v.shape, e.shape, k.shape)

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=2e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=EPOCHS, eta_min=1e-5)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda"))

    best_score = -1e9
    best_ckpt = OUT_DIR / "sonata_cadence_v1_best.pt"
    history = []

    def eval_epoch():
        model.eval()
        vp_l, vt_l, ep_l, et_l, kp_l, kt_l = [], [], [], [], [], []
        with torch.no_grad():
            for mel, voc_t, eng_t, key_t in val_loader:
                mel = mel.to(DEVICE)
                with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                    vp, ep, kp = model(mel)
                vp_l.append(vp.float().cpu().numpy())
                vt_l.append(voc_t.numpy())
                ep_l.append(ep.float().cpu().numpy())
                et_l.append(eng_t.numpy())
                kp_l.append(kp.float().cpu().numpy())
                kt_l.append(key_t.numpy())
        vp = np.concatenate(vp_l, axis=0)
        vt = np.concatenate(vt_l, axis=0)
        ep = np.concatenate(ep_l, axis=0)
        et = np.concatenate(et_l, axis=0)
        kp = np.concatenate(kp_l, axis=0)
        kt = np.concatenate(kt_l, axis=0)

        voc_mae = float(np.abs(vp - vt).mean())
        eng_mae = float(np.abs(ep - et).mean())
        vf_p, vf_t = vp.reshape(-1), vt.reshape(-1)
        voc_r = float(np.corrcoef(vf_p, vf_t)[0, 1]) if vf_p.std() > 1e-6 and vf_t.std() > 1e-6 else 0.0
        tp = ((vf_p >= 0.25) & (vf_t >= 0.25)).sum()
        fp = ((vf_p >= 0.25) & (vf_t < 0.25)).sum()
        fn = ((vf_p < 0.25) & (vf_t >= 0.25)).sum()
        voc_f1 = float((2 * tp) / max(1, 2 * tp + fp + fn))

        hc_mask = kt.max(axis=1) >= KEY_CONF_THRESH
        if hc_mask.sum() >= 10:
            k_top1, k_mirex = mirex_weighted_score(kp[hc_mask].argmax(axis=1), kt[hc_mask].argmax(axis=1))
        else:
            k_top1, k_mirex = mirex_weighted_score(kp.argmax(axis=1), kt.argmax(axis=1))

        comp = voc_r + voc_f1 + 0.8 * k_mirex - 1.5 * eng_mae
        return voc_mae, voc_r, voc_f1, eng_mae, k_top1, k_mirex, comp

    t_train = time.time()
    for epoch in range(1, EPOCHS + 1):
        model.train()
        ep_loss = 0.0
        for mel, voc_t, eng_t, key_t in train_loader:
            mel, voc_t, eng_t, key_t = mel.to(DEVICE), voc_t.to(DEVICE), eng_t.to(DEVICE), key_t.to(DEVICE)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                voc_p, eng_p, key_p = model(mel)
            with torch.amp.autocast("cuda", enabled=False):
                vp, vt = voc_p.float(), voc_t.float()
                ep, et = eng_p.float(), eng_t.float()
                kp, kt = key_p.float(), key_t.float()
                loss_voc = F.mse_loss(vp, vt) + 0.5 * F.binary_cross_entropy(vp.clamp(1e-4, 1.0 - 1e-4), vt)
                loss_eng = F.mse_loss(ep, et)
                conf = kt.max(dim=1).values
                w_key = (conf >= KEY_CONF_THRESH).float()
                ce_per = -(kt * torch.log(kp.clamp(min=1e-6))).sum(dim=1)
                loss_key = (ce_per * w_key).sum() / w_key.sum().clamp(min=1.0)
                loss = 2.0 * loss_voc + 1.0 * loss_eng + 0.25 * loss_key
            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            scaler.step(optimizer)
            scaler.update()
            ep_loss += float(loss.item())

        scheduler.step()
        v_mae, v_r, v_f1, e_mae, k_t1, k_mir, comp = eval_epoch()
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "loss": round(ep_loss, 4),
            "vocal_mae": round(v_mae, 4),
            "vocal_pearson_r": round(v_r, 4),
            "vocal_f1_025": round(v_f1, 4),
            "energy_mae": round(e_mae, 4),
            "key_top1": round(k_t1, 4),
            "key_mirex_weighted": round(k_mir, 4),
        }
        history.append(row)
        marker = ""
        if comp > best_score:
            best_score = comp
            torch.save(model.state_dict(), best_ckpt)
            marker = " *BEST*"
        log(
            f"Ep {epoch:02d}/{EPOCHS} | loss={ep_loss:.4f} | v_r={v_r:.3f} v_f1={v_f1:.3f} v_mae={v_mae:.3f} "
            f"| e_mae={e_mae:.3f} | k_top1={k_t1:.3f} k_mirex={k_mir:.3f}{marker}"
        )

    log(f"Training completed in {(time.time()-t_train)/60:.2f}m.")
    with open(OUT_DIR / "train_history_cadence_v1.json", "w") as f:
        json.dump(history, f, indent=2)

    # ---- ONNX EXPORT & BENCHMARK ----
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model.load_state_dict(torch.load(best_ckpt, map_location="cpu", weights_only=True))
    model = model.to("cpu").eval()

    fp32_onnx = OUT_DIR / "sonata_cadence_v1_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_cadence_v1_fp16.onnx"
    q8_onnx = OUT_DIR / "sonata_cadence_v1_q8.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_cadence_v1_q8_matmul.onnx"

    dummy_mel = torch.randn(1, CLIP_FRAMES, N_MELS, dtype=torch.float32)
    export_kwargs = dict(
        input_names=["mel"],
        output_names=["vocal_activity", "section_energy", "camelot_probs"],
        dynamic_axes={
            "mel": {1: "frames"},
            "vocal_activity": {1: "frames"},
            "section_energy": {1: "frames"},
        },
        opset_version=17,
        do_constant_folding=True,
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(model, dummy_mel, str(fp32_onnx), **export_kwargs)
    onnx.checker.check_model(onnx.load(str(fp32_onnx)))

    try:
        from onnxruntime.transformers.float16 import convert_float_to_float16

        onnx.save(convert_float_to_float16(onnx.load(str(fp32_onnx)), keep_io_types=True), str(fp16_onnx))
    except Exception as e:
        log(f"[WARN] FP16 conversion skipped: {e}")

    quantize_dynamic(str(fp32_onnx), str(q8_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["Conv", "MatMul", "Gemm"])
    quantize_dynamic(str(fp32_onnx), str(q8_mm_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"])

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def bench_variant(path: Path, ref_v=None, ref_e=None, ref_k=None):
        if not path.exists():
            return None
        mb = path.stat().st_size / (1024 * 1024)
        s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
        x_np = va["mels"][0:1].astype(np.float32)
        for _ in range(3):
            s.run(None, {"mel": x_np})
        t0 = time.perf_counter()
        runs = 15
        for _ in range(runs):
            s.run(None, {"mel": x_np})
        ms = (time.perf_counter() - t0) * 1000.0 / runs
        info = {"file": path.name, "size_mb": round(mb, 3), "size_bytes": int(path.stat().st_size), "cpu_2t_ms": round(ms, 1)}
        if ref_v is not None:
            vd, ed, kd = [], [], []
            for i in range(min(40, va["mels"].shape[0])):
                xi = va["mels"][i : i + 1].astype(np.float32)
                vp, ep, kp = s.run(None, {"mel": xi})
                vd.append(float(np.abs(vp - ref_v[i]).mean()))
                ed.append(float(np.abs(ep - ref_e[i]).mean()))
                kd.append(float(np.abs(kp - ref_k[i]).mean()))
            info["vocal_mae_vs_fp32"] = round(float(np.mean(vd)), 5)
            info["energy_mae_vs_fp32"] = round(float(np.mean(ed)), 5)
            info["key_mae_vs_fp32"] = round(float(np.mean(kd)), 5)
        log(f"[BENCH] {info}")
        return info

    sess_fp32 = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])
    ref_v, ref_e, ref_k = [], [], []
    for i in range(min(40, va["mels"].shape[0])):
        vp, ep, kp = sess_fp32.run(None, {"mel": va["mels"][i : i + 1].astype(np.float32)})
        ref_v.append(vp)
        ref_e.append(ep)
        ref_k.append(kp)

    variants = {}
    for key, p in [("fp32", fp32_onnx), ("fp16", fp16_onnx), ("q8", q8_onnx), ("q8_matmul", q8_mm_onnx)]:
        try:
            res = bench_variant(p, ref_v if key != "fp32" else None, ref_e, ref_k)
            if res:
                variants[key] = res
        except Exception as e:
            log(f"[WARN] Benchmark failed for {key}: {e}")

    preferred = [k for k in ("fp16", "q8_matmul", "q8", "fp32") if k in variants and variants[k]["size_mb"] <= MAX_MODEL_MB]
    recommended = preferred[0] if preferred else min(variants, key=lambda k: variants[k]["size_mb"])
    rec_path = OUT_DIR / variants[recommended]["file"]
    sha256_rec = hashlib.sha256(rec_path.read_bytes()).hexdigest()

    sess_rec = ort.InferenceSession(str(rec_path), sess_opts, providers=["CPUExecutionProvider"])
    sv, se, sk = sess_rec.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})
    best_row = max(history, key=lambda r: r["vocal_pearson_r"] + r["vocal_f1_025"] + 0.8 * r["key_mirex_weighted"] - 1.5 * r["energy_mae"])

    manifest = {
        "model_name": "Sonata Cadence",
        "model_version": 1,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "architecture": "SonataCadenceV1 (FreqConv2D + Dilated DW-TCN 192ch)",
        "teachers": ["torchaudio HDEMUCS_HIGH_MUSDB_PLUS", key_teacher_name],
        "dataset": "rkstgr/mtg-jamendo (CC / Apache-2.0)",
        "license_note": "Open-source / non-commercial (trained on CC music datasets)",
        "train_tracks": int(tr["mels"].shape[0]),
        "val_tracks": int(va["mels"].shape[0]),
        "variants": variants,
        "input": {"name": "mel", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES, "fps": 50.0},
        "outputs": {
            "vocal_activity": {"dtype": "float32", "shape": [1, "frames"], "range": [0.0, 1.0]},
            "section_energy": {"dtype": "float32", "shape": [1, "frames"], "range": [0.0, 1.0]},
            "camelot_probs": {"dtype": "float32", "shape": [1, 24], "camelot_labels": CAMELOT_LABELS, "key_names": KEY_NAMES},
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
    with open(OUT_DIR / "sonata_cadence_v1_manifest.json", "w") as f:
        json.dump(manifest, f, indent=2)

    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "test_audio_note": "440Hz sine 30s amp=0.25 -> compute_beat_this_mel",
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "sine_vocal_activity_first_32": [round(float(v), 6) for v in sv[0, :32]],
        "sine_section_energy_first_32": [round(float(v), 6) for v in se[0, :32]],
        "sine_camelot_probs": [round(float(v), 6) for v in sk[0]],
    }
    with open(OUT_DIR / "sonata_cadence_v1_parity.json", "w") as f:
        json.dump(parity, f, indent=2)

    log(f"=== CADENCE V1 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
