package com.pp.jiocall.sip

import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random

/**
 * The video half of a call: RTP for H.264 in both directions plus the RTCP that
 * pjmedia would otherwise provide for RusTone — receiver reports, and picture
 * loss indications in both directions so a damaged frame is repaired with a key
 * frame instead of freezing the picture.
 *
 * RTCP rides the port above RTP (RFC 3550 §11) unless the two are muxed, so a
 * PLI goes to the peer's RTCP port; sending it to the RTP port (an easy mistake)
 * means the far end never asks for, or gets, a new key frame.
 *
 * Signalling decides when this runs; [onNal] hands complete NAL units (Annex-B
 * framed) to the decoder, and [sendFrame] takes the encoder's output. Each
 * frame advances the 90 kHz timestamp once, so fragments of a frame share it
 * and the last payload of the frame carries the marker bit.
 */
class RtpVideo {
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var rtcpSocket: DatagramSocket? = null
    @Volatile private var remote: InetSocketAddress? = null
    @Volatile private var running = false
    @Volatile private var payloadType = H264.PT
    @Volatile private var onNal: ((ByteArray) -> Unit)? = null
    @Volatile private var onKeyFrameRequested: (() -> Unit)? = null

    /** The port we advertise; fixed for the life of a call, so re-INVITEs agree. */
    @Volatile
    var port: Int = 0
        private set

    private val depacketizer = H264.Depacketizer()
    private val ssrc: Long = Random.nextLong(1, 0xFFFFFFFFL)
    @Volatile private var remoteSsrc: Long = 0L
    private var sequence = Random.nextInt(0, 0xFFFF)
    private var timestamp = Random.nextLong(0, 0x7FFFFFFFL)
    private var rxThread: Thread? = null
    private var rtcpThread: Thread? = null
    private var recoveryThread: Thread? = null
    private val txLock = Any()
    @Volatile private var packetCount = 0
    @Volatile private var bytesCount = 0L
    @Volatile private var lastPacketAtMs = 0L
    @Volatile private var lastFrameAtMs = 0L
    @Volatile private var lastPliAtMs = 0L
    @Volatile private var lastReportAtMs = 0L
    @Volatile private var keyFramesRequested = 0
    private var seqBase = -1L
    private var highestSeq = -1L
    @Volatile private var packetsReceived = 0L
    @Volatile private var packetsLost = 0L

    /** Binds the sockets now so the SDP can name the port before the INVITE goes out. */
    fun prepareFor(remoteHost: String) {
        if (socket?.isClosed == false) return
        val ipv6 = remoteHost.contains(':')
        val sock = runCatching {
            if (ipv6) DatagramSocket(null).apply { bind(InetSocketAddress(InetAddress.getByName("::"), 0)) }
            else DatagramSocket(0)
        }.getOrElse {
            Log.w("JioCall", "video: cannot bind RTP socket: ${it.message}")
            return
        }
        socket = sock
        port = sock.localPort
        // RTCP gets the next port up, which is what the m=video line implies.
        rtcpSocket = if (port + 1 <= 65_535) {
            runCatching {
                if (ipv6) {
                    DatagramSocket(null).apply { bind(InetSocketAddress(InetAddress.getByName("::"), port + 1)) }
                } else {
                    DatagramSocket(port + 1)
                }
            }.getOrNull()
        } else {
            null
        }
        Log.i("JioCall", "video RTP on port $port, RTCP on ${rtcpSocket?.localPort ?: "muxed"}")
    }

    fun start(
        remoteHost: String,
        remotePort: Int,
        payloadType: Int,
        onNal: (ByteArray) -> Unit,
        onKeyFrameRequested: (() -> Unit)? = null,
    ) {
        prepareFor(remoteHost)
        val sock = socket ?: return
        this.payloadType = payloadType
        this.onNal = onNal
        this.onKeyFrameRequested = onKeyFrameRequested
        remote = runCatching {
            InetSocketAddress(InetAddress.getByName(remoteHost), remotePort)
        }.getOrNull()
        depacketizer.reset()
        if (running) return
        running = true
        lastPacketAtMs = 0L
        lastFrameAtMs = 0L
        rxThread = Thread({ receiveLoop(sock) }, "JioCall-video-rx").apply {
            isDaemon = true
            start()
        }
        rtcpSocket?.let { rtcp ->
            rtcpThread = Thread({ rtcpLoop(rtcp) }, "JioCall-video-rtcp").apply {
                isDaemon = true
                start()
            }
        }
        recoveryThread = Thread({ recoveryLoop() }, "JioCall-video-rtcp-tx").apply {
            isDaemon = true
            start()
        }
        // A receiver needs a key frame before it can show anything.
        sendPli()
    }

    fun stop() {
        running = false
        val rx = rxThread
        val rtcp = rtcpThread
        val recovery = recoveryThread
        runCatching { socket?.close() }
        runCatching { rtcpSocket?.close() }
        socket = null
        rtcpSocket = null
        remote = null
        onNal = null
        onKeyFrameRequested = null
        port = 0
        rxThread = null
        rtcpThread = null
        recoveryThread = null
        listOfNotNull(rx, rtcp, recovery).forEach { thread ->
            thread.interrupt()
            runCatching { thread.join(300L) }
        }
    }

    /** Sends one encoded frame (its NAL units) as a burst of RTP packets. */
    fun sendFrame(nals: List<ByteArray>) {
        val sock = socket ?: return
        val target = remote ?: return
        val payloads = H264.packetize(nals)
        if (payloads.isEmpty()) return
        synchronized(txLock) {
            val ts = timestamp
            for ((index, payload) in payloads.withIndex()) {
                val marker = index == payloads.lastIndex
                val packet = ByteArray(12 + payload.size)
                packet[0] = 0x80.toByte()
                packet[1] = ((if (marker) 0x80 else 0) or (payloadType and 0x7F)).toByte()
                sequence = (sequence + 1) and 0xFFFF
                packet[2] = (sequence shr 8).toByte()
                packet[3] = sequence.toByte()
                packet[4] = (ts shr 24).toByte()
                packet[5] = (ts shr 16).toByte()
                packet[6] = (ts shr 8).toByte()
                packet[7] = ts.toByte()
                packet[8] = (ssrc shr 24).toByte()
                packet[9] = (ssrc shr 16).toByte()
                packet[10] = (ssrc shr 8).toByte()
                packet[11] = ssrc.toByte()
                payload.copyInto(packet, 12)
                runCatching { sock.send(DatagramPacket(packet, packet.size, target)) }
                packetCount++
                bytesCount += packet.size
            }
            timestamp = (timestamp + 3_000) and 0x7FFFFFFF // 33.3 ms per frame
        }
    }

    /** RTCP PSFB/PictureLossIndication: "send me a key frame". */
    fun sendPli() {
        sendRtcp(RtcpVideo.pictureLossIndication(ssrc, remoteSsrc.takeIf { it != 0L } ?: ssrc))
        lastPliAtMs = System.currentTimeMillis()
        keyFramesRequested++
        Log.i("JioCall", "video: asked for a key frame (PLI #$keyFramesRequested)")
    }

    private fun sendRtcp(packet: ByteArray) {
        val target = remote ?: return
        val rtcp = rtcpSocket
        if (rtcp != null && !rtcp.isClosed) {
            // Separate port: RTCP goes to the peer's RTP port + 1.
            val address = InetSocketAddress(target.address, (target.port + 1).coerceAtMost(65_535))
            runCatching { rtcp.send(DatagramPacket(packet, packet.size, address)) }
        } else {
            // Muxed: RTCP shares the RTP port.
            runCatching { socket?.send(DatagramPacket(packet, packet.size, target)) }
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buffer = ByteArray(2_048)
        while (running && !sock.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                sock.receive(packet)
            } catch (e: IOException) {
                if (!running || sock.isClosed) break
                continue
            }
            // RTCP may share the RTP port when the peer ignores the port split,
            // and its smallest packet (an empty report) is 8 bytes, not 13.
            if (packet.length >= 8 && RtcpVideo.isRtcp(buffer[1].toInt())) {
                handleRtcp(buffer, packet.length)
                continue
            }
            if (packet.length < 13) continue
            val pt = buffer[1].toInt() and 0x7F
            if (pt != payloadType) continue
            lastPacketAtMs = System.currentTimeMillis()
            remoteSsrc = readUInt(buffer, 8)
            noteSequence(readSeq(buffer, 2))
            val payload = buffer.copyOfRange(12, packet.length)
            val nals = runCatching { depacketizer.push(payload) }.getOrDefault(emptyList())
            if (nals.isNotEmpty()) lastFrameAtMs = System.currentTimeMillis()
            val sink = onNal ?: continue
            for (nal in nals) {
                runCatching { sink(nal) }
            }
        }
    }

    private fun rtcpLoop(rtcp: DatagramSocket) {
        val buffer = ByteArray(1_500)
        while (running && !rtcp.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                rtcp.receive(packet)
            } catch (e: IOException) {
                if (!running || rtcp.isClosed) break
                continue
            }
            handleRtcp(buffer, packet.length)
        }
    }

    private fun handleRtcp(buffer: ByteArray, length: Int) {
        if (length < 8) return
        if (RtcpVideo.requestsKeyFrame(buffer.copyOf(length))) {
            keyFramesRequested++
            runCatching { onKeyFrameRequested?.invoke() }
        }
    }

    /**
     * Keeps the stream honest the way pjmedia does: report what we receive, and
     * ask for a key frame when fragments are going missing (packets arrive but
     * no complete frame comes out).
     */
    private fun recoveryLoop() {
        while (running) {
            try {
                Thread.sleep(500L)
            } catch (_: InterruptedException) {
                break
            }
            val now = System.currentTimeMillis()
            val receiving = lastPacketAtMs > 0L
            val stalled = receiving && now - lastFrameAtMs > 2_000L
            if (stalled && now - lastPliAtMs > 1_000L) {
                Log.i("JioCall", "video: no complete frame for ${now - lastFrameAtMs}ms, requesting a key frame")
                sendPli()
            }
            if (receiving && now - lastReportAtMs >= 5_000L) {
                lastReportAtMs = now
                sendRtcp(
                    RtcpVideo.receiverReport(
                        ourSsrc = ssrc,
                        mediaSsrc = remoteSsrc,
                        highestSeq = highestSeq,
                        packetsLost = packetsLost,
                    ),
                )
            }
        }
    }

    /** RFC 3550 A.3: loss is `expected - received`, which tolerates reordering. */
    private fun noteSequence(seq: Int) {
        packetsReceived++
        if (seqBase < 0) {
            seqBase = seq.toLong()
            highestSeq = seqBase
            return
        }
        val delta = ((seq - highestSeq + 65_536) % 65_536).toInt()
        if (delta == 0) return
        if (delta < 32_768) highestSeq = seq.toLong()
        val expected = ((highestSeq - seqBase + 65_536) % 65_536) + 1
        packetsLost = (expected - packetsReceived).coerceAtLeast(0)
    }

    private fun readUInt(buffer: ByteArray, at: Int): Long =
        ((buffer[at].toLong() and 0xFF) shl 24) or
            ((buffer[at + 1].toLong() and 0xFF) shl 16) or
            ((buffer[at + 2].toLong() and 0xFF) shl 8) or
            (buffer[at + 3].toLong() and 0xFF)

    private fun readSeq(buffer: ByteArray, at: Int): Int =
        ((buffer[at].toInt() and 0xFF) shl 8) or (buffer[at + 1].toInt() and 0xFF)

    val stats: String
        get() = "$packetCount pkts, ${bytesCount / 1024} KB, rx=$packetsReceived lost=$packetsLost " +
            "keyReq=$keyFramesRequested"
}
