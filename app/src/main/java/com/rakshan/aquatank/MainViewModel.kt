package com.rakshan.aquatank

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rakshan.aquatank.data.AppSettings
import com.rakshan.aquatank.data.ControllerConfig
import com.rakshan.aquatank.data.ControllerError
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
import com.rakshan.aquatank.data.NetInfo
import com.rakshan.aquatank.data.NetworkMonitor
import com.rakshan.aquatank.data.Route
import com.rakshan.aquatank.data.Ipv4
import com.rakshan.aquatank.data.HistoryStore
import com.rakshan.aquatank.data.LevelHistory
import com.rakshan.aquatank.data.NoHistoryError
import com.rakshan.aquatank.data.levelPctFor
import com.rakshan.aquatank.data.newId
import com.rakshan.aquatank.data.Tank2Config
import com.rakshan.aquatank.data.Tank2Status
import com.rakshan.aquatank.system.TankAlerts
import com.rakshan.aquatank.system.TankCheckJob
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
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * A countdown the controller reported ([sec] left at [atMs]). The app counts it down by itself
 * between polls so it ticks once a second instead of jumping by the poll interval.
 */
data class Tick(val sec: Long, val atMs: Long) {
    fun left(now: Long): Long = (sec - (now - atMs) / 1000).coerceAtLeast(0)
}

/** The confirmation the controller asked for before starting the pump. */
data class StartPrompt(val kind: String, val message: String, val maxMinutes: Int)

data class UiState(
    val settings: AppSettings = AppSettings(),
    val settingsLoaded: Boolean = false,
    val status: DeviceStatus? = null,
    val deviceOnline: Boolean = false,
    val net: NetInfo = NetInfo(),
    /** How the controller is reached right now ("Home Wi-Fi", "Tailscale"), null until connected. */
    val via: String? = null,
    val lastSeenMs: Long = 0L,
    val busy: Boolean = false,
    val history: List<LevelPoint> = emptyList(),
    val events: List<LogEvent> = emptyList(),
    val offlineReason: String? = null,
    val offlineHint: String? = null,
    // countdowns, smoothed between polls
    val pendingPrefix: String? = null,
    val pendingTick: Tick? = null,
    val forcedTick: Tick? = null,
    val scheduleTick: Tick? = null,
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
    // long-term level history (from the controller, cached on the phone)
    val levelHistory: LevelHistory? = null,
    val historyLoading: Boolean = false,
    val historyError: String? = null,
    val historySyncedMs: Long = 0L,
    val historyRangeH: Int = 24,
) {
    val onWifi: Boolean get() = net.wifi
    val route: Route get() = net.routeTo(settings.deviceIp)

    /** How long without a reply before the "Controller online" chip shows its age. */
    val staleAfterMs: Long get() = if (via == "Home Wi-Fi") 7_000 else 12_000

    val hasData: Boolean get() = status?.levelPct != null
    val level: Float get() = status?.levelPct ?: 0f
    val pumpOn: Boolean get() = status?.pumpOn == true
    val autoMode: Boolean get() = status?.autoEnabled ?: (config?.autoEnabled ?: true)
    val sensorOnline: Boolean get() = status?.sensorOnline == true
    val sensorUsable: Boolean get() = status?.usable == true || status?.sensorState == SensorState.CLOSE
    val tank2: Tank2Status? get() = status?.tank2
    /** Tank 2's shape from whichever source is freshest; null = never set up or older firmware. */
    val tank2Config: Tank2Config? get() = (status?.tank2?.config ?: config?.tank2 ?: levelHistory?.tank2)?.takeIf { it.enabled }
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
    private val historyStore = HistoryStore(app)
    @Volatile private var historyKey: String = ""
    private val demo = DemoPumpDevice()
    @Volatile private var device: PumpDevice = demo
    private val pollLock = Mutex()
    private val eventSeq = AtomicLong(0)
    private val netMonitor = NetworkMonitor(app)

    /** "host|network" the controller was last confirmed at; null means check again with /api/hello. */
    @Volatile private var verifiedFor: String? = null
    @Volatile private var failures = 0
    /** Bumped on every network change so answers from the old network are thrown away. */
    private val netGen = AtomicLong(0)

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
                    verifiedFor = null
                    failures = 0
                    netGen.incrementAndGet()
                    _state.update {
                        it.copy(
                            deviceOnline = false, status = null, history = emptyList(), config = null,
                            controllerLog = emptyList(), via = null, pendingTick = null, forcedTick = null, scheduleTick = null,
                            levelHistory = null, historyError = null, historySyncedMs = 0L,
                        )
                    }
                    // show this controller's saved graph straight away; fresh data follows once it's online
                    val key = if (s.demoMode) "demo" else Ipv4.host(s.deviceIp)
                    historyKey = key
                    if (key.isNotBlank()) viewModelScope.launch {
                        val cached = historyStore.load(key)
                        if (historyKey == key && cached != null) _state.update { it.copy(levelHistory = cached) }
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
                TankCheckJob.sync(ctx, s)
                prev = s
                _state.update { it.copy(settings = s, settingsLoaded = true) }
                if (p == null || p.demoMode != s.demoMode || p.deviceIp != s.deviceIp) {
                    viewModelScope.launch { refresh(wait = true) }
                }
            }
        }

        viewModelScope.launch {
            netMonitor.flow.collect { n ->
                val old = _state.value.net
                _state.update { it.copy(net = n) }
                if (old != n) {
                    // Wi-Fi <-> mobile data, Tailscale on/off...: confirm the controller again on the new route.
                    netGen.incrementAndGet()
                    verifiedFor = null
                    failures = 0
                    viewModelScope.launch {
                        delay(500) // let the new network settle
                        refresh(wait = true)
                    }
                }
            }
        }

        viewModelScope.launch {
            while (isActive) {
                delay(pollDelayMs())
                if (_state.value.deviceOnline) syncHistory()
                refresh()
            }
        }
    }

    // ---------------------------------------------------------------- polling

    private fun pollDelayMs(): Long {
        val st = _state.value
        return when {
            st.settings.demoMode -> POLL_MS
            st.route == Route.HOME_WIFI -> POLL_MS
            st.route == Route.NONE -> 5_000
            else -> REMOTE_POLL_MS
        }
    }

    /** Polls the controller. [wait] queues behind a poll in progress instead of skipping. */
    private suspend fun refresh(wait: Boolean = false) {
        if (wait) pollLock.lock() else if (!pollLock.tryLock()) return
        try {
            poll()
        } finally {
            pollLock.unlock()
        }
    }

    private sealed interface Connect {
        data class Ok(val transport: HttpPumpDevice.Transport, val via: String) : Connect
        data object WrongDevice : Connect
        data object NoAnswer : Connect
    }

    /**
     * Finds a way to the controller on the current network and checks it really is the controller.
     * On the home Wi-Fi it tries the Wi-Fi directly first (works even if the router has no internet),
     * then lets Android route it (through Tailscale when it's on).
     */
    private suspend fun connect(dev: HttpPumpDevice, net: NetInfo): Connect {
        val route = net.routeTo(dev.host)
        val tries = buildList {
            net.homeSubnetFor(dev.host)?.let { add(HttpPumpDevice.Transport(it.network, 3000, 4000) to "Home Wi-Fi") }
            val remote = route != Route.HOME_WIFI
            add(
                HttpPumpDevice.Transport(null, if (remote) 6000 else 3000, if (remote) 8000 else 4000) to when {
                    route == Route.HOME_WIFI && !net.vpn -> "Home Wi-Fi"
                    net.vpn -> net.vpnName
                    else -> "Internet"
                }
            )
        }
        var somethingElse = false
        for ((t, via) in tries) {
            when (dev.probe(t)) {
                HttpPumpDevice.Probe.CONTROLLER -> return Connect.Ok(t, via)
                HttpPumpDevice.Probe.OTHER_DEVICE -> somethingElse = true
                HttpPumpDevice.Probe.NO_ANSWER -> Unit
            }
        }
        return if (somethingElse) Connect.WrongDevice else Connect.NoAnswer
    }

    private fun homeRange(host: String): String =
        if (Ipv4.isValid(host)) host.substringBeforeLast('.') + ".0/24" else "your home network"

    private fun unreachable(route: Route, net: NetInfo, host: String): Pair<String, String> = when (route) {
        Route.NONE -> "No internet connection" to "Turn on Wi-Fi or mobile data."
        Route.HOME_WIFI -> "Controller not responding" to
            "Your phone is on the home Wi-Fi but the controller at $host didn't answer. Check that it has power and is on the Wi-Fi."
        Route.VPN -> "Can't reach home through ${net.vpnName}" to
            "Check that ${net.vpnName} is connected and that the Tailscale device at home is on and shares " +
            "${homeRange(host)} as a subnet route (approved in the Tailscale admin console). An exit node alone " +
            "only carries internet traffic. If that's all set, the controller may be off."
        Route.OTHER_WIFI, Route.MOBILE -> "You're away from home" to
            "Turn on Tailscale on this phone to reach the controller from anywhere. A Tailscale device at home " +
            "must share ${homeRange(host)} as a subnet route."
    }

    private suspend fun poll() {
        val before = _state.value
        if (!before.settingsLoaded) return
        val s = before.settings

        if (s.demoMode) {
            val st = runCatching { demo.status() }.getOrNull() ?: return
            failures = 0
            onStatus(st, before, "Demo")
            if (_state.value.config == null && !_state.value.configLoading) loadConfig()
            return
        }
        if (s.deviceIp.isBlank()) {
            goOffline("Set up the controller in Settings", "Use Find controller automatically while the phone is on the home Wi-Fi.")
            return
        }
        val dev = device as? HttpPumpDevice ?: return
        val net = before.net
        val route = net.routeTo(dev.host)
        if (route == Route.NONE) {
            val (t, h) = unreachable(route, net, dev.host)
            goOffline(t, h)
            return
        }

        val gen = netGen.get()
        val key = dev.host + "|" + net.hashCode()
        var via = before.via
        if (verifiedFor != key) {
            val c = connect(dev, net)
            if (gen != netGen.get()) return // the network changed meanwhile; the next poll redoes this
            when (c) {
                is Connect.Ok -> {
                    dev.transport = c.transport
                    verifiedFor = key
                    via = c.via
                }
                Connect.WrongDevice -> {
                    goOffline(
                        "A different device answered at ${dev.host}",
                        "This Wi-Fi uses the same addresses as your home network, so the app can't reach home through it. " +
                            if (net.vpn) "Turn off Wi-Fi so the app goes through ${net.vpnName}." else "Use mobile data with Tailscale on."
                    )
                    return
                }
                Connect.NoAnswer -> {
                    val (t, h) = unreachable(route, net, dev.host)
                    goOffline(t, h)
                    return
                }
            }
        }

        val st = try {
            dev.status()
        } catch (e: Exception) {
            if (gen != netGen.get()) return
            failures++
            // One lost reply over Tailscale is normal: only give up after two in a row.
            if (failures >= 2 || !before.deviceOnline) {
                verifiedFor = null
                val (t, h) = unreachable(route, net, dev.host)
                goOffline(t, h)
            }
            return
        }
        if (gen != netGen.get()) return
        failures = 0
        onStatus(st, before, via)
        if (_state.value.config == null && !_state.value.configLoading) loadConfig()
    }

    /** Keeps the running countdown if the new value agrees with it, so the display never jumps. */
    private fun smooth(prev: Tick?, sec: Long, now: Long): Tick? {
        if (sec <= 0) return null
        if (prev != null && abs(prev.left(now) - sec) <= 1) return prev
        return Tick(sec, now)
    }

    private fun onStatus(st: DeviceStatus, before: UiState, via: String?) {
        val s = before.settings
        val now = System.currentTimeMillis()
        val old = before.status

        if (!before.deviceOnline) {
            log(if (s.demoMode) "Demo controller online" else "Controller online" + (via?.let { " via $it" } ?: ""), EventKind.INFO)
        }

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
            if (old.sensorOnline && !st.sensorOnline) log("Roof sensor went offline", EventKind.ERROR)
            if (!old.sensorOnline && st.sensorOnline) log("Roof sensor back online", EventKind.INFO)
        }
        TankAlerts.check(ctx, st, s).forEach { alert(it.title, it.text) }
        // the roof board just handed over a night's readings: fetch them now
        val gapFilled = st.filledAt > 0 && st.filledAt != old?.filledAt

        val history = st.levelPct?.let { (before.history + LevelPoint(now, it)).takeLast(MAX_HISTORY) } ?: before.history
        val m = PENDING_RE.matchEntire(st.pending.trim())
        val pendingPrefix = m?.groupValues?.get(1)
        val pendingTick = m?.let {
            smooth(before.pendingTick.takeIf { before.pendingPrefix == pendingPrefix }, it.groupValues[2].toLong(), now)
        }
        _state.update {
            it.copy(
                status = st,
                deviceOnline = true,
                lastSeenMs = now,
                via = via,
                history = history,
                offlineReason = null,
                offlineHint = null,
                pendingPrefix = pendingPrefix,
                pendingTick = pendingTick,
                forcedTick = smooth(before.forcedTick, st.forcedLeftS, now),
                scheduleTick = smooth(before.scheduleTick, st.scheduleLeftS, now),
                historySyncedMs = if (gapFilled) 0L else it.historySyncedMs,
            )
        }
    }

    private fun goOffline(reason: String, hint: String? = null) {
        val wasOnline = _state.value.deviceOnline
        _state.update {
            it.copy(
                deviceOnline = false, offlineReason = reason, offlineHint = hint, via = null,
                pendingTick = null, forcedTick = null, scheduleTick = null,
            )
        }
        if (wasOnline) log("Controller offline: $reason", EventKind.ERROR)
    }

    /** A short, human message for a failed request. */
    private fun friendly(e: Throwable, command: Boolean = false): String = when (e) {
        is ControllerError -> e.message ?: "The controller refused"
        is SocketTimeoutException -> if (command) {
            "No reply from the controller. The command may still have reached it — wait for the status to update before trying again."
        } else {
            "No reply from the controller"
        }
        else -> "Couldn't reach the controller"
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
                .onFailure { e -> toast(friendly(e, command = true)) }
            refresh(wait = true)
            _state.update { it.copy(busy = false) }
        }
    }

    /** User accepted the warning. [minutes] limits a forced run when the tank is full or the sensor is out. */
    fun confirmStart(minutes: Int) {
        _state.update { it.copy(startPrompt = null, busy = true) }
        viewModelScope.launch {
            runCatching { device.start(force = true, minutes = minutes) }
                .onSuccess { toast("Starting the pump…") }
                .onFailure { e -> toast(friendly(e, command = true)) }
            refresh(wait = true)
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
                .onFailure { e -> toast(friendly(e, command = true)) }
            refresh(wait = true)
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
                .onFailure { e -> toast(friendly(e, command = true)) }
            refresh(wait = true)
        }
    }

    fun clearAlarm() = simpleAction("Alarm cleared") { device.clearAlarm() }

    fun assumePump(on: Boolean) = simpleAction(if (on) "Marked pump as ON" else "Marked pump as OFF") { device.assumePump(on) }

    fun testOffPress() = simpleAction("Pressing the OFF button…") { device.testOffPress() }

    private fun simpleAction(okText: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { toast(okText) }
                .onFailure { e -> toast(friendly(e, command = true)) }
            refresh(wait = true)
        }
    }

    // ---------------------------------------------------------------- controller settings

    fun loadConfig() {
        _state.update { it.copy(configLoading = true, configError = null) }
        viewModelScope.launch {
            runCatching { device.getConfig() }
                .onSuccess { c -> _state.update { it.copy(config = c, configLoading = false) } }
                .onFailure { e -> _state.update { it.copy(configLoading = false, configError = friendly(e)) } }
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
                .onFailure { e -> _state.update { it.copy(savingConfig = false, configError = friendly(e, command = true)) } }
            refresh(wait = true)
        }
    }

    /** Saves tank 2's shape without touching anything about the pump. */
    fun saveTank2(c: Tank2Config) {
        c.validate()?.let { toast(it); return }
        if (!_state.value.deviceOnline) { toast(_state.value.offlineReason ?: "Controller is offline"); return }
        _state.update { it.copy(savingConfig = true) }
        viewModelScope.launch {
            runCatching { device.saveTank2(c) }
                .onSuccess { cfg ->
                    _state.update { it.copy(config = cfg, savingConfig = false) }
                    toast("${_state.value.settings.tank2Name} saved")
                }
                .onFailure { e -> _state.update { it.copy(savingConfig = false) }; toast(friendly(e, command = true)) }
            refresh(wait = true)
        }
    }

    fun resetConfig() {
        viewModelScope.launch {
            runCatching { device.resetConfig() }
                .onSuccess { toast("Controller settings reset"); loadConfig() }
                .onFailure { e -> toast(friendly(e, command = true)) }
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
        val addr = ip.trim()
        if (addr.isBlank()) return
        _state.update { it.copy(testing = true, testResult = null) }
        viewModelScope.launch {
            val net = _state.value.net
            val dev = HttpPumpDevice(addr)
            val text = when (val c = connect(dev, net)) {
                is Connect.Ok -> "✓ Found the AquaTank controller at ${dev.host} via ${c.via}"
                Connect.WrongDevice -> "✗ Something answered at ${dev.host}, but it isn't the AquaTank controller"
                Connect.NoAnswer -> "✗ " + unreachable(net.routeTo(dev.host), net, dev.host).let { (t, h) -> "$t. $h" }
            }
            _state.update { it.copy(testing = false, testResult = text) }
        }
    }

    /** Searches the home Wi-Fi (or the home network through Tailscale) and saves the address. */
    fun findController() {
        if (_state.value.scanning) return
        val net = _state.value.net
        if (!net.wifi && !net.vpn) {
            _state.update { it.copy(testResult = "✗ Connect to the home Wi-Fi, or turn on Tailscale, and try again.") }
            return
        }
        _state.update { it.copy(scanning = true, scanProgress = 0, testResult = null) }
        viewModelScope.launch {
            val found = runCatching {
                Discovery.find(net, _state.value.settings.deviceIp) { p -> _state.update { it.copy(scanProgress = p) } }
            }.getOrNull()
            if (found != null) {
                store.update { it.copy(deviceIp = found.ip, demoMode = false) }
                verifiedFor = null
                val via = if (found.viaVpn) net.vpnName else "Wi-Fi"
                _state.update { it.copy(scanning = false, testResult = "✓ Found the controller at ${found.ip} via $via — saved") }
                refresh(wait = true)
            } else {
                val text = when {
                    net.wifi && net.wifiSubnets.isNotEmpty() && !net.vpn ->
                        "✗ Not found on this Wi-Fi. Is the controller powered, and is this the home Wi-Fi?"
                    net.vpn && net.wifiSubnets.isEmpty() ->
                        "✗ Not found through ${net.vpnName}. The Tailscale device at home must share the home network as a subnet route."
                    else ->
                        "✗ Not found. On the home Wi-Fi, check the controller has power; away from home, check the Tailscale subnet route."
                }
                _state.update { it.copy(scanning = false, testResult = text) }
            }
        }
    }

    // ---------------------------------------------------------------- level history

    fun setHistoryRange(hours: Int) = _state.update { it.copy(historyRangeH = hours) }

    /**
     * Pulls the points the phone doesn't have yet from the controller and adds them to the saved copy.
     * Runs at most every 4 minutes on its own (the controller adds a point every 5); [force] skips that.
     */
    fun syncHistory(force: Boolean = false) {
        val st = _state.value
        if (st.historyLoading || !st.deviceOnline) return
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - st.historySyncedMs < 4 * 60_000L) return
        val key = historyKey
        _state.update { it.copy(historyLoading = true, historySyncedMs = nowMs) }
        viewModelScope.launch {
            val have = _state.value.levelHistory
            // Always look back 13 h: the roof board can fill in up to 12 h of older points after a night off.
            // Phones that only have tank 1's history (from app 1.x) fetch the whole week once.
            val firstTank2 = _state.value.tank2 != null && have?.tank2 == null
            val since = if (have == null || firstTank2) 0L else (have.lastT - 13 * 3600).coerceAtLeast(0)
            runCatching { device.history(since) }
                .onSuccess { fresh ->
                    if (historyKey != key) return@onSuccess
                    val merged = (have ?: LevelHistory()).merge(fresh, nowMs / 1000)
                    historyStore.save(key, merged)
                    _state.update { it.copy(levelHistory = merged, historyLoading = false, historyError = null) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(historyLoading = false, historyError = if (e is NoHistoryError) e.message else friendly(e))
                    }
                }
            if (historyKey != key) _state.update { it.copy(historyLoading = false) }
        }
    }

    // ---------------------------------------------------------------- logs

    fun refreshControllerLog() {
        _state.update { it.copy(logLoading = true) }
        viewModelScope.launch {
            runCatching { device.controllerLog() }
                .onSuccess { l -> _state.update { it.copy(controllerLog = l, logLoading = false) } }
                .onFailure { e -> _state.update { it.copy(logLoading = false) }; toast("Couldn't load the controller log: " + friendly(e)) }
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
        const val REMOTE_POLL_MS = 3000L

        /** "Starting (low) in 12 s" -> "Starting (low) in " + 12 */
        private val PENDING_RE = Regex("""^(.*\D)(\d+)\s*s$""")
        const val MAX_HISTORY = 300 // ~10 minutes at 2 s
    }
}
