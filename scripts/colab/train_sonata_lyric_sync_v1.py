#!/usr/bin/env python3
"""Headless Colab training script for Sonata Lyric Sync v1 (Multilingual CTC Forced Aligner).

Distills torchaudio.pipelines.MMS_FA (300M, 1,130+ languages, 29-token Romanized CTC alphabet)
running on clean HDEMUCS-separated vocals into a compact Conformer-lite student (~15-19 MB FP16 / ~8-11 MB INT8)
that runs directly on raw full-mix 16 kHz 80-bin log-Mel spectrograms (no runtime vocal separation needed!).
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
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.parse
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchaudio

# ---- CONFIG ----
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_verse_v1"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path("/content/tmp_verse_v1")

MAX_MODEL_MB = float(os.environ.get("SONATA_MAX_MB", "25.0"))

# Pure-Rust-friendly 16 kHz 80-bin log-Mel frontend (100 fps -> 2x conv subsample -> 50 fps CTC)
SAMPLE_RATE_MEL = 16000
SAMPLE_RATE_DEMUCS = 44100
N_FFT = 400
HOP_LENGTH = 160   # 100 fps
N_MELS = 80
F_MIN_HZ = 0.0
F_MAX_HZ = 8000.0
CLIP_SECS = 20.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_MEL / HOP_LENGTH))  # 2000

TRAIN_TARGET = int(os.environ.get("SONATA_LYRIC_TRAIN", "3000"))
VAL_TARGET = int(os.environ.get("SONATA_LYRIC_VAL", "300"))
MAX_PER_ARTIST_TRAIN = 5
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22

DEMUCS_BATCH_SIZE = int(os.environ.get("SONATA_DEMUCS_BS", "2"))
# torchaudio's MMS_FA wrapper expands a singleton alignment tensor internally;
# batch-1 keeps tensor shapes valid across the Colab runtime versions.
MMS_BATCH_SIZE = 1
EPOCHS = int(os.environ.get("SONATA_EPOCHS", "35"))
BATCH_SIZE = int(os.environ.get("SONATA_BS", "24"))
LR = float(os.environ.get("SONATA_LR", "1.2e-3"))
NON_BLANK_WEIGHT = 3.5
SEED = 42

HF_JAMENDO = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"
HF_JAM_ALT_API = "https://huggingface.co/api/datasets/jamendolyrics/jam-alt"
HF_JAM_ALT_BASE = "https://huggingface.co/datasets/jamendolyrics/jam-alt/resolve/main"
JAM_ALT_EVAL_SONGS = 24
DECODE_WORKERS = min(8, max(2, (os.cpu_count() or 2)))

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


# ---- SIMPLE PURE-RUST-FRIENDLY 16 kHz 80-bin LOG-MEL ----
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
        "-ar", str(SAMPLE_RATE_DEMUCS),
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
    stereo = raw.reshape(-1, 2).T
    if stereo.shape[1] < SAMPLE_RATE_DEMUCS * 15 or not np.isfinite(stereo).all():
        return None
    stereo = crop_or_pad_stereo(stereo, int(CLIP_SECS * SAMPLE_RATE_DEMUCS))
    if float(np.max(np.abs(stereo))) < 1e-4:
        return None
    return stereo


def decode_mono_16k_full(path: Path, max_secs: float = 240.0) -> np.ndarray | None:
    cmd = [
        "ffmpeg", "-nostdin", "-v", "error",
        "-t", f"{max_secs:.2f}",
        "-i", str(path),
        "-f", "f32le",
        "-ac", "1",
        "-ar", str(SAMPLE_RATE_MEL),
        "-",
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


# ---- TEACHERS: HDEMUCS (vocals) + MMS_FA (multilingual CTC) ----
class LyricTeachers:
    def __init__(self) -> None:
        log("[TEACHER] Loading HDEMUCS_HIGH_MUSDB_PLUS...")
        d_bundle = torchaudio.pipelines.HDEMUCS_HIGH_MUSDB_PLUS
        self.demucs = d_bundle.get_model().to(DEVICE).eval()
        self.vocal_idx = self.demucs.sources.index("vocals")

        log("[TEACHER] Loading MMS_FA (multilingual 1,130+ languages CTC aligner)...")
        m_bundle = torchaudio.pipelines.MMS_FA
        self.mms = m_bundle.get_model().to(DEVICE).eval()
        self.vocab = list(m_bundle.get_labels())
        self.resampler_16k = torchaudio.transforms.Resample(SAMPLE_RATE_DEMUCS, SAMPLE_RATE_MEL)

        # Measure exact output length for CLIP_SECS audio
        with torch.no_grad():
            dummy = torch.zeros(1, int(CLIP_SECS * SAMPLE_RATE_MEL), device=DEVICE)
            em, _ = self.mms(dummy)
            self.ctc_frames = int(em.shape[1])
            self.num_tokens = int(em.shape[2])
        log(f"[TEACHER] MMS_FA OK! vocab={len(self.vocab)} tokens={self.num_tokens} ctc_frames={self.ctc_frames} (~{self.ctc_frames/CLIP_SECS:.1f} fps)")

    def extract_batch(self, stereos_44k: list[np.ndarray]) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        # Separate clean vocal stem on GPU
        voc_monos_16k, mix_mels, voc_ratios = [], [], []
        for s in range(0, len(stereos_44k), DEMUCS_BATCH_SIZE):
            sub = np.stack(stereos_44k[s : s + DEMUCS_BATCH_SIZE], axis=0)
            x = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                sources = self.demucs(x)
            voc = sources[:, self.vocal_idx].float()  # [B, 2, N]
            mix_rms = torch.sqrt((x.float() * x.float()).mean(dim=(1, 2)) + 1e-12)
            voc_rms = torch.sqrt((voc * voc).mean(dim=(1, 2)) + 1e-12)
            ratios = (voc_rms / mix_rms).clamp(0.0, 1.0).cpu().numpy()

            voc_mono = voc.mean(dim=1).cpu()
            mix_mono = x.float().mean(dim=1).cpu()
            voc_16 = self.resampler_16k(voc_mono).numpy()
            mix_16 = self.resampler_16k(mix_mono).numpy()
            target_len = int(CLIP_SECS * SAMPLE_RATE_MEL)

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

        # Run MMS_FA on clean vocal stems
        probs_list = []
        for s in range(0, len(voc_monos_16k), MMS_BATCH_SIZE):
            sub = np.stack(voc_monos_16k[s : s + MMS_BATCH_SIZE], axis=0)
            vt = torch.from_numpy(sub).to(DEVICE)
            with torch.no_grad(), torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                em, _ = self.mms(vt)
                pr = torch.softmax(em.float(), dim=-1)
            probs_list.append(pr.cpu().numpy().astype(np.float16))

        probs = np.concatenate(probs_list, axis=0)
        # Keep only vocal-present clips (vocal_ratio >= 0.02 and non-blank >= 2%)
        mels_arr = np.stack(mix_mels, axis=0)
        ratios_arr = np.array(voc_ratios, dtype=np.float32)
        non_blank_frac = (probs.argmax(axis=-1) != 0).mean(axis=1)
        keep = (ratios_arr >= 0.02) & (non_blank_frac >= 0.02)
        return mels_arr[keep], probs[keep], ratios_arr[keep]

    def release(self) -> None:
        del self.demucs, self.mms
        torch.cuda.empty_cache()


def extract_jamendo_vocal_split(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    target_tracks: int,
    max_per_artist: int,
    teachers: LyricTeachers,
    pool: ThreadPoolExecutor,
) -> Path:
    out_path = CACHE_DIR / f"lyric_{split_name}_{target_tracks}_v1.npz"
    if out_path.exists():
        log(f"[CACHE] {out_path} exists.")
        return out_path

    tsv_path = TMP_DIR / tsv_name
    download_file(f"{HF_JAMENDO}/raw/main/{tsv_name}", tsv_path)
    meta = {}
    skipped_inst = 0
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
            insts = parse_tag_list(row.get("instruments", ""))
            genres = parse_tag_list(row.get("genres", ""))
            moods = parse_tag_list(row.get("moods", ""))
            all_t = set(insts + genres + moods)
            has_vocal_hint = any(k in all_t for k in ("voice", "vocal", "vocals", "singing", "choir", "rap", "pop", "rock", "hiphop", "metal", "folk", "rnb", "soul", "indie"))
            if "instrumental" in all_t and not any(k in all_t for k in ("voice", "vocal", "vocals", "singing")):
                skipped_inst += 1
                continue
            meta[tid] = (dur, aid, 1 if has_vocal_hint else 0)
    log(f"[META] {tsv_name}: {len(meta)} vocal-candidate tracks (skipped {skipped_inst} instrumental-tagged)")

    rng = random.Random(SEED + (303 if split_name == "train" else 404))
    shard_ids = list(range(shard_pool))
    rng.shuffle(shard_ids)

    all_mels, all_probs, all_ratios = [], [], []
    artist_counts: Counter[int] = Counter()
    kept_total = 0
    t0 = time.time()

    for idx, shard_id in enumerate(shard_ids, start=1):
        if kept_total >= target_tracks:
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
        # Prefer tracks with explicit vocal/pop/rock/hiphop hints first inside shard
        scored_files = []
        for p in opus_files:
            try:
                tid = int(p.stem)
            except ValueError:
                continue
            info = meta.get(tid)
            if info is None:
                continue
            scored_files.append((info[2], rng.random(), p, info[0], info[1]))
        scored_files.sort(reverse=True)

        jobs = []
        for _, _, p, dur, aid in scored_files:
            if len(jobs) >= 180 or kept_total + len(jobs) >= int(target_tracks * 1.15):
                break
            if artist_counts[aid] >= max_per_artist:
                continue
            artist_counts[aid] += 1
            jobs.append((p, dur))

        decoded = [w for w in pool.map(lambda it: decode_stereo_center_44k(it[0], it[1]), jobs) if w is not None]
        added = 0
        for s in range(0, len(decoded), 16):
            if kept_total >= target_tracks:
                break
            batch = decoded[s : s + 16]
            mels, probs, ratios = teachers.extract_batch(batch)
            if mels.shape[0] > 0:
                need = min(mels.shape[0], target_tracks - kept_total)
                all_mels.append(mels[:need])
                all_probs.append(probs[:need])
                all_ratios.append(ratios[:need])
                added += need
                kept_total += need

        shutil.rmtree(ext_dir, ignore_errors=True)
        log(
            f"[Lyric/{split_name}] shard #{idx} ({shard_id}.tar) +{added}/{len(decoded)} vocal "
            f"| total={kept_total}/{target_tracks} | artists={len(artist_counts)} "
            f"| {time.time()-t_s:.1f}s | elapsed={(time.time()-t0)/60:.1f}m"
        )

    assert kept_total > 0, f"No vocal tracks extracted for {split_name}"
    np.savez(
        out_path,
        mels=np.concatenate(all_mels, axis=0),
        probs=np.concatenate(all_probs, axis=0),
        vocal_ratios=np.concatenate(all_ratios, axis=0),
        vocab=np.array(teachers.vocab, dtype=object),
    )
    log(f"[SAVED] {out_path} ({kept_total} clips, {out_path.stat().st_size / 1e6:.1f} MB)")
    return out_path


# ---- STUDENT: 6-block Conformer-lite (pure opset-17 ONNX, ~15-19 MB FP16 / ~8-11 MB INT8) ----
class ConformerLiteBlock(nn.Module):
    def __init__(self, d_model: int = 256, nhead: int = 4, ffn_dim: int = 768, conv_k: int = 15, dropout: float = 0.1):
        super().__init__()
        self.ff1_norm = nn.LayerNorm(d_model)
        self.ff1 = nn.Sequential(
            nn.Linear(d_model, ffn_dim),
            nn.SiLU(),
            nn.Dropout(dropout),
            nn.Linear(ffn_dim, d_model),
            nn.Dropout(dropout),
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
            nn.Linear(d_model, ffn_dim),
            nn.SiLU(),
            nn.Dropout(dropout),
            nn.Linear(ffn_dim, d_model),
            nn.Dropout(dropout),
        )
        self.out_norm = nn.LayerNorm(d_model)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = x + 0.5 * self.ff1(self.ff1_norm(x))
        xn = self.attn_norm(x)
        ao, _ = self.attn(xn, xn, xn, need_weights=False)
        x = x + self.attn_drop(ao)

        c = self.conv_norm(x).transpose(1, 2)  # [B, D, T]
        c = self.conv_pw1(c)
        c1, c2 = c.chunk(2, dim=1)
        c = c1 * torch.sigmoid(c2)  # GLU (opset-17 native)
        c = F.silu(self.conv_bn(self.conv_dw(c)))
        c = self.conv_drop(self.conv_pw2(c)).transpose(1, 2)
        x = x + c

        x = x + 0.5 * self.ff2(self.ff2_norm(x))
        return self.out_norm(x)


class SonataLyricSyncV1Model(nn.Module):
    def __init__(self, num_tokens: int = 29, d_model: int = 256, num_layers: int = 6):
        super().__init__()
        self.subsample = nn.Sequential(
            nn.Conv1d(N_MELS, d_model, kernel_size=5, stride=2, padding=2),
            nn.GELU(),
            nn.Conv1d(d_model, d_model, kernel_size=5, stride=1, padding=2),
            nn.GELU(),
        )
        self.sub_norm = nn.LayerNorm(d_model)
        self.blocks = nn.ModuleList([ConformerLiteBlock(d_model=d_model, nhead=4, ffn_dim=768, conv_k=15, dropout=0.10) for _ in range(num_layers)])
        self.head = nn.Linear(d_model, num_tokens)

    def forward(self, mel_16k: torch.Tensor) -> torch.Tensor:
        # mel_16k: [B, T, 80] -> [B, T_out, num_tokens] (log_probs)
        x = self.subsample(mel_16k.transpose(1, 2)).transpose(1, 2)
        x = self.sub_norm(x)
        for blk in self.blocks:
            x = blk(x)
        return F.log_softmax(self.head(x), dim=-1)


# ---- REAL JAM-ALT VITERBI CTC ALIGNMENT BENCHMARK ----
def _normalize_word_to_tokens(word: str, tok2id: dict[str, int]) -> list[int]:
    w = word.lower().strip()
    # Simple ASCII transliteration fallback for common accented chars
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
    # Build token sequence with word separators (star_id or space if present)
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
    T, _V = log_probs.shape
    L = len(tokens)
    S = 2 * L + 1
    if T < L:
        return None

    # Standard CTC forced alignment DP in log space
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

    frame_sec = 0.02  # 50 fps
    onsets = []
    for st, _en in word_spans:
        if st >= 0 and st in tok_first_t:
            onsets.append(tok_first_t[st] * frame_sec)
        else:
            onsets.append(float("nan"))
    return onsets


def eval_jam_alt_benchmark(ort_sess, vocab: list[str], max_songs: int = JAM_ALT_EVAL_SONGS) -> dict:
    eval_dir = TMP_DIR / "jam_alt_eval"
    eval_dir.mkdir(parents=True, exist_ok=True)
    tok2id = {ch: i for i, ch in enumerate(vocab)}
    star_id = tok2id.get("*", tok2id.get("|", -1))

    try:
        hf_tok = os.environ.get("HF_TOKEN", "").strip()
        req = urllib.request.Request(HF_JAM_ALT_API)
        if hf_tok:
            req.add_header("Authorization", f"Bearer {hf_tok}")
        with urllib.request.urlopen(req, timeout=20) as resp:
            info = json.loads(resp.read().decode("utf-8"))
        siblings = {s["rfilename"] for s in info.get("siblings", [])}
    except Exception as e:
        log(f"[BENCH/JAM-ALT] API unavailable ({e}); skipping.")
        return {"songs_evaluated": 0, "error": str(e)}

    pairs = []
    for fn in sorted(siblings):
        if fn.startswith("alignment/") and fn.endswith(".json"):
            stem = Path(fn).stem
            audio_fn = f"audio/{stem}.mp3"
            if audio_fn in siblings:
                pairs.append((audio_fn, fn))
    random.Random(SEED).shuffle(pairs)
    pairs = pairs[:max_songs]

    errors_ms = []
    songs_ok = 0
    for audio_fn, al_fn in pairs:
        try:
            a_local = eval_dir / Path(audio_fn).name
            j_local = eval_dir / Path(al_fn).name
            download_file(f"{HF_JAM_ALT_BASE}/{urllib.parse.quote(audio_fn)}", a_local)
            download_file(f"{HF_JAM_ALT_BASE}/{urllib.parse.quote(al_fn)}", j_local)
            al = json.loads(j_local.read_text(encoding="utf-8"))
            # Collect (word, start_sec) across supported jam-alt JSON formats
            entries = []
            items = al if isinstance(al, list) else al.get("lines") or al.get("segments") or al.get("words") or []
            for it in items:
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
                        first_w = txt.split()[0]
                        entries.append((first_w, float(st)))
            if len(entries) < 5:
                continue

            wav = decode_mono_16k_full(a_local, max_secs=180.0)
            if wav is None:
                continue
            entries = [(w, t) for w, t in entries if t < (wav.size / SAMPLE_RATE_MEL) - 0.5]
            if len(entries) < 5:
                continue

            mel = compute_mel_16k(wav)
            # Chunk into 20s windows to keep CPU/memory fast while preserving frame timeline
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
            pred_onsets = viterbi_ctc_align_words(full_lp, [e[0] for e in entries], tok2id, star_id, blank_id=0)
            if pred_onsets is None:
                continue
            for p_sec, (_, gt_sec) in zip(pred_onsets, entries):
                if math.isfinite(p_sec):
                    errors_ms.append(abs(p_sec - gt_sec) * 1000.0)
            songs_ok += 1
        except Exception as e:
            log(f"[WARN] jam-alt eval skip {al_fn}: {e}")
            continue

    if not errors_ms:
        return {"songs_evaluated": songs_ok, "words_aligned": 0}
    arr = np.array(errors_ms, dtype=np.float32)
    res = {
        "songs_evaluated": songs_ok,
        "words_aligned": int(arr.size),
        "median_onset_err_ms": round(float(np.median(arr)), 1),
        "mean_onset_err_ms": round(float(arr.mean()), 1),
        "within_300ms_pct": round(float((arr <= 300.0).mean() * 100.0), 1),
        "within_1000ms_pct": round(float((arr <= 1000.0).mean() * 100.0), 1),
    }
    log(f"[BENCH/JAM-ALT] {res}")
    return res


def main() -> None:
    log(f"Device: {DEVICE} ({torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU'}) | vCPUs={os.cpu_count()} | workers={DECODE_WORKERS}")
    log(f"Config Sonata Verse v1: train={TRAIN_TARGET}, val={VAL_TARGET}, epochs={EPOCHS}, bs={BATCH_SIZE}, max_mb={MAX_MODEL_MB}")

    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_MEL), endpoint=False, dtype=np.float32)
    _sine = (0.25 * np.sin(2.0 * np.pi * 440.0 * _t)).astype(np.float32)
    _mel_check = compute_mel_16k(_sine)
    log(f"Mel16k check shape={_mel_check.shape} min={_mel_check.min():.4f} max={_mel_check.max():.4f} mean={_mel_check.mean():.4f}")

    tr_cache = CACHE_DIR / f"lyric_train_{TRAIN_TARGET}_v1.npz"
    va_cache = CACHE_DIR / f"lyric_validation_{VAL_TARGET}_v1.npz"
    if not (tr_cache.exists() and va_cache.exists()):
        teachers = LyricTeachers()
        with ThreadPoolExecutor(max_workers=DECODE_WORKERS) as pool:
            tr_cache = extract_jamendo_vocal_split("train", "train", "train.tsv", SHARDS_TRAIN_POOL, TRAIN_TARGET, MAX_PER_ARTIST_TRAIN, teachers, pool)
            va_cache = extract_jamendo_vocal_split("validation", "val", "valid.tsv", SHARDS_VAL_POOL, VAL_TARGET, MAX_PER_ARTIST_VAL, teachers, pool)
        teachers.release()
    else:
        log("[CACHE] Lyric Sync caches ready; skipping teacher extraction.")

    tr = np.load(tr_cache, allow_pickle=True)
    va = np.load(va_cache, allow_pickle=True)
    vocab = [str(x) for x in tr["vocab"].tolist()]
    num_tokens = int(tr["probs"].shape[-1])
    log(f"Loaded train={tr['mels'].shape[0]}, val={va['mels'].shape[0]} | probs={tr['probs'].shape} | vocab={len(vocab)}")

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
                if random.random() < 0.5:
                    mel = mel + random.uniform(-0.35, 0.35)
                if random.random() < 0.5:
                    f = random.randint(4, 14)
                    f0 = random.randint(0, N_MELS - f)
                    mel[:, f0 : f0 + f] = mel.mean()
                if random.random() < 0.4:
                    t = random.randint(20, 80)
                    t0 = random.randint(0, CLIP_FRAMES - t)
                    mel[t0 : t0 + t, :] = mel.mean()
                if random.random() < 0.3:
                    mel = mel + 0.05 * torch.randn_like(mel)
            return mel, pr

    train_loader = torch.utils.data.DataLoader(
        LyricDataset(tr, train=True), batch_size=BATCH_SIZE, shuffle=True, num_workers=2, pin_memory=True, drop_last=True
    )
    val_loader = torch.utils.data.DataLoader(
        LyricDataset(va, train=False), batch_size=BATCH_SIZE, shuffle=False, num_workers=2, pin_memory=True
    )

    model = SonataLyricSyncV1Model(num_tokens=num_tokens, d_model=256, num_layers=6).to(DEVICE)
    n_params = sum(p.numel() for p in model.parameters())
    log(f"Student SonataLyricSyncV1Model: {n_params/1e6:.3f}M params (~FP32: {n_params*4/1e6:.2f} MB, ~FP16: {n_params*2/1e6:.2f} MB, ~INT8: {n_params/1e6:.2f} MB)")

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=1e-4)
    warmup_epochs = 2

    def lr_lambda(ep_idx: int) -> float:
        if ep_idx < warmup_epochs:
            return float(ep_idx + 1) / float(warmup_epochs)
        prog = (ep_idx - warmup_epochs) / max(1, EPOCHS - warmup_epochs)
        return 0.02 + 0.98 * 0.5 * (1.0 + math.cos(math.pi * prog))

    scheduler = torch.optim.lr_scheduler.LambdaLR(optimizer, lr_lambda)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda"))

    best_score = -1e9
    best_ckpt = OUT_DIR / "sonata_verse_v1_best.pt"
    history = []

    def eval_epoch():
        model.eval()
        kl_sum = 0.0
        n_batches = 0
        tp = fp = fn = nb_correct = nb_total = 0
        with torch.no_grad():
            for mel, pr_t in val_loader:
                mel, pr_t = mel.to(DEVICE), pr_t.to(DEVICE)
                with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                    lp_s = model(mel)
                lp_s = lp_s.float()
                pr_t = pr_t.float()
                T = min(lp_s.shape[1], pr_t.shape[1])
                lp_s, pr_t = lp_s[:, :T], pr_t[:, :T]
                kl = -(pr_t * lp_s).sum(dim=-1).mean()
                kl_sum += float(kl.item())
                n_batches += 1

                pred_id = lp_s.argmax(dim=-1)
                true_id = pr_t.argmax(dim=-1)
                p_nb = pred_id != 0
                t_nb = true_id != 0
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
    for epoch in range(1, EPOCHS + 1):
        model.train()
        ep_loss = 0.0
        for mel, pr_t in train_loader:
            mel, pr_t = mel.to(DEVICE), pr_t.to(DEVICE)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                lp_s = model(mel)
            with torch.amp.autocast("cuda", enabled=False):
                lp_f = lp_s.float()
                pr_f = pr_t.float()
                T = min(lp_f.shape[1], pr_f.shape[1])
                lp_f, pr_f = lp_f[:, :T], pr_f[:, :T]
                ce = -(pr_f * lp_f).sum(dim=-1)  # [B, T]
                is_nb = (pr_f.argmax(dim=-1) != 0).float()
                w = 1.0 + (NON_BLANK_WEIGHT - 1.0) * is_nb
                loss = (ce * w).sum() / w.sum().clamp(min=1.0)
            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            scaler.step(optimizer)
            scaler.update()
            ep_loss += float(loss.item())

        scheduler.step()
        val_kl, nb_acc, nb_f1, comp = eval_epoch()
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "loss": round(ep_loss, 4),
            "val_kl": round(val_kl, 4),
            "non_blank_top1_acc": round(nb_acc, 4),
            "non_blank_f1": round(nb_f1, 4),
        }
        history.append(row)
        marker = ""
        if comp > best_score:
            best_score = comp
            torch.save(model.state_dict(), best_ckpt)
            marker = " *BEST*"
        log(f"Ep {epoch:02d}/{EPOCHS} | loss={ep_loss:.4f} | val_kl={val_kl:.4f} | nb_acc={nb_acc:.3f} | nb_f1={nb_f1:.3f}{marker}")

    log(f"Training completed in {(time.time()-t_train)/60:.2f}m.")
    with open(OUT_DIR / "train_history_verse_v1.json", "w") as f:
        json.dump(history, f, indent=2)

    # ---- ONNX EXPORT & BENCHMARK ----
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model.load_state_dict(torch.load(best_ckpt, map_location="cpu", weights_only=True))
    model = model.to("cpu").eval()

    fp32_onnx = OUT_DIR / "sonata_verse_v1_fp32.onnx"
    fp16_onnx = OUT_DIR / "sonata_verse_v1_fp16.onnx"
    q8_mm_onnx = OUT_DIR / "sonata_verse_v1_q8_matmul.onnx"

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

    torch.onnx.export(model, dummy_mel, str(fp32_onnx), **export_kwargs)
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
            diffs = []
            for i in range(min(25, va["mels"].shape[0])):
                lp = s.run(None, {"mel_16k": va["mels"][i : i + 1].astype(np.float32)})[0]
                diffs.append(float(np.abs(lp - ref_lp[i]).mean()))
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

    # Real multilingual forced-alignment benchmark on held-out jam-alt songs
    jam_alt_metrics = eval_jam_alt_benchmark(sess_rec, vocab, max_songs=JAM_ALT_EVAL_SONGS)

    best_row = max(history, key=lambda r: r["non_blank_top1_acc"] + 0.5 * r["non_blank_f1"] - 0.5 * r["val_kl"])
    manifest = {
        "model_name": "Sonata Verse",
        "model_version": 1,
        "recommended_variant": recommended,
        "filename": rec_path.name,
        "sha256": sha256_rec,
        "size_bytes": int(rec_path.stat().st_size),
        "size_mb": round(rec_path.stat().st_size / (1024 * 1024), 3),
        "architecture": "SonataVerseV1 (2x Conv1d Subsample + 6-block Conformer-lite 256d)",
        "teachers": ["torchaudio HDEMUCS_HIGH_MUSDB_PLUS", "torchaudio MMS_FA (1,130+ languages CTC)"],
        "dataset": "rkstgr/mtg-jamendo (CC / Apache-2.0) + eval: jamendolyrics/jam-alt",
        "license_note": "Open-source / non-commercial (trained on CC music datasets)",
        "train_clips": int(tr["mels"].shape[0]),
        "val_clips": int(va["mels"].shape[0]),
        "vocab": vocab,
        "blank_id": 0,
        "variants": variants,
        "input": {"name": "mel_16k", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES, "fps": 100.0},
        "output": {"name": "log_probs", "dtype": "float32", "shape": [1, "out_frames", num_tokens], "fps": 50.0},
        "mel_config": {
            "sample_rate": SAMPLE_RATE_MEL,
            "n_fft": N_FFT,
            "hop_length": HOP_LENGTH,
            "n_mels": N_MELS,
            "f_min_hz": F_MIN_HZ,
            "f_max_hz": F_MAX_HZ,
            "window": "hann_periodic",
            "center_pad": "zero",
            "spectrum": "magnitude",
            "scale": "slaney",
            "compression": "ln(max(mel, 1e-6))",
        },
        "best_val": best_row,
        "jam_alt_benchmark": jam_alt_metrics,
    }
    with open(OUT_DIR / "sonata_verse_v1_manifest.json", "w") as f:
        json.dump(manifest, f, indent=2)

    slp = sess_rec.run(None, {"mel_16k": _mel_check[:CLIP_FRAMES][None, :, :]})[0][0]
    parity = {
        "variant": recommended,
        "filename": rec_path.name,
        "test_audio_note": "440Hz sine 20s amp=0.25 -> compute_mel_16k",
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "output_shape": list(slp.shape),
        "first_frame_log_probs": [round(float(v), 6) for v in slp[0]],
    }
    with open(OUT_DIR / "sonata_verse_v1_parity.json", "w") as f:
        json.dump(parity, f, indent=2)

    log(f"=== VERSE V1 DONE | RECOMMENDED={recommended} ({manifest['size_mb']} MB, {variants[recommended]['cpu_2t_ms_20s']} ms) ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
