#!/usr/bin/env python3
"""Unified SHA-256-verified publisher for the Sonata ONNX model family.

Families:
  - motif   (Sonata Motif)   -> GH: sonata-motif-v2       | HF: mehmetcanwt/sonata-motif
  - cadence (Sonata Cadence) -> GH: sonata-cadence-v1     | HF: mehmetcanwt/sonata-cadence
  - verse   (Sonata Verse)   -> GH: sonata-verse-v1       | HF: mehmetcanwt/sonata-verse

Always publishes GitHub Releases with `--latest=false` so app releases keep `Latest`.
Never prints or logs Hugging Face tokens.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

GITHUB_REPO = "MehmetCanWT/sonata"
HF_OWNER = "mehmetcanwt"
MANIFEST_VERSION = 1
SHA256SUMS_FILENAME = "SHA256SUMS.txt"
DEFAULT_MODEL_TARGET_COMMIT = "faedff9f12a257b1a72b5412b872444983e85f6f"

REPO_ROOT = Path(__file__).resolve().parents[1]
ARTIFACTS_ROOT = REPO_ROOT / "scripts" / "colab" / "artifacts"

GENRE_LABELS: dict[str, str] = {
    "rock": "Rock",
    "metal": "Metal",
    "punk": "Punk",
    "indie_alt": "Indie / Alt",
    "pop": "Pop",
    "kpop_jpop": "K-Pop / J-Pop",
    "hiphop_rap": "Hip-Hop / Rap",
    "trap_phonk": "Trap / Phonk",
    "lofi_chill": "Lo-Fi / Chill",
    "electronic_edm": "Electronic / EDM",
    "ambient": "Ambient",
    "jazz": "Jazz",
    "blues": "Blues",
    "soul_rnb": "Soul / R&B",
    "classical": "Classical",
    "acoustic_folk": "Acoustic / Folk",
    "country": "Country",
    "latin": "Latin",
    "world_eastern": "World / Eastern",
    "soundtrack": "Soundtrack",
}

MOOD_LABELS: tuple[str, ...] = ("energy", "valence", "chill", "acousticness")

FAMILY_ORDER: tuple[str, ...] = ("motif", "cadence", "verse")

FAMILY_SPECS: dict[str, dict[str, Any]] = {
    "motif": {
        "display_name": "Sonata Motif",
        "hf_repo": f"{HF_OWNER}/sonata-motif",
        "hf_pipeline_tag": "audio-classification",
        "hf_tags": [
            "audio",
            "music",
            "onnx",
            "onnxruntime",
            "music-information-retrieval",
            "audio-embeddings",
            "mood-detection",
            "genre-classification",
            "knowledge-distillation",
            "on-device",
            "sonata",
            "sonata-motif",
        ],
        "hf_datasets": [
            "rkstgr/mtg-jamendo",
        ],
        "manifest_filename": "sonata-motif-manifest.json",
        "schema": "sonata-motif-v1",
        "tagline": "On-device audio embedding, mood, and 20-genre mix intelligence for Sonata.",
        "short_role": "Smart Mix, similarity search, mood & 20-genre tagging",
        "outputs_summary": "`embedding [1,64]`, `mood_scores [1,4]`, `genre_scores [1,20]` (v2)",
        "dsp_ref": "`crates/sonata-core/src/automix/dsp.rs` (`compute_sonata_mel_128`)",
        "overview_md": (
            "Sonata Motif listens directly to audio (zero metadata or play-history dependency) to produce "
            "compact **64-D L2-normalized music embeddings**, **4 continuous mood scores**, and "
            "(in v2) **20 multi-label genre probabilities**. It powers offline similarity search, "
            "cold-start discovery for unheard artists, and automatic mood/genre mixes inside Sonata "
            "with ~20 ms inference per 30-second clip on 2 CPU threads."
        ),
        "capabilities": [
            "**Cold-start audio similarity:** `64-D` L2-normalized embedding ranks songs purely by sound texture, timbre, and energy.",
            "**Continuous mood profiling:** Predicts `energy`, `valence`, `chill`, and `acousticness` in `[0, 1]`.",
            "**20-genre taxonomy (v2):** Scores rock, metal, punk, indie/alt, pop, K-Pop/J-Pop, hip-hop/rap, trap/phonk, lo-fi/chill, EDM, ambient, jazz, blues, soul/R&B, classical, acoustic/folk, country, Latin, world/eastern, and soundtrack.",
            "**Fully offline CPU runtime:** Dynamic `frames` axis runs fast on desktop and mobile via `onnxruntime` without GPUs or cloud calls.",
            "**Exact Sonata DSP parity:** Consumes the same `22050 Hz` 128-bin Slaney Mel frontend used in `sonata-core`.",
        ],
        "limitations": [
            "**Non-commercial music data:** Trained via distillation on Creative Commons datasets (MTG-Jamendo and FMA Medium); distributed strictly for open-source, non-commercial use.",
            "**Teacher ceiling:** Student embeddings and tags inherit biases and label noise from the teacher models (`CLAP` / `MERT-v1-95M`).",
            "**Clip duration:** Trained on 30-second center clips (`1500` frames at `50 fps`); very short intros/outros or silence may yield noisier scores (average multiple windows for full tracks).",
            "**Genre overlap:** Closely related rock/pop/electronic subgenres have lower rank correlation than distinct styles like K-Pop/J-Pop, Trap/Phonk, or Latin.",
        ],
        "quickstart_py": """from huggingface_hub import hf_hub_download
import numpy as np
import onnxruntime as ort

# Download recommended FP16 checkpoint (6.70 MiB, FP32 I/O)
model_path = hf_hub_download(
    repo_id="mehmetcanwt/sonata-motif",
    filename="v2/sonata_motif_v2_fp16.onnx",
)

opts = ort.SessionOptions()
opts.intra_op_num_threads = 2
sess = ort.InferenceSession(model_path, opts, providers=["CPUExecutionProvider"])

# Replace with Sonata's 22050 Hz 128-bin Slaney Mel: ln(1 + 1000 * mel)
mel = np.zeros((1, 1500, 128), dtype=np.float32)  # [batch, frames, n_mels]
embedding, mood_scores, genre_scores = sess.run(None, {"mel": mel})

print("embedding:", embedding.shape, "norm:", float(np.linalg.norm(embedding)))
print("mood_scores:", dict(zip(["energy", "valence", "chill", "acousticness"], mood_scores[0].round(3))))
print("top_genre_idx:", int(np.argmax(genre_scores[0])))""",
        "preprocess_md": [
            "- Sample rate: `22050 Hz` mono",
            "- STFT: `n_fft = 1024`, `hop_length = 441` (`50 fps`), periodic Hann window, zero center pad, magnitude spectrum",
            "- Mel: `128` bins, Slaney scale, `30.0 Hz` – `11000.0 Hz`",
            "- Compression: `ln(1 + 1000 * mel)` (exact `crates/sonata-core/src/automix/dsp.rs` parity)",
            "- Default clip: `30s` (`1500` frames); dynamic `frames` axis supported",
        ],
        "versions": {
            "v2": {
                "dir": ARTIFACTS_ROOT / "motif_v2",
                "tag": "sonata-motif-v2",
                "title": "Sonata Motif v2 (ONNX)",
                "source_manifest": "sonata_motif_v2_manifest.json",
                "parity_file": "sonata_motif_v2_parity.json",
                "history_file": "train_history_v2.json",
                "default_rec": None,
                "summary": "Flagship production model with dual-teacher distillation (`CLAP + MERT`), 12,994 diverse tracks, and a 20-genre head.",
                "highlights": [
                    "Upgraded to **`EfficientAT/mn10_as` (`w=1.0`)** distilled from a dual teacher ensemble: **`laion/larger_clap_music` + `m-a-p/MERT-v1-95M`**.",
                    "Scaled to **12,994 training tracks / 1,100 validation tracks** combining **`MTG-Jamendo`** and balanced **`FMA Medium`**.",
                    "Adds a **20-genre multi-label head** (`val_genre_rho = 0.7681` mean Spearman across global styles including K-Pop/J-Pop, Trap/Phonk, World/Eastern, and Latin).",
                    "Recommended **`fp16` (`6.70 MiB`)** hits **`21.2 ms` / 30s clip** on 2 CPU threads with **`0.99999` cosine parity** against FP32.",
                ],
                "variant_note": (
                    "**Pick `fp16` (`6.70 MiB`, recommended):** virtually lossless vs FP32 (`cos 0.99999`, `mood MAE 0.0005`, `genre MAE 0.0007`), "
                    "half the disk footprint of FP32, and **~9.6× faster** than full Conv dynamic INT8 (`q8`, `203.2 ms`) on CPU `onnxruntime`. "
                    "`q8_matmul` (`7.58 MiB`) is slightly larger than `fp16` because Conv layers stay FP32."
                ),
                "onnx_files": [
                    ("fp16", "sonata_motif_v2_fp16.onnx"),
                    ("q8", "sonata_motif_v2_q8.onnx"),
                    ("q8_matmul", "sonata_motif_v2_q8_matmul.onnx"),
                    ("fp32", "sonata_motif_v2_fp32.onnx"),
                ],
            },
        },
    },
    "cadence": {
        "display_name": "Sonata Cadence",
        "hf_repo": f"{HF_OWNER}/sonata-cadence",
        "hf_pipeline_tag": "audio-classification",
        "hf_tags": [
            "audio",
            "music",
            "onnx",
            "onnxruntime",
            "music-information-retrieval",
            "automix",
            "beat-tracking",
            "downbeat-tracking",
            "tempo-estimation",
            "loudness-lufs",
            "vocal-activity-detection",
            "key-detection",
            "camelot-wheel",
            "knowledge-distillation",
            "on-device",
            "sonata",
            "sonata-cadence",
        ],
        "hf_datasets": [
            "rkstgr/mtg-jamendo",
        ],
        "manifest_filename": "sonata-cadence-manifest.json",
        "schema": "sonata-cadence-v1",
        "tagline": "On-device Automix model predicting 50 fps beats, downbeats, global tempo, LUFS loudness, vocal activity, section energy, and 24-key Camelot harmony.",
        "short_role": "Automix transitions, beat/BPM tracking, LUFS loudness, vocal clash avoidance & harmonic mixing",
        "outputs_summary": "`vocal_activity [1,T]`, `section_energy [1,T]`, `camelot_probs [1,24]`, `beat_logits [1,T]`, `downbeat_logits [1,T]`, `tempo_probs [1,181]`, `loudness_lufs [1,T]` (v2)",
        "dsp_ref": "`crates/sonata-core/src/automix/dsp.rs` (`compute_sonata_mel_128`)",
        "overview_md": (
            "Sonata Cadence replaces heavy source separation, standalone beat trackers, loudness meters, and key estimators during Automix planning. "
            "In a single CPU pass over Sonata's `50 fps` Mel spectrogram, v2 emits frame-level **beat and downbeat logits**, **global tempo probabilities (40–220 BPM)**, "
            "**ITU-R BS.1770-4 causal K-weighted LUFS loudness**, **vocal activity**, **section energy contours**, and "
            "**24-class Camelot wheel probabilities** (`1A..12A`, `1B..12B`) for seamless Spotify-style transitions."
        ),
        "capabilities": [
            "**50 fps beat & downbeat tracking (v2):** Distilled from `CPJKU beat_this (final0)` with shift-tolerant BCE + soft distillation (`beat F1 0.863`, `downbeat F1 0.620`).",
            "**Global BPM distribution (v2):** 181-class tempo head covering `40–220 BPM` (`84.4%` octave-folded ±2% accuracy).",
            "**Perceptual loudness metering (v2):** Dedicated un-normalized raw-Mel calibration branch predicting causal `ITU-R BS.1770-4` 1-second K-weighted LUFS (`0.86 LU` MAE).",
            "**50 fps vocal activity detection:** Distilled from `HDEMUCS_HIGH_MUSDB_PLUS` vocal stems to prevent vocal clashes in transitions (`F1 0.852`, `r 0.891` in v2).",
            "**Section energy tracking:** Smooth perceptual energy contour in `[0, 1]` guides fade-in/fade-out timing (`MAE 0.031` in v2).",
            "**24-key Camelot harmonic classification:** Distilled from `MusicalKeyCNN` (MIT) into `1A..12A` (minor) and `1B..12B` (major) probabilities (`86.9%` top-1 / `91.3%` MIREX in v2).",
            "**Two-scale TCN + Transformer architecture (v2):** `RawLoudness + Mel/Flux FreqConv2D + Two-Scale DW-TCN + 3x Transformer (192ch)` runs in `71.2 ms` per 30s clip on 2 CPU threads (`4.36 MiB` FP16).",
        ],
        "limitations": [
            "**Non-commercial music data:** Trained on Creative Commons music tracks from MTG-Jamendo and FMA Medium; distributed strictly for open-source, non-commercial use.",
            "**Teacher distillation bounds:** Predictions inherit errors from `beat_this (final0)`, `HDEMUCS_HIGH_MUSDB_PLUS`, and `MusicalKeyCNN` (e.g., rubato/unmetered tracks, ambiguous/modal keys, or separation bleed).",
            "**Clip window & dynamics:** Trained on 30-second intro/center/outro windows (`1500` frames); tracks with mid-song key or tempo changes should be evaluated per section.",
            "**Atonal / heavily distorted audio:** Percussive-only, noise, or extreme distortion tracks may yield flat Camelot distributions or lower beat confidence.",
        ],
        "quickstart_py": """from huggingface_hub import hf_hub_download
import numpy as np
import onnxruntime as ort

# Recommended FP16 checkpoint (4.57 MB / 4.36 MiB, FP32 I/O, ~71 ms on 2 CPU threads)
model_path = hf_hub_download(
    repo_id="mehmetcanwt/sonata-cadence",
    filename="v2/sonata_cadence_v2_fp16.onnx",
)

opts = ort.SessionOptions()
opts.intra_op_num_threads = 2
sess = ort.InferenceSession(model_path, opts, providers=["CPUExecutionProvider"])

# Replace with Sonata's 22050 Hz 128-bin Slaney Mel: ln(1 + 1000 * mel)
mel = np.zeros((1, 1500, 128), dtype=np.float32)  # [batch, frames, n_mels]
(
    vocal_activity,
    section_energy,
    camelot_probs,
    beat_logits,
    downbeat_logits,
    tempo_probs,
    loudness_lufs,
) = sess.run(None, {"mel": mel})

print("vocal:", vocal_activity.shape, "energy:", section_energy.shape, "lufs:", loudness_lufs.shape)
print("beat_logits:", beat_logits.shape, "downbeat_logits:", downbeat_logits.shape)
print("top_bpm:", 40 + int(np.argmax(tempo_probs[0])), "top_camelot_idx:", int(np.argmax(camelot_probs[0])))""",
        "preprocess_md": [
            "- Sample rate: `22050 Hz` mono",
            "- STFT: `n_fft = 1024`, `hop_length = 441` (`50 fps`), periodic Hann window, zero center pad, magnitude spectrum",
            "- Mel: `128` bins, Slaney scale, `30.0 Hz` – `11000.0 Hz`",
            "- Compression: `ln(1 + 1000 * mel)` (exact `crates/sonata-core/src/automix/dsp.rs` parity)",
            "- Outputs (v2): `vocal_activity [1, T]`, `section_energy [1, T]`, `camelot_probs [1, 24]`, `beat_logits [1, T]`, `downbeat_logits [1, T]`, `tempo_probs [1, 181]`, `loudness_lufs [1, T]`",
        ],
        "versions": {
            "v1": {
                "dir": ARTIFACTS_ROOT / "cadence_v1",
                "tag": "sonata-cadence-v1",
                "title": "Sonata Cadence v1 (ONNX)",
                "source_manifest": "sonata_cadence_v1_manifest.json",
                "parity_file": "sonata_cadence_v1_parity.json",
                "history_file": "train_history_cadence_v1.json",
                "default_rec": None,
                "summary": "Initial multi-task Automix model unifying 50 fps vocal activity, section energy, and 24-key Camelot classification.",
                "highlights": [
                    "Compact **`FreqConv2D + Dilated DW-TCN (192ch)`** architecture with dynamic frame-length ONNX axes.",
                    "Dual teacher distillation: **`torchaudio HDEMUCS_HIGH_MUSDB_PLUS`** (vocals/energy) + **`MusicalKeyCNN` (MIT, 24 Camelot keys)**.",
                    "Consumes the exact `22050 Hz` 128-bin Slaney Mel frontend already implemented in `sonata-core` — zero extra DSP code.",
                    "Outputs normalized `vocal_activity`, `section_energy`, and `camelot_probs` in a single forward pass.",
                    "Superseded by **Sonata Cadence v2** (adds beats, downbeats, global BPM, causal BS.1770 LUFS, 2.5× more data, and higher accuracy across every head).",
                ],
                "variant_note": (
                    "**Prefer the manifest-recommended variant (`fp16` when ≤ 5 MiB):** on CPU `onnxruntime`, `fp16` avoids slow "
                    "dynamic `ConvInteger` kernels while staying compact and closely matching FP32 outputs. "
                    "Inspect the parity column above to compare latency vs MAE across variants."
                ),
                "onnx_files": [
                    ("fp16", "sonata_cadence_v1_fp16.onnx"),
                    ("q8", "sonata_cadence_v1_q8.onnx"),
                    ("q8_matmul", "sonata_cadence_v1_q8_matmul.onnx"),
                    ("fp32", "sonata_cadence_v1_fp32.onnx"),
                ],
            },
            "v2": {
                "dir": ARTIFACTS_ROOT / "cadence_v2",
                "tag": "sonata-cadence-v2",
                "title": "Sonata Cadence v2 (ONNX)",
                "source_manifest": "sonata_cadence_v2_manifest.json",
                "parity_file": "sonata_cadence_v2_parity.json",
                "history_file": "train_history_cadence_v2.json",
                "default_rec": "fp16",
                "summary": "Production multi-task Automix model adding 50 fps beats, downbeats, global tempo (40–220 BPM), and ITU-R BS.1770-4 LUFS loudness with major accuracy gains on vocals, energy, and harmony.",
                "highlights": [
                    "Upgraded to **`RawLoudness + Mel/Flux FreqConv2D + Two-Scale DW-TCN + 3x Transformer (192ch)`** (`2.367M` params, dynamic `frames` axis verified across `T = 333, 400, 1500, 2251`).",
                    "Trained on **9,996 tracks / 1,000 validation tracks** combining **MTG-Jamendo** and balanced **FMA Medium** with intro/center/outro window sampling.",
                    "4-teacher distillation: **`CPJKU beat_this (final0)`** + **`HDEMUCS_HIGH_MUSDB_PLUS`** + **`MusicalKeyCNN (MIT)`** + **causal `ITU-R BS.1770-4` K-weighting**.",
                    "Massive gains over v1: vocal F1 **`0.633 → 0.852`**, vocal r **`0.767 → 0.891`**, energy MAE **`0.117 → 0.031`**, key top-1 **`0.791 → 0.869`** / MIREX **`0.857 → 0.913`**, plus **beat F1 `0.863`**, **downbeat F1 `0.620`**, **BPM acc `0.844`**, and **LUFS MAE `0.86 LU`**.",
                    "Recommended **`fp16` (`4.57 MiB`)** runs in **`71.2 ms` / 30s clip** on 2 CPU threads with near-lossless FP32 parity (`vocal MAE 0.00006`, `beat logit MAE 0.00191`, `LUFS MAE 0.00569`).",
                ],
                "variant_note": (
                    "**Pick `fp16` (`4.57 MiB`, recommended):** half the size of `fp32` (`9.06 MiB`), nearly identical latency (`71.2 ms` vs `68.5 ms`), "
                    "and virtually lossless parity across all 7 outputs — far more accurate than `q8_matmul` (`5.79 MiB`) and **6.8× faster** than dynamic Conv `q8` (`484.0 ms`)."
                ),
                "onnx_files": [
                    ("fp16", "sonata_cadence_v2_fp16.onnx"),
                    ("q8_matmul", "sonata_cadence_v2_q8_matmul.onnx"),
                    ("q8", "sonata_cadence_v2_q8.onnx"),
                    ("fp32", "sonata_cadence_v2_fp32.onnx"),
                ],
            },
        },
    },
    "verse": {
        "display_name": "Sonata Verse",
        "hf_repo": f"{HF_OWNER}/sonata-verse",
        "hf_pipeline_tag": "automatic-speech-recognition",
        "hf_tags": [
            "audio",
            "music",
            "onnx",
            "onnxruntime",
            "forced-alignment",
            "lyric-sync",
            "multilingual",
            "ctc",
            "singing-voice",
            "knowledge-distillation",
            "on-device",
            "sonata",
            "sonata-verse",
        ],
        "hf_datasets": [
            "rkstgr/mtg-jamendo",
            "jamendolyrics/jam-alt",
        ],
        "hf_language": ["multilingual"],
        "manifest_filename": "sonata-verse-manifest.json",
        "schema": "sonata-verse-v1",
        "tagline": "On-device multilingual (1,130+ languages) singing-voice CTC forced-alignment model distilled from Meta MMS_FA.",
        "short_role": "Multilingual singing-voice CTC lyric forced alignment",
        "outputs_summary": "`log_probs [1,T_out,29]` at `50 fps` (Romanized CTC)",
        "dsp_ref": "`scripts/colab/train_sonata_lyric_sync_v1.py` (`compute_mel_16k`, 16 kHz Slaney Mel)",
        "overview_md": (
            "Sonata Verse enables offline word- and line-level lyric synchronization across **1,130+ languages** "
            "without shipping a massive multilingual ASR checkpoint. Distilled from `HDEMUCS_HIGH_MUSDB_PLUS` vocal "
            "isolation feeding Meta's `MMS_FA` CTC aligner, it maps mixed-audio `16 kHz` Mel spectrograms directly "
            "to `50 fps` Romanized CTC `log_probs` over 29 tokens for lightweight Viterbi forced alignment."
        ),
        "capabilities": [
            "**Multilingual coverage:** Targets Meta `MMS_FA`'s 29-token Romanized CTC alphabet covering 1,130+ languages (romanize target lyrics before Viterbi alignment).",
            "**Mix-to-alignment in one pass:** Trained directly on full-mix audio distilled against Demucs-isolated vocals, avoiding runtime stem separation.",
            "**Conformer-lite student:** `2× Conv1d Subsample + 6-block Conformer-lite (256d)` downsamples `100 fps` input Mel features to `50 fps` CTC emissions.",
            "**Independent singing benchmark:** Evaluated zero-shot on held-out multilingual songs from `jamendolyrics/jam-alt`.",
        ],
        "limitations": [
            "**Non-commercial music data:** Trained on Creative Commons music tracks from MTG-Jamendo and evaluated on `jamendolyrics/jam-alt`; strictly for open-source, non-commercial use.",
            "**Romanized forced alignment only:** Not a free-form transcription/ASR model — requires known lyrics Romanized into the 29-token `MMS_FA` vocabulary (see `vocab` in `sonata_verse_v1_manifest.json`).",
            "**Heavy backing / scream / overlap:** Extreme vocal distortion, dense choirs, or long instrumental solos can drift onset timestamps without silence/VAD gating.",
            "**Chunked long tracks:** Trained on 20-second clips (`2000` frames at `100 fps`); chunk long songs consistently when running Viterbi alignment.",
        ],
        "quickstart_py": """from huggingface_hub import hf_hub_download
import numpy as np
import onnxruntime as ort

# Check sonata-verse-manifest.json for the recommended variant and 29-token vocab
model_path = hf_hub_download(
    repo_id="mehmetcanwt/sonata-verse",
    filename="v1/sonata_verse_v1_q8_matmul.onnx",
)

opts = ort.SessionOptions()
opts.intra_op_num_threads = 2
sess = ort.InferenceSession(model_path, opts, providers=["CPUExecutionProvider"])

# Replace with 16 kHz 80-bin Slaney Mel: ln(max(mel, 1e-6)) at 100 fps
mel_16k = np.zeros((1, 2000, 80), dtype=np.float32)  # [batch, frames, n_mels]
(log_probs,) = sess.run(None, {"mel_16k": mel_16k})

print("log_probs:", log_probs.shape)  # [1, ~1000, 29] at 50 fps""",
        "preprocess_md": [
            "- Sample rate: `16000 Hz` mono",
            "- STFT: `n_fft = 400`, `hop_length = 160` (`100 fps`), periodic Hann window, zero center pad, magnitude spectrum",
            "- Mel: `80` bins, Slaney scale, `0.0 Hz` – `8000.0 Hz`",
            "- Compression: `ln(max(mel, 1e-6))`",
            "- Output: `log_probs [1, T_out, 29]` at `50 fps` over `MMS_FA` Romanized CTC vocabulary (`blank_id = 0`)",
        ],
        "versions": {
            "v1": {
                "dir": ARTIFACTS_ROOT / "verse_v1",
                "tag": "sonata-verse-v1",
                "title": "Sonata Verse v1 (ONNX)",
                "source_manifest": "sonata_verse_v1_manifest.json",
                "parity_file": "sonata_verse_v1_parity.json",
                "history_file": "train_history_verse_v1.json",
                "default_rec": None,
                "summary": "Initial multilingual singing-voice CTC forced-alignment model distilled from Demucs-isolated vocals + Meta MMS_FA.",
                "highlights": [
                    "**`2× Conv1d Subsample + 6-block Conformer-lite (256d)`** mapping full-mix `16 kHz` Mel features straight to `50 fps` CTC emissions.",
                    "Distilled from **`torchaudio HDEMUCS_HIGH_MUSDB_PLUS`** vocal separation + **`torchaudio MMS_FA`** (1,130+ languages, 29-token Romanized vocab).",
                    "Evaluated end-to-end with Viterbi forced alignment on held-out multilingual songs from **`jamendolyrics/jam-alt`**.",
                    "Includes `q8_matmul`, `fp16`, and `fp32` ONNX checkpoints so attention/FFN layers quantize cleanly without slow Conv INT8 kernels.",
                ],
                "variant_note": (
                    "**Prefer `q8_matmul` when listed as recommended:** Conformer-lite is dominated by linear projections (`MatMul`/`Gemm`), "
                    "so quantizing those layers cuts model size substantially while preserving low `log_probs` MAE vs FP32. "
                    "Use `fp16` if your runtime prefers half-precision weights with FP32 I/O."
                ),
                "onnx_files": [
                    ("fp16", "sonata_verse_v1_fp16.onnx"),
                    ("q8_matmul", "sonata_verse_v1_q8_matmul.onnx"),
                    ("fp32", "sonata_verse_v1_fp32.onnx"),
                ],
            },
        },
    },
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_sha256sums(sums_text: str, file_map: dict[str, Path]) -> None:
    seen: set[str] = set()
    for raw_line in sums_text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        parts = line.split(None, 1)
        if len(parts) != 2:
            raise ValueError(f"Malformed SHA256SUMS line: {raw_line!r}")
        digest, fname = parts[0].strip().lower(), parts[1].strip()
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError(f"Invalid SHA-256 hex digest for {fname}")
        if "/" in fname or "\\" in fname or ".." in fname:
            raise ValueError(f"Unsafe filename in SHA256SUMS: {fname!r}")
        if fname in seen:
            raise ValueError(f"Duplicate filename in SHA256SUMS: {fname!r}")
        seen.add(fname)
        if fname not in file_map:
            raise ValueError(f"SHA256SUMS references missing file: {fname}")
        actual = sha256_file(file_map[fname])
        if actual != digest:
            raise ValueError(f"SHA-256 mismatch for {fname}: expected {digest}, got {actual}")
    missing = set(file_map.keys()) - seen
    if missing:
        raise ValueError(f"SHA256SUMS missing files: {sorted(missing)}")


def extract_latency_ms(m: dict[str, Any]) -> float | None:
    metrics = m.get("metrics") or {}
    if isinstance(metrics.get("cpu_2t_ms_per_30s"), (int, float)):
        return float(metrics["cpu_2t_ms_per_30s"])
    vb = metrics.get("variant_bench")
    if isinstance(vb, dict):
        for k in ("cpu_2t_ms", "cpu_2t_ms_20s"):
            if isinstance(vb.get(k), (int, float)):
                return float(vb[k])
    return None


def build_bundle(family: str, ver: str) -> tuple[list[dict[str, Any]], dict[str, Path], dict[str, Any]]:
    fspec = FAMILY_SPECS[family]
    vcfg = fspec["versions"][ver]
    art_dir: Path = vcfg["dir"]
    src_path = art_dir / vcfg["source_manifest"]
    if not src_path.is_file():
        raise FileNotFoundError(f"Missing source manifest: {src_path}")
    src = json.loads(src_path.read_text(encoding="utf-8"))

    parity_path = art_dir / vcfg["parity_file"]
    if not parity_path.is_file():
        raise FileNotFoundError(f"Missing parity file: {parity_path}")
    history_path = art_dir / vcfg["history_file"]

    rec_variant = vcfg["default_rec"] or src.get("recommended_variant")
    datasets_val = src.get("datasets") or ([src["dataset"]] if src.get("dataset") else [])
    teachers_val = src.get("teachers") or ([src["teacher"]] if src.get("teacher") else [])
    backbone_val = src.get("backbone") or src.get("architecture", "")
    license_note = src.get(
        "license_note",
        "Open-source / non-commercial (trained on Creative Commons music datasets).",
    )

    tag = vcfg["tag"]
    hf_repo = fspec["hf_repo"]
    models: list[dict[str, Any]] = []
    file_map: dict[str, Path] = {}

    for variant, fname in vcfg["onnx_files"]:
        fpath = art_dir / fname
        if not fpath.is_file():
            continue
        digest = sha256_file(fpath)
        size_bytes = fpath.stat().st_size
        gh_url = f"https://github.com/{GITHUB_REPO}/releases/download/{tag}/{fname}"
        hf_url = f"https://huggingface.co/{hf_repo}/resolve/main/{ver}/{fname}"

        metrics: dict[str, Any] = {}
        if "best_val" in src:
            metrics["best_val"] = src["best_val"]
        if "jam_alt_benchmark" in src:
            metrics["jam_alt_benchmark"] = src["jam_alt_benchmark"]
        if "int8_quality" in src and variant == "q8":
            metrics["int8_quality"] = src["int8_quality"]
        if "quant_parity_50val" in src and variant == "q8":
            metrics["quant_parity_50val"] = src["quant_parity_50val"]
        if family == "motif" and ver == "v1":
            if variant == "fp16" and src.get("fp16_cpu_2thread_ms_per_30s") is not None:
                metrics["cpu_2t_ms_per_30s"] = src["fp16_cpu_2thread_ms_per_30s"]
            elif variant == "q8" and src.get("cpu_2thread_ms_per_30s") is not None:
                metrics["cpu_2t_ms_per_30s"] = src["cpu_2thread_ms_per_30s"]
        else:
            vb = (src.get("variants") or {}).get(variant)
            if vb:
                metrics["variant_bench"] = vb

        models.append(
            {
                "id": f"sonata-{family}-{ver}-{variant}",
                "family": family,
                "display_name": f"{fspec['display_name']} {ver} ({variant})",
                "version": ver,
                "variant": variant,
                "recommended": (variant == rec_variant),
                "filename": fname,
                "sha256": digest,
                "size_bytes": size_bytes,
                "github_release_tag": tag,
                "github_url": gh_url,
                "huggingface_url": hf_url,
                "mirrors": [hf_url],
                "architecture": backbone_val,
                "teachers": teachers_val,
                "datasets": datasets_val,
                "license_note": license_note,
                "train_items": src.get("train_tracks") or src.get("train_clips"),
                "val_items": src.get("val_tracks") or src.get("val_clips"),
                "input": src.get("input", {}),
                "outputs": src.get("outputs") or ({"output": src["output"]} if "output" in src else {}),
                "mel_config": src.get("mel_config", {}),
                "metrics": metrics,
                "parity_file": vcfg["parity_file"],
            }
        )
        file_map[fname] = fpath

    if not models:
        raise RuntimeError(f"No ONNX files found in {art_dir}")

    file_map[vcfg["parity_file"]] = parity_path
    file_map[vcfg["source_manifest"]] = src_path
    if history_path.is_file():
        file_map[vcfg["history_file"]] = history_path

    return models, file_map, src


def render_sha256sums(file_map: dict[str, Path]) -> str:
    return "\n".join(f"{sha256_file(file_map[fn])}  {fn}" for fn in sorted(file_map.keys())) + "\n"


def make_manifest(family: str, models: list[dict[str, Any]], tag: str) -> dict[str, Any]:
    fspec = FAMILY_SPECS[family]
    return {
        "version": MANIFEST_VERSION,
        "schema": fspec["schema"],
        "family": family,
        "display_name": fspec["display_name"],
        "tag": tag,
        "generated_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "repository": f"https://github.com/{GITHUB_REPO}",
        "huggingface_repo": f"https://huggingface.co/{fspec['hf_repo']}",
        "models": models,
    }


def version_sort_key(ver: str) -> tuple[int, str]:
    digits = ver[1:] if ver.startswith("v") else ver
    return (int(digits), ver) if digits.isdigit() else (-1, ver)


def latency_column_label(family: str) -> str:
    return "CPU 2t (20s)" if family == "verse" else "CPU 2t (30s)"


def format_shape(shape: Any) -> str:
    if not isinstance(shape, list):
        return "-"
    return "[" + ", ".join(str(x) for x in shape) + "]"


def format_genre_label(slug: str) -> str:
    if slug in GENRE_LABELS:
        return GENRE_LABELS[slug]
    return slug.replace("_", " ").title()


def format_parity_cell(family: str, ver: str, m: dict[str, Any]) -> str:
    variant = m["variant"]
    if variant == "fp32":
        return "Reference (FP32)"
    metrics = m.get("metrics") or {}
    if family == "motif" and ver == "v1":
        if variant == "q8" and isinstance(metrics.get("quant_parity_50val"), dict):
            qp = metrics["quant_parity_50val"]
            cos_v = qp.get("mean_embedding_cosine")
            mae_v = qp.get("mean_mood_mae")
            parts = []
            if isinstance(cos_v, (int, float)):
                parts.append(f"cos {cos_v:.4f}")
            if isinstance(mae_v, (int, float)):
                parts.append(f"mood MAE {mae_v:.4f}")
            return " · ".join(parts) if parts else "-"
        if variant == "fp16":
            return "FP16 weights (FP32 I/O)"
        return "-"
    vb = metrics.get("variant_bench")
    if isinstance(vb, dict):
        parts: list[str] = []
        if isinstance(vb.get("emb_cos_vs_fp32"), (int, float)):
            parts.append(f"cos {vb['emb_cos_vs_fp32']:.5f}")
        if isinstance(vb.get("mood_mae_vs_fp32"), (int, float)):
            parts.append(f"mood MAE {vb['mood_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("genre_mae_vs_fp32"), (int, float)):
            parts.append(f"genre MAE {vb['genre_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("vocal_mae_vs_fp32"), (int, float)):
            parts.append(f"vocal MAE {vb['vocal_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("vocal_activity_mae_vs_fp32"), (int, float)):
            parts.append(f"vocal MAE {vb['vocal_activity_mae_vs_fp32']:.5f}")
        if isinstance(vb.get("energy_mae_vs_fp32"), (int, float)):
            parts.append(f"energy MAE {vb['energy_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("section_energy_mae_vs_fp32"), (int, float)):
            parts.append(f"energy MAE {vb['section_energy_mae_vs_fp32']:.5f}")
        if isinstance(vb.get("key_mae_vs_fp32"), (int, float)):
            parts.append(f"key MAE {vb['key_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("camelot_probs_mae_vs_fp32"), (int, float)):
            parts.append(f"key MAE {vb['camelot_probs_mae_vs_fp32']:.5f}")
        if isinstance(vb.get("beat_logits_mae_vs_fp32"), (int, float)):
            parts.append(f"beat MAE {vb['beat_logits_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("downbeat_logits_mae_vs_fp32"), (int, float)):
            parts.append(f"db MAE {vb['downbeat_logits_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("tempo_probs_mae_vs_fp32"), (int, float)):
            parts.append(f"tempo MAE {vb['tempo_probs_mae_vs_fp32']:.5f}")
        if isinstance(vb.get("loudness_lufs_mae_vs_fp32"), (int, float)):
            parts.append(f"LUFS MAE {vb['loudness_lufs_mae_vs_fp32']:.4f}")
        if isinstance(vb.get("logprob_mae_vs_fp32"), (int, float)):
            parts.append(f"log-prob MAE {vb['logprob_mae_vs_fp32']:.4f}")
        if parts:
            return " · ".join(parts)
    if variant == "fp16":
        return "FP16 weights (FP32 I/O)"
    return "-"


def render_family_nav_table(current_family: str) -> list[str]:
    lines = [
        "| Model | Purpose | Outputs | Hugging Face | GitHub Releases |",
        "| :--- | :--- | :--- | :--- | :--- |",
    ]
    for fam in FAMILY_ORDER:
        spec = FAMILY_SPECS[fam]
        name = f"**{spec['display_name']}** *(this repo)*" if fam == current_family else spec["display_name"]
        hf_link = f"[`{spec['hf_repo']}`](https://huggingface.co/{spec['hf_repo']})"
        gh_tags = [
            f"[`{spec['versions'][v]['tag']}`](https://github.com/{GITHUB_REPO}/releases/tag/{spec['versions'][v]['tag']})"
            for v in sorted(spec["versions"].keys(), key=version_sort_key, reverse=True)
        ]
        lines.append(
            f"| {name} | {spec['short_role']} | {spec['outputs_summary']} | {hf_link} | {', '.join(gh_tags)} |"
        )
    return lines


def render_io_contract_table(m: dict[str, Any]) -> list[str]:
    lines = [
        "| Direction | Tensor | Dtype | Shape | Notes |",
        "| :--- | :--- | :--- | :--- | :--- |",
    ]
    inp = m.get("input") or {}
    if inp:
        notes_parts: list[str] = []
        if inp.get("default_frames"):
            notes_parts.append(f"Default `{inp['default_frames']}` frames")
        if inp.get("fps"):
            notes_parts.append(f"`{inp['fps']:g} fps`")
        notes_parts.append("dynamic `frames` axis")
        lines.append(
            f"| Input | `{inp.get('name', 'input')}` | `{inp.get('dtype', 'float32')}` | `{format_shape(inp.get('shape'))}` | {', '.join(notes_parts)} |"
        )
    outputs = m.get("outputs") or {}
    for key, spec in outputs.items():
        if not isinstance(spec, dict):
            continue
        tname = spec.get("name") or key
        dtype = spec.get("dtype", "float32")
        shape_str = format_shape(spec.get("shape"))
        notes: list[str] = []
        if spec.get("l2_normalized"):
            notes.append("L2-normalized embedding")
        if spec.get("range"):
            lo, hi = spec["range"][0], spec["range"][1]
            notes.append(f"Range `[{lo}, {hi}]`")
        if spec.get("fps"):
            notes.append(f"`{spec['fps']:g} fps`")
        if spec.get("labels"):
            labels = spec["labels"]
            if len(labels) <= 6:
                notes.append(", ".join(f"`{x}`" for x in labels))
            else:
                notes.append(f"{len(labels)} multi-label classes")
        if spec.get("camelot_labels"):
            notes.append("24 Camelot keys (`1A..12A`, `1B..12B`)")
        if tname == "log_probs":
            notes.append("`MMS_FA` Romanized CTC vocab (`blank_id = 0`)")
        lines.append(f"| Output | `{tname}` | `{dtype}` | `{shape_str}` | {'; '.join(notes) if notes else '-'} |")
    return lines


def render_mel_frontend_table(mel_cfg: dict[str, Any], family: str) -> list[str]:
    fspec = FAMILY_SPECS[family]
    if not mel_cfg:
        return list(fspec["preprocess_md"])
    sr = mel_cfg.get("sample_rate", "-")
    n_fft = mel_cfg.get("n_fft", "-")
    hop = mel_cfg.get("hop_length", "-")
    fps_str = f"{sr / hop:g} fps" if isinstance(sr, (int, float)) and isinstance(hop, (int, float)) and hop else "-"
    fmin = mel_cfg.get("f_min_hz", "-")
    fmax = mel_cfg.get("f_max_hz", "-")
    n_mels = mel_cfg.get("n_mels", "-")
    scale = str(mel_cfg.get("scale", "slaney")).capitalize()
    win = mel_cfg.get("window", "hann_periodic")
    pad = mel_cfg.get("center_pad", "zero")
    spectrum = mel_cfg.get("spectrum", "magnitude")
    comp = mel_cfg.get("compression", "-")
    return [
        "| Parameter | Value |",
        "| :--- | :--- |",
        f"| Sample Rate | `{sr} Hz` mono |",
        f"| STFT | `n_fft = {n_fft}`, `hop_length = {hop}` (`{fps_str}`), `{spectrum}` spectrum |",
        f"| Mel Filterbank | `{n_mels}` bins, {scale} scale, `{fmin} Hz` – `{fmax} Hz` |",
        f"| Window & Padding | `{win}`, center pad `{pad}` |",
        f"| Compression | `{comp}` |",
        f"| Reference | {fspec['dsp_ref']} |",
    ]


def render_eval_tables(family: str, ver: str, models_in_ver: list[dict[str, Any]]) -> list[str]:
    rep = next((x for x in models_in_ver if x.get("recommended")), models_in_ver[0])
    metrics = rep.get("metrics") or {}
    bv = metrics.get("best_val") or {}
    lines: list[str] = []

    if family == "motif":
        if ver == "v1":
            cols = []
            vals = []
            for label, key, fmt in [
                ("Epoch", "epoch", "{}"),
                ("Val Loss", "loss", "{:.4f}"),
                ("Embedding Cosine", "val_cos", "{:.4f}"),
                ("Mean Mood Spearman ρ", "mean_rho", "{:.4f}"),
                ("Mood MAE", "val_mae", "{:.4f}"),
            ]:
                if isinstance(bv.get(key), (int, float)):
                    cols.append(label)
                    vals.append(fmt.format(bv[key]))
            if cols:
                lines += [
                    "| " + " | ".join(cols) + " |",
                    "| " + " | ".join([":---:" for _ in cols]) + " |",
                    "| " + " | ".join(vals) + " |",
                ]
            rhos = bv.get("val_spearman")
            if isinstance(rhos, list) and len(rhos) == len(MOOD_LABELS):
                lines += [
                    "",
                    "| Mood Dimension | Spearman ρ |",
                    "| :--- | ---: |",
                ]
                for lbl, r in zip(MOOD_LABELS, rhos):
                    lines.append(f"| `{lbl}` | `{r:.3f}` |")
            q8_m = next((x for x in models_in_ver if isinstance((x.get("metrics") or {}).get("int8_quality"), dict)), None)
            if q8_m:
                iq = q8_m["metrics"]["int8_quality"]
                if isinstance(iq.get("energy_vs_chill_corr"), (int, float)) or isinstance(iq.get("pairwise_cosine_mean"), (int, float)):
                    parts = []
                    if isinstance(iq.get("energy_vs_chill_corr"), (int, float)):
                        parts.append(f"`energy` vs `chill` correlation: **`{iq['energy_vs_chill_corr']:.2f}`**")
                    if isinstance(iq.get("pairwise_cosine_mean"), (int, float)):
                        parts.append(f"mean pairwise cosine: **`{iq['pairwise_cosine_mean']:.3f}`**")
                    lines += ["", f"INT8 sanity check (`q8`): {' · '.join(parts)}."]
        else:
            cols = []
            vals = []
            for label, key, fmt in [
                ("Epoch", "epoch", "{}"),
                ("Val Loss", "loss", "{:.4f}"),
                ("Embedding Cosine", "val_cos", "{:.4f}"),
                ("Mean Mood ρ", "val_mood_rho", "{:.4f}"),
                ("Mood MAE", "val_mood_mae", "{:.4f}"),
                ("Mean 20-Genre ρ", "val_genre_rho", "{:.4f}"),
            ]:
                if isinstance(bv.get(key), (int, float)):
                    cols.append(label)
                    vals.append(fmt.format(bv[key]))
            if cols:
                lines += [
                    "| " + " | ".join(cols) + " |",
                    "| " + " | ".join([":---:" for _ in cols]) + " |",
                    "| " + " | ".join(vals) + " |",
                ]
            rhos = bv.get("val_mood_rhos")
            if isinstance(rhos, list) and len(rhos) == len(MOOD_LABELS):
                lines += [
                    "",
                    "**Per-Mood Validation (Spearman ρ)**",
                    "",
                    "| Mood Dimension | Spearman ρ |",
                    "| :--- | ---: |",
                ]
                for lbl, r in zip(MOOD_LABELS, rhos):
                    lines.append(f"| `{lbl}` | `{r:.3f}` |")
            grhos = bv.get("val_genre_rhos")
            if isinstance(grhos, dict) and grhos:
                sorted_g = sorted(grhos.items(), key=lambda kv: float(kv[1]), reverse=True)
                half = (len(sorted_g) + 1) // 2
                lines += [
                    "",
                    "**Per-Genre Validation (Spearman ρ, sorted)**",
                    "",
                    "| Genre | ρ | Genre | ρ |",
                    "| :--- | ---: | :--- | ---: |",
                ]
                for i in range(half):
                    lk, lv = sorted_g[i]
                    if i + half < len(sorted_g):
                        rk, rv = sorted_g[i + half]
                        lines.append(f"| {format_genre_label(lk)} | `{float(lv):.3f}` | {format_genre_label(rk)} | `{float(rv):.3f}` |")
                    else:
                        lines.append(f"| {format_genre_label(lk)} | `{float(lv):.3f}` | | |")

    elif family == "cadence":
        spec_rows = [
            ("Epoch", "epoch", "{}"),
            ("Checkpoint Source", "src", "{}"),
            ("Val Loss", "loss", "{:.4f}"),
            ("Beat F1 (±70 ms)", "beat_f1", "{:.4f}"),
            ("Downbeat F1 (±70 ms)", "db_f1", "{:.4f}"),
            ("BPM Acc (Oct-Folded ±2%)", "bpm_acc_oct", "{:.4f}"),
            ("BPM Head Acc", "bpm_acc_head", "{:.4f}"),
            ("BPM Beat-IBI Acc", "bpm_acc_ibi", "{:.4f}"),
            ("Vocal Pearson r", "vocal_pearson_r", "{:.4f}"),
            ("Vocal F1 @ 0.25", "vocal_f1_025", "{:.4f}"),
            ("Vocal MAE", "vocal_mae", "{:.4f}"),
            ("Energy MAE", "energy_mae", "{:.4f}"),
            ("Loudness LUFS MAE (LU)", "lufs_mae", "{:.4f}"),
            ("Key Top-1 Acc", "key_top1", "{:.4f}"),
            ("Key MIREX Weighted", "key_mirex_weighted", "{:.4f}"),
            ("Composite Score", "composite", "{:.4f}"),
        ]
        rows = [
            (lbl, fmt.format(bv[k]))
            for lbl, k, fmt in spec_rows
            if isinstance(bv.get(k), (int, float, str)) and bv.get(k) != ""
        ]
        if rows:
            lines += [
                "| Metric | Validation Score |",
                "| :--- | ---: |",
            ]
            for lbl, val in rows:
                lines.append(f"| {lbl} | `{val}` |")

    elif family == "verse":
        spec_rows = [
            ("Epoch", "epoch", "{}"),
            ("Val Loss", "loss", "{:.4f}"),
            ("Val KL", "val_kl", "{:.4f}"),
            ("Non-Blank Top-1 Acc", "non_blank_top1_acc", "{:.4f}"),
            ("Non-Blank F1", "non_blank_f1", "{:.4f}"),
        ]
        rows = [(lbl, fmt.format(bv[k])) for lbl, k, fmt in spec_rows if isinstance(bv.get(k), (int, float))]
        if rows:
            lines += [
                "| Metric | Validation Score |",
                "| :--- | ---: |",
            ]
            for lbl, val in rows:
                lines.append(f"| {lbl} | `{val}` |")
        jab = metrics.get("jam_alt_benchmark")
        if isinstance(jab, dict) and jab.get("words_aligned", 0) > 0:
            lines += [
                "",
                "**Multilingual Singing Forced Alignment (`jamendolyrics/jam-alt`)**",
                "",
                "| Metric | Value |",
                "| :--- | ---: |",
                f"| Songs Evaluated | `{jab.get('songs_evaluated', '-')}` |",
                f"| Words Aligned | `{jab.get('words_aligned', '-')}` |",
            ]
            if isinstance(jab.get("median_onset_err_ms"), (int, float)):
                lines.append(f"| Median Onset Error | `{jab['median_onset_err_ms']:.1f} ms` |")
            if isinstance(jab.get("mean_onset_err_ms"), (int, float)):
                lines.append(f"| Mean Onset Error | `{jab['mean_onset_err_ms']:.1f} ms` |")
            if isinstance(jab.get("within_300ms_pct"), (int, float)):
                lines.append(f"| Within 300 ms | `{jab['within_300ms_pct']:.1f}%` |")
            if isinstance(jab.get("within_1000ms_pct"), (int, float)):
                lines.append(f"| Within 1000 ms | `{jab['within_1000ms_pct']:.1f}%` |")

    return lines


def render_checksum_details(models: list[dict[str, Any]], use_rel_path: bool = False) -> list[str]:
    lines = [
        "<details>",
        "<summary>Full SHA-256 Checksums (ONNX assets)</summary>",
        "",
        "```text",
    ]
    for m in models:
        label = f"{m['version']}/{m['filename']}" if use_rel_path else m["filename"]
        lines.append(f"{m['sha256']}  {label}")
    lines += [
        "```",
        "",
        "</details>",
    ]
    return lines


def render_release_notes(family: str, ver: str, manifest: dict[str, Any]) -> str:
    fspec = FAMILY_SPECS[family]
    vcfg = fspec["versions"][ver]
    models = manifest["models"]
    m0 = models[0]
    lat_label = latency_column_label(family)

    lines = [
        f"## {vcfg['title']}",
        "",
        vcfg["summary"],
        "",
        f"> **Hugging Face Mirror:** [`{fspec['hf_repo']}`](https://huggingface.co/{fspec['hf_repo']}) · **Part of:** [Sonata](https://github.com/{GITHUB_REPO}) on-device audio model family",
        "",
        "### Highlights",
        "",
    ]
    for bullet in vcfg.get("highlights", []):
        lines.append(f"- {bullet}")

    lines += [
        "",
        "### Model Variants & Benchmarks",
        "",
        f"| Variant | File | Size | {lat_label} | Parity vs FP32 | Status |",
        "| :--- | :--- | ---: | ---: | :--- | :---: |",
    ]
    for m in models:
        ms = extract_latency_ms(m)
        ms_str = f"{ms:.1f} ms" if ms is not None else "-"
        size_str = f"{m['size_bytes'] / (1024 * 1024):.2f} MiB"
        parity_str = format_parity_cell(family, ver, m)
        status = "**Recommended**" if m["recommended"] else "-"
        lines.append(
            f"| `{m['variant']}` | `{m['filename']}` | {size_str} | {ms_str} | {parity_str} | {status} |"
        )
    if vcfg.get("variant_note"):
        lines += ["", vcfg["variant_note"]]

    eval_lines = render_eval_tables(family, ver, models)
    if eval_lines:
        lines += ["", "### Validation Benchmarks", "", *eval_lines]

    lines += [
        "",
        "### Input / Output Contract",
        "",
        *render_io_contract_table(m0),
        "",
        "### Audio Preprocessing Frontend",
        "",
        *render_mel_frontend_table(m0.get("mel_config") or {}, family),
        "",
        "### Integrity Verification (SHA-256)",
        "",
        "Every ONNX file, parity trace, and manifest in this release is verified against `SHA256SUMS.txt`:",
        "",
        "```bash",
        "sha256sum -c SHA256SUMS.txt",
        "```",
        "",
        *render_checksum_details(models, use_rel_path=False),
        "",
        "### Training Provenance & License",
        "",
        f"- **Architecture:** `{m0['architecture']}`",
        f"- **Teachers:** {', '.join(f'`{t}`' for t in m0['teachers'])}",
        f"- **Datasets:** {', '.join(f'`{d}`' for d in m0['datasets'])}",
        f"- **Train / Validation Split:** `{m0.get('train_items')}` / `{m0.get('val_items')}` items",
        f"- **Manifest:** `{fspec['manifest_filename']}` (schema `{fspec['schema']}`, version `{MANIFEST_VERSION}`)",
        f"- **License:** {m0['license_note']}",
    ]
    return "\n".join(lines).rstrip() + "\n"


def render_hf_readme(family: str, all_models: list[dict[str, Any]]) -> str:
    fspec = FAMILY_SPECS[family]
    manifest_fn = fspec["manifest_filename"]
    hf_repo = fspec["hf_repo"]
    lat_label = latency_column_label(family)

    by_version: dict[str, list[dict[str, Any]]] = {}
    for m in all_models:
        by_version.setdefault(m["version"], []).append(m)
    versions_desc = sorted(by_version.keys(), key=version_sort_key, reverse=True)
    ordered_models: list[dict[str, Any]] = []
    for v in versions_desc:
        ordered_models.extend(by_version[v])
    latest_ver = versions_desc[0]
    latest_m = by_version[latest_ver][0]

    lines = [
        "---",
        "license: cc-by-nc-4.0",
        "library_name: onnxruntime",
        f"pipeline_tag: {fspec['hf_pipeline_tag']}",
        "tags:",
    ]
    for tag in fspec["hf_tags"]:
        lines.append(f"  - {tag}")
    if fspec.get("hf_datasets"):
        lines.append("datasets:")
        for ds in fspec["hf_datasets"]:
            lines.append(f"  - {ds}")
    if fspec.get("hf_language"):
        lines.append("language:")
        for lang in fspec["hf_language"]:
            lines.append(f"  - {lang}")
    lines += [
        "---",
        "",
        f"# {fspec['display_name']}",
        "",
        f"**{fspec['tagline']}**",
        "",
        f"[![GitHub Repo](https://img.shields.io/badge/GitHub-MehmetCanWT%2Fsonata-181717?logo=github)](https://github.com/{GITHUB_REPO}) "
        f"[![ONNX Runtime](https://img.shields.io/badge/Runtime-ONNX%20CPU-005CED)](https://onnxruntime.ai/) "
        f"[![License](https://img.shields.io/badge/License-CC%20BY--NC%204.0-orange)](https://creativecommons.org/licenses/by-nc/4.0/)",
        "",
        "> **Open-Source / Non-Commercial Notice:** Training uses Creative Commons music datasets (including non-commercial subsets where applicable). Models are distributed strictly for open-source, non-commercial use with full provenance and SHA-256 verification.",
        "",
        "## Overview",
        "",
        fspec["overview_md"],
        "",
        "### Key Capabilities",
        "",
    ]
    for cap in fspec.get("capabilities", []):
        lines.append(f"- {cap}")

    lines += [
        "",
        "## Sonata Audio Model Family",
        "",
        *render_family_nav_table(family),
        "",
        "## Model Variants & Benchmarks",
        "",
        f"| Version | Variant | Download | Size | {lat_label} | Parity vs FP32 | Status |",
        "| :---: | :--- | :--- | ---: | ---: | :--- | :---: |",
    ]
    for m in ordered_models:
        ms = extract_latency_ms(m)
        ms_str = f"{ms:.1f} ms" if ms is not None else "-"
        size_str = f"{m['size_bytes'] / (1024 * 1024):.2f} MiB"
        parity_str = format_parity_cell(family, m["version"], m)
        status = "**Recommended**" if m["recommended"] else "-"
        rel = f"{m['version']}/{m['filename']}"
        lines.append(
            f"| `{m['version']}` | `{m['variant']}` | [`{rel}`]({m['huggingface_url']}) | {size_str} | {ms_str} | {parity_str} | {status} |"
        )
    latest_vcfg = fspec["versions"][latest_ver]
    if latest_vcfg.get("variant_note"):
        lines += ["", latest_vcfg["variant_note"]]

    lines += ["", "## Evaluation Results"]
    for v in versions_desc:
        v_models = by_version[v]
        vcfg = fspec["versions"][v]
        lines += [
            "",
            f"### {vcfg['title']}",
            "",
            vcfg["summary"],
            "",
            *render_eval_tables(family, v, v_models),
        ]

    lines += [
        "",
        f"## Tensor Contract & Audio Frontend (`{latest_ver}`)",
        "",
        *render_io_contract_table(latest_m),
    ]
    if family == "motif" and "v1" in by_version:
        lines += [
            "",
            "> **Note on `v1` outputs:** `Sonata Motif v1` exposes two outputs only (`embedding [1, 64]` and `mood_scores [1, 4]`); the 20-class `genre_scores [1, 20]` head was introduced in `v2`.",
        ]
    elif family == "cadence" and "v1" in by_version:
        lines += [
            "",
            "> **Note on `v1` outputs:** `Sonata Cadence v1` exposes three outputs only (`vocal_activity [1, T]`, `section_energy [1, T]`, and `camelot_probs [1, 24]`); `beat_logits`, `downbeat_logits`, `tempo_probs`, and `loudness_lufs` were introduced in `v2`.",
        ]
    lines += [
        "",
        "### Mel Spectrogram Preprocessing",
        "",
        *render_mel_frontend_table(latest_m.get("mel_config") or {}, family),
        "",
        "## Quickstart (`onnxruntime`)",
        "",
        "```bash",
        "pip install huggingface_hub onnxruntime numpy",
        "```",
        "",
        "```python",
        fspec["quickstart_py"],
        "```",
        "",
        "## Integrity Verification (SHA-256)",
        "",
        "Sonata validates every model download against its manifest and `SHA256SUMS.txt` using constant-time SHA-256 verification and strict HTTPS host allowlisting.",
        "",
        "```bash",
        f"curl -fsSLO https://huggingface.co/{hf_repo}/resolve/main/{manifest_fn}",
        f"curl -fsSLO https://huggingface.co/{hf_repo}/resolve/main/{SHA256SUMS_FILENAME}",
        "sha256sum -c SHA256SUMS.txt",
        "```",
        "",
        *render_checksum_details(ordered_models, use_rel_path=True),
        "",
        "## Training Provenance",
        "",
    ]
    for v in versions_desc:
        vm = by_version[v][0]
        vcfg = fspec["versions"][v]
        lines += [
            f"### {vcfg['title']}",
            f"- **Architecture:** `{vm['architecture']}`",
            f"- **Teachers:** {', '.join(f'`{t}`' for t in vm['teachers'])}",
            f"- **Datasets:** {', '.join(f'`{d}`' for d in vm['datasets'])}",
            f"- **Train / Validation Split:** `{vm.get('train_items')}` / `{vm.get('val_items')}` items",
            f"- **GitHub Release:** [`{vm['github_release_tag']}`](https://github.com/{GITHUB_REPO}/releases/tag/{vm['github_release_tag']})",
            "",
        ]

    lines += ["## Limitations", ""]
    for lim in fspec.get("limitations", []):
        lines.append(f"- {lim}")

    lines += [
        "",
        "## License & Attribution",
        "",
        f"{latest_m['license_note']} ",
        "Please respect the upstream licenses of all backbone checkpoints, teacher models, and Creative Commons datasets listed under Training Provenance.",
        "",
        f"- **App Repository:** [MehmetCanWT/sonata](https://github.com/{GITHUB_REPO})",
        f"- **Manifest:** [`{manifest_fn}`](https://huggingface.co/{hf_repo}/resolve/main/{manifest_fn})",
        f"- **Checksums:** [`{SHA256SUMS_FILENAME}`](https://huggingface.co/{hf_repo}/resolve/main/{SHA256SUMS_FILENAME})",
    ]
    return "\n".join(lines).rstrip() + "\n"


def resolve_model_target_commit() -> str:
    try:
        res = subprocess.run(
            ["git", "-C", str(REPO_ROOT), "rev-list", "--max-parents=0", "HEAD"],
            capture_output=True,
            text=True,
            check=True,
        )
        first = res.stdout.strip().splitlines()[0].strip() if res.stdout.strip() else ""
        if first:
            return first
    except (subprocess.SubprocessError, OSError, IndexError):
        pass
    return DEFAULT_MODEL_TARGET_COMMIT


def publish_github(
    family: str,
    ver: str,
    stage_dir: Path,
    manifest: dict[str, Any],
    assets: list[Path],
    docs_only: bool = False,
) -> None:
    fspec = FAMILY_SPECS[family]
    vcfg = fspec["versions"][ver]
    tag = vcfg["tag"]
    notes_path = stage_dir / f"release_notes_{family}_{ver}.md"
    notes_path.write_text(render_release_notes(family, ver, manifest), encoding="utf-8")

    check = subprocess.run(["gh", "release", "view", tag, "--repo", GITHUB_REPO], capture_output=True, text=True)
    if docs_only:
        if check.returncode != 0:
            raise RuntimeError(f"Cannot update docs-only: GitHub release {tag} does not exist yet.")
        print(f"[GH] Updating docs only for release {tag} (--latest=false)...")
        subprocess.run(
            [
                "gh", "release", "edit", tag,
                "--repo", GITHUB_REPO,
                "--title", vcfg["title"],
                "--latest=false",
                "--notes-file", str(notes_path),
            ],
            check=True,
        )
        print(f"[GH] Updated notes on https://github.com/{GITHUB_REPO}/releases/tag/{tag}")
        return

    if check.returncode == 0:
        print(f"[GH] Release {tag} exists; uploading with --clobber...")
        subprocess.run(
            ["gh", "release", "upload", tag, "--repo", GITHUB_REPO, "--clobber"] + [str(p) for p in assets],
            check=True,
        )
        subprocess.run(
            ["gh", "release", "edit", tag, "--repo", GITHUB_REPO, "--title", vcfg["title"], "--latest=false", "--notes-file", str(notes_path)],
            check=True,
        )
    else:
        target_commit = resolve_model_target_commit()
        print(f"[GH] Creating release {tag} (--target {target_commit[:12]}, --latest=false)...")
        subprocess.run(
            [
                "gh", "release", "create", tag,
                "--repo", GITHUB_REPO,
                "--target", target_commit,
                "--title", vcfg["title"],
                "--notes-file", str(notes_path),
                "--latest=false",
            ]
            + [str(p) for p in assets],
            check=True,
        )
    print(f"[GH] Published https://github.com/{GITHUB_REPO}/releases/tag/{tag}")


def publish_hf(
    family: str,
    versions_to_upload: list[str],
    all_bundles: dict[str, tuple[list[dict[str, Any]], dict[str, Path], dict[str, Any]]],
    token_file: Path | None,
    docs_only: bool = False,
) -> None:
    from huggingface_hub import HfApi

    fspec = FAMILY_SPECS[family]
    hf_repo = fspec["hf_repo"]
    manifest_fn = fspec["manifest_filename"]

    token = token_file.read_text(encoding="utf-8").strip() if token_file else os.environ.get("HF_TOKEN", "").strip()
    if not token:
        raise RuntimeError("No Hugging Face token provided (--hf-token-file or HF_TOKEN).")

    api = HfApi(token=token)
    if not docs_only:
        api.create_repo(repo_id=hf_repo, repo_type="model", private=False, exist_ok=True)
    print(f"[HF] Repo ready: https://huggingface.co/{hf_repo}")

    all_models: list[dict[str, Any]] = []
    root_sha_lines: list[str] = []
    for ver in sorted(all_bundles.keys(), key=version_sort_key):
        models, file_map, _ = all_bundles[ver]
        all_models.extend(models)
        for fn in sorted(file_map.keys()):
            root_sha_lines.append(f"{sha256_file(file_map[fn])}  {ver}/{fn}")

    with tempfile.TemporaryDirectory(prefix=f"sonata_hf_{family}_") as tmp:
        td = Path(tmp)
        readme_path = td / "README.md"
        readme_path.write_text(render_hf_readme(family, all_models), encoding="utf-8")

        if docs_only:
            print(f"[HF] Updating docs only: {hf_repo}:README.md...")
            api.upload_file(
                path_or_fileobj=str(readme_path),
                path_in_repo="README.md",
                repo_id=hf_repo,
                repo_type="model",
                commit_message=f"Polish {fspec['display_name']} model card README",
            )
            print(f"[HF] Updated README on https://huggingface.co/{hf_repo}")
            return

        root_manifest = make_manifest(family, all_models, tag=f"sonata-{family}")
        (td / manifest_fn).write_text(json.dumps(root_manifest, indent=2) + "\n", encoding="utf-8")
        (td / SHA256SUMS_FILENAME).write_text("\n".join(root_sha_lines) + "\n", encoding="utf-8")

        for ver in versions_to_upload:
            models, file_map, _ = all_bundles[ver]
            v_manifest_p = td / f"{ver}_{manifest_fn}"
            v_manifest_p.write_text(
                json.dumps(make_manifest(family, models, tag=fspec["versions"][ver]["tag"]), indent=2) + "\n",
                encoding="utf-8",
            )
            v_sums_text = render_sha256sums(file_map)
            verify_sha256sums(v_sums_text, file_map)
            v_sums_p = td / f"{ver}_{SHA256SUMS_FILENAME}"
            v_sums_p.write_text(v_sums_text, encoding="utf-8")

            for fn, fp in sorted(file_map.items()):
                print(f"[HF] Uploading {hf_repo}:{ver}/{fn} ({fp.stat().st_size} bytes)...")
                api.upload_file(
                    path_or_fileobj=str(fp),
                    path_in_repo=f"{ver}/{fn}",
                    repo_id=hf_repo,
                    repo_type="model",
                    commit_message=f"Publish {fspec['display_name']} {ver}/{fn}",
                )
            api.upload_file(
                path_or_fileobj=str(v_manifest_p),
                path_in_repo=f"{ver}/{manifest_fn}",
                repo_id=hf_repo,
                repo_type="model",
                commit_message=f"Publish {fspec['display_name']} {ver} manifest",
            )
            api.upload_file(
                path_or_fileobj=str(v_sums_p),
                path_in_repo=f"{ver}/{SHA256SUMS_FILENAME}",
                repo_id=hf_repo,
                repo_type="model",
                commit_message=f"Publish {fspec['display_name']} {ver} SHA256SUMS",
            )

        for local_p, repo_p in [
            (td / manifest_fn, manifest_fn),
            (td / SHA256SUMS_FILENAME, SHA256SUMS_FILENAME),
            (readme_path, "README.md"),
        ]:
            print(f"[HF] Uploading {hf_repo}:{repo_p}...")
            api.upload_file(
                path_or_fileobj=str(local_p),
                path_in_repo=repo_p,
                repo_id=hf_repo,
                repo_type="model",
                commit_message=f"Update {repo_p}",
            )

    print(f"[HF] Published https://huggingface.co/{hf_repo}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Publish Sonata ONNX model family with strict SHA-256 verification.")
    parser.add_argument("--family", choices=sorted(FAMILY_SPECS.keys()), required=True)
    parser.add_argument("--version", choices=["v1", "v2", "all"], required=True)
    parser.add_argument("--publish-github", action="store_true")
    parser.add_argument("--publish-hf", action="store_true")
    parser.add_argument("--docs-only", action="store_true", help="Refresh GitHub release notes and HF README.md without re-uploading binaries.")
    parser.add_argument("--hf-token-file", type=Path, default=None)
    args = parser.parse_args()

    fspec = FAMILY_SPECS[args.family]
    manifest_fn = fspec["manifest_filename"]
    available = [
        v for v, vcfg in fspec["versions"].items() if (vcfg["dir"] / vcfg["source_manifest"]).is_file()
    ]
    target_versions = available if args.version == "all" else [args.version]
    for v in target_versions:
        if v not in fspec["versions"]:
            raise ValueError(f"Family {args.family} does not have version {v}")
        if v not in available:
            raise FileNotFoundError(f"Missing artifacts for {args.family}/{v} in {fspec['versions'][v]['dir']}")

    all_bundles = {v: build_bundle(args.family, v) for v in available}

    with tempfile.TemporaryDirectory(prefix=f"sonata_pub_{args.family}_") as tmp:
        stage_dir = Path(tmp)
        for ver in target_versions:
            models, file_map, _ = all_bundles[ver]
            sums_text = render_sha256sums(file_map)
            verify_sha256sums(sums_text, file_map)

            ver_manifest = make_manifest(args.family, models, tag=fspec["versions"][ver]["tag"])
            ver_stage = stage_dir / ver
            ver_stage.mkdir(parents=True, exist_ok=True)
            manifest_p = ver_stage / manifest_fn
            manifest_p.write_text(json.dumps(ver_manifest, indent=2) + "\n", encoding="utf-8")
            sums_p = ver_stage / SHA256SUMS_FILENAME
            sums_p.write_text(sums_text, encoding="utf-8")

            if not args.docs_only:
                art_dir: Path = fspec["versions"][ver]["dir"]
                (art_dir / manifest_fn).write_text(manifest_p.read_text(encoding="utf-8"), encoding="utf-8")
                (art_dir / SHA256SUMS_FILENAME).write_text(sums_text, encoding="utf-8")

            print(f"[VERIFIED] {args.family}/{ver}: {len(models)} ONNX models, {len(file_map)} files matched SHA256SUMS.txt")
            if args.publish_github:
                assets = sorted(file_map.values()) + [manifest_p, sums_p]
                publish_github(args.family, ver, ver_stage, ver_manifest, assets, docs_only=args.docs_only)

    if args.publish_hf:
        publish_hf(args.family, target_versions, all_bundles, args.hf_token_file, docs_only=args.docs_only)


if __name__ == "__main__":
    main()
