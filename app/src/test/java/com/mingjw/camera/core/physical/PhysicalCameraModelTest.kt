package com.mingjw.camera.core.physical

import android.graphics.Rect
import android.util.Size
import org.junit.Assert.*
import org.junit.Test

class PhysicalCameraModelTest {

    @Test
    fun testLensDescriptionClassification() {
        val ultraWide = PhysicalCameraInfo(
            id = "2",
            facing = 1,
            focalLengths = listOf(2.2f),
            apertures = listOf(2.2f),
            activeArraySize = Rect(0, 0, 4000, 3000),
            supportedJpegSizes = listOf(Size(4000, 3000))
        )
        assertTrue(ultraWide.lensDescription.contains("Ultra-Wide"))
        assertTrue(ultraWide.displayName.contains("Physical #2"))
        assertTrue(ultraWide.displayName.contains("f/2.2"))

        val wide = PhysicalCameraInfo(
            id = "3",
            facing = 1,
            focalLengths = listOf(5.5f),
            apertures = listOf(1.8f),
            activeArraySize = null,
            supportedJpegSizes = emptyList()
        )
        assertTrue(wide.lensDescription.contains("Wide"))

        val tele = PhysicalCameraInfo(
            id = "4",
            facing = 1,
            focalLengths = listOf(14.0f),
            apertures = listOf(2.8f),
            activeArraySize = null,
            supportedJpegSizes = emptyList()
        )
        assertTrue(tele.lensDescription.contains("Telephoto"))
    }

    @Test
    fun testPhysicalLensMetadataFormatting() {
        val meta1 = PhysicalLensMetadata(
            physicalCameraId = "2",
            exposureTimeNs = 8_333_333L, // approx 1/120s
            iso = 100,
            focalLength = 5.5f,
            aperture = 1.8f
        )
        assertEquals("1/120s", meta1.formattedExposure)
        assertTrue(meta1.formattedSummary.contains("ISO 100"))
        assertTrue(meta1.formattedSummary.contains("1/120s"))
        assertTrue(meta1.formattedSummary.contains("5.5mm"))
        assertTrue(meta1.formattedSummary.contains("f/1.8"))

        val metaLong = PhysicalLensMetadata(
            physicalCameraId = "3",
            exposureTimeNs = 500_000_000L, // 0.5s
            iso = 400,
            focalLength = 2.2f,
            aperture = 2.4f
        )
        assertEquals("0.50s", metaLong.formattedExposure)

        val metaNull = PhysicalLensMetadata(
            physicalCameraId = "4",
            exposureTimeNs = null,
            iso = null,
            focalLength = null,
            aperture = null
        )
        assertEquals("--", metaNull.formattedExposure)
        assertTrue(metaNull.formattedSummary.contains("ISO --"))
    }

    @Test
    fun testPhysicalCaptureTargetToString() {
        assertEquals("Logical Stream (HAL Fusion)", PhysicalCaptureTarget.Logical.toString())
        assertEquals("Physical #2 Stream", PhysicalCaptureTarget.SinglePhysical("2").toString())
        assertEquals("Concurrent All Physical Streams", PhysicalCaptureTarget.ConcurrentAll.toString())
    }
}
