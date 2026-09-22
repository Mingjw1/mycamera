#!/usr/bin/env bash
# Launch MainActivity on one HAL feature combination, ITS-style.
# Usage: ./run_feature_combo.sh [camera_id] [combo_spec] [fps_min] [fps_max] [eis_mode] [hdr_profile]
#   combo_spec grammar: <fmt>:<w>x<h>[@consumer][#uc=N][!hlg10] joined by '+'
#   fmt: priv|jpeg|jpeg_r|yuv|raw|p010   consumer: texture|view|recorder|codec|reader
#   eis_mode: 0=OFF 1=ON 2=PREVIEW_STABILIZATION   hdr_profile: 1=STANDARD 2=HLG10
CAM="${1:-0}"
SPEC="${2:-priv:1920x1080@texture+priv:3840x2160@recorder+jpeg:4096x3072@reader}"
FPS_MIN="${3:-30}"
FPS_MAX="${4:-30}"
EIS="${5:-0}"
HDR="${6:-1}"

adb shell am start -n com.mingjw.camera/.MainActivity \
  --es camera_id "${CAM}" \
  --es combo_spec "${SPEC}" \
  --ei fps_min "${FPS_MIN}" --ei fps_max "${FPS_MAX}" \
  --ei eis_mode "${EIS}" --el hdr_profile "${HDR}"

echo "Launched camera ${CAM}: ${SPEC} fps=[${FPS_MIN},${FPS_MAX}] eis=${EIS} hdr=${HDR}"
echo "Watch: adb logcat -s LaunchOverrideManager CameraEngine StreamConfigurator SessionSupportQuery"
