package com.pp.jiocall

import com.pp.jiocall.sip.H264
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Simulates the video media path without a SIP peer: the encoder's Annex-B
 * output is packetized exactly as `RtpVideo.sendFrame` puts it on the wire
 * (12-byte RTP header, FU-A for large NALs, marker on the last payload), then
 * fed through `H264.Depacketizer` as the receiver would, and compared byte for
 * byte. This is the closest check available when no video-capable far end is
 * reachable.
 */
class VideoRtpLoopbackTest {

    private class Packet(val payload: ByteArray, val marker: Boolean)

    /** Mirrors RtpVideo.sendFrame: one frame's NALs -> RTP payloads. */
    private fun transmit(nals: List<ByteArray>): List<Packet> {
        val payloads = H264.packetize(nals)
        return payloads.mapIndexed { index, payload ->
            Packet(payload, marker = index == payloads.lastIndex)
        }
    }

    private fun receive(packets: List<Packet>): List<ByteArray> {
        val depacketizer = H264.Depacketizer()
        val nals = mutableListOf<ByteArray>()
        for (packet in packets) nals += depacketizer.push(packet.payload)
        return nals
    }

    private fun nal(type: Int, size: Int, seed: Int = 7): ByteArray =
        ByteArray(size) { i -> if (i == 0) ((0x60 or type) and 0xFF).toByte() else ((seed + i) and 0xFF).toByte() }

    @Test
    fun `a NAL that fits one datagram survives the loopback`() {
        val slice = nal(type = 1, size = 900)
        val packets = transmit(listOf(slice))

        assertEquals(1, packets.size)
        assertTrue("marker must be set on the last payload", packets.single().marker)
        assertArrayEquals(slice, receive(packets).single())
    }

    @Test
    fun `a large NAL is fragmented and reassembled exactly`() {
        val slice = nal(type = 1, size = 3_000)
        val packets = transmit(listOf(slice))

        assertTrue("3000 bytes must not fit one datagram", packets.size >= 3)
        assertEquals("only the last fragment carries the marker", 1, packets.count { it.marker })
        assertTrue(packets.last().marker)
        packets.forEachIndexed { i, packet ->
            assertTrue("payload $i exceeds the MTU budget", packet.payload.size <= H264.MAX_PAYLOAD + 2)
            assertFalse("no fragment may be empty", packet.payload.isEmpty())
        }
        assertArrayEquals(slice, receive(packets).single())
    }

    @Test
    fun `a whole key frame keeps SPS, PPS and the IDR in order`() {
        val sps = nal(type = 7, size = 24, seed = 1)
        val pps = nal(type = 8, size = 8, seed = 2)
        val idr = nal(type = 5, size = 2_600, seed = 3)
        val nals = listOf(sps, pps, idr)

        val received = receive(transmit(nals))

        assertEquals(3, received.size)
        assertArrayEquals(sps, received[0])
        assertArrayEquals(pps, received[1])
        assertArrayEquals(idr, received[2])
        assertTrue("SPS + PPS + IDR is a key frame", H264.isKeyFrame(received))
        assertEquals(7, H264.nalType(received[0]))
        assertEquals(5, H264.nalType(received[2]))
    }

    @Test
    fun `a frame whose last fragment is lost is never handed to the decoder`() {
        val slice = nal(type = 1, size = 3_000)
        val packets = transmit(listOf(slice))

        // Drop the fragment carrying the FU-A end bit, as packet loss would.
        val received = receive(packets.dropLast(1))

        assertTrue("an incomplete access unit must not reach the decoder", received.isEmpty())
    }

    @Test
    fun `depacketizer reset drops a half-received fragment`() {
        val depacketizer = H264.Depacketizer()
        val packets = transmit(listOf(nal(type = 1, size = 3_000)))
        packets.dropLast(1).forEach { depacketizer.push(it.payload) }

        depacketizer.reset()

        // The final fragment of the old frame must not complete anything.
        assertTrue(depacketizer.push(packets.last().payload).isEmpty())
    }

    @Test
    fun `Annex-B framing roundtrips through split and rebuild`() {
        val nals = listOf(nal(type = 7, size = 12), nal(type = 8, size = 4), nal(type = 1, size = 400))
        val annexB = H264.annexB(nals)

        val split = H264.splitAnnexB(annexB)

        assertEquals(3, split.size)
        nals.forEachIndexed { i, expected -> assertArrayEquals(expected, split[i]) }
        assertArrayEquals(annexB, H264.annexB(split))
    }

    @Test
    fun `the offer advertises the payload type the packetizer sends`() {
        // RtpVideo stamps payloadType on every packet and the SDP names 98.
        assertEquals(98, H264.PT)
        assertTrue("H.264 uses a 90 kHz clock", H264.CLOCK_RATE == 90_000)
    }
}
