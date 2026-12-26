package com.dataproxy.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket

/**
 * Outbound over Wi-Fi, or over whatever Android currently treats as the default
 * network. Cellular is not handled here, it has its own provider with its own
 * DNS client: see [CellularNetworkProvider].
 *
 * One instance per mode lives as long as the service and is started and stopped
 * repeatedly. Do not build a new one per cycle: registering a *new*
 * NetworkCallback a few ms after unregistering the previous one races inside
 * ConnectivityManager and breaks rapid stop/start. Re-registering the same
 * object is fine.
 */
class PlatformNetworkProvider(
    context: Context,
    private val mode: NetworkMode,
) : ProxyNetworkProvider {

    init {
        require(mode != NetworkMode.CELLULAR) { "cellular uses CellularNetworkProvider" }
    }

    private val cm = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow<ProxyNetworkProvider.State>(ProxyNetworkProvider.State.Idle)
    override val state: StateFlow<ProxyNetworkProvider.State> = _state.asStateFlow()

    @Volatile
    private var current: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // In Auto mode this also fires, with no onLost first, when the
            // default moves from one network to another. New sockets then
            // follow it; established tunnels stay on the network they opened on.
            current = network
            _state.value = ProxyNetworkProvider.State.Available(network)
            Log.d(TAG, "$mode available: $network")
        }

        override fun onLost(network: Network) {
            if (current == network) {
                current = null
                _state.value = ProxyNetworkProvider.State.Lost
                Log.d(TAG, "$mode lost: $network")
            }
        }

        override fun onUnavailable() {
            current = null
            _state.value = ProxyNetworkProvider.State.Unavailable
            Log.w(TAG, "$mode unavailable")
        }
    }

    private var registered = false

    @Synchronized
    override fun start() {
        if (registered) return
        // Before registering, never after: the callback runs on another thread
        // and can beat a later write, which would leave the state stuck here
        // with the network already up.
        _state.value = ProxyNetworkProvider.State.Requesting
        try {
            if (mode == NetworkMode.WIFI) {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.requestNetwork(request, callback)
            } else {
                cm.registerDefaultNetworkCallback(callback)
            }
        } catch (t: Throwable) {
            _state.value = ProxyNetworkProvider.State.Idle
            throw t
        }
        registered = true
    }

    @Synchronized
    override fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
        current = null
        _state.value = ProxyNetworkProvider.State.Idle
    }

    override suspend fun awaitAvailable(timeoutMs: Long): Network? =
        withTimeoutOrNull(timeoutMs) {
            (state.first { it is ProxyNetworkProvider.State.Available }
                as ProxyNetworkProvider.State.Available).network
        }

    private fun requireNetwork(): Network =
        current ?: throw IllegalStateException("$mode network not available")

    /**
     * The platform resolver, pinned to this network. The in-app DNS client that
     * cellular uses would be wrong here: it speaks plain UDP to the link's own
     * servers, which would bypass the user's Private DNS setting or a VPN.
     */
    override fun resolveAll(host: String): List<InetAddress> =
        runCatching { requireNetwork().getAllByName(host).toList() }.getOrElse { emptyList() }

    override fun hasIpv6(): Boolean {
        val net = current ?: return false
        val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: return false
        return lp.linkAddresses.any {
            it.address is Inet6Address &&
                !it.address.isLinkLocalAddress &&
                !it.address.isLoopbackAddress
        }
    }

    // Both close the socket if binding fails: the fd is already live by then,
    // and waiting for GC to reclaim it loses the race against RLIMIT_NOFILE.
    override fun createBoundSocket(): Socket {
        val socket = Socket()
        try {
            requireNetwork().bindSocket(socket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        return socket
    }

    override fun createBoundDatagramSocket(): DatagramSocket {
        val socket = DatagramSocket()
        try {
            requireNetwork().bindSocket(socket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        return socket
    }

    companion object {
        private const val TAG = "PlatformNetwork"
    }
}
