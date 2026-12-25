package com.rakshan.aquatank.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.rakshan.aquatank.data.Reminder
import com.rakshan.aquatank.data.SettingsStore
import com.rakshan.aquatank.data.nextTriggerMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Daily reminders via AlarmManager (no exact-alarm permission needed; may fire a few minutes late). */
object ReminderScheduler {
    const val EXTRA_ID = "id"
    const val EXTRA_TEXT = "text"
    const val EXTRA_MINUTE = "minute"

    private fun requestCode(id: Long) = (id % Int.MAX_VALUE).toInt()

    fun sync(ctx: Context, old: List<Reminder>, new: List<Reminder>) {
        val activeIds = new.filter { it.enabled }.map { it.id }.toSet()
        old.map { it.id }.filterNot { it in activeIds }.forEach { cancel(ctx, it) }
        new.filter { it.enabled }.forEach { schedule(ctx, it) }
    }

    fun schedule(ctx: Context, r: Reminder) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val intent = Intent(ctx, ReminderReceiver::class.java)
            .putExtra(EXTRA_ID, r.id)
            .putExtra(EXTRA_TEXT, r.text)
            .putExtra(EXTRA_MINUTE, r.minuteOfDay)
        val pi = PendingIntent.getBroadcast(
            ctx, requestCode(r.id), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTriggerMillis(r.minuteOfDay), pi)
    }

    fun cancel(ctx: Context, id: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        PendingIntent.getBroadcast(
            ctx, requestCode(id), Intent(ctx, ReminderReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )?.let {
            am.cancel(it)
            it.cancel()
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ReminderScheduler.EXTRA_ID, -1L)
        val text = intent.getStringExtra(ReminderScheduler.EXTRA_TEXT) ?: "Water tank reminder"
        val minute = intent.getIntExtra(ReminderScheduler.EXTRA_MINUTE, -1)
        Notifier.createChannels(context)
        Notifier.show(context, Notifier.CH_REMINDERS, "AquaTank reminder", text, id = 5000 + (id % 100_000).toInt())
        // Re-arm for tomorrow.
        if (id >= 0 && minute >= 0) ReminderScheduler.schedule(context, Reminder(id, minute, text))
    }
}

/** Alarms are wiped on reboot, so re-create them. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val s = SettingsStore(context.applicationContext).flow.first()
                ReminderScheduler.sync(context, emptyList(), s.reminders)
            } finally {
                pending.finish()
            }
        }
    }
}
