package com.mingjw.camera.core

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Range

/**
 * Zoom for the currently open camera. The range is whatever the HAL reports in
 * CONTROL_ZOOM_RATIO_RANGE — on a logical multi-camera with an ultra-wide that starts below 1x —
 * and every camera open starts at 1x. Physical-camera switching inside the range is the HAL's job.
 */
class ZoomController {

    private var currentZoom = 1.0f
    private var activeCharacteristics: CameraCharacteristics? = null

    var zoomRange: Range<Float> = Range(1.0f, 1.0f)
        private set

    /** New camera: read its zoom range from the HAL and reset to 1x (clamped into the range). */
    fun updateCamera(characteristics: CameraCharacteristics) {
        activeCharacteristics = characteristics
        zoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            ?: Range(1.0f, characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
        currentZoom = 1.0f.coerceIn(zoomRange.lower, zoomRange.upper)
        Log.d("ZoomController", "zoom range ${zoomRange.lower}x..${zoomRange.upper}x, start ${currentZoom}x")
    }

    /** Clamps [zoom] into the HAL range and writes it to the request. */
    fun applyZoom(zoom: Float, builder: CaptureRequest.Builder) {
        val characteristics = activeCharacteristics ?: return
        currentZoom = zoom.coerceIn(zoomRange.lower, zoomRange.upper)
        if (characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
        } else {
            // Pre-API-30 HAL: emulate with a centered crop region.
            val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            builder.set(CaptureRequest.SCALER_CROP_REGION, calculateCropRect(currentZoom, activeArray))
        }
    }

    /**
     * The zoomed field of view in the 3A-region coordinate system: with CONTROL_ZOOM_RATIO the
     * regions are relative to the zoomed FOV mapped onto the whole active array; otherwise they are
     * active-array coordinates and the FOV is the crop region.
     */
    fun meteringRegion(): Rect? {
        val characteristics = activeCharacteristics ?: return null
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val full = Rect(0, 0, active.width(), active.height())
        return if (characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) full
            else calculateCropRect(currentZoom, full)
    }

    private fun calculateCropRect(zoom: Float, activeArray: Rect): Rect {
        val centerX = activeArray.centerX()
        val centerY = activeArray.centerY()
        val deltaX = (activeArray.width() / (2 * zoom)).toInt()
        val deltaY = (activeArray.height() / (2 * zoom)).toInt()
        return Rect(centerX - deltaX, centerY - deltaY, centerX + deltaX, centerY + deltaY)
    }

    fun getGlobalZoom() = currentZoom
}
