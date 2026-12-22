package com.pp.jiocall

import com.pp.jiocall.jio.RouterHttp
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream

/**
 * The router's requests, against a real local HTTP server: the hand-written
 * ones (port 8443) must look exactly like RusTone's `https_get` — no port in
 * `Host`, no extra headers, no redirect following — and `request_account` must
 * be the exact bytes RusTone's `ureq` 3.4.2 sends: `GET /request_account
 * HTTP/1.1`, `accept-encoding: gzip`, `user-agent: ureq/3.4.2`, an `accept`
 * header for any type, `host: host:port`, no `Connection` header. Chunked,
 * gzip and keep-alive answers must be readable.
 */
class RouterHttpTest {

    private lateinit var server: HttpServer
    private var port = 0
    private val seenHost = AtomicReference<String?>(null)
    private val seenAgent = AtomicReference<String?>(null)
    private val redirectTarget = AtomicReference<String?>(null)

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/request_account") { exchange ->
            seenHost.set(exchange.requestHeaders.getFirst("Host"))
            seenAgent.set(exchange.requestHeaders.getFirst("User-Agent"))
            val body = """{"msisdn":"5550100001","mode":"JFV","SerialNumber":"TEST0001","VoiceMailSupport":"true"}"""
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0) // chunked
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/refused") { exchange ->
            val body = "device not allowed".toByteArray()
            exchange.sendResponseHeaders(403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/redirected")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/redirected") { exchange ->
            redirectTarget.set("hit")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()
        port = server.address.port
    }

    @After
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun hostHasNoPortAndNoBrowserHeaders() {
        val response = RouterHttp.get("127.0.0.1", port, "/request_account")
        assertEquals(200, response.status)
        assertEquals("127.0.0.1", seenHost.get())
        assertNull("an ordinary HTTP client's User-Agent must not be sent", seenAgent.get())
        assertTrue(response.body.contains("\"msisdn\":\"5550100001\""))
    }

    @Test
    fun chunkedBodiesAreRead() {
        val response = RouterHttp.get("127.0.0.1", port, "/request_account")
        assertTrue(
            "chunked body should arrive whole, was: ${response.body}",
            response.body.endsWith("}"),
        )
        assertTrue(response.headers.any { (name, value) ->
            name.equals("Transfer-Encoding", true) && value.contains("chunked", true)
        })
    }

    @Test
    fun refusalsKeepTheirStatusAndExplanation() {
        val response = RouterHttp.get("127.0.0.1", port, "/refused")
        assertEquals(403, response.status)
        assertEquals("device not allowed", response.body)
    }

    @Test
    fun redirectsAreNotFollowed() {
        val response = RouterHttp.get("127.0.0.1", port, "/redirect")
        assertEquals(302, response.status)
        assertNull("HttpURLConnection would have followed this", redirectTarget.get())
        assertEquals("/redirected", response.header("Location"))
    }

    /** A raw socket server: com.sun's HttpServer rewrites request lines, so the
     *  exact bytes the ONT sees have to be captured by hand. It writes
     *  [response], then keeps the socket open for [holdMs] (a keep-alive
     *  server does not close after its answer). */
    private fun rawServer(
        response: ByteArray,
        holdMs: Long = 0,
    ): Pair<java.net.ServerSocket, AtomicReference<String?>> {
        val server = java.net.ServerSocket(0)
        val seen = AtomicReference<String?>(null)
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val request = buildString {
                        while (true) {
                            val line = reader.readLine() ?: break
                            append(line).append("\r\n")
                            if (line.isEmpty()) break
                        }
                    }
                    seen.set(request)
                    socket.getOutputStream().apply {
                        write(response)
                        flush()
                    }
                    if (holdMs > 0) Thread.sleep(holdMs)
                }
            } catch (_: Exception) {
                // server closed
            }
        }
        thread.isDaemon = true
        thread.start()
        return server to seen
    }

    @Test
    fun accountRequestIsByteForByteWhatRusToneUreqSends() {
        val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()
        val (server, seen) = rawServer(ok)
        try {
            val response = RouterHttp.getAccount("127.0.0.1", server.localPort, ioTimeoutMs = 3_000)
            assertEquals(200, response.status)
            val expected = "GET /request_account HTTP/1.1\r\n" +
                "accept-encoding: gzip\r\n" +
                "user-agent: ureq/3.4.2\r\n" +
                "accept: */*\r\n" +
                "host: 127.0.0.1:${server.localPort}\r\n" +
                "\r\n"
            assertEquals("must be the exact bytes ureq 3.4.2 writes", expected, seen.get())
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun keepAliveAnswerEndsAtContentLength() {
        val body = """{"msisdn":"5550100001"}"""
        val answer = ("HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\n" +
            "Connection: Keep-Alive\r\n\r\n$body").toByteArray()
        val (server, _) = rawServer(answer, holdMs = 5_000)
        try {
            val started = System.currentTimeMillis()
            val response = RouterHttp.getAccount("127.0.0.1", server.localPort, ioTimeoutMs = 1_000)
            val elapsed = System.currentTimeMillis() - started
            assertEquals(200, response.status)
            assertEquals(body, response.body)
            assertTrue("must not wait for the server to close, took $elapsed ms", elapsed < 900)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun keepAliveChunkedAnswerEndsAtFinalChunk() {
        val answer = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n" +
            "Connection: Keep-Alive\r\n\r\n5\r\nhello\r\n0\r\n\r\n").toByteArray()
        val (server, _) = rawServer(answer, holdMs = 5_000)
        try {
            val started = System.currentTimeMillis()
            val response = RouterHttp.getAccount("127.0.0.1", server.localPort, ioTimeoutMs = 1_000)
            val elapsed = System.currentTimeMillis() - started
            assertEquals(200, response.status)
            assertEquals("hello", response.body)
            assertTrue("must not wait for the server to close, took $elapsed ms", elapsed < 900)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun gzipAnswersAreDecoded() {
        val json = """{"msisdn":"5550100001","mode":"JFV"}"""
        val gz = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(json.toByteArray()) }
        }.toByteArray()
        val head = ("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${gz.size}\r\n" +
            "Connection: Keep-Alive\r\n\r\n").toByteArray()
        val (server, _) = rawServer(head + gz, holdMs = 5_000)
        try {
            val response = RouterHttp.getAccount("127.0.0.1", server.localPort, ioTimeoutMs = 1_500)
            assertEquals(200, response.status)
            assertEquals(json, response.body)
        } finally {
            runCatching { server.close() }
        }
    }
}
