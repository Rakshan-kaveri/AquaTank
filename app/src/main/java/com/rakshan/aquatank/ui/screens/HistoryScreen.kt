package com.rakshan.aquatank.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.rakshan.aquatank.ui.components.FlowChart
import com.rakshan.aquatank.ui.components.flowBucketS
import com.rakshan.aquatank.ui.components.flowBuckets
import com.rakshan.aquatank.ui.components.HistoryActivityList
import com.rakshan.aquatank.ui.components.HistoryLegend
import com.rakshan.aquatank.ui.components.HistoryReadout
import com.rakshan.aquatank.ui.components.HistorySummary
import com.rakshan.aquatank.ui.components.HistoryView
import com.rakshan.aquatank.ui.components.LevelHistoryChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.ControllerLogEntry
import com.rakshan.aquatank.data.EventKind
import com.rakshan.aquatank.data.LevelPoint
import com.rakshan.aquatank.data.LogEvent
import com.rakshan.aquatank.ui.components.EmptyHint
import com.rakshan.aquatank.ui.components.SectionHeader
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val timeFmt = DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(state: UiState, vm: MainViewModel, tank: Int, onTank: (Int) -> Unit) {
    var showLogs by rememberSaveable { mutableStateOf(false) }
    // fetch new points when the screen opens (throttled inside the view model)
    LaunchedEffect(state.deviceOnline) { if (state.deviceOnline) vm.syncHistory() }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Graphs", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (state.historyLoading) CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { vm.syncHistory(force = true) }, enabled = state.deviceOnline) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh graphs")
                }
            }
        }
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(state.settings.tank1Name, state.settings.tank2Name).forEachIndexed { i, name ->
                    SegmentedButton(
                        selected = tank == i, onClick = { onTank(i) },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = 2)
                    ) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                ranges.forEach { (hours, label) ->
                    FilterChip(selected = state.historyRangeH == hours, onClick = { vm.setHistoryRange(hours) }, label = { Text(label) })
                }
            }
        }
        item { TankGraphs(state, tank) }

        if (tank == 0) item {
            Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Live, last 10 minutes", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (state.history.size < 2) {
                        Text("Collecting data…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LevelChart(state.history, state.startPct, state.stopPct, Modifier.fillMaxWidth().height(180.dp))
                }
            }
        }

        item {
            SectionHeader("Logs") {
                TextButton(onClick = { showLogs = !showLogs; if (showLogs && state.deviceOnline) vm.refreshControllerLog() }) {
                    Text(if (showLogs) "Hide" else "Show")
                }
            }
        }
        if (showLogs) {
            item {
                SectionHeader("Controller") {
                    TextButton(onClick = { vm.refreshControllerLog() }, enabled = state.deviceOnline && !state.logLoading) {
                        Text(if (state.logLoading) "Loading…" else "Refresh")
                    }
                }
            }
            if (state.controllerLog.isEmpty()) {
                item { EmptyHint("What the controller itself did: pump on/off with the reason, skipped schedules, alarms, filled gaps.") }
            }
            items(state.controllerLog.take(40)) { e -> ControllerLogRow(e, state.uptimeSec) }
            item {
                SectionHeader("This app") {
                    if (state.events.isNotEmpty()) TextButton(onClick = { vm.clearLog() }) { Text("Clear") }
                }
            }
            if (state.events.isEmpty()) item { EmptyHint("Nothing yet. Pump changes, alerts and connection events show up here.") }
            items(state.events, key = { it.id }) { e -> EventRow(e) }
        }
    }
}

@Composable
private fun ControllerLogRow(e: ControllerLogEntry, uptimeNow: Long?) {
    val whenText = when {
        e.epochSec > 0 -> Instant.ofEpochSecond(e.epochSec).atZone(ZoneId.systemDefault()).format(timeFmt)
        uptimeNow != null -> "${((uptimeNow - e.uptimeSec) / 60).coerceAtLeast(0)} min ago"
        else -> "at ${e.uptimeSec / 60} min after start"
    }
    val alarm = e.text.startsWith("ALARM")
    Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (alarm) Icons.Rounded.ErrorOutline else Icons.Rounded.Memory,
                null,
                tint = if (alarm) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(e.text, style = MaterialTheme.typography.bodyMedium)
                Text(whenText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun EventRow(e: LogEvent) {
    val (icon, tint) = when (e.kind) {
        EventKind.PUMP -> Icons.Rounded.PowerSettingsNew to MaterialTheme.colorScheme.primary
        EventKind.ALERT -> Icons.Rounded.NotificationsActive to Color(0xFFF59E0B)
        EventKind.INFO -> Icons.Rounded.Info to MaterialTheme.colorScheme.onSurfaceVariant
        EventKind.ERROR -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
    }
    Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(e.text, style = MaterialTheme.typography.bodyMedium)
                Text(
                    Instant.ofEpochMilli(e.timeMs).atZone(ZoneId.systemDefault()).format(timeFmt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun LevelChart(points: List<LevelPoint>, low: Int, high: Int, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    val lowColor = MaterialTheme.colorScheme.error
    val highColor = MaterialTheme.colorScheme.tertiary
    val tm = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)

    Canvas(modifier) {
        val padL = 36.dp.toPx()
        val padT = 8.dp.toPx()
        val padB = 8.dp.toPx()
        val chartW = size.width - padL
        val chartH = size.height - padT - padB
        fun yOf(pct: Float) = padT + chartH - pct / 100f * chartH

        listOf(0, 25, 50, 75, 100).forEach { p ->
            val y = yOf(p.toFloat())
            drawLine(grid, Offset(padL, y), Offset(size.width, y), 1.dp.toPx())
            val layout = tm.measure("$p%", labelStyle)
            drawText(layout, topLeft = Offset(0f, y - layout.size.height / 2f))
        }
        val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        drawLine(lowColor.copy(alpha = 0.7f), Offset(padL, yOf(low.toFloat())), Offset(size.width, yOf(low.toFloat())), 1.5f.dp.toPx(), pathEffect = dash)
        drawLine(highColor.copy(alpha = 0.7f), Offset(padL, yOf(high.toFloat())), Offset(size.width, yOf(high.toFloat())), 1.5f.dp.toPx(), pathEffect = dash)

        if (points.size >= 2) {
            val t0 = points.first().timeMs
            val span = (points.last().timeMs - t0).coerceAtLeast(1L).toFloat()
            val path = Path()
            val fill = Path()
            val baseY = padT + chartH
            var lastX = padL
            points.forEachIndexed { i, pt ->
                val x = padL + (pt.timeMs - t0) / span * chartW
                val y = yOf(pt.level)
                if (i == 0) {
                    path.moveTo(x, y)
                    fill.moveTo(x, baseY)
                }
                path.lineTo(x, y)
                fill.lineTo(x, y)
                lastX = x
            }
            fill.lineTo(lastX, baseY)
            fill.close()
            drawPath(fill, Brush.verticalGradient(listOf(line.copy(alpha = 0.35f), Color.Transparent), startY = padT, endY = padT + chartH))
            drawPath(path, line, style = Stroke(2.5f.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val lastPt = points.last()
            drawCircle(line, radius = 4.dp.toPx(), center = Offset(lastX, yOf(lastPt.level)))
        }
    }
}

private val ranges = listOf(24 to "24 h", 72 to "3 days", 168 to "7 days", 720 to "30 days")

/** Level curve, litres in and out, and what filled the tank, for one tank and the chosen time range. */
@Composable
private fun TankGraphs(state: UiState, tank: Int) {
    val raw = state.levelHistory
    val cfg2 = state.tank2Config
    val rangeH = state.historyRangeH
    val nowS = System.currentTimeMillis() / 1000
    var selectedT by remember(rangeH, tank) { mutableStateOf<Long?>(null) }
    val h = remember(raw, cfg2, tank) { if (tank == 0) raw else if (cfg2 != null) raw?.asTank2(cfg2) else null }
    val litresPerCm = if (tank == 0) state.settings.tankLiters / ((raw?.let { it.emptyCm - it.fullCm } ?: 110f).coerceAtLeast(1f)) else cfg2?.litresPerCm ?: 0f

    if (h == null || h.points.none { it.distCm != null }) {
        EmptyHint(
            when {
                tank == 1 && cfg2 == null -> "${state.settings.tank2Name} isn't set up yet. Enter its size in Settings."
                state.historyLoading -> "Loading the history from the controller…"
                state.historyError != null -> state.historyError
                !state.deviceOnline -> "Connect to the controller to load its history."
                else -> "No history yet. A point is added every 5 minutes."
            }
        )
        return
    }
    val view = remember(h, rangeH, nowS / 60) { HistoryView(h, nowS - rangeH * 3600L, nowS, nowS) }
    val bucketS = flowBucketS(rangeH)
    val flow = remember(h, rangeH, litresPerCm, nowS / 300) { flowBuckets(h, litresPerCm, nowS - rangeH * 3600L, nowS, bucketS) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Water level", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                LevelHistoryChart(
                    view = view,
                    autoStartPct = if (tank == 0) state.startPct.toFloat() else cfg2?.lowPct?.toFloat(),
                    otherPipeMaxPct = if (tank == 0) state.config?.otherPipeMaxPct else null,
                    selectedT = selectedT,
                    onSelect = { selectedT = it },
                    modifier = Modifier.fillMaxWidth().height(230.dp),
                )
                HistoryReadout(view, selectedT, hasPump = tank == 0)
                HistoryLegend(
                    sources = view.runsInRange().map { it.startedBy }.toSortedSet(compareBy { it.code }),
                    showOther = view.fillsInRange().isNotEmpty(),
                    showOff = view.offSpans.isNotEmpty(),
                    fillLabel = if (tank == 0) "Other pipe" else "Filling",
                )
                Text(
                    (if (tank == 0) "Red dashes = auto start" + (state.config?.otherPipeMaxPct?.let { ", teal dots = other pipe limit ($it%)" } ?: "") + "."
                    else "Red dashes = low alert.") +
                        (if (view.offSpans.isNotEmpty()) " Grey = controller off, level remembered by the roof board." else "") +
                        " Touch or drag to read any moment.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.historyError?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Water in and out", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                FlowChart(flow, bucketS)
            }
        }
        Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (tank == 0) "Pump and fills" else "Fills", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (tank == 0) HistorySummary(view, state.settings.tankLiters)
                HistoryActivityList(view, hasPump = tank == 0)
            }
        }
    }
}
