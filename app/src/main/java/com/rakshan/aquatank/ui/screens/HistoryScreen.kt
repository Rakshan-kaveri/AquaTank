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
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.ControllerLogEntry
import com.rakshan.aquatank.data.EventKind
import com.rakshan.aquatank.data.LevelPoint
import com.rakshan.aquatank.data.LogEvent
import com.rakshan.aquatank.ui.components.EmptyHint
import com.rakshan.aquatank.ui.components.ScreenTitle
import com.rakshan.aquatank.ui.components.SectionHeader
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val timeFmt = DateTimeFormatter.ofPattern("h:mm:ss a", Locale.US)

@Composable
fun HistoryScreen(state: UiState, vm: MainViewModel) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { ScreenTitle("History", "Live level for this session, the controller's own log and app events.") }

        item {
            Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Water level", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (state.history.size < 2) {
                        Text("Collecting data…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LevelChart(state.history, state.startPct, state.stopPct, Modifier.fillMaxWidth().height(220.dp))
                    val levels = state.history.map { it.level }
                    if (levels.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Stat("Now", "${state.level.roundToInt()}%")
                            Stat("Min", "${levels.min().roundToInt()}%")
                            Stat("Max", "${levels.max().roundToInt()}%")
                            Stat("Pump starts", "${state.events.count { it.text.startsWith("Pump turned ON") }}")
                        }
                    }
                }
            }
        }

        item {
            SectionHeader("Controller log") {
                TextButton(onClick = { vm.refreshControllerLog() }, enabled = state.deviceOnline && !state.logLoading) {
                    Text(if (state.logLoading) "Loading…" else if (state.controllerLog.isEmpty()) "Load" else "Refresh")
                }
            }
        }
        if (state.controllerLog.isEmpty()) {
            item { EmptyHint("What the controller itself did: pump on/off with the reason, skipped schedules, alarms. Tap Load.") }
        }
        items(state.controllerLog.take(40)) { e -> ControllerLogRow(e, state.uptimeSec) }

        item {
            SectionHeader("App activity") {
                if (state.events.isNotEmpty()) TextButton(onClick = { vm.clearLog() }) { Text("Clear") }
            }
        }
        if (state.events.isEmpty()) item { EmptyHint("Nothing yet. Pump changes, alerts and connection events show up here.") }
        items(state.events, key = { it.id }) { e -> EventRow(e) }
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
private fun Stat(label: String, value: String) {
    Column {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
