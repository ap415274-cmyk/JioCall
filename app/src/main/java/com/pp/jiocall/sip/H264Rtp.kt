package com.pp.jiocall.sip

/**
 * H.264 over RTP (RFC 6184), packetization mode 1: the mode Jio's IBCF
 * negotiates with `packetization-mode=1`.  Encoded frames come out of
 * MediaCodec in Annex-B form (start codes), are split into NAL units, and each
 * unit that does not fit one datagram is sent as FU-A fragments.  On the way in
 * the same rules are undone so the decoder gets Annex-B back.
 */
object H264 {
    /** The payload type this app offers for H.264 (dynamic, per m-line). */
    const val PT = 98

    const val CLOCK_RATE = 90_000

    /** 12 byte RTP header plus the FU-A header (RFC 6184 §5.8). */
    const val MAX_PAYLOAD = 1_200

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    fun annexB(nal: ByteArray): ByteArray {
        val out = ByteArray(START_CODE.size + nal.size)
        START_CODE.copyInto(out)
        nal.copyInto(out, START_CODE.size)
        return out
    }

    fun annexB(nals: List<ByteArray>): ByteArray {
        var size = 0
        for (nal in nals) size += START_CODE.size + nal.size
        val out = ByteArray(size)
        var at = 0
        for (nal in nals) {
            START_CODE.copyInto(out, at)
            at += START_CODE.size
            nal.copyInto(out, at)
            at += nal.size
        }
        return out
    }

    /** Splits an Annex-B buffer (what MediaCodec produces) into NAL units. */
    fun splitAnnexB(data: ByteArray, length: Int = data.size): List<ByteArray> {
        val nals = mutableListOf<ByteArray>()
        var i = 0
        var start = -1
        while (i + 2 < length) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                (data[i + 2] == 1.toByte() || (data[i + 2] == 0.toByte() && i + 3 < length && data[i + 3] == 1.toByte()))
            ) {
                val codeLength = if (data[i + 2] == 1.toByte()) 3 else 4
                if (start >= 0) {
                    val nal = data.copyOfRange(start, i)
                    if (nal.isNotEmpty()) nals += nal
                }
                start = i + codeLength
                i = start
                continue
            }
            i++
        }
        if (start in 0 until length) {
            val nal = data.copyOfRange(start, length)
            if (nal.isNotEmpty()) nals += nal
        }
        return nals
    }

    fun nalType(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1F

    /** SPS (7), PPS (8) and any IDR slice makes a decodable access unit on its own. */
    fun isKeyFrame(nals: List<ByteArray>): Boolean = nals.any { nalType(it) == 5 }

    /**
     * The RTP payloads for one frame: single NAL units where they fit, FU-A
     * fragments otherwise.  The last payload of the frame is marked.
     */
    fun packetize(nals: List<ByteArray>): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        for (nal in nals) {
            if (nal.isEmpty()) continue
            if (nal.size <= MAX_PAYLOAD) {
                out += nal
                continue
            }
            val header = nal[0]
            // FU-A indicator: the NRI of the original NAL, type 28 (RFC 6184 §5.8).
            val indicator = ((header.toInt() and 0xE0) or 28).toByte()
            var offset = 1
            while (offset < nal.size) {
                val chunk = minOf(MAX_PAYLOAD - 2, nal.size - offset)
                val packet = ByteArray(chunk + 2)
                packet[0] = indicator
                val start = offset == 1
                val end = offset + chunk >= nal.size
                // FU header: E and R bits plus the original NAL type; the NRI
                // lives in the indicator, never here.
                val fuHeader = (if (start) 0x80 else 0x00) or
                    (if (end) 0x40 else 0x00) or
                    (header.toInt() and 0x1F)
                packet[1] = fuHeader.toByte()
                nal.copyInto(packet, 2, offset, offset + chunk)
                out += packet
                offset += chunk
            }
        }
        return out
    }

    /**
     * Reassembles NAL units from RTP payloads.  FU-A fragments accumulate until
     * their end bit; single NAL units and STAP-A aggregates come out whole.
     */
    class Depacketizer {
        private var fuBuffer: java.io.ByteArrayOutputStream? = null
        private var fuHeader: Byte = 0

        fun push(payload: ByteArray): List<ByteArray> {
            if (payload.isEmpty()) return emptyList()
            val type = nalType(payload)
            return when (type) {
                in 1..23 -> listOf(payload)
                24 -> { // STAP-A: 16 bit length, then NAL units
                    val nals = mutableListOf<ByteArray>()
                    var i = 1
                    while (i + 1 < payload.size) {
                        val size = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
                        i += 2
                        if (size <= 0 || i + size > payload.size) break
                        nals += payload.copyOfRange(i, i + size)
                        i += size
                    }
                    nals
                }
                28 -> { // FU-A
                    val start = (payload[1].toInt() and 0x80) != 0
                    val end = (payload[1].toInt() and 0x40) != 0
                    if (start) {
                        fuHeader = ((payload[0].toInt() and 0xE0) or (payload[1].toInt() and 0x1F)).toByte()
                        fuBuffer = java.io.ByteArrayOutputStream().apply { write(fuHeader.toInt()) }
                    }
                    val buffer = fuBuffer ?: return emptyList()
                    if (payload.size > 2) buffer.write(payload, 2, payload.size - 2)
                    if (end) {
                        fuBuffer = null
                        listOf(buffer.toByteArray())
                    } else {
                        emptyList()
                    }
                }
                else -> emptyList() // 25-27 (MTAP), 29 (FU-B) are not negotiated
            }
        }

        fun reset() {
            fuBuffer = null
        }
    }
}
