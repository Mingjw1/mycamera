package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TextureView stretches the (natural-orientation) buffer onto the view rect. The transform must
 * undo that stretch, scale uniformly to COVER the view (crop, never letterbox or distort) and
 * rotate for landscape displays.
 */
class PreviewTransformTest {
    private val eps = 0.001f

    @Test
    fun portraitBufferMatchesViewExactly() {
        val t = PreviewTransform.centerCrop(viewWidth = 1080, viewHeight = 1920, bufferWidth = 1920, bufferHeight = 1080, displayRotation = 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
        assertEquals(0f, t.rotation, eps)
    }

    @Test
    fun portrait16x9BufferInto4x3ViewCropsTopAndBottom() {
        // Content is 1080x1920 in natural orientation; view is 1080x1440 → keep width, overflow height.
        val t = PreviewTransform.centerCrop(1080, 1440, 1920, 1080, 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1920f / 1440f, t.scaleY, eps)
        assertEquals(0f, t.rotation, eps)
    }

    @Test
    fun portrait4x3BufferInto16x9ViewCropsSides() {
        // Content is 1080x1440; view is 1080x1920 → scale by 1.333, overflow width.
        val t = PreviewTransform.centerCrop(1080, 1920, 1440, 1080, 0)
        assertEquals(1920f / 1440f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
    }

    @Test
    fun landscapeRotation90UndoesStretchAndRotates() {
        // Landscape view 1920x1080 showing a 1920x1080 buffer: natural content is 1080x1920,
        // stretched into the landscape rect; undo (0.5625, 1.777) then rotate -90.
        val t = PreviewTransform.centerCrop(1920, 1080, 1920, 1080, 90)
        assertEquals(1080f / 1920f, t.scaleX, eps)
        assertEquals(1920f / 1080f, t.scaleY, eps)
        assertEquals(-90f, t.rotation, eps)
    }

    @Test
    fun landscapeRotation270RotatesTheOtherWay() {
        val t = PreviewTransform.centerCrop(1920, 1080, 1920, 1080, 270)
        assertEquals(90f, t.rotation, eps)
    }

    @Test
    fun rotation180OnlyRotates() {
        val t = PreviewTransform.centerCrop(1080, 1920, 1920, 1080, 180)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
        assertEquals(180f, t.rotation, eps)
    }

    @Test
    fun coverSizeMatchingAspectIsTheView() {
        assertEquals(Dim(1080, 1920), PreviewTransform.coverSize(1080, 1920, 1920, 1080, 0))
    }

    @Test
    fun coverSize16x9BufferInto4x3ViewGrowsTall() {
        // Upright content 1080x1920 into 1080x1440: keep width, overflow height.
        assertEquals(Dim(1080, 1920), PreviewTransform.coverSize(1080, 1440, 1920, 1080, 0))
    }

    @Test
    fun coverSize4x3BufferInto16x9ViewGrowsWide() {
        // Upright content 1080x1440 (3:4) into 1080x1920: height 1920 → width 1440.
        assertEquals(Dim(1440, 1920), PreviewTransform.coverSize(1080, 1920, 1440, 1080, 0))
    }

    @Test
    fun coverSizeLandscapeKeepsBufferOrientation() {
        // Landscape view 1920x1080, 4:3 buffer upright as 1440x1080 → width 1920 → height 1440.
        assertEquals(Dim(1920, 1440), PreviewTransform.coverSize(1920, 1080, 1440, 1080, 90))
    }

    @Test
    fun coverSizeZeroViewIsPassedThrough() {
        assertEquals(Dim(0, 1920), PreviewTransform.coverSize(0, 1920, 1920, 1080, 0))
    }

    @Test
    fun zeroSizesYieldIdentity() {
        val t = PreviewTransform.centerCrop(0, 1920, 1920, 1080, 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
    }

    @Test
    fun frontCameraNeedsNoExtraRotationOrMirror() {
        // The camera's SurfaceTexture transform already rotates (sensor 270) and mirrors the front buffer.
        val t = PreviewTransform.centerCrop(1080, 1920, 1920, 1080, 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
        assertEquals(0f, t.rotation, eps)
    }

    @Test
    fun portraitBufferWidthSmallerThanHeightProducesUprightCropWithoutDistortion() {
        // When buffer is delivered as 1080x1920 (width < height) into 1080x1920 view:
        val t = PreviewTransform.centerCrop(viewWidth = 1080, viewHeight = 1920, bufferWidth = 1080, bufferHeight = 1920, displayRotation = 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
        assertEquals(0f, t.rotation, eps)

        // And coverSize should yield exact dimensions without swapping them:
        assertEquals(Dim(1080, 1920), PreviewTransform.coverSize(1080, 1920, 1080, 1920, 0))
    }

    @Test
    fun portraitBufferIntoShorterCanvasCropsWithoutChangingAspectRatio() {
        // A 1080x1920 stream covers a 1080x1440 canvas by cropping vertically, not stretching.
        val t = PreviewTransform.centerCrop(1080, 1440, 1080, 1920, 0)
        assertEquals(1f, t.scaleX, eps)
        assertEquals(1920f / 1440f, t.scaleY, eps)
        assertEquals(0f, t.rotation, eps)
        assertEquals(Dim(1080, 1920), PreviewTransform.coverSize(1080, 1440, 1080, 1920, 0))
    }

    @Test
    fun squareBufferScalesUniformly() {
        val t = PreviewTransform.centerCrop(viewWidth = 1080, viewHeight = 1920, bufferWidth = 1080, bufferHeight = 1080, displayRotation = 0)
        // 1080x1080 into 1080x1920 view: cover = 1920/1080 = 1.777f.
        assertEquals(1920f / 1080f, t.scaleX, eps)
        assertEquals(1f, t.scaleY, eps)
        assertEquals(Dim(1920, 1920), PreviewTransform.coverSize(1080, 1920, 1080, 1080, 0))
    }
}
