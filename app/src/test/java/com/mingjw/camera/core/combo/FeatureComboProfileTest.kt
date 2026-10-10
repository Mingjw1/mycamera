package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-stream dynamic range: preview and recording must carry the same profile to look the same. */
class FeatureComboProfileTest {

    private fun combo(vararg streams: StreamSpec, hdr: Long = DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM) =
        FeatureCombo("0", streams.toList(), FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, hdr)

    private val preview = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE)
    private val video = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.VIDEO, ConsumerType.MEDIA_RECORDER)
    private val jpeg = StreamSpec(ImageFormat.JPEG, Dim(4096, 3072), StreamRole.STILL, ConsumerType.IMAGE_READER)

    @Test
    fun streamProfileIsComboProfileOnlyWhenStreamOptsIn() {
        val c = combo(preview.copy(hlg10 = true), jpeg)
        assertEquals(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM, c.streamProfile(c.streams[0]))
        assertEquals(DynamicRangeProfiles.STANDARD, c.streamProfile(c.streams[1]))
    }

    @Test
    fun previewProfileFollowsFirstPreviewStream() {
        assertEquals(DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM, combo(preview.copy(hlg10 = true)).previewProfile())
        assertEquals(DynamicRangeProfiles.STANDARD, combo(preview).previewProfile())
        assertEquals(DynamicRangeProfiles.STANDARD, combo(jpeg).previewProfile())
    }

    @Test
    fun mismatchOnlyWhenPreviewAndVideoDiffer() {
        assertFalse(combo(preview.copy(hlg10 = true), video.copy(hlg10 = true)).previewVideoProfileMismatch())
        assertFalse(combo(preview, video).previewVideoProfileMismatch())
        assertTrue(combo(preview, video.copy(hlg10 = true)).previewVideoProfileMismatch())
        assertTrue(combo(preview.copy(hlg10 = true), video).previewVideoProfileMismatch())
        assertFalse(combo(preview.copy(hlg10 = true)).previewVideoProfileMismatch()) // no video stream
    }
}
