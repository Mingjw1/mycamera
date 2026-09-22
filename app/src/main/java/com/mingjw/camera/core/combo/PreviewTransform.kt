package com.mingjw.camera.core.combo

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

    fun centerCrop(viewWidth: Int, viewHeight: Int, bufferWidth: Int, bufferHeight: Int, displayRotation: Int): Transform {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return Transform(1f, 1f, 0f)
        }
        // Natural-orientation content size.
        val contentW = bufferHeight.toFloat()
        val contentH = bufferWidth.toFloat()
        val rotation = when (displayRotation) {
            90 -> -90f
            180 -> 180f
            270 -> 90f
            else -> 0f
        }
        // Size the content occupies on screen after rotation.
        val rotatedW = if (displayRotation == 90 || displayRotation == 270) contentH else contentW
        val rotatedH = if (displayRotation == 90 || displayRotation == 270) contentW else contentH
        val cover = max(viewWidth / rotatedW, viewHeight / rotatedH)
        // Undo the view stretch (view/content) and apply the uniform cover scale.
        return Transform(
            scaleX = cover * contentW / viewWidth,
            scaleY = cover * contentH / viewHeight,
            rotation = rotation
        )
    }
}
