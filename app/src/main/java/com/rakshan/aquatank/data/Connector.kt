package com.rakshan.aquatank.data

import android.net.Network
import com.rakshan.aquatank.data.HttpPumpDevice.Probe
import com.rakshan.aquatank.data.HttpPumpDevice.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

enum class Board(val deviceId: String, val path: String) {
    /** Runs the pump and has everything. */
    GROUND("tank-pump-controller", "ground"),

    /** Measures both tanks. Always has power, but knows nothing about the pump. */
    ROOF("tank-roof-sensor", "roof"),
}

/** A working way to one of the boards. */
data class Link(
    val dev: HttpPumpDevice,
    val board: Board,
    /** What to call it: "Home Wi-Fi", "Tailscale", "Internet", "Roof hotspot". */
    val via: String,
    /** Through the server on the internet rather than straight to the board. */
    val internet: Boolean,
    /** Nothing better to look for: the ground board, in the most direct way this network allows. */
    val best: Boolean = false,
)

/**
 * Finds the best way to the tanks on the present network. All ways are tried at the same time; they are
 * preferred in this order:
 *
 *   ground board:  home Wi-Fi, Tailscale, internet server
 *   roof board:    its own hotspot, home Wi-Fi, Tailscale, internet server
 *
 * The roof board only counts when the ground board can't be reached at all.
 */
class Connector(private val s: AppSettings, private val net: NetInfo, private val hotspot: Network? = null) {

    sealed interface Result {
        data class Found(val link: Link) : Result

        /** Something answers at the ground board's address, but it isn't an AquaTank board. */
        data object WrongDevice : Result

        data class Nothing(val serverUp: Boolean, val badKey: Boolean) : Result
    }

    private val pairing: Pairing? = s.pairing

    private fun ways(board: Board): List<Link> = buildList {
        val address = if (board == Board.GROUND) s.deviceIp else s.roofIp
        fun add(at: String, t: Transport, via: String) =
            add(Link(HttpPumpDevice(at).apply { transport = t }, board, via, internet = false))

        if (board == Board.ROOF) {
            // joined from the app, or by hand in the phone's Wi-Fi settings
            val n = hotspot ?: net.homeSubnetFor(HOTSPOT_IP)?.network
            if (n != null) add(HOTSPOT_IP, Transport(n, 4000, 8000), HOTSPOT)
        }
        if (address.isNotBlank()) {
            val host = Ipv4.host(address)
            // the roof board may be busy knocking on the ground board's door, so it gets more time
            val read = if (board == Board.ROOF) 8000 else 4000
            net.homeSubnetFor(host)?.let { add(address, Transport(it.network, 3000, read), HOME_WIFI) }
            val route = net.routeTo(host)
            // on mobile data alone, a home address leads nowhere
            if (route != Route.NONE && !(route == Route.MOBILE && Ipv4.isPrivate(host))) {
                val home = route == Route.HOME_WIFI
                add(
                    address, Transport(null, if (home) 3000 else 5000, if (home) read else 8000),
                    when { home && !net.vpn -> HOME_WIFI; net.vpn -> net.vpnName; else -> "Network" }
                )
            }
        }
        if (pairing != null) add(server(pairing, board))
    }

    private suspend fun ask(l: Link): Probe = l.dev.probe(expect = l.board.deviceId)

    /**
     * The first way in the list that works. A better way that is slower than a lesser one gets a moment longer,
     * so the phone doesn't settle for the internet just because the home Wi-Fi took a little time.
     */
    private suspend fun pick(tries: List<Pair<Link, Deferred<Probe>>>): Link? {
        tries.forEachIndexed { i, (link, job) ->
            var r: Probe? = null
            while (r == null) {
                r = withTimeoutOrNull(100) { job.await() }
                if (r == null && tries.drop(i + 1).any { it.second.isCompleted && it.second.await().works }) {
                    r = withTimeoutOrNull(1500) { job.await() } ?: Probe.NO_ANSWER
                }
            }
            if (r.works) return link
        }
        return null
    }

    suspend fun connect(): Result {
        // On its own scope: the ways that lose the race must not hold up the answer.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun start(b: Board) = ways(b).map { it to scope.async { ask(it) } }
        // With the hotspot joined, the home network is gone and the ground board with it.
        val ground = if (hotspot != null) emptyList() else start(Board.GROUND)
        val roof = start(Board.ROOF)
        pick(ground)?.let { l -> return Result.Found(l.copy(best = l == ground.first().first)) }
        pick(roof)?.let { return Result.Found(it) }

        val direct = ground.filter { !it.first.internet }.map { it.second.await() }
        val server = (ground + roof).filter { it.first.internet }.map { it.second.await() }
        val serverUp = server.any { it == Probe.BOARD_OFF }
        return if (Probe.OTHER_DEVICE in direct && !serverUp) Result.WrongDevice
        else Result.Nothing(serverUp, server.any { it == Probe.BAD_KEY })
    }

    /** A way to [board] that doesn't go through the server, or null. Needed to hand over keys and passwords. */
    suspend fun direct(board: Board): Link? {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return pick(ways(board).filter { !it.internet }.map { it to scope.async { ask(it) } })
    }

    /** Checks only the ground board's address, for the Test button. */
    suspend fun checkAddress(): Result {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tries = ways(Board.GROUND).filter { !it.internet }.map { it to scope.async { ask(it) } }
        pick(tries)?.let { return Result.Found(it) }
        return if (tries.any { it.second.await() == Probe.OTHER_DEVICE }) Result.WrongDevice else Result.Nothing(false, false)
    }

    companion object {
        const val HOTSPOT_IP = "192.168.4.1"
        const val HOME_WIFI = "Home Wi-Fi"
        const val HOTSPOT = "Roof hotspot"
        const val INTERNET = "Internet"

        fun server(p: Pairing, board: Board) = Link(
            HttpPumpDevice("${p.url}/d/${board.path}", p.appKey).apply { transport = Transport(null, 6000, 15000) },
            board, INTERNET, internet = true,
        )
    }
}
