package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RawMediaSpecTest {
    @Test
    fun usesDngMimeTypeAndExtension() {
        assertEquals("image/x-adobe-dng", RawMediaSpec.MIME_TYPE)
        assertEquals("RAW_123.dng", RawMediaSpec.fileName(123L))
    }
}
