package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionRestoreTest {

    private val fhd = Dim(1920, 1080)
    private val hd = Dim(1280, 720)
    private val jpegMax = Dim(4096, 3072)

    private val catalog = Catalog(
        shapes = listOf(
            ComboShape("priv", listOf(ShapeStream(ImageFormat.PRIVATE, listOf(fhd, hd), true)), setOf(CatalogSource.MANDATORY)),
            ComboShape("priv+jpeg", listOf(
                ShapeStream(ImageFormat.PRIVATE, listOf(fhd, hd), true),
                ShapeStream(ImageFormat.JPEG, listOf(jpegMax, fhd), false)
            ), setOf(CatalogSource.MANDATORY))
        ),
        fpsRanges = listOf(FpsRange(30, 30), FpsRange(5, 30), FpsRange(60, 60)),
        dynamicRangeProfiles = listOf(DynamicRangeProfiles.STANDARD, DynamicRangeProfiles.HLG10),
        stabilizationModes = listOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON),
        streamUseCases = listOf(0L, 1L, 3L),
        deviceSetupSupported = true,
        recorderSizes = listOf(fhd, hd)
    )

    private fun saved(vararg streams: StreamSpec, fps: FpsRange = FpsRange(5, 30), stab: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, hdr: Long = DynamicRangeProfiles.HLG10) =
        FeatureCombo("0", streams.toList(), fps, stab, hdr)

    @Test
    fun exactMatchRestoresEveryIndex() {
        val combo = saved(
            StreamSpec(ImageFormat.PRIVATE, hd, StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE, 1L, hlg10 = true),
            StreamSpec(ImageFormat.JPEG, fhd, StreamRole.STILL, ConsumerType.IMAGE_READER, 0L)
        )
        val plan = SelectionRestore.plan(catalog, combo, videoSize = hd)!!
        assertEquals(1, plan.shapeIndex)
        assertEquals(listOf(1, 1), plan.streams.map { it.sizeIndex })
        assertEquals(listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.IMAGE_READER), plan.streams.map { it.consumer })
        assertEquals(listOf(1, 0), plan.streams.map { it.useCaseIndex })
        assertEquals(listOf(true, false), plan.streams.map { it.hlg10 })
        assertEquals(1, plan.fpsIndex)
        assertEquals(1, plan.profileIndex)
        assertEquals(1, plan.stabIndex)
        assertEquals(1, plan.videoSizeIndex)
    }

    @Test
    fun missingValuesFallBackToNullNotFailure() {
        val combo = saved(
            StreamSpec(ImageFormat.PRIVATE, Dim(640, 480), StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE, 9L),
            fps = FpsRange(24, 24), stab = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, hdr = DynamicRangeProfiles.HDR10
        )
        val plan = SelectionRestore.plan(catalog, combo, videoSize = Dim(3840, 2160))!!
        assertEquals(0, plan.shapeIndex)
        assertNull(plan.streams[0].sizeIndex)
        assertNull(plan.streams[0].useCaseIndex)
        assertNull(plan.fpsIndex)
        assertNull(plan.profileIndex)
        assertNull(plan.stabIndex)
        assertNull(plan.videoSizeIndex)
    }

    @Test
    fun unknownShapeYieldsNoPlan() {
        val combo = saved(
            StreamSpec(ImageFormat.PRIVATE, fhd, StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE),
            StreamSpec(ImageFormat.PRIVATE, fhd, StreamRole.VIDEO, ConsumerType.MEDIA_RECORDER)
        )
        assertNull(SelectionRestore.plan(catalog, combo, videoSize = null))
    }
}
