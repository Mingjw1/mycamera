package com.mingjw.camera.core.combo

import java.util.Locale
import kotlin.math.roundToInt

/** Linear slider ↔ zoom-ratio mapping over the HAL-reported CONTROL_ZOOM_RATIO_RANGE. */
object ZoomMapping {
    fun toZoom(progress: Int, max: Int, lower: Float, upper: Float): Float {
        if (max <= 0 || upper <= lower) return lower
        val t = progress.coerceIn(0, max).toFloat() / max
        return lower + t * (upper - lower)
    }

    fun toProgress(zoom: Float, max: Int, lower: Float, upper: Float): Int {
        if (max <= 0 || upper <= lower) return 0
        val t = ((zoom - lower) / (upper - lower)).coerceIn(0f, 1f)
        return (t * max).toInt()
    }

    /** "0.6x", "1x", "2.5x", "10x". */
    fun label(zoom: Float): String {
        val tenths = (zoom * 10f).roundToInt()
        return if (tenths % 10 == 0) "${tenths / 10}x" else String.format(Locale.US, "%.1fx", tenths / 10f)
    }
}
