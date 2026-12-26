package com.dataproxy.network

import android.net.Network
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * The network outbound traffic leaves on. Both listeners talk to this and
 * neither knows which [NetworkMode] is behind it.
 *
 * Implementations bind individual outbound sockets only. Never the listener,
 * and never the process: see the note in [CellularNetworkProvider]'s callback.
 */
interface ProxyNetworkProvider {
    val state: StateFlow<State>

    fun start()
    fun stop()

    /** Suspend until the network is up, or return null on [timeoutMs]. */
    suspend fun awaitAvailable(timeoutMs: Long): Network?

    /** Every address for [host], resolved over this network. Empty on failure. */
    fun resolveAll(host: String): List<InetAddress>

    /** Whether this network can carry IPv6 at all. */
    fun hasIpv6(): Boolean

    /** Throws IllegalStateException when the network is not up. */
    fun createBoundSocket(): Socket

    /** Throws IllegalStateException when the network is not up. */
    fun createBoundDatagramSocket(): DatagramSocket

    sealed interface State {
        data object Idle : State
        data object Requesting : State
        data class Available(val network: Network) : State
        data object Lost : State
        data object Unavailable : State
    }
}
