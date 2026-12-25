package com.rakshan.aquatank.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SensorsOff
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.Route
import com.rakshan.aquatank.data.SensorState
import com.rakshan.aquatank.data.ThemeMode
import com.rakshan.aquatank.data.formatDuration
import com.rakshan.aquatank.data.formatMinute
import com.rakshan.aquatank.data.minutesUntil
import com.rakshan.aquatank.ui.components.InfoLine
import com.rakshan.aquatank.ui.components.PumpButton
import com.rakshan.aquatank.ui.components.StatusChip
import com.rakshan.aquatank.ui.components.WaterTank
import com.rakshan.aquatank.ui.components.rememberNow
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun HomeScreen(state: UiState, vm: MainViewModel, isDark: Boolean) {
    val s = state.settings
    val now = rememberNow()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("AquaTank", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        s.demoMode -> "Demo mode · simulated tank"
                        s.deviceIp.isBlank() -> "Controller not set up yet"
                        else -> "Home controller · ${s.deviceIp}"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            FilledTonalIconButton(onClick = {
                vm.updateSettings { it.copy(theme = if (isDark) ThemeMode.LIGHT else ThemeMode.DARK) }
            }) {
                Icon(if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode, contentDescription = "Toggle theme")
            }
        }

        StatusRow(state, now)

        state.status?.alarm?.let { alarm ->
            AlarmBanner(alarm) { vm.clearAlarm() }
        }

        AnimatedVisibility(!state.deviceOnline && state.offlineReason != null) {
            Banner(
                icon = Icons.Rounded.CloudOff,
                color = MaterialTheme.colorScheme.error,
                title = state.offlineReason ?: "",
                text = state.offlineHint
                    ?: "The app talks to the controller over your home Wi-Fi, or through Tailscale when you're away."
            )
        }

        SensorWarning(state)
        TankCard(state)
        ControlCard(state, vm)
        UpNextCard(state)
    }
}

@Composable
private fun Banner(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, title: String, text: String) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = color.copy(alpha = 0.12f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = color)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(title, color = color, fontWeight = FontWeight.SemiBold)
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AlarmBanner(text: String, onClear: () -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.error, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.onError)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Alarm", color = MaterialTheme.colorScheme.onError, fontWeight = FontWeight.Bold)
                Text(text, color = MaterialTheme.colorScheme.onError, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Auto mode is paused until you clear this.",
                    color = MaterialTheme.colorScheme.onError.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = onClear) { Text("Clear") }
        }
    }
}

@Composable
private fun SensorWarning(state: UiState) {
    val st = state.status ?: return
    if (!state.deviceOnline) return
    val warn = Color(0xFFF59E0B)
    when {
        !st.sensorOnline -> Banner(
            Icons.Rounded.SensorsOff, MaterialTheme.colorScheme.error, "Tank sensor offline",
            "No readings from the 3rd-floor sensor. Auto mode can't start the pump, and a running pump is stopped for safety."
        )
        st.sensorState == SensorState.CLOSE -> Banner(
            Icons.Rounded.Warning, MaterialTheme.colorScheme.error, "Water above the full mark",
            "The water is closer than the sensor can measure (under ~25 cm). The tank may be overflowing."
        )
        st.sensorState == SensorState.NO_ECHO -> Banner(
            Icons.Rounded.SensorsOff, warn, "Sensor gets no echo",
            "Check the sensor wiring and that it points straight down at the water."
        )
        st.sensorState == SensorState.UNSTABLE -> Banner(
            Icons.Rounded.SensorsOff, warn, "Sensor readings unstable",
            "The water surface may be moving, or the beam is hitting the tank wall. The pump won't switch on unsteady readings."
        )
        else -> Unit
    }
}

@Composable
private fun StatusRow(state: UiState, now: Long) {
    val good = MaterialTheme.colorScheme.tertiary
    val bad = MaterialTheme.colorScheme.error
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // How the phone reaches the controller
        val net = state.net
        when {
            state.settings.demoMode -> StatusChip(Icons.Rounded.Science, "Demo mode", neutral)
            state.deviceOnline && state.via == "Home Wi-Fi" -> StatusChip(Icons.Rounded.Wifi, "Home Wi-Fi", good)
            state.deviceOnline && state.via != null -> StatusChip(Icons.Rounded.VpnLock, "Remote · ${state.via}", good)
            !net.connected -> StatusChip(Icons.Rounded.CloudOff, "No internet", bad)
            state.route == Route.HOME_WIFI -> StatusChip(Icons.Rounded.Wifi, "Wi-Fi", neutral)
            net.vpn -> StatusChip(Icons.Rounded.VpnLock, net.vpnName, neutral)
            net.wifi -> StatusChip(Icons.Rounded.WifiOff, "Other Wi-Fi", bad)
            else -> StatusChip(Icons.Rounded.SignalCellularAlt, "Mobile data", bad)
        }
        // Steady "online" while replies keep coming; the age only shows once replies are late.
        val ageMs = if (state.lastSeenMs > 0) (now - state.lastSeenMs).coerceAtLeast(0) else 0
        val late = state.deviceOnline && ageMs > state.staleAfterMs
        StatusChip(
            Icons.Rounded.Router,
            when {
                !state.deviceOnline -> "Controller offline"
                late -> "Controller · no reply for ${ageMs / 1000}s"
                else -> "Controller online"
            },
            when {
                !state.deviceOnline -> bad
                late -> Color(0xFFF59E0B)
                else -> good
            },
            pulse = state.deviceOnline && !late
        )
        val st = state.status
        val sensorOk = state.deviceOnline && st != null && st.sensorOnline && st.usable
        StatusChip(
            if (sensorOk) Icons.Rounded.Sensors else Icons.Rounded.SensorsOff,
            when {
                !state.deviceOnline || st == null -> "Sensor —"
                !st.sensorOnline -> "Sensor offline"
                sensorOk -> "Sensor OK" + (st.sensorRssi?.let { " · $it dBm" } ?: "")
                else -> "Sensor · ${st.sensorState.label}"
            },
            if (sensorOk) good else if (state.deviceOnline) bad else neutral
        )
        if (state.deviceOnline && state.rssi != null) {
            StatusChip(Icons.Rounded.SignalCellularAlt, "Controller ${state.rssi} dBm", neutral)
        }
    }
}

@Composable
private fun TankCard(state: UiState) {
    val s = state.settings
    val st = state.status
    val levelColor = when {
        !state.hasData -> MaterialTheme.colorScheme.onSurfaceVariant
        state.isLow -> MaterialTheme.colorScheme.error
        state.isFull -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(16.dp).height(330.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WaterTank(
                levelPct = state.level,
                pumpOn = state.pumpOn,
                lowPct = state.startPct,
                modifier = Modifier.weight(1.15f).fillMaxHeight()
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val pct by animateIntAsState(state.level.roundToInt(), tween(600), label = "pct")
                Text(
                    if (state.hasData) "$pct%" else "--",
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold,
                    color = levelColor
                )
                val liters = (state.level / 100f * s.tankLiters).roundToInt()
                Text(
                    if (state.hasData) "$liters / ${s.tankLiters} L" else "No reading",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LevelBadge(state)
                val dist = st?.distCm
                InfoLine(
                    Icons.Rounded.Straighten,
                    when {
                        dist != null -> String.format(Locale.US, "%.1f cm to water", dist)
                        st?.sensorState == SensorState.CLOSE -> "Under 25 cm to water"
                        else -> "Distance —"
                    }
                )
                InfoLine(Icons.Rounded.Speed, rateText(state))
                InfoLine(Icons.Rounded.Timer, etaText(state))
                InfoLine(
                    Icons.Rounded.WaterDrop,
                    if (state.pumpOn) "Pump running" else "Pump idle",
                    tint = if (state.pumpOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.TouchApp, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(4.dp))
                    Text("Tap or tilt to splash", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun LevelBadge(state: UiState) {
    val (label, color) = when {
        !state.hasData -> "No data" to MaterialTheme.colorScheme.onSurfaceVariant
        state.status?.sensorState == SensorState.CLOSE -> "Overfull" to MaterialTheme.colorScheme.error
        state.isFull -> "Full" to MaterialTheme.colorScheme.tertiary
        state.isLow -> "Low" to MaterialTheme.colorScheme.error
        else -> "Normal" to MaterialTheme.colorScheme.primary
    }
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f)) {
        Text(
            label,
            color = color,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
        )
    }
}

private fun rateText(state: UiState): String {
    val rise = state.status?.riseCmPerMin
    if (state.pumpOn && rise != null) {
        return if (rise > 0.05f) String.format(Locale.US, "Rising %.1f cm/min", rise) else "Not rising yet"
    }
    val h = state.history
    if (h.size < 3) return "Stable"
    val last = h.last()
    val first = h.lastOrNull { last.timeMs - it.timeMs >= 15_000 } ?: h.first()
    val dtMin = (last.timeMs - first.timeMs) / 60_000f
    val r = if (dtMin <= 0f) 0f else (last.level - first.level) / dtMin
    return when {
        kotlin.math.abs(r) < 0.05f -> "Stable"
        r > 0 -> String.format(Locale.US, "+%.1f%%/min", r)
        else -> String.format(Locale.US, "%.1f%%/min", r)
    }
}

private fun etaText(state: UiState): String {
    val st = state.status ?: return "—"
    val rise = st.riseCmPerMin
    val dist = st.distCm
    if (state.pumpOn && rise != null && rise > 0.05f && dist != null) {
        val m = ((dist - st.stopCm) / rise).roundToInt()
        return if (m <= 0) "Almost full" else "Full in ~${formatDuration(m)}"
    }
    if (state.pumpOn) return "Filling"
    if (dist != null && dist < st.startCm) {
        return "Auto start at ${st.startCm.roundToInt()} cm"
    }
    return "—"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlCard(state: UiState, vm: MainViewModel) {
    val st = state.status
    Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "Pump control",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth()
            )
            val pressing = state.busy || st?.busy == true
            PumpButton(on = state.pumpOn, enabled = state.deviceOnline, busy = pressing) { vm.onPumpButton() }
            Text(
                if (state.pumpOn) "PUMP ON" else "PUMP OFF",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
                color = if (state.pumpOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (st != null && st.pumpOn) {
                Text(
                    "Running ${formatDuration((st.runningS / 60).toInt())} · ${st.reason}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            if (pressing) {
                Text("Pressing the switch…", style = MaterialTheme.typography.labelLarge, color = Color(0xFFF59E0B))
            }
            // Counted down on the phone between polls so they tick once a second.
            val tickNow = rememberNow(250L)
            if (st != null && st.forced) {
                val left = state.forcedTick?.left(tickNow) ?: st.forcedLeftS
                Pill(Icons.Rounded.HourglassTop, "Forced run · stops in ${secondsText(left)}", MaterialTheme.colorScheme.error)
            }
            if (st != null && st.scheduleLeftS > 0) {
                val left = state.scheduleTick?.left(tickNow) ?: st.scheduleLeftS
                Pill(Icons.Rounded.Schedule, "Scheduled run · stops in ${secondsText(left)}", MaterialTheme.colorScheme.primary)
            }

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = state.autoMode,
                    onClick = { vm.setAutoMode(true) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                ) { Text("Auto") }
                SegmentedButton(
                    selected = !state.autoMode,
                    onClick = { vm.setAutoMode(false) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                ) { Text("Manual") }
            }

            Text(
                if (st == null) "Waiting for the controller…"
                else if (state.autoMode) {
                    "Auto: starts when the water is ${st.startCm.roundToInt()} cm below the sensor, " +
                        "stops at ${st.stopCm.roundToInt()} cm." +
                        if (state.config?.quietEnabled == true) " Never starts during quiet hours." else ""
                } else {
                    "Manual: the pump only runs when you start it. It still stops by itself at ${st.stopCm.roundToInt()} cm."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            if (st != null && st.pending.isNotBlank()) {
                val tick = state.pendingTick
                val prefix = state.pendingPrefix
                val text = if (tick != null && prefix != null) "$prefix${tick.left(tickNow).coerceAtLeast(1)} s" else st.pending
                Pill(Icons.Rounded.HourglassTop, text, Color(0xFFF59E0B))
            }
            if (st?.quietNow == true) {
                val c = state.config
                Pill(
                    Icons.Rounded.Bedtime,
                    if (c != null) "Quiet hours until ${formatMinute(c.quietEnd)}" else "Quiet hours",
                    MaterialTheme.colorScheme.secondary
                )
            }
        }
    }
}

@Composable
private fun Pill(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, color: Color) {
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f)) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(16.dp), tint = color)
            Spacer(Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelLarge, color = color)
        }
    }
}

private fun secondsText(s: Long): String = if (s >= 60) "${(s + 59) / 60} min" else "$s s"

@Composable
private fun UpNextCard(state: UiState) {
    val s = state.settings
    val schedules = state.config?.schedules.orEmpty()
    val nextSchedule = schedules.filter { it.enabled }.minByOrNull { minutesUntil(it.minuteOfDay) }
    val nextReminder = s.reminders.filter { it.enabled }.minByOrNull { minutesUntil(it.minuteOfDay) }
    Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Up next", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (nextSchedule == null && nextReminder == null) {
                Text(
                    "No schedules or reminders yet. Add them from the Timers tab.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            nextSchedule?.let {
                InfoLine(
                    Icons.Rounded.Schedule,
                    "Pump at ${formatMinute(it.minuteOfDay)} for ${it.durationMin} min · in ${formatDuration(minutesUntil(it.minuteOfDay))}",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            nextReminder?.let {
                InfoLine(
                    Icons.Rounded.Alarm,
                    "${it.text} · ${formatMinute(it.minuteOfDay)}",
                    tint = Color(0xFFF59E0B)
                )
            }
            state.uptimeSec?.let {
                if (state.deviceOnline) {
                    Text(
                        "Controller uptime ${formatDuration((it / 60).toInt())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
