package com.ideon.applytics

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** One part of a stacked bar (e.g. first-time downloads, then re-downloads on top). */
data class BarPart(val name: String, val color: Color, val values: List<Double>)

/** A line over the bars; `rightAxis` lines get their own scale on the right. */
data class LineSeries(
    val name: String,
    val color: Color,
    val values: List<Double?>,
    val rightAxis: Boolean = false,
    val dashed: Boolean = false,
    /** Fill the area under the line (light tint), like the Mac app. */
    val fill: Boolean = false,
    /** Draw a smooth curve instead of straight segments. */
    val smooth: Boolean = false,
)

/** Rounds up to a tidy axis top (1, 2, 2.5, 5 × 10ⁿ). */
fun niceTop(v: Double): Double {
    if (v <= 0) return 5.0
    val p = 10.0.pow(floor(log10(v)))
    for (m in listOf(1.0, 2.0, 2.5, 5.0, 10.0)) if (m * p >= v) return m * p
    return 10 * p
}

fun compact(v: Double): String = when {
    v >= 10_000 -> "${(v / 1000).toInt()}k"
    v >= 1_000 -> String.format("%.1fk", v / 1000)
    v == floor(v) -> v.toInt().toString()
    else -> String.format("%.1f", v)
}

@Composable
fun Legend(items: List<Pair<String, Color>>) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        for ((name, color) in items) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(4.dp))
                Text(name, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Daily chart: one bar per day for each group in `groups` (groups sit side by
 * side, parts inside a group are stacked), plus optional lines. Tap or drag
 * to select a day; the caller shows that day's numbers.
 */
@Composable
fun DayChart(
    dates: List<String>,
    groups: List<List<BarPart>> = emptyList(),
    lines: List<LineSeries> = emptyList(),
    /** Stacked smooth areas ("waves"), first part at the bottom. */
    areas: List<BarPart> = emptyList(),
    selected: Int?,
    onSelect: (Int?) -> Unit,
    height: Dp = 190.dp,
    leftSuffix: String = "",
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val highlight = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    val hasRight = lines.any { it.rightAxis }
    val n = dates.size

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(height)
            .pointerInput(n, selected) {
                detectTapGestures { pos ->
                    val left = 38.dp.toPx(); val right = size.width - (if (hasRight) 38.dp.toPx() else 6.dp.toPx())
                    val i = floor((pos.x - left) / ((right - left) / n)).toInt()
                    onSelect(if (i in 0 until n && i != selected) i else null)
                }
            }
            .pointerInput(n) {
                detectHorizontalDragGestures { change, _ ->
                    val left = 38.dp.toPx(); val right = size.width - (if (hasRight) 38.dp.toPx() else 6.dp.toPx())
                    val i = floor((change.position.x - left) / ((right - left) / n)).toInt()
                    if (i in 0 until n) onSelect(i)
                }
            }
    ) {
        if (n == 0) return@Canvas
        val left = 38.dp.toPx()
        val right = size.width - (if (hasRight) 38.dp.toPx() else 6.dp.toPx())
        val top = 6.dp.toPx()
        val bottom = size.height - 20.dp.toPx()
        val plotW = right - left
        val plotH = bottom - top
        val slot = plotW / n

        // Scales
        val stackMax = (0 until n).maxOfOrNull { i ->
            max(groups.maxOfOrNull { g -> g.sumOf { it.values.getOrElse(i) { 0.0 } } } ?: 0.0,
                areas.sumOf { it.values.getOrElse(i) { 0.0 } })
        } ?: 0.0
        val leftLineMax = lines.filter { !it.rightAxis }.flatMap { it.values }.filterNotNull().maxOrNull() ?: 0.0
        val leftTop = niceTop(max(stackMax, leftLineMax))
        val rightTop = niceTop(lines.filter { it.rightAxis }.flatMap { it.values }.filterNotNull().maxOrNull() ?: 0.0)
        fun yLeft(v: Double) = bottom - (v / leftTop * plotH).toFloat()
        fun yRight(v: Double) = bottom - (v / rightTop * plotH).toFloat()

        val paint = Paint().apply { color = labelColor; textSize = 10.sp.toPx(); isAntiAlias = true }

        // Grid + axis labels (0, half, top)
        for (f in listOf(0.0, 0.5, 1.0)) {
            val y = bottom - (f * plotH).toFloat()
            drawLine(gridColor, Offset(left, y), Offset(right, y), strokeWidth = 1f,
                pathEffect = if (f == 0.0) null else PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
            paint.textAlign = Paint.Align.RIGHT
            drawContext.canvas.nativeCanvas.drawText(compact(leftTop * f) + leftSuffix, left - 5.dp.toPx(), y + 4.dp.toPx(), paint)
            if (hasRight) {
                paint.textAlign = Paint.Align.LEFT
                drawContext.canvas.nativeCanvas.drawText(compact(rightTop * f), right + 5.dp.toPx(), y + 4.dp.toPx(), paint)
            }
        }

        // Selected day
        selected?.takeIf { it in 0 until n }?.let { i ->
            drawRect(highlight.copy(alpha = 0.12f), Offset(left + i * slot, top), Size(slot, plotH))
        }

        // Waves: stacked smooth areas. Each layer is filled from the bottom up to
        // its running total, top layer first, so lower layers paint over it.
        if (areas.isNotEmpty()) {
            for (k in areas.indices.reversed()) {
                val totals = (0 until n).map { i -> (0..k).sumOf { areas[it].values.getOrElse(i) { 0.0 } } }
                val xs = (0 until n).map { left + it * slot + slot / 2 }
                val ys = totals.map { yLeft(it) }
                val path = Path().apply {
                    moveTo(xs[0], bottom)
                    lineTo(xs[0], ys[0])
                    for (i in 1 until n) {
                        val mx = (xs[i - 1] + xs[i]) / 2
                        cubicTo(mx, ys[i - 1], mx, ys[i], xs[i], ys[i])
                    }
                    lineTo(xs[n - 1], bottom)
                    close()
                }
                drawPath(path, areas[k].color)
            }
        }

        // Bars
        if (groups.isNotEmpty()) {
            val groupW = slot * 0.78f / groups.size
            for (i in 0 until n) {
                groups.forEachIndexed { g, parts ->
                    var base = 0.0
                    val x = left + i * slot + slot * 0.11f + g * groupW
                    for (part in parts) {
                        val v = part.values.getOrElse(i) { 0.0 }
                        if (v > 0) {
                            val yTop = yLeft(base + v)
                            drawRect(part.color, Offset(x + groupW * 0.08f, yTop), Size(groupW * 0.84f, yLeft(base) - yTop))
                        }
                        base += max(v, 0.0)
                    }
                }
            }
        }

        // Lines (optionally smooth, optionally with a filled area underneath)
        for (line in lines) {
            fun y(v: Double) = if (line.rightAxis) yRight(v) else yLeft(v)
            // Split into runs of consecutive days that have a value.
            val runs = mutableListOf<MutableList<Offset>>()
            var current: MutableList<Offset>? = null
            line.values.forEachIndexed { i, v ->
                if (v == null) { current = null; return@forEachIndexed }
                val pt = Offset(left + i * slot + slot / 2, y(v))
                val run = current ?: mutableListOf<Offset>().also { runs += it; current = it }
                run += pt
            }
            for (run in runs) {
                fun Path.traceRun() {
                    for (i in 1 until run.size) {
                        if (line.smooth) {
                            val mx = (run[i - 1].x + run[i].x) / 2
                            cubicTo(mx, run[i - 1].y, mx, run[i].y, run[i].x, run[i].y)
                        } else lineTo(run[i].x, run[i].y)
                    }
                }
                val curve = Path().apply { moveTo(run[0].x, run[0].y); traceRun() }
                if (line.fill && run.size > 1) {
                    val area = Path().apply {
                        moveTo(run[0].x, bottom)
                        lineTo(run[0].x, run[0].y)
                        traceRun()
                        lineTo(run.last().x, bottom)
                        close()
                    }
                    drawPath(area, line.color.copy(alpha = 0.18f))
                }
                drawPath(curve, line.color, style = Stroke(
                    width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round,
                    pathEffect = if (line.dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 7f)) else null))
                if (n <= 14) for (pt in run) drawCircle(line.color, 2.6.dp.toPx(), pt)
            }
        }

        // X labels: first, middle, last
        paint.textAlign = Paint.Align.CENTER
        for (i in listOf(0, n / 2, n - 1).distinct()) {
            val x = (left + i * slot + slot / 2).coerceIn(left + 18.dp.toPx(), right - 18.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText(Day.pretty(dates[i]), x, size.height - 4.dp.toPx(), paint)
        }
    }
}

/** A titled card: title, the selected day's numbers (or a hint), legend, chart. */
@Composable
fun ChartCard(title: String, detail: String?, legend: List<Pair<String, Color>>, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(14.dp)
    ) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Text(
            detail ?: "Tap or drag on the chart to see a day's numbers.",
            fontSize = 12.sp,
            color = if (detail == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            maxLines = 2,
        )
        Spacer(Modifier.height(6.dp))
        if (legend.isNotEmpty()) { Legend(legend); Spacer(Modifier.height(6.dp)) }
        content()
    }
}
