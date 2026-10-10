package com.mingjw.camera.core.combo

import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HdrEncoderPolicyTest {
    private fun choose(profile: Long, w: Int = 1920, h: Int = 1080, fps: Int = 30, dv: Boolean = true) =
        HdrEncoderPolicy.choose(profile, w, h, fps, dv)

    @Test
    fun standardRecordsSdrH264WithoutProfileLevel() {
        val c = choose(DynamicRangeProfiles.STANDARD)
        assertEquals(MediaRecorder.VideoEncoder.H264, c.encoder)
        assertNull(c.profile)
    }

    @Test
    fun hlgAndHdr10FamilyUseMatchingHevcProfile() {
        assertEquals(CodecProfileLevel.HEVCProfileMain10, choose(DynamicRangeProfiles.HLG10).profile)
        assertEquals(CodecProfileLevel.HEVCProfileMain10HDR10, choose(DynamicRangeProfiles.HDR10).profile)
        assertEquals(CodecProfileLevel.HEVCProfileMain10HDR10Plus, choose(DynamicRangeProfiles.HDR10_PLUS).profile)
        assertEquals(MediaRecorder.VideoEncoder.HEVC, choose(DynamicRangeProfiles.HDR10).encoder)
    }

    @Test
    fun dolbyVision10BitUsesProfile8EncoderWithSizeFpsLevel() {
        val c = choose(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM, 3840, 2160, 30)
        assertEquals(MediaRecorder.VideoEncoder.DOLBY_VISION, c.encoder)
        assertEquals(CodecProfileLevel.DolbyVisionProfileDvheSt, c.profile)
        assertEquals(CodecProfileLevel.DolbyVisionLevelUhd30, c.level)
        assertEquals(CodecProfileLevel.DolbyVisionProfileDvheSt, choose(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF).profile)
    }

    @Test
    fun dolbyVisionFallsBackToHevcMain10WithoutEncoder() {
        val c = choose(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM, dv = false)
        assertEquals(MediaRecorder.VideoEncoder.HEVC, c.encoder)
        assertEquals(CodecProfileLevel.HEVCProfileMain10, c.profile)
    }

    @Test
    fun dvLevelTableMatchesDolbyReference() {
        assertEquals(CodecProfileLevel.DolbyVisionLevelHd30, HdrEncoderPolicy.dvLevel(1280, 720, 30))
        assertEquals(CodecProfileLevel.DolbyVisionLevelFhd24, HdrEncoderPolicy.dvLevel(1920, 1080, 24))
        assertEquals(CodecProfileLevel.DolbyVisionLevelFhd30, HdrEncoderPolicy.dvLevel(1920, 1080, 30))
        assertEquals(CodecProfileLevel.DolbyVisionLevelFhd60, HdrEncoderPolicy.dvLevel(1920, 1080, 60))
        assertEquals(CodecProfileLevel.DolbyVisionLevelUhd60, HdrEncoderPolicy.dvLevel(3840, 2160, 60))
        assertEquals(CodecProfileLevel.DolbyVisionLevel8k30, HdrEncoderPolicy.dvLevel(7680, 4320, 30))
        assertEquals(-1, HdrEncoderPolicy.dvLevel(8192, 4320, 30))
    }

    @Test
    fun dolbyVisionWithoutLevelFallsBackToHevc() {
        assertEquals(MediaRecorder.VideoEncoder.HEVC, choose(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM, 8192, 4320).encoder)
    }
}
