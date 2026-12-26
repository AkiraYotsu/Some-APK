package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

class EyeGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var hAll: List<Float> = emptyList()
    private var vAll: List<Float> = emptyList()
    private var currentIndex: Int = 0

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
    private val cursorPaint = Paint().apply {
        color = Color.argb(200, 255, 255, 255)
        strokeWidth = 2.5f
    }

    fun setTimeline(hSeries: List<Float>, vSeries: List<Float>) {
        hAll = hSeries
        vAll = vSeries
        currentIndex = 0
        invalidate()
    }

    fun setCurrentIndex(index: Int) {
        currentIndex = index.coerceIn(0, (hAll.size - 1).coerceAtLeast(0))
        invalidate()
    }

    fun clear() {
        hAll = emptyList()
        vAll = emptyList()
        currentIndex = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val midY = h / 2f

        canvas.drawLine(0f, midY, w, midY, gridPaint)
        if (hAll.size < 2) return

        val stepX = w / (hAll.size - 1).coerceAtLeast(1)
        val hPath = Path()
        val vPath = Path()

        for (i in hAll.indices) {
            val x = i * stepX
            val yh = midY - hAll[i].coerceIn(-1f, 1f) * (h * 0.42f)
            val yv = midY - vAll[i].coerceIn(-1f, 1f) * (h * 0.42f)
            if (i == 0) {
                hPath.moveTo(x, yh)
                vPath.moveTo(x, yv)
            } else {
                hPath.lineTo(x, yh)
                vPath.lineTo(x, yv)
            }
        }

        canvas.drawPath(hPath, hPaint)
        canvas.drawPath(vPath, vPaint)

        val cx = currentIndex * stepX
        canvas.drawLine(cx, 0f, cx, h, cursorPaint)
    }
}
