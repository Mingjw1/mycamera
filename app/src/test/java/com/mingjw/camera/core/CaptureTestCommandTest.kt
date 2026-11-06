package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureTestCommandTest {

    private fun parse(extras: Map<String, Any>): CaptureTestCommand = CaptureTestCommand.parse(
        getInt = { key, default -> extras[key] as? Int ?: default },
        getBoolean = { key, default -> extras[key] as? Boolean ?: default },
        getString = { key -> extras[key] as? String }
    )

    @Test
    fun defaultsToOneImmediateShot() {
        assertEquals(CaptureTestCommand(), parse(emptyMap()))
    }

    @Test
    fun readsEveryExtra() {
        val cmd = parse(mapOf("count" to 3, "interval_ms" to 100, "reconfig_first" to true, "delay_ms" to 50, "tag" to "TC2"))
        assertEquals(CaptureTestCommand(count = 3, intervalMs = 100, reconfigFirst = true, delayMs = 50, tag = "TC2"), cmd)
    }

    @Test
    fun clampsOutOfRangeValues() {
        val cmd = parse(mapOf("count" to 0, "interval_ms" to -5, "delay_ms" to -1, "tag" to " "))
        assertEquals(CaptureTestCommand(count = 1, intervalMs = 0, delayMs = 0, tag = "capture"), cmd)
        assertEquals(20, parse(mapOf("count" to 500)).count)
    }

    @Test
    fun shotsStartAfterDelayAndAreSpacedByInterval() {
        assertEquals(listOf(50L, 150L, 250L), CaptureTestCommand(count = 3, intervalMs = 100, delayMs = 50).shotDelaysMs())
        assertEquals(listOf(0L), CaptureTestCommand().shotDelaysMs())
    }
}
