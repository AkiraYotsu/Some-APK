package com.akira.gazetracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.akira.gazetracker.core.GazeState
import kotlin.math.hypot

class GazeOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Semua koordinat ternormalisasi 0..1 terhadap frame video. */
    class LabeledBox(val rect: RectF, val label: String)
    class Tick(val pos: PointF, val cm: Int)
    class Frame(
        val origin: PointF?,
        val assist: PointF?,
        val end: PointF?,
        val ticks: List<Tick>,
        val target: LabeledBox?,
        val others: List<LabeledBox>,
        val tag: String,
        val state: GazeState,
        val toCamera: Boolean,
        val hasTarget: Boolean
    )

    private var frame: Frame? = null
    private var srcW = 1f
    private var srcH = 1f
    private val dp = resources.displayMetrics.density

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(150, 148, 163, 184)
        strokeWidth = 1.2f * dp
        pathEffect = DashPathEffect(floatArrayOf(5f * dp, 4f * dp), 0f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10.5f * dp
        isFakeBoldText = true
    }
    private val textBg = Paint().apply { color = Color.argb(185, 13, 13, 15) }

    fun show(value: Frame?, width: Int, height: Int) {
        frame = value
        srcW = width.toFloat().coerceAtLeast(1f)
        srcH = height.toFloat().coerceAtLeast(1f)
        invalidate()
    }

    private fun label(canvas: Canvas, value: String, x: Float, y: Float) {
        if (value.isEmpty()) return
        val w = text.measureText(value)
        val left = x.coerceIn(0f, (width - w - 6 * dp).coerceAtLeast(0f))
        val base = y.coerceIn(text.textSize + 3 * dp, height - 4 * dp)
        canvas.drawRect(left, base - text.textSize, left + w + 6 * dp, base + 3 * dp, textBg)
        canvas.drawText(value, left + 3 * dp, base, text)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val f = frame ?: return
        if (width == 0 || height == 0) return
        val scale = minOf(width / srcW, height / srcH)
        val drawnW = srcW * scale
        val drawnH = srcH * scale
        val ox = (width - drawnW) / 2f
        val oy = (height - drawnH) / 2f
        fun x(v: Float) = ox + v * drawnW
        fun y(v: Float) = oy + v * drawnH

        stroke.color = Color.argb(90, 203, 213, 225)
        stroke.strokeWidth = 1f * dp
        for (b in f.others) {
            canvas.drawRect(x(b.rect.left), y(b.rect.top), x(b.rect.right), y(b.rect.bottom), stroke)
        }

        val color = when {
            f.state == GazeState.BLINK -> Color.parseColor("#94A3B8")
            f.state == GazeState.SACCADE -> Color.parseColor("#FBBF24")
            f.hasTarget || f.toCamera -> Color.parseColor("#10B981")
            else -> Color.WHITE
        }

        f.target?.let { b ->
            stroke.color = color
            stroke.strokeWidth = 2.2f * dp
            canvas.drawRect(x(b.rect.left), y(b.rect.top), x(b.rect.right), y(b.rect.bottom), stroke)
            label(canvas, b.label, x(b.rect.left), y(b.rect.top) - 4 * dp)
        }

        val origin = f.origin
        if (origin != null) {
            val px = x(origin.x)
            val py = y(origin.y)
            val end = f.end
            if (end != null) {
                val ex = x(end.x)
                val ey = y(end.y)
                f.assist?.let {
                    canvas.drawLine(x(it.x), y(it.y), ex, ey, dashed)
                    fill.color = Color.argb(180, 203, 213, 225)
                    canvas.drawCircle(x(it.x), y(it.y), 2.5f * dp, fill)
                }
                stroke.color = color
                stroke.strokeWidth = 2.2f * dp
                canvas.drawLine(px, py, ex, ey, stroke)

                // Garis skala jarak (cm) di sepanjang sinar pandang.
                val len = hypot(ex - px, ey - py)
                if (len > 1f) {
                    val nx = -(ey - py) / len * 4 * dp
                    val ny = (ex - px) / len * 4 * dp
                    stroke.strokeWidth = 1.4f * dp
                    for ((i, t) in f.ticks.withIndex()) {
                        val tx = x(t.pos.x)
                        val ty = y(t.pos.y)
                        if (i < f.ticks.lastIndex) {
                            canvas.drawLine(tx - nx, ty - ny, tx + nx, ty + ny, stroke)
                            if (t.cm % 20 == 0 && len > 60 * dp) label(canvas, "${t.cm}", tx + nx, ty + ny)
                        }
                    }
                }
                canvas.drawCircle(ex, ey, 6f * dp, stroke)
                f.ticks.lastOrNull()?.let { label(canvas, "${it.cm} cm", ex + 8 * dp, ey + 4 * dp) }
            }
            stroke.color = color
            stroke.strokeWidth = 1.6f * dp
            canvas.drawCircle(px, py, 8f * dp, stroke)
            if (f.toCamera) canvas.drawCircle(px, py, 14f * dp, stroke)
            fill.color = Color.parseColor("#3B82F6")
            canvas.drawCircle(px, py, 2.5f * dp, fill)
        }

        label(canvas, f.tag, ox + 6 * dp, oy + drawnH - 6 * dp)
    }
}
