package com.dataproxy.proxy

import android.util.Log
import com.dataproxy.network.ProxyNetworkProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One HTTP/1.x proxy conversation.
 *
 * CONNECT becomes a raw tunnel. A plain `GET http://host/...` is rewritten and
 * forwarded as a single transaction: both sides are told `Connection: close`,
 * so the end of the origin's stream is the end of the response and nothing here
 * has to parse one.
 */
class HttpProxyConnection(
    private val clientSocket: Socket,
    private val network: ProxyNetworkProvider,
    private val registry: ConnectionRegistry,
    private val scope: CoroutineScope,
    private val authProvider: () -> AuthConfig,
) {
    // Written by this connection's coroutine, read by HttpProxyServer.stop() on
    // another thread when it force-closes everything.
    @Volatile private var upstream: Socket? = null
    @Volatile private var entry: ConnectionRegistry.Connection? = null

    /** Latches when the final response begins, ours or the origin's, never both. */
    private val responseStarted = AtomicBoolean(false)

    /** nanoTime at which the client closed its sending side, null until then. */
    @Volatile private var clientDoneAtNs: Long? = null

    /** Set once the whole request body has been read from the client. */
    @Volatile private var bodyRead = false

    /** The request can no longer be completed from the client's side. */
    private class ClientGoneException(cause: Throwable? = null) :
        IOException("client left mid-request", cause)

    /**
     * Tear this conversation down from outside. Closing the sockets is the only
     * way to release relay threads, see [Socks5Connection.abort].
     */
    fun abort() {
        runCatching { clientSocket.close() }
        runCatching { upstream?.close() }
    }

    fun handle(): Job = scope.launch(RelayDispatcher) {
        try {
            clientSocket.tcpNoDelay = true
            clientSocket.soTimeout = HANDSHAKE_TIMEOUT_MS
            // Everything read from the client goes through this one stream. It
            // may already hold bytes past the head (a body, or a TLS hello sent
            // along with CONNECT) that reading the socket directly would skip.
            val input = BufferedInputStream(clientSocket.getInputStream(), BUFFER_SIZE)
            val output = clientSocket.getOutputStream()

            val head = readHead(input) ?: return@launch
            val request = HttpProxyProtocol.parse(head)
            if (!HttpProxyProtocol.authenticated(request.headers, authProvider())) {
                respond(
                    407, "Proxy Authentication Required",
                    "Proxy-Authenticate: Basic realm=\"DataProxy\"\r\n",
                )
                return@launch
            }

            val remote = connect(request.target) ?: return@launch
            // Without this a client or origin that vanishes with no FIN or RST
            // would hold its connection slot forever, same as in Socks5Connection.
            runCatching { clientSocket.keepAlive = true }
            runCatching { remote.keepAlive = true }

            val peer = clientSocket.remoteSocketAddress as? InetSocketAddress
            entry = registry.open(
                clientHost = peer?.address?.hostAddress ?: "unknown",
                clientPort = peer?.port ?: 0,
                target = request.target.label(),
            )
            if (request.isConnect) tunnel(input, output, remote)
            else forward(input, output, remote, request)
        } catch (e: HttpProxyProtocol.BadRequest) {
            respond(e.status, e.reason)
        } catch (_: SocketTimeoutException) {
            respond(408, "Request Timeout")
        } catch (e: IllegalStateException) {
            Log.w(TAG, "outbound network unavailable: ${e.message}")
            respond(503, "Service Unavailable")
        } catch (t: Throwable) {
            Log.d(TAG, "connection error: ${t.message}")
            respond(502, "Bad Gateway")
        } finally {
            abort()
            entry?.let { registry.close(it) }
        }
    }

    // ---------------------------------------------------------------- handshake

    /**
     * The request head including its blank line, or null if the client left or
     * went quiet without sending anything. Browsers open spare connections and
     * never use them, those are closed silently rather than answered with an
     * error the browser might pair with its next request.
     */
    private fun readHead(input: InputStream): String? {
        val data = ByteArrayOutputStream(1024)
        // soTimeout only bounds each read, so a client dripping one byte at a
        // time needs an overall deadline as well.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TIMEOUT_MS.toLong())
        var matched = 0
        while (data.size() < HttpProxyProtocol.MAX_HEADER_BYTES) {
            val b = try {
                input.read()
            } catch (e: IOException) {
                if (data.size() == 0) return null
                throw e
            }
            if (b < 0) {
                if (data.size() == 0) return null
                throw IOException("incomplete request head")
            }
            if (System.nanoTime() > deadline) throw SocketTimeoutException("request head too slow")
            data.write(b)
            matched = when (b) {
                HEAD_END[matched] -> matched + 1
                CR -> 1
                else -> 0
            }
            if (matched == HEAD_END.size) return data.toString("ISO-8859-1")
        }
        throw HttpProxyProtocol.BadRequest(431, "Request Header Fields Too Large")
    }

    /** Connects to the first address that answers, or replies with an error and returns null. */
    private fun connect(target: HttpProxyProtocol.Target): Socket? {
        val resolved = network.resolveAll(target.host)
        val candidates = if (network.hasIpv6()) resolved else resolved.filter { it !is Inet6Address }
        var timedOut = false
        for (addr in candidates) {
            val remote = network.createBoundSocket()
            // Published before connecting so abort() can interrupt the attempt.
            upstream = remote
            try {
                remote.tcpNoDelay = true
                remote.connect(InetSocketAddress(addr, target.port), CONNECT_TIMEOUT_MS)
                return remote
            } catch (e: IOException) {
                timedOut = e is SocketTimeoutException
                Log.d(TAG, "connect to ${target.label()} via $addr failed: ${e.message}")
                // RST rather than FIN so the carrier drops the NAT entry now,
                // see the same step in Socks5Connection.openRemote.
                runCatching {
                    remote.setSoLinger(true, 0)
                    remote.close()
                }
                upstream = null
            }
        }
        if (timedOut) respond(504, "Gateway Timeout") else respond(502, "Bad Gateway")
        return null
    }

    // ------------------------------------------------------------------ CONNECT

    private suspend fun tunnel(input: InputStream, output: OutputStream, remote: Socket) =
        coroutineScope {
            responseStarted.set(true)
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            clientSocket.soTimeout = 0
            remote.soTimeout = 0
            // Each direction half-closes its sink when it ends, so the other can
            // still finish. Both ending is what ends the tunnel.
            launch(RelayDispatcher) { copyStream(input, remote.getOutputStream(), remote, ::countUp) }
            launch(RelayDispatcher) { copyStream(remote.getInputStream(), output, clientSocket, ::countDown) }
        }

    private fun copyStream(
        source: InputStream,
        sink: OutputStream,
        sinkSocket: Socket,
        onBytes: (Int) -> Unit,
    ) {
        val buf = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                sink.write(buf, 0, n)
                onBytes(n)
            }
        } catch (_: IOException) {
            // Peer closed, or abort() closed the socket underneath us.
        } finally {
            runCatching { if (!sinkSocket.isOutputShutdown) sinkSocket.shutdownOutput() }
        }
    }

    // --------------------------------------------------------------- plain HTTP

    private suspend fun forward(
        input: InputStream,
        output: OutputStream,
        remote: Socket,
        request: HttpProxyProtocol.Request,
    ) = coroutineScope {
        val head = HttpProxyProtocol.forwardHeader(request)
        remote.getOutputStream().write(head)
        countUp(head.size)
        // Answered here because Expect is not forwarded. The client is waiting
        // for this before it sends the body.
        if (request.expectContinue) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        val clientSide = launch(RelayDispatcher) { sendBodyThenWatchClient(input, remote, request) }
        try {
            relayResponse(remote, output)
            // Only reaches the client if the origin closed, or never answered a
            // client that had stopped sending, without a single byte of reply.
            respond(502, "Bad Gateway")
        } catch (e: IOException) {
            Log.d(TAG, "relay to ${request.target.label()} ended: ${e.message}")
            respond(502, "Bad Gateway")
        } finally {
            try {
                if (!bodyRead) drainBeforeClosing(remote, clientSide)
            } finally {
                // One transaction per connection. Also what ends clientSide.
                abort()
            }
        }
    }

    /**
     * The origin answered without wanting the rest of the body. Closing while
     * the client is still sending resets the connection, and some clients then
     * throw away the reply they had already received. So signal the end of the
     * reply and give the client a moment to notice and stop.
     */
    private suspend fun drainBeforeClosing(remote: Socket, clientSide: Job) {
        runCatching { remote.close() }
        runCatching { clientSocket.shutdownOutput() }
        withTimeoutOrNull(DRAIN_MS) { clientSide.join() }
    }

    /**
     * Copies the origin's reply until it closes.
     *
     * The read timeout is a poll, not a limit: an origin may take as long as it
     * likes while the client is still there (long polling). Once the client has
     * stopped sending, an origin that stays silent for [ORPHAN_IDLE_MS] is
     * abandoned. Otherwise every closed tab with a slow request behind it would
     * keep a connection slot until the origin gave up on its own.
     */
    private fun relayResponse(remote: Socket, output: OutputStream) {
        remote.soTimeout = POLL_MS
        val source = remote.getInputStream()
        val buf = ByteArray(BUFFER_SIZE)
        var lastByteAtNs = System.nanoTime()
        var first = true
        while (true) {
            val n = try {
                source.read(buf)
            } catch (_: SocketTimeoutException) {
                val idleSince = clientDoneAtNs?.let { maxOf(it, lastByteAtNs) } ?: continue
                val idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - idleSince)
                if (idleMs >= ORPHAN_IDLE_MS) return
                continue
            }
            if (n < 0) return
            // The body side may have answered already, with a 400.
            if (first && !responseStarted.compareAndSet(false, true)) return
            first = false
            output.write(buf, 0, n)
            countDown(n)
            lastByteAtNs = System.nanoTime()
        }
    }

    /**
     * Sends the request body, then keeps reading the client purely to find out
     * when it leaves. Nobody else reads that socket while the origin is thinking,
     * so without this a client that hung up would go unnoticed.
     */
    private fun sendBodyThenWatchClient(
        input: InputStream,
        remote: Socket,
        request: HttpProxyProtocol.Request,
    ) {
        try {
            clientSocket.soTimeout = BODY_TIMEOUT_MS
            val sink = remote.getOutputStream()
            if (request.chunked) sendChunked(input, sink)
            else request.contentLength?.let { sendExactly(input, sink, it) }
            bodyRead = true
        } catch (_: ClientGoneException) {
            // The origin would wait forever for the rest of the body.
            abort()
            return
        } catch (e: HttpProxyProtocol.BadRequest) {
            respond(e.status, e.reason)
            abort()
            return
        } catch (_: IOException) {
            // The origin stopped reading, usually because it has already
            // answered (401, 413). relayResponse delivers that, so carry on
            // reading and discarding, see drainBeforeClosing.
        }

        try {
            clientSocket.soTimeout = 0
            val discard = ByteArray(1024)
            while (input.read(discard) >= 0) Unit
        } catch (_: IOException) {
            abort()
            return
        }
        // A clean close can also be a client that is done sending and still
        // reading, so pass it on as a half-close, exactly as a tunnel would, and
        // let the origin finish.
        clientDoneAtNs = System.nanoTime()
        runCatching { remote.shutdownOutput() }
    }

    private fun sendExactly(input: InputStream, sink: OutputStream, total: Long) {
        val buf = ByteArray(BUFFER_SIZE)
        var left = total
        while (left > 0) {
            val n = readClient(input, buf, minOf(left, buf.size.toLong()).toInt())
            sink.write(buf, 0, n)
            countUp(n)
            left -= n
        }
    }

    /**
     * Relays a chunked body chunk by chunk, which is the only way to know where
     * it ends. Sizes are re-encoded, not echoed, so the origin cannot read a
     * different length than we did; chunk extensions are dropped.
     */
    private fun sendChunked(input: InputStream, sink: OutputStream) {
        fun send(bytes: ByteArray) {
            sink.write(bytes)
            countUp(bytes.size)
        }
        while (true) {
            val size = HttpProxyProtocol.parseChunkSize(readClientLine(input))
            send("${size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            if (size == 0L) break
            sendExactly(input, sink, size)
            if (readClientLine(input).isNotEmpty()) throw HttpProxyProtocol.BadRequest(400, "Bad Request")
            send(CRLF)
        }
        var trailerBytes = 0
        while (true) {
            val line = readClientLine(input)
            trailerBytes += line.length
            if (trailerBytes > HttpProxyProtocol.MAX_HEADER_BYTES) {
                throw HttpProxyProtocol.BadRequest(431, "Request Header Fields Too Large")
            }
            send("$line\r\n".toByteArray(Charsets.ISO_8859_1))
            if (line.isEmpty()) return
        }
    }

    private fun readClientLine(input: InputStream): String {
        val data = StringBuilder()
        val one = ByteArray(1)
        while (data.length <= MAX_LINE) {
            readClient(input, one, 1)
            val c = (one[0].toInt() and 0xFF).toChar()
            if (c == '\n') {
                if (data.isEmpty() || data.last() != '\r') break
                data.setLength(data.length - 1)
                if (data.any { it < ' ' && it != '\t' }) break
                return data.toString()
            }
            data.append(c)
        }
        throw HttpProxyProtocol.BadRequest(400, "Bad Request")
    }

    /** Reads at least one byte. Every way of failing means the client is gone. */
    private fun readClient(input: InputStream, buf: ByteArray, max: Int): Int {
        val n = try {
            input.read(buf, 0, max)
        } catch (e: IOException) {
            throw ClientGoneException(e)
        }
        if (n < 0) throw ClientGoneException()
        return n
    }

    // ------------------------------------------------------------------ helpers

    private fun countUp(n: Int) { entry?.let { registry.recordUp(it, n) } }
    private fun countDown(n: Int) { entry?.let { registry.recordDown(it, n) } }

    /** Sends a final response of our own, unless one is already under way. */
    private fun respond(status: Int, reason: String, extraHeaders: String = "") {
        if (!responseStarted.compareAndSet(false, true)) return
        runCatching {
            clientSocket.getOutputStream().run {
                write(
                    ("HTTP/1.1 $status $reason\r\nConnection: close\r\n" +
                        "Content-Length: 0\r\n$extraHeaders\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
        }
    }

    companion object {
        private const val TAG = "HttpProxyConn"

        private const val BUFFER_SIZE = 16 * 1024
        private const val MAX_LINE = 8 * 1024
        private const val HANDSHAKE_TIMEOUT_MS = 15_000
        private const val CONNECT_TIMEOUT_MS = 15_000

        /** Longest pause tolerated in the middle of a request body. */
        private const val BODY_TIMEOUT_MS = 120_000

        /** How often a silent origin read wakes up to check on the client. */
        private const val POLL_MS = 5_000
        private const val ORPHAN_IDLE_MS = 30_000L

        private const val DRAIN_MS = 2_000L

        private const val CR = 13
        private val HEAD_END = intArrayOf(13, 10, 13, 10)
        private val CRLF = byteArrayOf(13, 10)
    }
}
