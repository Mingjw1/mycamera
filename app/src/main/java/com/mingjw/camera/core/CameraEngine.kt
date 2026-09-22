package com.mingjw.camera.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.os.Build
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

    fun startPreview(previewSurface: Surface, otherSurfaces: List<Surface> = emptyList(), isVideo: Boolean = false) {
        val camera = cameraDevice ?: return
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

            zoomController.applyZoom(zoomController.getGlobalZoom(), builder, camera.id)

            val sessionSurfaces = mutableListOf(previewSurface)
            sessionSurfaces.addAll(otherSurfaces)

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e("CameraEngine", "Failed to configure session")
                }
            }

            // 3. Modern 10-bit HDR Configuration via OutputConfiguration & SessionConfiguration
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && selectedHdrProfile != 1L) {
                val outputConfigs = mutableListOf<android.hardware.camera2.params.OutputConfiguration>()
                
                val previewConfig = android.hardware.camera2.params.OutputConfiguration(previewSurface)
                previewConfig.dynamicRangeProfile = selectedHdrProfile
                outputConfigs.add(previewConfig)

                otherSurfaces.forEach { surface ->
                    val otherConfig = android.hardware.camera2.params.OutputConfiguration(surface)
                    otherConfig.dynamicRangeProfile = selectedHdrProfile
                    outputConfigs.add(otherConfig)
                }

                val sessionConfig = android.hardware.camera2.params.SessionConfiguration(
                    android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                    outputConfigs,
                    context.mainExecutor,
                    stateCallback
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                camera.createCaptureSession(sessionSurfaces, stateCallback, backgroundHandler)
            }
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
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder, camera.id)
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

    fun takePicture(captureSurface: Surface) {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        try {
            val characteristics = cameraManager.getCameraCharacteristics(camera.id)
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(captureSurface)
            
            // Fix rotation (reference algorithm from the SENSOR_ORIENTATION docs)
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val frontFacing = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val jpegOrientation = JpegOrientation.compute(sensorOrientation, getDeviceRotation(), frontFacing)
            Log.d("CameraEngine", "takePicture: sensor=$sensorOrientation display=${getDeviceRotation()} front=$frontFacing → JPEG_ORIENTATION=$jpegOrientation")
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder, camera.id)
            
            session.stopRepeating()
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    updateRepeatingRequest()
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    updateRepeatingRequest()
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to take picture", e)
        }
    }

    private fun getDeviceRotation(): Int {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val rotation = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        return when (rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    fun setZoom(zoom: Float, cameraId: String) {
        val builder = previewRequestBuilder ?: return
        zoomController.applyZoom(zoom, builder, cameraId)
        updateRepeatingRequest()
    }

    fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        streamManager.release()
    }
}
