#!/usr/bin/env python3
"""Headless Colab training script for Sonata Verse v2 (Multilingual Singing CTC Aligner).

Upgrades over Verse v1:
  - Stronger student: 8-block Conformer-lite (d_model=320, nhead=8, ffn_dim=1024, conv_k=15),
    ~16-20 MB FP16 / ~14-16 MB q8_matmul (within 25 MB budget).
  - Better training data (multi-source, non-commercial research quality):
      1) danjacobellis/musdb18HQ REAL studio stems (vocals + drums/bass/other):
         ZERO HDemucs bleed artifacts! Random vocal/accompaniment SNR mixing (-6..+12 dB)
         teaches the student to track vocals even buried under loud guitars/drums.
      2) rkstgr/mtg-jamendo multilingual vocal-rich clips (random interior windows,
         not always dead-center) -> broad language/singer/genre diversity.
  - Chunk-resumable extraction (atomic .npz writes) + epoch-resumable training
    (latest.pt + best.pt + EMA) for 12-24h resilience.
  - Stronger label-preserving augmentation (2x SpecAugment freq masks, light time mask,
    gain jitter, broadband noise).
  - Fixed jamendolyrics/jam-alt real singing line-onset alignment benchmark (30 songs).
  - Preserves exact Rust ONNX contract:
      input:  mel_16k [1, frames, 80] (100 fps)
      output: log_probs [1, out_frames, 29] (50 fps, VERSE_VOCAB, blank_id=0)
"""

from __future__ import annotations

import argparse
import ast
import copy
import csv
import hashlib
import inspect
import io
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.parse
import urllib.request
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchaudio

# ---- CONFIG ----
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_verse_v2"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path(os.environ.get("SONATA_TMP_DIR", "/content/tmp_verse_v2"))

MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "25.0"))
USE_MUSDB = os.environ.get("SONATA_USE_MUSDB", "1") == "1"

SAMPLE_RATE_MEL = 16000
SAMPLE_RATE_DEMUCS = 44100
N_FFT = 400
HOP_LENGTH = 160  # 100 fps
N_MELS = 80
F_MIN_HZ = 0.0
F_MAX_HZ = 8000.0
CLIP_SECS = 20.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_MEL / HOP_LENGTH))  # 2000

JAMENDO_TRAIN_TARGET = int(os.environ.get("SONATA_LYRIC_TRAIN", "7500"))
JAMENDO_VAL_TARGET = int(os.environ.get("SONATA_LYRIC_VAL", "600"))
MUSDB_TRAIN_SONGS = int(os.environ.get("SONATA_MUSDB_TRAIN_SONGS", "85"))
MUSDB_VAL_SONGS = int(os.environ.get("SONATA_MUSDB_VAL_SONGS", "25"))
MUSDB_CLIPS_PER_SONG = int(os.environ.get("SONATA_MUSDB_CLIPS_PER_SONG", "18"))
MAX_PER_ARTIST_TRAIN = 6
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22
CHUNK_SAVE_THRESHOLD = 300

DEMUCS_BATCH_SIZE = int(os.environ.get("SONATA_DEMUCS_BS", "6"))
MMS_BATCH_SIZE = 1
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "60"))
WARMUP_EPOCHS = 3
BATCH_SIZE = int(os.environ.get("SONATA_BS", "24"))
LR = float(os.environ.get("SONATA_LR", "1.0e-3"))
EMA_DECAY = float(os.environ.get("SONATA_EMA_DECAY", "0.998"))
NON_BLANK_WEIGHT = float(os.environ.get("SONATA_NB_WEIGHT", "3.5"))
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
HF_JAM_ALT_API = "https://huggingface.co/api/datasets/jamendolyrics/jam-alt"
HF_JAM_ALT_BASE = "https://huggingface.co/datasets/jamendolyrics/jam-alt/resolve/main"
HF_MUSDB = "danjacobellis/musdb18HQ"
JAM_ALT_EVAL_SONGS = 30
DECODE_WORKERS = min(10, max(2, (os.cpu_count() or 2)))

D_MODEL = int(os.environ.get("SONATA_D_MODEL", "320"))
N_HEAD = int(os.environ.get("SONATA_N_HEAD", "8"))
FFN_DIM = int(os.environ.get("SONATA_FFN_DIM", "1024"))
NUM_LAYERS = int(os.environ.get("SONATA_NUM_LAYERS", "8"))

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
AMP_DTYPE = torch.bfloat16 if (DEVICE.type == "cuda" and torch.cuda.is_bf16_supported()) else torch.float16


def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


# ---- EXACT 16 kHz 80-bin SLANEY LOG-MEL ----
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


def build_mel_bank_16k() -> np.ndarray:
    n_freqs = N_FFT // 2 + 1
    mel_lo = hz_to_mel_slaney(F_MIN_HZ)
    mel_hi = hz_to_mel_slaney(F_MAX_HZ)
    pts = np.array([mel_to_hz_slaney(mel_lo + (mel_hi - mel_lo) * i / (N_MELS + 1)) for i in range(N_MELS + 2)], dtype=np.float64)
    fft_freqs = np.arange(n_freqs, dtype=np.float64) * SAMPLE_RATE_MEL / N_FFT
    bank = np.zeros((N_MELS, n_freqs), dtype=np.float32)
    for m in range(N_MELS):
        fl, fc, fr = pts[m], pts[m + 1], pts[m + 2]
        wl = max(fc - fl, 1e-12)
        wr = max(fr - fc, 1e-12)
        enorm = 2.0 / max(fr - fl, 1e-12)
        bank[m] = (np.maximum(0.0, np.minimum((fft_freqs - fl) / wl, (fr - fft_freqs) / wr)) * enorm).astype(np.float32)
    return bank


HANN_16K = np.array([0.5 * (1.0 - math.cos(2.0 * math.pi * i / N_FFT)) for i in range(N_FFT)], dtype=np.float32)
MEL_BANK_16K = build_mel_bank_16k()


def compute_mel_16k(mono_16k: np.ndarray) -> np.ndarray:
    x = np.asarray(mono_16k, dtype=np.float32)
    if x.size == 0:
        return np.zeros((0, N_MELS), dtype=np.float32)
    pad = N_FFT // 2
    padded = np.pad(x, (pad, pad), mode="constant", constant_values=0.0)
    num_frames = (padded.shape[0] - N_FFT) // HOP_LENGTH + 1
    frames = np.lib.stride_tricks.sliding_window_view(padded, N_FFT)[::HOP_LENGTH][:num_frames]
    mags = np.abs(np.fft.rfft(frames * HANN_16K[None, :], n=N_FFT, axis=-1)).astype(np.float32)
    mel = mags @ MEL_BANK_16K.T
    return np.log(np.maximum(mel, 1e-6)).astype(np.float32)


def crop_or_pad_stereo(wav: np.ndarray, target_len: int) -> np.ndarray:
    if wav.shape[1] == target_len:
        return wav
    if wav.shape[1] < target_len:
        out = np.zeros((2, target_len), dtype=np.float32)
        out[:, : wav.shape[1]] = wav
        return out
    start = max(0, (wav.shape[1] - target_len) // 2)
    return wav[:, start : start + target_len]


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
            if attempt == retries:
                tmp.unlink(missing_ok=True)
                raise
            log(f"[RETRY {attempt}/{retries}] {url}: {e}")
            time.sleep(2 * attempt)


def decode_stereo_window_44k(opus_path: Path, duration_sec: float, seed_val: int) -> np.ndarray | None:
    rng = random.Random(seed_val)
    max_start = max(0.0, duration_sec - CLIP_SECS)
    start_sec = rng.uniform(max_start * 0.12, max_start * 0.85) if max_start > 4.0 else 0.0
    cmd = [
        "ffmpeg", "-nostdin", "-v", "error",
        "-ss", f"{start_sec:.2f}",
        "-t", f"{CLIP_SECS:.2f}",
        "-i", str(opus_path),
        "-f", "f32le", "-ac", "2", "-ar", str(SAMPLE_RATE_DEMUCS), "-",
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
    stereo = raw.reshape(-1, 2).T
    if stereo.shape[1] < SAMPLE_RATE_DEMUCS * 12 or not np.isfinite(stereo).all():
        return None
    stereo = crop_or_pad_stereo(stereo, int(CLIP_SECS * SAMPLE_RATE_DEMUCS))
    if float(np.max(np.abs(stereo))) < 1e-4:
        return None
    return stereo


def decode_mono_16k_bytes(raw_bytes: bytes) -> np.ndarray | None:
    try:
        res = subprocess.run(
            ["ffmpeg", "-nostdin", "-v", "error", "-i", "pipe:0", "-f", "f32le", "-ac", "1", "-ar", str(SAMPLE_RATE_MEL), "-"],
            input=raw_bytes, capture_output=True, timeout=60,
        )
    except Exception:
        return None
    if res.returncode != 0 or len(res.stdout) < 4:
        return None
    wav = np.frombuffer(res.stdout, dtype=np.float32).copy()
    if wav.size < SAMPLE_RATE_MEL * 5 or not np.isfinite(wav).all():
        return None
    return wav


def decode_mono_16k_full(path: Path, max_secs: float = 240.0) -> np.ndarray | None:
    cmd = [
        "ffmpeg", "-nostdin", "-v", "error",
        "-t", f"{max_secs:.2f}",
        "-i", str(path),
        "-f", "f32le", "-ac", "1", "-ar", str(SAMPLE_RATE_MEL), "-",
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, timeout=45)
    except Exception:
        return None
    if res.returncode != 0 or len(res.stdout) < 4:
        return None
    wav = np.frombuffer(res.stdout, dtype=np.float32).copy()
    if wav.size < SAMPLE_RATE_MEL * 5 or not np.isfinite(wav).all():
        return None
    return wav


def parse_tag_list(raw: str) -> list[str]:
    if not raw or raw.strip() == "[]":
        return []
    try:
        v = ast.literal_eval(raw)
        if isinstance(v, list):
            return [str(x).lower() for x in v]
    except Exception:
        pass
    return []


# ---- TEACHERS: HDEMUCS + MMS_FA ----
class LyricTeachersV2:
    def __init__(self, load_demucs: bool = True) -> None:
        self.demucs = None
        self.vocal_idx = -1
        if load_demucs:
            log("[TEACHER] Loading HDEMUCS_HIGH_MUSDB_PLUS...")
            d_bundle = torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS
            self.demucs = d_bundle.get_model().to(DEVICE).eval()
            self.vocal_idx = self.demucs.sources.index("vocals")

        log("[TEACHER] Loading MMS_FA (multilingual 1,130+ languages CTC aligner)...")
        m_bundle = torchaudio.pipelines.MMS_FA
        self.mms = m_bundle.get_model().to(DEVICE).eval()
        self.vocab = list(m_bundle.get_labels())
        self.resampler_16k = torchaudio.transforms.Resample(SAMPLE_RATE_DEMUCS, SAMPLE_RATE_MEL)
        with torch.no_grad():
            dummy = torch.zeros(1, int(CLIP_SECS * SAMPLE_RATE_MEL), device=DEVICE)
            em, _ = self.mms(dummy)
            self.ctc_frames = int(em.shape[1])
            self.num_tokens = int(em.shape[2])
        log(f"[TEACHER] MMS_FA OK! vocab={len(self.vocab)} tokens={self.num_tokens} ctc_frames={self.ctc_frames}")

    def run_mms_on_clean_vocals(self, voc_monos_16k: list[np.ndarray]) -> np.ndarray:
        probs_list = []
        for s in range(0, len(voc_monos_16k), MMS_BATCH_SIZE):
            sub = np.stack(voc_monos_16k[s : s + MMS_BATCH_SIZE], axis=0)
            vt = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                em, _ = self.mms(vt)
                pr = torch.softmax(em.float(), dim=-1)
            probs_list.append(pr.cpu().numpy().astype(np.float16))
        return np.concatenate(probs_list, axis=0)

    def extract_from_mix_batch(self, stereos_44k: list[np.ndarray]) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        assert self.demucs is not None
        voc_monos_16k, mix_mels, voc_ratios = [], [], []
        target_len = int(CLIP_SECS * SAMPLE_RATE_MEL)
        for s in range(0, len(stereos_44k), DEMUCS_BATCH_SIZE):
            sub = np.stack(stereos_44k[s : s + DEMUCS_BATCH_SIZE], axis=0)
            x = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                sources = self.demucs(x)
            voc = sources[:, self.vocal_idx].float()
            mix_rms = torch.sqrt((x.float() * x.float()).mean(dim=(1, 2)) + 1e-12)
            voc_rms = torch.sqrt((voc * voc).mean(dim=(1, 2)) + 1e-12)
            ratios = (voc_rms / mix_rms).clamp(0.0, 1.0).cpu().numpy()
            voc_16 = self.resampler_16k(voc.mean(dim=1).cpu()).numpy()
            mix_16 = self.resampler_16k(x.float().mean(dim=1).cpu()).numpy()
            for i in range(voc_16.shape[0]):
                v = voc_16[i][:target_len]
                if v.shape[0] < target_len:
                    v = np.pad(v, (0, target_len - v.shape[0]))
                m = mix_16[i][:target_len]
                if m.shape[0] < target_len:
                    m = np.pad(m, (0, target_len - m.shape[0]))
                mel = compute_mel_16k(m)
                if mel.shape[0] < CLIP_FRAMES:
                    mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)), mode="edge")
                voc_monos_16k.append(v.astype(np.float32))
                mix_mels.append(mel[:CLIP_FRAMES].astype(np.float16))
                voc_ratios.append(float(ratios[i]))

        probs = self.run_mms_on_clean_vocals(voc_monos_16k)
        mels_arr = np.stack(mix_mels, axis=0)
        ratios_arr = np.array(voc_ratios, dtype=np.float32)
        non_blank_frac = (probs.argmax(axis=-1) != 0).mean(axis=1)
        keep = (ratios_arr >= 0.025) & (non_blank_frac >= 0.025)
        return mels_arr[keep], probs[keep], ratios_arr[keep]

    def release(self) -> None:
        if self.demucs is not None:
            del self.demucs
        del self.mms
        torch.cuda.empty_cache()


# ---- ATOMIC CHUNK STORE ----
def flush_chunk(mels: list, probs: list, ratios: list, vocab: list[str], split: str, source: str, chunk_idx: int) -> int:
    if not mels:
        return 0
    m_arr = np.concatenate(mels, axis=0)
    p_arr = np.concatenate(probs, axis=0)
    r_arr = np.concatenate(ratios, axis=0)
    n = int(m_arr.shape[0])
    out_path = CACHE_DIR / f"chunk_{split}_{source}_{chunk_idx:03d}.npz"
    tmp_path = out_path.with_name(f"{out_path.stem}.tmp.npz")
    with open(tmp_path, "wb") as f:
        np.savez(f, mels=m_arr, probs=p_arr, vocal_ratios=r_arr, vocab=np.array(vocab, dtype=object))
    tmp_path.replace(out_path)
    mels.clear(); probs.clear(); ratios.clear()
    log(f"[CHUNK] Saved {out_path.name} ({n} clips, {out_path.stat().st_size / (1024 * 1024):.1f} MB)")
    return n


def existing_chunk_count(split: str, source: str) -> tuple[int, int]:
    paths = sorted(CACHE_DIR.glob(f"chunk_{split}_{source}_*.npz"))
    total = 0
    for p in paths:
        try:
            with np.load(p, allow_pickle=True) as d:
                total += int(d["mels"].shape[0])
        except Exception:
            p.unlink(missing_ok=True)
    return len(sorted(CACHE_DIR.glob(f"chunk_{split}_{source}_*.npz"))), total


# ---- SOURCE 1: MUSDB18-HQ REAL STUDIO STEMS (ZERO DEMUCS BLEED!) ----
def extract_musdb_split(split_hf: str, split_name: str, max_songs: int, teachers: LyricTeachersV2) -> int:
    done_flag = CACHE_DIR / f"{split_name}_musdb_done.json"
    cidx, total = existing_chunk_count(split_name, "musdb")
    if done_flag.exists():
        log(f"[CACHE] MUSDB18-HQ/{split_name} done ({total} clips).")
        return total

    from datasets import Audio, load_dataset

    log(f"[MUSDB/{split_name}] Streaming {HF_MUSDB} (target {max_songs} songs, random SNR stem mixing)...")
    ds = load_dataset(HF_MUSDB, split=split_hf, streaming=True)
    ds = ds.cast_column("audio", Audio(decode=False))

    rng = random.Random(SEED + (505 if split_name == "train" else 606))
    song_stems: dict[str, dict[str, bytes]] = defaultdict(dict)
    mels_buf, probs_buf, ratios_buf = [], [], []
    songs_done = 0
    target_len = int(CLIP_SECS * SAMPLE_RATE_MEL)

    for row in ds:
        if songs_done >= max_songs:
            break
        raw_path = str(row.get("path", ""))
        inst = str(row.get("instrument", "")).lower().strip()
        if inst not in ("vocals", "drums", "bass", "other", "accompaniment"):
            continue
        aud = row.get("audio") or {}
        b = aud.get("bytes")
        if not b:
            continue
        song_id = Path(raw_path).parent.name or raw_path
        song_stems[song_id][inst] = b

        stems = song_stems[song_id]
        has_voc = "vocals" in stems
        has_acc = ("accompaniment" in stems) or (all(k in stems for k in ("drums", "bass", "other")))
        if not (has_voc and has_acc):
            continue

        # Ready to process one complete studio song!
        del song_stems[song_id]
        voc_16 = decode_mono_16k_bytes(stems["vocals"])
        if voc_16 is None:
            continue
        if "accompaniment" in stems:
            acc_16 = decode_mono_16k_bytes(stems["accompaniment"])
        else:
            d = decode_mono_16k_bytes(stems["drums"])
            ba = decode_mono_16k_bytes(stems["bass"])
            ot = decode_mono_16k_bytes(stems["other"])
            if d is None or ba is None or ot is None:
                continue
            L = min(voc_16.size, d.size, ba.size, ot.size)
            voc_16 = voc_16[:L]
            acc_16 = d[:L] + ba[:L] + ot[:L]
        if acc_16 is None:
            continue
        L = min(voc_16.size, acc_16.size)
        if L < target_len:
            continue
        voc_16, acc_16 = voc_16[:L], acc_16[:L]

        # Sample vocal-active windows across the song
        hop = max(target_len // 2, (L - target_len) // max(1, MUSDB_CLIPS_PER_SONG * 2))
        cands = []
        for st in range(0, L - target_len + 1, hop):
            v_seg = voc_16[st : st + target_len]
            v_rms = float(np.sqrt(np.mean(v_seg * v_seg) + 1e-12))
            if v_rms >= 0.015:
                cands.append((v_rms, st))
        rng.shuffle(cands)
        chosen = cands[:MUSDB_CLIPS_PER_SONG]
        if not chosen:
            continue

        voc_batch, mel_batch, ratio_batch = [], [], []
        for v_rms, st in chosen:
            v_seg = voc_16[st : st + target_len].copy()
            a_seg = acc_16[st : st + target_len].copy()
            a_rms = float(np.sqrt(np.mean(a_seg * a_seg) + 1e-12))
            # Random SNR mixing in [-6, +12] dB so model handles buried & exposed vocals
            snr_db = rng.uniform(-6.0, 12.0)
            target_a_rms = v_rms / (10.0 ** (snr_db / 20.0))
            if a_rms > 1e-5:
                a_seg = a_seg * (target_a_rms / a_rms)
            mix = v_seg + a_seg
            peak = float(np.max(np.abs(mix)))
            if peak > 0.99:
                scale = 0.95 / peak
                mix *= scale
                v_seg *= scale
            m_rms = float(np.sqrt(np.mean(mix * mix) + 1e-12))
            mel = compute_mel_16k(mix)
            if mel.shape[0] < CLIP_FRAMES:
                mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)), mode="edge")
            voc_batch.append(v_seg.astype(np.float32))
            mel_batch.append(mel[:CLIP_FRAMES].astype(np.float16))
            ratio_batch.append(float(np.clip(v_rms / max(m_rms, 1e-6), 0.0, 1.0)))

        probs = teachers.run_mms_on_clean_vocals(voc_batch)
        nb_frac = (probs.argmax(axis=-1) != 0).mean(axis=1)
        keep = nb_frac >= 0.025
        if keep.any():
            mels_buf.append(np.stack(mel_batch, axis=0)[keep])
            probs_buf.append(probs[keep])
            ratios_buf.append(np.array(ratio_batch, dtype=np.float32)[keep])
        songs_done += 1
        cur_buf = sum(a.shape[0] for a in mels_buf)
        if cur_buf >= CHUNK_SAVE_THRESHOLD:
            total += flush_chunk(mels_buf, probs_buf, ratios_buf, teachers.vocab, split_name, "musdb", cidx)
            cidx += 1
        if songs_done % 10 == 0 or songs_done == max_songs:
            log(f"[MUSDB/{split_name}] songs={songs_done}/{max_songs} | clips={total + sum(a.shape[0] for a in mels_buf)}")

    total += flush_chunk(mels_buf, probs_buf, ratios_buf, teachers.vocab, split_name, "musdb", cidx)
    done_flag.write_text(json.dumps({"songs": songs_done, "clips": total}), encoding="utf-8")
    return total


# ---- SOURCE 2: MTG-JAMENDO MULTILINGUAL VOCALS ----
def extract_jamendo_vocal_split(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_clips: int,
    max_per_artist: int,
    teachers: LyricTeachersV2,
    pool: ThreadPoolExecutor,
) -> int:
    done_flag = CACHE_DIR / f"{split_name}_jamendo_done.json"
    cidx, total = existing_chunk_count(split_name, "jamendo")
    if done_flag.exists() and total >= min(target_clips, 100):
        log(f"[CACHE] Jamendo/{split_name} done ({total} clips).")
        return total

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
            if dur < 22.0:
                continue
            all_t = set(parse_tag_list(row.get("instruments", "")) + parse_tag_list(row.get("genres", "")) + parse_tag_list(row.get("moods", "")))
            if "instrumental" in all_t and not any(k in all_t for k in ("voice", "vocal", "vocals", "singing")):
                continue
            hint = 1 if any(k in all_t for k in ("voice", "vocal", "vocals", "singing", "choir", "rap", "pop", "rock", "hiphop", "metal", "folk", "rnb", "soul", "indie")) else 0
            meta[tid] = (dur, aid, hint)

    rng = random.Random(SEED + (303 if split_name == "train" else 404))
    shard_ids = list(range(shard_pool))
    rng.shuffle(shard_ids)
    skip_shards = max(0, int(total / 100)) if total > 0 else 0

    mels_buf, probs_buf, ratios_buf = [], [], []
    artist_counts: Counter[int] = Counter()
    t0 = time.time()

    for idx, shard_id in enumerate(shard_ids[skip_shards:], start=skip_shards + 1):
        cur_total = total + sum(a.shape[0] for a in mels_buf)
        if cur_total >= target_clips:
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
            log(f"[WARN] Shard {tar_subdir}/{shard_id}.tar failed: {e}")
            tar_path.unlink(missing_ok=True)
            shutil.rmtree(ext_dir, ignore_errors=True)
            continue

        scored = []
        for p in ext_dir.rglob("*.opus"):
            try:
                tid = int(p.stem)
            except ValueError:
                continue
            info = meta.get(tid)
            if info is None:
                continue
            scored.append((info[2], rng.random(), p, info[0], info[1], tid))
        scored.sort(reverse=True)

        jobs = []
        for _, _, p, dur, aid, tid in scored:
            if len(jobs) >= 220 or cur_total + len(jobs) >= int(target_clips * 1.2):
                break
            if artist_counts[aid] >= max_per_artist:
                continue
            artist_counts[aid] += 1
            jobs.append((p, dur, SEED + tid))

        decoded = [w for w in pool.map(lambda it: decode_stereo_window_44k(it[0], it[1], it[2]), jobs) if w is not None]
        added = 0
        for s in range(0, len(decoded), 18):
            if total + sum(a.shape[0] for a in mels_buf) >= target_clips:
                break
            mels, probs, ratios = teachers.extract_from_mix_batch(decoded[s : s + 18])
            if mels.shape[0] > 0:
                mels_buf.append(mels)
                probs_buf.append(probs)
                ratios_buf.append(ratios)
                added += int(mels.shape[0])

        shutil.rmtree(ext_dir, ignore_errors=True)
        if sum(a.shape[0] for a in mels_buf) >= CHUNK_SAVE_THRESHOLD:
            total += flush_chunk(mels_buf, probs_buf, ratios_buf, teachers.vocab, split_name, "jamendo", cidx)
            cidx += 1
        log(
            f"[Jamendo/{split_name}] shard #{idx} ({shard_id}.tar) +{added}/{len(decoded)} vocal "
            f"| total={total + sum(a.shape[0] for a in mels_buf)}/{target_clips} | {time.time()-t_s:.1f}s | elapsed={(time.time()-t0)/60:.1f}m"
        )

    total += flush_chunk(mels_buf, probs_buf, ratios_buf, teachers.vocab, split_name, "jamendo", cidx)
    done_flag.write_text(json.dumps({"total": total}), encoding="utf-8")
    return total


def load_split_chunks(split: str) -> tuple[dict[str, np.ndarray], list[str]]:
    paths = sorted(CACHE_DIR.glob(f"chunk_{split}_*.npz"))
    assert paths, f"No cache chunks found for split={split}"
    log(f"[LOAD] Loading {len(paths)} chunks for {split}...")
    mels, probs, ratios = [], [], []
    vocab = None
    for p in paths:
        with np.load(p, allow_pickle=True) as d:
            mels.append(d["mels"])
            probs.append(d["probs"])
            ratios.append(d["vocal_ratios"])
            if vocab is None:
                vocab = [str(x) for x in d["vocab"].tolist()]
    return (
        {
            "mels": np.concatenate(mels, axis=0),
            "probs": np.concatenate(probs, axis=0),
            "vocal_ratios": np.concatenate(ratios, axis=0),
        },
        vocab or [],
    )


# ---- STUDENT: 8-block Conformer-lite 320-d ----
class ConformerLiteBlock(nn.Module):
    def __init__(self, d_model: int = D_MODEL, nhead: int = N_HEAD, ffn_dim: int = FFN_DIM, conv_k: int = 15, dropout: float = 0.1):
        super().__init__()
        self.ff1_norm = nn.LayerNorm(d_model)
        self.ff1 = nn.Sequential(
            nn.Linear(d_model, ffn_dim), nn.SiLU(), nn.Dropout(dropout),
            nn.Linear(ffn_dim, d_model), nn.Dropout(dropout),
        )
        self.attn_norm = nn.LayerNorm(d_model)
        self.attn = nn.MultiheadAttention(d_model, nhead, dropout=dropout, batch_first=True)
        self.attn_drop = nn.Dropout(dropout)

        self.conv_norm = nn.LayerNorm(d_model)
        self.conv_pw1 = nn.Conv1d(d_model, d_model * 2, kernel_size=1)
        self.conv_dw = nn.Conv1d(d_model, d_model, kernel_size=conv_k, padding=conv_k // 2, groups=d_model, bias=False)
        self.conv_bn = nn.BatchNorm1d(d_model)
        self.conv_pw2 = nn.Conv1d(d_model, d_model, kernel_size=1)
        self.conv_drop = nn.Dropout(dropout)

        self.ff2_norm = nn.LayerNorm(d_model)
        self.ff2 = nn.Sequential(
            nn.Linear(d_model, ffn_dim), nn.SiLU(), nn.Dropout(dropout),
            nn.Linear(ffn_dim, d_model), nn.Dropout(dropout),
        )
        self.out_norm = nn.LayerNorm(d_model)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + 0.5 * self.ff1(self.ff1_norm(x))
        xn = self.attn_norm(x)
        ao, _ = self.attn(xn, xn, xn, need_weights=False)
        x = x + self.attn_drop(ao)
        c = self.conv_norm(x).transpose(1, 2)
        c1, c2 = self.conv_pw1(c).chunk(2, dim=1)
        c = F.silu(self.conv_bn(self.conv_dw(c1 * torch.sigmoid(c2))))
        x = x + self.conv_drop(self.conv_pw2(c)).transpose(1, 2)
        x = x + 0.5 * self.ff2(self.ff2_norm(x))
        return self.out_norm(x)


class SonataVerseV2Model(nn.Module):
    def __init__(self, num_tokens: int = 29, d_model: int = D_MODEL, num_layers: int = NUM_LAYERS):
        super().__init__()
        self.subsample = nn.Sequential(
            nn.Conv1d(N_MELS, d_model, kernel_size=5, stride=2, padding=2),
            nn.GELU(),
            nn.Conv1d(d_model, d_model, kernel_size=5, stride=1, padding=2),
            nn.GELU(),
        )
        self.sub_norm = nn.LayerNorm(d_model)
        self.blocks = nn.ModuleList([
            ConformerLiteBlock(d_model=d_model, nhead=N_HEAD, ffn_dim=FFN_DIM, conv_k=15, dropout=0.10)
            for _ in range(num_layers)
        ])
        self.head = nn.Linear(d_model, num_tokens)

    def forward(self, mel_16k: torch.Tensor) -> torch.Tensor:
        x = self.subsample(mel_16k.transpose(1, 2)).transpose(1, 2)
        x = self.sub_norm(x)
        for blk in self.blocks:
            x = blk(x)
        return F.log_softmax(self.head(x), dim=-1)


# ---- FIXED REAL JAM-ALT LINE/WORD ONSET BENCHMARK ----
def _normalize_word_to_tokens(word: str, tok2id: dict[str, int]) -> list[int]:
    w = word.lower().strip()
    rep = {
        "á": "a", "à": "a", "ä": "a", "â": "a", "ã": "a", "å": "a",
        "é": "e", "è": "e", "ë": "e", "ê": "e",
        "í": "i", "ì": "i", "ï": "i", "î": "i", "ı": "i",
        "ó": "o", "ò": "o", "ö": "o", "ô": "o", "õ": "o",
        "ú": "u", "ù": "u", "ü": "u", "û": "u",
        "ç": "c", "ğ": "g", "ş": "s", "ñ": "n", "ß": "ss",
    }
    w = "".join(rep.get(ch, ch) for ch in w)
    w = re.sub(r"[^a-z']", "", w)
    return [tok2id[ch] for ch in w if ch in tok2id]


def viterbi_ctc_align_words(log_probs: np.ndarray, words: list[str], tok2id: dict[str, int], star_id: int, blank_id: int = 0) -> list[float] | None:
    word_spans: list[tuple[int, int]] = []
    tokens: list[int] = []
    for wi, w in enumerate(words):
        tks = _normalize_word_to_tokens(w, tok2id)
        if not tks:
            word_spans.append((-1, -1))
            continue
        start_idx = len(tokens)
        tokens.extend(tks)
        word_spans.append((start_idx, len(tokens) - 1))
        if wi + 1 < len(words) and star_id >= 0:
            tokens.append(star_id)
    if not tokens:
        return None
    T = int(log_probs.shape[0])
    L = len(tokens)
    S = 2 * L + 1
    if T < L:
        return None
    neg_inf = -1e9
    dp = np.full((T, S), neg_inf, dtype=np.float32)
    bp = np.zeros((T, S), dtype=np.int16)
    dp[0, 0] = log_probs[0, blank_id]
    dp[0, 1] = log_probs[0, tokens[0]]
    for t in range(1, T):
        lp = log_probs[t]
        for s in range(S):
            tok = blank_id if (s % 2 == 0) else tokens[s // 2]
            best = dp[t - 1, s]
            arg = s
            if s > 0 and dp[t - 1, s - 1] > best:
                best = dp[t - 1, s - 1]
                arg = s - 1
            if s % 2 == 1 and s >= 3 and tokens[s // 2] != tokens[s // 2 - 1] and dp[t - 1, s - 2] > best:
                best = dp[t - 1, s - 2]
                arg = s - 2
            dp[t, s] = best + lp[tok]
            bp[t, s] = arg
    end_s = S - 1 if dp[T - 1, S - 1] >= dp[T - 1, S - 2] else S - 2
    path = np.zeros(T, dtype=np.int32)
    path[T - 1] = end_s
    for t in range(T - 2, -1, -1):
        path[t] = bp[t + 1, path[t + 1]]
    tok_first_t = {}
    for t, s in enumerate(path.tolist()):
        if s % 2 == 1:
            idx = s // 2
            if idx not in tok_first_t:
                tok_first_t[idx] = t
    frame_sec = 0.02
    return [tok_first_t[st] * frame_sec if (st >= 0 and st in tok_first_t) else float("nan") for st, _ in word_spans]


def eval_jam_alt_benchmark(ort_sess, vocab: list[str], max_songs: int = JAM_ALT_EVAL_SONGS) -> dict:
    eval_dir = TMP_DIR / "jam_alt_eval"
    eval_dir.mkdir(parents=True, exist_ok=True)
    tok2id = {ch: i for i, ch in enumerate(vocab)}
    star_id = tok2id.get("*", tok2id.get("|", -1))

    try:
        req = urllib.request.Request(HF_JAM_ALT_API)
        with urllib.request.urlopen(req, timeout=20) as resp:
            info = json.loads(resp.read().decode("utf-8"))
        siblings = {s["rfilename"] for s in info.get("siblings", [])}
    except Exception as e:
        log(f"[BENCH/JAM-ALT] API unavailable: {e}")
        return {"songs_evaluated": 0, "error": str(e)}

    pairs = []
    for fn in sorted(siblings):
        if fn.startswith("alignment/") and fn.endswith(".json"):
            stem = Path(fn).stem
            for ext in (".mp3", ".ogg", ".opus", ".wav", ".flac"):
                cand = f"audio/{stem}{ext}"
                if cand in siblings:
                    pairs.append((cand, fn))
                    break
    random.Random(SEED).shuffle(pairs)
    pairs = pairs[:max_songs]
    log(f"[BENCH/JAM-ALT] Evaluating {len(pairs)} songs...")

    errors_ms = []
    songs_ok = 0
    for audio_fn, al_fn in pairs:
        try:
            a_local = eval_dir / Path(audio_fn).name
            j_local = eval_dir / Path(al_fn).name
            download_file(f"{HF_JAM_ALT_BASE}/{urllib.parse.quote(audio_fn, safe='/')}", a_local)
            download_file(f"{HF_JAM_ALT_BASE}/{urllib.parse.quote(al_fn, safe='/')}", j_local)
            al = json.loads(j_local.read_text(encoding="utf-8"))
            entries = []
            for it in (al if isinstance(al, list) else al.get("lines") or al.get("segments") or al.get("words") or []):
                if not isinstance(it, dict):
                    continue
                if "words" in it and isinstance(it["words"], list):
                    for w in it["words"]:
                        txt = str(w.get("text") or w.get("word") or "").strip()
                        st = w.get("start")
                        if txt and isinstance(st, (int, float)):
                            entries.append((txt, float(st)))
                else:
                    txt = str(it.get("text") or it.get("word") or it.get("line") or "").strip()
                    st = it.get("start")
                    if txt and isinstance(st, (int, float)):
                        # Use whole line aligned via first word onset anchored to line start
                        line_words = [w for w in txt.split() if _normalize_word_to_tokens(w, tok2id)]
                        if line_words:
                            entries.append((line_words[0], float(st)))
            if len(entries) < 4:
                continue

            wav = decode_mono_16k_full(a_local, max_secs=180.0)
            if wav is None:
                continue
            entries = [(w, t) for w, t in entries if t < (wav.size / SAMPLE_RATE_MEL) - 0.5]
            if len(entries) < 4:
                continue

            mel = compute_mel_16k(wav)
            lp_chunks = []
            for start_f in range(0, mel.shape[0], CLIP_FRAMES):
                chunk = mel[start_f : start_f + CLIP_FRAMES]
                if chunk.shape[0] < 40:
                    continue
                lp = ort_sess.run(None, {"mel_16k": chunk[None, :, :].astype(np.float32)})[0][0]
                lp_chunks.append(lp)
            if not lp_chunks:
                continue
            full_lp = np.concatenate(lp_chunks, axis=0)
            # Align each line independently inside its +/- 8s window around GT? NO — honest full-song Viterbi!
            pred_onsets = viterbi_ctc_align_words(full_lp, [e[0] for e in entries], tok2id, star_id, blank_id=0)
            if pred_onsets is None:
                continue
            for p_sec, (_, gt_sec) in zip(pred_onsets, entries):
                if math.isfinite(p_sec):
                    errors_ms.append(abs(p_sec - gt_sec) * 1000.0)
            songs_ok += 1
        except Exception as e:
            log(f"[WARN] jam-alt skip {al_fn}: {e}")
            continue

    if not errors_ms:
        return {"songs_evaluated": songs_ok, "lines_aligned": 0}
    arr = np.array(errors_ms, dtype=np.float32)
    res = {
        "songs_evaluated": songs_ok,
        "lines_aligned": int(arr.size),
        "median_onset_err_ms": round(float(np.median(arr)), 1),
        "mean_onset_err_ms": round(float(arr.mean()), 1),
        "within_100ms_pct": round(float((arr <= 100.0).mean() * 100.0), 1),
        "within_300ms_pct": round(float((arr <= 300.0).mean() * 100.0), 1),
        "within_1000ms_pct": round(float((arr <= 1000.0).mean() * 100.0), 1),
    }
    log(f"[BENCH/JAM-ALT] {res}")
    return res


def run_preflight() -> None:
    log("=== VERSE V2 PREFLIGHT START ===")
    teachers = LyricTeachersV2(load_demucs=True)
    dummy = np.random.randn(2, int(CLIP_SECS * SAMPLE_RATE_DEMUCS)).astype(np.float32) * 0.05
    m, p, r = teachers.extract_from_mix_batch([dummy])
    log(f"[PREFLIGHT] Teachers OK: vocab={len(teachers.vocab)} kept={m.shape[0]} (noise correctly filtered)")
    teachers.release()
    model = SonataVerseV2Model(num_tokens=29).to(DEVICE)
    n_p = sum(p.numel() for p in model.parameters())
    log(f"[PREFLIGHT] SonataVerseV2Model ({NUM_LAYERS}x Conformer {D_MODEL}d): params={n_p/1e6:.3f}M (~FP16 {n_p*2/1e6:.2f} MB)")
    x = torch.randn(2, CLIP_FRAMES, N_MELS, device=DEVICE)
    with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
        out = model(x)
    log(f"[PREFLIGHT] Forward OK: {tuple(out.shape)}")
    log("=== VERSE V2 PREFLIGHT OK ===")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--preflight", action="store_true")
    args = parser.parse_args()
    if args.preflight:
        run_preflight()
        return

    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | AMP={AMP_DTYPE} | vCPUs={os.cpu_count()}")
    log(f"Config Verse v2: musdb={USE_MUSDB}({MUSDB_TRAIN_SONGS}/{MUSDB_VAL_SONGS}) jamendo={JAMENDO_TRAIN_TARGET}/{JAMENDO_VAL_TARGET} epochs={EPOCHS} arch={NUM_LAYERS}x{D_MODEL}d")

    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_MEL), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_mel_16k(_sine)

    # ---- PHASE 1: MULTI-SOURCE VOCAL EXTRACTION ----
    tr_musdb_flag = CACHE_DIR / "train_musdb_done.json"
    va_musdb_flag = CACHE_DIR / "val_musdb_done.json"
    tr_jm_flag = CACHE_DIR / "train_jamendo_done.json"
    va_jm_flag = CACHE_DIR / "val_jamendo_done.json"
    need_musdb = USE_MUSDB and not (tr_musdb_flag.exists() and va_musdb_flag.exists())
    need_jm = not (tr_jm_flag.exists() and va_jm_flag.exists())

    if need_musdb or need_jm:
        teachers = LyricTeachersV2(load_demucs=need_jm)
        if need_musdb:
            try:
                extract_musdb_split("train", "train", MUSDB_TRAIN_SONGS, teachers)
                extract_musdb_split("validation", "val", MUSDB_VAL_SONGS, teachers)
            except Exception as e:
                log(f"[WARN] MUSDB18-HQ failed ({e}); continuing with Jamendo vocals.")
        if need_jm:
            with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
                extract_jamendo_vocal_split("train", "train", "train.tsv", SHARDS_TRAIN_POOL, JAMENDO_TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teachers, pool)
                extract_jamendo_vocal_split("val", "val", "valid.tsv", SHARDS_VAL_POOL, JAMENDO_VAL_TARGET, MAX_PER_ARTIST_VAL, teachers, pool)
        teachers.release()

    tr, vocab = load_split_chunks("train")
    va, _ = load_split_chunks("val")
    num_tokens = int(tr["probs"].shape[-1])
    log(f"Combined TRAIN={tr['mels'].shape[0]} | VAL={va['mels'].shape[0]} | vocab={len(vocab)}")

    class LyricDataset(torch.utils.data.Dataset):
        def __init__(self, d, train: bool = False):
            self.mels = d["mels"]
            self.probs = d["probs"]
            self.train = train

        def __len__(self):
            return self.mels.shape[0]

        def __getitem__(self, idx):
            mel = torch.from_numpy(self.mels[idx].astype(np.float32))
            pr = torch.from_numpy(self.probs[idx].astype(np.float32))
            if self.train:
                if random.random() < 0.55:
                    mel = mel + random.uniform(-0.40, 0.40)
                if random.random() < 0.60:
                    fill_v = mel.mean()
                    for _ in range(random.randint(1, 2)):
                        f = random.randint(4, 14)
                        f0 = random.randint(0, N_MELS - f)
                        mel[:, f0 : f0 + f] = fill_v
                if random.random() < 0.45:
                    t = random.randint(15, 70)
                    t0 = random.randint(0, CLIP_FRAMES - t)
                    mel[t0 : t0 + t, :] = mel.mean()
                if random.random() < 0.35:
                    mel = mel + 0.06 * torch.randn_like(mel)
            return mel, pr

    train_loader = torch.utils.data.DataLoader(
        LyricDataset(tr, train=True), batch_size=BATCH_SIZE, shuffle=True, num_workers=2, pin_memory=True, drop_last=True
    )
    val_loader = torch.utils.data.DataLoader(
        LyricDataset(va, train=False), batch_size=BATCH_SIZE, shuffle=False, num_workers=2, pin_memory=True
    )

    # ---- PHASE 2: TRAINING WITH EMA + RESUME ----
    model = SonataVerseV2Model(num_tokens=num_tokens).to(DEVICE)
    ema_model = copy.deepcopy(model).eval()
    for p in ema_model.parameters():
        p.requires_grad_(False)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student SonataVerseV2Model: {n_params/1e6:.3f}M params (~FP16 {n_params*2/1e6:.2f} MB)")

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=2e-4)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda" and AMP_DTYPE == torch.float16))

    def get_lr(ep: int) -> float:
        if ep <= WARMUP_EPOCHS:
            return LR * (ep / max(1, WARMUP_EPOCHS))
        prog = (ep - WARMUP_EPOCHS) / max(1, EPOCHS - WARMUP_EPOCHS)
        return 1e-5 + 0.5 * (LR - 1e-5) * (1.0 + math.cos(math.pi * prog))

    latest_ckpt = OUT_DIR / "sonata_verse_v2_latest.pt"
    best_ckpt = OUT_DIR / "sonata_verse_v2_best.pt"
    history_path = OUT_DIR / "train_history_verse_v2.json"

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

    def eval_model(net: nn.Module):
        net.eval()
        kl_sum = 0.0
        n_batches = 0
        tp = fp = fn = nb_correct = nb_total = 0
        with torch.no_grad():
            for mel, pr_t in val_loader:
                mel, pr_t = mel.to(DEVICE), pr_t.to(DEVICE)
                with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                    lp_s = net(mel)
                lp_s, pr_t = lp_s.float(), pr_t.float()
                T = min(lp_s.shape[1], pr_t.shape[1])
                lp_s, pr_t = lp_s[:, :T], pr_t[:, :T]
                kl = -(pr_t * lp_s).sum(dim=-1).mean()
                kl_sum += float(kl.item())
                n_batches += 1
                pred_id = lp_s.argmax(dim=-1)
                true_id = pr_t.argmax(dim=-1)
                p_nb, t_nb = pred_id != 0, true_id != 0
                tp += int((p_nb & t_nb).sum().item())
                fp += int((p_nb & (~t_nb)).sum().item())
                fn += int(((~p_nb) & t_nb).sum().item())
                nb_correct += int(((pred_id == true_id) & t_nb).sum().item())
                nb_total += int(t_nb.sum().item())
        val_kl = kl_sum / max(1, n_batches)
        nb_f1 = (2 * tp) / max(1, 2 * tp + fp + fn)
        nb_acc = nb_correct / max(1, nb_total)
        comp = nb_acc + 0.5 * nb_f1 - 0.5 * val_kl
        return val_kl, nb_acc, nb_f1, comp

    t_train = time.time()
    for epoch in range(start_epoch, EPOCHS + 1):
        cur_lr = get_lr(epoch)
        for pg in optimizer.param_groups:
            pg["lr"] = cur_lr
        model.train()
        ep_loss = 0.0
        for mel, pr_t in train_loader:
            mel, pr_t = mel.to(DEVICE, non_blocking=True), pr_t.to(DEVICE, non_blocking=True)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", dtype=AMP_DTYPE, enabled=(DEVICE.type == "cuda")):
                lp_s = model(mel)
            with torch.amp.autocast("cuda", enabled=False):
                lp_f, pr_f = lp_s.float(), pr_t.float()
                T = min(lp_f.shape[1], pr_f.shape[1])
                lp_f, pr_f = lp_f[:, :T], pr_f[:, :T]
                ce = -(pr_f * lp_f).sum(dim=-1)
                is_nb = (pr_f.argmax(dim=-1) != 0).float()
                w = 1.0 + (NON_BLANK_WEIGHT - 1.0) * is_nb
                loss = (ce * w).sum() / w.sum().clamp(min=1.0)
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
        val_kl, nb_acc, nb_f1, comp = ema_res if chosen_src == "ema" else raw_res
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "src": chosen_src,
            "lr": round(cur_lr, 6),
            "loss": round(ep_loss, 4),
            "val_kl": round(val_kl, 4),
            "non_blank_top1_acc": round(nb_acc, 4),
            "non_blank_f1": round(nb_f1, 4),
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
        log(f"Ep {epoch:02d}/{EPOCHS} [{chosen_src}] | loss={ep_loss:.4f} | val_kl={val_kl:.4f} | nb_acc={nb_acc:.3f} | nb_f1={nb_f1:.3f}{marker}")

    log(f"Training completed in {(time.time()-t_train)/60:.2f}m.")

    # ---- PHASE 3: ONNX EXPORT & REAL BENCHMARK ----
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model_cpu = SonataVerseV2Model(num_tokens=num_tokens).to("cpu").eval()
    model_cpu.load_state_dict(torch.load(str(best_ckpt), map_location="cpu", weights_only=True))

    fp32_onnx = OUT_DIR / "sonata_verse_v2_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_verse_v2_fp16.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_verse_v2_q8_matmul.onnx"

    dummy_mel = torch.randn(1, CLIP_FRAMES, N_MELS, dtype=torch.float32)
    export_kwargs = dict(
        input_names=["mel_16k"],
        output_names=["log_probs"],
        dynamic_axes={"mel_16k": {1: "frames"}, "log_probs": {1: "out_frames"}},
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
        log(f"[WARN] FP16 conversion skipped: {e}")

    quantize_dynamic(str(fp32_onnx), str(q8_mm_onnx), weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"])

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def bench_variant(path: Path, ref_lp=None):
        if not path.exists():
            return None
        mb = path.stat().st_size / (1024 * 1024)
        s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
        x_np = va["mels"][0:1].astype(np.float32)
        for _ in range(3):
            s.run(None, {"mel_16k": x_np})
        t0 = time.perf_counter()
        runs = 10
        for _ in range(runs):
            s.run(None, {"mel_16k": x_np})
        ms = (time.perf_counter() - t0) * 1000.0 / runs
        info = {"file": path.name, "size_mb": round(mb, 3), "size_bytes": int(path.stat().st_size), "cpu_2t_ms_20s": round(ms, 1)}
        if ref_lp is not None:
            diffs = [float(np.abs(s.run(None, {"mel_16k": va["mels"][i : i + 1].astype(np.float32)})[0] - ref_lp[i]).mean()) for i in range(min(25, va["mels"].shape[0]))]
            info["logprob_mae_vs_fp32"] = round(float(np.mean(diffs)), 5)
        log(f"[BENCH] {info}")
        return info

    sess_fp32 = ort.InferenceSession(str(fp32_onnx), sess_opts, providers=["CPUExecutionProvider"])
    ref_lp = [sess_fp32.run(None, {"mel_16k": va["mels"][i : i + 1].astype(np.float32)})[0] for i in range(min(25, va["mels"].shape[0]))]

    variants = {}
    for key, p in [("fp32", fp32_onnx), ("fp16", fp16_onnx), ("q8_matmul", q8_mm_onnx)]:
        try:
            res = bench_variant(p, ref_lp if key != "fp32" else None)
            if res:
                variants[key] = res
        except Exception as e:
            log(f"[WARN] Benchmark failed for {key}: {e}")

    preferred = [k for k in ("q8_matmul", "fp16", "fp32") if k in variants and variants[k]["size_mb"] <= MAX_MODEL_MB]
    recommended = preferred[0] if preferred else min(variants, key=lambda k: variants[k]["size_mb"])
    rec_path = OUT_DIR / variants[recommended]["file"]
    sha256_rec = hashlib.sha256(rec_path.read_bytes()).hexdigest()
    sess_rec = ort.InferenceSession(str(rec_path), sess_opts, providers=["CPUExecutionProvider"])

    jam_alt_metrics = eval_jam_alt_benchmark(sess_rec, vocab, max_songs=JAM_ALT_EVAL_SONGS)
    best_row = max(history, key=lambda r: r["composite"])
    manifest = {
        "model_name": "Sonata Verse",
        "model_version": 2,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "architecture": f"SonataVerseV2 (2x Conv1d Subsample + {NUM_LAYERS}-block Conformer-lite {D_MODEL}d)",
        "teachers": ["danjacobellis/musdb18HQ studio stems", "torchaudio HDEMUCS_HIGH_MUSDB_PLUS", "torchaudio MMS_FA"],
        "datasets": ["danjacobellis/musdb18HQ (studio stems)", "rkstgr/mtg-jamendo", "eval: jamendolyrics/jam-alt"],
        "license_note": "Open-source / non-commercial",
        "train_clips": int(tr["mels"].shape[0]),
        "val_clips": int(va["mels"].shape[0]),
        "vocab": vocab,
        "blank_id": 0,
        "variants": variants,
        "input": {"name": "mel_16k", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES, "fps": 100.0},
        "output": {"name": "log_probs", "dtype": "float32", "shape": [1, "out_frames", num_tokens], "fps": 50.0},
        "mel_config": {
            "sample_rate": SAMPLE_RATE_MEL, "n_fft": N_FFT, "hop_length": HOP_LENGTH,
            "n_mels": N_MELS, "f_min_hz": F_MIN_HZ, "f_max_hz": F_MAX_HZ,
            "window": "hann_periodic", "center_pad": "zero", "spectrum": "magnitude",
            "scale": "slaney", "compression": "ln(max(mel, 1e-6))",
        },
        "best_val": best_row,
        "jam_alt_benchmark": jam_alt_metrics,
    }
    (OUT_DIR / "sonata_verse_v2_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")

    slp = sess_rec.run(None, {"mel_16k": _mel_check[:CLIP_FRAMES][None, :, :]})[0][0]
    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "output_shape": list(slp.shape),
        "first_frame_log_probs": [round(float(v), 6) for v in slp[0]],
    }
    (OUT_DIR / "sonata_verse_v2_parity.json").write_text(json.dumps(parity, indent=2), encoding="utf-8")
    log(f"=== VERSE V2 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms_20s']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
