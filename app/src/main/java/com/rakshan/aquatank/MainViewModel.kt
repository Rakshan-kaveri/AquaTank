package com.rakshan.aquatank

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rakshan.aquatank.data.AppSettings
import com.rakshan.aquatank.data.ControllerConfig
import com.rakshan.aquatank.data.ControllerLogEntry
import com.rakshan.aquatank.data.DemoPumpDevice
import com.rakshan.aquatank.data.DeviceStatus
import com.rakshan.aquatank.data.Discovery
import com.rakshan.aquatank.data.EventKind
import com.rakshan.aquatank.data.HttpPumpDevice
import com.rakshan.aquatank.data.LevelPoint
import com.rakshan.aquatank.data.LogEvent
import com.rakshan.aquatank.data.PumpDevice
import com.rakshan.aquatank.data.PumpSchedule
import com.rakshan.aquatank.data.Reminder
import com.rakshan.aquatank.data.SensorState
import com.rakshan.aquatank.data.SettingsStore
import com.rakshan.aquatank.data.StartResult
import com.rakshan.aquatank.data.WifiMonitor
import com.rakshan.aquatank.data.levelPctFor
import com.rakshan.aquatank.data.newId
import com.rakshan.aquatank.system.Notifier
import com.rakshan.aquatank.system.ReminderScheduler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicLong

/** The confirmation the controller asked for before starting the pump. */
data class StartPrompt(val kind: String, val message: String, val maxMinutes: Int)

data class UiState(
    val settings: AppSettings = AppSettings(),
    val settingsLoaded: Boolean = false,
    val status: DeviceStatus? = null,
    val deviceOnline: Boolean = false,
    val onWifi: Boolean = false,
    val lastSeenMs: Long = 0L,
    val busy: Boolean = false,
    val history: List<LevelPoint> = emptyList(),
    val events: List<LogEvent> = emptyList(),
    val offlineReason: String? = null,
    val message: String? = null,
    val startPrompt: StartPrompt? = null,
    // controller settings
    val config: ControllerConfig? = null,
    val configLoading: Boolean = false,
    val configError: String? = null,
    val savingConfig: Boolean = false,
    // connection tools
    val testing: Boolean = false,
    val testResult: String? = null,
    val scanning: Boolean = false,
    val scanProgress: Int = 0,
    // controller's own log
    val controllerLog: List<ControllerLogEntry> = emptyList(),
    val logLoading: Boolean = false,
) {
    val hasData: Boolean get() = status?.levelPct != null
    val level: Float get() = status?.levelPct ?: 0f
    val pumpOn: Boolean get() = status?.pumpOn == true
    val autoMode: Boolean get() = status?.autoEnabled ?: (config?.autoEnabled ?: true)
    val sensorOnline: Boolean get() = status?.sensorOnline == true
    val sensorUsable: Boolean get() = status?.usable == true || status?.sensorState == SensorState.CLOSE
    val rssi: Int? get() = status?.rssi
    val uptimeSec: Long? get() = status?.uptimeSec

    /** Auto-start and auto-stop levels as % so the tank drawing and chart can show them. */
    val startPct: Int get() = status?.let { levelPctFor(it.startCm, it.emptyCm, it.fullCm).toInt() } ?: 36
    val stopPct: Int get() = status?.let { levelPctFor(it.stopCm, it.emptyCm, it.fullCm).toInt() } ?: 100

    /** Water is at or past the auto-start distance. */
    val isLow: Boolean get() = status?.let { s -> s.distCm != null && s.distCm >= s.startCm } == true

    /** Water is at or above the full mark. */
    val isFull: Boolean get() = status?.let { s ->
        s.sensorState == SensorState.CLOSE || (s.distCm != null && s.distCm <= s.fullCm)
    } == true
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx: Application get() = getApplication()
    private val store = SettingsStore(app)
    private val demo = DemoPumpDevice()
    @Volatile private var device: PumpDevice = demo
    private val pollLock = Mutex()
    private val eventSeq = AtomicLong(0)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        Notifier.createChannels(app)

        viewModelScope.launch {
            var prev: AppSettings? = null
            store.flow.collect { s ->
                val p = prev
                if (p == null || p.demoMode != s.demoMode || p.deviceIp != s.deviceIp) {
                    device = if (s.demoMode || s.deviceIp.isBlank()) demo else HttpPumpDevice(s.deviceIp)
                    _state.update {
                        it.copy(deviceOnline = false, status = null, history = emptyList(), config = null, controllerLog = emptyList())
                    }
                    if (p != null) {
                        log(
                            if (s.demoMode) "Switched to demo mode" else "Connecting to controller at ${s.deviceIp}",
                            EventKind.INFO
                        )
                    }
                }
                if (p == null || p.reminders != s.reminders) {
                    ReminderScheduler.sync(ctx, p?.reminders ?: emptyList(), s.reminders)
                }
                prev = s
                _state.update { it.copy(settings = s, settingsLoaded = true) }
                if (p == null) refresh()
            }
        }

        viewModelScope.launch {
            WifiMonitor(app).onWifi.collect { w -> _state.update { it.copy(onWifi = w) } }
        }

        viewModelScope.launch {
            while (isActive) {
                delay(POLL_MS)
                refresh()
            }
        }
    }

    // ---------------------------------------------------------------- polling

    private suspend fun refresh() {
        if (!pollLock.tryLock()) return
        try {
            val before = _state.value
            if (!before.settingsLoaded) return
            val s = before.settings
            if (!s.demoMode && s.deviceIp.isBlank()) {
                goOffline("Set up the controller in Settings")
                return
            }
            if (!s.demoMode && !before.onWifi) {
                goOffline("Connect to your home Wi-Fi")
                return
            }
            val st = try {
                device.status()
            } catch (e: Exception) {
                goOffline("Controller not responding")
                return
            }
            onStatus(st, before)
            if (_state.value.config == null && !_state.value.configLoading) loadConfig()
        } finally {
            pollLock.unlock()
        }
    }

    private fun onStatus(st: DeviceStatus, before: UiState) {
        val s = before.settings
        val now = System.currentTimeMillis()
        val old = before.status

        if (!before.deviceOnline) log(if (s.demoMode) "Demo controller online" else "Controller online", EventKind.INFO)

        if (old != null) {
            if (old.pumpOn != st.pumpOn) {
                if (st.pumpOn) {
                    log("Pump turned ON — ${st.reason}", EventKind.PUMP)
                    if (s.alertsEnabled) Notifier.show(ctx, Notifier.CH_ALERTS, "Tank filling", "Pump started (${st.reason}).")
                } else {
                    log("Pump turned OFF — ${st.reason}", EventKind.PUMP)
                    if (s.alertsEnabled) Notifier.show(ctx, Notifier.CH_ALERTS, "Pump stopped", "Reason: ${st.reason}.")
                }
            }
            if (st.alarm != null && st.alarm != old.alarm) {
                alert("Pump alarm", st.alarm)
            }
            val wasLow = old.distCm != null && old.distCm >= old.startCm
            val nowLow = st.distCm != null && st.distCm >= st.startCm
            if (!wasLow && nowLow && s.alertsEnabled) {
                alert("Tank running low", "Water is ${st.distCm?.toInt()} cm below the sensor.")
            }
            if (old.sensorOnline && !st.sensorOnline) {
                log("Tank sensor went offline", EventKind.ERROR)
                if (s.alertsEnabled) Notifier.show(ctx, Notifier.CH_ALERTS, "Tank sensor offline", "The 3rd-floor sensor stopped reporting.")
            }
            if (!old.sensorOnline && st.sensorOnline) log("Tank sensor back online", EventKind.INFO)
        }

        val history = st.levelPct?.let { (before.history + LevelPoint(now, it)).takeLast(MAX_HISTORY) } ?: before.history
        _state.update {
            it.copy(
                status = st,
                deviceOnline = true,
                lastSeenMs = now,
                history = history,
                offlineReason = null,
            )
        }
    }

    private fun goOffline(reason: String) {
        val wasOnline = _state.value.deviceOnline
        _state.update { it.copy(deviceOnline = false, offlineReason = reason) }
        if (wasOnline) log("Controller offline: $reason", EventKind.ERROR)
    }

    // ---------------------------------------------------------------- pump actions

    fun onPumpButton() {
        if (_state.value.pumpOn) stopPump() else requestStart()
    }

    fun requestStart() {
        val s = _state.value
        if (!s.deviceOnline) { toast(s.offlineReason ?: "Controller is offline"); return }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            runCatching { device.start(force = false) }
                .onSuccess { r ->
                    when (r) {
                        is StartResult.Started -> toast("Starting the pump…")
                        is StartResult.NeedConfirm -> _state.update { it.copy(startPrompt = StartPrompt(r.kind, r.message, r.maxMinutes)) }
                    }
                }
                .onFailure { e -> toast(e.message ?: "Couldn't reach the controller") }
            refresh()
            _state.update { it.copy(busy = false) }
        }
    }

    /** User accepted the warning. [minutes] limits a forced run when the tank is full or the sensor is out. */
    fun confirmStart(minutes: Int) {
        _state.update { it.copy(startPrompt = null, busy = true) }
        viewModelScope.launch {
            runCatching { device.start(force = true, minutes = minutes) }
                .onSuccess { toast("Starting the pump…") }
                .onFailure { e -> toast(e.message ?: "Couldn't reach the controller") }
            refresh()
            _state.update { it.copy(busy = false) }
        }
    }

    fun dismissStartPrompt() {
        _state.update { it.copy(startPrompt = null) }
    }

    fun stopPump() {
        val s = _state.value
        if (!s.deviceOnline) { toast(s.offlineReason ?: "Controller is offline"); return }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            runCatching { device.stop() }
                .onSuccess { toast("Stopping the pump…") }
                .onFailure { e -> toast(e.message ?: "Couldn't reach the controller") }
            refresh()
            _state.update { it.copy(busy = false) }
        }
    }

    fun setAutoMode(auto: Boolean) {
        val s = _state.value
        if (s.autoMode == auto) return
        if (!s.deviceOnline) { toast(s.offlineReason ?: "Controller is offline"); return }
        viewModelScope.launch {
            runCatching { device.setAuto(auto) }
                .onSuccess {
                    log(if (auto) "Automatic mode ON" else "Automatic mode OFF", EventKind.INFO)
                    _state.update { st -> st.copy(config = st.config?.copy(autoEnabled = auto)) }
                }
                .onFailure { toast("Couldn't reach the controller") }
            refresh()
        }
    }

    fun clearAlarm() = simpleAction("Alarm cleared") { device.clearAlarm() }

    fun assumePump(on: Boolean) = simpleAction(if (on) "Marked pump as ON" else "Marked pump as OFF") { device.assumePump(on) }

    fun testOffPress() = simpleAction("Pressing the OFF button…") { device.testOffPress() }

    private fun simpleAction(okText: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { toast(okText) }
                .onFailure { e -> toast(e.message ?: "Couldn't reach the controller") }
            refresh()
        }
    }

    // ---------------------------------------------------------------- controller settings

    fun loadConfig() {
        _state.update { it.copy(configLoading = true, configError = null) }
        viewModelScope.launch {
            runCatching { device.getConfig() }
                .onSuccess { c -> _state.update { it.copy(config = c, configLoading = false) } }
                .onFailure { e -> _state.update { it.copy(configLoading = false, configError = e.message ?: "Couldn't load settings") } }
        }
    }

    /** Sends [config] to the controller. Returns problems through state.configError. */
    fun saveConfig(config: ControllerConfig, okText: String = "Saved to controller") {
        config.validate()?.let { err ->
            _state.update { it.copy(configError = err) }
            return
        }
        _state.update { it.copy(savingConfig = true, configError = null) }
        viewModelScope.launch {
            runCatching { device.saveConfig(config) }
                .onSuccess { c ->
                    _state.update { it.copy(config = c, savingConfig = false) }
                    toast(okText)
                    log("Controller settings updated", EventKind.INFO)
                }
                .onFailure { e -> _state.update { it.copy(savingConfig = false, configError = e.message ?: "Save failed") } }
            refresh()
        }
    }

    fun resetConfig() {
        viewModelScope.launch {
            runCatching { device.resetConfig() }
                .onSuccess { toast("Controller settings reset"); loadConfig() }
                .onFailure { e -> toast(e.message ?: "Couldn't reach the controller") }
        }
    }

    private fun editConfig(okText: String, transform: (ControllerConfig) -> ControllerConfig) {
        val c = _state.value.config
        if (c == null) {
            toast("Connect to the controller first")
            loadConfig()
            return
        }
        saveConfig(transform(c), okText)
    }

    fun setQuietHours(enabled: Boolean? = null, start: Int? = null, end: Int? = null) =
        editConfig("Quiet hours saved") {
            it.copy(
                quietEnabled = enabled ?: it.quietEnabled,
                quietStart = start ?: it.quietStart,
                quietEnd = end ?: it.quietEnd,
            )
        }

    fun addSchedule(minute: Int, durationMin: Int) = editConfig("Schedule added") { c ->
        c.copy(schedules = (c.schedules + PumpSchedule(newId(), minute, durationMin)).sortedBy { it.minuteOfDay })
    }

    fun setScheduleEnabled(id: Long, enabled: Boolean) = editConfig(if (enabled) "Schedule on" else "Schedule off") { c ->
        c.copy(schedules = c.schedules.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun deleteSchedule(id: Long) = editConfig("Schedule removed") { c ->
        c.copy(schedules = c.schedules.filterNot { it.id == id })
    }

    fun clearConfigError() {
        _state.update { it.copy(configError = null) }
    }

    // ---------------------------------------------------------------- phone settings

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { store.update(transform) }
    }

    fun addReminder(minute: Int, text: String) = updateSettings { s ->
        s.copy(reminders = (s.reminders + Reminder(newId(), minute, text.trim().ifBlank { "Check the water tank" })).sortedBy { it.minuteOfDay })
    }

    fun setReminderEnabled(id: Long, enabled: Boolean) = updateSettings { s ->
        s.copy(reminders = s.reminders.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun deleteReminder(id: Long) = updateSettings { s -> s.copy(reminders = s.reminders.filterNot { it.id == id }) }

    fun testConnection(ip: String) {
        _state.update { it.copy(testing = true, testResult = null) }
        viewModelScope.launch {
            val ok = HttpPumpDevice.isController(ip.trim(), timeoutMs = 2500)
            val text = if (ok) "✓ Found the AquaTank controller at $ip" else "✗ No controller answered at $ip"
            _state.update { it.copy(testing = false, testResult = text) }
        }
    }

    /** Scans the home Wi-Fi for the controller and saves its address. */
    fun findController() {
        if (_state.value.scanning) return
        _state.update { it.copy(scanning = true, scanProgress = 0, testResult = null) }
        viewModelScope.launch {
            val ip = runCatching {
                Discovery.find(ctx) { p -> _state.update { it.copy(scanProgress = p) } }
            }.getOrNull()
            if (ip != null) {
                store.update { it.copy(deviceIp = ip, demoMode = false) }
                _state.update { it.copy(scanning = false, testResult = "✓ Found the controller at $ip — saved") }
            } else {
                _state.update {
                    it.copy(scanning = false, testResult = "✗ Not found. Is the phone on the home Wi-Fi and the controller powered?")
                }
            }
        }
    }

    // ---------------------------------------------------------------- logs

    fun refreshControllerLog() {
        _state.update { it.copy(logLoading = true) }
        viewModelScope.launch {
            runCatching { device.controllerLog() }
                .onSuccess { l -> _state.update { it.copy(controllerLog = l, logLoading = false) } }
                .onFailure { _state.update { it.copy(logLoading = false) }; toast("Couldn't load the controller log") }
        }
    }

    fun clearLog() {
        _state.update { it.copy(events = emptyList()) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    // ---------------------------------------------------------------- helpers

    private fun log(text: String, kind: EventKind) {
        _state.update {
            it.copy(events = (listOf(LogEvent(eventSeq.incrementAndGet(), System.currentTimeMillis(), text, kind)) + it.events).take(150))
        }
    }

    private fun alert(title: String, text: String) {
        log("$title — $text", EventKind.ALERT)
        if (_state.value.settings.alertsEnabled) Notifier.show(ctx, Notifier.CH_ALERTS, title, text)
    }

    private fun toast(msg: String) {
        _state.update { it.copy(message = msg) }
    }

    companion object {
        const val POLL_MS = 2000L
        const val MAX_HISTORY = 300 // ~10 minutes at 2 s
    }
}
