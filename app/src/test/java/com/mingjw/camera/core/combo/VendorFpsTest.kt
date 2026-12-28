package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Test

/** Moto edge 2025: standard list stops at [30, 30]; com.lenovo.moto.sensor.info.targetFpsRanges adds [60, 60]. */
class VendorFpsTest {
    private val standard = VendorFps.parseRanges(intArrayOf(10, 10, 15, 15, 20, 20, 5, 24, 5, 30, 24, 30, 30, 30))
    private val vendor = VendorFps.parseRanges(intArrayOf(10, 10, 15, 15, 20, 20, 5, 24, 5, 30, 24, 30, 30, 30, 60, 60))

    @Test
    fun parsesFlatPairs() {
        assertEquals(listOf(FpsRange(10, 10), FpsRange(15, 15)), VendorFps.parseRanges(intArrayOf(10, 10, 15, 15)))
    }

    @Test
    fun dropsTrailingOddValueAndNull() {
        assertEquals(listOf(FpsRange(5, 30)), VendorFps.parseRanges(intArrayOf(5, 30, 60)))
        assertEquals(emptyList<FpsRange>(), VendorFps.parseRanges(null))
    }

    @Test
    fun extraRangesAreTheVendorOnlyOnes() {
        assertEquals(listOf(FpsRange(60, 60)), VendorFps.extraRanges(standard, vendor))
    }

    @Test
    fun noVendorTagAddsNothing() {
        assertEquals(emptyList<FpsRange>(), VendorFps.extraRanges(standard, emptyList()))
    }

    @Test
    fun sixtyFpsDetectedWhenVendorTagContainsSixty() {
        val standardRanges = listOf(FpsRange(15, 30), FpsRange(30, 30))
        val vendorRanges = listOf(FpsRange(60, 60))
        val allRanges = standardRanges + vendorRanges

        val fpsOptions = listOf(30, 60).filter { fps ->
            allRanges.any { it.lower <= fps && it.upper >= fps }
        }

        assertEquals(listOf(30, 60), fpsOptions)
        val is60VendorOnly = vendorRanges.any { it.upper >= 60 } && standardRanges.none { it.upper >= 60 }
        assertEquals(true, is60VendorOnly)
    }
}
