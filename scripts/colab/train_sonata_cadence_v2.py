#!/usr/bin/env python3
"""Headless Colab training script for Sonata Cadence v2 (<= 6.0 MB FP16 ONNX).

Predicts from Sonata's exact `dsp.rs` 22050 Hz 128-bin Slaney log-Mel (`50 fps`):
  0. vocal_activity:  float32 [1, T]    (HDEMUCS 150..4500 Hz vocal-to-mix RMS ratio)
  1. section_energy:  float32 [1, T]    (K-weighted BS.1770 relative energy contour)
  2. camelot_probs:   float32 [1, 24]   (Camelot wheel 1A..12A, 1B..12B key distribution)
  3. beat_logits:     float32 [1, T]    (50 fps beat activation logits)
  4. downbeat_logits: float32 [1, T]    (50 fps downbeat activation logits)
  5. tempo_probs:     float32 [1, 181]  (Global BPM distribution 40..=220 BPM)
  6. loudness_lufs:   float32 [1, T]    (ITU-R BS.1770-4 causal K-weighted 1s LUFS [-70..0])

Teachers (Colab GPU only):
  - CPJKU beat_this (final0, MIT)
  - torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS
  - a1ex90/MusicalKeyCNN (MIT keynet.pt, Camelot 24-class key teacher)
  - ITU-R BS.1770-4 causal K-weighting filter (verified vs pyloudnorm)

CLI flags:
  --preflight   Run ~30s self-test on all 4 teachers, model, ONNX export, dynamic T, and URLs.
"""

from __future__ import annotations

import argparse
import ast
import copy
import csv
import gc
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
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_cadence_v2"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path(os.environ.get("SONATA_TMP_DIR", "/content/tmp_cadence_v2"))
KEYNET_DIR = Path(os.environ.get("SONATA_KEYNET_DIR", "/content/MusicalKeyCNN"))

MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "6.0"))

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
TRAIN_CROP_FRAMES = int(os.environ.get("SONATA_CROP_FRAMES", "1200"))  # 24s random crop
VOCAL_BAND_MIN_HZ = 150.0
VOCAL_BAND_MAX_HZ = 4500.0
STFT_N_FFT = 4096
STFT_HOP = 1024
FPS = float(SAMPLE_RATE_SONATA) / float(HOP_LENGTH)  # 50.0

BPM_MIN = 40
BPM_MAX = 220
BPM_CLASSES = BPM_MAX - BPM_MIN + 1  # 181

JAMENDO_TRAIN_TARGET = int(os.environ.get("SONATA_JAMENDO_TRAIN", "6000"))
JAMENDO_VAL_TARGET = int(os.environ.get("SONATA_JAMENDO_VAL", "600"))
FMA_TRAIN_TARGET = int(os.environ.get("SONATA_FMA_TRAIN", "4000"))
FMA_VAL_TARGET = int(os.environ.get("SONATA_FMA_VAL", "400"))
JAMENDO_FALLBACK_TRAIN = int(os.environ.get("SONATA_JAMENDO_FALLBACK_TRAIN", "9000"))
JAMENDO_FALLBACK_VAL = int(os.environ.get("SONATA_JAMENDO_FALLBACK_VAL", "900"))
USE_FMA = os.environ.get("SONATA_USE_FMA", "1") == "1"

MAX_PER_ARTIST_TRAIN = 6
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22
CHUNK_SAVE_SIZE = 500

DEMUCS_BATCH_SIZE = int(os.environ.get("SONATA_DEMUCS_BS", "8"))
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "50"))
WARMUP_EPOCHS = 3
BATCH_SIZE = int(os.environ.get("SONATA_BS", "32"))
LR = float(os.environ.get("SONATA_LR", "1.5e-3"))
WEIGHT_DECAY = float(os.environ.get("SONATA_WD", "3e-4"))
EMA_DECAY = float(os.environ.get("SONATA_EMA_DECAY", "0.995"))
KEY_CONF_THRESH = 0.40
TEMPO_CONF_THRESH = 0.35
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
FMA_META_URL = "https://os.unil.cloud.switch.ch/fma/fma_metadata.zip"
FMA_MED_URL = "https://os.unil.cloud.switch.ch/fma/fma_medium.zip"
DECODE_WORKERS = min(10, max(2, (os.cpu_count() or 2)))

CAMELOT_LABELS = [f"{i}A" for i in range(1, 13)] + [f"{i}B" for i in range(1, 13)]
KEY_NAMES = [
    "Ab minor", "Eb minor", "Bb minor", "F minor", "C minor", "G minor",
    "D minor", "A minor", "E minor", "B minor", "F# minor", "C# minor",
    "B major", "F# major", "C# major", "Ab major", "Eb major", "Bb major",
    "F major", "C major", "G major", "D major", "A major", "E major",
]

BOOST_TAGS = {
    "metal", "heavymetal", "punk", "punkrock", "hiphop", "rap", "trap",
    "chillout", "lofi", "downtempo", "lounge", "ambient", "world", "oriental",
    "ethnic", "latin", "reggaeton", "jazz", "blues", "soul", "rnb", "funk",
    "classical", "folk", "country", "indie", "soundtrack", "pop",
    "edm", "house", "techno", "trance", "dnb", "drumandbass", "dance",
}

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
    ts = time.strftime("%H:%M:%S")
    print(f"[{ts}] {msg}", flush=True)


def _gpu_supports_bf16() -> bool:
    if DEVICE.type != "cuda":
        return False
    try:
        major, _minor = torch.cuda.get_device_capability(0)
        return major >= 8 and torch.cuda.is_bf16_supported()
    except Exception:
        return False


AMP_DTYPE = torch.bfloat16 if _gpu_supports_bf16() else torch.float16
USE_GRAD_SCALER = DEVICE.type == "cuda" and AMP_DTYPE == torch.float16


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
        bank[m] = (
            np.maximum(0.0, np.minimum((fft_freqs - fl) / wl, (fr - fft_freqs) / wr)) * enorm
        ).astype(np.float32)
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


def crop_or_pad_stereo(wav: np.ndarray, target_len: int) -> np.ndarray:
    if wav.shape[1] == target_len:
        return wav
    if wav.shape[1] < target_len:
        out = np.zeros((2, target_len), dtype=np.float32)
        out[:, : wav.shape[1]] = wav
        return out
    start = max(0, (wav.shape[1] - target_len) // 2)
    return wav[:, start : start + target_len]


def download_file(url: str, dst: Path, retries: int = 3, timeout_sec: int = 2400) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        return
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_suffix(dst.suffix + ".part")
    hf_tok = os.environ.get("HF_TOKEN", "").strip()
    use_hf_auth = bool(hf_tok) and url.startswith("https://huggingface.co/")
    for attempt in range(1, retries + 1):
        try:
            cmd = ["curl", "-fsSL", "--retry", "3", "--connect-timeout", "30"]
            run_kwargs: dict = {"timeout": timeout_sec, "check": False}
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


def decode_stereo_window_44k(
    audio_path: Path,
    duration_sec: float | None,
    rng_seed: int,
    allow_edge_windows: bool = True,
) -> np.ndarray | None:
    start_sec = 0.0
    if duration_sec is not None and duration_sec > CLIP_SECS + 1.0:
        if allow_edge_windows and duration_sec >= 75.0:
            u = random.Random(rng_seed).random()
            if u < 0.175:
                start_sec = 0.0
            elif u < 0.35:
                start_sec = max(0.0, duration_sec - CLIP_SECS)
            else:
                start_sec = max(0.0, (duration_sec - CLIP_SECS) * 0.5)
        else:
            start_sec = max(0.0, (duration_sec - CLIP_SECS) * 0.5)

    cmd = ["ffmpeg", "-nostdin", "-v", "error"]
    if start_sec > 0.01:
        cmd += ["-ss", f"{start_sec:.2f}"]
    cmd += [
        "-t", f"{CLIP_SECS:.2f}",
        "-i", str(audio_path),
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
    if stereo.shape[1] < SAMPLE_RATE_TEACHER * 18 or not np.isfinite(stereo).all():
        return None
    stereo = crop_or_pad_stereo(stereo, int(round(CLIP_SECS * SAMPLE_RATE_TEACHER)))
    if float(np.max(np.abs(stereo))) < 1e-4:
        return None
    return stereo


# ---- ITU-R BS.1770-4 CAUSAL K-WEIGHTING (44100 Hz) ----
def design_k_weighting_sos(fs: int = SAMPLE_RATE_TEACHER) -> np.ndarray:
    # Stage 1: High-shelf filter (bilinear transform of analog prototype)
    f0_shelf = 1681.974450955533
    g_shelf = 3.999843853973347
    q_shelf = 0.7071752369554196
    w0 = 2.0 * math.pi * f0_shelf / fs
    a_lin = 10.0 ** (g_shelf / 40.0)
    alpha = math.sin(w0) / (2.0 * q_shelf)
    cos_w0 = math.cos(w0)
    sqrt_a = math.sqrt(a_lin)
    b0 = a_lin * ((a_lin + 1.0) + (a_lin - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha)
    b1 = -2.0 * a_lin * ((a_lin - 1.0) + (a_lin + 1.0) * cos_w0)
    b2 = a_lin * ((a_lin + 1.0) + (a_lin - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha)
    a0 = (a_lin + 1.0) - (a_lin - 1.0) * cos_w0 + 2.0 * sqrt_a * alpha
    a1 = 2.0 * ((a_lin - 1.0) - (a_lin + 1.0) * cos_w0)
    a2 = (a_lin + 1.0) - (a_lin - 1.0) * cos_w0 - 2.0 * sqrt_a * alpha
    shelf = np.array([[b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0]], dtype=np.float64)

    # Stage 2: RLB high-pass filter
    f0_hp = 38.13547087602444
    q_hp = 0.5003270373238773
    w0_h = 2.0 * math.pi * f0_hp / fs
    alpha_h = math.sin(w0_h) / (2.0 * q_hp)
    cos_h = math.cos(w0_h)
    b0_h = (1.0 + cos_h) * 0.5
    b1_h = -(1.0 + cos_h)
    b2_h = (1.0 + cos_h) * 0.5
    a0_h = 1.0 + alpha_h
    a1_h = -2.0 * cos_h
    a2_h = 1.0 - alpha_h
    hp = np.array([[b0_h / a0_h, b1_h / a0_h, b2_h / a0_h, 1.0, a1_h / a0_h, a2_h / a0_h]], dtype=np.float64)
    return np.vstack([shelf, hp])


K_WEIGHT_SOS_44K = design_k_weighting_sos(SAMPLE_RATE_TEACHER)


def compute_bs1770_lufs_and_energy(stereo_44k: np.ndarray, num_frames: int = CLIP_FRAMES) -> tuple[np.ndarray, np.ndarray]:
    """Causal BS.1770-4 K-weighted 1.0s sliding LUFS and relative section energy at 50 fps."""
    from scipy import signal

    y_l = signal.sosfilt(K_WEIGHT_SOS_44K, stereo_44k[0].astype(np.float64))
    y_r = signal.sosfilt(K_WEIGHT_SOS_44K, stereo_44k[1].astype(np.float64))
    power = y_l * y_l + y_r * y_r  # BS.1770 stereo sum (G_L = G_R = 1.0)
    n_samples = power.shape[0]
    cs = np.empty(n_samples + 1, dtype=np.float64)
    cs[0] = 0.0
    np.cumsum(power, out=cs[1:])

    step = SAMPLE_RATE_TEACHER // 50  # 882 samples @ 44100 Hz = 20 ms
    half_win = SAMPLE_RATE_TEACHER // 2  # ±0.5s => 1.0s window
    centers = np.arange(num_frames, dtype=np.int64) * step + (step // 2)
    los = np.clip(centers - half_win, 0, n_samples)
    his = np.clip(centers + half_win, 0, n_samples)
    denom = np.maximum(his - los, 1).astype(np.float64)
    mean_p = (cs[his] - cs[los]) / denom
    lufs = np.clip(-0.691 + 10.0 * np.log10(np.maximum(mean_p, 1e-10)), -70.0, 0.0).astype(np.float32)

    p95 = float(np.percentile(lufs, 95))
    if p95 <= -65.0:
        energy = np.zeros(num_frames, dtype=np.float32)
    else:
        energy = np.clip((lufs - (p95 - 30.0)) / 30.0, 0.0, 1.0).astype(np.float32)
    return lufs, energy


# ---- KEY CHROMA FALLBACK ----
_KS_MAJOR = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88], dtype=np.float32)
_KS_MINOR = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17], dtype=np.float32)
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
        same_mode = (p < 12 and g < 12) or (p >= 12 and g >= 12)
        if same_mode:
            tp, tg = (p - 12, g - 12) if p >= 12 else (p, g)
            if abs(tp - tg) in (1, 11):
                weighted += 0.5
        else:
            if (p % 12) == (g % 12):
                weighted += 0.3
            elif ((p % 12) - (g % 12)) % 12 in (3, 9):
                weighted += 0.2
    return exact / n, weighted / n


# ---- BEAT / DOWNBEAT PEAK DECODING & METRICS ----
def _sigmoid_np(x: np.ndarray) -> np.ndarray:
    x = np.clip(x.astype(np.float64), -30.0, 30.0)
    return (1.0 / (1.0 + np.exp(-x))).astype(np.float32)


def align_1d_logits(arr: np.ndarray, target_len: int = CLIP_FRAMES, pad_val: float = -10.0) -> np.ndarray:
    arr = np.asarray(arr, dtype=np.float32).reshape(-1)
    if arr.shape[0] == target_len:
        return arr
    if arr.shape[0] > target_len:
        return arr[:target_len]
    out = np.full(target_len, pad_val, dtype=np.float32)
    out[: arr.shape[0]] = arr
    return out


def pick_peaks(
    probs: np.ndarray,
    threshold: float = 0.5,
    radius_frames: int = 3,
    min_spacing_secs: float = 0.25,
    fps: float = FPS,
) -> tuple[list[int], list[float]]:
    candidates: list[tuple[int, float]] = []
    n = probs.shape[0]
    for i in range(n):
        p = float(probs[i])
        if not math.isfinite(p) or p < threshold:
            continue
        lo = max(0, i - radius_frames)
        hi = min(n - 1, i + radius_frames)
        ok = True
        for j in range(lo, hi + 1):
            if j == i:
                continue
            other = float(probs[j])
            if (j < i and p <= other) or (j > i and p < other):
                ok = False
                break
        if ok:
            candidates.append((i, p))
    candidates.sort(key=lambda it: (-it[1], it[0]))
    min_sep = min_spacing_secs * fps
    chosen: list[tuple[int, float]] = []
    for idx, prob in candidates:
        if all(abs(idx - prev_i) >= min_sep for prev_i, _ in chosen):
            chosen.append((idx, prob))
    chosen.sort(key=lambda it: it[0])
    return [i for i, _ in chosen], [p for _, p in chosen]


def decode_beats_and_bpm(
    beat_logits: np.ndarray,
    downbeat_logits: np.ndarray,
    fps: float = FPS,
) -> tuple[np.ndarray, np.ndarray, float, float]:
    b_probs = _sigmoid_np(beat_logits)
    d_probs = _sigmoid_np(downbeat_logits)
    b_idx, b_scores = pick_peaks(b_probs, threshold=0.5, radius_frames=3, min_spacing_secs=0.25, fps=fps)
    d_idx, _d_scores = pick_peaks(d_probs, threshold=0.5, radius_frames=4, min_spacing_secs=0.45, fps=fps)

    b_mask = np.zeros(beat_logits.shape[0], dtype=np.float32)
    for i in b_idx:
        b_mask[i] = 1.0
    d_mask = np.zeros(downbeat_logits.shape[0], dtype=np.float32)
    for i in d_idx:
        d_mask[i] = 1.0

    bpm = 120.0
    conf = 0.0
    if len(b_idx) >= 4:
        times = np.array(b_idx, dtype=np.float64) / fps
        ibis = np.diff(times)
        valid = ibis[(ibis >= 60.0 / BPM_MAX) & (ibis <= 60.0 / BPM_MIN)]
        if valid.size >= 3:
            med_ibi = float(np.median(valid))
            raw_bpm = 60.0 / med_ibi
            bpm = float(np.clip(raw_bpm, BPM_MIN, BPM_MAX))
            q75, q25 = np.percentile(valid, [75, 25])
            iqr = float(q75 - q25)
            consistency = float(np.clip(1.0 - (iqr / max(med_ibi, 1e-6)), 0.0, 1.0))
            mean_prob = float(np.mean(b_scores)) if b_scores else 0.0
            count_factor = float(min(1.0, len(b_idx) / 10.0))
            conf = float(np.clip(consistency * mean_prob * count_factor, 0.0, 1.0))
    return b_mask, d_mask, bpm, conf


def event_f1_tolerance(pred_frames: list[int], gt_frames: list[int], tol_frames: int = 4) -> tuple[int, int, int]:
    """Greedy bipartite matching within ±tol_frames (±70ms ≈ 3.5 frames @ 50 fps)."""
    if not pred_frames and not gt_frames:
        return 0, 0, 0
    if not pred_frames:
        return 0, 0, len(gt_frames)
    if not gt_frames:
        return 0, len(pred_frames), 0
    pairs: list[tuple[int, int, int]] = []
    for pi, p in enumerate(pred_frames):
        for gi, g in enumerate(gt_frames):
            d = abs(p - g)
            if d <= tol_frames:
                pairs.append((d, pi, gi))
    pairs.sort()
    used_p: set[int] = set()
    used_g: set[int] = set()
    tp = 0
    for _d, pi, gi in pairs:
        if pi not in used_p and gi not in used_g:
            used_p.add(pi)
            used_g.add(gi)
            tp += 1
    fp = len(pred_frames) - tp
    fn = len(gt_frames) - tp
    return tp, fp, fn


def octave_folded_bpm_hit(pred_bpm: float, gt_bpm: float, rel_tol: float = 0.02) -> bool:
    if not (math.isfinite(pred_bpm) and math.isfinite(gt_bpm) and pred_bpm > 0 and gt_bpm > 0):
        return False
    for factor in (0.5, 1.0, 2.0):
        if abs(pred_bpm * factor - gt_bpm) / gt_bpm <= rel_tol:
            return True
    return False


# ---- TEACHERS ----
def find_keynet_checkpoint(keynet_dir: Path) -> Path | None:
    if not keynet_dir.is_dir():
        return None
    for candidate in (keynet_dir / "checkpoints" / "keynet.pt", keynet_dir / "keynet.pt"):
        if candidate.is_file():
            return candidate
    hits = sorted(keynet_dir.rglob("keynet.pt"))
    return hits[0] if hits else None


def find_keynet_model_py(keynet_dir: Path, ckpt: Path) -> Path | None:
    for d in (keynet_dir, ckpt.parent, ckpt.parent.parent):
        mp = d / "model.py"
        if mp.is_file():
            return mp
    hits = sorted(keynet_dir.rglob("model.py"))
    return hits[0] if hits else None


class CadenceV2Teachers:
    def __init__(self, require_keynet: bool = False) -> None:
        log("[TEACHER] Loading CPJKU beat_this (final0)...")
        from beat_this.inference import Audio2Frames

        self.beat_model = Audio2Frames(checkpoint_path="final0", device=str(DEVICE))
        log("[TEACHER] beat_this (final0) OK!")

        log("[TEACHER] Loading HDEMUCS_HIGH_MUSDB_PLUS...")
        bundle = torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS
        self.demucs = bundle.get_model().to(DEVICE).eval()
        self.vocal_idx = self.demucs.sources.index("vocals")
        self.resampler_22k = torchaudio.transforms.Resample(SAMPLE_RATE_TEACHER, SAMPLE_RATE_SONATA)
        self.stft_window = torch.hann_window(STFT_N_FFT, device=DEVICE)

        freqs = torch.fft.rfftfreq(STFT_N_FFT, d=1.0 / SAMPLE_RATE_TEACHER)
        self.bin_lo = int(torch.nonzero(freqs >= VOCAL_BAND_MIN_HZ, as_tuple=False)[0].item())
        self.bin_hi = int(torch.nonzero(freqs <= VOCAL_BAND_MAX_HZ, as_tuple=False)[-1].item())

        self.keynet = None
        self.key_teacher_name = "Krumhansl-Schmuckler CQT chroma fallback"
        ckpt = find_keynet_checkpoint(KEYNET_DIR)
        if ckpt is not None:
            model_py = find_keynet_model_py(KEYNET_DIR, ckpt)
            if model_py is not None:
                try:
                    prev_cwd = os.getcwd()
                    sys.path.insert(0, str(model_py.parent))
                    os.chdir(str(model_py.parent))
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
                        self.key_teacher_name = f"a1ex90/MusicalKeyCNN (MIT, {ckpt.name})"
                        log(f"[TEACHER] MusicalKeyCNN OK ({ckpt})")
                    finally:
                        os.chdir(prev_cwd)
                except Exception as e:
                    log(f"[WARN] MusicalKeyCNN failed ({e}); chroma fallback active.")
        if self.keynet is None and require_keynet:
            raise RuntimeError(f"MusicalKeyCNN keynet.pt not loaded from {KEYNET_DIR}")
        if self.keynet is None:
            log("[WARN] KeyNet unavailable; using Krumhansl-Schmuckler CQT chroma fallback.")

    def compute_vocal_envelope_gpu(self, mix_st: torch.Tensor, voc_st: torch.Tensor) -> np.ndarray:
        bsz = mix_st.shape[0]
        mix_mag = torch.stft(
            mix_st.reshape(bsz * 2, -1), n_fft=STFT_N_FFT, hop_length=STFT_HOP,
            window=self.stft_window, center=True, return_complex=True,
        ).abs()[:, self.bin_lo : self.bin_hi + 1, :]
        voc_mag = torch.stft(
            voc_st.reshape(bsz * 2, -1), n_fft=STFT_N_FFT, hop_length=STFT_HOP,
            window=self.stft_window, center=True, return_complex=True,
        ).abs()[:, self.bin_lo : self.bin_hi + 1, :]
        mix_e = (mix_mag * mix_mag).reshape(bsz, 2, -1, mix_mag.shape[-1]).sum(dim=(1, 2))
        voc_e = (voc_mag * voc_mag).reshape(bsz, 2, -1, voc_mag.shape[-1]).sum(dim=(1, 2))
        ratio = torch.sqrt(voc_e / torch.clamp(mix_e, min=1e-12)).clamp(0.0, 1.0)
        ratio_50 = F.interpolate(
            ratio.unsqueeze(1), size=CLIP_FRAMES, mode="linear", align_corners=False
        ).squeeze(1)
        return ratio_50.cpu().numpy().astype(np.float32)

    def predict_key_probs(self, mono_44k: np.ndarray) -> np.ndarray:
        if self.keynet is None:
            return chroma_fallback_key_probs(mono_44k)
        import librosa

        try:
            cqt = librosa.cqt(
                mono_44k, sr=SAMPLE_RATE_TEACHER, hop_length=8820, n_bins=105, bins_per_octave=24, fmin=65
            )
            spec = np.log1p(np.abs(cqt))[:, :-2]
            t = torch.from_numpy(spec.astype(np.float32)).unsqueeze(0).unsqueeze(0).to(DEVICE)
            with torch.no_grad():
                probs = torch.softmax(self.keynet(t), dim=-1)[0].cpu().numpy().astype(np.float32)
            if np.isfinite(probs).all() and abs(float(probs.sum()) - 1.0) < 0.05:
                return probs
        except Exception:
            pass
        return chroma_fallback_key_probs(mono_44k)

    def predict_beat_logits(self, mono_22k: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        with torch.no_grad():
            b_log, d_log = self.beat_model(mono_22k, SAMPLE_RATE_SONATA)
        if isinstance(b_log, torch.Tensor):
            b_log = b_log.detach().float().cpu().numpy()
        if isinstance(d_log, torch.Tensor):
            d_log = d_log.detach().float().cpu().numpy()
        b_log = align_1d_logits(b_log, CLIP_FRAMES, pad_val=-10.0)
        d_log = align_1d_logits(d_log, CLIP_FRAMES, pad_val=-10.0)
        return b_log, d_log

    def extract_batch(self, stereos_44k: list[np.ndarray]) -> dict[str, np.ndarray]:
        mels, energies, lufss, keys = [], [], [], []
        b_logits_l, d_logits_l, b_tgts_l, d_tgts_l = [], [], [], []
        tp_bpms, tp_confs = [], []
        target_len_22k = int(round(CLIP_SECS * SAMPLE_RATE_SONATA))

        for st in stereos_44k:
            mono_44 = st.mean(axis=0)
            mono_22 = self.resampler_22k(torch.from_numpy(mono_44)).numpy().astype(np.float32)
            if mono_22.shape[0] < target_len_22k:
                mono_22 = np.pad(mono_22, (0, target_len_22k - mono_22.shape[0]))
            else:
                mono_22 = mono_22[:target_len_22k]
            mel = compute_sonata_mel(mono_22)
            if mel.shape[0] < CLIP_FRAMES:
                mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)))
            mels.append(mel[:CLIP_FRAMES].astype(np.float16))

            lufs, eng = compute_bs1770_lufs_and_energy(st, CLIP_FRAMES)
            lufss.append(lufs.astype(np.float16))
            energies.append(eng.astype(np.float16))
            keys.append(self.predict_key_probs(mono_44))

            b_log, d_log = self.predict_beat_logits(mono_22)
            b_mask, d_mask, bpm, conf = decode_beats_and_bpm(b_log, d_log, FPS)
            b_logits_l.append(np.clip(b_log, -20.0, 20.0).astype(np.float16))
            d_logits_l.append(np.clip(d_log, -20.0, 20.0).astype(np.float16))
            b_tgts_l.append(b_mask.astype(np.uint8))
            d_tgts_l.append(d_mask.astype(np.uint8))
            tp_bpms.append(bpm)
            tp_confs.append(conf)

        vocal_envs = []
        for start in range(0, len(stereos_44k), DEMUCS_BATCH_SIZE):
            sub = np.stack(stereos_44k[start : start + DEMUCS_BATCH_SIZE], axis=0)
            x = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                sources = self.demucs(x)
            voc = sources[:, self.vocal_idx].float()
            env = self.compute_vocal_envelope_gpu(x.float(), voc)
            vocal_envs.append(env)

        return {
            "mels": np.stack(mels, axis=0),
            "vocals": np.concatenate(vocal_envs, axis=0).astype(np.float16),
            "energies": np.stack(energies, axis=0),
            "lufs": np.stack(lufss, axis=0),
            "key_probs": np.stack(keys, axis=0).astype(np.float32),
            "beat_logits": np.stack(b_logits_l, axis=0),
            "downbeat_logits": np.stack(d_logits_l, axis=0),
            "beat_targets": np.stack(b_tgts_l, axis=0),
            "downbeat_targets": np.stack(d_tgts_l, axis=0),
            "tempo_bpm": np.array(tp_bpms, dtype=np.float32),
            "tempo_conf": np.array(tp_confs, dtype=np.float32),
        }

    def release(self) -> None:
        del self.demucs, self.beat_model
        if self.keynet is not None:
            del self.keynet
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()


# ---- CHUNKED RESUMABLE CACHE HELPERS ----
STORE_KEYS = (
    "mels", "vocals", "energies", "lufs", "key_probs",
    "beat_logits", "downbeat_logits", "beat_targets", "downbeat_targets",
    "tempo_bpm", "tempo_conf",
)


def new_store() -> dict[str, list]:
    return {k: [] for k in STORE_KEYS}


def append_batch_to_store(store: dict[str, list], batch: dict[str, np.ndarray]) -> None:
    for k in STORE_KEYS:
        store[k].append(batch[k])


def store_len(store: dict[str, list]) -> int:
    return sum(arr.shape[0] for arr in store["mels"])


def flush_chunk(store: dict[str, list], split: str, source: str, chunk_idx: int) -> int:
    n = store_len(store)
    if n == 0:
        return 0
    out_path = CACHE_DIR / f"chunk_{split}_{source}_{chunk_idx:03d}.npz"
    tmp_path = out_path.with_name(f"{out_path.stem}.tmp.npz")
    arrays = {k: np.concatenate(store[k], axis=0) for k in STORE_KEYS}
    with open(tmp_path, "wb") as f:
        np.savez(f, **arrays)
    tmp_path.replace(out_path)
    log(f"[CHUNK] Saved {out_path.name} ({n} tracks, {out_path.stat().st_size / 1e6:.1f} MB)")
    for k in STORE_KEYS:
        store[k].clear()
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


def extract_jamendo_split(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_tracks: int,
    max_per_artist: int,
    teachers: CadenceV2Teachers,
    pool: ThreadPoolExecutor,
) -> int:
    done_flag = CACHE_DIR / f"{split_name}_jamendo_done.json"
    chunk_idx, total = existing_chunk_count(split_name, "jamendo")
    if done_flag.exists() and total >= min(target_tracks, 100):
        info = json.loads(done_flag.read_text(encoding="utf-8"))
        if info.get("target", 0) >= target_tracks:
            log(f"[CACHE] Jamendo/{split_name} done ({total} tracks, target={target_tracks}).")
            return total

    tsv_path = TMP_DIR / tsv_name
    download_file(f"{HF_JAMENDO}/raw/main/{tsv_name}", tsv_path)
    meta: dict[int, tuple[float, int, list[str]]] = {}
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
            tags = (
                parse_tag_list(row.get("moods", ""))
                + parse_tag_list(row.get("genres", ""))
                + parse_tag_list(row.get("instruments", ""))
            )
            meta[tid] = (dur, aid, tags)
            if chunk < shard_pool:
                ntags = {norm_tag(t) for t in tags}
                chunk_score[chunk] += 1 + 2 * len(ntags & BOOST_TAGS)

    rng = random.Random(SEED + (101 if split_name == "train" else 202))
    shard_ids = list(range(shard_pool))
    shard_ids.sort(key=lambda c: chunk_score[c] + rng.uniform(0, 40), reverse=True)

    # Skip shards already consumed heuristically when resuming partial runs
    skip_shards = chunk_idx * 4
    store = new_store()
    artist_counts: Counter[int] = Counter()
    t0 = time.time()

    for idx, shard_id in enumerate(shard_ids, start=1):
        if idx <= skip_shards and total < target_tracks:
            continue
        if total + store_len(store) >= target_tracks:
            break
        tar_path = TMP_DIR / f"{tar_subdir}_{shard_id}.tar"
        ext_dir = TMP_DIR / f"ext_{tar_subdir}_{shard_id}"
        t_s = time.time()
        try:
            download_file(f"{HF_JAMENDO}/resolve/main/data/{tar_subdir}/{shard_id}.tar", tar_path, timeout_sec=600)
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
        jobs: list[tuple[Path, float, int]] = []
        remaining = target_tracks - (total + store_len(store))
        for p in opus_files:
            if len(jobs) >= remaining:
                break
            try:
                tid = int(p.stem)
            except ValueError:
                continue
            info = meta.get(tid)
            if info is None:
                continue
            dur, aid, _tags = info
            if artist_counts[aid] >= max_per_artist:
                continue
            artist_counts[aid] += 1
            jobs.append((p, dur, SEED + tid))

        decoded = [
            w for w in pool.map(lambda it: decode_stereo_window_44k(it[0], it[1], it[2], True), jobs) if w is not None
        ]
        added = 0
        for s in range(0, len(decoded), 16):
            batch_wavs = decoded[s : s + 16]
            out = teachers.extract_batch(batch_wavs)
            append_batch_to_store(store, out)
            added += len(batch_wavs)

        shutil.rmtree(ext_dir, ignore_errors=True)
        if store_len(store) >= CHUNK_SAVE_SIZE:
            total += flush_chunk(store, split_name, "jamendo", chunk_idx)
            chunk_idx += 1

        cur_total = total + store_len(store)
        log(
            f"[Jamendo/{split_name}] shard #{idx} ({shard_id}.tar) +{added} "
            f"| total={cur_total}/{target_tracks} | artists={len(artist_counts)} "
            f"| {time.time() - t_s:.1f}s | elapsed={(time.time() - t0) / 60:.1f}m"
        )

    total += flush_chunk(store, split_name, "jamendo", chunk_idx)
    done_flag.write_text(json.dumps({"target": target_tracks, "total": total}), encoding="utf-8")
    return total


def parse_fma_tracks_csv(csv_path: Path) -> dict[int, tuple[str, str, str]]:
    result: dict[int, tuple[str, str, str]] = {}
    with open(csv_path, "r", encoding="utf-8", errors="ignore") as f:
        reader = csv.reader(f)
        h0 = next(reader)
        h1 = next(reader)
        _h2 = next(reader)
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
            genre_top = row[col_genre_top].strip()
            if not genre_top:
                continue
            result[tid] = (f"fma:{row[col_artist].strip()}", row[col_split].strip(), genre_top)
    return result


def extract_fma(
    train_target: int,
    val_target: int,
    teachers: CadenceV2Teachers,
    pool: ThreadPoolExecutor,
) -> tuple[int, int]:
    tr_done = CACHE_DIR / "train_fma_done.json"
    va_done = CACHE_DIR / "val_fma_done.json"
    tr_chunks, tr_total = existing_chunk_count("train", "fma")
    va_chunks, va_total = existing_chunk_count("val", "fma")
    if tr_done.exists() and va_done.exists():
        log(f"[CACHE] FMA done (train={tr_total}, val={va_total}).")
        return tr_total, va_total

    free_gb = shutil.disk_usage(str(TMP_DIR)).free / (1024 ** 3)
    if free_gb < 35.0:
        raise RuntimeError(f"Insufficient disk space for FMA Medium: {free_gb:.1f} GB free (< 35 GB)")

    meta_zip = TMP_DIR / "fma_metadata.zip"
    med_zip = TMP_DIR / "fma_medium.zip"
    tracks_csv = TMP_DIR / "fma_metadata" / "tracks.csv"
    if not tracks_csv.exists():
        log("[FMA] Downloading fma_metadata.zip (342 MB)...")
        download_file(FMA_META_URL, meta_zip, retries=2, timeout_sec=600)
        with zipfile.ZipFile(meta_zip, "r") as zf:
            zf.extract("fma_metadata/tracks.csv", TMP_DIR)
        meta_zip.unlink(missing_ok=True)

    meta = parse_fma_tracks_csv(tracks_csv)
    log(f"[FMA] Parsed {len(meta)} small/medium tracks from tracks.csv")

    rng = random.Random(SEED + 77)
    by_split_genre: dict[tuple[str, str], list[tuple[int, str]]] = defaultdict(list)
    for tid, (akey, split, genre_top) in meta.items():
        s = "train" if split in ("training", "train") else "val"
        by_split_genre[(s, genre_top)].append((tid, akey))

    def select_balanced(split_key: str, target: int, max_per_artist: int) -> dict[int, str]:
        genres = sorted({g for (s, g) in by_split_genre if s == split_key})
        for g in genres:
            rng.shuffle(by_split_genre[(split_key, g)])
        selected: dict[int, str] = {}
        artist_counts: Counter[str] = Counter()
        ptrs = {g: 0 for g in genres}
        while len(selected) < target:
            progressed = False
            for g in genres:
                if len(selected) >= target:
                    break
                lst = by_split_genre[(split_key, g)]
                while ptrs[g] < len(lst):
                    tid, akey = lst[ptrs[g]]
                    ptrs[g] += 1
                    if artist_counts[akey] < max_per_artist:
                        artist_counts[akey] += 1
                        selected[tid] = akey
                        progressed = True
                        break
            if not progressed:
                break
        log(f"[FMA/{split_key}] Selected {len(selected)} balanced tracks across {len(genres)} genres")
        return selected

    tr_sel = select_balanced("train", train_target, MAX_PER_ARTIST_TRAIN)
    va_sel = select_balanced("val", val_target, MAX_PER_ARTIST_VAL)
    all_needed = set(tr_sel.keys()) | set(va_sel.keys())

    log("[FMA] Downloading fma_medium.zip (22 GB)...")
    t_dl = time.time()
    download_file(FMA_MED_URL, med_zip, retries=2, timeout_sec=1800)
    log(f"[FMA] Downloaded in {(time.time() - t_dl) / 60:.1f}m")

    ext_dir = TMP_DIR / "fma_sel"
    shutil.rmtree(ext_dir, ignore_errors=True)
    ext_dir.mkdir(parents=True, exist_ok=True)
    tr_items: list[tuple[Path, int]] = []
    va_items: list[tuple[Path, int]] = []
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
            if tid in tr_sel:
                tr_items.append((out_file, SEED + tid))
            elif tid in va_sel:
                va_items.append((out_file, SEED + tid))
    med_zip.unlink(missing_ok=True)
    log(f"[FMA] Extracted {len(tr_items)} train + {len(va_items)} val MP3s; removed zip.")

    def run_fma_split(split_name: str, items: list[tuple[Path, int]], c_idx: int, cur_total: int, flag: Path) -> int:
        if flag.exists():
            return cur_total
        store = new_store()
        t0 = time.time()
        start_offset = c_idx * CHUNK_SAVE_SIZE
        for pos in range(start_offset, len(items), 128):
            sub = items[pos : pos + 128]
            decoded = [
                w for w in pool.map(lambda it: decode_stereo_window_44k(it[0], None, it[1], False), sub) if w is not None
            ]
            for s in range(0, len(decoded), 16):
                batch_wavs = decoded[s : s + 16]
                append_batch_to_store(store, teachers.extract_batch(batch_wavs))
            if store_len(store) >= CHUNK_SAVE_SIZE:
                cur_total += flush_chunk(store, split_name, "fma", c_idx)
                c_idx += 1
            log(
                f"[FMA/{split_name}] total={cur_total + store_len(store)}/{len(items)} "
                f"| elapsed={(time.time() - t0) / 60:.1f}m"
            )
        cur_total += flush_chunk(store, split_name, "fma", c_idx)
        flag.write_text(json.dumps({"total": cur_total}), encoding="utf-8")
        return cur_total

    tr_total = run_fma_split("train", tr_items, tr_chunks, tr_total, tr_done)
    va_total = run_fma_split("val", va_items, va_chunks, va_total, va_done)
    shutil.rmtree(ext_dir, ignore_errors=True)
    return tr_total, va_total


def load_split_chunks(split: str) -> dict[str, np.ndarray]:
    paths = sorted(CACHE_DIR.glob(f"chunk_{split}_*.npz"))
    assert paths, f"No cache chunks found for split={split}"
    log(f"[LOAD] Loading {len(paths)} chunks for {split}...")
    loaded = {k: [] for k in STORE_KEYS}
    for p in paths:
        with np.load(p) as d:
            for k in STORE_KEYS:
                loaded[k].append(d[k])
    out = {k: np.concatenate(loaded[k], axis=0) for k in STORE_KEYS}
    log(f"[LOAD] {split}: {out['mels'].shape[0]} tracks ready.")
    return out


# ---- STUDENT MODEL: SonataCadenceV2Model (~2.5M params, dynamic T, opset-17 universal) ----
class DWConvTCNBlock(nn.Module):
    def __init__(self, channels: int, kernel_size: int = 5, dilation: int = 1, dropout: float = 0.1):
        super().__init__()
        pad = ((kernel_size - 1) // 2) * dilation
        self.net = nn.Sequential(
            nn.Conv1d(
                channels, channels, kernel_size=kernel_size, padding=pad,
                dilation=dilation, groups=channels, bias=False,
            ),
            nn.BatchNorm1d(channels),
            nn.Hardswish(),
            nn.Conv1d(channels, channels, kernel_size=1, bias=False),
            nn.BatchNorm1d(channels),
            nn.Dropout(dropout),
        )
        self.act = nn.Hardswish()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.act(x + self.net(x))


class SimpleSelfAttention(nn.Module):
    """Opset-17 pure matmul/softmax self-attention (no SDPA / MHA fused ops)."""

    def __init__(self, dim: int, n_heads: int = 4, dropout: float = 0.1):
        super().__init__()
        assert dim % n_heads == 0
        self.n_heads = n_heads
        self.head_dim = dim // n_heads
        self.scale = self.head_dim ** -0.5
        self.qkv = nn.Linear(dim, dim * 3, bias=True)
        self.attn_drop = nn.Dropout(dropout)
        self.proj = nn.Linear(dim, dim, bias=True)
        self.proj_drop = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        bsz, n_tok, dim = x.shape
        qkv = self.qkv(x).reshape(bsz, n_tok, 3, self.n_heads, self.head_dim).permute(2, 0, 3, 1, 4)
        q, k, v = qkv[0], qkv[1], qkv[2]
        attn = torch.matmul(q, k.transpose(-2, -1)) * self.scale
        attn = torch.softmax(attn, dim=-1)
        attn = self.attn_drop(attn)
        out = torch.matmul(attn, v).transpose(1, 2).reshape(bsz, n_tok, dim)
        return self.proj_drop(self.proj(out))


class PreNormTransformerBlock(nn.Module):
    def __init__(self, d_model: int = 192, n_heads: int = 4, dim_ff: int = 384, dropout: float = 0.1):
        super().__init__()
        self.norm1 = nn.LayerNorm(d_model)
        self.attn = SimpleSelfAttention(d_model, n_heads=n_heads, dropout=dropout)
        self.norm2 = nn.LayerNorm(d_model)
        self.ff = nn.Sequential(
            nn.Linear(d_model, dim_ff),
            nn.Hardswish(),
            nn.Dropout(dropout),
            nn.Linear(dim_ff, d_model),
            nn.Dropout(dropout),
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + self.attn(self.norm1(x))
        x = x + self.ff(self.norm2(x))
        return x


class AttentionPool1d(nn.Module):
    def __init__(self, channels: int):
        super().__init__()
        self.score = nn.Conv1d(channels, 1, kernel_size=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, C, T]
        w = torch.softmax(self.score(x), dim=-1)  # [B, 1, T]
        return (x * w).sum(dim=-1)  # [B, C]


class RawMelLoudnessBranch(nn.Module):
    """Consumes un-normalized, un-masked log-Mel so absolute dB calibration stays intact."""

    def __init__(self, n_mels: int = N_MELS, out_ch: int = 32):
        super().__init__()
        self.net = nn.Sequential(
            nn.Conv1d(n_mels, out_ch, kernel_size=1, bias=True),
            nn.Hardswish(),
            nn.Conv1d(out_ch, out_ch, kernel_size=25, padding=12, groups=out_ch, bias=True),
            nn.Hardswish(),
            nn.Conv1d(out_ch, out_ch, kernel_size=1, bias=True),
            nn.Hardswish(),
        )

    def forward(self, raw_mel: torch.Tensor) -> torch.Tensor:
        return self.net(raw_mel.transpose(1, 2))  # [B, out_ch, T]


class SonataCadenceV2Model(nn.Module):
    def __init__(self, tcn_channels: int = 192):
        super().__init__()
        c = tcn_channels
        self.lufs_branch = RawMelLoudnessBranch(N_MELS, 32)
        self.input_norm = nn.BatchNorm2d(2)

        def conv_stage(cin: int, cout: int, stride_f: int) -> nn.Module:
            return nn.Sequential(
                nn.Conv2d(cin, cout, kernel_size=(3, 3), stride=(stride_f, 1), padding=(1, 1), bias=False),
                nn.BatchNorm2d(cout),
                nn.Hardswish(),
            )

        # Collapse frequency 128 -> 64 -> 32 -> 16 (tap harm_feat) -> 8 -> 4 -> 1
        self.freq_low = nn.Sequential(
            conv_stage(2, 32, 2),
            conv_stage(32, 64, 2),
            conv_stage(64, 96, 2),
        )
        self.harm_reduce = nn.Sequential(
            nn.Conv2d(96, 16, kernel_size=1, bias=False),
            nn.BatchNorm2d(16),
            nn.Hardswish(),
        )
        self.freq_high = nn.Sequential(
            conv_stage(96, 128, 2),
            conv_stage(128, 160, 2),
            conv_stage(160, c, 4),
        )

        # 50 fps local TCN
        self.local_tcn = nn.Sequential(
            *[DWConvTCNBlock(c, kernel_size=5, dilation=d, dropout=0.10) for d in (1, 2, 4)]
        )

        # 4x temporal downsample (50 fps -> 12.5 fps), dynamic-length safe
        self.down_pool = nn.AvgPool1d(kernel_size=4, stride=4, ceil_mode=True)
        self.down_conv = nn.Sequential(
            nn.Conv1d(c, c, kernel_size=3, padding=1, bias=False),
            nn.BatchNorm1d(c),
            nn.Hardswish(),
        )

        # 12.5 fps multi-scale dilated TCN + 3 Pre-Norm Transformer blocks
        self.low_tcn = nn.Sequential(
            *[DWConvTCNBlock(c, kernel_size=5, dilation=d, dropout=0.10) for d in (1, 2, 4, 8)]
        )
        self.transformers = nn.ModuleList(
            [PreNormTransformerBlock(d_model=c, n_heads=4, dim_ff=384, dropout=0.10) for _ in range(3)]
        )
        self.low_norm = nn.LayerNorm(c)

        # Skip fusion back at 50 fps
        self.fuse = nn.Sequential(
            nn.Conv1d(c * 2, c, kernel_size=1, bias=False),
            nn.BatchNorm1d(c),
            nn.Hardswish(),
        )
        self.refine_tcn = nn.Sequential(
            *[DWConvTCNBlock(c, kernel_size=3, dilation=d, dropout=0.05) for d in (1, 2)]
        )

        # Pooling modules
        self.key_pool = AttentionPool1d(c)
        self.tempo_pool = AttentionPool1d(c)

        # 7 output heads
        self.head_vocal = nn.Conv1d(c, 1, kernel_size=1)
        self.head_energy = nn.Conv1d(c, 1, kernel_size=1)
        self.head_key = nn.Sequential(
            nn.Linear(c * 2 + 16 * 16, 192),
            nn.Hardswish(),
            nn.Dropout(0.20),
            nn.Linear(192, 24),
        )
        self.head_beat = nn.Conv1d(c, 1, kernel_size=1)
        self.head_downbeat = nn.Conv1d(c + 1, 1, kernel_size=1)
        self.head_tempo = nn.Sequential(
            nn.Linear(c * 3, 192),
            nn.Hardswish(),
            nn.Dropout(0.20),
            nn.Linear(192, BPM_CLASSES),
        )
        self.head_lufs = nn.Sequential(
            nn.Conv1d(c + 32, 64, kernel_size=1, bias=True),
            nn.Hardswish(),
            nn.Conv1d(64, 1, kernel_size=1, bias=True),
        )

    def forward_with_split(self, clean_mel: torch.Tensor, enc_mel: torch.Tensor):
        # clean_mel, enc_mel: [B, T, 128]
        t_len = enc_mel.shape[1]
        lufs_base = self.lufs_branch(clean_mel)  # [B, 32, T]

        mel_t = enc_mel.transpose(1, 2)  # [B, 128, T]
        zero_col = torch.zeros_like(mel_t[:, :, :1])
        delta = torch.cat([zero_col, mel_t[:, :, 1:] - mel_t[:, :, :-1]], dim=2)
        x = torch.stack([mel_t, delta], dim=1)  # [B, 2, 128, T]
        x = self.input_norm(x)

        f_low = self.freq_low(x)  # [B, 96, 16, T]
        harm = self.harm_reduce(f_low).mean(dim=3).flatten(1)  # [B, 256]
        h_freq = self.freq_high(f_low).mean(dim=2)  # [B, C, T]

        h_hi = self.local_tcn(h_freq)  # [B, C, T]
        h_lo = self.down_conv(self.down_pool(h_hi))  # [B, C, T/4]
        h_lo = self.low_tcn(h_lo)

        seq = h_lo.transpose(1, 2)  # [B, T/4, C]
        for blk in self.transformers:
            seq = blk(seq)
        h_lo = self.low_norm(seq).transpose(1, 2)  # [B, C, T/4]

        h_up = F.interpolate(h_lo, size=t_len, mode="linear", align_corners=False)
        h_out = self.refine_tcn(self.fuse(torch.cat([h_hi, h_up], dim=1)))  # [B, C, T]

        vocal_activity = torch.sigmoid(self.head_vocal(h_out).squeeze(1))
        section_energy = torch.sigmoid(self.head_energy(h_out).squeeze(1))

        key_feat = torch.cat([self.key_pool(h_lo), h_lo.mean(dim=-1), harm], dim=1)
        camelot_probs = torch.softmax(self.head_key(key_feat), dim=-1)

        beat_logits = self.head_beat(h_out).squeeze(1)
        beat_prob = torch.sigmoid(beat_logits).unsqueeze(1)
        downbeat_logits = self.head_downbeat(torch.cat([h_out, beat_prob], dim=1)).squeeze(1)

        tempo_feat = torch.cat(
            [self.tempo_pool(h_lo), h_lo.mean(dim=-1), h_lo.max(dim=-1).values], dim=1
        )
        tempo_probs = torch.softmax(self.head_tempo(tempo_feat), dim=-1)

        loudness_lufs = torch.clamp(
            self.head_lufs(torch.cat([lufs_base, h_out], dim=1)).squeeze(1), min=-70.0, max=0.0
        )
        return (
            vocal_activity,
            section_energy,
            camelot_probs,
            beat_logits,
            downbeat_logits,
            tempo_probs,
            loudness_lufs,
        )

    def forward(self, mel: torch.Tensor):
        return self.forward_with_split(mel, mel)


# ---- LOSSES ----
def shift_tolerant_bce(
    logits: torch.Tensor, targets: torch.Tensor, tol: int = 2, pos_weight: float = 6.0
) -> torch.Tensor:
    k = 2 * tol + 1
    t_exp = targets.unsqueeze(1)
    pos_zone = F.max_pool1d(t_exp, kernel_size=k, stride=1, padding=tol)
    neg_mask = (pos_zone < 0.5).float().squeeze(1)
    max_logits = F.max_pool1d(logits.unsqueeze(1), kernel_size=k, stride=1, padding=tol).squeeze(1)
    pos_loss = (
        F.binary_cross_entropy_with_logits(max_logits, torch.ones_like(max_logits), reduction="none")
        * targets
        * pos_weight
    )
    neg_loss = (
        F.binary_cross_entropy_with_logits(logits, torch.zeros_like(logits), reduction="none") * neg_mask
    )
    denom = (targets.sum() * pos_weight + neg_mask.sum()).clamp(min=1.0)
    return (pos_loss.sum() + neg_loss.sum()) / denom


def soft_dice_loss(preds: torch.Tensor, targets: torch.Tensor, eps: float = 1e-4) -> torch.Tensor:
    num = 2.0 * (preds * targets).sum(dim=1) + eps
    den = preds.sum(dim=1) + targets.sum(dim=1) + eps
    return (1.0 - num / den).mean()


def tempo_gaussian_targets(bpms: torch.Tensor, sigma: float = 1.5) -> torch.Tensor:
    bins = torch.arange(BPM_MIN, BPM_MAX + 1, dtype=torch.float32, device=bpms.device).unsqueeze(0)
    g = torch.exp(-0.5 * ((bins - bpms.unsqueeze(1)) / sigma) ** 2)
    return g / g.sum(dim=1, keepdim=True).clamp(min=1e-8)


def compute_loss(
    outputs: tuple[torch.Tensor, ...],
    voc_t: torch.Tensor,
    eng_t: torch.Tensor,
    key_t: torch.Tensor,
    b_log_t: torch.Tensor,
    d_log_t: torch.Tensor,
    b_pk_t: torch.Tensor,
    d_pk_t: torch.Tensor,
    bpm_t: torch.Tensor,
    tconf_t: torch.Tensor,
    lufs_t: torch.Tensor,
) -> torch.Tensor:
    voc_p, eng_p, key_p, b_log_p, d_log_p, tempo_p, lufs_p = outputs
    vp, vt = voc_p.float(), voc_t.float()
    ep, et = eng_p.float(), eng_t.float()
    kp, kt = key_p.float(), key_t.float()
    bp, dp = b_log_p.float(), d_log_p.float()
    tp, lp, lt = tempo_p.float(), lufs_p.float(), lufs_t.float()

    b_soft = torch.sigmoid(b_log_t.float())
    d_soft = torch.sigmoid(d_log_t.float())
    loss_beat = 0.5 * shift_tolerant_bce(bp, b_pk_t.float(), tol=2, pos_weight=6.0) + 0.5 * (
        F.binary_cross_entropy_with_logits(bp, b_soft, pos_weight=torch.tensor(4.0, device=bp.device))
    )
    loss_db = 0.5 * shift_tolerant_bce(dp, d_pk_t.float(), tol=2, pos_weight=14.0) + 0.5 * (
        F.binary_cross_entropy_with_logits(dp, d_soft, pos_weight=torch.tensor(8.0, device=dp.device))
    )

    t_dist = tempo_gaussian_targets(bpm_t.float(), sigma=1.5)
    t_w = (tconf_t.float() >= TEMPO_CONF_THRESH).float()
    t_ce = -(t_dist * torch.log(tp.clamp(min=1e-6))).sum(dim=1)
    loss_tempo = (t_ce * t_w).sum() / t_w.sum().clamp(min=1.0)

    loss_voc = (
        F.l1_loss(vp, vt)
        + 0.7 * F.binary_cross_entropy(vp.clamp(1e-4, 1.0 - 1e-4), vt)
        + 0.5 * soft_dice_loss(vp, vt)
    )
    loss_eng = F.smooth_l1_loss(ep, et, beta=0.05)

    l_weights = torch.where(lt > -60.0, 1.0, 0.25)
    l_elem = F.smooth_l1_loss(lp, lt, beta=1.0, reduction="none") / 10.0
    loss_lufs = (l_elem * l_weights).sum() / l_weights.sum().clamp(min=1.0)

    k_conf = kt.max(dim=1).values
    k_w = (k_conf >= KEY_CONF_THRESH).float()
    k_ce = -(kt * torch.log(kp.clamp(min=1e-6))).sum(dim=1)
    loss_key = (k_ce * k_w).sum() / k_w.sum().clamp(min=1.0)

    return (
        1.5 * loss_beat
        + 1.5 * loss_db
        + 0.4 * loss_tempo
        + 2.0 * loss_voc
        + 0.8 * loss_eng
        + 1.0 * loss_lufs
        + 0.35 * loss_key
    )


# ---- ONNX EXPORT & DYNAMIC CHECK ----
OUTPUT_NAMES = [
    "vocal_activity",
    "section_energy",
    "camelot_probs",
    "beat_logits",
    "downbeat_logits",
    "tempo_probs",
    "loudness_lufs",
]


def export_onnx_fp32_and_fp16(model_cpu: nn.Module, fp32_path: Path, fp16_path: Path) -> None:
    import onnx
    from onnxruntime.transformers.float16 import convert_float_to_float16

    model_cpu.eval()
    dummy = torch.randn(1, CLIP_FRAMES, N_MELS, dtype=torch.float32)
    export_kwargs: dict = dict(
        input_names=["mel"],
        output_names=OUTPUT_NAMES,
        dynamic_axes={
            "mel": {1: "frames"},
            "vocal_activity": {1: "frames"},
            "section_energy": {1: "frames"},
            "beat_logits": {1: "frames"},
            "downbeat_logits": {1: "frames"},
            "loudness_lufs": {1: "frames"},
        },
        opset_version=17,
        do_constant_folding=True,
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(model_cpu, dummy, str(fp32_path), **export_kwargs)
    m = onnx.load(str(fp32_path))
    onnx.checker.check_model(m)
    m16 = convert_float_to_float16(m, keep_io_types=True)
    onnx.save(m16, str(fp16_path))


def verify_dynamic_shapes_ort(onnx_path: Path, lengths: tuple[int, ...] = (333, 400, 1500, 2251)) -> float:
    import onnxruntime as ort

    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(str(onnx_path), opts, providers=["CPUExecutionProvider"])
    for t_len in lengths:
        x = np.random.randn(1, t_len, N_MELS).astype(np.float32)
        outs = sess.run(None, {"mel": x})
        assert len(outs) == 7, len(outs)
        assert outs[0].shape == (1, t_len), outs[0].shape
        assert outs[1].shape == (1, t_len), outs[1].shape
        assert outs[2].shape == (1, 24), outs[2].shape
        assert outs[3].shape == (1, t_len), outs[3].shape
        assert outs[4].shape == (1, t_len), outs[4].shape
        assert outs[5].shape == (1, BPM_CLASSES), outs[5].shape
        assert outs[6].shape == (1, t_len), outs[6].shape
        assert all(np.isfinite(o).all() for o in outs), f"NaN/Inf at T={t_len}"

    x30 = np.random.randn(1, CLIP_FRAMES, N_MELS).astype(np.float32)
    for _ in range(3):
        sess.run(None, {"mel": x30})
    t0 = time.perf_counter()
    for _ in range(10):
        sess.run(None, {"mel": x30})
    return (time.perf_counter() - t0) * 1000.0 / 10.0


# ---- PREFLIGHT ----
def run_preflight() -> None:
    log("=== CADENCE V2 PREFLIGHT START ===")
    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | AMP={AMP_DTYPE} | vCPUs={os.cpu_count()}")
    free_gb = shutil.disk_usage("/content").free / (1024 ** 3) if Path("/content").exists() else 0.0
    log(f"Free disk /content: {free_gb:.1f} GB")

    # 1. Verify causal BS.1770 K-weighting vs pyloudnorm
    import pyloudnorm as pyln

    rng = np.random.default_rng(123)
    t_arr = np.linspace(0, 10.0, SAMPLE_RATE_TEACHER * 10, endpoint=False, dtype=np.float64)
    test_sig = np.stack([
        0.15 * np.sin(2.0 * np.pi * 440.0 * t_arr) + 0.05 * rng.standard_normal(t_arr.shape),
        0.12 * np.sin(2.0 * np.pi * 554.37 * t_arr) + 0.05 * rng.standard_normal(t_arr.shape),
    ], axis=0).astype(np.float32)
    meter = pyln.Meter(SAMPLE_RATE_TEACHER)
    ref_lufs = float(meter.integrated_loudness(test_sig.T))
    lufs_50, eng_50 = compute_bs1770_lufs_and_energy(test_sig, 500)
    # Convert frame LUFS back to integrated power average for apples-to-apples comparison
    our_lufs = float(-0.691 + 10.0 * np.log10(np.mean(10.0 ** ((lufs_50 + 0.691) / 10.0))))
    diff_lu = abs(our_lufs - ref_lufs)
    log(f"[PREFLIGHT] BS.1770 check: ours={our_lufs:.3f} LUFS vs pyloudnorm={ref_lufs:.3f} LUFS (diff={diff_lu:.3f} LU)")
    assert diff_lu < 0.15, f"BS.1770 mismatch: {diff_lu:.3f} LU"

    # 2. Verify teachers (require KeyNet checkpoint to avoid silent chroma fallback)
    teachers = CadenceV2Teachers(require_keynet=True)

    # 120 BPM synthetic click track (kick burst every 0.5s, accented on downbeats every 2.0s)
    n22 = int(round(CLIP_SECS * SAMPLE_RATE_SONATA))
    click_22 = np.zeros(n22, dtype=np.float32)
    beat_step = int(round(0.5 * SAMPLE_RATE_SONATA))
    klen = int(0.06 * SAMPLE_RATE_SONATA)
    kt = np.arange(klen, dtype=np.float32) / SAMPLE_RATE_SONATA
    for idx, pos in enumerate(range(0, n22 - klen, beat_step)):
        f0 = 120.0 if idx % 4 == 0 else 200.0
        amp = 0.8 if idx % 4 == 0 else 0.45
        click_22[pos : pos + klen] += amp * np.exp(-kt * 45.0) * np.sin(2.0 * np.pi * f0 * kt)
    b_log, d_log = teachers.predict_beat_logits(click_22)
    b_mask, d_mask, bpm, conf = decode_beats_and_bpm(b_log, d_log, FPS)
    log(f"[PREFLIGHT] beat_this 120 BPM click: beats={int(b_mask.sum())} downbeats={int(d_mask.sum())} bpm={bpm:.2f} conf={conf:.3f}")
    assert 118.0 <= bpm <= 122.0, f"beat_this click track BPM out of range: {bpm}"
    assert int(b_mask.sum()) >= 50, f"beat_this missed clicks: {int(b_mask.sum())}"

    # Verify Demucs + KeyNet on 1 stereo 30s batch
    n44 = int(round(CLIP_SECS * SAMPLE_RATE_TEACHER))
    click_44 = np.repeat(np.interp(np.linspace(0, n22 - 1, n44), np.arange(n22), click_22)[None, :].astype(np.float32), 2, axis=0)
    out = teachers.extract_batch([click_44])
    log(f"[PREFLIGHT] Teacher batch OK: key_teacher={teachers.key_teacher_name} vocal_shape={out['vocals'].shape} lufs_mean={float(out['lufs'].mean()):.2f}")
    teachers.release()

    # 3. Model param count, forward+backward step, ONNX export & dynamic shape check
    model = SonataCadenceV2Model(tcn_channels=192).to(DEVICE)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"[PREFLIGHT] SonataCadenceV2Model params={n_params / 1e6:.3f}M (~FP16 {n_params * 2 / 1e6:.2f} MB)")

    x_b = torch.randn(4, TRAIN_CROP_FRAMES, N_MELS, device=DEVICE)
    with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
        outs = model.forward_with_split(x_b, x_b)
    with torch.amp.autocast("cuda", enabled=False):
        loss = compute_loss(
            outs,
            torch.rand(4, TRAIN_CROP_FRAMES, device=DEVICE),
            torch.rand(4, TRAIN_CROP_FRAMES, device=DEVICE),
            torch.softmax(torch.randn(4, 24, device=DEVICE), dim=-1),
            torch.randn(4, TRAIN_CROP_FRAMES, device=DEVICE),
            torch.randn(4, TRAIN_CROP_FRAMES, device=DEVICE),
            (torch.rand(4, TRAIN_CROP_FRAMES, device=DEVICE) > 0.98).float(),
            (torch.rand(4, TRAIN_CROP_FRAMES, device=DEVICE) > 0.995).float(),
            torch.full((4,), 120.0, device=DEVICE),
            torch.full((4,), 0.8, device=DEVICE),
            torch.full((4, TRAIN_CROP_FRAMES), -14.0, device=DEVICE),
        )
    loss.backward()
    log(f"[PREFLIGHT] Forward+backward OK (loss={float(loss.item()):.4f})")

    pf_dir = TMP_DIR / "preflight"
    pf_dir.mkdir(parents=True, exist_ok=True)
    fp32_p = pf_dir / "test_fp32.onnx"
    fp16_p = pf_dir / "test_fp16.onnx"
    export_onnx_fp32_and_fp16(model.to("cpu").eval(), fp32_p, fp16_p)
    fp16_mb = fp16_p.stat().st_size / (1024 * 1024)
    fp16_ms = verify_dynamic_shapes_ort(fp16_p)
    log(f"[PREFLIGHT] ONNX FP16 size={fp16_mb:.3f} MB | dynamic T in (333,400,1500,2251) OK | CPU 2t={fp16_ms:.1f} ms")
    shutil.rmtree(pf_dir, ignore_errors=True)
    assert fp16_mb <= 6.5, f"FP16 too large: {fp16_mb:.2f} MB"
    assert fp16_ms <= 140.0, f"FP16 CPU 2t too slow: {fp16_ms:.1f} ms"

    # 4. Probe dataset URLs
    for label, url in [
        ("Jamendo train.tsv", f"{HF_JAMENDO}/raw/main/train.tsv"),
        ("FMA metadata", FMA_META_URL),
    ]:
        res = subprocess.run(["curl", "-fsSI", "--max-time", "15", url], capture_output=True)
        log(f"[PREFLIGHT] URL probe {label}: rc={res.returncode}")
        if label.startswith("Jamendo"):
            assert res.returncode == 0, f"Jamendo unreachable: {url}"

    log("=== PREFLIGHT OK ===")


# ---- TRAINING ----
class CadenceV2Dataset(torch.utils.data.Dataset):
    def __init__(self, data: dict[str, np.ndarray], train: bool = False):
        self.data = data
        self.train = train

    def __len__(self) -> int:
        return int(self.data["mels"].shape[0])

    def __getitem__(self, idx: int):
        d = self.data
        mel = torch.from_numpy(d["mels"][idx].astype(np.float32))
        voc = torch.from_numpy(d["vocals"][idx].astype(np.float32))
        eng = torch.from_numpy(d["energies"][idx].astype(np.float32))
        lufs = torch.from_numpy(d["lufs"][idx].astype(np.float32))
        key = torch.from_numpy(d["key_probs"][idx].astype(np.float32))
        b_log = torch.from_numpy(d["beat_logits"][idx].astype(np.float32))
        d_log = torch.from_numpy(d["downbeat_logits"][idx].astype(np.float32))
        b_pk = torch.from_numpy(d["beat_targets"][idx].astype(np.float32))
        d_pk = torch.from_numpy(d["downbeat_targets"][idx].astype(np.float32))
        bpm = torch.tensor(float(d["tempo_bpm"][idx]), dtype=torch.float32)
        tconf = torch.tensor(float(d["tempo_conf"][idx]), dtype=torch.float32)

        if self.train:
            t_len = mel.shape[0]
            if t_len > TRAIN_CROP_FRAMES:
                s0 = random.randint(0, t_len - TRAIN_CROP_FRAMES)
                s1 = s0 + TRAIN_CROP_FRAMES
                mel = mel[s0:s1]
                voc = voc[s0:s1]
                eng = eng[s0:s1]
                lufs = lufs[s0:s1]
                b_log = b_log[s0:s1]
                d_log = d_log[s0:s1]
                b_pk = b_pk[s0:s1]
                d_pk = d_pk[s0:s1]

            # Exact gain-equivariant scaling (preserves LUFS calibration!)
            if random.random() < 0.75:
                gain_db = random.uniform(-6.0, 6.0)
                scale = 10.0 ** (gain_db / 20.0)
                mel = torch.log1p(torch.clamp(torch.expm1(mel.clamp(max=18.0)) * scale, min=0.0))
                lufs = torch.clamp(lufs + gain_db, min=-70.0, max=0.0)

            # SpecAugment + noise ONLY on encoder copy so RawMelLoudnessBranch stays calibrated
            enc_mel = mel.clone()
            if random.random() < 0.45:
                f = random.randint(4, 14)
                f0 = random.randint(0, N_MELS - f)
                enc_mel[:, f0 : f0 + f] = 0.0
            if random.random() < 0.30:
                enc_mel = torch.clamp(enc_mel + 0.02 * torch.randn_like(enc_mel), min=0.0)
        else:
            enc_mel = mel

        return mel, enc_mel, voc, eng, key, b_log, d_log, b_pk, d_pk, bpm, tconf, lufs


def evaluate_model(model: nn.Module, loader: torch.utils.data.DataLoader) -> dict[str, float]:
    model.eval()
    vp_l, vt_l, ep_l, et_l, lp_l, lt_l = [], [], [], [], [], []
    kp_l, kt_l, tp_l, bpm_l, tconf_l = [], [], [], [], []
    b_tp = b_fp = b_fn = 0
    d_tp = d_fp = d_fn = 0
    bpm_hits_head = bpm_hits_ibi = bpm_total = 0

    with torch.no_grad():
        for clean_mel, _enc_mel, voc_t, eng_t, key_t, _bl_t, _dl_t, bp_t, dp_t, bpm_t, tc_t, lufs_t in loader:
            clean_mel = clean_mel.to(DEVICE)
            with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                vp, ep, kp, blp, dlp, tp, lp = model(clean_mel)
            bl_np = blp.float().cpu().numpy()
            dl_np = dlp.float().cpu().numpy()
            bp_gt = bp_t.numpy()
            dp_gt = dp_t.numpy()
            tp_np = tp.float().cpu().numpy()
            bpm_np = bpm_t.numpy()
            tc_np = tc_t.numpy()

            for i in range(bl_np.shape[0]):
                pb_idx, _ = pick_peaks(_sigmoid_np(bl_np[i]), 0.5, 3, 0.25, FPS)
                pd_idx, _ = pick_peaks(_sigmoid_np(dl_np[i]), 0.5, 4, 0.45, FPS)
                gb_idx = np.nonzero(bp_gt[i] > 0.5)[0].tolist()
                gd_idx = np.nonzero(dp_gt[i] > 0.5)[0].tolist()
                t1, f1, n1 = event_f1_tolerance(pb_idx, gb_idx, tol_frames=4)
                b_tp += t1
                b_fp += f1
                b_fn += n1
                t2, f2, n2 = event_f1_tolerance(pd_idx, gd_idx, tol_frames=4)
                d_tp += t2
                d_fp += f2
                d_fn += n2
                if tc_np[i] >= TEMPO_CONF_THRESH:
                    bpm_total += 1
                    pred_bpm_head = float(BPM_MIN + int(np.argmax(tp_np[i])))
                    if octave_folded_bpm_hit(pred_bpm_head, float(bpm_np[i])):
                        bpm_hits_head += 1
                    _bm, _dm, pred_bpm_ibi, _c = decode_beats_and_bpm(bl_np[i], dl_np[i], FPS)
                    if octave_folded_bpm_hit(pred_bpm_ibi, float(bpm_np[i])):
                        bpm_hits_ibi += 1

            vp_l.append(vp.float().cpu().numpy())
            vt_l.append(voc_t.numpy())
            ep_l.append(ep.float().cpu().numpy())
            et_l.append(eng_t.numpy())
            lp_l.append(lp.float().cpu().numpy())
            lt_l.append(lufs_t.numpy())
            kp_l.append(kp.float().cpu().numpy())
            kt_l.append(key_t.numpy())
            tp_l.append(tp_np)
            bpm_l.append(bpm_np)
            tconf_l.append(tc_np)

    vp = np.concatenate(vp_l, axis=0)
    vt = np.concatenate(vt_l, axis=0)
    ep = np.concatenate(ep_l, axis=0)
    et = np.concatenate(et_l, axis=0)
    lp = np.concatenate(lp_l, axis=0)
    lt = np.concatenate(lt_l, axis=0)
    kp = np.concatenate(kp_l, axis=0)
    kt = np.concatenate(kt_l, axis=0)

    beat_f1 = (2.0 * b_tp) / max(1, 2 * b_tp + b_fp + b_fn)
    db_f1 = (2.0 * d_tp) / max(1, 2 * d_tp + d_fp + d_fn)
    bpm_acc_head = bpm_hits_head / max(1, bpm_total)
    bpm_acc_ibi = bpm_hits_ibi / max(1, bpm_total)
    bpm_acc_oct = max(bpm_acc_head, bpm_acc_ibi)

    voc_mae = float(np.abs(vp - vt).mean())
    eng_mae = float(np.abs(ep - et).mean())
    active = lt > -60.0
    lufs_mae = float(np.abs(lp[active] - lt[active]).mean()) if active.any() else float(np.abs(lp - lt).mean())

    vf_p, vf_t = vp.reshape(-1), vt.reshape(-1)
    voc_r = float(np.corrcoef(vf_p, vf_t)[0, 1]) if vf_p.std() > 1e-6 and vf_t.std() > 1e-6 else 0.0
    vtp = ((vf_p >= 0.25) & (vf_t >= 0.25)).sum()
    vfp = ((vf_p >= 0.25) & (vf_t < 0.25)).sum()
    vfn = ((vf_p < 0.25) & (vf_t >= 0.25)).sum()
    voc_f1 = float((2 * vtp) / max(1, 2 * vtp + vfp + vfn))

    hc_mask = kt.max(axis=1) >= KEY_CONF_THRESH
    if hc_mask.sum() >= 10:
        k_top1, k_mirex = mirex_weighted_score(kp[hc_mask].argmax(axis=1), kt[hc_mask].argmax(axis=1))
    else:
        k_top1, k_mirex = mirex_weighted_score(kp.argmax(axis=1), kt.argmax(axis=1))

    comp = (
        1.2 * beat_f1
        + 1.2 * db_f1
        + 0.8 * bpm_acc_oct
        + 0.8 * voc_r
        + 0.8 * voc_f1
        + 0.7 * k_mirex
        - 0.15 * lufs_mae
        - 1.0 * eng_mae
    )
    return {
        "beat_f1": round(beat_f1, 4),
        "db_f1": round(db_f1, 4),
        "bpm_acc_oct": round(bpm_acc_oct, 4),
        "bpm_acc_head": round(bpm_acc_head, 4),
        "bpm_acc_ibi": round(bpm_acc_ibi, 4),
        "vocal_mae": round(voc_mae, 4),
        "vocal_pearson_r": round(voc_r, 4),
        "vocal_f1_025": round(voc_f1, 4),
        "energy_mae": round(eng_mae, 4),
        "lufs_mae": round(lufs_mae, 4),
        "key_top1": round(k_top1, 4),
        "key_mirex_weighted": round(k_mirex, 4),
        "composite": round(comp, 4),
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--preflight", action="store_true")
    args = parser.parse_args()
    if args.preflight:
        run_preflight()
        return

    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | AMP={AMP_DTYPE} | vCPUs={os.cpu_count()} | workers={DECODE_WORKERS}")
    log(
        f"Config Cadence v2: jamendo={JAMENDO_TRAIN_TARGET}/{JAMENDO_VAL_TARGET} "
        f"fma={FMA_TRAIN_TARGET}/{FMA_VAL_TARGET} use_fma={USE_FMA} "
        f"epochs={EPOCHS} bs={BATCH_SIZE} lr={LR} demucs_bs={DEMUCS_BATCH_SIZE} max_mb={MAX_MODEL_MB}"
    )

    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_SONATA), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_sonata_mel(_sine)
    log(f"Mel check shape={_mel_check.shape} min={_mel_check.min():.4f} max={_mel_check.max():.4f} mean={_mel_check.mean():.4f}")

    # ---- PHASE 1: TEACHER EXTRACTION (RESUMABLE CHUNKS) ----
    meta_info_path = CACHE_DIR / "teacher_meta.json"
    jm_tr_flag = CACHE_DIR / "train_jamendo_done.json"
    jm_va_flag = CACHE_DIR / "val_jamendo_done.json"
    fma_tr_flag = CACHE_DIR / "train_fma_done.json"
    fma_va_flag = CACHE_DIR / "val_fma_done.json"
    all_done = jm_tr_flag.exists() and jm_va_flag.exists() and ((not USE_FMA) or (fma_tr_flag.exists() and fma_va_flag.exists()))

    key_teacher_name = "a1ex90/MusicalKeyCNN (MIT)"
    if meta_info_path.exists():
        key_teacher_name = json.loads(meta_info_path.read_text(encoding="utf-8")).get("key_teacher", key_teacher_name)

    if not all_done:
        teachers = CadenceV2Teachers(require_keynet=False)
        key_teacher_name = teachers.key_teacher_name
        meta_info_path.write_text(json.dumps({"key_teacher": key_teacher_name}), encoding="utf-8")
        with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
            extract_jamendo_split(
                "train", "train", "train.tsv", SHARDS_TRAIN_POOL, JAMENDO_TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teachers, pool
            )
            extract_jamendo_split(
                "val", "val", "valid.tsv", SHARDS_VAL_POOL, JAMENDO_VAL_TARGET, MAX_PER_ARTIST_VAL, teachers, pool
            )
            fma_ok = False
            if USE_FMA:
                try:
                    extract_fma(FMA_TRAIN_TARGET, FMA_VAL_TARGET, teachers, pool)
                    fma_ok = True
                except Exception as e:
                    log(f"[WARN] FMA extraction failed ({e}); topping up MTG-Jamendo to {JAMENDO_FALLBACK_TRAIN}/{JAMENDO_FALLBACK_VAL}.")
            if USE_FMA and not fma_ok:
                extract_jamendo_split(
                    "train", "train", "train.tsv", SHARDS_TRAIN_POOL, JAMENDO_FALLBACK_TRAIN, MAX_PER_ARTIST_TRAIN, teachers, pool
                )
                extract_jamendo_split(
                    "val", "val", "valid.tsv", SHARDS_VAL_POOL, JAMENDO_FALLBACK_VAL, MAX_PER_ARTIST_VAL, teachers, pool
                )
        teachers.release()
    else:
        log("[CACHE] All extraction chunks complete; skipping teacher phase.")

    tr_data = load_split_chunks("train")
    va_data = load_split_chunks("val")
    n_train = int(tr_data["mels"].shape[0])
    n_val = int(va_data["mels"].shape[0])
    log(
        f"Stats train={n_train} val={n_val} | vocal_mean={float(tr_data['vocals'].mean()):.3f} "
        f"| lufs_mean={float(tr_data['lufs'].mean()):.2f} | bpm_med={float(np.median(tr_data['tempo_bpm'])):.1f} "
        f"| tconf>=0.35: {float((tr_data['tempo_conf'] >= TEMPO_CONF_THRESH).mean()):.3f} "
        f"| kconf>=0.40: {float((tr_data['key_probs'].max(axis=1) >= KEY_CONF_THRESH).mean()):.3f}"
    )

    train_loader = torch.utils.data.DataLoader(
        CadenceV2Dataset(tr_data, train=True),
        batch_size=BATCH_SIZE, shuffle=True, num_workers=2, pin_memory=True, drop_last=True,
    )
    val_loader = torch.utils.data.DataLoader(
        CadenceV2Dataset(va_data, train=False),
        batch_size=BATCH_SIZE, shuffle=False, num_workers=2, pin_memory=True,
    )

    # ---- PHASE 2: TRAIN ----
    model = SonataCadenceV2Model(tcn_channels=192).to(DEVICE)
    ema_model = copy.deepcopy(model).to(DEVICE).eval()
    for p in ema_model.parameters():
        p.requires_grad_(False)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student SonataCadenceV2Model: {n_params / 1e6:.3f}M params (~FP16: {n_params * 2 / 1e6:.2f} MB)")

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=WEIGHT_DECAY)
    scaler = torch.amp.GradScaler("cuda", enabled=USE_GRAD_SCALER)

    def lr_for_epoch(ep: int) -> float:
        if ep <= WARMUP_EPOCHS:
            return LR * (ep / max(1, WARMUP_EPOCHS))
        progress = (ep - WARMUP_EPOCHS) / max(1, EPOCHS - WARMUP_EPOCHS)
        return 1e-5 + 0.5 * (LR - 1e-5) * (1.0 + math.cos(math.pi * progress))

    latest_ckpt = OUT_DIR / "sonata_cadence_v2_latest.pt"
    best_ckpt = OUT_DIR / "sonata_cadence_v2_best.pt"
    history_path = OUT_DIR / "train_history_cadence_v2.json"

    start_epoch = 1
    best_score = -1e9
    best_row: dict = {}
    history: list[dict] = []

    if latest_ckpt.exists():
        log(f"[RESUME] Loading {latest_ckpt}...")
        ck = torch.load(str(latest_ckpt), map_location=DEVICE, weights_only=False)
        model.load_state_dict(ck["model"])
        ema_model.load_state_dict(ck["ema"])
        optimizer.load_state_dict(ck["optimizer"])
        start_epoch = int(ck["epoch"]) + 1
        best_score = float(ck.get("best_score", -1e9))
        best_row = ck.get("best_row", {})
        history = ck.get("history", [])
        log(f"[RESUME] Continuing from epoch {start_epoch}/{EPOCHS} (best={best_score:.4f})")

    t_train = time.time()
    for epoch in range(start_epoch, EPOCHS + 1):
        cur_lr = lr_for_epoch(epoch)
        for pg in optimizer.param_groups:
            pg["lr"] = cur_lr

        model.train()
        ep_loss = 0.0
        for clean_mel, enc_mel, voc_t, eng_t, key_t, bl_t, dl_t, bp_t, dp_t, bpm_t, tc_t, lufs_t in train_loader:
            clean_mel = clean_mel.to(DEVICE, non_blocking=True)
            enc_mel = enc_mel.to(DEVICE, non_blocking=True)
            voc_t = voc_t.to(DEVICE, non_blocking=True)
            eng_t = eng_t.to(DEVICE, non_blocking=True)
            key_t = key_t.to(DEVICE, non_blocking=True)
            bl_t = bl_t.to(DEVICE, non_blocking=True)
            dl_t = dl_t.to(DEVICE, non_blocking=True)
            bp_t = bp_t.to(DEVICE, non_blocking=True)
            dp_t = dp_t.to(DEVICE, non_blocking=True)
            bpm_t = bpm_t.to(DEVICE, non_blocking=True)
            tc_t = tc_t.to(DEVICE, non_blocking=True)
            lufs_t = lufs_t.to(DEVICE, non_blocking=True)

            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                outs = model.forward_with_split(clean_mel, enc_mel)
            with torch.amp.autocast("cuda", enabled=False):
                loss = compute_loss(outs, voc_t, eng_t, key_t, bl_t, dl_t, bp_t, dp_t, bpm_t, tc_t, lufs_t)

            if USE_GRAD_SCALER:
                scaler.scale(loss).backward()
                scaler.unscale_(optimizer)
                torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
                scaler.step(optimizer)
                scaler.update()
            else:
                loss.backward()
                torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
                optimizer.step()

            # EMA update
            with torch.no_grad():
                for ep_p, p in zip(ema_model.parameters(), model.parameters()):
                    ep_p.data.mul_(EMA_DECAY).add_(p.data, alpha=1.0 - EMA_DECAY)
                for eb, b in zip(ema_model.buffers(), model.buffers()):
                    eb.data.copy_(b.data)

            ep_loss += float(loss.item())

        ep_loss /= max(1, len(train_loader))
        raw_m = evaluate_model(model, val_loader)
        ema_m = evaluate_model(ema_model, val_loader)
        use_ema = ema_m["composite"] >= raw_m["composite"]
        chosen = ema_m if use_ema else raw_m
        chosen_src = "ema" if use_ema else "raw"

        row = {"epoch": epoch, "lr": round(cur_lr, 6), "loss": round(ep_loss, 4), "src": chosen_src, **chosen}
        history.append(row)
        marker = ""
        if chosen["composite"] > best_score:
            best_score = chosen["composite"]
            best_row = row
            src_state = ema_model.state_dict() if use_ema else model.state_dict()
            torch.save(src_state, best_ckpt)
            marker = f" *BEST({chosen_src})*"

        torch.save(
            {
                "epoch": epoch,
                "model": model.state_dict(),
                "ema": ema_model.state_dict(),
                "optimizer": optimizer.state_dict(),
                "best_score": best_score,
                "best_row": best_row,
                "history": history,
            },
            latest_ckpt,
        )
        history_path.write_text(json.dumps(history, indent=2), encoding="utf-8")

        log(
            f"Ep {epoch:02d}/{EPOCHS} | loss={ep_loss:.4f} | beatF1={chosen['beat_f1']:.3f} dbF1={chosen['db_f1']:.3f} "
            f"bpm={chosen['bpm_acc_oct']:.3f} | v_r={chosen['vocal_pearson_r']:.3f} v_f1={chosen['vocal_f1_025']:.3f} "
            f"| e_mae={chosen['energy_mae']:.3f} lufs={chosen['lufs_mae']:.2f}LU "
            f"| k1={chosen['key_top1']:.3f} km={chosen['key_mirex_weighted']:.3f} "
            f"| comp={chosen['composite']:.3f}{marker}"
        )

    log(f"Training completed in {(time.time() - t_train) / 60:.2f}m. Best={best_row}")

    # ---- PHASE 3: ONNX EXPORT, DYNAMIC VERIFY & BENCHMARK ----
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model_cpu = SonataCadenceV2Model(tcn_channels=192)
    model_cpu.load_state_dict(torch.load(str(best_ckpt), map_location="cpu", weights_only=True))
    model_cpu.eval()

    fp32_onnx = OUT_DIR / "sonata_cadence_v2_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_cadence_v2_fp16.onnx"
    q8_onnx = OUT_DIR / "sonata_cadence_v2_q8.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_cadence_v2_q8_matmul.onnx"

    export_onnx_fp32_and_fp16(model_cpu, fp32_onnx, fp16_onnx)
    quantize_dynamic(
        str(fp32_onnx), str(q8_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["Conv", "MatMul", "Gemm"]
    )
    quantize_dynamic(
        str(fp32_onnx), str(q8_mm_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"]
    )

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    sess_fp32 = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])
    n_parity = min(40, va_data["mels"].shape[0])
    refs = [sess_fp32.run(None, {"mel": va_data["mels"][i : i + 1].astype(np.float32)}) for i in range(n_parity)]

    def bench_variant(path: Path, compute_parity: bool) -> dict | None:
        if not path.exists():
            return None
        ms = verify_dynamic_shapes_ort(path)
        mb = path.stat().st_size / (1024 * 1024)
        info: dict = {
            "file": path.name,
            "size_mb": round(mb, 3),
            "size_bytes": int(path.stat().st_size),
            "cpu_2t_ms": round(ms, 1),
        }
        if compute_parity:
            s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
            diffs = [[] for _ in range(len(OUTPUT_NAMES))]
            for i in range(n_parity):
                outs = s.run(None, {"mel": va_data["mels"][i : i + 1].astype(np.float32)})
                for j in range(len(OUTPUT_NAMES)):
                    diffs[j].append(float(np.abs(outs[j] - refs[i][j]).mean()))
            for j, name in enumerate(OUTPUT_NAMES):
                info[f"{name}_mae_vs_fp32"] = round(float(np.mean(diffs[j])), 5)
        log(f"[BENCH] {info}")
        return info

    variants: dict[str, dict] = {}
    for key, p in [("fp32", fp32_onnx), ("fp16", fp16_onnx), ("q8", q8_onnx), ("q8_matmul", q8_mm_onnx)]:
        try:
            res = bench_variant(p, compute_parity=(key != "fp32"))
            if res is not None:
                variants[key] = res
        except Exception as e:
            log(f"[WARN] Benchmark failed for {key}: {e}")

    preferred = [k for k in ("fp16", "q8_matmul", "q8", "fp32") if k in variants and variants[k]["size_mb"] <= MAX_MODEL_MB]
    recommended = preferred[0] if preferred else min(variants, key=lambda k: variants[k]["size_mb"])
    rec_path = OUT_DIR / variants[recommended]["file"]
    sha256_rec = hashlib.sha256(rec_path.read_bytes()).hexdigest()

    sess_rec = ort.InferenceSession(str(rec_path), sess_opts, providers=["CPUExecutionProvider"])
    s_outs = sess_rec.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})

    datasets_used = ["rkstgr/mtg-jamendo (CC / Apache-2.0)"]
    if fma_tr_flag.exists():
        datasets_used.append("FMA Medium (CC)")

    manifest = {
        "model_name": "Sonata Cadence",
        "model_version": 2,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "architecture": "SonataCadenceV2 (RawLoudness + Mel/Flux FreqConv2D + Two-Scale DW-TCN + 3x Transformer 192ch)",
        "teachers": [
            "CPJKU beat_this (final0, MIT)",
            "torchaudio HDEMUCS_HIGH_MUSDB_PLUS",
            key_teacher_name,
            "ITU-R BS.1770-4 causal K-weighting",
        ],
        "datasets": datasets_used,
        "license_note": "Open-source / non-commercial (trained on CC music datasets)",
        "train_tracks": n_train,
        "val_tracks": n_val,
        "variants": variants,
        "input": {"name": "mel", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES, "fps": 50.0},
        "outputs": {
            "vocal_activity": {"dtype": "float32", "shape": [1, "frames"], "range": [0.0, 1.0]},
            "section_energy": {"dtype": "float32", "shape": [1, "frames"], "range": [0.0, 1.0]},
            "camelot_probs": {"dtype": "float32", "shape": [1, 24], "camelot_labels": CAMELOT_LABELS, "key_names": KEY_NAMES},
            "beat_logits": {"dtype": "float32", "shape": [1, "frames"]},
            "downbeat_logits": {"dtype": "float32", "shape": [1, "frames"]},
            "tempo_probs": {"dtype": "float32", "shape": [1, BPM_CLASSES], "bpm_min": BPM_MIN, "bpm_max": BPM_MAX},
            "loudness_lufs": {"dtype": "float32", "shape": [1, "frames"], "range": [-70.0, 0.0]},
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
    (OUT_DIR / "sonata_cadence_v2_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")

    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "test_audio_note": "440Hz sine 30s amp=0.25 -> compute_beat_this_mel",
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "sine_vocal_activity_first_32": [round(float(v), 6) for v in s_outs[0][0, :32]],
        "sine_section_energy_first_32": [round(float(v), 6) for v in s_outs[1][0, :32]],
        "sine_camelot_probs": [round(float(v), 6) for v in s_outs[2][0]],
        "sine_beat_logits_first_32": [round(float(v), 6) for v in s_outs[3][0, :32]],
        "sine_downbeat_logits_first_32": [round(float(v), 6) for v in s_outs[4][0, :32]],
        "sine_tempo_probs_top5": sorted(
            [{"bpm": BPM_MIN + i, "prob": round(float(p), 6)} for i, p in enumerate(s_outs[5][0])],
            key=lambda x: -x["prob"],
        )[:5],
        "sine_loudness_lufs_first_32": [round(float(v), 6) for v in s_outs[6][0, :32]],
    }
    (OUT_DIR / "sonata_cadence_v2_parity.json").write_text(json.dumps(parity, indent=2), encoding="utf-8")

    log(f"=== CADENCE V2 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
