package com.pp.jiocall

import com.pp.jiocall.data.Transport
import com.pp.jiocall.sip.SipMessage
import com.pp.jiocall.sip.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RFC 5626 §4.4.1 keep-alives on a TCP/TLS flow. pjsua answers a double-CRLF
 * ping with a single CRLF for RusTone; the operator's SBC closes a flow that
 * stays silent, and every call on that flow dies with it.
 */
class SipKeepAliveTest {
    private fun transport(
        onMessage: (SipMessage) -> Unit = {},
    ): SipTransport = SipTransport(
        transport = Transport.TLS,
        host = "127.0.0.1",
        port = 5061,
        trustAll = true,
        onMessage = onMessage,
        onClosed = {},
        debugLogging = false,
    )

    private fun bytes(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun doubleCrlfPingIsAnsweredWithASingleCrlfPong() {
        val transport = transport()
        val ping = bytes("\r\n\r\n")
        assertEquals(4, transport.deliverFramedBytes(ping, ping.size, requireContentLength = true))
        assertEquals(listOf("\r\n"), transport.pendingOutbound())
        transport.close()
    }

    @Test
    fun aPeersPongIsNotEchoedBack() {
        val transport = transport()
        val pong = bytes("\r\n")
        assertEquals(2, transport.deliverFramedBytes(pong, pong.size, requireContentLength = true))
        assertTrue("a pong must never be answered", transport.pendingOutbound().isEmpty())
        transport.close()
    }

    @Test
    fun aPingAheadOfARealMessageStillGetsAPongAndTheMessageParses() {
        val messages = mutableListOf<SipMessage>()
        val transport = transport { messages += it }
        val request = "OPTIONS sip:198@127.0.0.1:5068 SIP/2.0\r\n" +
            "Via: SIP/2.0/TLS 127.0.0.1:5068;branch=z9hG4bK1\r\n" +
            "From: <sip:198@127.0.0.1>;tag=a\r\n" +
            "To: <sip:+915683317456@uw.wln.ims.jio.com>\r\n" +
            "Call-ID: keepalive-test\r\n" +
            "CSeq: 1 OPTIONS\r\n" +
            "Content-Length: 0\r\n\r\n"
        val data = bytes("\r\n\r\n$request")
        assertEquals(data.size, transport.deliverFramedBytes(data, data.size, requireContentLength = true))
        assertEquals(1, messages.size)
        assertEquals("OPTIONS", messages.first().method)
        assertEquals("keepalive-test", messages.first().callId())
        assertEquals(listOf("\r\n"), transport.pendingOutbound())
        transport.close()
    }
}
