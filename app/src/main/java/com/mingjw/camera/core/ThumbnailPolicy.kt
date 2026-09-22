package com.mingjw.camera.core

/** Pure sizing rule for gallery-button thumbnails. */
object ThumbnailPolicy {
    /**
     * Power-of-two BitmapFactory.Options.inSampleSize that brings the longest side to ≤ [maxSide].
     * Degenerate inputs (zero/negative) decode at full size (1).
     */
    fun sampleSizeFor(width: Int, height: Int, maxSide: Int): Int {
        if (width <= 0 || height <= 0 || maxSide <= 0) return 1
        var sample = 1
        var longest = maxOf(width, height)
        while (longest > maxSide) {
            sample *= 2
            longest = maxOf(width, height) / sample
        }
        return sample
    }
}
