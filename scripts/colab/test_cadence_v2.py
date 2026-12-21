#!/usr/bin/env python3
"""Fast local PC benchmark & sanity tester for Sonata Cadence v2 ONNX.

Usage (zero-pollution via uv):
  uv run --with onnxruntime --with numpy python3 scripts/colab/test_cadence_v2.py --synthetic
  uv run --with onnxruntime --with numpy python3 scripts/colab/test_cadence_v2.py song1.mp3 song2.flac
  uv run --with onnxruntime --with numpy python3 scripts/colab/test_cadence_v2.py --model path/to/model.onnx --compare-v1 song.mp3
"""

from __future__ import annotations

import argparse
import json
import math
import re
import subprocess
import time
from pathlib import Path

import numpy as np

SAMPLE_RATE = 22050
N_FFT = 1024
HOP_LENGTH = 441
N_MELS = 128
F_MIN_HZ = 30.0
F_MAX_HZ = 11000.0
FPS = float(SAMPLE_RATE) / float(HOP_LENGTH)  # 50.0
CLIP_SECS = 30.0
CLIP_FRAMES = int(round(CLIP_SECS * FPS))  # 1500
BPM_MIN = 40
BPM_MAX = 220

CAMELOT_LABELS = [f"{i}A" for i in range(1, 13)] + [f"{i}B" for i in range(1, 13)]
KEY_NAMES = [
    "Ab minor", "Eb minor", "Bb minor", "F minor", "C minor", "G minor",
    "D minor", "A minor", "E minor", "B minor", "F# minor", "C# minor",
    "B major", "F# major", "C# major", "Ab major", "Eb major", "Bb major",
    "F major", "C major", "G major", "D major", "A major", "E major",
]
SPARK = "▁▂▃▄▅▆▇█"

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_V2_MODEL = REPO_ROOT / "scripts" / "colab" / "artifacts" / "cadence_v2" / "sonata_cadence_v2_fp16.onnx"
DEFAULT_V1_MODEL = REPO_ROOT / "scripts" / "colab" / "artifacts" / "cadence_v1" / "sonata_cadence_v1_fp16.onnx"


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


def build_mel_bank() -> np.ndarray:
    n_freqs = N_FFT // 2 + 1
    mel_lo = hz_to_mel_slaney(F_MIN_HZ)
    mel_hi = hz_to_mel_slaney(F_MAX_HZ)
    pts = np.array(
        [mel_to_hz_slaney(mel_lo + (mel_hi - mel_lo) * i / (N_MELS + 1)) for i in range(N_MELS + 2)],
        dtype=np.float64,
    )
    fft_freqs = np.arange(n_freqs, dtype=np.float64) * SAMPLE_RATE / N_FFT
    bank = np.zeros((N_MELS, n_freqs), dtype=np.float32)
    for m in range(N_MELS):
        fl, fc, fr = pts[m], pts[m + 1], pts[m + 2]
        wl = max(fc - fl, 1e-12)
        wr = max(fr - fc, 1e-12)
        enorm = 2.0 / max(fr - fl, 1e-12)
        bank[m] = (np.maximum(0.0, np.minimum((fft_freqs - fl) / wl, (fr - fft_freqs) / wr)) * enorm).astype(np.float32)
    return bank


HANN = np.array([0.5 * (1.0 - math.cos(2.0 * math.pi * i / N_FFT)) for i in range(N_FFT)], dtype=np.float32)
MEL_BANK = build_mel_bank()


def compute_mel(mono_22k: np.ndarray) -> np.ndarray:
    x = np.asarray(mono_22k, dtype=np.float32)
    pad = N_FFT // 2
    padded = np.pad(x, (pad, pad), mode="constant", constant_values=0.0)
    num_frames = (padded.shape[0] - N_FFT) // HOP_LENGTH + 1
    frames = np.lib.stride_tricks.sliding_window_view(padded, N_FFT)[::HOP_LENGTH][:num_frames]
    mags = np.abs(np.fft.rfft(frames * HANN[None, :], n=N_FFT, axis=-1)).astype(np.float32)
    return np.log1p(1000.0 * np.maximum(mags @ MEL_BANK.T, 0.0)).astype(np.float32)


def sigmoid(x: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(x, -30.0, 30.0)))


def pick_peaks(probs: np.ndarray, threshold: float = 0.5, radius: int = 3, min_spacing_secs: float = 0.25) -> list[int]:
    cands = []
    n = probs.shape[0]
    for i in range(n):
        p = float(probs[i])
        if not math.isfinite(p) or p < threshold:
            continue
        lo, hi = max(0, i - radius), min(n - 1, i + radius)
        if all((j == i) or (p > probs[j] if j < i else p >= probs[j]) for j in range(lo, hi + 1)):
            cands.append((i, p))
    cands.sort(key=lambda it: (-it[1], it[0]))
    min_sep = min_spacing_secs * FPS
    chosen: list[int] = []
    for idx, _ in cands:
        if all(abs(idx - prev) >= min_sep for prev in chosen):
            chosen.append(idx)
    chosen.sort()
    return chosen


def decode_beats(beat_logits: np.ndarray, downbeat_logits: np.ndarray) -> tuple[list[float], list[float], float, float]:
    b_p = sigmoid(beat_logits)
    d_p = sigmoid(downbeat_logits)
    b_idx = pick_peaks(b_p, threshold=0.5, radius=3, min_spacing_secs=0.25)
    d_idx = pick_peaks(d_p, threshold=0.5, radius=4, min_spacing_secs=0.45)
    b_times = [round(i / FPS, 3) for i in b_idx]
    d_times = [round(i / FPS, 3) for i in d_idx]
    bpm, conf = 0.0, 0.0
    if len(b_idx) >= 4:
        ibis = np.diff(np.array(b_idx, dtype=np.float64) / FPS)
        valid = ibis[(ibis >= 60.0 / BPM_MAX) & (ibis <= 60.0 / BPM_MIN)]
        if valid.size >= 3:
            med = float(np.median(valid))
            bpm = float(np.clip(60.0 / med, BPM_MIN, BPM_MAX))
            q75, q25 = np.percentile(valid, [75, 25])
            cons = float(np.clip(1.0 - (q75 - q25) / max(med, 1e-6), 0.0, 1.0))
            mean_p = float(np.mean([b_p[i] for i in b_idx]))
            conf = float(np.clip(cons * mean_p * min(1.0, len(b_idx) / 10.0), 0.0, 1.0))
    return b_times, d_times, bpm, conf


def sparkline(arr: np.ndarray, bins: int = 30, lo: float = 0.0, hi: float = 1.0) -> str:
    if arr.size == 0:
        return ""
    edges = np.linspace(0, arr.size, bins + 1, dtype=int)
    out = []
    for a, b in zip(edges[:-1], edges[1:]):
        v = float(np.mean(arr[a:max(a + 1, b)]))
        t = (v - lo) / max(hi - lo, 1e-6)
        idx = int(np.clip(round(t * (len(SPARK) - 1)), 0, len(SPARK) - 1))
        out.append(SPARK[idx])
    return "".join(out)


def decode_audio(path: Path, start_sec: float, duration_sec: float) -> np.ndarray:
    cmd = [
        "ffmpeg", "-nostdin", "-v", "error",
        "-ss", f"{start_sec:.2f}",
        "-t", f"{duration_sec:.2f}",
        "-i", str(path),
        "-f", "f32le", "-ac", "1", "-ar", str(SAMPLE_RATE), "-",
    ]
    res = subprocess.run(cmd, capture_output=True, check=True, timeout=60)
    return np.frombuffer(res.stdout, dtype=np.float32).copy()


def ffmpeg_ebur128_lufs(path: Path, start_sec: float, duration_sec: float) -> float | None:
    cmd = [
        "ffmpeg", "-nostdin", "-hide_banner",
        "-ss", f"{start_sec:.2f}",
        "-t", f"{duration_sec:.2f}",
        "-i", str(path),
        "-af", "ebur128=framelog=quiet",
        "-f", "null", "-",
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    matches = re.findall(r"I:\s+(-?\d+(?:\.\d+)?)\s+LUFS", res.stderr)
    return float(matches[-1]) if matches else None


def make_synthetic_click(bpm: float = 120.0, secs: float = 30.0) -> np.ndarray:
    n = int(round(secs * SAMPLE_RATE))
    y = np.zeros(n, dtype=np.float32)
    step = int(round((60.0 / bpm) * SAMPLE_RATE))
    klen = int(0.06 * SAMPLE_RATE)
    kt = np.arange(klen, dtype=np.float32) / SAMPLE_RATE
    for idx, pos in enumerate(range(0, n - klen, step)):
        amp = 0.9 if (idx % 4 == 0) else 0.5
        f0 = 110.0 if (idx % 4 == 0) else 75.0
        y[pos : pos + klen] += amp * np.sin(2.0 * math.pi * f0 * kt) * np.exp(-kt * 45.0)
    return y


def summarize_track(label: str, wav: np.ndarray, sess_v2, sess_v1=None, ref_lufs: float | None = None) -> None:
    mel = compute_mel(wav)
    if mel.shape[0] < 100:
        print(f"[SKIP] {label}: too short ({mel.shape[0]} frames)")
        return
    inp = mel[None, :, :].astype(np.float32)

    t0 = time.perf_counter()
    outs = sess_v2.run(None, {"mel": inp})
    ms_v2 = (time.perf_counter() - t0) * 1000.0

    vocal, energy, key_p, beat_l, db_l, tempo_p, lufs = [o[0] for o in outs]
    b_times, d_times, ibi_bpm, ibi_conf = decode_beats(beat_l, db_l)
    tempo_idx = int(np.argmax(tempo_p))
    tempo_bpm = BPM_MIN + tempo_idx
    tempo_conf = float(tempo_p[tempo_idx])
    top3_keys = np.argsort(-key_p)[:3]
    top3_str = ", ".join(f"{CAMELOT_LABELS[i]} ({KEY_NAMES[i]}, {key_p[i]:.2f})" for i in top3_keys)

    print(f"\n=== {label} ({wav.size / SAMPLE_RATE:.1f}s | {mel.shape[0]} frames | v2 CPU={ms_v2:.1f} ms) ===")
    print(f"  Tempo head : {tempo_bpm:3d} BPM (p={tempo_conf:.3f})")
    print(f"  Beat IBI   : {ibi_bpm:6.2f} BPM (conf={ibi_conf:.3f}) | beats={len(b_times)} downbeats={len(d_times)}")
    print(f"  First beats: {b_times[:8]}")
    print(f"  Downbeats  : {d_times[:6]}")
    print(f"  Key top-3  : {top3_str}")
    print(f"  Vocal      : mean={vocal.mean():.3f} >0.25={(vocal > 0.25).mean()*100:.1f}%  {sparkline(vocal, 32, 0.0, 1.0)}")
    print(f"  Energy     : mean={energy.mean():.3f}             {sparkline(energy, 32, 0.0, 1.0)}")
    lufs_str = f"mean={lufs.mean():.2f} p50={np.median(lufs):.2f} min={lufs.min():.2f} max={lufs.max():.2f} LUFS"
    if ref_lufs is not None:
        lufs_str += f"  | ffmpeg_I={ref_lufs:.2f} (diff={lufs.mean() - ref_lufs:+.2f} LU)"
    print(f"  Loudness   : {lufs_str}")

    if sess_v1 is not None:
        t1 = time.perf_counter()
        v1_voc, v1_eng, v1_key = [o[0] for o in sess_v1.run(None, {"mel": inp})]
        ms_v1 = (time.perf_counter() - t1) * 1000.0
        k1 = int(np.argmax(v1_key))
        print(f"  [vs v1]    : v1 CPU={ms_v1:.1f} ms | v1_key={CAMELOT_LABELS[k1]} ({v1_key[k1]:.2f}) | v1_vocal_mean={v1_voc.mean():.3f} | v1_eng_mean={v1_eng.mean():.3f}")


def main() -> None:
    import onnxruntime as ort

    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="*", help="Audio files to test (mp3/flac/wav/opus/m4a)")
    ap.add_argument("--model", type=Path, default=DEFAULT_V2_MODEL)
    ap.add_argument("--start", type=float, default=30.0, help="Start offset in seconds for audio files")
    ap.add_argument("--duration", type=float, default=30.0, help="Window duration in seconds")
    ap.add_argument("--synthetic", action="store_true", help="Run 120/90/140 BPM synthetic click sanity checks")
    ap.add_argument("--parity", type=Path, default=None, help="Verify against sonata_cadence_v2_parity.json")
    ap.add_argument("--compare-v1", action="store_true", help="Also run Cadence v1 side-by-side")
    args = ap.parse_args()

    if not args.model.is_file():
        raise SystemExit(f"Model not found: {args.model}\nDownload artifacts from Colab first.")

    so = ort.SessionOptions()
    so.intra_op_num_threads = 2
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess_v2 = ort.InferenceSession(str(args.model), so, providers=["CPUExecutionProvider"])
    print(f"Loaded v2: {args.model} ({args.model.stat().st_size / (1024 * 1024):.2f} MB)")
    print("Outputs:", [o.name for o in sess_v2.get_outputs()])

    sess_v1 = None
    if args.compare_v1 and DEFAULT_V1_MODEL.is_file():
        sess_v1 = ort.InferenceSession(str(DEFAULT_V1_MODEL), so, providers=["CPUExecutionProvider"])
        print(f"Loaded v1: {DEFAULT_V1_MODEL}")

    if args.parity and args.parity.is_file():
        p = json.loads(args.parity.read_text(encoding="utf-8"))
        t = np.linspace(0, CLIP_SECS, int(CLIP_SECS * SAMPLE_RATE), endpoint=False, dtype=np.float32)
        sine = (0.25 * np.sin(2.0 * math.pi * 440.0 * t)).astype(np.float32)
        mel = compute_mel(sine)[:CLIP_FRAMES]
        mel_err = float(np.max(np.abs(mel[0, :16] - np.array(p["mel_first_frame_16"], dtype=np.float32))))
        outs = sess_v2.run(None, {"mel": mel[None, :, :]})
        print(f"\n=== PARITY CHECK (440 Hz sine) === mel_frame0_max_err={mel_err:.6f}")
        if "sine_loudness_lufs_first_32" in p:
            lerr = float(np.max(np.abs(outs[6][0, :32] - np.array(p["sine_loudness_lufs_first_32"], dtype=np.float32))))
            print(f"  loudness_first_32_max_err={lerr:.6f}")

    if args.synthetic or not args.files:
        for bpm in (90.0, 120.0, 140.0):
            summarize_track(f"SYNTHETIC CLICK {bpm:.0f} BPM", make_synthetic_click(bpm, 30.0), sess_v2, sess_v1)

    for fp in args.files:
        path = Path(fp)
        wav = decode_audio(path, args.start, args.duration)
        ref = ffmpeg_ebur128_lufs(path, args.start, args.duration)
        summarize_track(f"{path.name} @{args.start:.0f}s", wav, sess_v2, sess_v1, ref_lufs=ref)


if __name__ == "__main__":
    main()
