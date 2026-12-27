package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/** Grafik arah pandang: H = kiri/kanan, V = atas/bawah (skala +-45 derajat). Latar hijau = fiksasi. */
class EyeGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var hAll = FloatArray(0)
    private var vAll = FloatArray(0)
    private var fixed = BooleanArray(0)
    private var currentIndex = 0

    private val hPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val vPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F97316")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#2E2E36")
        strokeWidth = 2f
    }
    private val fixPaint = Paint().apply { color = Color.argb(38, 16, 185, 129) }
    private val cursorPaint = Paint().apply {
        color = Color.argb(200, 255, 255, 255)
        strokeWidth = 2.5f
    }

    /** NaN = tidak ada pembacaan pada frame itu. */
    fun setTimeline(h: FloatArray, v: FloatArray, fixation: BooleanArray) {
        hAll = h
        vAll = v
        fixed = fixation
        invalidate()
    }

    fun setCurrentIndex(index: Int) {
        currentIndex = index.coerceIn(0, (hAll.size - 1).coerceAtLeast(0))
        invalidate()
    }

    fun clear() {
        setTimeline(FloatArray(0), FloatArray(0), BooleanArray(0))
        currentIndex = 0
    }

    private fun path(values: FloatArray, stepX: Float, midY: Float): Path {
        val path = Path()
        var pen = false
        for (i in values.indices) {
            val value = values[i]
            if (value.isNaN()) {
                pen = false
                continue
            }
            val x = i * stepX
            val y = midY - value.coerceIn(-1f, 1f) * (height * 0.42f)
            if (pen) path.lineTo(x, y) else path.moveTo(x, y)
            pen = true
        }
        return path
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val midY = h / 2f
        if (hAll.size < 2) {
            canvas.drawLine(0f, midY, w, midY, gridPaint)
            return
        }
        val stepX = w / (hAll.size - 1)
        for (i in fixed.indices) {
            if (fixed[i]) canvas.drawRect(i * stepX, 0f, (i + 1) * stepX, h, fixPaint)
        }
        canvas.drawLine(0f, midY, w, midY, gridPaint)
        canvas.drawPath(path(hAll, stepX, midY), hPaint)
        canvas.drawPath(path(vAll, stepX, midY), vPaint)
        val cx = currentIndex * stepX
        canvas.drawLine(cx, 0f, cx, h, cursorPaint)
    }
}
