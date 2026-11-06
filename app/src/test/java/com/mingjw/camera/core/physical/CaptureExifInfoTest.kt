package com.mingjw.camera.core.physical

import com.mingjw.camera.core.physical.CaptureExifInfo.Parsed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureExifInfoTest {

    @Test
    fun completeResultParses() {
        val parsed = CaptureExifInfo.parse(10_000_000L, 100, 6.57f, 1.8f)
        assertEquals(Parsed.Ok(CaptureExifInfo(10_000_000L, 100, 6.57f, 1.8f)), parsed)
    }

    @Test
    fun apertureIsOptional() {
        val parsed = CaptureExifInfo.parse(10_000_000L, 100, 6.57f, null) as Parsed.Ok
        assertNull(parsed.info.aperture)
    }

    @Test
    fun emptyPhysicalResultReportsAllMissingKeys() {
        // What the HAL returns for a physical ID whose sensor never streamed
        val parsed = CaptureExifInfo.parse(null, null, null, null)
        assertEquals(Parsed.Missing(listOf("SENSOR_EXPOSURE_TIME", "SENSOR_SENSITIVITY", "LENS_FOCAL_LENGTH")), parsed)
    }

    @Test
    fun zeroValuesCountAsMissing() {
        val parsed = CaptureExifInfo.parse(0L, 100, 0f, null)
        assertEquals(Parsed.Missing(listOf("SENSOR_EXPOSURE_TIME", "LENS_FOCAL_LENGTH")), parsed)
    }
}
