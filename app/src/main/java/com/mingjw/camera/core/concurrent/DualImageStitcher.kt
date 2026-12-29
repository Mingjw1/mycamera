package com.mingjw.camera.core.concurrent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.mingjw.camera.core.combo.Dim
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Composite image stitcher for WhatsApp / Instagram / BeReal-style dual camera photos.
 *
 * Produces a single high-quality merged JPEG image from two camera frames:
 * - PiP (Picture-in-Picture): The primary camera forms the full background, and the secondary
 *   camera is rendered as an inset card in the top-right corner with rounded corners and a border.
 * - Split: The two camera frames are stacked vertically (or horizontally) with a clean divider.
 */
object DualImageStitcher {

    data class PipConfig(
        val widthFraction: Float = 0.30f,
        val marginFraction: Float = 0.04f,
        val cornerRadiusFraction: Float = 0.08f,
        val borderWidthDp: Float = 3f,
        val borderColor: Int = Color.WHITE,
        val shadowColor: Int = 0x66000000
    )

    data class SplitConfig(
        val dividerWidthPx: Int = 4,
        val dividerColor: Int = Color.BLACK,
        val isVertical: Boolean = true
    )

    data class PipLayout(
        val containerWidth: Int,
        val containerHeight: Int,
        val insetLeft: Float,
        val insetTop: Float,
        val insetRight: Float,
        val insetBottom: Float,
        val cornerRadius: Float,
        val strokeWidth: Float
    ) {
        val insetWidth: Float get() = insetRight - insetLeft
        val insetHeight: Float get() = insetBottom - insetTop
        fun toRectF(): RectF = RectF(insetLeft, insetTop, insetRight, insetBottom)
    }

    data class SplitLayout(
        val targetWidth: Int,
        val targetHeight: Int,
        val primaryLeft: Int,
        val primaryTop: Int,
        val primaryRight: Int,
        val primaryBottom: Int,
        val secondaryLeft: Int,
        val secondaryTop: Int,
        val secondaryRight: Int,
        val secondaryBottom: Int,
        val dividerLeft: Int,
        val dividerTop: Int,
        val dividerRight: Int,
        val dividerBottom: Int
    ) {
        fun toPrimaryRect(): Rect = Rect(primaryLeft, primaryTop, primaryRight, primaryBottom)
        fun toSecondaryRect(): Rect = Rect(secondaryLeft, secondaryTop, secondaryRight, secondaryBottom)
        fun toDividerRect(): Rect = Rect(dividerLeft, dividerTop, dividerRight, dividerBottom)
    }

    /** Pure geometric layout calculation for PiP, testable on JVM without Android native Canvas. */
    fun computePipLayout(
        primaryWidth: Int,
        primaryHeight: Int,
        secondaryWidth: Int,
        secondaryHeight: Int,
        config: PipConfig = PipConfig()
    ): PipLayout {
        val pw = max(1, primaryWidth)
        val ph = max(1, primaryHeight)
        val sw = max(1, secondaryWidth)
        val sh = max(1, secondaryHeight)

        val pipWidth = pw * config.widthFraction.coerceIn(0.15f, 0.50f)
        val secondaryAspect = sh.toFloat() / sw.toFloat()
        val pipHeight = pipWidth * secondaryAspect

        val marginX = pw * config.marginFraction.coerceIn(0.01f, 0.10f)
        val marginY = ph * config.marginFraction.coerceIn(0.01f, 0.10f)

        val left = pw - marginX - pipWidth
        val top = marginY
        val right = pw - marginX
        val bottom = top + pipHeight

        val cornerRadius = pipWidth * config.cornerRadiusFraction.coerceIn(0.02f, 0.20f)
        val strokeWidth = (pw / 360f * config.borderWidthDp).coerceAtLeast(2f)

        return PipLayout(
            containerWidth = pw,
            containerHeight = ph,
            insetLeft = left,
            insetTop = top,
            insetRight = right,
            insetBottom = bottom,
            cornerRadius = cornerRadius,
            strokeWidth = strokeWidth
        )
    }

    /** Pure geometric layout calculation for Split screen, testable on JVM. */
    fun computeSplitLayout(
        primaryWidth: Int,
        primaryHeight: Int,
        secondaryWidth: Int,
        secondaryHeight: Int,
        config: SplitConfig = SplitConfig()
    ): SplitLayout {
        val pw = max(1, primaryWidth)
        val ph = max(1, primaryHeight)
        val sw = max(1, secondaryWidth)
        val sh = max(1, secondaryHeight)

        return if (config.isVertical) {
            val width = max(pw, sw)
            val primaryH = (width.toFloat() * (ph.toFloat() / pw)).roundToInt()
            val secondaryH = (width.toFloat() * (sh.toFloat() / sw)).roundToInt()
            val totalHeight = primaryH + config.dividerWidthPx + secondaryH

            SplitLayout(
                targetWidth = width,
                targetHeight = totalHeight,
                primaryLeft = 0,
                primaryTop = 0,
                primaryRight = width,
                primaryBottom = primaryH,
                secondaryLeft = 0,
                secondaryTop = primaryH + config.dividerWidthPx,
                secondaryRight = width,
                secondaryBottom = totalHeight,
                dividerLeft = 0,
                dividerTop = primaryH,
                dividerRight = width,
                dividerBottom = primaryH + config.dividerWidthPx
            )
        } else {
            val height = max(ph, sh)
            val primaryW = (height.toFloat() * (pw.toFloat() / ph)).roundToInt()
            val secondaryW = (height.toFloat() * (sw.toFloat() / sh)).roundToInt()
            val totalWidth = primaryW + config.dividerWidthPx + secondaryW

            SplitLayout(
                targetWidth = totalWidth,
                targetHeight = height,
                primaryLeft = 0,
                primaryTop = 0,
                primaryRight = primaryW,
                primaryBottom = height,
                secondaryLeft = primaryW + config.dividerWidthPx,
                secondaryTop = 0,
                secondaryRight = totalWidth,
                secondaryBottom = height,
                dividerLeft = primaryW,
                dividerTop = 0,
                dividerRight = primaryW + config.dividerWidthPx,
                dividerBottom = height
            )
        }
    }

    /**
     * Stitches [primary] as the main canvas and embeds [secondary] as an inset PiP card
     * in the top-right corner with rounded corners and a white border.
     */
    fun stitchPip(
        primary: Bitmap,
        secondary: Bitmap,
        config: PipConfig = PipConfig()
    ): Bitmap {
        val layout = computePipLayout(primary.width, primary.height, secondary.width, secondary.height, config)
        val insetRect = layout.toRectF()
        val composite = Bitmap.createBitmap(layout.containerWidth, layout.containerHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(composite)

        // 1. Draw primary background
        canvas.drawBitmap(primary, 0f, 0f, null)

        // 2. Draw shadow / border behind secondary
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = config.borderColor
            strokeWidth = layout.strokeWidth
        }

        val cardPath = Path().apply {
            addRoundRect(
                insetRect,
                layout.cornerRadius,
                layout.cornerRadius,
                Path.Direction.CW
            )
        }

        // 3. Draw secondary bitmap clipped inside rounded card
        canvas.save()
        canvas.clipPath(cardPath)
        val srcRect = Rect(0, 0, secondary.width, secondary.height)
        val dstRect = Rect(
            layout.insetLeft.roundToInt(),
            layout.insetTop.roundToInt(),
            layout.insetRight.roundToInt(),
            layout.insetBottom.roundToInt()
        )
        canvas.drawBitmap(secondary, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        canvas.restore()

        // 4. Draw outer border on top of clipped secondary
        canvas.drawRoundRect(insetRect, layout.cornerRadius, layout.cornerRadius, borderPaint)

        return composite
    }

    /**
     * Stitches [primary] and [secondary] together in a split layout with a divider.
     */
    fun stitchSplit(
        primary: Bitmap,
        secondary: Bitmap,
        config: SplitConfig = SplitConfig()
    ): Bitmap {
        val layout = computeSplitLayout(primary.width, primary.height, secondary.width, secondary.height, config)
        val composite = Bitmap.createBitmap(layout.targetWidth, layout.targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(composite)

        canvas.drawColor(config.dividerColor)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val srcPrimary = Rect(0, 0, primary.width, primary.height)
        canvas.drawBitmap(primary, srcPrimary, layout.toPrimaryRect(), paint)

        val srcSecondary = Rect(0, 0, secondary.width, secondary.height)
        canvas.drawBitmap(secondary, srcSecondary, layout.toSecondaryRect(), paint)

        return composite
    }

    /** Compresses a bitmap into JPEG byte array. */
    fun bitmapToJpeg(bitmap: Bitmap, quality: Int = 95): ByteArray {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 100), baos)
        return baos.toByteArray()
    }
}
