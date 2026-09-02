package com.mingjw.camera.core

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log

/**
 * Manages zoom logic across multiple physical cameras.
 */
class ZoomController {

    companion object {
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 10.0f
        
        // Thresholds for switching physical cameras
        const val THRESHOLD_UW_TO_MAIN = 1.0f
        const val THRESHOLD_MAIN_TO_TELE = 3.5f
    }

    private var currentZoom = 1.0f
    private var activeCharacteristics: CameraCharacteristics? = null

    fun updateCamera(characteristics: CameraCharacteristics) {
        this.activeCharacteristics = characteristics
    }

    /**
     * Calculates which camera ID should be used for a given zoom level.
     */
    fun getTargetCameraId(zoom: Float, currentId: String): String {
        if (currentId == "1" || currentId == "4") return currentId // Don't auto-switch for Front or Logical
        
        return when {
            zoom < THRESHOLD_UW_TO_MAIN -> "2" // Ultra Wide
            zoom < THRESHOLD_MAIN_TO_TELE -> "0" // Main
            else -> "3" // Tele
        }
    }

    /**
     * Applies zoom to the capture request builder.
     * Maps the global zoom (0.5x-10x) to the camera's local zoom.
     */
    fun applyZoom(globalZoom: Float, builder: CaptureRequest.Builder, cameraId: String) {
        this.currentZoom = globalZoom
        val characteristics = activeCharacteristics ?: return

        // 1. Calculate relative zoom for the specific sensor
        val relativeZoom = when (cameraId) {
            "2" -> globalZoom / 0.5f
            "0" -> globalZoom / 1.0f
            "3" -> globalZoom / 3.5f
            else -> globalZoom
        }

        // 2. Apply using modern API if available
        val zoomRatioRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        if (zoomRatioRange != null) {
            val clampedZoom = relativeZoom.coerceIn(zoomRatioRange.lower, zoomRatioRange.upper)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            // Fallback to Crop Region
            val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
            val cropRect = calculateCropRect(relativeZoom, activeArray)
            builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect)
        }
    }

    private fun calculateCropRect(relativeZoom: Float, activeArray: Rect): Rect {
        val centerX = activeArray.centerX()
        val centerY = activeArray.centerY()
        val deltaX = (activeArray.width() / (2 * relativeZoom)).toInt()
        val deltaY = (activeArray.height() / (2 * relativeZoom)).toInt()

        return Rect(
            centerX - deltaX,
            centerY - deltaY,
            centerX + deltaX,
            centerY + deltaY
        )
    }

    fun getGlobalZoom() = currentZoom
}
