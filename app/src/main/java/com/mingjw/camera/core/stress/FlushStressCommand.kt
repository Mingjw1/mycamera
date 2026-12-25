package com.mingjw.camera.core.stress

import kotlin.random.Random

/**
 * Flush stress from adb, for the HAL flush / in-flight request races
 * (docs/superpowers/specs/2026-11-20-flush-inflight-stress-design.md):
 *
 *   adb shell am broadcast -a com.mingjw.camera.action.FLUSH_STRESS -p com.mingjw.camera \
 *     --ei cycles 2000 --ei interval_ms 30 --ei jitter_ms 30 \
 *     --es ev_list "0,-6,-12" --ei ev_every 5 --ei capture_every 0 --es tag TC3
 *
 * One cycle: optional still, optional EV sequence, wait interval + rand(0..jitter),
 * abortCaptures() (the HAL flush), setRepeatingRequest again.
 * - cycles: number of abortCaptures().
 * - interval_ms / jitter_ms: time between two aborts; 0 / 0 runs the next cycle right away.
 * - ev_list: EV steps of the Moto EV preview sequence (com.lenovo.moto.postproc.ev_info_list), injected
 *   every ev_every cycles before the abort; the HAL marks the preview buffers of the non-zero EVs as
 *   errors (skip preview), counted from onCaptureBufferLost. Empty: no EV sequence.
 * - capture_every: a still request every N cycles before the abort (still in flight at the flush); 0: none.
 * - tag: written in every "FlushStress" log line.
 */
data class FlushStressCommand(
    val cycles: Int = 500,
    val intervalMs: Int = 30,
    val jitterMs: Int = 30,
    val evList: List<Int> = emptyList(),
    val evEvery: Int = 1,
    val captureEvery: Int = 0,
    val tag: String = "flush"
) {
    /** Time to wait before the abort of a cycle. */
    fun nextDelayMs(random: Random): Long =
        intervalMs.toLong() + if (jitterMs > 0) random.nextInt(jitterMs + 1) else 0

    /** Cycles are 1-based. */
    fun injectsEv(cycle: Int): Boolean = evList.isNotEmpty() && cycle % evEvery == 0

    fun capturesStill(cycle: Int): Boolean = captureEvery > 0 && cycle % captureEvery == 0

    /** com.lenovo.moto.postproc.ev_info_list: [ev_step, ae_lock, ae_bracket_mode] per frame; the HAL reads the EV only. */
    fun evInfoList(): IntArray = evList.flatMap { listOf(it, 0, 0) }.toIntArray()

    /** Preview frames the HAL should skip per EV sequence: from the first non-zero EV to the end. */
    fun expectedSkipsPerSequence(): Int {
        val first = evList.indexOfFirst { it != 0 }
        return if (first < 0) 0 else evList.size - first
    }

    fun describe(): String = "cycles=$cycles interval=${intervalMs}ms jitter=${jitterMs}ms " +
        "ev_list=${evList.joinToString(",").ifEmpty { "-" }} ev_every=$evEvery capture_every=$captureEvery"

    companion object {
        const val ACTION = "com.mingjw.camera.action.FLUSH_STRESS"
        const val STOP_ACTION = "com.mingjw.camera.action.FLUSH_STRESS_STOP"
        const val LOG_TAG = "FlushStress"
        private const val MAX_CYCLES = 100_000
        /** ev_frame_number is a byte in the HAL. */
        private const val MAX_EVS = 32

        fun parse(
            getInt: (String, Int) -> Int,
            getString: (String) -> String?
        ): FlushStressCommand = FlushStressCommand(
            cycles = getInt("cycles", 500).coerceIn(1, MAX_CYCLES),
            intervalMs = getInt("interval_ms", 30).coerceAtLeast(0),
            jitterMs = getInt("jitter_ms", 30).coerceAtLeast(0),
            evList = parseEvList(getString("ev_list")),
            evEvery = getInt("ev_every", 1).coerceAtLeast(1),
            captureEvery = getInt("capture_every", 0).coerceAtLeast(0),
            tag = getString("tag")?.takeIf { it.isNotBlank() } ?: "flush"
        )

        /** "0,-6,-12" -> [0, -6, -12]; entries that are not numbers are dropped. */
        fun parseEvList(text: String?): List<Int> =
            text.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.take(MAX_EVS)
    }
}
