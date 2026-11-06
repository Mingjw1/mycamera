package com.mingjw.camera.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.app.ActivityCompat
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.JpegOrientation
import com.mingjw.camera.core.combo.OutputConfigFactory
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec

class CameraEngine(private val context: Context, private val backgroundHandler: Handler) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    
    private var selectedEisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    private var selectedHdrProfile = 1L // DynamicRangeProfiles.STANDARD

    val zoomController = ZoomController()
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

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        overridePreviewSize: Size? = null,
        overrideCaptureSize: Size? = null,
        eisMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        hdrProfile: Long = 1L
    ) {
        try {
            selectedEisMode = eisMode
            selectedHdrProfile = hdrProfile

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            zoomController.updateCamera(characteristics)
            
            // Set override sizes before selecting optimal sizes
            streamManager.setOverrideSizes(overridePreviewSize, overrideCaptureSize, null)
            streamManager.selectOptimalSizes(characteristics, 4.0/3.0) // Default 4:3
            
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
                override fun onClosed(camera: CameraDevice) {
                    super.onClosed(camera)
                    Log.d("CameraEngine", "HAL CameraDevice onClosed callback completed!")
                    listener?.onCameraClosed()
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to open camera", e)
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
        hdrSurfaces: Set<Surface> = emptySet()
    ) {
        val camera = cameraDevice ?: return
        lastLegacySession = { startPreview(previewSurface, otherSurfaces, isVideo, hdrSurfaces) }
        try {
            val template = if (isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val builder = camera.createCaptureRequest(template)
            builder.addTarget(previewSurface)
            
            // Only add other surfaces to repeating request if we are in video mode (e.g., recording surface)
            if (isVideo) {
                otherSurfaces.forEach { builder.addTarget(it) }
            }
            
            previewRequestBuilder = builder

            // 1. Apply Video/Preview Stabilization (EIS)
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, selectedEisMode)

            // 2. Hybrid OIS + EIS: If EIS is enabled, also enable OIS if the lens supports it
            applyOisCoop(builder, camera.id, selectedEisMode)

            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                    pendingSessionConfigured?.let { callback ->
                        pendingSessionConfigured = null
                        callback()
                    }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    pendingSessionConfigured = null
                    Log.e("CameraEngine", "Failed to configure session (hdrProfile=$selectedHdrProfile)")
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
            surfaces.filter { it.first.role != StreamRole.STILL }.forEach { builder.addTarget(it.second) }
            applyOisCoop(builder, camera.id, combo.stabilizationMode)
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)
            previewRequestBuilder = builder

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
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e("CameraEngine", "combo session configure FAILED: ${combo.toItsString()}")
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

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            metadataProcessor.processResult(result)
        }
    }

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

    fun takePicture(captureSurface: Surface) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        try {
            val characteristics = cameraManager.getCameraCharacteristics(camera.id)
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(captureSurface)
            
            // Orientation from the motion sensors (UI is locked to portrait, so display rotation is useless here)
            val jpegOrientation = currentCaptureOrientation()
            Log.d("CameraEngine", "takePicture: device=${deviceOrientationProvider()} → JPEG_ORIENTATION=$jpegOrientation")
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder)

            // Session keys must match the preview request: a still request with different values (e.g. the
            // STILL_CAPTURE template's stabilization OFF vs. the preview's PREVIEW_STABILIZATION) makes the HAL
            // answer isReconfigurationRequired=true, and the framework drains + reconfigures the whole session
            // around the capture — and again when preview resumes — which flashes the preview.
            previewRequestBuilder?.let { preview ->
                characteristics.availableSessionKeys?.forEach { key -> copyKey(preview, builder, key) }
            }

            session.stopRepeating()
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    Log.d("CameraEngine", "takePicture: onCaptureCompleted frame=${result.frameNumber}")
                    updateRepeatingRequest()
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    Log.e("CameraEngine", "takePicture: onCaptureFailed frame=${failure.frameNumber} reason=${failure.reason} " +
                        "imageCaptured=${failure.wasImageCaptured()}")
                    updateRepeatingRequest()
                }
                override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                    Log.e("CameraEngine", "takePicture: onCaptureBufferLost frame=$frameNumber")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to take picture", e)
        }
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

    fun setZoom(zoom: Float) {
        val builder = previewRequestBuilder ?: return
        zoomController.applyZoom(zoom, builder)
        updateRepeatingRequest()
    }

    fun closeCamera() {
        lastLegacySession = null
        pendingSessionConfigured = null
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        streamManager.release()
    }
}
