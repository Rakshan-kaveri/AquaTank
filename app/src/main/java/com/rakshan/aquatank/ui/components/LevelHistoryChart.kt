package com.rakshan.aquatank.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.data.HistoryAnalysis
import com.rakshan.aquatank.data.LevelHistory
import com.rakshan.aquatank.data.OtherFill
import com.rakshan.aquatank.data.PumpRun
import com.rakshan.aquatank.data.PumpSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

val OtherPipeColor = Color(0xFF14B8A6)

fun sourceColor(s: PumpSource): Color = when (s) {
    PumpSource.APP, PumpSource.MARKED -> Color(0xFF3B82F6)
    PumpSource.AUTO -> Color(0xFF22C55E)
    PumpSource.SCHEDULE -> Color(0xFFA855F7)
    PumpSource.FORCED -> Color(0xFFEF4444)
    PumpSource.HAND -> Color(0xFFF59E0B)
    else -> Color(0xFF94A3B8)
}

private val zone: ZoneId get() = ZoneId.systemDefault()
private val fmtHour = DateTimeFormatter.ofPattern("h a", Locale.US)
private val fmtDay = DateTimeFormatter.ofPattern("EEE d", Locale.US)
private val fmtDate = DateTimeFormatter.ofPattern("d MMM", Locale.US)
val fmtWhen: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", Locale.US)

fun epochText(t: Long, f: DateTimeFormatter = fmtWhen): String = f.format(Instant.ofEpochSecond(t).atZone(zone))

fun durationText(seconds: Long): String {
    val m = (seconds / 60).coerceAtLeast(0)
    return when {
        m < 1 -> "<1 min"
        m < 60 -> "$m min"
        else -> "${m / 60} h ${m % 60} min"
    }
}

/** Everything the chart and the summary need for one time window. */
class HistoryView(val h: LevelHistory, val fromS: Long, val toS: Long, val nowS: Long) {
    val runs: List<PumpRun> = HistoryAnalysis.runs(h, nowS)
    val fills: List<OtherFill> = HistoryAnalysis.otherFills(h, runs, nowS)
    val points = h.points.filter { it.t in (fromS - h.stepS)..toS }
    /** Stretches where the ground controller was switched off. */
    val offSpans: List<Pair<Long, Long>> = buildList {
        var a = 0L; var b = 0L
        points.forEach { p ->
            if (p.wasOff) {
                if (b != 0L && p.t - b <= h.stepS) b = p.t + h.stepS
                else { if (b != 0L) add(a to b); a = p.t; b = p.t + h.stepS }
            }
        }
        if (b != 0L) add(a to b)
    }
    fun runsInRange() = runs.filter { (it.endT ?: nowS) >= fromS && it.startT <= toS }
    fun fillsInRange() = fills.filter { it.endT >= fromS && it.startT <= toS }
}

@Composable
fun LevelHistoryChart(
    view: HistoryView,
    autoStartPct: Float?,
    otherPipeMaxPct: Int?,
    selectedT: Long?,
    onSelect: (Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    val offColor = MaterialTheme.colorScheme.onSurface
    val cursor = MaterialTheme.colorScheme.onSurface
    val tm = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val density = LocalDensity.current
    val padLpx = with(density) { 34.dp.toPx() }
    val h = view.h
    val span = (view.toS - view.fromS).coerceAtLeast(1)

    fun tAt(x: Float, width: Float): Long {
        val frac = ((x - padLpx) / (width - padLpx)).coerceIn(0f, 1f)
        return view.fromS + (frac * span).toLong()
    }

    Canvas(
        modifier
            .pointerInput(view.fromS, view.toS) {
                detectTapGestures { o -> onSelect(tAt(o.x, size.width.toFloat())) }
            }
            .pointerInput(view.fromS, view.toS) {
                detectHorizontalDragGestures { change, _ -> onSelect(tAt(change.position.x, size.width.toFloat())) }
            }
    ) {
        val padL = padLpx
        val padT = 6.dp.toPx()
        val padB = 20.dp.toPx()
        val w = size.width - padL
        val ch = size.height - padT - padB
        fun xOf(t: Long) = padL + (t - view.fromS).toFloat() / span * w
        fun yOf(pct: Float) = padT + ch - pct / 100f * ch

        // pump runs: tinted bands with a solid strip on top, coloured by who started them
        view.runsInRange().forEach { r ->
            val x0 = xOf(r.startT).coerceIn(padL, size.width)
            val x1 = xOf(r.endT ?: view.nowS).coerceIn(padL, size.width).coerceAtLeast(x0 + 2.dp.toPx())
            val c = sourceColor(r.startedBy)
            drawRect(c.copy(alpha = 0.16f), Offset(x0, padT), Size(x1 - x0, ch))
            drawRect(c, Offset(x0, padT), Size(x1 - x0, 4.dp.toPx()))
        }

        // the controller was off: a quiet grey band, the line comes from the roof board's memory
        view.offSpans.forEach { (a, b) ->
            val x0 = xOf(a).coerceIn(padL, size.width)
            val x1 = xOf(b).coerceIn(padL, size.width)
            if (x1 > x0) drawRect(offColor.copy(alpha = 0.10f), Offset(x0, padT), Size(x1 - x0, ch))
        }

        // grid + % labels
        listOf(0, 25, 50, 75, 100).forEach { p ->
            val y = yOf(p.toFloat())
            drawLine(grid, Offset(padL, y), Offset(size.width, y), 1.dp.toPx())
            val l = tm.measure("$p%", labelStyle)
            drawText(l, topLeft = Offset(0f, y - l.size.height / 2f))
        }
        val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        autoStartPct?.let {
            drawLine(Color(0xFFEF4444).copy(alpha = 0.6f), Offset(padL, yOf(it)), Offset(size.width, yOf(it)), 1.5f.dp.toPx(), pathEffect = dash)
        }
        otherPipeMaxPct?.let {
            val y = yOf(it.toFloat())
            drawLine(OtherPipeColor.copy(alpha = 0.7f), Offset(padL, y), Offset(size.width, y), 1.5f.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 6f)))
        }

        // time labels
        val hours = span / 3600
        val stepS = when { hours <= 30 -> 4 * 3600L; hours <= 80 -> 12 * 3600L; hours <= 200 -> 24 * 3600L; else -> 5 * 24 * 3600L }
        val fmt = when { hours <= 30 -> fmtHour; hours <= 200 -> fmtDay; else -> fmtDate }
        // first tick on a local boundary of stepS
        val offset = zone.rules.getOffset(Instant.ofEpochSecond(view.fromS)).totalSeconds
        var tick = ((view.fromS + offset) / stepS + 1) * stepS - offset
        var lastLabelEnd = -1f
        while (tick < view.toS) {
            val x = xOf(tick)
            drawLine(grid.copy(alpha = 0.18f), Offset(x, padT), Offset(x, padT + ch), 1.dp.toPx())
            val l = tm.measure(epochText(tick, fmt), labelStyle)
            val lx = (x - l.size.width / 2f).coerceIn(padL, size.width - l.size.width)
            if (lx > lastLabelEnd + 6.dp.toPx()) {
                drawText(l, topLeft = Offset(lx, size.height - l.size.height))
                lastLabelEnd = lx + l.size.width
            }
            tick += stepS
        }

        // level line, broken where there is no reading
        val pts = view.points
        val maxGap = 2L * h.stepS
        var path = Path(); var fill = Path(); var open = false; var firstX = 0f; var lastX = 0f
        val baseY = padT + ch
        fun closeSeg() {
            if (!open) return
            fill.lineTo(lastX, baseY); fill.lineTo(firstX, baseY); fill.close()
            drawPath(fill, Brush.verticalGradient(listOf(line.copy(alpha = 0.28f), Color.Transparent), startY = padT, endY = baseY))
            drawPath(path, line, style = Stroke(2.2f.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            path = Path(); fill = Path(); open = false
        }
        var prevT = Long.MIN_VALUE
        pts.forEach { p ->
            val d = p.distCm
            if (d == null || p.t - prevT > maxGap) closeSeg()
            if (d != null) {
                val x = xOf(p.t + h.stepS / 2).coerceIn(padL, size.width)
                val y = yOf(h.pctOf(d))
                if (!open) { path.moveTo(x, y); fill.moveTo(x, y); firstX = x; open = true } else { path.lineTo(x, y); fill.lineTo(x, y) }
                lastX = x
                prevT = p.t
            }
        }
        closeSeg()

        // other-pipe fills drawn over the line in teal
        view.fillsInRange().forEach { f ->
            val seg = Path(); var started = false
            pts.filter { it.t in f.startT..f.endT && it.distCm != null }.forEach { p ->
                val x = xOf(p.t + h.stepS / 2).coerceIn(padL, size.width); val y = yOf(h.pctOf(p.distCm!!))
                if (!started) { seg.moveTo(x, y); started = true } else seg.lineTo(x, y)
            }
            if (started) drawPath(seg, OtherPipeColor, style = Stroke(3.5f.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }

        // touch cursor
        selectedT?.let { t ->
            val x = xOf(t).coerceIn(padL, size.width)
            drawLine(cursor.copy(alpha = 0.6f), Offset(x, padT), Offset(x, padT + ch), 1.dp.toPx())
            nearestPoint(view, t)?.distCm?.let { d -> drawCircle(line, 5.dp.toPx(), Offset(x, yOf(h.pctOf(d)))) }
        }
    }
}

fun nearestPoint(view: HistoryView, t: Long) =
    view.points.filter { it.distCm != null }.minByOrNull { kotlin.math.abs(it.t + view.h.stepS / 2 - t) }
        ?.takeIf { kotlin.math.abs(it.t - t) <= 2L * view.h.stepS }

/** What the finger is on: time, level and what was going on. */
@Composable
fun HistoryReadout(view: HistoryView, selectedT: Long?, hasPump: Boolean = true) {
    val t = selectedT ?: (view.points.lastOrNull { it.distCm != null }?.t ?: return)
    val p = nearestPoint(view, t)
    val run = HistoryAnalysis.pumpRunningAt(view.runs, t, view.nowS)
    val fill = view.fills.firstOrNull { t in it.startT..it.endT }
    val (what, color) = when {
        run != null -> "Pump ON · started by ${run.startedBy.label}" to sourceColor(run.startedBy)
        !hasPump -> (if (fill != null) "Filling" else "") to (if (fill != null) OtherPipeColor else MaterialTheme.colorScheme.primary)
        fill != null && !fill.whileOff -> "Other pipe filling" to OtherPipeColor
        fill != null -> "Filling while the controller was off" to OtherPipeColor
        p?.wasOff == true -> "Controller was off" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> "Pump OFF" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Text(
            (if (selectedT == null) "Latest · " else "") + epochText(p?.t ?: t) +
                (p?.distCm?.let { " · ${view.h.pctOf(it).roundToInt()}%" } ?: " · no reading") + (if (what.isEmpty()) "" else " · $what"),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryLegend(sources: Set<PumpSource>, showOther: Boolean, showOff: Boolean = false, fillLabel: String = "Other pipe") {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        sources.forEach { s -> LegendDot(sourceColor(s), "Pump · ${s.label}") }
        if (showOther) LegendDot(OtherPipeColor, fillLabel)
        if (showOff) LegendDot(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f), "Controller off")
    }
}

@Composable
private fun LegendDot(c: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width = 14.dp, height = 8.dp).clip(RoundedCornerShape(2.dp)).background(c))
        Spacer(Modifier.width(5.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Totals for the window: runs, pump time, how much water came from the pump vs the other pipe. */
@Composable
fun HistorySummary(view: HistoryView, tankLiters: Int) {
    val runs = view.runsInRange()
    val onS = runs.sumOf { r -> (minOf(r.endT ?: view.nowS, view.toS) - maxOf(r.startT, view.fromS)).coerceAtLeast(0) }
    var pumpPct = 0f
    val pts = view.points.filter { it.distCm != null }
    for (i in 1 until pts.size) {
        val a = pts[i - 1]; val b = pts[i]
        if (b.t - a.t > 2L * view.h.stepS) continue
        val rise = view.h.pctOf(b.distCm!!) - view.h.pctOf(a.distCm!!)
        if (rise > 0 && (b.pumpOn || HistoryAnalysis.pumpRunningAt(view.runs, b.t, view.nowS) != null)) pumpPct += rise
    }
    val otherPct = view.fillsInRange().sumOf { (it.toPct - it.fromPct).toDouble() }.toFloat()
    val levels = pts.map { view.h.pctOf(it.distCm!!) }
    fun litres(pct: Float) = (pct / 100f * tankLiters).roundToInt()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        MiniStat("Pump runs", "${runs.size}", durationText(onS))
        MiniStat("From pump", "≈ ${"%,d".format(litres(pumpPct))} L", "${pumpPct.roundToInt()}% of tank")
        MiniStat("Other pipe", "≈ ${"%,d".format(litres(otherPct))} L", "${otherPct.roundToInt()}% of tank")
        if (levels.isNotEmpty()) MiniStat("Range", "${levels.min().roundToInt()}–${levels.max().roundToInt()}%", "low–high")
    }
}

@Composable
private fun MiniStat(label: String, value: String, sub: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Newest-first list of pump runs and other-pipe fills in the window. */
@Composable
fun HistoryActivityList(view: HistoryView, max: Int = 12, hasPump: Boolean = true) {
    data class Row_(val t: Long, val color: Color, val title: String, val detail: String)
    val rows = buildList {
        view.runsInRange().forEach { r ->
            val dur = (r.endT ?: view.nowS) - r.startT
            add(
                Row_(
                    r.startT, sourceColor(r.startedBy),
                    "Pump ON · ${r.startedBy.label}",
                    epochText(r.startT) + " · " + (if (r.endT == null) "running, ${durationText(dur)} so far" else durationText(dur)) +
                        (r.stoppedBy?.let { " · stopped: ${it.label}" } ?: ""),
                )
            )
        }
        view.fillsInRange().forEach { f ->
            add(Row_(f.startT, OtherPipeColor, (if (!hasPump) "Filled" else if (f.whileOff) "Filled while the controller was off" else "Other pipe") + " · ${f.fromPct.roundToInt()}% → ${f.toPct.roundToInt()}%", epochText(f.startT) + " · " + durationText(f.endT - f.startT)))
        }
    }.sortedByDescending { it.t }.take(max)
    if (rows.isEmpty()) {
        Text(if (hasPump) "No pump runs or other-pipe fills in this period." else "It wasn't filled in this period.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(r.color))
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(r.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(r.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
