package com.rakshan.aquatank.system

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.rakshan.aquatank.data.AppSettings
import com.rakshan.aquatank.data.DeviceStatus
import com.rakshan.aquatank.data.HttpPumpDevice
import com.rakshan.aquatank.data.NetworkMonitor
import com.rakshan.aquatank.data.SensorState
import com.rakshan.aquatank.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** [wanted] = the person left this kind of alert switched on. */
data class TankAlert(val title: String, val text: String, val wanted: Boolean = true)

/**
 * Decides which tank alerts are new. What was already reported is remembered on the phone, so the open app
 * and the background check never report the same thing twice, and each alert comes back only after it cleared.
 */
object TankAlerts {
    private const val SENSOR2_WAIT_MS = 5 * 60_000L

    @Synchronized
    fun check(ctx: Context, st: DeviceStatus, s: AppSettings): List<TankAlert> {
        val prefs = ctx.getSharedPreferences(if (s.demoMode) "alerts_demo" else "alerts", Context.MODE_PRIVATE)
        val edit = prefs.edit()
        val out = mutableListOf<TankAlert>()

        /** Reports once when [raise] turns true, and re-arms when [clear] does. */
        fun once(key: String, raise: Boolean, clear: Boolean, alert: () -> TankAlert) {
            val was = prefs.getBoolean(key, false)
            if (!was && raise) { out += alert(); edit.putBoolean(key, true) }
            if (was && clear) edit.putBoolean(key, false)
        }

        // tank 1
        val d1 = st.distCm
        once("t1Low", d1 != null && d1 >= st.startCm, d1 != null && d1 < st.startCm - 3f) {
            TankAlert("${s.tank1Name} running low", "Water is ${d1?.roundToInt()} cm below the sensor.")
        }
        val alarm = st.alarm ?: ""
        if (alarm != prefs.getString("alarm", "")) {
            if (alarm.isNotBlank()) out += TankAlert("Pump alarm", alarm)
            edit.putString("alarm", alarm)
        }
        // right after the controller starts it simply hasn't heard from the roof yet
        once("roofOff", !st.sensorOnline && st.uptimeSec > 120, st.sensorOnline) {
            TankAlert("Roof sensor offline", "The roof board stopped reporting. No water levels until it is back.")
        }

        // tank 2
        val t2 = st.tank2
        if (t2 != null && t2.config.enabled) {
            val pct = t2.levelPct
            once("t2Low", t2.low && pct != null, !t2.low && pct != null) {
                TankAlert("${s.tank2Name} running low", "${pct?.roundToInt()}% left, about ${"%,d".format(t2.litres?.roundToInt() ?: 0)} L.", s.tank2LowAlerts)
            }
            once("t2Full", pct != null && pct >= 98f, pct != null && pct < 93f) {
                TankAlert("${s.tank2Name} is full", "It reached ${pct?.roundToInt()}%. Close the inlet if it is still filling.", s.tank2FullAlerts)
            }
            // the roof board is fine but this one sensor sees nothing: wait a few minutes before saying so
            val blind = st.sensorOnline && t2.online && t2.sensorState == SensorState.NO_ECHO
            val since = prefs.getLong("t2BlindSince", 0L)
            val now = System.currentTimeMillis()
            if (blind && since == 0L) edit.putLong("t2BlindSince", now)
            if (!blind && since != 0L) edit.putLong("t2BlindSince", 0L)
            once("t2Blind", blind && since != 0L && now - since >= SENSOR2_WAIT_MS, pct != null) {
                TankAlert("${s.tank2Name} sensor sees nothing", "Check its wiring and that it points straight down.")
            }
        }
        edit.apply()

        return out.filter { it.wanted }
    }
}

/** Looks at the tanks every 15 minutes (Android's minimum) while the app is closed. */
class TankCheckJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { check(applicationContext) }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return false
    }

    private suspend fun check(ctx: Context) {
        val s = SettingsStore(ctx).flow.first()
        if (!s.alertsEnabled || !s.backgroundCheck || s.demoMode || s.deviceIp.isBlank()) return
        val net = NetworkMonitor(ctx).snapshot()
        if (!net.connected) return
        val dev = HttpPumpDevice(s.deviceIp)
        val home = net.homeSubnetFor(dev.host)
        val tries = listOfNotNull(
            home?.let { HttpPumpDevice.Transport(it.network, 3000, 4000) },
            HttpPumpDevice.Transport(null, 6000, 8000),
        )
        // The controller may simply be switched off for the night: then there is nothing to report.
        val t = tries.firstOrNull { dev.hello(it) } ?: return
        dev.transport = t
        Notifier.createChannels(ctx)
        TankAlerts.check(ctx, dev.status(), s).forEach { Notifier.show(ctx, Notifier.CH_ALERTS, it.title, it.text) }
    }

    companion object {
        private const val JOB_ID = 4201

        fun sync(ctx: Context, s: AppSettings) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val want = s.alertsEnabled && s.backgroundCheck && !s.demoMode && s.deviceIp.isNotBlank()
            val have = js.getPendingJob(JOB_ID) != null
            if (want && !have) {
                js.schedule(
                    JobInfo.Builder(JOB_ID, ComponentName(ctx, TankCheckJob::class.java))
                        .setPeriodic(15 * 60_000L)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build()
                )
            } else if (!want && have) {
                js.cancel(JOB_ID)
            }
        }
    }
}
