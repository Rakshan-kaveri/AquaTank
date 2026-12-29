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
        val NAME1 = stringPreferencesKey("tank1_name")
        val NAME2 = stringPreferencesKey("tank2_name")
        val T2_LOW = booleanPreferencesKey("tank2_low_alerts")
        val T2_FULL = booleanPreferencesKey("tank2_full_alerts")
        val BACKGROUND = booleanPreferencesKey("background_check")
        val ROOF_IP = stringPreferencesKey("roof_ip")
        val PAIRING = stringPreferencesKey("pairing_code")
        val HOTSPOT_SSID = stringPreferencesKey("hotspot_ssid")
        val HOTSPOT_PASS = stringPreferencesKey("hotspot_pass")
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
            tank1Name = p[K.NAME1]?.ifBlank { null } ?: d.tank1Name,
            tank2Name = p[K.NAME2]?.ifBlank { null } ?: d.tank2Name,
            tank2LowAlerts = p[K.T2_LOW] ?: d.tank2LowAlerts,
            tank2FullAlerts = p[K.T2_FULL] ?: d.tank2FullAlerts,
            backgroundCheck = p[K.BACKGROUND] ?: d.backgroundCheck,
            roofIp = p[K.ROOF_IP] ?: d.roofIp,
            pairingCode = p[K.PAIRING] ?: d.pairingCode,
            hotspotSsid = p[K.HOTSPOT_SSID] ?: d.hotspotSsid,
            hotspotPass = p[K.HOTSPOT_PASS] ?: d.hotspotPass,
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
            p[K.NAME1] = n.tank1Name
            p[K.NAME2] = n.tank2Name
            p[K.T2_LOW] = n.tank2LowAlerts
            p[K.T2_FULL] = n.tank2FullAlerts
            p[K.BACKGROUND] = n.backgroundCheck
            p[K.ROOF_IP] = n.roofIp
            p[K.PAIRING] = n.pairingCode
            p[K.HOTSPOT_SSID] = n.hotspotSsid
            p[K.HOTSPOT_PASS] = n.hotspotPass
        }
    }
}
