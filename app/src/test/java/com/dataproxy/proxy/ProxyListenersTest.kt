package com.dataproxy.proxy

import android.net.Network
import com.dataproxy.network.ProxyNetworkProvider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Both listeners, for real, over loopback sockets. */
class ProxyListenersTest {

    private val registry = ConnectionRegistry()
    private val cleanup = mutableListOf<Closeable>()

    @After fun tearDown() = cleanup.asReversed().forEach { runCatching { it.close() } }

    // ---------------------------------------------------------------- traffic

    @Test fun forwardsPlainRequests() {
        val proxy = startHttp()
        val origin = echoOrigin()
        assertEquals("GET /a?b=c|d 0", exchange(proxy, "GET http://h:$origin/a?b=c|d HTTP/1.1\r\n\r\n").body())
        assertEquals("POST /p 5", exchange(proxy,
            "POST http://h:$origin/p HTTP/1.1\r\nContent-Length: 5\r\n\r\nhello").body())
    }

    @Test fun relaysChunkedBodiesWithCanonicalSizes() {
        var received = ""
        val origin = origin { s ->
            s.readHead()
            val sb = StringBuilder()
            while (!sb.endsWith("0\r\nX-T: 1\r\n\r\n")) sb.append(s.getInputStream().read().toChar())
            received = sb.toString()
            s.reply("ok")
        }
        val response = exchange(startHttp(), "POST http://h:$origin/ HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
            "005;ext=1\r\nhello\r\n0\r\nX-T: 1\r\n\r\n")
        assertEquals("ok", response.body())
        assertEquals("5\r\nhello\r\n0\r\nX-T: 1\r\n\r\n", received)
    }

    @Test fun answersMalformedChunksWith400() {
        val origin = origin { s -> s.getInputStream().readBytes() }
        val response = exchange(startHttp(),
            "POST http://h:$origin/ HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n+5\r\nhello\r\n")
        assertTrue(response, response.startsWith("HTTP/1.1 400 "))
    }

    @Test fun tunnelsBytesUnchanged() {
        val payload = ByteArray(5_000_000) { (it * 31).toByte() }
        val origin = origin { s -> s.readHead(); s.getOutputStream().write(payload); s.close() }
        connect(startHttp()).use { c ->
            // The first bytes of the tunnel travel in the same write as CONNECT.
            c.send("CONNECT h:$origin HTTP/1.1\r\n\r\nGET / HTTP/1.1\r\n\r\n")
            assertEquals("HTTP/1.1 200 Connection Established\r\n\r\n", c.readHead())
            assertArrayEquals(payload, c.getInputStream().readBytes())
        }
    }

    @Test fun deliversAnEarlyRefusalWhileTheBodyIsStillComing() {
        val origin = origin { s ->
            s.readHead()
            s.getOutputStream().write("HTTP/1.1 413 Too Large\r\nContent-Length: 0\r\n\r\n".toByteArray())
            s.shutdownOutput()
            Thread.sleep(60_000)
        }
        connect(startHttp()).use { c ->
            c.send("POST http://h:$origin/ HTTP/1.1\r\nContent-Length: 50000000\r\n\r\n")
            // Never fails: the proxy keeps reading until the client has the reply.
            repeat(20) { c.getOutputStream().write(ByteArray(10_000)); Thread.sleep(5) }
            assertTrue(c.readHead().startsWith("HTTP/1.1 413 "))
        }
        awaitActive(0)
    }

    @Test fun reports502WhenTheOriginSaysNothing() {
        val origin = origin { s -> s.readHead(); s.close() }
        val response = exchange(startHttp(), "GET http://h:$origin/ HTTP/1.1\r\n\r\n")
        assertTrue(response, response.startsWith("HTTP/1.1 502 "))
    }

    @Test fun requiresCredentialsWhenAuthIsOn() {
        val proxy = startHttp(auth = AuthConfig(enabled = true, username = "u", password = "p"))
        val origin = echoOrigin()
        val refused = exchange(proxy, "CONNECT h:$origin HTTP/1.1\r\n\r\n")
        assertTrue(refused, refused.startsWith("HTTP/1.1 407 ") && "Proxy-Authenticate: Basic" in refused)
        assertEquals("GET / 0", exchange(proxy,
            "GET http://h:$origin/ HTTP/1.1\r\nProxy-Authorization: Basic dTpw\r\n\r\n").body())
    }

    // ------------------------------------------------------- connection slots

    @Test fun releasesTheSlotWhenTheClientLeavesMidRequest() {
        // Closes on EOF, as ordinary servers do.
        val origin = origin { s -> s.getInputStream().readBytes(); s.close() }
        connect(startHttp()).use { it.send("GET http://h:$origin/ HTTP/1.1\r\n\r\n"); awaitActive(1) }
        awaitActive(0)
    }

    @Test fun releasesTheSlotWhenTheBodyIsCutOff() {
        // Ignores EOF, so only the proxy giving up can end this one.
        val origin = origin { Thread.sleep(60_000) }
        connect(startHttp()).use {
            it.send("POST http://h:$origin/ HTTP/1.1\r\nContent-Length: 100\r\n\r\n0123456789"); awaitActive(1)
        }
        awaitActive(0)
    }

    @Test fun bothListenersShareOneCap() {
        val limiter = ConnectionLimiter { 3 }
        val http = startHttp(limiter)
        val socks = startSocks(limiter)
        val origin = origin { Thread.sleep(60_000) }
        repeat(6) {
            cleanup += connect(http).also { c -> runCatching { c.send("CONNECT h:$origin HTTP/1.1\r\n\r\n") } }
            cleanup += connect(socks).also { c ->
                runCatching {
                    c.getOutputStream().write(byteArrayOf(5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1,
                        (origin shr 8).toByte(), origin.toByte()))
                }
            }
        }
        awaitActive(3)
        Thread.sleep(300)
        assertEquals(3, active())
    }

    @Test fun limiterNeverOversubscribesAndHonoursLiveChanges() {
        var cap = 100
        val limiter = ConnectionLimiter { cap }
        val taken = java.util.concurrent.atomic.AtomicInteger()
        List(8) { thread { repeat(1000) { if (limiter.tryAcquire()) taken.incrementAndGet() } } }.forEach { it.join() }
        assertEquals(100, taken.get())
        limiter.release()
        assertTrue(limiter.tryAcquire())
        assertTrue(!limiter.tryAcquire())
        cap = 0
        assertTrue("0 means unlimited", limiter.tryAcquire())
    }

    // ---------------------------------------------------------------- harness

    /** Resolves every name to loopback and binds to nothing. */
    private object Loopback : ProxyNetworkProvider {
        override val state = MutableStateFlow<ProxyNetworkProvider.State>(ProxyNetworkProvider.State.Idle)
        override fun start() = Unit
        override fun stop() = Unit
        override suspend fun awaitAvailable(timeoutMs: Long): Network? = null
        override fun resolveAll(host: String) = listOf(LOCALHOST)
        override fun hasIpv6() = false
        override fun createBoundSocket() = Socket()
        override fun createBoundDatagramSocket() = DatagramSocket()
    }

    private fun startHttp(
        limiter: ConnectionLimiter = ConnectionLimiter { 0 },
        auth: AuthConfig = AuthConfig.Disabled,
    ): Int {
        val port = freePort()
        val server = HttpProxyServer("127.0.0.1", port, Loopback, registry, { throw it }, { auth }, limiter)
        server.start()
        cleanup += Closeable { server.stop() }
        return port
    }

    private fun startSocks(limiter: ConnectionLimiter): Int {
        val port = freePort()
        val server = Socks5Server("127.0.0.1", port, Loopback, registry, { throw it }, limiter = limiter)
        server.start()
        cleanup += Closeable { server.stop() }
        return port
    }

    private fun origin(handler: (Socket) -> Unit): Int {
        val server = ServerSocket(0, 50, LOCALHOST).also { cleanup += it }
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handler(s) } }
            }
        }
        return server.localPort
    }

    /** Replies with "METHOD target body-length". */
    private fun echoOrigin() = origin { s ->
        val head = s.readHead()
        val length = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = s.getInputStream().readNBytes(length)
        s.reply(head.substringBefore(" HTTP/") + " ${body.size}")
    }

    private fun Socket.reply(body: String) {
        send("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body")
        close()
    }

    private fun Socket.send(text: String) = getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1))

    private fun Socket.readHead(): String {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = getInputStream().read()
            if (b < 0) break
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun connect(port: Int) = Socket(LOCALHOST, port).apply { soTimeout = 10_000 }

    private fun exchange(port: Int, request: String): String = connect(port).use {
        it.send(request)
        String(it.getInputStream().readBytes(), Charsets.ISO_8859_1)
    }

    private fun String.body() = substringAfter("\r\n\r\n")

    private fun active(): Int { registry.publish(); return registry.totals.value.active }

    private fun awaitActive(expected: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (active() != expected && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals("active connections", expected, active())
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private companion object {
        val LOCALHOST: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
