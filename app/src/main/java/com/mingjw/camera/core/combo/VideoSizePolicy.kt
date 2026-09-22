package com.mingjw.camera.core.combo

import kotlin.math.abs

/**
 * Picks the recorder size for the legacy (non-combo) video path.
 *
 * Camera output sizes are not encoder sizes: a HAL may advertise 3264x2448 for MediaRecorder
 * while the device's H.264 encoder rejects it at prepare(). [isEncodable] is expected to be
 * backed by MediaCodecInfo.VideoCapabilities.isSizeSupported.
 */
object VideoSizePolicy {
    private const val RATIO_TOLERANCE = 0.1

    /**
     * Largest candidate that matches [ratio] (either orientation, ±0.1), has width ≤ [maxWidth]
     * and passes [isEncodable]. If no candidate matches the ratio, falls back to the largest
     * encodable candidate within [maxWidth]. Null when nothing is encodable.
     */
    fun choose(candidates: List<Dim>, ratio: Double, maxWidth: Int, isEncodable: (Dim) -> Boolean): Dim? {
        val usable = candidates.filter { it.width <= maxWidth && isEncodable(it) }
        val matchingRatio = usable.filter {
            val r = it.width.toDouble() / it.height.toDouble()
            abs(r - ratio) < RATIO_TOLERANCE || abs((1.0 / r) - ratio) < RATIO_TOLERANCE
        }
        return (matchingRatio.ifEmpty { usable }).maxByOrNull { it.area }
    }
}
