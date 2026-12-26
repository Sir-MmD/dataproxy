package com.dataproxy.proxy

import java.security.MessageDigest
import java.util.Base64

/** HTTP/1.x proxy request parsing and rewriting. No I/O and no Android types. */
internal object HttpProxyProtocol {
    const val MAX_HEADER_BYTES = 24 * 1024
    const val MAX_REQUEST_LINE_BYTES = 8 * 1024

    private const val DEFAULT_HTTP_PORT = 80
    private const val HTTP_SCHEME = "http://"

    private val TOKEN = Regex("[!#$%&'*+.^_`~0-9A-Za-z|-]+")
    private val DIGITS = Regex("[0-9]+")

    // 15 digits is as large as a positive Long can get without overflow checks.
    private val CHUNK_SIZE = Regex("[0-9A-Fa-f]{1,15}")

    // Underscores are not legal in hostnames but plenty of real ones use them.
    private val HOSTNAME = Regex("[0-9A-Za-z._-]+")
    private val IPV6_LITERAL = Regex("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*")

    /** Framing headers are always forwarded, even if `Connection` names them. */
    private val FRAMING = setOf("content-length", "transfer-encoding")

    /**
     * Headers that describe the client-to-proxy hop. `Upgrade` is dropped rather
     * than refused: ignoring it is what the spec asks of a proxy that does not
     * support it, and clients that offer h2c on every plain request carry on in
     * HTTP/1.1.
     */
    private val HOP_BY_HOP = setOf(
        "host", "connection", "proxy-connection", "proxy-authorization",
        "proxy-authenticate", "keep-alive", "te", "trailer", "upgrade",
        "http2-settings", "expect",
    )

    data class Target(val host: String, val port: Int) {
        private val bracketed: String get() = if (':' in host) "[$host]" else host

        fun label(): String = "$bracketed:$port"
        fun hostHeader(): String = if (port == DEFAULT_HTTP_PORT) bracketed else label()
    }

    data class Request(
        val method: String,
        val version: String,
        val target: Target,
        /** Origin-form path and query, null for CONNECT. */
        val path: String?,
        val headers: List<Pair<String, String>>,
        val contentLength: Long?,
        val chunked: Boolean,
        val expectContinue: Boolean,
    ) {
        val isConnect: Boolean get() = path == null
    }

    class BadRequest(val status: Int, val reason: String) : Exception(reason)

    private fun badRequest(): Nothing = throw BadRequest(400, "Bad Request")

    /** [raw] is the whole head including the blank line, decoded as ISO-8859-1. */
    fun parse(raw: String): Request {
        if (raw.length > MAX_HEADER_BYTES) throw BadRequest(431, "Request Header Fields Too Large")
        if (!raw.endsWith("\r\n\r\n")) badRequest()
        val lines = raw.dropLast(4).split("\r\n")
        if (lines[0].length > MAX_REQUEST_LINE_BYTES) throw BadRequest(414, "URI Too Long")

        val requestLine = lines[0].split(' ')
        if (requestLine.size != 3) badRequest()
        val (method, rawTarget, version) = requestLine
        if (!method.matches(TOKEN)) badRequest()
        if (version != "HTTP/1.0" && version != "HTTP/1.1") badRequest()

        val headers = lines.drop(1).map(::parseHeader)
        fun values(name: String) =
            headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

        // Anything ambiguous about where the body ends is refused, not guessed:
        // disagreeing with the origin about it is request smuggling.
        val lengths = values("Content-Length").distinct()
        if (lengths.size > 1) badRequest()
        val contentLength = lengths.firstOrNull()?.let {
            it.takeIf(DIGITS::matches)?.toLongOrNull() ?: badRequest()
        }
        val encodings = values("Transfer-Encoding")
        val chunked = encodings.isNotEmpty()
        if (chunked && (contentLength != null || encodings.size != 1 ||
                !encodings[0].equals("chunked", ignoreCase = true))
        ) badRequest()

        val target: Target
        val path: String?
        if (method.equals("CONNECT", ignoreCase = true)) {
            if (contentLength != null || chunked) badRequest()
            target = parseAuthority(rawTarget)
            path = null
        } else {
            val (t, p) = parseAbsoluteForm(rawTarget)
            target = t
            path = p
        }
        return Request(
            method, version, target, path, headers, contentLength, chunked,
            // HTTP/1.0 has no interim responses, so such a client is not waiting.
            expectContinue = version == "HTTP/1.1" &&
                values("Expect").any { it.equals("100-continue", ignoreCase = true) },
        )
    }

    private fun parseHeader(line: String): Pair<String, String> {
        val colon = line.indexOf(':')
        if (colon <= 0) badRequest()
        // Also rejects folded continuation lines, since a space is not a token.
        val name = line.substring(0, colon)
        if (!name.matches(TOKEN)) badRequest()
        val value = line.substring(colon + 1).trim()
        if (value.any(::isForbiddenControl)) badRequest()
        return name to value
    }

    private fun isForbiddenControl(c: Char) = (c.code < 0x20 && c != '\t') || c.code == 0x7F

    /**
     * Splits `http://host[:port][/path][?query]` by hand.
     *
     * Deliberately not java.net.URI: it enforces RFC 2396 strictly and rejects
     * URLs that browsers send every day, such as `?family=Roboto|Lato`,
     * `?q={x}` or `/a[1].jpg`. What the path contains is between the client and
     * the origin. The proxy only has to find the authority and pass the rest on
     * byte for byte.
     */
    private fun parseAbsoluteForm(raw: String): Pair<Target, String> {
        if (!raw.startsWith(HTTP_SCHEME, ignoreCase = true)) badRequest()
        val rest = raw.substring(HTTP_SCHEME.length)
        val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
        val target = parseAuthority(rest.substring(0, end), defaultPort = DEFAULT_HTTP_PORT)
        val tail = rest.substring(end)
        if ('#' in tail || tail.any { isForbiddenControl(it) || it == '\t' }) badRequest()
        return target to if (tail.startsWith('/')) tail else "/$tail"
    }

    /** `host:port` or `[v6]:port`. The port is optional only with a [defaultPort]. */
    fun parseAuthority(authority: String, defaultPort: Int? = null): Target {
        val host: String
        val afterHost: String
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close < 0) badRequest()
            host = authority.substring(1, close)
            afterHost = authority.substring(close + 1)
            if (!host.matches(IPV6_LITERAL)) badRequest()
        } else {
            // First colon, so an unbracketed IPv6 address leaves a non-numeric
            // port behind and is refused rather than misread.
            host = authority.substringBefore(':')
            afterHost = authority.substring(host.length)
            if (!host.matches(HOSTNAME)) badRequest()
        }
        if (afterHost.isEmpty() || afterHost == ":") {
            return Target(host, defaultPort ?: badRequest())
        }
        if (!afterHost.startsWith(':')) badRequest()
        val port = afterHost.substring(1).takeIf(DIGITS::matches)?.toIntOrNull() ?: badRequest()
        if (port !in 1..65535) badRequest()
        return Target(host, port)
    }

    /** The size from a chunk header line, ignoring any chunk extension. */
    fun parseChunkSize(line: String): Long =
        line.substringBefore(';').trim().takeIf(CHUNK_SIZE::matches)?.toLong(16) ?: badRequest()

    /** Fails closed when auth is on but the stored credentials are blank. */
    fun authenticated(headers: List<Pair<String, String>>, auth: AuthConfig): Boolean {
        if (!auth.enabled) return true
        if (auth.username.isEmpty() || auth.password.isEmpty()) return false
        val value = headers
            .filter { it.first.equals("Proxy-Authorization", ignoreCase = true) }
            .singleOrNull()?.second ?: return false
        val parts = value.split(' ', limit = 2)
        if (parts.size != 2 || !parts[0].equals("Basic", ignoreCase = true)) return false
        val actual = runCatching { Base64.getDecoder().decode(parts[1].trim()) }.getOrNull()
            ?: return false
        val expected = "${auth.username}:${auth.password}".toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(actual, expected)
    }

    /** The head to send to the origin, in origin-form, asking it to close after. */
    fun forwardHeader(request: Request): ByteArray {
        val path = requireNotNull(request.path) { "CONNECT is tunnelled, not forwarded" }
        val namedByConnection = request.headers
            .filter { it.first.equals("Connection", ignoreCase = true) }
            .flatMap { it.second.split(',') }
            .map { it.trim().lowercase() }
        val dropped = HOP_BY_HOP + namedByConnection - FRAMING
        return buildString {
            append("${request.method} $path ${request.version}\r\n")
            append("Host: ${request.target.hostHeader()}\r\n")
            for ((name, value) in request.headers) {
                if (name.lowercase() !in dropped) append("$name: $value\r\n")
            }
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
    }
}
