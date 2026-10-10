package com.mingjw.camera.core.combo

import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaRecorder

/** Encoder + profile/level for MediaRecorder; [profile] null means "leave the encoder default" (SDR H.264). */
data class EncoderChoice(val encoder: Int, val profile: Int?, val level: Int?, val label: String)

/**
 * Picks the encoder that matches the camera's dynamic-range profile, so the file carries the same
 * transfer function the preview stream was configured with (Dolby Vision Capture reference app:
 * DV 10-bit camera output → DV Profile 8 encoder; HLG → HEVC Main10).
 */
object HdrEncoderPolicy {
    private const val DV_10B_MASK = DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF or
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF_PO or
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM or
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM_PO

    fun choose(dynamicRangeProfile: Long, width: Int, height: Int, fps: Int, dolbyVisionEncoderAvailable: Boolean): EncoderChoice {
        val hevcMain10 = EncoderChoice(
            MediaRecorder.VideoEncoder.HEVC, CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCMainTierLevel51, "HEVC Main10"
        )
        return when {
            dynamicRangeProfile == DynamicRangeProfiles.STANDARD ->
                EncoderChoice(MediaRecorder.VideoEncoder.H264, null, null, "H.264")
            dynamicRangeProfile == DynamicRangeProfiles.HDR10 ->
                hevcMain10.copy(profile = CodecProfileLevel.HEVCProfileMain10HDR10, label = "HEVC Main10 HDR10")
            dynamicRangeProfile == DynamicRangeProfiles.HDR10_PLUS ->
                hevcMain10.copy(profile = CodecProfileLevel.HEVCProfileMain10HDR10Plus, label = "HEVC Main10 HDR10+")
            dynamicRangeProfile and DV_10B_MASK != 0L -> {
                val level = dvLevel(width, height, fps)
                // Profile 8 has an HLG-compatible base layer, so HEVC Main10 is the faithful fallback.
                if (dolbyVisionEncoderAvailable && level != -1)
                    EncoderChoice(MediaRecorder.VideoEncoder.DOLBY_VISION, CodecProfileLevel.DolbyVisionProfileDvheSt, level, "Dolby Vision P8")
                else hevcMain10.copy(label = "HEVC Main10 (no DV encoder/level)")
            }
            else -> hevcMain10 // HLG10 and any other 10-bit profile
        }
    }

    /** Dolby Vision level from size and frame rate; -1 when out of range. Ported from Recorder.getDvLevel. */
    fun dvLevel(width: Int, height: Int, fps: Int): Int {
        val maxSide = maxOf(width, height)
        val pps = width.toLong() * height.toLong() * fps.toLong()
        return when {
            maxSide <= 1280 -> when {
                pps <= 22_118_400L -> CodecProfileLevel.DolbyVisionLevelHd24
                pps <= 27_648_000L -> CodecProfileLevel.DolbyVisionLevelHd30
                else -> -1
            }
            maxSide <= 1920 && pps <= 49_766_400L -> CodecProfileLevel.DolbyVisionLevelFhd24
            maxSide <= 2560 && pps <= 62_208_000L -> CodecProfileLevel.DolbyVisionLevelFhd30
            maxSide <= 3840 -> when {
                pps <= 124_416_000L -> CodecProfileLevel.DolbyVisionLevelFhd60
                pps <= 199_065_600L -> CodecProfileLevel.DolbyVisionLevelUhd24
                pps <= 248_832_000L -> CodecProfileLevel.DolbyVisionLevelUhd30
                pps <= 398_131_200L -> CodecProfileLevel.DolbyVisionLevelUhd48
                pps <= 497_664_000L -> CodecProfileLevel.DolbyVisionLevelUhd60
                pps <= 995_328_000L -> CodecProfileLevel.DolbyVisionLevelUhd120
                else -> -1
            }
            maxSide <= 7680 -> when {
                pps <= 995_328_000L -> CodecProfileLevel.DolbyVisionLevel8k30
                pps <= 1_990_656_000L -> CodecProfileLevel.DolbyVisionLevel8k60
                else -> -1
            }
            else -> -1
        }
    }
}
