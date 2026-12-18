package com.pp.jiocall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.Transport
import com.pp.jiocall.sip.AmrEncoder
import com.pp.jiocall.sip.AmrFraming
import com.pp.jiocall.sip.CallService
import com.pp.jiocall.sip.CallState
import com.pp.jiocall.sip.Codec
import com.pp.jiocall.sip.CodecSupport
import com.pp.jiocall.sip.SipCall
import com.pp.jiocall.sip.SipEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Simulates an inbound call when no real caller is available: a loopback SIP
 * server registers a test account, sends an INVITE offering AMR/8000, then the
 * incoming call is answered through the same foreground-service entry point the
 * notification Answer action uses. Checks 200 OK negotiation (one format), RTP
 * in both directions with octet-aligned AMR framing, forked-INVITE rejection,
 * and the hangup BYE.
 *
 * Runs on the Kotlin RTP engine because the account offers AMR — the same path
 * real Jio calls take after the native PJSIP AMR crashes were worked around.
 */
@RunWith(AndroidJUnit4::class)
class IncomingAnswerInstrumentedTest {

    private lateinit var context: Context
    private lateinit var app: App
    private lateinit var engine: SipEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        app = context.applicationContext as App
        engine = app.engine
        app.pauseBackgroundEngineForTest()
        // The media assertions below only prove something if capture is allowed;
        // AudioCaptureEngine otherwise silently falls back to silence.
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        runCatching { ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { ui.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    private fun awaitState(engine: SipEngine, callId: String, state: CallState, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snapshot = engine.call.value
            if (snapshot != null &&
                snapshot.state == state &&
                (snapshot.callId == callId || snapshot.number == "+919876500011")
            ) {
                return true
            }
            Thread.sleep(25)
        }
        return false
    }

    private fun header(message: String, name: String): String =
        Regex("(?im)^$name:\\s*(.+)$").find(message)?.groupValues?.get(1)?.trim().orEmpty()

    /** Everything after the SIP header block; empty when the separator is missing. */
    private fun sdpOf(message: String): String = message.substringAfter("\r\n\r\n", "")

    private fun rtpPacket(pt: Int, seq: Int, timestamp: Long, ssrc: Long, payload: ByteArray): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte()
        out[1] = pt.toByte()
        out[2] = (seq shr 8).toByte()
        out[3] = seq.toByte()
        out[4] = (timestamp shr 24).toByte()
        out[5] = (timestamp shr 16).toByte()
        out[6] = (timestamp shr 8).toByte()
        out[7] = timestamp.toByte()
        out[8] = (ssrc shr 24).toByte()
        out[9] = (ssrc shr 16).toByte()
        out[10] = (ssrc shr 8).toByte()
        out[11] = ssrc.toByte()
        payload.copyInto(out, 12)
        return out
    }

    /** A minimal in-dialog ACK built from the response it answers. */
    private fun ackFor(response: String, requestUri: String, branch: String): ByteArray {
        val cseqNumber = header(response, "CSeq").substringBefore(' ').ifBlank { "1" }
        return buildString {
            append("ACK $requestUri SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP 127.0.0.1:$branch\r\n")
            append("Max-Forwards: 70\r\n")
            append("From: ${header(response, "From")}\r\n")
            append("To: ${header(response, "To")}\r\n")
            append("Call-ID: ${header(response, "Call-ID")}\r\n")
            append("CSeq: $cseqNumber ACK\r\n")
            append("Content-Length: 0\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun simulatedIncomingCallRingsAnswersCarriesAmrAndHangsUpCleanly() {
        Assume.assumeTrue("This device has no AMR-NB codec", CodecSupport.hasAmrNb)

        val sip = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        sip.soTimeout = 250
        val rtp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        rtp.soTimeout = 250

        val registerLatch = CountDownLatch(1)
        val answerLatch = CountDownLatch(1)
        val byeLatch = CountDownLatch(1)
        val forkRejectedLatch = CountDownLatch(1)
        val rtpFromDevice = AtomicInteger(0)
        val amrFromDevice = AtomicInteger(0)
        val nonAmrOnRtpPort = AtomicInteger(0)
        val forkOkResponses = AtomicInteger(0)
        val forkBranchRef = AtomicReference("")
        val answerSdp = AtomicReference("")
        val answerMessage = AtomicReference("")
        val forkResponse = AtomicReference("")
        val deviceRtpPort = AtomicInteger(0)
        val deviceRtpHost = AtomicReference("")
        val clientAddress = AtomicReference<InetAddress?>(null)
        val clientPort = AtomicInteger(0)

        val running = AtomicBoolean(true)
        val sipThread = Thread {
            val buf = ByteArray(8192)
            while (running.get() && !sip.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sip.receive(packet)
                } catch (e: SocketException) {
                    if (!running.get() || sip.isClosed) break else if (e.message!!.contains("timed out")) continue
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
                when {
                    message.startsWith("REGISTER ") -> {
                        clientAddress.set(packet.address)
                        clientPort.set(packet.port)
                        val reply = buildString {
                            append("SIP/2.0 200 OK\r\n")
                            append("Via: ${header(message, "Via")}\r\n")
                            append("From: ${header(message, "From")}\r\n")
                            append("To: ${header(message, "To")};tag=srv-in\r\n")
                            append("Call-ID: ${header(message, "Call-ID")}\r\n")
                            append("CSeq: ${header(message, "CSeq")}\r\n")
                            append("Contact: ${header(message, "Contact")};expires=300\r\n")
                            append("Content-Length: 0\r\n\r\n")
                        }.toByteArray(Charsets.UTF_8)
                        runCatching {
                            sip.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                        }
                        registerLatch.countDown()
                    }

                    message.startsWith("SIP/2.0 200 ") && message.contains("m=audio") -> {
                        // 200 OK to our INVITE carries the SDP answer with the device's RTP port.
                        val fb = forkBranchRef.get()
                        if (fb.isNotEmpty() && header(message, "Via").contains(fb)) {
                            forkOkResponses.incrementAndGet()
                        }
                        answerMessage.set(message)
                        val sdp = sdpOf(message)
                        answerSdp.set(sdp)
                        Regex("(?m)^m=audio (\\d+)").find(sdp)?.groupValues?.get(1)?.let {
                            deviceRtpPort.set(it.toInt())
                        }
                        Regex("(?m)^c=IN (?:IP4|IP6) (\\S+)").find(sdp)?.groupValues?.get(1)?.let {
                            deviceRtpHost.set(it)
                        }
                        answerLatch.countDown()
                    }

                    message.startsWith("SIP/2.0 482 ") -> {
                        forkResponse.set(message)
                        forkRejectedLatch.countDown()
                    }

                    message.startsWith("BYE ") -> {
                        // A UAS must see its BYE acknowledged, otherwise it retransmits.
                        val ok = buildString {
                            append("SIP/2.0 200 OK\r\n")
                            append("Via: ${header(message, "Via")}\r\n")
                            append("From: ${header(message, "From")}\r\n")
                            append("To: ${header(message, "To")}\r\n")
                            append("Call-ID: ${header(message, "Call-ID")}\r\n")
                            append("CSeq: ${header(message, "CSeq")}\r\n")
                            append("Content-Length: 0\r\n\r\n")
                        }.toByteArray(Charsets.UTF_8)
                        runCatching { sip.send(DatagramPacket(ok, ok.size, packet.address, packet.port)) }
                        byeLatch.countDown()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val rtpThread = Thread {
            val buf = ByteArray(2048)
            while (running.get() && !rtp.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                rtp.soTimeout = 2_000
                try {
                    rtp.receive(packet)
                } catch (e: SocketException) {
                    if (!running.get() || rtp.isClosed) break else if (e.message!!.contains("timed out")) continue
                    break
                } catch (e: SocketTimeoutException) {
                    continue
                }
                if (packet.length < 12) continue
                val pt = packet.data[1].toInt() and 0x7F
                if (pt in 192..223) continue // RFC 5761 muxed RTCP, not RTP
                rtpFromDevice.incrementAndGet()
                val payloadLen = packet.length - 12
                val ft = if (payloadLen >= 2) (packet.data[13].toInt() ushr 3) and 0x0F else -1
                val tocValid = payloadLen >= 2 && (packet.data[13].toInt() and 0x03) == 0 && ft in 0..8
                val expectedLen = if (tocValid) 2 + AmrFraming.speechBytesForFt(ft, false) else -1
                if (pt == 97 && tocValid && payloadLen == expectedLen) {
                    amrFromDevice.incrementAndGet()
                } else {
                    nonAmrOnRtpPort.incrementAndGet()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val account = Account(
                id = 998L,
                label = "IncomingLoopback",
                server = "127.0.0.1:${sip.localPort}",
                domain = "127.0.0.1",
                username = "+919999888877",
                transport = Transport.UDP,
                enabled = true,
            )
            engine.apply(listOf(account), AppSettings(backgroundService = false, ringtone = false))
            assertTrue("Loopback REGISTER did not complete", registerLatch.await(5, TimeUnit.SECONDS))

            val caller = clientAddress.get() ?: error("no registered client address")
            val callerPort = clientPort.get()
            val callId = "incoming-answer-${System.currentTimeMillis()}@127.0.0.1"
            val requestUri = "sip:+919999888877@${caller.hostAddress}:$callerPort"
            val offer = listOf(
                "v=0",
                "o=- 1 1 IN IP4 127.0.0.1",
                "s=loopback",
                "c=IN IP4 127.0.0.1",
                "t=0 0",
                "m=audio ${rtp.localPort} RTP/AVP 97 8 0",
                "a=rtpmap:97 AMR/8000",
                "a=fmtp:97 octet-align=1;mode-change-capability=2;max-red=0",
                "a=rtpmap:8 PCMA/8000",
                "a=rtpmap:0 PCMU/8000",
                "a=sendrecv",
            ).joinToString("\r\n", postfix = "\r\n")
            val inviteBranch = "z9hG4bKans${System.currentTimeMillis()}"
            val invite = listOf(
                "INVITE $requestUri SIP/2.0",
                "Via: SIP/2.0/UDP 127.0.0.1:${sip.localPort};branch=$inviteBranch",
                "Max-Forwards: 70",
                "From: \"Incoming Caller\" <sip:+919876500011@127.0.0.1>;tag=caller-ans",
                "To: <sip:+919999888877@127.0.0.1>",
                "Call-ID: $callId",
                "CSeq: 1 INVITE",
                "Contact: <sip:+919876500011@127.0.0.1:${sip.localPort}>",
                "Content-Type: application/sdp",
                "Content-Length: ${offer.toByteArray(Charsets.UTF_8).size}",
                "",
                offer,
            ).joinToString("\r\n")
            val inviteBytes = invite.toByteArray(Charsets.UTF_8)
            sip.send(DatagramPacket(inviteBytes, inviteBytes.size, caller, callerPort))

            assertTrue(
                "Incoming INVITE did not ring (state=${engine.call.value?.state})",
                awaitState(engine, callId, CallState.RINGING, 5_000),
            )
            val ringing = engine.call.value
            assertNotNull(ringing)
            assertEquals("+919876500011", ringing!!.number)
            assertEquals("Incoming Caller", ringing.name)

            // Answer through the same entry point the notification Answer action uses.
            ContextCompat.startForegroundService(
                context,
                Intent(context, CallService::class.java).apply { action = CallService.ACTION_ANSWER },
            )

            assertTrue("Device never answered our INVITE with a 200 OK", answerLatch.await(10, TimeUnit.SECONDS))

            // The answer must negotiate exactly the one AMR-NB format we offered, octet-aligned.
            val sdp = answerSdp.get()
            val audioLine = Regex("(?m)^m=audio (\\d+) RTP/AVP ([0-9 ]+)\\s*$").find(sdp)
            assertNotNull("Answer SDP has no audio line: $sdp", audioLine)
            assertEquals("Answer must keep only our payload type 97", "97", audioLine!!.groupValues[2].trim())
            assertTrue("Answer SDP missing AMR-NB rtpmap: $sdp", sdp.contains("a=rtpmap:97 AMR/8000"))
            assertTrue("Answer must accept octet-align=1: $sdp", sdp.contains("octet-align=1"))
            assertTrue("Answer SDP must carry an RTP port", deviceRtpPort.get() > 0)

            // A forked/merged INVITE (same Call-ID + CSeq, new branch) must not create
            // a second dialog with a 200 OK; RFC 3261 §8.2.2.2 requires 482.
            val forkBranch = "z9hG4bKfork${System.currentTimeMillis()}"
            forkBranchRef.set(forkBranch)
            val fork = listOf(
                "INVITE $requestUri SIP/2.0",
                "Via: SIP/2.0/UDP 127.0.0.1:${sip.localPort};branch=$forkBranch",
                "Max-Forwards: 70",
                "From: \"Incoming Caller\" <sip:+919876500011@127.0.0.1>;tag=caller-ans",
                "To: <sip:+919999888877@127.0.0.1>",
                "Call-ID: $callId",
                "CSeq: 1 INVITE",
                "Contact: <sip:+919876500011@127.0.0.1:${sip.localPort}>",
                "Content-Type: application/sdp",
                "Content-Length: ${offer.toByteArray(Charsets.UTF_8).size}",
                "",
                offer,
            ).joinToString("\r\n").toByteArray(Charsets.UTF_8)
            sip.send(DatagramPacket(fork, fork.size, caller, callerPort))
            assertTrue(
                "A forked INVITE must be rejected with 482, not answered",
                forkRejectedLatch.await(3, TimeUnit.SECONDS),
            )
            assertEquals("A forked INVITE must never produce a 200 OK", 0, forkOkResponses.get())
            runCatching {
                val forkPkt = forkResponse.get()
                sip.send(DatagramPacket(ackFor(forkPkt, requestUri, forkBranch), forkPkt.length, caller, callerPort))
            }

            // ACK the 200 OK, then push RFC 4867 octet-aligned AMR frames at the device.
            val answer = answerMessage.get()
            val ack = listOf(
                "ACK $requestUri SIP/2.0",
                "Via: SIP/2.0/UDP 127.0.0.1:${sip.localPort};branch=z9hG4bKack${System.currentTimeMillis()}",
                "Max-Forwards: 70",
                "From: \"Incoming Caller\" <sip:+919876500011@127.0.0.1>;tag=caller-ans",
                "To: ${header(answer, "To").ifBlank { "<sip:+919999888877@127.0.0.1>;tag=srv" }}",
                "Call-ID: $callId",
                "CSeq: 1 ACK",
                "Content-Length: 0",
                "",
            ).joinToString("\r\n").toByteArray(Charsets.UTF_8)
            runCatching { sip.send(DatagramPacket(ack, ack.size, caller, callerPort)) }

            assertTrue(
                "Call did not connect after ACK (state=${engine.call.value?.state})",
                awaitState(engine, callId, CallState.ACTIVE, 10_000),
            )

            val encoder = AmrEncoder(Codec.AMR_NB)
            val silence = ShortArray(Codec.AMR_NB.samplesPerFrame)
            val silencePayload = runCatching {
                AmrFraming.toOctetAligned(encoder.encodeFrames(silence).first())
            }.getOrElse { byteArrayOf(0xF0.toByte(), 0x78) }
            val target = InetAddress.getByName(deviceRtpHost.get().ifBlank { "127.0.0.1" })
            for (seq in 1..60) {
                val packet = rtpPacket(97, seq, seq * 160L, 0x5152L, silencePayload)
                rtp.send(DatagramPacket(packet, packet.size, target, deviceRtpPort.get()))
                Thread.sleep(20)
            }

            // Device must receive the ACK and then send octet-aligned AMR-NB on payload type 97.
            val rtpDeadline = System.currentTimeMillis() + 8_000
            while (amrFromDevice.get() < 1 && System.currentTimeMillis() < rtpDeadline) Thread.sleep(50)
            assertTrue(
                "Device sent no octet-aligned AMR-NB RTP (rtp=${rtpFromDevice.get()} " +
                    "amr=${amrFromDevice.get()} other=${nonAmrOnRtpPort.get()})",
                amrFromDevice.get() >= 1,
            )

            // Still talking: no native abort, no teardown from the media path.
            assertEquals("Call dropped while media was flowing", CallState.ACTIVE, engine.call.value?.state)
            // Hang up the same way the in-call End button does.
            context.sendBroadcast(
                Intent(context, com.pp.jiocall.sip.CallActionReceiver::class.java).apply {
                    action = CallService.ACTION_DECLINE
                },
            )
            assertTrue("Device did not send BYE on hangup", byeLatch.await(5, TimeUnit.SECONDS))
            val clearDeadline = System.currentTimeMillis() + 3_000
            while (engine.call.value != null && System.currentTimeMillis() < clearDeadline) Thread.sleep(50)
            assertNull("Call screen must clear after hanging up", engine.call.value)
        } finally {
            running.set(false)
            runCatching { CallService.stop(context) }
            runCatching { engine.stopAll(unregister = false) }
            runCatching { sip.close() }
            runCatching { rtp.close() }
            sipThread.join(500)
            rtpThread.join(500)
        }
    }

    /**
     * White-box regression for the ordering bug in SipEngine.answer(): it used to
     * publish `answering = true` before resolving the SIP line, so a call whose
     * account disappeared mid-ring stayed on "Connecting…" forever and could not
     * be answered again.
     */
    @Test
    fun answerWithVanishedLineMustNotStrandAnsweringState() {
        val orphan = SipCall("stuck-answering-${System.nanoTime()}@127.0.0.1", false, 998L, "Gone line")
        val activeField = SipEngine::class.java.getDeclaredField("active").apply { isAccessible = true }
        try {
            activeField.set(engine, orphan)
            engine.answer()
            val snapshot = engine.call.value
            assertTrue(
                "answer() must not publish a connecting snapshot for a call with no SIP line " +
                    "(snapshot=$snapshot)",
                snapshot == null || !snapshot.answering,
            )
        } finally {
            activeField.set(engine, null)
            engine.call.value = null
        }
    }
}
