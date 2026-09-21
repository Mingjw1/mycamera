package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FpsMeterTest {
    private val frame30 = 33_333_333L   // ns per frame at 30 fps

    @Test
    fun nullUntilTwoSamples() {
        val m = FpsMeter()
        assertNull(m.onTimestamp(0L))
        assertEquals(30.0, m.onTimestamp(frame30)!!, 0.01)
    }

    @Test
    fun exactThirtyFpsOverFullWindow() {
        val m = FpsMeter(window = 30)
        var fps: Double? = null
        for (i in 0 until 30) fps = m.onTimestamp(i * frame30)
        assertEquals(30.0, fps!!, 0.01)
    }

    @Test
    fun windowSlidesAfterWraparound() {
        val m = FpsMeter(window = 4)
        for (i in 0 until 4) m.onTimestamp(i * frame30)          // 30 fps
        // now 60 fps frames; after 3 more only the 4 newest are kept → mixed, after 4 more → pure 60
        val frame60 = frame30 / 2
        var t = 3 * frame30
        var fps: Double? = null
        for (i in 0 until 4) { t += frame60; fps = m.onTimestamp(t) }
        assertEquals(60.0, fps!!, 0.01)
    }

    @Test
    fun resetForgetsHistory() {
        val m = FpsMeter()
        m.onTimestamp(0L); m.onTimestamp(frame30)
        m.reset()
        assertNull(m.onTimestamp(10L * frame30))
    }

    @Test
    fun nonMonotonicTimestampResets() {
        val m = FpsMeter()
        m.onTimestamp(5 * frame30); m.onTimestamp(6 * frame30)
        assertNull(m.onTimestamp(0L))          // timestamp went backwards → history dropped
        assertEquals(30.0, m.onTimestamp(frame30)!!, 0.01)
    }
}
