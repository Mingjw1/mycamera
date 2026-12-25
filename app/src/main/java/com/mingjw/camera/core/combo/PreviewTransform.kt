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
        displayRotation: Int
    ): Transform {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return Transform(1f, 1f, 0f)
        }
        // Natural-orientation content size:
        // A camera sensor buffer is displayed upright in natural (portrait) orientation.
        // For landscape buffers (w >= h), it turns upright with short side wide x long side tall.
        // For portrait buffers (w < h), the buffer is already upright with width w x height h.
        val contentW = minOf(bufferWidth, bufferHeight).toFloat()
        val contentH = maxOf(bufferWidth, bufferHeight).toFloat()
        // No sensor-orientation or front-mirror term: the camera sets them as the SurfaceTexture's
        // buffer transform (TextureView applies it), so the buffer already arrives upright and mirrored.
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

    /**
     * Center-crop for a SurfaceView, which takes no matrix: the compositor already turns the buffer
     * upright for the display and scales it to the view bounds. Returns the view size that COVERS
     * [viewWidth]×[viewHeight] at the content's aspect ratio; centre the view and let the parent clip.
     */
    fun coverSize(viewWidth: Int, viewHeight: Int, bufferWidth: Int, bufferHeight: Int, displayRotation: Int): Dim {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) {
            return Dim(viewWidth, viewHeight)
        }
        // Upright content size on screen: portrait displays see the short side wide x long side tall.
        val landscape = displayRotation == 90 || displayRotation == 270
        val longSide = maxOf(bufferWidth, bufferHeight).toFloat()
        val shortSide = minOf(bufferWidth, bufferHeight).toFloat()
        val contentW = if (landscape) longSide else shortSide
        val contentH = if (landscape) shortSide else longSide
        val cover = max(viewWidth / contentW, viewHeight / contentH)
        return Dim(
            max(viewWidth, ceil(contentW * cover - 0.001f).toInt()),
            max(viewHeight, ceil(contentH * cover - 0.001f).toInt())
        )
    }
}
