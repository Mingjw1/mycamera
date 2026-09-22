package com.mingjw.camera.core

import android.content.Intent
import android.hardware.camera2.CameraMetadata
import android.util.Log
import android.util.Size
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.FpsRange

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

    /** Non-null only when the intent carried a parsable `combo_spec`; selects the feature-combination path. */
    var featureCombo: FeatureCombo? = null
        private set

    /** Recording-stream size for VIDEO mode when the combo has no recorder stream (`video_width`/`video_height`). */
    var videoSize: Dim? = null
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

            featureCombo = readCombo(intent)
            val vW = intent.getIntExtra("video_width", -1)
            val vH = intent.getIntExtra("video_height", -1)
            videoSize = if (vW > 0 && vH > 0) Dim(vW, vH) else null
        }
    }

    private fun readCombo(intent: Intent): FeatureCombo? {
        val spec = intent.getStringExtra("combo_spec") ?: return null
        val fps = FpsRange(intent.getIntExtra("fps_min", 30), intent.getIntExtra("fps_max", 30))
        val combo = FeatureCombo.parseSpec(cameraId, spec, fps, eisMode, hdrProfile)
        if (combo == null) {
            Log.e("LaunchOverrideManager", "combo_spec unparsable, falling back to legacy path: '$spec'")
        } else {
            Log.d("LaunchOverrideManager", "readFromIntent: combo=${combo.toItsString()} fps=$fps")
        }
        return combo
    }

    fun clearOverrides() {
        previewSize = null
        captureSize = null
        eisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        hdrProfile = 1L
        featureCombo = null
        videoSize = null
    }
}
