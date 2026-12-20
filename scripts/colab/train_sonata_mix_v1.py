#!/usr/bin/env python3
"""Headless Colab training script for Sonata Mix Model v1 (<= 5 MB ONNX).

Uses:
  - Backbone: EfficientAT mn05_as (MIT)
  - Teacher:  laion/clap-htsat-unfused (Apache-2.0)
  - Dataset:  rkstgr/mtg-jamendo (Apache-2.0 / CC audio) via direct tar shards

Produces in /content/sonata_mix_v1/:
  - sonata_mix_v1_q8.onnx (INT8 dynamic quantized, checked <= 5.0 MB)
  - sonata_mix_v1_fp16.onnx (FP16 backup, universal Android ORT ops)
  - sonata_mix_v1_fp32.onnx (reference FP32)
  - sonata_mix_v1_manifest.json
  - mix_model_parity.json
  - train_history.json
"""

from __future__ import annotations

import ast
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
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchaudio

# ---- CONFIG ----
OUT_DIR = Path(os.environ.get("SONATA_OUT_DIR", "/content/sonata_mix_v1"))
CACHE_DIR = OUT_DIR / "cache"
TMP_DIR = Path("/content/tmp_shards")
EFFICIENTAT_DIR = Path("/content/EfficientAT")

BACKBONE_NAME = os.environ.get("SONATA_BACKBONE", "mn05_as")
MAX_MODEL_MB = 5.0

# Exact match to crates/sonata-core/src/automix/dsp.rs
SAMPLE_RATE_SONATA = 22050
SAMPLE_RATE_CLAP = 48000
N_FFT = 1024
HOP_LENGTH = 441
N_MELS = 128
F_MIN_HZ = 30.0
F_MAX_HZ = 11000.0
CLIP_SECS = 30.0
CLIP_FRAMES = int(round(CLIP_SECS * SAMPLE_RATE_SONATA / HOP_LENGTH))  # 1500
EMBED_DIM = 64

MAX_TRAIN_TRACKS = int(os.environ.get("SONATA_TRAIN_TRACKS", "3500"))
MAX_VAL_TRACKS = int(os.environ.get("SONATA_VAL_TRACKS", "450"))
MAX_PER_ARTIST_TRAIN = 5
MAX_PER_ARTIST_VAL = 3
SHARDS_TRAIN_POOL = 200
SHARDS_VAL_POOL = 22
CLAP_BATCH_SIZE = 16

EPOCHS = int(os.environ.get("SONATA_EPOCHS", "35"))
BATCH_SIZE = 32
LR = 1.5e-3
SEED = 42

HF_BASE = "https://huggingface.co/datasets/rkstgr/mtg-jamendo"

OUT_DIR.mkdir(parents=True, exist_ok=True)
CACHE_DIR.mkdir(parents=True, exist_ok=True)
TMP_DIR.mkdir(parents=True, exist_ok=True)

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
    log_mel = np.log1p(1000.0 * np.maximum(mel, 0.0)).astype(np.float32)
    return log_mel


def crop_or_pad(audio: np.ndarray, target_len: int) -> np.ndarray:
    if audio.shape[0] == target_len:
        return audio
    if audio.shape[0] < target_len:
        out = np.zeros(target_len, dtype=np.float32)
        out[: audio.shape[0]] = audio
        return out
    start = max(0, (audio.shape[0] - target_len) // 2)
    return audio[start : start + target_len]


# ---- MOOD PROMPTS & TAG HINTS ----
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

TAG_HINTS = {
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


def parse_tag_list(raw: str) -> list[str]:
    if not raw or raw == "[]":
        return []
    try:
        val = ast.literal_eval(raw)
        if isinstance(val, (list, tuple)):
            return [str(x) for x in val]
    except Exception:
        pass
    return []


def tag_hint_score(tags: list[str], axis: str):
    norm = {t.lower().replace("-", "").replace("_", "").replace(" ", "") for t in tags}
    pos = len(norm & TAG_HINTS[axis]["pos"])
    neg = len(norm & TAG_HINTS[axis]["neg"])
    if pos == 0 and neg == 0:
        return None
    return float(np.clip(0.5 + 0.35 * (pos - neg), 0.0, 1.0))


def _as_tensor(out) -> torch.Tensor:
    if isinstance(out, torch.Tensor):
        return out
    if hasattr(out, "pooler_output") and out.pooler_output is not None:
        return out.pooler_output
    if hasattr(out, "last_hidden_state") and out.last_hidden_state is not None:
        return out.last_hidden_state.mean(dim=1)
    if isinstance(out, (tuple, list)) and isinstance(out[0], torch.Tensor):
        return out[0]
    raise TypeError(f"Unsupported model feature output type: {type(out)}")


def download_file(url: str, dst: Path, retries: int = 3) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        return
    tmp = dst.with_suffix(dst.suffix + ".part")
    for attempt in range(1, retries + 1):
        try:
            subprocess.run(
                ["curl", "-sSL", "--fail", "--retry", "3", "--retry-delay", "2", "-o", str(tmp), url],
                check=True,
                timeout=300,
            )
            tmp.rename(dst)
            return
        except Exception as e:
            if tmp.exists():
                tmp.unlink(missing_ok=True)
            if attempt == retries:
                raise
            log(f"[WARN] Download retry {attempt}/{retries} for {url}: {e}")
            time.sleep(2 * attempt)


def load_tsv_metadata(tsv_name: str) -> tuple[dict[int, dict], dict[int, list[int]]]:
    import csv

    tsv_path = TMP_DIR / tsv_name
    url = f"{HF_BASE}/raw/main/{tsv_name}"
    download_file(url, tsv_path)
    meta: dict[int, dict] = {}
    by_chunk: dict[int, list[int]] = defaultdict(list)
    with open(tsv_path, "r", encoding="utf-8") as f:
        reader = csv.DictReader(f, delimiter="\t")
        for row in reader:
            try:
                tid = int(row["id"])
                dur = float(row["durationInSec"])
                chunk = int(row["chunk_nr"])
                artist_id = int(row["artist_id"])
            except Exception:
                continue
            if dur < 32.0:
                continue
            tags = parse_tag_list(row.get("moods", "")) + parse_tag_list(row.get("genres", "")) + parse_tag_list(row.get("instruments", ""))
            meta[tid] = {
                "id": tid,
                "artist_id": artist_id,
                "duration": dur,
                "chunk_nr": chunk,
                "tags": tags,
            }
            by_chunk[chunk].append(tid)
    log(f"[META] {tsv_name}: {len(meta)} usable tracks (>=32s) across {len(by_chunk)} chunks")
    return meta, by_chunk


def decode_center_48k(opus_path: Path, duration_sec: float) -> np.ndarray | None:
    start_sec = max(0.0, (duration_sec - CLIP_SECS) * 0.5)
    cmd = [
        "ffmpeg",
        "-nostdin",
        "-v",
        "error",
        "-ss",
        f"{start_sec:.2f}",
        "-t",
        f"{CLIP_SECS:.2f}",
        "-i",
        str(opus_path),
        "-f",
        "f32le",
        "-ac",
        "1",
        "-ar",
        str(SAMPLE_RATE_CLAP),
        "-",
    ]
    res = subprocess.run(cmd, capture_output=True, timeout=30)
    if res.returncode != 0 or len(res.stdout) < 4:
        return None
    wav = np.frombuffer(res.stdout, dtype=np.float32)
    if wav.size < SAMPLE_RATE_CLAP * 20 or not np.isfinite(wav).all():
        return None
    wav = crop_or_pad(wav, int(CLIP_SECS * SAMPLE_RATE_CLAP))
    if float(np.max(np.abs(wav))) < 1e-4:
        return None
    return wav


def build_split_cache(
    split_name: str,
    tar_subdir: str,
    tsv_name: str,
    shard_pool: int,
    max_tracks: int,
    max_per_artist: int,
    clap_model,
    clap_proc,
    text_embeds: dict,
    resampler: torchaudio.transforms.Resample,
) -> Path:
    out_path = CACHE_DIR / f"{split_name}_{max_tracks}_v2.npz"
    if out_path.exists():
        log(f"[CACHE] {split_name} exists: {out_path} ({out_path.stat().st_size / 1e6:.1f} MB)")
        return out_path

    meta, _by_chunk = load_tsv_metadata(tsv_name)
    rng = random.Random(SEED + (0 if split_name == "train" else 999))
    shard_ids = list(range(shard_pool))
    rng.shuffle(shard_ids)

    mels: list[np.ndarray] = []
    clap_embs: list[np.ndarray] = []
    raw_moods: list[np.ndarray] = []
    tag_moods: list[np.ndarray] = []
    tag_masks: list[np.ndarray] = []
    track_ids: list[int] = []
    artist_ids: list[int] = []
    artist_counts: Counter[int] = Counter()

    pending_wavs_48k: list[np.ndarray] = []
    pending_mels: list[np.ndarray] = []
    pending_meta: list[dict] = []

    err_count = 0
    t_start = time.time()

    def flush_batch() -> None:
        if not pending_wavs_48k:
            return
        inputs = clap_proc(audio=pending_wavs_48k, sampling_rate=SAMPLE_RATE_CLAP, return_tensors="pt")
        inputs = {k: v.to(DEVICE) for k, v in inputs.items()}
        with torch.no_grad():
            a_emb = _as_tensor(clap_model.get_audio_features(**inputs))
            a_emb = F.normalize(a_emb, p=2, dim=-1).detach().cpu().numpy().astype(np.float32)

        for emb_np, mel_np, m in zip(a_emb, pending_mels, pending_meta):
            mood_vec = np.zeros(4, dtype=np.float32)
            for idx, axis in enumerate(["energy", "valence", "chill", "acousticness"]):
                pos_e, neg_e = text_embeds[axis]
                mood_vec[idx] = float((emb_np @ pos_e.T).mean() - (emb_np @ neg_e.T).mean())

            t_vec = np.zeros(4, dtype=np.float32)
            t_mask = np.zeros(4, dtype=np.float32)
            for idx, axis in enumerate(["energy", "valence", "chill", "acousticness"]):
                sc = tag_hint_score(m["tags"], axis)
                if sc is not None:
                    t_vec[idx] = sc
                    t_mask[idx] = 1.0

            mels.append(mel_np.astype(np.float16))
            clap_embs.append(emb_np.astype(np.float16))
            raw_moods.append(mood_vec)
            tag_moods.append(t_vec)
            tag_masks.append(t_mask)
            track_ids.append(m["id"])
            artist_ids.append(m["artist_id"])

        pending_wavs_48k.clear()
        pending_mels.clear()
        pending_meta.clear()

    target_len_22k = int(CLIP_SECS * SAMPLE_RATE_SONATA)
    shards_used = 0

    for shard_idx in shard_ids:
        if len(mels) + len(pending_meta) >= max_tracks:
            break
        shards_used += 1
        tar_path = TMP_DIR / f"{tar_subdir}_{shard_idx}.tar"
        extract_dir = TMP_DIR / f"ext_{tar_subdir}_{shard_idx}"
        url = f"{HF_BASE}/resolve/main/data/{tar_subdir}/{shard_idx}.tar"
        t_dl = time.time()
        try:
            download_file(url, tar_path)
            if extract_dir.exists():
                shutil.rmtree(extract_dir, ignore_errors=True)
            extract_dir.mkdir(parents=True, exist_ok=True)
            with tarfile.open(tar_path, "r") as tf:
                tf.extractall(extract_dir)
            tar_path.unlink(missing_ok=True)
        except Exception as e:
            err_count += 1
            log(f"[WARN] Shard {tar_subdir}/{shard_idx}.tar failed: {e}")
            tar_path.unlink(missing_ok=True)
            shutil.rmtree(extract_dir, ignore_errors=True)
            continue

        opus_files = [p for p in extract_dir.rglob("*.opus")]
        rng.shuffle(opus_files)
        added_this_shard = 0

        for opus_path in opus_files:
            if len(mels) + len(pending_meta) >= max_tracks:
                break
            try:
                tid = int(opus_path.stem)
            except ValueError:
                continue
            m = meta.get(tid)
            if m is None:
                continue
            if artist_counts[m["artist_id"]] >= max_per_artist:
                continue
            try:
                wav_48k = decode_center_48k(opus_path, m["duration"])
                if wav_48k is None:
                    continue
                with torch.no_grad():
                    wav_22k_t = resampler(torch.from_numpy(wav_48k))
                wav_22k = crop_or_pad(wav_22k_t.numpy(), target_len_22k)
                mel = compute_sonata_mel(wav_22k)
                if mel.shape[0] < CLIP_FRAMES:
                    mel = np.pad(mel, ((0, CLIP_FRAMES - mel.shape[0]), (0, 0)), mode="constant")
                else:
                    mel = mel[:CLIP_FRAMES]

                artist_counts[m["artist_id"]] += 1
                pending_wavs_48k.append(wav_48k)
                pending_mels.append(mel)
                pending_meta.append(m)
                added_this_shard += 1

                if len(pending_wavs_48k) >= CLAP_BATCH_SIZE:
                    flush_batch()
            except Exception as e:
                err_count += 1
                if err_count <= 10:
                    log(f"[WARN] Track {tid} decode/mel error: {type(e).__name__}: {e}")
                continue

        flush_batch()
        shutil.rmtree(extract_dir, ignore_errors=True)
        elapsed = time.time() - t_start
        log(
            f"[{split_name}] shard #{shards_used} ({shard_idx}.tar) +{added_this_shard} tracks "
            f"| total={len(mels)}/{max_tracks} | artists={len(artist_counts)} | errs={err_count} "
            f"| dl+proc={time.time()-t_dl:.1f}s | elapsed={elapsed/60:.1f}m"
        )

    flush_batch()
    assert len(mels) > 0, f"No tracks collected for {split_name}!"

    np.savez(
        out_path,
        mels=np.stack(mels, axis=0),
        clap_embs=np.stack(clap_embs, axis=0),
        raw_moods=np.stack(raw_moods, axis=0).astype(np.float32),
        tag_moods=np.stack(tag_moods, axis=0).astype(np.float32),
        tag_masks=np.stack(tag_masks, axis=0).astype(np.float32),
        track_ids=np.array(track_ids, dtype=np.int64),
        artist_ids=np.array(artist_ids, dtype=np.int64),
    )
    log(f"[SAVED] {out_path} ({len(mels)} tracks, {out_path.stat().st_size / 1e6:.1f} MB)")
    return out_path


def main() -> None:
    log(f"Device: {DEVICE}" + (f" ({torch.cuda.get_device_name(0)})" if torch.cuda.is_available() else ""))
    log(f"Config: backbone={BACKBONE_NAME}, train={MAX_TRAIN_TRACKS}, val={MAX_VAL_TRACKS}, epochs={EPOCHS}, max_mb={MAX_MODEL_MB}")
    log(f"Output dir: {OUT_DIR}")

    # Verify Mel parity self-check
    _t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE_SONATA), endpoint=False, dtype=np.float32)
    _sine = 0.25 * np.sin(2.0 * np.pi * 440.0 * _t).astype(np.float32)
    _mel_check = compute_sonata_mel(_sine)
    log(
        f"Mel check shape={_mel_check.shape} "
        f"min={float(_mel_check.min()):.4f} max={float(_mel_check.max()):.4f} mean={float(_mel_check.mean()):.4f}"
    )

    train_cache_path = CACHE_DIR / f"train_{MAX_TRAIN_TRACKS}_v2.npz"
    val_cache_path = CACHE_DIR / f"validation_{MAX_VAL_TRACKS}_v2.npz"

    if not (train_cache_path.exists() and val_cache_path.exists()):
        from transformers import AutoModel, AutoProcessor

        log("Loading LAION-CLAP teacher (laion/clap-htsat-unfused)...")
        clap_id = "laion/clap-htsat-unfused"
        clap_proc = AutoProcessor.from_pretrained(clap_id)
        clap_model = AutoModel.from_pretrained(clap_id).to(DEVICE).eval()

        text_embeds = {}
        with torch.no_grad():
            for axis, (pos_list, neg_list) in MOOD_PROMPTS.items():
                pos_in = {k: v.to(DEVICE) for k, v in clap_proc(text=pos_list, padding=True, return_tensors="pt").items()}
                neg_in = {k: v.to(DEVICE) for k, v in clap_proc(text=neg_list, padding=True, return_tensors="pt").items()}
                pe = F.normalize(_as_tensor(clap_model.get_text_features(**pos_in)), p=2, dim=-1).cpu().numpy()
                ne = F.normalize(_as_tensor(clap_model.get_text_features(**neg_in)), p=2, dim=-1).cpu().numpy()
                text_embeds[axis] = (pe, ne)

        resampler = torchaudio.transforms.Resample(orig_freq=SAMPLE_RATE_CLAP, new_freq=SAMPLE_RATE_SONATA)

        train_cache_path = build_split_cache(
            "train", "train", "train.tsv", SHARDS_TRAIN_POOL, MAX_TRAIN_TRACKS, MAX_PER_ARTIST_TRAIN,
            clap_model, clap_proc, text_embeds, resampler,
        )
        val_cache_path = build_split_cache(
            "validation", "val", "valid.tsv", SHARDS_VAL_POOL, MAX_VAL_TRACKS, MAX_PER_ARTIST_VAL,
            clap_model, clap_proc, text_embeds, resampler,
        )

        del clap_model, clap_proc
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
    else:
        log("Both caches already present, skipping CLAP extraction.")

    train_npz = np.load(train_cache_path)
    val_npz = np.load(val_cache_path)
    log(f"Loaded train mels: {train_npz['mels'].shape}, val mels: {val_npz['mels'].shape}")

    # PCA 512 -> 64 (fit strictly on train)
    from sklearn.decomposition import PCA

    def l2_norm_np(x: np.ndarray, eps: float = 1e-8) -> np.ndarray:
        return x / np.maximum(np.linalg.norm(x, axis=-1, keepdims=True), eps)

    tr_clap = train_npz["clap_embs"].astype(np.float32)
    va_clap = val_npz["clap_embs"].astype(np.float32)
    pca = PCA(n_components=EMBED_DIM, random_state=SEED)
    tr_emb64 = l2_norm_np(pca.fit_transform(tr_clap)).astype(np.float32)
    va_emb64 = l2_norm_np(pca.transform(va_clap)).astype(np.float32)
    log(f"PCA explained variance ratio (64-d): {pca.explained_variance_ratio_.sum():.3f}")

    # Save PCA stats for future reference/fine-tuning
    np.savez(OUT_DIR / "pca_64.npz", components=pca.components_, mean=pca.mean_)

    # Mood calibration (fit strictly on train)
    tr_raw = train_npz["raw_moods"].astype(np.float32)
    va_raw = val_npz["raw_moods"].astype(np.float32)
    mood_mean = tr_raw.mean(axis=0, keepdims=True)
    mood_std = np.maximum(tr_raw.std(axis=0, keepdims=True), 1e-5)

    def calibrate_mood(raw: np.ndarray, tags: np.ndarray, masks: np.ndarray) -> np.ndarray:
        z = np.clip((raw - mood_mean) / mood_std, -3.5, 3.5)
        clap_prob = 1.0 / (1.0 + np.exp(-1.35 * z))
        blended = np.where(masks > 0.5, 0.70 * clap_prob + 0.30 * tags, clap_prob)
        return np.clip(blended, 0.0, 1.0).astype(np.float32)

    tr_mood = calibrate_mood(tr_raw, train_npz["tag_moods"], train_npz["tag_masks"])
    va_mood = calibrate_mood(va_raw, val_npz["tag_moods"], val_npz["tag_masks"])
    log(f"Train mood mean={tr_mood.mean(axis=0).round(3).tolist()} std={tr_mood.std(axis=0).round(3).tolist()}")

    # Check teacher energy vs chill correlation sanity
    t_corr_ec = float(np.corrcoef(va_mood[:, 0], va_mood[:, 2])[0, 1])
    log(f"Teacher val energy vs chill corr: {t_corr_ec:.3f}")

    class MelDistillDataset(torch.utils.data.Dataset):
        def __init__(self, mels_f16, emb64, mood4, train: bool = False):
            self.mels = mels_f16
            self.emb64 = emb64
            self.mood4 = mood4
            self.train = train

        def __len__(self):
            return self.mels.shape[0]

        def __getitem__(self, idx):
            mel = torch.from_numpy(self.mels[idx].astype(np.float32))
            if self.train:
                if random.random() < 0.7:
                    crop_t = random.randint(int(CLIP_FRAMES * 0.75), CLIP_FRAMES)
                    start = random.randint(0, CLIP_FRAMES - crop_t)
                    sub = mel[start : start + crop_t]
                    mel = F.interpolate(
                        sub.transpose(0, 1).unsqueeze(0), size=CLIP_FRAMES, mode="linear", align_corners=False
                    ).squeeze(0).transpose(0, 1)
                if random.random() < 0.5:
                    mel = torch.clamp(mel + random.uniform(-0.15, 0.15), min=0.0)
                if random.random() < 0.5:
                    f = random.randint(4, 16)
                    f0 = random.randint(0, N_MELS - f)
                    mel[:, f0 : f0 + f] = 0.0
                if random.random() < 0.5:
                    t = random.randint(20, 100)
                    t0 = random.randint(0, CLIP_FRAMES - t)
                    mel[t0 : t0 + t, :] = 0.0
                if random.random() < 0.3:
                    mel = torch.clamp(mel + 0.03 * torch.randn_like(mel), min=0.0)
            return mel, torch.from_numpy(self.emb64[idx]), torch.from_numpy(self.mood4[idx])

    train_ds = MelDistillDataset(train_npz["mels"], tr_emb64, tr_mood, train=True)
    val_ds = MelDistillDataset(val_npz["mels"], va_emb64, va_mood, train=False)

    train_loader = torch.utils.data.DataLoader(
        train_ds, batch_size=BATCH_SIZE, shuffle=True, num_workers=2, pin_memory=True, drop_last=True
    )
    val_loader = torch.utils.data.DataLoader(
        val_ds, batch_size=BATCH_SIZE, shuffle=False, num_workers=2, pin_memory=True
    )
    log(f"DataLoaders: train_batches={len(train_loader)}, val_batches={len(val_loader)}")

    # Model (EfficientAT MobileNetV3) — helpers/utils.py opens metadata/ relative to cwd
    _prev_cwd = os.getcwd()
    try:
        os.chdir(EFFICIENTAT_DIR)
        from helpers.utils import NAME_TO_WIDTH
        from models.mn.model import get_model as get_mn
    finally:
        os.chdir(_prev_cwd)

    class SonataMixModel(nn.Module):
        def __init__(self, pretrained_name: str = "mn05_as", embed_dim: int = 64, n_moods: int = 4):
            super().__init__()
            self.input_norm = nn.BatchNorm2d(1)
            backbone = get_mn(
                width_mult=NAME_TO_WIDTH(pretrained_name),
                pretrained_name=pretrained_name,
                head_type="mlp",
            )
            self.features = backbone.features

            with torch.no_grad():
                dummy = torch.zeros(1, 1, N_MELS, 250)
                feat = self.features(dummy)
                feat_dim = int(feat.shape[1])

            self.proj_emb = nn.Sequential(
                nn.Linear(feat_dim * 2, 192),
                nn.Hardswish(),
                nn.Dropout(0.15),
                nn.Linear(192, embed_dim),
            )
            self.proj_mood = nn.Sequential(
                nn.Linear(feat_dim * 2, 96),
                nn.Hardswish(),
                nn.Dropout(0.15),
                nn.Linear(96, n_moods),
            )

        def forward(self, mel: torch.Tensor):
            x = mel.transpose(1, 2).unsqueeze(1)
            x = self.input_norm(x)
            fmap = self.features(x)
            flat = fmap.flatten(2)
            pooled = torch.cat([flat.mean(dim=2), flat.max(dim=2).values], dim=1)
            emb = self.proj_emb(pooled)
            emb = emb / torch.sqrt((emb * emb).sum(dim=1, keepdim=True).clamp(min=1e-12))
            mood = torch.sigmoid(self.proj_mood(pooled))
            return emb, mood

    model = SonataMixModel(pretrained_name=BACKBONE_NAME, embed_dim=EMBED_DIM).to(DEVICE)
    total_params = sum(p.numel() for p in model.parameters())
    log(
        f"Backbone: {BACKBONE_NAME} | params={total_params/1e6:.3f}M "
        f"(~FP32: {total_params*4/1e6:.2f} MB, ~INT8: {total_params/1e6:.2f} MB)"
    )

    with torch.no_grad():
        for T in [500, CLIP_FRAMES]:
            e, m = model(torch.zeros(1, T, N_MELS, device=DEVICE))
            assert e.shape == (1, EMBED_DIM) and m.shape == (1, 4)

    # Training
    from scipy.stats import spearmanr

    optimizer = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=2e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=EPOCHS, eta_min=1e-5)
    scaler = torch.amp.GradScaler("cuda", enabled=(DEVICE.type == "cuda"))

    best_score = -1e9
    best_ckpt = OUT_DIR / "sonata_mix_v1_best.pt"
    history = []

    def eval_epoch():
        model.eval()
        cos_sims, mood_preds, mood_trues = [], [], []
        with torch.no_grad():
            for mel, emb_t, mood_t in val_loader:
                mel, emb_t, mood_t = mel.to(DEVICE), emb_t.to(DEVICE), mood_t.to(DEVICE)
                emb_p, mood_p = model(mel)
                cos_sims.append((emb_p * emb_t).sum(dim=1).cpu().numpy())
                mood_preds.append(mood_p.cpu().numpy())
                mood_trues.append(mood_t.cpu().numpy())
        mean_cos = float(np.concatenate(cos_sims).mean())
        mp = np.concatenate(mood_preds, axis=0)
        mt = np.concatenate(mood_trues, axis=0)
        mae = float(np.abs(mp - mt).mean())
        rhos = [float(spearmanr(mp[:, i], mt[:, i]).statistic) for i in range(4)]
        mean_rho = float(np.nanmean(rhos))
        return mean_cos, mae, rhos, mean_rho, mean_cos + mean_rho

    t_train = time.time()
    for epoch in range(1, EPOCHS + 1):
        model.train()
        ep_loss = 0.0
        for mel, emb_t, mood_t in train_loader:
            mel, emb_t, mood_t = mel.to(DEVICE), emb_t.to(DEVICE), mood_t.to(DEVICE)
            optimizer.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=(DEVICE.type == "cuda")):
                emb_p, mood_p = model(mel)
            with torch.amp.autocast("cuda", enabled=False):
                emb_p_f = emb_p.float()
                mood_p_f = mood_p.float()
                emb_t_f = emb_t.float()
                mood_t_f = mood_t.float()
                loss_emb = (1.0 - (emb_p_f * emb_t_f).sum(dim=1)).mean()
                sim_p = emb_p_f @ emb_p_f.T
                sim_t = emb_t_f @ emb_t_f.T
                loss_rel = F.mse_loss(sim_p, sim_t)
                loss_mood = F.mse_loss(mood_p_f, mood_t_f) + 0.25 * F.binary_cross_entropy(
                    torch.clamp(mood_p_f, 1e-4, 1.0 - 1e-4), mood_t_f
                )
                loss = 1.0 * loss_emb + 2.0 * loss_rel + 1.5 * loss_mood

            scaler.scale(loss).backward()
            scaler.unscale_(optimizer)
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            scaler.step(optimizer)
            scaler.update()
            ep_loss += float(loss.item())

        scheduler.step()
        mean_cos, mae, rhos, mean_rho, composite = eval_epoch()
        ep_loss /= max(1, len(train_loader))
        row = {
            "epoch": epoch,
            "loss": round(ep_loss, 4),
            "val_cos": round(mean_cos, 4),
            "val_mae": round(mae, 4),
            "val_spearman": [round(r, 3) for r in rhos],
            "mean_rho": round(mean_rho, 4),
        }
        history.append(row)
        marker = ""
        if composite > best_score:
            best_score = composite
            torch.save(model.state_dict(), best_ckpt)
            marker = " *BEST*"
        log(
            f"Ep {epoch:02d}/{EPOCHS} | loss={ep_loss:.4f} | cos={mean_cos:.3f} "
            f"| mae={mae:.3f} | rho={mean_rho:.3f} {row['val_spearman']}{marker}"
        )

    log(f"Training completed in {(time.time() - t_train)/60:.2f}m. Best ckpt: {best_ckpt}")
    with open(OUT_DIR / "train_history.json", "w") as f:
        json.dump(history, f, indent=2)

    # ONNX Export & Quantization
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model.load_state_dict(torch.load(best_ckpt, map_location="cpu", weights_only=True))
    model = model.to("cpu").eval()

    fp32_onnx = OUT_DIR / "sonata_mix_v1_fp32.onnx"
    q8_onnx = OUT_DIR / "sonata_mix_v1_q8.onnx"
    fp16_onnx = OUT_DIR / "sonata_mix_v1_fp16.onnx"

    dummy_mel = torch.randn(1, CLIP_FRAMES, N_MELS, dtype=torch.float32)
    export_kwargs = dict(
        input_names=["mel"],
        output_names=["embedding", "mood_scores"],
        dynamic_axes={"mel": {1: "frames"}},
        opset_version=17,
        do_constant_folding=True,
    )
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    torch.onnx.export(model, dummy_mel, str(fp32_onnx), **export_kwargs)
    onnx.checker.check_model(onnx.load(str(fp32_onnx)))

    # INT8 dynamic quantization (Conv + MatMul + Gemm)
    quantize_dynamic(
        model_input=str(fp32_onnx),
        model_output=str(q8_onnx),
        weight_type=QuantType.QInt8,
        op_types_to_quantize=["Conv", "MatMul", "Gemm"],
    )

    # Backup FP16 ONNX (100% universal ops on Android ORT)
    fp16_mb = None
    try:
        from onnxruntime.transformers.float16 import convert_float_to_float16

        m_fp16 = convert_float_to_float16(onnx.load(str(fp32_onnx)), keep_io_types=True)
        onnx.save(m_fp16, str(fp16_onnx))
        fp16_mb = fp16_onnx.stat().st_size / (1024 * 1024)
        log(f"FP16 ONNX: {fp16_mb:.2f} MB")
    except Exception as e:
        log(f"[INFO] FP16 conversion skipped: {e}")

    fp32_mb = fp32_onnx.stat().st_size / (1024 * 1024)
    q8_mb = q8_onnx.stat().st_size / (1024 * 1024)
    log(f"FP32 ONNX: {fp32_mb:.2f} MB")
    log(f"INT8 ONNX: {q8_mb:.2f} MB (limit: {MAX_MODEL_MB:.2f} MB)")

    sess_opts = ort.SessionOptions()
    sess_opts.intra_op_num_threads = 2
    sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def run_ort(path: Path, x_np: np.ndarray):
        s = ort.InferenceSession(str(path), sess_opts, providers=["CPUExecutionProvider"])
        out = s.run(None, {"mel": x_np})
        return s, out

    test_x = val_npz["mels"][0:1].astype(np.float32)
    with torch.no_grad():
        pt_emb, pt_mood = model(torch.from_numpy(test_x))
        pt_emb, pt_mood = pt_emb.numpy(), pt_mood.numpy()

    sess_fp32, (fp32_emb, fp32_mood) = run_ort(fp32_onnx, test_x)
    q8_ops = "Conv+MatMul+Gemm"
    try:
        sess_q8, (q8_emb, q8_mood) = run_ort(q8_onnx, test_x)
    except Exception as err:
        log(f"[WARN] Conv+INT8 ORT error ({err}), retrying MatMul+Gemm-only INT8...")
        quantize_dynamic(
            model_input=str(fp32_onnx),
            model_output=str(q8_onnx),
            weight_type=QuantType.QInt8,
            op_types_to_quantize=["MatMul", "Gemm"],
        )
        q8_ops = "MatMul+Gemm"
        sess_q8, (q8_emb, q8_mood) = run_ort(q8_onnx, test_x)
        q8_mb = q8_onnx.stat().st_size / (1024 * 1024)
        log(f"Fallback INT8 ONNX: {q8_mb:.2f} MB")

    assert q8_mb <= MAX_MODEL_MB, f"INT8 model {q8_mb:.2f} MB > {MAX_MODEL_MB} MB!"

    cos_diffs, mood_diffs = [], []
    n_parity = min(50, val_npz["mels"].shape[0])
    for i in range(n_parity):
        xi = val_npz["mels"][i : i + 1].astype(np.float32)
        e_f, m_f = sess_fp32.run(None, {"mel": xi})
        e_q, m_q = sess_q8.run(None, {"mel": xi})
        cos_diffs.append(float((e_f * e_q).sum()))
        mood_diffs.append(float(np.abs(m_f - m_q).mean()))

    log(
        f"PyTorch vs FP32 ORT | emb_cos={float((pt_emb*fp32_emb).sum()):.6f} "
        f"| mood_max_diff={float(np.max(np.abs(pt_mood-fp32_mood))):.6f}"
    )
    log(
        f"FP32 vs INT8 ({n_parity} val) | mean_emb_cos={np.mean(cos_diffs):.5f} "
        f"| mean_mood_mae={np.mean(mood_diffs):.5f}"
    )

    # Latency benchmark (CPU 2 threads)
    for _ in range(3):
        sess_q8.run(None, {"mel": test_x})
    t0 = time.perf_counter()
    runs = 20
    for _ in range(runs):
        sess_q8.run(None, {"mel": test_x})
    avg_ms = (time.perf_counter() - t0) * 1000.0 / runs
    log(f"ORT INT8 latency (30s clip, CPU 2 threads): {avg_ms:.1f} ms")

    # FP16 latency if available
    fp16_ms = None
    if fp16_onnx.exists():
        try:
            sess_fp16, _ = run_ort(fp16_onnx, test_x)
            for _ in range(3):
                sess_fp16.run(None, {"mel": test_x})
            t0 = time.perf_counter()
            for _ in range(runs):
                sess_fp16.run(None, {"mel": test_x})
            fp16_ms = (time.perf_counter() - t0) * 1000.0 / runs
            log(f"ORT FP16 latency (30s clip, CPU 2 threads): {fp16_ms:.1f} ms")
        except Exception as e:
            log(f"[INFO] FP16 benchmark skipped: {e}")

    # Val quality summary on INT8 model
    n_eval = min(200, val_npz["mels"].shape[0])
    all_e, all_m = [], []
    for i in range(n_eval):
        e, m = sess_q8.run(None, {"mel": val_npz["mels"][i : i + 1].astype(np.float32)})
        all_e.append(e[0])
        all_m.append(m[0])
    all_e = np.stack(all_e, axis=0)
    all_m = np.stack(all_m, axis=0)
    corr_ec = float(np.corrcoef(all_m[:, 0], all_m[:, 2])[0, 1])
    mean_pair_cos = float(((all_e @ all_e.T) - np.eye(len(all_e))).mean())
    log(f"INT8 Val Mood Mean={all_m.mean(axis=0).round(3).tolist()} Std={all_m.std(axis=0).round(3).tolist()}")
    log(f"INT8 Val pairwise cosine mean={mean_pair_cos:.4f} | energy_vs_chill_corr={corr_ec:.3f}")

    # Manifest & parity fixture
    sha256_q8 = hashlib.sha256(q8_onnx.read_bytes()).hexdigest()
    manifest = {
        "filename": q8_onnx.name,
        "model_version": 1,
        "backbone": f"EfficientAT/{BACKBONE_NAME} (MIT)",
        "teacher": "laion/clap-htsat-unfused (Apache-2.0)",
        "dataset": "rkstgr/mtg-jamendo (Apache-2.0 / CC)",
        "train_tracks": int(train_npz["mels"].shape[0]),
        "val_tracks": int(val_npz["mels"].shape[0]),
        "quant_ops": q8_ops,
        "sha256": sha256_q8,
        "size_bytes": int(q8_onnx.stat().st_size),
        "size_mb": round(q8_mb, 3),
        "fp16_size_mb": round(fp16_mb, 3) if fp16_mb is not None else None,
        "fp32_size_mb": round(fp32_mb, 3),
        "cpu_2thread_ms_per_30s": round(avg_ms, 1),
        "fp16_cpu_2thread_ms_per_30s": round(fp16_ms, 1) if fp16_ms is not None else None,
        "input": {"name": "mel", "dtype": "float32", "shape": [1, "frames", N_MELS], "default_frames": CLIP_FRAMES},
        "outputs": {
            "embedding": {"dtype": "float32", "shape": [1, EMBED_DIM], "l2_normalized": True},
            "mood_scores": {"dtype": "float32", "shape": [1, 4], "labels": ["energy", "valence", "chill", "acousticness"]},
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
        "quant_parity_50val": {
            "mean_embedding_cosine": round(float(np.mean(cos_diffs)), 5),
            "mean_mood_mae": round(float(np.mean(mood_diffs)), 5),
        },
        "int8_quality": {
            "energy_vs_chill_corr": round(corr_ec, 3),
            "pairwise_cosine_mean": round(mean_pair_cos, 4),
            "mood_mean": [round(float(x), 3) for x in all_m.mean(axis=0)],
            "mood_std": [round(float(x), 3) for x in all_m.std(axis=0)],
        },
        "best_val": max(history, key=lambda r: r["val_cos"] + r["mean_rho"]),
    }

    with open(OUT_DIR / "sonata_mix_v1_manifest.json", "w") as f:
        json.dump(manifest, f, indent=2)

    parity = {
        "test_audio_note": "440Hz sine 30s amp=0.25 -> compute_beat_this_mel",
        "mel_check_shape": list(_mel_check.shape),
        "mel_first_frame_16": [round(float(v), 6) for v in _mel_check[0, :16]],
        "sine_embedding": [round(float(v), 6) for v in sess_q8.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})[0][0]],
        "sine_mood_scores": [round(float(v), 6) for v in sess_q8.run(None, {"mel": _mel_check[:CLIP_FRAMES][None, :, :]})[1][0]],
    }
    with open(OUT_DIR / "mix_model_parity.json", "w") as f:
        json.dump(parity, f, indent=2)

    log("=== DONE ===")
    log(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
