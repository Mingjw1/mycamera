#!/usr/bin/env bash
# Android Camera 5 & 6 Rapid Stress Test Script
# Usage: ./stress_test_camera.sh [delay_seconds] [stream_combo] [sync_switch]

# -------------------------------------------------------------
# ADVANCED HAL TIMING CONFIGURATION
# -------------------------------------------------------------
DELAY=${1:-1.0}        # Delay in seconds (supports float, e.g. 0.5, 0.8)
STREAM_COMBO=${2:-2}    # 1=Preview, 2=Prev+JPEG, 3=Prev+Video, 4=All
SYNC_SWITCH=${3:-false}  # true = wait for old closed, false = async open race
# -------------------------------------------------------------

COUNT=0

echo "=========================================================="
echo "  Android Camera 5 & 6 HAL Timing Stress Test"
echo "  Switch Delay  : ${DELAY} seconds"
echo "  Stream Combo  : ${STREAM_COMBO} (1=Prev, 2=Prev+JPEG, 3=Prev+Video, 4=All)"
echo "  Sync Switch   : ${SYNC_SWITCH} (true=Sync, false=Async Race)"
echo "  Press [Ctrl+C] to stop the stress test."
echo "=========================================================="

# Check if adb is running and device is connected
adb devices | grep -q -E "device$"
if [ $? -ne 0 ]; then
    echo "ERROR: No Android device detected via ADB! Please connect your phone."
    exit 1
fi

echo "Device connected successfully. Starting continuous stress test..."

while true; do
    let COUNT++
    echo ""
    echo "=========================================================="
    echo "  STRESS TEST CYCLE #${COUNT}  (Timestamp: $(date +%T))"
    echo "=========================================================="
    
    echo "--> Switching to Camera 5 (Combo:${STREAM_COMBO}, Sync:${SYNC_SWITCH})..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "5" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080 \
        --ei stream_combo ${STREAM_COMBO} \
        --ez sync_switch ${SYNC_SWITCH} >/dev/null
    
    sleep ${DELAY}

    echo "--> Switching to Camera 6 (Combo:${STREAM_COMBO}, Sync:${SYNC_SWITCH})..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "6" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080 \
        --ei stream_combo ${STREAM_COMBO} \
        --ez sync_switch ${SYNC_SWITCH} >/dev/null

    sleep ${DELAY}
done
