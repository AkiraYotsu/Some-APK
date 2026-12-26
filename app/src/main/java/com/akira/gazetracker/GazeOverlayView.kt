package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View

class GazeOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class GazeRay(
        val primaryOrigin: PointF,   // 1 mata utama (normalized 0..1)
        val primaryTarget: PointF,   // ujung sightline memanjang/memendek ke target/objek
        val assistOrigin: PointF?,   // mata kedua sebagai assist direction (opsional)
        val assistTarget: PointF?,   // assist converges ke target atau paralel tipis
        val confidence: Float,       // 0..1 (visibilitas kelopak & pose)
        val label: String,           // "FACE", "OBJECT", "DOWN", "UP", "SIDE", "GAZE"
        val isSnappedToTarget: Boolean
    )

    private var rays: List<GazeRay> = emptyList()
    private var frameWidth = 1f
    private var frameHeight = 1f

    private val primaryRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val primaryCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.FILL
    }
    private val primaryLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val assistLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(125, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    private val assistDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 203, 213, 225)
        style = Paint.Style.FILL
    }
    private val targetFacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F97316")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val targetObjectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
    }
    private val targetFreePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 13, 13, 15)
        style = Paint.Style.FILL
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 23f
        isFakeBoldText = true
    }

    fun updateRays(list: List<GazeRay>, srcW: Int, srcH: Int) {
        rays = list
        frameWidth = srcW.toFloat().coerceAtLeast(1f)
        frameHeight = srcH.toFloat().coerceAtLeast(1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rays.isEmpty() || width == 0 || height == 0) return

        val scale = minOf(width / frameWidth, height / frameHeight)
        val drawnW = frameWidth * scale
        val drawnH = frameHeight * scale
        val offsetX = (width - drawnW) / 2f
        val offsetY = (height - drawnH) / 2f

        for (r in rays) {
            val px = offsetX + r.primaryOrigin.x * drawnW
            val py = offsetY + r.primaryOrigin.y * drawnH
            val ptx = offsetX + r.primaryTarget.x * drawnW
            val pty = offsetY + r.primaryTarget.y * drawnH

            if (r.assistOrigin != null && r.assistTarget != null) {
                val ax = offsetX + r.assistOrigin.x * drawnW
                val ay = offsetY + r.assistOrigin.y * drawnH
                val atx = offsetX + r.assistTarget.x * drawnW
                val aty = offsetY + r.assistTarget.y * drawnH

                canvas.drawLine(ax, ay, atx, aty, assistLinePaint)
                canvas.drawCircle(ax, ay, 5f, assistDotPaint)
            }

            val alpha = (110 + (r.confidence * 145).toInt()).coerceIn(90, 255)
            primaryLinePaint.alpha = alpha
            canvas.drawLine(px, py, ptx, pty, primaryLinePaint)

            canvas.drawCircle(px, py, 20f, primaryRingPaint)
            canvas.drawCircle(px, py, 5.5f, primaryCorePaint)

            val tPaint = when {
                !r.isSnappedToTarget -> targetFreePaint
                r.label == "FACE" -> targetFacePaint
                else -> targetObjectPaint
            }
            val radius = if (r.isSnappedToTarget) 13f else 7f
            canvas.drawCircle(ptx, pty, radius, tPaint)
            if (r.isSnappedToTarget) {
                canvas.drawCircle(ptx, pty, 3.5f, tPaint)
            }

            val tag = "${r.label} ${(r.confidence * 100).toInt()}%"
            val tw = labelTextPaint.measureText(tag)
            val bx = (ptx + 14f).coerceIn(offsetX, offsetX + drawnW - tw - 16f)
            val by = (pty - 12f).coerceIn(offsetY + 28f, offsetY + drawnH - 8f)
            canvas.drawRoundRect(bx - 6f, by - 24f, bx + tw + 10f, by + 6f, 8f, 8f, labelBgPaint)
            canvas.drawText(tag, bx + 2f, by, labelTextPaint)
        }
    }
}
