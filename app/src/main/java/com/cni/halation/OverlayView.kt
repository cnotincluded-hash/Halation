package com.cni.halation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/** Draws everything on top of the viewfinder: peaking, zebras, grid, level, histogram, focus ring. */
class OverlayView(ctx: Context) : View(ctx) {

    var showGrid = true
    var showLevel = true
    var showHistogram = true
    var overlay: Bitmap? = null
    var histogram: IntArray? = null
    var rollDeg = 0f

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bmpPaint = Paint().apply { isFilterBitmap = false }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF; strokeWidth = dp(1f)
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(2f) }
    private val histoBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }
    private val histoFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.5f)
    }
    private val dst = Rect()
    private val histoPath = Path()

    private var focusX = -1f
    private var focusY = -1f
    private var focusAt = 0L

    fun showFocus(x: Float, y: Float) {
        focusX = x; focusY = y
        focusAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        overlay?.let {
            dst.set(0, 0, width, height)
            c.drawBitmap(it, null, dst, bmpPaint)
        }

        if (showGrid) {
            for (i in 1..2) {
                c.drawLine(w * i / 3f, 0f, w * i / 3f, h, gridPaint)
                c.drawLine(0f, h * i / 3f, w, h * i / 3f, gridPaint)
            }
        }

        if (showLevel) {
            var dev = ((rollDeg % 90f) + 90f) % 90f
            if (dev > 45f) dev -= 90f
            val level = abs(dev) < 1f
            levelPaint.color = if (level) 0xFF39FF6A.toInt() else 0xCCFFFFFF.toInt()
            val cx = w / 2f
            val cy = h / 2f
            val half = w * 0.14f
            c.save()
            c.rotate(rollDeg, cx, cy)
            c.drawLine(cx - half, cy, cx - dp(10f), cy, levelPaint)
            c.drawLine(cx + dp(10f), cy, cx + half, cy, levelPaint)
            c.restore()
            if (!level) {
                levelPaint.color = 0x55FFFFFF
                c.drawLine(cx - half - dp(14f), cy, cx - half - dp(4f), cy, levelPaint)
                c.drawLine(cx + half + dp(4f), cy, cx + half + dp(14f), cy, levelPaint)
            }
        }

        val hist = histogram
        if (showHistogram && hist != null) {
            val bw = dp(120f)
            val bh = dp(56f)
            val left = w - bw - dp(12f)
            val top = dp(12f)
            c.drawRoundRect(RectF(left, top, left + bw, top + bh), dp(8f), dp(8f), histoBg)
            // 64 buckets, log scaled so shadows and highlights stay visible
            val buckets = FloatArray(64)
            for (i in 0 until 256) buckets[i / 4] += hist[i].toFloat()
            var maxV = 1f
            for (v in buckets) maxV = max(maxV, ln(1f + v))
            histoPath.reset()
            histoPath.moveTo(left + dp(4f), top + bh - dp(4f))
            val innerW = bw - dp(8f)
            val innerH = bh - dp(8f)
            for (i in 0 until 64) {
                val x = left + dp(4f) + innerW * i / 63f
                val y = top + bh - dp(4f) - innerH * (ln(1f + buckets[i]) / maxV)
                histoPath.lineTo(x, y)
            }
            histoPath.lineTo(left + dp(4f) + innerW, top + bh - dp(4f))
            histoPath.close()
            c.drawPath(histoPath, histoFill)
        }

        if (focusX >= 0f) {
            val age = SystemClock.uptimeMillis() - focusAt
            if (age < 1500) {
                val alpha = if (age < 900) 255 else (255 * (1500 - age) / 600).toInt()
                focusPaint.color = Color.argb(alpha, 255, 106, 61)
                c.drawCircle(focusX, focusY, dp(34f), focusPaint)
                postInvalidateOnAnimation()
            } else {
                focusX = -1f
            }
        }
    }
}
