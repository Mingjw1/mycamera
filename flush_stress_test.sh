#!/usr/bin/env bash
# HAL flush / in-flight request stress (docs/superpowers/specs/2026-11-20-flush-inflight-stress-design.md).
#
# Usage: ./flush_stress_test.sh <case> [camera_id] [fps]
#   case: TC1 | TC2 | TC3 | TC4 | custom
#     TC1  abort + repeating only                                 (UAF race, baseline)
#     TC2  EV preview sequence across flushes, 20 slow cycles     (skip preview after flush, deterministic)
#     TC3  EV sequence + fast aborts                              (UAF race, most likely path)
#     TC4  stills in flight at the abort, needs a JPEG stream     (late results)
#     TC5 = TC1 and TC3 with camera_id 1.
#     custom: set SPEC and pass the FLUSH_STRESS extras in EXTRAS, e.g.
#       SPEC="priv:1920x1080@texture" EXTRAS="--ei cycles 100 --ei interval_ms 0" ./flush_stress_test.sh custom 0 30
#   A cycle waits for the abort to finish (first new preview result), ~280 ms on MT6881: 1000 cycles ~5 min.
# Environment:
#   ANDROID_SERIAL  device serial when more than one device is connected (read by adb itself)
#   SPEC            combo_spec of the session (run_feature_combo.sh grammar); default per case
#   CYCLES          overrides the cycles of TC1 / TC3 / TC4
#   TIMEOUT         seconds to wait for the run to end (default 3600)
#   OUT             output directory (default out/flush_stress_<case>_<time>)
#   SKIP_ULOG       non-empty: no HAL ULog grep even with the debug window on (race_hits n/a)
#
# Verdict FAIL when: the camera provider or cameraserver restarted during the run, a new tombstone appeared,
# logcat has a native crash / HWASan / ASan report, the run ended ABORTED (camera error), or the preview
# stalled after an abort. TC2 also FAILs when an EV cycle had no skipped preview frame.
# With the HAL debug window patch (cz_inflight_debug_window_*.patch) and
# vendor.debug.camera.cz.inflight.delay_us > 0, also when a result used an entry that flush() had cleared.

CASE="${1:-TC1}"
CAM="${2:-0}"
FPS="${3:-30}"
TIMEOUT="${TIMEOUT:-3600}"
STAMP="$(date +%Y%m%d_%H%M%S)"
OUT="${OUT:-out/flush_stress_${CASE}_${STAMP}}"
TAG="${CASE}_${STAMP}"
PKG=com.mingjw.camera
# Git Bash on Windows rewrites /data/... arguments into Windows paths.
export MSYS_NO_PATHCONV=1
PREVIEW_SPEC="priv:1920x1080@texture"
STILL_SPEC="priv:1920x1080@texture+jpeg:4096x3072@reader"

case "$CASE" in
  TC1) SPEC="${SPEC:-$PREVIEW_SPEC}"; EXTRAS="--ei cycles ${CYCLES:-1000} --ei interval_ms 0 --ei jitter_ms 20" ;;
  TC2) SPEC="${SPEC:-$PREVIEW_SPEC}"; EXTRAS="--ei cycles 20 --ei interval_ms 500 --ei jitter_ms 0 --es ev_list 0,-6,-12 --ei ev_every 1" ;;
  TC3) SPEC="${SPEC:-$PREVIEW_SPEC}"; EXTRAS="--ei cycles ${CYCLES:-1000} --ei interval_ms 0 --ei jitter_ms 15 --es ev_list 0,-6,-12,-18 --ei ev_every 1" ;;
  TC4) SPEC="${SPEC:-$STILL_SPEC}"; EXTRAS="--ei cycles ${CYCLES:-1000} --ei interval_ms 50 --ei jitter_ms 50 --ei capture_every 3" ;;
  custom) SPEC="${SPEC:-$PREVIEW_SPEC}"; EXTRAS="${EXTRAS:-}" ;;
  *) echo "unknown case $CASE (TC1|TC2|TC3|TC4|custom)"; exit 2 ;;
esac

if ! adb get-state >/dev/null 2>&1; then
  echo "ERROR: no device, or more than one (set ANDROID_SERIAL)"
  adb devices
  exit 2
fi
mkdir -p "$OUT"

# Camera provider (camerahalserver on MTK, *camera.provider* elsewhere) and cameraserver pids.
pids() {
  adb shell ps -A -o PID,NAME 2>/dev/null | tr -d '\r' | grep -E "camera\.provider|camerahalserver|cameraserver" | sort -k2
}
tombstones() {
  adb shell ls /data/tombstones 2>/dev/null | tr -d '\r' | sort
}
# MTK AEE exception databases (native crash, watchdog / ULogGuard timeout ...): time and name of each.
aee_dbs() {
  adb shell "ls -l /data/aee_exp /data/vendor/aee_exp 2>/dev/null" | tr -d '\r' | grep " db\." | awk '{print $6, $7, $8}' | sort
}

PIDS_BEFORE="$(pids)"
TOMB_BEFORE="$(tombstones)"
AEE_BEFORE="$(aee_dbs)"
DEBUG_DELAY_US="$(adb shell getprop vendor.debug.camera.cz.inflight.delay_us | tr -d '\r')"
DEBUG_DELAY_US="${DEBUG_DELAY_US:-0}"
echo "$PIDS_BEFORE" > "$OUT/pids_before.txt"
if [ -z "$PIDS_BEFORE" ]; then
  echo "WARN: camera provider / cameraserver pid not found, restarts are not detected"
fi

echo "== $CASE camera=$CAM fps=$FPS spec=$SPEC tag=$TAG device=$(adb get-serialno | tr -d '\r')"
echo "   extras: $EXTRAS"
echo "   debug window delay_us=$DEBUG_DELAY_US"
echo "   out:    $OUT"

adb logcat -c
adb shell touch /data/local/tmp/flush_stress_start
adb shell am force-stop $PKG
adb shell am start -n $PKG/.MainActivity \
  --es camera_id "$CAM" --es combo_spec "$SPEC" \
  --ei fps_min "$FPS" --ei fps_max "$FPS" --ei eis_mode 0 --el hdr_profile 1 >/dev/null

# Session ready: "CaptureTest: ready camera=.."
READY=""
for _ in $(seq 1 30); do
  sleep 1
  if adb logcat -d -s CaptureTest | grep -q "ready camera=$CAM"; then
    READY=1
    break
  fi
done
if [ -z "$READY" ]; then
  echo "FAIL: session not ready in 30 s"
  adb logcat -d > "$OUT/logcat.txt"
  exit 1
fi
sleep 2

# shellcheck disable=SC2086
adb shell am broadcast -a $PKG.action.FLUSH_STRESS -p $PKG $EXTRAS --es tag "$TAG" >/dev/null

summary_line() {
  adb logcat -d -s FlushStress | tr -d '\r' | grep -E "tag=$TAG (done|ABORTED)" | tail -1
}

START=$(date +%s)
RESULT=""
while true; do
  sleep 5
  RESULT="$(summary_line)"
  [ -n "$RESULT" ] && break
  if [ -n "$PIDS_BEFORE" ] && [ "$(pids)" != "$PIDS_BEFORE" ]; then
    echo "camera provider / cameraserver restarted"
    sleep 3
    RESULT="$(summary_line)"
    break
  fi
  PROGRESS="$(adb logcat -d -s FlushStress | tr -d '\r' | grep "tag=$TAG progress" | tail -1)"
  [ -n "$PROGRESS" ] && echo "   ${PROGRESS##*progress }"
  if [ $(( $(date +%s) - START )) -gt "$TIMEOUT" ]; then
    echo "timeout after $TIMEOUT s"
    adb shell am broadcast -a $PKG.action.FLUSH_STRESS_STOP -p $PKG >/dev/null
    sleep 3
    RESULT="$(summary_line)"
    break
  fi
done

# Process state right at the end of the run, before the slow collection below.
pids > "$OUT/pids_after.txt"
TOMB_AFTER="$(tombstones)"
NEW_TOMB="$(comm -13 <(echo "$TOMB_BEFORE") <(echo "$TOMB_AFTER"))"
AEE_AFTER="$(aee_dbs)"
NEW_AEE="$(comm -13 <(echo "$AEE_BEFORE") <(echo "$AEE_AFTER") | tr '\n' ' ')"

adb logcat -d > "$OUT/logcat.txt"
adb logcat -d -s FlushStress CaptureTest > "$OUT/flush_stress.txt"
HAL_PATTERN='skipPreviewFrame|in mInflightRequests|\[Frame Gap\] R|inflight-debug|collectPreviewStreamId'
grep -E "$HAL_PATTERN" "$OUT/logcat.txt" > "$OUT/hal_inflight.txt"
# race_hits needs the HAL debug window patch with delay_us > 0. Its log is in the ULog files
# (/data/vendor/cam_ulog), not logcat, and grepping them on the device takes minutes
# (~190 MB per minute of camera use), so only then.
RACE_HITS="n/a"
if [ "$DEBUG_DELAY_US" -gt 0 ] 2>/dev/null && [ -z "$SKIP_ULOG" ]; then
  echo "   collecting HAL ULog (debug window on), this takes a while"
  adb shell "find /data/vendor/cam_ulog -name '*.txt' -newer /data/local/tmp/flush_stress_start -exec grep -hE '$HAL_PATTERN' {} +" \
    2>/dev/null | tr -d '\r' >> "$OUT/hal_inflight.txt"
  RACE_HITS="$(grep -c "\[inflight-debug\] R.* cleared by flush" "$OUT/hal_inflight.txt")"
fi
CRASH="$(grep -E "Fatal signal|SIGSEGV|SIGABRT|HWAddressSanitizer|AddressSanitizer|>>> .*camera" "$OUT/logcat.txt")"

FAIL=""
if [ -n "$PIDS_BEFORE" ] && [ "$(cat "$OUT/pids_after.txt")" != "$PIDS_BEFORE" ]; then
  FAIL="$FAIL provider_restart"
fi
[ -n "$NEW_TOMB" ] && FAIL="$FAIL tombstone($NEW_TOMB)"
[ -n "$NEW_AEE" ] && FAIL="$FAIL aee_db($NEW_AEE)"
[ -n "$CRASH" ] && FAIL="$FAIL crash_log"
if [ "$RACE_HITS" != "n/a" ] && [ "$RACE_HITS" -gt 0 ]; then
  FAIL="$FAIL race_hit($RACE_HITS)"
fi
if [ -z "$RESULT" ]; then
  FAIL="$FAIL no_summary"
else
  echo "$RESULT" | grep -q "ABORTED" && FAIL="$FAIL aborted"
  echo "$RESULT" | grep -q "stall_cycles=0" || FAIL="$FAIL stall"
  if [ "$CASE" = "TC2" ]; then
    echo "$RESULT" | grep -q "ev_no_skip_cycles=0" || FAIL="$FAIL ev_skip_missing"
  fi
fi

{
  echo "case=$CASE camera=$CAM fps=$FPS spec=$SPEC tag=$TAG"
  echo "extras=$EXTRAS"
  echo "summary: ${RESULT#*FlushStress: }"
  echo "race_hits=$RACE_HITS (debug window delay_us=$DEBUG_DELAY_US)"
  if [ -n "$CRASH" ]; then
    echo "crash lines:"
    echo "$CRASH" | head -20
  fi
  if [ -n "$FAIL" ]; then
    echo "VERDICT: FAIL:$FAIL"
  else
    echo "VERDICT: PASS"
  fi
} | tee "$OUT/verdict.txt"

[ -z "$FAIL" ]
