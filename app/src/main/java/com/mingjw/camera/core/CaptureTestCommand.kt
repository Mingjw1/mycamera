package com.mingjw.camera.core

/**
 * Capture driven from adb, for HAL test cases:
 *
 *   adb shell am broadcast -a com.mingjw.camera.action.CAPTURE -p com.mingjw.camera \
 *     --ei count 3 --ei interval_ms 100 --ez reconfig_first true --ei delay_ms 50 --es tag TC2
 *
 * MainActivity listens only while resumed and the broadcast does not pause it, so the shots run on the
 * camera and session that are already open (an `am start` intent would pause the activity first, which
 * closes and reopens the camera).
 * - count / interval_ms: shots, and the time between two shot triggers.
 * - reconfig_first: recreate the capture session first (legacy pipeline only), then wait delay_ms
 *   after onConfigured before the first shot; without it the first shot waits delay_ms from now.
 *   Same streams, so cameraserver does not call the HAL's configureStreams again.
 * - tag: written in every "CaptureTest" log line, to find the shots in the HAL logs.
 */
data class CaptureTestCommand(
    val count: Int = 1,
    val intervalMs: Long = 0,
    val reconfigFirst: Boolean = false,
    val delayMs: Long = 0,
    val tag: String = "capture"
) {
    /** Delay of each shot trigger, counted from the start point (now, or onConfigured with reconfig_first). */
    fun shotDelaysMs(): List<Long> = List(count) { i -> delayMs + i * intervalMs }

    companion object {
        const val ACTION = "com.mingjw.camera.action.CAPTURE"
        const val LOG_TAG = "CaptureTest"
        private const val MAX_COUNT = 20

        /** Reads the extras through lookups, so the parsing runs in JVM unit tests without an Intent. */
        fun parse(
            getInt: (String, Int) -> Int,
            getBoolean: (String, Boolean) -> Boolean,
            getString: (String) -> String?
        ): CaptureTestCommand = CaptureTestCommand(
            count = getInt("count", 1).coerceIn(1, MAX_COUNT),
            intervalMs = getInt("interval_ms", 0).coerceAtLeast(0).toLong(),
            reconfigFirst = getBoolean("reconfig_first", false),
            delayMs = getInt("delay_ms", 0).coerceAtLeast(0).toLong(),
            tag = getString("tag")?.takeIf { it.isNotBlank() } ?: "capture"
        )
    }
}
