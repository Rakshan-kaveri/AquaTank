package com.rakshan.aquatank.data

import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val clockFormat = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

fun nowMinuteOfDay(): Int {
    val t = LocalTime.now()
    return t.hour * 60 + t.minute
}

/** True if [minute] lies in [start, end), handling windows that wrap past midnight. */
fun inWindow(minute: Int, start: Int, end: Int): Boolean = when {
    start == end -> false
    start < end -> minute in start until end
    else -> minute >= start || minute < end
}

fun ControllerConfig.inQuietHours(minute: Int = nowMinuteOfDay()): Boolean =
    quietEnabled && inWindow(minute, quietStart, quietEnd)

fun formatMinute(m: Int): String = LocalTime.of((m / 60) % 24, m % 60).format(clockFormat)

/** Minutes from [from] until the next occurrence of [target] (0 if it's right now). */
fun minutesUntil(target: Int, from: Int = nowMinuteOfDay()): Int = ((target - from) % 1440 + 1440) % 1440

fun formatDuration(totalMin: Int): String = when {
    totalMin < 1 -> "now"
    totalMin < 60 -> "$totalMin min"
    totalMin % 60 == 0 -> "${totalMin / 60} h"
    else -> "${totalMin / 60} h ${totalMin % 60} min"
}

fun nextTriggerMillis(minuteOfDay: Int): Long {
    val now = ZonedDateTime.now()
    var t = now.withHour(minuteOfDay / 60).withMinute(minuteOfDay % 60).withSecond(0).withNano(0)
    if (!t.isAfter(now.plusSeconds(1))) t = t.plusDays(1)
    return t.toInstant().toEpochMilli()
}

fun newId(): Long = System.currentTimeMillis() % 1_000_000_000L
