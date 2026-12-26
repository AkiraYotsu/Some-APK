package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View

class GazeOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class GazeData(
        val eyeCenter: PointF,   // normalized 0..1
        val targetPoint: PointF, // normalized 0..1
        val hVal: Float,
        val vVal: Float
    )

    private var gazes: List<GazeData> = emptyList()
    private var frameWidth = 1f
    private var frameHeight = 1f

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.FILL
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F97316")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    fun updateGazes(list: List<GazeData>, srcW: Int, srcH: Int) {
        gazes = list
        frameWidth = srcW.toFloat().coerceAtLeast(1f)
        frameHeight = srcH.toFloat().coerceAtLeast(1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (gazes.isEmpty() || width == 0 || height == 0) return

        val scale = minOf(width / frameWidth, height / frameHeight)
        val drawnW = frameWidth * scale
        val drawnH = frameHeight * scale
        val offsetX = (width - drawnW) / 2f
        val offsetY = (height - drawnH) / 2f

        for (g in gazes) {
            val sx = offsetX + g.eyeCenter.x * drawnW
            val sy = offsetY + g.eyeCenter.y * drawnH
            val tx = offsetX + g.targetPoint.x * drawnW
            val ty = offsetY + g.targetPoint.y * drawnH

            canvas.drawLine(sx, sy, tx, ty, linePaint)
            canvas.drawCircle(sx, sy, 20f, circlePaint)
            canvas.drawCircle(sx, sy, 5f, dotPaint)
            canvas.drawCircle(tx, ty, 6f, targetPaint)
        }
    }
}
