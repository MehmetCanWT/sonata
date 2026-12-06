#!/usr/bin/env python3
"""Export and quantize Sonata Automix ONNX models and emit release manifest JSON.

Models exported:
  1. CPJKU/beat_this (MIT, checkpoint `final0`) -> `beat_this_final0_q8.onnx`
     - Input:  `mel`      float32 [1, T, 128]
     - Output: `beat`     float32 [1, T]
     - Output: `downbeat` float32 [1, T]
     - Quantization: MatMul-only per-channel dynamic INT8 (`QuantType.QInt8`)
  2. sigsep/open-unmix-pytorch (MIT, `umxhq` `vocals` target) -> `vocals_umxhq_int8.onnx`
     - Input:  `mag`        float32 [1, T, 2, 2049]
     - Output: `vocals_mag` float32 [1, T, 2, 2049]
     - Quantization: dynamic INT8 (`QuantType.QInt8`)
"""

from __future__ import annotations

import argparse
import hashlib
import inspect
import json
import os
import sys
from pathlib import Path
from typing import Any

OPEN_UNMIX_HUB_REPO = os.environ.get(
    "SONATA_OPEN_UNMIX_HUB_REPO",
    "sigsep/open-unmix-pytorch:v1.3.0",
)

RELEASE_TAG = "automix-models-v1"
RELEASE_BASE_URL = (
    f"https://github.com/MehmetCanWT/sonata/releases/download/{RELEASE_TAG}"
)
MANIFEST_FILENAME = "automix-models-manifest.json"
MANIFEST_VERSION = 1

BEAT_THIS_FILENAME = "beat_this_final0_q8.onnx"
UMXHQ_VOCALS_FILENAME = "vocals_umxhq_int8.onnx"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _onnx_export_kwargs() -> dict[str, Any]:
    import torch

    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        # Preserve opset 17 dynamic_axes behavior on PyTorch 2.9+ where dynamo=True is default.
        return {"dynamo": False}
    return {}


def export_beat_this(output_dir: Path) -> Path:
    import torch
    from beat_this.inference import load_model
    from onnxruntime.quantization import QuantType, quantize_dynamic

    class BeatThisOnnxWrapper(torch.nn.Module):
        def __init__(self, inner: torch.nn.Module) -> None:
            super().__init__()
            self.inner = inner

        def forward(self, mel: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
            out = self.inner(mel)
            if isinstance(out, dict):
                return out["beat"], out["downbeat"]
            if isinstance(out, (tuple, list)) and len(out) >= 2:
                return out[0], out[1]
            raise TypeError(f"Unexpected Beat This model output type: {type(out)!r}")

    model = load_model("final0", device="cpu")
    model.eval()
    wrapper = BeatThisOnnxWrapper(model).eval()

    fp32_path = output_dir / "beat_this_final0_fp32.onnx"
    q8_path = output_dir / BEAT_THIS_FILENAME
    dummy_mel = torch.randn(1, 512, 128, dtype=torch.float32)

    try:
        with torch.no_grad():
            torch.onnx.export(
                wrapper,
                (dummy_mel,),
                str(fp32_path),
                input_names=["mel"],
                output_names=["beat", "downbeat"],
                dynamic_axes={
                    "mel": {1: "frames"},
                    "beat": {1: "frames"},
                    "downbeat": {1: "frames"},
                },
                opset_version=17,
                do_constant_folding=True,
                **_onnx_export_kwargs(),
            )

        quantize_dynamic(
            model_input=str(fp32_path),
            model_output=str(q8_path),
            op_types_to_quantize=["MatMul"],
            per_channel=True,
            weight_type=QuantType.QInt8,
        )
    finally:
        fp32_path.unlink(missing_ok=True)
    return q8_path


def export_umxhq_vocals(output_dir: Path) -> Path:
    import torch
    from onnxruntime.quantization import QuantType, quantize_dynamic

    class UmxVocalsOnnxWrapper(torch.nn.Module):
        def __init__(self, inner: torch.nn.Module) -> None:
            super().__init__()
            self.inner = inner

        def forward(self, mag: torch.Tensor) -> torch.Tensor:
            # Input/output layout: [1, T, 2, 2049]. Execute OpenUnmix layers
            # directly without `x.data.shape` so frame axis `T` stays dynamic
            # in ONNX opset 17 tracing.
            m = self.inner
            x = mag.permute(1, 0, 2, 3)  # [T, 1, 2, 2049]
            mix = x
            x = x[..., : m.nb_bins]
            x = (x + m.input_mean) * m.input_scale
            x = m.fc1(x.reshape(-1, 2 * m.nb_bins))
            x = m.bn1(x)
            x = torch.tanh(x.unsqueeze(1))
            lstm_out, _ = m.lstm(x)
            x = torch.cat([x, lstm_out], dim=-1)
            x = m.fc2(x.reshape(-1, x.shape[-1]))
            x = m.bn2(x)
            x = torch.nn.functional.relu(x)
            x = m.fc3(x)
            x = m.bn3(x)
            x = x.reshape(-1, 1, 2, m.nb_output_bins)
            x = x * m.output_scale + m.output_mean
            x = torch.nn.functional.relu(x) * mix
            return x.permute(1, 0, 2, 3)

    separator = torch.hub.load(
        OPEN_UNMIX_HUB_REPO,
        "umxhq",
        targets=["vocals"],
        device="cpu",
        trust_repo=True,
    )
    vocals_model = separator.target_models["vocals"]
    vocals_model.eval()
    wrapper = UmxVocalsOnnxWrapper(vocals_model).eval()

    fp32_path = output_dir / "vocals_umxhq_fp32.onnx"
    int8_path = output_dir / UMXHQ_VOCALS_FILENAME
    dummy_mag = torch.rand(1, 64, 2, 2049, dtype=torch.float32)

    try:
        with torch.no_grad():
            ref = vocals_model(dummy_mag.permute(0, 2, 3, 1)).permute(0, 3, 1, 2)
            got = wrapper(dummy_mag)
            if not torch.allclose(got, ref, atol=1e-5, rtol=1e-4):
                max_diff = (got - ref).abs().max().item()
                raise RuntimeError(
                    f"UMX-HQ wrapper mismatch vs upstream OpenUnmix (max_diff={max_diff})"
                )
            torch.onnx.export(
                wrapper,
                (dummy_mag,),
                str(fp32_path),
                input_names=["mag"],
                output_names=["vocals_mag"],
                dynamic_axes={
                    "mag": {1: "frames"},
                    "vocals_mag": {1: "frames"},
                },
                opset_version=17,
                do_constant_folding=True,
                **_onnx_export_kwargs(),
            )

        quantize_dynamic(
            model_input=str(fp32_path),
            model_output=str(int8_path),
            weight_type=QuantType.QInt8,
        )
    finally:
        fp32_path.unlink(missing_ok=True)
    return int8_path


def build_manifest_entry(
    kind: str, path: Path, release_tag: str = RELEASE_TAG
) -> dict[str, Any]:
    filename = path.name
    return {
        "kind": kind,
        "filename": filename,
        "url": f"https://github.com/MehmetCanWT/sonata/releases/download/{release_tag}/{filename}",
        "sha256": sha256_file(path),
        "size_bytes": path.stat().st_size,
    }


def write_manifest(
    output_dir: Path,
    include_beat_this: bool,
    include_umxhq: bool,
    release_tag: str = RELEASE_TAG,
) -> Path:
    entries: list[dict[str, Any]] = []
    candidates = [
        ("beat_this", output_dir / BEAT_THIS_FILENAME, include_beat_this),
        ("umxhq_vocals", output_dir / UMXHQ_VOCALS_FILENAME, include_umxhq),
    ]
    for kind, path, enabled in candidates:
        if not enabled:
            continue
        if not path.is_file():
            raise FileNotFoundError(f"Expected exported model file not found: {path}")
        entries.append(build_manifest_entry(kind, path, release_tag=release_tag))

    if not entries:
        raise RuntimeError("No models selected or present to record in manifest.")

    manifest = {
        "version": MANIFEST_VERSION,
        "tag": release_tag,
        "models": entries,
    }
    manifest_path = output_dir / MANIFEST_FILENAME
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest_path


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Export and quantize Sonata Automix ONNX models and write manifest JSON."
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("automix_models"),
        help="Directory where ONNX models and automix-models-manifest.json are written.",
    )
    parser.add_argument(
        "--skip-beat-this",
        action="store_true",
        help="Skip exporting beat_this_final0_q8.onnx.",
    )
    parser.add_argument(
        "--skip-umxhq",
        action="store_true",
        help="Skip exporting vocals_umxhq_int8.onnx.",
    )
    parser.add_argument(
        "--manifest-only",
        action="store_true",
        help="Only compute SHA-256 and write automix-models-manifest.json for existing ONNX files.",
    )
    parser.add_argument(
        "--release-tag",
        default=RELEASE_TAG,
        help=f"GitHub Release tag recorded in manifest URLs and tag field (default: {RELEASE_TAG}).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    output_dir: Path = args.output_dir.resolve()
    output_dir.mkdir(parents=True, exist_ok=True)

    include_beat_this = not args.skip_beat_this
    include_umxhq = not args.skip_umxhq

    if not args.manifest_only:
        if include_beat_this:
            print(f"[automix-export] Exporting {BEAT_THIS_FILENAME} -> {output_dir}")
            export_beat_this(output_dir)
        if include_umxhq:
            print(f"[automix-export] Exporting {UMXHQ_VOCALS_FILENAME} -> {output_dir}")
            export_umxhq_vocals(output_dir)

    manifest_path = write_manifest(
        output_dir,
        include_beat_this=include_beat_this,
        include_umxhq=include_umxhq,
        release_tag=args.release_tag.strip() or RELEASE_TAG,
    )
    print(f"[automix-export] Wrote manifest: {manifest_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
