package com.mingjw.camera.core.stress

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FlushStressCommandTest {

    private fun parse(extras: Map<String, Any>): FlushStressCommand = FlushStressCommand.parse(
        getInt = { key, default -> extras[key] as? Int ?: default },
        getString = { key -> extras[key] as? String }
    )

    @Test
    fun defaults() {
        assertEquals(FlushStressCommand(), parse(emptyMap()))
    }

    @Test
    fun readsEveryExtra() {
        val cmd = parse(mapOf(
            "cycles" to 2000, "interval_ms" to 0, "jitter_ms" to 15, "ev_list" to "0,-6,-12",
            "ev_every" to 5, "capture_every" to 3, "tag" to "TC3"
        ))
        assertEquals(
            FlushStressCommand(2000, 0, 15, listOf(0, -6, -12), 5, 3, "TC3"),
            cmd
        )
    }

    @Test
    fun clampsOutOfRangeValues() {
        val cmd = parse(mapOf(
            "cycles" to 0, "interval_ms" to -1, "jitter_ms" to -1, "ev_every" to 0, "capture_every" to -2, "tag" to " "
        ))
        assertEquals(FlushStressCommand(cycles = 1, intervalMs = 0, jitterMs = 0, evEvery = 1, captureEvery = 0), cmd)
        assertEquals(100_000, parse(mapOf("cycles" to Int.MAX_VALUE)).cycles)
    }

    @Test
    fun parsesEvList() {
        assertEquals(listOf(0, -6, 12), FlushStressCommand.parseEvList(" 0, -6 ,12"))
        assertEquals(listOf(-6), FlushStressCommand.parseEvList("x,-6,"))
        assertEquals(emptyList<Int>(), FlushStressCommand.parseEvList(null))
        assertEquals(32, FlushStressCommand.parseEvList((1..40).joinToString(",")).size)
    }

    @Test
    fun evInfoListHasThreeValuesPerFrame() {
        val cmd = FlushStressCommand(evList = listOf(0, -6, -12))
        assertArrayEquals(intArrayOf(0, 0, 0, -6, 0, 0, -12, 0, 0), cmd.evInfoList())
    }

    @Test
    fun expectedSkipsCountFromFirstNonZeroEv() {
        assertEquals(2, FlushStressCommand(evList = listOf(0, -6, -12)).expectedSkipsPerSequence())
        assertEquals(3, FlushStressCommand(evList = listOf(0, -6, 0, -12)).expectedSkipsPerSequence())
        assertEquals(0, FlushStressCommand(evList = listOf(0, 0)).expectedSkipsPerSequence())
        assertEquals(0, FlushStressCommand().expectedSkipsPerSequence())
    }

    @Test
    fun schedulesEvAndStillByCycle() {
        val cmd = FlushStressCommand(evList = listOf(0, -6), evEvery = 2, captureEvery = 3)
        assertFalse(cmd.injectsEv(1))
        assertTrue(cmd.injectsEv(2))
        assertFalse(cmd.capturesStill(2))
        assertTrue(cmd.capturesStill(3))
        assertFalse(FlushStressCommand(evEvery = 1).injectsEv(1))
        assertFalse(FlushStressCommand(captureEvery = 0).capturesStill(1))
    }

    @Test
    fun delayStaysInIntervalPlusJitter() {
        val cmd = FlushStressCommand(intervalMs = 30, jitterMs = 10)
        val random = Random(1)
        repeat(200) {
            val delay = cmd.nextDelayMs(random)
            assertTrue(delay in 30..40)
        }
        assertEquals(0, FlushStressCommand(intervalMs = 0, jitterMs = 0).nextDelayMs(random))
    }
}
