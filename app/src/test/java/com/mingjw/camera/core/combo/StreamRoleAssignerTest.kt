package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamRoleAssignerTest {

    private val fhd = Dim(1920, 1080)
    private val hd = Dim(1280, 720)
    private val uhd = Dim(3840, 2160)

    private fun shape(vararg streams: ShapeStream) =
        ComboShape(ComboCatalogMerge.signatureOf(streams.map { it.format }), streams.toList(), setOf(CatalogSource.MANDATORY))

    @Test
    fun singlePrivIsPreviewWithPreviewStabilization() {
        val d = StreamRoleAssigner.assignDefaults(shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd, hd), true)), hlg10 = true, wantStabilization = true)
        assertEquals(1, d.streams.size)
        assertEquals(StreamRole.PREVIEW, d.streams[0].role)
        assertEquals(ConsumerType.SURFACE_TEXTURE, d.streams[0].consumer)
        assertEquals(fhd, d.streams[0].size)
        assertEquals(true, d.streams[0].hlg10)
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, d.stabilizationMode)
    }

    @Test
    fun privPlusJpeg() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false), ShapeStream(ImageFormat.JPEG, listOf(Dim(4096, 3072)), false)),
            hlg10 = true, wantStabilization = false)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.STILL), d.streams.map { it.role })
        assertEquals(listOf(false, false), d.streams.map { it.hlg10 })   // not 10-bit capable → no HLG10
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, d.stabilizationMode)
    }

    @Test
    fun twoPrivLastOneRecordsWithStabilizationOn() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), true), ShapeStream(ImageFormat.PRIVATE, listOf(uhd, fhd), true)),
            hlg10 = true, wantStabilization = true)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.VIDEO), d.streams.map { it.role })
        assertEquals(listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.MEDIA_RECORDER), d.streams.map { it.consumer })
        assertEquals(uhd, d.streams[1].size)
        assertEquals(listOf(true, true), d.streams.map { it.hlg10 })
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, d.stabilizationMode)
    }

    @Test
    fun privYuvPriv() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false),
                  ShapeStream(ImageFormat.YUV_420_888, listOf(fhd), false),
                  ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false)),
            hlg10 = false, wantStabilization = true)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.ANALYSIS, StreamRole.VIDEO), d.streams.map { it.role })
        assertEquals(listOf(Formats.STREAM_USE_CASE_DEFAULT, Formats.STREAM_USE_CASE_DEFAULT, Formats.STREAM_USE_CASE_DEFAULT),
            d.streams.map { it.streamUseCase })
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, d.stabilizationMode)
    }
}
