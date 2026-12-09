package com.pp.jiocall

import com.pp.jiocall.sip.H264
import com.pp.jiocall.sip.RtcpVideo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RTCP is what keeps H.264 video alive in both directions, so these pin down
 * the two behaviours pjmedia would provide for RusTone: recognising a key-frame
 * request from the peer, and producing well-formed feedback of our own.
 */
class RtcpVideoTest {

    @Test
    fun `our PLI is recognised as a key frame request`() {
        val pli = RtcpVideo.pictureLossIndication(ourSsrc = 0x1111, mediaSsrc = 0x2222)
        assertEquals(12, pli.size)
        assertTrue(RtcpVideo.requestsKeyFrame(pli))
        assertTrue(RtcpVideo.isRtcp(pli[1].toInt()))
    }

    @Test
    fun `FIR is recognised as a key frame request`() {
        assertTrue(RtcpVideo.requestsKeyFrame(RtcpVideo.fullIntraRequest(1, 2)))
    }

    @Test
    fun `a receiver report is not a key frame request`() {
        val rr = RtcpVideo.receiverReport(ourSsrc = 1, mediaSsrc = 2, highestSeq = 900, packetsLost = 3)
        assertEquals(32, rr.size)
        assertFalse(RtcpVideo.requestsKeyFrame(rr))
    }

    @Test
    fun `a compound packet ending in a PLI still counts`() {
        val rr = RtcpVideo.receiverReport(1, 2, 10, 0)
        val pli = RtcpVideo.pictureLossIndication(1, 2)
        assertTrue(RtcpVideo.requestsKeyFrame(rr + pli))
    }

    @Test
    fun `a compound packet with a PLI first also counts`() {
        val pli = RtcpVideo.pictureLossIndication(1, 2)
        val rr = RtcpVideo.receiverReport(1, 2, 10, 0)
        assertTrue(RtcpVideo.requestsKeyFrame(pli + rr))
    }

    @Test
    fun `short or malformed packets are ignored`() {
        assertFalse(RtcpVideo.requestsKeyFrame(ByteArray(0)))
        assertFalse(RtcpVideo.requestsKeyFrame(byteArrayOf(0x81.toByte(), 206.toByte())))
        assertFalse(RtcpVideo.requestsKeyFrame(ByteArray(12) { 0xFF.toByte() }))
    }

    @Test
    fun `the receiver report carries the loss and sequence it was given`() {
        val rr = RtcpVideo.receiverReport(ourSsrc = 0, mediaSsrc = 0, highestSeq = 0x0102, packetsLost = 7)
        // Report block fraction/lost and extended highest sequence.
        assertEquals(7, rr[14].toInt() and 0xFF)
        assertEquals(0x01, rr[18].toInt() and 0xFF)
        assertEquals(0x02, rr[19].toInt() and 0xFF)
        assertEquals(0x81, rr[0].toInt() and 0xFF) // one report block
        assertEquals(RtcpVideo.PT_RR, rr[1].toInt() and 0xFF)
    }

    @Test
    fun `RTP payload types are not mistaken for RTCP`() {
        assertFalse(RtcpVideo.isRtcp(H264.PT))
        assertTrue(RtcpVideo.isRtcp(200))
        assertTrue(RtcpVideo.isRtcp(206))
    }
}
