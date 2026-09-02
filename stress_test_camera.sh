#!/usr/bin/env bash
# Android Camera 5 & 6 Rapid Stress Test Script
# Usage: ./stress_test_camera.sh [delay_seconds]

DELAY=${1:-1.0} # Default delay is 1.0 seconds (supports decimals like 0.5, 0.8)
COUNT=0

echo "=========================================================="
echo "  Android Camera 5 & 6 Rapid Stress Test"
echo "  Switch Delay: ${DELAY} seconds"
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
    
    echo "--> Switching to Camera 5 (1080P)..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "5" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080 >/dev/null
    
    sleep ${DELAY}

    echo "--> Switching to Camera 6 (1080P)..."
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "6" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080 >/dev/null

    sleep ${DELAY}
done
