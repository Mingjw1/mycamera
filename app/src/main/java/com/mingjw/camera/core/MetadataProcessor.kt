package com.mingjw.camera.core

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import com.mingjw.camera.core.combo.FpsMeter

class MetadataProcessor {

    interface MetadataListener {
        /** [fps] is null until at least two frames have arrived since the last [resetFps]. */
        fun onMetadataAvailable(result: TotalCaptureResult, fps: Double?)
    }

    private var listener: MetadataListener? = null
    private val fpsMeter = FpsMeter()

    fun setListener(listener: MetadataListener?) {
        this.listener = listener
    }

    /** Call when a new capture session starts so stale timestamps do not skew the first readings. */
    fun resetFps() = fpsMeter.reset()

    fun processResult(result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val fps = if (ts != null) fpsMeter.onTimestamp(ts) else null
        listener?.onMetadataAvailable(result, fps)
    }
}
