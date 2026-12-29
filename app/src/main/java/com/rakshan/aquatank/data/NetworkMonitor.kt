package com.rakshan.aquatank.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import java.net.Inet4Address

/** How the phone can reach the controller at the moment. */
enum class Route {
    /** The phone is on a Wi-Fi whose address range contains the controller: talk to it directly. */
    HOME_WIFI,
    /** Away from home, but a VPN (Tailscale) is up: go through it. */
    VPN,
    /** On some other Wi-Fi with no VPN: the controller's private address can't be reached. */
    OTHER_WIFI,
    /** Mobile data with no VPN. */
    MOBILE,
    /** No network at all. */
    NONE,
}

/** One IPv4 network the phone is on, e.g. 192.168.1.23/24 on the home Wi-Fi. */
data class Subnet(val phoneIp: String, val prefix: Int, val network: Network) {
    private val base: Int = Ipv4.parse(phoneIp) ?: 0
    private val mask: Int = if (prefix <= 0) 0 else (-1 shl (32 - prefix.coerceAtMost(32)))

    fun contains(addr: Int): Boolean = (addr and mask) == (base and mask)

    /** "192.168.1" — the /24 around the phone, which is what the search scans. */
    val scanPrefix: String get() = phoneIp.substringBeforeLast('.')
}

/** A snapshot of the phone's networks. */
data class NetInfo(
    val connected: Boolean = false,
    val wifi: Boolean = false,
    val vpn: Boolean = false,
    val tailscale: Boolean = false,
    val cellular: Boolean = false,
    val wifiSubnets: List<Subnet> = emptyList(),
) {
    /** The Wi-Fi network whose range contains [host], if the phone is on one. */
    fun homeSubnetFor(host: String): Subnet? {
        val a = Ipv4.parse(host) ?: return null
        return wifiSubnets.firstOrNull { it.contains(a) }
    }

    fun routeTo(host: String): Route = when {
        !connected -> Route.NONE
        homeSubnetFor(host) != null -> Route.HOME_WIFI
        // a name instead of an IP: we can't tell, so assume Wi-Fi works locally
        Ipv4.parse(host) == null && wifi -> Route.HOME_WIFI
        vpn -> Route.VPN
        wifi -> Route.OTHER_WIFI
        else -> Route.MOBILE
    }

    val vpnName: String get() = if (tailscale) "Tailscale" else "VPN"
}

object Ipv4 {
    /** Pulls the host out of "http://192.168.1.200:80/x" etc. */
    fun host(address: String): String = address.trim()
        .removePrefix("http://").removePrefix("https://")
        .substringBefore('/').substringBefore(':')

    /** "192.168.1.200" -> int, or null if it isn't a plain IPv4 address. */
    fun parse(address: String): Int? {
        val parts = host(address).split('.')
        if (parts.size != 4) return null
        var v = 0
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255 || p.isEmpty() || p.length > 3) return null
            v = (v shl 8) or n
        }
        return v
    }

    fun isValid(address: String): Boolean = parse(address) != null

    /** Home-network addresses, which mean nothing outside that network. */
    fun isPrivate(address: String): Boolean {
        val v = parse(address) ?: return false
        val a = (v ushr 24) and 0xFF
        val b = (v ushr 16) and 0xFF
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    /** Tailscale hands out addresses in 100.64.0.0/10. */
    fun isTailscale(a: Inet4Address): Boolean {
        val b = a.address
        return (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
    }
}

/** Watches Wi-Fi, mobile data and VPNs (Tailscale) and emits a [NetInfo] whenever anything changes. */
class NetworkMonitor(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    @Suppress("DEPRECATION")
    fun snapshot(): NetInfo {
        val nets = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
        var wifi = false
        var vpn = false
        var tailscale = false
        var cellular = false
        var connected = false
        val subnets = mutableListOf<Subnet>()

        for (n in nets) {
            val caps = runCatching { cm.getNetworkCapabilities(n) }.getOrNull() ?: continue
            val lp = runCatching { cm.getLinkProperties(n) }.getOrNull()
            val v4 = lp?.linkAddresses.orEmpty().filter {
                val a = it.address
                a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress
            }
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> {
                    vpn = true
                    connected = true
                    if (v4.any { Ipv4.isTailscale(it.address as Inet4Address) }) tailscale = true
                    // some phones hide the real Wi-Fi from apps while a VPN is up
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> {
                    // Counts even without internet: the controller is on the LAN, not the internet.
                    wifi = true
                    connected = true
                    v4.forEach { la ->
                        la.address.hostAddress?.let { subnets += Subnet(it, la.prefixLength, n) }
                    }
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    cellular = true
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) connected = true
                }
            }
        }
        return NetInfo(connected, wifi, vpn, tailscale, cellular, subnets.sortedBy { it.phoneIp })
    }

    val flow: Flow<NetInfo> = callbackFlow {
        trySend(snapshot())
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(snapshot()) }
            override fun onLost(network: Network) { trySend(snapshot()) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(snapshot()) }
            override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) { trySend(snapshot()) }
        }
        val defaultCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(snapshot()) }
            override fun onLost(network: Network) { trySend(snapshot()) }
        }
        // By default a request leaves VPNs out; we want to see Tailscale too.
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val registered = runCatching { cm.registerNetworkCallback(req, cb) }.isSuccess
        val registeredDefault = runCatching { cm.registerDefaultNetworkCallback(defaultCb) }.isSuccess
        awaitClose {
            if (registered) runCatching { cm.unregisterNetworkCallback(cb) }
            if (registeredDefault) runCatching { cm.unregisterNetworkCallback(defaultCb) }
        }
    }.conflate().distinctUntilChanged()
}
