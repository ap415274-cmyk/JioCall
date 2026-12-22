package com.pp.jiocall.jio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * The router's HTTP, written the way RusTone writes it, and kept free of
 * Android types so it can be tested on the JVM.
 *
 *  * [get]: the hand-written request of RusTone's `https_get` — origin-form
 *    path, bare `Host` (no port), `Connection: close`, no other headers.
 *    The credentials service on port 8443 is strict about this.
 *  * [getAccount]: `request_account` on port 8080 exactly as RusTone sends it
 *    through `ureq` 3.4.2: origin-form path, `accept-encoding: gzip`,
 *    `user-agent: ureq/3.4.2`, an `accept` header for any type, then
 *    `host: host:port`, keep-alive. Some ONT models answer anything else
 *    with 400.
 *
 * Redirects are not followed. The body is read by `Content-Length` or the
 * final chunk, so keep-alive answers return at once; gzip answers are
 * decoded when a router uses the gzip it was offered.
 */
internal object RouterHttp {

    class Response(
        val status: Int,
        val headers: List<Pair<String, String>>,
        val body: String,
    ) {
        /** The last header named [name] (case-insensitive). */
        fun header(name: String): String? =
            headers.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    /** `GET <path> HTTP/1.1`, `Host: <host>`, `Connection: close` — RusTone's
     *  hand-written `https_get` request (port 8443). */
    fun get(
        host: String,
        port: Int,
        path: String,
        headers: List<Pair<String, String>> = emptyList(),
        secure: Boolean = false,
        ioTimeoutMs: Int = IO_TIMEOUT_MS,
    ): Response {
        val target = host.trim()
        val head = StringBuilder()
        head.append("GET $path HTTP/1.1\r\n")
        head.append("Host: ${JioRouter.urlHost(target)}\r\n")
        head.append("Connection: close\r\n")
        for ((name, value) in headers) head.append("$name: $value\r\n")
        head.append("\r\n")
        return exchange(target, port, head.toString(), secure, ioTimeoutMs)
    }

    /** `request_account` on port 8080, byte for byte what RusTone sends through
     *  `ureq` 3.4.2: origin-form path, then `accept-encoding: gzip`,
     *  `user-agent: ureq/3.4.2`, an `accept` header for any type and
     *  `host: host:port` (lowercase names, in that order), with no `Connection`
     *  header (keep-alive). */
    fun getAccount(
        host: String,
        port: Int,
        path: String = "/request_account",
        ioTimeoutMs: Int = IO_TIMEOUT_MS,
    ): Response {
        val target = host.trim()
        val head = "GET $path HTTP/1.1\r\n" +
            "accept-encoding: gzip\r\n" +
            "user-agent: $RUSTONE_UREQ_AGENT\r\n" +
            "accept: */*\r\n" +
            "host: ${JioRouter.urlHost(target)}:$port\r\n" +
            "\r\n"
        return exchange(target, port, head, secure = false, ioTimeoutMs = ioTimeoutMs)
    }

    /** The `User-Agent` of `ureq` 3.4.2, the HTTP client RusTone depends on. */
    const val RUSTONE_UREQ_AGENT = "ureq/3.4.2"

    private fun exchange(
        target: String,
        port: Int,
        head: String,
        secure: Boolean,
        ioTimeoutMs: Int,
    ): Response {
        if (target.isEmpty()) throw JioException("enter the router's address")
        val address = try {
            InetAddress.getByName(target)
        } catch (e: Exception) {
            throw JioException("cannot find $target: ${e.message}")
        }

        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            raw.soTimeout = ioTimeoutMs
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw JioException("cannot reach $target: ${e.message}")
        }

        var socket: Socket = raw
        if (secure) {
            socket = try {
                // The Jio router has a self-signed, possibly old certificate, so trust it
                // only for local/private addresses. Public hosts use the system trust store.
                val context = if (isLocalAddress(address)) insecureContext() else SSLContext.getDefault()
                (context.socketFactory.createSocket(raw, target, port, true) as SSLSocket).also {
                    it.startHandshake()
                }
            } catch (e: Exception) {
                runCatching { raw.close() }
                throw JioException("cannot talk to $target: ${e.message}")
            }
        }

        try {
            val output = socket.getOutputStream()
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.flush()

            // Routers often close without TLS's close_notify; what came is the answer.
            // A keep-alive answer is whole at its Content-Length or final chunk.
            val input = socket.getInputStream()
            val collected = ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            while (true) {
                val read = try {
                    input.read(buffer)
                } catch (timeout: SocketTimeoutException) {
                    throw JioException("$target took too long to answer")
                } catch (e: java.io.IOException) {
                    // Routers often close without TLS close_notify after the full answer.
                    if (collected.size() > 0) break
                    throw JioException("cannot read the answer from $target: ${e.message}")
                }
                if (read < 0) break
                collected.write(buffer, 0, read)
                if (responseComplete(collected.toByteArray())) break
            }
            val bytes = collected.toByteArray()
            if (bytes.isEmpty()) throw JioException("no answer from $target")
            return parseResponse(bytes)
        } catch (e: JioException) {
            throw e
        } catch (e: Exception) {
            throw JioException("cannot talk to $target: ${e.message}")
        } finally {
            runCatching { socket.close() }
            runCatching { raw.close() }
        }
    }

    /** Reads the status line, headers and (chunked, gzipped or plain) body. */
    fun parseResponse(raw: ByteArray): Response {
        val text = String(raw, Charsets.ISO_8859_1)
        val split = text.indexOf("\r\n\r\n")
        if (split < 0) throw JioException("the router's answer has no HTTP header")
        val head = text.substring(0, split)
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw JioException("unexpected answer: $statusLine")
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }
        var body = raw.copyOfRange(split + 4, raw.size)
        val chunked = headers.any { (name, value) ->
            name.equals("Transfer-Encoding", ignoreCase = true) && value.contains("chunked", ignoreCase = true)
        }
        if (chunked) body = dechunk(body)
        val gzipped = headers.any { (name, value) ->
            name.equals("Content-Encoding", ignoreCase = true) && value.contains("gzip", ignoreCase = true)
        }
        if (gzipped && body.isNotEmpty()) {
            // We advertise gzip in the ureq-style request; undo it when a router uses it.
            body = runCatching {
                GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() }
            }.getOrDefault(body)
        }
        return Response(status, headers, String(body, Charsets.UTF_8))
    }

    /** The data of a `Transfer-Encoding: chunked` body. */
    fun dechunk(body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var offset = 0
        while (offset < body.size) {
            val lineEnd = indexOfCrlf(body, offset)
            if (lineEnd < 0) break
            val sizeText = String(body, offset, lineEnd - offset, Charsets.ISO_8859_1).substringBefore(';').trim()
            val size = sizeText.toIntOrNull(16) ?: break
            val start = lineEnd + 2
            if (size == 0 || start + size > body.size) break
            out.write(body, start, size)
            offset = start + size + 2
            if (offset >= body.size) break
        }
        return out.toByteArray()
    }

    /** Whether [raw] already holds the whole answer: the header and the body
     *  promised by `Content-Length` or a final chunk. An answer with neither
     *  is whole only when the server closes the connection. */
    private fun responseComplete(raw: ByteArray): Boolean {
        val headEnd = indexOfHeaderEnd(raw)
        if (headEnd < 0) return false
        val head = String(raw, 0, headEnd, Charsets.ISO_8859_1)
        val lines = head.split("\r\n")
        val status = lines.firstOrNull().orEmpty().split(' ').getOrNull(1)?.toIntOrNull()
        // 1xx, 204 and 304 answers carry no body.
        if (status != null && (status in 100..199 || status == 204 || status == 304)) return true
        val bodyStart = headEnd + 4
        var contentLength = -1L
        var chunked = false
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.equals("Content-Length", ignoreCase = true)) {
                contentLength = value.toLongOrNull() ?: -1L
            } else if (name.equals("Transfer-Encoding", ignoreCase = true) &&
                value.contains("chunked", ignoreCase = true)
            ) {
                chunked = true
            }
        }
        if (chunked) {
            var pos = bodyStart
            while (true) {
                val lineEnd = indexOfCrlf(raw, pos)
                if (lineEnd < 0) return false
                val sizeText = String(raw, pos, lineEnd - pos, Charsets.ISO_8859_1).substringBefore(';').trim()
                val size = sizeText.toIntOrNull(16) ?: return false
                pos = lineEnd + 2
                if (size == 0) {
                    // The final chunk is followed by an optional trailer and an empty line.
                    while (true) {
                        val end = indexOfCrlf(raw, pos)
                        if (end < 0) return false
                        if (end == pos) return true
                        pos = end + 2
                    }
                }
                pos += size + 2
                if (pos > raw.size) return false
            }
        }
        if (contentLength >= 0) return raw.size - bodyStart >= contentLength
        return false
    }

    private fun indexOfHeaderEnd(raw: ByteArray): Int {
        for (i in 0..raw.size - 4) {
            if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte() &&
                raw[i + 2] == '\r'.code.toByte() && raw[i + 3] == '\n'.code.toByte()
            ) return i
        }
        return -1
    }

    private fun indexOfCrlf(raw: ByteArray, from: Int): Int {
        for (i in from..raw.size - 2) {
            if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) return i
        }
        return -1
    }

    private fun isLocalAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress
        ) return true
        val bytes = address.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
    }

    /** Accepts the router's certificate as it is: self-signed, and an old
     *  certificate Android may not even be able to check. */
    private fun insecureContext(): SSLContext {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), null)
        }
    }

    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val IO_TIMEOUT_MS = 30_000
}
