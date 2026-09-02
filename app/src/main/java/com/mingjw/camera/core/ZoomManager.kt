package com.mingjw.camera.core

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log

class ZoomManager(private val characteristics: CameraCharacteristics) {

    private val activeArraySize: Rect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
    private val maxDigitalZoom: Float = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
    
    // API 30+ supports CONTROL_ZOOM_RATIO
    private val zoomRatioRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
    private val supportsZoomRatio = zoomRatioRange != null

    private var currentZoom: Float = 1.0f

    fun setZoom(zoom: Float, builder: CaptureRequest.Builder) {
        currentZoom = zoom.coerceIn(1.0f, maxDigitalZoom)
        
        if (supportsZoomRatio) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
        } else {
            // Fallback to SCALER_CROP_REGION
            val cropRect = calculateCropRect(currentZoom)
            builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
        }
    }

    private fun calculateCropRect(zoom: Float): Rect {
        val centerX = activeArraySize.centerX()
        val centerY = activeArraySize.centerY()
        val deltaX = (activeArraySize.width() / (2 * zoom)).toInt()
        val deltaY = (activeArraySize.height() / (2 * zoom)).toInt()

        return Rect(
            centerX - deltaX,
            centerY - deltaY,
            centerX + deltaX,
            centerY + deltaY
        )
    }

    fun getZoom(): Float = currentZoom
}
