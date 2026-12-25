package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraComboPresetTest {

    private val uhd = Dim(3840, 2160)
    private val fhd = Dim(1920, 1080)
    private val hd = Dim(1280, 720)
    private val vga = Dim(640, 480)
    private val qvga = Dim(320, 240)
    private val jpegMax = Dim(4096, 3072)

    @Test
    fun buildsPreviewRecordingJpegAndSmallYuvShape() {
        val shape = ExtraComboPreset.build(
            previewSizes = listOf(uhd, fhd, hd),
            recorderSizes = listOf(uhd, fhd),
            jpegSizes = listOf(fhd, jpegMax),
            yuvSizes = listOf(fhd, hd, vga, qvga)
        )!!

        assertEquals(ExtraComboPreset.SIGNATURE, shape.signature)
        assertEquals(
            listOf(ImageFormat.PRIVATE, ImageFormat.PRIVATE, ImageFormat.JPEG, ImageFormat.YUV_420_888),
            shape.streams.map { it.format }
        )
        assertEquals(fhd, shape.streams[0].sizes.first())
        assertEquals(fhd, shape.streams[1].sizes.first())
        assertEquals(jpegMax, shape.streams[2].sizes.first())
        assertEquals(listOf(vga, qvga), shape.streams[3].sizes)
        assertEquals(setOf(CatalogSource.EXTRA), shape.sources)
        assertEquals("priv+priv+jpeg+yuv  [Extra]", shape.label())

        val defaults = StreamRoleAssigner.assignDefaults(shape, hlg10 = false, wantStabilization = false)
        assertEquals(
            listOf(StreamRole.PREVIEW, StreamRole.VIDEO, StreamRole.STILL, StreamRole.ANALYSIS),
            defaults.streams.map { it.role }
        )
    }

    @Test
    fun fallsBackToSmallestYuvWhenNoSizeIsSmall() {
        val shape = ExtraComboPreset.build(
            previewSizes = listOf(fhd),
            recorderSizes = listOf(fhd),
            jpegSizes = listOf(jpegMax),
            yuvSizes = listOf(uhd, fhd, hd)
        )!!

        assertEquals(listOf(hd), shape.streams[3].sizes)
        assertTrue(shape.streams[3].sizes.all { it.area <= SMALL_YUV_FALLBACK_MAX_AREA })
    }

    @Test
    fun returnsNullWhenAnyStreamFamilyIsMissing() {
        assertNull(
            ExtraComboPreset.build(
                previewSizes = listOf(fhd),
                recorderSizes = emptyList(),
                jpegSizes = listOf(jpegMax),
                yuvSizes = listOf(vga)
            )
        )
        assertNull(
            ExtraComboPreset.build(
                previewSizes = listOf(fhd),
                recorderSizes = listOf(fhd),
                jpegSizes = emptyList(),
                yuvSizes = listOf(vga)
            )
        )
        assertNull(
            ExtraComboPreset.build(
                previewSizes = listOf(fhd),
                recorderSizes = listOf(fhd),
                jpegSizes = listOf(jpegMax),
                yuvSizes = emptyList()
            )
        )
    }

    private companion object {
        const val SMALL_YUV_FALLBACK_MAX_AREA = 1280L * 720L
    }
}
