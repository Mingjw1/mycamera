package com.mingjw.camera.core

import android.util.Size
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamManagerTest {
    @Test
    fun testOverrideSizesApplied() {
        // Since StreamManager only uses Context inside release() for MediaRecorder,
        // passing null as Context is safe for testing setOverrideSizes and getOverridePreviewSize/getOverrideCaptureSize.
        val manager = StreamManager(null as android.content.Context?)
        val customPreview = Size(1280, 720)
        val customCapture = Size(2048, 1536)
        manager.setOverrideSizes(customPreview, customCapture, null)
        
        // Verify custom overrides are correctly returned using JVM reference-equality
        assertTrue(customPreview === manager.getOverridePreviewSize())
        assertTrue(customCapture === manager.getOverrideCaptureSize())
    }

    @Test
    fun testOverrideStreamFormat() {
        val manager = StreamManager(null as android.content.Context?)
        val targetFormat = 35 // ImageFormat.YUV_420_888
        manager.setOverrideStreamFormat(targetFormat)
        org.junit.Assert.assertEquals(targetFormat, manager.getOverrideStreamFormat())
    }
}
