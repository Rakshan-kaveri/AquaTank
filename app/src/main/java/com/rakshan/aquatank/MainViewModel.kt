package com.rakshan.aquatank

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rakshan.aquatank.data.AppSettings
import com.rakshan.aquatank.data.Board
import com.rakshan.aquatank.data.BoardOffline
import com.rakshan.aquatank.data.Connector
import com.rakshan.aquatank.data.ControllerConfig
import com.rakshan.aquatank.data.Link
import com.rakshan.aquatank.data.NoReply
import com.rakshan.aquatank.data.Pairing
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
import com.rakshan.aquatank.system.RoofHotspot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** The ground board answers: levels and pump control. */
    val deviceOnline: Boolean = false,
    /** Only the roof board answers: levels, no pump control. */
    val roofOnline: Boolean = false,
    val net: NetInfo = NetInfo(),
    /** How the board is reached right now ("Home Wi-Fi", "Tailscale", "Internet", "Roof hotspot"), null until connected. */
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
    val pairing: Boolean = false,
    val pairResult: String? = null,
    val hotspot: RoofHotspot.Phase = RoofHotspot.Phase.OFF,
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

    /** Levels are coming in right now, from either board. */
    val levelsLive: Boolean get() = deviceOnline || roofOnline

    /** How long without a reply before the "Controller online" chip shows its age. */
    val staleAfterMs: Long get() = if (via == Connector.HOME_WIFI && deviceOnline) 7_000 else 15_000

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
    /** The way in use, null = look for one. */
    @Volatile private var link: Link? = null
    @Volatile private var lastConnectMs = 0L
    @Volatile private var lastSavedCheckMs = 0L
    private val hotspot = RoofHotspot(app)
    private val setupLock = Mutex()
    @Volatile private var setupDoneFor: String? = null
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
                val moved = p == null || p.demoMode != s.demoMode || p.deviceIp != s.deviceIp || p.pairingCode != s.pairingCode
                if (moved) {
                    device = if (s.demoMode || !s.configured) demo else HttpPumpDevice(s.deviceIp.ifBlank { "0.0.0.0" })
                    link = null
                    verifiedFor = null
                    lastSavedCheckMs = 0L
                    failures = 0
                    netGen.incrementAndGet()
                    _state.update {
                        it.copy(
                            deviceOnline = false, roofOnline = false, status = null, lastSeenMs = 0L, history = emptyList(), config = null,
                            controllerLog = emptyList(), via = null, pendingTick = null, forcedTick = null, scheduleTick = null,
                            levelHistory = null, historyError = null, historySyncedMs = 0L,
                        )
                    }
                    // show this controller's saved graph straight away; fresh data follows once it's online
                    val key = if (s.demoMode) "demo" else Ipv4.host(s.deviceIp).ifBlank { s.pairing?.host ?: "" }
                    historyKey = key
                    if (key.isNotBlank()) viewModelScope.launch {
                        val cached = historyStore.load(key)
                        if (historyKey == key && cached != null) _state.update { it.copy(levelHistory = cached) }
                    }
                    if (p != null) {
                        log(
                            if (s.demoMode) "Switched to demo mode" else "Connecting to the tanks",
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
                if (moved) {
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
                    link = null
                    failures = 0
                    viewModelScope.launch {
                        delay(500) // let the new network settle
                        refresh(wait = true)
                    }
                }
            }
        }

        viewModelScope.launch {
            hotspot.state.collect { h ->
                val was = _state.value.hotspot
                if (was == h.phase) return@collect
                _state.update { it.copy(hotspot = h.phase) }
                netGen.incrementAndGet()
                link = null
                verifiedFor = null
                if (h.phase == RoofHotspot.Phase.FAILED) {
                    toast("Couldn't join the roof hotspot. It opens about a minute after the home Wi-Fi goes off, and you have to be near the tanks.")
                }
                if (h.phase == RoofHotspot.Phase.ON || was == RoofHotspot.Phase.ON) viewModelScope.launch { refresh(wait = true) }
            }
        }

        viewModelScope.launch {
            while (isActive) {
                delay(pollDelayMs())
                if (_state.value.levelsLive) syncHistory()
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

    private fun connector(st: UiState = _state.value) = Connector(st.settings, st.net, hotspot.state.value.network)

    private fun homeRange(host: String): String =
        if (Ipv4.isValid(host)) host.substringBeforeLast('.') + ".0/24" else "your home network"

    /** What to tell the person when neither board answers: a title and what to do. */
    private fun unreachable(st: UiState, r: Connector.Result.Nothing): Pair<String, String> {
        val s = st.settings
        val net = st.net
        val host = Ipv4.host(s.deviceIp)
        val night = if (s.hotspotSsid.isNotBlank()) " Near the tanks you can still read the levels from the roof hotspot." else ""
        return when {
            r.badKey -> "The pairing code is no longer right" to
                "The internet server doesn't accept it. Paste the new code under Settings, Connection."
            r.serverUp -> "Both boards are offline" to
                "The internet server works, but no board is connected to it. The home Wi-Fi is probably off.$night"
            !net.connected -> "No internet connection" to "Turn on Wi-Fi or mobile data.$night"
            s.deviceIp.isBlank() -> "Can't reach the internet server" to "${s.pairing?.host} doesn't answer. Check that the VM is running."
            net.routeTo(host) == Route.HOME_WIFI -> "Nothing answers at home" to
                "Your phone is on the home Wi-Fi, but neither the controller at $host nor the roof board answered. " +
                "Check that they have power and are on the Wi-Fi.$night"
            net.vpn -> "Can't reach home through ${net.vpnName}" to
                "Check that the Tailscale device at home is on and shares ${homeRange(host)} as a subnet route " +
                "(approved in the Tailscale admin console). An exit node alone only carries internet traffic. " +
                "If that's all set, the home Wi-Fi may be off.$night"
            s.pairing != null -> "Can't reach the internet server" to
                "${s.pairing?.host} doesn't answer. Check that the VM is running, or turn on Tailscale.$night"
            else -> "You're away from home" to
                "Turn on Tailscale on this phone, or set up internet access under Settings, Connection.$night"
        }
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
        if (!s.configured) {
            goOffline("Set up the controller in Settings", "Use Find controller automatically while the phone is on the home Wi-Fi.")
            return
        }
        val gen = netGen.get()
        val started = System.currentTimeMillis()
        val current = link
        val again = when {
            current == null || verifiedFor == null -> true
            current.best -> false
            // the roof board says the ground board is back: move over right away
            current.board == Board.ROOF && before.status?.groundOnline == true -> started - lastConnectMs > 4_000
            else -> started - lastConnectMs > 60_000
        }
        val l: Link
        if (again) {
            val r = connector(before).connect()
            if (gen != netGen.get()) return // the network changed meanwhile; the next poll redoes this
            lastConnectMs = System.currentTimeMillis()
            when (r) {
                is Connector.Result.Found -> l = r.link
                Connector.Result.WrongDevice -> {
                    link = null
                    goOffline(
                        "A different device answered at ${Ipv4.host(s.deviceIp)}",
                        "This Wi-Fi uses the same addresses as your home network, so the app can't reach home through it. " +
                            when {
                                before.net.vpn -> "Turn off Wi-Fi so the app goes through ${before.net.vpnName}."
                                else -> "Use mobile data with Tailscale on, or set up internet access under Settings, Connection."
                            }
                    )
                    return
                }
                is Connector.Result.Nothing -> {
                    link = null
                    val (t, h) = unreachable(before, r)
                    goOffline(t, h)
                    if (r.serverUp) showLastKnown(s)
                    return
                }
            }
            if (current?.board != l.board) failures = 0
            link = l
            verifiedFor = l.via
            if (l.board == Board.GROUND) device = l.dev
        } else {
            l = current!!
        }

        val st = try {
            l.dev.status()
        } catch (e: Exception) {
            if (gen != netGen.get()) return
            failures++
            // One lost reply from far away is normal: only look for another way after two in a row,
            // or at once when the server says the board is gone.
            if (failures >= 2 || !before.levelsLive || e is BoardOffline) link = null
            if (failures >= 4 || !before.levelsLive) goOffline("No reply", "Looking for another way to the tanks…")
            return
        }
        if (gen != netGen.get()) return
        failures = 0
        if (st.fromRoof) {
            onRoofStatus(st, _state.value, l)
        } else {
            onStatus(st, _state.value, l.via)
            if (_state.value.config == null && !_state.value.configLoading) loadConfig()
        }
        if (!l.internet) learn(l, st)
    }

    /** The ground board is off, the roof board isn't: show its levels. Nothing here is about the pump. */
    private fun onRoofStatus(st: DeviceStatus, before: UiState, l: Link) {
        val now = System.currentTimeMillis()
        if (!before.roofOnline) log("Ground controller is off, levels come from the roof board via ${l.via}", EventKind.INFO)
        TankAlerts.check(ctx, st, before.settings).forEach { alert(it.title, it.text) }
        _state.update {
            it.copy(
                status = st, deviceOnline = false, roofOnline = true, lastSeenMs = now, via = l.via,
                history = st.levelPct?.let { p -> (before.history + LevelPoint(now, p)).takeLast(MAX_HISTORY) } ?: before.history,
                offlineReason = null, offlineHint = null, pendingPrefix = null, pendingTick = null, forcedTick = null, scheduleTick = null,
                historySyncedMs = if (before.roofOnline) it.historySyncedMs else 0L,
            )
        }
    }

    /** Both boards are offline: the server still has their last reading. */
    private suspend fun showLastKnown(s: AppSettings) {
        val now = System.currentTimeMillis()
        if (now - lastSavedCheckMs < 60_000L) return
        lastSavedCheckMs = now
        val (st, ageS) = HttpPumpDevice.lastKnown(s.pairing ?: return) ?: return
        val at = now - ageS * 1000
        if (_state.value.levelsLive || at <= _state.value.lastSeenMs) return     // what is on screen is fresher
        // the pump part of an old reading would only mislead
        _state.update { it.copy(status = st.copy(pumpOn = false, pending = "", alarm = null, scheduleLeftS = 0, forced = false), lastSeenMs = at) }
    }

    /**
     * Once per connection on the home network: remember where the roof board is and its hotspot password, and give
     * a board that has no internet pairing yet (new, or replaced) the one this phone uses.
     */
    private fun learn(l: Link, st: DeviceStatus) {
        val s = _state.value.settings
        if (st.roofIp.isNotBlank() && st.roofIp != s.roofIp && Ipv4.isPrivate(st.roofIp)) {
            updateSettings { it.copy(roofIp = st.roofIp) }
            return                                                              // next poll goes on with the address known
        }
        if (l.via == Connector.HOTSPOT) return
        val key = "${l.board}|${l.dev.host}|${s.roofIp}|${s.pairingCode}|${netGen.get()}"
        if (setupDoneFor == key) return
        setupDoneFor = key
        viewModelScope.launch {
            setupLock.withLock {
                val c = connector()
                val pairing = s.pairing
                if (l.board == Board.GROUND && pairing != null && st.cloud?.on == false) runCatching { l.dev.setCloud(pairing) }
                val roof = if (l.board == Board.ROOF) l else c.direct(Board.ROOF) ?: return@withLock
                runCatching {
                    val (ssid, pass) = roof.dev.hotspot()
                    val now = _state.value.settings
                    if (ssid.isNotBlank() && (ssid != now.hotspotSsid || pass != now.hotspotPass)) {
                        updateSettings { it.copy(hotspotSsid = ssid, hotspotPass = pass) }
                    }
                }
                if (pairing != null) runCatching { if (roof.dev.cloudId().isBlank()) roof.dev.setCloud(pairing) }
            }
        }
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

        if (old != null && before.deviceOnline) {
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
        val gapFilled = before.roofOnline || st.filledAt > 0 && st.filledAt != old?.filledAt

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
                roofOnline = false,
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
        val wasOnline = _state.value.levelsLive
        _state.update {
            it.copy(
                deviceOnline = false, roofOnline = false, offlineReason = reason, offlineHint = hint, via = null,
                pendingTick = null, forcedTick = null, scheduleTick = null, history = emptyList(),
            )
        }
        if (wasOnline) log("Offline: $reason", EventKind.ERROR)
    }

    /** A short, human message for a failed request. */
    private fun friendly(e: Throwable, command: Boolean = false): String = when (e) {
        is ControllerError, is NoReply -> e.message ?: "The controller refused"
        is BoardOffline -> "The ground controller isn't online"
        is SocketTimeoutException -> if (command) {
            "No reply from the controller. The command may still have reached it — wait for the status to update before trying again."
        } else {
            "No reply from the controller"
        }
        else -> "Couldn't reach the controller"
    }

    private fun pumpBlocked(s: UiState): String =
        if (s.roofOnline) "The ground controller is off, so the pump can't be switched" else s.offlineReason ?: "Controller is offline"

    // ---------------------------------------------------------------- pump actions

    fun onPumpButton() {
        if (_state.value.pumpOn) stopPump() else requestStart()
    }

    fun requestStart() {
        val s = _state.value
        if (!s.deviceOnline) { toast(pumpBlocked(s)); return }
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
        if (!s.deviceOnline) { toast(pumpBlocked(s)); return }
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
        if (!s.deviceOnline) { toast(pumpBlocked(s)); return }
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
        if (!_state.value.deviceOnline) { toast(if (_state.value.roofOnline) "Switch the ground controller on to change this" else _state.value.offlineReason ?: "Controller is offline"); return }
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
            val st = _state.value
            val host = Ipv4.host(addr)
            val text = when (val r = Connector(st.settings.copy(deviceIp = addr), st.net).checkAddress()) {
                is Connector.Result.Found -> "✓ Found the AquaTank controller at $host via ${r.link.via}"
                Connector.Result.WrongDevice -> "✗ Something answered at $host, but it isn't the AquaTank controller"
                is Connector.Result.Nothing -> "✗ No answer from $host. " + when {
                    st.net.routeTo(host) == Route.HOME_WIFI -> "Check that the controller has power."
                    st.net.vpn -> "Check the subnet route of the Tailscale device at home, and that the controller has power."
                    else -> "This test needs the home Wi-Fi or Tailscale."
                }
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
                link = null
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

    // ---------------------------------------------------------------- internet access

    /**
     * Checks a pasted pairing code with the server, saves it and hands both boards their part. The boards only
     * take it on the home network. One that can't be reached now gets it by itself the next time the app sees it there.
     */
    fun pair(code: String) {
        val p = Pairing.parse(code)
        if (p == null) {
            _state.update { it.copy(pairResult = "✗ That isn't a pairing code. It looks like https://address/#long-key") }
            return
        }
        _state.update { it.copy(pairing = true, pairResult = null) }
        viewModelScope.launch {
            val text = when (HttpPumpDevice.pingServer(p)) {
                null -> "✗ ${p.host} doesn't answer. Is the server installed, and is this phone online?"
                false -> "✗ The server is there, but it doesn't accept this code. Copy it again, or show it with: sudo bash install.sh --code"
                true -> {
                    store.update { it.copy(pairingCode = p.code, demoMode = false) }
                    val c = connector()
                    val missing = Board.entries.filterNot { b ->
                        val dev = c.direct(b)?.dev
                        dev != null && runCatching { dev.setCloud(p) }.isSuccess
                    }
                    when (missing.size) {
                        0 -> "✓ Done. Both boards connect to the server within a few seconds."
                        1 -> "✓ Saved. The ${if (missing[0] == Board.ROOF) "roof" else "ground"} board couldn't be reached. " +
                            "It gets its key when it is on and you open the app at home."
                        else -> "✓ This phone is paired. If the boards aren't yet, open the app once at home while both are on (firmware 2.1)."
                    }
                }
            }
            _state.update { it.copy(pairing = false, pairResult = text) }
            refresh(wait = true)
        }
    }

    /** Forgets the server on this phone and, when they can be reached, on both boards. */
    fun unpair() {
        _state.update { it.copy(pairing = true, pairResult = null) }
        viewModelScope.launch {
            val c = connector()
            store.update { it.copy(pairingCode = "") }
            val missing = Board.entries.filterNot { b ->
                val dev = c.direct(b)?.dev
                dev != null && runCatching { dev.setCloud(null) }.isSuccess
            }
            _state.update {
                it.copy(
                    pairing = false,
                    pairResult = if (missing.isEmpty()) "✓ Internet access is off." else
                        "✓ Off on this phone. ${if (missing.size == 2) "The boards" else "One board"} couldn't be reached and still " +
                            "calls the server. To shut everything out, make a new key there: sudo bash install.sh --new-key"
                )
            }
        }
    }

    fun joinHotspot() {
        val s = _state.value.settings
        if (s.hotspotSsid.isBlank()) { toast("Open the app once at home while the roof board is on, so it can learn the hotspot's password"); return }
        hotspot.join(s.hotspotSsid, s.hotspotPass)
    }

    fun leaveHotspot() = hotspot.leave()

    override fun onCleared() {
        hotspot.leave()
    }

    // ---------------------------------------------------------------- level history

    fun setHistoryRange(hours: Int) = _state.update { it.copy(historyRangeH = hours) }

    /**
     * Pulls the points the phone doesn't have yet from the controller and adds them to the saved copy.
     * Runs at most every 4 minutes on its own (the controller adds a point every 5); [force] skips that.
     */
    fun syncHistory(force: Boolean = false) {
        val st = _state.value
        if (st.historyLoading || !st.levelsLive) return
        val from = if (st.roofOnline) link?.dev ?: return else device
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - st.historySyncedMs < 4 * 60_000L) return
        val key = historyKey
        _state.update { it.copy(historyLoading = true, historySyncedMs = nowMs) }
        viewModelScope.launch {
            val have = _state.value.levelHistory
            // Always look back 13 h: the roof board can fill in up to 12 h of older points after a night off.
            // Phones that only have tank 1's history (from app 1.x) fetch the whole week once.
            val firstTank2 = _state.value.tank2 != null && have?.tank2 == null
            // The roof board only adds what the phone doesn't have: it knows nothing about the pump, the ground board does.
            val since = when {
                have == null -> 0L
                st.roofOnline -> have.lastT + 1
                firstTank2 -> 0L
                else -> (have.lastT - 13 * 3600).coerceAtLeast(0)
            }
            runCatching { from.history(since) }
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
