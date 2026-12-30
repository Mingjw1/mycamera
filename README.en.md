# MyCamera

[中文](README.md)

#### Description

A professional Camera2-based debugging and validation camera app, built as an **in-depth analysis tool for Camera HAL / Framework / Vendor** development, independent of the system camera.
It opens sessions with arbitrary ITS/VTS-style stream combinations (format, size, consumer, stream use case, 10-bit HDR) together with FPS, stabilization, and dynamic-range settings, to rapidly verify HAL and driver support for various feature combinations.

It also provides full camera pipelines including daily photo/video capture, HDR recording, zoom, physical multi-camera inspection, and concurrent dual-camera streaming.

#### Key Features

- **Feature Combo Selector** (`SelectorActivity`): Enumerates available stream combinations per camera, queries real-time Camera2 Session support verdicts, and remembers the last configuration for each camera.
- **Camera Studio Professional Workbench** (`CameraStudioActivity`): Manual 3A controls (AE/AF/AWB), RAW capture coordination, high frame-rate video streaming, and real-time metering.
- **Dual Camera Concurrent Mode** (`DualCameraActivity`):
  - Simultaneous multi-camera streaming with real-time preview (Split-screen and Picture-in-Picture modes).
  - Zero-reopen seamless camera viewport swapping (Exchange Viewport).
  - One-click composite photo capture for PiP and Split modes.
- **Physical Multi-Camera Inspector** (`PhysicalMultiCameraActivity`): Enumerates logical and hidden physical camera units, integrated with AUX Camera whitelist management and permission verification.
- **Reliability & Stress Lab** (`StressLabActivity`): In-app rapid session switching stress tests and in-flight flush tests, generating standalone offline HTML diagnostics reports directly on device.
- **Multi-Stream Session Support**: PRIVATE / JPEG / JPEG_R (Ultra HDR) / YUV / RAW / P010, with TextureView / SurfaceView / MediaRecorder / MediaCodec / ImageReader consumers.
- **HDR Recording & Color Management**: HLG10 / HDR10 / Dolby Vision; the video encoder dynamically matches the camera stream profile (HEVC Main10, etc.), and the preview window automatically adapts to HDR Color Mode.

#### Software Architecture

```
app/src/main/java/com/mingjw/camera/
├── SelectorActivity.kt              # Launcher: Feature Combo selector
├── CameraStudioActivity.kt          # Studio workbench: manual 3A, RAW capture
├── DualCameraActivity.kt            # Dual camera: PiP, Split, viewport exchange
├── PhysicalMultiCameraActivity.kt   # Physical multi-camera inspector & AUX whitelist
├── StressLabActivity.kt             # In-app reliability & stress lab
├── MainActivity.kt                  # Standard preview / capture UI
├── algo/AlgorithmAdapter.kt         # Algorithm extension hook
└── core/
    ├── CameraEngine.kt              # Core CameraDevice / CaptureSession pipeline
    ├── StreamConfigurator.kt        # Dynamic surface creation & session setup
    ├── concurrent/                  # Dual-camera controller & image stitcher
    ├── physical/                    # Physical camera discovery & AUX manager
    ├── stress/                      # Stress test runner & report manager
    └── combo/                       # Combo parsing, support query, encoder policy
```

#### Build & Installation

Prerequisites:
- JDK 21 (configured as Gradle Daemon JVM)
- Android SDK Platform 35, Build Tools 35.0.0
- `minSdk = 26` (Android 8.0+ devices), `targetSdk = 35`, `compileSdk = 35`

**1. Local Debug Build**:
```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**2. Local Signed Release Build**:
```bash
# Set signing environment variables and build
export KEYSTORE_PATH="/path/to/your/release.jks"
export KEYSTORE_PASSWORD="your_password"
export KEY_ALIAS="your_alias"
export KEY_PASSWORD="your_password"

./gradlew assembleRelease
```

**3. Gitee Go Automated CI Pipeline**:
Integrated with Gitee Go CI (`.workflow/`), pushing to the `master` branch automatically runs unit tests and compiles a signed Release APK, downloadable directly from the pipeline artifacts.

#### Unit Tests

```bash
./gradlew testReleaseUnitTest
```

#### License

[GPL-2.0](LICENSE)
