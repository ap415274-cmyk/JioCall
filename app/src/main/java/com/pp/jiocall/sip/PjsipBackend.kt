package com.pp.jiocall.sip

import android.content.Context
import android.util.Log
import android.view.Surface
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.IpVersion
import com.pp.jiocall.data.PhoneUtils
import com.pp.jiocall.data.SrtpMode
import com.pp.jiocall.data.Transport
import com.pp.jiocall.data.splitHostPort
import com.pp.jiocall.jio.JioClient
import com.pp.jiocall.jio.JioRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.AudioMediaRecorder
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallInfo
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.CallVidSetStreamParam
import org.pjsip.pjsua2.CodecFmtp
import org.pjsip.pjsua2.CodecFmtpVector
import org.pjsip.pjsua2.Endpoint
import org.pjsip.pjsua2.EpConfig
import org.pjsip.pjsua2.IpChangeParam
import org.pjsip.pjsua2.LogEntry
import org.pjsip.pjsua2.LogWriter
import org.pjsip.pjsua2.MediaSize
import org.pjsip.pjsua2.OnCallMediaEventParam
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallRxOfferParam
import org.pjsip.pjsua2.OnCallRxReinviteParam
import org.pjsip.pjsua2.OnCallSdpCreatedParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnCallTsxStateParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.OnTransportStateParam
import org.pjsip.pjsua2.pjsip_transport_state
import org.pjsip.pjsua2.pjsip_tsx_state_e
import org.pjsip.pjsua2.IntVector
import org.pjsip.pjsua2.SipHeader
import org.pjsip.pjsua2.SipHeaderVector
import org.pjsip.pjsua2.SipTxOption
import org.pjsip.pjsua2.SrtpOpt
import org.pjsip.pjsua2.StringVector
import org.pjsip.pjsua2.TransportConfig
import org.pjsip.pjsua2.pjmedia_srtp_keying_method
import org.pjsip.pjsua2.pjsua_ipv6_use
import org.pjsip.pjsua2.VideoPreview
import org.pjsip.pjsua2.VideoPreviewOpParam
import org.pjsip.pjsua2.VideoWindow
import org.pjsip.pjsua2.VideoWindowHandle
import org.pjsip.pjsua2.WindowHandle
import org.pjsip.pjsua2.pjmedia_dir
import org.pjsip.pjsua2.pjmedia_event_type
import org.pjsip.pjsua2.pjmedia_orient
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjmedia_vid_stream_rc_method
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsip_status_code
import org.pjsip.pjsua2.pjsip_transport_type_e
import org.pjsip.pjsua2.pjsua_100rel_use
import org.pjsip.pjsua2.pjsua_call_flag
import org.pjsip.pjsua2.pjsua_call_media_status
import org.pjsip.pjsua2.pjsua_call_vid_strm_op
import org.pjsip.pjsua2.pjsua_sip_timer_use
import org.pjsip.pjsua2.pjsua_vid_req_keyframe_method
import java.io.File
import org.pjsip.pjsua2.pjmedia_srtp_use
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.pjsip.pjsua2.Account as PjAccount

/**
 * Process-wide PJSIP (`libpjsua2.so`) runtime singleton compiled with OpenCORE AMR-NB/WB,
 * OpenSSL TLS, and OpenSL ES audio. Automatically disabled in pure JVM unit tests where `.so`
 * native libraries are unavailable.
 */
internal object PjsipRuntime {
    private const val TAG = "PjsipRuntime"
    // Voice boost on the call's conference bridge slot for both directions:
    // remote voice we hear (port -> bridge) and our outgoing voice (bridge -> port).
    internal const val VOICE_GAIN_EARPIECE = 1.5f
    internal const val VOICE_GAIN_SPEAKER = 1.8f

    /**
     * True: `jniLibs/libpjsua2.so` is the jf-landline build, whose pjmedia is
     * compiled without assertions. The earlier library aborted the process in
     * the OpenCORE AMR-NB decoder (`basic_op.c` `div_s()` "Division Error");
     * this one carries a full 198 call on AMR at 0% loss. Jio's trunks accept
     * AMR only (G.711 offers are answered 488), so pjsua2 is the call engine for
     * these accounts now, exactly like RusTone.
     *
     * Keep AMR-WB off the offer list if the library is ever replaced with one
     * that lacks the MediaCodec AMR-WB path (PJMEDIA_HAS_AND_MEDIA_AMRNB=0),
     * because and_aud_mediacodec.cpp then never allocates codec_setting.
     */
    private const val NATIVE_AMR_USABLE = true
    private val lock = Any()
    private val loadAttempted = AtomicBoolean(false)
    @Volatile private var librariesLoaded = false
    @Volatile private var initialized = false
    /** True when Settings has STUN servers, so the SDP public address is not forced. */
    @Volatile var stunConfigured: Boolean = false
        private set
    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var logWriter: LogWriter? = null

    private var tlsTransportId: Int = -1
    private var tcpTransportId: Int = -1
    private var udpTransportId: Int = -1
    @Volatile var defaultCaptureDevId: Int = -1
        private set
    @Volatile var defaultRenderDevId: Int = -2
        private set
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var lastIpChangeMs: Long = 0L

    /**
     * When pjsua last reported a transport going away, and which transport it
     * was. A call whose transport is gone can never receive the peer's BYE, so
     * the dialog would stay CONFIRMED forever; the call watchdog uses this to
     * end such calls instead of leaving a silent "connected" call on screen.
     */
    @Volatile var transportDownSinceMs: Long = 0L
        private set
    @Volatile var transportDownType: String = ""
        private set

    /** Last drop, kept after a reconnect: evidence a call's transport flapped. */
    @Volatile var lastTransportDropAtMs: Long = 0L
        private set
    @Volatile var lastTransportDropType: String = ""
        private set
    @Volatile private var amrWbWarningPending: Boolean = true

    private val sipMsgBufferLock = Any()
    private val sipMsgBuffer = StringBuilder()
    private var collectingSipMsg = false
    private var sipMsgDir = SipDirection.TX
    private var sipMsgRemote = ""
    private var sipMsgTransport = "TLS"

    fun isAvailable(): Boolean {
        if (librariesLoaded) return true
        if (loadAttempted.compareAndSet(false, true)) {
            librariesLoaded = try {
                System.loadLibrary("c++_shared")
                System.loadLibrary("pjsua2")
                true
            } catch (_: Throwable) {
                false
            }
        }
        return librariesLoaded
    }

    fun ensureInitialized(
        preferredCodecs: List<String>,
        context: Context? = null,
        userAgent: String = "JUICEJFV-1.3.32",
        stunServers: List<String> = emptyList(),
    ): Endpoint? = synchronized(lock) {
        if (!isAvailable()) return@synchronized null
        endpoint?.let { ep ->
            if (initialized) {
                ensureThreadRegisteredLocked(ep)
                runCatching { configureCodecsLocked(ep, preferredCodecs) }
                return@synchronized ep
            }
        }

        return@synchronized runCatching {
            val ep = object : Endpoint() {
                override fun onTransportState(prm: OnTransportStateParam?) {
                    val state = prm?.state ?: return
                    val type = prm.type.orEmpty()
                    when (state) {
                        pjsip_transport_state.PJSIP_TP_STATE_DISCONNECTED,
                        pjsip_transport_state.PJSIP_TP_STATE_SHUTDOWN,
                        -> {
                            val now = System.currentTimeMillis()
                            transportDownType = type
                            transportDownSinceMs = now
                            lastTransportDropType = type
                            lastTransportDropAtMs = now
                            Log.w(TAG, "transport down ($type); armed call watchdog")
                        }
                        pjsip_transport_state.PJSIP_TP_STATE_CONNECTED -> {
                            if (transportDownSinceMs != 0L) {
                                Log.i(TAG, "transport back ($type); watchdog disarmed")
                            }
                            transportDownType = type
                            transportDownSinceMs = 0L
                        }
                    }
                }
            }
            ep.libCreate()

            val epConfig = EpConfig()
            epConfig.logConfig.level = 5L
            epConfig.logConfig.consoleLevel = 5L
            val writer = object : LogWriter() {
                override fun write(entry: LogEntry?) {
                    val msg = entry?.msg ?: return
                    captureWireSipLog(msg)
                    for (line in msg.lineSequence()) {
                        val trimmed = line.trimEnd()
                        if (trimmed.isNotEmpty() && !trimmed.trim().startsWith("--")) {
                            Log.d("PjsipLog", trimmed)
                        }
                    }
                }
            }
            logWriter = writer
            epConfig.logConfig.writer = writer
            epConfig.uaConfig.userAgent = userAgent.trim().ifEmpty { "JUICEJFV-1.3.32" }
            if (stunServers.isNotEmpty()) {
                runCatching {
                    val servers = StringVector()
                    stunServers.take(8).forEach { servers.add(it) }
                    epConfig.uaConfig.stunServer = servers
                    stunConfigured = true
                }.onFailure { Log.w(TAG, "cannot set STUN servers: ${it.message}") }
            }

            epConfig.medConfig.apply {
                sndAutoCloseTime = 5
                // Use Android HAL hardware AEC via VOICE_COMMUNICATION + MODE_IN_COMMUNICATION;
                // PJSIP's software EC adds a WSOLA delay buffer on android_jni_dev that causes
                // continuous sample reductions and underflows between independent JNI threads.
                ecTailLen = 0L
                ecOptions = 0L
                clockRate = 16_000L
                sndClockRate = 16_000L
                channelCount = 1L
                noVad = true
                sndUseSwClock = false
                sndPlayLatency = 100L
                sndRecLatency = 100L
                // Match RusTone / PJSIP adaptive jitter buffer defaults (prefetch=0): forcing a
                // positive prefetch floor (e.g. jbMinPre=20..40, jbMaxPre=60..160) traps RX in
                // JB_STATE_BUFFERING PLC lockouts after DTX pauses or minor bursts.
                jbInit = -1
                jbMinPre = -1
                jbMaxPre = -1
                jbMax = 400
            }

            context?.let { ctx ->
                runCatching {
                    val cm = ctx.getSystemService(android.hardware.camera2.CameraManager::class.java)
                    if (cm != null) {
                        org.pjsip.PjCameraInfo2.SetCameraManager(cm)
                    }
                }
            }

            ep.libInit(epConfig)

            // TLS does not check the server certificate: Jio routers and many SIP
            // servers use self-signed certificates.
            tlsTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TLS, tlsNoVerifyConfig())
            }.getOrDefault(-1)

            val tcpCfg = TransportConfig().apply { port = 0L }
            tcpTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TCP, tcpCfg)
            }.getOrDefault(-1)

            val udpCfg = TransportConfig().apply { port = 0L }
            udpTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_UDP, udpCfg)
            }.getOrDefault(-1)

            // IPv6 transports, so an account set to prefer or use IPv6 can reach its
            // server. They are best-effort: a device without IPv6 just skips them.
            runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_UDP6, TransportConfig().apply { port = 0L })
            }
            runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TCP6, TransportConfig().apply { port = 0L })
            }
            runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TLS6, tlsNoVerifyConfig())
            }

            ep.libStart()
            configureCodecsLocked(ep, preferredCodecs)
            configureVideoLocked(ep, context)

            endpoint = ep
            initialized = true
            startedAtMs = System.currentTimeMillis()
            Log.i(TAG, "PJSIP 2.17 native stack started (tls=$tlsTransportId, tcp=$tcpTransportId, udp=$udpTransportId)")
            ep
        }.onFailure { err ->
            Log.e(TAG, "Failed initializing PJSIP Endpoint: ${err.message}", err)
        }.getOrNull()
    }

    fun <T> withEndpoint(block: (Endpoint) -> T): T? {
        val ep = endpoint ?: return null
        if (!initialized) return null
        ensureThreadRegistered(ep)
        return runCatching { block(ep) }
            .onFailure { Log.w(TAG, "PJSIP call failed: ${it.message}") }
            .getOrNull()
    }

    fun transportIdFor(transport: Transport): Int = when (transport) {
        Transport.TLS -> tlsTransportId
        Transport.TCP -> tcpTransportId
        Transport.UDP -> udpTransportId
    }

    /** TLS transport settings that accept any server certificate. */
    private fun tlsNoVerifyConfig(): TransportConfig = TransportConfig().apply {
        port = 0L
        tlsConfig.verifyServer = false
        tlsConfig.verifyClient = false
    }

    /** A successful REGISTER proves the transport is usable again. */
    fun clearTransportDown() {
        transportDownSinceMs = 0L
    }

    fun handleNetworkChanged(force: Boolean = false) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!initialized || (!force && (now - startedAtMs < 1_500L || now - lastIpChangeMs < 1_500L))) {
                return
            }
            lastIpChangeMs = now
        }
        withEndpoint { ep ->
            val prm = IpChangeParam().apply { restartListener = true }
            ep.handleIpChange(prm)
            Log.i(TAG, if (force) "Recycled PJSIP transports" else "Notified PJSIP of network/IP change")
        }
    }

    fun handleKeepAlive() {
        withEndpoint { ep -> ep.libHandleEvents(10) }
    }

    private fun ensureThreadRegistered(ep: Endpoint) {
        runCatching {
            if (!ep.libIsThreadRegistered()) {
                val t = Thread.currentThread()
                ep.libRegisterThread("JioPj_${t.name.take(12)}_${System.identityHashCode(t)}")
            }
        }
    }

    private fun ensureThreadRegisteredLocked(ep: Endpoint) {
        ensureThreadRegistered(ep)
    }

    private fun configureCodecsLocked(ep: Endpoint, preferredCodecs: List<String>) {
        // The bundled libpjsua2.so (all ABIs) is built with
        // PJMEDIA_HAS_AND_MEDIA_AMRNB=0 while MediaCodec AMR-WB is enabled.
        // and_aud_mediacodec.cpp allocates and_media_private::codec_setting
        // only inside "#if PJMEDIA_HAS_AND_MEDIA_AMRNB", so with AMRNB
        // compiled out an AMR-WB stream runs with codec_setting == NULL and
        // pack_amr()/parse_amr() segfault on the first frame, killing the
        // process mid-call. Keep AMR-WB disabled here until the native
        // library is rebuilt with PJMEDIA_HAS_AND_MEDIA_AMRNB=1.
        if (!NATIVE_AMR_USABLE && amrWbWarningPending) {
            amrWbWarningPending = false
            Log.w(
                TAG,
                "AMR disabled for native PJSIP: the bundled libpjsua2 aborts " +
                    "on AMR-WB (uninitialised MediaCodec codec_setting) and on " +
                    "AMR-NB (div_s assert in the decoder post-filter)",
            )
        }
        // Every codec name in Settings, not only the four the built-in RTP stack
        // knows: a custom SIP server may offer Opus, G.722, iLBC and so on.
        val desired = preferredCodecs.map { codecBaseName(it) }
            .filterNot { isAmrName(it) && !NATIVE_AMR_USABLE }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf("pcma", "pcmu") }

        val list = ep.codecEnum2()
        for (i in 0 until list.size) {
            val id = list[i].codecId ?: continue
            val oldPrio = list[i].priority
            val base = codecBaseName(id)
            // Video codecs keep their priority; only audio is reordered here.
            if (base in VIDEO_CODEC_NAMES) continue

            val rank = desired.indexOf(base)
            val prio: Short = when {
                rank >= 0 -> (255 - rank * 20).coerceIn(80, 255).toShort()
                base == "pcma" -> 50
                base == "pcmu" -> 45
                // Keep other audio codecs available at low priority, so a server that
                // offers only these can still set up a call.
                else -> 10
            }
            Log.i(TAG, "Codec[$i] id=$id oldPrio=$oldPrio newPrio=$prio base=$base")
            runCatching { ep.codecSetPriority(id, prio) }

            if (isAmrName(base)) {
                runCatching {
                    val param = ep.codecGetParam(id) ?: return@runCatching
                    param.info?.let { info ->
                        val bps = if (base == "amr-wb") 23850L else 12200L
                        info.avgBps = bps
                        info.maxBps = bps
                    }
                    param.setting?.let { st ->
                        st.vad = false
                        st.cng = false
                        st.plc = true
                        val encVec = CodecFmtpVector().apply {
                            add(CodecFmtp().apply { name = "octet-align"; setVal("1") })
                            add(CodecFmtp().apply { name = "mode-change-capability"; setVal("2") })
                            add(CodecFmtp().apply { name = "max-red"; setVal("0") })
                            if (base != "amr-wb") {
                                add(CodecFmtp().apply { name = "mode-set"; setVal("0,1,2,3,4,5,6,7") })
                            }
                        }
                        val decVec = CodecFmtpVector().apply {
                            add(CodecFmtp().apply { name = "octet-align"; setVal("1") })
                            if (base != "amr-wb") {
                                add(CodecFmtp().apply { name = "mode-set"; setVal("0,1,2,3,4,5,6,7") })
                            }
                        }
                        st.encFmtp = encVec
                        st.decFmtp = decVec
                    }
                    ep.codecSetParam(id, param)
                }
            }
        }
    }

    /** Name part of a codec id or setting, e.g. "OPUS/48000/2" -> "opus". */
    private fun codecBaseName(raw: String): String {
        val name = raw.trim().substringBefore('/').lowercase(Locale.US)
        return when (name) {
            "amr-wb", "amrwb" -> "amr-wb"
            "amr", "amr-nb", "amrnb" -> "amr"
            else -> name
        }
    }

    private fun isAmrName(base: String): Boolean = base == "amr-wb" || base == "amr"

    /** Video codecs whose priority is left alone by the audio codec setup. */
    private val VIDEO_CODEC_NAMES = setOf("h264", "h265", "hevc", "h263", "h263p", "vp8", "vp9", "av1")

    private fun configureVideoLocked(ep: Endpoint, context: Context? = null) {
        runCatching {
            val vidMgr = ep.vidDevManager()
            val count = vidMgr.devCount.toInt()
            var frontCap = -1
            var anyCap = -1
            var glRender = -1
            var anyRender = -1
            val desc = mutableListOf<String>()
            for (idx in 0 until count) {
                val info = runCatching { vidMgr.getDevInfo(idx) }.getOrNull() ?: continue
                val driver = info.driver.orEmpty()
                val name = info.name.orEmpty()
                val dir = info.dir
                desc += "${info.id}:$name($driver,dir=$dir)"
                val isCapture = (dir and pjmedia_dir.PJMEDIA_DIR_CAPTURE) != 0
                val isRender = (dir and pjmedia_dir.PJMEDIA_DIR_RENDER) != 0
                if (isCapture && !driver.equals("Colorbar", ignoreCase = true)) {
                    if (anyCap < 0) anyCap = info.id
                    if (frontCap < 0 && name.contains("front", ignoreCase = true)) {
                        frontCap = info.id
                    }
                }
                if (isRender && !driver.equals("Null", ignoreCase = true)) {
                    if (anyRender < 0) anyRender = info.id
                    if (glRender < 0 && (driver.contains("OpenGL", ignoreCase = true) || name.contains("OpenGL", ignoreCase = true))) {
                        glRender = info.id
                    }
                }
            }
            defaultCaptureDevId = if (frontCap >= 0) frontCap else anyCap
            defaultRenderDevId = when {
                glRender >= 0 -> glRender
                anyRender >= 0 -> anyRender
                else -> -2
            }
            val (sensorOrient, uprightSize) = resolveCaptureOrientationAndSize(context)
            if (defaultCaptureDevId >= 0) {
                val pjOrient = when (sensorOrient) {
                    90 -> pjmedia_orient.PJMEDIA_ORIENT_ROTATE_90DEG
                    180 -> pjmedia_orient.PJMEDIA_ORIENT_ROTATE_180DEG
                    0 -> pjmedia_orient.PJMEDIA_ORIENT_NATURAL
                    else -> pjmedia_orient.PJMEDIA_ORIENT_ROTATE_270DEG
                }
                runCatching { vidMgr.setCaptureOrient(defaultCaptureDevId, pjOrient, true) }
            }
            val vidCodecs = ep.videoCodecEnum2()
            val codecNames = mutableListOf<String>()
            for (i in 0 until vidCodecs.size) {
                val id = vidCodecs[i].codecId ?: continue
                val isH264 = id.contains("H264", ignoreCase = true)
                val prio: Short = if (isH264) 255 else 0
                runCatching { ep.videoCodecSetPriority(id, prio) }
                if (isH264) {
                    runCatching {
                        val param = ep.getVideoCodecParam(id)
                        param?.encFmt?.let { fmt ->
                            // Match hardware Camera2 output size after sensor orientation turn so
                            // android_dev/pjmedia sends upright frames with zero black-bar padding.
                            fmt.width = uprightSize.first.toLong()
                            fmt.height = uprightSize.second.toLong()
                            fmt.fpsNum = 30
                            fmt.fpsDenum = 1
                            fmt.avgBps = 320_000L
                            fmt.maxBps = 400_000L
                            codecNames += "$id(${fmt.width}x${fmt.height}@${fmt.fpsNum}fps,${fmt.avgBps}bps)"
                        }
                        if (param != null) ep.setVideoCodecParam(id, param)
                    }
                } else {
                    codecNames += "$id(off)"
                }
            }
            Log.i(
                TAG,
                "PJSIP video cap=$defaultCaptureDevId orient=$sensorOrient enc=${uprightSize.first}x${uprightSize.second} render=$defaultRenderDevId devs=$desc codecs=$codecNames",
            )
        }.onFailure { err ->
            Log.w(TAG, "PJSIP video setup failed: ${err.message}")
        }
    }

    private fun resolveCaptureOrientationAndSize(context: Context?): Pair<Int, Pair<Int, Int>> {
        val cm = context?.getSystemService(android.hardware.camera2.CameraManager::class.java)
        if (cm != null) {
            val camId = runCatching {
                val ids = cm.cameraIdList
                ids.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                        android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                } ?: ids.firstOrNull()
            }.getOrNull()
            if (camId != null) {
                val chars = runCatching { cm.getCameraCharacteristics(camId) }.getOrNull()
                val sensor = chars?.get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                val sizes = chars?.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)
                    ?.map { it.width to it.height }
                    .orEmpty()
                val picked = VideoGeometry.pickEncoderSize(sizes) ?: (640 to 480)
                return sensor to VideoGeometry.uprightSize(picked.first, picked.second, sensor)
            }
        }
        return 270 to (480 to 640)
    }

    private fun captureWireSipLog(rawChunk: String) {
        synchronized(sipMsgBufferLock) {
            for (line in rawChunk.lines()) {
                val t = line.trim()
                when {
                    (t.contains("TX ") || t.contains("RX ")) && t.contains(" bytes ") -> {
                        val isTx = t.contains("TX ")
                        sipMsgDir = if (isTx) SipDirection.TX else SipDirection.RX
                        val marker = if (isTx) "to " else "from "
                        val after = t.substringAfter(marker, "")
                        sipMsgTransport = after.substringBefore(' ').ifEmpty { "SIP" }
                        sipMsgRemote = after.substringAfter(' ', "").trimEnd(':').trim()
                        sipMsgBuffer.setLength(0)
                        collectingSipMsg = true
                    }
                    t == "--begin msg--" -> {
                        collectingSipMsg = true
                        sipMsgBuffer.setLength(0)
                    }
                    t == "--end msg--" -> {
                        if (collectingSipMsg) {
                            collectingSipMsg = false
                            val packet = sipMsgBuffer.toString().trim()
                            sipMsgBuffer.setLength(0)
                            if (packet.isNotEmpty()) {
                                val firstLine = packet.lineSequence().firstOrNull().orEmpty()
                                val tr = when {
                                    packet.contains("/TLS", true) -> "TLS"
                                    packet.contains("/TCP", true) -> "TCP"
                                    packet.contains("/UDP", true) -> "UDP"
                                    else -> sipMsgTransport
                                }
                                if (firstLine.isNotEmpty()) {
                                    SipLogBuffer.log(sipMsgDir, tr, sipMsgRemote.ifEmpty { "JioIMS" }, packet)
                                }
                            }
                        }
                    }
                    collectingSipMsg -> {
                        sipMsgBuffer.append(line).append('\n')
                    }
                }
            }
        }
    }
}

internal class PjsipAccountSession(
    private val context: Context,
    initial: Account,
    private val settings: () -> AppSettings,
    private val applyDialPlan: (String) -> String,
    private val onRegistration: (RegState, String?, Int) -> Unit,
    private val onIncoming: (SipCall) -> Unit,
    private val onCallUpdate: (SipCall) -> Unit,
    private val onCredentialRefreshRequested: (suspend (accountId: Long, force: Boolean) -> Unit)?,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val accountCreateLock = Any()
    private val callbackQueue = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (task in callbackQueue) {
                runCatching { task() }
                    .onFailure { Log.w("JioCall", "PJSIP callback dispatch error: ${it.message}") }
            }
        }
    }

    private fun dispatchCallback(block: () -> Unit) {
        callbackQueue.trySend(block)
    }

    private fun notifyIncoming(call: SipCall) = dispatchCallback { onIncoming(call) }

    private fun notifyCallUpdate(call: SipCall) = dispatchCallback { onCallUpdate(call) }

    @Volatile var account: Account = initial
        private set
    @Volatile var registrationState: RegState = RegState.DISABLED
        private set
    @Volatile private var currentSpeaker: Boolean = settings().speakerphone
    @Volatile private var pjAccount: InnerAccount? = null
    /** True once `create()` returned, i.e. the account's pjsua id is valid. */
    @Volatile private var accountReady = false
    @Volatile private var activeAccountKey: String = ""
    @Volatile private var lastCredRefreshRequestAtMs = 0L
    @Volatile private var pendingReconnectAfterCall = false
    /** Key of an account build that start() queued and has not finished yet.
     *  It stops two quick start() calls from tearing down the in-flight
     *  account and sending two REGISTERs at once. */
    private var pendingBuildKey: String = ""
    private var keepAliveJob: Job? = null

    private val calls = ConcurrentHashMap<String, PjCallHandle>()
    private val deviceName: String by lazy { JioClient(context).hostname() }
    private val instanceId: String by lazy { JioRouter.instanceId(deviceName) }

    @Synchronized
    fun start(forceRecreate: Boolean = false) {
        val current = account
        if (!current.isUsable()) {
            publishReg(RegState.FAILED, "Enter a username and a server", 0)
            return
        }
        val (targetHost, _) = current.signallingTarget()
        if (targetHost.isEmpty()) {
            publishReg(RegState.FAILED, "Enter a server", 0)
            return
        }
        if (pjAccount != null && hasLiveCall()) {
            pendingReconnectAfterCall = true
            return
        }

        val key = buildAccountKey(current)
        if (!forceRecreate &&
            pjAccount != null &&
            activeAccountKey == key &&
            (registrationState == RegState.REGISTERED || registrationState == RegState.REGISTERING)
        ) {
            // Already registered or a registration attempt is in flight. Do not
            // set REGISTERING before createOrReplaceAccount() or a restart from
            // FAILED/UNREGISTERED would look like an in-flight registration and
            // be skipped forever.
            if (registrationState == RegState.REGISTERED) {
                scope.launch { probeRegistration() }
            }
            return
        }
        if (forceRecreate && pjAccount != null && activeAccountKey == key && registrationState == RegState.REGISTERED) {
            scope.launch { probeRegistration() }
            return
        }
        if (synchronized(lock) { pendingBuildKey } == key) {
            // The same account build is already queued; wait for it.
            return
        }

        val ep = PjsipRuntime.ensureInitialized(
            preferredCodecs = settings().codecs(),
            context = context,
            userAgent = settings().userAgent,
            stunServers = settings().stunList(),
        )
        if (ep == null) {
            publishReg(RegState.FAILED, "PJSIP engine failed to load", 500)
            return
        }

        synchronized(lock) { pendingBuildKey = key }
        publishReg(RegState.REGISTERING, null, 0)
        scope.launch {
            try {
                createOrReplaceAccount(current, forceRecreate)
            } catch (t: Throwable) {
                Log.e("JioCall", "PJSIP account setup failed: ${t.message}", t)
                publishReg(RegState.FAILED, t.message ?: "SIP registration failed", 500)
            } finally {
                synchronized(lock) {
                    if (pendingBuildKey == key) pendingBuildKey = ""
                }
            }
        }
        if (keepAliveJob?.isActive != true) {
            keepAliveJob = scope.launch {
                while (true) {
                    delay(15_000L)
                    PjsipRuntime.handleKeepAlive()
                }
            }
        }
    }

    /**
     * pjsua2 asserts (and aborts the process) when `setRegistration` reaches an
     * account object it has not finished creating: `pjsua_acc_set_registration`
     * checks that the account id is in range, and it is still -1 until
     * `create()` returns. A probe therefore only ever touches an account that is
     * created and still the current one.
     */
    private fun probeRegistration() {
        val acc = pjAccount ?: return
        if (!accountReady || pjAccount !== acc) return
        synchronized(accountCreateLock) {
            if (!accountReady || pjAccount !== acc) return
            PjsipRuntime.withEndpoint { runCatching { acc.setRegistration(true) } }
        }
    }

    @Synchronized
    fun updateAccount(updated: Account) {
        val old = account
        account = updated
        if (!updated.enabled) {
            stop(unregister = true)
            return
        }
        // Rebuild the pjsua account when any setting that reaches pjsua changes:
        // server, credentials, SRTP, ICE, IP version, headers, number template and so on.
        val configChanged = buildAccountKey(old) != buildAccountKey(updated)

        if (hasLiveCall() && pjAccount != null) {
            if (configChanged) {
                pendingReconnectAfterCall = true
            }
            return
        }
        if (pjAccount == null || configChanged || registrationState != RegState.REGISTERED) {
            start(forceRecreate = true)
        } else {
            scope.launch { probeRegistration() }
        }
    }

    fun onNetworkChanged() {
        PjsipRuntime.handleNetworkChanged()
        ensureHealthyRegistration(forceProbe = true, allowOnActiveCall = false)
    }

    fun ensureHealthyRegistration(forceProbe: Boolean = false, allowOnActiveCall: Boolean = false) {
        val current = account
        if (!current.enabled || !current.isUsable()) return
        if (!allowOnActiveCall && hasLiveCall()) return
        if (pjAccount == null || registrationState == RegState.UNREGISTERED) {
            start(forceRecreate = true)
        } else if (forceProbe) {
            // On FAILED, pjsua keeps its own REGISTER retry schedule (first retry
            // after 60 s, then every 5 min), the same as RusTone. Do not delete and
            // recreate the account here, or the 60 s health loop sends a fresh
            // REGISTER every minute to a router that is down. A successful router
            // credential renewal or a manual reconnect still forces a new attempt.
            scope.launch { verifyLiveRegistration() }
        }
    }

    /**
     * Checks pjsua's own view of the registration instead of blindly sending a
     * REGISTER every minute. Jio's IMS keeps one contact per line, so a forced
     * REGISTER while registered displaces the router's own registration and
     * causes a 502 / ping-pong. Only probe when pjsua reports no live binding.
     */
    private fun verifyLiveRegistration() {
        val acc = pjAccount ?: return
        if (!accountReady || pjAccount !== acc) return
        if (registrationState != RegState.REGISTERED) return
        val info = PjsipRuntime.withEndpoint { runCatching { acc.getInfo() }.getOrNull() } ?: return
        if (!info.regIsConfigured) return
        if (!info.regIsActive || info.regStatus >= 300) {
            Log.i(
                "JioCall",
                "PJSIP registration is not live (status=${info.regStatus}, active=${info.regIsActive}); refreshing",
            )
            probeRegistration()
        }
    }

    suspend fun ensureHealthyRegistrationAndWait(
        forceProbe: Boolean = false,
        allowOnActiveCall: Boolean = false,
        timeoutMs: Long = 16_000L,
    ) {
        ensureHealthyRegistration(forceProbe = forceProbe, allowOnActiveCall = allowOnActiveCall)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && account.enabled) {
            val st = registrationState
            if (st == RegState.REGISTERED || st == RegState.DISABLED) break
            delay(50L)
        }
    }

    fun stop(unregister: Boolean = true) {
        synchronized(lock) { pendingBuildKey = "" }
        keepAliveJob?.cancel()
        keepAliveJob = null
        val handles = calls.values.toList()
        if (handles.isNotEmpty()) {
            // Never call into a PjCallHandle while holding the session monitor; run it later.
            scope.launch {
                handles.forEach { handle ->
                    runCatching { handle.hangupInternal(decline = false, reason = "Signed out") }
                }
            }
        }
        val oldAcc = synchronized(lock) {
            pjAccount.also { pjAccount = null; accountReady = false }
        }
        if (oldAcc != null) {
            scope.launch {
                if (unregister) {
                    synchronized(accountCreateLock) {
                        PjsipRuntime.withEndpoint {
                            runCatching { oldAcc.setRegistration(false) }
                        }
                    }
                    delay(150L)
                }
                synchronized(accountCreateLock) {
                    PjsipRuntime.withEndpoint {
                        runCatching { oldAcc.delete() }
                    }
                }
            }
        }
        if (unregister || !account.enabled) {
            publishReg(if (account.enabled) RegState.UNREGISTERED else RegState.DISABLED, null, 0)
        }
    }

    fun isLive(callId: String): Boolean = calls.containsKey(callId)

    internal fun videoStatsForTest(callId: String): Pair<Long, Long>? =
        calls[callId]?.probeVideoProgress()

    fun dial(rawNumber: String, video: Boolean = false): SipCall? {
        val acc = pjAccount ?: return null
        // makeCall() on an account pjsua2 has not created yet aborts the process.
        if (!accountReady) return null
        val number = applyDialPlan(rawNumber.trim())
        if (number.isEmpty()) return null

        val callId = UUID.randomUUID().toString()
        val sipCall = SipCall(callId, outgoing = true, accountId = account.id, accountTitle = account.title()).apply {
            remoteNumber = number
            remoteUri = buildDialTargetUri(number)
            dialedNumber = rawNumber.trim()
            wantVideo = video
            cameraOn = video
            offerVideoInInvite = video
            videoLinePresent = video
            videoUpgradePendingByPeer = false
        }

        val handle = PjCallHandle(acc, null, sipCall)
        handle.localCameraPaused = !video
        if (video) {
            org.pjsip.PjCamera2.SetCameraPaused(false)
        }
        val videoCtrl = PjsipVideoController(handle)
        handle.videoController = videoCtrl
        sipCall.videoTarget = videoCtrl
        calls[callId] = handle
        sipCall.qualityProvider = { handle.readQuality() }
        sipCall.onNativeMediaPause = { handle.pauseAudioRouting() }

        scope.launch {
            handle.prepareAudioSession()
            // The user may hang up before audio setup finishes; never send the INVITE then.
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED ||
                calls[callId] != handle
            ) {
                return@launch
            }
            PjsipRuntime.withEndpoint {
                try {
                    if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED ||
                        calls[callId] != handle
                    ) {
                        return@withEndpoint
                    }
                    val prm = CallOpParam(true).apply {
                        opt.audioCount = 1L
                        opt.videoCount = if (video) 1L else 0L
                        opt.textCount = 0L
                        opt.flag = opt.flag or pjsua_call_flag.PJSUA_CALL_NO_MEDIA_SYNC.toLong()
                        opt.reqKeyframeMethod = pjsua_vid_req_keyframe_method.PJSUA_VID_REQ_KEYFRAME_RTCP_PLI.toLong()
                    }
                    if (isJioAccount(account)) {
                        prm.txOption.headers.add(
                            SipHeader().apply {
                                hName = "P-Access-Network-Info"
                                hValue = "IEEE-802.11"
                            },
                        )
                        if (!account.hideCid) {
                            prm.txOption.headers.add(
                                SipHeader().apply {
                                    hName = "P-Preferred-Identity"
                                    hValue = "<${account.sipUri()}>"
                                },
                            )
                        }
                    }
                    for ((name, value) in parseHeaderLines(account.headers)) {
                        prm.txOption.headers.add(
                            SipHeader().apply {
                                hName = name
                                hValue = value
                            },
                        )
                    }
                    if (account.hideCid) {
                        // Match RusTone mod.rs:703: apply Anonymous From only on outgoing INVITE,
                        // never on REGISTER (which triggers 403 Forbidden on SIP/IMS servers).
                        prm.txOption.localUri = "\"Anonymous\" <sip:anonymous@anonymous.invalid>"
                        prm.txOption.headers.add(
                            SipHeader().apply {
                                hName = "Privacy"
                                hValue = "id"
                            },
                        )
                    }
                    handle.makeCall(sipCall.remoteUri, prm)
                } catch (e: Exception) {
                    Log.e("JioCall", "PJSIP makeCall failed: ${e.message}", e)
                    handle.markEnded(CallState.FAILED, friendlyPjsipError(e, "Call failed"))
                }
            } ?: handle.markEnded(CallState.FAILED, "PJSIP engine not ready")
        }
        return sipCall
    }

    fun answer(call: SipCall, video: Boolean = call.wantVideo) {
        val handle = calls[call.callId] ?: return
        if (call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        if (!handle.tryMarkAnswering()) return
        call.wantVideo = video
        call.cameraOn = video
        call.videoUpgradePendingByPeer = false
        if (!video) {
            call.videoOfferedByPeer = false
            call.videoLinePresent = false
        } else {
            call.videoLinePresent = true
        }
        handle.localCameraPaused = !video
        if (video) {
            org.pjsip.PjCamera2.SetCameraPaused(false)
        }
        if (video && handle.videoController == null) {
            val ctrl = PjsipVideoController(handle)
            handle.videoController = ctrl
            call.videoTarget = ctrl
        }
        scope.launch {
            handle.prepareAudioSession()
            PjsipRuntime.withEndpoint {
                val preState = runCatching { handle.getInfo().state }.getOrNull()
                if (preState == pjsip_inv_state.PJSIP_INV_STATE_CONNECTING ||
                    preState == pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED
                ) {
                    return@withEndpoint
                }
                if (preState == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED) {
                    handle.markEnded(CallState.ENDED, "Call ended")
                    return@withEndpoint
                }
                runCatching {
                    val prm = CallOpParam(true).apply {
                        opt.audioCount = 1L
                        opt.videoCount = if (video) 1L else 0L
                        opt.textCount = 0L
                        opt.flag = opt.flag or pjsua_call_flag.PJSUA_CALL_NO_MEDIA_SYNC.toLong()
                        opt.reqKeyframeMethod = pjsua_vid_req_keyframe_method.PJSUA_VID_REQ_KEYFRAME_RTCP_PLI.toLong()
                        statusCode = pjsip_status_code.PJSIP_SC_OK
                    }
                    handle.answer(prm)
                }.onFailure { err ->
                    Log.e("JioCall", "PJSIP answer failed: ${err.message}", err)
                    val curState = runCatching { handle.getInfo().state }.getOrNull()
                    if (curState == pjsip_inv_state.PJSIP_INV_STATE_CONNECTING ||
                        curState == pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED
                    ) {
                        return@onFailure
                    }
                    if (curState == pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED ||
                        err.message?.contains("70013") == true ||
                        err.message?.contains("PJ_EINVALIDOP") == true
                    ) {
                        handle.markEnded(CallState.ENDED, "Call ended")
                    } else {
                        handle.markEnded(CallState.FAILED, friendlyPjsipError(err, "Answer failed"))
                    }
                }
            }
        }
    }

    private fun friendlyPjsipError(err: Throwable, fallback: String): String {
        val raw = err.message.orEmpty()
        if (raw.isBlank()) return fallback
        if (raw.contains("70013") || raw.contains("PJ_EINVALIDOP")) {
            return "Call is no longer available"
        }
        val descLine = raw.lineSequence()
            .firstOrNull { it.trimStart().startsWith("Description:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.replace(Regex("\\s*\\(PJ_[^)]+\\)"), "")
            ?.trim()
        return descLine?.takeIf { it.isNotEmpty() } ?: fallback
    }

    fun hangup(call: SipCall) {
        val handle = calls[call.callId] ?: return
        val decline = !call.outgoing && !call.answered
        val label = when {
            decline -> "Declined"
            call.outgoing && !call.answered -> "Cancelled"
            else -> "Hung up"
        }
        scope.launch {
            handle.hangupInternal(decline = decline, reason = label)
        }
    }

    fun setMuted(call: SipCall, muted: Boolean) {
        call.muted = muted
        val handle = calls[call.callId]
        notifyCallUpdate(call)
        if (handle != null) {
            scope.launch {
                if (!muted && !call.onHold) {
                    handle.applyUnmuteWithMicRecovery()
                } else {
                    handle.applyMuteAndSpeaker()
                }
            }
        }
    }

    fun setSpeaker(speaker: Boolean) {
        currentSpeaker = speaker
        val snapshot = calls.values.toList()
        scope.launch { snapshot.forEach { it.setSpeakerRoute(speaker) } }
    }

    fun sendDtmf(call: SipCall, digit: Char) {
        if (!call.answered) return
        val handle = calls[call.callId] ?: return
        scope.launch {
            PjsipRuntime.withEndpoint {
                runCatching { handle.dialDtmf(digit.toString()) }
            }
        }
    }

    fun setHold(call: SipCall, hold: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        if (!call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        val handle = calls[call.callId] ?: return
        call.onHold = hold
        call.state = if (hold) CallState.HELD else CallState.ACTIVE
        notifyCallUpdate(call)
        handle.scheduleHoldTransition(hold, onResult)
    }

    fun setCamera(call: SipCall, on: Boolean) {
        if (!call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        val handle = calls[call.callId] ?: return
        if (handle.videoController == null) {
            val ctrl = PjsipVideoController(handle)
            handle.videoController = ctrl
            call.videoTarget = ctrl
        }
        handle.localCameraPaused = !on
        call.wantVideo = on || call.videoActive
        call.cameraOn = on
        if (on) {
            call.videoLinePresent = true
            call.videoRefused = false
            call.videoUpgradePendingByPeer = false
        } else {
            call.videoSending = false
        }
        notifyCallUpdate(call)
        scope.launch {
            handle.applyCameraState()
        }
    }

    fun disableVideo(call: SipCall) {
        if (!call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        val handle = calls[call.callId] ?: return
        handle.localCameraPaused = true
        org.pjsip.PjCamera2.SetCameraPaused(true)
        call.wantVideo = false
        call.cameraOn = false
        call.videoSending = false
        call.videoActive = false
        call.videoReceiving = false
        call.videoLinePresent = false
        call.videoUpgradePendingByPeer = false
        notifyCallUpdate(call)
        scope.launch {
            handle.disableVideoStream()
        }
    }

    fun isRecording(callId: String): Boolean {
        val handle = calls[callId] ?: return false
        return handle.sipCall.recording || handle.isRecording
    }

    fun startRecording(call: SipCall): File? {
        val handle = calls[call.callId] ?: return null
        val startedAt = if (call.startedAt > 0L) call.startedAt else System.currentTimeMillis()
        val (gen, base, target) = synchronized(call.recordingFileLock) {
            val g = call.recordingGen.incrementAndGet()
            val existingBase = call.recordingBaseFile?.takeIf { it.exists() && it.length() > 44L }
            val b: File
            val t: File
            if (existingBase != null) {
                b = existingBase
                t = CallRecorder.createSegmentFile(existingBase)
            } else {
                b = CallRecorder.createRecordingFile(
                    context = context,
                    remoteNumber = call.remoteNumber,
                    remoteName = call.remoteName,
                    outgoing = call.outgoing,
                    timestampMs = startedAt,
                )
                call.recordingBaseFile = b
                t = b
            }
            Triple(g, b, t)
        }
        val isAppendSegment = target.absolutePath != base.absolutePath
        call.recording = true
        call.recordingPath = base.absolutePath
        notifyCallUpdate(call)
        scope.launch {
            handle.recordingOpMutex.withLock {
                if (call.recordingGen.get() != gen || !call.recording ||
                    calls[call.callId] == null || call.state == CallState.ENDED || call.state == CallState.FAILED
                ) {
                    return@withLock
                }
                val ok = handle.startWavRecording(target)
                if (!ok && call.recordingGen.get() == gen && call.recording) {
                    call.recording = false
                    if (!isAppendSegment && (!base.exists() || base.length() <= 44L)) {
                        call.recordingPath = ""
                        call.recordingBaseFile = null
                    }
                    notifyCallUpdate(call)
                }
            }
        }
        return base
    }

    fun stopRecording(call: SipCall): File? {
        val handle = calls[call.callId] ?: return null
        val existing = call.recordingBaseFile ?: call.recordingPath?.takeIf { it.isNotEmpty() }?.let { File(it) }
        val gen = call.recordingGen.incrementAndGet()
        call.recording = false
        notifyCallUpdate(call)
        scope.launch {
            handle.recordingOpMutex.withLock {
                if (calls[call.callId] == null || call.state == CallState.ENDED || call.state == CallState.FAILED) {
                    return@withLock
                }
                val stoppedFile = handle.stopWavRecording()
                val resolvedPath = synchronized(call.recordingFileLock) {
                    val base = call.recordingBaseFile
                    val activeFile = when {
                        base != null && stoppedFile != null && stoppedFile.absolutePath != base.absolutePath ->
                            CallRecorder.appendWavSegment(base, stoppedFile)
                        base != null && base.exists() && base.length() > 44L -> base
                        else -> {
                            if (stoppedFile != null && (!stoppedFile.exists() || stoppedFile.length() <= 44L)) {
                                runCatching { stoppedFile.delete() }
                            }
                            null
                        }
                    }
                    if (activeFile != null && activeFile.exists() && activeFile.length() > 44L) {
                        activeFile.absolutePath
                    } else {
                        ""
                    }
                }
                if (call.recordingGen.get() == gen && call.recordingPath != resolvedPath) {
                    call.recordingPath = resolvedPath
                    notifyCallUpdate(call)
                }
            }
        }
        return existing
    }

    private fun createOrReplaceAccount(cfgAccount: Account, forceRecreate: Boolean = false) {
        PjsipRuntime.withEndpoint {
            synchronized(accountCreateLock) {
                val key = buildAccountKey(cfgAccount)
                // Skip a stale build (stop() or a newer start() replaced it).
                if (synchronized(lock) { pendingBuildKey } != key) {
                    return@withEndpoint
                }
                // Only a truly healthy REGISTERED binding lets a rebuild be
                // skipped. REGISTERING is set by start() just before this runs,
                // so treating it as in-flight would skip every restart.
                if (pjAccount != null && activeAccountKey == key &&
                    registrationState == RegState.REGISTERED
                ) {
                    return@withEndpoint
                }

                val prev = synchronized(lock) {
                    pjAccount.also { pjAccount = null; accountReady = false; activeAccountKey = "" }
                }
                if (prev != null) {
                    runCatching { prev.setRegistration(false) }
                    runCatching { prev.delete() }
                }

                val accCfg = AccountConfig()
                val display = cfgAccount.displayName.trim()
                val baseUri = cfgAccount.sipUri()
                // Always register with the real identity URI (matching RusTone config.rs:207);
                // hideCid is applied per-INVITE via SipTxOption.localUri + Privacy: id.
                accCfg.idUri = if (display.isNotEmpty()) {
                    "\"$display\" <$baseUri>"
                } else {
                    "<$baseUri>"
                }

                val trSuffix = transportSuffix(cfgAccount.transport)
                val serverRaw = cfgAccount.server.trim()
                if (serverRaw.isNotEmpty()) {
                    val (sHost, sPort) = splitHostPort(serverRaw, cfgAccount.defaultPort())
                    val regHost = if (sPort != cfgAccount.defaultPort() && sPort > 0) "${formatHost(sHost)}:$sPort" else formatHost(sHost)
                    accCfg.regConfig.registrarUri = "sip:$regHost$trSuffix"
                    // Jio accounts refresh every 300 s, like RusTone, even if a saved
                    // account still says 3600.
                    val refreshSec = cfgAccount.registerRefresh.coerceIn(60, 3_600)
                        .let { if (isJioAccount(cfgAccount)) it.coerceAtMost(300) else it }
                    accCfg.regConfig.timeoutSec = refreshSec.toLong()
                    accCfg.regConfig.registerOnAdd = true
                    // Keep pjsua's default retry intervals (same as RusTone) so a
                    // failing router is not hit with a REGISTER every few seconds.
                    accCfg.regConfig.delayBeforeRefreshSec = 30L
                } else {
                    accCfg.regConfig.registerOnAdd = false
                }

                for (rawProxy in cfgAccount.proxies()) {
                    val (pHost, pPort) = splitHostPort(rawProxy, cfgAccount.defaultPort())
                    if (pHost.isNotBlank()) {
                        accCfg.sipConfig.proxies.add("sip:${formatHost(pHost)}:$pPort$trSuffix;lr")
                    }
                }
                // IPv4 accounts (and the default) keep the explicit transport choice, so the
                // Jio transports stay exactly as before. An account that prefers IPv6 lets
                // pjsua pick the transport for the server address.
                if (!cfgAccount.ipVersion.usesIpv6) {
                    val tid = PjsipRuntime.transportIdFor(cfgAccount.transport)
                    if (tid >= 0) {
                        accCfg.sipConfig.transportId = tid
                    }
                }
                if (cfgAccount.ipVersion != IpVersion.DEFAULT) {
                    val v6 = when (cfgAccount.ipVersion) {
                        IpVersion.IPV4 -> pjsua_ipv6_use.PJSUA_IPV6_DISABLED
                        IpVersion.PREFER_IPV4 -> pjsua_ipv6_use.PJSUA_IPV6_ENABLED_PREFER_IPV4
                        IpVersion.PREFER_IPV6 -> pjsua_ipv6_use.PJSUA_IPV6_ENABLED_PREFER_IPV6
                        IpVersion.IPV6 -> pjsua_ipv6_use.PJSUA_IPV6_ENABLED_USE_IPV6_ONLY
                        IpVersion.DEFAULT -> pjsua_ipv6_use.PJSUA_IPV6_DISABLED
                    }
                    accCfg.sipConfig.ipv6Use = v6
                    accCfg.mediaConfig.ipv6Use = v6
                }

                if (cfgAccount.password.isNotEmpty() || cfgAccount.authUser().isNotEmpty()) {
                    // With initial auth the credential realm must be the home domain (or the
                    // server host), as RusTone's auth_realm() does; otherwise any realm is fine.
                    val realm = if (cfgAccount.initialAuth) {
                        val raw = cfgAccount.domain.trim().ifEmpty { cfgAccount.server.trim() }
                        splitHostPort(raw, cfgAccount.defaultPort()).first.ifEmpty { "*" }
                    } else {
                        "*"
                    }
                    accCfg.sipConfig.authCreds.add(
                        AuthCredInfo("Digest", realm, cfgAccount.authUser(), 0, cfgAccount.password),
                    )
                    accCfg.sipConfig.authInitialEmpty = cfgAccount.initialAuth
                }

                // The user's own headers, one "Name: Value" per line, go on REGISTER.
                for ((name, value) in parseHeaderLines(cfgAccount.headers)) {
                    accCfg.regConfig.headers.add(
                        SipHeader().apply {
                            hName = name
                            hValue = value
                        },
                    )
                }
                if (isJioAccount(cfgAccount)) {
                    accCfg.regConfig.headers.add(
                        SipHeader().apply {
                            hName = "P-Access-Network-Info"
                            hValue = "IEEE-802.11"
                        },
                    )
                    accCfg.regConfig.headers.add(
                        SipHeader().apply {
                            hName = "P-Preferred-Identity"
                            hValue = "<$baseUri>"
                        },
                    )
                    accCfg.sipConfig.contactParams =
                        ";+u.jio.jfv;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+g.gsma.rcs.telephony=\"none\";video"
                }

                accCfg.videoConfig.autoShowIncoming = false
                accCfg.videoConfig.autoTransmitOutgoing = true
                accCfg.videoConfig.rateControlMethod =
                    pjmedia_vid_stream_rc_method.PJMEDIA_VID_STREAM_RC_NONE
                if (PjsipRuntime.defaultCaptureDevId >= 0) {
                    accCfg.videoConfig.defaultCaptureDevice = PjsipRuntime.defaultCaptureDevId
                }
                if (PjsipRuntime.defaultRenderDevId >= 0) {
                    accCfg.videoConfig.defaultRenderDevice = PjsipRuntime.defaultRenderDevId
                }

                accCfg.callConfig.prackUse = pjsua_100rel_use.PJSUA_100REL_OPTIONAL
                accCfg.callConfig.timerUse = pjsua_sip_timer_use.PJSUA_SIP_TIMER_OPTIONAL
                accCfg.callConfig.timerMinSESec = 90L
                accCfg.callConfig.timerSessExpiresSec = 1800L

                // RFC 5626 outbound is what the Jio router expects. Other servers get the
                // RusTone default (off); the NAT rewrite switch is the separate option for them.
                val jio = isJioAccount(cfgAccount)
                accCfg.natConfig.sipOutboundUse = if (jio) 1 else 0
                accCfg.natConfig.sipOutboundInstanceId = "<$instanceId>"
                accCfg.natConfig.udpKaIntervalSec = cfgAccount.keepAlive.coerceIn(0, 300).toLong()
                // Match RusTone (`allow_rewrite = false`): avoid unsolicited mid-call Contact/Via/SDP rewrites on Jio ONT.
                val rewrite = if (cfgAccount.allowRewrite) 1 else 0
                accCfg.natConfig.viaRewriteUse = rewrite
                accCfg.natConfig.contactRewriteUse = if (cfgAccount.allowRewrite) 2 else 0
                accCfg.natConfig.sdpNatRewriteUse = rewrite
                accCfg.natConfig.mediaStunUse = 0
                accCfg.natConfig.sipStunUse = 0
                if (cfgAccount.ice) {
                    accCfg.natConfig.iceEnabled = true
                }
                // MWI only for plain SIP accounts that set a voicemail number.
                if (cfgAccount.voicemailNumber.isNotBlank() && !jio) {
                    accCfg.mwiConfig.enabled = true
                }

                val configuredPublic = if (!PjsipRuntime.stunConfigured) cfgAccount.publicAddr.trim() else ""
                // Over a VPN tunnel the router must see the tunnel IP in SDP, like jf-landline.
                // The kernel routing table picks the source IP towards the SIP proxy/server.
                // If the route changes after this, onCallSdpCreated() rewrites the SDP.
                val routeIp = if (configuredPublic.isEmpty() && !cfgAccount.ipVersion.usesIpv6 && !cfgAccount.ice) {
                    val (targetHost, targetPort) = cfgAccount.signallingTarget()
                    LocalAddress.resolveIp(targetHost, targetPort)
                } else {
                    ""
                }
                accCfg.mediaConfig.transportConfig.publicAddress = configuredPublic.ifEmpty { routeIp }
                // Empty bound address binds RTP sockets to 0.0.0.0, so media can flow
                // through Wi-Fi, Ethernet, cellular or a VPN tunnel interface.
                accCfg.mediaConfig.transportConfig.boundAddress = ""
                // Match RusTone / PJSIP default RTP port base (4000, outside Android's ephemeral range)
                // instead of hardcoded 52000; match streamKa=false and lockCodec=true so IMS SBCs
                // don't see unsolicited empty KA RTP packets or multi-codec ambiguity.
                accCfg.mediaConfig.transportConfig.port = 4_000L
                accCfg.mediaConfig.transportConfig.portRange = 200L
                accCfg.mediaConfig.srtpSecureSignaling = 0
                when (cfgAccount.srtp) {
                    SrtpMode.DISABLED -> accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
                    SrtpMode.OPTIONAL -> accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_OPTIONAL
                    SrtpMode.MANDATORY -> accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_MANDATORY
                    SrtpMode.DTLS, SrtpMode.DTLS_SDES -> {
                        accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_MANDATORY
                        accCfg.mediaConfig.rtcpMuxEnabled = true
                        val opt = SrtpOpt()
                        val keyings = IntVector()
                        keyings.add(pjmedia_srtp_keying_method.PJMEDIA_SRTP_KEYING_DTLS_SRTP)
                        if (cfgAccount.srtp == SrtpMode.DTLS_SDES) {
                            keyings.add(pjmedia_srtp_keying_method.PJMEDIA_SRTP_KEYING_SDES)
                        }
                        opt.keyings = keyings
                        accCfg.mediaConfig.srtpOpt = opt
                    }
                }
                accCfg.mediaConfig.streamKaEnabled = false
                // Like RusTone (pjsua default): do not send an UPDATE during early media to
                // lock the codec. The Jio router leaves that UPDATE unanswered, and a cancel
                // at ringing then comes while the UPDATE is still pending.
                accCfg.mediaConfig.lockCodecEnabled = false

                val wrapper = InnerAccount()
                synchronized(lock) {
                    pjAccount = wrapper
                    activeAccountKey = key
                }
                try {
                    wrapper.create(accCfg, true)
                    val stillCurrent = synchronized(lock) { pjAccount === wrapper }
                    if (!stillCurrent) {
                        runCatching { wrapper.delete() }
                    } else {
                        accountReady = true
                    }
                } catch (t: Throwable) {
                    synchronized(lock) {
                        if (pjAccount === wrapper) {
                            pjAccount = null
                            accountReady = false
                            activeAccountKey = ""
                        }
                    }
                    runCatching { wrapper.delete() }
                    throw t
                }
            }
        }
    }

    private fun buildAccountKey(acct: Account): String = listOf(
        acct.username,
        acct.authId,
        acct.password,
        acct.domain,
        acct.server,
        acct.proxy,
        acct.publicAddr,
        acct.transport.name,
        acct.displayName,
        acct.hideCid.toString(),
        acct.registerRefresh.toString(),
        acct.keepAlive.toString(),
        acct.srtp.name,
        acct.ice.toString(),
        acct.ipVersion.name,
        acct.initialAuth.toString(),
        acct.numberUri,
        acct.headers,
        acct.allowRewrite.toString(),
        acct.voicemailNumber,
    ).joinToString("|")

    private fun hasLiveCall(): Boolean = calls.values.any {
        val st = it.sipCall.state
        st != CallState.ENDED && st != CallState.FAILED
    }

    private fun buildDialTargetUri(number: String): String {
        val base = account.dialUri(number)
        val tr = transportSuffix(account.transport)
        return if (base.contains("transport=", true)) "<$base>" else "<$base$tr>"
    }

    /** Lines of "Name: Value" from the account's headers field; bad lines are skipped. */
    private fun parseHeaderLines(text: String): List<Pair<String, String>> =
        text.lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
            val colon = line.indexOf(':')
            if (colon <= 0) return@mapNotNull null
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.isEmpty()) null else name to value
        }.toList()

    private fun transportSuffix(t: Transport): String = when (t) {
        Transport.UDP -> ""
        Transport.TCP -> ";transport=tcp"
        Transport.TLS -> ";transport=tls"
    }

    private fun formatHost(host: String): String =
        if (host.contains(':') && !host.startsWith('[')) "[$host]" else host

    private fun isJioAccount(acct: Account): Boolean = acct.isJio()

    private fun publishReg(state: RegState, reason: String?, code: Int) {
        registrationState = state
        dispatchCallback { onRegistration(state, reason, code) }
    }

    /**
     * Triggers an out-of-band Jio router credential renewal on auth/proxy failures
     * (401/403/407/502/503/504) from either REGISTER or an outgoing pre-answer INVITE,
     * rate-limited so bursts never hammer the router.
     */
    private fun requestCredentialRefreshIfNeeded(code: Int): Boolean {
        if (account.provisioning == null) return false
        if (code != 401 && code != 403 && code != 407 && code != 502 && code != 503 && code != 504) {
            return false
        }
        val nowMs = System.currentTimeMillis()
        // At most one automatic renewal per 5 minutes; a successful REGISTER clears this.
        if (nowMs - lastCredRefreshRequestAtMs < 300_000L) return false
        lastCredRefreshRequestAtMs = nowMs
        val forceRefresh = code == 401 || code == 403 || code == 407
        scope.launch {
            runCatching { onCredentialRefreshRequested?.invoke(account.id, forceRefresh) }
        }
        return true
    }

    private inner class InnerAccount : PjAccount() {
        override fun delete() {
            if (PjsipRuntime.withEndpoint { super.delete() } == null) {
                super.delete()
            }
        }

        override fun onRegState(prm: OnRegStateParam?) {
            if (pjAccount !== this) return
            val code = prm?.code ?: 0
            val status = prm?.status ?: 0
            val expiration = prm?.expiration ?: 0L
            val reason = prm?.reason
            Log.i("JioCall", "PJSIP onRegState for ${account.title()}: code=$code status=$status expiration=$expiration reason=$reason")
            when {
                // As RusTone's reg_state(): a live binding needs a 2xx answer,
                // PJ_SUCCESS and a non-zero expiry. A 200 with no expiry is an
                // unregistration, not a registered contact.
                code in 200..299 && status == 0 && expiration > 0L -> {
                    lastCredRefreshRequestAtMs = 0L
                    PjsipRuntime.clearTransportDown()
                    publishReg(RegState.REGISTERED, null, code)
                }
                code in 200..299 && status == 0 -> {
                    publishReg(RegState.UNREGISTERED, null, code)
                }
                code in 200..299 -> {
                    publishReg(RegState.FAILED, "Registration failed (error $status)", code)
                }
                code >= 300 && account.provisioning != null &&
                    (code == 401 || code == 403 || code == 407 || code == 502 || code == 503 || code == 504) -> {
                    val text = if (reason.isNullOrBlank()) {
                        "Registration failed (SIP $code)"
                    } else {
                        "Registration failed ($code $reason)"
                    }
                    // Keep the FAILED state so the periodic refresh and
                    // ensureHealthyRegistration() can act; a REGISTERING state
                    // would hide the failure from them.
                    publishReg(RegState.FAILED, text, code)
                    requestCredentialRefreshIfNeeded(code)
                }
                code >= 300 -> publishReg(
                    RegState.FAILED,
                    reason?.takeIf { it.isNotBlank() } ?: "SIP $code",
                    code,
                )
                // A local failure before any SIP answer (for example the proxy
                // name did not resolve) arrives as code 0 with a PJ error status.
                code == 0 && status != 0 -> publishReg(
                    RegState.FAILED,
                    "Registration failed (error $status)",
                    0,
                )
                else -> publishReg(RegState.REGISTERING, null, code)
            }
        }

        override fun onIncomingCall(prm: OnIncomingCallParam?) {
            val cid = prm?.callId ?: return
            val cfg = settings()
            val earlyCall = SipCall(UUID.randomUUID().toString(), outgoing = false, accountId = account.id, accountTitle = account.title())
            val handle = PjCallHandle(this, cid, earlyCall)

            try {
                val info = handle.getInfo()
                val remoteUri = info.remoteUri.orEmpty()
                earlyCall.remoteUri = SipAccount.headerUri(remoteUri).ifEmpty { remoteUri }
                earlyCall.remoteNumber = SipAccount.numberFrom(remoteUri).ifEmpty { PhoneUtils.cleanDialInput(remoteUri) }
                earlyCall.remoteName = SipAccount.displayNameFrom(remoteUri)
                val offerSdp = extractSdpBody(prm?.rdata?.wholeMsg)
                val incomingVideo = info.remVideoCount > 0L || hasActiveVideoOffer(offerSdp)
                earlyCall.videoOfferedByPeer = incomingVideo
                earlyCall.videoLinePresent = incomingVideo
                Log.i(
                    "JioCall",
                    "PJSIP onIncomingCall ${earlyCall.remoteNumber}: video=$incomingVideo remVidCnt=${info.remVideoCount} sdpLen=${offerSdp.length}",
                )

                if (cfg.dnd) {
                    earlyCall.declinedByUser = true
                    handle.hangup(CallOpParam(true).apply { statusCode = pjsip_status_code.PJSIP_SC_BUSY_HERE })
                    return
                }
                if (cfg.forwarding && cfg.forwardingNumber.isNotBlank()) {
                    val fwdRaw = cfg.forwardingNumber.trim().replace(Regex("^(sips?):", RegexOption.IGNORE_CASE), "")
                    val fwdTarget = if (fwdRaw.contains('@')) {
                        "<sip:$fwdRaw${if (fwdRaw.contains("transport=", true)) "" else transportSuffix(account.transport)}>"
                    } else {
                        val formatted = applyDialPlan(fwdRaw).ifEmpty { fwdRaw }
                        "<sip:$formatted@${account.host().ifEmpty { account.signallingTarget().first }}${transportSuffix(account.transport)}>"
                    }
                    val fwdHdr = SipHeader().apply { hName = "Contact"; hValue = fwdTarget }
                    val fwdTx = SipTxOption().apply {
                        contactUri = fwdTarget
                        headers = SipHeaderVector(arrayOf(fwdHdr))
                    }
                    earlyCall.declinedByUser = true
                    handle.answer(
                        CallOpParam(true).apply {
                            statusCode = pjsip_status_code.PJSIP_SC_MOVED_TEMPORARILY
                            reason = "Moved Temporarily"
                            txOption = fwdTx
                        },
                    )
                    return
                }
                val hasAnswered = calls.values.any { it.sipCall.answered }
                if (hasAnswered && !cfg.callWaiting) {
                    earlyCall.declinedByUser = true
                    handle.hangup(CallOpParam(true).apply { statusCode = pjsip_status_code.PJSIP_SC_BUSY_HERE })
                    return
                }

                calls[earlyCall.callId] = handle
                val videoCtrl = PjsipVideoController(handle)
                handle.videoController = videoCtrl
                earlyCall.videoTarget = videoCtrl
                earlyCall.qualityProvider = { handle.readQuality() }
                earlyCall.onNativeMediaPause = { handle.pauseAudioRouting() }

                handle.answer(CallOpParam(false).apply { statusCode = pjsip_status_code.PJSIP_SC_RINGING })
                notifyIncoming(earlyCall)
                notifyCallUpdate(earlyCall)
            } catch (e: Exception) {
                Log.e("JioCall", "Error handling PJSIP incoming call: ${e.message}", e)
                calls.remove(earlyCall.callId)
                scope.launch { PjsipRuntime.withEndpoint { runCatching { handle.delete() } } }
            }
        }
    }

    private fun extractHeader(wholeMsg: String, name: String): String? {
        if (wholeMsg.isEmpty()) return null
        val sep = wholeMsg.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: wholeMsg.indexOf("\n\n")
        val headers = if (sep >= 0) wholeMsg.substring(0, sep) else wholeMsg
        return Regex("(?im)^$name:\\s*(.+)$").find(headers)?.groupValues?.get(1)?.trim()
    }

    private fun hasVideoCapabilityToken(contactHeader: String?): Boolean {
        val raw = contactHeader?.substringAfter('>', contactHeader) ?: return false
        return Regex("(?i)(?:^|[;\\s,])video(?:$|[;\\s,=])").containsMatchIn(raw)
    }

    private fun cseqMethodOf(wholeMsg: String): String =
        extractHeader(wholeMsg, "CSeq")?.trim()?.substringAfterLast(' ')?.trim().orEmpty()

    private fun statusCodeOf(wholeMsg: String): Int {
        val firstLine = wholeMsg.lineSequence().firstOrNull()?.trim().orEmpty()
        if (!firstLine.startsWith("SIP/2.0 ")) return 0
        return firstLine.removePrefix("SIP/2.0 ").trimStart().takeWhile { it.isDigit() }.toIntOrNull() ?: 0
    }

    private fun hasActiveVideoInCallInfo(ci: CallInfo): Boolean {
        val mediaVec = ci.media
        for (i in 0 until mediaVec.size) {
            val m = mediaVec[i]
            if (m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                (m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE ||
                    m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_LOCAL_HOLD ||
                    m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD)
            ) {
                return true
            }
        }
        return false
    }

    private fun extractSdpBody(wholeMsg: String?): String {
        val raw = wholeMsg.orEmpty()
        if (raw.isEmpty()) return ""
        val sep = raw.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: raw.indexOf("\n\n")
        return if (sep >= 0) raw.substring(sep).trimStart('\r', '\n') else ""
    }

    private fun hasActiveVideoOffer(offerSdp: String): Boolean {
        val parsed = Sdp.parseVideo(offerSdp)
        if (parsed != null) return parsed.usable
        return Regex("(?m)^m=video\\s+[1-9]\\d*\\b").containsMatchIn(offerSdp) &&
            !Regex("(?m)^a=inactive\\b").containsMatchIn(offerSdp.substringAfter("m=video"))
    }

    private inner class PjCallHandle : Call {
        val sipCall: SipCall
        var videoController: PjsipVideoController? = null
        private var audioController: CallAudioController? = null
        @Volatile private var recorder: AudioMediaRecorder? = null
        @Volatile private var recordingFile: File? = null
        internal val recordingOpMutex = Mutex()
        @Volatile private var mediaConnected = false
        @Volatile var localCameraPaused = false
        @Volatile private var peerUpgradedVideo = false
        @Volatile private var pendingReinviteOfferSdp: String? = null
        @Volatile private var earlyVideoDroppedBeforeConfirm = false
        @Volatile private var remoteContactHasVideo = false
        @Volatile private var initial200OkHadSdp = false
        @Volatile private var initial200OkHasActiveVideo = false
        @Volatile private var initial200OkRejectedVideo = false
        @Volatile private var directVideoRecoveryAttempted = false
        @Volatile private var directVideoRecoveryInFlight = false
        private val cameraMutex = Mutex()
        @Volatile private var micTransmitting = false
        @Volatile private var cachedQuality: CallQuality? = null
        private val qualityRefreshing = AtomicBoolean(false)
        private val answerRequested = AtomicBoolean(false)
        private val holdLock = Any()
        private var holdJob: Job? = null
        @Volatile private var lastReopenAtMs: Long = 0L
        @Volatile private var speakerOnlyMode = false
        @Volatile private var mediaStallWatchdog: Job? = null
        val isRecording: Boolean get() = recorder != null

        fun tryMarkAnswering(): Boolean = answerRequested.compareAndSet(false, true)

        fun scheduleHoldTransition(hold: Boolean, onResult: ((Boolean) -> Unit)? = null) {
            synchronized(holdLock) {
                holdJob?.cancel()
                val job = scope.launch {
                    val myJob = coroutineContext[Job]
                    if (!hold) {
                        prepareAudioSession()
                    }
                    var lastErr: Throwable? = null
                    var applied = false
                    for (attempt in 0..4) {
                        if (calls[sipCall.callId] == null || sipCall.onHold != hold ||
                            sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED
                        ) {
                            return@launch
                        }
                        var busyError: Throwable? = null
                        val ok = PjsipRuntime.withEndpoint {
                            try {
                                if (hold) {
                                    pauseAudioRouting()
                                    setHold(CallOpParam(true))
                                } else {
                                    val prm = CallOpParam(true).apply {
                                        opt.audioCount = 1L
                                        opt.videoCount = if (sipCall.videoActive || sipCall.wantVideo) 1L else 0L
                                        opt.textCount = 0L
                                        opt.flag = pjsua_call_flag.PJSUA_CALL_UNHOLD.toLong() or
                                            pjsua_call_flag.PJSUA_CALL_NO_MEDIA_SYNC.toLong()
                                        opt.reqKeyframeMethod = pjsua_vid_req_keyframe_method.PJSUA_VID_REQ_KEYFRAME_RTCP_PLI.toLong()
                                    }
                                    reinvite(prm)
                                }
                                true
                            } catch (err: Throwable) {
                                busyError = err
                                false
                            }
                        } ?: false
                        if (ok) {
                            applied = true
                            lastErr = null
                            break
                        }
                        lastErr = busyError
                        val msg = busyError?.message.orEmpty()
                        val retryable = msg.contains("PJ_EINVALIDOP", ignoreCase = true) ||
                            msg.contains("70013") ||
                            msg.contains("PJSIP_EBUSY", ignoreCase = true) ||
                            msg.contains("171001")
                        if (!retryable || attempt == 4) break
                        delay(300L)
                    }
                    if (lastErr != null && sipCall.onHold == hold) {
                        Log.w("JioCall", "PJSIP hold($hold) failed: ${lastErr.message}")
                        sipCall.onHold = !hold
                        sipCall.state = if (sipCall.onHold) CallState.HELD else CallState.ACTIVE
                        notifyCallUpdate(sipCall)
                        if (!sipCall.onHold) {
                            prepareAudioSession()
                            PjsipRuntime.withEndpoint {
                                connectMedia(stopRingback = true)
                                applyMuteAndSpeaker()
                            }
                        }
                        runCatching { onResult?.invoke(false) }
                    } else if (applied) {
                        runCatching { onResult?.invoke(true) }
                    }
                    if (!hold && sipCall.onHold == false &&
                        sipCall.state != CallState.ENDED && sipCall.state != CallState.FAILED
                    ) {
                        // Ensure playback and capture re-attach even if remote re-INVITE kept SDP identical.
                        val needsBounce = ensureAudioControllerReady()
                        PjsipRuntime.withEndpoint { ep ->
                            if (needsBounce || !ep.audDevManager().sndIsActive() || !mediaConnected) {
                                reopenSoundDeviceLocked(ep)
                            } else {
                                connectMedia(stopRingback = true)
                                applyMuteAndSpeaker()
                            }
                        }
                    }
                    synchronized(holdLock) {
                        if (holdJob === myJob) holdJob = null
                    }
                }
                holdJob = job
            }
        }

        constructor(acc: PjAccount, sipCall: SipCall) : super(acc) {
            this.sipCall = sipCall
        }

        constructor(acc: PjAccount, callId: Int?, sipCall: SipCall) : super(
            acc,
            callId ?: -1,
        ) {
            this.sipCall = sipCall
        }

        override fun delete() {
            if (PjsipRuntime.withEndpoint { super.delete() } == null) {
                super.delete()
            }
        }

        override fun onCallSdpCreated(prm: OnCallSdpCreatedParam?) {
            val sdp = prm?.sdp ?: return
            val whole = sdp.wholeSdp ?: return
            var updated = whole
            if (updated.contains("a=X-nat:0")) {
                updated = updated.replace("a=X-nat:0\r\n", "").replace("a=X-nat:0\n", "")
            }
            val cfgAccount = account
            if (!PjsipRuntime.stunConfigured &&
                cfgAccount.publicAddr.trim().isEmpty() &&
                !cfgAccount.ipVersion.usesIpv6 &&
                !cfgAccount.ice
            ) {
                // Resolve on every SDP so a VPN that starts or stops after registration
                // still advertises the current tunnel / Wi-Fi IP in the origin, connection
                // and RTCP lines.
                val (targetHost, targetPort) = cfgAccount.signallingTarget()
                val ip = LocalAddress.resolveIp(targetHost, targetPort)
                if (ip.isNotEmpty()) {
                    updated = Sdp.rewriteLocalAddress(updated, ip)
                }
            }
            if (updated != whole) {
                sdp.wholeSdp = updated
            }
        }

        override fun onCallState(prm: OnCallStateParam?) {
            val ci: CallInfo = runCatching { getInfo() }.getOrNull() ?: return
            val state = ci.state
            val code = ci.lastStatusCode
            val reason = ci.lastReason.orEmpty()
            Log.i("JioCall", "PJSIP CallState ${sipCall.remoteNumber}: state=$state ($code $reason)")

            when (state) {
                pjsip_inv_state.PJSIP_INV_STATE_CALLING -> {
                    sipCall.state = CallState.DIALING
                    notifyCallUpdate(sipCall)
                }
                pjsip_inv_state.PJSIP_INV_STATE_EARLY -> {
                    if (sipCall.outgoing && sipCall.state == CallState.DIALING) {
                        sipCall.state = CallState.RINGING
                        notifyCallUpdate(sipCall)
                    }
                    if (sipCall.outgoing || sipCall.answered || sipCall.answering) {
                        connectMedia(stopRingback = true)
                    }
                }
                pjsip_inv_state.PJSIP_INV_STATE_CONNECTING -> {
                    ToneGenerator.stopRingback()
                }
                pjsip_inv_state.PJSIP_INV_STATE_CONFIRMED -> {
                    ToneGenerator.stopRingback()
                    sipCall.answering = false
                    if (sipCall.startedAt == 0L) sipCall.startedAt = System.currentTimeMillis()
                    if (!sipCall.onHold) {
                        sipCall.state = CallState.ACTIVE
                        connectMedia(stopRingback = true)
                        armMediaStallWatchdog()
                        // Match jf-landline: retry conference bridge attach at +300ms & +800ms
                        scope.launch {
                            delay(300L)
                            PjsipRuntime.withEndpoint { connectMedia(stopRingback = true) }
                            delay(500L)
                            PjsipRuntime.withEndpoint { connectMedia(stopRingback = true) }
                        }
                    } else {
                        sipCall.state = CallState.HELD
                    }
                    val ciPostConfirm = runCatching { if (id >= 0) getInfo() else null }.getOrNull()
                    val hasActiveAfterConfirm = ciPostConfirm?.let { hasActiveVideoInCallInfo(it) } ?: false
                    if (!hasActiveAfterConfirm &&
                        sipCall.outgoing &&
                        sipCall.offerVideoInInvite &&
                        sipCall.wantVideo &&
                        !directVideoRecoveryAttempted &&
                        !sipCall.declinedByUser
                    ) {
                        val shouldRecover = !initial200OkRejectedVideo &&
                            ((!initial200OkHadSdp && earlyVideoDroppedBeforeConfirm) ||
                                (remoteContactHasVideo && !initial200OkHasActiveVideo))
                        if (shouldRecover) {
                            directVideoRecoveryAttempted = true
                            directVideoRecoveryInFlight = true
                            localCameraPaused = false
                            sipCall.videoRefused = false
                            sipCall.cameraOn = true
                            sipCall.videoLinePresent = true
                            org.pjsip.PjCamera2.SetCameraPaused(false)
                            Log.i(
                                "JioCall",
                                "PJSIP direct video ${sipCall.remoteNumber}: early video dropped before 200 OK " +
                                    "(200Sdp=$initial200OkHadSdp, peerVideoContact=$remoteContactHasVideo); re-enabling video",
                            )
                            recoverDirectVideoAfterConfirm()
                        }
                    }
                    if (ciPostConfirm != null) {
                        runCatching { syncVideoMediaLocked(ciPostConfirm) }
                    }
                    if (settings().autoRecord && !sipCall.recording) {
                        scope.launch { startRecording(sipCall) }
                    }
                    notifyCallUpdate(sipCall)
                }
                pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED -> {
                    ToneGenerator.stopRingback()
                    sipCall.failureCode = code
                    // A failed call only means bad credentials on 401/403/407. A 502/503/504
                    // (for example a number this network cannot route) is not fixed by new
                    // router credentials, and renewing them restarts the account and REGISTER.
                    val authFailure = code == 401 || code == 403 || code == 407
                    val refreshTriggered = sipCall.outgoing &&
                        sipCall.startedAt == 0L &&
                        authFailure &&
                        requestCredentialRefreshIfNeeded(code)
                    val endReason = if (code >= 400 && code != 487) {
                        val base = "Call failed ($code ${reason.ifEmpty { "Ended" }})"
                        if (refreshTriggered) "$base — refreshing credentials" else base
                    } else {
                        reason.ifEmpty { "Call ended" }
                    }
                    val targetState = if (code >= 400 && sipCall.startedAt == 0L && code != 487 && code != 486) {
                        CallState.FAILED
                    } else {
                        CallState.ENDED
                    }
                    // Do not block this PJSIP callback thread (it holds PJSUA_LOCK)
                    // while waiting for recordingOpMutex: a recording start/stop can
                    // hold that mutex and wait for PJSUA_LOCK. Run markEnded off the
                    // callback thread so the lock order is always
                    // recordingOpMutex -> PJSUA_LOCK.
                    scope.launch { markEnded(targetState, endReason) }
                }
            }
        }

        override fun onCallTsxState(prm: OnCallTsxStateParam?) {
            val rdata = runCatching { prm?.e?.body?.tsxState?.src?.rdata }.getOrNull() ?: return
            val whole = runCatching { rdata.wholeMsg }.getOrNull().orEmpty()
            if (whole.isBlank()) return
            val contact = extractHeader(whole, "Contact")
            val cseqMethod = cseqMethodOf(whole)
            val status = statusCodeOf(whole)
            val body = extractSdpBody(whole)
            val tsxState = runCatching { prm?.e?.body?.tsxState?.tsx?.state }.getOrNull() ?: -1

            if (!sipCall.answered) {
                if (contact != null) {
                    if (hasVideoCapabilityToken(contact)) {
                        remoteContactHasVideo = true
                    } else if (cseqMethod.equals("INVITE", ignoreCase = true) && status in 200..299) {
                        remoteContactHasVideo = false
                    }
                }
                if (cseqMethod.equals("INVITE", ignoreCase = true) && status in 200..299) {
                    initial200OkHadSdp = body.isNotBlank()
                    val parsed200 = if (body.isNotBlank()) Sdp.parseVideo(body) else null
                    initial200OkHasActiveVideo = parsed200?.usable == true
                    initial200OkRejectedVideo = parsed200 != null && !parsed200.usable
                }
            } else if (directVideoRecoveryInFlight && cseqMethod.equals("INVITE", ignoreCase = true) && status >= 200) {
                val rejectedRecovery = status !in 200..299 || (body.isNotBlank() && !hasActiveVideoOffer(body))
                val completed = tsxState == pjsip_tsx_state_e.PJSIP_TSX_STATE_COMPLETED ||
                    tsxState == pjsip_tsx_state_e.PJSIP_TSX_STATE_CONFIRMED ||
                    tsxState == pjsip_tsx_state_e.PJSIP_TSX_STATE_TERMINATED
                if (rejectedRecovery && completed) {
                    directVideoRecoveryInFlight = false
                    scope.launch {
                        PjsipRuntime.withEndpoint {
                            if (id >= 0) syncVideoMediaLocked(getInfo())
                        }
                    }
                }
            }
        }

        override fun onCallRxReinvite(prm: OnCallRxReinviteParam?) {
            val bodyFromMsg = extractSdpBody(prm?.rdata?.wholeMsg)
            pendingReinviteOfferSdp = prm?.offer?.wholeSdp?.takeIf { it.isNotBlank() }
                ?: bodyFromMsg.takeIf { it.isNotBlank() }
        }

        override fun onCallRxOffer(prm: OnCallRxOfferParam?) {
            val reinviteFallback = pendingReinviteOfferSdp.also { pendingReinviteOfferSdp = null }.orEmpty()
            val offerSdp = prm?.offer?.wholeSdp?.takeIf { it.isNotBlank() } ?: reinviteFallback
            val hasActiveVideo = hasActiveVideoOffer(offerSdp)
            Log.i("JioCall", "PJSIP onCallRxOffer ${sipCall.remoteNumber}: video=$hasActiveVideo sdpLen=${offerSdp.length}")
            prm?.opt?.let { opt ->
                opt.audioCount = 1L
                opt.videoCount = if (hasActiveVideo) 1L else 0L
                opt.textCount = 0L
                opt.flag = opt.flag or pjsua_call_flag.PJSUA_CALL_NO_MEDIA_SYNC.toLong()
                opt.reqKeyframeMethod = pjsua_vid_req_keyframe_method.PJSUA_VID_REQ_KEYFRAME_RTCP_PLI.toLong()
            }
            if (hasActiveVideo) {
                earlyVideoDroppedBeforeConfirm = false
                if (sipCall.answered && !sipCall.wantVideo && !sipCall.videoActive) {
                    peerUpgradedVideo = true
                    localCameraPaused = true
                    org.pjsip.PjCamera2.SetCameraPaused(true)
                    sipCall.videoUpgradePendingByPeer = true
                }
                sipCall.videoRefused = false
                sipCall.videoOfferedByPeer = true
                sipCall.videoLinePresent = true
                if (videoController == null) {
                    val ctrl = PjsipVideoController(this)
                    videoController = ctrl
                    sipCall.videoTarget = ctrl
                }
                notifyCallUpdate(sipCall)
            } else if (!sipCall.answered && sipCall.outgoing && sipCall.offerVideoInInvite && sipCall.wantVideo) {
                // Early UPDATE/re-offer before 200 OK (e.g., Jio ISBC tearing down its
                // early-media server video before bridging the peer): stop the early
                // stream cleanly while keeping the user's outgoing video intent until 200 OK.
                earlyVideoDroppedBeforeConfirm = true
                peerUpgradedVideo = false
                localCameraPaused = true
                sipCall.cameraOn = true
                sipCall.videoActive = false
                sipCall.videoSending = false
                sipCall.videoReceiving = false
                sipCall.videoLinePresent = true
                sipCall.videoUpgradePendingByPeer = false
                videoController?.stopPreview()
                notifyCallUpdate(sipCall)
            } else if (sipCall.videoActive || sipCall.videoLinePresent || sipCall.wantVideo || sipCall.videoUpgradePendingByPeer) {
                peerUpgradedVideo = false
                localCameraPaused = true
                sipCall.wantVideo = false
                sipCall.cameraOn = false
                sipCall.videoActive = false
                sipCall.videoSending = false
                sipCall.videoReceiving = false
                sipCall.videoLinePresent = false
                sipCall.videoUpgradePendingByPeer = false
                videoController?.stopPreview()
                notifyCallUpdate(sipCall)
            }
        }

        override fun onCallMediaEvent(prm: OnCallMediaEventParam?) {
            val evType = prm?.ev?.type ?: return
            if (evType == pjmedia_event_type.PJMEDIA_EVENT_FMT_CHANGED ||
                evType == pjmedia_event_type.PJMEDIA_EVENT_ORIENT_CHANGED
            ) {
                val ci = runCatching { getInfo() }.getOrNull() ?: return
                syncVideoMediaLocked(ci)
                videoController?.refreshWindowAspectsAsync()
            }
        }

        override fun onCallMediaState(prm: OnCallMediaStateParam?) {
            val ci = runCatching { getInfo() }.getOrNull() ?: return
            var hasRemoteActive = false
            var anyHeld = false
            val mediaVec = ci.media
            for (i in 0 until mediaVec.size) {
                val m = mediaVec[i]
                if (m.type == pjmedia_type.PJMEDIA_TYPE_AUDIO) {
                    if (m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE) {
                        hasRemoteActive = true
                    } else if (m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_LOCAL_HOLD ||
                        m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD
                    ) {
                        anyHeld = true
                    }
                }
            }
            syncVideoMediaLocked(ci)
            if (hasRemoteActive && !sipCall.onHold && (sipCall.outgoing || sipCall.answered || sipCall.answering)) {
                if (audioController != null) {
                    connectMedia(stopRingback = sipCall.answered)
                } else {
                    scope.launch {
                        prepareAudioSession()
                        PjsipRuntime.withEndpoint { connectMedia(stopRingback = sipCall.answered) }
                    }
                }
            } else if (anyHeld || sipCall.onHold) {
                pauseAudioRouting()
            }
        }

        private fun createAudioController(): CallAudioController =
            CallAudioController(context) { forceReopen ->
                scope.launch { recoverMicAfterExternalInterruption(forceReopen) }
            }

        fun prepareAudioSession() {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return
            val existing = synchronized(this) { audioController }
            if (existing != null) {
                existing.ensureMicReady(currentSpeaker)
                return
            }
            // Wait for the foreground service and audio HAL outside the call monitor.
            CallService.awaitMicrophoneForeground(context)
            val controller = createAudioController()
            val use = synchronized(this) {
                if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || audioController != null) {
                    false
                } else {
                    audioController = controller
                    true
                }
            }
            if (use) controller.acquireSession(currentSpeaker) else runCatching { controller.release() }
        }

        private fun ensureAudioControllerReady(): Boolean {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return false
            val existing = synchronized(this) { audioController }
            if (existing != null) {
                return existing.ensureMicReady(currentSpeaker)
            }
            CallService.awaitMicrophoneForeground(context)
            val controller = createAudioController()
            val use = synchronized(this) {
                if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || audioController != null) {
                    false
                } else {
                    audioController = controller
                    true
                }
            }
            if (use) {
                controller.acquireSession(currentSpeaker)
                return controller.ensureMicReady(currentSpeaker)
            }
            runCatching { controller.release() }
            return false
        }

        private fun findCallAudioMedia(): AudioMedia? {
            if (runCatching { id }.getOrDefault(-1) < 0) return null
            runCatching { getAudioMedia(-1) }.getOrNull()?.let { return it }
            val ci = runCatching { getInfo() }.getOrNull() ?: return null
            val mediaVec = ci.media
            for (i in 0 until mediaVec.size) {
                val cmi = mediaVec[i]
                if (cmi.type == pjmedia_type.PJMEDIA_TYPE_AUDIO &&
                    cmi.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                ) {
                    val m = runCatching { getMedia(i.toLong()) }.getOrNull() ?: continue
                    val aud = AudioMedia.typecastFromMedia(m)
                    if (aud != null) return aud
                }
            }
            return null
        }

        private fun ensurePlaybackSoundDeviceLocked(adm: org.pjsip.pjsua2.AudDevManager) {
            if (adm.sndIsActive() && runCatching { adm.playbackDevMedia }.getOrNull() != null) return
            val rawCap = runCatching { adm.captureDev }.getOrDefault(-1)
            val rawPlay = runCatching { adm.playbackDev }.getOrDefault(-2)
            val targetCap = if (rawCap >= -1) rawCap else -1
            val targetPlay = if (rawPlay == -2 || rawPlay >= 0) rawPlay else -2
            runCatching { adm.setSndDevMode(org.pjsip.pjsua2.pjsua_snd_dev_mode.PJSUA_SND_DEV_NO_IMMEDIATE_OPEN.toLong()) }
            runCatching { adm.setCaptureDev(targetCap) }
            runCatching { adm.setPlaybackDev(targetPlay) }
            runCatching { adm.setSndDevMode(0L) }
            if (!adm.sndIsActive()) {
                // Match RusTone audio::open(): if capture fails to initialize on Android HAL,
                // open playback in speaker-only mode so remote audio still plays.
                Log.w("JioCall", "PJSIP full-duplex audio device inactive; falling back to PJSUA_SND_DEV_SPEAKER_ONLY")
                runCatching {
                    adm.setSndDevMode(org.pjsip.pjsua2.pjsua_snd_dev_mode.PJSUA_SND_DEV_SPEAKER_ONLY.toLong())
                }
                speakerOnlyMode = true
            } else {
                speakerOnlyMode = false
            }
        }

        private fun isPortTransmitting(src: AudioMedia, dstPortId: Int): Boolean = runCatching {
            val listeners = src.portInfo.listeners
            (0 until listeners.size).any { i -> listeners[i] == dstPortId }
        }.getOrDefault(false)

        @Synchronized
        fun connectMedia(stopRingback: Boolean): Boolean {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || sipCall.onHold) return false
            val ep = PjsipRuntime.withEndpoint { it } ?: return false
            val callAud = findCallAudioMedia() ?: return false

            if (stopRingback) ToneGenerator.stopRingback()

            val ctrl = audioController ?: createAudioController().also {
                audioController = it
                it.acquireSession(currentSpeaker)
            }
            if (ctrl.ensureMicReady(currentSpeaker)) {
                Log.i("JioCall", "connectMedia ${sipCall.remoteNumber}: mic recovery flagged during media attach")
                mediaConnected = false
            }

            val adm = ep.audDevManager()
            ensurePlaybackSoundDeviceLocked(adm)
            val capDev = runCatching { adm.captureDevMedia }.getOrNull()
            val playDev = runCatching { adm.playbackDevMedia }.getOrNull()
            val rxBridged = playDev != null && isPortTransmitting(callAud, playDev.portId)
            val txBridged = sipCall.muted || (capDev != null && isPortTransmitting(capDev, callAud.portId))
            if (mediaConnected &&
                rxBridged &&
                txBridged &&
                adm.sndIsActive() &&
                (micTransmitting || sipCall.muted) &&
                !ctrl.needsMicRecovery()
            ) {
                return true
            }

            Log.i(
                "JioCall",
                "PJSIP connectMedia ${sipCall.remoteNumber}: callSlot=${callAud.portId} " +
                    "playSlot=${playDev?.portId} capSlot=${capDev?.portId} speaker=$currentSpeaker muted=${sipCall.muted}",
            )

            if (playDev != null) {
                runCatching {
                    callAud.startTransmit(playDev)
                    // pjsua2 names are from the bridge's side: adjustRxLevel() -> pjsua_conf_adjust_tx_level()
                    // (bridge -> port). Keep the playback sink (speaker/earpiece) at unity; the remote-voice
                    // boost is applied on the call port's receive-from-port level in applyVolumeLevels().
                    playDev.adjustRxLevel(1.0f)
                }
            }
            if (capDev != null && !sipCall.muted) {
                runCatching {
                    capDev.startTransmit(callAud)
                    micTransmitting = true
                }.onFailure { err ->
                    Log.w("JioCall", "PJSIP connectMedia cap startTransmit failed: ${err.message}")
                    micTransmitting = false
                }
            }
            runCatching { adm.outputVolume = 100L }
            applyVolumeLevels(callAud, capDev)
            val lv = runCatching { callAud.portInfo }.getOrNull()
            // ConfPortInfo swaps the names too: txLevelAdj = rx_level_adj (port -> bridge = remote voice),
            // rxLevelAdj = tx_level_adj (bridge -> port = our outgoing voice).
            Log.i(
                "JioCall",
                "PJSIP levels: callSlot=${callAud.portId} remoteVoiceGain=${lv?.txLevelAdj} outgoingVoiceGain=${lv?.rxLevelAdj} speaker=$currentSpeaker",
            )
            mediaConnected = true
            return true
        }

        @Synchronized
        private fun reopenSoundDeviceLocked(ep: Endpoint) {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || sipCall.onHold) return
            val adm = ep.audDevManager()
            val rawCap = runCatching { adm.captureDev }.getOrDefault(-1)
            val rawPlay = runCatching { adm.playbackDev }.getOrDefault(-2)
            val sndActive = runCatching { adm.sndIsActive() }.getOrDefault(false)
            val now = System.currentTimeMillis()
            if (now - lastReopenAtMs < 300L && sndActive && rawCap != -3 && rawPlay != -3 && mediaConnected) {
                applyMuteAndSpeaker()
                return
            }
            // PJSIP uses -1 (default capture), -2 (default playback), and -3 (no/invalid dev).
            val targetCap = if (rawCap >= -1) rawCap else -1
            val targetPlay = if (rawPlay == -2 || rawPlay >= 0) rawPlay else -2
            val callAud = findCallAudioMedia()
            val oldCap = runCatching { adm.captureDevMedia }.getOrNull()
            val oldPlay = runCatching { adm.playbackDevMedia }.getOrNull()
            if (callAud != null) {
                if (oldCap != null && micTransmitting) {
                    runCatching { oldCap.stopTransmit(callAud) }
                }
                if (oldPlay != null && mediaConnected) {
                    runCatching { callAud.stopTransmit(oldPlay) }
                }
                recorder?.let { rec ->
                    if (oldCap != null) runCatching { oldCap.stopTransmit(rec) }
                }
            }
            micTransmitting = false
            mediaConnected = false
            runCatching { adm.setNoDev() }
            runCatching { adm.setSndDevMode(org.pjsip.pjsua2.pjsua_snd_dev_mode.PJSUA_SND_DEV_NO_IMMEDIATE_OPEN.toLong()) }
            runCatching { adm.setCaptureDev(targetCap) }
            runCatching { adm.setPlaybackDev(targetPlay) }
            runCatching { adm.setSndDevMode(0L) }
            if (!adm.sndIsActive()) {
                Log.w("JioCall", "PJSIP reopen full-duplex inactive; falling back to PJSUA_SND_DEV_SPEAKER_ONLY")
                runCatching {
                    adm.setSndDevMode(org.pjsip.pjsua2.pjsua_snd_dev_mode.PJSUA_SND_DEV_SPEAKER_ONLY.toLong())
                }
                speakerOnlyMode = true
            } else {
                speakerOnlyMode = false
            }
            lastReopenAtMs = System.currentTimeMillis()
            audioController?.consumePendingDeviceReopen()
            val reopenedCap = runCatching { adm.captureDev }.getOrNull()
            val reopenedPlay = runCatching { adm.playbackDev }.getOrNull()
            val reopenedActive = runCatching { adm.sndIsActive() }.getOrNull()
            Log.i(
                "JioCall",
                "PJSIP reopened Android sound device (targetCap=$targetCap targetPlay=$targetPlay -> cap=$reopenedCap play=$reopenedPlay active=$reopenedActive)",
            )
            connectMedia(stopRingback = true)
            recorder?.let { rec ->
                val newCap = runCatching { adm.captureDevMedia }.getOrNull()
                if (newCap != null && !sipCall.muted && !sipCall.onHold) {
                    runCatching { newCap.startTransmit(rec) }
                }
            }
        }

        @Synchronized
        fun pauseAudioRouting(deferModeResetMs: Long = 0L) {
            val ep = PjsipRuntime.withEndpoint { it }
            if (ep != null) {
                val callAud = findCallAudioMedia()
                val capDev = runCatching { ep.audDevManager().captureDevMedia }.getOrNull()
                val playDev = runCatching { ep.audDevManager().playbackDevMedia }.getOrNull()
                if (callAud != null && capDev != null && micTransmitting) {
                    runCatching { capDev.stopTransmit(callAud) }
                }
                micTransmitting = false
                if (callAud != null && playDev != null && mediaConnected) {
                    runCatching { callAud.stopTransmit(playDev) }
                }
            } else {
                micTransmitting = false
            }
            mediaConnected = false
            audioController?.release(deferModeResetMs)
            audioController = null
        }

        fun applyUnmuteWithMicRecovery() {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || sipCall.onHold) return
            val needsBounce = ensureAudioControllerReady()
            reopenOrReapplyMic(forceReopen = needsBounce, requireActiveState = false)
        }

        private fun recoverMicAfterExternalInterruption(forceReopen: Boolean) {
            if (sipCall.state != CallState.ACTIVE || sipCall.onHold || sipCall.muted) return
            val ctrl = audioController ?: return
            val controllerFlagged = ctrl.ensureMicReady(currentSpeaker)
            reopenOrReapplyMic(forceReopen = forceReopen || controllerFlagged, requireActiveState = true)
        }

        private fun reopenOrReapplyMic(forceReopen: Boolean, requireActiveState: Boolean) {
            PjsipRuntime.withEndpoint { ep ->
                synchronized(this) {
                    val stateInvalid = if (requireActiveState) {
                        sipCall.state != CallState.ACTIVE
                    } else {
                        sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED
                    }
                    if (stateInvalid || sipCall.onHold || sipCall.muted) {
                        return@synchronized
                    }
                    val adm = ep.audDevManager()
                    if (forceReopen || !adm.sndIsActive() || !mediaConnected) {
                        reopenSoundDeviceLocked(ep)
                    } else {
                        applyMuteAndSpeaker()
                    }
                }
            }
        }

        @Synchronized
        fun applyMuteAndSpeaker() {
            PjsipRuntime.withEndpoint { ep ->
                val callAud = findCallAudioMedia() ?: return@withEndpoint
                val adm = ep.audDevManager()
                val capDev = runCatching { adm.captureDevMedia }.getOrNull()
                if (capDev != null) {
                    if (sipCall.muted || sipCall.onHold) {
                        if (micTransmitting) {
                            runCatching { capDev.stopTransmit(callAud) }
                        }
                        micTransmitting = false
                    } else if (!micTransmitting && sipCall.state != CallState.ENDED && sipCall.state != CallState.FAILED) {
                        runCatching {
                            capDev.startTransmit(callAud)
                            micTransmitting = true
                        }.onFailure { err ->
                            Log.w("JioCall", "PJSIP unmute startTransmit failed: ${err.message}")
                            micTransmitting = false
                        }
                    }
                }
                // Always update RX speaker/earpiece gain even when muted or in speaker-only mode.
                if (sipCall.state != CallState.ENDED && sipCall.state != CallState.FAILED && !sipCall.onHold) {
                    applyVolumeLevels(callAud, capDev)
                }
            }
        }

        fun setSpeakerRoute(speaker: Boolean) {
            val ctrl = synchronized(this) {
                if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return
                audioController ?: run {
                    // Do not race with dial()/answer()'s prepareAudioSession() before media exists.
                    if (!sipCall.outgoing && !sipCall.answered && !sipCall.answering) return
                    if (!mediaConnected) return
                    createAudioController().also {
                        audioController = it
                        it.acquireSession(speaker)
                    }
                }
            }
            ctrl.setSpeaker(speaker)
            PjsipRuntime.withEndpoint { ep ->
                synchronized(this) {
                    if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED || sipCall.onHold) {
                        return@withEndpoint
                    }
                    if (!mediaConnected && findCallAudioMedia() == null) return@withEndpoint
                    val adm = ep.audDevManager()
                    if (!sipCall.muted && (!adm.sndIsActive() || !mediaConnected || !micTransmitting)) {
                        reopenSoundDeviceLocked(ep)
                    } else {
                        applyMuteAndSpeaker()
                    }
                }
            }
        }

        private fun applyVolumeLevels(callAud: AudioMedia, capDev: AudioMedia?) {
            // pjsua2 AudioMedia method names are crossed relative to the C API:
            //   adjustRxLevel() -> pjsua_conf_adjust_tx_level()  = bridge -> port
            //   adjustTxLevel() -> pjsua_conf_adjust_rx_level()  = port -> bridge
            // For a call port: bridge -> port is our voice sent to the remote, and
            // port -> bridge is the remote caller's voice we hear. Earlier code boosted
            // adjustRxLevel() only, which made our outgoing voice loud and left incoming quiet.
            // Keep the microphone port at unity; boost both call directions to the same level.
            runCatching { capDev?.adjustRxLevel(1.0f) }
            runCatching { capDev?.adjustTxLevel(1.0f) }
            val voiceGain = if (currentSpeaker) PjsipRuntime.VOICE_GAIN_SPEAKER else PjsipRuntime.VOICE_GAIN_EARPIECE
            // Remote voice: call port -> bridge -> speaker/earpiece (like RusTone calls.rs:463).
            runCatching { callAud.adjustTxLevel(voiceGain) }
            // Outgoing voice: bridge -> call port -> remote.
            runCatching { callAud.adjustRxLevel(voiceGain) }
        }

        @Synchronized
        fun startWavRecording(output: File): Boolean {
            if (recorder != null) return true
            return PjsipRuntime.withEndpoint { ep ->
                val callAud = findCallAudioMedia() ?: return@withEndpoint false
                output.parentFile?.mkdirs()
                val rec = AudioMediaRecorder()
                val created = runCatching {
                    rec.createRecorder(output.absolutePath)
                    true
                }.getOrElse { err ->
                    Log.w("JioCall", "Failed to open WAV recorder at ${output.absolutePath}: ${err.message}")
                    runCatching { rec.delete() }
                    false
                }
                if (!created) return@withEndpoint false
                callAud.startTransmit(rec)
                runCatching { ep.audDevManager().captureDevMedia?.startTransmit(rec) }
                recorder = rec
                recordingFile = output
                true
            } ?: false
        }

        @Synchronized
        fun stopWavRecording(): File? {
            val rec = recorder ?: return null
            recorder = null
            val out = recordingFile
            recordingFile = null
            PjsipRuntime.withEndpoint { ep ->
                val callAud = findCallAudioMedia()
                val capDev = runCatching { ep.audDevManager().captureDevMedia }.getOrNull()
                if (callAud != null) runCatching { callAud.stopTransmit(rec) }
                if (capDev != null) runCatching { capDev.stopTransmit(rec) }
                runCatching { rec.delete() }
            }
            return out
        }

        fun readQuality(): CallQuality? {
            if (!sipCall.answered) return null
            if (qualityRefreshing.compareAndSet(false, true)) {
                scope.launch {
                    try {
                        val sampled = sampleQualityFromNative()
                        if (sampled != null) cachedQuality = sampled
                    } finally {
                        qualityRefreshing.set(false)
                    }
                }
            }
            return cachedQuality
        }

        private fun sampleQualityFromNative(): CallQuality? {
            if (!sipCall.answered || runCatching { id }.getOrDefault(-1) < 0) return null
            return PjsipRuntime.withEndpoint { ep ->
                val info = runCatching { getStreamInfo(0L) }.getOrNull() ?: return@withEndpoint null
                val stat = runCatching { getStreamStat(0L) }.getOrNull() ?: return@withEndpoint null
                val codecRaw = info.codecName.orEmpty().substringBefore('/').ifEmpty { "AMR-WB" }
                val rate = info.codecClockRate.toInt().takeIf { it > 0 } ?: 16_000
                val rx = stat.rtcp.rxStat.pkt
                val tx = stat.rtcp.txStat.pkt
                val lost = stat.rtcp.rxStat.loss
                val callAud = runCatching { getAudioMedia(-1) }.getOrNull()
                val adm = ep.audDevManager()
                val callRxLvl = runCatching { callAud?.rxLevel }.getOrNull() ?: -1L
                val callTxLvl = runCatching { callAud?.txLevel }.getOrNull() ?: -1L
                val playRxLvl = runCatching { adm.playbackDevMedia?.rxLevel }.getOrNull() ?: -1L
                val capTxLvl = runCatching { adm.captureDevMedia?.txLevel }.getOrNull() ?: -1L
                val vidSuffix = runCatching {
                    val ci = getInfo()
                    val vIdx = (0 until ci.media.size).firstOrNull { idx ->
                        val m = ci.media[idx]
                        m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                            m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                    }
                    if (vIdx != null) {
                        videoController?.refreshWindowAspectsOnceAsync()
                        val vStat = getStreamStat(vIdx.toLong())
                        " vidRx=${vStat.rtcp.rxStat.pkt} vidTx=${vStat.rtcp.txStat.pkt}"
                    } else {
                        ""
                    }
                }.getOrDefault("")
                Log.d(
                    "JioCall",
                    "PJSIP stats ${sipCall.remoteNumber}: codec=$codecRaw@$rate rx=$rx tx=$tx lost=$lost " +
                        "callRx=$callRxLvl callTx=$callTxLvl playRx=$playRxLvl capTx=$capTxLvl$vidSuffix",
                )
                val total = rx + lost
                val lossPct = if (total <= 0L) 0f else (lost * 100f / total.toFloat()).coerceIn(0f, 100f)
                val mos = if (total == 0L && tx == 0L) 4.4f else QualityEstimator.calculateMos(rx.coerceAtLeast(1), lost)
                CallQuality(
                    codec = codecRaw,
                    clockRate = rate,
                    isHdVoice = codecRaw.equals("AMR-WB", ignoreCase = true) || rate >= 16_000,
                    mos = mos,
                    packetsRx = rx,
                    packetsTx = tx,
                    lossPercent = lossPct,
                )
            }
        }

        /**
         * pjsua cannot end a call whose transport has gone away: the remote BYE
         * can never arrive, so the dialog stays CONFIRMED and the UI keeps
         * showing a live call with no audio. Silence alone is not evidence of
         * that (an IVR that plays nothing sends no RTP for tens of seconds), so
         * this watchdog waits for the endpoint's transport-state notification:
         * a drop that is not followed by a reconnect within the grace period
         * means the call is dead and must be ended locally.
         */
        /** Audio media status and rtcp rx/tx packet counts, or null if pjsua is busy. */
        private fun probeAudioProgress(): Triple<Boolean, Long, Long>? = runCatching {
            PjsipRuntime.withEndpoint {
                val ci = getInfo()
                val active = (0 until ci.media.size).any { i ->
                    ci.media[i].type == pjmedia_type.PJMEDIA_TYPE_AUDIO &&
                        ci.media[i].status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                }
                val rtcp = getStreamStat(0L).rtcp
                Triple(active, rtcp.rxStat.pkt, rtcp.txStat.pkt)
            }
        }.getOrNull()

        internal fun probeVideoProgress(): Pair<Long, Long>? = runCatching {
            PjsipRuntime.withEndpoint {
                val ci = getInfo()
                val vIdx = (0 until ci.media.size).firstOrNull { idx ->
                    val m = ci.media[idx]
                    m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                        m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE
                } ?: return@withEndpoint null
                val rtcp = getStreamStat(vIdx.toLong()).rtcp
                rtcp.rxStat.pkt to rtcp.txStat.pkt
            }
        }.getOrNull()

        /**
         * Ends a call that pjsua cannot end itself: its SIP transport went away
         * while inbound RTP also stopped. Also recovers if active unmuted audio
         * TX stops advancing. The decision logic lives in [DeadCallDetector] and
         * [AudioTxStallDetector] so it can be unit tested; this only samples pjsua.
         */
        private fun armMediaStallWatchdog() {
            if (mediaStallWatchdog?.isActive == true) return
            mediaStallWatchdog = scope.launch {
                val detector = DeadCallDetector()
                val txStallDetector = AudioTxStallDetector()
                val inboundStallDetector = InboundRtpStallDetector()
                var dropLogged = false
                while (isActive) {
                    delay(2_000L)
                    if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) break
                    val nowMs = System.currentTimeMillis()
                    val dropAt = PjsipRuntime.transportDownSinceMs
                    val droppedHere =
                        if (dropAt > 0L && transportMatches(PjsipRuntime.transportDownType)) dropAt else 0L
                    if (droppedHere == 0L) {
                        dropLogged = false
                    } else if (!dropLogged) {
                        dropLogged = true
                        Log.w("JioCall", "PJSIP transport down during ${sipCall.remoteNumber}; watching RTP")
                    }
                    val probe = probeAudioProgress()
                    val vidProbe = probeVideoProgress()
                    val totalRx = (probe?.second ?: 0L) + (vidProbe?.first ?: 0L)
                    val mediaActive = (probe?.first == true) || (vidProbe != null)
                    val dead = detector.observe(
                        nowMs = nowMs,
                        callActive = sipCall.state == CallState.ACTIVE,
                        onHold = sipCall.onHold,
                        audioActive = mediaActive,
                        transportDropAtMs = droppedHere,
                        callStartedAtMs = sipCall.startedAt,
                        rxPackets = totalRx,
                    )
                    if (dead) {
                        Log.w(
                            "JioCall",
                            "PJSIP dead call (transport dropped, no inbound RTP) on ${sipCall.remoteNumber}; " +
                                "ending call",
                        )
                        runCatching { hangupInternal(decline = false, reason = "Call ended · network lost") }
                        ensureHealthyRegistration(forceProbe = true)
                        break
                    }
                    val txStalled = txStallDetector.observe(
                        nowMs = nowMs,
                        callActive = sipCall.state == CallState.ACTIVE,
                        onHold = sipCall.onHold,
                        muted = sipCall.muted,
                        audioActive = probe?.first == true,
                        txPackets = probe?.third ?: 0L,
                    )
                    if (txStalled) {
                        Log.w(
                            "JioCall",
                            "PJSIP audio TX stalled (tx=${probe?.third}) on ${sipCall.remoteNumber}; " +
                                "reopening sound device",
                        )
                        scope.launch {
                            PjsipRuntime.withEndpoint { ep ->
                                ensureAudioControllerReady()
                                reopenSoundDeviceLocked(ep)
                            }
                        }
                    } else if (sipCall.state == CallState.ACTIVE && !sipCall.onHold && !sipCall.muted && probe?.first == true) {
                        // In speaker-only fallback there is no capture device to recover;
                        // retrying every 2 s would only spin and keep TX muted.
                        val micNeedsRecovery = !speakerOnlyMode &&
                            (!micTransmitting || audioController?.needsMicRecovery() == true)
                        if (micNeedsRecovery) {
                            Log.w(
                                "JioCall",
                                "PJSIP mic capture needs recovery (micTx=$micTransmitting) on ${sipCall.remoteNumber}",
                            )
                            scope.launch {
                                recoverMicAfterExternalInterruption(forceReopen = audioController?.needsMicRecovery() == true)
                            }
                        }
                    }
                    val inboundStalled = inboundStallDetector.observe(
                        nowMs = nowMs,
                        callActive = sipCall.state == CallState.ACTIVE,
                        onHold = sipCall.onHold,
                        audioActive = probe?.first == true,
                        videoActive = sipCall.videoActive || sipCall.wantVideo,
                        rxPackets = probe?.second ?: 0L,
                        txPackets = probe?.third ?: 0L,
                    )
                    if (inboundStalled) {
                        Log.w(
                            "JioCall",
                            "PJSIP inbound RTP rx=0 with tx=${probe?.third} on ${sipCall.remoteNumber}; " +
                                "sending one-shot REINIT_MEDIA re-INVITE",
                        )
                        reinviteForInboundRtpRecovery()
                    }
                }
            }
        }

        private fun reinviteForInboundRtpRecovery() {
            scope.launch {
                if (calls[sipCall.callId] == null ||
                    sipCall.state != CallState.ACTIVE ||
                    sipCall.onHold ||
                    sipCall.videoActive ||
                    sipCall.wantVideo
                ) {
                    return@launch
                }
                PjsipRuntime.withEndpoint {
                    runCatching {
                        val prm = CallOpParam(true).apply {
                            opt.audioCount = 1L
                            opt.videoCount = 0L
                            opt.textCount = 0L
                            opt.flag = pjsua_call_flag.PJSUA_CALL_REINIT_MEDIA.toLong() or
                                pjsua_call_flag.PJSUA_CALL_NO_MEDIA_SYNC.toLong()
                        }
                        reinvite(prm)
                    }.onFailure { err ->
                        Log.w("JioCall", "Inbound RTP recovery re-INVITE skipped/failed: ${err.message}")
                    }
                }
            }
        }

        private fun transportMatches(reportedType: String): Boolean {
            if (reportedType.isBlank()) return true
            val expected = when (account.transport) {
                Transport.TLS -> "tls"
                Transport.TCP -> "tcp"
                Transport.UDP -> "udp"
            }
            return reportedType.contains(expected, ignoreCase = true)
        }

        fun hangupInternal(decline: Boolean, reason: String) {
            if (decline) {
                sipCall.declinedByUser = true
            }
            if (runCatching { id }.getOrDefault(-1) >= 0) {
                PjsipRuntime.withEndpoint {
                    runCatching {
                        val prm = CallOpParam(true).apply {
                            if (decline) statusCode = pjsip_status_code.PJSIP_SC_DECLINE
                        }
                        hangup(prm)
                    }
                }
            }
            markEnded(CallState.ENDED, reason)
        }

        fun markEnded(targetState: CallState, reason: String) {
            // Take the recording mutex before the handle monitor (same order as
            // startRecording/stopRecording) so finalizing cannot race a stop/start.
            kotlinx.coroutines.runBlocking {
                recordingOpMutex.withLock {
                    synchronized(this) {
                        markEndedLocked(targetState, reason)
                    }
                }
            }
        }

        private fun markEndedLocked(targetState: CallState, reason: String) {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return
            mediaStallWatchdog?.cancel()
            mediaStallWatchdog = null
            sipCall.answering = false
            sipCall.videoUpgradePendingByPeer = false
            sipCall.state = targetState
            sipCall.endedAt = System.currentTimeMillis()
            if (sipCall.error == null) sipCall.error = reason
            val stoppedFile = if (sipCall.recording || isRecording) stopWavRecording() else null
            sipCall.recording = false
            val base = sipCall.recordingBaseFile
            if (base != null || stoppedFile != null) {
                sipCall.recordingPath = synchronized(sipCall.recordingFileLock) {
                    val merged = when {
                        base != null && stoppedFile != null && stoppedFile.absolutePath != base.absolutePath ->
                            CallRecorder.appendWavSegment(base, stoppedFile)
                        base != null && base.exists() && base.length() > 44L -> base
                        else -> stoppedFile
                    }
                    CallRecorder.finalizeRecordingFile(context, merged)
                }
                sipCall.recordingBaseFile = null
            }
            val playBusyEnd = !sipCall.answered && sipCall.outgoing &&
                (sipCall.failureCode == 486 || sipCall.failureCode == 600 || sipCall.failureCode == 480)
            val deferModeResetMs = when {
                !sipCall.outgoing && !sipCall.answered -> 0L
                playBusyEnd -> 1_300L
                sipCall.answered || sipCall.outgoing -> 420L
                else -> 0L
            }
            pauseAudioRouting(deferModeResetMs)
            videoController?.release()
            calls.remove(sipCall.callId)
            if (calls.isEmpty()) {
                org.pjsip.PjCamera2.SetCameraPaused(false)
            }
            notifyCallUpdate(sipCall)
            scope.launch {
                delay(500L)
                PjsipRuntime.withEndpoint { runCatching { delete() } }
            }
            if (pendingReconnectAfterCall && !hasLiveCall() && account.enabled) {
                pendingReconnectAfterCall = false
                // Run outside the call/handle locks so session and call locks cannot deadlock.
                scope.launch { start() }
            }
        }

        private fun syncVideoMediaLocked(ci: CallInfo) {
            var hasVideoLine = false
            var hasActiveVideoSlot = false
            var rawSending = false
            var anyReceiving = false
            var remoteWinId = -1
            var capDevId = -1
            val mediaVec = ci.media
            for (i in 0 until mediaVec.size) {
                val m = mediaVec[i]
                if (m.type != pjmedia_type.PJMEDIA_TYPE_VIDEO) continue
                hasVideoLine = true
                val st = m.status
                val dir = m.dir
                if (st == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE ||
                    st == pjsua_call_media_status.PJSUA_CALL_MEDIA_LOCAL_HOLD ||
                    st == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD
                ) {
                    hasActiveVideoSlot = true
                }
                if (st == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE) {
                    if ((dir and pjmedia_dir.PJMEDIA_DIR_ENCODING) != 0) rawSending = true
                    if ((dir and pjmedia_dir.PJMEDIA_DIR_DECODING) != 0) anyReceiving = true
                    if (remoteWinId < 0 && m.videoIncomingWindowId >= 0) {
                        remoteWinId = m.videoIncomingWindowId
                    }
                    if (capDevId < 0 && m.videoCapDev >= 0) {
                        capDevId = m.videoCapDev
                    }
                }
            }
            val preserveDirectVideoDuringSetup = sipCall.outgoing &&
                sipCall.offerVideoInInvite &&
                sipCall.wantVideo &&
                (!sipCall.answered || directVideoRecoveryInFlight)
            if (hasVideoLine && !hasActiveVideoSlot && sipCall.answered && !preserveDirectVideoDuringSetup) {
                peerUpgradedVideo = false
                localCameraPaused = true
                sipCall.videoRefused = true
                sipCall.wantVideo = false
                sipCall.cameraOn = false
                sipCall.videoUpgradePendingByPeer = false
            }
            if (hasActiveVideoSlot) {
                directVideoRecoveryInFlight = false
                earlyVideoDroppedBeforeConfirm = false
                sipCall.videoRefused = false
            }
            if (peerUpgradedVideo && hasActiveVideoSlot) {
                peerUpgradedVideo = false
                localCameraPaused = true
                if (rawSending) {
                    scope.launch { applyCameraState() }
                }
            }
            // PJSUA_CALL_VID_STRM_STOP_TRANSMIT leaves m.dir containing ENCODING, so preserve
            // our explicit local pause state instead of letting syncVideoMediaLocked flip cameraOn back.
            val actuallySending = hasActiveVideoSlot && rawSending && !localCameraPaused
            sipCall.videoActive = hasActiveVideoSlot
            sipCall.videoSending = actuallySending
            sipCall.videoReceiving = anyReceiving
            sipCall.videoLinePresent = hasActiveVideoSlot || preserveDirectVideoDuringSetup
            sipCall.cameraOn = actuallySending || preserveDirectVideoDuringSetup
            Log.i(
                "JioCall",
                "PJSIP video media ${sipCall.remoteNumber}: line=$hasVideoLine active=$hasActiveVideoSlot " +
                    "tx=$actuallySending(raw=$rawSending,paused=$localCameraPaused) rx=$anyReceiving win=$remoteWinId cap=$capDevId",
            )
            val ctrl = videoController ?: if (hasActiveVideoSlot || sipCall.wantVideo) {
                PjsipVideoController(this).also {
                    videoController = it
                    sipCall.videoTarget = it
                }
            } else {
                null
            }
            ctrl?.updateNativeMedia(
                remoteWinId = if (anyReceiving) remoteWinId else -1,
                capDev = if (actuallySending) capDevId else -1,
            )
            notifyCallUpdate(sipCall)
        }

        private fun recoverDirectVideoAfterConfirm() {
            scope.launch {
                delay(250L)
                var sentReinvite = false
                cameraMutex.withLock {
                    if (calls[sipCall.callId] == null ||
                        sipCall.state == CallState.ENDED ||
                        sipCall.state == CallState.FAILED ||
                        sipCall.videoActive ||
                        !directVideoRecoveryInFlight
                    ) {
                        directVideoRecoveryInFlight = false
                        return@withLock
                    }
                    localCameraPaused = false
                    org.pjsip.PjCamera2.SetCameraPaused(false)
                    val capDev = PjsipRuntime.defaultCaptureDevId
                    for (attempt in 0..3) {
                        if (calls[sipCall.callId] == null ||
                            sipCall.state == CallState.ENDED ||
                            sipCall.state == CallState.FAILED ||
                            sipCall.videoActive ||
                            !directVideoRecoveryInFlight
                        ) {
                            return@withLock
                        }
                        var errMsg: String? = null
                        val attempted = PjsipRuntime.withEndpoint {
                            val ci = runCatching { getInfo() }.getOrNull() ?: return@withEndpoint false
                            var activeIdx = -1
                            var inactiveIdx = -1
                            for (i in 0 until ci.media.size) {
                                val m = ci.media[i]
                                if (m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO) {
                                    if (m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE ||
                                        m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_LOCAL_HOLD ||
                                        m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD
                                    ) {
                                        activeIdx = i
                                        break
                                    } else if (inactiveIdx < 0) {
                                        inactiveIdx = i
                                    }
                                }
                            }
                            if (activeIdx >= 0) {
                                sentReinvite = true
                                return@withEndpoint true
                            }
                            val param = CallVidSetStreamParam().apply {
                                if (capDev >= 0) this.capDev = capDev
                                dir = pjmedia_dir.PJMEDIA_DIR_ENCODING_DECODING
                            }
                            runCatching {
                                if (inactiveIdx >= 0) {
                                    param.medIdx = inactiveIdx
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_CHANGE_DIR, param)
                                } else {
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_ADD, param)
                                }
                                true
                            }.onFailure { err ->
                                errMsg = err.message.orEmpty()
                            }.getOrDefault(false)
                        } ?: false
                        if (attempted) {
                            sentReinvite = true
                            break
                        }
                        val retryable = errMsg.orEmpty().let { msg ->
                            msg.contains("PJ_EINVALIDOP", ignoreCase = true) ||
                                msg.contains("70013") ||
                                msg.contains("PJSIP_EBUSY", ignoreCase = true) ||
                                msg.contains("171001")
                        }
                        if (!retryable || attempt == 3) break
                        delay(250L)
                    }
                    if (!sentReinvite) {
                        Log.w("JioCall", "PJSIP direct video recovery failed to send re-INVITE; falling back to audio")
                        directVideoRecoveryInFlight = false
                        PjsipRuntime.withEndpoint {
                            if (id >= 0) syncVideoMediaLocked(getInfo())
                        }
                    }
                }
                if (sentReinvite) {
                    delay(3_500L)
                    if (directVideoRecoveryInFlight &&
                        !sipCall.videoActive &&
                        sipCall.state != CallState.ENDED &&
                        sipCall.state != CallState.FAILED
                    ) {
                        Log.w("JioCall", "PJSIP direct video recovery timed out; falling back to audio")
                        directVideoRecoveryInFlight = false
                        PjsipRuntime.withEndpoint {
                            if (id >= 0) syncVideoMediaLocked(getInfo())
                        }
                    }
                }
            }
        }

        suspend fun applyCameraState() {
            cameraMutex.withLock {
                val wantOn = !localCameraPaused
                var failedOn = false
                org.pjsip.PjCamera2.SetCameraPaused(!wantOn)
                if (!wantOn) {
                    videoController?.stopPreviewSync()
                    // Give PjCamera2's slate ticker a moment to emit its first Camera-off I420 frame
                    // before forcing an IDR keyframe so the peer switches immediately without black flash.
                    delay(120L)
                }
                PjsipRuntime.withEndpoint {
                    val ci = runCatching { getInfo() }.getOrNull() ?: return@withEndpoint
                    var activeVideoIdx = -1
                    var inactiveVideoIdx = -1
                    var activeVideoDir = pjmedia_dir.PJMEDIA_DIR_NONE
                    for (i in 0 until ci.media.size) {
                        val m = ci.media[i]
                        if (m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO) {
                            if (m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_ACTIVE ||
                                m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_LOCAL_HOLD ||
                                m.status == pjsua_call_media_status.PJSUA_CALL_MEDIA_REMOTE_HOLD
                            ) {
                                activeVideoIdx = i
                                activeVideoDir = m.dir
                                break
                            } else if (inactiveVideoIdx < 0) {
                                inactiveVideoIdx = i
                            }
                        }
                    }
                    val capDev = PjsipRuntime.defaultCaptureDevId
                    runCatching {
                        if (wantOn) {
                            val param = CallVidSetStreamParam().apply {
                                if (capDev >= 0) this.capDev = capDev
                            }
                            when {
                                activeVideoIdx >= 0 && (activeVideoDir and pjmedia_dir.PJMEDIA_DIR_ENCODING) != 0 -> {
                                    param.medIdx = activeVideoIdx
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_START_TRANSMIT, param)
                                    val kfParam = CallVidSetStreamParam().apply { medIdx = activeVideoIdx }
                                    runCatching {
                                        vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_SEND_KEYFRAME, kfParam)
                                    }
                                }
                                activeVideoIdx >= 0 -> {
                                    param.medIdx = activeVideoIdx
                                    param.dir = pjmedia_dir.PJMEDIA_DIR_ENCODING_DECODING
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_CHANGE_DIR, param)
                                }
                                inactiveVideoIdx >= 0 -> {
                                    param.medIdx = inactiveVideoIdx
                                    param.dir = pjmedia_dir.PJMEDIA_DIR_ENCODING_DECODING
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_CHANGE_DIR, param)
                                }
                                else -> {
                                    param.dir = pjmedia_dir.PJMEDIA_DIR_ENCODING_DECODING
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_ADD, param)
                                }
                            }
                        } else if (activeVideoIdx >= 0) {
                            // Never call STOP_TRANSMIT: Jio IMS drops video calls on RTP silence.
                            // Keep transmitting continuously (PjCamera2 now emits the Camera-off slate)
                            // and immediately send a keyframe so the peer displays the Camera-off slate.
                            if ((activeVideoDir and pjmedia_dir.PJMEDIA_DIR_ENCODING) == 0) {
                                val param = CallVidSetStreamParam().apply {
                                    medIdx = activeVideoIdx
                                    dir = pjmedia_dir.PJMEDIA_DIR_ENCODING_DECODING
                                    if (capDev >= 0) this.capDev = capDev
                                }
                                vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_CHANGE_DIR, param)
                            } else {
                                val kfParam = CallVidSetStreamParam().apply { medIdx = activeVideoIdx }
                                runCatching {
                                    vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_SEND_KEYFRAME, kfParam)
                                }
                            }
                        }
                    }.onFailure { err ->
                        Log.w("JioCall", "PJSIP setCamera($wantOn) failed: ${err.message}")
                        if (wantOn && !localCameraPaused) {
                            failedOn = true
                        }
                    }
                    if (failedOn) {
                        localCameraPaused = true
                        sipCall.cameraOn = false
                        sipCall.wantVideo = sipCall.videoActive
                    }
                    runCatching { syncVideoMediaLocked(getInfo()) }
                }
            }
        }

        suspend fun disableVideoStream() {
            cameraMutex.withLock {
                peerUpgradedVideo = false
                localCameraPaused = true
                org.pjsip.PjCamera2.SetCameraPaused(true)
                videoController?.stopPreviewSync()
                PjsipRuntime.withEndpoint {
                    val ci = runCatching { getInfo() }.getOrNull() ?: return@withEndpoint
                    val vidIndices = (0 until ci.media.size).filter { i ->
                        val m = ci.media[i]
                        m.type == pjmedia_type.PJMEDIA_TYPE_VIDEO &&
                            m.status != pjsua_call_media_status.PJSUA_CALL_MEDIA_NONE &&
                            m.status != pjsua_call_media_status.PJSUA_CALL_MEDIA_ERROR
                    }
                    vidIndices.forEach { idx ->
                        val param = CallVidSetStreamParam().apply { medIdx = idx }
                        runCatching {
                            vidSetStream(pjsua_call_vid_strm_op.PJSUA_CALL_VID_STRM_REMOVE, param)
                        }.onFailure { err ->
                            Log.w("JioCall", "PJSIP disableVideo(idx=$idx) failed: ${err.message}")
                        }
                    }
                    runCatching { syncVideoMediaLocked(getInfo()) }
                }
            }
        }
    }

    private inner class PjsipVideoController(
        @Suppress("unused") private val callHandle: PjCallHandle,
    ) : VideoSurfaceTarget {
        private val _previewAspectState = MutableStateFlow(3f / 4f)
        private val _remoteAspectState = MutableStateFlow(3f / 4f)
        override val previewAspectState: StateFlow<Float> = _previewAspectState.asStateFlow()
        override val remoteAspectState: StateFlow<Float> = _remoteAspectState.asStateFlow()
        override val previewAspect: Float get() = _previewAspectState.value
        override val remoteAspect: Float get() = _remoteAspectState.value

        private val vLock = Any()
        private val applyLock = Any()
        private var remoteSurface: Surface? = null
        private var previewSurface: Surface? = null
        private var remoteWinId: Int = -1
        private var previewCapDev: Int = -1
        private var activeRemoteWindow: VideoWindow? = null
        private var activePreview: VideoPreview? = null
        private var attachedRemoteWinId: Int = -1
        private var attachedPreviewCapDev: Int = -1
        private var attachedRemoteSurface: Surface? = null
        private var attachedPreviewSurface: Surface? = null
        private var released = false

        override fun setRemoteSurface(surface: Surface?) {
            synchronized(vLock) {
                if (released) return
                remoteSurface = surface
            }
            if (surface == null) {
                applyRemoteSurface()
            } else {
                scope.launch { applyRemoteSurface() }
            }
        }

        override fun clearRemoteSurface(surface: Surface) {
            val shouldDetach = synchronized(vLock) {
                if (released || remoteSurface !== surface) return
                remoteSurface = null
                true
            }
            if (shouldDetach) applyRemoteSurface()
        }

        override fun setPreviewSurface(surface: Surface?) {
            synchronized(vLock) {
                if (released) return
                previewSurface = surface
            }
            if (surface == null) {
                applyPreviewSurface()
            } else {
                scope.launch { applyPreviewSurface() }
            }
        }

        override fun clearPreviewSurface(surface: Surface) {
            val shouldDetach = synchronized(vLock) {
                if (released || previewSurface !== surface) return
                previewSurface = null
                true
            }
            if (shouldDetach) applyPreviewSurface()
        }

        fun updateNativeMedia(remoteWinId: Int, capDev: Int) {
            synchronized(vLock) {
                if (released) return
                this.remoteWinId = remoteWinId
                this.previewCapDev = capDev
            }
            scope.launch {
                applyRemoteSurface()
                applyPreviewSurface()
            }
        }

        fun stopPreview() {
            synchronized(vLock) {
                previewCapDev = -1
            }
            scope.launch { applyPreviewSurface() }
        }

        fun stopPreviewSync() {
            synchronized(vLock) {
                previewCapDev = -1
            }
            applyPreviewSurface()
        }

        fun refreshWindowAspectsAsync() {
            if (released) return
            scope.launch {
                refreshWindowAspects()
                // OpenGL renderer port updates ~200ms after vstdec FMT_CHANGED; re-sample cleanly.
                delay(300L)
                refreshWindowAspects()
            }
        }

        private fun updateAspectFromSize(
            size: MediaSize?,
            target: MutableStateFlow<Float>,
            label: String,
            ignorePlaceholderSquare: Boolean = false,
        ) {
            val w = size?.w?.toFloat() ?: return
            val h = size.h.toFloat()
            if (w <= 0f || h <= 0f) return
            if (ignorePlaceholderSquare && w == 656f && h == 656f) return
            val ratio = (w / h).coerceIn(0.25f, 4f)
            if (kotlin.math.abs(target.value - ratio) > 0.01f) {
                target.value = ratio
                Log.i(
                    "JioCall",
                    "PJSIP $label aspect updated: ${w.toInt()}x${h.toInt()} (${"%.3f".format(Locale.US, ratio)})",
                )
            }
        }

        fun refreshWindowAspectsLocked() {
            val curWin: VideoWindow?
            val curPrev: VideoPreview?
            synchronized(vLock) {
                if (released) return
                curWin = activeRemoteWindow
                curPrev = activePreview
            }
            if (curWin != null) {
                updateAspectFromSize(
                    runCatching { curWin.info.size }.getOrNull(),
                    _remoteAspectState,
                    "remote",
                    ignorePlaceholderSquare = true,
                )
            }
            if (curPrev != null) {
                updateAspectFromSize(
                    runCatching { curPrev.videoWindow.info.size }.getOrNull(),
                    _previewAspectState,
                    "preview",
                )
            }
        }

        fun refreshWindowAspectsOnceAsync() {
            if (released) return
            scope.launch {
                refreshWindowAspects()
            }
        }

        private fun refreshWindowAspects() {
            synchronized(applyLock) {
                val hasTargets = synchronized(vLock) {
                    !released && (activeRemoteWindow != null || activePreview != null)
                }
                if (!hasTargets) return
                PjsipRuntime.withEndpoint {
                    refreshWindowAspectsLocked()
                }
            }
        }

        private fun clearWindowSafely(win: VideoWindow?) {
            if (win == null) return
            if (runCatching { win.info }.isSuccess) {
                val clearWh = WindowHandle().apply { setWindow(null) }
                val clearWnd = VideoWindowHandle().apply { handle = clearWh }
                runCatching { win.setWindow(clearWnd) }
            }
        }

        private fun disposeRemoteWindow(win: VideoWindow?, clearHandle: Boolean) {
            if (win == null) return
            if (clearHandle) clearWindowSafely(win)
            runCatching { win.delete() }
        }

        private fun disposePreview(prev: VideoPreview?, clearHandle: Boolean) {
            if (prev == null) return
            if (clearHandle) clearWindowSafely(runCatching { prev.videoWindow }.getOrNull())
            runCatching { prev.stop() }
            runCatching { prev.delete() }
        }

        private fun applyRemoteSurface() {
            synchronized(applyLock) {
                val winId: Int
                val surface: Surface?
                val oldWin: VideoWindow?
                val oldWinId: Int
                val oldAttached: Surface?
                synchronized(vLock) {
                    if (released) return
                    winId = remoteWinId
                    surface = remoteSurface
                    oldWin = activeRemoteWindow
                    oldWinId = attachedRemoteWinId
                    oldAttached = attachedRemoteSurface
                    if (winId >= 0 && surface != null && oldAttached === surface && oldWin != null && oldWinId == winId) {
                        return
                    }
                    activeRemoteWindow = null
                    attachedRemoteWinId = -1
                    attachedRemoteSurface = null
                }
                if (winId < 0 || surface == null || !surface.isValid) {
                    if (oldWin != null) {
                        PjsipRuntime.withEndpoint {
                            disposeRemoteWindow(oldWin, clearHandle = winId >= 0 && oldWinId == winId && oldAttached != null)
                        }
                    }
                    return
                }
                PjsipRuntime.withEndpoint {
                    disposeRemoteWindow(oldWin, clearHandle = oldWinId >= 0)
                    val vw = VideoWindow(winId)
                    val wh = WindowHandle().apply { setWindow(surface) }
                    val wnd = VideoWindowHandle().apply { handle = wh }
                    try {
                        vw.setWindow(wnd)
                        var keep = false
                        synchronized(vLock) {
                            if (!released && remoteWinId == winId && remoteSurface === surface) {
                                activeRemoteWindow = vw
                                attachedRemoteWinId = winId
                                attachedRemoteSurface = surface
                                keep = true
                            }
                        }
                        if (!keep) {
                            disposeRemoteWindow(vw, clearHandle = true)
                        } else {
                            updateAspectFromSize(
                                runCatching { vw.info.size }.getOrNull(),
                                _remoteAspectState,
                                "remote",
                                ignorePlaceholderSquare = true,
                            )
                            Log.i("JioCall", "PJSIP attached remote video winId=$winId")
                        }
                    } catch (err: Throwable) {
                        Log.w("JioCall", "PJSIP remote video setWindow($winId) failed: ${err.message}")
                        runCatching { vw.delete() }
                    }
                }
            }
        }

        private fun applyPreviewSurface() {
            synchronized(applyLock) {
                val capDev: Int
                val surface: Surface?
                val oldPrev: VideoPreview?
                val oldAttached: Surface?
                val oldCapDev: Int
                synchronized(vLock) {
                    if (released) return
                    capDev = previewCapDev
                    surface = previewSurface
                    oldPrev = activePreview
                    oldAttached = attachedPreviewSurface
                    oldCapDev = attachedPreviewCapDev
                    if (capDev >= 0 && surface != null && oldAttached === surface && oldPrev != null && oldCapDev == capDev) {
                        return
                    }
                    activePreview = null
                    attachedPreviewCapDev = -1
                    attachedPreviewSurface = null
                }
                if (capDev < 0 || surface == null || !surface.isValid) {
                    if (oldPrev != null) {
                        PjsipRuntime.withEndpoint {
                            disposePreview(oldPrev, clearHandle = capDev >= 0)
                        }
                    }
                    return
                }
                PjsipRuntime.withEndpoint {
                    disposePreview(oldPrev, clearHandle = oldCapDev >= 0)
                    val vp = VideoPreview(capDev)
                    val wh = WindowHandle().apply { setWindow(surface) }
                    val wnd = VideoWindowHandle().apply { handle = wh }
                    val prm = VideoPreviewOpParam().apply {
                        rendId = PjsipRuntime.defaultRenderDevId
                        show = true
                        window = wnd
                    }
                    try {
                        vp.start(prm)
                        runCatching { vp.videoWindow.setWindow(wnd) }
                        var keep = false
                        synchronized(vLock) {
                            if (!released && previewCapDev == capDev && previewSurface === surface) {
                                activePreview = vp
                                attachedPreviewCapDev = capDev
                                attachedPreviewSurface = surface
                                keep = true
                            }
                        }
                        if (!keep) {
                            disposePreview(vp, clearHandle = true)
                        } else {
                            updateAspectFromSize(
                                runCatching { vp.videoWindow.info.size }.getOrNull(),
                                _previewAspectState,
                                "preview",
                            )
                            Log.i("JioCall", "PJSIP started local preview capDev=$capDev")
                        }
                    } catch (err: Throwable) {
                        Log.w("JioCall", "PJSIP preview start($capDev) failed: ${err.message}")
                        runCatching { vp.delete() }
                    }
                }
            }
        }

        fun release() {
            val oldWin: VideoWindow?
            val oldPrev: VideoPreview?
            synchronized(vLock) {
                if (released) return
                released = true
                remoteSurface = null
                previewSurface = null
                attachedRemoteWinId = -1
                attachedPreviewCapDev = -1
                attachedRemoteSurface = null
                attachedPreviewSurface = null
                oldWin = activeRemoteWindow
                activeRemoteWindow = null
                oldPrev = activePreview
                activePreview = null
            }
            synchronized(applyLock) {
                PjsipRuntime.withEndpoint {
                    disposeRemoteWindow(oldWin, clearHandle = true)
                    disposePreview(oldPrev, clearHandle = true)
                }
            }
        }
    }
}
