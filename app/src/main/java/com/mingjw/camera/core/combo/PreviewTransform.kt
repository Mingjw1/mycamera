package com.mingjw.camera.core.combo

import kotlin.math.ceil
import kotlin.math.max

/**
 * Center-crop transform for a camera preview drawn on a TextureView.
 *
 * TextureView maps the buffer — delivered in the device's natural (portrait) orientation, i.e.
 * bufferHeight wide × bufferWidth tall — onto the view rect by stretching. The returned
 * transform undoes that stretch, scales uniformly so the image COVERS the view (excess is
 * cropped, nothing is distorted or letterboxed) and rotates for landscape displays.
 * Apply as: matrix.setScale(scaleX, scaleY, cx, cy); matrix.postRotate(rotation, cx, cy).
 */
object PreviewTransform {
    data class Transform(val scaleX: Float, val scaleY: Float, val rotation: Float)

    fun centerCrop(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        displayRotation: Int,
        sensorOrientation: Int = 90,
        isFrontFacing: Boolean = false
    ): Transform {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return Transform(1f, 1f, 0f)
        }
        // Natural-orientation content size.
        val contentW = bufferHeight.toFloat()
        val contentH = bufferWidth.toFloat()
        var rotation = when (displayRotation) {
            90 -> -90f
            180 -> 180f
            270 -> 90f
            else -> 0f
        }
        // Account for sensors mounted at angles other than standard 90° rear (e.g. 270° front sensor)
        if (sensorOrientation != 90) {
            val delta = (sensorOrientation - 90 + 360) % 360
            rotation = (rotation + delta + 360f) % 360f
            if (rotation > 180f) rotation -= 360f
        }

        // Size the content occupies on screen after rotation.
        val rotatedW = if (displayRotation == 90 || displayRotation == 270) contentH else contentW
        val rotatedH = if (displayRotation == 90 || displayRotation == 270) contentW else contentH
        val cover = max(viewWidth / rotatedW, viewHeight / rotatedH)

        var scaleX = cover * contentW / viewWidth
        val scaleY = cover * contentH / viewHeight
        if (isFrontFacing) {
            scaleX = -scaleX
        }
        return Transform(
            scaleX = scaleX,
            scaleY = scaleY,
            rotation = rotation
        )
    }

    /**
     * Center-crop for a SurfaceView, which takes no matrix: the compositor already turns the buffer
     * upright for the display and scales it to the view bounds. Returns the view size that COVERS
     * [viewWidth]×[viewHeight] at the content's aspect ratio; centre the view and let the parent clip.
     */
    fun coverSize(viewWidth: Int, viewHeight: Int, bufferWidth: Int, bufferHeight: Int, displayRotation: Int): Dim {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return Dim(viewWidth, viewHeight)
        }
        // Upright content size on screen: portrait displays see the landscape buffer turned on its side.
        val landscape = displayRotation == 90 || displayRotation == 270
        val contentW = if (landscape) bufferWidth.toFloat() else bufferHeight.toFloat()
        val contentH = if (landscape) bufferHeight.toFloat() else bufferWidth.toFloat()
        val cover = max(viewWidth / contentW, viewHeight / contentH)
        return Dim(
            max(viewWidth, ceil(contentW * cover - 0.001f).toInt()),
            max(viewHeight, ceil(contentH * cover - 0.001f).toInt())
        )
    }
}
