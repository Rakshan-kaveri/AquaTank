package com.rakshan.aquatank.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.data.formatMinute
import com.rakshan.aquatank.ui.components.EmptyHint
import com.rakshan.aquatank.ui.components.ScreenTitle
import com.rakshan.aquatank.ui.components.SectionHeader
import com.rakshan.aquatank.ui.components.SwitchRow
import com.rakshan.aquatank.ui.components.TimePickDialog
import kotlin.math.roundToInt

@Composable
fun TimersScreen(state: UiState, vm: MainViewModel) {
    val s = state.settings
    val c = state.config
    var showAddSchedule by remember { mutableStateOf(false) }
    var showAddReminder by remember { mutableStateOf(false) }
    var pickQuiet by remember { mutableStateOf<Int?>(null) } // 0 = start, 1 = end

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { ScreenTitle("Timers", "Quiet hours and schedules run on the controller, even with your phone away. Reminders just notify you.") }

        if (c == null) {
            item {
                EmptyHint(
                    if (state.deviceOnline) "Loading quiet hours and schedules from the controller…"
                    else "Connect to the controller to change quiet hours and pump schedules."
                )
            }
        }

        if (c != null) item {
            Card(shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SwitchRow(
                        "Quiet hours",
                        "Auto mode won't start the pump at night. Manual start, schedules and auto stop still work.",
                        c.quietEnabled
                    ) { v -> vm.setQuietHours(enabled = v) }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { pickQuiet = 0 }, enabled = c.quietEnabled, modifier = Modifier.weight(1f)) {
                            Text("From ${formatMinute(c.quietStart)}")
                        }
                        OutlinedButton(onClick = { pickQuiet = 1 }, enabled = c.quietEnabled, modifier = Modifier.weight(1f)) {
                            Text("To ${formatMinute(c.quietEnd)}")
                        }
                    }
                }
            }
        }

        if (c != null) item {
            SectionHeader("Pump schedules") {
                TextButton(onClick = { showAddSchedule = true }, enabled = c.schedules.size < 6 && !state.savingConfig) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add")
                }
            }
        }
        if (c != null && c.schedules.isEmpty()) {
            item { EmptyHint("No pump schedules yet. Example: every day at 6:00 AM for 20 min. Skipped if the tank is nearly full.") }
        }
        items(c?.schedules.orEmpty(), key = { "s${it.id}" }) { sch ->
            TimerRow(
                icon = Icons.Rounded.Schedule,
                iconTint = MaterialTheme.colorScheme.primary,
                title = formatMinute(sch.minuteOfDay),
                subtitle = "Daily · pump runs ${sch.durationMin} min (stops early at full, skipped if nearly full)",
                enabled = sch.enabled,
                onToggle = { vm.setScheduleEnabled(sch.id, it) },
                onDelete = { vm.deleteSchedule(sch.id) }
            )
        }

        item {
            SectionHeader("Reminders") {
                TextButton(onClick = { showAddReminder = true }) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add")
                }
            }
        }
        if (s.reminders.isEmpty()) {
            item { EmptyHint("No reminders. Try “Clean tank filter” or “Check sensor battery”.") }
        }
        items(s.reminders, key = { "r${it.id}" }) { r ->
            TimerRow(
                icon = Icons.Rounded.Alarm,
                iconTint = Color(0xFFF59E0B),
                title = r.text,
                subtitle = "Daily at ${formatMinute(r.minuteOfDay)}",
                enabled = r.enabled,
                onToggle = { vm.setReminderEnabled(r.id, it) },
                onDelete = { vm.deleteReminder(r.id) }
            )
        }

        state.configError?.let { err ->
            item { Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
        item {
            Text(
                "Changes to quiet hours and schedules are saved to the controller straight away. The controller needs Wi-Fi internet once after power-up to learn the time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (showAddSchedule) {
        AddScheduleDialog(
            onDismiss = { showAddSchedule = false },
            onAdd = { m, d ->
                vm.addSchedule(m, d)
                showAddSchedule = false
            }
        )
    }
    if (showAddReminder) {
        AddReminderDialog(
            onDismiss = { showAddReminder = false },
            onAdd = { m, t ->
                vm.addReminder(m, t)
                showAddReminder = false
            }
        )
    }
    pickQuiet?.let { which ->
        TimePickDialog(
            initialMinute = if (which == 0) (c?.quietStart ?: 22 * 60) else (c?.quietEnd ?: 6 * 60),
            title = if (which == 0) "Quiet hours start" else "Quiet hours end",
            onDismiss = { pickQuiet = null },
            onPick = { m ->
                if (which == 0) vm.setQuietHours(start = m) else vm.setQuietHours(end = m)
                pickQuiet = null
            }
        )
    }
}

@Composable
private fun TimerRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Card(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = if (enabled) iconTint else MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AddScheduleDialog(onDismiss: () -> Unit, onAdd: (Int, Int) -> Unit) {
    var minute by remember { mutableIntStateOf(6 * 60) }
    var duration by remember { mutableFloatStateOf(20f) }
    var picking by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Schedule, null) },
        title = { Text("New pump schedule") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Start at ${formatMinute(minute)}")
                }
                Text("Run for ${duration.roundToInt()} min", style = MaterialTheme.typography.bodyLarge)
                Slider(value = duration, onValueChange = { duration = it }, valueRange = 5f..120f, steps = 22)
                Text(
                    "Runs every day on the controller. Skipped if the tank is nearly full, and stops early at full.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(minute, duration.roundToInt()) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
    if (picking) {
        TimePickDialog(minute, "Start time", onDismiss = { picking = false }) {
            minute = it
            picking = false
        }
    }
}

@Composable
private fun AddReminderDialog(onDismiss: () -> Unit, onAdd: (Int, String) -> Unit) {
    var minute by remember { mutableIntStateOf(9 * 60) }
    var text by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    val suggestions = listOf("Check tank level", "Clean tank filter", "Check sensor", "Switch off pump")

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Alarm, null) },
        title = { Text("New reminder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(60) },
                    label = { Text("Remind me to…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    suggestions.forEach { sug -> SuggestionChip(onClick = { text = sug }, label = { Text(sug) }) }
                }
                OutlinedButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Every day at ${formatMinute(minute)}")
                }
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(minute, text) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
    if (picking) {
        TimePickDialog(minute, "Reminder time", onDismiss = { picking = false }) {
            minute = it
            picking = false
        }
    }
}
