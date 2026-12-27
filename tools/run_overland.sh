#!/usr/bin/env bash
# Run a bounded, movement-only field session without installing or replacing the user's app.
# Linux/WSL counterpart to tools/run_overland.ps1.
set -euo pipefail

SERIAL=""
STEPS=120
WAYPOINT_MODE="OFF"
HEATMAP=0
RUN=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial|-Serial) SERIAL="$2"; shift 2 ;;
    --steps|-Steps) STEPS="$2"; shift 2 ;;
    --waypoint-mode|-WaypointMode) WAYPOINT_MODE="${2^^}"; shift 2 ;;
    --heatmap|-Heatmap) HEATMAP=1; shift ;;
    --run|-Run) RUN=1; shift ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

if [[ -z "$SERIAL" ]]; then
  echo "Usage: $0 --serial farmer-pad:5555 [--steps 120] [--waypoint-mode OFF|SHADOW|ACTIVE] [--heatmap] [--run]" >&2
  exit 2
fi
if (( STEPS < 1 || STEPS > 2000 )); then
  echo "Steps must be in 1..2000" >&2; exit 2
fi
if [[ "$WAYPOINT_MODE" != "OFF" && "$WAYPOINT_MODE" != "SHADOW" && "$WAYPOINT_MODE" != "ACTIVE" ]]; then
  echo "WaypointMode must be OFF, SHADOW, or ACTIVE" >&2; exit 2
fi
if (( HEATMAP == 1 )) && [[ "$WAYPOINT_MODE" == "OFF" ]]; then
  echo "Heatmap requires SHADOW or ACTIVE." >&2; exit 2
fi

SOURCE="sectors"
if (( HEATMAP == 1 )); then SOURCE="heatmap"; fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK" ]]; then
  echo "Build :app:assembleDebug first ($APK missing)." >&2; exit 1
fi

ACTIVITY="$(adb -s "$SERIAL" shell "dumpsys activity activities | grep topResumedActivity | head -1" | tr -d '\r')"
if [[ "$ACTIVITY" != *" com.miHoYo.Yuanshen/"* ]]; then
  echo "Open the game first. Current topResumedActivity: $ACTIVITY" >&2; exit 1
fi

if (( RUN == 0 )); then
  echo "Ready for $STEPS steps (mode=$WAYPOINT_MODE source=$SOURCE). Stop other controllers and pass --run to start."
  exit 0
fi

ID="$(date +%s%3N)"
REMOTE="/data/local/tmp/jev_walk_${ID}"
OUT="$ROOT/build/overland/${ID}"
mkdir -p "$OUT"

cleanup() {
  adb -s "$SERIAL" shell "touch $REMOTE/stop" >/dev/null 2>&1 || true
  if [[ "$(adb -s "$SERIAL" shell "if test -f $REMOTE/trace.jsonl; then echo yes; fi" | tr -d '\r')" == "yes" ]]; then
    adb -s "$SERIAL" pull "$REMOTE/trace.jsonl" "$OUT/trace.jsonl" >/dev/null || true
  fi
  if [[ "$(adb -s "$SERIAL" shell "if test -f $REMOTE/waypoints.jsonl; then echo yes; fi" | tr -d '\r')" == "yes" ]]; then
    adb -s "$SERIAL" pull "$REMOTE/waypoints.jsonl" "$OUT/waypoints.jsonl" >/dev/null || true
  fi
  if [[ "$REMOTE" =~ ^/data/local/tmp/jev_walk_[0-9]+$ ]]; then
    adb -s "$SERIAL" shell "rm -f $REMOTE/runner.apk $REMOTE/trace.jsonl $REMOTE/waypoints.jsonl" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

adb -s "$SERIAL" shell "mkdir -m 700 $REMOTE"
echo "Stop from a second terminal with: adb -s $SERIAL shell touch $REMOTE/stop"
echo "Local log folder: $OUT"
adb -s "$SERIAL" push "$APK" "$REMOTE/runner.apk" >/dev/null
adb -s "$SERIAL" shell "chmod 400 $REMOTE/runner.apk"
adb -s "$SERIAL" shell "CLASSPATH=$REMOTE/runner.apk app_process /system/bin com.teyvat.companion.core.shizuku.OverlandRun $STEPS $REMOTE $WAYPOINT_MODE $SOURCE" | tee "$OUT/run.log"
