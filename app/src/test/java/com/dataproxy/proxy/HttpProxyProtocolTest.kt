package com.dataproxy.proxy

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class HttpProxyProtocolTest {
    private fun parse(line: String, headers: String = "") =
        HttpProxyProtocol.parse(line + "\r\n" + headers + "\r\n")

    @Test fun connectAuthority() {
        val req = parse("CONNECT example.org:443 HTTP/1.1")
        assertTrue(req.isConnect)
        assertEquals("example.org", req.target.host)
        assertEquals(443, req.target.port)
        assertEquals("2001:db8::1", HttpProxyProtocol.parseAuthority("[2001:db8::1]:443").host)
        assertEquals("127.0.0.1", HttpProxyProtocol.parseAuthority("127.0.0.1:80").host)
        assertBad(400) { HttpProxyProtocol.parseAuthority("2001:db8::1:443") }
    }

    @Test fun normalizeAbsoluteRequest() {
        val req = parse("GET http://example.org:8081/a?q=1 HTTP/1.1",
            "Proxy-Authorization: Basic secret\r\nProxy-Connection: keep-alive\r\nX-Test: yes\r\n")
        assertEquals("/a?q=1", req.path)
        val forwarded = String(HttpProxyProtocol.forwardHeader(req), Charsets.ISO_8859_1)
        assertTrue(forwarded.startsWith("GET /a?q=1 HTTP/1.1\r\n"))
        assertTrue(forwarded.contains("Host: example.org:8081\r\n"))
        assertTrue(forwarded.contains("X-Test: yes\r\n"))
        assertTrue(forwarded.endsWith("Connection: close\r\n\r\n"))
        assertFalse(forwarded.contains("Proxy-Authorization"))
        assertFalse(forwarded.contains("Proxy-Connection"))
    }

    @Test fun rejectsHttpsAbsoluteForm() {
        assertBad(400) { parse("GET https://example.org/ HTTP/1.1") }
    }

    @Test fun rejectsBadAuthorityAndHeaders() {
        assertBad(400) { parse("CONNECT example.org:99999 HTTP/1.1") }
        assertBad(400) { parse("CONNECT example.org HTTP/1.1") }
        assertBad(400) { parse("GET http://example.org/ HTTP/1.1", "WrongHeader\r\n") }
        assertBad(400) { parse("POST http://example.org/ HTTP/1.1",
            "Content-Length: 3\r\nTransfer-Encoding: chunked\r\n") }
    }

    @Test fun enforcesHeaderSize() {
        assertBad(431) {
            parse("GET http://example.org/ HTTP/1.1", "X-Test: " + "a".repeat(25000) + "\r\n")
        }
    }

    @Test fun basicProxyAuthentication() {
        val cfg = AuthConfig(enabled = true, username = "user", password = "pw")
        val basic = Base64.getEncoder().encodeToString("user:pw".toByteArray())
        val yes = listOf("Proxy-Authorization" to ("Basic " + basic))
        assertTrue(HttpProxyProtocol.authenticated(yes, cfg))
        assertFalse(HttpProxyProtocol.authenticated(emptyList(), cfg))
        assertFalse(HttpProxyProtocol.authenticated(listOf("Proxy-Authorization" to "Basic !!!!"), cfg))
        assertFalse(HttpProxyProtocol.authenticated(
            listOf("Proxy-Authorization" to "Basic " +
                Base64.getEncoder().encodeToString("user:bad".toByteArray())), cfg))
        assertTrue(HttpProxyProtocol.authenticated(emptyList(), AuthConfig.Disabled))
    }

    @Test fun validatesTransferEncoding() {
        val req = parse("POST http://example.org/upload HTTP/1.1", "Transfer-Encoding: chunked\r\n")
        assertTrue(req.chunked)
        assertNull(req.contentLength)
        assertTrue(String(HttpProxyProtocol.forwardHeader(req)).contains("Transfer-Encoding: chunked"))
    }

    @Test fun acceptsUrlsBrowsersActuallySend() {
        for (tail in listOf("/css?family=Roboto|Lato", "/a?q={x}", "/a?ids[]=1", "/a[1].jpg", "/a%zz", "/a^b`c")) {
            assertEquals(tail, parse("GET http://example.org$tail HTTP/1.1").path)
        }
        assertEquals("/?q=1", parse("GET http://example.org?q=1 HTTP/1.1").path)
        assertEquals("/", parse("GET http://example.org HTTP/1.1").path)
        val req = parse("GET http://my_host:/x HTTP/1.1")
        assertEquals(HttpProxyProtocol.Target("my_host", 80), req.target)
    }

    @Test fun rejectsAuthoritiesThatCouldMislead() {
        for (url in listOf("http://good.org@evil.org/", "http://good.org\\@evil.org/", "http:///x",
            "http://a:+80/", "http://a:0/", "http://[::1/", "http://[evil.org]/", "http://a\tb/", "/x")) {
            assertBad(400) { parse("GET $url HTTP/1.1") }
        }
    }

    @Test fun stripsUpgradeInsteadOfRefusing() {
        val req = parse("GET http://example.org/ HTTP/1.1",
            "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\nHTTP2-Settings: AAMAAABk\r\n")
        val forwarded = String(HttpProxyProtocol.forwardHeader(req), Charsets.ISO_8859_1)
        assertEquals("GET / HTTP/1.1\r\nHost: example.org\r\nConnection: close\r\n\r\n", forwarded)
    }

    @Test fun framingHeadersSurviveConnectionNaming() {
        val req = parse("POST http://example.org/ HTTP/1.1",
            "Connection: Content-Length, X-Hop\r\nContent-Length: 3\r\nX-Hop: 1\r\n")
        val forwarded = String(HttpProxyProtocol.forwardHeader(req), Charsets.ISO_8859_1)
        assertTrue(forwarded.contains("Content-Length: 3\r\n"))
        assertFalse(forwarded.contains("X-Hop"))
    }

    @Test fun parsesChunkSizes() {
        assertEquals(26L, HttpProxyProtocol.parseChunkSize("1a;name=value"))
        assertEquals(0L, HttpProxyProtocol.parseChunkSize("0"))
        for (bad in listOf("", "+5", "-5", "0x5", "5 5", "ffffffffffffffff")) {
            assertBad(400) { HttpProxyProtocol.parseChunkSize(bad) }
        }
    }

    @Test fun blankStoredCredentialsFailClosed() {
        val blank = listOf("Proxy-Authorization" to "Basic " + Base64.getEncoder().encodeToString(":".toByteArray()))
        assertFalse(HttpProxyProtocol.authenticated(blank, AuthConfig(enabled = true, username = "", password = "")))
    }

    private fun assertBad(status: Int, block: () -> Unit) {
        try {
            block()
            fail("Expected HTTP " + status)
        } catch (e: HttpProxyProtocol.BadRequest) {
            assertEquals(status, e.status)
        }
    }
}
