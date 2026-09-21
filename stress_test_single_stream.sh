#!/usr/bin/env bash
# Android Camera 5 & 6 Single Stream Stress Test Script (Unix/macOS)

DELAY=${1:-0.2}        # Delay in seconds (supports float, e.g. 0.2)
SYNC_SWITCH=${2:-false} # true = sync, false = async race

echo "=========================================================="
echo "  Android Camera 5 & 6 Single Stream (YUV/RAW) Stress Test"
echo "  Delay        : ${DELAY} seconds"
echo "  Sync Switch  : ${SYNC_SWITCH}"
echo "=========================================================="

# Check if adb is running and device is connected
adb devices | grep -q -E "device$"
if [ $? -ne 0 ]; then
    echo "ERROR: No Android device detected via ADB! Please connect your phone."
    exit 1
fi

echo "Device connected successfully. Starting continuous stress test..."

COUNT=0
while true; do
    let COUNT++
    echo ""
    echo "=========================================================="
    echo "  STRESS TEST CYCLE #${COUNT}  (Timestamp: $(date +%T))"
    echo "=========================================================="
    
    # Camera 5 (Targeting 176x144 YCBCR_P010, combo = 7)
    echo "--> [STEP 1] Switching to Camera 5 (176x144 YCBCR_P010, No Preview)..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
      --es camera_id "5" \
      --ei preview_width 176 \
      --ei preview_height 144 \
      --ei capture_width 176 \
      --ei capture_height 144 \
      --ei stream_combo 7 \
      --ez sync_switch ${SYNC_SWITCH} >/dev/null

    sleep ${DELAY}

    # Camera 6 (Targeting 4096x3072 RAW16, combo = 5)
    echo "--> [STEP 2] Switching to Camera 6 (4096x3072 RAW_SENSOR, No Preview)..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
      --es camera_id "6" \
      --ei preview_width 4096 \
      --ei preview_height 3072 \
      --ei capture_width 4096 \
      --ei capture_height 3072 \
      --ei stream_combo 5 \
      --ez sync_switch ${SYNC_SWITCH} >/dev/null

    sleep ${DELAY}
done
