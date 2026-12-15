package ai.solarity.statusline

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.View
import java.time.ZoneId
import java.util.Locale

/** 1 line chart drawn on Canvas. Gaps stay empty; a lone point is a dot. Percentages use a fixed 0–100 axis. */
@SuppressLint("ViewConstructor") // Built only in code by HistoryActivity.
internal class HistoryChart(context: Context, private val colors: HistoryColors, lineColor: Int, private val percent: Boolean) :
    View(context) {

    private val dm = resources.displayMetrics
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, dm)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor; style = Paint.Style.STROKE; strokeWidth = dp(2f)
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lineColor; style = Paint.Style.FILL }
    private val grid = Paint().apply { color = colors.line; strokeWidth = dp(1f) }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.5f); pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.quiet; textSize = sp(13f) }
    private val path = Path()
    private val dashPath = Path()

    private var lines: List<List<HistoryMath.Point>> = emptyList()
    private var from = 0L
    private var to = 1L
    private var yTicks: List<Double> = listOf(0.0, 25.0, 50.0, 75.0, 100.0)
    private var yLabels: List<String> = yTicks.map(HistoryMath::percent)
    private var xTicks: List<Long> = emptyList()
    private var xLabels: List<String> = emptyList()
    private var gutter = 0f
    private var empty = ""

    fun show(lines: List<List<HistoryMath.Point>>, peak: Double?, from: Long, to: Long, empty: String) {
        this.lines = lines
        this.from = from
        this.to = maxOf(from + 1, to)
        this.empty = empty
        yTicks = if (percent) listOf(0.0, 25.0, 50.0, 75.0, 100.0) else HistoryMath.speedTicks(peak ?: 0.0)
        yLabels = yTicks.map { if (percent) HistoryMath.percent(it) else HistoryMath.speed(it) }
        val zone = ZoneId.systemDefault()
        val locale = Locale.getDefault()
        val days = to - from > 36L * 3600 * 1000
        xTicks = HistoryMath.timeTicks(from, to, zone)
        xLabels = xTicks.map { HistoryMath.tickLabel(it, days, zone, locale) }
        gutter = (yLabels.maxOfOrNull { label.measureText(it) } ?: 0f) + dp(8f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val left = gutter
        val top = dp(8f)
        val right = width - dp(6f)
        val bottom = height - label.textSize - dp(10f)
        if (right <= left || bottom <= top) return
        val yMax = yTicks.last().takeIf { it > 0 } ?: 1.0
        fun y(v: Double) = (bottom - (v / yMax).coerceIn(0.0, 1.0) * (bottom - top)).toFloat()
        fun x(t: Long) = (left + (t - from).toDouble() / (to - from) * (right - left)).toFloat()

        label.textAlign = Paint.Align.RIGHT
        val ascent = label.textSize * 0.35f
        yTicks.forEachIndexed { i, v ->
            val py = y(v)
            canvas.drawLine(left, py, right, py, grid)
            canvas.drawText(yLabels[i], left - dp(6f), (py + ascent).coerceIn(top + ascent * 2, bottom), label)
        }
        if (percent) {
            dashedAt(canvas, y(90.0), left, right, colors.warning)
            dashedAt(canvas, y(95.0), left, right, colors.critical)
        }
        label.textAlign = Paint.Align.CENTER
        val baseline = height - dp(4f)
        xTicks.forEachIndexed { i, t ->
            val px = x(t)
            canvas.drawLine(px, bottom, px, bottom + dp(4f), grid)
            val half = label.measureText(xLabels[i]) / 2
            canvas.drawText(xLabels[i], px.coerceIn(left + half, width - half), baseline, label)
        }

        if (lines.isEmpty()) {
            // Between 2 grid lines, so no line runs through the text.
            val middle = if (yTicks.size >= 2) (y(yTicks[yTicks.size / 2 - 1]) + y(yTicks[yTicks.size / 2])) / 2
                else (top + bottom) / 2
            canvas.drawText(empty, (left + right) / 2, middle + ascent, label)
            return
        }
        for (segment in lines) {
            if (segment.size == 1) {
                canvas.drawCircle(x(segment[0].at), y(segment[0].value), dp(2f), dot)
                continue
            }
            path.reset()
            segment.forEachIndexed { i, p -> if (i == 0) path.moveTo(x(p.at), y(p.value)) else path.lineTo(x(p.at), y(p.value)) }
            canvas.drawPath(path, line)
        }
    }

    private fun dashedAt(canvas: Canvas, py: Float, left: Float, right: Float, color: Int) {
        dashed.color = color
        dashPath.reset()
        dashPath.moveTo(left, py)
        dashPath.lineTo(right, py)
        canvas.drawPath(dashPath, dashed)
    }
}

/** Colors the chart needs from the screen palette. */
data class HistoryColors(val line: Int, val quiet: Int, val warning: Int, val critical: Int)
