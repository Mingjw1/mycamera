#!/usr/bin/env bash
# Android Camera 5 & 6 VTS-like Rapid Session Switching Stress Test (Unix/macOS)

echo "=========================================================="
echo "  Android Camera 5 & 6 VTS Rapid Session Stress Test"
echo "  (Single Open, Continuous Session Reconfiguration)"
echo "=========================================================="

# Check if adb is running and device is connected
adb devices | grep -q -E "device$"
if [ $? -ne 0 ]; then
    echo "ERROR: No Android device detected via ADB! Please connect your phone."
    exit 1
fi

TARGET_CAM=${1}

if [ -z "$TARGET_CAM" ]; then
    echo "Usage: ./vts_rapid_session_stress.sh [camera_id]"
    echo "  Example: ./vts_rapid_session_stress.sh 5   (Test Camera 5)"
    echo "  Example: ./vts_rapid_session_stress.sh 6   (Test Camera 6)"
    exit 1
fi

echo ""
echo "[*] Triggering VTS Session Stress Test for Camera ${TARGET_CAM}..."
echo "[*] App will open Camera ${TARGET_CAM} once, then rapidly switch sessions in-app!"
echo ""

# Clear logs
adb logcat -c

# Start MainActivity with run_vts_stress=true
adb shell am start -n com.mingjw.camera/.MainActivity \
  --es camera_id "${TARGET_CAM}" \
  --ez run_vts_stress true >/dev/null

echo "[+] Stress engine successfully started on device."
echo "[*] Monitoring real-time VTS results from logcat (Press Ctrl+C to stop)..."
echo "--------------------------------------------------------------------------"
echo ""

# Live filter logcat for VtsTester and MTK Camera HAL
adb logcat -v time | grep -i -E "VtsTester|MtkCam|MtkCamStream"
