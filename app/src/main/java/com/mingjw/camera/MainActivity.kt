package com.mingjw.camera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.mingjw.camera.core.*
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.PreviewTransform
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.ZoomMapping
import com.mingjw.camera.core.combo.toDim
import com.mingjw.camera.core.combo.toSize
import com.mingjw.camera.core.stress.FlushStressCommand
import com.mingjw.camera.algo.AlgorithmAdapter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CameraMode { PHOTO, VIDEO }

class MainActivity : AppCompatActivity(), CameraEngine.EngineListener {

    // UI Components
    private lateinit var textureView: TextureView
    private lateinit var surfaceView: SurfaceView
    private lateinit var previewContainer: View
    private lateinit var btnShutter: ImageButton
    private lateinit var btnSnapshot: ImageButton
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
    private lateinit var focusOverlay: FocusOverlayView

    // Decoupled Logic Managers
    private lateinit var cameraEngine: CameraEngine
    private lateinit var mediaRepo: MediaRepository
    private lateinit var recorderController: VideoRecorderController
    private lateinit var streamConfigurator: StreamConfigurator
    private val launchManager = LaunchOverrideManager()
    private val selectionPrefs by lazy { SelectionPrefs(this) }
    private val algoAdapter = AlgorithmAdapter()
    
    // State
    private var currentCameraId = "0"
    private var currentMode = CameraMode.PHOTO
    private var pendingCameraId: String? = null
    /** Buffer size of the on-screen preview stream; drives the center-crop transform. */
    private var currentPreviewSize: Size? = null
    /** SurfaceView mode: stream size the holder is being resized to, and the session setup waiting for it. */
    private var pendingSurfaceViewSize: Size? = null
    private var pendingSurfaceViewAction: ((Surface) -> Unit)? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Token of the pending CaptureTest shots on [mainHandler]. */
    private val captureTestToken = Any()

    private lateinit var btnFlash: ImageButton
    private lateinit var btnSettings: ImageButton
    private lateinit var btnSwitch: ImageButton
    private var isFlashEnabled = false
    private var currentUiRotation = 0f
    private var snapshotPending = false
    private var activeCameraCharacteristics: CameraCharacteristics? = null
    private var rawCapturePending = false
    private var rawCaptureCoordinator: RawCaptureCoordinator<Image, TotalCaptureResult>? = null
    @Volatile private var rawCaptureTimeout: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets(findViewById(R.id.root))

        launchManager.readFromIntent(intent)
        currentCameraId = launchManager.cameraId
        currentMode = launchManager.targetMode

        mediaRepo = MediaRepository(this)
        initViews()
        initEngine()
        applyModeUi()
        updateFlashUi()
        setupListeners()
        showPreviewView()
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
        surfaceView = findViewById(R.id.surface_view)
        previewContainer = findViewById(R.id.container)
        btnShutter = findViewById(R.id.btn_shutter)
        btnSnapshot = findViewById(R.id.btn_snapshot)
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
        focusOverlay = findViewById(R.id.focus_overlay)
        btnFlash = findViewById(R.id.btn_flash)
        btnSettings = findViewById(R.id.btn_settings)
        btnSwitch = findViewById(R.id.btn_switch)
        isFlashEnabled = launchManager.flash

        btnFlash.setOnClickListener {
            if (!::cameraEngine.isInitialized) return@setOnClickListener
            val hasFlash = cameraEngine.hasFlashUnit(currentCameraId)
            if (!hasFlash) {
                Toast.makeText(this, "Camera $currentCameraId has no flash unit", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isFlashEnabled = !isFlashEnabled
            updateFlashUi()
            Toast.makeText(this, if (isFlashEnabled) "⚡ Flash ON" else "⚡ Flash OFF", Toast.LENGTH_SHORT).show()
        }

        // Placeholder gallery icon is white; the tint is dropped once a real thumbnail is shown.
        imgThumbnail.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            // Fires on first draw: at startup, and when leaving SurfaceView mode made the view visible again.
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                if (!wantsSurfaceView() && pendingCameraId == null && !cameraEngine.isCameraBusy) openCamera()
            }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) { applyPreviewTransform() }
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val size = pendingSurfaceViewSize ?: return
                if (width == size.width && height == size.height) runPendingSurfaceViewAction(holder.surface)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        // The SurfaceView's cover size depends on the container, not on its own (oversized) bounds.
        previewContainer.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) applyPreviewTransform()
        }
    }

    /** The on-screen consumer follows the combo's first PREVIEW stream: @view → SurfaceView, anything else → TextureView. */
    private fun wantsSurfaceView(): Boolean =
        effectiveCombo()?.streams?.firstOrNull { it.role == StreamRole.PREVIEW }?.consumer == ConsumerType.SURFACE_VIEW

    /** UI thread. Shows the view the next session draws into. */
    private fun showPreviewView() {
        val sv = wantsSurfaceView()
        surfaceView.visibility = if (sv) View.VISIBLE else View.GONE
        textureView.visibility = if (sv) View.GONE else View.VISIBLE
    }

    /** SurfaceView mode waits for its buffer after the camera opens (awaitSurfaceViewSize); only the TextureView gates opening. */
    private fun previewTargetReady() = wantsSurfaceView() || textureView.isAvailable

    private fun openCamera(cameraId: String = currentCameraId) {
        cameraEngine.openCamera(
            cameraId = cameraId,
            overridePreviewSize = launchManager.previewSize,
            overrideCaptureSize = launchManager.captureSize,
            eisMode = launchManager.eisMode,
            hdrProfile = launchManager.hdrProfile,
            overrideCaptureFormat = launchManager.captureFormat,
            overrideVideoSize = launchManager.videoSize?.toSize(),
            videoFps = launchManager.videoFps,
            onSizesSelected = { prepareVideoRecorderIfNeeded() }
        )
    }

    /**
     * Runs synchronously inside [CameraEngine.openCamera], after the video size is selected and
     * before the device is opened. The first VIDEO-mode session then already contains the
     * recording stream, so tapping record never triggers a second black-screen reconnect.
     */
    private fun prepareVideoRecorderIfNeeded() {
        if (!::recorderController.isInitialized || !::cameraEngine.isInitialized) return
        if (currentMode != CameraMode.VIDEO || launchManager.featureCombo != null) return
        val videoSize = cameraEngine.streamManager.getVideoSize() ?: return
        if (recorderController.isPreparedFor(videoSize, launchManager.videoFps, launchManager.hdrProfile)) return
        recorderController.prepareMediaRecorder(videoSize, launchManager.videoFps, launchManager.hdrProfile)
    }

    /**
     * Camera2 only accepts a SurfaceView surface whose buffer is exactly the stream size, and
     * setFixedSize takes effect asynchronously: run [action] on the camera thread once the holder
     * reports that size. A newer request replaces an older one.
     */
    private fun awaitSurfaceViewSize(size: Size, action: (Surface) -> Unit) {
        runOnUiThread {
            pendingSurfaceViewSize = size
            pendingSurfaceViewAction = action
            val holder = surfaceView.holder
            val frame = holder.surfaceFrame
            if (holder.surface.isValid && frame.width() == size.width && frame.height() == size.height) {
                runPendingSurfaceViewAction(holder.surface)
            } else {
                holder.setFixedSize(size.width, size.height)
            }
        }
    }

    /** UI thread. */
    private fun runPendingSurfaceViewAction(surface: Surface) {
        val action = pendingSurfaceViewAction ?: return
        cancelSurfaceViewWait()
        backgroundHandler?.post { action(surface) }
    }

    /** UI thread. Drops a session setup that belonged to a camera being closed. */
    private fun cancelSurfaceViewWait() {
        pendingSurfaceViewSize = null
        pendingSurfaceViewAction = null
    }

    /** UI thread. Replaces the placeholder icon with a real (untinted) thumbnail. */
    private fun showThumbnail(bitmap: android.graphics.Bitmap?) {
        if (bitmap == null) return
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
            runOnUiThread {
                txtHudFps.text = txtHudFps.text.toString().replace(Regex("· device \\d+°"), "· device $deg°")
                updateUiOrientation(deg)
            }
        }
        cameraEngine.deviceOrientationProvider = { orientationTracker.degrees }

        recorderController = VideoRecorderController(
            activity = this,
            mediaRepo = mediaRepo,
            onRecordingStateChanged = { recording ->
                cameraEngine.setRecordingActive(recording)
                updateShutterButton(recording)
                updateSnapshotButton()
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
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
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
                    focusOverlay.setAfState(afState)
                }
            }
        })
    }

    private fun setupListeners() {
        txtResInfo.setOnClickListener {
            hudPanel.visibility = if (hudPanel.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
        }

        btnSettings.setOnClickListener {
            val sheet = QuickSettingsBottomSheet.newInstance(
                cameraId = currentCameraId,
                mode = currentMode,
                hdrProfile = launchManager.hdrProfile,
                eisMode = launchManager.eisMode
            )
            sheet.onApply = { cameraId, hdrProfile, eisMode, mode ->
                val current = launchManager.featureCombo?.let {
                    SelectionPrefs.Saved(it, launchManager.videoSize)
                } ?: selectionPrefs.load(currentCameraId)
                val target = selectionPrefs.load(cameraId)
                val resolved = CameraSwitchPolicy.resolveConfigForSwitch(cameraId, current, target)
                if (resolved != null) {
                    launchManager.applySaved(
                        resolved.copy(
                            combo = resolved.combo.copy(
                                stabilizationMode = eisMode,
                                dynamicRangeProfile = hdrProfile
                            )
                        )
                    )
                } else {
                    launchManager.applyQuickSettings(cameraId, hdrProfile, eisMode)
                }
                currentCameraId = cameraId
                currentMode = mode
                launchManager.featureCombo?.let { selectionPrefs.save(it, launchManager.videoSize) }
                applyModeUi()
                closeAndReopen()
            }
            sheet.show(supportFragmentManager, "quick-settings")
        }

        btnSwitch.setOnClickListener {
            switchCameraPreservingSettings()
            closeAndReopen()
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
                } else if (!recorderController.isRecording && !cameraEngine.isCaptureReady) {
                    Toast.makeText(this, "Camera is not ready", Toast.LENGTH_SHORT).show()
                } else {
                    if (combo == null && !recorderController.isRecording && recorderController.mediaRecorder == null) {
                        prepareVideoRecorderIfNeeded()
                    }
                    if (!recorderController.isRecording && recorderController.mediaRecorder == null) {
                        Toast.makeText(this, "Recorder is not ready (microphone permission required)", Toast.LENGTH_SHORT).show()
                    } else {
                        recorderController.toggleRecording()
                    }
                }
            }
        }

        btnSnapshot.setOnClickListener { captureVideoSnapshot() }

        imgThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW).apply { 
                type = "image/*"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK 
            }
            try { startActivity(intent) } catch (e: Exception) {}
        }

        setupZoomControls()
        cameraEngine.manual3A.onChanged = {
            runOnUiThread { focusOverlay.locked = cameraEngine.manual3A.locked }
        }
    }

    private fun switchCameraPreservingSettings() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraIds = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            Log.e("MainActivity", "Unable to enumerate cameras", e)
            return
        }
        if (cameraIds.isEmpty()) return

        val facingMap = cameraIds.associateWith { id ->
            try {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_EXTERNAL
            } catch (e: Exception) {
                CameraCharacteristics.LENS_FACING_EXTERNAL
            }
        }
        val targetId = CameraSwitchPolicy.findNextCameraId(currentCameraId, cameraIds, facingMap)
        launchManager.featureCombo?.let { selectionPrefs.save(it, launchManager.videoSize) }
        val current = launchManager.featureCombo?.let { SelectionPrefs.Saved(it, launchManager.videoSize) }
            ?: selectionPrefs.load(currentCameraId)
        val resolved = CameraSwitchPolicy.resolveConfigForSwitch(targetId, current, selectionPrefs.load(targetId))
        if (resolved != null) {
            launchManager.applySaved(resolved)
        } else {
            launchManager.applyQuickSettings(targetId, launchManager.hdrProfile, launchManager.eisMode)
        }
        currentCameraId = targetId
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

    /** Re-enables the button if the HAL never delivers a snapshot and saveImage never calls back. */
    private val snapshotTimeout = Runnable {
        snapshotPending = false
        updateSnapshotButton()
    }

    /**
     * Interleaves a JPEG capture with the video repeating request. The recording keeps running;
     * the resulting frame is saved through the same MediaStore path as a normal photo.
     */
    private fun captureVideoSnapshot() {
        if (currentMode != CameraMode.VIDEO || !recorderController.isRecording || snapshotPending) return
        snapshotPending = true
        updateSnapshotButton()
        mainHandler.removeCallbacks(snapshotTimeout)
        mainHandler.postDelayed(snapshotTimeout, 5_000L)

        val submitted = takePicture(
            videoSnapshot = true,
            label = "tag=ui-video-snapshot shot=1/1",
            onSaved = {
                snapshotPending = false
                mainHandler.removeCallbacks(snapshotTimeout)
                updateSnapshotButton()
                Toast.makeText(this, "Snapshot saved", Toast.LENGTH_SHORT).show()
            }
        )
        if (!submitted) {
            snapshotPending = false
            mainHandler.removeCallbacks(snapshotTimeout)
            updateSnapshotButton()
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
        val withVideo = combo.withVideoStream(videoSize)
        val snapshotSize = launchManager.captureSize?.toDim()
            ?: cameraEngine.streamManager.getCaptureSize()?.toDim()
        return snapshotSize?.let { withVideo.withStillStream(it) } ?: withVideo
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

    /**
     * Center-crop the preview buffer into the container: never stretch, never letterbox. The
     * TextureView stays fixed and gets a matrix; the SurfaceView is resized to cover the container.
     */
    private fun applyPreviewTransform() {
        val size = currentPreviewSize ?: return
        val rotation = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        if (surfaceView.visibility == View.VISIBLE) {
            val cw = previewContainer.width
            val ch = previewContainer.height
            if (cw == 0 || ch == 0) return
            val cover = PreviewTransform.coverSize(cw, ch, size.width, size.height, rotation)
            val lp = surfaceView.layoutParams
            if (lp.width != cover.width || lp.height != cover.height) {
                lp.width = cover.width
                lp.height = cover.height
                surfaceView.layoutParams = lp
            }
            return
        }
        val vw = textureView.width
        val vh = textureView.height
        if (vw == 0 || vh == 0) return
        val t = PreviewTransform.centerCrop(vw, vh, size.width, size.height, rotation)
        Log.d("MainActivity", "previewTransform view=${vw}x$vh buffer=$size rot=$rotation → $t")
        val cx = vw / 2f
        val cy = vh / 2f
        val matrix = Matrix().apply {
            setScale(t.scaleX, t.scaleY, cx, cy)
            postRotate(t.rotation, cx, cy)
        }
        textureView.setTransform(matrix)
    }

    private fun updateUiOrientation(degrees: Int) {
        val target = when (degrees) {
            90 -> 270f
            180 -> 180f
            270 -> 90f
            else -> 0f
        }
        var diff = (target - currentUiRotation) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        val dest = currentUiRotation + diff
        currentUiRotation = (target + 360f) % 360f

        val views = listOfNotNull(
            btnSettings,
            btnFlash,
            txtRecordTime,
            btnShutter,
            btnSnapshot,
            btnSwitch,
            imgThumbnail,
            modePhoto,
            modeVideo,
            txtZoomValue,
            txtZoomMin,
            txtZoomMax
        )
        for (v in views) {
            v.animate()
                .rotation(dest)
                .setDuration(250)
                .start()
        }
    }

    /** Syncs the Photo/Video indicator and shutter styling with [currentMode]. */
    private fun applyModeUi() {
        if (!::modePhoto.isInitialized || !::modeVideo.isInitialized) return
        val isVideo = currentMode == CameraMode.VIDEO
        val yellow = 0xFFFFCC00.toInt()
        val white = 0xFFFFFFFF.toInt()
        modePhoto.setTextColor(if (isVideo) white else yellow)
        modeVideo.setTextColor(if (isVideo) yellow else white)
        modePhoto.setTypeface(null, if (isVideo) android.graphics.Typeface.NORMAL else android.graphics.Typeface.BOLD)
        modeVideo.setTypeface(null, if (isVideo) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        updateShutterButton(recording = false)
        updateSnapshotButton()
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

    /** The snapshot action is only meaningful while a video is actually being recorded. */
    private fun updateSnapshotButton() {
        if (!::btnSnapshot.isInitialized || !::recorderController.isInitialized || !::cameraEngine.isInitialized) return
        val snapshotTargetReady = if (launchManager.featureCombo != null) {
            cameraEngine.streamManager.getRoleSurface(StreamRole.STILL) != null
        } else {
            cameraEngine.streamManager.getCaptureSurface() != null
        }
        val recording = currentMode == CameraMode.VIDEO && recorderController.isRecording && snapshotTargetReady
        btnSnapshot.visibility = if (recording) View.VISIBLE else View.GONE
        btnSnapshot.isEnabled = recording && !snapshotPending
        btnSnapshot.alpha = if (snapshotPending) 0.45f else 1f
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
        applyModeUi()
        // closeAndReopen opens the camera through openCamera(), which prepares the recorder for
        // VIDEO mode before the session is configured (same path as a direct VIDEO cold start).
        closeAndReopen()
    }

    private fun updateFlashUi() {
        if (!::cameraEngine.isInitialized || !::btnFlash.isInitialized) return
        val hasFlash = cameraEngine.hasFlashUnit(currentCameraId)
        runOnUiThread {
            if (!hasFlash) {
                btnFlash.alpha = 0.35f
                btnFlash.setImageResource(R.drawable.ic_flash_off)
            } else {
                btnFlash.alpha = 1.0f
                btnFlash.setImageResource(if (isFlashEnabled) R.drawable.ic_flash_on else R.drawable.ic_flash_off)
            }
        }
    }

    /**
     * [options]: the settings of the still request; null = the UI flash button only.
     * [label]: "tag=.. shot=i/N" of the CaptureTest logs.
     */
    private fun takePicture(
        videoSnapshot: Boolean = false,
        withRepeating: Boolean = false,
        options: ShotOptions? = null,
        label: String = "tag=ui shot=1/1",
        onSaved: (() -> Unit)? = null
    ): Boolean {
        val shot = options ?: ShotOptions(
            flashMode = if (isFlashEnabled) ShotOptions.FlashMode.ALWAYS else ShotOptions.FlashMode.OFF
        )
        if (streamConfigurator.isSingleStreamRaw) {
            val surface = cameraEngine.streamManager.getCaptureSurface()
            if (surface == null) {
                Toast.makeText(this, "RAW capture is not ready", Toast.LENGTH_SHORT).show()
                return false
            }
            return takeRawPicture(
                captureSurface = surface,
                restoreStream = streamConfigurator::restoreSingleStreamListener,
                options = shot,
                label = label,
                onSaved = onSaved
            )
        }
        val combo = effectiveCombo()
        if (combo != null) {
            val stillSpec = combo.streams.firstOrNull { it.role == StreamRole.STILL }
            if (stillSpec == null) {
                if (combo.rawAnalysisStream() != null) {
                    val rawSurface = cameraEngine.streamManager.getFormatSurface(android.graphics.ImageFormat.RAW_SENSOR)
                    if (rawSurface == null) {
                        Log.w(CaptureTestCommand.LOG_TAG, "$label skipped: RAW reader not configured")
                        Toast.makeText(this, "RAW reader not configured", Toast.LENGTH_SHORT).show()
                        return false
                    }
                    return takeRawPicture(
                        captureSurface = rawSurface,
                        restoreStream = { cameraEngine.streamManager.restoreFormatImageListener(android.graphics.ImageFormat.RAW_SENSOR) },
                        options = shot,
                        label = label,
                        onSaved = onSaved
                    )
                }
                Log.w(CaptureTestCommand.LOG_TAG, "$label skipped: the combination has no STILL stream")
                Toast.makeText(this, "This combination has no STILL stream", Toast.LENGTH_SHORT).show()
                return false
            }
            // Reuse the reader the session was configured with; replacing it would invalidate the session.
            val surface = cameraEngine.streamManager.getRoleSurface(StreamRole.STILL)
            if (surface == null) {
                Log.w(CaptureTestCommand.LOG_TAG, "$label skipped: STILL reader not configured")
                Toast.makeText(this, "STILL reader not configured", Toast.LENGTH_SHORT).show()
                return false
            }
            cameraEngine.streamManager.setRoleImageListener(StreamRole.STILL, backgroundHandler!!) { reader ->
                val image = reader.acquireNextImage() ?: return@setRoleImageListener
                Log.i(CaptureTestCommand.LOG_TAG, "still image ${image.width}x${image.height} format=${image.format} ts=${image.timestamp}")
                val bytes = ImageUtils.imageToByteArray(image)
                val imgFormat = image.format
                image.close()
                val shotTag = Regex("""tag=([^\s]+)""").find(label)?.groupValues?.get(1)
                mediaRepo.saveImage(bytes, shotTag, imgFormat) { bitmap ->
                    runOnUiThread {
                        showThumbnail(bitmap)
                        onSaved?.invoke()
                    }
                }
            }
            cameraEngine.takePicture(surface, videoSnapshot, withRepeating, shot, label)
            return true
        }

        val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { reader ->
            val image = reader.acquireNextImage() ?: return@setupImageReader
            Log.i(CaptureTestCommand.LOG_TAG, "still image ${image.width}x${image.height} format=${image.format} ts=${image.timestamp}")
            val bytes = ImageUtils.imageToByteArray(image)
            val imgFormat = image.format
            image.close()
            
            val shotTag = Regex("""tag=([^\s]+)""").find(label)?.groupValues?.get(1)
            mediaRepo.saveImage(bytes, shotTag, imgFormat) { bitmap ->
                runOnUiThread {
                    showThumbnail(bitmap)
                    onSaved?.invoke()
                }
            }
        }
        cameraEngine.takePicture(captureSurface, videoSnapshot, withRepeating, shot, label)
        return true
    }

    private fun takeRawPicture(
        captureSurface: Surface,
        restoreStream: () -> Unit,
        options: ShotOptions,
        label: String,
        onSaved: (() -> Unit)?
    ): Boolean {
        if (rawCapturePending) return false
        val characteristics = activeCameraCharacteristics
        if (characteristics == null) {
            Toast.makeText(this, "RAW capture is not ready", Toast.LENGTH_SHORT).show()
            return false
        }
        val rawFormat = options.resolveRawFormat(selectionPrefs.rawFormat)

        rawCapturePending = true
        runOnUiThread { btnShutter.isEnabled = false }

        lateinit var coordinator: RawCaptureCoordinator<Image, TotalCaptureResult>
        fun clearTimeout() {
            rawCaptureTimeout?.let { backgroundHandler?.removeCallbacks(it) }
            rawCaptureTimeout = null
        }
        fun finish(saved: Boolean, timedOut: Boolean = false) {
            if (rawCaptureCoordinator !== coordinator) return
            clearTimeout()
            rawCaptureCoordinator = null
            rawCapturePending = false
            restoreStream()
            runOnUiThread {
                btnShutter.isEnabled = true
                if (timedOut) {
                    Toast.makeText(this, "RAW capture timed out - restored", Toast.LENGTH_SHORT).show()
                } else if (saved) {
                    onSaved?.invoke()
                    val message = if (rawFormat == RawFormat.DNG) "RAW DNG saved" else "HAL RAW saved"
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "RAW capture failed", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val shotTag = Regex("""tag=([^\s]+)""").find(label)?.groupValues?.get(1)
        coordinator = RawCaptureCoordinator(
            onComplete = { image, result ->
                clearTimeout()
                mediaRepo.saveRaw(image, characteristics, result, rawFormat, shotTag) { saved -> finish(saved) }
            },
            onDiscardImage = { it.close() },
            onTimeout = { finish(saved = false, timedOut = true) }
        )
        rawCaptureCoordinator = coordinator
        rawCaptureTimeout = Runnable {
            if (rawCaptureCoordinator === coordinator) coordinator.triggerTimeout()
        }.also { backgroundHandler?.postDelayed(it, 4000L) }
        val listener = object : ImageReader.OnImageAvailableListener {
            override fun onImageAvailable(reader: ImageReader) {
                reader.acquireNextImage()?.let(coordinator::submitImage)
            }
        }
        if (streamConfigurator.isSingleStreamRaw) {
            streamConfigurator.setSingleStreamListener(listener)
        } else {
            cameraEngine.streamManager.setFormatImageListener(
                android.graphics.ImageFormat.RAW_SENSOR,
                backgroundHandler!!,
                listener
            )
        }
        cameraEngine.takePicture(
            captureSurface = captureSurface,
            options = options,
            label = label,
            onStillCaptureCompleted = coordinator::submitResult,
            onStillCaptureFailed = {
                coordinator.cancel()
                finish(false)
            }
        )
        return true
    }

    private fun cancelRawCapture() {
        rawCaptureTimeout?.let { backgroundHandler?.removeCallbacks(it) }
        rawCaptureTimeout = null
        rawCaptureCoordinator?.cancel()
        rawCaptureCoordinator = null
        rawCapturePending = false
        if (::streamConfigurator.isInitialized) {
            if (streamConfigurator.isSingleStreamRaw) {
                streamConfigurator.restoreSingleStreamListener()
            } else {
                cameraEngine.streamManager.restoreFormatImageListener(android.graphics.ImageFormat.RAW_SENSOR)
            }
        }
        if (::btnShutter.isInitialized) {
            runOnUiThread { btnShutter.isEnabled = true }
        }
    }

    /** Receives CaptureTestCommand.ACTION broadcasts; registered only while resumed (see onResume/onPause). */
    private val captureTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            runCaptureTest(CaptureTestCommand.parse(intent::getIntExtra, intent::getBooleanExtra, intent::getStringExtra))
        }
    }

    /**
     * Zoom from adb (logical multi-camera master switch in HAL tests), on the open session:
     *   adb shell am broadcast -a com.mingjw.camera.action.ZOOM -p com.mingjw.camera --ef ratio 3.0
     * Registered only while resumed, like the CAPTURE receiver.
     */
    private val zoomTestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val ratio = intent.getFloatExtra("ratio", 1.0f)
            setZoom(ratio)
            updateZoomSeekBar()
            Log.i(CaptureTestCommand.LOG_TAG, "zoom requested=$ratio applied=${zoom.getGlobalZoom()}")
        }
    }

    /**
     * Flush stress on the open session (see FlushStressCommand), and its stop:
     *   adb shell am broadcast -a com.mingjw.camera.action.FLUSH_STRESS_STOP -p com.mingjw.camera
     * Registered only while resumed, like the CAPTURE receiver; onPause closes the camera, which ends a run.
     */
    private val flushStressReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == FlushStressCommand.STOP_ACTION) {
                cameraEngine.stopFlushStress("stopped by broadcast")
                return
            }
            val cmd = FlushStressCommand.parse(intent::getIntExtra, intent::getStringExtra)
            val still = if (cmd.captureEvery > 0) stressStillSurface() else null
            if (!cameraEngine.startFlushStress(cmd, still)) {
                Log.w(FlushStressCommand.LOG_TAG, "tag=${cmd.tag} not started: no open session, or a run is going")
            }
        }
    }

    /**
     * STILL stream of the open session for flush stress stills; its images are dropped, not saved.
     * Null when the session has none.
     */
    private fun stressStillSurface(): Surface? {
        val drop = android.media.ImageReader.OnImageAvailableListener { reader -> reader.acquireNextImage()?.close() }
        val streams = cameraEngine.streamManager
        if (launchManager.featureCombo != null) {
            val surface = streams.getRoleSurface(StreamRole.STILL) ?: return null
            streams.setRoleImageListener(StreamRole.STILL, backgroundHandler!!, drop)
            return surface
        }
        if (streams.getCaptureSurface() == null) return null
        return streams.setupImageReader(backgroundHandler!!, listener = drop)
    }

    /** adb-driven capture (see CaptureTestCommand); "CaptureTest" log lines mark each step for the HAL logs. */
    private fun runCaptureTest(cmd: CaptureTestCommand) {
        val tag = CaptureTestCommand.LOG_TAG
        Log.i(tag, "tag=${cmd.tag} start count=${cmd.count} interval=${cmd.intervalMs}ms " +
            "reconfig_first=${cmd.reconfigFirst} delay=${cmd.delayMs}ms video_snapshot=${cmd.videoSnapshot} " +
            "with_repeating=${cmd.withRepeating} ${cmd.shot.describe()}")
        val shoot = {
            val start = SystemClock.uptimeMillis()
            cmd.shotDelaysMs().forEachIndexed { i, delay ->
                // Token-tagged so onPause can drop shots that have not fired yet
                mainHandler.postAtTime({
                    if (cameraEngine.isCaptureReady) {
                        Log.i(tag, "tag=${cmd.tag} shot=${i + 1}/${cmd.count}")
                        takePicture(cmd.videoSnapshot, cmd.withRepeating, cmd.shot, "tag=${cmd.tag} shot=${i + 1}/${cmd.count}")
                    } else {
                        Log.w(tag, "tag=${cmd.tag} shot=${i + 1}/${cmd.count} skipped: no open camera/session")
                    }
                }, captureTestToken, start + delay)
            }
        }
        if (!cmd.reconfigFirst) {
            shoot()
        } else if (!cameraEngine.recreateLegacySession {
                Log.i(tag, "tag=${cmd.tag} session reconfigured")
                shoot()
            }) {
            Log.w(tag, "tag=${cmd.tag} reconfig_first needs an open camera on the legacy pipeline, nothing done")
        }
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
        // Pinch = zoom, tap = touch AF/AE, long-press = touch AF/AE then lock 3A.
        val previewTouch = View.OnTouchListener { v, event ->
            scaleGestureDetector.onTouchEvent(event)
            // The SurfaceView is larger than the container and centred: work in container coordinates.
            val inContainer = MotionEvent.obtain(event).apply { offsetLocation(v.x, v.y) }
            previewGestureDetector.onTouchEvent(inContainer)
            inContainer.recycle()
            true
        }
        textureView.setOnTouchListener(previewTouch)
        surfaceView.setOnTouchListener(previewTouch)
    }

    private val previewGestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                evDragStartIndex = cameraEngine.manual3A.evIndex
                return true
            }
            // Vertical drag = exposure compensation: up brighter, down darker; 60% of the preview height spans the range.
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (e1 == null || e2.pointerCount > 1 || scaleGestureDetector.isInProgress) return false
                val m = cameraEngine.manual3A
                val span = m.evRange.upper - m.evRange.lower
                if (span <= 0 || previewContainer.height == 0) return false
                val drag = e1.y - e2.y
                if (abs(drag) < abs(e2.x - e1.x)) return false
                val index = evDragStartIndex + (drag / (previewContainer.height * 0.6f) * span).roundToInt()
                if (index.coerceIn(m.evRange.lower, m.evRange.upper) != m.evIndex) m.setExposureCompensation(index)
                showEvScale()
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!scaleGestureDetector.isInProgress) touchFocus(e.x, e.y, lock = false)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!scaleGestureDetector.isInProgress) {
                    cameraEngine.manual3A.reset()
                    focusOverlay.clear()
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                if (!scaleGestureDetector.isInProgress) touchFocus(e.x, e.y, lock = true)
            }
        })
    }

    /** EV index when the current preview gesture started (drag-to-expose is relative to it). */
    private var evDragStartIndex = 0

    private fun showEvScale() {
        val m = cameraEngine.manual3A
        focusOverlay.showEv(m.evIndex, m.evRange.lower, m.evRange.upper, m.evValue)
    }

    /** Tap at ([x], [y]) in the preview container → AF/AE metering box on the on-screen stream. */
    private fun touchFocus(x: Float, y: Float, lock: Boolean) {
        val size = currentPreviewSize ?: return
        if (!cameraEngine.isCaptureReady) return
        val rotation = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val chars = try {
            (getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(currentCameraId)
        } catch (e: Exception) { return }
        val point = TouchMetering.viewToBuffer(
            x, y, previewContainer.width, previewContainer.height, size.width, size.height, rotation,
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        )
        Log.d("MainActivity", "touch ($x, $y) → buffer (${point.x}, ${point.y}) lock=$lock")
        focusOverlay.showAt(x, y)
        cameraEngine.touchFocus(point, size, lock)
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
        cancelSurfaceViewWait()
        showPreviewView()
        cancelRawCapture()
        if (recorderController.isRecording) recorderController.toggleRecording()
        if (cameraEngine.isCameraBusy) {
            pendingCameraId = currentCameraId
            cameraEngine.closeCamera()
        } else {
            // Not resumed (onNewIntent arrives before onResume): onResume opens it.
            // A TextureView that just became visible is not available yet; its listener opens the camera.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && previewTargetReady()) openCamera()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.d("MainActivity", "onNewIntent: Received new intent with action = ${intent.action}")
        setIntent(intent)
        launchManager.readFromIntent(intent)
        currentCameraId = launchManager.cameraId
        // Only an explicit target_mode/mode overrides the live UI mode; legacy scripted intents
        // without those extras keep whatever mode the user is currently in.
        if (intent.hasExtra("target_mode") || intent.hasExtra("mode")) {
            currentMode = launchManager.targetMode
            applyModeUi()
        }
        closeAndReopen()
    }

    override fun onResume() {
        super.onResume()
        orientationTracker.start()
        updateUiOrientation(orientationTracker.degrees)
        if (previewTargetReady()) openCameraAfterNextDraw() // else the TextureView listener opens it once available
        // Exported: the sender is adb (shell uid)
        ContextCompat.registerReceiver(
            this, captureTestReceiver, IntentFilter(CaptureTestCommand.ACTION), ContextCompat.RECEIVER_EXPORTED
        )
        ContextCompat.registerReceiver(
            this, zoomTestReceiver, IntentFilter(CaptureTestCommand.ZOOM_ACTION), ContextCompat.RECEIVER_EXPORTED
        )
        ContextCompat.registerReceiver(
            this, flushStressReceiver,
            IntentFilter(FlushStressCommand.ACTION).apply { addAction(FlushStressCommand.STOP_ACTION) },
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    /** Pending [openCameraAfterNextDraw]; dropped by onPause. */
    private var pendingDrawOpen: ViewTreeObserver.OnDrawListener? = null

    /**
     * Warm start: after onStop the TextureView keeps its SurfaceTexture but loses its hardware layer.
     * The first draw after onResume rebuilds the layer and calls setDefaultBufferSize(view size) on
     * the SurfaceTexture. A camera opened before that draw sets the stream size first, gets reset to
     * the view size, and the session streams a different size than the transform expects: stretched
     * preview. So open once the next frame has been drawn.
     */
    private fun openCameraAfterNextDraw() {
        cancelDrawOpen()
        val root = window.decorView
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                // Listeners cannot be removed during dispatch; the post also runs after the frame (and the layer) is drawn.
                root.post {
                    if (pendingDrawOpen !== this) return@post
                    cancelDrawOpen()
                    if (previewTargetReady()) openCamera()
                }
            }
        }
        pendingDrawOpen = listener
        root.viewTreeObserver.addOnDrawListener(listener)
        root.invalidate() // resumed without having been stopped: nothing else may draw
    }

    private fun cancelDrawOpen() {
        val listener = pendingDrawOpen ?: return
        pendingDrawOpen = null
        window.decorView.viewTreeObserver.removeOnDrawListener(listener)
    }

    override fun onPause() {
        pendingCameraId = null
        cancelDrawOpen()
        unregisterReceiver(captureTestReceiver)
        unregisterReceiver(zoomTestReceiver)
        unregisterReceiver(flushStressReceiver)
        mainHandler.removeCallbacksAndMessages(captureTestToken)
        orientationTracker.stop()
        if (recorderController.isRecording) recorderController.toggleRecording()
        cancelSurfaceViewWait()
        cancelRawCapture()
        cameraEngine.closeCamera()
        super.onPause()
    }

    override fun onCameraOpened(characteristics: CameraCharacteristics) {
        activeCameraCharacteristics = characteristics
        streamConfigurator.clearSingleStreamState()
        runOnUiThread { syncZoomUi(); updateFlashUi(); focusOverlay.clear() } // engine already read CONTROL_ZOOM_RATIO_RANGE and reset to 1x

        // 0. Intercept for Direct Single Open VTS Session Re-Configuration Stress Testing
        if (launchManager.runVtsStress) {
            Log.d("MainActivity", "onCameraOpened: Entering High-Speed VTS Session Stress Mode!")
            vtsSessionTester.startVtsStress(characteristics, currentCameraId, launchManager.vtsFormatOverride)
            return
        }

        // 0.5 Feature-combination path (combo_spec intent extra / new selector)
        effectiveCombo()?.let { combo ->
            val useSurfaceView = wantsSurfaceView()
            val texture = if (useSurfaceView) null else textureView.surfaceTexture ?: return
            val previewSpec = combo.streams.firstOrNull { it.role == StreamRole.PREVIEW } ?: combo.streams.first()
            val previewSize = previewSpec.size.toSize()
            val autoVideo = combo !== launchManager.featureCombo
            currentPreviewSize = previewSize
            applyWindowHdrMode(combo.previewProfile())
            runOnUiThread {
                txtResInfo.text = combo.toItsString()
                txtHudCombo.text = "${combo.toItsString()}\n${describeFeatures(combo)} · ${if (useSurfaceView) "SurfaceView" else "TextureView"}" +
                    if (autoVideo) "\nvideo stream auto-added for VIDEO mode" else ""
                txtHudStatus.visibility = android.view.View.GONE
                applyPreviewTransform()
            }
            if (texture != null) {
                configureCombo(combo) { size ->
                    texture.setDefaultBufferSize(size.width, size.height)
                    Surface(texture)
                }
            } else {
                awaitSurfaceViewSize(previewSize) { surface -> configureCombo(combo) { surface } }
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

        launchManager.burstCommand?.let { cmd ->
            fun scheduleBurst(retriesLeft: Int) {
                if (cameraEngine.isCaptureReady) {
                    runCaptureTest(cmd)
                } else if (retriesLeft > 0) {
                    mainHandler.postDelayed({ scheduleBurst(retriesLeft - 1) }, 150)
                } else {
                    Log.w(CaptureTestCommand.LOG_TAG, "tag=${cmd.tag} start skipped: camera not ready after wait")
                }
            }
            mainHandler.postDelayed({ scheduleBurst(25) }, cmd.delayMs)
        }
    }

    /** Camera thread. */
    private fun configureCombo(combo: FeatureCombo, onScreenSurface: (Size) -> Surface) {
        val result = streamConfigurator.configureFromCombo(combo, onScreenSurface, recorderController)
        if (result.notes.isNotEmpty()) {
            runOnUiThread {
                txtHudStatus.text = result.notes.joinToString(" · ")
                txtHudStatus.visibility = android.view.View.VISIBLE
            }
        }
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
            if (pendingId != null) {
                pendingCameraId = null
                Log.d("MainActivity", "onCameraClosed: Triggering delayed open for pending camera: $pendingId")
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && previewTargetReady()) {
                    openCamera(pendingId)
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
        mainHandler.removeCallbacks(snapshotTimeout)
        recorderController.release()
        stopBackgroundThread()
        super.onDestroy()
    }
}
