package com.pp.jiocall.sip

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.App
import com.pp.jiocall.data.Transport
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.CallVidSetStreamParam
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.VideoPreview
import org.pjsip.pjsua2.VideoPreviewOpParam
import org.pjsip.pjsua2.VideoWindow
import org.pjsip.pjsua2.VideoWindowHandle
import org.pjsip.pjsua2.WindowHandle
import org.pjsip.pjsua2.pjmedia_dir
import org.pjsip.pjsua2.pjmedia_srtp_use
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsip_status_code
import org.pjsip.pjsua2.pjsua_call_media_status
import org.pjsip.pjsua2.pjsua_call_vid_strm_op
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.pjsip.pjsua2.Account as PjAccount

/**
 * Self-contained 127.0.0.1 native PJSIP video + AMR audio loopback test.
 * Verifies OpenH264 negotiation, Camera2/Colorbar capture, OpenGL ES2 surface
 * attach, STOP/START_TRANSMIT, and AMR audio without dialing any phone number.
 */
@RunWith(AndroidJUnit4::class)
class PjsipVideoLoopbackInstrumentedTest {

    private companion object {
        const val TAG = "PjsipLoopbackTest"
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
    fun localLoopbackVideoAndAmrNbMediaWorksWithoutExternalCall() {
        runLoopbackWithAudioCodecs(
            preferredCodecs = listOf("AMR"),
            expectedAudioCodec = "AMR",
        )
    }

    @Test
    fun localLoopbackVideoAndAmrWbMediaWorksWithoutExternalCall() {
        runLoopbackWithAudioCodecs(
            preferredCodecs = listOf("AMR-WB"),
            expectedAudioCodec = "AMR-WB",
        )
    }

    @Test
    fun peerDowngradingVideoToAudioOnlyKeepsAudioCallAlive() {
        runLoopbackWithAudioCodecs(
            preferredCodecs = listOf("AMR", "PCMA"),
            expectedAudioCodec = "AMR",
            downgradeToAudioOnlyAfterVideo = true,
        )
    }

    private fun runLoopbackWithAudioCodecs(
        preferredCodecs: List<String>,
        expectedAudioCodec: String,
        downgradeToAudioOnlyAfterVideo: Boolean = false,
    ) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.CAMERA)
        inst.uiAutomation.grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        PjsipRuntime.ensureInitialized(preferredCodecs, ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val udpId = PjsipRuntime.transportIdFor(Transport.UDP)
        assertTrue("UDP transport should be created ($udpId)", udpId >= 0)
        val localHostPort = PjsipRuntime.withEndpoint { e ->
            val info = e.transportGetInfo(udpId).localName.orEmpty()
            val port = info.substringAfterLast(':', "0").toIntOrNull() ?: 0
            "127.0.0.1:$port"
        } ?: throw AssertionError("Could not read local UDP transport port")
        Log.i(TAG, "Loopback UDP endpoint=$localHostPort cap=${PjsipRuntime.defaultCaptureDevId} rend=${PjsipRuntime.defaultRenderDevId}")

        val videoDevsAndCodecs = PjsipRuntime.withEndpoint { e ->
            val vidCodecs = e.videoCodecEnum2().mapNotNull { "${it.codecId}:${it.priority}" }
            val devs = (0 until e.vidDevManager().devCount.toInt()).mapNotNull { idx ->
                runCatching {
                    val d = e.vidDevManager().getDevInfo(idx)
                    "${d.id}:${d.name}(${d.driver},dir=${d.dir})"
                }.getOrNull()
            }
            devs to vidCodecs
        } ?: (emptyList<String>() to emptyList<String>())
        Log.i(TAG, "Loopback devs=${videoDevsAndCodecs.first} vidCodecs=${videoDevsAndCodecs.second}")
        assertTrue(
            "H264 video codec must be registered with priority > 0: ${videoDevsAndCodecs.second}",
            videoDevsAndCodecs.second.any { it.contains("H264", ignoreCase = true) && !it.endsWith(":0") },
        )

        val remoteTex = SurfaceTexture(10).apply { setDefaultBufferSize(640, 480) }
        val previewTex = SurfaceTexture(11).apply { setDefaultBufferSize(640, 480) }
        val remoteSurface = Surface(remoteTex)
        val previewSurface = Surface(previewTex)

        val confirmedLatch = CountDownLatch(2)
        val videoActiveLatch = CountDownLatch(2)
        val disconnectedLatch = CountDownLatch(2)
        val aliceCallRef = AtomicReference<Call?>()
        val bobCallRef = AtomicReference<Call?>()
        val attachedWin = AtomicReference<VideoWindow?>()
        val attachedPrev = AtomicReference<VideoPreview?>()

        fun createLoopbackAccountConfig(user: String): AccountConfig = AccountConfig().apply {
            idUri = "sip:$user@$localHostPort"
            sipConfig.transportId = udpId
            mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
            videoConfig.autoShowIncoming = false
            videoConfig.autoTransmitOutgoing = true
            if (PjsipRuntime.defaultCaptureDevId >= 0) {
                videoConfig.defaultCaptureDevice = PjsipRuntime.defaultCaptureDevId
            }
            if (PjsipRuntime.defaultRenderDevId >= 0) {
                videoConfig.defaultRenderDevice = PjsipRuntime.defaultRenderDevId
            }
        }

        fun inspectAndAttach(call: Call, isAlice: Boolean) {
            val ci = runCatching { call.getInfo() }.getOrNull() ?: return
            for (i in 0 until ci.media.size) {
                val m = ci.media[i]
                if (m.type == pjmedia_type.PJMEDIA_TYPE_AUDIO &&
                    m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                ) {
                    runCatching {
                        val aud = call.getAudioMedia(i)
                        val adm = PjsipRuntime.withEndpoint { it.audDevManager() } ?: return@runCatching
                        adm.captureDevMedia?.startTransmit(aud)
                        aud.startTransmit(adm.playbackDevMedia)
                    }
                }
                if (m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                    m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                ) {
                    if (isAlice && attachedWin.get() == null && m.videoIncomingWindowId >= 0) {
                        runCatching {
                            val vw = VideoWindow(m.videoIncomingWindowId)
                            val wh = WindowHandle().apply { setWindow(remoteSurface) }
                            val wnd = VideoWindowHandle().apply { handle = wh }
                            vw.setWindow(wnd)
                            attachedWin.set(vw)
                        }.onFailure { Log.w(TAG, "VideoWindow attach failed: ${it.message}") }
                    }
                    if (isAlice && attachedPrev.get() == null && m.videoCapDev >= 0) {
                        runCatching {
                            val vp = VideoPreview(m.videoCapDev)
                            val wh = WindowHandle().apply { setWindow(previewSurface) }
                            val wnd = VideoWindowHandle().apply { handle = wh }
                            val prm = VideoPreviewOpParam().apply {
                                rendId = PjsipRuntime.defaultRenderDevId
                                show = true
                                window = wnd
                            }
                            vp.start(prm)
                            runCatching { vp.videoWindow.setWindow(wnd) }
                            attachedPrev.set(vp)
                        }.onFailure { Log.w(TAG, "VideoPreview start failed: ${it.message}") }
                    }
                    if ((m.dir and pjmedia_dir.PJMEDIA_DIR_ENCODING) != 0 &&
                        (m.dir and pjmedia_dir.PJMEDIA_DIR_DECODING) != 0
                    ) {
                        videoActiveLatch.countDown()
                    }
                }
            }
        }

        var aliceAcc: PjAccount? = null
        var bobAcc: PjAccount? = null
        try {
            PjsipRuntime.withEndpoint {
                bobAcc = object : PjAccount() {
                    override fun onIncomingCall(prm: OnIncomingCallParam?) {
                        val callId = prm?.callId ?: return
                        val call = object : Call(this, callId) {
                            override fun onCallState(p: OnCallStateParam?) {
                                val st = runCatching { getInfo().state }.getOrNull() ?: return
                                if (st == pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED) confirmedLatch.countDown()
                                if (st == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED) disconnectedLatch.countDown()
                            }

                            override fun onCallMediaState(p: OnCallMediaStateParam?) {
                                inspectAndAttach(this, isAlice = false)
                            }
                        }
                        bobCallRef.set(call)
                        val info = runCatching { call.getInfo() }.getOrNull()
                        Log.i(TAG, "Bob received local loopback call remVideo=${info?.remVideoCount}")
                        val ans = CallOpParam(true).apply {
                            opt.audioCount = 1L
                            opt.videoCount = 1L
                            opt.textCount = 0L
                            statusCode = pjsip_status_code.PJSIP_SC_OK
                        }
                        Thread({
                            PjsipRuntime.withEndpoint {
                                if (runCatching { call.id }.getOrDefault(-1) >= 0) {
                                    runCatching { call.answer(ans) }
                                        .onFailure { Log.e(TAG, "Bob answer failed: ${it.message}", it) }
                                }
                            }
                        }, "bob-loop-answer").start()
                    }
                }.apply { create(createLoopbackAccountConfig("bob_loop"), true) }

                aliceAcc = object : PjAccount() {}.apply {
                    create(createLoopbackAccountConfig("alice_loop"), true)
                }

                val aliceCall = object : Call(aliceAcc!!) {
                    override fun onCallState(prm: OnCallStateParam?) {
                        val st = runCatching { getInfo().state }.getOrNull() ?: return
                        if (st == pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED) confirmedLatch.countDown()
                        if (st == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED) disconnectedLatch.countDown()
                    }

                    override fun onCallRxOffer(prm: org.pjsip.pjsua2.OnCallRxOfferParam?) {
                        val offerSdp = prm?.offer?.wholeSdp.orEmpty()
                        val hasActiveVideo = Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(offerSdp)
                        Log.i(TAG, "Alice onCallRxOffer video=$hasActiveVideo sdp=\n$offerSdp")
                        prm?.opt?.let { opt ->
                            opt.audioCount = 1L
                            opt.videoCount = if (hasActiveVideo) 1L else 0L
                            opt.textCount = 0L
                        }
                    }

                    override fun onCallMediaState(prm: OnCallMediaStateParam?) {
                        inspectAndAttach(this, isAlice = true)
                    }
                }
                aliceCallRef.set(aliceCall)
                val dialParam = CallOpParam(true).apply {
                    opt.audioCount = 1L
                    opt.videoCount = 1L
                    opt.textCount = 0L
                }
                aliceCall.makeCall("sip:bob_loop@$localHostPort", dialParam)
            }

            assertTrue("Loopback call did not reach CONFIRMED", confirmedLatch.await(25, TimeUnit.SECONDS))
            assertTrue("Loopback video stream did not become ACTIVE", videoActiveLatch.await(25, TimeUnit.SECONDS))

            // Let AMR / AMR-WB + H264 RTP run across sustained intervals to catch async MediaCodec stalls.
            Thread.sleep(2_000L)
            val initialAudioStat = PjsipRuntime.withEndpoint {
                val c = aliceCallRef.get() ?: return@withEndpoint 0L to 0L
                val st = runCatching { c.getStreamStat(0L) }.getOrNull()
                (st?.rtcp?.rxStat?.pkt ?: 0L) to (st?.rtcp?.txStat?.pkt ?: 0L)
            } ?: (0L to 0L)
            Thread.sleep(4_000L)

            val prevSize = PjsipRuntime.withEndpoint {
                val sz = attachedPrev.get()?.videoWindow?.info?.size
                if (sz != null) sz.w to sz.h else null
            }

            val statsSummary = PjsipRuntime.withEndpoint {
                val c = aliceCallRef.get() ?: return@withEndpoint "no-call"
                val ci = c.getInfo()
                val sb = StringBuilder()
                for (i in 0 until ci.media.size) {
                    val m = ci.media[i]
                    if (m.status != pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE) continue
                    val si = runCatching { c.getStreamInfo(i.toLong()) }.getOrNull()
                    val st = runCatching { c.getStreamStat(i.toLong()) }.getOrNull()
                    sb.append("[idx=$i type=${m.type} codec=${si?.codecName} rx=${st?.rtcp?.rxStat?.pkt} tx=${st?.rtcp?.txStat?.pkt}] ")
                }
                // Exercise camera STOP_TRANSMIT + START_TRANSMIT without crashing.
                val vidIdx = (0 until ci.media.size).firstOrNull {
                    ci.media[it].type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                        ci.media[it].status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                } ?: -1
                if (vidIdx >= 0) {
                    c.vidSetStream(
                        pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_STOP_TRANSMIT,
                        CallVidSetStreamParam().apply { medIdx = vidIdx },
                    )
                    Thread.sleep(300L)
                    c.vidSetStream(
                        pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_START_TRANSMIT,
                        CallVidSetStreamParam().apply {
                            medIdx = vidIdx
                            if (PjsipRuntime.defaultCaptureDevId >= 0) capDev = PjsipRuntime.defaultCaptureDevId
                        },
                    )
                }
                sb.toString()
            }.orEmpty()
            val finalAudioStat = PjsipRuntime.withEndpoint {
                val c = aliceCallRef.get() ?: return@withEndpoint 0L to 0L
                val st = runCatching { c.getStreamStat(0L) }.getOrNull()
                (st?.rtcp?.rxStat?.pkt ?: 0L) to (st?.rtcp?.txStat?.pkt ?: 0L)
            } ?: (0L to 0L)

            Log.i(TAG, "Loopback stats ($expectedAudioCodec)=$statsSummary prevSize=$prevSize")
            assertTrue("Expected codec=$expectedAudioCodec in loopback stats: $statsSummary", statsSummary.contains("codec=$expectedAudioCodec"))
            assertTrue("Expected active video stream in loopback stats: $statsSummary", statsSummary.contains("type=${pjmedia_type.PJMEDIA_TYPE_VIDEO}"))
            assertTrue("Expected non-zero audio RTP RX/TX in loopback stats: $statsSummary", !statsSummary.contains("type=${pjmedia_type.PJMEDIA_TYPE_AUDIO} codec=$expectedAudioCodec rx=0 tx=0"))
            assertTrue(
                "Expected $expectedAudioCodec audio TX/RX to advance over 4s (before=$initialAudioStat after=$finalAudioStat)",
                finalAudioStat.first > initialAudioStat.first && finalAudioStat.second > initialAudioStat.second,
            )
            assertTrue("Expected non-zero video RTP TX/RX in loopback stats: $statsSummary", !statsSummary.contains("type=${pjmedia_type.PJMEDIA_TYPE_VIDEO} codec=H264 rx=0 tx=0"))
            if (prevSize != null) {
                assertTrue("Expected portrait preview window size (< 1.0 aspect), got $prevSize", prevSize.first < prevSize.second)
            }

            if (downgradeToAudioOnlyAfterVideo) {
                val preAudioRx = PjsipRuntime.withEndpoint {
                    aliceCallRef.get()?.getStreamStat(0L)?.rtcp?.rxStat?.pkt ?: 0L
                } ?: 0L
                // Peer removes video and switches call back to audio-only.
                PjsipRuntime.withEndpoint {
                    val b = bobCallRef.get() ?: return@withEndpoint
                    val bInfo = b.getInfo()
                    val bVidIdx = (0 until bInfo.media.size).firstOrNull {
                        bInfo.media[it].type == pjmedia_type.PJMEDIA_TYPE_VIDEO
                    } ?: -1
                    if (bVidIdx >= 0) {
                        b.vidSetStream(
                            pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_REMOVE,
                            CallVidSetStreamParam().apply { medIdx = bVidIdx },
                        )
                    }
                }
                Thread.sleep(1_000L)
                // Also simulate PjsipVideoController detaching surfaces when UI switches back to audio screen.
                PjsipRuntime.withEndpoint {
                    attachedWin.getAndSet(null)?.let { vw ->
                        val wh = WindowHandle().apply { setWindow(null) }
                        val wnd = VideoWindowHandle().apply { handle = wh }
                        runCatching { vw.setWindow(wnd) }
                        runCatching { vw.delete() }
                    }
                    attachedPrev.getAndSet(null)?.let { vp ->
                        val wh = WindowHandle().apply { setWindow(null) }
                        val wnd = VideoWindowHandle().apply { handle = wh }
                        runCatching { vp.videoWindow.setWindow(wnd) }
                        runCatching { vp.stop() }
                        runCatching { vp.delete() }
                    }
                }
                // Also verify peer reinvite(videoCount=0) after video removal does not drop the call.
                PjsipRuntime.withEndpoint {
                    val b = bobCallRef.get() ?: return@withEndpoint
                    b.reinvite(
                        CallOpParam(true).apply {
                            opt.audioCount = 1L
                            opt.videoCount = 0L
                            opt.textCount = 0L
                        },
                    )
                }
                Thread.sleep(2_000L)
                val post = PjsipRuntime.withEndpoint {
                    val a = aliceCallRef.get() ?: return@withEndpoint Triple(-1, -1, 0L)
                    val ci = a.getInfo()
                    val activeVids = (0 until ci.media.size).count {
                        ci.media[it].type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                            ci.media[it].status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                    }
                    val postRx = runCatching { a.getStreamStat(0L).rtcp.rxStat.pkt }.getOrDefault(0L)
                    Triple(ci.state, activeVids, postRx)
                } ?: Triple(-1, -1, 0L)
                Log.i(TAG, "After audio-only downgrade: state=${post.first} activeVids=${post.second} preAudioRx=$preAudioRx postAudioRx=${post.third}")
                assertTrue("Call must stay CONFIRMED after peer downgrades to audio-only, got state=${post.first}", post.first == pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED)
                assertTrue("Video should be inactive after downgrade, got activeVids=${post.second}", post.second == 0)
                assertTrue("Audio RTP should keep flowing after downgrade ($preAudioRx -> ${post.third})", post.third > preAudioRx)
            }
        } finally {
            PjsipRuntime.withEndpoint {
                attachedWin.getAndSet(null)?.let { vw ->
                    val wh = WindowHandle().apply { setWindow(null) }
                    val wnd = VideoWindowHandle().apply { handle = wh }
                    runCatching { vw.setWindow(wnd) }
                    runCatching { vw.delete() }
                }
                attachedPrev.getAndSet(null)?.let { vp ->
                    val wh = WindowHandle().apply { setWindow(null) }
                    val wnd = VideoWindowHandle().apply { handle = wh }
                    runCatching { vp.videoWindow.setWindow(wnd) }
                    runCatching { vp.stop() }
                    runCatching { vp.delete() }
                }
                aliceCallRef.get()?.let { c ->
                    if (runCatching { c.id }.getOrDefault(-1) >= 0) {
                        runCatching { c.hangup(CallOpParam(true)) }
                    }
                }
                bobCallRef.get()?.let { c ->
                    if (runCatching { c.id }.getOrDefault(-1) >= 0) {
                        runCatching { c.hangup(CallOpParam(true)) }
                    }
                }
            }
            disconnectedLatch.await(5, TimeUnit.SECONDS)
            PjsipRuntime.withEndpoint {
                aliceCallRef.getAndSet(null)?.let { runCatching { it.delete() } }
                bobCallRef.getAndSet(null)?.let { runCatching { it.delete() } }
                aliceAcc?.let { runCatching { it.delete() } }
                bobAcc?.let { runCatching { it.delete() } }
            }
            remoteSurface.release()
            previewSurface.release()
            remoteTex.release()
            previewTex.release()
            PjsipRuntime.ensureInitialized(listOf("AMR-WB", "AMR", "PCMA", "PCMU"), ctx)
        }
    }
}
