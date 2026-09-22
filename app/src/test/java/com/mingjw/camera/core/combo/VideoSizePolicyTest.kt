package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoSizePolicyTest {

    private val fourByThree = 4.0 / 3.0
    private val candidates = listOf(
        Dim(4096, 3072), Dim(3264, 2448), Dim(1920, 1080), Dim(1280, 960), Dim(1280, 720), Dim(640, 480)
    )

    @Test
    fun picksLargestEncodableSizeMatchingRatio() {
        // Encoder caps at 1920 wide: 3264x2448 matches 4:3 but must be skipped.
        val chosen = VideoSizePolicy.choose(candidates, fourByThree, maxWidth = 3840) { it.width <= 1920 }
        assertEquals(Dim(1280, 960), chosen)
    }

    @Test
    fun respectsMaxWidthEvenWhenEncodable() {
        val chosen = VideoSizePolicy.choose(candidates, fourByThree, maxWidth = 3000) { true }
        assertEquals(Dim(1280, 960), chosen)
    }

    @Test
    fun fallsBackToLargestEncodableWhenRatioHasNoMatch() {
        val only169 = listOf(Dim(1920, 1080), Dim(1280, 720))
        val chosen = VideoSizePolicy.choose(only169, fourByThree, maxWidth = 3840) { true }
        assertEquals(Dim(1920, 1080), chosen)
    }

    @Test
    fun nullWhenNothingIsEncodable() {
        assertNull(VideoSizePolicy.choose(candidates, fourByThree, maxWidth = 3840) { false })
    }
}
