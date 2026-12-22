#!/usr/bin/env python3
"""Offline builder for Sonata's CLAP zero-shot anchor embedding bank.

Uses `laion/clap-htsat-unfused` (Apache-2.0) text encoder to encode 128 curated
mood, vibe, genre, activity, instrumentation, and vocal prompts into:
  - `clap_anchors_fp16.bin`: [u32 LE count][u32 LE dim=512][count * dim * u16 LE IEEE-754 fp16]
  - `clap_anchors.json`: JSON array of 128 anchor label strings

Each embedding vector is L2-normalized in float32 prior to fp16 quantization so
dot product against an L2-normalized audio embedding equals cosine similarity.
"""

from __future__ import annotations

import argparse
import json
import os
import struct
import sys
import tempfile
from pathlib import Path

DEFAULT_MODEL_ID = "laion/clap-htsat-unfused"
ANCHOR_BIN_FILENAME = "clap_anchors_fp16.bin"
ANCHOR_LABELS_FILENAME = "clap_anchors.json"
EXPECTED_DIM = 512

# Exactly 128 curated (label, text_prompt) entries in 8 balanced groups of 16.
ANCHOR_SPECS: tuple[tuple[str, str], ...] = (
    # --- 1. Mood (16) ---
    ("happy", "happy joyful uplifting music"),
    ("sad", "sad sorrowful heartbreaking music"),
    ("melancholic", "melancholic bittersweet nostalgic song"),
    ("euphoric", "euphoric ecstatic soaring anthem"),
    ("angry", "angry aggressive intense rage music"),
    ("dark", "dark ominous brooding moody music"),
    ("peaceful", "peaceful calm serene tranquil music"),
    ("romantic", "romantic tender affectionate love song"),
    ("nostalgic", "nostalgic sentimental throwback music"),
    ("hopeful", "hopeful inspiring optimistic music"),
    ("lonely", "lonely isolated desolate somber music"),
    ("confident", "confident bold swagger empowering music"),
    ("anxious", "anxious tense suspenseful uneasy music"),
    ("playful", "playful quirky lighthearted fun music"),
    ("dreamy", "dreamy ethereal hazy floating music"),
    ("dramatic", "dramatic theatrical emotional epic music"),
    # --- 2. Vibe & Energy (16) ---
    ("high_energy", "high energy explosive pumped up music"),
    ("low_energy", "low energy soft gentle subdued music"),
    ("chill", "chill relaxed laid back smooth vibe"),
    ("groovy", "groovy bouncy infectious rhythmic groove"),
    ("hypnotic", "hypnotic repetitive trancey mesmerizing music"),
    ("atmospheric", "atmospheric spacious reverberant soundscape"),
    ("warm", "warm cozy intimate analog music"),
    ("cold", "cold icy stark minimalist music"),
    ("raw", "raw gritty unpolished garage sound"),
    ("lush", "lush rich layered orchestral production"),
    ("mysterious", "mysterious enigmatic nocturnal midnight vibe"),
    ("triumphant", "triumphant victorious heroic fanfare music"),
    ("sensual", "sensual silky late night smooth groove"),
    ("rebellious", "rebellious defiant edgy attitude music"),
    ("psychedelic", "psychedelic swirling trippy colorful music"),
    ("minimal", "minimal sparse stripped back subtle music"),
    # --- 3. Rock, Metal & Alternative (16) ---
    ("rock", "rock music with electric guitars and drums"),
    ("classic_rock", "classic rock guitar riff anthem"),
    ("hard_rock", "hard rock heavy driving guitar riffs"),
    ("indie_rock", "indie rock jangly guitar alternative song"),
    ("alternative", "alternative rock dynamic emotional track"),
    ("punk", "fast energetic punk rock power chords"),
    ("post_punk", "post punk angular bass dark guitars"),
    ("grunge", "grunge distorted muddy 90s rock"),
    ("metal", "heavy metal aggressive distorted guitars"),
    ("black_death_metal", "extreme metal blast beats screaming guitars"),
    ("prog_rock", "progressive rock complex odd time signatures"),
    ("shoegaze", "shoegaze wall of distorted reverb guitars"),
    ("emo", "emo expressive angst melodic guitar rock"),
    ("surf_rock", "surf rock twangy reverb electric guitar"),
    ("blues_rock", "blues rock gritty soulful guitar solo"),
    ("soft_rock", "soft rock melodic mellow ballad"),
    # --- 4. Pop, Electronic & Dance (16) ---
    ("pop", "catchy mainstream pop song chorus"),
    ("synth_pop", "synth pop bright retro 80s synthesizers"),
    ("indie_pop", "indie pop breezy dreamy melodic hooks"),
    ("dance_pop", "upbeat dance pop club radio hit"),
    ("electropop", "electropop polished shimmering synth vocals"),
    ("edm", "electronic dance music festival drop"),
    ("house", "four on the floor groovy house music"),
    ("deep_house", "deep house warm hypnotic bassline groove"),
    ("techno", "driving repetitive dark techno kick drum"),
    ("trance", "uplifting melodic trance arpeggiated synths"),
    ("drum_and_bass", "fast breakbeat drum and bass sub bass"),
    ("dubstep", "heavy wobble bass dubstep electronic drop"),
    ("synthwave", "retrowave neon 80s analog synthwave"),
    ("ambient", "ambient evolving drone meditative texture"),
    ("downtempo", "downtempo trip hop slow electronic beat"),
    ("idm", "glitchy experimental intelligent dance music"),
    # --- 5. Hip-Hop, R&B & Urban (16) ---
    ("hiphop", "hip hop rap rhythmic beat and flow"),
    ("boom_bap", "old school 90s boom bap hip hop"),
    ("trap", "modern trap heavy 808 hi hat rolls"),
    ("drill", "dark sliding bass drill rap beat"),
    ("phonk", "lo-fi Memphis cowbell drift phonk beat"),
    ("lofi_hiphop", "lo-fi hip hop dusty vinyl chill beats"),
    ("rnb", "contemporary smooth R&B soulful vocals"),
    ("neo_soul", "neo soul warm electric piano laid back"),
    ("soul", "classic soul expressive gospel inflected vocals"),
    ("funk", "funky slap bass syncopated tight groove"),
    ("disco", "upbeat disco strings four on the floor"),
    ("reggaeton", "reggaeton dembow Latin urban dance beat"),
    ("afrobeats", "afrobeats syncopated percussion warm groove"),
    ("dancehall", "dancehall Caribbean rhythmic bassline"),
    ("reggae", "reggae offbeat guitar skank dub bass"),
    ("uk_garage", "UK garage shuffled 2-step bouncy rhythm"),
    # --- 6. Jazz, Blues, Classical & Acoustic (16) ---
    ("jazz", "jazz swing improvisation brass and upright bass"),
    ("smooth_jazz", "smooth jazz mellow saxophone relaxed groove"),
    ("bebop", "fast complex bebop jazz trumpet solo"),
    ("bossa_nova", "bossa nova nylon guitar gentle Brazilian sway"),
    ("blues", "slow blues soulful electric guitar bends"),
    ("classical", "classical orchestral symphony strings and woodwinds"),
    ("baroque", "baroque harpsichord counterpoint chamber music"),
    ("solo_piano", "intimate solo acoustic piano composition"),
    ("acoustic_folk", "acoustic folk fingerpicked guitar storytelling"),
    ("indie_folk", "indie folk warm harmonies gentle acoustic"),
    ("country", "country steel guitar twang storytelling song"),
    ("bluegrass", "bluegrass fast banjo mandolin acoustic picking"),
    ("singer_songwriter", "intimate singer songwriter acoustic vocal"),
    ("gospel", "uplifting gospel choir organ harmonies"),
    ("chamber_music", "small ensemble string quartet chamber music"),
    ("soundtrack", "cinematic film score orchestral soundtrack"),
    # --- 7. World, Global & Regional (16) ---
    ("kpop", "Korean K-pop glossy high energy pop"),
    ("jpop", "Japanese J-pop bright melodic anime style"),
    ("city_pop", "Japanese 80s city pop funky breezy"),
    ("latin_pop", "Latin pop passionate percussion romantic melody"),
    ("salsa", "salsa lively brass tumbao Latin dance"),
    ("flamenco", "Spanish flamenco passionate nylon guitar claps"),
    ("turkish_pop", "Turkish pop melodic eastern string accents"),
    ("anatolian_rock", "Anatolian psychedelic rock baglama electric guitar"),
    ("arabic_middle_eastern", "Middle Eastern oud darbuka maqam melody"),
    ("indian_classical", "Indian classical sitar tabla raga music"),
    ("bollywood", "Bollywood energetic orchestral filmi pop song"),
    ("celtic_folk", "Celtic Irish fiddle tin whistle folk dance"),
    ("afro_jazz", "African rhythmic jazz percussion horns"),
    ("dub", "spacious echo delay heavy reggae dub"),
    ("cumbia", "cumbia tropical Latin rhythmic percussion groove"),
    ("tango", "Argentine tango dramatic bandoneon strings"),
    # --- 8. Activity, Vocal & Production Traits (16) ---
    ("workout", "intense workout gym cardio pump music"),
    ("running", "steady upbeat running jogging tempo music"),
    ("focus_study", "calm instrumental focus study concentration music"),
    ("sleep", "soft quiet sleep lullaby ambient music"),
    ("party", "energetic dancefloor party celebration banger"),
    ("driving", "open road night driving cruising music"),
    ("coffee_shop", "cozy coffee shop mellow background music"),
    ("meditation", "serene meditation yoga breathing soundscape"),
    ("instrumental", "purely instrumental music with no vocals"),
    ("vocal_forward", "prominent expressive lead vocals singing"),
    ("male_vocal", "song with deep male lead singing voice"),
    ("female_vocal", "song with clear female lead singing voice"),
    ("duet_choir", "layered vocal harmonies duet or choir"),
    ("acoustic_unplugged", "unplugged natural acoustic live recording"),
    ("electronic_synth", "heavily synthesized digital electronic production"),
    ("live_concert", "live concert performance crowd ambience energy"),
)


def atomic_write_bytes(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp_name, 0o644)
        os.replace(tmp_name, path)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def encode_anchors(model_id: str, batch_size: int) -> tuple[list[str], bytes]:
    import numpy as np
    import torch
    from transformers import AutoProcessor, ClapModel

    labels = [label for label, _ in ANCHOR_SPECS]
    prompts = [prompt for _, prompt in ANCHOR_SPECS]

    device = "cuda" if torch.cuda.is_available() else "cpu"
    processor = AutoProcessor.from_pretrained(model_id)
    model = ClapModel.from_pretrained(model_id).to(device)
    model.eval()

    chunks = []
    with torch.no_grad():
        for i in range(0, len(prompts), batch_size):
            batch_prompts = prompts[i : i + batch_size]
            inputs = processor(text=batch_prompts, return_tensors="pt", padding=True, truncation=True)
            inputs = {k: v.to(device) for k, v in inputs.items()}
            text_features = model.get_text_features(**inputs)
            if not isinstance(text_features, torch.Tensor):
                text_features = text_features.pooler_output
            text_features = torch.nn.functional.normalize(text_features.float(), p=2, dim=-1)
            chunks.append(text_features.cpu().numpy())

    embeddings = np.concatenate(chunks, axis=0).astype(np.float32)
    count, dim = embeddings.shape
    if count != len(ANCHOR_SPECS):
        raise RuntimeError(f"Expected {len(ANCHOR_SPECS)} embeddings, got {count}")
    if dim != EXPECTED_DIM:
        raise RuntimeError(f"Expected embedding dim {EXPECTED_DIM}, got {dim}")

    # Normalize defensively in float64 then cast to IEEE-754 little-endian fp16.
    norms = np.linalg.norm(embeddings.astype(np.float64), axis=1, keepdims=True)
    norms = np.where(norms > 1e-12, norms, 1.0)
    normalized = (embeddings.astype(np.float64) / norms).astype(np.float32)
    fp16 = normalized.astype("<f2")

    header = struct.pack("<II", count, dim)
    return labels, header + fp16.tobytes(order="C")


def main() -> int:
    if len(ANCHOR_SPECS) != 128:
        print(f"ERROR: ANCHOR_SPECS must contain exactly 128 entries, got {len(ANCHOR_SPECS)}", file=sys.stderr)
        return 1
    labels_only = [label for label, _ in ANCHOR_SPECS]
    if len(set(labels_only)) != len(labels_only):
        print("ERROR: ANCHOR_SPECS contains duplicate labels", file=sys.stderr)
        return 1

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("assets/models"),
        help="Directory where clap_anchors_fp16.bin and clap_anchors.json are written.",
    )
    parser.add_argument(
        "--model-id",
        default=DEFAULT_MODEL_ID,
        help=f"Hugging Face CLAP model repo (default: {DEFAULT_MODEL_ID}).",
    )
    parser.add_argument(
        "--batch-size",
        type=int,
        default=32,
        help="Text encoding batch size.",
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="Print all 128 anchor labels and exit without loading PyTorch/Transformers.",
    )
    parser.add_argument(
        "--labels-only",
        action="store_true",
        help="Write only clap_anchors.json without downloading or running the model.",
    )
    args = parser.parse_args()

    if args.list:
        for idx, (label, prompt) in enumerate(ANCHOR_SPECS):
            print(f"{idx:3d}: {label:24s} | {prompt}")
        return 0

    if args.labels_only:
        labels_path = args.output_dir / ANCHOR_LABELS_FILENAME
        payload = (json.dumps(labels_only, indent=2) + "\n").encode("utf-8")
        atomic_write_bytes(labels_path, payload)
        print(f"Wrote {len(labels_only)} labels to {labels_path}")
        return 0

    labels, bin_payload = encode_anchors(args.model_id, args.batch_size)
    bin_path = args.output_dir / ANCHOR_BIN_FILENAME
    labels_path = args.output_dir / ANCHOR_LABELS_FILENAME
    atomic_write_bytes(bin_path, bin_payload)
    atomic_write_bytes(labels_path, (json.dumps(labels, indent=2) + "\n").encode("utf-8"))
    print(f"Wrote {len(labels)} x {EXPECTED_DIM} fp16 anchors ({len(bin_payload)} bytes) to {bin_path}")
    print(f"Wrote labels to {labels_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
