package com.mingjw.camera.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.*
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.app.ActivityCompat

class CameraEngine(private val context: Context, private val backgroundHandler: Handler) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    
    val zoomController = ZoomController()
    var metadataProcessor = MetadataProcessor()
    val streamManager = StreamManager(context)

    interface EngineListener {
        fun onCameraOpened(characteristics: CameraCharacteristics)
        fun onCameraClosed()
        fun onError(error: Int)
    }

    private var listener: EngineListener? = null

    fun setListener(listener: EngineListener) {
        this.listener = listener
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        overridePreviewSize: Size? = null,
        overrideCaptureSize: Size? = null
    ) {
        try {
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
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder, camera.id)

            val sessionSurfaces = mutableListOf(previewSurface)
            sessionSurfaces.addAll(otherSurfaces)

            camera.createCaptureSession(sessionSurfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e("CameraEngine", "Failed to configure session")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to start preview", e)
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
            
            // Fix rotation
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val deviceRotation = getDeviceRotation()
            val jpegOrientation = (sensorOrientation + deviceRotation + 270) % 360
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
