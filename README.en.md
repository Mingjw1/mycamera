# MyCamera

[中文](README.md)

#### Description

A personal Camera2-based camera app, built as a **debugging and validation tool for Camera HAL / Framework / Vendor**
work, independent of the system camera. It opens sessions with arbitrary ITS/VTS-style stream combinations
(format, size, consumer, stream use case, 10-bit HDR) together with FPS, stabilization and dynamic-range settings,
to check which feature combinations the HAL supports — while still offering a full capture path: photo, video,
zoom and multi-camera switching.

Features:

- **Feature-combo selector** (launcher `SelectorActivity`): enumerates combos per camera, queries a session-support verdict, remembers the last selection per camera
- **Multi-stream sessions**: PRIVATE / JPEG / JPEG_R / YUV / RAW / P010, with TextureView / SurfaceView / MediaRecorder / MediaCodec / ImageReader consumers
- **HDR recording**: HLG10 / HDR10 / Dolby Vision; the video encoder follows the camera stream's profile (HEVC Main10, Dolby Vision, ...) and the window switches to HDR color mode for HDR previews
- **Zoom** driven by `CONTROL_ZOOM_RATIO_RANGE`, 1x on open
- **Photo / video** with sensor-based JPEG orientation and recording orientation hint; gallery button shows real thumbnails
- **Legacy flow** (`LegacySelectorActivity`): preset stream combos and stress-test entry points

#### Software Architecture

```
app/src/main/java/com/mingjw/camera/
├── SelectorActivity.kt          # launcher: feature-combo selector
├── LegacySelectorActivity.kt    # legacy preset flow
├── MainActivity.kt              # preview / photo / video UI
├── algo/AlgorithmAdapter.kt     # third-party algorithm hook
└── core/
    ├── CameraEngine.kt          # CameraDevice / CaptureSession management
    ├── StreamConfigurator.kt    # builds surfaces for a combo and opens the session
    ├── VideoRecorderController.kt
    ├── ZoomController.kt / MetadataProcessor.kt / MediaRepository.kt ...
    └── combo/                   # combo parsing, support query, OutputConfiguration, encoder policy, ...
```

Other files:

| Path | Purpose |
| --- | --- |
| `MyCamera_PRD.md` | Design document (Chinese) |
| `run_feature_combo.sh` | Launch directly into a combo via adb intent |
| `stress_test_*.sh/.bat`, `test_camera_switch.*`, `vts_rapid_session_stress.*` | Open/close and session-switch stress tests |
| `vts_stream_tester.py` | Reads the device's stream configurations and runs combos in bulk |
| `tools/gen_dv_preview_cube.py` | Generates an HLG→PQ preview 3D LUT from the device's `dolby_vision.cfg` |

#### Installation

Requires Android Studio with JDK 21 (the configured Gradle daemon JVM), Android SDK Platform 36, and SDK Build Tools 35.0.0. Use the bundled Gradle 8.11.1 wrapper with Android Gradle Plugin 8.10.1. `compileSdk` / `minSdk` / `targetSdk` are all **36** (Android 16+ devices); Java/Kotlin bytecode targets JVM 11.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```


#### Instructions

1. Open MyCamera from the launcher, pick camera, stream combo, FPS, stabilization and HDR profile, then apply to enter preview
2. Or launch a combo directly over adb (ITS style):

   ```bash
   # ./run_feature_combo.sh [camera_id] [combo_spec] [fps_min] [fps_max] [eis_mode] [hdr_profile]
   ./run_feature_combo.sh 0 "priv:1920x1080@texture+priv:1920x1080@recorder+jpeg:4096x3072@reader" 30 30 0 1
   ```

   `combo_spec` grammar: `<fmt>:<w>x<h>[@consumer][#uc=N][!hlg10]`, streams joined with `+`.
   - fmt: `priv | jpeg | jpeg_r | yuv | raw | p010`
   - consumer: `texture | view | recorder | codec | reader`
   - eis_mode: `0=OFF 1=ON 2=PREVIEW_STABILIZATION`; hdr_profile: `1=STANDARD 2=HLG10` (other values are `DynamicRangeProfiles` constants)

3. Logs:

   ```bash
   adb logcat -s LaunchOverrideManager CameraEngine StreamConfigurator SessionSupportQuery
   ```

4. Unit tests: `./gradlew testDebugUnitTest`

#### License

[GPL-2.0](LICENSE)
