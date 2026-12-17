package com.pp.jiocall

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.data.ContactItem
import com.pp.jiocall.data.Store
import com.pp.jiocall.data.Transport
import com.pp.jiocall.sip.CallService
import com.pp.jiocall.sip.CallAudioController
import com.pp.jiocall.sip.CallState
import com.pp.jiocall.sip.Codec
import com.pp.jiocall.sip.Digest
import com.pp.jiocall.sip.MediaPlan
import com.pp.jiocall.sip.Sdp
import com.pp.jiocall.sip.SipAccount
import com.pp.jiocall.sip.SipCall
import com.pp.jiocall.sip.SipEngine
import com.pp.jiocall.sip.SipMessage
import com.pp.jiocall.sip.SipTransport
import com.pp.jiocall.sip.planMedia
import com.pp.jiocall.ui.extractDialableFromClipboard
import com.pp.jiocall.ui.shouldShowVideoCallScreen
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.pp.jiocall.ui.ContactLookupIndex
import com.pp.jiocall.ui.RecentsFilter
import com.pp.jiocall.ui.UiIndexBuilder
import com.pp.jiocall.ui.filterContactRows
import com.pp.jiocall.ui.filterRecentsItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BugFixRegressionTest {

    @Test
    fun sipTransportCloseExitsWriterThreadPromptly() {
        val before = Thread.getAllStackTraces().keys.count { it.name == "sip-tx" && it.isAlive }
        val transport = SipTransport(
            transport = Transport.UDP,
            host = "127.0.0.1",
            port = 50699,
            trustAll = false,
            onMessage = {},
            onClosed = {},
        )
        transport.connect()
        assertTrue(Thread.getAllStackTraces().keys.any { it.name == "sip-tx" && it.isAlive })

        transport.close()
        val deadline = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < deadline) {
            val aliveNow = Thread.getAllStackTraces().keys.count { it.name == "sip-tx" && it.isAlive }
            if (aliveNow <= before) break
            Thread.sleep(25L)
        }
        val after = Thread.getAllStackTraces().keys.count { it.name == "sip-tx" && it.isAlive }
        assertEquals(before, after)
    }

    @Test
    fun sipTransportDeliverFramedBytesParsesBatchedUdpAndBlankLineBodies() {
        val parsed = CopyOnWriteArrayList<SipMessage>()
        val transport = SipTransport(
            transport = Transport.UDP,
            host = "127.0.0.1",
            port = 5060,
            trustAll = false,
            onMessage = { parsed.add(it) },
            onClosed = {},
        )

        val body1 = "v=0\r\n\r\no=- 1 1 IN IP4 10.0.0.2\r\n"
        val msg1 = buildString {
            append("OPTIONS sip:u@host SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP 10.0.0.2:5060;branch=z9hG4bK-1\r\n")
            append("From: <sip:a@host>;tag=1\r\n")
            append("To: <sip:u@host>\r\n")
            append("Call-ID: id-1\r\n")
            append("CSeq: 1 OPTIONS\r\n")
            append("Content-Length: ${body1.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
            append(body1)
        }
        val msg2 = buildString {
            append("NOTIFY sip:u@host SIP/2.0\r\n")
            append("Via: SIP/2.0/UDP 10.0.0.2:5060;branch=z9hG4bK-2\r\n")
            append("From: <sip:a@host>;tag=2\r\n")
            append("To: <sip:u@host>\r\n")
            append("Call-ID: id-2\r\n")
            append("CSeq: 2 NOTIFY\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        val bytes = (msg1 + msg2).toByteArray(Charsets.UTF_8)
        val consumed = transport.deliverFramedBytes(bytes, bytes.size, requireContentLength = false)

        assertEquals(bytes.size, consumed)
        assertEquals(2, parsed.size)
        assertEquals("OPTIONS", parsed[0].method)
        assertEquals(body1, parsed[0].body)
        assertEquals("NOTIFY", parsed[1].method)
        assertEquals("", parsed[1].body)
    }

    @Test
    fun sdpOfferAndAnswerAdvertiseSingleBoundRtpPortForRtcp() {
        val offer = Sdp.offer("192.168.29.5", 52010, listOf(Codec.PCMU), sessionId = 100L)
        assertTrue(offer.contains("m=audio 52010 RTP/AVP"))
        assertTrue(offer.contains("a=rtcp:52010 IN IP4 192.168.29.5"))
        assertFalse(offer.contains("a=rtcp:52011"))

        val parsedRemote = Sdp.parse(offer)!!
        val answer = Sdp.createAnswer(
            remoteOffer = offer,
            address = "192.168.29.6",
            port = 52020,
            plan = MediaPlan(
                codec = Codec.PCMU,
                payloadType = 0,
                host = parsedRemote.address,
                port = parsedRemote.port,
                octetAligned = true,
                dtmfPt = 121,
                dtmfRate = 8000,
                remote = parsedRemote,
            ),
            sessionId = 200L,
        )!!
        assertTrue(answer.contains("a=rtcp:52020 IN IP4 192.168.29.6"))
        assertFalse(answer.contains("a=rtcp:52021"))
    }

    @Test
    fun digestAuthorizationSupportsSha256AndMd5Sess() {
        val shaChallenge = Digest.parseChallenge(
            """Digest realm="ims.example", nonce="n123", algorithm=SHA-256, qop="auth"""",
        )!!
        assertEquals("SHA-256", shaChallenge.algorithm)
        val shaAuth = Digest.authorization(
            challenge = shaChallenge,
            username = "alice",
            password = "secret",
            method = "REGISTER",
            uri = "sip:ims.example",
            cnonce = "c1",
            nonceCount = 1,
        )
        assertTrue(shaAuth.contains("algorithm=SHA-256"))
        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val ha1 = sha256("alice:ims.example:secret")
        val ha2 = sha256("REGISTER:sip:ims.example")
        val expected = sha256("$ha1:n123:00000001:c1:auth:$ha2")
        assertTrue(shaAuth.contains("response=\"$expected\""))

        val md5SessChallenge = Digest.parseChallenge(
            """Digest realm="ims.example", nonce="n999", algorithm=MD5-sess, qop="auth"""",
        )!!
        val md5SessAuth = Digest.authorization(
            challenge = md5SessChallenge,
            username = "alice",
            password = "secret",
            method = "INVITE",
            uri = "sip:bob@ims.example",
            cnonce = "cn",
            nonceCount = 1,
        )
        assertTrue(md5SessAuth.contains("algorithm=MD5-sess"))

        val shaSessChallenge = Digest.parseChallenge(
            """Digest realm="ims.example", nonce="n777", algorithm=SHA-256-SESS, qop="auth"""",
        )!!
        val shaSessAuth = Digest.authorization(
            challenge = shaSessChallenge,
            username = "alice",
            password = "secret",
            method = "INVITE",
            uri = "sip:bob@ims.example",
            cnonce = "cn",
            nonceCount = 1,
        )
        assertTrue(shaSessAuth.contains("algorithm=SHA-256-sess"))
    }

    @Test
    fun filterRecentsAndContactsStayFilteredSynchronously() {
        val now = 1_700_000_000_000L
        val contacts = listOf(
            ContactItem(1, "Aarav", "+917060112201"),
            ContactItem(2, "Priya", "+919820112233"),
        )
        val index = ContactLookupIndex(contacts)
        val calls = listOf(
            CallLogEntry(id = "1", number = "+917060112201", startedAt = now - 5_000L, durationSeconds = 10, outgoing = true, missed = false),
            CallLogEntry(id = "2", number = "+919820112233", startedAt = now - 10_000L, durationSeconds = 0, outgoing = false, missed = true),
        )
        val recents = UiIndexBuilder.buildRecents(calls, index, emptySet(), now)
        val missedOnly = filterRecentsItems(recents, "", RecentsFilter.MISSED)
        assertEquals(1, missedOnly.size)
        assertEquals("Priya", missedOnly[0].displayName)

        val rows = UiIndexBuilder.buildContacts(contacts, calls)
        val filteredRows = filterContactRows(rows, "7060")
        assertEquals(1, filteredRows.size)
        assertEquals("Aarav", filteredRows[0].contact.name)
        assertTrue(filteredRows[0].isFirstOfGroup)
    }

    @Test
    fun sipEngineToggleHoldReturnsFalseWithoutCallAndDeclineFlagWorks() {
        val prefs = InMemoryPrefs()
        val ctx: Context = object : ContextWrapper(null) {
            private val info = ApplicationInfo()
            override fun getApplicationContext(): Context = this
            override fun getApplicationInfo(): ApplicationInfo = info
            override fun getPackageName(): String = "com.pp.jiocall"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val engine = SipEngine(ctx, Store(ctx))
        assertFalse(engine.toggleHold())

        val call = SipCall("cid-1", outgoing = false, accountId = 1L, accountTitle = "Test")
        assertFalse(call.declinedByUser)
        call.declinedByUser = true
        assertTrue(call.declinedByUser)
    }

    @Test
    fun callAudioBaselinePreservedAcrossOverlappingSessions() {
        val firstToken = CallAudioController.claimBaseline(mode = 0, voiceVol = 4, musicVol = 5)
        val secondToken = CallAudioController.claimBaseline(mode = 3, voiceVol = 10, musicVol = 13)

        // First session releasing while second session is active must NOT consume/restore the baseline.
        assertEquals(null, CallAudioController.consumeRestoreIfOwner(firstToken))

        // Final active session releasing MUST receive the original pre-call baseline (4, 5), not boosted (10, 13).
        val restored = CallAudioController.consumeRestoreIfOwner(secondToken)
        assertEquals(CallAudioController.AudioBaselineRestore(mode = 0, voiceVol = 4, musicVol = 5), restored)
    }

    @Test
    fun digestParseChallengeAcceptsCaseInsensitiveSchemeAndSdpAcceptsPortZero() {
        val lower = Digest.parseChallenge("""digest realm="ims.example", nonce="n1", algorithm=SHA-256""")
        assertEquals("ims.example", lower?.realm)
        assertEquals("n1", lower?.nonce)

        val holdOffer = """
            v=0
            o=- 1 1 IN IP4 10.0.0.2
            s=-
            c=IN IP4 10.0.0.2
            t=0 0
            m=audio 0 RTP/AVP 0
            a=rtpmap:0 PCMU/8000
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        val parsed = Sdp.parse(holdOffer)!!
        assertEquals(0, parsed.port)
        assertTrue(parsed.inactive)

        val plan = planMedia(parsed, listOf(Codec.PCMU), null, "10.0.0.2")!!
        assertEquals(null, plan.dtmfPt)

        val answer = Sdp.createAnswer(holdOffer, "10.0.0.3", 52000, plan, sessionId = 42L)!!
        assertTrue(answer.contains("m=audio 0 RTP/AVP 0"))
        assertTrue(answer.contains("a=inactive"))
    }

    @Test
    fun retransmittedInviteAfterAnswerResends200OkUntilAckAndDeclineSends603() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val packets = CopyOnWriteArrayList<String>()
        val regLatch = CountDownLatch(1)
        val incomingLatch = CountDownLatch(1)
        val okCountLatch = CountDownLatch(2)
        val incomingCallRef = AtomicReference<SipCall?>(null)
        var clientAddr: InetAddress? = null
        var clientPort = 0

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                if (runCatching { server.receive(pkt) }.isFailure) break
                clientAddr = pkt.address
                clientPort = pkt.port
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                packets.add(msg)
                if (msg.startsWith("REGISTER ")) {
                    val callId = headerValue(msg, "Call-ID")
                    val cseq = headerValue(msg, "CSeq")
                    val from = headerValue(msg, "From")
                    val to = headerValue(msg, "To")
                    val via = headerValue(msg, "Via")
                    val contact = headerValue(msg, "Contact")
                    val ok = "SIP/2.0 200 OK\r\nVia: $via\r\nFrom: $from\r\nTo: $to;tag=srv\r\n" +
                        "Call-ID: $callId\r\nCSeq: $cseq\r\nContact: $contact;expires=300\r\nContent-Length: 0\r\n\r\n"
                    val bytes = ok.toByteArray(Charsets.UTF_8)
                    server.send(DatagramPacket(bytes, bytes.size, pkt.address, pkt.port))
                    regLatch.countDown()
                } else if (msg.startsWith("SIP/2.0 200 ") && msg.contains("CSeq: 1 INVITE")) {
                    okCountLatch.countDown()
                }
            }
        }.apply { isDaemon = true; start() }

        val acc = Account(
            id = 10L,
            label = "Sim",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911234567890",
            transport = Transport.UDP,
            enabled = true,
        )
        val sip = SipAccount(
            context = ctx,
            initial = acc,
            settings = { AppSettings(backgroundService = false, ringtone = false) },
            onRegistration = { _, _, _, _ -> },
            onIncoming = { _, call ->
                incomingCallRef.set(call)
                incomingLatch.countDown()
            },
            onCallUpdate = { _, _ -> },
        )
        try {
            sip.start()
            assertTrue("REGISTER did not complete", regLatch.await(3, TimeUnit.SECONDS))

            val sdpOffer = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n" +
                "m=audio 40000 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\n"
            val invite = "INVITE sip:+911234567890@127.0.0.1:5060 SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1:${server.localPort};branch=z9hG4bK-re1\r\n" +
                "From: <sip:+919876543210@127.0.0.1>;tag=c1\r\n" +
                "To: <sip:+911234567890@127.0.0.1>\r\n" +
                "Call-ID: retx-after-ans@127.0.0.1\r\n" +
                "CSeq: 1 INVITE\r\n" +
                "Contact: <sip:+919876543210@127.0.0.1:${server.localPort}>\r\n" +
                "Content-Type: application/sdp\r\n" +
                "Content-Length: ${sdpOffer.toByteArray(Charsets.UTF_8).size}\r\n\r\n$sdpOffer"
            val invBytes = invite.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(invBytes, invBytes.size, clientAddr!!, clientPort))
            assertTrue("Incoming call not raised", incomingLatch.await(3, TimeUnit.SECONDS))

            val call = incomingCallRef.get()!!
            sip.answer(call)
            val deadline = System.currentTimeMillis() + 3000L
            while (call.state != CallState.ACTIVE && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            assertEquals(CallState.ACTIVE, call.state)

            // Retransmit the initial INVITE before ACK arrives: must re-send 200 OK!
            server.send(DatagramPacket(invBytes, invBytes.size, clientAddr!!, clientPort))
            assertTrue("Expected 200 OK retransmission after answer before ACK", okCountLatch.await(3, TimeUnit.SECONDS))
        } finally {
            sip.stop(unregister = false)
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun sipAccountFailedCallPreservesFailedStateAndDeclineSends603() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val packets = CopyOnWriteArrayList<String>()
        val regLatch = CountDownLatch(1)
        val declinedLatch = CountDownLatch(1)
        val failedLatch = CountDownLatch(1)
        var lastCall: SipCall? = null
        var clientAddr: InetAddress? = null
        var clientPort = 0

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                if (runCatching { server.receive(pkt) }.isFailure) break
                clientAddr = pkt.address
                clientPort = pkt.port
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                packets.add(msg)
                when {
                    msg.startsWith("REGISTER ") -> {
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regLatch.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        val fail503 = "SIP/2.0 503 Service Unavailable\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv2\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Content-Length: 0\r\n\r\n"
                        val b = fail503.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                    }
                    msg.startsWith("SIP/2.0 603 ") -> declinedLatch.countDown()
                }
            }
        }.apply { isDaemon = true; start() }

        val acc = Account(
            id = 11L,
            label = "Sim2",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911111222233",
            transport = Transport.UDP,
            enabled = true,
        )
        val sip = SipAccount(
            context = ctx,
            initial = acc,
            settings = { AppSettings(backgroundService = false, ringtone = false) },
            onRegistration = { _, _, _, _ -> },
            onIncoming = { agent, call -> agent.hangup(call) },
            onCallUpdate = { _, call ->
                lastCall = call
                if (call.state == CallState.FAILED) failedLatch.countDown()
            },
        )
        try {
            sip.start()
            assertTrue("REGISTER did not complete", regLatch.await(3, TimeUnit.SECONDS))

            // 1. Outgoing 503 failure must preserve CallState.FAILED (not overwrite with ENDED).
            sip.dial("+919999000011")
            assertTrue("Expected CallState.FAILED after 503", failedLatch.await(3, TimeUnit.SECONDS))
            assertEquals(CallState.FAILED, lastCall?.state)

            // 2. Incoming user decline must send SIP/2.0 603 Decline.
            val inv = "INVITE sip:+911111222233@127.0.0.1:5060 SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1:${server.localPort};branch=z9hG4bK-dec1\r\n" +
                "From: <sip:+919876543210@127.0.0.1>;tag=c2\r\n" +
                "To: <sip:+911111222233@127.0.0.1>\r\n" +
                "Call-ID: decline-603@127.0.0.1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
            val invB = inv.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(invB, invB.size, clientAddr!!, clientPort))
            assertTrue("Expected SIP/2.0 603 Decline on wire", declinedLatch.await(3, TimeUnit.SECONDS))
        } finally {
            sip.stop(unregister = false)
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun multiAccountIncomingCallDoesNotClearActiveCallOnOtherAccount() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val regCount = CountDownLatch(2)
        val invite1Sent = CountDownLatch(1)
        val clientPorts = CopyOnWriteArrayList<Pair<String, Pair<InetAddress, Int>>>()

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                if (runCatching { server.receive(pkt) }.isFailure) break
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                when {
                    msg.startsWith("REGISTER ") -> {
                        val from = headerValue(msg, "From")
                        clientPorts.add(from to (pkt.address to pkt.port))
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: $from\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regCount.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        val ringing = "SIP/2.0 180 Ringing\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=callee1\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Content-Length: 0\r\n\r\n"
                        val b = ringing.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        invite1Sent.countDown()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val engine = SipEngine(ctx, Store(ctx))
        val acc1 = Account(id = 1L, label = "Line1", server = "127.0.0.1:${server.localPort}", domain = "127.0.0.1", username = "+911000000001", transport = Transport.UDP, enabled = true)
        val acc2 = Account(id = 2L, label = "Line2", server = "127.0.0.1:${server.localPort}", domain = "127.0.0.1", username = "+911000000002", transport = Transport.UDP, enabled = true)
        try {
            engine.apply(listOf(acc1, acc2), AppSettings(backgroundService = false, ringtone = false, callWaiting = true))
            assertTrue("Expected both accounts to register", regCount.await(3, TimeUnit.SECONDS))

            assertEquals(null, engine.dial(1L, "+919900000001"))
            assertTrue("Expected INVITE from account 1", invite1Sent.await(3, TimeUnit.SECONDS))
            val activeBefore = engine.call.value
            assertTrue(activeBefore != null && activeBefore.accountId == 1L)

            val acc2Endpoint = clientPorts.first { it.first.contains("+911000000002") }.second
            val invAcc2 = "INVITE sip:+911000000002@127.0.0.1:5060 SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1:${server.localPort};branch=z9hG4bK-macc2\r\n" +
                "From: <sip:+919900000002@127.0.0.1>;tag=c2\r\n" +
                "To: <sip:+911000000002@127.0.0.1>\r\n" +
                "Call-ID: incoming-acc2@127.0.0.1\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
            val b = invAcc2.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(b, b.size, acc2Endpoint.first, acc2Endpoint.second))

            val deadline = System.currentTimeMillis() + 3000L
            while (engine.secondaryCall.value == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            assertEquals(1L, engine.call.value?.accountId)
            assertEquals(2L, engine.secondaryCall.value?.accountId)
        } finally {
            engine.stopAll()
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun directVideoDialEntersVideoScreenImmediatelyAndIncomingVideoAnswerDefaultsToVideo() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val regCount = CountDownLatch(1)
        val inviteCount = CountDownLatch(1)
        val okSentCount = CountDownLatch(1)
        val lastOkSdp = AtomicReference<String>("")
        var clientAddr: InetAddress? = null
        var clientPort = 0

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    server.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                when {
                    msg.startsWith("REGISTER ") -> {
                        clientAddr = pkt.address
                        clientPort = pkt.port
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regCount.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        val ringing = "SIP/2.0 180 Ringing\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=callee\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Content-Length: 0\r\n\r\n"
                        val b = ringing.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        inviteCount.countDown()
                    }
                    msg.startsWith("SIP/2.0 200 OK") && headerValue(msg, "CSeq").endsWith("INVITE") -> {
                        lastOkSdp.set(msg)
                        okSentCount.countDown()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val engine = SipEngine(ctx, Store(ctx))
        val acc = Account(
            id = 1L,
            label = "Line1",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911000000010",
            transport = Transport.UDP,
            enabled = true,
        )
        try {
            engine.apply(listOf(acc), AppSettings(backgroundService = false, ringtone = false))
            assertTrue("Expected account to register", regCount.await(3, TimeUnit.SECONDS))

            // 1. Outgoing direct video call must select VideoCallScreen immediately in DIALING/RINGING.
            assertEquals(null, engine.dial(1L, "+919900000011", video = true))
            val outSnap = engine.call.value!!
            assertTrue("Direct outgoing video dial must expose video=true immediately", outSnap.video)
            assertTrue("Direct outgoing video dial must open VideoCallScreen right away", shouldShowVideoCallScreen(outSnap))
            assertTrue("Expected outgoing INVITE", inviteCount.await(3, TimeUnit.SECONDS))
            engine.hangup()
            val endDeadline = System.currentTimeMillis() + 2000L
            while (engine.call.value != null && System.currentTimeMillis() < endDeadline) {
                Thread.sleep(20L)
            }

            // 2. Incoming video INVITE answered with default answer() must keep video and leave incoming notification mode.
            val videoSdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n" +
                "m=audio 40000 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendrecv\r\n" +
                "m=video 40002 RTP/AVP 97\r\na=rtpmap:97 H264/90000\r\n" +
                "a=fmtp:97 profile-level-id=42e01e;packetization-mode=1\r\na=sendrecv\r\n"
            val inv = "INVITE sip:+911000000010@127.0.0.1:5060 SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1:${server.localPort};branch=z9hG4bK-vidin1\r\n" +
                "From: <sip:+919900000012@127.0.0.1>;tag=vid1\r\n" +
                "To: <sip:+911000000010@127.0.0.1>\r\n" +
                "Call-ID: vid-in-default@127.0.0.1\r\nCSeq: 1 INVITE\r\n" +
                "Content-Type: application/sdp\r\nContent-Length: ${videoSdp.toByteArray().size}\r\n\r\n$videoSdp"
            val invBytes = inv.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(invBytes, invBytes.size, clientAddr!!, clientPort))
            val inDeadline = System.currentTimeMillis() + 3000L
            while (engine.call.value == null && System.currentTimeMillis() < inDeadline) {
                Thread.sleep(20L)
            }
            val inSnap = engine.call.value!!
            assertTrue("Incoming video offer must set videoOffered=true", inSnap.videoOffered)
            assertTrue("Ringing incoming call must use incoming notification mode", CallService.shouldShowIncomingNotification(inSnap))
            assertFalse("Unanswered ringing call must stay on incoming screen before Answer", shouldShowVideoCallScreen(inSnap))

            engine.answer()
            val ansSnap = engine.call.value!!
            assertTrue("Default answer() on incoming video call must keep video=true", ansSnap.video)
            assertTrue("Default answer() on incoming video call must turn cameraOn=true", ansSnap.cameraOn)
            assertFalse("Answering call must NOT revert CallService to MODE_INCOMING", CallService.shouldShowIncomingNotification(ansSnap))
            assertTrue("Answering incoming video call must route to VideoCallScreen", shouldShowVideoCallScreen(ansSnap))
            assertTrue("Expected 200 OK for answered incoming video call", okSentCount.await(3, TimeUnit.SECONDS))
            assertTrue("200 OK must accept m=video (non-zero port)", Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(lastOkSdp.get()))
        } finally {
            engine.stopAll()
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun directVideo488EmitsNoticeAndRedialsAsVoice() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val regCount = CountDownLatch(1)
        val voiceRedialCount = CountDownLatch(1)
        val invites = CopyOnWriteArrayList<String>()

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    server.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                when {
                    msg.startsWith("REGISTER ") -> {
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regCount.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        invites += msg
                        val resp = if (invites.size == 1) {
                            "SIP/2.0 488 Not Acceptable Here\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                                "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=ibcf\r\n" +
                                "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                                "Content-Length: 0\r\n\r\n"
                        } else {
                            "SIP/2.0 180 Ringing\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                                "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=callee\r\n" +
                                "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                                "Content-Length: 0\r\n\r\n"
                        }
                        val b = resp.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        if (invites.size >= 2) voiceRedialCount.countDown()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val engine = SipEngine(ctx, Store(ctx))
        val notices = CopyOnWriteArrayList<String>()
        val noticeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        noticeScope.launch {
            engine.notices.collect { notices += it }
        }
        val acc = Account(
            id = 1L,
            label = "Line1",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911000000021",
            transport = Transport.UDP,
            enabled = true,
        )
        try {
            engine.apply(listOf(acc), AppSettings(backgroundService = false, ringtone = false))
            assertTrue("Expected account to register", regCount.await(3, TimeUnit.SECONDS))

            assertEquals(null, engine.dial(1L, "+919900000021", video = true))
            assertTrue("Expected automatic voice redial INVITE after 488", voiceRedialCount.await(4, TimeUnit.SECONDS))

            assertTrue("First INVITE must offer m=video", invites[0].contains("m=video "))
            assertFalse("Voice fallback INVITE must NOT offer m=video", invites[1].contains("m=video "))
            assertTrue(
                "Expected snackbar notice for video fallback",
                notices.contains("Video isn't available for this number, calling by voice"),
            )
            val snapDeadline = System.currentTimeMillis() + 2000L
            while ((engine.call.value == null || engine.call.value?.video == true) && System.currentTimeMillis() < snapDeadline) {
                Thread.sleep(20L)
            }
            val snap = engine.call.value!!
            assertTrue(snap.outgoing)
            assertFalse("Fallback voice call must expose video=false", snap.video)
            assertEquals("+919900000021", snap.number)
        } finally {
            noticeScope.cancel()
            engine.stopAll()
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun hangupDuring488VoiceFallbackCancelsRedial() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val regCount = CountDownLatch(1)
        val firstInviteCount = CountDownLatch(1)
        val invites = CopyOnWriteArrayList<String>()

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    server.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                when {
                    msg.startsWith("REGISTER ") -> {
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regCount.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        invites += msg
                        firstInviteCount.countDown()
                        val resp = "SIP/2.0 488 Not Acceptable Here\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=ibcf\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Content-Length: 0\r\n\r\n"
                        val b = resp.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val engine = SipEngine(ctx, Store(ctx))
        val noticeSeen = CountDownLatch(1)
        val noticeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        noticeScope.launch {
            engine.notices.collect { noticeSeen.countDown() }
        }
        val acc = Account(
            id = 1L,
            label = "Line1",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911000000022",
            transport = Transport.UDP,
            enabled = true,
        )
        try {
            engine.apply(listOf(acc), AppSettings(backgroundService = false, ringtone = false))
            assertTrue("Expected account to register", regCount.await(3, TimeUnit.SECONDS))

            assertEquals(null, engine.dial(1L, "+919900000022", video = true))
            assertTrue("Expected first INVITE", firstInviteCount.await(3, TimeUnit.SECONDS))
            assertTrue("Expected fallback notice before 200ms dial window elapses", noticeSeen.await(3, TimeUnit.SECONDS))
            engine.hangup()

            Thread.sleep(450L)
            assertEquals("Hangup during fallback delay must cancel voice redial", 1, invites.size)
            assertEquals(null, engine.call.value)
        } finally {
            noticeScope.cancel()
            engine.stopAll()
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun directVideoEarlyUpdateDropRecoversAfter200OkWithoutSdp() {
        val ctx = stubContext()
        val server = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 3000
        val regCount = CountDownLatch(1)
        val firstInviteCount = CountDownLatch(1)
        val updateOkCount = CountDownLatch(1)
        val recoveryReinviteCount = CountDownLatch(1)
        val recoveryAckCount = CountDownLatch(1)
        val inviteRef = AtomicReference<String>("")
        val clientAddrRef = AtomicReference<InetAddress?>()
        val clientPortRef = java.util.concurrent.atomic.AtomicInteger(0)
        val videoReinviteCount = java.util.concurrent.atomic.AtomicInteger(0)

        val earlyVideoSdp = "v=0\r\no=op 1 1 IN IP4 127.0.0.1\r\ns=-\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n" +
            "m=audio 40000 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=sendrecv\r\n" +
            "m=video 40002 RTP/AVP 97\r\na=rtpmap:97 H264/90000\r\n" +
            "a=fmtp:97 profile-level-id=42e01e; packetization-mode=1\r\na=sendrecv\r\n"

        val rxThread = Thread {
            val buf = ByteArray(8192)
            while (!server.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    server.receive(pkt)
                } catch (_: Exception) {
                    continue
                }
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                when {
                    msg.startsWith("REGISTER ") -> {
                        clientAddrRef.set(pkt.address)
                        clientPortRef.set(pkt.port)
                        val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                            "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=srv\r\n" +
                            "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                            "Contact: ${headerValue(msg, "Contact")};expires=300\r\nContent-Length: 0\r\n\r\n"
                        val b = ok.toByteArray(Charsets.UTF_8)
                        server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                        regCount.countDown()
                    }
                    msg.startsWith("INVITE ") -> {
                        if (inviteRef.compareAndSet("", msg)) {
                            val early183 = "SIP/2.0 183 Session Progress\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                                "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")};tag=op31\r\n" +
                                "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                                "Contact: <sip:op@127.0.0.1:${server.localPort}>;video\r\n" +
                                "Content-Type: application/sdp\r\nContent-Length: ${earlyVideoSdp.toByteArray().size}\r\n\r\n$earlyVideoSdp"
                            val b = early183.toByteArray(Charsets.UTF_8)
                            server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                            firstInviteCount.countDown()
                        } else if (Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(msg)) {
                            videoReinviteCount.incrementAndGet()
                            val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                                "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")}\r\n" +
                                "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                                "Contact: <sip:op@127.0.0.1:${server.localPort}>;video\r\n" +
                                "Content-Type: application/sdp\r\nContent-Length: ${earlyVideoSdp.toByteArray().size}\r\n\r\n$earlyVideoSdp"
                            val b = ok.toByteArray(Charsets.UTF_8)
                            server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                            recoveryReinviteCount.countDown()
                        }
                    }
                    msg.startsWith("UPDATE ") -> {
                        if (Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(msg)) {
                            videoReinviteCount.incrementAndGet()
                            val ok = "SIP/2.0 200 OK\r\nVia: ${headerValue(msg, "Via")}\r\n" +
                                "From: ${headerValue(msg, "From")}\r\nTo: ${headerValue(msg, "To")}\r\n" +
                                "Call-ID: ${headerValue(msg, "Call-ID")}\r\nCSeq: ${headerValue(msg, "CSeq")}\r\n" +
                                "Contact: <sip:op@127.0.0.1:${server.localPort}>;video\r\n" +
                                "Content-Type: application/sdp\r\nContent-Length: ${earlyVideoSdp.toByteArray().size}\r\n\r\n$earlyVideoSdp"
                            val b = ok.toByteArray(Charsets.UTF_8)
                            server.send(DatagramPacket(b, b.size, pkt.address, pkt.port))
                            recoveryReinviteCount.countDown()
                            recoveryAckCount.countDown()
                        }
                    }
                    msg.startsWith("SIP/2.0 200 OK") && headerValue(msg, "CSeq").endsWith("UPDATE") -> {
                        updateOkCount.countDown()
                    }
                    msg.startsWith("ACK ") && videoReinviteCount.get() > 0 -> {
                        recoveryAckCount.countDown()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val engine = SipEngine(ctx, Store(ctx))
        val acc = Account(
            id = 1L,
            label = "Line1",
            server = "127.0.0.1:${server.localPort}",
            domain = "127.0.0.1",
            username = "+911000000031",
            transport = Transport.UDP,
            enabled = true,
        )
        try {
            engine.apply(listOf(acc), AppSettings(backgroundService = false, ringtone = false))
            assertTrue("Expected account to register", regCount.await(3, TimeUnit.SECONDS))

            assertEquals(null, engine.dial(1L, "+919900000031", video = true))
            assertTrue("Expected initial video INVITE", firstInviteCount.await(3, TimeUnit.SECONDS))
            val inv = inviteRef.get()
            val cAddr = clientAddrRef.get()!!
            val cPort = clientPortRef.get()
            val callId = headerValue(inv, "Call-ID")
            val from = headerValue(inv, "From")
            val to = "${headerValue(inv, "To")};tag=op31"
            val contact = headerValue(inv, "Contact").substringAfter('<').substringBefore('>')

            // Early UPDATE disables early video (m=video 0) while Contact keeps ;video
            val dropVideoSdp = earlyVideoSdp.replace("m=video 40002", "m=video 0")
            val upd = "UPDATE $contact SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1:${server.localPort};branch=z9hG4bK-upd3\r\n" +
                "From: $to\r\nTo: $from\r\nCall-ID: $callId\r\nCSeq: 3 UPDATE\r\n" +
                "Contact: <sip:op@127.0.0.1:${server.localPort}>;video\r\n" +
                "Content-Type: application/sdp\r\nContent-Length: ${dropVideoSdp.toByteArray().size}\r\n\r\n$dropVideoSdp"
            val updBytes = upd.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(updBytes, updBytes.size, cAddr, cPort))
            assertTrue("Expected 200 OK to early UPDATE", updateOkCount.await(3, TimeUnit.SECONDS))
            assertTrue("Direct outgoing video call must stay in VideoCallScreen during early ringing", engine.call.value!!.video)

            // Final 200 OK carries no SDP body (same as Jio ISBC after UPDATE/cseq=3)
            val ok200 = "SIP/2.0 200 OK\r\nVia: ${headerValue(inv, "Via")}\r\n" +
                "From: $from\r\nTo: $to\r\nCall-ID: $callId\r\nCSeq: ${headerValue(inv, "CSeq")}\r\n" +
                "Contact: <sip:op@127.0.0.1:${server.localPort}>;video\r\nContent-Length: 0\r\n\r\n"
            val okBytes = ok200.toByteArray(Charsets.UTF_8)
            server.send(DatagramPacket(okBytes, okBytes.size, cAddr, cPort))

            assertTrue("Expected automatic post-200 video recovery re-INVITE", recoveryReinviteCount.await(4, TimeUnit.SECONDS))
            assertTrue("Expected ACK for recovery re-INVITE", recoveryAckCount.await(4, TimeUnit.SECONDS))
            val activeDeadline = System.currentTimeMillis() + 2000L
            while (engine.call.value?.videoActive != true && System.currentTimeMillis() < activeDeadline) {
                Thread.sleep(20L)
            }
            val snap = engine.call.value!!
            assertTrue("Direct outgoing video call must restore videoActive=true", snap.videoActive)
            assertTrue("Direct outgoing video call must keep cameraOn=true", snap.cameraOn)
        } finally {
            engine.stopAll()
            runCatching { server.close() }
            rxThread.join(1000)
        }
    }

    @Test
    fun resolveForegroundTypeRequiresVideoFlagForCameraServiceType() {
        val sdk = android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val audioOnly = CallService.resolveForegroundType(
            mode = CallService.MODE_ONGOING,
            hasMicPermission = true,
            sdkInt = sdk,
            hasCameraPermission = true,
            isVideoCall = false,
        )
        assertTrue(
            "Audio calls must include MICROPHONE",
            (audioOnly and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0,
        )
        assertEquals(
            "Audio calls must NOT request CAMERA foreground service type",
            0,
            audioOnly and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
        )

        val videoCall = CallService.resolveForegroundType(
            mode = CallService.MODE_ONGOING,
            hasMicPermission = true,
            sdkInt = sdk,
            hasCameraPermission = true,
            isVideoCall = true,
        )
        assertTrue(
            "Video calls with CAMERA permission must include CAMERA",
            (videoCall and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0,
        )
    }

    @Test
    fun dialerClipboardExtractionHandlesNumbersTelUriAndIgnoresPlainText() {
        assertEquals("198", extractDialableFromClipboard("198"))
        assertEquals("+919876543210", extractDialableFromClipboard("  +91 (987) 654-3210 "))
        assertEquals("+919876543210", extractDialableFromClipboard("tel:+91 98765-43210"))
        assertEquals("sip:support@ims.jio.com", extractDialableFromClipboard("sip:support@ims.jio.com"))
        assertEquals("*123#", extractDialableFromClipboard("*123#"))
        assertEquals("", extractDialableFromClipboard("Hello world"))
        assertEquals("", extractDialableFromClipboard("+"))
        assertEquals("", extractDialableFromClipboard(null))
    }

    private fun stubContext(): Context {
        val prefs = InMemoryPrefs()
        return object : ContextWrapper(null) {
            private val info = ApplicationInfo()
            override fun getApplicationContext(): Context = this
            override fun getApplicationInfo(): ApplicationInfo = info
            override fun getPackageName(): String = "com.pp.jiocall"
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    private fun headerValue(msg: String, name: String): String =
        Regex("(?im)^$name:\\s*(.+)$").find(msg)?.groupValues?.get(1)?.trim().orEmpty()

    private class InMemoryPrefs : SharedPreferences {
        private val data = HashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = apply { if (key != null) data[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {}
            override fun putInt(key: String?, value: Int) = apply { if (key != null) data[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) data[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) data[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) data[key] = value }
            override fun remove(key: String?) = apply { data.remove(key) }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
