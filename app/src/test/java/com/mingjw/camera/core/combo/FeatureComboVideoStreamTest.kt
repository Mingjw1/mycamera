package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** VIDEO mode behaves like the system camera: a dedicated recording stream, preview stays on screen. */
class FeatureComboVideoStreamTest {

    private fun combo(vararg streams: StreamSpec, hdr: Long = DynamicRangeProfiles.STANDARD) =
        FeatureCombo("0", streams.toList(), FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, hdr)

    private val preview = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE)
    private val jpeg = StreamSpec(ImageFormat.JPEG, Dim(4096, 3072), StreamRole.STILL, ConsumerType.IMAGE_READER)
    private val recorder = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.VIDEO, ConsumerType.MEDIA_RECORDER)

    @Test
    fun appendsRecorderAfterLastPrivateStream() {
        val c = combo(preview, jpeg).withVideoStream(Dim(1280, 720))
        assertEquals("priv:1920x1080+priv:1280x720+jpeg:4096x3072", c.toItsString())
        assertEquals(StreamRole.VIDEO, c.streams[1].role)
        assertEquals(ConsumerType.MEDIA_RECORDER, c.streams[1].consumer)
        assertEquals(Formats.STREAM_USE_CASE_DEFAULT, c.streams[1].streamUseCase)
    }

    @Test
    fun returnsSameInstanceWhenVideoStreamExists() {
        val c = combo(preview, recorder)
        assertSame(c, c.withVideoStream(Dim(640, 480)))
    }

    @Test
    fun inheritsHlg10FromPreviewWhenProfileIsHdr() {
        val hdrPreview = preview.copy(hlg10 = true)
        val c = combo(hdrPreview, hdr = DynamicRangeProfiles.HLG10).withVideoStream(Dim(1920, 1080))
        assertEquals(true, c.streams[1].hlg10)
        val sdr = combo(preview).withVideoStream(Dim(1920, 1080))
        assertEquals(false, sdr.streams[1].hlg10)
    }

    @Test
    fun snapshotStillStreamIsInsertedBeforeAnalysis() {
        val analysis = StreamSpec(ImageFormat.YUV_420_888, Dim(640, 480), StreamRole.ANALYSIS, ConsumerType.IMAGE_READER)
        val c = combo(preview, recorder, analysis).withStillStream(Dim(4032, 3024))
        assertEquals("priv:1920x1080+priv:1920x1080+jpeg:4032x3024+yuv:640x480", c.toItsString())
        assertEquals(StreamRole.STILL, c.streams[2].role)
        assertEquals(ConsumerType.IMAGE_READER, c.streams[2].consumer)
    }

    @Test
    fun existingStillStreamIsReusedForSnapshots() {
        val c = combo(preview, recorder, jpeg)
        assertSame(c, c.withStillStream(Dim(1280, 720)))
    }

    @Test
    fun videoAndSnapshotStreamsCanBeAddedTogether() {
        val c = combo(preview).withVideoStream(Dim(1920, 1080)).withStillStream(Dim(4032, 3024))
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.VIDEO, StreamRole.STILL), c.streams.map { it.role })
    }
}
