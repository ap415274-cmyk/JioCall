package com.pp.jiocall.sip

import android.content.Context
import android.util.Log
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.Transport
import com.pp.jiocall.data.splitHostPort
import com.pp.jiocall.jio.JioClient
import com.pp.jiocall.jio.JioRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class RegState { DISABLED, REGISTERING, REGISTERED, FAILED, UNREGISTERED }

enum class CallState { DIALING, RINGING, ACTIVE, HELD, ENDED, FAILED }

/** One call, incoming or outgoing. */
class SipCall internal constructor(
    val callId: String,
    val outgoing: Boolean,
    val accountId: Long,
    val accountTitle: String,
) {
    var remoteNumber: String = ""
    var remoteName: String = ""
    var remoteUri: String = ""
    var state: CallState = if (outgoing) CallState.DIALING else CallState.RINGING
    var muted: Boolean = false
    var onHold: Boolean = false
    var recording: Boolean = false
    var recordingPath: String? = null
    internal var recordingBaseFile: java.io.File? = null
    internal val recordingFileLock = Any()
    internal val recordingGen = java.util.concurrent.atomic.AtomicLong(0L)
    var startedAt: Long = 0L
    var endedAt: Long = 0L
    var error: String? = null
    /** The SIP status that ended the call before it connected (0 when unknown). */
    @Volatile var failureCode: Int = 0
    /** The number as the user dialled it, so a refused video call can be redialled as a voice call. */
    internal var dialedNumber: String = ""
    @Volatile
    var declinedByUser: Boolean = false

    internal var localTag: String = randomTag(8)
    internal var remoteTag: String? = null
    internal var remoteTarget: String = ""
    internal var inviteCseq: Long = 1L
    /** Via branch of the initial INVITE, to tell retransmissions from forked requests. */
    internal var inviteBranch: String? = null
    internal var dialogCseq: Long = 1L
    internal var branch: String = ""
    internal var media: RtpAudio? = null
    internal var pendingInvite: SipMessage? = null
    @Volatile internal var latestRemoteSdp: String? = null
    /** Bumped whenever a newer remote SDP is stored; stale media coroutines compare it. */
    @Volatile internal var sdpEpoch: Long = 0L
    internal var lastInvite: String? = null
    internal var authChallenge: Digest.Challenge? = null
    internal var authChallengeIsProxy: Boolean = false
    internal var authNonceCount: Int = 0
    internal var inviteAuthAttempts: Int = 0
    internal var recoveryAttempts: Int = 0
    @Volatile
    internal var preparingInvite: Boolean = false
    @Volatile
    internal var gotSipResponse: Boolean = false
    internal var confirmed: Boolean = false
    /** CSeq and branch of the most recent re-INVITE sent for hold/unhold. */
    internal var holdCseq: Long = 0L
    internal var holdBranch: String = ""
    internal var holdTargetState: Boolean = false
    internal var localUri: String = ""
    internal var activeCodec: Codec? = null
    internal var reInvitePendingOffer: Boolean = false
    @Volatile
    internal var answering: Boolean = false
    @Volatile
    internal var hasEarlyMedia: Boolean = false
    @Volatile
    internal var supportsRfc2833: Boolean = true
    internal var qualityProvider: (() -> CallQuality?)? = null
    internal var onNativeMediaPause: (() -> Unit)? = null

    // ---- video
    /** The call's video media, once the call uses any. */
    internal var videoMedia: VideoMedia? = null
    internal var videoTarget: VideoSurfaceTarget? = null
    internal var videoPendingRemote: Sdp.VideoRemote? = null
    /** The user wanted a video call (offered video, or answered with video). */
    @Volatile var wantVideo: Boolean = false

    /** Puts `m=video` in the outgoing offer itself instead of adding it after the answer. */
    @Volatile var offerVideoInInvite: Boolean = false
    @Volatile internal var earlyVideoDroppedBeforeConfirm: Boolean = false
    @Volatile internal var remoteContactHasVideo: Boolean = false
    @Volatile internal var directVideoRecoveryAttempted: Boolean = false

    /** The video offer in flight went out as an UPDATE (no ACK is owed for it). */
    @Volatile var videoOfferIsUpdate: Boolean = false
    @Volatile var videoActive: Boolean = false
    @Volatile var videoSending: Boolean = false
    @Volatile var videoReceiving: Boolean = false
    /** The peer's offer had a usable `m=video` line ("Answer with video"). */
    @Volatile var videoOfferedByPeer: Boolean = false
    /** The peer added video mid-call to an audio call; awaiting user camera/audio choice. */
    @Volatile var videoUpgradePendingByPeer: Boolean = false
    /** An `m=video` line exists in the dialog, even if it was rejected with port 0. */
    @Volatile var videoLinePresent: Boolean = false
    /**
     * The peer answered `m=video 0`. RFC 3264 keeps a rejected stream rejected
     * for the rest of the dialog, so video is only offered again if the user
     * taps the camera (which clears this) — never automatically.
     */
    @Volatile var videoRefused: Boolean = false
    @Volatile var cameraOn: Boolean = false
    @Volatile var videoPayloadType: Int = H264.PT
    internal var videoRemoteHost: String = ""
    internal var videoRemotePort: Int = 0
    internal var videoCseq: Long = 0L
    internal var videoBranch: String = ""

    // ---- RFC 4028 session timer
    /** Expiry the network asked for, in seconds (0 = the dialog has no timer). */
    internal var sessionExpiresSec: Int = 0
    /** True when the network made us the refresher (`refresher=uac`). */
    internal var sessionTimerOurs: Boolean = false
    /** CSeq and branch of a session-refresh re-INVITE in flight. */
    internal var sessionCseq: Long = 0L
    internal var sessionBranch: String = ""
    internal var sessionTimerJob: Job? = null
    /** The signalling connection died under a live dialog and it must be re-homed. */
    @Volatile internal var dialogOrphaned: Boolean = false

    val answered: Boolean get() = state == CallState.ACTIVE || state == CallState.HELD
}

/**
 * The SIP user agent for one account: registration, calls and the audio that
 * belongs to them.
 */
class SipAccount(
    private val context: Context,
    initial: Account,
    private val settings: () -> AppSettings,
    private val onRegistration: (SipAccount, RegState, String?, Int) -> Unit,
    private val onIncoming: (SipAccount, SipCall) -> Unit,
    private val onCallUpdate: (SipAccount, SipCall) -> Unit,
    private val onCredentialRefreshRequested: (suspend (accountId: Long, force: Boolean) -> Unit)? = null,
) {
    /** The last saved account; swapped in place when only its credentials moved. */
    var account: Account = initial
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val calls = ConcurrentHashMap<String, SipCall>()
    private data class TerminatedInvite(
        val code: Int,
        val reason: String,
        val localTag: String,
        val atMs: Long,
    )
    private data class CancelledInvite(
        val callId: String,
        val remoteUri: String,
        val remoteTarget: String,
        val localTag: String,
        val localUri: String,
        val inviteCseq: Long,
        val atMs: Long,
    )
    private val terminatedInvites = ConcurrentHashMap<String, TerminatedInvite>()
    private val cancelledInvites = ConcurrentHashMap<String, CancelledInvite>()
    /** Timer-G retransmission jobs for final non-2xx responses, keyed by Call-ID. */
    private val finalResponseRetransmitJobs = ConcurrentHashMap<String, Job>()
    @Volatile
    private var transport: SipTransport? = null

    private val deviceName: String by lazy { JioClient(context).hostname() }
    private val instanceId: String by lazy { JioRouter.instanceId(deviceName) }
    private val debugLogEnabled: Boolean by lazy {
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private var regCallId = randomTag(16)
    private var regTag = randomTag(8)
    private val regCseq = AtomicLong(0L)
    private var regChallenge: Digest.Challenge? = null
    private var regChallengeIsProxy = false
    private var regNonceCount = 0
    private var regAuthAttempts = 0
    private var regJob: Job? = null
    private var keepAliveJob: Job? = null
    private var restartJob: Job? = null
    private var registerWatchdog: Job? = null
    private var failures = 0
    private var grantedExpires = 300
    @Volatile
    private var lastRegisterOkMs = 0L
    @Volatile
    private var connectStartedMs = 0L
    @Volatile
    private var lastRegisterProbeMs = 0L
    @Volatile
    private var awaitingRegisterReply = false
    @Volatile
    private var lastRegCode = 0
    @Volatile
    private var pendingReconnectAfterCall = false
    @Volatile
    private var registration = RegState.DISABLED
    private val cseq = AtomicLong(System.currentTimeMillis() % 100_000)
    @Volatile
    private var discoveredPublicAddr: String? = null

    val registrationState: RegState get() = registration

    /**
     * Calls run on the native engine, exactly like RusTone: the `libpjsua2.so`
     * in `jniLibs` is the jf-landline build, whose pjmedia is compiled without
     * assertions, so the AMR-NB decoder no longer aborts the process and Jio's
     * AMR-only trunks can be served by pjsua2.
     *
     * The pure-Kotlin stack (SDP/RTP/MediaCodec) stays for the one thing the
     * bundled native library cannot do: video, because there is no libopenh264
     * in the bundle for pjmedia. A video call hands the account to it and the
     * native session takes the account back when that call ends.
     */
    private val nativeEngineAvailable: Boolean by lazy { PjsipRuntime.isAvailable() }

    /** Native PJSIP session, or null while the Kotlin stack owns the account. */
    @Volatile
    private var pjsip: PjsipAccountSession? = null

    /** The Kotlin stack borrowed the account for a video call and must hand it back. */
    @Volatile
    private var returnToNativeAfterVideo = false

    /** REGISTER expiry used for this account: Jio accounts always ask for 300 s,
     *  like RusTone, even when an older saved account still says 3600. */
    private fun registerRefreshSeconds(): Int =
        account.registerRefresh.coerceIn(60, if (account.isJio()) 300 else 3_600)

    private fun newNativeSession(startNow: Boolean = false): PjsipAccountSession? {
        if (!nativeEngineAvailable) return null
        val session = PjsipAccountSession(
            context = context,
            initial = account,
            settings = settings,
            applyDialPlan = ::applyDialPlan,
            onRegistration = { state, reason, code ->
                registration = state
                onRegistration(this, state, reason, code)
            },
            onIncoming = { call -> onIncoming(this, call) },
            onCallUpdate = { call -> onCallUpdate(this, call) },
            onCredentialRefreshRequested = onCredentialRefreshRequested,
        )
        if (startNow) session.start()
        return session
    }

    init {
        pjsip = newNativeSession()
    }

    /**
     * Gives the account to the Kotlin stack for a video call: the native session
     * unregisters, and [endCall] brings pjsua2 back once the call is over.
     */
    private fun handOverToKotlinForVideo() {
        val session = pjsip ?: return
        pjsip = null
        returnToNativeAfterVideo = true
        Log.i("JioCall", "video call: handing ${account.title()} to the built-in RTP stack")
        scope.launch(Dispatchers.IO) {
            runCatching { session.stop(unregister = true) }
            // `pjsip` is null now, so this brings the Kotlin stack up (connect +
            // REGISTER) and the dial's recovery path waits for it.
            runCatching { start() }
        }
    }

    /** RusTone's engine again, once the video call that borrowed the account is done. */
    private fun restoreNativeAfterVideo() {
        if (!returnToNativeAfterVideo) return
        if (pjsip != null || !nativeEngineAvailable) return
        if (hasProtectedLiveCall() || calls.isNotEmpty()) return
        returnToNativeAfterVideo = false
        Log.i("JioCall", "video call over: ${account.title()} back on the native PJSIP engine")
        start()
    }

    fun start() {
        // While a video call borrows the account `pjsip` stays null on purpose:
        // starting the native session here would take it straight back.
        val native = pjsip ?: if (returnToNativeAfterVideo) null else newNativeSession()?.also { pjsip = it }
        native?.let {
            it.start()
            return
        }
        if (!account.isUsable()) {
            publish(RegState.FAILED, "Enter a username and a server")
            return
        }
        val (host, port) = account.signallingTarget()
        if (host.isEmpty()) {
            publish(RegState.FAILED, "Enter a server")
            return
        }
        if (transport?.let { !it.isClosed() } == true && hasProtectedLiveCall()) {
            Log.i("JioCall", "Deferring transport reconnect for ${account.title()} until active call finishes")
            pendingReconnectAfterCall = true
            reregisterInPlaceOnLiveTransport()
            return
        }
        val connection: SipTransport = synchronized(stateLock) {
            restartJob?.cancel()
            restartJob = null
            transport?.close()
            transport = null
            regCallId = "callid_" + System.currentTimeMillis() + "_" + randomTag(8)
            regTag = randomTag(8)
            regCseq.set(0L)
            regChallenge = null
            regChallengeIsProxy = false
            regNonceCount = 0
            regAuthAttempts = 0
            publish(RegState.REGISTERING, null)
            lastRegCode = 0
            lastRegisterOkMs = 0L
            connectStartedMs = elapsedOrWallMs()
            awaitingRegisterReply = false
            lateinit var created: SipTransport
            created = SipTransport(
                transport = account.transport,
                host = host,
                port = port,
                onMessage = ::handle,
                onClosed = { reason -> dropConnection(reason, created) },
                debugLogging = debugLogEnabled,
            )
            transport = created
            created
        }
        scope.launch {
            runCatching { connection.connect() }
                .onFailure { dropConnection(it.message ?: "Cannot reach $host", connection) }
                .onSuccess {
                    if (transport === connection) {
                        sendRegister(registerRefreshSeconds())
                        armRegisterWatchdog()
                    } else {
                        connection.close()
                    }
                }
        }
        if (keepAliveJob?.isActive != true) startKeepAlive()
    }

    /**
     * Re-evaluates the signalling socket when Android reports network/Wi-Fi readiness or IP changes
     * (e.g. shortly after device reboot when Wi-Fi associates to JioFiber).
     */
    fun onNetworkChanged() {
        pjsip?.let {
            it.onNetworkChanged()
            return
        }
        ensureHealthyRegistration(forceProbe = true, allowOnActiveCall = true)
    }

    /**
     * Verifies registration freshness and TCP/TLS socket health after Doze sleep, network hops,
     * or foreground resume so long-lived idle sessions do not leave stale registrations behind.
     */
    fun ensureHealthyRegistration(forceProbe: Boolean = false, allowOnActiveCall: Boolean = false) {
        pjsip?.let {
            it.ensureHealthyRegistration(forceProbe, allowOnActiveCall)
            return
        }
        if (!account.enabled || !account.isUsable()) return
        if (!allowOnActiveCall && calls.values.any { it.answered || it.state == CallState.DIALING || it.state == CallState.RINGING }) {
            transport?.keepAlive()
            return
        }
        val activeIps = activeInterfaceIps()
        val (connection, state) = synchronized(stateLock) { transport to registration }
        val needsRegistrar = account.server.trim().isNotEmpty()
        val localIp = connection?.let { normalizeIp(it.localIp) }.orEmpty()
        val isLoopbackLocal = localIp == "::1" || localIp == "0:0:0:0:0:0:0:1" || localIp.startsWith("127.")
        // When a VPN starts or stops, the kernel picks a new source IP for the route to
        // the proxy/server. Reconnect so REGISTER, Contact and SDP carry that IP.
        val (targetHost, targetPort) = account.signallingTarget()
        val routeIp = if (localIp.isNotEmpty() && !isLoopbackLocal) {
            LocalAddress.resolveIp(targetHost, targetPort)
        } else {
            ""
        }
        val routeChanged = routeIp.isNotEmpty() && !LocalAddress.sameAddress(routeIp, localIp)
        val callInProgress = calls.values.any {
            it.answered || it.state == CallState.DIALING || it.state == CallState.RINGING
        }
        when {
            connection == null || connection.isClosed() || state == RegState.FAILED || state == RegState.UNREGISTERED -> {
                synchronized(stateLock) {
                    failures = 0
                    restartJob?.cancel()
                    restartJob = null
                }
                start()
            }
            localIp.isNotEmpty() && !isLoopbackLocal && activeIps.isNotEmpty() && localIp !in activeIps -> {
                synchronized(stateLock) {
                    failures = 0
                    restartJob?.cancel()
                    restartJob = null
                }
                start()
            }
            routeChanged && !callInProgress -> {
                Log.i("JioCall", "Network route changed for ${account.title()} ($localIp -> $routeIp); reconnecting")
                synchronized(stateLock) {
                    failures = 0
                    restartJob?.cancel()
                    restartJob = null
                }
                start()
            }
            isConnectOrRegisterInFlight(connection, state) -> {
                // Socket connect/TLS handshake or initial REGISTER handshake is actively progressing.
            }
            needsRegistrar && lastRegisterOkMs > 0L && (elapsedOrWallMs() - lastRegisterOkMs) >= grantedExpires * 1_000L -> {
                // Registration expired while Doze suspended coroutines; establish a clean socket + REGISTER.
                Log.i("JioCall", "Registration expired during idle/sleep for ${account.title()}; reconnecting")
                start()
            }
            needsRegistrar && isRegistrationStale(marginMs = 180_000L) -> {
                scope.launch {
                    if (sendRegister(registerRefreshSeconds())) {
                        armRegisterWatchdog(timeoutMs = 12_000L)
                    } else {
                        dropConnection("Transport unavailable", connection)
                    }
                }
            }
            forceProbe && account.transport != Transport.UDP && hasStaleTransport(idleThresholdMs = 300_000L) -> {
                // Verify silent TLS/TCP connections after long idle periods instead of assuming socket liveness.
                scope.launch {
                    connection.keepAlive()
                    if (needsRegistrar) {
                        if (sendRegister(registerRefreshSeconds())) {
                            armRegisterWatchdog(timeoutMs = 10_000L)
                        } else {
                            dropConnection("Transport unavailable", connection)
                        }
                    }
                }
            }
            forceProbe && awaitingRegisterReply && (elapsedOrWallMs() - lastRegisterProbeMs) > 15_000L -> {
                dropConnection("Registration stale after sleep", connection)
            }
            state == RegState.REGISTERED && forceProbe -> {
                scope.launch {
                    connection.keepAlive()
                }
            }
        }
    }

    /**
     * Triggers [ensureHealthyRegistration] and waits briefly for any initiated connect/REGISTER
     * (including a Doze watchdog reconnect) to settle before releasing caller WakeLocks.
     */
    suspend fun ensureHealthyRegistrationAndWait(
        forceProbe: Boolean = false,
        allowOnActiveCall: Boolean = false,
        timeoutMs: Long = 16_000L,
    ) {
        pjsip?.let {
            it.ensureHealthyRegistrationAndWait(forceProbe = forceProbe, allowOnActiveCall = allowOnActiveCall, timeoutMs = timeoutMs)
            return
        }
        ensureHealthyRegistration(forceProbe = forceProbe, allowOnActiveCall = allowOnActiveCall)
        if (!account.enabled || !account.isUsable()) return
        val needsRegistrar = account.server.trim().isNotEmpty()
        val deadline = elapsedOrWallMs() + timeoutMs
        while (elapsedOrWallMs() < deadline && account.enabled) {
            val conn = transport
            val busy = awaitingRegisterReply ||
                registration == RegState.REGISTERING ||
                restartJob?.isActive == true ||
                (conn != null && !conn.isClosed() && conn.localIp.isEmpty())
            val doneRegistered = !needsRegistrar || (registration == RegState.REGISTERED && !isRegistrationStale(marginMs = 120_000L))
            if (!busy && (doneRegistered || registration == RegState.DISABLED)) break
            delay(50L)
        }
    }

    internal fun isConnectOrRegisterInFlight(connection: SipTransport, state: RegState): Boolean {
        if (connection.isClosed()) return false
        if (connection.localIp.isEmpty()) return true
        if (state != RegState.REGISTERING) return false
        val now = elapsedOrWallMs()
        return if (awaitingRegisterReply) {
            (now - lastRegisterProbeMs) <= 15_000L
        } else {
            (now - connectStartedMs) <= 15_000L
        }
    }

    internal fun isRegistrationStale(marginMs: Long = 120_000L): Boolean {
        if (account.server.trim().isEmpty()) return false
        if (registration != RegState.REGISTERED || lastRegisterOkMs <= 0L) return true
        val refreshWindowMs = (grantedExpires * 1_000L - marginMs).coerceAtLeast(30_000L)
        return (elapsedOrWallMs() - lastRegisterOkMs) >= refreshWindowMs
    }

    internal fun hasStaleTransport(idleThresholdMs: Long = 300_000L): Boolean {
        val conn = transport ?: return true
        if (conn.isClosed()) return true
        if (account.transport == Transport.UDP) return false
        val lastRx = conn.lastRxMs
        return lastRx > 0L && (elapsedOrWallMs() - lastRx) >= idleThresholdMs
    }

    internal fun markStaleForTesting(idleMs: Long) {
        transport?.markIdleForTesting(idleMs)
        lastRegisterOkMs = (elapsedOrWallMs() - idleMs).coerceAtLeast(1L)
    }

    fun stop(unregister: Boolean = true) {
        returnToNativeAfterVideo = false
        pjsip?.let {
            it.stop(unregister)
            return
        }
        val connection = synchronized(stateLock) {
            regJob?.cancel()
            regJob = null
            keepAliveJob?.cancel()
            keepAliveJob = null
            restartJob?.cancel()
            restartJob = null
            registerWatchdog?.cancel()
            registerWatchdog = null
            transport.also { transport = null }
        }
        finalResponseRetransmitJobs.values.forEach { it.cancel() }
        finalResponseRetransmitJobs.clear()
        calls.values.toList().forEach { endCall(it, "Signed out") }
        if (connection != null) {
            if (unregister) {
                // Off the caller's thread: a write to a dead socket can block.
                regCseq.incrementAndGet()
                val text = buildRegister(0, connection)
                scope.launch {
                    runCatching { connection.send(text) }
                    connection.drain()
                    connection.close()
                }
            } else {
                connection.close()
            }
        }
        publish(RegState.UNREGISTERED, null)
    }

    /** New credentials from the router, without dropping the connection or any running call. */
    fun updateAccount(updated: Account) {
        val old = account
        account = updated
        pjsip?.let {
            it.updateAccount(updated)
            return
        }
        if (!updated.enabled) {
            stop()
            return
        }
        val endpointChanged = old.server != updated.server ||
            old.proxy != updated.proxy ||
            old.domain != updated.domain ||
            old.transport != updated.transport
        val authChanged = old.username != updated.username ||
            old.password != updated.password ||
            old.authId != updated.authId

        if (hasProtectedLiveCall() && transport?.let { !it.isClosed() } == true) {
            if (endpointChanged) {
                Log.i("JioCall", "Endpoint changed during live call; deferring reconnect until hangup")
                pendingReconnectAfterCall = true
            } else {
                Log.i("JioCall", "Refreshing SIP registration in-place during live call without closing dialog socket")
                reregisterInPlaceOnLiveTransport()
            }
            return
        }

        if (endpointChanged || authChanged || registration != RegState.REGISTERED || transport == null) {
            start()
        } else {
            reregisterInPlaceOnLiveTransport()
        }
    }

    /** True while pjsua2 owns this account's calls (that library has no video codec). */
    internal fun isNativeEngine(): Boolean = pjsip != null

    private fun hasProtectedLiveCall(): Boolean = calls.values.any {
        it.answered ||
            !it.outgoing ||
            it.hasEarlyMedia ||
            (it.outgoing && it.state == CallState.RINGING)
    }

    private fun reregisterInPlaceOnLiveTransport(): Boolean {
        val conn = transport?.takeIf { !it.isClosed() && it.localIp.isNotEmpty() } ?: return false
        failures = 0
        regAuthAttempts = 0
        regChallenge = null
        regChallengeIsProxy = false
        regNonceCount = 0
        if (account.server.trim().isEmpty()) return true
        return if (sendRegister(registerRefreshSeconds())) {
            armRegisterWatchdog(timeoutMs = 15_000L)
            true
        } else {
            pendingReconnectAfterCall = true
            false
        }
    }

    /**
     * Asked to place `number` as a normal voice call because a video call to it
     * was refused. SipEngine sets this so the retry goes through the dialer's
     * own path (UI snapshot, foreground service, audio focus).
     */


    /** Shortens the RFC 4028 refresh interval so tests can observe the refresh. */
    @Volatile internal var sessionRefreshOverrideMs: Long? = null

    // ------------------------------------------------------------------ calls

    fun dial(rawNumber: String, video: Boolean = false): SipCall? {
        pjsip?.let { return it.dial(rawNumber, video) }
        val wasNative = false
        val number = applyDialPlan(rawNumber.trim())
        Log.i("JioCall", "dial raw='$rawNumber' number='$number' video=$video")
        if (number.isEmpty()) return null
        val target = dialTarget(number)
        // A hand-over for video dials before the Kotlin stack has a transport;
        // sendInvite() then opens the RTP socket once registration is up, using
        // the connection's real local address.
        val media = RtpAudio(context, transport?.localIp.orEmpty()).takeIf { it.port != 0 }
        if (media == null) {
            Log.i("JioCall", "dial $number: RTP socket deferred until the stack is registered")
        }
        val call = SipCall(UUID.randomUUID().toString(), true, account.id, account.title()).apply {
            remoteNumber = number
            remoteUri = target
            remoteTarget = target
            this.media = media
            inviteCseq = 1L
            dialogCseq = 1L
            branch = "z9hG4bK" + randomTag(12)
            dialedNumber = rawNumber.trim()
            wantVideo = video
            cameraOn = video
            // RusTone dials video calls with the m=video line in the first INVITE
            // (its sip.log shows Jio answering with a live video port), and a
            // handset refuses a mid-call upgrade with 488, so the video line has
            // to be in the offer that sets the call up as a video call.
            videoLinePresent = video
            offerVideoInInvite = video
        }
        calls[call.callId] = call
        val conn = transport
        val needsRegistrar = account.server.trim().isNotEmpty()
        val provisioningExpired = account.provisioning?.expiresAt?.let {
            it - (System.currentTimeMillis() / 1000L) <= 60L
        } ?: false
        val needsRecovery = (video && wasNative) ||
            provisioningExpired ||
            conn == null ||
            conn.isClosed() ||
            (needsRegistrar && registration != RegState.REGISTERED) ||
            isRegistrationStale(marginMs = 120_000L) ||
            hasStaleTransport(idleThresholdMs = 300_000L)

        if (needsRecovery) {
            call.preparingInvite = true
            scope.launch(Dispatchers.IO) {
                try {
                    val ready = ensureReadyForCall(forceCredentialRenew = provisioningExpired, timeoutMs = 10_000L)
                    if (!calls.containsKey(call.callId) || call.state != CallState.DIALING) return@launch
                    if (!ready) {
                        endWithError(call, "Not connected to ${account.host()}")
                        return@launch
                    }
                    if (!sendInvite(call)) {
                        endWithError(call, "Not connected to ${account.host()}")
                    }
                } finally {
                    call.preparingInvite = false
                }
            }
        } else if (!sendInvite(call)) {
            if (account.enabled && call.recoveryAttempts == 0) {
                recoverAndRetryOutgoingCall(call, forceCredentialRenew = account.provisioning != null)
            } else {
                endWithError(call, "Not connected to ${account.host()}")
                return call
            }
        }
        notify(call)
        // A server that never answers must not leave the call dialing forever.
        scope.launch {
            delay(32_000)
            if (calls.containsKey(call.callId) && call.state == CallState.DIALING) {
                endWithError(call, "No answer from ${account.host()}")
            }
        }
        return call
    }

    /** True while the call is still tracked here (dialing, ringing, talking). */
    fun isLive(callId: String): Boolean {
        pjsip?.let { return it.isLive(callId) }
        return calls.containsKey(callId)
    }

    fun answer(call: SipCall) {
        pjsip?.let {
            it.answer(call, call.wantVideo)
            return
        }
        val invite = call.pendingInvite ?: run {
            Log.w("JioCall", "answer: no pending INVITE for ${call.remoteNumber} (state=${call.state}, answered=${call.answered})")
            return
        }
        // Not `call.answering`: SipEngine.answer() sets that flag before delegating
        // here to stop a second tap, so testing it rejects every answer.
        if (call.answered || call.state == CallState.ENDED || call.state == CallState.FAILED) {
            return
        }
        call.answering = true
        scope.launch(Dispatchers.IO) {
            try {
                answerInternal(call, invite)
            } catch (t: Throwable) {
                if (t is kotlin.coroutines.cancellation.CancellationException) throw t
                // A media failure (AudioRecord/AudioTrack/MediaCodec SecurityException or
                // codec init error) must surface as a call error, never leave the call
                // RINGING with the UI stuck on "Connecting…".
                Log.e("JioCall", "answering ${call.remoteNumber} failed: ${t.message}", t)
                call.answering = false
                if (call.state != CallState.ENDED && call.state != CallState.FAILED) {
                    endWithError(call, "Cannot start media: ${t.message ?: t.javaClass.simpleName}")
                } else {
                    notify(call)
                }
            } finally {
                call.answering = false
            }
        }
    }

    private fun answerInternal(call: SipCall, invite: SipMessage) {
        if (!calls.containsKey(call.callId) || call.state == CallState.ENDED || call.state == CallState.FAILED) {
            return
        }
        val media = call.media ?: RtpAudio(context, transport?.localIp.orEmpty()).also { call.media = it }
        val sdpOffer = call.latestRemoteSdp ?: invite.body
        val remote = sdpOffer.takeIf { it.isNotBlank() }?.let { Sdp.parse(it) }
        // An IPv6 peer needs an IPv6 RTP socket before the answer advertises
        // our port: an IPv4 socket can neither send nor receive there.
        remote?.address?.takeIf { it.isNotBlank() }?.let { media.prepareFor(it) }
        // With an IPv6 peer our answer has to point back at an IPv6 address.
        val address = media.preferredLocalAddress() ?: advertisedAddress(media)
        val preferred = CodecSupport.offer(settings().codecs())
        if (remote == null) {
            if (sdpOffer.isNotBlank()) {
                Log.w("JioCall", "answering ${call.remoteNumber}: unreadable SDP offer")
                replyFinal(invite, 488, "Not Acceptable Here", call.localTag)
                endCall(call, "Unreadable SDP offer")
                return
            }
            val body = Sdp.offer(
                address,
                media.port,
                preferred,
                System.currentTimeMillis(),
                videoPort = if (call.wantVideo) videoFor(call).also { it.prepareFor("0.0.0.0") }.port else 0,
                videoDirection = if (call.cameraOn) "sendrecv" else "recvonly",
            )
            Log.i("JioCall", "answering ${call.remoteNumber}: the INVITE held no offer, ours goes in the 200 OK")
            reply(invite, 200, "OK", call.localTag, body, "application/sdp", sessionExpires = invite.header("Session-Expires"))
            call.startedAt = System.currentTimeMillis()
            call.state = CallState.ACTIVE
            if (settings().autoRecord && !call.recording) startRecording(call)
            updateSessionTimer(call, invite)
            notify(call)
            return
        }
        val plan = planMedia(remote, preferred, null, signallingHost())
        val remoteVideo = Sdp.parseVideo(sdpOffer)
        if (plan == null) {
            Log.w("JioCall", "answering ${call.remoteNumber}: no common codec (offered=${remote.codecs})")
            replyFinal(invite, 488, "Not Acceptable Here", call.localTag)
            endCall(call, "No common audio codec")
            return
        }
        val videoOffer = videoAnswer(call, remoteVideo)
        val body = Sdp.createAnswer(sdpOffer, address, media.port, plan, System.currentTimeMillis(), videoOffer)
        if (body == null) {
            Log.w("JioCall", "answering ${call.remoteNumber}: the offer cannot be answered")
            replyFinal(invite, 488, "Not Acceptable Here", call.localTag)
            endCall(call, "No common audio codec")
            return
        }
        if (!calls.containsKey(call.callId) || call.state == CallState.ENDED || call.state == CallState.FAILED) {
            return
        }
        // Open sound device and punch NAT before sending 200 OK (matches pjsua's answer())
        startMedia(call, plan)
        if (videoOffer != null && videoOffer.port > 0) {
            scope.launch(Dispatchers.IO) { startVideo(call, remoteVideo) }
        }
        Log.i(
            "JioCall",
            "answering ${call.remoteNumber}: ${plan.codec.mime} pt=${plan.payloadType} " +
                "octetAligned=${plan.octetAligned}, offer=${sdpOffer.length} bytes",
        )
        // Retain call.pendingInvite until ACK arrives so retransmitted initial INVITEs
        // can re-send 200 OK per RFC 3261 §17.2.1; ACK and teardown clear it.
        recordTerminatedInvite(call.callId, 487, "Call Already Answered", call.localTag)
        reply(invite, 200, "OK", call.localTag, body, "application/sdp", sessionExpires = invite.header("Session-Expires"))
        call.startedAt = System.currentTimeMillis()
        call.state = CallState.ACTIVE
        if (settings().autoRecord && !call.recording) {
            startRecording(call)
        }
        updateSessionTimer(call, invite)
        notify(call)
    }

    fun hangup(call: SipCall) {
        pjsip?.let {
            it.hangup(call)
            return
        }
        if (call.state == CallState.ENDED || call.state == CallState.FAILED) return
        when {
            call.outgoing && (call.state == CallState.DIALING || call.state == CallState.RINGING) -> {
                if (call.lastInvite != null) {
                    recordCancelledInvite(call)
                    sendCancel(call)
                }
                endCall(call, "Cancelled")
            }

            !call.outgoing && !call.answered -> {
                call.declinedByUser = true
                val invite = synchronized(call) {
                    call.pendingInvite.also { call.pendingInvite = null }
                }
                recordTerminatedInvite(call.callId, 603, "Decline", call.localTag)
                invite?.let { replyFinal(it, 603, "Decline", call.localTag) }
                endCall(call, "Declined")
            }

            else -> {
                sendBye(call)
                endCall(call, "Hung up")
            }
        }
    }

    private fun recordTerminatedInvite(callId: String, code: Int, reason: String, localTag: String) {
        val now = System.currentTimeMillis()
        terminatedInvites[callId] = TerminatedInvite(code, reason, localTag, now)
        if (terminatedInvites.size > 64) {
            terminatedInvites.entries.removeIf { now - it.value.atMs > 60_000L }
        }
    }

    /**
     * Sends a final non-2xx response to an INVITE and keeps retransmitting it
     * (RFC 3261 §17.2.1, timer G) until the caller ACKs. Without this a single
     * lost 603/486 leaves the remote transaction retransmitting INVITEs for
     * 32 s and the caller shows "call failed" instead of "declined".
     */
    private fun replyFinal(
        request: SipMessage,
        code: Int,
        reason: String,
        toTag: String,
        extraContact: String? = null,
    ) {
        reply(request, code, reason, toTag, extraContact = extraContact)
        if (code !in 300..699) return
        val callId = request.callId()
        if (callId.isBlank()) return
        finalResponseRetransmitJobs.remove(callId)?.cancel()
        finalResponseRetransmitJobs[callId] = scope.launch {
            val myJob = kotlin.coroutines.coroutineContext[Job]
            var interval = 500L
            var waited = 0L
            try {
                while (waited < 32_000L) {
                    delay(interval)
                    waited += interval
                    reply(request, code, reason, toTag, extraContact = extraContact)
                    interval = (interval * 2).coerceAtMost(4_000L)
                }
            } finally {
                if (finalResponseRetransmitJobs[callId] === myJob) {
                    finalResponseRetransmitJobs.remove(callId)
                }
            }
        }
    }

    /** Stops timer-G retransmission once the peer ACKs the final response. */
    private fun cancelFinalResponseRetransmit(callId: String) {
        finalResponseRetransmitJobs.remove(callId)?.cancel()
    }

    fun setMuted(call: SipCall, muted: Boolean) {
        pjsip?.let {
            it.setMuted(call, muted)
            return
        }
        call.muted = muted
        call.media?.setMuted(muted || call.onHold)
        notify(call)
    }

    @Volatile
    private var currentSpeaker: Boolean = settings().speakerphone

    fun setSpeaker(speaker: Boolean) {
        currentSpeaker = speaker
        pjsip?.let {
            it.setSpeaker(speaker)
            return
        }
        calls.values.forEach { it.media?.setSpeaker(speaker) }
    }

    fun sendDtmf(call: SipCall, digit: Char) {
        pjsip?.let {
            it.sendDtmf(call, digit)
            return
        }
        if (!call.answered) return
        scope.launch(Dispatchers.IO) {
            // Match RusTone DtmfMethod::Auto: use RFC 4733 RTP telephone-event alone when negotiated,
            // and fall back to SIP INFO only when RFC 4733 was not negotiated or could not be sent
            // (sending both causes double-digit triggers on IVRs like 198).
            val sentRtp = if (call.supportsRfc2833) call.media?.sendDtmf(digit) == true else false
            if (!sentRtp) {
                runCatching {
                    val request = synchronized(call) {
                        val target = call.remoteTarget.ifEmpty { call.remoteUri }
                        call.dialogCseq += 1
                        val infoBody = "Signal=$digit\r\nDuration=160\r\n"
                        buildDialogRequest("INFO", target, call, infoBody, "application/dtmf-relay")
                    }
                    transport?.send(request)
                }
            }
        }
    }

    /** Re-INVITE with `a=sendonly` (or back to `a=sendrecv`). */
    fun setHold(call: SipCall, hold: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        pjsip?.let {
            it.setHold(call, hold, onResult)
            return
        }
        if (!call.answered) return
        synchronized(call) {
            call.onHold = hold
            call.media?.setMuted(call.muted || hold)
            call.media?.setRemotePaused(hold)
            call.state = if (hold) CallState.HELD else CallState.ACTIVE
        }
        notify(call)
        runCatching { onResult?.invoke(true) }
        scope.launch(Dispatchers.IO) {
            val request = synchronized(call) {
                val media = call.media ?: return@launch
                if (call.state == CallState.ENDED || call.state == CallState.FAILED) return@launch
                if (hold) {
                    media.pauseMedia()
                }
                val address = media.preferredLocalAddress() ?: advertisedAddress(media)
                val offered = call.activeCodec?.let { listOf(it) } ?: CodecSupport.offer(settings().codecs())
                val body = Sdp.offer(address, media.port, offered, System.currentTimeMillis())
                    .replace("a=sendrecv", if (hold) "a=sendonly" else "a=sendrecv")
                val target = call.remoteTarget.ifEmpty { call.remoteUri }
                call.dialogCseq += 1
                call.holdCseq = call.dialogCseq  // remember which CSeq this re-INVITE used
                call.holdBranch = "z9hG4bK${randomTag(12)}"
                call.holdTargetState = hold
                buildDialogRequest("INVITE", target, call, body, branchOverride = call.holdBranch)
            }
            transport?.send(request)
        }
    }

    // ------------------------------------------------------------------ video

    private fun videoFor(call: SipCall): VideoMedia =
        call.videoMedia ?: VideoMedia(context).also { call.videoMedia = it }

    /**
     * The `m=video` line every mid-dialog offer has to carry once the call has
     * video. A session refresh (RFC 4028) or rehome re-INVITE that offers audio
     * only renegotiates the stream away, and the call falls back to audio with
     * the camera switched off — exactly what a working video call must not do.
     */
    private fun dialogVideoLine(call: SipCall): Pair<Int, String> {
        val video = call.videoMedia ?: return 0 to "sendrecv"
        if (!call.videoActive && !call.wantVideo) return 0 to "sendrecv"
        val direction = when {
            call.onHold -> "inactive"
            call.cameraOn -> "sendrecv"
            else -> "recvonly"
        }
        return video.port to direction
    }

    /**
     * The video half of an SDP answer: the port 0 line when video is not
     * wanted or the peer's line is disabled, otherwise our RTP port with the
     * direction mirrored from the offer (RFC 3264 §6.1).
     */
    private fun videoAnswer(call: SipCall, remote: Sdp.VideoRemote?): Sdp.VideoAnswer? {
        if (remote == null) return null
        if (!call.wantVideo || !remote.usable) {
            return Sdp.VideoAnswer(port = 0, payloadType = remote.h264Pt ?: H264.PT)
        }
        val video = videoFor(call)
        video.prepareFor(remote.address)
        if (video.port == 0) return Sdp.VideoAnswer(port = 0)
        call.videoPayloadType = remote.h264Pt ?: H264.PT
        call.videoPendingRemote = remote
        val direction = when {
            remote.sendOnly -> "recvonly"
            remote.recvOnly -> if (call.cameraOn) "sendonly" else "inactive"
            !call.cameraOn -> "recvonly"
            else -> "sendrecv"
        }
        return Sdp.VideoAnswer(video.port, call.videoPayloadType, direction)
    }

    /** Starts (or retargets) the call's video against the peer's current video SDP. */
    private fun startVideo(call: SipCall, remote: Sdp.VideoRemote?, expectedEpoch: Long? = null) {
        if (call.state == CallState.ENDED || call.state == CallState.FAILED) return
        if (expectedEpoch != null && call.sdpEpoch != expectedEpoch) return
        if (remote != null) {
            call.videoLinePresent = true
            if (remote.usable) {
                call.earlyVideoDroppedBeforeConfirm = false
                call.videoOfferedByPeer = true
                call.videoPendingRemote = remote
            } else if (!call.answered && call.outgoing && call.offerVideoInInvite && call.wantVideo) {
                call.earlyVideoDroppedBeforeConfirm = true
                call.videoPendingRemote = null
                if (call.videoActive) stopVideo(call)
                notify(call)
            } else {
                // Re-offering a stream the answer disabled is what made Jio
                // answer 488 and left the call silent, so stop here and stay
                // audio-only for this dialog.
                call.videoRefused = true
                call.wantVideo = false
                call.cameraOn = false
                call.videoPendingRemote = null
                if (call.videoActive) stopVideo(call)
                Log.i("JioCall", "video refused by ${call.remoteNumber}: continuing audio-only")
                notify(call)
            }
        }
        val pending = call.videoPendingRemote ?: return
        if (!pending.usable || !call.wantVideo) return
        val video = call.videoMedia ?: return
        val send = !pending.recvOnly && call.cameraOn
        val receive = !pending.sendOnly
        val same = call.videoActive && call.videoRemoteHost == pending.address &&
            call.videoRemotePort == pending.port
        call.videoRemoteHost = pending.address
        call.videoRemotePort = pending.port
        if (!same) {
            video.start(pending.address, pending.port, call.videoPayloadType, send, receive)
        }
        video.setCameraOn(send)
        call.videoActive = true
        call.videoSending = send
        call.videoReceiving = receive
        Log.i(
            "JioCall",
            "video for ${call.remoteNumber}: peer=${pending.address}:${pending.port} " +
                "pt=${call.videoPayloadType} send=$send receive=$receive",
        )
        notify(call)
    }

    private fun stopVideo(call: SipCall) {
        call.videoMedia?.stop()
        call.videoMedia = null
        call.videoActive = false
        call.videoSending = false
        call.videoReceiving = false
        call.videoUpgradePendingByPeer = false
    }

    /** Switches a video call back to audio-only (declines or stops the peer video upgrade). */
    fun disableVideo(call: SipCall) {
        if (!call.answered) return
        call.videoUpgradePendingByPeer = false
        pjsip?.let {
            it.disableVideo(call)
            return
        }
        val hadLine = call.videoLinePresent || call.videoPendingRemote != null || call.videoActive
        call.wantVideo = false
        call.cameraOn = false
        stopVideo(call)
        call.videoLinePresent = false
        notify(call)
        if (hadLine) {
            sendVideoUpdate(call, includeDisabledLine = true)
        }
    }

    /** Turns the camera on or off, adding video to an audio call when needed. */
    fun setCamera(call: SipCall, on: Boolean) {
        if (!call.answered) return
        pjsip?.let {
            it.setCamera(call, on)
            return
        }
        call.cameraOn = on
        // An explicit tap is the only way to retry a stream the peer rejected.
        if (on) {
            call.videoRefused = false
            call.videoUpgradePendingByPeer = false
        }
        if (call.videoActive) {
            call.videoMedia?.setCameraOn(on)
            call.videoSending = on
        } else {
            call.wantVideo = true
        }
        notify(call)
        sendVideoReInvite(call)
    }

    /** Re-offers video: turns a rejected line on, or flips it between sendrecv and recvonly. */
    private fun sendVideoReInvite(call: SipCall) {
        if (call.videoRefused) {
            Log.i("JioCall", "video re-offer skipped for ${call.remoteNumber}: already refused")
            return
        }
        sendVideoUpdate(call, includeDisabledLine = false)
    }

    private fun sendVideoUpdate(call: SipCall, includeDisabledLine: Boolean) {
        scope.launch(Dispatchers.IO) {
            val media = call.media ?: return@launch
            if (call.state != CallState.ACTIVE && call.state != CallState.HELD) return@launch
            val body = if (includeDisabledLine) {
                val address = media.preferredLocalAddress() ?: advertisedAddress(media)
                val offered = call.activeCodec?.let { listOf(it) } ?: CodecSupport.offer(settings().codecs())
                Sdp.offer(address, media.port, offered, System.currentTimeMillis()) +
                    Sdp.videoSection(address, 0, call.videoPayloadType, "inactive")
            } else {
                val video = videoFor(call)
                video.prepareFor(call.videoRemoteHost.ifBlank { "0.0.0.0" })
                val address = media.preferredLocalAddress() ?: advertisedAddress(media)
                val offered = call.activeCodec?.let { listOf(it) } ?: CodecSupport.offer(settings().codecs())
                Sdp.offer(
                    address,
                    media.port,
                    offered,
                    System.currentTimeMillis(),
                    videoPort = video.port,
                    videoDirection = if (call.cameraOn) "sendrecv" else "recvonly",
                )
            }
            val target = call.remoteTarget.ifEmpty { call.remoteUri }
            val request = synchronized(call) {
                call.dialogCseq += 1
                call.videoCseq = call.dialogCseq
                call.videoBranch = "z9hG4bK${randomTag(12)}"
                call.videoOfferIsUpdate = true
                buildDialogRequest("UPDATE", target, call, body, branchOverride = call.videoBranch)
            }
            transport?.send(request)
            Log.i(
                "JioCall",
                if (includeDisabledLine) {
                    "video disabled UPDATE for ${call.remoteNumber} (back to audio-only)"
                } else {
                    "video UPDATE for ${call.remoteNumber} (camera=${call.cameraOn})"
                },
            )
        }
    }

    // --------------------------------------------------------- session timer

    /**
     * RFC 4028: our INVITE advertises `Supported: timer`, so the network answers
     * with a `Session-Expires` and expects the refresher to re-INVITE before it
     * runs out. Nothing did, so the P-CSCF sent BYE and a perfectly healthy call
     * died mid-conversation (usually at the 30-minute mark).
     */
    private fun updateSessionTimer(call: SipCall, message: SipMessage) {
        val raw = message.header("Session-Expires") ?: return
        val seconds = Regex("(\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return
        if (seconds <= 0) return
        val refresher = Regex("refresher\\s*=\\s*(uac|uas)", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.lowercase()
        call.sessionExpiresSec = seconds
        call.sessionTimerOurs = refresher != "uas"
        if (call.sessionTimerOurs) {
            armSessionRefresh(call)
        } else {
            call.sessionTimerJob?.cancel()
            call.sessionTimerJob = null
        }
    }

    /** Schedules our refresh at half the expiry, as RFC 4028 §7.4 recommends. */
    private fun armSessionRefresh(call: SipCall, delayMs: Long? = null) {
        call.sessionTimerJob?.cancel()
        call.sessionTimerJob = null
        if (!call.sessionTimerOurs || call.sessionExpiresSec <= 0) return
        val wait = delayMs ?: sessionRefreshOverrideMs
            ?: ((call.sessionExpiresSec / 2L).coerceAtLeast(90L) * 1_000L)
        call.sessionTimerJob = scope.launch {
            delay(wait)
            if (call.state != CallState.ACTIVE && call.state != CallState.HELD) return@launch
            if (calls.containsKey(call.callId)) sendSessionRefresh(call)
        }
    }

    /** The re-INVITE that keeps an RFC 4028 session from expiring. */
    private fun sendSessionRefresh(call: SipCall) {
        sendDialogReInvite(call, withSessionTimer = true, why = "session refresh")
    }

    /**
     * A re-INVITE inside the dialog. Two uses: keeping an RFC 4028 session
     * alive, and moving a call onto a fresh signalling connection after the one
     * the dialog was set up on died (the media gateway tears the session down
     * about fifteen seconds later, so this has to be quick).
     */
    private fun sendDialogReInvite(call: SipCall, withSessionTimer: Boolean, why: String) {
        val media = call.media ?: return
        val connection = transport?.takeIf { !it.isClosed() } ?: run {
            if (withSessionTimer) {
                armSessionRefresh(call, delayMs = 15_000L)
            } else {
                // No connection yet: rehome once the re-registration lands.
                call.dialogOrphaned = true
            }
            return
        }
        val address = media.preferredLocalAddress() ?: advertisedAddress(media)
        val offered = call.activeCodec?.let { listOf(it) } ?: CodecSupport.offer(settings().codecs())
        val (videoPort, videoDirection) = dialogVideoLine(call)
        val body = Sdp.offer(
            address,
            media.port,
            offered,
            System.currentTimeMillis(),
            videoPort = videoPort,
            videoDirection = videoDirection,
        ).let { if (call.onHold) it.replace("a=sendrecv", "a=sendonly") else it }
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val request = synchronized(call) {
            call.dialogCseq += 1
            call.sessionCseq = call.dialogCseq
            call.sessionBranch = "z9hG4bK${randomTag(12)}"
            buildDialogRequest(
                "INVITE",
                target,
                call,
                body,
                branchOverride = call.sessionBranch,
                sessionExpiresSec = call.sessionExpiresSec.takeIf { withSessionTimer },
            )
        }
        if (request.isEmpty() || !connection.send(request)) {
            call.sessionCseq = 0L
            call.sessionBranch = ""
            if (withSessionTimer) {
                armSessionRefresh(call, delayMs = 15_000L)
            } else {
                call.dialogOrphaned = true
            }
            return
        }
        Log.i(
            "JioCall",
            "$why re-INVITE for ${call.remoteNumber}" +
                if (withSessionTimer) " (${call.sessionExpiresSec}s)" else "",
        )
        if (!withSessionTimer) return
        // An unanswered refresh must not stop the next attempt.
        call.sessionTimerJob = scope.launch {
            delay(30_000L)
            if (call.sessionCseq > 0L) armSessionRefresh(call, delayMs = 30_000L)
        }
    }

    fun isRecording(callId: String): Boolean {
        pjsip?.let { return it.isRecording(callId) }
        return calls[callId]?.media?.isRecording == true
    }

    /**
     * Starts call recording to a local WAV file.
     * SILENT: ABSOLUTELY ZERO AUDIO / BEEP IS SENT OVER THE WIRE TO THE OTHER PARTY.
     */
    fun startRecording(call: SipCall): File? {
        pjsip?.let { return it.startRecording(call) }
        val media = call.media ?: return null
        val startedAt = if (call.startedAt > 0L) call.startedAt else System.currentTimeMillis()
        val target = synchronized(call.recordingFileLock) {
            call.recordingGen.incrementAndGet()
            val existingBase = call.recordingBaseFile?.takeIf { it.exists() && it.length() > 44L }
            if (existingBase != null) {
                CallRecorder.createSegmentFile(existingBase)
            } else {
                CallRecorder.createRecordingFile(
                    context = context,
                    remoteNumber = call.remoteNumber,
                    remoteName = call.remoteName,
                    outgoing = call.outgoing,
                    timestampMs = startedAt,
                ).also { call.recordingBaseFile = it }
            }
        }
        val base = call.recordingBaseFile ?: target
        media.startRecording(target)
        call.recording = true
        call.recordingPath = base.absolutePath
        notify(call)
        return base
    }

    fun stopRecording(call: SipCall): File? {
        pjsip?.let { return it.stopRecording(call) }
        val media = call.media ?: return null
        call.recordingGen.incrementAndGet()
        val stoppedFile = media.stopRecording()
        call.recording = false
        val base = synchronized(call.recordingFileLock) {
            val baseFile = call.recordingBaseFile
            when {
                baseFile != null && stoppedFile != null && stoppedFile.absolutePath != baseFile.absolutePath ->
                    CallRecorder.appendWavSegment(baseFile, stoppedFile)
                baseFile != null && baseFile.exists() && baseFile.length() > 44L -> baseFile
                else -> {
                    if (stoppedFile != null && (!stoppedFile.exists() || stoppedFile.length() <= 44L)) {
                        runCatching { stoppedFile.delete() }
                    }
                    null
                }
            }
        }
        call.recordingPath = base?.absolutePath ?: ""
        notify(call)
        return base
    }

    fun toggleRecording(call: SipCall): Boolean {
        return if (isRecording(call.callId)) {
            stopRecording(call)
            false
        } else {
            startRecording(call) != null
        }
    }

    // ---------------------------------------------------------- registration

    private fun startKeepAlive() {
        val interval = account.keepAlive
        if (interval <= 0) return
        keepAliveJob = scope.launch {
            while (isActive) {
                delay(interval.coerceAtLeast(5) * 1_000L)
                transport?.keepAlive()
            }
        }
    }

    private fun sendRegister(expires: Int): Boolean {
        val connection = transport ?: return false
        if (connection.isClosed()) return false
        regCseq.incrementAndGet()
        if (expires > 0) {
            awaitingRegisterReply = true
            lastRegisterProbeMs = elapsedOrWallMs()
        }
        return connection.send(buildRegister(expires, connection))
    }

    private fun connectionEndpoint(connection: SipTransport): String {
        val ip = connection.localIp.trim().substringBefore('%').ifEmpty { "0.0.0.0" }
        val formattedIp = if (ip.contains(':') && !ip.startsWith('[')) "[$ip]" else ip
        return "$formattedIp:${connection.localPort}"
    }

    private fun buildRegister(expires: Int, connection: SipTransport): String {
        // pjsua's reg_uri(): the registrar, not the proxy.
        val registrar = account.server.trim().ifEmpty { account.host() }
        val aor = account.host()
        val user = account.number().ifEmpty { "phone" }
        val local = connectionEndpoint(connection)
        val grant = if (expires == 0) 0 else expires
        val builder = StringBuilder()
        builder.append("REGISTER sip:$registrar${transportSuffix()} SIP/2.0\r\n")
        builder.append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)};alias\r\n")
        routeHeader()?.let { builder.append("Route: $it\r\n") }
        builder.append("Max-Forwards: 70\r\n")
        builder.append("From: <sip:$user@$aor${transportSuffix()}>;tag=$regTag\r\n")
        builder.append("To: <sip:$user@$aor${transportSuffix()}>\r\n")
        builder.append("Call-ID: $regCallId\r\n")
        builder.append("CSeq: ${regCseq.get()} REGISTER\r\n")
        builder.append("Contact: ${contactHeader(connection, isRegister = true)}\r\n")
        builder.append("Expires: $grant\r\n")
        builder.append("Allow: INVITE, ACK, CANCEL, BYE, OPTIONS, INFO, UPDATE\r\n")
        builder.append("Supported: path, outbound\r\n")
        builder.append("User-Agent: RusTone/1.0.0\r\n")
        regChallenge?.let { challenge ->
            regNonceCount += 1
            val header = Digest.authorization(
                challenge, account.authUser(), account.password, "REGISTER",
                "sip:$registrar${transportSuffix()}", randomTag(8), regNonceCount,
            )
            val headerName = if (regChallengeIsProxy) "Proxy-Authorization" else "Authorization"
            builder.append("$headerName: $header\r\n")
        }
        builder.append("Content-Length: 0\r\n\r\n")
        return builder.toString()
    }

    private fun handleRegisterResponse(message: SipMessage) {
        registerWatchdog?.cancel()
        lastRegCode = message.statusCode
        when {
            message.statusCode == 401 || message.statusCode == 407 -> {
                regAuthAttempts++
                if (regAuthAttempts > 2) {
                    awaitingRegisterReply = false
                    publish(RegState.FAILED, "Authentication rejected (${message.statusCode} ${message.reason})", message.statusCode)
                    regChallenge = null
                    regChallengeIsProxy = false
                    regAuthAttempts = 0
                    if (handleMidCallRegisterFailure(message.statusCode, triggerCredRefresh = true)) {
                        return
                    }
                    transport?.close()
                    transport = null
                    scope.launch { onCredentialRefreshRequested?.invoke(account.id, false) }
                    scheduleRestart()
                    return
                }
                val header = if (message.statusCode == 401) {
                    message.header("WWW-Authenticate")
                } else {
                    message.header("Proxy-Authenticate")
                }
                val challenge = header?.let { Digest.parseChallenge(it) }
                if (challenge == null) {
                    awaitingRegisterReply = false
                    publish(RegState.FAILED, "The server's authentication challenge could not be read", message.statusCode)
                    return
                }
                regChallenge = challenge
                regChallengeIsProxy = message.statusCode == 407
                regNonceCount = 0
                if (!sendRegister(registerRefreshSeconds())) {
                    awaitingRegisterReply = false
                    return
                }
                armRegisterWatchdog(timeoutMs = 15_000L)
            }

            message.statusCode in 200..299 -> {
                awaitingRegisterReply = false
                failures = 0
                pendingReconnectAfterCall = false
                regAuthAttempts = 0
                regChallenge = null
                regChallengeIsProxy = false
                lastRegisterOkMs = elapsedOrWallMs()
                val contacts = message.headers("Contact")
                val ownContact = contacts.firstOrNull { it.contains(instanceId, ignoreCase = true) }
                    ?: contacts.firstOrNull()
                val contactExpires = ownContact?.let {
                    Regex("expires=(\\d+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                val rawExpires = message.header("Expires")?.toIntOrNull()
                    ?: contactExpires
                    ?: account.registerRefresh
                grantedExpires = rawExpires.coerceIn(60, registerRefreshSeconds())
                val via = message.header("Via")
                val received = Regex("received=([0-9a-fA-F.:]+)", RegexOption.IGNORE_CASE).find(via.orEmpty())?.groupValues?.get(1)
                if (!received.isNullOrEmpty()) {
                    discoveredPublicAddr = received
                }
                publish(RegState.REGISTERED, null, message.statusCode)
                scheduleRefresh()
                // Calls that lost their connection get their dialog moved onto this one.
                rehomeOrphanedDialogs()
            }

            else -> {
                awaitingRegisterReply = false
                val code = message.statusCode
                val refreshCredentials = code == 403 || code == 502 || code == 503 || code == 504
                publish(RegState.FAILED, "Registration failed ($code ${message.reason})", code)
                if (handleMidCallRegisterFailure(code, triggerCredRefresh = refreshCredentials)) {
                    return
                }
                transport?.close()
                transport = null
                if (refreshCredentials) {
                    scope.launch { onCredentialRefreshRequested?.invoke(account.id, false) }
                }
                scheduleRestart()
            }
        }
    }

    private fun handleMidCallRegisterFailure(statusCode: Int, triggerCredRefresh: Boolean): Boolean {
        if (!hasProtectedLiveCall()) return false
        pendingReconnectAfterCall = true
        if (triggerCredRefresh) {
            scope.launch { onCredentialRefreshRequested?.invoke(account.id, false) }
        }
        return true
    }

    private fun scheduleRefresh() {
        regJob?.cancel()
        val seconds = (grantedExpires * 9 / 10).coerceAtLeast(30)
        regJob = scope.launch {
            delay(seconds * 1_000L)
            if (!account.enabled || registration == RegState.DISABLED) return@launch
            if (sendRegister(registerRefreshSeconds())) {
                armRegisterWatchdog(timeoutMs = 15_000L)
            } else {
                dropConnection("Transport unavailable", transport)
            }
        }
    }

    private fun publish(state: RegState, reason: String?, code: Int = 0) {
        registration = state
        runCatching { onRegistration(this, state, reason, code) }
    }

    private fun dropConnection(reason: String, closing: SipTransport? = transport) {
        val connection = closing ?: return
        val isCurrent = synchronized(stateLock) {
            if (transport !== connection) {
                false
            } else {
                transport = null
                awaitingRegisterReply = false
                registerWatchdog?.cancel()
                registerWatchdog = null
                true
            }
        }
        connection.close()
        if (!isCurrent) return
        publish(RegState.FAILED, reason)
        val liveCalls = calls.values.toList()
        var startedCallRecovery = false
        for (call in liveCalls) {
            if (call.preparingInvite) continue
            if (call.outgoing && call.state == CallState.DIALING && !call.confirmed && !call.hasEarlyMedia && call.recoveryAttempts == 0) {
                startedCallRecovery = true
                recoverAndRetryOutgoingCall(call, forceCredentialRenew = account.provisioning != null)
            } else if (call.answered) {
                // The signalling connection died (an SBC recycling its TLS sockets is
                // routine). The conversation runs over its own RTP session, so hanging
                // up here is what used to cut healthy calls mid-sentence: keep the call
                // and only end it once the far end stops sending media too.
                Log.i("JioCall", "signalling lost during call to ${call.remoteNumber} ($reason); keeping the call")
                call.dialogOrphaned = true
                watchCallMediaAfterTransportLoss(call)
            } else {
                endCall(call, reason)
            }
        }
        if (!startedCallRecovery) {
            // A live dialog cannot wait out the backoff: the media gateway kills
            // the session about fifteen seconds after the signalling flow dies,
            // so reconnect at once and re-home the dialog on the new connection.
            reconnectNowForLiveCall()
        }
    }

    private fun reconnectNowForLiveCall() {
        if (!account.enabled) return
        synchronized(stateLock) {
            failures = 0
            restartJob?.cancel()
            restartJob = null
        }
        scope.launch(Dispatchers.IO) {
            if (transport == null || transport?.isClosed() == true) start()
        }
    }

    /** Sends a re-INVITE that moves a live dialog onto the current connection. */
    private fun rehomeOrphanedDialogs() {
        val orphaned = calls.values.filter { it.dialogOrphaned && it.answered }
        for (call in orphaned) {
            call.dialogOrphaned = false
            Log.i("JioCall", "re-homing the call to ${call.remoteNumber} on the new signalling connection")
            sendDialogReInvite(call, withSessionTimer = false, why = "re-home")
        }
    }

    /**
     * A call whose signalling connection vanished can still be talking over RTP.
     * While inbound frames keep arriving the call stays up; once they stop (the
     * operator really did tear the session down) it ends instead of hanging
     * silently forever.
     */
    private fun watchCallMediaAfterTransportLoss(call: SipCall) {
        scope.launch {
            var waited = 0L
            while (waited < 120_000L) {
                delay(5_000L)
                waited += 5_000L
                if (call.state != CallState.ACTIVE && call.state != CallState.HELD) return@launch
                if (!calls.containsKey(call.callId)) return@launch
                if (!call.dialogOrphaned && transport?.isClosed() == false) return@launch
                if (call.state == CallState.HELD) continue
                val media = call.media ?: return@launch
                val lastInbound = media.lastInboundAtMs()
                val silentFor = if (lastInbound > 0L) elapsedOrWallMs() - lastInbound else waited
                if (silentFor >= 30_000L) {
                    Log.i(
                        "JioCall",
                        "call ${call.remoteNumber}: no media for ${silentFor / 1000}s after the signalling loss; ending",
                    )
                    endCall(call, "Connection lost")
                    return@launch
                }
            }
        }
    }

    private fun scheduleRestart() {
        if (!account.enabled) return
        if (restartJob?.isActive == true) return
        failures = (failures + 1).coerceAtMost(8)
        val wait = minOf(60_000L, 3_000L * failures)
        restartJob = scope.launch {
            delay(wait)
            start()
        }
    }

    private fun activeInterfaceIps(): Set<String> = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress?.let(::normalizeIp) }
            .filter { it.isNotEmpty() }
            .toSet()
    }.getOrDefault(emptySet())

    private fun normalizeIp(ip: String): String =
        ip.trim().removePrefix("[").substringBefore("]").substringBefore('%')

    /** A REGISTER that never gets an answer must not leave the agent stuck. */
    private fun armRegisterWatchdog(timeoutMs: Long = 35_000L) {
        registerWatchdog?.cancel()
        val watched = transport ?: return
        registerWatchdog = scope.launch {
            delay(timeoutMs)
            if (awaitingRegisterReply && transport === watched) {
                dropConnection("No answer from ${account.server.trim().ifEmpty { account.host() }}", watched)
            }
        }
    }

    private suspend fun ensureReadyForCall(forceCredentialRenew: Boolean, timeoutMs: Long = 10_000L): Boolean {
        if (!account.enabled || !account.isUsable()) return false
        val beforeConn = transport
        val beforePass = account.password
        runCatching { onCredentialRefreshRequested?.invoke(account.id, forceCredentialRenew) }
        val updatedInPlace = transport !== beforeConn || account.password != beforePass

        val needsRegistrar = account.server.trim().isNotEmpty()
        if (!updatedInPlace) {
            val conn = transport
            val connectInFlight = conn != null && isConnectOrRegisterInFlight(conn, registration)
            val shouldStartFresh = forceCredentialRenew ||
                conn == null ||
                conn.isClosed() ||
                registration == RegState.FAILED ||
                registration == RegState.UNREGISTERED ||
                hasStaleTransport(idleThresholdMs = 300_000L) ||
                (needsRegistrar && lastRegisterOkMs > 0L && (elapsedOrWallMs() - lastRegisterOkMs) >= grantedExpires * 1_000L)
            if (shouldStartFresh) {
                synchronized(stateLock) {
                    failures = 0
                    restartJob?.cancel()
                    restartJob = null
                }
                start()
            } else if (needsRegistrar && !connectInFlight &&
                (registration != RegState.REGISTERED || isRegistrationStale(marginMs = 120_000L))
            ) {
                if (sendRegister(registerRefreshSeconds())) {
                    armRegisterWatchdog(timeoutMs = 10_000L)
                } else {
                    start()
                }
            }
        }

        val deadline = elapsedOrWallMs() + timeoutMs
        var retriedAuth = forceCredentialRenew
        while (elapsedOrWallMs() < deadline && account.enabled) {
            val curConn = transport
            val ready = curConn != null &&
                !curConn.isClosed() &&
                curConn.localIp.isNotEmpty() &&
                (!needsRegistrar || (registration == RegState.REGISTERED && !isRegistrationStale(marginMs = 60_000L) && !awaitingRegisterReply))
            if (ready) return true

            if (registration == RegState.FAILED && !retriedAuth && account.provisioning != null &&
                (lastRegCode == 401 || lastRegCode == 403 || lastRegCode == 407)
            ) {
                retriedAuth = true
                runCatching { onCredentialRefreshRequested?.invoke(account.id, true) }
                if (transport == null || transport?.isClosed() == true) start()
            }
            delay(50L)
        }
        val finalConn = transport
        return finalConn != null && !finalConn.isClosed() && (!needsRegistrar || registration == RegState.REGISTERED)
    }

    private fun recoverAndRetryOutgoingCall(call: SipCall, forceCredentialRenew: Boolean) {
        if (call.recoveryAttempts > 0 || call.state != CallState.DIALING || call.confirmed || call.hasEarlyMedia) {
            return
        }
        call.recoveryAttempts += 1
        call.preparingInvite = true
        scope.launch(Dispatchers.IO) {
            try {
                val ready = ensureReadyForCall(forceCredentialRenew = forceCredentialRenew, timeoutMs = 10_000L)
                if (!calls.containsKey(call.callId) || call.state != CallState.DIALING) return@launch
                if (!ready) {
                    endWithError(call, "Not connected to ${account.host()}")
                    if (transport == null || transport?.isClosed() == true) {
                        scheduleRestart()
                    }
                    return@launch
                }
                synchronized(call) {
                    call.gotSipResponse = false
                    call.authChallenge = null
                    call.authNonceCount = 0
                    call.inviteAuthAttempts = 0
                    call.inviteCseq += 1
                    call.dialogCseq = call.inviteCseq
                    call.branch = "z9hG4bK" + randomTag(12)
                }
                if (!sendInvite(call)) {
                    endWithError(call, "Not connected to ${account.host()}")
                }
            } finally {
                call.preparingInvite = false
            }
        }
    }

    // ------------------------------------------------------------- messages

    private fun handle(message: SipMessage) {
        if (message.isResponse) {
            when (message.cseqMethod()) {
                "REGISTER" -> handleRegisterResponse(message)
                "INVITE", "BYE", "CANCEL", "PRACK", "UPDATE" -> handleCallResponse(message)
                else -> Unit
            }
        } else {
            when (message.method) {
                "INVITE" -> onInvite(message)
                "UPDATE" -> onUpdate(message)
                "ACK" -> {
                    // The caller acknowledged a final response: stop timer-G retransmission.
                    cancelFinalResponseRetransmit(message.callId())
                    calls[message.callId()]?.let { call ->
                        call.confirmed = true
                        synchronized(call) { call.pendingInvite = null }
                        if (call.startedAt == 0L) call.startedAt = System.currentTimeMillis()
                        if (message.body.isNotBlank()) {
                            negotiateAndStart(call, message.body)
                        } else if (call.reInvitePendingOffer && !call.onHold) {
                            scope.launch(Dispatchers.IO) { call.media?.resumeMedia() }
                        }
                        call.reInvitePendingOffer = false
                        notify(call)
                    }
                }

                "BYE" -> {
                    val call = calls[message.callId()]
                    if (call != null) {
                        reply(message, 200, "OK", call.localTag)
                        endCall(call, "Remote hung up")
                    } else {
                        reply(message, 481, "Call/Transaction Does Not Exist", randomTag(8))
                    }
                }

                "CANCEL" -> {
                    val call = calls[message.callId()]
                    if (call != null) {
                        val invite = synchronized(call) { call.pendingInvite.also { call.pendingInvite = null } }
                        recordTerminatedInvite(call.callId, 487, "Request Terminated", call.localTag)
                        reply(message, 200, "OK", call.localTag)
                        invite?.let { reply(it, 487, "Request Terminated", call.localTag) }
                        endCall(call, "Cancelled")
                    } else {
                        val prev = terminatedInvites[message.callId()]
                        if (prev != null) {
                            reply(message, 200, "OK", prev.localTag)
                        } else {
                            reply(message, 481, "Call/Transaction Does Not Exist", randomTag(8))
                        }
                    }
                }

                "PRACK" -> {
                    val call = calls[message.callId()]
                    if (call != null) {
                        reply(message, 200, "OK", call.localTag)
                    } else {
                        reply(message, 481, "Call/Transaction Does Not Exist", randomTag(8))
                    }
                }

                "OPTIONS" -> reply(message, 200, "OK", randomTag(8))
                "INFO" -> reply(message, 200, "OK", randomTag(8))
                "NOTIFY" -> reply(message, 200, "OK", randomTag(8))
                // REFER (call transfer) is not yet implemented.  Reply 501 so the
                // transferring side knows not to treat the call as transferred.
                "REFER" -> reply(message, 501, "Not Implemented", randomTag(8))
                else -> reply(message, 501, "Not Implemented", randomTag(8))
            }
        }
    }

    private fun handleCallResponse(message: SipMessage) {
        val call = calls[message.callId()] ?: run {
            if (message.cseqMethod() == "INVITE" && message.statusCode in 200..299) {
                cancelledInvites.remove(message.callId())?.let { sendCancelledAckAndBye(it, message) }
            }
            return
        }
        when (message.cseqMethod()) {
            "INVITE" -> {
                if (message.statusCode >= 100) call.gotSipResponse = true
                val respondingCseq = message.cseq()
                val isHoldReInvite = respondingCseq == call.holdCseq && call.holdCseq > 0
                val isVideoReInvite = respondingCseq == call.videoCseq && call.videoCseq > 0
                val isSessionReInvite = respondingCseq == call.sessionCseq && call.sessionCseq > 0
                when {
                message.statusCode == 401 || message.statusCode == 407 -> {
                    if (isSessionReInvite) {
                        sendNon2xxAck(call, message, cseqOverride = respondingCseq, branchOverride = call.sessionBranch)
                        call.sessionCseq = 0L
                        call.sessionBranch = ""
                        armSessionRefresh(call, delayMs = 30_000L)
                        return
                    }
                    if (isHoldReInvite) {
                        sendNon2xxAck(call, message, cseqOverride = respondingCseq, branchOverride = call.holdBranch)
                        revertFailedHold(call)
                        return
                    }
                    sendNon2xxAck(call, message)
                    call.inviteAuthAttempts++
                    if (call.inviteAuthAttempts > 2) {
                        if (call.outgoing && call.state == CallState.DIALING && call.recoveryAttempts == 0 && account.provisioning != null) {
                            Log.i("JioCall", "INVITE auth rejected (${message.statusCode}); refreshing credentials and retrying once")
                            recoverAndRetryOutgoingCall(call, forceCredentialRenew = true)
                        } else {
                            endCall(call, "Call authentication failed (${message.statusCode} ${message.reason})")
                        }
                        return
                    }
                    val header = if (message.statusCode == 401) {
                        message.header("WWW-Authenticate")
                    } else {
                        message.header("Proxy-Authenticate")
                    }
                    val challenge = header?.let { Digest.parseChallenge(it) } ?: run {
                        endCall(call, "Cannot read authentication challenge")
                        return
                    }
                    call.authChallenge = challenge
                    call.authChallengeIsProxy = message.statusCode == 407
                    call.authNonceCount = 0
                    resendInvite(call)
                }

                message.statusCode == 180 || message.statusCode == 183 -> {
                    if (call.state == CallState.DIALING) {
                        call.state = CallState.RINGING
                        notify(call)
                    }
                    if (call.remoteTag.isNullOrEmpty()) {
                        call.remoteTag = message.toTag()
                    }
                    message.header("Contact")?.let {
                        call.remoteTarget = contactUri(it)
                        if (hasVideoContactCapability(it)) call.remoteContactHasVideo = true
                    }
                    val rseq = message.header("RSeq")
                    if (rseq != null) {
                        sendPrack(call, message, rseq)
                    }
                    if (message.body.isNotBlank()) {
                        call.hasEarlyMedia = true
                        ToneGenerator.stopRingback()
                        negotiateAndStart(call, message.body)
                    } else if (call.outgoing && message.statusCode == 180 && !call.hasEarlyMedia) {
                        ToneGenerator.startRingback()
                    }
                }

                message.statusCode in 200..299 -> {
                    ToneGenerator.stopRingback()
                    if (call.remoteTag.isNullOrEmpty()) {
                        call.remoteTag = message.toTag()
                    }
                    message.header("Contact")?.let {
                        call.remoteTarget = contactUri(it)
                        if (hasVideoContactCapability(it)) {
                            call.remoteContactHasVideo = true
                        } else if (!isVideoReInvite && !isHoldReInvite && !isSessionReInvite) {
                            call.remoteContactHasVideo = false
                        }
                    }
                    if (isSessionReInvite) {
                        // RFC 4028 refresh: an ordinary re-INVITE whose only job is
                        // keeping the dialog alive past the session expiry.
                        sendAckForReInvite(call, message, respondingCseq)
                        call.sessionCseq = 0L
                        call.sessionBranch = ""
                        if (message.body.isNotBlank()) negotiateAndStart(call, message.body)
                        updateSessionTimer(call, message)
                        notify(call)
                        return
                    }
                    if (isVideoReInvite) {
                        // Our video re-offer was answered: apply the peer's video line.
                        sendAckForReInvite(call, message, respondingCseq)
                        call.videoCseq = 0L
                        call.videoBranch = ""
                        val remoteVideo = if (message.body.isNotBlank()) Sdp.parseVideo(message.body) else null
                        if (remoteVideo != null && !remoteVideo.usable) {
                            Log.i("JioCall", "video refused by ${call.remoteNumber} (m=video 0)")
                            call.videoRefused = true
                            call.wantVideo = false
                            call.cameraOn = false
                            stopVideo(call)
                        } else if (remoteVideo != null) {
                            startVideo(call, remoteVideo)
                        }
                        notify(call)
                        return
                    }
                    if (isHoldReInvite) {
                        // Re-INVITE for hold/unhold: send ACK using the dialog CSeq,
                        // then update audio if SDP is present.  Do NOT change call state
                        // again — it was already set in setHold().
                        sendAckForReInvite(call, message, respondingCseq)
                        call.holdCseq = 0L
                        call.holdBranch = ""
                        if (message.body.isNotBlank()) {
                            negotiateAndStart(call, message.body)
                        } else if (!call.onHold) {
                            scope.launch(Dispatchers.IO) { call.media?.resumeMedia() }
                        }
                        if (settings().autoRecord && !call.recording) {
                            startRecording(call)
                        }
                        notify(call)
                    } else {
                        // Initial INVITE 200 OK
                        sendAck(call, message)
                        updateSessionTimer(call, message)
                        call.state = if (call.onHold) CallState.HELD else CallState.ACTIVE
                        if (call.startedAt == 0L) {
                            call.startedAt = System.currentTimeMillis()
                        }
                        if (message.body.isNotBlank()) {
                            negotiateAndStart(call, message.body)
                        }
                        if (settings().autoRecord && !call.recording) {
                            startRecording(call)
                        }
                        // Check the 200 OK synchronously: a peer that answered m=video 0
                        // rejected video, and a recovery re-INVITE must not be sent.
                        val remoteVideo200 = if (message.body.isNotBlank()) Sdp.parseVideo(message.body) else null
                        if (remoteVideo200 != null && !remoteVideo200.usable) {
                            call.videoRefused = true
                            call.wantVideo = false
                            call.cameraOn = false
                        }
                        notify(call)
                        val recoverDirectVideo = call.outgoing &&
                            call.offerVideoInInvite &&
                            call.wantVideo &&
                            !call.videoActive &&
                            !call.videoRefused &&
                            !call.directVideoRecoveryAttempted &&
                            ((message.body.isBlank() && call.earlyVideoDroppedBeforeConfirm) || call.remoteContactHasVideo)
                        if (recoverDirectVideo ||
                            (call.wantVideo && !call.videoActive && !call.offerVideoInInvite && !call.videoRefused)
                        ) {
                            // Re-enable video if the call was placed audio-only or if early
                            // UPDATE dropped early-media video before 200 OK while peer Contact
                            // still advertises video (or 200 OK itself carried no SDP).
                            if (recoverDirectVideo) call.directVideoRecoveryAttempted = true
                            sendVideoReInvite(call)
                        }
                    }
                }

                message.statusCode >= 300 -> {
                    if (isSessionReInvite) {
                        sendNon2xxAck(call, message, cseqOverride = respondingCseq, branchOverride = call.sessionBranch)
                        call.sessionCseq = 0L
                        call.sessionBranch = ""
                        Log.w(
                            "JioCall",
                            "session refresh for ${call.remoteNumber} failed (${message.statusCode} ${message.reason})",
                        )
                        if (message.statusCode in setOf(405, 481, 501)) {
                            // This network does not take a re-INVITE for refreshes; stop
                            // promising timer support instead of chasing the expiry.
                            call.sessionTimerOurs = false
                            call.sessionTimerJob?.cancel()
                            call.sessionTimerJob = null
                        } else {
                            armSessionRefresh(call, delayMs = 30_000L)
                        }
                        return
                    }
                    if (isVideoReInvite) {
                        sendNon2xxAck(call, message, cseqOverride = respondingCseq, branchOverride = call.videoBranch)
                        call.videoCseq = 0L
                        call.videoBranch = ""
                        Log.w("JioCall", "video re-INVITE failed (${message.statusCode} ${message.reason}); keeping audio")
                        call.wantVideo = call.videoActive
                        notify(call)
                        return
                    }
                    if (isHoldReInvite) {
                        sendNon2xxAck(call, message, cseqOverride = respondingCseq, branchOverride = call.holdBranch)
                        Log.w("JioCall", "Hold re-INVITE failed (${message.statusCode} ${message.reason}); keeping call alive")
                        revertFailedHold(call)
                        return
                    }
                    ToneGenerator.stopRingback()
                    sendNon2xxAck(call, message)
                    call.failureCode = message.statusCode
                    if (message.statusCode == 403 &&
                        call.outgoing &&
                        call.state == CallState.DIALING &&
                        !call.confirmed &&
                        !call.hasEarlyMedia &&
                        call.recoveryAttempts == 0
                    ) {
                        Log.i("JioCall", "INVITE got 403 Forbidden; re-registering/renewing credentials and retrying once")
                        recoverAndRetryOutgoingCall(call, forceCredentialRenew = account.provisioning != null)
                        return
                    }
                    // A video call the network refuses before it connects (488
                    // Not Acceptable Here: the destination has no video) is
                    // redialled as a voice call by SipEngine, so asking for video
                    // never costs the call itself; SipEngine plays busy/end tones.
                    endWithError(call, "Call failed (${message.statusCode} ${message.reason})")
                }
                }
            }

            "BYE" -> if (message.statusCode >= 200) {
                endCall(call, "Call ended")
            }

            "CANCEL" -> Unit
            "PRACK" -> Unit
            "UPDATE" -> {
                // Our own video offer, answered: Jio accepts a video line in an
                // UPDATE (the flow RusTone's operator test records), not in a
                // re-INVITE, which comes back 488.
                if (call.videoOfferIsUpdate && message.cseq() == call.videoCseq && call.videoCseq > 0) {
                    call.videoOfferIsUpdate = false
                    call.videoCseq = 0L
                    call.videoBranch = ""
                    if (message.statusCode in 200..299) {
                        val remoteVideo = if (message.body.isNotBlank()) Sdp.parseVideo(message.body) else null
                        if (remoteVideo == null || !remoteVideo.usable) {
                            Log.i("JioCall", "video refused by ${call.remoteNumber} (m=video 0)")
                            call.videoRefused = true
                            call.wantVideo = false
                            call.cameraOn = false
                            stopVideo(call)
                        } else {
                            startVideo(call, remoteVideo)
                        }
                    } else {
                        Log.w("JioCall", "video UPDATE failed (${message.statusCode} ${message.reason}); keeping audio")
                        call.wantVideo = call.videoActive
                    }
                    notify(call)
                }
            }
        }
    }

    private fun onInvite(message: SipMessage) {
        val incomingCallId = message.callId()
        val existing = calls[incomingCallId]
        if (existing != null) {
            // RFC 3261 §8.2.2.2: an INVITE with the same Call-ID but a different
            // Via branch is a merged/forked request, not a retransmission. Sending
            // 200 OK to it (or treating it as a re-INVITE) creates a second dialog.
            val inviteBranch = message.branch()
            val isInitialInvite = message.cseq() == existing.inviteCseq
            if (isInitialInvite && !inviteBranch.isNullOrEmpty() &&
                !existing.inviteBranch.isNullOrEmpty() && inviteBranch != existing.inviteBranch
            ) {
                Log.i("JioCall", "Rejecting forked INVITE for $incomingCallId (branch $inviteBranch)")
                replyFinal(message, 482, "Loop Detected", existing.localTag)
                return
            }
            if (!existing.answered && !existing.outgoing) {
                // Retransmitted initial INVITE while ringing: never treat as re-INVITE (which sends 200 OK!)
                if (!existing.answering) {
                    reply(message, 180, "Ringing", existing.localTag)
                }
            } else if (!existing.outgoing && !existing.confirmed && isInitialInvite && existing.answered) {
                // Retransmitted initial INVITE while our 200 OK awaits ACK (RFC 3261 §17.2.1)
                retransmitOk(existing)
            } else {
                onReInvite(message, existing)
            }
            return
        }

        val prevTerminated = terminatedInvites[incomingCallId]
        if (prevTerminated != null && System.currentTimeMillis() - prevTerminated.atMs <= 60_000L) {
            Log.i("JioCall", "Ignoring retransmitted/forked INVITE for ended call $incomingCallId -> ${prevTerminated.code}")
            replyFinal(message, prevTerminated.code, prevTerminated.reason, prevTerminated.localTag)
            return
        }

        // Do Not Disturb (DND): reject with 486
        if (settings().dnd) {
            val tag = randomTag(8)
            recordTerminatedInvite(incomingCallId, 486, "Do Not Disturb", tag)
            replyFinal(message, 486, "Do Not Disturb", tag)
            return
        }

        // Call Forwarding: redirect with SIP 302 Moved Temporarily
        if (settings().forwarding && settings().forwardingNumber.isNotBlank()) {
            val rawForward = settings().forwardingNumber.trim()
                .replace(Regex("^(sips?):", RegexOption.IGNORE_CASE), "")
            val forwardTarget = if (rawForward.contains('@')) {
                "sip:$rawForward${if (rawForward.contains("transport=")) "" else transportSuffix()}"
            } else {
                val formatted = applyDialPlan(rawForward).ifEmpty { rawForward }
                val host = account.host().ifEmpty { account.signallingTarget().first }
                "sip:$formatted@$host${transportSuffix()}"
            }
            val tag = randomTag(8)
            recordTerminatedInvite(incomingCallId, 302, "Moved Temporarily", tag)
            replyFinal(message, 302, "Moved Temporarily", tag, extraContact = "<$forwardTarget>")
            return
        }

        // Call Waiting: if already in a call and CW disabled, reject with 486 Busy Here
        val hasActiveCall = calls.values.any { it.answered }
        if (hasActiveCall && !settings().callWaiting) {
            val tag = randomTag(8)
            recordTerminatedInvite(incomingCallId, 486, "Busy Here", tag)
            replyFinal(message, 486, "Busy Here", tag)
            return
        }
        val pai = message.header("P-Asserted-Identity")
        val rpid = message.header("Remote-Party-ID")
        val from = message.headerAny("From", "f").orEmpty()
        val to = message.headerAny("To", "t").orEmpty()
        val preferred = listOfNotNull(pai, rpid, from.ifEmpty { null }).firstOrNull() ?: from
        val call = SipCall(message.callId(), false, account.id, account.title()).apply {
            remoteTag = message.fromTag()
            // Preserve RFC 3261 dialog From/To URIs for subsequent in-dialog requests
            remoteUri = headerUri(from).ifEmpty { headerUri(preferred) }
            localUri = headerUri(to)
            remoteNumber = numberFrom(preferred).ifEmpty { numberFrom(from) }
            remoteName = displayNameFrom(preferred).ifEmpty { displayNameFrom(from) }
            remoteTarget = message.headerAny("Contact", "m")?.let { contactUri(it) } ?: message.requestUri
            pendingInvite = message
            if (message.body.isNotBlank()) latestRemoteSdp = message.body
            videoOfferedByPeer = Sdp.parseVideo(message.body)?.usable == true
            videoLinePresent = Sdp.parseVideo(message.body) != null
            inviteCseq = message.cseq()
            inviteBranch = message.branch()
            dialogCseq = message.cseq()
            media = RtpAudio(context, transport?.localIp.orEmpty())
        }
        calls[call.callId] = call
        runCatching { onIncoming(this, call) }
        // Only send 180 Ringing if the engine accepted the call (did not reject due to busy/call limit)
        if (calls.containsKey(call.callId) && call.state == CallState.RINGING) {
            reply(message, 180, "Ringing", call.localTag)
            notify(call)
        }
    }

    /**
     * A re-INVITE inside an existing dialog: Jio re-offers media before and
     * during a call.  RFC 3261 §14 makes the 200 OK carry an SDP *answer*, and
     * a re-INVITE left unanswered (or answered with a fresh offer) leaves the
     * dialog with no usable media, which is a silent call in both directions.
     */
    private fun onReInvite(message: SipMessage, call: SipCall) {
        val media = call.media ?: RtpAudio(context, transport?.localIp.orEmpty()).also { call.media = it }
        if (message.body.isBlank()) {
            // RFC 3261 §14.2: offerless re-INVITE requires an SDP offer in 200 OK;
            // the peer completes the offer/answer exchange in ACK.
            val address = media.preferredLocalAddress() ?: advertisedAddress(media)
            val offered = call.activeCodec?.let { listOf(it) } ?: CodecSupport.offer(settings().codecs())
            // Offerless re-INVITE: our offer carries video as well, otherwise the
            // peer's answer renegotiates it away.
            val (videoPort, videoDirection) = dialogVideoLine(call)
            val offerBody = Sdp.offer(
                address,
                media.port,
                offered,
                System.currentTimeMillis(),
                videoPort = videoPort,
                videoDirection = videoDirection,
            ).let { if (call.onHold) it.replace("a=sendrecv", "a=sendonly") else it }
            call.reInvitePendingOffer = true
            reply(message, 200, "OK", call.localTag, offerBody, "application/sdp", sessionExpires = message.header("Session-Expires"))
            return
        }
        val sdpEpoch = applyRemoteSdp(call, message.body)
        val offer = Sdp.parse(message.body)
        if (offer == null) {
            reply(message, 488, "Not Acceptable Here", call.localTag)
            return
        }
        offer.address.takeIf { it.isNotBlank() }?.let { media.prepareFor(it) }
        val address = media.preferredLocalAddress() ?: advertisedAddress(media)
        val preferred = CodecSupport.offer(settings().codecs())
        // Keep the framing the stream is already running with once the call
        // is up: an answer that changes it mid-call garbles both directions.
        val align = if (call.answered) media.amrOctetAligned else Sdp.negotiateAmrAlignment(message.body, preferred)
        val remoteVideo = Sdp.parseVideo(message.body)
        if (call.answered && remoteVideo?.usable == true && !call.wantVideo && !call.videoActive) {
            // Peer requested to switch this audio call to video: accept their stream
            // while keeping our local camera off until the user turns it on (RusTone behavior).
            call.wantVideo = true
            call.cameraOn = false
            call.videoRefused = false
            call.videoOfferedByPeer = true
            call.videoUpgradePendingByPeer = true
        }
        val plan = planMedia(offer, preferred, align, signallingHost())
        val answer = plan?.let {
            Sdp.createAnswer(
                message.body, address, media.port, it, System.currentTimeMillis(),
                videoAnswer(call, remoteVideo),
            )
        }
        if (plan == null || answer == null) {
            Log.w("JioCall", "re-INVITE for ${call.remoteNumber}: no common codec (offered=${offer.codecs})")
            reply(message, 488, "Not Acceptable Here", call.localTag)
            return
        }
        reply(message, 200, "OK", call.localTag, answer, "application/sdp", sessionExpires = message.header("Session-Expires"))
        if (call.answered) {
            val epoch = sdpEpoch
            scope.launch(Dispatchers.IO) {
                if (call.sdpEpoch != epoch) return@launch
                startMedia(call, plan)
                if (call.sdpEpoch != epoch) return@launch
                startVideo(call, Sdp.parseVideo(message.body), epoch)
            }
        }
    }

    /** Stores the newest remote SDP and marks older media work as stale. */
    private fun applyRemoteSdp(call: SipCall, sdp: String): Long = synchronized(call) {
        call.latestRemoteSdp = sdp
        val next = call.sdpEpoch + 1
        call.sdpEpoch = next
        next
    }

    private fun onUpdate(message: SipMessage) {
        val call = calls[message.callId()]
        if (call == null) {
            reply(message, 481, "Call/Transaction Does Not Exist", randomTag(8))
            return
        }
        if (call.remoteTag.isNullOrEmpty()) {
            call.remoteTag = message.fromTag()
        }
        message.header("Contact")?.let {
            call.remoteTarget = contactUri(it)
            if (hasVideoContactCapability(it)) call.remoteContactHasVideo = true
        }
        if (message.body.isBlank()) {
            reply(message, 200, "OK", call.localTag)
            return
        }
        val sdpEpoch = applyRemoteSdp(call, message.body)
        val media = call.media ?: RtpAudio(context, transport?.localIp.orEmpty()).also { call.media = it }
        val offer = Sdp.parse(message.body)
        if (offer == null) {
            reply(message, 488, "Not Acceptable Here", call.localTag)
            return
        }
        offer.address.takeIf { it.isNotBlank() }?.let { media.prepareFor(it) }
        val address = media.preferredLocalAddress() ?: advertisedAddress(media)
        val preferred = CodecSupport.offer(settings().codecs())
        val align = if (call.answered) media.amrOctetAligned else Sdp.negotiateAmrAlignment(message.body, preferred)
        val remoteVideo = Sdp.parseVideo(message.body)
        if (call.answered && remoteVideo?.usable == true && !call.wantVideo && !call.videoActive) {
            call.wantVideo = true
            call.cameraOn = false
            call.videoRefused = false
            call.videoOfferedByPeer = true
            call.videoUpgradePendingByPeer = true
        }
        val plan = planMedia(offer, preferred, align, signallingHost())
        val answer = plan?.let {
            Sdp.createAnswer(
                message.body, address, media.port, it, System.currentTimeMillis(),
                videoAnswer(call, remoteVideo),
            )
        }
        if (plan == null || answer == null) {
            Log.w("JioCall", "UPDATE for ${call.remoteNumber}: no common codec (offered=${offer.codecs})")
            reply(message, 488, "Not Acceptable Here", call.localTag)
            return
        }
        val wasAnsweredAtUpdate = call.answered
        if (!wasAnsweredAtUpdate && remoteVideo != null && !remoteVideo.usable && call.outgoing && call.offerVideoInInvite && call.wantVideo) {
            call.earlyVideoDroppedBeforeConfirm = true
            call.videoPendingRemote = null
            if (call.videoActive) stopVideo(call)
            notify(call)
        }
        reply(message, 200, "OK", call.localTag, answer, "application/sdp", sessionExpires = message.header("Session-Expires"))
        if (call.answered || (call.outgoing && !plan.remote.inactive)) {
            if (!call.answered && call.outgoing) {
                call.hasEarlyMedia = true
                ToneGenerator.stopRingback()
            }
            val epoch = sdpEpoch
            scope.launch(Dispatchers.IO) {
                if (call.sdpEpoch != epoch) return@launch
                startMedia(call, plan)
                if (call.sdpEpoch != epoch) return@launch
                val parsedVid = Sdp.parseVideo(message.body)
                if (parsedVid?.usable == true || wasAnsweredAtUpdate) {
                    startVideo(call, parsedVid, epoch)
                }
            }
        }
    }

    private fun retransmitOk(call: SipCall) {
        val invite = call.pendingInvite ?: return
        val media = call.media ?: return
        val address = media.preferredLocalAddress() ?: advertisedAddress(media)
        val sdpOffer = call.latestRemoteSdp ?: invite.body
        val offered = CodecSupport.offer(settings().codecs())
        if (sdpOffer.isBlank()) {
            val (dialogPort, videoDirection) = dialogVideoLine(call)
            val videoPort = if (dialogPort == 0 && call.wantVideo) {
                videoFor(call).also { it.prepareFor("0.0.0.0") }.port
            } else {
                dialogPort
            }
            val body = Sdp.offer(
                address, media.port, offered, System.currentTimeMillis(),
                videoPort = videoPort,
                videoDirection = videoDirection,
            )
            reply(invite, 200, "OK", call.localTag, body, "application/sdp")
            return
        }
        val plan = planMedia(Sdp.parse(sdpOffer) ?: return, offered, media.amrOctetAligned, signallingHost()) ?: return
        val body = Sdp.createAnswer(
            sdpOffer, address, media.port, plan, System.currentTimeMillis(),
            videoAnswer(call, Sdp.parseVideo(sdpOffer)),
        ) ?: return
        reply(invite, 200, "OK", call.localTag, body, "application/sdp")
    }

    private fun negotiateAndStart(
        call: SipCall,
        sdpBody: String?,
        amrOctetAligned: Boolean? = null,
    ) {
        // Capture the SDP version now; if a newer SDP (such as an early UPDATE that
        // disables video) arrives while this coroutine runs, drop the stale work.
        val epoch = call.sdpEpoch
        scope.launch(Dispatchers.IO) {
            if (call.state == CallState.ENDED || call.state == CallState.FAILED) return@launch
            if (call.sdpEpoch != epoch) return@launch
            val remote = sdpBody?.takeIf { it.isNotBlank() }?.let { Sdp.parse(it) } ?: run {
                Log.w("JioCall", "negotiateAndStart: no usable SDP: $sdpBody")
                return@launch
            }
            val plan = planMedia(remote, CodecSupport.offer(settings().codecs()), amrOctetAligned, signallingHost()) ?: run {
                Log.w("JioCall", "negotiateAndStart: no common codec! offered=${CodecSupport.offer(settings().codecs())}, remoteCodecs=${remote.codecs}")
                return@launch
            }
            if (call.state == CallState.ENDED || call.state == CallState.FAILED) return@launch
            if (call.sdpEpoch != epoch) return@launch
            startMedia(call, plan)
            if (call.sdpEpoch != epoch) return@launch
            startVideo(call, Sdp.parseVideo(sdpBody.orEmpty()), epoch)
        }
    }

    private fun startMedia(call: SipCall, plan: MediaPlan) {
        if (call.state == CallState.ENDED || call.state == CallState.FAILED) return
        val media = call.media ?: return
        call.activeCodec = plan.codec
        call.supportsRfc2833 = plan.dtmfPt != null
        val peerHeld = plan.remote.sendOnly || plan.remote.inactive
        media.prepareFor(plan.host)
        media.setDtmfParams(plan.dtmfPt, plan.dtmfRate)
        if (call.onHold || plan.remote.inactive || plan.port <= 0) {
            media.setMuted(true)
            media.setRemotePaused(true)
            media.pauseMedia()
            Log.i("JioCall", "media paused for ${call.remoteNumber} (onHold=${call.onHold}, remoteInactive=${plan.remote.inactive})")
            return
        }
        Log.i(
            "JioCall",
            "media for ${call.remoteNumber}: codec=${plan.codec.mime} pt=${plan.payloadType} " +
                "octetAligned=${plan.octetAligned} peer=${plan.host}:${plan.port} local=${media.port} peerHeld=$peerHeld",
        )
        media.start(
            plan.host,
            plan.port,
            plan.codec,
            plan.payloadType,
            plan.octetAligned,
            currentSpeaker,
            settings().echoCancellation,
            plan.remote.codecs,
            plan.remote.octetAligned,
            plan.modeSet,
            plan.explicitOctetAligned,
        )
        val pauseTx = call.muted || plan.remote.sendOnly
        media.setMuted(pauseTx)
        media.setRemotePaused(false)
    }

    private fun advertisedAddress(media: RtpAudio): String {
        val configured = account.publicAddr.trim()
        if (configured.isNotEmpty()) return media.advertisedAddress(configured)
        // Prefer the IP the kernel routes from (VPN tunnel IP when the tunnel is active).
        val (targetHost, targetPort) = account.signallingTarget()
        val routeIp = LocalAddress.resolveIp(targetHost, targetPort)
        if (routeIp.isNotEmpty()) return media.advertisedAddress(routeIp)
        val local = transport?.localIp?.trim().orEmpty()
        if (local.isNotEmpty() && local != "0.0.0.0") return media.advertisedAddress(local)
        val discovered = discoveredPublicAddr?.trim().orEmpty()
        if (discovered.isNotEmpty() && discovered != "0.0.0.0") return media.advertisedAddress(discovered)
        return media.advertisedAddress("")
    }

    /** The address to fall back on when an offer names no usable media host. */
    private fun signallingHost(): String = account.signallingTarget().first.ifEmpty { account.host() }

    // --------------------------------------------------------------- building

    private fun sendInvite(call: SipCall): Boolean {
        val media = call.media ?: return false
        val connection = transport ?: return false
        if (connection.isClosed()) return false
        val address = advertisedAddress(media)
        // Video needs its RTP port named in the SDP before the INVITE leaves.
        val videoPort = if (call.wantVideo && call.offerVideoInInvite) {
            val video = videoFor(call)
            video.prepareFor("0.0.0.0")
            video.port
        } else {
            0
        }
        val body = Sdp.offer(
            address,
            media.port,
            CodecSupport.offer(settings().codecs()),
            System.currentTimeMillis(),
            videoPort = videoPort,
            videoDirection = if (call.cameraOn) "sendrecv" else "recvonly",
        )
        val request = buildInvite(call, body)
        if (debugLogEnabled) Log.i("JioCall", "sending INVITE:\n$request")
        call.lastInvite = request
        val queued = connection.send(request)
        if (!queued) {
            Log.w("JioCall", "INVITE could not be queued (transport closed)")
            return false
        }
        armInviteBlackHoleWatchdog(call, connection)
        return true
    }

    private fun armInviteBlackHoleWatchdog(call: SipCall, connection: SipTransport) {
        if (account.transport == Transport.UDP || call.recoveryAttempts > 0) return
        scope.launch {
            delay(5_000L)
            if (calls.containsKey(call.callId) &&
                call.outgoing &&
                call.state == CallState.DIALING &&
                !call.gotSipResponse &&
                !call.preparingInvite &&
                !call.confirmed &&
                !call.hasEarlyMedia &&
                call.recoveryAttempts == 0 &&
                transport === connection
            ) {
                Log.w(
                    "JioCall",
                    "No SIP response (100 Trying) within 5s on ${account.transport}; dropping stale socket and retrying call",
                )
                dropConnection("No SIP response from ${account.host()}", connection)
            }
        }
    }

    private fun resendInvite(call: SipCall) {
        call.inviteCseq += 1
        call.dialogCseq = call.inviteCseq
        call.branch = "z9hG4bK" + randomTag(12)
        sendInvite(call)
    }

    private fun buildInvite(call: SipCall, body: String): String {
        val connection = transport ?: return ""
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val builder = StringBuilder()
        builder.append("INVITE $target SIP/2.0\r\n")
        builder.append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=${call.branch};alias\r\n")
        builder.append("Max-Forwards: 70\r\n")
        routeHeader()?.let { builder.append("Route: $it\r\n") }
        builder.append("From: ${fromHeader(call)}\r\n")
        builder.append("To: ${toHeader(call)}\r\n")
        builder.append("Contact: ${contactHeader()}\r\n")
        builder.append("Call-ID: ${call.callId}\r\n")
        builder.append("CSeq: ${call.inviteCseq} INVITE\r\n")
        builder.append("Allow: PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, MESSAGE, OPTIONS\r\n")
        builder.append("Supported: replaces, 100rel, timer, norefersub\r\n")
        builder.append("Session-Expires: 1800\r\n")
        builder.append("Min-SE: 90\r\n")
        builder.append("User-Agent: RusTone/1.0.0\r\n")
        if (account.hideCid) builder.append("Privacy: id\r\n")
        call.authChallenge?.let { challenge ->
            call.authNonceCount += 1
            val header = Digest.authorization(
                challenge, account.authUser(), account.password, "INVITE",
                target, randomTag(8), call.authNonceCount,
            )
            val headerName = if (call.authChallengeIsProxy) "Proxy-Authorization" else "Authorization"
            builder.append("$headerName: $header\r\n")
        }
        builder.append("Content-Type: application/sdp\r\n")
        builder.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
        builder.append(body)
        return builder.toString()
    }

    private fun buildDialogRequest(
        method: String,
        target: String,
        call: SipCall,
        body: String = "",
        contentType: String = "application/sdp",
        branchOverride: String? = null,
        sessionExpiresSec: Int? = null,
    ): String {
        val connection = transport ?: return ""
        val local = connectionEndpoint(connection)
        val viaBranch = branchOverride?.ifEmpty { null } ?: "z9hG4bK${randomTag(12)}"
        val builder = StringBuilder()
        builder.append("$method $target SIP/2.0\r\n")
        builder.append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=$viaBranch\r\n")
        builder.append("Max-Forwards: 70\r\n")
        routeHeader()?.let { builder.append("Route: $it\r\n") }
        builder.append("From: ${fromHeader(call)}\r\n")
        builder.append("To: <${call.remoteUri}>;tag=${call.remoteTag.orEmpty()}\r\n")
        builder.append("Call-ID: ${call.callId}\r\n")
        builder.append("CSeq: ${call.dialogCseq} $method\r\n")
        builder.append("Contact: ${contactHeader()}\r\n")
        builder.append("User-Agent: RusTone/1.0.0\r\n")
        if (sessionExpiresSec != null && sessionExpiresSec > 0) {
            builder.append("Supported: timer\r\n")
            builder.append("Session-Expires: $sessionExpiresSec\r\n")
            builder.append("Min-SE: 90\r\n")
        }
        if (body.isNotEmpty()) {
            builder.append("Content-Type: $contentType\r\n")
            builder.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
            builder.append(body)
        } else {
            builder.append("Content-Length: 0\r\n\r\n")
        }
        return builder.toString()
    }

    private fun sendAck(call: SipCall, response: SipMessage) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val toHeader = response.header("To") ?: run {
            val toTag = response.toTag() ?: call.remoteTag
            "<${call.remoteUri}>${if (!toTag.isNullOrEmpty()) ";tag=$toTag" else ""}"
        }
        val request = buildString {
            append("ACK $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)}\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: ${fromHeader(call)}\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${call.callId}\r\n")
            append("CSeq: ${call.inviteCseq} ACK\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        if (debugLogEnabled) Log.i("JioCall", "sending 2xx ACK:\n$request")
        connection.send(request)
    }

    /**
     * ACK for a re-INVITE 200 OK (hold/unhold).  RFC 3261 §13.2.2.4: the ACK
     * for a re-INVITE is an in-dialog request whose CSeq matches the INVITE.
     */
    private fun sendAckForReInvite(call: SipCall, response: SipMessage, cseq: Long) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val toHeader = response.header("To") ?: run {
            val toTag = response.toTag() ?: call.remoteTag
            "<${call.remoteUri}>${if (!toTag.isNullOrEmpty()) ";tag=$toTag" else ""}"
        }
        val request = buildString {
            append("ACK $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)}\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: ${fromHeader(call)}\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${call.callId}\r\n")
            append("CSeq: $cseq ACK\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        if (debugLogEnabled) Log.i("JioCall", "sending re-INVITE ACK (cseq=$cseq):\n$request")
        connection.send(request)
    }

    private fun sendNon2xxAck(
        call: SipCall,
        response: SipMessage,
        cseqOverride: Long? = null,
        branchOverride: String? = null,
    ) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val toHeader = response.header("To") ?: run {
            val toTag = response.toTag() ?: call.remoteTag
            "<${call.remoteUri}>${if (!toTag.isNullOrEmpty()) ";tag=$toTag" else ""}"
        }
        val viaBranch = branchOverride?.ifEmpty { null } ?: call.branch
        val ackCseq = cseqOverride ?: call.inviteCseq
        val request = buildString {
            append("ACK $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=$viaBranch\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: ${fromHeader(call)}\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${call.callId}\r\n")
            append("CSeq: $ackCseq ACK\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        if (debugLogEnabled) Log.i("JioCall", "sending non-2xx ACK:\n$request")
        connection.send(request)
    }

    private fun revertFailedHold(call: SipCall) {
        val revertedHold = !call.holdTargetState
        synchronized(call) {
            call.holdCseq = 0L
            call.holdBranch = ""
            call.onHold = revertedHold
            call.state = if (revertedHold) CallState.HELD else CallState.ACTIVE
            call.media?.setMuted(call.muted || revertedHold)
            call.media?.setRemotePaused(revertedHold)
        }
        if (!revertedHold) {
            scope.launch(Dispatchers.IO) { call.media?.resumeMedia() }
        }
        notify(call)
    }

    private fun recordCancelledInvite(call: SipCall) {
        val now = System.currentTimeMillis()
        cancelledInvites[call.callId] = CancelledInvite(
            callId = call.callId,
            remoteUri = call.remoteUri,
            remoteTarget = call.remoteTarget,
            localTag = call.localTag,
            localUri = call.localUri,
            inviteCseq = call.inviteCseq,
            atMs = now,
        )
        if (cancelledInvites.size > 32) {
            cancelledInvites.entries.removeIf { now - it.value.atMs > 60_000L }
        }
    }

    private fun sendCancelledAckAndBye(cancelled: CancelledInvite, response: SipMessage) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = response.header("Contact")?.let { contactUri(it) }
            ?: cancelled.remoteTarget.ifEmpty { cancelled.remoteUri }
        val toHeader = response.header("To") ?: run {
            val tag = response.toTag()
            "<${cancelled.remoteUri}>${if (!tag.isNullOrEmpty()) ";tag=$tag" else ""}"
        }
        val fromUri = cancelled.localUri.ifBlank { aorUri() }
        val fromHdr = "<$fromUri>;tag=${cancelled.localTag}"
        val ack = buildString {
            append("ACK $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)}\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: $fromHdr\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${cancelled.callId}\r\n")
            append("CSeq: ${cancelled.inviteCseq} ACK\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        val bye = buildString {
            append("BYE $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)}\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: $fromHdr\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${cancelled.callId}\r\n")
            append("CSeq: ${cancelled.inviteCseq + 1L} BYE\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        connection.send(ack)
        connection.send(bye)
    }

    private fun sendPrack(call: SipCall, response: SipMessage, rseq: String) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val toHeader = response.header("To") ?: run {
            val toTag = response.toTag() ?: call.remoteTag
            "<${call.remoteUri}>${if (!toTag.isNullOrEmpty()) ";tag=$toTag" else ""}"
        }
        call.dialogCseq += 1
        val request = buildString {
            append("PRACK $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=z9hG4bK${randomTag(12)};alias\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: ${fromHeader(call)}\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: ${call.callId}\r\n")
            append("CSeq: ${call.dialogCseq} PRACK\r\n")
            append("RAck: $rseq ${call.inviteCseq} INVITE\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        if (debugLogEnabled) Log.i("JioCall", "sending PRACK:\n$request")
        connection.send(request)
    }

    private fun sendBye(call: SipCall) {
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        call.dialogCseq += 1
        val request = buildDialogRequest("BYE", target, call)
        if (debugLogEnabled) Log.i("JioCall", "sending BYE:\n$request")
        transport?.send(request)
    }

    private fun sendCancel(call: SipCall) {
        val connection = transport ?: return
        val local = connectionEndpoint(connection)
        val target = call.remoteTarget.ifEmpty { call.remoteUri }
        val request = buildString {
            append("CANCEL $target SIP/2.0\r\n")
            append("Via: SIP/2.0/${viaTransport()} $local;rport;branch=${call.branch}\r\n")
            append("Max-Forwards: 70\r\n")
            routeHeader()?.let { append("Route: $it\r\n") }
            append("From: ${fromHeader(call)}\r\n")
            append("To: ${toHeader(call)}\r\n")
            append("Call-ID: ${call.callId}\r\n")
            append("CSeq: ${call.inviteCseq} CANCEL\r\n")
            append("User-Agent: RusTone/1.0.0\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
        connection.send(request)
    }

    private fun reply(
        request: SipMessage,
        code: Int,
        reason: String,
        toTag: String,
        body: String = "",
        contentType: String? = null,
        extraContact: String? = null,
        sessionExpires: String? = null,
    ) {
        val contact = if (code < 400) (extraContact ?: contactHeader()) else extraContact
        val text = buildSipResponse(request, code, reason, toTag, body, contentType, contact, sessionExpires)
        if (debugLogEnabled) Log.i("JioCall", "sending response $code $reason:\n$text")
        transport?.send(text)
    }

    private fun fromHeader(call: SipCall): String {
        if (!call.outgoing && call.localUri.isNotBlank()) {
            return "<${call.localUri}>;tag=${call.localTag}"
        }
        val name = account.displayName.trim()
        val uri = aorUri()
        val namePart = if (name.isNotEmpty()) "\"$name\" " else ""
        if (account.hideCid) return "\"Anonymous\" <sip:anonymous@anonymous.invalid>;tag=${call.localTag}"
        return "$namePart<$uri>;tag=${call.localTag}"
    }

    private fun toHeader(call: SipCall): String {
        val domain = account.domain.trim().ifEmpty { account.host() }
        val number = call.remoteNumber
        val base = if (number.contains('@')) number else "$number@$domain"
        val suffix = transportSuffix()
        val target = if (base.contains("transport=")) base else base + suffix
        val tag = if (call.remoteTag.isNullOrEmpty()) "" else ";tag=${call.remoteTag}"
        return "<sip:$target>$tag"
    }

    /** pjsua's id_uri(): the account's own address, with its transport. */
    private fun aorUri(): String {
        val base = account.sipUri()
        return if (base.contains("transport=")) base else base + transportSuffix()
    }

    /**
     * Every Contact carries `+sip.instance`: pjsua's RFC 5626 instance id, and
     * the value the JioFiber/AirFiber router whitelists this device by. It is
     * appended to UAC, UAS and REGISTER Contacts alike.
     * When [isRegister] is true, RFC 5626 `reg-id=1` is included so the router
     * binds this TLS connection to the registration for incoming calls.
     */
    private fun contactHeader(connection: SipTransport? = transport, isRegister: Boolean = false): String {
        val localIp = connection?.localIp?.trim()?.substringBefore('%').orEmpty()
        val host = account.publicAddr.trim().substringBefore('%').ifEmpty {
            if (localIp.isNotEmpty() && localIp != "0.0.0.0") localIp else discoveredPublicAddr.orEmpty().substringBefore('%')
        }.ifEmpty { "0.0.0.0" }
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val port = connection?.localPort ?: 5060
        val local = "$formattedHost:$port"
        val user = account.number().ifEmpty { "phone" }
        val suffix = when (account.transport) {
            Transport.UDP -> ""
            Transport.TCP -> ";transport=TCP;ob"
            Transport.TLS -> ";transport=TLS;ob"
        }
        val regParam = if (isRegister) ";reg-id=1" else ""
        return "<sip:$user@$local$suffix>;+sip.instance=\"<$instanceId>\"$regParam"
    }

    /** pjsua's transport_suffix(): only TCP and TLS name themselves. */
    private fun transportSuffix(): String = when (account.transport) {
        Transport.UDP -> ""
        Transport.TCP -> ";transport=tcp"
        Transport.TLS -> ";transport=tls"
    }

    private fun viaTransport(): String = when (account.transport) {
        Transport.UDP -> "UDP"
        Transport.TCP -> "TCP"
        Transport.TLS -> "TLS"
    }

    /** The Request-URI for a dialled number, with the account's transport. */
    private fun dialTarget(number: String): String {
        val base = account.dialUri(number)
        return if (base.contains("transport=")) base else base + transportSuffix()
    }

    /**
     * RusTone's `proxy_uris()`: the outbound proxy as a loose route, e.g.
     * `<sip:192.168.29.1:5068;transport=tls;lr>`. The ONT expects requests to
     * carry it; without it the call is refused at the transport level.
     */
    private fun routeHeader(): String? {
        val proxy = account.proxies().firstOrNull() ?: return null
        val clean = proxy.trim().replace(Regex("^(sips?):", RegexOption.IGNORE_CASE), "")
        val (host, port) = splitHostPort(clean, account.defaultPort())
        if (host.isBlank()) return null
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        return "<sip:$formattedHost:$port${transportSuffix()};lr>"
    }

    private fun applyDialPlan(number: String): String {
        val rawTrimmed = number.trim()
        if (rawTrimmed.isEmpty()) return ""
        val prefix = account.dialingPrefix.trim()
        val customPlan = settings().customDialPlan.ifBlank { account.dialPlan }
        if (customPlan.isNotBlank() && (customPlan.contains('<') || customPlan.contains('x') || customPlan.contains('X') || customPlan.contains('['))) {
            // Custom Linksys/Cisco dial plan receives raw input just like RusTone's dialplan.rs,
            // and returning null means no rule matched (blocked call).
            return DialPlan.formatNumber(rawTrimmed, prefix, customPlan).orEmpty()
        }
        val rawClean = com.pp.jiocall.data.PhoneUtils.cleanDialInput(rawTrimmed)
        val isShortOrUssd = rawClean.startsWith("*") || rawClean.startsWith("#") || rawClean.length <= 5
        val sanitized = if (
            prefix.startsWith("+") &&
            rawClean.isNotEmpty() &&
            !rawClean.startsWith("+") &&
            !rawClean.startsWith("00") &&
            !isShortOrUssd
        ) {
            rawClean.trimStart('0').ifEmpty { rawClean }
        } else {
            com.pp.jiocall.data.PhoneUtils.normalizeForDialing(rawTrimmed)
        }
        if (sanitized.isEmpty()) return ""
        var result = if (prefix.isEmpty() || sanitized.startsWith("+") || sanitized.startsWith("*") || sanitized.startsWith("#") || sanitized.length <= 5) {
            sanitized
        } else {
            prefix + sanitized
        }
        val rules = customPlan.split('|').map { it.trim() }.filter { it.contains("=>") }
        for (rule in rules) {
            val (pattern, replacement) = rule.split("=>", limit = 2)
            result = runCatching {
                Regex("^${pattern.trim()}$").replace(result) { match ->
                    replacement.trim().replace("#", match.value).replace("$1", match.groupValues.getOrNull(1).orEmpty())
                }
            }.getOrDefault(result)
        }
        return result.trim()
    }

    private fun notify(call: SipCall) {
        runCatching { onCallUpdate(this, call) }
            .onFailure { Log.e("JioCall", "call update failed", it) }
    }

    private fun endCall(call: SipCall, reason: String, terminalState: CallState = CallState.ENDED) {
        ToneGenerator.stopRingback()
        if (call.state == CallState.ENDED || call.state == CallState.FAILED) return
        Log.i("JioCall", "call ${call.remoteNumber} ended ($terminalState): $reason")
        synchronized(call) { call.pendingInvite = null }
        call.sessionTimerJob?.cancel()
        call.sessionTimerJob = null
        call.state = terminalState
        call.endedAt = System.currentTimeMillis()
        val oldMedia = call.media
        call.media = null
        val stoppedFile = if (call.recording && oldMedia != null) {
            call.recording = false
            oldMedia.stopRecording()
        } else {
            call.recording = false
            null
        }
        if (call.recordingBaseFile != null || stoppedFile != null) {
            call.recordingPath = synchronized(call.recordingFileLock) {
                val base = call.recordingBaseFile
                val merged = when {
                    base != null && stoppedFile != null && stoppedFile.absolutePath != base.absolutePath ->
                        CallRecorder.appendWavSegment(base, stoppedFile)
                    base != null && base.exists() && base.length() > 44L -> base
                    else -> stoppedFile
                }
                CallRecorder.finalizeRecordingFile(context, merged)
            }
            call.recordingBaseFile = null
        }
        if (oldMedia != null) {
            scope.launch(Dispatchers.IO) { oldMedia.stop() }
        }
        if (call.error == null) call.error = reason
        calls.remove(call.callId)
        notify(call)
        if (pendingReconnectAfterCall && !hasProtectedLiveCall() && calls.isEmpty() && account.enabled) {
            pendingReconnectAfterCall = false
            scope.launch { ensureHealthyRegistration(forceProbe = true) }
        }
        restoreNativeAfterVideo()
    }

    private fun endWithError(call: SipCall, reason: String) {
        if (call.state == CallState.ENDED || call.state == CallState.FAILED) return
        call.error = reason
        endCall(call, reason, CallState.FAILED)
    }

    internal companion object {
        fun numberFrom(header: String): String {
            val uri = headerUri(header)
            return uri.removePrefix("sip:").removePrefix("sips:").substringBefore('@').trim()
        }

        internal fun displayNameFrom(header: String): String {
            val trimmed = header.trim()
            if (trimmed.startsWith("\"")) {
                val end = trimmed.indexOf('"', 1)
                return if (end > 0) trimmed.substring(1, end).trim() else ""
            }
            val lt = trimmed.indexOf('<')
            if (lt > 0) {
                val raw = trimmed.substring(0, lt).trim().removePrefix("\"").removeSuffix("\"").trim()
                if (raw.isNotEmpty() && !raw.startsWith("sip:", true) && !raw.startsWith("sips:", true)) {
                    return raw
                }
            }
            return ""
        }

        fun headerUri(header: String): String {
            val start = header.indexOf('<')
            if (start >= 0) {
                val end = header.indexOf('>', start)
                if (end > start) return header.substring(start + 1, end).trim()
            }
            return header.substringBefore(';').trim()
        }

        fun contactUri(header: String): String = headerUri(header)

        /**
         * Formats an RFC 3261 SIP response. Error responses (4xx-6xx) omit dialog-creating
         * `Record-Route`, `Contact` (unless explicitly supplied), `Allow`, and `Supported`
         * headers so proxies/SBCs (such as Jio's ISBC) accept `486 Busy Here` cleanly.
         */
        internal fun buildSipResponse(
            request: SipMessage,
            code: Int,
            reason: String,
            toTag: String,
            body: String = "",
            contentType: String? = null,
            contact: String? = null,
            sessionExpires: String? = null,
        ): String {
            val builder = StringBuilder()
            builder.append("SIP/2.0 $code $reason\r\n")
            request.headersAny("Via", "v").forEach { builder.append("Via: $it\r\n") }
            if (code < 400) {
                request.headers("Record-Route").forEach { builder.append("Record-Route: $it\r\n") }
            }
            request.headerAny("From", "f")?.let { builder.append("From: $it\r\n") }
            val to = request.headerAny("To", "t").orEmpty()
            builder.append("To: ${if (Regex(";tag=", RegexOption.IGNORE_CASE).containsMatchIn(to)) to else "$to;tag=$toTag"}\r\n")
            request.headerAny("Call-ID", "i")?.let { builder.append("Call-ID: $it\r\n") }
            request.header("CSeq")?.let { builder.append("CSeq: $it\r\n") }
            if (contact != null) {
                builder.append("Contact: $contact\r\n")
            }
            if (code < 400) {
                builder.append("Allow: PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, MESSAGE, OPTIONS\r\n")
                builder.append("Supported: replaces, 100rel, timer, norefersub\r\n")
            }
            builder.append("User-Agent: RusTone/1.0.0\r\n")
            // RFC 4028 §7.1: a 2xx to an INVITE/UPDATE that carries Session-Expires
            // has to answer with it, or the network treats the refresh as failed.
            if (sessionExpires != null) {
                builder.append("Supported: timer\r\n")
                builder.append("Session-Expires: $sessionExpires\r\n")
            }
            if (contentType != null) builder.append("Content-Type: $contentType\r\n")
            builder.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n")
            builder.append(body)
            return builder.toString()
        }
    }

}

/** A short random token for tags, branches and Call-IDs. */
internal fun randomTag(length: Int): String {
    val chars = "0123456789abcdef"
    return (1..length).map { chars[sharedRng.nextInt(chars.length)] }.joinToString("")
}

/** Shared RNG so we never create a new Random() per character (which risks
 *  duplicate seeds on fast successive calls). */
private val sharedRng = java.util.Random()

private fun hasVideoContactCapability(contactHeader: String): Boolean {
    val params = contactHeader.substringAfter('>', contactHeader)
    return Regex("(?i)(?:^|[;\\s,])video(?:$|[;\\s,=])").containsMatchIn(params)
}
