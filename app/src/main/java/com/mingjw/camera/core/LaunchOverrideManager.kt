package com.mingjw.camera.core

import android.content.Intent
import android.os.Build
import android.hardware.camera2.CameraMetadata
import android.graphics.ImageFormat
import android.hardware.camera2.params.DynamicRangeProfiles
import android.util.Log
import android.util.Size
import com.mingjw.camera.CameraMode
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
    var vtsFormatOverride: Int? = null
        private set
    var burstCommand: CaptureTestCommand? = null
        private set
    var flash: Boolean = false
        private set
    var caseId: String? = null
        private set
    var captureFormat: Int = ImageFormat.JPEG
        private set

    /** Non-null only when the intent carried a parsable `combo_spec`; selects the feature-combination path. */
    var featureCombo: FeatureCombo? = null
        private set

    /** Recording-stream size for VIDEO mode when the combo has no recorder stream (`video_width`/`video_height`). */
    var videoSize: Dim? = null
        private set

    /** Target runtime mode requested by the launcher (`target_mode` / `mode`); PHOTO unless explicitly VIDEO. */
    var targetMode: CameraMode = CameraMode.PHOTO
        private set

    /** Target recording frame rate for legacy VIDEO mode (`video_fps`, fallback `fps_max`, default 30). */
    var videoFps: Int = 30
        private set

    fun readFromIntent(intent: Intent) {
        // target_mode / mode are parsed even without camera_id so adb probes like
        // `am start --es target_mode video` still open the viewfinder in the requested mode.
        targetMode = parseTargetMode(intent)
        videoFps = parseVideoFps(intent)
        Log.d("LaunchOverrideManager", "readFromIntent: targetMode=$targetMode videoFps=$videoFps")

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
            val fmt = intent.getIntExtra("vts_format", -1)
            vtsFormatOverride = if (fmt > 0) fmt else null

            Log.d("LaunchOverrideManager", "readFromIntent: parsed pSize=${pWidth}x${pHeight}, cSize=${cWidth}x${cHeight}, eis=$eisMode, hdr=$hdrProfile, combo=$streamCombo, sync=$syncSwitch, vts=$runVtsStress")

            previewSize = if (pWidth > 0 && pHeight > 0) Size(pWidth, pHeight) else null
            captureSize = if (cWidth > 0 && cHeight > 0) Size(cWidth, cHeight) else null

            featureCombo = readCombo(intent)
            val vW = intent.getIntExtra("video_width", -1)
            val vH = intent.getIntExtra("video_height", -1)
            videoSize = if (vW > 0 && vH > 0) Dim(vW, vH) else null
            flash = intent.getBooleanExtra("flash", false)
            caseId = intent.getStringExtra("case_id")

            val fmtStr = intent.getStringExtra("capture_format")?.lowercase()
            captureFormat = when (fmtStr) {
                "jpeg_r", "jpegr", "ultrahdr" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) 0x1005 else ImageFormat.JPEG
                "heic", "heif" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ImageFormat.HEIC else ImageFormat.JPEG
                "raw" -> ImageFormat.RAW_SENSOR
                "yuv" -> ImageFormat.YUV_420_888
                else -> intent.getIntExtra("capture_format", ImageFormat.JPEG)
            }

            val burstCount = intent.getIntExtra("burst_count", -1)
            burstCommand = if (burstCount > 0) {
                CaptureTestCommand(
                    count = burstCount,
                    intervalMs = intent.getIntExtra("burst_interval_ms", 0).coerceAtLeast(0).toLong(),
                    delayMs = intent.getIntExtra("burst_delay_ms", 600).coerceAtLeast(0).toLong(),
                    videoSnapshot = intent.getBooleanExtra("burst_video_snapshot", false),
                    withRepeating = intent.getBooleanExtra("burst_with_repeating", false),
                    shot = ShotOptions(
                        flashMode = if (intent.getBooleanExtra("burst_flash", flash)) ShotOptions.FlashMode.ALWAYS
                            else ShotOptions.FlashMode.OFF
                    ),
                    tag = caseId?.takeIf { it.isNotBlank() } ?: "AppBurst"
                )
            } else null
        }
    }

    @Suppress("DEPRECATION")
    private fun parseTargetMode(intent: Intent): CameraMode {
        for (key in TARGET_MODE_KEYS) {
            parseTargetModeValue(intent.extras?.get(key))?.let { return it }
        }
        return CameraMode.PHOTO
    }

    private fun parseVideoFps(intent: Intent): Int {
        val fps = when {
            intent.hasExtra("video_fps") -> intent.getIntExtra("video_fps", 30)
            intent.hasExtra("fps_max") -> intent.getIntExtra("fps_max", 30)
            else -> 30
        }
        return if (fps > 0) fps else 30
    }

    companion object {
        private val TARGET_MODE_KEYS = listOf("target_mode", "mode")

        /**
         * Parses one target-mode extra value: "video"/"VIDEO"/"1"/true/1 -> VIDEO,
         * "photo"/"PHOTO"/"0"/false/0 -> PHOTO, anything else -> null (caller falls through/defaults).
         * Exposed for JVM unit tests because android.content.Intent is a stub there.
         */
        fun parseTargetModeValue(value: Any?): CameraMode? = when (value) {
            null -> null
            is Number -> when (value.toInt()) {
                1 -> CameraMode.VIDEO
                0 -> CameraMode.PHOTO
                else -> null
            }
            is Boolean -> if (value) CameraMode.VIDEO else CameraMode.PHOTO
            is String -> when (value.trim().lowercase()) {
                "video", "1", "true", "record", "recording" -> CameraMode.VIDEO
                "photo", "0", "false" -> CameraMode.PHOTO
                else -> null
            }
            else -> null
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
        targetMode = CameraMode.PHOTO
        previewSize = null
        captureSize = null
        eisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        hdrProfile = 1L
        featureCombo = null
        videoSize = null
    }

    fun applySaved(saved: SelectionPrefs.Saved) {
        cameraId = saved.combo.cameraId
        featureCombo = saved.combo
        eisMode = saved.combo.stabilizationMode
        hdrProfile = saved.combo.dynamicRangeProfile
        videoSize = saved.videoSize
    }

    fun applyQuickSettings(cameraId: String, hdrProfile: Long, eisMode: Int) {
        this.cameraId = cameraId
        this.hdrProfile = hdrProfile
        this.eisMode = eisMode
        featureCombo = featureCombo?.copy(
            cameraId = cameraId,
            stabilizationMode = eisMode,
            dynamicRangeProfile = hdrProfile,
            streams = featureCombo!!.streams.map { stream ->
                stream.copy(
                    hlg10 = hdrProfile != DynamicRangeProfiles.STANDARD &&
                        stream.format != ImageFormat.RAW_SENSOR &&
                        stream.format != ImageFormat.JPEG &&
                        stream.format != ImageFormat.JPEG_R
                )
            }
        )
    }
}
