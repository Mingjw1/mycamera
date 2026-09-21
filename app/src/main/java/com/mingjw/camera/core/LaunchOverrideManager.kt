package com.mingjw.camera.core

import android.content.Intent
import android.hardware.camera2.CameraMetadata
import android.util.Log
import android.util.Size

class LaunchOverrideManager {
    var cameraId: String = "0"
        private set
    var previewSize: Size? = null
        private set
    var captureSize: Size? = null
        private set
    var eisMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        private set
    var hdrProfile: Long = 1L // STANDARD
        private set
    var streamCombo: Int = 0
        private set
    var syncSwitch: Boolean = false
        private set
    var runVtsStress: Boolean = false
        private set

    fun readFromIntent(intent: Intent) {
        val intentCameraId = intent.getStringExtra("camera_id")
        Log.d("LaunchOverrideManager", "readFromIntent: intentCameraId = $intentCameraId")
        if (intentCameraId != null) {
            cameraId = intentCameraId
            val pWidth = intent.getIntExtra("preview_width", -1)
            val pHeight = intent.getIntExtra("preview_height", -1)
            val cWidth = intent.getIntExtra("capture_width", -1)
            val cHeight = intent.getIntExtra("capture_height", -1)
            
            eisMode = intent.getIntExtra("eis_mode", CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            hdrProfile = intent.getLongExtra("hdr_profile", 1L)
            streamCombo = intent.getIntExtra("stream_combo", 0)
            syncSwitch = intent.getBooleanExtra("sync_switch", false)
            runVtsStress = intent.getBooleanExtra("run_vts_stress", false)

            Log.d("LaunchOverrideManager", "readFromIntent: parsed pSize=${pWidth}x${pHeight}, cSize=${cWidth}x${cHeight}, eis=$eisMode, hdr=$hdrProfile, combo=$streamCombo, sync=$syncSwitch, vts=$runVtsStress")

            previewSize = if (pWidth > 0 && pHeight > 0) Size(pWidth, pHeight) else null
            captureSize = if (cWidth > 0 && cHeight > 0) Size(cWidth, cHeight) else null
        }
    }

    fun clearOverrides() {
        previewSize = null
        captureSize = null
        eisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        hdrProfile = 1L
    }
}
