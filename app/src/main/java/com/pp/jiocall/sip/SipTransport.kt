package com.pp.jiocall.sip

import android.util.Log
import com.pp.jiocall.data.Transport
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate

/**
 * One SIP connection: datagrams for UDP, a byte stream for TCP and TLS.
 * Messages come back through [onMessage]; the reader threads are daemons.
 */
internal class SipTransport(
    private val transport: Transport,
    private val host: String,
    private val port: Int,
    private val trustAll: Boolean,
    private val onMessage: (SipMessage) -> Unit,
    private val onClosed: (String) -> Unit,
    private val debugLogging: Boolean = false,
) {
    @Volatile var localIp: String = ""
        private set
    @Volatile var localPort: Int = 0
        private set
    @Volatile var lastRxMs: Long = 0L
        private set
    @Volatile var lastTxMs: Long = 0L
        private set

    internal fun markIdleForTesting(idleMs: Long) {
        lastRxMs = (elapsedOrWallMs() - idleMs).coerceAtLeast(1L)
    }

    private var datagram: DatagramSocket? = null
    private var stream: Socket? = null
    private var output: OutputStream? = null
    private val closed = AtomicBoolean(false)
    private var remoteAddress: InetAddress? = null
    private val outbox = java.util.concurrent.LinkedBlockingQueue<String>()
    @Volatile private var txThread: Thread? = null

    fun isClosed(): Boolean = closed.get()

    @Throws(Exception::class)
    fun connect() {
        val now = elapsedOrWallMs()
        lastRxMs = now
        lastTxMs = now
        val all = runCatching { InetAddress.getAllByName(host) }.getOrNull().orEmpty()
        val address = all.firstOrNull { it is java.net.Inet4Address }
            ?: all.firstOrNull()
            ?: InetAddress.getByName(host)
        remoteAddress = address
        when (transport) {
            Transport.UDP -> {
                val probe = DatagramSocket()
                runCatching { probe.connect(address, port) }
                localIp = runCatching { probe.localAddress?.hostAddress.orEmpty() }.getOrDefault("")
                probe.close()
                val socket = DatagramSocket()
                datagram = socket
                localPort = socket.localPort
                if (localIp.isEmpty()) {
                    localIp = runCatching { socket.localAddress?.hostAddress.orEmpty() }.getOrDefault("")
                }
                startDaemon("sip-udp-rx") { receiveDatagrams(socket) }
            }

            Transport.TCP, Transport.TLS -> {
                val raw = Socket()
                raw.tcpNoDelay = true
                raw.keepAlive = true
                raw.soTimeout = 8_000
                raw.connect(InetSocketAddress(address, port), 5_000)
                val socket: Socket = if (transport == Transport.TLS) {
                    val useRouterTrust = trustAll && (address.isSiteLocalAddress || address.isLoopbackAddress || isIpv6Ula(address))
                    val factory: SSLSocketFactory = if (useRouterTrust) trustAllFactory() else SSLSocketFactory.getDefault() as SSLSocketFactory
                    val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
                    // Restrict to TLS 1.2+ BEFORE the handshake — setting it after has no effect.
                    runCatching { ssl.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.3") }
                    ssl.startHandshake()
                    ssl
                } else {
                    raw
                }
                socket.soTimeout = 0
                stream = socket
                output = socket.outputStream
                localIp = socket.localAddress?.hostAddress.orEmpty()
                localPort = socket.localPort
                startDaemon("sip-stream-rx") { receiveStream(socket.getInputStream()) }
            }
        }
        // Writes happen on their own thread: calling code runs on the UI thread,
        // and Android throws NetworkOnMainThreadException for a socket write
        // there (that used to kill every call the moment it was dialled).
        txThread = startDaemon("sip-tx") { writeLoop() }
    }

    /** Queues a message; the sip-tx thread owns every write. Never blocks. */
    fun send(text: String): Boolean {
        if (text.isEmpty() || closed.get()) return false
        return outbox.offer(text)
    }

    /** Frames waiting for the write thread; tests check pongs and keep-alives with it. */
    internal fun pendingOutbound(): List<String> = outbox.toList()

    /** Waits (bounded) for queued messages to reach the socket. */
    fun drain(timeoutMillis: Long = 2_000) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (outbox.isNotEmpty() && !closed.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        outbox.clear()
        outbox.offer("") // Wake writeLoop if parked in outbox.take()
        txThread?.interrupt()
        txThread = null
        runCatching { datagram?.close() }
        runCatching { stream?.close() }
        datagram = null
        stream = null
        output = null
    }

    private fun writeLoop() {
        while (!closed.get()) {
            val text = try {
                outbox.take()
            } catch (_: InterruptedException) {
                return
            }
            if (closed.get() || text.isEmpty()) return
            if (text.isNotBlank()) {
                if (debugLogging) Log.d(TAG, ">>> " + text.take(2_000))
                SipLogBuffer.log(SipDirection.TX, transport.name, "$host:$port", text)
            }
            val bytes = text.toByteArray(Charsets.UTF_8)
            when (transport) {
                Transport.UDP -> {
                    val socket = datagram ?: return
                    val address = remoteAddress ?: return
                    runCatching { socket.send(DatagramPacket(bytes, bytes.size, address, port)) }
                        .onSuccess { lastTxMs = elapsedOrWallMs() }
                        .onFailure { Log.w(TAG, "send failed", it) }
                }

                else -> {
                    val out = output ?: return
                    val sent = runCatching {
                        out.write(bytes)
                        out.flush()
                    }.onSuccess {
                        lastTxMs = elapsedOrWallMs()
                    }.onFailure { Log.w(TAG, "send failed", it) }
                    if (sent.isFailure) {
                        if (!closed.get()) onClosed(sent.exceptionOrNull()?.message ?: "connection lost")
                        return
                    }
                }
            }
        }
    }

    /**
     * RFC 5626 §4.4.1: a CRLF keep-alive ping has to be answered with a CRLF
     * pong. pjsua does this for RusTone; without it the operator's SBC sees a
     * silent peer and closes the connection after a few minutes, which takes the
     * calls on it down too.
     */
    private fun sendPong() {
        val queued = send("\r\n")
        Log.d(TAG, "keepalive pong -> $host:$port (queued=$queued)")
    }

    /** TCP and TLS keep the connection open; an idle socket needs traffic. */
    fun keepAlive() {
        if (transport == Transport.UDP) return
        val queued = send("\r\n\r\n")
        Log.d(TAG, "keepalive CRLF ping -> $host:$port (queued=$queued, rxIdleMs=${elapsedOrWallMs() - lastRxMs})")
    }

    private fun receiveDatagrams(socket: DatagramSocket) {
        val buffer = ByteArray(65_535)
        while (!closed.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            val read = runCatching { socket.receive(packet) }
            if (read.isFailure) break
            lastRxMs = elapsedOrWallMs()
            deliverFramedBytes(packet.data, packet.length, requireContentLength = false)
        }
        if (!closed.get()) onClosed("connection closed")
    }

    private fun receiveStream(input: InputStream) {
        val buffer = ByteArray(8_192)
        val pending = java.io.ByteArrayOutputStream()
        var failure: String? = null
        while (!closed.get()) {
            val read = runCatching { input.read(buffer) }
                .onFailure { failure = it.message ?: it.javaClass.simpleName }
                .getOrElse { -1 }
            if (read < 0) break
            lastRxMs = elapsedOrWallMs()
            pending.write(buffer, 0, read)
            val rawData = pending.toByteArray()
            val consumed = deliverFramedBytes(rawData, rawData.size, requireContentLength = true)
            pending.reset()
            if (consumed < rawData.size) {
                pending.write(rawData, consumed, rawData.size - consumed)
            }
        }
        if (!closed.get()) {
            val why = failure?.let { "connection lost: $it" } ?: "connection closed by the server"
            Log.w(TAG, "stream ended: $why")
            onClosed(why)
        }
    }

    /**
     * Parses one or more SIP messages from [rawData] up to [size] using header boundaries
     * and `Content-Length` (handles batched UDP datagrams and bodies containing `\r\n\r\n`).
     * Returns the number of consumed bytes.
     */
    internal fun deliverFramedBytes(rawData: ByteArray, size: Int, requireContentLength: Boolean): Int {
        var cursor = 0
        while (cursor < size) {
            val beforeSkip = cursor
            while (cursor < size &&
                (rawData[cursor] == '\r'.code.toByte() || rawData[cursor] == '\n'.code.toByte() || rawData[cursor] == ' '.code.toByte())
            ) {
                cursor++
            }
            // A double CRLF is a keep-alive ping and owes a single-CRLF pong;
            // a single CRLF is itself a pong and must not be answered.
            if (requireContentLength && cursor - beforeSkip >= 4) sendPong()
            if (cursor >= size) break
            val headerEnd = SipMessage.headerEnd(rawData, cursor).takeIf { it in cursor until size } ?: -1
            if (headerEnd < 0) {
                if (requireContentLength) break
                val head = String(rawData, cursor, size - cursor, Charsets.ISO_8859_1)
                cursor = size
                if (debugLogging) Log.d(TAG, "<<< " + head.take(1_500))
                SipLogBuffer.log(SipDirection.RX, transport.name, "$host:$port", head)
                SipMessage.parse(head, "")?.let { message -> runCatching { onMessage(message) } }
                break
            }
            val head = String(rawData, cursor, headerEnd - cursor, Charsets.ISO_8859_1)
            val declaredLen = contentLength(head)
            val availableBody = size - (headerEnd + 4)
            if (requireContentLength && availableBody < declaredLen) break
            val length = declaredLen.coerceAtMost(availableBody.coerceAtLeast(0))
            val body = String(rawData, headerEnd + 4, length, Charsets.UTF_8)
            cursor = headerEnd + 4 + length
            if (debugLogging) {
                Log.d(TAG, "<<< " + head.take(1_500) + if (body.isNotEmpty()) "\n\n" + body.take(1_000) else "")
            }
            val fullPacket = if (body.isNotEmpty()) "$head\r\n\r\n$body" else head
            SipLogBuffer.log(SipDirection.RX, transport.name, "$host:$port", fullPacket)
            SipMessage.parse(head, body)?.let { message -> runCatching { onMessage(message) } }
        }
        return cursor
    }

    private fun contentLength(head: String): Int =
        (Regex("(?im)^(?:Content-Length|l)\\s*:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
            .coerceIn(0, MAX_SIP_BODY_BYTES)

    private fun isIpv6Ula(address: InetAddress): Boolean {
        val v6 = address as? Inet6Address ?: return false
        val first = v6.address.firstOrNull()?.toInt() ?: return false
        return (first and 0xFE) == 0xFC
    }

    private fun startDaemon(name: String, body: () -> Unit): Thread =
        Thread({
            runCatching { body() }
        }, name).apply { isDaemon = true; start() }

    private companion object {
        const val TAG = "JioCallSip"
        const val MAX_SIP_BODY_BYTES = 2_097_152
    }

    private fun trustAllFactory(): SSLSocketFactory {
        val trustAllManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustAllManager), null)
        return context.socketFactory
    }
}

/**
 * Returns elapsed time since boot (which keeps advancing across Android deep sleep / Doze),
 * falling back to wall-clock epoch ms in JVM unit tests where `SystemClock` is stubbed.
 */
internal fun elapsedOrWallMs(): Long {
    val elapsed = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
    return if (elapsed > 0L) elapsed else System.currentTimeMillis()
}
