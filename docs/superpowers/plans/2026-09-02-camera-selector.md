# Camera Selector & Foldable Adaptability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement a launcher selection screen (`SelectorActivity`) allowing users to dynamically query `media.camera` capabilities (camera IDs and resolutions), select their configuration, launch `MainActivity` with those overrides (supporting both UI navigation and ADB automation), and gracefully adapt to folding/rotation events on foldable devices.

**Architecture:**
- **Selector Phase**: `SelectorActivity` acts as the new launcher. It uses `CameraManager` to query all cameras, camera capabilities, and supported Stream dimensions (JPEG & SurfaceTexture), displaying them in spinners.
- **Integration Phase**: Selected values are passed to `MainActivity` via Intent Extras (`camera_id`, `preview_width`, `preview_height`, `capture_width`, `capture_height`).
- **Core Engine Override**: `CameraEngine` & `StreamManager` are refactored to intercept these overrides, bypassing the automatic best-match selection logic.
- **Foldable Adaptability**: `MainActivity` is configured with `configChanges` to intercept orientation/screenSize changes, resizing the `AutoFitTextureView` aspect ratio dynamically without tearing down the camera session.

**Tech Stack:**
- Kotlin, Android SDK 36 (Android 16)
- Android Camera2 API (`CameraManager`, `CameraCharacteristics`)
- Android View-based XML UI

## Global Constraints
- **compileSdk / minSdk**: 36 / 36
- **Package Namespace**: `com.mingjw.camera`
- **Theme**: `Theme.MyApplication` (MaterialComponents DayNight NoActionBar)
- **Exported Activities**: `MainActivity` must remain `android:exported="true"` for ADB shell am start automation.

---

### Task 1: Update StreamManager and CameraEngine to Support Overrides

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamManager.kt`
- Modify: `app/src/main/java/com/mingjw/camera/core/CameraEngine.kt`
- Create: `app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt`

**Interfaces:**
- Consumes: None
- Produces: 
  - `StreamManager.setOverrideSizes(preview: Size?, capture: Size?, video: Size?)`
  - `CameraEngine.openCamera(cameraId: String, overridePreviewSize: Size?, overrideCaptureSize: Size?)`

- [ ] **Step 1: Write the failing unit test**
  Create `app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt` to verify that setting override sizes bypasses standard dynamic optimal size calculations.
  ```kotlin
  package com.mingjw.camera.core

  import android.util.Size
  import org.junit.Assert.assertEquals
  import org.junit.Test

  class StreamManagerTest {
      @Test
      fun testOverrideSizesApplied() {
          // Note: Since StreamManager takes a Context in its constructor,
          // we mock or pass a stub context, or design StreamManager to allow stubbing if Context is unused.
          // Since StreamManager only uses Context for MediaRecorder inside release(), we can pass a mocked/null context.
          // Let's test if override size is correctly returned instead of optimal calculation.
          val manager = StreamManager(null as android.content.Context?)
          val customPreview = Size(1280, 720)
          val customCapture = Size(2048, 1536)
          manager.setOverrideSizes(customPreview, customCapture, null)
          
          // Test direct manual overrides check
          assertEquals(customPreview, manager.getOverridePreviewSize())
          assertEquals(customCapture, manager.getOverrideCaptureSize())
      }
  }
  ```

- [ ] **Step 2: Run unit tests to confirm compilation / failure**
  Run: `./gradlew testDebugUnitTest --tests "com.mingjw.camera.core.StreamManagerTest"`
  Expected: FAIL (or compilation failure because `setOverrideSizes`, `getOverridePreviewSize`, `getOverrideCaptureSize` do not exist yet)

- [ ] **Step 3: Implement minimal code in StreamManager.kt**
  Add overrides fields and getter/setters in `StreamManager.kt`, and update `selectOptimalSizes`.
  ```kotlin
  // Add these fields inside StreamManager class:
  private var overridePreviewSize: Size? = null
  private var overrideCaptureSize: Size? = null
  private var overrideVideoSize: Size? = null

  fun setOverrideSizes(preview: Size?, capture: Size?, video: Size?) {
      this.overridePreviewSize = preview
      this.overrideCaptureSize = capture
      this.overrideVideoSize = video
  }

  fun getOverridePreviewSize() = overridePreviewSize
  fun getOverrideCaptureSize() = overrideCaptureSize
  ```
  And modify the `selectOptimalSizes` method to check for overrides:
  ```kotlin
  fun selectOptimalSizes(characteristics: CameraCharacteristics, ratio: Double) {
      val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
      
      // 1. Preview (SurfaceTexture)
      if (overridePreviewSize != null) {
          previewSize = overridePreviewSize
      } else {
          val previewSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
          previewSize = findOptimalSize(previewSizes, ratio, 1920) // Limit to 1080p for preview
      }
      
      // 2. Capture (JPEG)
      if (overrideCaptureSize != null) {
          captureSize = overrideCaptureSize
      } else {
          val captureSizes = map.getOutputSizes(ImageFormat.JPEG)
          captureSize = findOptimalSize(captureSizes, ratio, 4032) // Typical 12MP
      }

      // 3. Video (MediaRecorder)
      if (overrideVideoSize != null) {
          videoSize = overrideVideoSize
      } else {
          val videoSizes = map.getOutputSizes(MediaRecorder::class.java) ?: map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
          videoSize = findOptimalSize(videoSizes, ratio, 3840) // Target 4K
      }
  }
  ```

- [ ] **Step 4: Update CameraEngine.kt openCamera interface**
  Update the signature of `openCamera` in `CameraEngine.kt` to pass down overrides to `StreamManager`.
  ```kotlin
  fun openCamera(
      cameraId: String, 
      overridePreviewSize: Size? = null, 
      overrideCaptureSize: Size? = null
  ) {
      try {
          val characteristics = cameraManager.getCameraCharacteristics(cameraId)
          zoomController.updateCamera(characteristics)
          
          // Apply overrides before selecting optimal sizes
          streamManager.setOverrideSizes(overridePreviewSize, overrideCaptureSize, null)
          streamManager.selectOptimalSizes(characteristics, 4.0/3.0) // Default 4:3 ratio
          
          cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
              override fun onOpened(camera: CameraDevice) {
                  cameraDevice = camera
                  listener?.onCameraOpened(characteristics)
              }
              override fun onDisconnected(camera: CameraDevice) {
                  closeCamera()
                  listener?.onCameraClosed()
              }
              override fun onError(camera: CameraDevice, error: Int) {
                  closeCamera()
                  listener?.onError(error)
              }
          }, backgroundHandler)
      } catch (e: Exception) {
          Log.e("CameraEngine", "Failed to open camera", e)
      }
  }
  ```

- [ ] **Step 5: Run unit tests to verify they pass**
  Run: `./gradlew testDebugUnitTest --tests "com.mingjw.camera.core.StreamManagerTest"`
  Expected: PASS

- [ ] **Step 6: Commit changes**
  ```bash
  git add app/src/main/java/com/mingjw/camera/core/StreamManager.kt app/src/main/java/com/mingjw/camera/core/CameraEngine.kt app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt
  git commit -m "feat: add resolution overrides support to StreamManager and CameraEngine"
  ```

---

### Task 2: Create Layout and Update AndroidManifest for SelectorActivity

**Files:**
- Create: `app/src/main/res/layout/activity_selector.xml`
- Modify: `app/src/main/AndroidManifest.xml`

**Interfaces:**
- Consumes: None
- Produces: UI Layout resource `@layout/activity_selector`

- [ ] **Step 1: Create Selector layout xml file**
  Create `app/src/main/res/layout/activity_selector.xml` with an expert dark dashboard interface:
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
      xmlns:app="http://schemas.android.com/apk/res-auto"
      android:layout_width="match_parent"
      android:layout_height="match_parent"
      android:background="#121212"
      android:fillViewport="true">

      <androidx.constraintlayout.widget.ConstraintLayout
          android:layout_width="match_parent"
          android:layout_height="wrap_content"
          android:padding="24dp">

          <TextView
              android:id="@+id/txt_selector_title"
              android:layout_width="0dp"
              android:layout_height="wrap_content"
              android:text="My Camera\nCapabilities &amp; Setup"
              android:textColor="#FFFFFF"
              android:textSize="26sp"
              android:textStyle="bold"
              android:layout_marginTop="16dp"
              app:layout_constraintTop_toTopOf="parent"
              app:layout_constraintStart_toStartOf="parent"
              app:layout_constraintEnd_toEndOf="parent" />

          <TextView
              android:id="@+id/lbl_camera_id"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:text="Select Camera ID (Sensor)"
              android:textColor="#FFCC00"
              android:textSize="14sp"
              android:textStyle="bold"
              android:layout_marginTop="28dp"
              app:layout_constraintTop_toBottomOf="@id/txt_selector_title"
              app:layout_constraintStart_toStartOf="parent" />

          <Spinner
              android:id="@+id/spinner_camera_id"
              android:layout_width="0dp"
              android:layout_height="48dp"
              android:backgroundTint="#FFFFFF"
              android:layout_marginTop="8dp"
              app:layout_constraintTop_toBottomOf="@id/lbl_camera_id"
              app:layout_constraintStart_toStartOf="parent"
              app:layout_constraintEnd_toEndOf="parent" />

          <TextView
              android:id="@+id/lbl_preview_res"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:text="Select Preview Resolution"
              android:textColor="#FFCC00"
              android:textSize="14sp"
              android:textStyle="bold"
              android:layout_marginTop="20dp"
              app:layout_constraintTop_toBottomOf="@id/spinner_camera_id"
              app:layout_constraintStart_toStartOf="parent" />

          <Spinner
              android:id="@+id/spinner_preview_res"
              android:layout_width="0dp"
              android:layout_height="48dp"
              android:backgroundTint="#FFFFFF"
              android:layout_marginTop="8dp"
              app:layout_constraintTop_toBottomOf="@id/lbl_preview_res"
              app:layout_constraintStart_toStartOf="parent"
              app:layout_constraintEnd_toEndOf="parent" />

          <TextView
              android:id="@+id/lbl_capture_res"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:text="Select Capture Resolution (JPEG)"
              android:textColor="#FFCC00"
              android:textSize="14sp"
              android:textStyle="bold"
              android:layout_marginTop="20dp"
              app:layout_constraintTop_toBottomOf="@id/spinner_preview_res"
              app:layout_constraintStart_toStartOf="parent" />

          <Spinner
              android:id="@+id/spinner_capture_res"
              android:layout_width="0dp"
              android:layout_height="48dp"
              android:backgroundTint="#FFFFFF"
              android:layout_marginTop="8dp"
              app:layout_constraintTop_toBottomOf="@id/lbl_capture_res"
              app:layout_constraintStart_toStartOf="parent"
              app:layout_constraintEnd_toEndOf="parent" />

          <Button
              android:id="@+id/btn_open_camera"
              android:layout_width="0dp"
              android:layout_height="56dp"
              android:text="OPEN SELECTED CAMERA"
              android:textColor="#000000"
              android:backgroundTint="#FFCC00"
              android:textStyle="bold"
              android:textSize="16sp"
              android:layout_marginTop="40dp"
              android:layout_marginBottom="24dp"
              app:layout_constraintTop_toBottomOf="@id/spinner_capture_res"
              app:layout_constraintBottom_toBottomOf="parent"
              app:layout_constraintStart_toStartOf="parent"
              app:layout_constraintEnd_toEndOf="parent" />

      </androidx.constraintlayout.widget.ConstraintLayout>
  </ScrollView>
  ```

- [ ] **Step 2: Update AndroidManifest.xml**
  Change the launcher activity to `com.mingjw.camera.SelectorActivity`. Keep `MainActivity` exported with `android:exported="true"` for ADB direct launches. Also, add `configChanges="orientation|screenSize|screenLayout|smallestScreenSize"` to `MainActivity` to support foldable and rotation adaptivity smoothly.
  ```xml
  <!-- inside <application> -->
  <activity
      android:name=".SelectorActivity"
      android:exported="true">
      <intent-filter>
          <action android:name="android.intent.action.MAIN" />
          <category android:name="android.intent.category.LAUNCHER" />
      </intent-filter>
  </activity>

  <activity
      android:name=".MainActivity"
      android:exported="true"
      android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"
      android:label="Camera View" />
  ```

- [ ] **Step 3: Commit changes**
  ```bash
  git add app/src/main/res/layout/activity_selector.xml app/src/main/AndroidManifest.xml
  git commit -m "style: add activity_selector layout and update android manifest for SelectorActivity"
  ```

---

### Task 3: Implement SelectorActivity

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/SelectorActivity.kt`

**Interfaces:**
- Consumes: System `CameraManager`
- Produces: Starts `MainActivity` with `Intent` extras

- [ ] **Step 1: Write SelectorActivity.kt skeleton**
  Create `app/src/main/java/com/mingjw/camera/SelectorActivity.kt` with runtime permission handling, dynamic Camera ID querying, lens facing detection, hardware support level lookup, and resolution list population.
  ```kotlin
  package com.mingjw.camera

  import android.Manifest
  import android.content.Context
  import android.content.Intent
  import android.content.pm.PackageManager
  import android.graphics.ImageFormat
  import android.graphics.SurfaceTexture
  import android.hardware.camera2.CameraCharacteristics
  import android.hardware.camera2.CameraManager
  import android.os.Bundle
  import android.util.Size
  import android.view.View
  import android.widget.AdapterView
  import android.widget.ArrayAdapter
  import android.widget.Button
  import android.widget.Spinner
  import android.widget.Toast
  import androidx.appcompat.app.AppCompatActivity
  import androidx.core.app.ActivityCompat
  import androidx.core.content.ContextCompat

  class SelectorActivity : AppCompatActivity() {

      private lateinit var spinnerCameraId: Spinner
      private lateinit var spinnerPreviewRes: Spinner
      private lateinit var spinnerCaptureRes: Spinner
      private lateinit var btnOpenCamera: Button

      private lateinit var cameraManager: CameraManager
      private val cameraPermissionCode = 200

      override fun onCreate(savedInstanceState: Bundle?) {
          super.onCreate(savedInstanceState)
          setContentView(R.layout.activity_selector)

          spinnerCameraId = findViewById(R.id.spinner_camera_id)
          spinnerPreviewRes = findViewById(R.id.spinner_preview_res)
          spinnerCaptureRes = findViewById(R.id.spinner_capture_res)
          btnOpenCamera = findViewById(R.id.btn_open_camera)

          cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

          if (checkPermission()) {
              setupCameraSelector()
          } else {
              requestPermission()
          }

          btnOpenCamera.setOnClickListener {
              openCameraSession()
          }
      }

      private fun checkPermission(): Boolean {
          return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
      }

      private fun requestPermission() {
          ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), cameraPermissionCode)
      }

      override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
          super.onRequestPermissionsResult(requestCode, permissions, grantResults)
          if (requestCode == cameraPermissionCode && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
              setupCameraSelector()
          } else {
              Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
          }
      }

      private fun setupCameraSelector() {
          try {
              val ids = cameraManager.cameraIdList
              val idDisplayList = mutableListOf<String>()
              val idRealList = mutableListOf<String>()

              for (id in ids) {
                  val chars = cameraManager.getCameraCharacteristics(id)
                  val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                      CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                      CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                      CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                      else -> "UNKNOWN"
                  }
                  val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                      CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                      else -> "UNKNOWN"
                  }
                  idDisplayList.add("ID: $id ($facing, $hwLevel)")
                  idRealList.add(id)
              }

              val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, idDisplayList)
              adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
              spinnerCameraId.adapter = adapter

              spinnerCameraId.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                  override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                      val selectedId = idRealList[position]
                      updateResolutions(selectedId)
                  }
                  override fun onNothingSelected(parent: AdapterView<*>?) {}
              }

          } catch (e: Exception) {
              Toast.makeText(this, "Failed to load cameras: ${e.message}", Toast.LENGTH_LONG).show()
          }
      }

      private fun updateResolutions(cameraId: String) {
          try {
              val chars = cameraManager.getCameraCharacteristics(cameraId)
              val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

              // Preview Resolutions (SurfaceTexture)
              val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.sortedByDescending { it.width * it.height } ?: emptyList()
              val previewDisplayList = previewSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

              val previewAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, previewDisplayList)
              previewAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
              spinnerPreviewRes.adapter = previewAdapter

              // Capture Resolutions (ImageFormat.JPEG)
              val captureSizes = map.getOutputSizes(ImageFormat.JPEG)?.sortedByDescending { it.width * it.height } ?: emptyList()
              val captureDisplayList = captureSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

              val captureAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, captureDisplayList)
              captureAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
              spinnerCaptureRes.adapter = captureAdapter

          } catch (e: Exception) {
              Toast.makeText(this, "Failed to load resolutions: ${e.message}", Toast.LENGTH_LONG).show()
          }
      }

      private fun getRatioString(size: Size): String {
          val ratio = size.width.toDouble() / size.height.toDouble()
          return when {
              Math.abs(ratio - 1.7777777777777777) < 0.1 -> "16:9"
              Math.abs(ratio - 1.3333333333333333) < 0.1 -> "4:3"
              Math.abs(ratio - 1.0) < 0.1 -> "1:1"
              else -> String.format("%.2f:1", ratio)
          }
      }

      private fun openCameraSession() {
          val position = spinnerCameraId.selectedItemPosition
          if (position < 0) return

          val ids = cameraManager.cameraIdList
          val selectedId = ids[position]

          // Extract selected dimensions
          val previewStr = spinnerPreviewRes.selectedItem?.toString()?.split(" ")?.get(0) ?: "1920x1080"
          val captureStr = spinnerCaptureRes.selectedItem?.toString()?.split(" ")?.get(0) ?: "1920x1080"

          val pSize = previewStr.split("x")
          val cSize = captureStr.split("x")

          val intent = Intent(this, MainActivity::class.java).apply {
              putExtra("camera_id", selectedId)
              putExtra("preview_width", pSize[0].toInt())
              putExtra("preview_height", pSize[1].toInt())
              putExtra("capture_width", cSize[0].toInt())
              putExtra("capture_height", cSize[1].toInt())
          }
          startActivity(intent)
      }
  }
  ```

- [ ] **Step 2: Compile the app to ensure SelectorActivity compiles perfectly**
  Run: `./gradlew assembleDebug`
  Expected: BUILD SUCCESSFUL (verifies all XML resources, package namespaces, and Kotlin classes compile)

- [ ] **Step 3: Commit changes**
  ```bash
  git add app/src/main/java/com/mingjw/camera/SelectorActivity.kt
  git commit -m "feat: implement SelectorActivity for dynamic camera and resolution setup"
  ```

---

### Task 4: Integrate Overrides & Foldable Resilience in MainActivity

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Interfaces:**
- Consumes: Intent Extras (`camera_id`, `preview_width`, `preview_height`, `capture_width`, `capture_height`)
- Produces: Display layout updates and onConfigurationChanged behavior

- [ ] **Step 1: Parse intent overrides in MainActivity.kt**
  In `MainActivity.kt`, edit `onCreate` and `onResume` to read parameters. If parameters are absent, fall back to `"0"`.
  Find `currentCameraId` declaration in `MainActivity.kt`. We will update it.
  Also, pass overrides when calling `cameraEngine.openCamera`.
  Let's define a method to read parameters from `intent` safely:
  ```kotlin
  // Add as properties in MainActivity
  private var overridePreviewSize: Size? = null
  private var overrideCaptureSize: Size? = null
  ```
  And implement reading of parameters in `onCreate` or before starting camera:
  ```kotlin
  private fun readIntentParams() {
      val intentCameraId = intent.getStringExtra("camera_id")
      if (intentCameraId != null) {
          currentCameraId = intentCameraId
          val pWidth = intent.getIntExtra("preview_width", -1)
          val pHeight = intent.getIntExtra("preview_height", -1)
          val cWidth = intent.getIntExtra("capture_width", -1)
          val cHeight = intent.getIntExtra("capture_height", -1)
          
          if (pWidth > 0 && pHeight > 0) {
              overridePreviewSize = Size(pWidth, pHeight)
          }
          if (cWidth > 0 && cHeight > 0) {
              overrideCaptureSize = Size(cWidth, cHeight)
          }
      }
  }
  ```

- [ ] **Step 2: Update MainActivity camera launch flow**
  Locate where `openCamera` is called or where the camera is set up. Let's do a quick read of `MainActivity.kt` lines 151-220 to locate `onResume`, `openCamera` calls, and session creation.
  Wait, let's first search where `openCamera` is called in `MainActivity.kt` using a grep or target read.
  We will modify `onResume` / `openCamera` in `MainActivity.kt` to call:
  ```kotlin
  cameraEngine.openCamera(currentCameraId, overridePreviewSize, overrideCaptureSize)
  ```
  Also update `txtResInfo` text directly inside `MainActivity` to show the active preview and capture resolution overrides:
  ```kotlin
  // Inside onCameraOpened callback:
  val previewSize = cameraEngine.streamManager.getPreviewSize()
  val captureSize = cameraEngine.streamManager.getCaptureSize()
  runOnUiThread {
      txtResInfo.text = "Pre: ${previewSize?.width}x${previewSize?.height} | Cap: ${captureSize?.width}x${captureSize?.height}"
      if (previewSize != null) {
          textureView.setAspectRatio(previewSize.width, previewSize.height)
      }
  }
  ```

- [ ] **Step 3: Implement dynamic foldable config change support**
  Overload `onConfigurationChanged` in `MainActivity.kt` to handle foldable folding/unfolding or orientation changes instantly by adjusting `AutoFitTextureView` layout aspect ratio:
  ```kotlin
  override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
      super.onConfigurationChanged(newConfig)
      val previewSize = cameraEngine.streamManager.getPreviewSize()
      if (previewSize != null) {
          // Adjust AutoFitTextureView ratio without restarting the session
          textureView.setAspectRatio(previewSize.width, previewSize.height)
      }
  }
  ```

- [ ] **Step 4: Verify Compilation**
  Run: `./gradlew assembleDebug`
  Expected: BUILD SUCCESSFUL

- [ ] **Step 5: Run tests on host JVM**
  Run: `./gradlew testDebugUnitTest`
  Expected: BUILD SUCCESSFUL (All unit tests pass)

- [ ] **Step 6: Commit and deliver**
  ```bash
  git add app/src/main/java/com/mingjw/camera/MainActivity.kt
  git commit -m "feat: integrate resolution overrides and foldable/orientation adaptation in MainActivity"
  ```
