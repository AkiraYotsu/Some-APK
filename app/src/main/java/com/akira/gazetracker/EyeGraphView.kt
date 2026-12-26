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

    private val maxPoints = 60
    private val hHistory = ArrayDeque<Float>()
    private val vHistory = ArrayDeque<Float>()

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

    fun pushSample(h: Float, v: Float) {
        if (hHistory.size >= maxPoints) hHistory.removeFirst()
        if (vHistory.size >= maxPoints) vHistory.removeFirst()
        hHistory.addLast(h.coerceIn(-1f, 1f))
        vHistory.addLast(v.coerceIn(-1f, 1f))
        invalidate()
    }

    fun clear() {
        hHistory.clear()
        vHistory.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val midY = h / 2f

        canvas.drawLine(0f, midY, w, midY, gridPaint)
        if (hHistory.size < 2) return

        val stepX = w / (maxPoints - 1)
        val hPath = Path()
        val vPath = Path()

        hHistory.forEachIndexed { i, value ->
            val x = i * stepX
            val y = midY - value * (h * 0.4f)
            if (i == 0) hPath.moveTo(x, y) else hPath.lineTo(x, y)
        }
        vHistory.forEachIndexed { i, value ->
            val x = i * stepX
            val y = midY - value * (h * 0.4f)
            if (i == 0) vPath.moveTo(x, y) else vPath.lineTo(x, y)
        }

        canvas.drawPath(hPath, hPaint)
        canvas.drawPath(vPath, vPaint)
    }
}
