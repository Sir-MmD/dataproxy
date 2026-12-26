package com.dataproxy.proxy

import android.util.Log
import com.dataproxy.network.ProxyNetworkProvider
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP proxy listener on its own port, there is no protocol sniffing on the
 * SOCKS5 one. One [start] / [stop] cycle.
 *
 * The lifecycle is deliberately the same as [Socks5Server], step for step, and
 * the reasons for each step are documented there. A fix to one accept loop or
 * teardown almost certainly belongs in the other too.
 */
class HttpProxyServer(
    private val bindAddress: String,
    private val port: Int,
    private val network: ProxyNetworkProvider,
    private val registry: ConnectionRegistry,
    private val onFatal: (Throwable) -> Unit,
    private val authProvider: () -> AuthConfig,
    private val limiter: ConnectionLimiter,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Every conversation in flight, so [stop] can force them closed. */
    private val liveConnections = ConcurrentHashMap.newKeySet<HttpProxyConnection>()

    /** Keeps a descheduled accept loop from reporting into a later cycle. */
    private val fatalSpent = AtomicBoolean(false)

    @Volatile var running = false
        private set

    fun start() {
        if (running) return
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), BACKLOG)
            }
        } catch (e: IOException) {
            Log.e(TAG, "bind failed on $bindAddress:$port", e)
            if (fatalSpent.compareAndSet(false, true)) onFatal(e)
            return
        }
        serverSocket = socket
        running = true
        Log.i(TAG, "listening on ${socket.inetAddress.hostAddress}:${socket.localPort}")

        acceptJob = scope.launch {
            var consecutiveFailures = 0
            try {
                while (running) {
                    val client = try {
                        socket.accept()
                    } catch (e: IOException) {
                        if (!running || socket.isClosed) break
                        if (++consecutiveFailures > MAX_ACCEPT_FAILURES) {
                            Log.e(TAG, "accept failing persistently, giving up: ${e.message}")
                            break
                        }
                        Log.w(TAG, "accept error, continuing: ${e.message}")
                        delay(ACCEPT_RETRY_DELAY_MS * consecutiveFailures)
                        continue
                    }
                    consecutiveFailures = 0
                    if (!limiter.tryAcquire()) {
                        Log.w(TAG, "at capacity, rejecting ${client.remoteSocketAddress}")
                        runCatching { client.close() }
                        continue
                    }
                    val conn = HttpProxyConnection(client, network, registry, scope, authProvider)
                    liveConnections.add(conn)
                    // Re-check after publishing: stop() clears `running` before
                    // it snapshots liveConnections, so exactly one side sees
                    // a connection accepted in between.
                    if (!running) {
                        liveConnections.remove(conn)
                        limiter.release()
                        conn.abort()
                        break
                    }
                    conn.handle().invokeOnCompletion {
                        liveConnections.remove(conn)
                        limiter.release()
                    }
                }
            } finally {
                Log.i(TAG, "accept loop exited")
                // `running` stays true on purpose, stop() is a no-op without it.
                if (running && fatalSpent.compareAndSet(false, true)) {
                    onFatal(IOException("accept loop exited unexpectedly"))
                }
            }
        }
    }

    fun stop() {
        if (!running) return
        // Both before anything else, see Socks5Server.stop().
        running = false
        fatalSpent.set(true)
        runCatching { serverSocket?.close() }
        serverSocket = null

        // Off the caller's thread, and not on `scope`, which is cancelled below.
        val doomed = liveConnections.toList()
        if (doomed.isNotEmpty()) {
            Log.i(TAG, "closing ${doomed.size} live connection(s)")
            CoroutineScope(RelayDispatcher + CoroutineExceptionHandler { _, _ -> }).launch {
                doomed.forEach { runCatching { it.abort() } }
            }
        }

        acceptJob?.cancel()
        acceptJob = null
        scope.cancel()
        Log.i(TAG, "stopped")
    }

    companion object {
        private const val TAG = "HttpProxyServer"
        private const val BACKLOG = 64
        private const val ACCEPT_RETRY_DELAY_MS = 50L
        private const val MAX_ACCEPT_FAILURES = 20
    }
}
