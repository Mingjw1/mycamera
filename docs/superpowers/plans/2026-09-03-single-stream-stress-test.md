# Single Stream YUV / RAW Stress Test Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement a single-stream only (YUV or RAW, no SurfaceTexture/TextureView preview) Camera2 pipeline in the App, allowing full stress-test replication of MTK Camera 5 (176x144 YCBCR_P010) and Camera 6 (4096x3072 RAW16) fast switching and streaming without preview overhead.

**Architecture:**
- **Core Stream Control**: Extend `StreamManager` to support dynamic format overrides (`setOverrideStreamFormat`) and update `setupImageReader` to accept custom format IDs.
- **Bypass Preview pipeline**: In `MainActivity.onCameraOpened`, intercept `overrideStreamCombo` values of `5`, `6`, and `7`, bypass `TextureView` creation, configure a single `ImageReader` stream of the requested format/resolution, and start repeating capture requests targeted solely at that surface.
- **Verification**: Update JVM Unit tests to verify StreamManager format overrides, and update stress-test command line shell scripts.

**Tech Stack:**
- Kotlin, Android Camera2 SDK, JUnit 4
- ADB Shell Automation

## Global Constraints
- **compileSdk / minSdk**: 36 / 36
- **Package Namespace**: `com.mingjw.camera`
- **Supported Formats**: 
  - `ImageFormat.RAW_SENSOR` (0x20 / 32)
  - `ImageFormat.YUV_420_888` (0x23 / 35)
  - `ImageFormat.YCBCR_P010` (0x36 / 54)

---

### Task 1: Extend StreamManager and Update Unit Tests

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamManager.kt`
- Modify: `app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt`

**Interfaces:**
- Consumes: None
- Produces:
  - `StreamManager.setOverrideStreamFormat(format: Int)`
  - `StreamManager.getOverrideStreamFormat(): Int`
  - `StreamManager.setupImageReader(handler: Handler, format: Int, listener: ImageReader.OnImageAvailableListener): Surface`

- [ ] **Step 1: Write the failing unit test in StreamManagerTest.kt**
  Add a test to verify format overrides inside `app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt`:
  ```kotlin
  @Test
  fun testOverrideStreamFormat() {
      val manager = StreamManager(null as android.content.Context?)
      val targetFormat = 35 // ImageFormat.YUV_420_888
      manager.setOverrideStreamFormat(targetFormat)
      org.junit.Assert.assertEquals(targetFormat, manager.getOverrideStreamFormat())
  }
  ```

- [ ] **Step 2: Run unit tests to confirm failure**
  Run: `./gradlew testDebugUnitTest --tests "com.mingjw.camera.core.StreamManagerTest"`
  Expected: FAIL (or compilation failure due to missing `setOverrideStreamFormat` and `getOverrideStreamFormat`)

- [ ] **Step 3: Implement stream format override in StreamManager.kt**
  Modify `StreamManager.kt` to define `overrideStreamFormat` (defaulting to `ImageFormat.JPEG`) and adapt resolution selection based on format if sizes aren't overridden:
  ```kotlin
  // Add this field inside StreamManager
  private var overrideStreamFormat: Int = ImageFormat.JPEG

  fun setOverrideStreamFormat(format: Int) {
      this.overrideStreamFormat = format
  }

  fun getOverrideStreamFormat(): Int {
      return this.overrideStreamFormat
  }
  ```
  Modify `selectOptimalSizes` to query supported resolutions for the overridden format instead of always querying `ImageFormat.JPEG`:
  ```kotlin
  // In StreamManager.kt inside selectOptimalSizes:
  // 2. Capture (JPEG or customized format)
  if (overrideCaptureSize != null) {
      captureSize = overrideCaptureSize
  } else {
      val formatToQuery = overrideStreamFormat
      val captureSizes = map.getOutputSizes(formatToQuery) ?: map.getOutputSizes(ImageFormat.JPEG)
      captureSize = findOptimalSize(captureSizes, ratio, 4032)
  }
  ```
  Update `setupImageReader` signature and implementation to use custom format:
  ```kotlin
  fun setupImageReader(handler: Handler, format: Int = ImageFormat.JPEG, listener: ImageReader.OnImageAvailableListener): Surface {
      if (imageReader == null) {
          val size = captureSize ?: Size(1920, 1080)
          imageReader = ImageReader.newInstance(size.width, size.height, format, 2)
          currentSurface = imageReader!!.surface
      }
      imageReader?.setOnImageAvailableListener(listener, handler)
      return currentSurface!!
  }
  ```

- [ ] **Step 4: Run unit tests to confirm compilation and passes**
  Run: `./gradlew testDebugUnitTest --tests "com.mingjw.camera.core.StreamManagerTest"`
  Expected: PASS

---

### Task 2: Implement Single Stream No-Preview support in MainActivity

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Interfaces:**
- Consumes: `StreamManager.setOverrideStreamFormat`, `StreamManager.setupImageReader`

- [ ] **Step 1: Intercept single-stream combos in `onCameraOpened`**
  Modify `onCameraOpened` in `MainActivity.kt` to check if `overrideStreamCombo` is `5` (RAW), `6` (YUV_420_888), or `7` (YCBCR_P010). If so, construct ONLY the ImageReader surface, and invoke `cameraEngine.startPreview` with it as the primary surface (bypassing TextureView).

  ```kotlin
  // Insert at the VERY START of MainActivity.onCameraOpened():
  if (overrideStreamCombo == 5 || overrideStreamCombo == 6 || overrideStreamCombo == 7) {
      val format = when (overrideStreamCombo) {
          5 -> android.graphics.ImageFormat.RAW_SENSOR
          6 -> android.graphics.ImageFormat.YUV_420_888
          7 -> 0x36 // ImageFormat.YCBCR_P010
          else -> android.graphics.ImageFormat.YUV_420_888
      }
      Log.d("MainActivity", "onCameraOpened: Configuring SINGLE stream no-preview, format = $format")
      
      // Override StreamFormat and recompute optimal captureSize for this specific camera characteristics
      cameraEngine.streamManager.setOverrideStreamFormat(format)
      cameraEngine.streamManager.selectOptimalSizes(characteristics, 4.0/3.0)
      
      val captureSize = cameraEngine.streamManager.getCaptureSize() ?: Size(1920, 1080)
      runOnUiThread {
          txtResInfo.text = "Single Stream: ${captureSize.width}x${captureSize.height} | Format: $format"
      }
      
      // Setup ImageReader with custom format
      val singleStreamSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!, format) { reader ->
          val image = reader.acquireLatestImage()
          if (image != null) {
              Log.d("MainActivity", "SingleStream Frame: Format=${image.format}, Size=${image.width}x${image.height}, timestamp=${image.timestamp}")
              image.close() // CRITICAL: Release Buffer immediately to prevent HAL stalling
          }
      }
      
      // Start capture targeting ONLY this ImageReader surface
      cameraEngine.startPreview(singleStreamSurface, emptyList(), isVideo = false)
      return // Short circuit - Bypass texture layout & second preview surface setup
  }
  ```

- [ ] **Step 2: Compile and Build App**
  Run: `./gradlew assembleDebug`
  Expected: SUCCESSFUL BUILD

---

### Task 3: Create Single Stream Fast Stress Test Scripts

**Files:**
- Create: `stress_test_single_stream.bat`
- Create: `stress_test_single_stream.sh`

- [ ] **Step 1: Write Windows single-stream stress test script**
  Create `stress_test_single_stream.bat` in project root:
  ```bat
  @echo off
  :: Android Camera 5 & 6 Single Stream Stress Test Script (Windows)
  title Camera 5 & 6 Single Stream Stress Test

  :: -------------------------------------------------------------
  :: ADVANCED CONFIGURATION
  :: -------------------------------------------------------------
  :: Delay in milliseconds between switches (e.g. 200 = 0.2s)
  set /a DELAY_MS=200

  :: Synchronous Switch:
  :: true  = Wait for old Camera.onClosed (flush done) before opening next
  :: false = Immediate open (intense async flush/configure race condition)
  set SYNC_SWITCH=false
  :: -------------------------------------------------------------

  set /a COUNT=0

  echo ==========================================================
  echo   Android Camera 5 ^& 6 Single Stream (YUV/RAW) Stress Test
  echo   Delay        : %DELAY_MS% milliseconds
  echo   Sync Switch  : %SYNC_SWITCH% (true=Sync, false=Async Race)
  echo ==========================================================

  :loop
  set /a COUNT+=1
  echo.
  echo ==========================================================
  echo   STRESS TEST CYCLE #%COUNT%  (Timestamp: %TIME%)
  echo ==========================================================

  :: Camera 5 (Targeting 176x144 YCBCR_P010, combo = 7)
  echo [%TIME%] --^> [STEP 1] Switching to Camera 5 (176x144 YCBCR_P010, No Preview)...
  adb shell am start -n com.mingjw.camera/.MainActivity ^
    --es camera_id "5" ^
    --ei preview_width 176 ^
    --ei preview_height 144 ^
    --ei capture_width 176 ^
    --ei capture_height 144 ^
    --ei stream_combo 7 ^
    --ez sync_switch %SYNC_SWITCH% >nul

  powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

  :: Camera 6 (Targeting 4096x3072 RAW16, combo = 5)
  echo [%TIME%] --^> [STEP 2] Switching to Camera 6 (4096x3072 RAW_SENSOR, No Preview)...
  adb shell am start -n com.mingjw.camera/.MainActivity ^
    --es camera_id "6" ^
    --ei preview_width 4096 ^
    --ei preview_height 3072 ^
    --ei capture_width 4096 ^
    --ei capture_height 3072 ^
    --ei stream_combo 5 ^
    --ez sync_switch %SYNC_SWITCH% >nul

  powershell -NoProfile -Command "Start-Sleep -Milliseconds %DELAY_MS%"

  goto loop
  ```

- [ ] **Step 2: Write Unix/macOS single-stream stress test script**
  Create `stress_test_single_stream.sh` in project root:
  ```bash
  #!/usr/bin/env bash
  # Android Camera 5 & 6 Single Stream Stress Test Script (Unix/macOS)
  
  DELAY=${1:-0.2}        # Delay in seconds (supports float, e.g. 0.2)
  SYNC_SWITCH=${2:-false} # true = sync, false = async race

  echo "=========================================================="
  echo "  Android Camera 5 & 6 Single Stream (YUV/RAW) Stress Test"
  echo "  Delay        : ${DELAY} seconds"
  echo "  Sync Switch  : ${SYNC_SWITCH}"
  echo "=========================================================="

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
  ```
  And make it executable: `chmod +x stress_test_single_stream.sh`
