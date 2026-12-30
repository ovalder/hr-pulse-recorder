package dev.hrpulselab.recorder

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * Lightweight custom View showing the relative rubber-cord stretch waveform (ΔR around
 * an auto-adjusting baseline — pure increase ↑ vs. decrease ↓, no raw Ohm clutter)
 * plus a compact comparison strip of Pico direct BRPM vs. 3 Polar R-R-derived BRPM methods.
 */
class BreathChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var wave: List<Double> = emptyList()
    private var brpmSeries: List<BrpmPoint> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val picoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        strokeWidth = 3.5f
        style = Paint.Style.STROKE
    }
    private val rsaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val zcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val acPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E879F9")
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 26f
    }

    data class BrpmPoint(
        val pico: Double?,
        val rsaPeak: Double?,
        val zeroCross: Double?,
        val autoCorr: Double?
    )

    fun updateData(relWave: List<Double>, series: List<BrpmPoint>) {
        wave = relWave
        brpmSeries = series
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 16f
        val midSplit = h * 0.56f

        // Background card
        canvas.drawRoundRect(0f, 0f, w, h, 20f, 20f, bgPaint)

        // --- Top Panel: Relative Stretch (increase ↑ / decrease ↓) ---
        val topY = pad + 26f
        val botY = midSplit - 12f
        val midY = (topY + botY) / 2f
        canvas.drawText("Relative Stretch (↑ inhale  ↓ exhale)", pad, pad + 18f, labelPaint)
        canvas.drawLine(pad, midY, w - pad, midY, gridPaint)

        if (wave.size >= 2) {
            val maxAbs = max(30.0, wave.maxOfOrNull { abs(it) } ?: 30.0)
            val path = Path()
            val spanW = w - 2 * pad
            val halfH = (botY - topY) / 2f - 4f
            for (i in wave.indices) {
                val x = pad + spanW * (i.toFloat() / (wave.size - 1).coerceAtLeast(1))
                val y = midY - ((wave[i] / maxAbs).coerceIn(-1.0, 1.0) * halfH).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, wavePaint)
        } else {
            canvas.drawText("Waiting for PicoBreath 50 Hz stream…", pad, midY + 8f, labelPaint)
        }

        // --- Bottom Panel: BRPM Comparison (Pico vs 3 Polar R-R methods) ---
        val bTop = midSplit + 30f
        val bBot = h - pad
        canvas.drawText("BRPM: Pico (yellow) • RSA (blue) • ZeroX (green) • AutoC (pink)", pad, midSplit + 20f, labelPaint)
        canvas.drawLine(pad, bBot, w - pad, bBot, gridPaint)

        if (brpmSeries.size >= 2) {
            val maxB = 30.0
            val minB = 0.0
            drawSeries(canvas, brpmSeries, { it.pico }, picoPaint, pad, w - pad, bTop, bBot, minB, maxB)
            drawSeries(canvas, brpmSeries, { it.rsaPeak }, rsaPaint, pad, w - pad, bTop, bBot, minB, maxB)
            drawSeries(canvas, brpmSeries, { it.zeroCross }, zcPaint, pad, w - pad, bTop, bBot, minB, maxB)
            drawSeries(canvas, brpmSeries, { it.autoCorr }, acPaint, pad, w - pad, bTop, bBot, minB, maxB)
        }
    }

    private fun drawSeries(
        canvas: Canvas,
        data: List<BrpmPoint>,
        pick: (BrpmPoint) -> Double?,
        paint: Paint,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        minV: Double,
        maxV: Double
    ) {
        val path = Path()
        var started = false
        val spanW = right - left
        val spanH = bottom - top
        for (i in data.indices) {
            val v = pick(data[i]) ?: continue
            val x = left + spanW * (i.toFloat() / (data.size - 1).coerceAtLeast(1))
            val norm = ((v - minV) / (maxV - minV)).coerceIn(0.0, 1.0)
            val y = bottom - (norm * spanH).toFloat()
            if (!started) {
                path.moveTo(x, y)
                started = true
            } else {
                path.lineTo(x, y)
            }
        }
        if (started) canvas.drawPath(path, paint)
    }
}
