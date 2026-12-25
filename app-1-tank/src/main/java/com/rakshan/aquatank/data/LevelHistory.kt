package com.rakshan.aquatank.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Who started or stopped the pump. Codes match the ground ESP32 (firmware 1.4+). */
enum class PumpSource(val code: Int, val label: String) {
    NONE(0, "—"),
    APP(1, "App"),
    AUTO(2, "Auto"),
    SCHEDULE(3, "Schedule"),
    FORCED(4, "Forced (app)"),
    HAND(5, "Hand start"),
    MARKED(6, "Marked in app"),
    FULL(7, "Tank full"),
    SAFETY(8, "Safety stop"),
    GUARD(9, "Overflow guard"),
    STARTUP(10, "Controller restart");

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: NONE
    }
}

/** One 5-minute slot: average distance (null = no reading) and whether the pump ran in it. */
data class HistoryPoint(val t: Long, val distCm: Float?, val pumpOn: Boolean, val source: PumpSource)

data class PumpEventRec(val t: Long, val on: Boolean, val source: PumpSource)

data class LevelHistory(
    val stepS: Int = 300,
    val emptyCm: Float = 150f,
    val fullCm: Float = 40f,
    val points: List<HistoryPoint> = emptyList(),
    val events: List<PumpEventRec> = emptyList(),
) {
    fun pctOf(distCm: Float): Float = levelPctFor(distCm, emptyCm, fullCm)

    /** Adds newer data, replacing points/events with the same time. Drops anything older than [keepS]. */
    fun merge(newer: LevelHistory, nowS: Long, keepS: Long = KEEP_S): LevelHistory {
        val cutoff = nowS - keepS
        val pts = (points.associateBy { it.t } + newer.points.associateBy { it.t })
            .values.filter { it.t >= cutoff }.sortedBy { it.t }
        val evs = (events.associateBy { it.t * 2 + if (it.on) 1 else 0 } + newer.events.associateBy { it.t * 2 + if (it.on) 1 else 0 })
            .values.filter { it.t >= cutoff }.sortedBy { it.t }
        return LevelHistory(newer.stepS, newer.emptyCm, newer.fullCm, pts, evs)
    }

    val lastT: Long get() = maxOf(points.lastOrNull()?.t ?: 0L, events.lastOrNull()?.t ?: 0L)

    companion object {
        /** The phone keeps up to 30 days, even though the controller only holds 7. */
        const val KEEP_S = 30L * 24 * 3600

        fun fromJson(o: JSONObject): LevelHistory {
            val pts = o.optJSONArray("points") ?: JSONArray()
            val evs = o.optJSONArray("events") ?: JSONArray()
            return LevelHistory(
                stepS = o.optInt("step", 300),
                emptyCm = o.optDouble("emptyCm", 150.0).toFloat(),
                fullCm = o.optDouble("fullCm", 40.0).toFloat(),
                points = (0 until pts.length()).mapNotNull { i ->
                    val a = pts.optJSONArray(i) ?: return@mapNotNull null
                    val mm = a.optInt(1)
                    val flags = a.optInt(2)
                    HistoryPoint(a.optLong(0), if (mm > 0) mm / 10f else null, flags and 1 == 1, PumpSource.of(flags shr 4))
                },
                events = (0 until evs.length()).mapNotNull { i ->
                    val a = evs.optJSONArray(i) ?: return@mapNotNull null
                    PumpEventRec(a.optLong(0), a.optInt(1) == 1, PumpSource.of(a.optInt(2)))
                },
            )
        }

        fun toJson(h: LevelHistory): JSONObject = JSONObject()
            .put("step", h.stepS).put("emptyCm", h.emptyCm.toDouble()).put("fullCm", h.fullCm.toDouble())
            .put("points", JSONArray().apply {
                h.points.forEach { p ->
                    val flags = (if (p.pumpOn) 1 else 0) or (p.source.code shl 4)
                    put(JSONArray().put(p.t).put(((p.distCm ?: 0f) * 10).toInt()).put(flags))
                }
            })
            .put("events", JSONArray().apply {
                h.events.forEach { e -> put(JSONArray().put(e.t).put(if (e.on) 1 else 0).put(e.source.code)) }
            })
    }
}

/** A pump run worked out from the ON/OFF events: start, end (null = still running), who started/stopped it. */
data class PumpRun(val startT: Long, val endT: Long?, val startedBy: PumpSource, val stoppedBy: PumpSource?)

/** A stretch where the water rose while the pump was off: the other pipe. */
data class OtherFill(val startT: Long, val endT: Long, val fromPct: Float, val toPct: Float)

object HistoryAnalysis {

    fun runs(h: LevelHistory, nowS: Long): List<PumpRun> {
        val out = mutableListOf<PumpRun>()
        var open: PumpEventRec? = null
        for (e in h.events) {
            if (e.on) {
                open?.let { out += PumpRun(it.t, e.t, it.source, null) }   // ON without OFF: close it here
                open = e
            } else {
                val o = open
                if (o != null) out += PumpRun(o.t, e.t, o.source, e.source)
                open = null
            }
        }
        open?.let { o ->
            // still running: the controller reported a pump slot after the start, or it's recent
            val stillOn = h.points.lastOrNull()?.let { it.t >= o.t && it.pumpOn } ?: true
            out += PumpRun(o.t, if (stillOn) null else (h.points.lastOrNull()?.t ?: nowS), o.source, null)
        }
        return out
    }

    fun pumpRunningAt(runs: List<PumpRun>, t: Long, nowS: Long): PumpRun? =
        runs.firstOrNull { t >= it.startT && t <= (it.endT ?: nowS) }

    /**
     * Stretches where the level rose by at least [minRisePct] while no pump run covers the time:
     * water from the other pipe. A few flat 5-minute steps inside a slow fill don't break it up.
     */
    fun otherFills(h: LevelHistory, runs: List<PumpRun>, nowS: Long, minRisePct: Float = 1.5f): List<OtherFill> {
        val out = mutableListOf<OtherFill>()
        var segStart: HistoryPoint? = null   // last point before the rise began
        var segEnd: HistoryPoint? = null     // last point that was still rising
        var flatSteps = 0
        var last: HistoryPoint? = null       // previous usable point with the pump off

        fun flush() {
            val s = segStart; val e = segEnd
            if (s?.distCm != null && e?.distCm != null && e.t > s.t) {
                val from = h.pctOf(s.distCm); val to = h.pctOf(e.distCm)
                if (to - from >= minRisePct) out += OtherFill(s.t, e.t, from, to)
            }
            segStart = null; segEnd = null; flatSteps = 0
        }

        for (pt in h.points) {
            val d = pt.distCm
            val pumping = pt.pumpOn || pumpRunningAt(runs, pt.t, nowS) != null
            val l = last
            if (d == null || pumping || (l != null && pt.t - l.t > 2L * h.stepS)) {
                flush()
                last = if (d == null || pumping) null else pt
                continue
            }
            if (l?.distCm == null) { last = pt; continue }
            val rise = h.pctOf(d) - h.pctOf(l.distCm)
            when {
                rise > 0.15f -> { if (segStart == null) segStart = l; segEnd = pt; flatSteps = 0 }
                rise < -0.15f -> flush()
                else -> if (segStart != null && ++flatSteps > 3) flush()
            }
            last = pt
        }
        flush()
        return out
    }
}

/** Keeps the history on the phone (one file per controller address) so the graph opens instantly. */
class HistoryStore(private val context: Context) {
    private fun file(host: String) = File(context.filesDir, "history_" + host.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    suspend fun load(host: String): LevelHistory? = withContext(Dispatchers.IO) {
        runCatching { LevelHistory.fromJson(JSONObject(file(host).readText())) }.getOrNull()
    }

    suspend fun save(host: String, h: LevelHistory) = withContext(Dispatchers.IO) {
        runCatching {
            val f = file(host)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(LevelHistory.toJson(h).toString())
            tmp.renameTo(f)
        }
    }
}
