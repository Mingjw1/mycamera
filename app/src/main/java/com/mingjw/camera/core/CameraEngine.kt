package com.mingjw.camera.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.app.ActivityCompat
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.JpegOrientation
import com.mingjw.camera.core.combo.OutputConfigFactory
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.VendorFps
import com.mingjw.camera.core.stress.FlushStressCommand
import com.mingjw.camera.core.stress.FlushStressRunner

class CameraEngine(private val context: Context, private val backgroundHandler: Handler) {

    private companion object {
        const val PRECAPTURE_POLL_MS = 30L
        const val PRECAPTURE_MIN_MS = 300L
        const val PRECAPTURE_TIMEOUT_MS = 3000L
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    @Volatile private var cameraOpening = false
    @Volatile private var openRequestToken = 0L
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    /** Targets of [previewRequestBuilder], for still requests that also fill them (CaptureTestCommand.withRepeating). */
    private var repeatingTargets: List<Surface> = emptyList()
    /** Configured recording stream surfaces for the current session, dynamically added during recording. */
    private var recordingSurfaces: List<Surface> = emptyList()
    @Volatile var isRecordingActive = false
        private set
    private val flushStressLock = Any()
    @Volatile private var flushStressRunner: FlushStressRunner? = null
    
    private var selectedEisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    private var selectedHdrProfile = 1L // DynamicRangeProfiles.STANDARD
    /** AE target FPS range for the legacy VIDEO pipeline; null keeps the HAL default. */
    private var selectedVideoFpsRange: Range<Int>? = null

    val zoomController = ZoomController()
    /** Touch AF/AE, EV and 3A lock on the current repeating request. */
    val manual3A: Manual3AController = Manual3AController(
        repeat = { updateRepeatingRequest() },
        captureOnce = { request -> captureSession?.capture(request, captureCallback, backgroundHandler) }
    )
    var metadataProcessor = MetadataProcessor()
    val streamManager = StreamManager(context)

    interface EngineListener {
        fun onCameraOpened(characteristics: CameraCharacteristics)
        fun onCameraClosed()
        fun onError(error: Int)
        /** createCaptureSession reported onConfigureFailed for a feature-combination session. */
        fun onSessionConfigureFailed(combo: FeatureCombo) {}
    }

    private var listener: EngineListener? = null

    fun setListener(listener: EngineListener) {
        this.listener = listener
    }

    val isCameraBusy: Boolean
        get() = cameraOpening || cameraDevice != null

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        overridePreviewSize: Size? = null,
        overrideCaptureSize: Size? = null,
        eisMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        hdrProfile: Long = 1L,
        overrideCaptureFormat: Int = ImageFormat.JPEG,
        overrideVideoSize: Size? = null,
        videoFps: Int = 30,
        /** Runs on the caller's thread after sizes are selected and before the camera is opened. */
        onSizesSelected: (() -> Unit)? = null
    ) {
        try {
            val requestToken = ++openRequestToken
            cameraOpening = true
            selectedEisMode = eisMode
            selectedHdrProfile = hdrProfile

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            zoomController.updateCamera(characteristics)
            
            // Set override sizes before selecting optimal sizes
            streamManager.setOverrideStreamFormat(overrideCaptureFormat)
            streamManager.setOverrideSizes(overridePreviewSize, overrideCaptureSize, overrideVideoSize)
            streamManager.selectOptimalSizes(characteristics, 4.0/3.0) // Default 4:3
            selectedVideoFpsRange = resolveTargetFpsRange(characteristics, videoFps)
            // The legacy VIDEO path needs a prepared MediaRecorder surface before the session is
            // configured, otherwise the first session would be preview-only and require a reconnect.
            onSizesSelected?.invoke()
            
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraOpening = false
                    if (requestToken != openRequestToken) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    listener?.onCameraOpened(characteristics)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(CaptureTestCommand.LOG_TAG, "camera $cameraId disconnected")
                    stopFlushStress("camera_error=disconnected")
                    closeCamera()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(CaptureTestCommand.LOG_TAG, "camera $cameraId error=$error")
                    stopFlushStress("camera_error=$error")
                    closeCamera()
                    listener?.onError(error)
                }
                override fun onClosed(camera: CameraDevice) {
                    super.onClosed(camera)
                    cameraOpening = false
                    Log.d("CameraEngine", "HAL CameraDevice onClosed callback completed!")
                    listener?.onCameraClosed()
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            cameraOpening = false
            Log.e("CameraEngine", "Failed to open camera", e)
            Log.e(CaptureTestCommand.LOG_TAG, "camera $cameraId open failed: ${e.message}")
        }
    }

    /**
     * Legacy pipeline. Like the Dolby Vision capture reference app, preview and recording share one
     * session: the preview and every surface in [hdrSurfaces] (the recorder) get the same
     * dynamic-range profile, and the request is also sent as session parameters, so starting a
     * recording changes nothing in the ISP pipeline. Other outputs (JPEG/YUV readers) stay STANDARD.
     */
    fun startPreview(
        previewSurface: Surface,
        otherSurfaces: List<Surface> = emptyList(),
        isVideo: Boolean = false,
        hdrSurfaces: Set<Surface> = emptySet(),
        stillSurfaces: Set<Surface> = emptySet()
    ) {
        val camera = cameraDevice ?: return
        lastLegacySession = { startPreview(previewSurface, otherSurfaces, isVideo, hdrSurfaces, stillSurfaces) }
        try {
            val template = if (isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val builder = camera.createCaptureRequest(template)
            builder.addTarget(previewSurface)
            
            // In video mode, recording surfaces are configured into session outputs but are
            // NOT added to repeating requests during idle preview. They are dynamically added
            // only when recording starts, and removed when recording stops.
            isRecordingActive = false
            recordingSurfaces = RepeatingStreamPolicy.selectLegacyRecordingTargets(otherSurfaces, stillSurfaces, isVideo)
            val targets = RepeatingStreamPolicy.selectLegacyRepeatingTargets(
                previewSurface, otherSurfaces, isVideo, stillSurfaces, isRecordingActive = false
            )
            
            previewRequestBuilder = builder
            manual3A.attach(builder, cameraManager.getCameraCharacteristics(camera.id))
            repeatingTargets = targets

            // 1. Apply Video/Preview Stabilization (EIS)
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, selectedEisMode)
            // Legacy VIDEO: apply the launch FPS range only when the camera advertises support.
            if (isVideo) selectedVideoFpsRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

            // 2. Hybrid OIS + EIS: If EIS is enabled, also enable OIS if the lens supports it
            applyOisCoop(builder, camera.id, selectedEisMode)

            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                    Log.i(CaptureTestCommand.LOG_TAG, "ready camera=${camera.id} path=legacy")
                    pendingSessionConfigured?.let { callback ->
                        pendingSessionConfigured = null
                        callback()
                    }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    pendingSessionConfigured = null
                    Log.e("CameraEngine", "Failed to configure session (hdrProfile=$selectedHdrProfile)")
                    Log.e(CaptureTestCommand.LOG_TAG, "session configure failed camera=${camera.id} path=legacy")
                }
            }

            // 3. Same 10-bit dynamic-range profile on preview + recorder; readers stay SDR
            val outputConfigs = (listOf(previewSurface) + otherSurfaces).map { surface ->
                OutputConfiguration(surface).apply {
                    dynamicRangeProfile = if (surface === previewSurface || surface in hdrSurfaces) selectedHdrProfile
                        else DynamicRangeProfiles.STANDARD
                }
            }
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputConfigs, context.mainExecutor, stateCallback
            )
            sessionConfig.setSessionParameters(builder.build())
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to start preview", e)
        }
    }

    /** Hybrid OIS + EIS: when EIS is on and the lens has OIS, turn OIS on too; otherwise force it off. */
    private fun applyOisCoop(builder: CaptureRequest.Builder, cameraId: String, stabilizationMode: Int) {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val oisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val hasOis = oisModes != null && oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (hasOis && stabilizationMode != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )
    }

    /**
     * Feature-combination path. Every OutputConfiguration comes from OutputConfigFactory so this
     * session is byte-for-byte what SessionSupportQuery asked the HAL about. The session parameters
     * are likewise built from a dedicated builder carrying only fps range + stabilization — exactly
     * the keys the query sent — while OIS / zoom / targets live on the repeating builder only.
     */
    fun startSession(combo: FeatureCombo, surfaces: List<Pair<StreamSpec, Surface>>) {
        val camera = cameraDevice ?: return
        lastLegacySession = null
        try {
            selectedEisMode = combo.stabilizationMode
            selectedHdrProfile = combo.dynamicRangeProfile

            val template = OutputConfigFactory.templateFor(combo)
            val sessionParams = camera.createCaptureRequest(template)
            OutputConfigFactory.applySessionParams(sessionParams, combo)

            val builder = camera.createCaptureRequest(template)
            OutputConfigFactory.applySessionParams(builder, combo)
            isRecordingActive = false
            recordingSurfaces = RepeatingStreamPolicy.selectComboRecordingTargets(surfaces)
            val targets = RepeatingStreamPolicy.selectComboRepeatingTargets(surfaces, isRecordingActive = false)
            targets.forEach { builder.addTarget(it) }
            repeatingTargets = targets
            applyOisCoop(builder, camera.id, combo.stabilizationMode)
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)
            previewRequestBuilder = builder
            manual3A.attach(builder, cameraManager.getCameraCharacteristics(camera.id))

            val outputs = surfaces.map { (spec, surface) ->
                OutputConfigFactory.withSurface(spec, surface, combo.dynamicRangeProfile)
            }
            val sessionConfig = android.hardware.camera2.params.SessionConfiguration(
                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                outputs,
                context.mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        Log.d("CameraEngine", "combo session configured: ${combo.toItsString()} fps=${combo.fpsRange}")
                        captureSession = session
                        metadataProcessor.resetFps()
                        updateRepeatingRequest()
                        Log.i(CaptureTestCommand.LOG_TAG, "ready camera=${camera.id} path=combo spec=${combo.toItsString()}")
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e("CameraEngine", "combo session configure FAILED: ${combo.toItsString()}")
                        Log.e(CaptureTestCommand.LOG_TAG, "session configure failed camera=${camera.id} path=combo")
                        listener?.onSessionConfigureFailed(combo)
                    }
                }
            )
            sessionConfig.setSessionParameters(sessionParams.build())
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to start combo session", e)
            listener?.onSessionConfigureFailed(combo)
        }
    }

    fun startPreviewDirectWithCallback(
        previewSurface: Surface,
        otherSurfaces: List<Surface> = emptyList(),
        onConfigured: () -> Unit,
        onConfigureFailed: () -> Unit
    ) {
        val camera = cameraDevice ?: return
        try {
            captureSession?.close() // Explicitly close active session first
            captureSession = null

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(previewSurface)
            otherSurfaces.forEach { builder.addTarget(it) }
            previewRequestBuilder = builder
            manual3A.attach(builder, cameraManager.getCameraCharacteristics(camera.id))
            repeatingTargets = listOf(previewSurface) + otherSurfaces

            val sessionSurfaces = mutableListOf(previewSurface)
            sessionSurfaces.addAll(otherSurfaces)

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
                    } catch (e: Exception) {
                        Log.e("CameraEngine", "Direct session setRepeatingRequest failed", e)
                    }
                    onConfigured()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e("CameraEngine", "Direct session configuration failed")
                    onConfigureFailed()
                }
            }

            camera.createCaptureSession(sessionSurfaces, stateCallback, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to start direct preview session", e)
            onConfigureFailed()
        }
    }

    fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to update repeating request", e)
        }
    }

    /**
     * Dynamically adds or removes the recording surface(s) from the repeating request.
     * When starting recording ([active] = true), recording surfaces are added to the repeating request.
     * When stopping recording ([active] = false), recording surfaces are removed from the repeating request.
     */
    fun setRecordingActive(active: Boolean): Boolean {
        if (isRecordingActive == active) return true
        val session = captureSession ?: return false
        val builder = previewRequestBuilder ?: return false
        if (recordingSurfaces.isEmpty()) {
            Log.w("CameraEngine", "setRecordingActive($active): no recording surfaces configured in this session")
            return false
        }

        try {
            if (active) {
                recordingSurfaces.forEach { surface ->
                    builder.addTarget(surface)
                }
                repeatingTargets = (repeatingTargets + recordingSurfaces).distinct()
            } else {
                recordingSurfaces.forEach { surface ->
                    builder.removeTarget(surface)
                }
                repeatingTargets = repeatingTargets.filter { it !in recordingSurfaces }
            }
            isRecordingActive = active
            session.setRepeatingRequest(builder.build(), captureCallback, backgroundHandler)
            Log.i(CaptureTestCommand.LOG_TAG, "recording stream state changed: active=$active repeatingTargets=${repeatingTargets.size}")
            return true
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to update repeating request for recording (active=$active)", e)
            return false
        }
    }

    /** Exact [fps, fps] range when advertised, else the narrowest advertised range reaching [fps]. Checks vendor tags (Moto) too. */
    internal fun resolveTargetFpsRange(characteristics: CameraCharacteristics, fps: Int): Range<Int>? {
        val standard = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val vendor = VendorFps.vendorRanges(characteristics).map { Range(it.lower, it.upper) }
        val ranges = (standard + vendor).distinct()
        if (ranges.isEmpty()) return null
        val exact = Range(fps, fps)
        if (ranges.any { it == exact }) return exact
        return ranges.filter { it.lower <= fps && it.upper >= fps }.minByOrNull { it.upper - it.lower }
    }

    /** Starts a flush stress run against the currently configured preview session. */
    fun startFlushStress(cmd: FlushStressCommand, stillSurface: Surface?): Boolean {
        val camera = cameraDevice ?: return false
        val session = captureSession ?: return false
        val builder = previewRequestBuilder ?: return false
        val targets = repeatingTargets
        if (targets.isEmpty()) return false

        val characteristics = try {
            cameraManager.getCameraCharacteristics(camera.id)
        } catch (e: Exception) {
            Log.e(FlushStressCommand.LOG_TAG, "tag=${cmd.tag} failed to read camera characteristics", e)
            return false
        }

        lateinit var runner: FlushStressRunner
        synchronized(flushStressLock) {
            if (flushStressRunner != null ||
                cameraDevice !== camera ||
                captureSession !== session ||
                previewRequestBuilder !== builder
            ) {
                return false
            }
            runner = FlushStressRunner(
                cmd = cmd,
                handler = backgroundHandler,
                camera = camera,
                session = session,
                characteristics = characteristics,
                previewBuilder = builder,
                repeatingTargets = targets,
                stillSurface = stillSurface,
                repeatCallback = captureCallback,
                onFinished = {
                    synchronized(flushStressLock) {
                        if (flushStressRunner === runner) flushStressRunner = null
                    }
                }
            )
            flushStressRunner = runner
        }
        runner.start()
        return true
    }

    /** Stops an active flush stress run; safe to call from the UI or camera callback thread. */
    fun stopFlushStress(reason: String) {
        val runner = synchronized(flushStressLock) { flushStressRunner }
        runner?.stop(reason)
    }

    private val captureCallback: CameraCaptureSession.CaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastAeState = result.get(CaptureResult.CONTROL_AE_STATE)
            manual3A.onResult(result)
            metadataProcessor.processResult(result)
        }
    }

    /** CONTROL_AE_STATE of the latest preview result (precapture sequence). */
    @Volatile private var lastAeState: Int? = null
    /** The preview AE mode was changed for an auto flash precapture: back to ON after the shot. */
    @Volatile private var restorePreviewAe = false

    /** Clockwise device angle (0/90/180/270) from DeviceOrientationTracker; UNKNOWN reads as upright portrait. */
    var deviceOrientationProvider: () -> Int = { JpegOrientation.ORIENTATION_UNKNOWN }

    /**
     * Orientation that makes a capture upright for how the device is held right now — used for
     * both JPEG_ORIENTATION and MediaRecorder.setOrientationHint, so files match the preview.
     */
    fun currentCaptureOrientation(): Int {
        val id = cameraDevice?.id ?: return 0
        val characteristics = cameraManager.getCameraCharacteristics(id)
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val frontFacing = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return JpegOrientation.fromDeviceOrientation(sensorOrientation, deviceOrientationProvider(), frontFacing)
    }

    /**
     * [videoSnapshot]: TEMPLATE_VIDEO_SNAPSHOT instead of TEMPLATE_STILL_CAPTURE.
     * [withRepeating]: the request also fills the targets of the repeating request.
     * [options]: flash / manual exposure / capture intent / vendor tag of the request (ShotOptions);
     * with options.precapture the AE precapture sequence runs on the preview first.
     * [label]: "tag=.. shot=i/N", in every "CaptureTest" line of this shot.
     */
    fun takePicture(
        captureSurface: Surface,
        videoSnapshot: Boolean = false,
        withRepeating: Boolean = false,
        options: ShotOptions = ShotOptions(),
        label: String = "tag=ui shot=1/1",
        onStillCaptureCompleted: ((TotalCaptureResult) -> Unit)? = null,
        onStillCaptureFailed: (() -> Unit)? = null
    ) {
        if (cameraDevice == null || captureSession == null) {
            Log.w(CaptureTestCommand.LOG_TAG, "$label skipped: no camera/session")
            onStillCaptureFailed?.invoke()
            return
        }
        if (options.precapture) {
            runPrecapture(label, options.flashMode == ShotOptions.FlashMode.AUTO) {
                submitStill(
                    captureSurface,
                    videoSnapshot,
                    withRepeating,
                    options,
                    label,
                    onStillCaptureCompleted,
                    onStillCaptureFailed
                )
            }
        } else {
            submitStill(
                captureSurface,
                videoSnapshot,
                withRepeating,
                options,
                label,
                onStillCaptureCompleted,
                onStillCaptureFailed
            )
        }
    }

    /**
     * AE precapture on the preview (AE_PRECAPTURE_TRIGGER START), then [then] once the AE settled
     * (CONVERGED / FLASH_REQUIRED / LOCKED, after PRECAPTURE was seen) or after 3 s; on the camera thread.
     */
    private fun runPrecapture(label: String, autoFlash: Boolean, then: () -> Unit) {
        val session = captureSession
        val builder = previewRequestBuilder
        if (session == null || builder == null) {
            then()
            return
        }
        try {
            if (autoFlash) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                restorePreviewAe = true
                updateRepeatingRequest()
            }
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session.capture(builder.build(), captureCallback, backgroundHandler)
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
        } catch (e: Exception) {
            Log.e(CaptureTestCommand.LOG_TAG, "$label precapture failed: ${e.message}")
            then()
            return
        }
        val start = SystemClock.uptimeMillis()
        var seenPrecapture = false
        val poll = object : Runnable {
            override fun run() {
                val state = lastAeState
                if (state == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                    seenPrecapture = true
                }
                val settled = state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    state == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    state == CaptureResult.CONTROL_AE_STATE_LOCKED
                val elapsed = SystemClock.uptimeMillis() - start
                if ((settled && (seenPrecapture || elapsed > PRECAPTURE_MIN_MS)) || elapsed > PRECAPTURE_TIMEOUT_MS) {
                    Log.i(CaptureTestCommand.LOG_TAG, "$label precapture done ae_state=$state ${elapsed}ms")
                    then()
                } else {
                    backgroundHandler.postDelayed(this, PRECAPTURE_POLL_MS)
                }
            }
        }
        backgroundHandler.postDelayed(poll, PRECAPTURE_POLL_MS)
    }

    private fun submitStill(
        captureSurface: Surface,
        videoSnapshot: Boolean,
        withRepeating: Boolean,
        options: ShotOptions,
        label: String,
        onStillCaptureCompleted: ((TotalCaptureResult) -> Unit)?,
        onStillCaptureFailed: (() -> Unit)?
    ) {
        val camera = cameraDevice
        val session = captureSession
        if (camera == null || session == null) {
            Log.w(CaptureTestCommand.LOG_TAG, "$label skipped: no camera/session")
            return
        }
        try {
            val characteristics = cameraManager.getCameraCharacteristics(camera.id)
            val template = if (videoSnapshot) CameraDevice.TEMPLATE_VIDEO_SNAPSHOT else CameraDevice.TEMPLATE_STILL_CAPTURE
            val builder = camera.createCaptureRequest(template)
            builder.addTarget(captureSurface)
            if (withRepeating) {
                repeatingTargets.filter { it != captureSurface }.forEach { builder.addTarget(it) }
            }

            // Orientation from the motion sensors (UI is locked to portrait, so display rotation is useless here)
            val jpegOrientation = currentCaptureOrientation()
            Log.d("CameraEngine", "takePicture: device=${deviceOrientationProvider()} → JPEG_ORIENTATION=$jpegOrientation ${options.describe()}")
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)

            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)

            // Session keys must match the preview request: a still request with different values (e.g. the
            // STILL_CAPTURE template's stabilization OFF vs. the preview's PREVIEW_STABILIZATION) makes the HAL
            // answer isReconfigurationRequired=true, and the framework drains + reconfigures the whole session
            // around the capture — and again when preview resumes — which flashes the preview.
            previewRequestBuilder?.let { preview ->
                characteristics.availableSessionKeys?.forEach { key -> copyKey(preview, builder, key) }
            }
            // Touch AF/AE, EV and 3A lock of the preview, then the shot settings (what was asked for) on top.
            manual3A.applyToStill(builder)
            applyShotOptions(builder, characteristics, options, label)

            val requested = SystemClock.uptimeMillis()
            // A video snapshot is interleaved with the recording repeating request. Stopping it
            // would briefly pause the video; a still capture can coexist with the repeating request.
            if (!videoSnapshot) session.stopRepeating()
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    Log.i(CaptureTestCommand.LOG_TAG, "$label onCaptureStarted frame=$frameNumber ts=$timestamp")
                }
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    Log.i(CaptureTestCommand.LOG_TAG, "$label onCaptureCompleted frame=${result.frameNumber} " +
                        "latency=${SystemClock.uptimeMillis() - requested}ms ae_mode=${result.get(CaptureResult.CONTROL_AE_MODE)} " +
                        "ae_state=${result.get(CaptureResult.CONTROL_AE_STATE)} flash_state=${result.get(CaptureResult.FLASH_STATE)} " +
                        "intent=${result.get(CaptureResult.CONTROL_CAPTURE_INTENT)} " +
                        "physical=${result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"}")
                    onStillCaptureCompleted?.invoke(result)
                    restartPreview()
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    Log.e(CaptureTestCommand.LOG_TAG, "$label onCaptureFailed frame=${failure.frameNumber} reason=${failure.reason} " +
                        "imageCaptured=${failure.wasImageCaptured()}")
                    onStillCaptureFailed?.invoke()
                    restartPreview()
                }
                override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                    Log.e(CaptureTestCommand.LOG_TAG, "$label onCaptureBufferLost frame=$frameNumber")
                    onStillCaptureFailed?.invoke()
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to take picture", e)
            Log.e(CaptureTestCommand.LOG_TAG, "$label error ${e.javaClass.simpleName}: ${e.message}")
            onStillCaptureFailed?.invoke()
        }
    }

    private fun applyShotOptions(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics,
        options: ShotOptions,
        label: String
    ) {
        if (options.flashMode != ShotOptions.FlashMode.OFF) {
            if (characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                when (options.flashMode) {
                    ShotOptions.FlashMode.ALWAYS -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    }
                    ShotOptions.FlashMode.SINGLE -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    }
                    ShotOptions.FlashMode.AUTO -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                    }
                    ShotOptions.FlashMode.OFF -> {}
                }
            } else {
                Log.w(CaptureTestCommand.LOG_TAG, "$label flash requested but the camera has no flash unit")
            }
        }
        if (options.manual || options.controlOff) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, options.exposureNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, options.iso)
        }
        if (options.controlOff) {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
        }
        options.captureIntent?.let { builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, it) }
        val vendorKey = options.vendorKey
        if (vendorKey != null) {
            if (characteristics.availableCaptureRequestKeys.none { it.name == vendorKey }) {
                Log.w(CaptureTestCommand.LOG_TAG, "$label vendor key $vendorKey not listed by the camera, set anyway")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.set(CaptureRequest.Key(vendorKey, ByteArray::class.java), (options.vendorValue ?: "").toByteArray())
            } else {
                Log.w(CaptureTestCommand.LOG_TAG, "$label vendor keys need API 29")
            }
        }
    }

    /** After a still capture: the preview AE mode back to ON if a precapture changed it, then the repeating request. */
    private fun restartPreview() {
        if (restorePreviewAe) {
            restorePreviewAe = false
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }
        updateRepeatingRequest()
    }

    private fun <T> copyKey(from: CaptureRequest.Builder, to: CaptureRequest.Builder, key: CaptureRequest.Key<T>) {
        to.set(key, from.get(key))
    }

    /** True while a device and a configured session exist, i.e. takePicture() will issue a request. */
    val isCaptureReady: Boolean get() = cameraDevice != null && captureSession != null

    /** Last legacy startPreview() call, replayed by [recreateLegacySession]. */
    private var lastLegacySession: (() -> Unit)? = null
    /** Called once after the next legacy session is configured (its repeating request already sent). */
    private var pendingSessionConfigured: (() -> Unit)? = null

    /**
     * Test hook (CaptureTestCommand.reconfigFirst): recreates the legacy session with the same streams,
     * like an app reconfiguring right before a capture. False on the feature-combination path.
     * The streams are unchanged, so cameraserver skips the HAL configureStreams call ("SKIPPING CONFIG");
     * the HAL only sees the repeating request stop and restart.
     */
    fun recreateLegacySession(onConfigured: () -> Unit): Boolean {
        val restart = lastLegacySession ?: return false
        if (cameraDevice == null) return false
        pendingSessionConfigured = onConfigured
        restart()
        return true
    }

    /**
     * Touch AF/AE at [point] (normalized in the [bufferSize] stream, see TouchMetering.viewToBuffer);
     * [lock]: lock AE/AWB/AF once it settled (long-press).
     */
    fun touchFocus(point: TouchMetering.Point, bufferSize: Size, lock: Boolean) {
        val region = zoomController.meteringRegion() ?: return
        val box = TouchMetering.meteringBox(
            point, region.left, region.top, region.width(), region.height(), bufferSize.width, bufferSize.height
        )
        manual3A.touch(
            MeteringRectangle(box.left, box.top, box.width, box.height, MeteringRectangle.METERING_WEIGHT_MAX),
            lockWhenSettled = lock
        )
    }

    fun setZoom(zoom: Float) {
        val builder = previewRequestBuilder ?: return
        zoomController.applyZoom(zoom, builder)
        updateRepeatingRequest()
    }

    fun hasFlashUnit(cameraId: String? = cameraDevice?.id): Boolean {
        val id = cameraId ?: return false
        return try {
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (e: Exception) {
            false
        }
    }

    fun closeCamera() {
        openRequestToken++
        cameraOpening = false
        stopFlushStress("camera closed")
        restorePreviewAe = false
        manual3A.detach()
        lastLegacySession = null
        pendingSessionConfigured = null
        isRecordingActive = false
        recordingSurfaces = emptyList()
        selectedVideoFpsRange = null
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        streamManager.release()
    }
}
