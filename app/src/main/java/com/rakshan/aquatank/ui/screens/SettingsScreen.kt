package com.rakshan.aquatank.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material.icons.rounded.Water
import androidx.compose.material3.Surface
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import com.rakshan.aquatank.data.Tank2Config
import com.rakshan.aquatank.ui.components.ExpandCard
import com.rakshan.aquatank.ui.components.GroupTitle
import com.rakshan.aquatank.ui.components.HelpText
import com.rakshan.aquatank.ui.components.litresText
import java.util.Locale
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.Connector
import com.rakshan.aquatank.data.ControllerConfig
import com.rakshan.aquatank.data.Ipv4
import com.rakshan.aquatank.data.Route
import com.rakshan.aquatank.data.ThemeMode
import com.rakshan.aquatank.data.levelPctFor
import com.rakshan.aquatank.ui.components.ScreenTitle
import com.rakshan.aquatank.ui.components.SwitchRow
import kotlin.math.roundToInt

/** One editable number on the controller. */
private class NumField(
    val key: String,
    val label: String,
    val unit: String,
    val decimals: Boolean,
    val get: (ControllerConfig) -> Number,
)

private val levelFields = listOf(
    NumField("emptyCm", "Empty tank (sensor → bottom)", "cm", true) { it.emptyCm },
    NumField("fullCm", "Full tank", "cm", true) { it.fullCm },
    NumField("startCm", "Auto start when water drops to", "cm", true) { it.startCm },
    NumField("stopCm", "Auto stop when water rises to", "cm", true) { it.stopCm },
    NumField("nearCm", "\"Nearly full\" warning band", "cm", true) { it.nearCm },
)
private val glitchFields = listOf(
    NumField("startConfirmS", "Low reading must hold for", "s", false) { it.startConfirmS },
    NumField("stopConfirmS", "Full reading must hold for", "s", false) { it.stopConfirmS },
)
private val safetyFields = listOf(
    NumField("maxRunMin", "Longest single run", "min", false) { it.maxRunMin },
    NumField("noRiseCm", "Stop if level rises less than", "cm", true) { it.noRiseCm },
    NumField("noRiseMin", "…within", "min", false) { it.noRiseMin },
    NumField("sensorTimeoutS", "Stop if sensor is silent for", "s", false) { it.sensorTimeoutS },
    NumField("overrideMaxMin", "Longest forced run when full", "min", false) { it.overrideMaxMin },
)
private val servoFields = listOf(
    NumField("restAngle", "Rest angle", "°", false) { it.restAngle },
    NumField("pressOnAngle", "ON servo press angle", "°", false) { it.pressOnAngle },
    NumField("pressOffAngle", "OFF servo press angle", "°", false) { it.pressOffAngle },
    NumField("pressHoldMs", "Hold the button for", "ms", false) { it.pressHoldMs },
)
private val allFields = levelFields + glitchFields + safetyFields + servoFields

private fun fmt(n: Number, decimals: Boolean): String =
    if (decimals) n.toFloat().let { if (it % 1f == 0f) it.toInt().toString() else it.toString() } else n.toInt().toString()

/** What is typed into the pump settings but not saved yet. */
@Stable
private class PumpDraft(private val base: ControllerConfig) {
    val text = mutableStateMapOf<String, String>().apply { allFields.forEach { put(it.key, fmt(it.get(base), it.decimals)) } }
    var buzzer by mutableStateOf(base.buzzerEnabled)
    // firmware 1.4+: the other pipe / hand-start rule (null on older controllers: hidden)
    val hasOtherPipe = base.otherPipeMaxPct != null
    var handDetect by mutableStateOf(base.handDetect ?: true)
    var otherPct by mutableStateOf(base.otherPipeMaxPct?.toString() ?: "93")

    /** The config to send, or null + what is wrong with the text boxes. */
    fun build(autoEnabled: Boolean): Pair<ControllerConfig?, String?> {
        fun f(k: String): Float? = text[k]?.trim()?.replace(',', '.')?.toFloatOrNull()
        fun i(k: String): Int? = text[k]?.trim()?.toIntOrNull()
        allFields.forEach { fld ->
            val ok = if (fld.decimals) f(fld.key) != null else i(fld.key) != null
            if (!ok) return null to "\"${fld.label}\" must be a number"
        }
        val other = otherPct.trim().toIntOrNull()
        if (hasOtherPipe && other == null) return null to "\"Other pipe fills up to\" must be a number"
        val c = base.copy(
            emptyCm = f("emptyCm")!!, fullCm = f("fullCm")!!, startCm = f("startCm")!!, stopCm = f("stopCm")!!,
            nearCm = f("nearCm")!!, startConfirmS = i("startConfirmS")!!, stopConfirmS = i("stopConfirmS")!!,
            maxRunMin = i("maxRunMin")!!, noRiseCm = f("noRiseCm")!!, noRiseMin = i("noRiseMin")!!,
            sensorTimeoutS = i("sensorTimeoutS")!!, overrideMaxMin = i("overrideMaxMin")!!,
            restAngle = i("restAngle")!!, pressOnAngle = i("pressOnAngle")!!, pressOffAngle = i("pressOffAngle")!!,
            pressHoldMs = i("pressHoldMs")!!, autoEnabled = autoEnabled, buzzerEnabled = buzzer,
        )
        return (if (hasOtherPipe) c.copy(handDetect = handDetect, otherPipeMaxPct = other) else c) to null
    }

    fun changed(c: ControllerConfig?, autoEnabled: Boolean) = c == null || c != base.copy(autoEnabled = autoEnabled)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, vm: MainViewModel, open: String, onOpen: (String) -> Unit) {
    val s = state.settings
    var ip by remember(s.deviceIp) { mutableStateOf(s.deviceIp) }
    var confirmReset by remember { mutableStateOf(false) }
    fun toggle(key: String) = onOpen(if (open == key) "" else key)

    // Tank 2 is saved on its own, so the pump draft neither contains it nor resets when it changes.
    val pumpBase = state.config?.copy(tank2 = null)
    val draft = remember(pumpBase) { pumpBase?.let { PumpDraft(it) } }
    val built = draft?.build(state.autoMode)

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ScreenTitle("Settings")

            ExpandCard(
                Icons.Rounded.Router, "Connection",
                when {
                    s.demoMode -> "Demo mode"
                    !s.configured -> "Not set up"
                    state.deviceOnline -> "Connected, ${state.via ?: s.deviceIp}"
                    state.roofOnline -> "Roof board only, ${state.via ?: ""}"
                    else -> "Offline"
                },
                open == "connection", { toggle("connection") }
            ) {
                SwitchRow("Demo mode", "Simulated tank — no hardware needed", s.demoMode) { v ->
                    vm.updateSettings { it.copy(demoMode = v) }
                }
                Button(
                    onClick = { vm.findController() },
                    enabled = !state.scanning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Search, null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            !state.scanning -> "Find controller automatically"
                            state.net.wifiSubnets.isNotEmpty() -> "Searching your Wi-Fi… ${state.scanProgress}%"
                            else -> "Searching through ${state.net.vpnName}… ${state.scanProgress}%"
                        }
                    )
                }
                if (state.scanning) LinearProgressIndicator(progress = { state.scanProgress / 100f }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it.trim() },
                    label = { Text("Controller address") },
                    placeholder = { Text("192.168.1.200") },
                    isError = ip.isNotBlank() && !isPlausibleAddress(ip),
                    supportingText = if (ip.isNotBlank() && !isPlausibleAddress(ip)) {
                        { Text("Enter an IP address like 192.168.1.200") }
                    } else null,
                    singleLine = true,
                    enabled = !s.demoMode,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { vm.testConnection(ip) },
                        enabled = !state.testing && ip.isNotBlank() && isPlausibleAddress(ip) && !s.demoMode
                    ) {
                        Text(if (state.testing) "Testing…" else "Test")
                    }
                    Button(
                        onClick = { vm.updateSettings { it.copy(deviceIp = Ipv4.host(ip).ifBlank { ip }) } },
                        enabled = ip.isNotBlank() && isPlausibleAddress(ip) && ip != s.deviceIp
                    ) { Text("Save address") }
                }
                state.testResult?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (it.startsWith("✓")) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error
                    )
                }
                if (!s.demoMode) {
                    val net = state.net
                    val now = when {
                        state.levelsLive && state.via == Connector.HOTSPOT -> "Connected to the roof board's own hotspot."
                        state.levelsLive && state.via == Connector.HOME_WIFI -> "Connected directly over the home Wi-Fi."
                        state.levelsLive && state.via == Connector.INTERNET -> "Connected over the internet through ${s.pairing?.host ?: "your server"}."
                        state.levelsLive && state.via != null -> "Connected from outside through ${state.via}."
                        !net.connected -> "This phone has no network right now."
                        state.route == Route.HOME_WIFI -> "On the home Wi-Fi, but the controller isn't answering."
                        net.vpn -> "${net.vpnName} is on, but the controller can't be reached through it."
                        s.pairing != null -> "Away from home, and the internet server can't reach the boards."
                        else -> "Away from home and Tailscale is off."
                    }
                    Text(now, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
                InternetAccess(state, vm)
                GroupTitle("Tailscale")
                HelpText(
                    "Works too, with nothing to switch: at home the app goes straight over Wi-Fi, away it uses Tailscale if it is on, " +
                        "then your server. A Tailscale device that stays on at home must share ${homeRangeOf(s.deviceIp)} as a subnet " +
                        "route, approved in the Tailscale admin console. An exit node alone isn't enough."
                )
                if (s.hotspotSsid.isNotBlank()) {
                    GroupTitle("Roof hotspot")
                    HelpText(
                        "When the home Wi-Fi is off, the roof board opens its own network so you can still read both levels nearby. " +
                            "The Home screen offers to connect. By hand: ${s.hotspotSsid}, password ${s.hotspotPass}"
                    )
                }
                HelpText("Keep the controller's IP reserved in the router so it never changes.")
            }

            ExpandCard(
                Icons.Rounded.WaterDrop, s.tank1Name, "Main tank, ${litresText(s.tankLiters.toFloat())}",
                open == "tank1", { toggle("tank1") }
            ) {
                SavedText("Name", s.tank1Name, { it.take(18) }) { v -> vm.updateSettings { it.copy(tank1Name = v.trim()) } }
                SavedText("Capacity", s.tankLiters.toString(), { v -> v.filter(Char::isDigit).take(6) }, "L", KeyboardType.Number, { (it.toIntOrNull() ?: 0) > 0 }) { v ->
                    v.toIntOrNull()?.let { l -> vm.updateSettings { it.copy(tankLiters = l) } }
                }
                if (draft == null) NotLoaded(state, vm) else {
                    GroupTitle("Levels")
                    HelpText("Measured from the sensor down to the water, so a bigger number means less water.")
                    levelFields.forEach { NumberBox(it, draft.text) }
                    built?.first?.let { d ->
                        if (d.emptyCm > d.fullCm) HelpText(
                            "Auto start at ${levelPctFor(d.startCm, d.emptyCm, d.fullCm).roundToInt()}% full, " +
                                "auto stop at ${levelPctFor(d.stopCm, d.emptyCm, d.fullCm).roundToInt()}% full."
                        )
                    }
                    state.status?.distCm?.let { HelpText("The sensor reads ${"%.1f".format(Locale.US, it)} cm right now.") }
                }
            }

            Tank2Settings(state, vm, open == "tank2") { toggle("tank2") }

            ExpandCard(
                Icons.Rounded.PowerSettingsNew, "Pump and safety", "Run limits, false readings, other pipe",
                open == "pump", { toggle("pump") }
            ) {
                if (draft == null) NotLoaded(state, vm) else {
                    GroupTitle("Safety stops")
                    HelpText("Watch one fill and note how many cm per minute the level rises, then set these to match your pump.")
                    safetyFields.forEach { NumberBox(it, draft.text) }
                    GroupTitle("False readings")
                    HelpText("A reading has to stay past a limit this long before the pump is switched.")
                    glitchFields.forEach { NumberBox(it, draft.text) }
                    if (draft.hasOtherPipe) {
                        GroupTitle("Other pipe and hand start")
                        HelpText(
                            "With the pump OFF, a rise up to this level is water from the other pipe. If it keeps rising past it, " +
                                "someone started the pump by hand: the controller tracks it as ON and stops it at full."
                        )
                        SwitchRow("Detect a hand-started pump", null, draft.handDetect) { draft.handDetect = it }
                        OutlinedTextField(
                            value = draft.otherPct,
                            onValueChange = { v -> draft.otherPct = v.filter { it.isDigit() }.take(2) },
                            label = { Text("Other pipe fills up to") },
                            suffix = { Text("%") },
                            singleLine = true,
                            isError = (draft.otherPct.toIntOrNull() ?: 0) !in 50..99,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                GroupTitle("Pump state is wrong?")
                HelpText("If someone used the switch by hand, correct it here. Nothing is pressed.")
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { vm.assumePump(true) }, enabled = state.deviceOnline, modifier = Modifier.weight(1f)) { Text("It's ON") }
                    OutlinedButton(onClick = { vm.assumePump(false) }, enabled = state.deviceOnline, modifier = Modifier.weight(1f)) { Text("It's OFF") }
                }
            }

            ExpandCard(
                Icons.Rounded.TouchApp, "Servos and buzzer", "Press angles, sounds, test press",
                open == "servos", { toggle("servos") }
            ) {
                if (draft == null) NotLoaded(state, vm) else {
                    servoFields.forEach { NumberBox(it, draft.text) }
                    SwitchRow("Buzzer", "Sounds when the pump switches and during alarms", draft.buzzer) { draft.buzzer = it }
                    OutlinedButton(onClick = { vm.testOffPress() }, enabled = state.deviceOnline, modifier = Modifier.fillMaxWidth()) {
                        Text("Test: press the OFF button")
                    }
                    HelpText("Save new angles first, then test. Pressing OFF is always safe.")
                }
            }

            ExpandCard(
                Icons.Rounded.Notifications, "Notifications", if (s.alertsEnabled) "On" else "Off",
                open == "alerts", { toggle("alerts") }
            ) {
                SwitchRow("Notifications", "Pump started or stopped, low water, alarms, sensor problems", s.alertsEnabled) { v ->
                    vm.updateSettings { it.copy(alertsEnabled = v) }
                }
                SwitchRow("${s.tank2Name} running low", "At the level set under ${s.tank2Name}", s.tank2LowAlerts, s.alertsEnabled) { v ->
                    vm.updateSettings { it.copy(tank2LowAlerts = v) }
                }
                SwitchRow("${s.tank2Name} is full", null, s.tank2FullAlerts, s.alertsEnabled) { v ->
                    vm.updateSettings { it.copy(tank2FullAlerts = v) }
                }
                SwitchRow(
                    "Check when the app is closed",
                    "About every 15 minutes, from wherever you are. Android may delay it to save battery.",
                    s.backgroundCheck, s.alertsEnabled
                ) { v -> vm.updateSettings { it.copy(backgroundCheck = v) } }
            }

            ExpandCard(
                Icons.Rounded.Palette, "Appearance",
                when (s.theme) { ThemeMode.SYSTEM -> "Same as the phone"; ThemeMode.LIGHT -> "Light"; ThemeMode.DARK -> "Dark" },
                open == "look", { toggle("look") }
            ) {
                val options = listOf(ThemeMode.SYSTEM to "System", ThemeMode.LIGHT to "Light", ThemeMode.DARK to "Dark")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    options.forEachIndexed { i, (mode, label) ->
                        SegmentedButton(
                            selected = s.theme == mode,
                            onClick = { vm.updateSettings { it.copy(theme = mode) } },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = options.size)
                        ) { Text(label) }
                    }
                }
            }

            ExpandCard(Icons.Rounded.Info, "About", "AquaTank 2.1", open == "about", { toggle("about") }) {
                Text("AquaTank 2.0", style = MaterialTheme.typography.bodyLarge)
                HelpText(
                    "Controller firmware: " + (state.status?.firmware?.ifBlank { null } ?: "unknown") +
                        ". Internet access and levels with the ground controller off need firmware 2.1 on both ESP32s."
                )
                OutlinedButton(onClick = { confirmReset = true }, enabled = state.deviceOnline, modifier = Modifier.fillMaxWidth()) {
                    Text("Reset controller settings", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        if (draft != null && built != null && draft.changed(built.first, state.autoMode)) {
            val cfg = built.first
            val problem = built.second ?: cfg?.validate() ?: state.configError
            SaveBar(problem, state.savingConfig, cfg != null && cfg.validate() == null) { cfg?.let { vm.saveConfig(it) } }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset controller settings?") },
            text = { Text("${s.tank1Name} levels, safety limits, servo angles, quiet hours and schedules go back to the defaults. ${s.tank2Name} keeps its setup.") },
            confirmButton = { TextButton(onClick = { confirmReset = false; vm.resetConfig() }) { Text("Reset") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } }
        )
    }
}

/** Slides in under the list while there are unsaved pump settings, wherever they were typed. */
@Composable
private fun SaveBar(problem: String?, saving: Boolean, canSave: Boolean, onSave: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 10.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                problem ?: "Unsaved changes",
                color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)
            )
            Button(onClick = onSave, enabled = canSave && !saving) {
                if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.Save, null)
                Spacer(Modifier.width(8.dp))
                Text("Save")
            }
        }
    }
}

@Composable
private fun NotLoaded(state: UiState, vm: MainViewModel) {
    HelpText(
        when {
            state.configLoading -> "Loading settings from the controller…"
            state.roofOnline -> "The ground controller is off. Switch it on to change these."
            !state.deviceOnline -> "Connect to the controller to change these."
            else -> state.configError ?: "Settings not loaded yet."
        }
    )
    if (state.deviceOnline && !state.configLoading) OutlinedButton(onClick = { vm.loadConfig() }) { Text("Load settings") }
}

/** A phone-side text setting with its own Save button. */
@Composable
private fun SavedText(
    label: String, saved: String, clean: (String) -> String, unit: String? = null,
    keyboard: KeyboardType = KeyboardType.Text, valid: (String) -> Boolean = { it.isNotBlank() }, onSave: (String) -> Unit,
) {
    var v by remember(saved) { mutableStateOf(saved) }
    OutlinedTextField(
        value = v,
        onValueChange = { v = clean(it) },
        label = { Text(label) },
        suffix = if (unit != null) { { Text(unit) } } else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        trailingIcon = if (v != saved) { { TextButton(onClick = { onSave(v) }, enabled = valid(v)) { Text("Save") } } } else null,
        modifier = Modifier.fillMaxWidth()
    )
}

private fun num(v: Float): String = fmt((v * 10).roundToInt() / 10f, true)
private fun parse(v: String): Float? = v.trim().replace(',', '.').toFloatOrNull()

/**
 * Tank 2's size. Depth and "empty distance" describe the same thing (empty = full distance + depth),
 * so typing one works out the other. Nothing here can switch a pump.
 */
@Composable
private fun Tank2Settings(state: UiState, vm: MainViewModel, open: Boolean, onToggle: () -> Unit) {
    val s = state.settings
    val saved = state.config?.tank2
    val live = state.status?.tank2?.distCm
    ExpandCard(
        Icons.Rounded.Water, s.tank2Name,
        when {
            saved == null && state.config != null -> "Needs firmware 2.0"
            saved == null -> state.tank2Config?.let { "Level only, ${litresText(it.capacityL)}" } ?: "Not loaded yet"
            !saved.enabled -> "Not set up"
            else -> "Level only, ${litresText(saved.capacityL)}"
        },
        open, onToggle
    ) {
        SavedText("Name", s.tank2Name, { it.take(18) }) { v -> vm.updateSettings { it.copy(tank2Name = v.trim()) } }
        when {
            saved != null -> Tank2Form(saved, live, state, vm)
            state.config == null -> NotLoaded(state, vm)
            else -> HelpText("This controller has older firmware. Upload firmware 2.0 to both ESP32s to add a second tank.")
        }
    }
}

@Composable
private fun Tank2Form(saved: Tank2Config, live: Float?, state: UiState, vm: MainViewModel) {
    val s = state.settings
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var on by remember(saved) { mutableStateOf(saved.enabled) }
        var dia by remember(saved) { mutableStateOf(num(saved.diaCm)) }
        var depth by remember(saved) { mutableStateOf(num(saved.depthCm)) }
        var full by remember(saved) { mutableStateOf(num(saved.fullCm)) }
        var empty by remember(saved) { mutableStateOf(num(saved.emptyCm)) }
        var low by remember(saved) { mutableStateOf(saved.lowPct.toString()) }

        fun depthFromDistances() {
            val e = parse(empty); val f = parse(full)
            if (e != null && f != null && e > f) depth = num(e - f)
        }

        SwitchRow("Show this tank", "Level, graphs and alerts. It never controls a pump.", on) { on = it }

        GroupTitle("Size")
        CmField("Diameter inside", dia) { dia = it }
        CmField("Water depth when full", depth) { v ->
            depth = v
            val d = parse(v); val f = parse(full)
            if (d != null && f != null) empty = num(f + d)
        }

        GroupTitle("Sensor distances")
        HelpText(
            if (live != null) "The sensor reads ${"%.1f".format(Locale.US, live)} cm right now. With the tank full or empty, tap Use reading to fill it in."
            else "No reading from this sensor yet. You can type the distances and correct them later."
        )
        CmField("Sensor to water when full", full, live?.let { r -> { full = num(r); depthFromDistances() } }) { full = it; depthFromDistances() }
        CmField("Sensor to bottom when empty", empty, live?.let { r -> { empty = num(r); depthFromDistances() } }) { empty = it; depthFromDistances() }

        GroupTitle("Alert")
        OutlinedTextField(
            value = low,
            onValueChange = { v -> low = v.filter { it.isDigit() }.take(2) },
            label = { Text("Tell me when it drops to") },
            suffix = { Text("%") },
            singleLine = true,
            isError = (low.toIntOrNull() ?: 0) !in 1..90,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth()
        )

        val e = parse(empty); val f = parse(full); val d = parse(dia); val l = low.toIntOrNull()
        val draft = if (e != null && f != null && d != null && l != null) Tank2Config(on, e, f, d, l) else null
        val problem = if (draft == null) "Every box needs a number" else draft.validate()
        if (problem != null) {
            Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        } else if (draft != null) {
            HelpText(
                "Holds ${litresText(draft.capacityL)}." +
                    (live?.let { " Right now: ${levelPctFor(it, draft.emptyCm, draft.fullCm).roundToInt()}%." } ?: "")
            )
        }
        Button(
            onClick = { draft?.let { vm.saveTank2(it) } },
            enabled = draft != null && problem == null && draft != saved && state.deviceOnline && !state.savingConfig,
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (state.savingConfig) "Saving…" else "Save ${s.tank2Name}") }
    }
}

@Composable
private fun CmField(label: String, value: String, onUseReading: (() -> Unit)? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter { it.isDigit() || it == '.' || it == ',' }.take(6)) },
        label = { Text(label) },
        suffix = { Text("cm") },
        singleLine = true,
        isError = parse(value) == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        trailingIcon = if (onUseReading != null) { { TextButton(onClick = onUseReading) { Text("Use reading") } } } else null,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun NumberBox(field: NumField, text: MutableMap<String, String>) {
    val value = text[field.key] ?: ""
    val bad = (if (field.decimals) value.replace(',', '.').toFloatOrNull() else value.toIntOrNull()) == null
    OutlinedTextField(
        value = value,
        onValueChange = { v -> text[field.key] = v.filter { it.isDigit() || (field.decimals && (it == '.' || it == ',')) }.take(6) },
        label = { Text(field.label) },
        suffix = { Text(field.unit) },
        singleLine = true,
        isError = bad,
        keyboardOptions = KeyboardOptions(keyboardType = if (field.decimals) KeyboardType.Decimal else KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
}

/** An IPv4 address, optionally with http:// or a port. */
/** Pairing with the person's own server, so the app works from anywhere without Tailscale. */
@Composable
private fun InternetAccess(state: UiState, vm: MainViewModel) {
    val pairing = state.settings.pairing
    val clipboard = LocalClipboardManager.current
    var code by remember { mutableStateOf("") }
    var confirmOff by remember { mutableStateOf(false) }
    GroupTitle("Internet access")
    if (pairing == null) {
        HelpText("Reach the tanks from anywhere through your own server. Install it on your VM (server folder of the project) and paste the pairing code it prints.")
        OutlinedTextField(
            value = code, onValueChange = { code = it.trim() }, label = { Text("Pairing code") },
            placeholder = { Text("https://address/#key") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = { vm.pair(code) }, enabled = code.isNotBlank() && !state.pairing, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.pairing) "Connecting…" else "Turn on internet access")
        }
    } else {
        HelpText(
            "On, through ${pairing.host}." + when {
                state.status?.cloud?.badKey == true -> " The server refuses this board's key. Tap Send to boards again at home."
                state.levelsLive && state.status?.cloud?.on == false -> " This board has no key yet. Open the app at home while it is on."
                state.levelsLive && state.status?.cloud == null -> " The controller needs firmware 2.1 for this."
                else -> ""
            }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { vm.pair(pairing.code) }, enabled = !state.pairing) { Text(if (state.pairing) "Working…" else "Send to boards again") }
            OutlinedButton(onClick = { confirmOff = true }, enabled = !state.pairing) { Text("Turn off") }
        }
        TextButton(onClick = { clipboard.setText(AnnotatedString(pairing.code)) }) { Text("Copy the code for another phone") }
        HelpText("Anyone with this code can run your pump. Give it only to family.")
    }
    state.pairResult?.let {
        Text(
            it, style = MaterialTheme.typography.bodyMedium,
            color = if (it.startsWith("✓")) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error
        )
    }
    if (confirmOff) AlertDialog(
        onDismissRequest = { confirmOff = false },
        title = { Text("Turn off internet access?") },
        text = { Text("The app then works only on the home Wi-Fi and through Tailscale. You need the pairing code to turn it on again.") },
        confirmButton = { TextButton(onClick = { confirmOff = false; vm.unpair() }) { Text("Turn off") } },
        dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("Cancel") } }
    )
}

private fun isPlausibleAddress(text: String): Boolean = Ipv4.isValid(text)

private fun homeRangeOf(ip: String): String =
    if (Ipv4.isValid(ip)) Ipv4.host(ip).substringBeforeLast('.') + ".0/24" else "your home network (e.g. 192.168.1.0/24)"
