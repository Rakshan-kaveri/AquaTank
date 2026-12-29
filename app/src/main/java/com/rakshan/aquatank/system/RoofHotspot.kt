package com.rakshan.aquatank.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Joins the hotspot the roof board opens when the home Wi-Fi is gone. Android asks the person once and then
 * keeps the connection for this app only, so mobile data goes on working for everything else.
 */
class RoofHotspot(ctx: Context) {
    enum class Phase { OFF, JOINING, ON, FAILED }

    data class State(val phase: Phase = Phase.OFF, val network: Network? = null)

    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun join(ssid: String, pass: String) {
        if (Build.VERSION.SDK_INT < 29) return
        leave()
        runCatching { ask(ssid, pass) }.onFailure { _state.value = State(Phase.FAILED) }
    }

    @RequiresApi(29)
    private fun ask(ssid: String, pass: String) {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build())
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = set(State(Phase.ON, network))
            override fun onUnavailable() = set(State(Phase.FAILED))
            override fun onLost(network: Network) = set(State(Phase.OFF))

            /** Late news from a request that was already replaced is ignored. */
            private fun set(s: State) { if (callback === this) _state.value = s }
        }
        callback = cb
        _state.value = State(Phase.JOINING)
        cm.requestNetwork(request, cb, 60_000)
    }

    fun leave() {
        callback?.let { cb -> callback = null; runCatching { cm.unregisterNetworkCallback(cb) } }
        _state.value = State()
    }

    companion object {
        /** Older phones can't join a network from an app: there it is done in the Wi-Fi settings. */
        val canJoin: Boolean get() = Build.VERSION.SDK_INT >= 29
    }
}
