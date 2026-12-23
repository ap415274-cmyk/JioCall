package com.pp.jiocall

import com.pp.jiocall.sip.Sdp
import org.junit.Assert.assertEquals
import org.junit.Test

/** SDP local address rewrite used when a VPN tunnel starts or stops and the
 *  kernel route IP changes without recreating the SIP dialog. */
class SdpAddressRewriteTest {

    private val wifi = "192.168.29.67"
    private val tunnel = "100.68.213.134"

    private fun sdp(addr: String) = buildString {
        append("v=0\r\n")
        append("o=- 4006996982 4006996982 IN IP4 $addr\r\n")
        append("s=pjmedia\r\n")
        append("b=AS:1498\r\n")
        append("t=0 0\r\n")
        append("m=audio 4000 RTP/AVP 96 97\r\n")
        append("c=IN IP4 $addr\r\n")
        append("b=TIAS:1411200\r\n")
        append("a=rtcp:4001 IN IP4 $addr\r\n")
        append("a=sendrecv\r\n")
        append("a=rtpmap:96 AMR-WB/16000\r\n")
        append("a=rtpmap:97 AMR/8000\r\n")
    }

    @Test
    fun rewritesOriginConnectionAndRtcpLines() {
        val out = Sdp.rewriteLocalAddress(sdp(wifi), tunnel)
        assertEquals(sdp(tunnel), out)
    }

    @Test
    fun keepsZeroAddressLines() {
        val input = "v=0\r\n" +
            "o=- 1 1 IN IP4 $wifi\r\n" +
            "m=audio 4000 RTP/AVP 97\r\n" +
            "c=IN IP4 0.0.0.0\r\n" +
            "a=rtcp:4001 IN IP4 0.0.0.0\r\n" +
            "m=video 0 RTP/AVP 99\r\n" +
            "c=IN IP4 $wifi\r\n"
        val out = Sdp.rewriteLocalAddress(input, tunnel)
        assertEquals(
            "v=0\r\n" +
                "o=- 1 1 IN IP4 $tunnel\r\n" +
                "m=audio 4000 RTP/AVP 97\r\n" +
                "c=IN IP4 0.0.0.0\r\n" +
                "a=rtcp:4001 IN IP4 0.0.0.0\r\n" +
                "m=video 0 RTP/AVP 99\r\n" +
                "c=IN IP4 $tunnel\r\n",
            out,
        )
    }

    @Test
    fun doesNotTouchRemoteCandidatesOrMediaLines() {
        val input = "v=0\r\n" +
            "o=- 1 1 IN IP4 $wifi\r\n" +
            "m=audio 4000 RTP/AVP 97\r\n" +
            "c=IN IP4 $wifi\r\n" +
            "a=candidate:1 1 udp 2122260223 10.0.0.5 50000 typ host\r\n" +
            "a=rtcp:4001 IN IP4 $wifi\r\n"
        val out = Sdp.rewriteLocalAddress(input, tunnel)
        assertEquals(true, out.contains("a=candidate:1 1 udp 2122260223 10.0.0.5 50000 typ host\r\n"))
        assertEquals(false, out.contains(wifi))
    }

    @Test
    fun emptyOrIpv6TargetLeavesSdpUnchanged() {
        val input = sdp(wifi)
        assertEquals(input, Sdp.rewriteLocalAddress(input, ""))
        assertEquals(input, Sdp.rewriteLocalAddress(input, "fd4f:a669::1"))
    }
}
