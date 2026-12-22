#!/usr/bin/env bash
set -euo pipefail

# Local GitHub Actions CI parity script for Sonata.
#
# Modes:
#   ./scripts/check_ci.sh            # Changed-aware checks (matches CI path filters; fast)
#   ./scripts/check_ci.sh --pre-push # Same as default, diffing against @{upstream} (or origin/main)
#   ./scripts/check_ci.sh --full     # Full CI parity across Rust, UniFFI, NDK, Desktop, Website, Android

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

MODE="changed"
OFFLINE_FLAG=""
for arg in "$@"; do
  case "$arg" in
    --full|--all) MODE="full" ;;
    --pre-push) MODE="pre-push" ;;
    --offline) OFFLINE_FLAG="--offline" ;;
    -h|--help)
      echo "Usage: $0 [--full | --pre-push] [--offline]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

RUN_RUST="false"
RUN_WEBSITE="false"
RUN_ANDROID="false"
RUN_ANDROID_NATIVE="false"
RUN_METADATA="false"
RUN_RELEASE_BUILDS="false"

if [[ "${MODE}" == "full" ]]; then
  RUN_RUST="true"
  RUN_WEBSITE="true"
  RUN_ANDROID="true"
  RUN_ANDROID_NATIVE="true"
  RUN_METADATA="true"
  RUN_RELEASE_BUILDS="true"
else
  CHANGED_FILES=""
  if [[ "${MODE}" == "pre-push" ]]; then
    UPSTREAM="$(git rev-parse --abbrev-ref --symbolic-full-name '@{u}' 2>/dev/null || echo 'origin/main')"
    if git rev-parse --verify "${UPSTREAM}" >/dev/null 2>&1; then
      CHANGED_FILES="$(git diff --name-only "${UPSTREAM}...HEAD" || true)"
    fi
  else
    CHANGED_FILES="$({ git diff --name-only HEAD; git ls-files --others --exclude-standard; } | sort -u || true)"
    if [[ -z "${CHANGED_FILES}" ]] && git rev-parse --verify HEAD~1 >/dev/null 2>&1; then
      CHANGED_FILES="$(git diff --name-only HEAD~1 HEAD || true)"
    fi
  fi

  if [[ -z "${CHANGED_FILES}" ]]; then
    echo "[check_ci] No changed files detected; skipping."
    exit 0
  fi

  has_match() {
    printf '%s\n' "${CHANGED_FILES}" | grep -Eq "$1"
  }

  if has_match '^(crates/|Cargo\.(toml|lock)$|\.cargo/|scripts/|\.github/workflows/ci\.yml$)'; then
    RUN_RUST="true"
  fi
  if has_match '^(website/|\.github/workflows/pages\.yml$)'; then
    RUN_WEBSITE="true"
  fi
  if has_match '^(android/|crates/(sonata-core|sonata-android)/|Cargo\.(toml|lock)$|scripts/|\.github/workflows/ci\.yml$)'; then
    RUN_ANDROID="true"
  fi
  if has_match '^(crates/(sonata-core|sonata-android)/|Cargo\.(toml|lock)$|\.github/workflows/ci\.yml$)'; then
    RUN_ANDROID_NATIVE="true"
  fi
  if has_match '^(packaging/|assets/|scripts/|\.github/workflows/)'; then
    RUN_METADATA="true"
  fi
fi

echo "[check_ci] Mode=${MODE} | rust=${RUN_RUST} website=${RUN_WEBSITE} android=${RUN_ANDROID} android-native=${RUN_ANDROID_NATIVE} metadata=${RUN_METADATA}"

if [[ "${RUN_RUST}" == "true" || "${RUN_ANDROID}" == "true" ]]; then
  echo "[check_ci] 1. Architecture & dependency boundaries"
  ./scripts/check_boundaries.sh
fi

if [[ "${RUN_METADATA}" == "true" ]]; then
  echo "[check_ci] 2. Flatpak & desktop metadata validation"
  if command -v appstreamcli >/dev/null 2>&1; then
    appstreamcli validate --no-net --pedantic packaging/flatpak/dev.sonata.Desktop.metainfo.xml
  else
    echo "  (skipping appstreamcli: not installed locally)"
  fi
  if command -v desktop-file-validate >/dev/null 2>&1; then
    desktop-file-validate assets/sonata-desktop.desktop
  else
    echo "  (skipping desktop-file-validate: not installed locally)"
  fi
  ! grep -q "0000000000000000" packaging/flatpak/dev.sonata.Desktop.yml
  if command -v python3 >/dev/null 2>&1; then
    python3 -m py_compile scripts/publish_sonata_models.py scripts/build_clap_anchors.py
    python3 scripts/publish_sonata_models.py manifest >/dev/null
  fi
fi

if [[ "${RUN_WEBSITE}" == "true" ]]; then
  echo "[check_ci] 3. Website (typecheck, build)"
  (
    cd website
    npm run typecheck
    npm run build
  )
fi

if [[ "${RUN_RUST}" == "true" ]]; then
  echo "[check_ci] 4. Rust format, clippy (-W unreachable_pub -D warnings), and workspace tests"
  cargo fmt --all -- --check
  cargo clippy --workspace --all-targets --all-features --locked ${OFFLINE_FLAG} -- -W unreachable_pub -D warnings
  cargo test --workspace --all-targets --locked ${OFFLINE_FLAG}
  cargo test --manifest-path crates/sonata-gpui/Cargo.toml -p engine -p state -p views
fi

if [[ "${RUN_ANDROID_NATIVE}" == "true" ]]; then
  echo "[check_ci] 5. UniFFI Kotlin binding 0-byte diff check"
  cargo build --locked ${OFFLINE_FLAG} -p sonata-android --lib
  UNIFFI_TMP="$(mktemp -d)"
  trap 'rm -rf "${UNIFFI_TMP}"' EXIT
  cargo run --locked ${OFFLINE_FLAG} -p sonata-android --features bindgen-cli --bin uniffi-bindgen -- \
    generate --no-format --library target/debug/libsonata_android.so --language kotlin --out-dir "${UNIFFI_TMP}"
  diff -u android/app/src/main/java/uniffi/sonata_android/sonata_android.kt \
    "${UNIFFI_TMP}/uniffi/sonata_android/sonata_android.kt"
  rm -rf "${UNIFFI_TMP}"
  trap - EXIT

  NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.2.12479018}"
  if command -v cargo-ndk >/dev/null 2>&1 && [[ -d "${NDK_DIR}" ]]; then
    echo "[check_ci] 6. Android NDK arm64-v8a check"
    ANDROID_NDK_HOME="${NDK_DIR}" ANDROID_NDK_ROOT="${NDK_DIR}" \
      cargo ndk -t arm64-v8a -P 33 check -p sonata-android --locked ${OFFLINE_FLAG}
  else
    echo "  (skipping cargo-ndk arm64-v8a check: cargo-ndk or NDK 27.2.12479018 not found)"
  fi
fi

if [[ "${RUN_ANDROID}" == "true" ]]; then
  echo "[check_ci] 7. Android JVM tests (FOSS & GMS), FOSS Lint, and BaselineProfile compile"
  (
    cd android
    ./gradlew testFossDebugUnitTest testGmsDebugUnitTest :app:lintFossDebug \
      :baselineprofile:compileFossNonMinifiedReleaseKotlin \
      :baselineprofile:compileFossBenchmarkReleaseKotlin \
      :baselineprofile:compileGmsNonMinifiedReleaseKotlin \
      :baselineprofile:compileGmsBenchmarkReleaseKotlin \
      --console=plain
  )
fi

if [[ "${RUN_RELEASE_BUILDS}" == "true" ]]; then
  echo "[check_ci] 8. Release builds (sonata-tui, sonata-gpui)"
  cargo build --release --locked ${OFFLINE_FLAG} -p sonata-tui
  cargo build --manifest-path crates/sonata-gpui/Cargo.toml --release ${OFFLINE_FLAG} -p sonata --bin sonata
fi

if [[ "${RUN_RUST}" == "true" ]] && command -v cargo-audit >/dev/null 2>&1; then
  echo "[check_ci] 9. Dependency audit (cargo audit)"
  cargo audit
fi

echo "[check_ci] ALL SELECTED CI CHECKS PASSED"
