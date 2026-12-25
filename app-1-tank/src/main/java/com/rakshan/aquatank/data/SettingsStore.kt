package com.rakshan.aquatank.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "aquatank_settings")

/** Phone-side settings. Pump thresholds, quiet hours and schedules live on the controller instead. */
class SettingsStore(private val context: Context) {

    private object K {
        val IP = stringPreferencesKey("ip")
        val DEMO = booleanPreferencesKey("demo")
        val THEME = stringPreferencesKey("theme")
        val LITERS = intPreferencesKey("liters")
        val ALERTS = booleanPreferencesKey("alerts")
        val REMINDERS = stringPreferencesKey("reminders")
    }

    val flow: Flow<AppSettings> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { read(it) }

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            deviceIp = p[K.IP] ?: d.deviceIp,
            demoMode = p[K.DEMO] ?: d.demoMode,
            theme = p[K.THEME]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,
            // 1000 was the old demo default: replace it with this tank's real size
            tankLiters = p[K.LITERS]?.takeIf { it != 1000 } ?: d.tankLiters,
            alertsEnabled = p[K.ALERTS] ?: d.alertsEnabled,
            reminders = JsonCodec.remindersFromJson(p[K.REMINDERS]),
        )
    }

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val n = transform(read(p))
            p[K.IP] = n.deviceIp
            p[K.DEMO] = n.demoMode
            p[K.THEME] = n.theme.name
            p[K.LITERS] = n.tankLiters
            p[K.ALERTS] = n.alertsEnabled
            p[K.REMINDERS] = JsonCodec.remindersToJson(n.reminders)
        }
    }
}
