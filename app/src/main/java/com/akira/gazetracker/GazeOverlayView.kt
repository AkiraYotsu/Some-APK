package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View
import kotlin.math.hypot

class GazeOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class GazeRay(
        val primaryOrigin: PointF,   // 1 mata dominan (R/L sesuai POV wajah & retina)
        val primaryTarget: PointF,   // ujung sightline
        val assistOrigin: PointF?,   // mata kedua sebagai assist
        val assistTarget: PointF?,   // garis tipis putus-putus
        val primaryEyeLabel: String, // "R" atau "L"
        val confidence: Float,       // 0..1
        val lockStrength: Float,     // 0..1
        val estimatedDistCm: Float,  // estimasi jarak mata -> objek (cm)
        val label: String,           // "LOCKED", "OBJECT", "FACE", "SIDE", "SCAN", "GAZE"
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
        color = Color.argb(240, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 226, 232, 240)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val assistLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    private val assistDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 203, 213, 225)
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
        strokeWidth = 3f
    }
    private val targetLockedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        style = Paint.Style.STROKE
        strokeWidth = 3.4f
    }
    private val targetFreePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 13, 13, 15)
        style = Paint.Style.FILL
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 21f
        isFakeBoldText = true
    }
    private val cmTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDE68A")
        textSize = 18f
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

            val alpha = (115 + (r.confidence * 140).toInt()).coerceIn(95, 255)
            primaryLinePaint.alpha = alpha
            primaryLinePaint.color = if (r.lockStrength > 0.55f) Color.parseColor("#A7F3D0") else Color.WHITE
            canvas.drawLine(px, py, ptx, pty, primaryLinePaint)

            // Gambar tick interval jarak dalam cm di sepanjang garis direksi
            val dx = ptx - px
            val dy = pty - py
            val lenPx = hypot(dx, dy)
            if (lenPx > 60f && r.estimatedDistCm >= 5f) {
                val nx = -dy / lenPx
                val ny = dx / lenPx
                val intervals = if (r.estimatedDistCm <= 45f) 2 else 3
                for (k in 1 until intervals) {
                    val frac = k.toFloat() / intervals
                    val mx = px + dx * frac
                    val my = py + dy * frac
                    canvas.drawLine(mx - nx * 6f, my - ny * 6f, mx + nx * 6f, my + ny * 6f, tickPaint)
                }
                // Label jarak cm di tengah garis
                val midX = px + dx * 0.52f
                val midY = py + dy * 0.52f
                val cmStr = "${r.estimatedDistCm.toInt()} cm"
                val ctw = cmTextPaint.measureText(cmStr)
                canvas.drawRoundRect(midX - ctw / 2f - 5f, midY - 22f, midX + ctw / 2f + 5f, midY + 2f, 6f, 6f, labelBgPaint)
                canvas.drawText(cmStr, midX - ctw / 2f, midY - 4f, cmTextPaint)
            }

            // Reticle di mata utama
            canvas.drawCircle(px, py, 20f, primaryRingPaint)
            canvas.drawCircle(px, py, 5.5f, primaryCorePaint)

            val tPaint = when {
                r.lockStrength > 0.55f -> targetLockedPaint
                !r.isSnappedToTarget -> targetFreePaint
                r.label == "FACE" -> targetFacePaint
                else -> targetObjectPaint
            }
            val radius = when {
                r.lockStrength > 0.55f -> 15f
                r.isSnappedToTarget -> 13f
                else -> 7f
            }
            canvas.drawCircle(ptx, pty, radius, tPaint)
            if (r.isSnappedToTarget || r.lockStrength > 0.55f) {
                canvas.drawCircle(ptx, pty, 3.8f, tPaint)
            }

            val lockPct = if (r.lockStrength > 0.30f) " L${(r.lockStrength * 100).toInt()}%" else ""
            val tag = "[${r.primaryEyeLabel}] ${r.label} ~${r.estimatedDistCm.toInt()}cm$lockPct"
            val tw = labelTextPaint.measureText(tag)
            val bx = (ptx + 14f).coerceIn(offsetX, offsetX + drawnW - tw - 16f)
            val by = (pty - 12f).coerceIn(offsetY + 28f, offsetY + drawnH - 8f)
            canvas.drawRoundRect(bx - 6f, by - 23f, bx + tw + 10f, by + 6f, 8f, 8f, labelBgPaint)
            canvas.drawText(tag, bx + 2f, by, labelTextPaint)
        }
    }
}
