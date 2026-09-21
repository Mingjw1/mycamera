package com.mingjw.camera.core.combo

/**
 * Sliding-window frame rate from SENSOR_TIMESTAMP values, computed the same way
 * CameraITS validates metadata fps: (n-1) * 1e9 / (t_last - t_first).
 */
class FpsMeter(private val window: Int = 30) {
    private val stamps = ArrayDeque<Long>(window)

    @Synchronized
    fun onTimestamp(ns: Long): Double? {
        if (stamps.isNotEmpty() && ns <= stamps.last()) stamps.clear()
        stamps.addLast(ns)
        while (stamps.size > window) stamps.removeFirst()
        if (stamps.size < 2) return null
        val span = stamps.last() - stamps.first()
        if (span <= 0L) return null
        return (stamps.size - 1) * 1_000_000_000.0 / span
    }

    @Synchronized
    fun reset() = stamps.clear()
}
