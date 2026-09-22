package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomMappingTest {
    private val max = 1000

    @Test
    fun endpointsMapToRangeBounds() {
        assertEquals(0.6f, ZoomMapping.toZoom(0, max, 0.6f, 10f), 0.0001f)
        assertEquals(10f, ZoomMapping.toZoom(max, max, 0.6f, 10f), 0.0001f)
        assertEquals(0, ZoomMapping.toProgress(0.6f, max, 0.6f, 10f))
        assertEquals(max, ZoomMapping.toProgress(10f, max, 0.6f, 10f))
    }

    @Test
    fun oneXRoundTripsInsideAnUltraWideRange() {
        val p = ZoomMapping.toProgress(1f, max, 0.6f, 10f)
        assertEquals(42, p) // (1-0.6)/(10-0.6)*1000 = 42.55 → 42
        assertEquals(1f, ZoomMapping.toZoom(p, max, 0.6f, 10f), 0.01f)
    }

    @Test
    fun valuesAreClampedIntoTheRange() {
        assertEquals(0, ZoomMapping.toProgress(0.1f, max, 0.6f, 10f))
        assertEquals(max, ZoomMapping.toProgress(50f, max, 0.6f, 10f))
        assertEquals(10f, ZoomMapping.toZoom(5000, max, 0.6f, 10f), 0.0001f)
        assertEquals(0.6f, ZoomMapping.toZoom(-5, max, 0.6f, 10f), 0.0001f)
    }

    @Test
    fun labelsDropTrailingZeroOnWholeNumbers() {
        assertEquals("0.6x", ZoomMapping.label(0.6f))
        assertEquals("1x", ZoomMapping.label(1f))
        assertEquals("2.5x", ZoomMapping.label(2.5f))
        assertEquals("10x", ZoomMapping.label(10f))
    }

    @Test
    fun degenerateRangeIsStable() {
        assertEquals(1f, ZoomMapping.toZoom(500, max, 1f, 1f), 0.0001f)
        assertEquals(0, ZoomMapping.toProgress(1f, max, 1f, 1f))
    }
}
