package com.mingjw.camera.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tap on the center-cropped preview → 3A metering box (CONTROL_AF_REGIONS / CONTROL_AE_REGIONS).
 * Pure math so it is unit-tested; the caller builds the MeteringRectangle.
 */
object TouchMetering {
    data class Point(val x: Float, val y: Float)
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /**
     * Tap at ([x], [y]) on a [viewWidth]×[viewHeight] container that the preview of a
     * [bufferWidth]×[bufferHeight] stream covers (center-crop, like PreviewTransform) →
     * normalized [0,1] point in the sensor-oriented buffer.
     *
     * On screen the buffer is rotated clockwise by (sensor − display) for back cameras, and by
     * (sensor + display) then mirrored for front cameras; this undoes both.
     */
    fun viewToBuffer(
        x: Float,
        y: Float,
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        displayRotation: Int,
        sensorOrientation: Int,
        isFrontFacing: Boolean
    ): Point {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return Point(0.5f, 0.5f)
        // Upright content size on screen (same as PreviewTransform.coverSize).
        val landscape = displayRotation == 90 || displayRotation == 270
        val longSide = maxOf(bufferWidth, bufferHeight).toFloat()
        val shortSide = minOf(bufferWidth, bufferHeight).toFloat()
        val contentW = if (landscape) longSide else shortSide
        val contentH = if (landscape) shortSide else longSide
        val cover = max(viewWidth / contentW, viewHeight / contentH)
        var u = ((x - viewWidth / 2f) / (contentW * cover) + 0.5f).coerceIn(0f, 1f)
        val v = ((y - viewHeight / 2f) / (contentH * cover) + 0.5f).coerceIn(0f, 1f)
        if (isFrontFacing) u = 1f - u
        val r = if (isFrontFacing) (sensorOrientation + displayRotation) % 360
            else (sensorOrientation - displayRotation + 360) % 360
        // Inverse of a clockwise rotation by r of the unit square.
        return when (r) {
            90 -> Point(v, 1f - u)
            180 -> Point(1f - u, 1f - v)
            270 -> Point(1f - v, u)
            else -> Point(u, v)
        }
    }

    /**
     * [point] (buffer-normalized) → square box inside the region coordinate system
     * ([regionLeft], [regionTop], [regionWidth]×[regionHeight]): the zoomed field of view, i.e. the
     * whole active array with CONTROL_ZOOM_RATIO, the crop region otherwise. The stream sees the
     * largest centered part of that region with its own aspect ratio. [sizeFraction]: box side as
     * a fraction of the shorter visible side; the box is shifted to stay inside the region.
     */
    fun meteringBox(
        point: Point,
        regionLeft: Int,
        regionTop: Int,
        regionWidth: Int,
        regionHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        sizeFraction: Float = 0.15f
    ): Box {
        val streamAspect = bufferWidth.toFloat() / bufferHeight
        val regionAspect = regionWidth.toFloat() / regionHeight
        val visW = if (streamAspect > regionAspect) regionWidth.toFloat() else regionHeight * streamAspect
        val visH = if (streamAspect > regionAspect) regionWidth / streamAspect else regionHeight.toFloat()
        val visLeft = regionLeft + (regionWidth - visW) / 2f
        val visTop = regionTop + (regionHeight - visH) / 2f
        val half = min(visW, visH) * sizeFraction / 2f
        val cx = (visLeft + point.x * visW).coerceIn(regionLeft + half, regionLeft + regionWidth - half)
        val cy = (visTop + point.y * visH).coerceIn(regionTop + half, regionTop + regionHeight - half)
        return Box((cx - half).roundToInt(), (cy - half).roundToInt(), (cx + half).roundToInt(), (cy + half).roundToInt())
    }
}
