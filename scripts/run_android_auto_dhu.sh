#!/usr/bin/env bash
set -euo pipefail

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
DHU_BIN="${SDK}/extras/google/auto/desktop-head-unit"
DEFAULT_CONFIG="${SDK}/extras/google/auto/config/default_1080p.ini"

SERIAL="${ANDROID_SERIAL:-}"
CONFIG="$DEFAULT_CONFIG"
EXTRA_ARGS=()

usage() {
  cat <<EOF
Usage: $(basename "$0") [options] [-- <desktop-head-unit args>]

Launch Android Auto Desktop Head Unit (DHU) over ADB port forwarding (tcp:5277).

Options:
  --serial <serial>   Target Android device serial (default: \$ANDROID_SERIAL,
                      or first online non-emulator adb device)
  --config <path>     DHU config ini path (default: ${DEFAULT_CONFIG})
  -h, --help          Show this help message and exit

Arguments after -- are forwarded directly to desktop-head-unit.
EOF
}

while (($# > 0)); do
  case "$1" in
    --serial)
      if (($# < 2)) || [[ -z "$2" ]]; then
        echo "Error: --serial requires a non-empty value." >&2
        exit 1
      fi
      SERIAL="$2"
      shift 2
      ;;
    --config)
      if (($# < 2)) || [[ -z "$2" ]]; then
        echo "Error: --config requires a non-empty value." >&2
        exit 1
      fi
      CONFIG="$2"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    --)
      shift
      EXTRA_ARGS=("$@")
      break
      ;;
    *)
      echo "Error: unknown option '$1'. Use --help for usage." >&2
      exit 1
      ;;
  esac
done

if [[ ! -x "$DHU_BIN" ]]; then
  echo "Error: desktop-head-unit not found or not executable at: $DHU_BIN" >&2
  exit 1
fi

if [[ ! -f "$CONFIG" ]]; then
  echo "Error: DHU config file not found at: $CONFIG" >&2
  exit 1
fi

ADB_BIN=""
if command -v adb >/dev/null 2>&1; then
  ADB_BIN="adb"
elif [[ -x "${SDK}/platform-tools/adb" ]]; then
  ADB_BIN="${SDK}/platform-tools/adb"
else
  echo "Error: adb not found in PATH or at ${SDK}/platform-tools/adb" >&2
  exit 1
fi

if [[ -z "$SERIAL" ]]; then
  SERIAL="$("$ADB_BIN" devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')"
  if [[ -z "$SERIAL" ]]; then
    echo "Error: no online physical Android device found. Connect a device or pass --serial <serial>." >&2
    exit 1
  fi
fi

find_ndk_llvm_lib() {
  local preferred="${SDK}/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/lib"
  if [[ -d "$preferred" ]]; then
    printf '%s\n' "$preferred"
    return 0
  fi

  if [[ -d "${SDK}/ndk" ]]; then
    local ndk_ver candidate
    while IFS= read -r ndk_ver; do
      [[ -z "$ndk_ver" ]] && continue
      candidate="${SDK}/ndk/${ndk_ver}/toolchains/llvm/prebuilt/linux-x86_64/lib"
      if [[ -d "$candidate" ]]; then
        printf '%s\n' "$candidate"
        return 0
      fi
    done < <(find "${SDK}/ndk" -mindepth 1 -maxdepth 1 -type d -printf '%f\n' | sort -V -r)
  fi

  return 1
}

if NDK_LLVM_LIB="$(find_ndk_llvm_lib)"; then
  EXTRA_LD=()
  if [[ -d "${NDK_LLVM_LIB}/x86_64-unknown-linux-gnu" ]]; then
    EXTRA_LD+=("${NDK_LLVM_LIB}/x86_64-unknown-linux-gnu")
  fi
  EXTRA_LD+=("$NDK_LLVM_LIB")
  LD_PREFIX="$(IFS=:; echo "${EXTRA_LD[*]}")"
  export LD_LIBRARY_PATH="${LD_PREFIX}${LD_LIBRARY_PATH:+:${LD_LIBRARY_PATH}}"
fi

cleanup() {
  "$ADB_BIN" -s "$SERIAL" forward --remove tcp:5277 >/dev/null 2>&1 || true
}

"$ADB_BIN" -s "$SERIAL" forward tcp:5277 tcp:5277
trap cleanup EXIT

cat <<EOF
Starting Android Auto DHU
  Device : ${SERIAL}
  Config : ${CONFIG}
  Forward: tcp:5277 -> tcp:5277 (removed on exit)
  Phone  : Android Auto -> Settings -> Developer settings -> Start head unit server
EOF

"$DHU_BIN" -c "$CONFIG" ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"}
