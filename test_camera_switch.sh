#!/usr/bin/env bash
# Android Camera 5 & 6 Dynamic Switching Test Script
# Usage: ./test_camera_switch.sh [interval_seconds]

INTERVAL=${1:-5} # Default switch interval is 5 seconds

echo "=========================================================="
echo "  Android Camera 5 & 6 Toggle Test Script"
echo "  Interval: ${INTERVAL} seconds"
echo "=========================================================="

# Check if adb is running and device is connected
adb devices | grep -q -E "device$"
if [ $? -ne 0 ]; then
    echo "ERROR: No Android device detected via ADB! Please connect your phone."
    exit 1
fi

echo "Device connected successfully. Starting test loop..."

while true; do
    echo ""
    echo "----------------------------------------------------------"
    echo "--> [STEP 1] Opening Camera ID: 5 (1080P Override)"
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "5" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080
    
    echo "Waiting for ${INTERVAL} seconds (verifying Camera 5)..."
    sleep ${INTERVAL}

    echo ""
    echo "--> [STEP 2] Opening Camera ID: 6 (1080P Override)"
    adb shell am start -n com.mingjw.camera/.MainActivity \
        --es camera_id "6" \
        --ei preview_width 1920 \
        --ei preview_height 1080 \
        --ei capture_width 1920 \
        --ei capture_height 1080

    echo "Waiting for ${INTERVAL} seconds (verifying Camera 6)..."
    sleep ${INTERVAL}
    
    echo ""
    echo "Cycle complete!"
    read -p "Press [Enter] to start next cycle, or [Ctrl+C] to exit..."
done
