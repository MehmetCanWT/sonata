#!/usr/bin/env python3
"""Upstream Hugging Face manifest and LFS SHA-256 verification utility for Sonata.

Verifies the three open-license ONNX models downloaded directly from Hugging Face:
  - clap_audio (Apache-2.0): Xenova/clap-htsat-unfused       -> onnx/audio_model_quantized.onnx
  - beat_this  (MIT):        jenila-ai/beat-this-small0-onnx -> beat_this_small0.onnx
  - silero_vad (MIT):        onnx-community/silero-vad       -> onnx/model_int8.onnx

Uses only the Python standard library.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import urllib.error
import urllib.request
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

USER_AGENT = "Sonata/model-verifier (https://github.com/MehmetCanWT/sonata)"
HF_BASE_URL = "https://huggingface.co"
MANIFEST_SCHEMA = "sonata-hf-models-v1"
STREAM_CHUNK_BYTES = 64 * 1024


@dataclass(frozen=True)
class UpstreamModelSpec:
    key: str
    display_name: str
    license: str
    hf_repo: str
    hf_file_path: str
    filename: str
    default_revision: str
    default_size_bytes: int
    default_sha256: str
    max_size_bytes: int
    model_version: int

    @property
    def api_model_url(self) -> str:
        return f"{HF_BASE_URL}/api/models/{self.hf_repo}"

    @property
    def api_tree_url(self) -> str:
        if "/" in self.hf_file_path:
            parent = self.hf_file_path.rsplit("/", 1)[0]
            return f"{HF_BASE_URL}/api/models/{self.hf_repo}/tree/main/{parent}"
        return f"{HF_BASE_URL}/api/models/{self.hf_repo}/tree/main"

    def resolve_url(self, revision: str | None = None) -> str:
        rev = revision or self.default_revision
        return f"{HF_BASE_URL}/{self.hf_repo}/resolve/{rev}/{self.hf_file_path}"


MODEL_SPECS: tuple[UpstreamModelSpec, ...] = (
    UpstreamModelSpec(
        key="clap_audio",
        display_name="CLAP HTSAT Unfused Audio (INT8)",
        license="Apache-2.0",
        hf_repo="Xenova/clap-htsat-unfused",
        hf_file_path="onnx/audio_model_quantized.onnx",
        filename="clap_htsat_unfused_audio_q8.onnx",
        default_revision="c28f2883575e590e04d3146ff0713c2448d691ba",
        default_size_bytes=34_301_667,
        default_sha256="3fcff2c8824e7bcb83a983f2a49edab3b60cbcf4872ac70efee517355173bd1f",
        max_size_bytes=80_000_000,
        model_version=101,
    ),
    UpstreamModelSpec(
        key="beat_this",
        display_name="Beat This! small0",
        license="MIT",
        hf_repo="jenila-ai/beat-this-small0-onnx",
        hf_file_path="beat_this_small0.onnx",
        filename="beat_this_small0.onnx",
        default_revision="a1e1e4a99a55e167f4a7dc2df254ae404c2729ec",
        default_size_bytes=10_401_066,
        default_sha256="1dbbac9e2410debf083d4002f2c2b12b61a42b3cde9b0f6fb27cc9e1b61e7517",
        max_size_bytes=50_000_000,
        model_version=201,
    ),
    UpstreamModelSpec(
        key="silero_vad",
        display_name="Silero VAD (INT8)",
        license="MIT",
        hf_repo="onnx-community/silero-vad",
        hf_file_path="onnx/model_int8.onnx",
        filename="silero_vad_int8.onnx",
        default_revision="e71cae966052b992a7eca6b17738916ce0eca4ec",
        default_size_bytes=639_383,
        default_sha256="90b026c95f054d59d7bf79387b0ed93c8950f35a4d8b741cd78d4bb23a7d2776",
        max_size_bytes=10_000_000,
        model_version=301,
    ),
)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(STREAM_CHUNK_BYTES), b""):
            h.update(chunk)
    return h.hexdigest()


def is_valid_sha256(value: str) -> bool:
    return len(value) == 64 and all(c in "0123456789abcdefABCDEF" for c in value)


def is_valid_revision(value: str) -> bool:
    return len(value) == 40 and all(c in "0123456789abcdefABCDEF" for c in value)


def fetch_json(url: str, timeout: float = 20.0) -> Any:
    if not url.startswith("https://huggingface.co/"):
        raise ValueError(f"Refusing non-Hugging Face HTTPS URL: {url}")
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read(4 * 1024 * 1024)
    return json.loads(raw.decode("utf-8"))


def fetch_remote_info(spec: UpstreamModelSpec, timeout: float = 20.0) -> dict[str, Any]:
    model_meta = fetch_json(spec.api_model_url, timeout=timeout)
    revision = str(model_meta.get("sha", "")).strip().lower()
    if not is_valid_revision(revision):
        raise ValueError(f"{spec.key}: invalid HF revision SHA {revision!r}")

    tree = fetch_json(spec.api_tree_url, timeout=timeout)
    if not isinstance(tree, list):
        raise ValueError(f"{spec.key}: expected HF tree JSON list")

    matched = next((item for item in tree if isinstance(item, dict) and item.get("path") == spec.hf_file_path), None)
    if matched is None:
        raise ValueError(f"{spec.key}: file {spec.hf_file_path!r} not found in HF tree")

    lfs = matched.get("lfs")
    if not isinstance(lfs, dict):
        raise ValueError(f"{spec.key}: missing LFS metadata for {spec.hf_file_path!r}")

    oid = str(lfs.get("oid", "")).strip().lower()
    if oid.startswith("sha256:"):
        oid = oid[len("sha256:") :]
    if not is_valid_sha256(oid):
        raise ValueError(f"{spec.key}: invalid LFS SHA-256 oid {oid!r}")

    size = int(lfs.get("size") or matched.get("size") or 0)
    if size <= 0:
        raise ValueError(f"{spec.key}: invalid remote size {size}")

    return {
        "key": spec.key,
        "repo_id": spec.hf_repo,
        "file_path": spec.hf_file_path,
        "revision_sha": revision,
        "sha256": oid,
        "size_bytes": size,
        "resolve_url": spec.resolve_url(revision),
    }


def build_manifest(live: bool, timeout: float) -> dict[str, Any]:
    entries: list[dict[str, Any]] = []
    for spec in MODEL_SPECS:
        entry = asdict(spec)
        entry["resolve_url"] = spec.resolve_url()
        if live:
            entry["remote"] = fetch_remote_info(spec, timeout=timeout)
        entries.append(entry)
    return {
        "schema": MANIFEST_SCHEMA,
        "generated_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "models": entries,
    }


def cmd_manifest(args: argparse.Namespace) -> int:
    manifest = build_manifest(live=args.live, timeout=args.timeout)
    text = json.dumps(manifest, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text, encoding="utf-8")
        print(f"Wrote manifest to {args.output}")
    else:
        print(text, end="")
    return 0


def cmd_verify(args: argparse.Namespace) -> int:
    failures = 0
    for spec in MODEL_SPECS:
        expected_sha = spec.default_sha256.lower()
        expected_size = spec.default_size_bytes
        if args.remote:
            try:
                remote = fetch_remote_info(spec, timeout=args.timeout)
            except (urllib.error.URLError, ValueError, KeyError) as exc:
                print(f"[FAIL] {spec.key}: remote lookup failed: {exc}", file=sys.stderr)
                failures += 1
                continue
            expected_sha = remote["sha256"]
            expected_size = remote["size_bytes"]
            rev_match = remote["revision_sha"] == spec.default_revision
            sha_match = remote["sha256"] == spec.default_sha256
            status = "MATCH" if (rev_match and sha_match) else "DRIFT"
            print(
                f"[{status}] {spec.key}: rev={remote['revision_sha']} "
                f"sha256={remote['sha256']} size={remote['size_bytes']}"
            )
            if not args.dir:
                continue

        path = args.dir / spec.filename
        if not path.is_file() or path.is_symlink():
            print(f"[FAIL] {spec.key}: missing or non-regular file {path}", file=sys.stderr)
            failures += 1
            continue
        actual_size = path.stat().st_size
        if actual_size != expected_size:
            print(
                f"[FAIL] {spec.key}: size mismatch (expected {expected_size}, got {actual_size})",
                file=sys.stderr,
            )
            failures += 1
            continue
        actual_sha = sha256_file(path)
        if actual_sha != expected_sha:
            print(
                f"[FAIL] {spec.key}: sha256 mismatch (expected {expected_sha}, got {actual_sha})",
                file=sys.stderr,
            )
            failures += 1
            continue
        print(f"[OK] {spec.key}: {path} ({actual_size} bytes, sha256={actual_sha})")

    return 1 if failures else 0


def cmd_diff(args: argparse.Namespace) -> int:
    drift = 0
    for spec in MODEL_SPECS:
        remote = fetch_remote_info(spec, timeout=args.timeout)
        diffs: list[str] = []
        if remote["revision_sha"] != spec.default_revision:
            diffs.append(f"revision: {spec.default_revision} -> {remote['revision_sha']}")
        if remote["sha256"] != spec.default_sha256:
            diffs.append(f"sha256: {spec.default_sha256} -> {remote['sha256']}")
        if remote["size_bytes"] != spec.default_size_bytes:
            diffs.append(f"size: {spec.default_size_bytes} -> {remote['size_bytes']}")
        if diffs:
            drift += 1
            print(f"[DRIFT] {spec.key} ({spec.hf_repo}): " + "; ".join(diffs))
        else:
            print(f"[UP-TO-DATE] {spec.key} ({spec.hf_repo}): {spec.default_revision}")
    return 1 if (drift and args.fail_on_drift) else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=float, default=20.0, help="HTTP timeout in seconds.")
    sub = parser.add_subparsers(dest="command", required=True)

    p_manifest = sub.add_parser("manifest", help="Emit JSON manifest for upstream HF models.")
    p_manifest.add_argument("--live", action="store_true", help="Include live HF API metadata.")
    p_manifest.add_argument("--output", type=Path, help="Optional output file path.")
    p_manifest.set_defaults(func=cmd_manifest)

    p_verify = sub.add_parser("verify", help="Verify local model files and/or upstream HF LFS metadata.")
    p_verify.add_argument("--dir", type=Path, help="Local directory containing downloaded ONNX files.")
    p_verify.add_argument("--remote", action="store_true", help="Fetch live LFS metadata from Hugging Face.")
    p_verify.set_defaults(func=cmd_verify)

    p_diff = sub.add_parser("diff", help="Check whether pinned revisions drift from upstream Hugging Face.")
    p_diff.add_argument("--fail-on-drift", action="store_true", help="Exit 1 if any model drifted.")
    p_diff.set_defaults(func=cmd_diff)

    args = parser.parse_args()
    if args.command == "verify" and not args.dir and not args.remote:
        parser.error("verify requires at least one of --dir or --remote")
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
