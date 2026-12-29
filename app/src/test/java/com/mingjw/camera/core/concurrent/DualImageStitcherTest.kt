package com.mingjw.camera.core.concurrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DualImageStitcherTest {

    @Test
    fun pipLayoutComputesCorrectCoordinates() {
        val pw = 1920
        val ph = 1080
        val sw = 1280
        val sh = 720

        val layout = DualImageStitcher.computePipLayout(pw, ph, sw, sh)

        assertEquals(pw, layout.containerWidth)
        assertEquals(ph, layout.containerHeight)

        // Width fraction is 0.30 -> pipWidth = 1920 * 0.3 = 576
        val expectedWidth = 1920 * 0.30f
        val expectedHeight = expectedWidth * (720f / 1280f)
        assertEquals(expectedWidth, layout.insetWidth, 0.1f)
        assertEquals(expectedHeight, layout.insetHeight, 0.1f)

        // Check it is placed on the top right
        assertTrue(layout.insetLeft > pw / 2)
        assertTrue(layout.insetTop < ph / 2)
        assertTrue(layout.insetRight <= pw)
        assertTrue(layout.cornerRadius > 0f)
        assertTrue(layout.strokeWidth > 0f)
    }

    @Test
    fun verticalSplitLayoutComputesCorrectHeightAndDivider() {
        val pw = 1920
        val ph = 1080
        val sw = 1920
        val sh = 1080

        val config = DualImageStitcher.SplitConfig(dividerWidthPx = 4, isVertical = true)
        val layout = DualImageStitcher.computeSplitLayout(pw, ph, sw, sh, config)

        assertEquals(1920, layout.targetWidth)
        assertEquals(1080 + 4 + 1080, layout.targetHeight)

        assertEquals(0, layout.primaryLeft)
        assertEquals(0, layout.primaryTop)
        assertEquals(1080, layout.primaryBottom)

        assertEquals(1080, layout.dividerTop)
        assertEquals(1084, layout.dividerBottom)

        assertEquals(1084, layout.secondaryTop)
        assertEquals(2164, layout.secondaryBottom)
    }

    @Test
    fun horizontalSplitLayoutComputesCorrectWidth() {
        val pw = 1920
        val ph = 1080
        val sw = 1920
        val sh = 1080

        val config = DualImageStitcher.SplitConfig(dividerWidthPx = 6, isVertical = false)
        val layout = DualImageStitcher.computeSplitLayout(pw, ph, sw, sh, config)

        assertEquals(1080, layout.targetHeight)
        assertEquals(1920 + 6 + 1920, layout.targetWidth)
        assertEquals(1920, layout.dividerLeft)
        assertEquals(1926, layout.dividerRight)
    }
}
