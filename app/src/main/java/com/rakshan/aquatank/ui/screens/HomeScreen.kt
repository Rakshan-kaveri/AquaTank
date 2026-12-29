package com.rakshan.aquatank.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SensorsOff
import androidx.compose.material.icons.rounded.SignalCellularAlt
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
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.Connector
import com.rakshan.aquatank.data.Route
import com.rakshan.aquatank.data.SensorState
import com.rakshan.aquatank.data.ThemeMode
import com.rakshan.aquatank.data.formatDuration
import com.rakshan.aquatank.data.formatMinute
import com.rakshan.aquatank.data.minutesUntil
import com.rakshan.aquatank.data.LevelHistory
import com.rakshan.aquatank.data.Tank2Config
import com.rakshan.aquatank.system.RoofHotspot
import com.rakshan.aquatank.ui.components.InflowColor
import com.rakshan.aquatank.ui.components.InfoLine
import com.rakshan.aquatank.ui.components.OutflowColor
import com.rakshan.aquatank.ui.components.PulseDot
import com.rakshan.aquatank.ui.components.flowBuckets
import com.rakshan.aquatank.ui.components.litresText
import com.rakshan.aquatank.ui.components.PumpButton
import com.rakshan.aquatank.ui.components.StatusChip
import com.rakshan.aquatank.ui.components.WaterTank
import com.rakshan.aquatank.ui.components.rememberNow
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun HomeScreen(
    state: UiState,
    vm: MainViewModel,
    isDark: Boolean,
    onOpenGraph: (Int) -> Unit,
    onSetupTank2: () -> Unit,
) {
    val now = rememberNow()
    var details by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Header(state, now, isDark, details, onToggleDetails = { details = !details }) {
                vm.updateSettings { it.copy(theme = if (isDark) ThemeMode.LIGHT else ThemeMode.DARK) }
            }
            AnimatedVisibility(details) { StatusRow(state, now) }

            state.status?.alarm?.let { alarm -> AlarmBanner(alarm) { vm.clearAlarm() } }
            AnimatedVisibility(!state.levelsLive && state.offlineReason != null) {
                Banner(
                    icon = Icons.Rounded.CloudOff,
                    color = MaterialTheme.colorScheme.error,
                    title = state.offlineReason ?: "",
                    text = (state.offlineHint
                        ?: "The app talks to the controller over your home Wi-Fi, or from anywhere through Tailscale or your server.") +
                        if (state.levelHistory != null) " The graphs still work." else ""
                )
            }
            AnimatedVisibility(state.roofOnline) {
                Banner(
                    icon = Icons.Rounded.Sensors,
                    color = MaterialTheme.colorScheme.primary,
                    title = "Ground controller is off",
                    text = "These levels come live from the roof sensor. The pump can be used again once the ground controller has power." +
                        if (state.status?.sizesKnown == false) {
                            " The roof board doesn't know your tank sizes yet, so the percentages may be off. It gets them when both boards are on."
                        } else ""
                )
            }
            HotspotCard(state, vm)
            SensorWarning(state)

            Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tank1Panel(state, Modifier.weight(1f).fillMaxHeight()) { onOpenGraph(0) }
                Tank2Panel(state, Modifier.weight(1f).fillMaxHeight(), { onOpenGraph(1) }, onSetupTank2)
            }
            TodayCard(state)
            UpNextCard(state)
        }
        PumpDock(state, vm)
    }
}

@Composable
private fun Header(state: UiState, now: Long, isDark: Boolean, open: Boolean, onToggleDetails: () -> Unit, onTheme: () -> Unit) {
    val ageMs = if (state.lastSeenMs > 0) (now - state.lastSeenMs).coerceAtLeast(0) else 0
    val late = state.levelsLive && ageMs > state.staleAfterMs
    val (text, color) = when {
        state.settings.demoMode -> "Demo mode, simulated tanks" to MaterialTheme.colorScheme.onSurfaceVariant
        !state.settings.configured -> "Controller not set up yet" to MaterialTheme.colorScheme.onSurfaceVariant
        !state.levelsLive && state.hasData -> "Offline, reading from ${agoText(ageMs)}" to MaterialTheme.colorScheme.error
        !state.levelsLive -> "Offline" to MaterialTheme.colorScheme.error
        late -> "No reply for ${ageMs / 1000} s" to Color(0xFFF59E0B)
        state.roofOnline -> "Levels live · ${state.via ?: "connected"}" to MaterialTheme.colorScheme.tertiary
        else -> "Live · ${state.via ?: "connected"}" to MaterialTheme.colorScheme.tertiary
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("AquaTank", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Row(
                Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onToggleDetails).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (state.levelsLive && !late) PulseDot(color) else Box(Modifier.size(9.dp).clip(CircleShape).background(color))
                Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
                Icon(
                    if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (open) "Hide connection details" else "Show connection details",
                    modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        FilledTonalIconButton(onClick = onTheme) {
            Icon(if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode, contentDescription = "Toggle theme")
        }
    }
}

private fun agoText(ms: Long): String =
    if (ms < 60_000L) "just now" else formatDuration((ms / 60_000L).toInt()) + " ago"

/** Shown when the home Wi-Fi is gone and the phone knows the roof board's own hotspot. */
@Composable
private fun HotspotCard(state: UiState, vm: MainViewModel) {
    val s = state.settings
    val on = state.hotspot == RoofHotspot.Phase.ON
    val joining = state.hotspot == RoofHotspot.Phase.JOINING
    val offer = !state.levelsLive && state.offlineReason != null && s.hotspotSsid.isNotBlank() && !s.demoMode
    AnimatedVisibility(on || joining || offer) {
        Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (on) "On the roof hotspot" else "Home Wi-Fi off?", fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            on -> "Your other apps keep using mobile data."
                            joining -> "Looking for ${s.hotspotSsid}. Tap Connect when Android asks."
                            RoofHotspot.canJoin -> "Near the tanks, read the levels straight from the roof board."
                            else -> "Near the tanks, join ${s.hotspotSsid} in the phone's Wi-Fi settings. Password: ${s.hotspotPass}"
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (on || joining) {
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = { vm.leaveHotspot() }) { Text(if (on) "Leave" else "Cancel") }
                } else if (RoofHotspot.canJoin) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { vm.joinHotspot() }) { Text("Connect") }
                }
            }
        }
    }
}

/** The frame both tanks share: name and badge, the tank itself, level, litres and what it is doing. */
@Composable
private fun TankPanel(
    name: String,
    badge: Pair<String, Color>,
    pct: Float?,
    levelColor: Color,
    litres: String,
    trend: String,
    trendIcon: ImageVector,
    trendColor: Color,
    detail: String,
    onOpenGraph: () -> Unit,
    modifier: Modifier,
    tank: @Composable () -> Unit,
) {
    Card(shape = RoundedCornerShape(24.dp), modifier = modifier) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Surface(shape = RoundedCornerShape(50), color = badge.second.copy(alpha = 0.14f)) {
                    Text(
                        badge.first, color = badge.second, style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(176.dp)) { tank() }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onOpenGraph).padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                val shown by animateIntAsState((pct ?: 0f).roundToInt(), tween(600), label = "pct")
                Text(
                    if (pct != null) "$shown%" else "–",
                    style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, color = levelColor
                )
                Text(litres, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(trendIcon, null, Modifier.size(16.dp), tint = trendColor)
                    Spacer(Modifier.width(4.dp))
                    Text(trend, style = MaterialTheme.typography.labelLarge, color = trendColor)
                }
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Tank1Panel(state: UiState, modifier: Modifier, onOpenGraph: () -> Unit) {
    val s = state.settings
    val st = state.status
    val c = MaterialTheme.colorScheme
    val color = when {
        !state.hasData -> c.onSurfaceVariant
        state.isLow -> c.error
        state.isFull -> c.tertiary
        else -> c.primary
    }
    val badge = when {
        !state.hasData -> "No data" to c.onSurfaceVariant
        !state.levelsLive -> "Old" to c.onSurfaceVariant
        st?.sensorState == SensorState.CLOSE -> "Overfull" to c.error
        state.isFull -> "Full" to c.tertiary
        state.isLow -> "Low" to c.error
        else -> "Normal" to c.primary
    }
    val rate = rateText(state)
    val (icon, tint) = when {
        state.pumpOn || rate.startsWith("+") -> Icons.Rounded.ArrowUpward to c.primary
        rate.startsWith("-") -> Icons.Rounded.ArrowDownward to Color(0xFFF59E0B)
        else -> Icons.Rounded.Remove to c.onSurfaceVariant
    }
    TankPanel(
        name = s.tank1Name,
        badge = badge,
        pct = st?.levelPct,
        levelColor = color,
        litres = if (state.hasData) "${litresText(state.level / 100f * s.tankLiters)} of ${litresText(s.tankLiters.toFloat())}" else "No reading",
        trend = rate,
        trendIcon = icon,
        trendColor = tint,
        detail = listOfNotNull(
            st?.distCm?.let { String.format(Locale.US, "%.1f cm to water", it) },
            etaText(state).takeIf { it != "—" },
        ).joinToString("\n").ifEmpty { "Waiting for the sensor" },
        onOpenGraph = onOpenGraph,
        modifier = modifier,
    ) {
        WaterTank(state.level, state.pumpOn, state.startPct, Modifier.fillMaxSize(), showScale = false)
    }
}

@Composable
private fun Tank2Panel(state: UiState, modifier: Modifier, onOpenGraph: () -> Unit, onSetup: () -> Unit) {
    val name = state.settings.tank2Name
    val t = state.tank2
    val c = MaterialTheme.colorScheme
    val cfg = state.tank2Config

    if (cfg == null) {
        Card(shape = RoundedCornerShape(24.dp), modifier = modifier) {
            Column(
                Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Rounded.WaterDrop, null, Modifier.size(36.dp), tint = c.onSurfaceVariant)
                Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        state.status == null -> "Connect to the controller to see the second tank."
                        t == null || !t.present -> "Update both ESP32s to firmware 2.0 to use a second tank."
                        t.distCm != null -> "The sensor works: ${"%.1f".format(Locale.US, t.distCm)} cm to the water. Enter the tank's size to see its level."
                        else -> "Enter the tank's size to see its level."
                    },
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, textAlign = TextAlign.Center
                )
                if (t != null) Button(onClick = onSetup) { Text("Set up") }
            }
        }
        return
    }

    val pct = t?.levelPct
    val rate = t?.rateLph?.takeIf { state.levelsLive }
    val filling = rate != null && rate > 0f
    val low = t?.low == true
    val badge = when {
        t == null || !t.online -> "No data" to c.onSurfaceVariant
        !state.levelsLive -> "Old" to c.onSurfaceVariant
        pct == null -> t.sensorState.label to Color(0xFFF59E0B)
        t.sensorState == SensorState.CLOSE || pct >= 98f -> "Full" to c.tertiary
        low -> "Low" to c.error
        else -> "Normal" to c.primary
    }
    TankPanel(
        name = name,
        badge = badge,
        pct = pct,
        levelColor = when { pct == null -> c.onSurfaceVariant; low -> c.error; pct >= 98f -> c.tertiary; else -> c.primary },
        litres = if (pct != null) "${litresText(pct / 100f * cfg.capacityL)} of ${litresText(cfg.capacityL)}" else "No reading",
        trend = when {
            pct == null || !state.levelsLive -> "–"
            rate == null -> "Measuring flow"
            rate == 0f -> "Steady"
            rate > 0f -> "+${litresText(rate)}/h"
            else -> "−${litresText(-rate)}/h"
        },
        trendIcon = when { filling -> Icons.Rounded.ArrowUpward; rate != null && rate < 0f -> Icons.Rounded.ArrowDownward; else -> Icons.Rounded.Remove },
        trendColor = when { filling -> InflowColor; rate != null && rate < 0f -> OutflowColor; else -> c.onSurfaceVariant },
        detail = listOfNotNull(
            t?.distCm?.let { String.format(Locale.US, "%.1f cm to water", it) },
            tank2Eta(cfg, pct, rate),
        ).joinToString("\n").ifEmpty { if (t?.sensorState == SensorState.NO_ECHO) "Check the sensor wiring" else "Level only, no pump" },
        onOpenGraph = onOpenGraph,
        modifier = modifier,
    ) {
        WaterTank(pct ?: 0f, filling, cfg.lowPct, Modifier.fillMaxSize(), showScale = false)
    }
}

/** "Low in ~6 h" / "Full in ~40 min" at the present rate; null when it isn't moving or is too far off to say. */
private fun tank2Eta(cfg: Tank2Config, pct: Float?, rateLph: Float?): String? {
    if (pct == null || rateLph == null || rateLph == 0f || cfg.capacityL <= 0f) return null
    val target = if (rateLph > 0f) 100f else cfg.lowPct.toFloat()
    val hours = (target - pct) / 100f * cfg.capacityL / rateLph
    if (hours <= 0f || hours > 72f) return null
    return (if (rateLph > 0f) "Full in ~" else "Low in ~") + formatDuration((hours * 60).roundToInt().coerceAtLeast(1))
}

/** Litres in and out of each tank since midnight, from the recorded history. */
@Composable
private fun TodayCard(state: UiState) {
    val h = state.levelHistory ?: return
    val cfg2 = state.tank2Config
    val litres1 = state.settings.tankLiters
    val today = remember(h, cfg2, litres1) {
        val nowS = System.currentTimeMillis() / 1000
        val start = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        fun sum(x: LevelHistory, perCm: Float): Pair<Float, Float> {
            val b = flowBuckets(x, perCm, start, nowS, 24 * 3600L)
            return b.sumOf { it.inL.toDouble() }.toFloat() to b.sumOf { it.outL.toDouble() }.toFloat()
        }
        val depth1 = (h.emptyCm - h.fullCm).coerceAtLeast(1f)
        sum(h, litres1 / depth1) to cfg2?.let { sum(h.asTank2(it), it.litresPerCm) }
    }
    Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Water today", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            TodayRow(state.settings.tank1Name, today.first)
            today.second?.let { TodayRow(state.settings.tank2Name, it) }
        }
    }
}

@Composable
private fun TodayRow(name: String, inOut: Pair<Float, Float>) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Icon(Icons.Rounded.ArrowUpward, "In", Modifier.size(15.dp), tint = InflowColor)
        Text(litresText(inOut.first), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 2.dp, end = 14.dp))
        Icon(Icons.Rounded.ArrowDownward, "Out", Modifier.size(15.dp), tint = OutflowColor)
        Text(litresText(inOut.second), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 2.dp))
    }
}

@Composable
private fun Banner(icon: ImageVector, color: Color, title: String, text: String) {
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
    if (!state.levelsLive) return
    val warn = Color(0xFFF59E0B)
    when {
        !st.sensorOnline -> Banner(
            Icons.Rounded.SensorsOff, MaterialTheme.colorScheme.error, "Roof sensor offline",
            "No readings from the roof board. Auto mode can't start the pump, and a running pump is stopped for safety."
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
            state.levelsLive && (state.via == Connector.HOME_WIFI || state.via == Connector.HOTSPOT) -> StatusChip(Icons.Rounded.Wifi, state.via ?: "", good)
            state.levelsLive && state.via == Connector.INTERNET -> StatusChip(Icons.Rounded.Public, "Internet, your server", good)
            state.levelsLive && state.via != null -> StatusChip(Icons.Rounded.VpnLock, "Remote · ${state.via}", good)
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
                state.roofOnline -> "Controller off"
                !state.deviceOnline -> "Controller offline"
                late -> "Controller · no reply for ${ageMs / 1000}s"
                else -> "Controller online"
            },
            when {
                state.roofOnline -> neutral
                !state.deviceOnline -> bad
                late -> Color(0xFFF59E0B)
                else -> good
            },
            pulse = state.deviceOnline && !late
        )
        val st = state.status
        val sensorOk = state.levelsLive && st != null && st.sensorOnline && st.usable
        StatusChip(
            if (sensorOk) Icons.Rounded.Sensors else Icons.Rounded.SensorsOff,
            when {
                !state.levelsLive || st == null -> "Sensor —"
                !st.sensorOnline -> "Sensor offline"
                sensorOk -> "Sensor OK" + (st.sensorRssi?.let { " · $it dBm" } ?: "")
                else -> "Sensor · ${st.sensorState.label}"
            },
            if (sensorOk) good else if (state.levelsLive) bad else neutral
        )
        if (state.deviceOnline && state.rssi != null) {
            StatusChip(Icons.Rounded.SignalCellularAlt, "Controller ${state.rssi} dBm", neutral)
        }
    }
}

private fun rateText(state: UiState): String {
    if (!state.levelsLive) return "–"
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
    if (state.deviceOnline && dist != null && dist < st.startCm) {
        return "Auto start at ${st.startCm.roundToInt()} cm"
    }
    return "—"
}

/** Always at the bottom of Home, under the thumb: what the pump is doing, the power button, Auto / Manual. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PumpDock(state: UiState, vm: MainViewModel) {
    val st = state.status
    val c = MaterialTheme.colorScheme
    val amber = Color(0xFFF59E0B)
    val pressing = state.busy || (state.deviceOnline && st?.busy == true)
    val tickNow = rememberNow(250L)          // counted down on the phone between polls, so it ticks every second

    val (line, lineColor) = when {
        state.roofOnline -> "The ground controller is off. Levels only." to c.onSurfaceVariant
        !state.deviceOnline || st == null -> "Waiting for the controller" to c.onSurfaceVariant
        pressing -> "Pressing the switch…" to amber
        st.forced -> "Forced run, stops in ${secondsText(state.forcedTick?.left(tickNow) ?: st.forcedLeftS)}" to c.error
        st.scheduleLeftS > 0 -> "Schedule, stops in ${secondsText(state.scheduleTick?.left(tickNow) ?: st.scheduleLeftS)}" to c.primary
        st.pending.isNotBlank() -> {
            val tick = state.pendingTick
            val prefix = state.pendingPrefix
            (if (tick != null && prefix != null) "$prefix${tick.left(tickNow).coerceAtLeast(1)} s" else st.pending) to amber
        }
        st.pumpOn -> "${formatDuration((st.runningS / 60).toInt()).replace("now", "Just started")} · ${st.reason}" to c.onSurfaceVariant
        st.quietNow && state.autoMode -> (state.config?.let { "Quiet hours until ${formatMinute(it.quietEnd)}" } ?: "Quiet hours") to c.secondary
        state.autoMode -> "Starts at ${st.startCm.roundToInt()} cm, stops at ${st.stopCm.roundToInt()} cm" to c.onSurfaceVariant
        else -> "Runs only when you start it, stops at ${st.stopCm.roundToInt()} cm" to c.onSurfaceVariant
    }

    Surface(color = c.surfaceContainerHigh, shadowElevation = 10.dp, shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    when { !state.deviceOnline -> "Pump not available"; state.pumpOn -> "Pump is ON"; else -> "Pump is OFF" },
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                    color = when { !state.deviceOnline -> c.onSurfaceVariant; state.pumpOn -> c.primary; else -> c.onSurface }
                )
                Text(line, style = MaterialTheme.typography.bodySmall, color = lineColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(end = 6.dp)) {
                    SegmentedButton(
                        selected = state.autoMode, onClick = { vm.setAutoMode(true) }, enabled = state.deviceOnline,
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                    ) { Text("Auto") }
                    SegmentedButton(
                        selected = !state.autoMode, onClick = { vm.setAutoMode(false) }, enabled = state.deviceOnline,
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                    ) { Text("Manual") }
                }
            }
            PumpButton(on = state.deviceOnline && state.pumpOn, enabled = state.deviceOnline, busy = pressing, diameter = 82.dp) { vm.onPumpButton() }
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
    Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Up next", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
