package com.pp.jiocall.sip

import android.content.Context
import android.util.Log
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.PhoneUtils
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
import kotlinx.coroutines.launch
import org.pjsip.pjsua2.AccountConfig
import org.pjsip.pjsua2.AudioMedia
import org.pjsip.pjsua2.AudioMediaRecorder
import org.pjsip.pjsua2.AuthCredInfo
import org.pjsip.pjsua2.Call
import org.pjsip.pjsua2.CallInfo
import org.pjsip.pjsua2.CallOpParam
import org.pjsip.pjsua2.CodecFmtp
import org.pjsip.pjsua2.CodecFmtpVector
import org.pjsip.pjsua2.Endpoint
import org.pjsip.pjsua2.EpConfig
import org.pjsip.pjsua2.IpChangeParam
import org.pjsip.pjsua2.LogEntry
import org.pjsip.pjsua2.LogWriter
import org.pjsip.pjsua2.OnCallMediaStateParam
import org.pjsip.pjsua2.OnCallSdpCreatedParam
import org.pjsip.pjsua2.OnCallStateParam
import org.pjsip.pjsua2.OnIncomingCallParam
import org.pjsip.pjsua2.OnRegStateParam
import org.pjsip.pjsua2.SipHeader
import org.pjsip.pjsua2.SipHeaderVector
import org.pjsip.pjsua2.SipTxOption
import org.pjsip.pjsua2.TransportConfig
import org.pjsip.pjsua2.pjmedia_type
import org.pjsip.pjsua2.pjsip_inv_state
import org.pjsip.pjsua2.pjsip_status_code
import org.pjsip.pjsua2.pjsip_transport_type_e
import org.pjsip.pjsua2.pjsua_100rel_use
import org.pjsip.pjsua2.pjsua_call_flag
import org.pjsip.pjsua2.pjsua_call_media_status
import org.pjsip.pjsua2.pjsua_sip_timer_use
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
    private val lock = Any()
    private val loadAttempted = AtomicBoolean(false)
    @Volatile private var librariesLoaded = false
    @Volatile private var initialized = false
    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var logWriter: LogWriter? = null

    private var tlsTransportId: Int = -1
    private var tcpTransportId: Int = -1
    private var udpTransportId: Int = -1
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var lastIpChangeMs: Long = 0L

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

    fun ensureInitialized(preferredCodecs: List<String>): Endpoint? = synchronized(lock) {
        if (!isAvailable()) return@synchronized null
        endpoint?.let { ep ->
            if (initialized) {
                ensureThreadRegisteredLocked(ep)
                runCatching { configureCodecsLocked(ep, preferredCodecs) }
                return@synchronized ep
            }
        }

        return@synchronized runCatching {
            val ep = Endpoint()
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
            epConfig.uaConfig.userAgent = "JUICEJFV-1.3.32"

            epConfig.medConfig.apply {
                sndAutoCloseTime = 1
                ecTailLen = 0L // Hardware AEC via Android AudioManager MODE_IN_COMMUNICATION
                clockRate = 8_000L
                sndClockRate = 8_000L
                channelCount = 1L
                noVad = true
                sndUseSwClock = false
                sndPlayLatency = 100L
                sndRecLatency = 100L
                jbInit = 40
                jbMinPre = 20
                jbMaxPre = 80
                jbMax = 300
            }

            ep.libInit(epConfig)

            val tlsCfg = TransportConfig().apply {
                port = 0L
                tlsConfig.verifyServer = false
                tlsConfig.verifyClient = false
            }
            tlsTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TLS, tlsCfg)
            }.getOrDefault(-1)

            val tcpCfg = TransportConfig().apply { port = 0L }
            tcpTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_TCP, tcpCfg)
            }.getOrDefault(-1)

            val udpCfg = TransportConfig().apply { port = 0L }
            udpTransportId = runCatching {
                ep.transportCreate(pjsip_transport_type_e.PJSIP_TRANSPORT_UDP, udpCfg)
            }.getOrDefault(-1)

            ep.libStart()
            configureCodecsLocked(ep, preferredCodecs)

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

    fun handleNetworkChanged() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (!initialized || now - startedAtMs < 1_500L || now - lastIpChangeMs < 1_500L) {
                return
            }
            lastIpChangeMs = now
        }
        withEndpoint { ep ->
            val prm = IpChangeParam().apply { restartListener = true }
            ep.handleIpChange(prm)
            Log.i(TAG, "Notified PJSIP of network/IP change")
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
        val desired = preferredCodecs.mapNotNull { Codec.fromSetting(it) }
            .ifEmpty { listOf(Codec.AMR_WB, Codec.AMR_NB, Codec.PCMA, Codec.PCMU) }

        val list = ep.codecEnum2()
        for (i in 0 until list.size) {
            val id = list[i].codecId ?: continue
            val oldPrio = list[i].priority
            val lower = id.lowercase(Locale.US)
            val codecType = when {
                lower.contains("amr-wb") -> Codec.AMR_WB
                lower.contains("amr") -> Codec.AMR_NB
                lower.contains("pcma") -> Codec.PCMA
                lower.contains("pcmu") -> Codec.PCMU
                else -> null
            }

            val rank = if (codecType != null) desired.indexOf(codecType) else -1
            val prio: Short = when {
                rank >= 0 -> (255 - rank * 20).coerceIn(80, 255).toShort()
                codecType == Codec.PCMA -> 50
                codecType == Codec.PCMU -> 45
                else -> 0
            }
            Log.i(TAG, "Codec[$i] id=$id oldPrio=$oldPrio newPrio=$prio type=$codecType")
            runCatching { ep.codecSetPriority(id, prio) }

            if (codecType == Codec.AMR_WB || codecType == Codec.AMR_NB) {
                runCatching {
                    val param = ep.codecGetParam(id) ?: return@runCatching
                    param.info?.let { info ->
                        val bps = if (codecType == Codec.AMR_WB) 23850L else 12200L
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
                            if (codecType == Codec.AMR_NB) {
                                add(CodecFmtp().apply { name = "mode-set"; setVal("0,1,2,3,4,5,6,7") })
                            }
                        }
                        val decVec = CodecFmtpVector().apply {
                            add(CodecFmtp().apply { name = "octet-align"; setVal("1") })
                            if (codecType == Codec.AMR_NB) {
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
    @Volatile private var activeAccountKey: String = ""
    @Volatile private var credRefreshAttempted = false
    @Volatile private var pendingReconnectAfterCall = false
    private var keepAliveJob: Job? = null

    private val calls = ConcurrentHashMap<String, PjCallHandle>()
    private val deviceName: String by lazy { JioClient(context).hostname() }
    private val instanceId: String by lazy { JioRouter.instanceId(deviceName) }

    fun start() {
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

        val ep = PjsipRuntime.ensureInitialized(settings().codecs())
        if (ep == null) {
            publishReg(RegState.FAILED, "PJSIP engine failed to load", 500)
            return
        }

        publishReg(RegState.REGISTERING, null, 0)
        scope.launch {
            createOrReplaceAccount(current)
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

    fun updateAccount(updated: Account) {
        val old = account
        account = updated
        if (!updated.enabled) {
            stop(unregister = true)
            return
        }
        val endpointChanged = old.server != updated.server ||
            old.proxy != updated.proxy ||
            old.domain != updated.domain ||
            old.transport != updated.transport
        val authChanged = old.username != updated.username ||
            old.password != updated.password ||
            old.authId != updated.authId

        if (hasLiveCall() && pjAccount != null && endpointChanged) {
            pendingReconnectAfterCall = true
            return
        }
        if (pjAccount == null || endpointChanged || authChanged || registrationState == RegState.FAILED || registrationState == RegState.UNREGISTERED) {
            credRefreshAttempted = false
            start()
        } else {
            scope.launch {
                PjsipRuntime.withEndpoint {
                    runCatching { pjAccount?.setRegistration(true) }
                }
            }
        }
    }

    fun onNetworkChanged() {
        PjsipRuntime.handleNetworkChanged()
        ensureHealthyRegistration(forceProbe = true, allowOnActiveCall = true)
    }

    fun ensureHealthyRegistration(forceProbe: Boolean = false, allowOnActiveCall: Boolean = false) {
        val current = account
        if (!current.enabled || !current.isUsable()) return
        if (!allowOnActiveCall && hasLiveCall()) return
        if (pjAccount == null || registrationState == RegState.FAILED || registrationState == RegState.UNREGISTERED) {
            start()
        } else if (forceProbe) {
            scope.launch {
                PjsipRuntime.withEndpoint {
                    runCatching { pjAccount?.setRegistration(true) }
                }
            }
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
        keepAliveJob?.cancel()
        keepAliveJob = null
        calls.values.toList().forEach { handle ->
            runCatching { handle.hangupInternal(decline = false, reason = "Signed out") }
        }
        val oldAcc = synchronized(lock) {
            pjAccount.also { pjAccount = null }
        }
        if (oldAcc != null) {
            scope.launch {
                if (unregister) {
                    PjsipRuntime.withEndpoint {
                        runCatching { oldAcc.setRegistration(false) }
                    }
                    delay(150L)
                }
                PjsipRuntime.withEndpoint {
                    runCatching { oldAcc.delete() }
                }
            }
        }
        if (unregister || !account.enabled) {
            publishReg(if (account.enabled) RegState.UNREGISTERED else RegState.DISABLED, null, 0)
        }
    }

    fun isLive(callId: String): Boolean = calls.containsKey(callId)

    fun dial(rawNumber: String): SipCall? {
        val acc = pjAccount ?: return null
        val number = applyDialPlan(rawNumber.trim())
        if (number.isEmpty()) return null

        val callId = UUID.randomUUID().toString()
        val sipCall = SipCall(callId, outgoing = true, accountId = account.id, accountTitle = account.title()).apply {
            remoteNumber = number
            remoteUri = buildDialTargetUri(number)
        }

        val handle = PjCallHandle(acc, null, sipCall)
        calls[callId] = handle
        sipCall.qualityProvider = { handle.readQuality() }
        sipCall.onNativeMediaPause = { handle.pauseAudioRouting() }

        scope.launch {
            handle.prepareAudioSession()
            PjsipRuntime.withEndpoint {
                try {
                    val prm = CallOpParam(true).apply {
                        opt.audioCount = 1L
                        opt.videoCount = 0L
                        opt.textCount = 0L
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
                    if (account.hideCid) {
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

    fun answer(call: SipCall) {
        val handle = calls[call.callId] ?: return
        if (call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        if (!handle.tryMarkAnswering()) return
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
                        opt.videoCount = 0L
                        opt.textCount = 0L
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

    fun setHold(call: SipCall, hold: Boolean) {
        if (!call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) return
        val handle = calls[call.callId] ?: return
        call.onHold = hold
        call.state = if (hold) CallState.HELD else CallState.ACTIVE
        notifyCallUpdate(call)
        handle.scheduleHoldTransition(hold)
    }

    fun isRecording(callId: String): Boolean {
        val handle = calls[callId] ?: return false
        return handle.sipCall.recording || handle.isRecording
    }

    fun startRecording(call: SipCall): File? {
        val handle = calls[call.callId] ?: return null
        val file = CallRecorder.createRecordingFile(context, call.remoteNumber, call.outgoing)
        call.recording = true
        call.recordingPath = file.absolutePath
        notifyCallUpdate(call)
        scope.launch {
            val ok = handle.startWavRecording(file)
            if (!ok && call.recording) {
                call.recording = false
                call.recordingPath = ""
                notifyCallUpdate(call)
            }
        }
        return file
    }

    fun stopRecording(call: SipCall): File? {
        val handle = calls[call.callId] ?: return null
        val existing = call.recordingPath?.takeIf { it.isNotEmpty() }?.let { File(it) }
        call.recording = false
        notifyCallUpdate(call)
        scope.launch {
            val file = handle.stopWavRecording()
            val resolved = if (file != null && file.exists() && file.length() > 44) file.absolutePath else ""
            if (call.recordingPath != resolved) {
                call.recordingPath = resolved
                notifyCallUpdate(call)
            }
        }
        return existing
    }

    private fun createOrReplaceAccount(cfgAccount: Account) {
        PjsipRuntime.withEndpoint {
            synchronized(accountCreateLock) {
                val key = buildAccountKey(cfgAccount)
                if (pjAccount != null && activeAccountKey == key &&
                    (registrationState == RegState.REGISTERED || registrationState == RegState.REGISTERING)
                ) {
                    return@withEndpoint
                }

                val prev = synchronized(lock) { pjAccount.also { pjAccount = null; activeAccountKey = "" } }
                if (prev != null) {
                    runCatching { prev.setRegistration(false) }
                    runCatching { prev.delete() }
                }

                val accCfg = AccountConfig()
                val display = cfgAccount.displayName.trim()
                val baseUri = cfgAccount.sipUri()
                accCfg.idUri = when {
                    cfgAccount.hideCid -> "<sip:anonymous@anonymous.invalid>"
                    display.isNotEmpty() -> "\"$display\" <$baseUri>"
                    else -> "<$baseUri>"
                }

                val trSuffix = transportSuffix(cfgAccount.transport)
                val serverRaw = cfgAccount.server.trim()
                if (serverRaw.isNotEmpty()) {
                    val (sHost, sPort) = splitHostPort(serverRaw, cfgAccount.defaultPort())
                    val regHost = if (sPort != cfgAccount.defaultPort() && sPort > 0) "${formatHost(sHost)}:$sPort" else formatHost(sHost)
                    accCfg.regConfig.registrarUri = "sip:$regHost$trSuffix"
                    accCfg.regConfig.timeoutSec = cfgAccount.registerRefresh.coerceIn(60, 3_600).toLong()
                    accCfg.regConfig.registerOnAdd = true
                } else {
                    accCfg.regConfig.registerOnAdd = false
                }

                for (rawProxy in cfgAccount.proxies()) {
                    val (pHost, pPort) = splitHostPort(rawProxy, cfgAccount.defaultPort())
                    if (pHost.isNotBlank()) {
                        accCfg.sipConfig.proxies.add("sip:${formatHost(pHost)}:$pPort$trSuffix;lr")
                    }
                }
                val tid = PjsipRuntime.transportIdFor(cfgAccount.transport)
                if (tid >= 0) {
                    accCfg.sipConfig.transportId = tid
                }

                if (cfgAccount.password.isNotEmpty() || cfgAccount.authUser().isNotEmpty()) {
                    accCfg.sipConfig.authCreds.add(
                        AuthCredInfo("Digest", "*", cfgAccount.authUser(), 0, cfgAccount.password),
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
                        ";+u.jio.jfv;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+g.gsma.rcs.telephony=\"none\""
                }

                accCfg.callConfig.prackUse = pjsua_100rel_use.PJSUA_100REL_OPTIONAL
                accCfg.callConfig.timerUse = pjsua_sip_timer_use.PJSUA_SIP_TIMER_OPTIONAL
                accCfg.callConfig.timerMinSESec = 90L
                accCfg.callConfig.timerSessExpiresSec = 1800L

                accCfg.natConfig.sipOutboundUse = 1
                accCfg.natConfig.sipOutboundInstanceId = "<$instanceId>"
                accCfg.natConfig.udpKaIntervalSec = cfgAccount.keepAlive.coerceIn(0, 300).toLong()
                accCfg.natConfig.sdpNatRewriteUse = 1
                accCfg.natConfig.mediaStunUse = 0
                accCfg.natConfig.sipStunUse = 0

                accCfg.mediaConfig.transportConfig.publicAddress = ""
                accCfg.mediaConfig.transportConfig.boundAddress = ""
                accCfg.mediaConfig.transportConfig.port = 52_000L
                accCfg.mediaConfig.transportConfig.portRange = 200L
                accCfg.mediaConfig.srtpUse = pjmedia_srtp_use.PJMEDIA_SRTP_DISABLED
                accCfg.mediaConfig.streamKaEnabled = true
                accCfg.mediaConfig.lockCodecEnabled = false

                val wrapper = InnerAccount()
                synchronized(lock) {
                    pjAccount = wrapper
                    activeAccountKey = key
                }
                try {
                    wrapper.create(accCfg, true)
                } catch (t: Throwable) {
                    synchronized(lock) {
                        if (pjAccount === wrapper) {
                            pjAccount = null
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
        acct.transport.name,
        acct.displayName,
        acct.hideCid.toString(),
        acct.registerRefresh.toString(),
        acct.keepAlive.toString(),
    ).joinToString("|")

    private fun hasLiveCall(): Boolean = calls.values.any {
        val st = it.sipCall.state
        st != CallState.ENDED && st != CallState.FAILED
    }

    private fun buildDialTargetUri(number: String): String {
        val domain = account.dialHost()
        val base = if (number.contains('@')) "sip:$number" else "sip:$number@$domain"
        val tr = transportSuffix(account.transport)
        return if (base.contains("transport=", true)) "<$base>" else "<$base$tr>"
    }

    private fun transportSuffix(t: Transport): String = when (t) {
        Transport.UDP -> ""
        Transport.TCP -> ";transport=tcp"
        Transport.TLS -> ";transport=tls"
    }

    private fun formatHost(host: String): String =
        if (host.contains(':') && !host.startsWith('[')) "[$host]" else host

    private fun isJioAccount(acct: Account): Boolean =
        acct.provisioning != null ||
            acct.domain.contains("jio", ignoreCase = true) ||
            acct.server.contains("jio", ignoreCase = true)

    private fun publishReg(state: RegState, reason: String?, code: Int) {
        registrationState = state
        dispatchCallback { onRegistration(state, reason, code) }
    }

    private inner class InnerAccount : PjAccount() {
        override fun onRegState(prm: OnRegStateParam?) {
            val code = prm?.code ?: 0
            val reason = prm?.reason
            Log.i("JioCall", "PJSIP onRegState for ${account.title()}: code=$code reason=$reason")
            when {
                code in 200..299 -> {
                    credRefreshAttempted = false
                    publishReg(RegState.REGISTERED, null, code)
                }
                code in 400..499 && (code == 401 || code == 403 || code == 407) &&
                    account.provisioning != null && !credRefreshAttempted -> {
                    credRefreshAttempted = true
                    publishReg(RegState.REGISTERING, "Refreshing router credentials…", code)
                    scope.launch {
                        runCatching { onCredentialRefreshRequested?.invoke(account.id, true) }
                    }
                }
                code >= 300 -> publishReg(RegState.FAILED, reason ?: "SIP $code", code)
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

                if (cfg.dnd) {
                    handle.hangup(CallOpParam(true).apply { statusCode = pjsip_status_code.PJSIP_SC_BUSY_HERE })
                    scope.launch { delay(400L); PjsipRuntime.withEndpoint { runCatching { handle.delete() } } }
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
                    handle.answer(
                        CallOpParam(true).apply {
                            statusCode = pjsip_status_code.PJSIP_SC_MOVED_TEMPORARILY
                            reason = "Moved Temporarily"
                            txOption = fwdTx
                        },
                    )
                    scope.launch { delay(400L); PjsipRuntime.withEndpoint { runCatching { handle.delete() } } }
                    return
                }
                val hasAnswered = calls.values.any { it.sipCall.answered }
                if (hasAnswered && !cfg.callWaiting) {
                    handle.hangup(CallOpParam(true).apply { statusCode = pjsip_status_code.PJSIP_SC_BUSY_HERE })
                    scope.launch { delay(400L); PjsipRuntime.withEndpoint { runCatching { handle.delete() } } }
                    return
                }

                calls[earlyCall.callId] = handle
                earlyCall.qualityProvider = { handle.readQuality() }
                earlyCall.onNativeMediaPause = { handle.pauseAudioRouting() }

                handle.answer(CallOpParam(true).apply { statusCode = pjsip_status_code.PJSIP_SC_RINGING })
                notifyIncoming(earlyCall)
                notifyCallUpdate(earlyCall)
            } catch (e: Exception) {
                Log.e("JioCall", "Error handling PJSIP incoming call: ${e.message}", e)
                calls.remove(earlyCall.callId)
                scope.launch { PjsipRuntime.withEndpoint { runCatching { handle.delete() } } }
            }
        }
    }

    private inner class PjCallHandle : Call {
        val sipCall: SipCall
        private var audioController: CallAudioController? = null
        @Volatile private var recorder: AudioMediaRecorder? = null
        @Volatile private var recordingFile: File? = null
        @Volatile private var mediaConnected = false
        @Volatile private var micTransmitting = false
        @Volatile private var cachedQuality: CallQuality? = null
        private val qualityRefreshing = AtomicBoolean(false)
        private val answerRequested = AtomicBoolean(false)
        private val holdLock = Any()
        private var holdJob: Job? = null
        @Volatile private var lastReopenAtMs: Long = 0L
        val isRecording: Boolean get() = recorder != null

        fun tryMarkAnswering(): Boolean = answerRequested.compareAndSet(false, true)

        fun scheduleHoldTransition(hold: Boolean) {
            synchronized(holdLock) {
                holdJob?.cancel()
                val job = scope.launch {
                    val myJob = coroutineContext[Job]
                    if (!hold) {
                        prepareAudioSession()
                    }
                    var lastErr: Throwable? = null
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
                                        opt.videoCount = 0L
                                        opt.flag = pjsua_call_flag.PJSUA_CALL_UNHOLD.toLong()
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
                    } else if (!hold && sipCall.onHold == false &&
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

        override fun onCallSdpCreated(prm: OnCallSdpCreatedParam?) {
            val sdp = prm?.sdp ?: return
            val whole = sdp.wholeSdp ?: return
            if (whole.contains("a=X-nat:0")) {
                sdp.wholeSdp = whole.replace("a=X-nat:0\r\n", "").replace("a=X-nat:0\n", "")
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
                    connectMedia(stopRingback = true)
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
                    if (settings().autoRecord && !sipCall.recording) {
                        scope.launch { startRecording(sipCall) }
                    }
                    notifyCallUpdate(sipCall)
                }
                pjsip_inv_state.PJSIP_INV_STATE_DISCONNECTED -> {
                    ToneGenerator.stopRingback()
                    val endReason = if (code >= 400 && code != 487) {
                        "Call failed ($code ${reason.ifEmpty { "Ended" }})"
                    } else {
                        reason.ifEmpty { "Call ended" }
                    }
                    val targetState = if (code >= 400 && sipCall.startedAt == 0L && code != 487 && code != 486) {
                        CallState.FAILED
                    } else {
                        CallState.ENDED
                    }
                    markEnded(targetState, endReason)
                }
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
            if (hasRemoteActive && !sipCall.onHold) {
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

        @Synchronized
        fun prepareAudioSession() {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return
            val existing = audioController
            if (existing != null) {
                existing.ensureMicReady(currentSpeaker)
                return
            }
            CallService.awaitMicrophoneForeground(context)
            createAudioController().also {
                audioController = it
                it.acquireSession(currentSpeaker)
            }
        }

        @Synchronized
        private fun ensureAudioControllerReady(): Boolean {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return false
            val existing = audioController
            if (existing != null) {
                return existing.ensureMicReady(currentSpeaker)
            }
            CallService.awaitMicrophoneForeground(context)
            createAudioController().also {
                audioController = it
                it.acquireSession(currentSpeaker)
            }
            return false
        }

        private fun findCallAudioMedia(): AudioMedia? {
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
            ctrl.setSpeaker(currentSpeaker)

            val adm = ep.audDevManager()
            val capDev = runCatching { adm.captureDevMedia }.getOrNull()
            val playDev = runCatching { adm.playbackDevMedia }.getOrNull()

            Log.i(
                "JioCall",
                "PJSIP connectMedia ${sipCall.remoteNumber}: callSlot=${callAud.portId} " +
                    "playSlot=${playDev?.portId} capSlot=${capDev?.portId} speaker=$currentSpeaker muted=${sipCall.muted}",
            )

            if (playDev != null) {
                runCatching {
                    callAud.startTransmit(playDev)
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
            runCatching { adm.inputVolume = 100L }
            applyVolumeLevels(callAud, capDev)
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
            runCatching { adm.setCaptureDev(targetCap) }
            runCatching { adm.setPlaybackDev(targetPlay) }
            runCatching { adm.setSndDevMode(0L) }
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
        fun pauseAudioRouting() {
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
            audioController?.release()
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
                val capDev = runCatching { adm.captureDevMedia }.getOrNull() ?: return@withEndpoint
                if (sipCall.muted || sipCall.onHold) {
                    if (micTransmitting) {
                        runCatching { capDev.stopTransmit(callAud) }
                    }
                    micTransmitting = false
                } else {
                    if (!micTransmitting && sipCall.state != CallState.ENDED && sipCall.state != CallState.FAILED) {
                        runCatching {
                            capDev.startTransmit(callAud)
                            micTransmitting = true
                        }.onFailure { err ->
                            Log.w("JioCall", "PJSIP unmute startTransmit failed: ${err.message}")
                            micTransmitting = false
                        }
                    }
                    runCatching { adm.inputVolume = 100L }
                    applyVolumeLevels(callAud, capDev)
                }
            }
        }

        fun setSpeakerRoute(speaker: Boolean) {
            audioController?.setSpeaker(speaker)
            PjsipRuntime.withEndpoint { ep ->
                val callAud = findCallAudioMedia() ?: return@withEndpoint
                val capDev = runCatching { ep.audDevManager().captureDevMedia }.getOrNull()
                applyVolumeLevels(callAud, capDev)
            }
        }

        private fun applyVolumeLevels(callAud: AudioMedia, capDev: AudioMedia?) {
            runCatching { capDev?.adjustTxLevel(1.5f) }
            runCatching { callAud.adjustTxLevel(if (currentSpeaker) 1.5f else 1.1f) }
            runCatching { callAud.adjustRxLevel(1.4f) }
        }

        @Synchronized
        fun startWavRecording(output: File): Boolean {
            if (recorder != null) return true
            return PjsipRuntime.withEndpoint { ep ->
                val callAud = findCallAudioMedia() ?: return@withEndpoint false
                val rec = AudioMediaRecorder()
                rec.createRecorder(output.absolutePath)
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
            if (!sipCall.answered) return null
            return PjsipRuntime.withEndpoint { ep ->
                val info = getStreamInfo(0L)
                val stat = getStreamStat(0L)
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
                Log.d(
                    "JioCall",
                    "PJSIP stats ${sipCall.remoteNumber}: codec=$codecRaw@$rate rx=$rx tx=$tx lost=$lost " +
                        "callRx=$callRxLvl callTx=$callTxLvl playRx=$playRxLvl capTx=$capTxLvl",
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

        fun hangupInternal(decline: Boolean, reason: String) {
            if (decline) {
                sipCall.declinedByUser = true
            }
            PjsipRuntime.withEndpoint {
                runCatching {
                    val prm = CallOpParam(true).apply {
                        if (decline) statusCode = pjsip_status_code.PJSIP_SC_DECLINE
                    }
                    hangup(prm)
                }
            }
            markEnded(CallState.ENDED, reason)
        }

        @Synchronized
        fun markEnded(targetState: CallState, reason: String) {
            if (sipCall.state == CallState.ENDED || sipCall.state == CallState.FAILED) return
            sipCall.answering = false
            sipCall.state = targetState
            sipCall.endedAt = System.currentTimeMillis()
            if (sipCall.error == null) sipCall.error = reason
            if (sipCall.recording) {
                val f = stopWavRecording()
                sipCall.recording = false
                sipCall.recordingPath = if (f != null && f.exists() && f.length() > 44) f.absolutePath else ""
            }
            pauseAudioRouting()
            calls.remove(sipCall.callId)
            notifyCallUpdate(sipCall)
            scope.launch {
                delay(500L)
                PjsipRuntime.withEndpoint { runCatching { delete() } }
            }
            if (pendingReconnectAfterCall && !hasLiveCall() && account.enabled) {
                pendingReconnectAfterCall = false
                start()
            }
        }
    }
}
