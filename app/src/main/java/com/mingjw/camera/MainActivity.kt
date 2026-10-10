package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.*
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.PreviewTransform
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.ZoomMapping
import com.mingjw.camera.core.combo.toSize
import com.mingjw.camera.algo.AlgorithmAdapter
import java.util.Locale

enum class CameraMode { PHOTO, VIDEO }

class MainActivity : AppCompatActivity(), CameraEngine.EngineListener {

    // UI Components
    private lateinit var textureView: TextureView
    private lateinit var btnShutter: ImageButton
    private lateinit var imgThumbnail: ImageView
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var txtZoomValue: TextView
    private lateinit var txtZoomMin: TextView
    private lateinit var txtZoomMax: TextView
    private lateinit var txtResInfo: TextView
    private lateinit var txtRecordTime: TextView
    private lateinit var txtHalMetadata: TextView
    private lateinit var hudPanel: android.view.View
    private lateinit var txtHudCombo: TextView
    private lateinit var txtHudFps: TextView
    private lateinit var txtHudStatus: TextView

    // Decoupled Logic Managers
    private lateinit var cameraEngine: CameraEngine
    private lateinit var mediaRepo: MediaRepository
    private lateinit var recorderController: VideoRecorderController
    private lateinit var streamConfigurator: StreamConfigurator
    private val launchManager = LaunchOverrideManager()
    private val algoAdapter = AlgorithmAdapter()
    
    // State
    private var currentCameraId = "0"
    private var currentMode = CameraMode.PHOTO
    private var pendingCameraId: String? = null
    /** Buffer size of the on-screen preview stream; drives the center-crop transform. */
    private var currentPreviewSize: Size? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets(findViewById(R.id.root))

        launchManager.readFromIntent(intent)
        currentCameraId = launchManager.cameraId

        mediaRepo = MediaRepository(this)
        initViews()
        initEngine()
        setupListeners()
        algoAdapter.init()

        if (!allPermissionsGranted()) {
            ActivityCompat.requestPermissions(this, arrayOf(
                Manifest.permission.CAMERA, 
                Manifest.permission.RECORD_AUDIO, 
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ), 101)
        }
    }

    private fun initViews() {
        textureView = findViewById(R.id.texture)
        btnShutter = findViewById(R.id.btn_shutter)
        imgThumbnail = findViewById(R.id.img_thumbnail)
        modePhoto = findViewById(R.id.mode_photo)
        modeVideo = findViewById(R.id.mode_video)
        zoomSeekBar = findViewById(R.id.zoom_seekbar)
        txtZoomValue = findViewById(R.id.txt_zoom_value)
        txtZoomMin = findViewById(R.id.txt_zoom_min)
        txtZoomMax = findViewById(R.id.txt_zoom_max)
        txtResInfo = findViewById(R.id.txt_resolution_info)
        txtRecordTime = findViewById(R.id.txt_record_time)
        txtHalMetadata = findViewById(R.id.txt_hal_metadata)
        hudPanel = findViewById(R.id.hud_panel)
        txtHudCombo = findViewById(R.id.txt_hud_combo)
        txtHudFps = findViewById(R.id.txt_hud_fps)
        txtHudStatus = findViewById(R.id.txt_hud_status)
        // Placeholder gallery icon is white; the tint is dropped once a real thumbnail is shown.
        imgThumbnail.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
    }

    /** UI thread. Replaces the placeholder icon with a real (untinted) thumbnail. */
    private fun showThumbnail(bitmap: android.graphics.Bitmap) {
        imgThumbnail.imageTintList = null
        imgThumbnail.setImageBitmap(bitmap)
    }

    private lateinit var vtsSessionTester: VtsSessionStressTester
    private lateinit var orientationTracker: DeviceOrientationTracker

    private fun initEngine() {
        startBackgroundThread()
        cameraEngine = CameraEngine(this, backgroundHandler!!)
        cameraEngine.setListener(this)

        // Physical attitude from the motion sensors; the UI itself stays locked to portrait.
        orientationTracker = DeviceOrientationTracker(this) { deg ->
            runOnUiThread { txtHudFps.text = txtHudFps.text.toString().replace(Regex("· device \\d+°"), "· device $deg°") }
        }
        cameraEngine.deviceOrientationProvider = { orientationTracker.degrees }

        recorderController = VideoRecorderController(
            activity = this,
            mediaRepo = mediaRepo,
            onRecordingStateChanged = { recording ->
                updateShutterButton(recording)
                if (recording) {
                    txtRecordTime.visibility = android.view.View.VISIBLE
                    txtRecordTime.removeCallbacks(recordTicker)
                    txtRecordTime.post(recordTicker)
                } else {
                    txtRecordTime.removeCallbacks(recordTicker)
                    txtRecordTime.visibility = android.view.View.GONE
                }
            },
            onVideoSaved = { thumbnail ->
                // The controller has already re-prepared a recorder on the same persistent Surface,
                // so the session stays as it is — only the gallery button needs updating.
                Log.d("MainActivity", "video saved to gallery, thumbnail=${thumbnail != null}")
                thumbnail?.let { showThumbnail(it) }
            }
        )
        recorderController.orientationHintProvider = { cameraEngine.currentCaptureOrientation() }

        streamConfigurator = StreamConfigurator(
            cameraEngine = cameraEngine,
            backgroundHandler = backgroundHandler!!,
            onSingleStreamConfigured = { resInfo ->
                runOnUiThread {
                    txtResInfo.text = resInfo
                }
            },
            onSingleStreamFrame = {
                // Optional: handle visual indicators for single stream frame reception
            }
        )

        vtsSessionTester = VtsSessionStressTester(
            cameraEngine = cameraEngine,
            backgroundHandler = backgroundHandler!!,
            onTestFinished = { passed, total, report ->
                runOnUiThread {
                    txtResInfo.text = "VTS Done! PASS: $passed/$total"
                    Toast.makeText(this@MainActivity, "VTS Suite Finished! Passed: $passed/$total", Toast.LENGTH_LONG).show()
                }
                Log.d("MainActivity", "=== VTS COMPLETED REPORT ===")
                report.forEach { Log.d("MainActivity", "[vts_rep] $it") }
            }
        )

        cameraEngine.metadataProcessor.setListener(object : MetadataProcessor.MetadataListener {
            override fun onMetadataAvailable(result: TotalCaptureResult, fps: Double?) {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val activeId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"
                val combo = launchManager.featureCombo
                val fpsText = if (fps == null) "--" else String.format(Locale.US, "%.2f", fps)
                val targetText = combo?.fpsRange?.toString() ?: "--"
                // ITS _FPS_ATOL_METADATA = 1.1
                val outOfRange = combo != null && fps != null &&
                    (fps < combo.fpsRange.lower - 1.1 || fps > combo.fpsRange.upper + 1.1)
                runOnUiThread {
                    txtHalMetadata.text = "ISO $iso, Shutter ${shutter?.div(1000000)}ms, ID: $activeId"
                    txtHudFps.text = "target $targetText · measured $fpsText fps · device ${orientationTracker.degrees}°"
                    txtHudFps.setTextColor(if (outOfRange) 0xFFFF3333.toInt() else 0xFFFFFFFF.toInt())
                }
            }
        })
    }

    private fun setupListeners() {
        txtResInfo.setOnClickListener {
            hudPanel.visibility = if (hudPanel.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
        }

        // The selector is the only place settings live (the old SettingsActivity wrote prefs nobody read).
        findViewById<ImageButton>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SelectorActivity::class.java))
            finish()
        }

        findViewById<ImageButton>(R.id.btn_switch).setOnClickListener {
            currentCameraId = try {
                val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val chars = cameraManager.getCameraCharacteristics(currentCameraId)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    "0" // Switch to Primary Rear
                } else {
                    "1" // Switch to Primary Front
                }
            } catch (e: Exception) {
                if (currentCameraId == "0") "1" else "0"
            }
            launchManager.clearOverrides()
            closeAndReopen()
        }

        findViewById<ImageButton>(R.id.btn_switch).setOnLongClickListener {
            currentCameraId = "4"
            launchManager.clearOverrides()
            closeAndReopen()
            true
        }

        modePhoto.setOnClickListener { switchMode(CameraMode.PHOTO) }
        modeVideo.setOnClickListener { switchMode(CameraMode.VIDEO) }

        btnShutter.setOnClickListener {
            if (currentMode == CameraMode.PHOTO) {
                takePicture()
            } else {
                val combo = launchManager.featureCombo
                if (combo != null && recorderController.mediaRecorder == null) {
                    // VIDEO stream fell back to an off-screen Surface (no encoder) — nothing to record into.
                    Toast.makeText(this, "No recorder prepared for this combination", Toast.LENGTH_SHORT).show()
                } else {
                    recorderController.toggleRecording()
                }
            }
        }

        imgThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW).apply { 
                type = "image/*"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK 
            }
            try { startActivity(intent) } catch (e: Exception) {}
        }

        setupZoomControls()
    }

    /** Once a second while recording: "● mm:ss" in the top bar. */
    private val recordTicker = object : Runnable {
        override fun run() {
            val start = recorderController.recordingStartMillis
            if (start == 0L) return
            txtRecordTime.text = "● " + VideoRecorderController.formatElapsed(System.currentTimeMillis() - start)
            txtRecordTime.postDelayed(this, 1000L)
        }
    }

    /** Edge-to-edge (targetSdk 35+): keep the top bar below the status bar and the controls above the navigation bar. */
    private fun applySystemBarInsets(root: android.view.View) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    /**
     * The combo MainActivity actually runs. In VIDEO mode a combo without a recording stream gets a
     * dedicated PRIVATE @recorder stream appended (system-camera behaviour: preview keeps running,
     * recording is its own stream). PHOTO mode runs the selected combo exactly.
     */
    private fun effectiveCombo(): FeatureCombo? {
        val combo = launchManager.featureCombo ?: return null
        if (currentMode != CameraMode.VIDEO) return combo
        val videoSize = launchManager.videoSize
            ?: combo.streams.firstOrNull { it.role == StreamRole.PREVIEW }?.size
            ?: combo.streams.first().size
        return combo.withVideoStream(videoSize)
    }

    /**
     * HDR preview buffers (HLG / HDR10 / DV) are only shown with their real range when the window is
     * in HDR color mode; in the default mode they are composited as SDR and look flat/grey, so the
     * preview no longer matches the file. SDR sessions put the window back to default.
     */
    private fun applyWindowHdrMode(previewProfile: Long) {
        val mode = if (previewProfile != DynamicRangeProfiles.STANDARD) ActivityInfo.COLOR_MODE_HDR
            else ActivityInfo.COLOR_MODE_DEFAULT
        runOnUiThread {
            if (window.colorMode != mode) {
                window.colorMode = mode
                Log.d("MainActivity", "window colorMode=$mode (preview profile=$previewProfile)")
            }
        }
    }

    /** Center-crop the preview buffer into the fixed TextureView: never stretch, never letterbox. */
    private fun applyPreviewTransform() {
        val size = currentPreviewSize ?: return
        val vw = textureView.width
        val vh = textureView.height
        if (vw == 0 || vh == 0) return
        val rotation = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val t = PreviewTransform.centerCrop(vw, vh, size.width, size.height, rotation)
        val cx = vw / 2f
        val cy = vh / 2f
        val matrix = Matrix().apply {
            setScale(t.scaleX, t.scaleY, cx, cy)
            postRotate(t.rotation, cx, cy)
        }
        textureView.setTransform(matrix)
    }

    private fun updateShutterButton(recording: Boolean) {
        val drawables = btnShutter.background as? android.graphics.drawable.LayerDrawable ?: return
        val innerCircle = drawables.getDrawable(1)
        if (currentMode == CameraMode.VIDEO) {
            if (recording) {
                innerCircle?.setTint(0xFFFF3300.toInt())
            } else {
                innerCircle?.setTint(0xFFFF0000.toInt())
            }
        } else {
            innerCircle?.setTintList(null)
        }
    }

    private fun describeFeatures(combo: FeatureCombo): String {
        val hdr = if (combo.dynamicRangeProfile == DynamicRangeProfiles.STANDARD) "SDR" else "HLG10/HDR(${combo.dynamicRangeProfile})"
        val eis = when (combo.stabilizationMode) {
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "EIS ON"
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "EIS PREVIEW"
            else -> "EIS OFF"
        }
        return "$hdr · $eis"
    }

    private fun switchMode(mode: CameraMode) {
        if (currentMode == mode) return
        currentMode = mode
        modePhoto.setTextColor(if (mode == CameraMode.PHOTO) 0xFFFFCC00.toInt() else 0xFFFFFFFF.toInt())
        modeVideo.setTextColor(if (mode == CameraMode.VIDEO) 0xFFFFCC00.toInt() else 0xFFFFFFFF.toInt())
        updateShutterButton(recording = false)
        if (mode == CameraMode.VIDEO && launchManager.featureCombo == null) {
            // Encoder must match the profile the legacy session streams with (HLG/DV/HDR10), not always H.264.
            recorderController.prepareMediaRecorder(
                cameraEngine.streamManager.getVideoSize(), dynamicRangeProfile = launchManager.hdrProfile
            )
        }
        closeAndReopen()
    }

    private fun takePicture() {
        val combo = launchManager.featureCombo
        if (combo != null) {
            val stillSpec = combo.streams.firstOrNull { it.role == StreamRole.STILL }
            if (stillSpec == null) {
                Toast.makeText(this, "This combination has no STILL stream", Toast.LENGTH_SHORT).show()
                return
            }
            // Reuse the reader the session was configured with; replacing it would invalidate the session.
            val surface = cameraEngine.streamManager.getRoleSurface(StreamRole.STILL)
            if (surface == null) {
                Toast.makeText(this, "STILL reader not configured", Toast.LENGTH_SHORT).show()
                return
            }
            cameraEngine.streamManager.setRoleImageListener(StreamRole.STILL, backgroundHandler!!) { reader ->
                val image = reader.acquireLatestImage() ?: return@setRoleImageListener
                val bytes = ImageUtils.imageToByteArray(image)
                image.close()
                mediaRepo.saveImage(bytes) { bitmap -> runOnUiThread { showThumbnail(bitmap) } }
            }
            cameraEngine.takePicture(surface)
            return
        }
        val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { reader ->
            val image = reader.acquireLatestImage() ?: return@setupImageReader
            val bytes = ImageUtils.imageToByteArray(image)
            image.close()
            
            mediaRepo.saveImage(bytes) { bitmap ->
                runOnUiThread { showThumbnail(bitmap) }
            }
        }
        cameraEngine.takePicture(captureSurface)
    }

    private val zoom get() = cameraEngine.zoomController

    private fun setupZoomControls() {
        zoomSeekBar.max = 1000
        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(p0: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) setZoom(ZoomMapping.toZoom(progress, zoomSeekBar.max, zoom.zoomRange.lower, zoom.zoomRange.upper))
            }
            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })
        textureView.setOnTouchListener { _, event -> scaleGestureDetector.onTouchEvent(event); true }
    }

    private val scaleGestureDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(zoom.getGlobalZoom() * d.scaleFactor)
                updateZoomSeekBar()
                return true
            }
        })
    }

    private fun setZoom(requested: Float) {
        cameraEngine.setZoom(requested)
        txtZoomValue.text = ZoomMapping.label(zoom.getGlobalZoom()) // what the HAL actually got after clamping
    }

    private fun updateZoomSeekBar() {
        zoomSeekBar.progress = ZoomMapping.toProgress(zoom.getGlobalZoom(), zoomSeekBar.max, zoom.zoomRange.lower, zoom.zoomRange.upper)
    }

    /** After a camera opens: show its HAL zoom range and put the slider on the 1x start position. */
    private fun syncZoomUi() {
        txtZoomMin.text = ZoomMapping.label(zoom.zoomRange.lower)
        txtZoomMax.text = ZoomMapping.label(zoom.zoomRange.upper)
        txtZoomValue.text = ZoomMapping.label(zoom.getGlobalZoom())
        updateZoomSeekBar()
    }

    private fun closeAndReopen() {
        if (launchManager.syncSwitch) {
            pendingCameraId = currentCameraId
            cameraEngine.closeCamera()
        } else {
            cameraEngine.closeCamera()
            if (textureView.isAvailable) {
                cameraEngine.openCamera(currentCameraId, launchManager.previewSize, launchManager.captureSize, launchManager.eisMode, launchManager.hdrProfile)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.d("MainActivity", "onNewIntent: Received new intent with action = ${intent.action}")
        setIntent(intent)
        launchManager.readFromIntent(intent)
        currentCameraId = launchManager.cameraId
        closeAndReopen()
    }

    override fun onResume() {
        super.onResume()
        orientationTracker.start()
        if (textureView.isAvailable) {
            cameraEngine.openCamera(currentCameraId, launchManager.previewSize, launchManager.captureSize, launchManager.eisMode, launchManager.hdrProfile)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                    cameraEngine.openCamera(currentCameraId, launchManager.previewSize, launchManager.captureSize, launchManager.eisMode, launchManager.hdrProfile)
                }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) { applyPreviewTransform() }
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        orientationTracker.stop()
        if (recorderController.isRecording) recorderController.toggleRecording()
        cameraEngine.closeCamera()
        super.onPause()
    }

    override fun onCameraOpened(characteristics: CameraCharacteristics) {
        runOnUiThread { syncZoomUi() } // engine already read CONTROL_ZOOM_RATIO_RANGE and reset to 1x

        // 0. Intercept for Direct Single Open VTS Session Re-Configuration Stress Testing
        if (launchManager.runVtsStress) {
            Log.d("MainActivity", "onCameraOpened: Entering High-Speed VTS Session Stress Mode!")
            vtsSessionTester.startVtsStress(characteristics, currentCameraId)
            return
        }

        // 0.5 Feature-combination path (combo_spec intent extra / new selector)
        effectiveCombo()?.let { combo ->
            val texture = textureView.surfaceTexture ?: return
            val previewSpec = combo.streams.firstOrNull { it.role == StreamRole.PREVIEW } ?: combo.streams.first()
            val autoVideo = combo !== launchManager.featureCombo
            currentPreviewSize = previewSpec.size.toSize()
            applyWindowHdrMode(combo.previewProfile())
            runOnUiThread {
                txtResInfo.text = combo.toItsString()
                txtHudCombo.text = "${combo.toItsString()}\n${describeFeatures(combo)}" +
                    if (autoVideo) "\nvideo stream auto-added for VIDEO mode" else ""
                txtHudStatus.visibility = android.view.View.GONE
                applyPreviewTransform()
            }
            val result = streamConfigurator.configureFromCombo(combo, texture, recorderController)
            if (result.notes.isNotEmpty()) {
                runOnUiThread {
                    txtHudStatus.text = result.notes.joinToString(" · ")
                    txtHudStatus.visibility = android.view.View.VISIBLE
                }
            }
            return
        }

        // 1. Intercept for Custom Single Stream (Bypass modes 5, 6, 7)
        val isHandledByBypass = streamConfigurator.dispatchConfiguration(
            characteristics = characteristics,
            overrideStreamCombo = launchManager.streamCombo,
            mediaRecorderSurface = recorderController.activeSurface
        )
        if (isHandledByBypass) {
            Log.d("MainActivity", "onCameraOpened: Handled by custom single-stream configurator. Bypassing UI setup.")
            return
        }

        // 2. Standard Preview UI-based configuration pipeline
        val previewSize = cameraEngine.streamManager.getPreviewSize() ?: return
        val captureSize = cameraEngine.streamManager.getCaptureSize()
        
        currentPreviewSize = previewSize
        applyWindowHdrMode(launchManager.hdrProfile) // legacy preview always carries the launch profile
        runOnUiThread {
            txtResInfo.text = "Pre: ${previewSize.width}x${previewSize.height} | Cap: ${captureSize?.width}x${captureSize?.height}"
            txtHudCombo.text = "legacy pipeline"
            txtHudStatus.visibility = android.view.View.GONE
            applyPreviewTransform()
        }
        
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(texture)
        
        // Let StreamConfigurator configure matching multi-stream targets (Combos 1, 2, 3, 4 or Tab Fallbacks)
        streamConfigurator.configureStandardCombos(
            overrideStreamCombo = launchManager.streamCombo,
            previewSurface = surface,
            isPhotoMode = (currentMode == CameraMode.PHOTO),
            mediaRecorderSurface = recorderController.activeSurface
        )
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The view is re-laid out after this callback; apply the transform once the new size is known.
        textureView.post { applyPreviewTransform() }
    }

    override fun onCameraClosed() {
        runOnUiThread {
            Log.d("MainActivity", "onCameraClosed: HAL has completed device flush and close!")
            val pendingId = pendingCameraId
            if (launchManager.syncSwitch && pendingId != null) {
                pendingCameraId = null
                Log.d("MainActivity", "onCameraClosed: Triggering delayed open for pending camera: $pendingId")
                if (textureView.isAvailable) {
                    cameraEngine.openCamera(pendingId, launchManager.previewSize, launchManager.captureSize, launchManager.eisMode, launchManager.hdrProfile)
                }
            }
        }
    }

    override fun onSessionConfigureFailed(combo: FeatureCombo) {
        runOnUiThread {
            txtHudStatus.text = "SESSION CONFIGURE FAILED"
            txtHudStatus.visibility = android.view.View.VISIBLE
            Toast.makeText(this, "SESSION CONFIGURE FAILED: ${combo.toItsString()}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onError(error: Int) {
        val errorMsg = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE (1)"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE (2)"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED (3)"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE (4)"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE (5)"
            else -> "UNKNOWN_ERROR ($error)"
        }
        runOnUiThread {
            Toast.makeText(this@MainActivity, "Camera Open Failed: $errorMsg", Toast.LENGTH_LONG).show()
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null
    }

    private fun allPermissionsGranted(): Boolean {
        val cameraGranted = ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cameraGranted && audioGranted
    }

    override fun onDestroy() {
        recorderController.release()
        stopBackgroundThread()
        super.onDestroy()
    }
}
