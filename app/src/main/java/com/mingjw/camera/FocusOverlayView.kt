package com.mingjw.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.hardware.camera2.CaptureResult
import android.util.AttributeSet
import android.view.View

/**
 * Touch-AF ring over the preview: white while scanning, green focused, red not focused, an
 * "AE/AF LOCK" badge while the 3A is locked, and a vertical EV scale (sun marker + value) while the
 * exposure is dragged. Does not consume touches.
 */
class FocusOverlayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private companion object {
        const val HIDE_AFTER_SHOW_MS = 4000L
        const val HIDE_AFTER_SETTLE_MS = 1500L
    }

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFCC00.toInt()
        textSize = 13 * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(3 * density, 0f, 0f, 0xFF000000.toInt())
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        strokeWidth = 2 * density
    }
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFCC00.toInt()
        strokeWidth = 2 * density
    }
    private val evTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFCC00.toInt()
        textSize = 13 * density
        isFakeBoldText = true
        setShadowLayer(3 * density, 0f, 0f, 0xFF000000.toInt())
    }

    private var point: PointF? = null
    /** EV scale: null = hidden; fraction 0 (min) .. 1 (max) and the label. */
    private var evFraction: Float? = null
    private var evLabel = ""
    private var afState: Int? = null
    private var settled = false

    var locked = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) scheduleHide(HIDE_AFTER_SETTLE_MS)
            invalidate()
        }

    private val hide = Runnable {
        evFraction = null
        if (!locked) point = null
        invalidate()
    }

    fun showAt(x: Float, y: Float) {
        point = PointF(x, y)
        afState = null
        settled = false
        scheduleHide(HIDE_AFTER_SHOW_MS)
        invalidate()
    }

    /** Shows the EV scale at [index] in [min]..[max] (next to the ring, or at the right edge without one). */
    fun showEv(index: Int, min: Int, max: Int, value: Float) {
        evFraction = if (max > min) (index - min).toFloat() / (max - min) else 0.5f
        evLabel = String.format(java.util.Locale.US, "%+.1f", value)
        scheduleHide(HIDE_AFTER_SHOW_MS)
        invalidate()
    }

    fun clear() {
        removeCallbacks(hide)
        point = null
        evFraction = null
        locked = false
        invalidate()
    }

    /** CONTROL_AF_STATE of the latest preview result. */
    fun setAfState(state: Int?) {
        if (point == null || state == afState) return
        afState = state
        val nowSettled = state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
        if (nowSettled && !settled) scheduleHide(HIDE_AFTER_SETTLE_MS)
        settled = nowSettled
        invalidate()
    }

    private fun scheduleHide(delay: Long) {
        removeCallbacks(hide)
        postDelayed(hide, delay)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = point
        val radius = 36 * density
        if (p != null) {
            ringPaint.color = when (afState) {
                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> 0xFF33DD55.toInt()
                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> 0xFFFF4444.toInt()
                else -> if (locked) 0xFFFFCC00.toInt() else 0xFFFFFFFF.toInt()
            }
            canvas.drawCircle(p.x, p.y, radius, ringPaint)
            canvas.drawCircle(p.x, p.y, 3 * density, ringPaint)
        }
        evFraction?.let { f ->
            val track = 160 * density
            val x = if (p != null) (p.x + radius + 20 * density).coerceAtMost(width - 48 * density) else width - 48 * density
            val cy = p?.y ?: (height / 2f)
            val top = (cy - track / 2).coerceIn(8 * density, (height - track - 8 * density).coerceAtLeast(8 * density))
            val sunY = top + track * (1f - f)
            val sunR = 7 * density
            if (sunY - sunR > top) canvas.drawLine(x, top, x, sunY - sunR - 3 * density, trackPaint)
            if (sunY + sunR < top + track) canvas.drawLine(x, sunY + sunR + 3 * density, x, top + track, trackPaint)
            canvas.drawCircle(x, sunY, sunR, sunPaint)
            canvas.drawText(evLabel, x + sunR + 6 * density, sunY + evTextPaint.textSize / 3, evTextPaint)
        }
        if (locked) {
            val x = p?.x ?: (width / 2f)
            val y = if (p != null) (p.y - radius - 10 * density).coerceAtLeast(badgePaint.textSize) else height / 2f
            canvas.drawText("AE/AF LOCK", x, y, badgePaint)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hide)
        super.onDetachedFromWindow()
    }
}
