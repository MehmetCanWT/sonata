#!/usr/bin/env bash
set -euo pipefail

# Automated Android cold-start latency and PID-filtered logcat regression check.

PACKAGE_NAME="${PACKAGE_NAME:-dev.sonata.android}"
ACTIVITY_NAME="${ACTIVITY_NAME:-.MainActivity}"
MAX_COLD_START_MS="${MAX_COLD_START_MS:-1200}"
SETTLE_SECS="${SETTLE_SECS:-3}"
ADB_CMD=(adb)
if [[ -n "${ADB_SERIAL:-}" ]]; then
  ADB_CMD+=(-s "$ADB_SERIAL")
fi

if ! "${ADB_CMD[@]}" get-state >/dev/null 2>&1; then
  echo "COLD_START_CHECK FAILED: no online ADB device found" >&2
  exit 1
fi

"${ADB_CMD[@]}" shell am force-stop "$PACKAGE_NAME"
"${ADB_CMD[@]}" logcat -c
START_OUT="$("${ADB_CMD[@]}" shell am start -W -n "$PACKAGE_NAME/$ACTIVITY_NAME" 2>&1 | tr -d '\r')"
echo "$START_OUT"

LAUNCH_STATE="$(printf '%s\n' "$START_OUT" | awk -F': *' '/^LaunchState:/ {print $2; exit}')"
TOTAL_TIME="$(printf '%s\n' "$START_OUT" | awk -F': *' '/^TotalTime:/ {print $2; exit}')"
WAIT_TIME="$(printf '%s\n' "$START_OUT" | awk -F': *' '/^WaitTime:/ {print $2; exit}')"

if [[ "$LAUNCH_STATE" != "COLD" ]]; then
  echo "COLD_START_CHECK FAILED: expected LaunchState=COLD, got '${LAUNCH_STATE:-unknown}'" >&2
  exit 1
fi
if [[ -z "$TOTAL_TIME" || ! "$TOTAL_TIME" =~ ^[0-9]+$ ]]; then
  echo "COLD_START_CHECK FAILED: invalid TotalTime '${TOTAL_TIME:-missing}'" >&2
  exit 1
fi

sleep "$SETTLE_SECS"
PID="$("${ADB_CMD[@]}" shell pidof "$PACKAGE_NAME" 2>/dev/null | tr -d '\r' | awk '{print $1}')"
if [[ -z "$PID" ]]; then
  echo "COLD_START_CHECK FAILED: process $PACKAGE_NAME is not running after ${SETTLE_SECS}s" >&2
  exit 1
fi

LOG_OUT="$("${ADB_CMD[@]}" logcat -d --pid="$PID" 2>/dev/null || true)"
ERR_LINES="$(printf '%s\n' "$LOG_OUT" | grep -E 'FATAL EXCEPTION|UnsatisfiedLinkError|UniFFI|SQLiteDatabaseCorruptException|StrictMode|SONATA_CRASH' || true)"
if [[ -n "$ERR_LINES" ]]; then
  ERR_COUNT="$(printf '%s\n' "$ERR_LINES" | wc -l | tr -d ' ')"
else
  ERR_COUNT=0
fi

echo "SUMMARY package=$PACKAGE_NAME pid=$PID launch_state=$LAUNCH_STATE total_ms=$TOTAL_TIME wait_ms=${WAIT_TIME:-0} err_count=$ERR_COUNT max_ms=$MAX_COLD_START_MS"

if [[ "$ERR_COUNT" -gt 0 ]]; then
  echo "COLD_START_CHECK FAILED: detected $ERR_COUNT error line(s):" >&2
  printf '%s\n' "$ERR_LINES" >&2
  exit 1
fi

if [[ "$TOTAL_TIME" -gt "$MAX_COLD_START_MS" ]]; then
  echo "COLD_START_CHECK FAILED: TotalTime ${TOTAL_TIME}ms exceeded threshold ${MAX_COLD_START_MS}ms" >&2
  exit 1
fi

echo "COLD_START_CHECK PASS"
