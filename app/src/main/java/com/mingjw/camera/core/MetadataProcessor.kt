package com.mingjw.camera.core

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Log

class MetadataProcessor {

    interface MetadataListener {
        fun onMetadataAvailable(result: TotalCaptureResult)
    }

    private var listener: MetadataListener? = null

    fun setListener(listener: MetadataListener?) {
        this.listener = listener
    }

    fun processResult(result: TotalCaptureResult) {
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        
        // Extract active physical ID for multi-camera validation
        val activePhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        
        listener?.onMetadataAvailable(result)
    }
}
