package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureComboTest {

    private fun priv(w: Int, h: Int, consumer: ConsumerType, hlg10: Boolean = false) = StreamSpec(
        format = ImageFormat.PRIVATE, size = Dim(w, h),
        role = Formats.roleFor(ImageFormat.PRIVATE, consumer), consumer = consumer, hlg10 = hlg10
    )

    private fun jpeg(w: Int, h: Int) = StreamSpec(
        format = ImageFormat.JPEG, size = Dim(w, h),
        role = StreamRole.STILL, consumer = ConsumerType.IMAGE_READER
    )

    @Test
    fun dimAndFpsRangeFormatting() {
        assertEquals("1920x1080", Dim(1920, 1080).toString())
        assertEquals(1920L * 1080L, Dim(1920, 1080).area)
        assertEquals("[30, 60]", FpsRange(30, 60).toString())
    }

    @Test
    fun itsStringMatchesCameraItsFormat() {
        val combo = FeatureCombo(
            cameraId = "0",
            streams = listOf(
                priv(1920, 1080, ConsumerType.SURFACE_TEXTURE),
                priv(3840, 2160, ConsumerType.MEDIA_RECORDER),
                jpeg(4096, 3072)
            ),
            fpsRange = FpsRange(30, 30),
            stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            dynamicRangeProfile = DynamicRangeProfiles.STANDARD
        )
        assertEquals("priv:1920x1080+priv:3840x2160+jpeg:4096x3072", combo.toItsString())
        assertTrue(combo.hasVideoStream())
    }

    @Test
    fun specStringRoundTrips() {
        val combo = FeatureCombo(
            cameraId = "0",
            streams = listOf(
                priv(1920, 1080, ConsumerType.SURFACE_TEXTURE, hlg10 = true),
                StreamSpec(ImageFormat.PRIVATE, Dim(3840, 2160), StreamRole.VIDEO, ConsumerType.MEDIA_CODEC, streamUseCase = 3L, hlg10 = true),
                jpeg(4096, 3072)
            ),
            fpsRange = FpsRange(30, 60),
            stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION,
            dynamicRangeProfile = DynamicRangeProfiles.HLG10
        )
        val spec = combo.toSpecString()
        assertEquals("priv:1920x1080@texture!hlg10+priv:3840x2160@codec#uc=3!hlg10+jpeg:4096x3072@reader", spec)
        val parsed = FeatureCombo.parseSpec("0", spec, FpsRange(30, 60),
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, DynamicRangeProfiles.HLG10)
        assertEquals(combo, parsed)
    }

    @Test
    fun parseWithoutConsumerUsesDefaults() {
        val parsed = FeatureCombo.parseSpec("0", "priv:1920x1080+priv:1920x1080+yuv:1920x1080",
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD)!!
        assertEquals(listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.MEDIA_RECORDER, ConsumerType.IMAGE_READER),
            parsed.streams.map { it.consumer })
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.VIDEO, StreamRole.ANALYSIS),
            parsed.streams.map { it.role })
    }

    @Test
    fun singlePrivDefaultsToTexturePreview() {
        val parsed = FeatureCombo.parseSpec("0", "priv:1280x720",
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD)!!
        assertEquals(ConsumerType.SURFACE_TEXTURE, parsed.streams[0].consumer)
        assertEquals(StreamRole.PREVIEW, parsed.streams[0].role)
    }

    @Test
    fun unknownFormatUsesHexTokenAndRoundTrips() {
        assertEquals("p010", Formats.token(ImageFormat.YCBCR_P010))
        assertEquals("fmt0x7f", Formats.token(0x7f))
        assertEquals(0x7f, Formats.fromToken("fmt0x7f"))
        assertEquals(ImageFormat.JPEG_R, Formats.fromToken("jpeg_r"))
        assertNull(Formats.fromToken("bogus"))
    }

    private fun comboOf(vararg streams: StreamSpec) = FeatureCombo(
        cameraId = "0", streams = streams.toList(), fpsRange = FpsRange(30, 30),
        stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        dynamicRangeProfile = DynamicRangeProfiles.STANDARD
    )

    @Test
    fun validationNotesEmptyForSingleRecorder() {
        val combo = comboOf(
            priv(1920, 1080, ConsumerType.SURFACE_TEXTURE),
            priv(3840, 2160, ConsumerType.MEDIA_RECORDER),
            jpeg(4096, 3072)
        )
        assertEquals(emptyList<String>(), combo.validationNotes())
        assertEquals(emptyList<String>(), comboOf(priv(1920, 1080, ConsumerType.SURFACE_TEXTURE)).validationNotes())
    }

    @Test
    fun validationNotesFlagTwoRecorderStreams() {
        val twoRecorders = comboOf(
            priv(1920, 1080, ConsumerType.MEDIA_RECORDER),
            priv(3840, 2160, ConsumerType.MEDIA_RECORDER)
        )
        assertEquals(listOf("more than one recorder stream"), twoRecorders.validationNotes())

        // MEDIA_CODEC counts as a recorder consumer too (it is executed on the MediaRecorder).
        val recorderPlusCodec = comboOf(
            priv(1920, 1080, ConsumerType.SURFACE_TEXTURE),
            priv(1920, 1080, ConsumerType.MEDIA_RECORDER),
            priv(3840, 2160, ConsumerType.MEDIA_CODEC)
        )
        assertEquals(listOf("more than one recorder stream"), recorderPlusCodec.validationNotes())
    }

    @Test
    fun malformedSpecReturnsNull() {
        val bad = listOf("", "priv", "priv:abc", "priv:1920x", "nope:1x1", "priv:1x1@rocket", "priv:1x1#uc=x")
        for (s in bad) assertNull("expected null for '$s'", FeatureCombo.parseSpec("0", s,
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD))
    }
}
