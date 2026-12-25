package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class FeatureComboRawCaptureTest {
    @Test
    fun findsRawAnalysisStreamInPreviewCombo() {
        val combo = FeatureCombo.parseSpec(
            cameraId = "0",
            spec = "priv:1920x1080@texture+raw:4096x3072@reader",
            fpsRange = FpsRange(30, 30),
            stabilizationMode = 0,
            dynamicRangeProfile = 1L
        )

        val raw = combo?.rawAnalysisStream()
        assertNotNull(raw)
        assertEquals(ImageFormat.RAW_SENSOR, raw?.format)
        assertEquals(StreamRole.ANALYSIS, raw?.role)
    }
}
