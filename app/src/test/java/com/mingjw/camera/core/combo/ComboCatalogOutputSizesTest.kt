package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Test

class ComboCatalogOutputSizesTest {

    @Test
    fun mergesAllSourcesDeduplicatesAndPreservesPortraitDimensions() {
        val fhd = Dim(1920, 1080)
        val fhdPortrait = Dim(1080, 1920)
        val uhd = Dim(3840, 2160)

        assertEquals(
            listOf(uhd, fhd, fhdPortrait),
            ComboCatalog.mergeOutputSizes(
                listOf(fhd, fhdPortrait),
                listOf(uhd, fhd)
            )
        )
    }

    @Test
    fun reportKeepsEachMapAndConsumerGroupVisible() {
        val groups = listOf(
            OutputSizeGroup("JPEG (0x100) · standard map", listOf(Dim(4000, 3000))),
            OutputSizeGroup("MediaRecorder · maximum-resolution map", listOf(Dim(3840, 2160)))
        )

        val report = ComboCatalog.formatOutputSizeGroups(groups)

        assertEquals(
            "JPEG (0x100) · standard map (1)\n4000x3000\n\n" +
                "MediaRecorder · maximum-resolution map (1)\n3840x2160",
            report
        )
    }
}
