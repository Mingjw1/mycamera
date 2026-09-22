package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailPolicyTest {
    @Test
    fun powerOfTwoSampleSizeKeepsLongestSideAtOrUnderTarget() {
        assertEquals(8, ThumbnailPolicy.sampleSizeFor(4096, 3072, maxSide = 512))   // 4096/8 = 512
        assertEquals(4, ThumbnailPolicy.sampleSizeFor(1920, 1080, maxSide = 512))   // 1920/4 = 480
        assertEquals(2, ThumbnailPolicy.sampleSizeFor(1000, 600, maxSide = 512))    // 1000/2 = 500
    }

    @Test
    fun smallImagesAreNotSampled() {
        assertEquals(1, ThumbnailPolicy.sampleSizeFor(300, 200, maxSide = 512))
        assertEquals(1, ThumbnailPolicy.sampleSizeFor(512, 512, maxSide = 512))
    }

    @Test
    fun degenerateDimensionsYieldOne() {
        assertEquals(1, ThumbnailPolicy.sampleSizeFor(0, 0, maxSide = 512))
        assertEquals(1, ThumbnailPolicy.sampleSizeFor(4096, 3072, maxSide = 0))
    }
}
