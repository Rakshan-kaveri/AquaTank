package com.rakshan.aquatank.data

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.Inet4Address

/**
 * Finds the ground-floor controller on the home Wi-Fi by asking every address
 * on the phone's subnet for /api/hello. Takes a few seconds.
 */
object Discovery {

    /** The phone's own IPv4 address on the current network, e.g. "192.168.1.23". */
    fun phoneIp(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val net = cm.activeNetwork ?: return null
        val props = cm.getLinkProperties(net) ?: return null
        return props.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    suspend fun find(context: Context, onProgress: (Int) -> Unit = {}): String? = withContext(Dispatchers.IO) {
        val me = phoneIp(context) ?: return@withContext null
        val prefix = me.substringBeforeLast('.')
        val hosts = (1..254).map { "$prefix.$it" }.filter { it != me }
        var done = 0
        for (batch in hosts.chunked(32)) {
            val hit = coroutineScope {
                batch.map { ip -> async { if (HttpPumpDevice.isController(ip)) ip else null } }.awaitAll()
            }.firstOrNull { it != null }
            done += batch.size
            onProgress(done * 100 / hosts.size)
            if (hit != null) return@withContext hit
        }
        null
    }
}
