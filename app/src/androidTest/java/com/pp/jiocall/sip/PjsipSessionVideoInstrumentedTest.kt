package com.pp.jiocall.sip

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.App
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsua_call_media_status
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Self-contained 127.0.0.1 test exercising the real [PjsipAccountSession],
 * [PjsipVideoController], [VideoSurfaceTarget], and a local fake Jio-like
 * IBCF operator (183 m=video 0 + PRACK + UPDATE m=video + re-INVITE m=video 0).
 * Never dials any real phone number.
 */
@RunWith(AndroidJUnit4::class)
class PjsipSessionVideoInstrumentedTest {

    private companion object {
        const val TAG = "PjsipSessionVideoTest"
    }

    @Before
    fun isolateAppEngine() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        (ctx.applicationContext as? App)?.pauseBackgroundEngineForTest()
            ?: run {
                (ctx.applicationContext as? App)?.engine?.stopAll()
                CallService.stop(ctx)
            }
    }

    @Test
    fun pjsipSessionVideoCallTransmitsReceivesAndSurvivesSurfaceHandoff() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val udpId = PjsipRuntime.transportIdFor(Transport.UDP)
        assertTrue("UDP transport must be active ($udpId)", udpId >= 0)
        val localPort = PjsipRuntime.withEndpoint { ep ->
            ep.transportGetInfo(udpId).localName.substringAfterLast(':').toInt()
        } ?: throw AssertionError("Cannot read local UDP port")
        val endpointAddr = "127.0.0.1:$localPort"

        val bobIncoming = AtomicReference<SipCall?>(null)
        val bobActiveLatch = CountDownLatch(1)
        val bobVideoLatch = CountDownLatch(1)
        val aliceActiveLatch = CountDownLatch(1)
        val aliceVideoLatch = CountDownLatch(1)

        val bobAcct = Account(
            id = 101L,
            label = "BobLoop",
            username = "bob_sess",
            domain = endpointAddr,
            transport = Transport.UDP,
            enabled = true,
        )
        val aliceAcct = Account(
            id = 102L,
            label = "AliceLoop",
            username = "alice_sess",
            domain = endpointAddr,
            transport = Transport.UDP,
            enabled = true,
        )

        lateinit var bobSession: PjsipAccountSession
        lateinit var aliceSession: PjsipAccountSession

        bobSession = PjsipAccountSession(
            context = ctx,
            initial = bobAcct,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { _, _, _ -> },
            onIncoming = { call ->
                bobIncoming.set(call)
                bobSession.answer(call, video = true)
            },
            onCallUpdate = { call ->
                if (call.answered && call.state == CallState.ACTIVE) bobActiveLatch.countDown()
                if (call.videoActive && call.videoSending && call.videoReceiving) bobVideoLatch.countDown()
            },
            onCredentialRefreshRequested = null,
        )

        aliceSession = PjsipAccountSession(
            context = ctx,
            initial = aliceAcct,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { _, _, _ -> },
            onIncoming = {},
            onCallUpdate = { call ->
                if (call.answered && call.state == CallState.ACTIVE) aliceActiveLatch.countDown()
                if (call.videoActive && call.videoSending && call.videoReceiving) aliceVideoLatch.countDown()
            },
            onCredentialRefreshRequested = null,
        )

        val tex1 = SurfaceTexture(21).apply { setDefaultBufferSize(640, 480) }
        val tex2 = SurfaceTexture(22).apply { setDefaultBufferSize(640, 480) }
        val tex3 = SurfaceTexture(23).apply { setDefaultBufferSize(640, 480) }
        val tex4 = SurfaceTexture(24).apply { setDefaultBufferSize(640, 480) }
        val oldRemote = Surface(tex1)
        val oldPreview = Surface(tex2)
        val newRemote = Surface(tex3)
        val newPreview = Surface(tex4)

        var aliceCall: SipCall? = null
        try {
            bobSession.start()
            aliceSession.start()
            // Wait briefly for both local accounts (without registrar) to complete create().
            Thread.sleep(800L)

            aliceCall = aliceSession.dial("bob_sess@$endpointAddr", video = true)
            assertNotNull("aliceSession.dial(video=true) returned null", aliceCall)

            assertTrue("Alice did not reach ACTIVE", aliceActiveLatch.await(25, TimeUnit.SECONDS))
            assertTrue("Bob did not reach ACTIVE", bobActiveLatch.await(25, TimeUnit.SECONDS))
            assertTrue("Alice video did not become tx+rx active", aliceVideoLatch.await(25, TimeUnit.SECONDS))
            assertTrue("Bob video did not become tx+rx active", bobVideoLatch.await(25, TimeUnit.SECONDS))

            val target = aliceCall!!.videoTarget
            assertNotNull("Alice call missing videoTarget", target)

            // Simulate CallScreen preview panel -> VideoCallScreen surface handoff race:
            // old panel attaches surfaces, then VideoCallScreen mounts new surfaces and old
            // AndroidView calls onRelease -> setRemoteSurface(null) / setPreviewSurface(null).
            target!!.setRemoteSurface(oldRemote)
            target.setPreviewSurface(oldPreview)
            Thread.sleep(400L)
            target.setRemoteSurface(newRemote)
            target.setPreviewSurface(newPreview)
            target.clearRemoteSurface(oldRemote)
            target.clearPreviewSurface(oldPreview)
            Thread.sleep(2_000L)
            aliceCall!!.qualityProvider?.invoke()
            Thread.sleep(300L)
            val q = aliceCall!!.qualityProvider?.invoke()
            Log.i(TAG, "Alice quality snapshot: $q")
            aliceSession.setCamera(aliceCall!!, false)
            // Simulate VideoCallScreen unmounting PIP on cameraOn=false and verifying no snapback to true,
            // AND verify PjCamera2 enters slate pause mode while video RTP keeps transmitting continuously.
            target.clearPreviewSurface(newPreview)
            val offDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < offDeadline &&
                (aliceCall!!.cameraOn || aliceCall!!.videoSending || !org.pjsip.PjCamera2.IsCameraPaused())
            ) {
                Thread.sleep(100L)
            }
            val aliceVidBeforePause = aliceSession.videoStatsForTest(aliceCall!!.callId)
            val bobVidBeforePause = bobSession.videoStatsForTest(bobIncoming.get()!!.callId)
            Thread.sleep(1_500L)
            val aliceVidAfterPause = aliceSession.videoStatsForTest(aliceCall!!.callId)
            val bobVidAfterPause = bobSession.videoStatsForTest(bobIncoming.get()!!.callId)
            Log.i(
                TAG,
                "After Camera Off: active=${aliceCall!!.videoActive} tx=${aliceCall!!.videoSending} " +
                    "rx=${aliceCall!!.videoReceiving} cam=${aliceCall!!.cameraOn} " +
                    "camPaused=${org.pjsip.PjCamera2.IsCameraPaused()} " +
                    "aliceVid=$aliceVidBeforePause->$aliceVidAfterPause " +
                    "bobVid=$bobVidBeforePause->$bobVidAfterPause",
            )
            assertFalse("cameraOn must stay false after Camera Off", aliceCall!!.cameraOn)
            assertFalse("videoSending must stay false after Camera Off", aliceCall!!.videoSending)
            assertTrue("PjCamera2 must be paused (slate mode) on Camera Off", org.pjsip.PjCamera2.IsCameraPaused())
            assertTrue("videoActive must stay true during local Camera Off", aliceCall!!.videoActive)
            assertTrue("videoReceiving must stay true during local Camera Off", aliceCall!!.videoReceiving)
            assertNotNull("Expected Alice video stream stats while camera is off", aliceVidBeforePause)
            assertNotNull("Expected Alice video stream stats after camera off delay", aliceVidAfterPause)
            assertTrue(
                "Video TX RTP must keep advancing in slate mode (${aliceVidBeforePause!!.second} -> ${aliceVidAfterPause!!.second})",
                aliceVidAfterPause.second > aliceVidBeforePause.second,
            )
            assertNotNull("Expected Bob video stream stats while Alice camera is off", bobVidBeforePause)
            assertNotNull("Expected Bob video stream stats after Alice camera off delay", bobVidAfterPause)
            assertTrue(
                "Peer RX RTP must keep advancing while Alice camera is off (${bobVidBeforePause!!.first} -> ${bobVidAfterPause!!.first})",
                bobVidAfterPause.first > bobVidBeforePause.first,
            )

            // Re-enable camera and re-mount preview surface like VideoCallScreen does on cameraOn=true.
            aliceSession.setCamera(aliceCall!!, true)
            target.setPreviewSurface(newPreview)
            val onDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < onDeadline &&
                (!aliceCall!!.cameraOn || !aliceCall!!.videoSending || org.pjsip.PjCamera2.IsCameraPaused())
            ) {
                Thread.sleep(100L)
            }
            assertFalse("PjCamera2 must resume live capture on Camera On", org.pjsip.PjCamera2.IsCameraPaused())
            Thread.sleep(1_200L)
            val aliceVidResumed = aliceSession.videoStatsForTest(aliceCall!!.callId)
            assertNotNull("Expected Alice video stream stats after Camera On", aliceVidResumed)
            assertTrue(
                "Video TX RTP must keep advancing after Camera On (${aliceVidAfterPause!!.second} -> ${aliceVidResumed!!.second})",
                aliceVidResumed.second > aliceVidAfterPause.second,
            )
            aliceCall!!.qualityProvider?.invoke()
            Thread.sleep(200L)
            aliceCall!!.qualityProvider?.invoke()

            val stats = PjsipRuntime.withEndpoint { ep ->
                val activeCalls = aliceCall!!.let { c ->
                    var vidTx = -1L
                    var vidRx = -1L
                    var audTx = -1L
                    var audRx = -1L
                    // Inspect via Endpoint/Call isn't public, read quality + log PJSIP native stats.
                    c.qualityProvider?.invoke()
                }
                ep.mediaMaxPorts()
            }
            Log.i(
                TAG,
                "Alice call state: active=${aliceCall!!.videoActive} tx=${aliceCall!!.videoSending} " +
                    "rx=${aliceCall!!.videoReceiving} cam=${aliceCall!!.cameraOn} " +
                    "previewAspect=${target.previewAspectState.value} remoteAspect=${target.remoteAspectState.value}",
            )
            assertTrue("Alice videoActive must stay true", aliceCall!!.videoActive)
            assertTrue("Alice videoSending must stay true", aliceCall!!.videoSending)
            assertTrue("Alice videoReceiving must stay true", aliceCall!!.videoReceiving)
            assertTrue("Alice cameraOn must stay true", aliceCall!!.cameraOn)
            assertTrue(
                "Expected portrait previewAspect (~0.75), got ${target.previewAspectState.value}",
                target.previewAspectState.value in 0.65f..0.85f,
            )
            assertTrue(
                "Expected portrait remoteAspect (~0.75), got ${target.remoteAspectState.value}",
                target.remoteAspectState.value in 0.65f..0.85f,
            )
        } finally {
            aliceCall?.let { runCatching { aliceSession.hangup(it) } }
            bobIncoming.get()?.let { runCatching { bobSession.hangup(it) } }
            Thread.sleep(1_200L)
            runCatching { aliceSession.stop(unregister = false) }
            runCatching { bobSession.stop(unregister = false) }
            oldRemote.release()
            oldPreview.release()
            newRemote.release()
            newPreview.release()
            tex1.release()
            tex2.release()
            tex3.release()
            tex4.release()
        }
    }

    @Test
    fun jioOperator183RejectThenUpdateVideoThenAudioDowngrade() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val opSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 10_000
        }
        val opPort = opSocket.localPort
        val opAddr = "127.0.0.1:$opPort"

        val updates = CopyOnWriteArrayList<CallSnapshotInfo>()
        val activeLatch = CountDownLatch(1)
        val videoLatch = CountDownLatch(1)
        val recvOnlyLatch = CountDownLatch(1)
        val downgradeLatch = CountDownLatch(1)

        val acct = Account(
            id = 201L,
            label = "JioFakeOp",
            username = "+911234567890",
            domain = opAddr,
            transport = Transport.UDP,
            enabled = true,
        )

        val session = PjsipAccountSession(
            context = ctx,
            initial = acct,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { _, _, _ -> },
            onIncoming = {},
            onCallUpdate = { c ->
                val snap = CallSnapshotInfo(
                    state = c.state,
                    answered = c.answered,
                    videoActive = c.videoActive,
                    videoSending = c.videoSending,
                    videoReceiving = c.videoReceiving,
                    cameraOn = c.cameraOn,
                )
                updates.add(snap)
                if (c.answered && c.state == CallState.ACTIVE) activeLatch.countDown()
                if (c.videoActive && c.videoSending && c.videoReceiving) videoLatch.countDown()
                if (c.videoActive && c.videoSending && !c.videoReceiving) recvOnlyLatch.countDown()
                if (c.answered && c.state == CallState.ACTIVE && !c.videoActive) downgradeLatch.countDown()
            },
            onCredentialRefreshRequested = null,
        )

        var call: SipCall? = null
        try {
            session.start()
            Thread.sleep(700L)

            call = session.dial("op@$opAddr", video = true)
            assertNotNull("dial failed", call)

            fun recvPacket(what: String, predicate: (SipMessageText) -> Boolean): SipMessageText =
                opSocket.recvSipPacket(what, predicate)

            fun operatorSdp(version: Int, videoPort: Int, dir: String = "sendrecv"): String =
                buildOperatorSdp(version, videoPort, dir)

            val invite = recvPacket("INVITE") { it.isRequest("INVITE") }
            Log.i(TAG, "FakeOp received INVITE:\n${invite.raw}")
            assertTrue("INVITE must offer m=video", Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(invite.body))
            opSocket.sendReply(invite, "100 Trying", "", "")
            // Jio IBCF early 183 rejecting video with 100rel
            opSocket.sendReply(invite, "183 Session Progress", "Require: 100rel\r\nRSeq: 1\r\n", operatorSdp(1, 0))
            val prack = recvPacket("PRACK") { it.isRequest("PRACK") }
            opSocket.sendReply(prack, "200 OK", "", "")

            // Jio IBCF UPDATE offering video port 49024
            val from = invite.header("From")
            val to = "${invite.header("To")};tag=op1"
            val contact = invite.header("Contact").substringAfter('<').substringBefore('>')
            val callId = invite.header("Call-ID")
            val updateOffer = operatorSdp(2, 49024, "sendrecv")
            val updateReq = "UPDATE $contact SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP $opAddr;branch=z9hG4bK-op-upd2;rport\r\n" +
                "Max-Forwards: 70\r\n" +
                "From: $to\r\nTo: $from\r\nCall-ID: $callId\r\n" +
                "CSeq: 2 UPDATE\r\n" +
                "Contact: <sip:op@$opAddr>\r\n" +
                "Content-Type: application/sdp\r\n" +
                "Content-Length: ${updateOffer.toByteArray().size}\r\n\r\n$updateOffer"
            opSocket.sendRaw(invite.fromAddr, invite.fromPort, updateReq)

            val updOk = recvPacket("200 UPDATE") { it.isResponse(200, "UPDATE") }
            Log.i(TAG, "FakeOp received UPDATE 200:\n${updOk.raw}")
            assertTrue(
                "UPDATE answer must accept m=video non-zero: ${updOk.body}",
                Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(updOk.body),
            )

            // Final 200 OK for INVITE
            opSocket.sendReply(invite, "200 OK", "", "")
            recvPacket("ACK") { it.isRequest("ACK") }

            assertTrue("Call must reach ACTIVE", activeLatch.await(15, TimeUnit.SECONDS))
            assertTrue("Video must be active tx+rx after UPDATE+200", videoLatch.await(15, TimeUnit.SECONDS))
            val previewAspect = call!!.videoTarget?.previewAspectState?.value ?: 0f
            assertTrue("Expected portrait previewAspect < 1f, got $previewAspect", previewAspect in 0.4f..0.95f)

            // Peer pauses its camera (a=recvonly) -> we must keep sending!
            opSocket.sendOperatorReinvite(invite, opAddr, to, from, contact, callId, 3, 49024, "recvonly")
            assertTrue("Peer camera off should still keep our camera sending", recvOnlyLatch.await(15, TimeUnit.SECONDS))

            // Peer switches to audio-only (m=video 0) -> call MUST stay alive!
            opSocket.sendOperatorReinvite(invite, opAddr, to, from, contact, callId, 4, 0, "inactive")
            assertTrue("Audio-only downgrade must keep call ACTIVE with videoActive=false", downgradeLatch.await(15, TimeUnit.SECONDS))
            assertEquals("Call must remain ACTIVE", CallState.ACTIVE, call!!.state)
            assertFalse("Video should be inactive", call!!.videoActive)
        } finally {
            call?.let { runCatching { session.hangup(it) } }
            Thread.sleep(800L)
            runCatching { session.stop(unregister = false) }
            runCatching { opSocket.close() }
        }
    }

    @Test
    fun peerRequestingVideoSwitchDuringAudioCallUpgradesCleanly() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val opSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 10_000
        }
        val opAddr = "127.0.0.1:${opSocket.localPort}"

        val activeLatch = CountDownLatch(1)
        val videoLatch = CountDownLatch(1)
        val downgradeLatch = CountDownLatch(1)

        val acct = Account(
            id = 202L,
            label = "PeerVideoSwitchOp",
            username = "+911234567891",
            domain = opAddr,
            transport = Transport.UDP,
            enabled = true,
        )

        val session = PjsipAccountSession(
            context = ctx,
            initial = acct,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { _, _, _ -> },
            onIncoming = {},
            onCallUpdate = { c ->
                if (c.answered && c.state == CallState.ACTIVE) activeLatch.countDown()
                if (c.videoActive && c.videoReceiving) videoLatch.countDown()
                if (c.answered && c.state == CallState.ACTIVE && !c.videoActive && videoLatch.count == 0L) {
                    downgradeLatch.countDown()
                }
            },
            onCredentialRefreshRequested = null,
        )

        val remoteTex = SurfaceTexture(21).apply { setDefaultBufferSize(640, 480) }
        val previewTex = SurfaceTexture(22).apply { setDefaultBufferSize(640, 480) }
        val remoteSurface = Surface(remoteTex)
        val previewSurface = Surface(previewTex)
        var call: SipCall? = null
        try {
            session.start()
            Thread.sleep(700L)

            call = session.dial("op@$opAddr", video = false)
            assertNotNull("audio dial failed", call)

            val invite = opSocket.recvSipPacket("INVITE") { it.isRequest("INVITE") }
            assertFalse("Audio dial must not offer m=video", invite.body.contains("m=video"))
            opSocket.sendReply(invite, "180 Ringing", "", "")
            opSocket.sendReply(invite, "200 OK", "", buildOperatorSdp(1, -1))
            opSocket.recvSipPacket("ACK") { it.isRequest("ACK") }

            assertTrue("Audio call must reach ACTIVE", activeLatch.await(15, TimeUnit.SECONDS))
            assertFalse("Call starts without video", call!!.videoActive)
            assertFalse("Call starts with camera off", call!!.cameraOn)

            // Other client requests to switch to video call using a realistic >1024-byte Jio IBCF SDP
            val from = invite.header("From")
            val to = "${invite.header("To")};tag=op1"
            val contact = invite.header("Contact").substringAfter('<').substringBefore('>')
            val callId = invite.header("Call-ID")
            val largeJioOffer = buildJioLargeVideoSdp(version = 2, videoPort = 49024, dir = "sendrecv")
            assertTrue("Test SDP must exceed pjsua2's old 1024-byte limit", largeJioOffer.length > 1024)
            val reinvOk = opSocket.sendOperatorReinviteWithBody(invite, opAddr, to, from, contact, callId, 2, largeJioOffer)
            assertTrue(
                "200 OK to >1024-byte peer video switch must accept m=video: ${reinvOk.body}",
                Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(reinvOk.body),
            )
            assertTrue("Video must activate when peer requests video switch", videoLatch.await(15, TimeUnit.SECONDS))
            call!!.videoTarget?.setRemoteSurface(remoteSurface)
            val vidBeforeCam = session.videoStatsForTest(call!!.callId)
            Thread.sleep(1_200L)
            val vidDuringPrompt = session.videoStatsForTest(call!!.callId)
            Log.i(
                TAG,
                "Peer video upgrade state: active=${call!!.videoActive} rx=${call!!.videoReceiving} " +
                    "cam=${call!!.cameraOn} pending=${call!!.videoUpgradePendingByPeer} " +
                    "paused=${org.pjsip.PjCamera2.IsCameraPaused()} vid=$vidBeforeCam->$vidDuringPrompt",
            )
            assertTrue("videoActive must be true", call!!.videoActive)
            assertTrue("videoReceiving must be true", call!!.videoReceiving)
            assertFalse("Local camera must start OFF when peer adds video (RusTone parity)", call!!.cameraOn)
            assertTrue("videoUpgradePendingByPeer must be true for UI banner", call!!.videoUpgradePendingByPeer)
            assertTrue("PjCamera2 must stream Camera-off slate so peer stays connected", org.pjsip.PjCamera2.IsCameraPaused())
            assertNotNull(vidBeforeCam)
            assertNotNull(vidDuringPrompt)
            assertTrue("Slate RTP must keep advancing while camera is off", vidDuringPrompt!!.second > vidBeforeCam!!.second)

            // User taps "Turn on camera" from prompt
            session.setCamera(call!!, true)
            call!!.videoTarget?.setPreviewSurface(previewSurface)
            val onDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < onDeadline &&
                (!call!!.cameraOn || org.pjsip.PjCamera2.IsCameraPaused())
            ) {
                Thread.sleep(100L)
            }
            assertTrue("Camera must turn on when user accepts", call!!.cameraOn)
            assertFalse("Pending video banner flag must clear", call!!.videoUpgradePendingByPeer)
            assertFalse("PjCamera2 must resume live camera", org.pjsip.PjCamera2.IsCameraPaused())

            // User taps "Audio only" -> switches cleanly back to audio-only call
            session.disableVideo(call!!)
            val removeReq = opSocket.recvSipPacket("remove video re-INVITE") {
                it.isRequest("INVITE") && it.header("Call-ID") == callId
            }
            assertTrue("Removing video must send m=video 0", Regex("(?m)^m=video\\s+0\\b").containsMatchIn(removeReq.body))
            opSocket.sendReply(removeReq, "200 OK", "", buildOperatorSdp(5, 0, "inactive"))
            opSocket.recvSipPacket("ACK remove video") { it.isRequest("ACK") }

            assertTrue("Call must remain ACTIVE after switching back to audio-only", downgradeLatch.await(15, TimeUnit.SECONDS))
            assertEquals(CallState.ACTIVE, call!!.state)
            assertFalse(call!!.videoActive)
            assertFalse(call!!.cameraOn)
        } finally {
            call?.let { runCatching { session.hangup(it) } }
            Thread.sleep(800L)
            runCatching { session.stop(unregister = false) }
            runCatching { opSocket.close() }
            remoteSurface.release()
            previewSurface.release()
            remoteTex.release()
            previewTex.release()
        }
    }

    @Test
    fun incomingDirectVideoCallDetectedAndAnsweredViaDefaultVideoOffer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val opSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        opSocket.soTimeout = 10_000
        val opAddr = "127.0.0.1:${opSocket.localPort}"

        val regLatch = CountDownLatch(1)
        val incomingLatch = CountDownLatch(1)
        val activeLatch = CountDownLatch(1)
        val videoLatch = CountDownLatch(1)
        val callRef = AtomicReference<SipCall?>(null)

        val remoteTex = SurfaceTexture(55).apply { setDefaultBufferSize(640, 480) }
        val previewTex = SurfaceTexture(56).apply { setDefaultBufferSize(640, 480) }
        val remoteSurface = Surface(remoteTex)
        val previewSurface = Surface(previewTex)

        val account = Account(
            id = 401L,
            label = "JioFiberDirectVideoIn",
            username = "callee_direct_vid",
            domain = opAddr,
            server = opAddr,
            transport = Transport.UDP,
            enabled = true,
        )

        lateinit var session: PjsipAccountSession
        session = PjsipAccountSession(
            context = ctx,
            initial = account,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { state, _, _ -> if (state == RegState.REGISTERED) regLatch.countDown() },
            onIncoming = { incoming ->
                callRef.set(incoming)
                incomingLatch.countDown()
            },
            onCallUpdate = { c ->
                if (c.answered && c.state == CallState.ACTIVE) activeLatch.countDown()
                if (c.videoActive && c.videoSending && c.videoReceiving) videoLatch.countDown()
            },
            onCredentialRefreshRequested = null,
        )

        var regTargetAddr: InetAddress = InetAddress.getByName("127.0.0.1")
        var regTargetPort = 0
        try {
            session.start()
            val reg = opSocket.recvSipPacket("REGISTER") { it.isRequest("REGISTER") }
            regTargetAddr = reg.fromAddr
            regTargetPort = reg.fromPort
            opSocket.sendReply(reg, "200 OK", "Expires: 300\r\n", "")
            assertTrue("Account must register cleanly", regLatch.await(10, TimeUnit.SECONDS))

            val largeInviteSdp = buildJioLargeVideoSdp(version = 1, videoPort = 49036, dir = "sendrecv")
            assertTrue("Incoming video SDP must exceed 1024 bytes", largeInviteSdp.length > 1024)
            val callId = "direct-video-in-jio@127.0.0.1"
            val contactLine = reg.header("Contact").substringAfter('<').substringBefore('>')
            val branch = "z9hG4bK-dirvid-1"
            val inviteMsg = "INVITE $contactLine SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP $opAddr;branch=$branch;rport\r\n" +
                "From: <sip:+919259518300@127.0.0.1>;tag=opinv1\r\n" +
                "To: <sip:callee_direct_vid@127.0.0.1>\r\n" +
                "Contact: <sip:op@$opAddr>\r\n" +
                "Call-ID: $callId\r\n" +
                "CSeq: 1 INVITE\r\n" +
                "Content-Type: application/sdp\r\n" +
                "Content-Length: ${largeInviteSdp.toByteArray(Charsets.UTF_8).size}\r\n\r\n$largeInviteSdp"
            opSocket.sendRaw(regTargetAddr, regTargetPort, inviteMsg)

            opSocket.recvSipPacket("180 Ringing") { it.isResponse(180, "INVITE") }
            assertTrue("onIncoming must fire for direct incoming video INVITE", incomingLatch.await(10, TimeUnit.SECONDS))
            val incoming = callRef.get()!!
            assertTrue("videoOfferedByPeer must be true for incoming video INVITE", incoming.videoOfferedByPeer)
            assertTrue("videoLinePresent must be true for incoming video INVITE", incoming.videoLinePresent)

            // Simulate default SipEngine.answer(): answers with video when videoOfferedByPeer is true.
            incoming.wantVideo = incoming.videoOfferedByPeer
            incoming.cameraOn = incoming.videoOfferedByPeer
            session.answer(incoming)

            val ok = opSocket.recvSipPacket("200 OK for direct video INVITE") { it.isResponse(200, "INVITE") }
            assertTrue(
                "200 OK must accept incoming direct video with active m=video port, got: ${ok.body}",
                Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(ok.body),
            )
            val ack = "ACK $contactLine SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP $opAddr;branch=z9hG4bK-dirvid-ack;rport\r\n" +
                "From: <sip:+919259518300@127.0.0.1>;tag=opinv1\r\n" +
                "To: ${ok.header("To")}\r\n" +
                "Call-ID: $callId\r\n" +
                "CSeq: 1 ACK\r\n" +
                "Content-Length: 0\r\n\r\n"
            opSocket.sendRaw(regTargetAddr, regTargetPort, ack)

            assertTrue("Call must reach ACTIVE", activeLatch.await(10, TimeUnit.SECONDS))
            assertTrue("Video must start sending and receiving", videoLatch.await(15, TimeUnit.SECONDS))
            incoming.videoTarget?.setRemoteSurface(remoteSurface)
            incoming.videoTarget?.setPreviewSurface(previewSurface)
            assertTrue("videoActive must be true", incoming.videoActive)
            assertTrue("cameraOn must be true", incoming.cameraOn)
        } finally {
            callRef.get()?.let { runCatching { session.hangup(it) } }
            Thread.sleep(600L)
            runCatching { session.stop(unregister = false) }
            runCatching { opSocket.close() }
            remoteSurface.release()
            previewSurface.release()
            remoteTex.release()
            previewTex.release()
        }
    }

    @Test
    fun jioOperatorEarlyUpdateVideoDropRestoresAfter200Ok() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val opSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 10_000
        }
        val opPort = opSocket.localPort
        val opAddr = "127.0.0.1:$opPort"

        val activeLatch = CountDownLatch(1)
        val restoredVideoLatch = CountDownLatch(1)

        val acct = Account(
            id = 205L,
            label = "JioEarlyDropOp",
            username = "+911234567895",
            domain = opAddr,
            transport = Transport.UDP,
            enabled = true,
        )

        val session = PjsipAccountSession(
            context = ctx,
            initial = acct,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { _, _, _ -> },
            onIncoming = {},
            onCallUpdate = { c ->
                if (c.state == CallState.ACTIVE) activeLatch.countDown()
                if (c.state == CallState.ACTIVE && c.videoActive && c.videoSending && c.videoReceiving && c.cameraOn) {
                    restoredVideoLatch.countDown()
                }
            },
            onCredentialRefreshRequested = null,
        )

        var call: SipCall? = null
        try {
            session.start()
            Thread.sleep(300L)
            call = session.dial("+919900000099", video = true)
            assertNotNull("Expected dial() to create SipCall", call)

            val invite = opSocket.recvSipPacket("INVITE") { it.isRequest("INVITE") }
            assertTrue("INVITE must offer m=video", Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(invite.body))
            opSocket.sendReply(invite, "100 Trying", "", "")
            opSocket.sendReplyWithContact(
                invite,
                "183 Session Progress",
                "<sip:+919900000099@$opAddr>;video",
                "Require: 100rel\r\nRSeq: 1\r\n",
                buildOperatorSdp(1, 49036, "sendrecv"),
            )
            val prack = opSocket.recvSipPacket("PRACK") { it.isRequest("PRACK") }
            opSocket.sendReply(prack, "200 OK", "", "")

            // Jio 180 Ringing then UPDATE dropping early media video (m=video 0) with ;video in Contact
            opSocket.sendReply(invite, "180 Ringing", "", "")
            val from = invite.header("From")
            val to = "${invite.header("To")};tag=op1"
            val contact = invite.header("Contact").substringAfter('<').substringBefore('>')
            val callId = invite.header("Call-ID")
            val dropVideoSdp = buildOperatorSdp(2, 0, "sendrecv")
            val updateReq = "UPDATE $contact SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP $opAddr;branch=z9hG4bK-op-upd3;rport\r\n" +
                "Max-Forwards: 70\r\n" +
                "From: $to\r\nTo: $from\r\nCall-ID: $callId\r\n" +
                "CSeq: 3 UPDATE\r\n" +
                "Contact: <sip:+919900000099@$opAddr>;video\r\n" +
                "Content-Type: application/sdp\r\n" +
                "Content-Length: ${dropVideoSdp.toByteArray().size}\r\n\r\n$dropVideoSdp"
            opSocket.sendRaw(invite.fromAddr, invite.fromPort, updateReq)
            opSocket.recvSipPacket("200 UPDATE") { it.isResponse(200, "UPDATE") }

            // Direct video intent must stay alive through 180/UPDATE before 200 OK arrives
            assertTrue("wantVideo must survive early UPDATE drop", call!!.wantVideo)
            assertTrue("videoLinePresent must stay true while ringing", call.videoLinePresent)

            // Final 200 OK without SDP body (SDP was settled by UPDATE) and Contact still has ;video
            opSocket.sendReplyWithContact(
                invite,
                "200 OK",
                "<sip:+919900000099@$opAddr>;video",
                "",
                "",
            )
            opSocket.recvSipPacket("ACK") { it.isRequest("ACK") }
            assertTrue("Call must reach ACTIVE", activeLatch.await(10, TimeUnit.SECONDS))

            // PjsipBackend must automatically re-INVITE to restore m=video non-zero after 200 OK
            val recoveryReinvite = opSocket.recvSipPacket("recovery re-INVITE") {
                it.isRequest("INVITE") &&
                    it.header("Call-ID") == callId &&
                    it.header("CSeq") != invite.header("CSeq")
            }
            assertTrue(
                "Recovery re-INVITE must re-enable m=video port > 0: ${recoveryReinvite.body}",
                Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(recoveryReinvite.body),
            )
            opSocket.sendReplyWithContact(
                recoveryReinvite,
                "200 OK",
                "<sip:+919900000099@$opAddr>;video",
                "",
                buildOperatorSdp(3, 49036, "sendrecv"),
            )
            opSocket.recvSipPacket("recovery ACK") {
                it.isRequest("ACK") && it.header("CSeq").startsWith(recoveryReinvite.header("CSeq").substringBefore(' '))
            }

            assertTrue("Direct outgoing video must restore active tx+rx after 200 OK", restoredVideoLatch.await(15, TimeUnit.SECONDS))
            assertTrue("videoActive must be true", call.videoActive)
            assertTrue("cameraOn must be true", call.cameraOn)
            assertTrue("wantVideo must be true", call.wantVideo)
        } finally {
            call?.let { runCatching { session.hangup(it) } }
            Thread.sleep(800L)
            runCatching { session.stop(unregister = false) }
            runCatching { opSocket.close() }
        }
    }

    private fun buildOperatorSdp(version: Int, videoPort: Int, dir: String = "sendrecv"): String {
        val video = if (videoPort >= 0) {
            "m=video $videoPort RTP/AVP 97\r\n" +
                "a=rtpmap:97 H264/90000\r\n" +
                "a=fmtp:97 profile-level-id=42e01e; packetization-mode=1\r\n" +
                "a=$dir\r\n"
        } else ""
        return "v=0\r\n" +
            "o=IBCF 1929502446 $version IN IP4 127.0.0.1\r\n" +
            "s=-\r\n" +
            "c=IN IP4 127.0.0.1\r\n" +
            "t=0 0\r\n" +
            "m=audio 49032 RTP/AVP 96 120\r\n" +
            "a=rtpmap:96 AMR/8000\r\n" +
            "a=fmtp:96 octet-align=1;mode-set=0,1,2,3,4,5,6,7\r\n" +
            "a=rtpmap:120 telephone-event/8000\r\n" +
            "a=fmtp:120 0-16\r\n" +
            "a=sendrecv\r\n" +
            video
    }

    private fun DatagramSocket.recvSipPacket(what: String, predicate: (SipMessageText) -> Boolean): SipMessageText {
        val buf = ByteArray(65535)
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val raw = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
            val msg = SipMessageText.parse(raw, pkt.address, pkt.port)
            if (msg.isRequest("PRACK") && !what.contains("PRACK")) {
                sendReply(msg, "200 OK", "", "")
                continue
            }
            if (predicate(msg)) return msg
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private fun buildJioLargeVideoSdp(version: Int, videoPort: Int, dir: String = "sendrecv"): String =
        "v=0\r\n" +
            "o=IBCF 1929502446 $version IN IP4 127.0.0.1\r\n" +
            "s=-\r\n" +
            "c=IN IP4 127.0.0.1\r\n" +
            "t=0 0\r\n" +
            "m=audio 49032 RTP/AVP 96 120\r\n" +
            "b=AS:40\r\n" +
            "a=rtpmap:96 AMR/8000\r\n" +
            "a=fmtp:96 octet-align=1;mode-set=0,1,2,3,4,5,6,7\r\n" +
            "a=rtpmap:120 telephone-event/8000\r\n" +
            "a=fmtp:120 0-16\r\n" +
            "a=sendrecv\r\n" +
            "m=video $videoPort RTP/AVP 118 119 116 117\r\n" +
            "c=IN IP4 127.0.0.1\r\n" +
            "b=AS:384\r\n" +
            "b=RS:801\r\n" +
            "b=RR:2401\r\n" +
            "a=rtpmap:118 H264/90000\r\n" +
            "a=fmtp:118 profile-level-id=42800C;packetization-mode=1;sprop-parameter-sets=Z0KADNoPCmQ=,aM4G4g==;level-asymmetry-allowed=1\r\n" +
            "a=rtpmap:119 H264/90000\r\n" +
            "a=fmtp:119 profile-level-id=42800C;packetization-mode=0;sprop-parameter-sets=Z0KADNoPCmQ=,aM4G4g==;level-asymmetry-allowed=1\r\n" +
            "a=rtpmap:116 H264/90000\r\n" +
            "a=fmtp:116 profile-level-id=428016;packetization-mode=1;sprop-parameter-sets=Z0KAFukDwKMg,aM4G4g==;level-asymmetry-allowed=1\r\n" +
            "a=rtpmap:117 H264/90000\r\n" +
            "a=fmtp:117 profile-level-id=428016;packetization-mode=0;sprop-parameter-sets=Z0KAFukDwKMg,aM4G4g==;level-asymmetry-allowed=1\r\n" +
            "a=$dir\r\n" +
            "a=acap:1 rtcp-fb:* trr-int 2000\r\n" +
            "a=acap:2 rtcp-fb:* nack\r\n" +
            "a=acap:3 rtcp-fb:* nack pli\r\n" +
            "a=acap:4 rtcp-fb:* ccm fir\r\n" +
            "a=acap:5 rtcp-fb:* ccm tmmbr\r\n" +
            "a=tcap:1 RTP/AVPF\r\n" +
            "a=imageattr:118 send [x=240,y=320] recv [x=240,y=320]\r\n" +
            "a=imageattr:116 send [x=480,y=640] recv [x=480,y=640]\r\n" +
            "a=framerate:15\r\n" +
            "a=extmap:7 urn:3gpp:video-orientation\r\n" +
            "a=pcfg:1 t=1 a=1,2,3,4,5\r\n"

    private fun DatagramSocket.sendOperatorReinvite(
        invite: SipMessageText,
        opAddr: String,
        to: String,
        from: String,
        contact: String,
        callId: String,
        cseq: Int,
        videoPort: Int,
        dir: String,
    ): SipMessageText = sendOperatorReinviteWithBody(
        invite, opAddr, to, from, contact, callId, cseq, buildOperatorSdp(cseq, videoPort, dir),
    )

    private fun DatagramSocket.sendOperatorReinviteWithBody(
        invite: SipMessageText,
        opAddr: String,
        to: String,
        from: String,
        contact: String,
        callId: String,
        cseq: Int,
        offer: String,
    ): SipMessageText {
        val req = "INVITE $contact SIP/2.0\r\n" +
            "Via: SIP/2.0/UDP $opAddr;branch=z9hG4bK-op-reinv$cseq;rport\r\n" +
            "Max-Forwards: 70\r\n" +
            "From: $to\r\nTo: $from\r\nCall-ID: $callId\r\n" +
            "CSeq: $cseq INVITE\r\n" +
            "Contact: <sip:op@$opAddr>\r\n" +
            "Content-Type: application/sdp\r\n" +
            "Content-Length: ${offer.toByteArray().size}\r\n\r\n$offer"
        sendRaw(invite.fromAddr, invite.fromPort, req)
        val ok = recvSipPacket("200 re-INVITE $cseq") {
            it.isResponse(200, "INVITE") && it.header("CSeq").startsWith("$cseq ")
        }
        val ack = "ACK $contact SIP/2.0\r\n" +
            "Via: SIP/2.0/UDP $opAddr;branch=z9hG4bK-op-ack$cseq;rport\r\n" +
            "Max-Forwards: 70\r\n" +
            "From: $to\r\nTo: ${ok.header("To")}\r\nCall-ID: $callId\r\n" +
            "CSeq: $cseq ACK\r\n" +
            "Content-Length: 0\r\n\r\n"
        sendRaw(invite.fromAddr, invite.fromPort, ack)
        return ok
    }

    private data class CallSnapshotInfo(
        val state: CallState,
        val answered: Boolean,
        val videoActive: Boolean,
        val videoSending: Boolean,
        val videoReceiving: Boolean,
        val cameraOn: Boolean,
    )

    private class SipMessageText(
        val raw: String,
        val firstLine: String,
        val headers: List<Pair<String, String>>,
        val body: String,
        val fromAddr: InetAddress,
        val fromPort: Int,
    ) {
        fun header(name: String): String =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second.orEmpty()

        fun isRequest(method: String): Boolean = firstLine.startsWith("$method ")
        fun isResponse(code: Int, method: String): Boolean =
            firstLine.startsWith("SIP/2.0 $code ") && header("CSeq").endsWith(method)

        companion object {
            fun parse(raw: String, addr: InetAddress, port: Int): SipMessageText {
                val idx = raw.indexOf("\r\n\r\n")
                val head = if (idx >= 0) raw.substring(0, idx) else raw
                val body = if (idx >= 0) raw.substring(idx + 4) else ""
                val lines = head.split("\r\n", "\n")
                val first = lines.firstOrNull().orEmpty()
                val hdrs = lines.drop(1).mapNotNull { l ->
                    val c = l.indexOf(':')
                    if (c > 0) l.substring(0, c).trim() to l.substring(c + 1).trim() else null
                }
                return SipMessageText(raw, first, hdrs, body, addr, port)
            }
        }
    }

    private fun DatagramSocket.sendRaw(addr: InetAddress, port: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        send(DatagramPacket(bytes, bytes.size, addr, port))
    }

    private fun DatagramSocket.sendReply(req: SipMessageText, status: String, extra: String, sdp: String) =
        sendReplyWithContact(req, status, "<sip:op@127.0.0.1:$localPort>", extra, sdp)

    private fun DatagramSocket.sendReplyWithContact(
        req: SipMessageText,
        status: String,
        contact: String,
        extra: String,
        sdp: String,
    ) {
        val rawTo = req.header("To")
        val to = if (rawTo.contains("tag=")) rawTo else "$rawTo;tag=op1"
        val ct = if (sdp.isEmpty()) "" else "Content-Type: application/sdp\r\n"
        val msg = "SIP/2.0 $status\r\n" +
            "Via: ${req.header("Via")}\r\n" +
            "From: ${req.header("From")}\r\n" +
            "To: $to\r\n" +
            "Call-ID: ${req.header("Call-ID")}\r\n" +
            "CSeq: ${req.header("CSeq")}\r\n" +
            "Contact: $contact\r\n" +
            "$extra$ct" +
            "Content-Length: ${sdp.toByteArray().size}\r\n\r\n$sdp"
        sendRaw(req.fromAddr, req.fromPort, msg)
    }
}
