package com.pp.jiocall.sip

/**
 * The RTCP that H.264 video needs, which pjmedia would otherwise provide:
 * receiver reports so the sender sees the stream is alive, and picture-loss
 * indications in both directions so a damaged frame is repaired with a key
 * frame instead of staying frozen.
 *
 * RTCP rides the port above RTP (RFC 3550 §11) unless the two are muxed, and a
 * PLI goes to the sender's RTCP port — sending it to the RTP port is a common
 * mistake that makes recovery never happen.
 */
object RtcpVideo {
    const val PT_SR = 200
    const val PT_RR = 201
    const val PT_PSFB = 206

    /** Payload-specific feedback message types (RFC 4585). */
    const val FMT_PLI = 1
    const val FMT_FIR = 4

    /**
     * True when the RTCP packet asks us to send a key frame: a PSFB PLI or FIR
     * for any media source. Compound packets are walked without validating
     * lengths strictly, because a single trailing packet is harmless.
     */
    fun requestsKeyFrame(packet: ByteArray): Boolean {
        var i = 0
        while (i + 8 <= packet.size) {
            val version = (packet[i].toInt() shr 6) and 0x03
            if (version != 2) return false
            val pt = packet[i + 1].toInt() and 0xFF
            val fmt = packet[i].toInt() and 0x1F
            val lengthWords = ((packet[i + 2].toInt() and 0xFF) shl 8) or (packet[i + 3].toInt() and 0xFF)
            val size = (lengthWords + 1) * 4
            if (size < 8 || i + size > packet.size) break
            if (pt == PT_PSFB && (fmt == FMT_PLI || fmt == FMT_FIR)) return true
            i += size
        }
        return false
    }

    /** True for any RTCP packet (RTP payload types 192..223 mean muxed RTCP). */
    fun isRtcp(firstPacketByte: Int): Boolean {
        val pt = firstPacketByte and 0xFF
        return pt in 192..223
    }

    /** A Picture Loss Indication from us for [mediaSsrc]. */
    fun pictureLossIndication(ourSsrc: Long, mediaSsrc: Long): ByteArray =
        feedback(ourSsrc, mediaSsrc, FMT_PLI)

    /** A Full Intra Request, the older way of asking for a key frame. */
    fun fullIntraRequest(ourSsrc: Long, mediaSsrc: Long): ByteArray =
        feedback(ourSsrc, mediaSsrc, FMT_FIR)

    private fun feedback(ourSsrc: Long, mediaSsrc: Long, fmt: Int): ByteArray {
        val packet = ByteArray(12)
        packet[0] = (0x80 or fmt).toByte() // version 2, one report block / FMT
        packet[1] = PT_PSFB.toByte()
        packet[2] = 0
        packet[3] = 2 // length in words minus one: 12 bytes
        writeUInt(packet, 4, ourSsrc)
        writeUInt(packet, 8, mediaSsrc)
        return packet
    }

    /**
     * A receiver report with a single report block: what the sender needs to
     * keep the stream alive and to adapt. pjsua sends these every few seconds.
     */
    fun receiverReport(
        ourSsrc: Long,
        mediaSsrc: Long,
        highestSeq: Long,
        packetsLost: Long,
    ): ByteArray {
        val packet = ByteArray(32)
        packet[0] = 0x81.toByte() // version 2, one report block
        packet[1] = PT_RR.toByte()
        packet[2] = 0
        packet[3] = 7 // 32 bytes
        writeUInt(packet, 4, ourSsrc)
        writeUInt(packet, 8, mediaSsrc) // SSRC_1
        packet[12] = ((packetsLost shr 16) and 0xFF).toByte() // fraction lost
        packet[13] = ((packetsLost shr 8) and 0xFF).toByte()
        packet[14] = (packetsLost and 0xFF).toByte()
        writeUInt(packet, 16, highestSeq and 0xFFFFFFFFL) // extended highest seq
        writeUInt(packet, 20, 0L) // interarrival jitter
        writeUInt(packet, 24, 0L) // LSR
        writeUInt(packet, 28, 0L) // DLSR
        return packet
    }

    private fun writeUInt(out: ByteArray, at: Int, value: Long) {
        out[at] = ((value shr 24) and 0xFF).toByte()
        out[at + 1] = ((value shr 16) and 0xFF).toByte()
        out[at + 2] = ((value shr 8) and 0xFF).toByte()
        out[at + 3] = (value and 0xFF).toByte()
    }
}
