# 2026-09-02 Android Camera Selector Design Document

## 1. Introduction & Background
Currently, the `MyCamera` app launches directly into `MainActivity`, opening camera `0` by default. Camera IDs and resolutions are either hardcoded or selected using basic heuristics. For Camera HAL / Framework / Vendor engineers, it is critical to:
1. Inspect available camera sensors (including physical and logical multi-cameras).
2. Query specific supported output sizes/resolutions for Preview and Image Capture streams.
3. Launch specific cameras with specific resolutions.
4. Programmatically/scriptably launch the camera with designated parameters via `adb shell am start` for test automation.
5. Support seamless UI transitions and adapt to folding/unfolding and rotating states on Foldable devices without preview stretching or session breaks.

This document describes the design for **SelectorActivity**, a new launcher activity that enables interactive selection, a fully backward-compatible update to `MainActivity` supporting both the interactive select flow and programmatic command-line invocation via ADB, and advanced foldable/rotation layout resilience.

---

## 2. Core Requirements & Use Cases

### Requirement 1: Interactive Selection (SelectorActivity)
- **Launcher Entry**: App opens `SelectorActivity` first.
- **Dynamic Enumeration**: 
  - Retrieve all camera IDs from `CameraManager`.
  - For each ID, display its orientation (`LENS_FACING`) and support level (`INFO_SUPPORTED_HARDWARE_LEVEL`).
- **Dynamic Resolution Queries**:
  - Clicking/selecting a Camera ID queries `SCALER_STREAM_CONFIGURATION_MAP` for that ID.
  - Show supported preview resolutions (`SurfaceTexture.class`).
  - Show supported capture resolutions (`ImageFormat.JPEG`).
- **Open Camera**: Pass the selected configurations to `MainActivity` via an `Intent`.

### Requirement 2: Programmatic Command-Line Launch (ADB)
- **Direct MainActivity launch**: Allow starting `MainActivity` directly via ADB, bypassing the selector screen.
- **Intent Extras Support**:
  - `camera_id` (String): e.g., `"0"`, `"1"`, `"2"`.
  - `preview_width` / `preview_height` (Int): Custom override of preview size.
  - `capture_width` / `capture_height` (Int): Custom override of picture capture size.
- **Fallbacks**: If no parameters are passed via the Intent, the app falls back to standard default camera ID `"0"` and automated layout configuration.

### Requirement 3: Foldable & Orientation Resilience
- **Hassle-Free Fold/Unfold**: Re-layout when screen size changes to avoid restarting the Camera Capture Session.
- **Preview Scaling**: Update `AutoFitTextureView` aspect ratio whenever display configuration changes.
- **Orientation Matching**: Ensure JPEG capture and UI alignment remain dynamically updated with device rotation.

---

## 3. Architecture & Data Flow

```
                      +-----------------------------+
                      |   SelectorActivity (UI)     |
                      |  - Dynamic Camera & Size    |
                      |    Dropdown / Spinners      |
                      +--------------+--------------+
                                     |
                                     |  User clicks "Open Camera"
                                     |  Intent with Extras:
                                     |    - camera_id
                                     |    - preview_width, preview_height
                                     |    - capture_width, capture_height
                                     v
+-------------------------+   Starts +-----------------------------+
| ADB Shell Command       |--------->|    MainActivity (UI)        |
| - am start -n ...       |          |  - Receives Intent Extras   |
+-------------------------+          |  - Configures UI Layout     |
                                     |  - Handles Config Change    |
                                     +--------------+--------------+
                                                    |
                                                    | passes config
                                                    v
                                     +-----------------------------+
                                     |     CameraEngine (Core)     |
                                     |  - Directs StreamManager    |
                                     |    with overrides           |
                                     +--------------+--------------+
                                                    |
                                                    v
                                     +-----------------------------+
                                     |    StreamManager (Stream)   |
                                     |  - Applies custom override  |
                                     |    sizes if present         |
                                     +-----------------------------+
```

---

## 4. UI Design & Layouts

### 4.1 `activity_selector.xml`
A clean, diagnostic/expert-friendly dashboard styled in dark theme to match the rest of the application:
- **Title**: "My Camera - Setup & Capabilities"
- **Camera ID Spinner**: Lists available IDs with helper labels (e.g. `ID: 0 (BACK / FULL)`, `ID: 1 (FRONT / LEVEL_3)`).
- **Preview Resolution Spinner**: Dropdown containing all sizes returned from `StreamConfigurationMap.getOutputSizes(SurfaceTexture::class.java)`.
- **Capture Resolution Spinner**: Dropdown containing all sizes returned from `StreamConfigurationMap.getOutputSizes(ImageFormat.JPEG)`.
- **"Open Camera" Button**: Starts the `MainActivity` with the selected configuration.

### 4.2 Dropdown/Spinner Formatting Details
Each list entry will contain clear descriptions:
- **Camera ID Selection**: `"ID %s (%s, %s)"` -> e.g., `"ID 0 (BACK, FULL)"`.
- **Resolution Selection**: `"%dx%d (%s)"` -> e.g., `"1920x1080 (16:9)"`.

---

## 5. Detailed Component Changes

### 5.1 `AndroidManifest.xml`
- Change Launcher Category: Move `android.intent.category.LAUNCHER` and `android.intent.action.MAIN` from `MainActivity` to `SelectorActivity`.
- Keep `MainActivity` exported with `android:exported="true"` so that the `am start` command from ADB can directly launch it from host shell.
- Add configuration changes handling to `MainActivity`:
  ```xml
  android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"
  ```

### 5.2 `SelectorActivity.kt` (New)
- Dynamically queries `CameraManager`:
  ```kotlin
  val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
  val cameraIds = cameraManager.cameraIdList
  ```
- Exposes dropdown selection bindings for Camera ID, Preview Size, and Capture Size.
- Performs runtime permissions checks (Camera permission) before query or when opening camera.
- Passes choice to `MainActivity` via intent extras:
  - `"camera_id"`
  - `"preview_width"`, `"preview_height"`
  - `"capture_width"`, `"capture_height"`

### 5.3 `StreamManager.kt`
- Introduce override parameters for preview and capture sizes:
  ```kotlin
  private var overridePreviewSize: Size? = null
  private var overrideCaptureSize: Size? = null

  fun setOverrideSizes(preview: Size?, capture: Size?) {
      this.overridePreviewSize = preview
      this.overrideCaptureSize = capture
  }
  ```
- In `selectOptimalSizes(characteristics: CameraCharacteristics, ratio: Double)`:
  - If `overridePreviewSize` or `overrideCaptureSize` are supplied, use them instead of executing `findOptimalSize(...)`.
  - Ensure fallback logic if only some parameters are set.

### 5.4 `CameraEngine.kt`
- Extend `openCamera` to accept optional override sizes:
  ```kotlin
  fun openCamera(cameraId: String, overridePreviewSize: Size? = null, overrideCaptureSize: Size? = null) {
      ...
      streamManager.setOverrideSizes(overridePreviewSize, overrideCaptureSize)
      streamManager.selectOptimalSizes(characteristics, 4.0/3.0)
      ...
  }
  ```

### 5.5 `MainActivity.kt`
- Extract extras from incoming `Intent`:
  ```kotlin
  val intentCameraId = intent.getStringExtra("camera_id")
  val pWidth = intent.getIntExtra("preview_width", -1)
  val pHeight = intent.getIntExtra("preview_height", -1)
  val cWidth = intent.getIntExtra("capture_width", -1)
  val cHeight = intent.getIntExtra("capture_height", -1)
  ```
- If custom parameters are present:
  - `currentCameraId` becomes `intentCameraId`.
  - Pass the custom sizes to `cameraEngine.openCamera(...)`.
  - Update top bar UI to display the exact selected resolution (e.g., `"1920x1080 (Override)"`).
- Implement dynamic configuration changes to recompute `AutoFitTextureView` aspect ratio when the foldable screen states change:
  ```kotlin
  override fun onConfigurationChanged(newConfig: Configuration) {
      super.onConfigurationChanged(newConfig)
      val previewSize = cameraEngine.streamManager.getPreviewSize()
      if (previewSize != null) {
          // Adjust AutoFitTextureView ratio without restarting the session
          textureView.setAspectRatio(previewSize.width, previewSize.height)
      }
  }
  ```

---

## 6. Verification and Test Strategy
Verification will cover both user scenarios and automated test scripts:
1. **Interactive Manual Test**: Run the app, select various Camera IDs, verify the resolution dropdowns update dynamically to reflect that specific camera sensor's capabilities, choose a size, click "Open Camera", and verify that the preview displays correctly and captures images at the designated size.
2. **Foldable Test**: fold/unfold during a live preview session. Verify the preview does not get distorted or stretched, and verify that the layout scales properly.
3. **Command Line / Script Test**:
   - Close the app.
   - Run: `adb shell am start -n com.mingjw.camera/.MainActivity --es camera_id "0" --ei preview_width 1280 --ei preview_height 720`
   - Verify that the app launches directly to `MainActivity` with Camera 0 using `1280x720` resolution.
