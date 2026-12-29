package com.rakshan.aquatank.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import android.net.Network
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.random.Random

/** An error the controller explained (e.g. "Pump is already running"). */
class ControllerError(message: String) : IOException(message)

/** The internet server works, but the board isn't connected to it (no power, or no Wi-Fi). */
class BoardOffline : IOException("The board isn't connected to the internet server")

/** The board or server got the command but no answer came back in time. */
class NoReply(message: String) : IOException(message)

interface PumpDevice {
    suspend fun status(): DeviceStatus
    suspend fun start(force: Boolean, minutes: Int = 0): StartResult
    suspend fun stop()
    suspend fun setAuto(enabled: Boolean)
    suspend fun getConfig(): ControllerConfig
    suspend fun saveConfig(config: ControllerConfig): ControllerConfig
    suspend fun saveTank2(config: Tank2Config): ControllerConfig
    suspend fun resetConfig()
    suspend fun assumePump(on: Boolean)
    suspend fun clearAlarm()
    suspend fun testOffPress()
    suspend fun controllerLog(): List<ControllerLogEntry>
    /** Level history newer than [sinceS] (epoch seconds). Firmware 1.4+. */
    suspend fun history(sinceS: Long): LevelHistory
}

/** The controller's firmware is older than 1.4 and keeps no level history. */
class NoHistoryError : Exception("The controller keeps no level history yet. Flash ground firmware 1.4 to record it.")

/**
 * Talks to the ground-floor ESP32 (pump_controller_ground.ino): straight to it, or through the internet
 * server when a [key] is given ([address] is then https://server/d/ground). The roof ESP32 answers
 * hello, status and history in the same way, so this class reads that board too.
 *
 *   GET  /api/status            live level, pump and alarm state
 *   POST /api/pump/start        {"force":false} -> 200, or 409 {"needConfirm":"full|near|nosensor",...}
 *   POST /api/pump/stop
 *   POST /api/auto              {"enabled":true}
 *   GET  /api/history?since=t   level of both tanks every 5 minutes, plus pump ON/OFF
 *   GET  /api/settings, POST /api/settings, POST /api/settings/reset
 *   POST /api/pump/assume       {"on":true}  (fix the app's idea of the pump state, presses nothing)
 *   POST /api/alarm/clear, POST /api/servo/test-off, GET /api/log, GET /api/hello
 */
class HttpPumpDevice(address: String, private val key: String? = null) : PumpDevice {

    /**
     * How requests leave the phone. [network] pins them to one network (the home Wi-Fi) so they
     * still work when that Wi-Fi has no internet and Android would otherwise use mobile data;
     * null lets Android route them (through Tailscale when away from home).
     */
    data class Transport(val network: Network? = null, val connectMs: Int = 3000, val readMs: Int = 4000)

    @Volatile var transport: Transport = Transport()

    val host: String = Ipv4.host(address)

    private val base: String = address.trim().trimEnd('/').let {
        if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it"
    }

    private data class Reply(val code: Int, val body: String) {
        val json: JSONObject get() = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
        val ok: Boolean get() = code in 200..299
        fun errorText(): String = json.optString("error", "").ifBlank { "HTTP $code" }
    }

    /** What went wrong, in terms the rest of the app understands. */
    private fun problem(r: Reply): IOException = when {
        key != null && r.code == 401 -> ControllerError("The internet server doesn't accept this pairing code")
        key != null && r.code == 503 && r.json.optString("error") == "offline" -> BoardOffline()
        key != null && r.code == 504 -> NoReply(r.errorText())
        key != null && r.code == 502 -> NoReply("The internet server isn't running properly")
        else -> ControllerError(r.errorText())
    }

    private fun open(url: URL, net: Network?): HttpURLConnection =
        (if (net != null) net.openConnection(url) else url.openConnection()) as HttpURLConnection

    private fun prepare(conn: HttpURLConnection, method: String, t: Transport): HttpURLConnection = conn.apply {
        requestMethod = method
        connectTimeout = t.connectMs
        readTimeout = t.readMs
        useCaches = false
        instanceFollowRedirects = false
        // Never reuse a pooled socket at home: after a network switch it can hang until the timeout.
        // Only status polls through the server keep theirs, which saves a secure handshake every few seconds.
        if (key == null || method == "POST") setRequestProperty("Connection", "close")
        if (key != null) setRequestProperty("X-Key", key)
        if (method == "POST") {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
    }

    private fun exec(conn: HttpURLConnection, method: String, body: String?): Reply {
        try {
            if (method == "POST") conn.outputStream.use { it.write((body ?: "{}").toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return Reply(code, stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            if (key == null || method == "POST") conn.disconnect()
        }
    }

    private suspend fun call(path: String, method: String = "GET", body: String? = null, t: Transport = transport): Reply =
        withContext(Dispatchers.IO) {
            val url = URL(base + path)
            val net = t.network
            if (net != null) {
                // Try the pinned Wi-Fi first. Only fall back if we couldn't even connect, so a
                // command is never sent twice.
                val pinned = prepare(open(url, net), method, t)
                val connected = try {
                    pinned.connect(); true
                } catch (e: SocketTimeoutException) {
                    pinned.disconnect(); throw e
                } catch (e: IOException) {
                    // pinning isn't allowed (the VPN blocks it) or that Wi-Fi just went away
                    pinned.disconnect(); false
                }
                if (connected) return@withContext exec(pinned, method, body)
            }
            exec(prepare(open(url, null), method, t), method, body)
        }

    /** True if the AquaTank controller (not some other device) answers at this address. */
    suspend fun hello(t: Transport = transport): Boolean = runCatching {
        val r = call("/api/hello", t = t)
        r.ok && r.json.optString("device") == CONTROLLER_ID
    }.getOrDefault(false)

    /** Like [hello] but says what went wrong. [expect] = the board that should be there. */
    suspend fun probe(t: Transport = transport, expect: String = CONTROLLER_ID): Probe = try {
        val r = call("/api/hello", t = t)
        when {
            r.ok && r.json.optString("device") == expect -> Probe.OK
            key == null -> Probe.OTHER_DEVICE
            r.code == 401 -> Probe.BAD_KEY
            r.code == 503 || r.code == 504 -> if (r.json.has("error")) Probe.BOARD_OFF else Probe.NO_ANSWER
            else -> Probe.NO_ANSWER
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Probe.NO_ANSWER
    }

    /** BOARD_OFF and BAD_KEY only happen through the internet server. */
    enum class Probe { OK, OTHER_DEVICE, NO_ANSWER, BOARD_OFF, BAD_KEY;
        val works: Boolean get() = this == OK
    }

    private suspend fun post(path: String, body: JSONObject = JSONObject()): Reply {
        val r = call(path, "POST", body.toString())
        if (!r.ok) throw problem(r)
        return r
    }

    override suspend fun status(): DeviceStatus {
        // the roof board takes the phone's clock if it has none (restarted at night without internet)
        val r = call("/api/status?now=${System.currentTimeMillis() / 1000}")
        if (!r.ok) throw problem(r)
        return JsonCodec.statusFromJson(r.json)
    }

    override suspend fun start(force: Boolean, minutes: Int): StartResult {
        val r = call("/api/pump/start", "POST", JSONObject().put("force", force).put("minutes", minutes).toString())
        if (r.ok) return StartResult.Started
        val need = r.json.optString("needConfirm", "")
        if (r.code == 409 && need.isNotBlank()) {
            return StartResult.NeedConfirm(need, r.json.optString("message", ""), r.json.optInt("maxMinutes", 5))
        }
        throw problem(r)
    }

    override suspend fun stop() { post("/api/pump/stop") }

    override suspend fun setAuto(enabled: Boolean) { post("/api/auto", JSONObject().put("enabled", enabled)) }

    override suspend fun getConfig(): ControllerConfig {
        val r = call("/api/settings")
        if (!r.ok) throw problem(r)
        return JsonCodec.configFromJson(r.json)
    }

    override suspend fun saveConfig(config: ControllerConfig): ControllerConfig {
        val r = call("/api/settings", "POST", JsonCodec.configToJson(config))
        if (!r.ok) throw problem(r)
        return r.json.optJSONObject("settings")?.let { JsonCodec.configFromJson(it) } ?: config
    }

    /** Sends only tank 2's numbers, so it can never disturb the pump settings. */
    override suspend fun saveTank2(config: Tank2Config): ControllerConfig {
        val r = post("/api/settings", JSONObject().put("t2", JsonCodec.tank2ToJson(config)))
        return r.json.optJSONObject("settings")?.let { JsonCodec.configFromJson(it) } ?: getConfig()
    }

    override suspend fun resetConfig() { post("/api/settings/reset") }

    override suspend fun assumePump(on: Boolean) { post("/api/pump/assume", JSONObject().put("on", on)) }

    override suspend fun clearAlarm() { post("/api/alarm/clear") }

    override suspend fun testOffPress() { post("/api/servo/test-off") }

    override suspend fun controllerLog(): List<ControllerLogEntry> {
        val r = call("/api/log")
        if (!r.ok) throw problem(r)
        return JsonCodec.logFromJson(r.json)
    }

    override suspend fun history(sinceS: Long): LevelHistory {
        // a full week is ~40 KB: give slow (remote) links a little more time
        val t = transport.copy(readMs = maxOf(transport.readMs, 10000))
        suspend fun piece(since: Long): JSONObject {
            val r = call("/api/history?since=$since", t = t)
            if (r.code == 404) throw NoHistoryError()
            if (!r.ok) throw problem(r)
            return r.json
        }
        var j = piece(sinceS)
        var all = LevelHistory.fromJson(j)
        // through the internet server a long history comes in pieces
        var left = 12
        while (j.optBoolean("more", false) && all.points.isNotEmpty() && left-- > 0) {
            val from = all.points.last().t + 1
            j = piece(from)
            val next = LevelHistory.fromJson(j)
            all = all.copy(points = all.points + next.points)
        }
        return all
    }

    // ---- set-up things the boards only answer on the home network

    /** Name and password of the roof board's hotspot. */
    suspend fun hotspot(): Pair<String, String> {
        val r = call("/api/ap")
        if (!r.ok) throw problem(r)
        return r.json.optString("ssid", "") to r.json.optString("pass", "")
    }

    /** Which server pairing this board has. */
    suspend fun cloudId(): String {
        val r = call("/api/cloud")
        if (!r.ok) throw problem(r)
        return r.json.optString("id", "")
    }

    /** Gives the board its server and key; null switches its internet link off. */
    suspend fun setCloud(p: Pairing?) {
        post("/api/cloud", JSONObject().put("url", p?.url ?: "").put("key", p?.deviceKey ?: "").put("id", p?.id ?: ""))
    }

    companion object {
        /** Asks the server itself: true = up and the code is right, false = wrong code, null = no answer. */
        suspend fun pingServer(p: Pairing): Boolean? = runCatching {
            val r = HttpPumpDevice(p.url, p.appKey).call("/app/ping", t = Transport(null, 8000, 8000))
            when { r.ok && r.json.optString("service") == "aquatank-relay" -> true; r.code == 401 -> false; else -> null }
        }.getOrNull()

        /** The freshest reading the server still has, with its age in seconds. For when both boards are offline. */
        suspend fun lastKnown(p: Pairing): Pair<DeviceStatus, Long>? = Board.entries.mapNotNull { b ->
            runCatching {
                val r = HttpPumpDevice("${p.url}/d/${b.path}", p.appKey).call("/last", t = Transport(null, 6000, 8000))
                if (!r.ok) null else JsonCodec.statusFromJson(r.json.getJSONObject("status")) to r.json.getLong("ageS")
            }.getOrNull()
        }.minByOrNull { it.second }

        const val CONTROLLER_ID = "tank-pump-controller"

        /** Quick check used by the search: is there an AquaTank controller at [ip]? */
        suspend fun isController(ip: String, network: Network? = null, timeoutMs: Int = 700): Boolean =
            HttpPumpDevice(ip).hello(Transport(network, timeoutMs, timeoutMs + 300))
    }
}

/**
 * A fake tank + controller so the whole app can be tried without hardware.
 * Uses the same rules as the real firmware (distances in cm, confirm prompts, auto start/stop).
 */
class DemoPumpDevice : PumpDevice {
    private var config = ControllerConfig(handDetect = true, otherPipeMaxPct = 93, tank2 = Tank2Config(true, 130f, 30f, 180f, 25))
    private var dist2 = 62f
    private var fill2 = false
    private var dist = 95f
    private var pump = false
    private var pumpSince = 0L
    private var reason = ""
    private var forcedUntil = 0L
    private var startDist = -1f
    private var lowSince = 0L
    private var alarm: String? = null
    private var last = System.currentTimeMillis()
    private val bootedAt = System.currentTimeMillis()
    private var usageBurstUntil = 0L
    private val log = ArrayDeque<ControllerLogEntry>()

    private fun addLog(text: String) {
        log.addFirst(ControllerLogEntry(System.currentTimeMillis() / 1000, (System.currentTimeMillis() - bootedAt) / 1000, text))
        while (log.size > 40) log.removeLast()
    }

    private fun turnOn(why: String) {
        pump = true; pumpSince = System.currentTimeMillis(); reason = why; startDist = dist
        addLog("Pump ON ($why)")
    }

    private fun turnOff(why: String) {
        if (pump) addLog("Pump OFF ($why)")
        pump = false; forcedUntil = 0L; reason = why
    }

    @Synchronized
    private fun tick() {
        val now = System.currentTimeMillis()
        val dt = ((now - last) / 1000f).coerceIn(0f, 10f)
        last = now
        if (now > usageBurstUntil && Random.nextFloat() < 0.012f) usageBurstUntil = now + Random.nextLong(5_000, 12_000)
        val drainCmPerS = 0.06f + if (now < usageBurstUntil) 0.5f else 0f
        val fillCmPerS = if (pump) 0.9f else 0f
        dist = (dist + (drainCmPerS - fillCmPerS) * dt).coerceIn(15f, config.emptyCm)

        // tank 2: slowly used, refilled by something the app doesn't control
        config.tank2?.let { t ->
            if (dist2 >= t.emptyCm - 20f) fill2 = true
            if (dist2 <= t.fullCm + 2f) fill2 = false
            dist2 = (dist2 + (if (fill2) -0.25f else 0.04f) * dt).coerceIn(20f, t.emptyCm)
        }

        val c = config
        val forced = forcedUntil > now
        if (pump) {
            if (forcedUntil != 0L && !forced) turnOff("forced run time over")
            else if (!forced && dist <= c.stopCm) turnOff("tank full")
        } else if (c.autoEnabled && alarm == null) {
            if (dist >= c.startCm) {
                if (lowSince == 0L) lowSince = now
                if (now - lowSince >= c.startConfirmS * 1000L) { turnOn("auto, level low"); lowSince = 0L }
            } else lowSince = 0L
        }
    }

    override suspend fun status(): DeviceStatus {
        delay(60)
        tick()
        synchronized(this) {
            val c = config
            val now = System.currentTimeMillis()
            val close = dist < 25f
            val runMin = (now - pumpSince) / 60_000f
            val pending = if (!pump && c.autoEnabled && lowSince != 0L) {
                "Starting (low) in ${((c.startConfirmS * 1000L - (now - lowSince)) / 1000 + 1).coerceAtLeast(1)} s"
            } else ""
            return DeviceStatus(
                pumpOn = pump,
                runningS = if (pump) (now - pumpSince) / 1000 else 0,
                reason = reason,
                forced = forcedUntil > now,
                forcedLeftS = ((forcedUntil - now) / 1000).coerceAtLeast(0),
                scheduleLeftS = 0,
                busy = false,
                riseCmPerMin = if (pump && runMin >= 0.2f) (startDist - dist) / runMin else null,
                distCm = if (close) null else dist,
                sensorState = if (close) SensorState.CLOSE else SensorState.OK,
                usable = !close,
                levelPct = if (close) 100f else levelPctFor(dist, c.emptyCm, c.fullCm),
                waterCm = if (close) null else (c.emptyCm - dist).coerceAtLeast(0f),
                sensorAgeS = 1,
                spreadCm = 0.6f,
                goodPings = 14,
                sensorRssi = -67,
                sensorOnline = true,
                autoEnabled = c.autoEnabled,
                pending = pending,
                quietNow = false,
                alarm = alarm,
                uptimeSec = (now - bootedAt) / 1000,
                rssi = -55 + Random.nextInt(-3, 4),
                emptyCm = c.emptyCm, fullCm = c.fullCm, startCm = c.startCm, stopCm = c.stopCm,
                nearCm = c.nearCm, overrideMaxMin = c.overrideMaxMin,
                tank2 = c.tank2?.let { t ->
                    val pct = levelPctFor(dist2, t.emptyCm, t.fullCm)
                    Tank2Status(
                        config = t, present = true, online = true, sensorState = SensorState.OK,
                        distCm = dist2, levelPct = pct, ageS = 1, spreadCm = 0.5f, goodPings = 14,
                        rateCmH = if (fill2) 22f else -3.5f, low = t.enabled && pct <= t.lowPct,
                    )
                },
                firmware = "demo",
            )
        }
    }

    override suspend fun start(force: Boolean, minutes: Int): StartResult {
        delay(150)
        tick()
        synchronized(this) {
            val c = config
            if (pump) throw ControllerError("Pump is already running")
            val full = dist <= c.fullCm
            val near = !full && dist <= c.fullCm + c.nearCm
            if (!force && full) return StartResult.NeedConfirm("full", "Tank is already full. Continuing WILL make the tank overflow.", c.overrideMaxMin)
            if (!force && near) return StartResult.NeedConfirm("near", "Tank is nearly full (${dist.toInt()} cm). It will stop automatically at full.", c.overrideMaxMin)
            if (full) {
                forcedUntil = System.currentTimeMillis() + minutes.coerceIn(1, c.overrideMaxMin) * 60_000L
                turnOn("manual, forced ${minutes.coerceIn(1, c.overrideMaxMin)} min")
            } else turnOn("manual")
            return StartResult.Started
        }
    }

    override suspend fun stop() { delay(150); synchronized(this) { turnOff("manual") } }
    override suspend fun setAuto(enabled: Boolean) { delay(80); synchronized(this) { config = config.copy(autoEnabled = enabled) } }
    override suspend fun getConfig(): ControllerConfig { delay(80); return config }
    override suspend fun saveConfig(config: ControllerConfig): ControllerConfig {
        delay(200)
        config.validate()?.let { throw ControllerError(it) }
        this.config = config.copy(tank2 = config.tank2 ?: this.config.tank2)
        addLog("Settings saved")
        return this.config
    }
    override suspend fun saveTank2(config: Tank2Config): ControllerConfig {
        delay(200)
        config.validate()?.let { throw ControllerError(it) }
        this.config = this.config.copy(tank2 = config)
        addLog("Settings saved")
        return this.config
    }
    override suspend fun resetConfig() { delay(100); config = ControllerConfig(handDetect = true, otherPipeMaxPct = 93, tank2 = config.tank2); addLog("Settings reset to defaults") }
    override suspend fun assumePump(on: Boolean) { synchronized(this) { pump = on; if (on) { pumpSince = System.currentTimeMillis(); startDist = dist; reason = "set from app" } } }
    override suspend fun clearAlarm() { alarm = null }
    override suspend fun testOffPress() { delay(150); synchronized(this) { turnOff("test press") } }
    override suspend fun controllerLog(): List<ControllerLogEntry> = synchronized(this) { log.toList() }

    /** A made-up week: daily usage, auto refills, a morning schedule, the other pipe and one hand start. */
    override suspend fun history(sinceS: Long): LevelHistory {
        delay(150)
        val step = 300L
        val now = System.currentTimeMillis() / 1000 / step * step
        val start = now - 7 * 24 * 3600L
        val pts = ArrayList<HistoryPoint>()
        val evs = ArrayList<PumpEventRec>()
        var dist = 70f
        var d2 = 60f
        var filling2 = false
        var pumpSrc: PumpSource? = null
        val rnd = java.util.Random(7)
        var t = start
        while (t <= now) {
            val hour = ((t + 19800) % 86400) / 3600.0
            val day = ((t - start) / 86400).toInt()
            // water used through the day
            val use = when { hour in 6.0..9.0 -> 0.9f; hour in 18.0..21.0 -> 0.7f; hour in 9.0..18.0 -> 0.3f; else -> 0.05f }
            dist += use * (0.6f + rnd.nextFloat() * 0.8f)
            // the other pipe runs early morning on alternate days, stops by itself around 92%
            // tank 2: used in the day, refilled every other evening
            if (hour in 20.0..20.1 && day % 2 == 0) filling2 = true
            d2 += use * 0.55f * (0.6f + rnd.nextFloat() * 0.8f)
            if (filling2) { d2 -= 3.4f; if (d2 <= 33f) filling2 = false }
            d2 = d2.coerceIn(30f, 128f)
            val off = hour >= 22.5 || hour < 5.5          // controller switched off at night
            val otherOn = day % 2 == 1 && hour in 4.5..6.0 && levelPctFor(dist, 150f, 40f) < 92f
            if (otherOn) dist -= 1.1f
            // pump: auto when low, a 6:30 schedule on day 3, a hand start on day 5 evening
            if (pumpSrc == null) {
                pumpSrc = when {
                    dist >= 110f -> PumpSource.AUTO
                    day == 3 && hour in 6.5..6.6 -> PumpSource.SCHEDULE
                    day == 5 && hour in 17.0..17.1 -> PumpSource.HAND
                    day == 6 && hour in 12.0..12.1 -> PumpSource.APP
                    else -> null
                }
                pumpSrc?.let { evs += PumpEventRec(t, true, it) }
            }
            if (pumpSrc != null) {
                dist -= 7.5f
                if (dist <= 40f) {
                    dist = 40f + rnd.nextFloat() * 0.4f
                    evs += PumpEventRec(t + 120, false, PumpSource.FULL); pumpSrc = null
                    pts += HistoryPoint(t, dist, true, evs[evs.size - 2].source, d2); t += step; continue
                }
            }
            dist = dist.coerceIn(39f, 148f)
            pts += HistoryPoint(t, dist + (rnd.nextFloat() - 0.5f) * 0.4f, pumpSrc != null, pumpSrc ?: PumpSource.NONE, d2 + (rnd.nextFloat() - 0.5f) * 0.3f, off && pumpSrc == null)
            t += step
        }
        return LevelHistory(step.toInt(), 150f, 40f, pts.filter { it.t >= sinceS }, evs.filter { it.t >= sinceS }, config.tank2)
    }
}
