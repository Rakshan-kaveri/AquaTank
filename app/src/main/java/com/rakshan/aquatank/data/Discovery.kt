package com.rakshan.aquatank.data

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Finds the ground-floor controller by asking addresses for /api/hello.
 *
 * - On a Wi-Fi: scans that Wi-Fi's addresses, pinned to the Wi-Fi.
 * - Away from home with Tailscale: scans the home network through Tailscale. That only works if
 *   a Tailscale device at home shares the home network (a "subnet route").
 */
object Discovery {

    data class Found(val ip: String, val viaVpn: Boolean)

    private data class Plan(val prefix: String, val network: Network?, val timeoutMs: Int, val viaVpn: Boolean)

    suspend fun find(net: NetInfo, savedIp: String, onProgress: (Int) -> Unit = {}): Found? = withContext(Dispatchers.IO) {
        val plans = mutableListOf<Plan>()
        net.wifiSubnets.forEach { sn ->
            if (plans.none { it.prefix == sn.scanPrefix && it.network != null }) {
                plans += Plan(sn.scanPrefix, sn.network, 700, false)
            }
        }
        if (net.vpn) {
            // The home network's range: from the saved address, else the usual home router ranges.
            val homePrefixes = listOfNotNull(
                savedIp.takeIf { Ipv4.isValid(it) }?.let { Ipv4.host(it).substringBeforeLast('.') }
            ).ifEmpty { listOf("192.168.1", "192.168.0") }
            homePrefixes.forEach { p -> plans += Plan(p, null, 2000, true) }
        }
        if (plans.isEmpty()) return@withContext null

        // 1) The saved address first: usually it's still right and this takes a moment.
        if (Ipv4.isValid(savedIp)) {
            val ip = Ipv4.host(savedIp)
            for (p in plans.filter { ip.startsWith(it.prefix + ".") }.ifEmpty { plans }) {
                if (HttpPumpDevice.isController(ip, p.network, p.timeoutMs)) return@withContext Found(ip, p.viaVpn)
            }
        }

        // 2) Every address in each range.
        val phoneIps = net.wifiSubnets.map { it.phoneIp }.toSet()
        val total = plans.size * 254
        var done = 0
        for (p in plans) {
            val hosts = (1..254).map { "${p.prefix}.$it" }.filter { it !in phoneIps }
            for (batch in hosts.chunked(32)) {
                val hit = coroutineScope {
                    batch.map { ip -> async { if (HttpPumpDevice.isController(ip, p.network, p.timeoutMs)) ip else null } }.awaitAll()
                }.firstOrNull { it != null }
                done += batch.size
                onProgress((done * 100 / total).coerceAtMost(99))
                if (hit != null) return@withContext Found(hit, p.viaVpn)
            }
            done = (plans.indexOf(p) + 1) * 254
        }
        null
    }
}
