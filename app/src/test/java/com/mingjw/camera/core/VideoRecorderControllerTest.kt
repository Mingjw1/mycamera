package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRecorderControllerTest {
    @Test
    fun bitRateScalesAndClamps() {
        assertEquals(6_220_800, VideoRecorderController.bitRateFor(1920, 1080, 30))
        assertEquals(24_883_200, VideoRecorderController.bitRateFor(3840, 2160, 30))
        assertEquals(4_000_000, VideoRecorderController.bitRateFor(176, 144, 30))     // floor
        assertEquals(100_000_000, VideoRecorderController.bitRateFor(7680, 4320, 60)) // ceiling
    }

    @Test
    fun formatsElapsedAsMinutesSeconds() {
        assertEquals("00:00", VideoRecorderController.formatElapsed(0L))
        assertEquals("00:12", VideoRecorderController.formatElapsed(12_400L))
        assertEquals("01:05", VideoRecorderController.formatElapsed(65_000L))
        assertEquals("59:59", VideoRecorderController.formatElapsed(3_599_999L))
        assertEquals("1:00:00", VideoRecorderController.formatElapsed(3_600_000L))
        assertEquals("00:00", VideoRecorderController.formatElapsed(-5L))
    }
}
