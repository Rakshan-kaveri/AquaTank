package com.rakshan.aquatank.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.ControllerConfig
import com.rakshan.aquatank.data.Ipv4
import com.rakshan.aquatank.data.Route
import com.rakshan.aquatank.data.ThemeMode
import com.rakshan.aquatank.data.levelPctFor
import com.rakshan.aquatank.ui.components.ScreenTitle
import com.rakshan.aquatank.ui.components.SettingsCard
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

/** Builds a config from the text boxes. Returns null + the bad field's label if something isn't a number. */
private fun buildConfig(base: ControllerConfig, text: Map<String, String>, autoEnabled: Boolean, buzzer: Boolean): Pair<ControllerConfig?, String?> {
    fun f(k: String): Float? = text[k]?.trim()?.replace(',', '.')?.toFloatOrNull()
    fun i(k: String): Int? = text[k]?.trim()?.toIntOrNull()
    allFields.forEach { fld ->
        val ok = if (fld.decimals) f(fld.key) != null else i(fld.key) != null
        if (!ok) return null to "\"${fld.label}\" must be a number"
    }
    return base.copy(
        emptyCm = f("emptyCm")!!, fullCm = f("fullCm")!!, startCm = f("startCm")!!, stopCm = f("stopCm")!!,
        nearCm = f("nearCm")!!, startConfirmS = i("startConfirmS")!!, stopConfirmS = i("stopConfirmS")!!,
        maxRunMin = i("maxRunMin")!!, noRiseCm = f("noRiseCm")!!, noRiseMin = i("noRiseMin")!!,
        sensorTimeoutS = i("sensorTimeoutS")!!, overrideMaxMin = i("overrideMaxMin")!!,
        restAngle = i("restAngle")!!, pressOnAngle = i("pressOnAngle")!!, pressOffAngle = i("pressOffAngle")!!,
        pressHoldMs = i("pressHoldMs")!!, autoEnabled = autoEnabled, buzzerEnabled = buzzer,
    ) to null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, vm: MainViewModel) {
    val s = state.settings
    var ip by remember(s.deviceIp) { mutableStateOf(s.deviceIp) }
    var liters by remember(s.tankLiters) { mutableStateOf(s.tankLiters.toString()) }
    var confirmReset by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ScreenTitle("Settings")

        SettingsCard("Appearance") {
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

        SettingsCard("Connection") {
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
                    state.deviceOnline && state.via == "Home Wi-Fi" -> "Connected directly over the home Wi-Fi."
                    state.deviceOnline && state.via != null -> "Connected from outside through ${state.via}."
                    !net.connected -> "This phone has no network right now."
                    state.route == Route.HOME_WIFI -> "On the home Wi-Fi, but the controller isn't answering."
                    net.vpn -> "${net.vpnName} is on, but the controller can't be reached through it."
                    else -> "Away from home and Tailscale is off."
                }
                Text(now, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            }
            Text(
                "At home the app talks to the controller over Wi-Fi. Away from home it goes through Tailscale " +
                    "automatically — no setting to switch. For that, a Tailscale device at home (PC, old phone or " +
                    "Raspberry Pi that stays on) must share the home network: turn on its subnet router for " +
                    "${homeRangeOf(s.deviceIp)}, approve the route in the Tailscale admin console, and keep " +
                    "\"Use Tailscale subnets\" on in this phone's Tailscale app. An exit node alone isn't enough: it only " +
                    "carries internet traffic. Keep the controller's IP reserved in the router so it never changes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SettingsCard("Tank (shown in the app)") {
            OutlinedTextField(
                value = liters,
                onValueChange = { liters = it.filter(Char::isDigit).take(6) },
                label = { Text("Tank capacity (litres)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                trailingIcon = {
                    TextButton(
                        onClick = {
                            liters.toIntOrNull()?.takeIf { it > 0 }?.let { v -> vm.updateSettings { it.copy(tankLiters = v) } }
                        },
                        enabled = liters.toIntOrNull() != s.tankLiters
                    ) { Text("Save") }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        ControllerSettings(state, vm)

        SettingsCard("Pump state correction") {
            Text(
                "If someone used the starter switch by hand and the app shows the wrong state, fix it here. Nothing is pressed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { vm.assumePump(true) }, enabled = state.deviceOnline, modifier = Modifier.weight(1f)) {
                    Text("It's ON")
                }
                OutlinedButton(onClick = { vm.assumePump(false) }, enabled = state.deviceOnline, modifier = Modifier.weight(1f)) {
                    Text("It's OFF")
                }
            }
        }

        SettingsCard("Notifications") {
            SwitchRow("Tank alerts", "Pump started/stopped, tank low, sensor offline, alarms", s.alertsEnabled) { v ->
                vm.updateSettings { it.copy(alertsEnabled = v) }
            }
        }

        SettingsCard("Controller") {
            OutlinedButton(
                onClick = { confirmReset = true },
                enabled = state.deviceOnline,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Reset controller settings to defaults", color = MaterialTheme.colorScheme.error) }
        }

        SettingsCard("About") {
            Text("AquaTank 1.0", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Works with pump_controller_ground.ino (ground floor) and tank_sensor_3rd_floor.ino (3rd floor).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "GET  /api/status   POST /api/pump/start|stop\nGET|POST /api/settings   GET /api/log",
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            )
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Reset controller settings?") },
            text = { Text("Tank levels, safety limits, servo angles, quiet hours and schedules go back to the defaults.") },
            confirmButton = { TextButton(onClick = { confirmReset = false; vm.resetConfig() }) { Text("Reset") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ControllerSettings(state: UiState, vm: MainViewModel) {
    val config = state.config
    if (config == null) {
        SettingsCard("Pump controller") {
            Text(
                when {
                    state.configLoading -> "Loading settings from the controller…"
                    !state.deviceOnline -> "Connect to the controller to change tank levels, safety limits and servo angles."
                    else -> state.configError ?: "Settings not loaded yet."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (state.deviceOnline && !state.configLoading) {
                OutlinedButton(onClick = { vm.loadConfig() }) { Text("Load settings") }
            }
        }
        return
    }

    // Text boxes start from the controller's values and reset whenever new values arrive.
    val text = remember(config) {
        mutableStateMapOf<String, String>().apply { allFields.forEach { put(it.key, fmt(it.get(config), it.decimals)) } }
    }
    var buzzer by remember(config) { mutableStateOf(config.buzzerEnabled) }
    // firmware 1.4+: the other pipe / hand-start rule (null on older controllers: section hidden)
    val hasOtherPipe = config.otherPipeMaxPct != null
    var handDetect by remember(config) { mutableStateOf(config.handDetect ?: true) }
    var otherPct by remember(config) { mutableStateOf(config.otherPipeMaxPct?.toString() ?: "93") }
    val otherParsed = otherPct.trim().toIntOrNull()
    val (draft0, parseError0) = buildConfig(config, text, state.autoMode, buzzer)
    val draft = draft0?.let { d ->
        when {
            !hasOtherPipe -> d
            otherParsed == null -> null
            else -> d.copy(handDetect = handDetect, otherPipeMaxPct = otherParsed)
        }
    }
    val parseError = parseError0 ?: if (hasOtherPipe && otherParsed == null) "\"Other pipe fills up to\" must be a number" else null
    val changed = draft != null && draft != config.copy(autoEnabled = state.autoMode)

    SettingsCard("Tank levels (from the sensor, in cm)") {
        Text(
            "Distances are measured from the sensor down to the water, so a bigger number means less water.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        levelFields.forEach { NumberBox(it, text) }
        draft?.let { d ->
            if (d.emptyCm > d.fullCm) {
                Text(
                    "Auto start at ${levelPctFor(d.startCm, d.emptyCm, d.fullCm).roundToInt()}% full · " +
                        "auto stop at ${levelPctFor(d.stopCm, d.emptyCm, d.fullCm).roundToInt()}% full",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        state.status?.distCm?.let {
            Text(
                "Sensor reads ${"%.1f".format(it)} cm right now.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    SettingsCard("Glitch protection") {
        Text(
            "The reading has to stay past a limit this long before the pump is switched, so a wrong reading can't start or stop it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        glitchFields.forEach { NumberBox(it, text) }
    }

    SettingsCard("Safety") {
        Text(
            "Watch the first fill and note how many cm per minute the level rises, then set these to match your pump.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        safetyFields.forEach { NumberBox(it, text) }
    }

    if (hasOtherPipe) {
        SettingsCard("Other pipe & hand start") {
            Text(
                "Water can also come in from another pipe without the pump. While the pump is OFF, a rise up to the level " +
                    "below is the other pipe. If the water keeps rising past it, someone started the pump by hand: the " +
                    "controller then treats the pump as ON and stops it at full. Above full the overflow guard still presses OFF.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SwitchRow("Detect hand-started pump", "Only when the water rises past the other-pipe level", handDetect) { handDetect = it }
            OutlinedTextField(
                value = otherPct,
                onValueChange = { v -> otherPct = v.filter { it.isDigit() }.take(2) },
                label = { Text("Other pipe fills up to") },
                suffix = { Text("%") },
                singleLine = true,
                isError = otherParsed == null || otherParsed !in 50..99,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    SettingsCard("Servos & buzzer") {
        servoFields.forEach { NumberBox(it, text) }
        SwitchRow("Buzzer", "Plays a sound when the pump turns ON or OFF, and during alarms", buzzer) { buzzer = it }
        OutlinedButton(onClick = { vm.testOffPress() }, enabled = state.deviceOnline, modifier = Modifier.fillMaxWidth()) {
            Text("Test: press the OFF button")
        }
        Text(
            "Save new angles first, then test. Pressing OFF is always safe.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    val shownError = parseError ?: draft?.validate() ?: state.configError
    shownError?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    Button(
        onClick = { draft?.let { vm.saveConfig(it) } },
        enabled = draft != null && changed && !state.savingConfig && draft.validate() == null,
        modifier = Modifier.fillMaxWidth()
    ) {
        if (state.savingConfig) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Icon(Icons.Rounded.Save, null)
        }
        Spacer(Modifier.width(8.dp))
        Text(if (changed) "Save to controller" else "No changes")
    }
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
private fun isPlausibleAddress(text: String): Boolean = Ipv4.isValid(text)

private fun homeRangeOf(ip: String): String =
    if (Ipv4.isValid(ip)) Ipv4.host(ip).substringBeforeLast('.') + ".0/24" else "your home network (e.g. 192.168.1.0/24)"
