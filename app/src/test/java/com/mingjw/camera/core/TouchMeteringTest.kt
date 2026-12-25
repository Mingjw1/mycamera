package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TouchMeteringTest {
    private val eps = 0.001f

    private fun map(x: Float, y: Float, sensor: Int = 90, front: Boolean = false, rotation: Int = 0) =
        TouchMetering.viewToBuffer(x, y, 1080, 1440, 1440, 1080, rotation, sensor, front)

    @Test
    fun centerMapsToCenter() {
        val p = map(540f, 720f)
        assertEquals(0.5f, p.x, eps)
        assertEquals(0.5f, p.y, eps)
    }

    @Test
    fun backSensor90TopLeftIsBufferBottomLeft() {
        // Back camera, sensor 90: screen top-left shows the buffer's bottom-left (buffer turned clockwise).
        val p = map(0f, 0f)
        assertEquals(0f, p.x, eps)
        assertEquals(1f, p.y, eps)
    }

    @Test
    fun backSensor90TopRightIsBufferTopLeft() {
        val p = map(1080f, 0f)
        assertEquals(0f, p.x, eps)
        assertEquals(0f, p.y, eps)
    }

    @Test
    fun frontSensor270MirroredTopLeftIsBufferBottomRight() {
        // Front, sensor 270: buffer turned 270 cw (top row on the left), then mirrored (top row on the right).
        val p = map(0f, 0f, sensor = 270, front = true)
        assertEquals(1f, p.x, eps)
        assertEquals(1f, p.y, eps)
    }

    @Test
    fun croppedContentAccountsForCover() {
        // 16:9 buffer (natural 1080x1920) covers a 1080x1440 view: 240 px cut top and bottom.
        val p = TouchMetering.viewToBuffer(540f, 0f, 1080, 1440, 1920, 1080, 0, 0, false)
        assertEquals(240f / 1920f, p.y, eps)

        // Same result when buffer is expressed as 1080x1920 portrait dimensions:
        val pPortrait = TouchMetering.viewToBuffer(540f, 0f, 1080, 1440, 1080, 1920, 0, 0, false)
        assertEquals(240f / 1920f, pPortrait.y, eps)
    }

    @Test
    fun boxCenteredInFullRegion() {
        val b = TouchMetering.meteringBox(TouchMetering.Point(0.5f, 0.5f), 0, 0, 4000, 3000, 1440, 1080, 0.1f)
        assertEquals(TouchMetering.Box(1850, 1350, 2150, 1650), b)
    }

    @Test
    fun widerStreamUsesCenteredBand() {
        // 16:9 stream on a 4:3 array: visible band is 4000x2250 starting at y=375.
        val b = TouchMetering.meteringBox(TouchMetering.Point(0.5f, 0f), 0, 0, 4000, 3000, 1920, 1080, 0.1f)
        assertEquals(375, (b.top + b.bottom) / 2)
        assertEquals(2000, (b.left + b.right) / 2)
        assertEquals(225, b.height)
    }

    @Test
    fun boxClampedInsideRegion() {
        val b = TouchMetering.meteringBox(TouchMetering.Point(0f, 0f), 100, 50, 4000, 3000, 1440, 1080, 0.1f)
        assertEquals(100, b.left)
        assertEquals(50, b.top)
        assertEquals(300, b.width)
    }
}
