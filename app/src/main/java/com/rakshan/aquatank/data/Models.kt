package com.rakshan.aquatank.data

import org.json.JSONArray
import org.json.JSONObject

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Turn the pump on at [minuteOfDay] (0..1439) for [durationMin] minutes, every day. Runs on the controller. */
data class PumpSchedule(
    val id: Long,
    val minuteOfDay: Int,
    val durationMin: Int,
    val enabled: Boolean = true,
)

/** A daily notification, e.g. "Clean the tank filter". Runs on the phone. */
data class Reminder(
    val id: Long,
    val minuteOfDay: Int,
    val text: String,
    val enabled: Boolean = true,
)

/** Settings that live on the phone only. */
data class AppSettings(
    val deviceIp: String = "",
    val demoMode: Boolean = true,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    // 450 cm diameter tank, water up to the full mark = 150 cm - 40 cm = 110 cm deep: π × 2.25² × 1.10 m³ ≈ 17,495 L
    val tankLiters: Int = 17495,
    val alertsEnabled: Boolean = true,
    val reminders: List<Reminder> = emptyList(),
    val tank1Name: String = "Tank 1",
    val tank2Name: String = "Tank 2",
    val tank2LowAlerts: Boolean = true,
    val tank2FullAlerts: Boolean = false,
    /** Check the tanks every 15 minutes even when the app is closed. */
    val backgroundCheck: Boolean = true,
    /** The roof board's address on the home network. Learned from the ground board. */
    val roofIp: String = "",
    /** Pairing code of the internet server, "" = not used. */
    val pairingCode: String = "",
    /** The hotspot the roof board opens when the home Wi-Fi is gone. Learned from the roof board. */
    val hotspotSsid: String = "",
    val hotspotPass: String = "",
) {
    val pairing: Pairing? get() = Pairing.parse(pairingCode)

    /** There is at least one way to look for the boards. */
    val configured: Boolean get() = deviceIp.isNotBlank() || pairingCode.isNotBlank()
}

/** A board's link to the internet server. [id] says which pairing it uses, "" = none. */
data class CloudState(val on: Boolean, val up: Boolean, val badKey: Boolean, val id: String)

/**
 * The second tank's shape, stored on the ground ESP32. It is display only: nothing switches a pump for it.
 * Same convention as tank 1: distances run from the sensor down to the water.
 */
data class Tank2Config(
    val enabled: Boolean = false,
    val emptyCm: Float = 150f,
    val fullCm: Float = 30f,
    val diaCm: Float = 150f,
    val lowPct: Int = 25,
) {
    /** Depth of the water when the tank is full. */
    val depthCm: Float get() = emptyCm - fullCm
    val litresPerCm: Float get() = (Math.PI * diaCm * diaCm / 4 / 1000).toFloat()
    val capacityL: Float get() = litresPerCm * depthCm

    fun validate(): String? = when {
        fullCm < 20f -> "Full distance can't be under 20 cm (the sensor can't see that close)"
        emptyCm < fullCm + 5f -> "Empty distance must be at least 5 cm more than the full distance"
        emptyCm > 450f -> "The sensor can't measure past 450 cm"
        diaCm < 20f || diaCm > 2000f -> "Diameter must be 20–2000 cm"
        lowPct !in 1..90 -> "Low level must be 1–90%"
        else -> null
    }
}

/**
 * Settings that live on the ground-floor ESP32 (GET/POST /api/settings).
 * All distances are measured by the sensor, in cm from the sensor face down to the water:
 * a BIGGER number means LESS water.
 */
data class ControllerConfig(
    val emptyCm: Float = 150f,
    val fullCm: Float = 40f,
    val startCm: Float = 110f,
    val stopCm: Float = 40f,
    val nearCm: Float = 10f,
    val startConfirmS: Int = 30,
    val stopConfirmS: Int = 5,
    val autoEnabled: Boolean = true,
    val maxRunMin: Int = 180,
    val noRiseMin: Int = 20,
    val noRiseCm: Float = 2f,
    val sensorTimeoutS: Int = 60,
    val overrideMaxMin: Int = 5,
    val quietEnabled: Boolean = false,
    val quietStart: Int = 22 * 60,
    val quietEnd: Int = 6 * 60,
    val restAngle: Int = 120,
    val pressOnAngle: Int = 17,
    val pressOffAngle: Int = 17,
    val pressHoldMs: Int = 800,
    val buzzerEnabled: Boolean = true,
    val schedules: List<PumpSchedule> = emptyList(),
    /** Firmware 1.4+: notice a pump started by hand. Null = older controller without the setting. */
    val handDetect: Boolean? = null,
    /** Firmware 1.4+: the other pipe fills up to about this %; a rise past it is a hand start. */
    val otherPipeMaxPct: Int? = null,
    /** Firmware 2.0+: the second tank. Null = older controller. */
    val tank2: Tank2Config? = null,
) {
    /** Same rules the firmware checks, so mistakes are caught before sending. Null = OK. */
    fun validate(): String? = when {
        fullCm < 20f -> "Full distance can't be under 20 cm (the sensor can't see that close)"
        fullCm >= emptyCm -> "Full distance must be less than the empty distance"
        stopCm < fullCm - 5f || stopCm >= startCm -> "Auto stop must be near the full distance and below auto start"
        startCm <= stopCm + 5f || startCm > emptyCm -> "Auto start must be between auto stop and empty"
        nearCm < 0f || nearCm > 50f -> "Nearly-full band must be 0–50 cm"
        startConfirmS !in 5..600 -> "Start confirm time must be 5–600 s"
        stopConfirmS !in 1..60 -> "Stop confirm time must be 1–60 s"
        maxRunMin !in 1..600 -> "Longest run must be 1–600 min"
        noRiseMin !in 2..120 -> "No-rise time must be 2–120 min"
        noRiseCm <= 0f || noRiseCm > 50f -> "No-rise distance must be 0.5–50 cm"
        sensorTimeoutS !in 15..600 -> "Sensor timeout must be 15–600 s"
        overrideMaxMin !in 1..30 -> "Forced run limit must be 1–30 min"
        restAngle !in 0..180 || pressOnAngle !in 0..180 || pressOffAngle !in 0..180 -> "Servo angles must be 0–180°"
        pressHoldMs !in 200..3000 -> "Press hold must be 200–3000 ms"
        schedules.size > 6 -> "At most 6 schedules"
        otherPipeMaxPct != null && otherPipeMaxPct !in 50..99 -> "Other-pipe level must be 50–99%"
        tank2?.validate() != null -> "Tank 2: " + tank2.validate()
        schedules.any { it.durationMin !in 1..240 } -> "Schedule length must be 1–240 min"
        else -> null
    }
}

/** Fill level 0..100 % for a sensor distance, using the controller's empty/full distances. */
fun levelPctFor(distCm: Float, emptyCm: Float, fullCm: Float): Float {
    if (emptyCm <= fullCm) return 0f
    return ((emptyCm - distCm) / (emptyCm - fullCm) * 100f).coerceIn(0f, 100f)
}

enum class SensorState(val label: String) {
    OK("OK"),
    CLOSE("Water above full mark"),
    NO_ECHO("No echo"),
    UNSTABLE("Unstable reading"),
    STARTING("Starting"),
    NONE("Not connected");

    companion object {
        fun from(s: String?): SensorState = when (s) {
            "ok" -> OK
            "close" -> CLOSE
            "noecho" -> NO_ECHO
            "unstable" -> UNSTABLE
            "starting" -> STARTING
            else -> NONE
        }
    }
}

/** What the ESP32 reports from GET /api/status. */
data class DeviceStatus(
    val pumpOn: Boolean,
    val runningS: Long,
    val reason: String,
    val forced: Boolean,
    val forcedLeftS: Long,
    val scheduleLeftS: Long,
    val busy: Boolean,
    val riseCmPerMin: Float?,       // null until the pump has run a couple of minutes
    val distCm: Float?,             // sensor → water, null when there's no usable reading
    val sensorState: SensorState,
    val usable: Boolean,            // the controller trusts this reading
    val levelPct: Float?,           // 0..100, null when unknown
    val waterCm: Float?,            // depth of water in the tank
    val sensorAgeS: Long?,
    val spreadCm: Float,
    val goodPings: Int,
    val sensorRssi: Int?,
    val sensorOnline: Boolean,
    val autoEnabled: Boolean,
    val pending: String,            // e.g. "Starting (low) in 12 s"
    val quietNow: Boolean,
    val alarm: String?,
    val uptimeSec: Long,
    val rssi: Int?,
    val emptyCm: Float,
    val fullCm: Float,
    val startCm: Float,
    val stopCm: Float,
    val nearCm: Float,
    val overrideMaxMin: Int,
    /** Null = the controller's firmware is older than 2.0. */
    val tank2: Tank2Status? = null,
    val firmware: String = "",
    /** Last time (epoch s) the roof board filled a gap in the history; 0 = not since the controller started. */
    val filledAt: Long = 0,
    /** Came straight from the roof board: levels only, nothing in here about the pump is real. */
    val fromRoof: Boolean = false,
    /** Roof board only: it still uses default tank sizes because it never heard from the ground board. */
    val sizesKnown: Boolean = true,
    /** Roof board only: whether it can reach the ground board right now. */
    val groundOnline: Boolean = false,
    /** Ground board only: where the roof board is on the home network. */
    val roofIp: String = "",
    /** This board's link to the internet server; null = firmware older than 2.1. */
    val cloud: CloudState? = null,
)

/** The second tank, as reported by the controller. */
data class Tank2Status(
    val config: Tank2Config,
    val present: Boolean,           // the roof board knows about a second sensor (roof firmware 2.0+)
    val online: Boolean,
    val sensorState: SensorState,
    val distCm: Float?,
    val levelPct: Float?,
    val ageS: Long?,
    val spreadCm: Float,
    val goodPings: Int,
    /** cm per hour, + = filling. Null until the controller has watched for 10 minutes. */
    val rateCmH: Float?,
    val low: Boolean,
) {
    val litres: Float? get() = levelPct?.let { it / 100f * config.capacityL }

    /** Litres per hour, + = filling. Slow drift below the sensor's accuracy counts as 0. */
    val rateLph: Float? get() = rateCmH?.let { if (kotlin.math.abs(it) < 1.5f) 0f else it * config.litresPerCm }
}

/** Result of asking the controller to start the pump. */
sealed class StartResult {
    data object Started : StartResult()

    /** The controller wants an explicit "yes" first. [kind] is "full", "nosensor" or "near". */
    data class NeedConfirm(val kind: String, val message: String, val maxMinutes: Int) : StartResult()
}

data class ControllerLogEntry(val epochSec: Long, val uptimeSec: Long, val text: String)

enum class EventKind { PUMP, ALERT, INFO, ERROR }

data class LogEvent(val id: Long, val timeMs: Long, val text: String, val kind: EventKind)

data class LevelPoint(val timeMs: Long, val level: Float)

object JsonCodec {
    fun remindersToJson(list: List<Reminder>): String = JSONArray().apply {
        list.forEach {
            put(JSONObject().put("id", it.id).put("m", it.minuteOfDay).put("t", it.text).put("e", it.enabled))
        }
    }.toString()

    fun remindersFromJson(raw: String?): List<Reminder> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Reminder(o.getLong("id"), o.getInt("m"), o.optString("t", "Reminder"), o.optBoolean("e", true))
            }
        }.getOrDefault(emptyList())
    }

    fun configToJson(c: ControllerConfig): String = JSONObject()
        .put("emptyCm", c.emptyCm.toDouble())
        .put("fullCm", c.fullCm.toDouble())
        .put("startCm", c.startCm.toDouble())
        .put("stopCm", c.stopCm.toDouble())
        .put("nearCm", c.nearCm.toDouble())
        .put("startConfirmS", c.startConfirmS)
        .put("stopConfirmS", c.stopConfirmS)
        .put("autoEnabled", c.autoEnabled)
        .put("maxRunMin", c.maxRunMin)
        .put("noRiseMin", c.noRiseMin)
        .put("noRiseCm", c.noRiseCm.toDouble())
        .put("sensorTimeoutS", c.sensorTimeoutS)
        .put("overrideMaxMin", c.overrideMaxMin)
        .put("quietEnabled", c.quietEnabled)
        .put("quietStart", c.quietStart)
        .put("quietEnd", c.quietEnd)
        .put("restAngle", c.restAngle)
        .put("pressOnAngle", c.pressOnAngle)
        .put("pressOffAngle", c.pressOffAngle)
        .put("pressHoldMs", c.pressHoldMs)
        .put("buzzerEnabled", c.buzzerEnabled)
        .apply {
            c.handDetect?.let { put("handDetect", it) }
            c.otherPipeMaxPct?.let { put("otherPipeMaxPct", it) }
            c.tank2?.let { put("t2", tank2ToJson(it)) }
        }
        .put("schedules", JSONArray().apply {
            c.schedules.forEach { put(JSONObject().put("m", it.minuteOfDay).put("d", it.durationMin).put("e", it.enabled)) }
        })
        .toString()

    fun tank2ToJson(t: Tank2Config): JSONObject = JSONObject()
        .put("enabled", t.enabled)
        .put("emptyCm", t.emptyCm.toDouble())
        .put("fullCm", t.fullCm.toDouble())
        .put("diaCm", t.diaCm.toDouble())
        .put("lowPct", t.lowPct)

    fun tank2ConfigFrom(o: JSONObject): Tank2Config {
        val d = Tank2Config()
        return Tank2Config(
            enabled = o.optBoolean("enabled", false),
            emptyCm = o.optDouble("emptyCm", d.emptyCm.toDouble()).toFloat(),
            fullCm = o.optDouble("fullCm", d.fullCm.toDouble()).toFloat(),
            diaCm = o.optDouble("diaCm", d.diaCm.toDouble()).toFloat(),
            lowPct = o.optInt("lowPct", d.lowPct),
        )
    }

    private fun tank2StatusFrom(o: JSONObject): Tank2Status {
        val dist = o.optDouble("dist", -1.0).toFloat()
        val pct = o.optDouble("percent", -1.0).toFloat()
        return Tank2Status(
            config = tank2ConfigFrom(o),
            present = o.optBoolean("present", false),
            online = o.optBoolean("online", false),
            sensorState = SensorState.from(o.optString("state", "none")),
            distCm = dist.takeIf { it > 0f },
            levelPct = pct.takeIf { it >= 0f },
            ageS = o.optLong("ageS", -1).takeIf { it >= 0 },
            spreadCm = o.optDouble("spread", 0.0).toFloat(),
            goodPings = o.optInt("good", 0),
            rateCmH = if (o.has("rateCmH")) o.optDouble("rateCmH", 0.0).toFloat() else null,
            low = o.optBoolean("low", false),
        )
    }

    fun configFromJson(o: JSONObject): ControllerConfig {
        val d = ControllerConfig()
        val sch = o.optJSONArray("schedules")
        val schedules = if (sch == null) emptyList() else (0 until sch.length()).map { i ->
            val e = sch.getJSONObject(i)
            // ids only matter inside the app; derive a stable one from the content
            PumpSchedule(
                id = (e.optInt("m") * 1000L + e.optInt("d")) * 10 + i,
                minuteOfDay = e.optInt("m"),
                durationMin = e.optInt("d", 10),
                enabled = e.optBoolean("e", true),
            )
        }
        return ControllerConfig(
            emptyCm = o.optDouble("emptyCm", d.emptyCm.toDouble()).toFloat(),
            fullCm = o.optDouble("fullCm", d.fullCm.toDouble()).toFloat(),
            startCm = o.optDouble("startCm", d.startCm.toDouble()).toFloat(),
            stopCm = o.optDouble("stopCm", d.stopCm.toDouble()).toFloat(),
            nearCm = o.optDouble("nearCm", d.nearCm.toDouble()).toFloat(),
            startConfirmS = o.optInt("startConfirmS", d.startConfirmS),
            stopConfirmS = o.optInt("stopConfirmS", d.stopConfirmS),
            autoEnabled = o.optBoolean("autoEnabled", d.autoEnabled),
            maxRunMin = o.optInt("maxRunMin", d.maxRunMin),
            noRiseMin = o.optInt("noRiseMin", d.noRiseMin),
            noRiseCm = o.optDouble("noRiseCm", d.noRiseCm.toDouble()).toFloat(),
            sensorTimeoutS = o.optInt("sensorTimeoutS", d.sensorTimeoutS),
            overrideMaxMin = o.optInt("overrideMaxMin", d.overrideMaxMin),
            quietEnabled = o.optBoolean("quietEnabled", d.quietEnabled),
            quietStart = o.optInt("quietStart", d.quietStart),
            quietEnd = o.optInt("quietEnd", d.quietEnd),
            restAngle = o.optInt("restAngle", d.restAngle),
            pressOnAngle = o.optInt("pressOnAngle", d.pressOnAngle),
            pressOffAngle = o.optInt("pressOffAngle", d.pressOffAngle),
            pressHoldMs = o.optInt("pressHoldMs", d.pressHoldMs),
            buzzerEnabled = o.optBoolean("buzzerEnabled", d.buzzerEnabled),
            schedules = schedules,
            handDetect = if (o.has("handDetect")) o.optBoolean("handDetect") else null,
            otherPipeMaxPct = if (o.has("otherPipeMaxPct")) o.optInt("otherPipeMaxPct") else null,
            tank2 = o.optJSONObject("t2")?.let { tank2ConfigFrom(it) },
        )
    }

    fun statusFromJson(j: JSONObject): DeviceStatus {
        val p = j.optJSONObject("pump") ?: JSONObject()
        val l = j.optJSONObject("level") ?: JSONObject()
        val a = j.optJSONObject("auto") ?: JSONObject()
        val t = j.optJSONObject("thresholds") ?: JSONObject()
        val usable = l.optBoolean("usable", false)
        val dist = l.optDouble("dist", -1.0).toFloat()
        val pct = l.optDouble("percent", -1.0).toFloat()
        val water = l.optDouble("waterCm", -1.0).toFloat()
        val rise = p.optDouble("riseCmPerMin", -1.0).toFloat()
        val age = l.optLong("ageS", -1)
        return DeviceStatus(
            pumpOn = p.optBoolean("on", false),
            runningS = p.optLong("runningS", 0),
            reason = p.optString("reason", ""),
            forced = p.optBoolean("forced", false),
            forcedLeftS = p.optLong("forcedLeftS", 0),
            scheduleLeftS = p.optLong("scheduleLeftS", 0),
            busy = p.optBoolean("busy", false),
            riseCmPerMin = if (rise > -1f) rise else null,
            distCm = if (usable && dist > 0f) dist else null,
            sensorState = SensorState.from(l.optString("state", "none")),
            usable = usable,
            levelPct = if (pct >= 0f) pct else null,
            waterCm = if (water >= 0f) water else null,
            sensorAgeS = if (age >= 0) age else null,
            spreadCm = l.optDouble("spread", 0.0).toFloat(),
            goodPings = l.optInt("good", 0),
            sensorRssi = l.optInt("sensorRssi", 0).takeIf { it != 0 },
            sensorOnline = l.optBoolean("online", false),
            autoEnabled = a.optBoolean("enabled", true),
            pending = a.optString("pending", ""),
            quietNow = a.optBoolean("quietNow", false),
            alarm = j.optString("alarm", "").ifBlank { null },
            uptimeSec = j.optLong("uptimeS", 0),
            rssi = j.optInt("rssi", 0).takeIf { it != 0 },
            emptyCm = t.optDouble("emptyCm", 150.0).toFloat(),
            fullCm = t.optDouble("fullCm", 40.0).toFloat(),
            startCm = t.optDouble("startCm", 110.0).toFloat(),
            stopCm = t.optDouble("stopCm", 40.0).toFloat(),
            nearCm = t.optDouble("nearCm", 10.0).toFloat(),
            overrideMaxMin = t.optInt("overrideMaxMin", 5),
            tank2 = j.optJSONObject("tank2")?.let { tank2StatusFrom(it) },
            firmware = j.optString("fw", ""),
            filledAt = j.optLong("filledAt", 0),
            fromRoof = j.optString("source", "") == "roof",
            sizesKnown = j.optBoolean("sizesKnown", true),
            groundOnline = j.optBoolean("groundOnline", false),
            roofIp = j.optString("roofIp", ""),
            cloud = j.optJSONObject("cloud")?.let {
                CloudState(it.optBoolean("on", false), it.optBoolean("up", false), it.optBoolean("badKey", false), it.optString("id", ""))
            },
        )
    }

    fun logFromJson(j: JSONObject): List<ControllerLogEntry> {
        val a = j.optJSONArray("entries") ?: return emptyList()
        return (0 until a.length()).map { i ->
            val e = a.getJSONObject(i)
            ControllerLogEntry(e.optLong("t", 0), e.optLong("up", 0), e.optString("msg", ""))
        }
    }
}
