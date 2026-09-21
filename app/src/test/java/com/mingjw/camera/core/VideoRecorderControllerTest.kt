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
}
