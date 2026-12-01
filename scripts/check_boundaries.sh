#!/usr/bin/env bash
set -euo pipefail

# Enforce Sonata crate boundaries, dependency direction, install script sync, and platform hygiene.

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

fail() {
  echo "BOUNDARY CHECK FAILED: $1" >&2
  exit 1
}

check_absent_rg() {
  local pattern="$1"
  local msg="$2"
  shift 2
  local status=0
  rg -n -- "$pattern" "$@" || status=$?
  if [[ "$status" -eq 0 ]]; then
    fail "$msg"
  elif [[ "$status" -ne 1 ]]; then
    fail "ripgrep failed (exit $status) while checking: $msg"
  fi
}

check_absent_text_rg() {
  local text="$1"
  local pattern="$2"
  local msg="$3"
  local status=0
  printf '%s\n' "$text" | rg -n -- "$pattern" || status=$?
  if [[ "$status" -eq 0 ]]; then
    fail "$msg"
  elif [[ "$status" -ne 1 ]]; then
    fail "ripgrep failed (exit $status) while checking: $msg"
  fi
}

echo "[1/8] Checking sonata-core for forbidden subprocess launches..."
check_absent_rg \
  '(std|tokio)::process::(Command|Child|Stdio|Output)|use\s+(std|tokio)::process\b|\bprocess::Command\b' \
  "sonata-core must never spawn subprocesses directly" \
  crates/sonata-core/src

echo "[2/8] Checking sonata-core/src/providers for target_os policy branches..."
check_absent_rg \
  'cfg!\([^)]*target_os\s*=\s*"android"|#\[cfg(_attr)?\([^]]*target_os\s*=\s*"android"' \
  "sonata-core providers must use ResolverProfile instead of target_os branches" \
  crates/sonata-core/src/providers

echo "[3/8] Checking sonata-core and sonata-android for forbidden sonata-runtime references..."
check_absent_rg \
  'sonata[-_]runtime' \
  "sonata-core and sonata-android must never depend on or reference sonata-runtime" \
  crates/sonata-core crates/sonata-android

echo "[4/8] Checking sonata-android and sonata-core dependency trees (normal + build)..."
tree_android="$(cargo tree -p sonata-android -e normal,build,no-proc-macro)"
check_absent_text_rg \
  "$tree_android" \
  '\b(image|dirs|toml|tracing-appender|sonata-runtime) v' \
  "sonata-android pulled a forbidden Linux/desktop dependency"

tree_core="$(cargo tree -p sonata-core -e normal,build,no-proc-macro)"
check_absent_text_rg \
  "$tree_core" \
  '\b(sonata-runtime|sonata-tui|sonata-desktop|sonata-android|ratatui|crossterm|tauri|uniffi) v' \
  "sonata-core pulled a forbidden UI or runtime dependency"

echo "[5/8] Checking sonata-android for synchronous Runtime::block_on calls..."
check_absent_rg \
  '\bblock_on\b' \
  "sonata-android must expose cancellable async UniFFI methods without Runtime::block_on" \
  crates/sonata-android/src

echo "[6/8] Checking Cargo metadata dependency direction (normal, build, and dev)..."
python3 - <<'PY'
import json, subprocess, sys

meta = json.loads(
    subprocess.check_output(
        ["cargo", "metadata", "--format-version", "1", "--no-deps"], text=True
    )
)

normal_deps = {}
normal_or_build_deps = {}
all_deps = {}
for pkg in meta["packages"]:
    name = pkg["name"]
    deps = pkg["dependencies"]
    normal_deps[name] = {d["name"] for d in deps if d.get("kind") is None}
    normal_or_build_deps[name] = {
        d["name"] for d in deps if d.get("kind") in (None, "build")
    }
    all_deps[name] = {d["name"] for d in deps}

forbidden_core = {
    "sonata-runtime",
    "sonata-tui",
    "sonata-desktop",
    "sonata-android",
    "ratatui",
    "crossterm",
    "tauri",
    "uniffi",
}
core_bad = all_deps["sonata-core"] & forbidden_core
if core_bad:
    sys.exit(f"sonata-core has forbidden dependencies: {sorted(core_bad)}")

if "sonata-core" not in normal_deps["sonata-android"]:
    sys.exit(
        f"sonata-android must have normal dependency on sonata-core: {sorted(normal_deps['sonata-android'])}"
    )

forbidden_android = {"sonata-runtime", "image", "dirs", "toml", "tracing-appender"}
android_bad = all_deps["sonata-android"] & forbidden_android
if android_bad:
    sys.exit(f"sonata-android has forbidden dependencies: {sorted(android_bad)}")

for linux_client in ("sonata-tui", "sonata-desktop"):
    deps = normal_deps[linux_client]
    if "sonata-core" not in deps or "sonata-runtime" not in deps:
        sys.exit(
            f"{linux_client} must have normal dependencies on both sonata-core and sonata-runtime: {sorted(deps)}"
        )
    if normal_or_build_deps[linux_client] & {"sonata-android", "uniffi"}:
        sys.exit(f"{linux_client} must never depend on Android/UniFFI crates")

if "sonata-core" not in normal_deps["sonata-runtime"]:
    sys.exit("sonata-runtime must have normal dependency on sonata-core")

print(
    "Cargo metadata dependency direction verified:",
    {k: sorted(v & {"sonata-core", "sonata-runtime"}) for k, v in normal_deps.items()},
)
PY

echo "[7/8] Checking deleted duplicate protocols stay removed..."
if [[ -e crates/sonata-desktop/src/backend/ytm_extra.rs ]]; then
  fail "crates/sonata-desktop/src/backend/ytm_extra.rs must stay consolidated in sonata-core"
fi
if [[ -e android/app/src/main/java/dev/sonata/android/data/JioSaavnSource.kt ]]; then
  fail "JioSaavnSource.kt must stay consolidated in sonata-core + UniFFI"
fi
check_absent_rg \
  'APPLE_AMP_BASE|TIDAL_SEARCH_URL|COMMUNITY_MANIFEST_URL|obtainAppleJwt' \
  "Duplicated remote motion discovery found in Android Kotlin sources" \
  android/app/src

echo "[8/8] Checking standalone install scripts stay synced with scripts/install-common.sh..."
./scripts/sync_install_scripts.sh --check

echo "ALL BOUNDARY CHECKS PASSED"
