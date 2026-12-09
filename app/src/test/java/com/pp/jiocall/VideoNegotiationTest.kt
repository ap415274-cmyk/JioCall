package com.pp.jiocall

import com.pp.jiocall.sip.Codec
import com.pp.jiocall.sip.H264
import com.pp.jiocall.sip.Sdp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Video signalling and packetization, checked without a device: the SDP the
 * app offers and answers, and the RFC 6184 framing Jio's IBCF expects.
 */
class VideoNegotiationTest {

    private fun offerWithVideo(port: Int = 49024, direction: String = "sendrecv"): String = listOf(
        "v=0",
        "o=- 1 1 IN IP4 192.168.1.10",
        "s=-",
        "c=IN IP4 192.168.1.10",
        "t=0 0",
        "m=audio 4000 RTP/AVP 97 8",
        "a=rtpmap:97 AMR/8000",
        "a=fmtp:97 octet-align=1",
        "a=rtpmap:8 PCMA/8000",
        "a=sendrecv",
        "m=video $port RTP/AVP 98 99",
        "c=IN IP4 192.168.1.10",
        "a=$direction",
        "a=rtpmap:98 H264/90000",
        "a=fmtp:98 profile-level-id=42e01f;packetization-mode=1",
        "a=rtpmap:99 VP8/90000",
        "",
    ).joinToString("\r\n")

    @Test
    fun videoLineOfAnOfferIsRead() {
        val video = Sdp.parseVideo(offerWithVideo())
        assertNotNull(video)
        assertEquals(49024, video!!.port)
        assertEquals("192.168.1.10", video.address)
        assertEquals(98, video.h264Pt)
        assertTrue(video.usable)
        assertFalse(video.inactive)
        assertFalse(video.sendOnly)
    }

    @Test
    fun rejectedVideoLineIsNotUsable() {
        val video = Sdp.parseVideo(offerWithVideo(port = 0))
        assertNotNull(video)
        assertEquals(0, video!!.port)
        assertFalse(video.usable)
        assertTrue(video.inactive)
    }

    @Test
    fun audioOnlyOfferHasNoVideo() {
        val audioOnly = Sdp.offer("10.0.0.5", 4000, listOf(Codec.AMR_NB), 1L)
        assertNull(Sdp.parseVideo(audioOnly))
    }

    @Test
    fun ourVideoOfferNamesH264InPacketizationMode1() {
        val sdp = Sdp.offer("10.0.0.5", 4000, listOf(Codec.AMR_NB), 1L, videoPort = 4100)
        assertTrue(sdp.contains("m=video 4100 RTP/AVP 98"))
        assertTrue(sdp.contains("a=rtpmap:98 H264/90000"))
        assertTrue(sdp.contains("packetization-mode=1"))
        // Baseline 3.0 exactly as RusTone's working video offer carries it.
        assertTrue(sdp.contains("profile-level-id=42e01e"))
        val parsed = Sdp.parseVideo(sdp)
        assertEquals(4100, parsed!!.port)
        assertEquals(98, parsed.h264Pt)
    }

    @Test
    fun aRefreshReOfferCarriesTheSameVideoStream() {
        // RFC 4028 refresh and rehome offers must keep the video line; offering
        // audio only renegotiates the stream away and the call drops to audio.
        val sdp = Sdp.offer(
            "10.0.0.5",
            4000,
            listOf(Codec.AMR_NB),
            2L,
            videoPort = 4100,
            videoDirection = "recvonly",
        )
        assertTrue(sdp.contains("a=rtcp:4101 IN IP4 10.0.0.5"))
        assertTrue(sdp.contains("a=recvonly"))
        val parsed = Sdp.parseVideo(sdp)!!
        assertTrue(parsed.usable)
        assertTrue(parsed.recvOnly)
    }

    @Test
    fun answerMirrorsTheOffersVideoDirection() {
        val remote = Sdp.parseVideo(offerWithVideo(direction = "sendonly"))!!
        assertTrue(remote.sendOnly)
        // A peer that only sends video: we answer receiving only.
        val answer = Sdp.videoSection("10.0.0.5", 4200, 98, "recvonly")
        assertTrue(answer.contains("m=video 4200 RTP/AVP 98"))
        assertTrue(answer.contains("a=recvonly"))
    }

    @Test
    fun answerWithPortZeroDisablesVideo() {
        val answer = Sdp.videoSection("10.0.0.5", 0, 98, "inactive")
        assertTrue(answer.contains("m=video 0 RTP/AVP 98"))
        assertFalse(answer.contains("a=rtcp:"))
        assertFalse(Sdp.parseVideo("v=0\r\nc=IN IP4 1.2.3.4\r\n" + answer)!!.usable)
    }

    @Test
    fun aSmallNalTravelsAsOnePayload() {
        val nal = byteArrayOf(0x65, 1, 2, 3, 4)
        val payloads = H264.packetize(listOf(nal))
        assertEquals(1, payloads.size)
        assertArrayEquals(nal, payloads[0])
        assertArrayEquals(nal, H264.Depacketizer().push(payloads[0]).single())
    }

    @Test
    fun aLargeNalIsSplitIntoFuAAndReassembled() {
        val nal = ByteArray(3_000) { index -> (index % 251).toByte() }
        nal[0] = 0x65 // IDR slice, NRI 3
        val payloads = H264.packetize(listOf(nal))
        assertTrue("a 3000 byte NAL must fragment", payloads.size > 1)
        payloads.forEach { payload ->
            assertEquals(28, H264.nalType(payload))
            assertTrue(payload.size <= H264.MAX_PAYLOAD)
        }
        // Start bit only on the first fragment, end bit only on the last.
        assertTrue((payloads.first()[1].toInt() and 0x80) != 0)
        assertTrue((payloads.first()[1].toInt() and 0x40) == 0)
        assertTrue((payloads.last()[1].toInt() and 0x40) != 0)

        val depacketizer = H264.Depacketizer()
        val rebuilt = payloads.flatMap { depacketizer.push(it) }
        assertEquals(1, rebuilt.size)
        assertArrayEquals(nal, rebuilt.single())
    }

    @Test
    fun stapAAggregateIsSplitIntoItsNalUnits() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val payload = mutableListOf<Byte>()
        payload += 24.toByte()
        payload += 0.toByte()
        payload += sps.size.toByte()
        payload += sps.toList()
        payload += 0.toByte()
        payload += pps.size.toByte()
        payload += pps.toList()
        val nals = H264.Depacketizer().push(payload.toByteArray())
        assertEquals(2, nals.size)
        assertArrayEquals(sps, nals[0])
        assertArrayEquals(pps, nals[1])
    }

    @Test
    fun annexBSplitsBothStartCodeLengths() {
        val data = byteArrayOf(
            0, 0, 0, 1, 0x67, 1, 2,
            0, 0, 1, 0x68, 3,
            0, 0, 0, 1, 0x65, 4, 5,
        )
        val nals = H264.splitAnnexB(data)
        assertEquals(3, nals.size)
        assertEquals(7, H264.nalType(nals[0]))
        assertEquals(8, H264.nalType(nals[1]))
        assertEquals(5, H264.nalType(nals[2]))
        assertTrue(H264.isKeyFrame(nals))
    }

    @Test
    fun inactiveVideoOfferWithNonZeroPortIsNotUsableUpgrade() {
        val inactiveOffer = offerWithVideo(port = 49024, direction = "inactive")
        val parsed = Sdp.parseVideo(inactiveOffer)!!
        assertTrue(parsed.inactive)
        assertFalse("a=inactive video line must not trigger active video upgrade", parsed.usable)
    }

    @Test
    fun sendonlyVideoOfferIsUsableUpgrade() {
        val sendOnlyOffer = offerWithVideo(port = 49024, direction = "sendonly")
        val parsed = Sdp.parseVideo(sendOnlyOffer)!!
        assertTrue(parsed.sendOnly)
        assertTrue(parsed.usable)
    }

    @Test
    fun jioMultiCodecVideoUpgradeSdpExceeding1024BytesIsUsable() {
        val jioReinvite = listOf(
            "v=0",
            "o=LucentIBCF 1985997573 1985997576 IN IP4 192.168.29.1",
            "s=-",
            "c=IN IP4 192.168.29.1",
            "t=0 0",
            "m=audio 49018 RTP/AVP 96 120",
            "b=AS:40",
            "a=rtpmap:96 AMR-WB/16000",
            "a=fmtp:96 mode-set=0,1,2,3;octet-align=1",
            "a=rtpmap:120 telephone-event/16000",
            "a=fmtp:120 0-15",
            "a=sendrecv",
            "m=video 49020 RTP/AVP 118 119 116 117 34",
            "c=IN IP4 192.168.29.1",
            "b=AS:384",
            "b=RS:801",
            "b=RR:2401",
            "a=rtpmap:118 H264/90000",
            "a=fmtp:118 profile-level-id=42800C;packetization-mode=1;sprop-parameter-sets=Z0KADNoPCmQ=,aM4G4g==;level-asymmetry-allowed=1",
            "a=rtpmap:119 H264/90000",
            "a=fmtp:119 profile-level-id=42800C;packetization-mode=0;sprop-parameter-sets=Z0KADNoPCmQ=,aM4G4g==;level-asymmetry-allowed=1",
            "a=rtpmap:116 H264/90000",
            "a=fmtp:116 profile-level-id=428016;packetization-mode=1;sprop-parameter-sets=Z0KAFukDwKMg,aM4G4g==;level-asymmetry-allowed=1",
            "a=rtpmap:117 H264/90000",
            "a=fmtp:117 profile-level-id=428016;packetization-mode=0;sprop-parameter-sets=Z0KAFukDwKMg,aM4G4g==;level-asymmetry-allowed=1",
            "a=rtpmap:34 H263/90000",
            "a=fmtp:34 profile=0;level=10",
            "a=sendrecv",
            "a=acap:1 rtcp-fb:* trr-int 2000",
            "a=acap:2 rtcp-fb:* nack",
            "a=acap:3 rtcp-fb:* nack pli",
            "a=acap:4 rtcp-fb:* ccm fir",
            "a=acap:5 rtcp-fb:* ccm tmmbr",
            "a=tcap:1 RTP/AVPF",
            "a=imageattr:118 send [x=240,y=320] recv [x=240,y=320]",
            "a=imageattr:119 send [x=240,y=320] recv [x=240,y=320]",
            "a=imageattr:116 send [x=480,y=640] recv [x=480,y=640]",
            "a=imageattr:117 send [x=480,y=640] recv [x=480,y=640]",
            "a=framerate:15",
            "a=extmap:7 urn:3gpp:video-orientation",
            "a=pcfg:1 t=1 a=1,2,3,4,5",
            "",
        ).joinToString("\r\n")
        assertTrue("SDP must exceed 1024 bytes", jioReinvite.length > 1024)
        val parsed = Sdp.parseVideo(jioReinvite)!!
        assertTrue(parsed.usable)
        assertEquals(49020, parsed.port)
        assertEquals(118, parsed.h264Pt)
    }
}
