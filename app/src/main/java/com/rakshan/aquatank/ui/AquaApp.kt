package com.rakshan.aquatank.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import com.rakshan.aquatank.MainViewModel
import com.rakshan.aquatank.StartPrompt
import com.rakshan.aquatank.UiState
import com.rakshan.aquatank.ui.screens.HistoryScreen
import com.rakshan.aquatank.ui.screens.HomeScreen
import com.rakshan.aquatank.ui.screens.SettingsScreen
import com.rakshan.aquatank.ui.screens.TimersScreen
import kotlin.math.roundToInt

private enum class Tab(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.Home),
    TIMERS("Timers", Icons.Rounded.Timer),
    HISTORY("Graphs", Icons.Rounded.ShowChart),
    SETTINGS("Settings", Icons.Rounded.Settings),
}

@Composable
fun AquaApp(vm: MainViewModel, state: UiState, isDark: Boolean) {
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var graphTank by rememberSaveable { mutableIntStateOf(0) }          // 0 = tank 1, 1 = tank 2
    var settingsOpen by rememberSaveable { mutableStateOf("") }          // which settings group is unfolded
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.message) {
        state.message?.let {
            vm.clearMessage()
            snackbar.showSnackbar(it)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(t.label) }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            AnimatedContent(
                targetState = tab,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(150)) },
                label = "tabs"
            ) { t ->
                when (t) {
                    Tab.HOME -> HomeScreen(
                        state, vm, isDark,
                        onOpenGraph = { graphTank = it; tab = Tab.HISTORY },
                        onSetupTank2 = { settingsOpen = "tank2"; tab = Tab.SETTINGS },
                    )
                    Tab.TIMERS -> TimersScreen(state, vm)
                    Tab.HISTORY -> HistoryScreen(state, vm, graphTank) { graphTank = it }
                    Tab.SETTINGS -> SettingsScreen(state, vm, settingsOpen) { settingsOpen = it }
                }
            }
        }
    }

    state.startPrompt?.let { prompt -> StartConfirmDialog(prompt, vm) }
}

/**
 * Shown when the controller asks for confirmation before starting:
 *  - "near":     tank nearly full, pump will still stop itself at full
 *  - "full":     tank already full, continuing WILL overflow -> time-limited forced run
 *  - "nosensor": no reliable reading, pump can't stop itself -> time-limited forced run
 */
@Composable
private fun StartConfirmDialog(prompt: StartPrompt, vm: MainViewModel) {
    val timed = prompt.kind == "full" || prompt.kind == "nosensor"
    val maxMin = prompt.maxMinutes.coerceAtLeast(1)
    var minutes by remember { mutableFloatStateOf(minOf(2, maxMin).toFloat()) }
    val danger = prompt.kind != "near"
    val color = if (danger) MaterialTheme.colorScheme.error else Color(0xFFF59E0B)

    AlertDialog(
        onDismissRequest = { vm.dismissStartPrompt() },
        icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = color) },
        title = {
            Text(
                when (prompt.kind) {
                    "full" -> "Tank will overflow"
                    "nosensor" -> "No tank reading"
                    else -> "Tank nearly full"
                },
                color = color
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(prompt.message)
                if (timed) {
                    Text(
                        "If you continue, the pump runs for a fixed time and then stops by itself.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text("Run for ${minutes.roundToInt()} min", fontWeight = FontWeight.SemiBold)
                    if (maxMin > 1) {
                        Slider(
                            value = minutes,
                            onValueChange = { minutes = it },
                            valueRange = 1f..maxMin.toFloat(),
                            steps = (maxMin - 2).coerceAtLeast(0)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.confirmStart(if (timed) minutes.roundToInt() else 0) }) {
                Text(
                    when (prompt.kind) {
                        "full" -> "Continue anyway"
                        "nosensor" -> "Run ${minutes.roundToInt()} min"
                        else -> "Start pump"
                    },
                    color = color
                )
            }
        },
        dismissButton = { TextButton(onClick = { vm.dismissStartPrompt() }) { Text("Cancel") } }
    )
}
