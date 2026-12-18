package com.pp.jiocall.sip

/**
 * Decides whether a connected call is dead.
 *
 * pjsua cannot end a call whose SIP transport has gone away, because the peer's
 * BYE can never arrive; the dialog would stay CONFIRMED with the UI showing a
 * live call. The signature of that state is a transport drop during *this* call
 * plus inbound RTP stopping. Media rides UDP independently of the SIP transport,
 * so a drop alone must not end a call, and silence alone must never end one
 * (an IVR can send no RTP for a long time and still be alive).
 *
 * Pure and dependency-free so JVM unit tests can drive it directly.
 */
internal class DeadCallDetector(
    private val silentLimitMs: Long = DEFAULT_SILENT_LIMIT_MS,
) {
    private var transportDropped = false
    private var lastRx = NO_PACKETS
    private var lastProgressAtMs = 0L

    /**
     * Feeds one observation and reports whether the call should be hung up
     * locally. Call it on a fixed tick; [transportDropAtMs] is the last
     * transport drop anywhere in the engine, filtered to this call's transport
     * type by the caller.
     */
    fun observe(
        nowMs: Long,
        callActive: Boolean,
        onHold: Boolean,
        audioActive: Boolean,
        transportDropAtMs: Long,
        callStartedAtMs: Long,
        rxPackets: Long,
    ): Boolean {
        if (!callActive || onHold || !audioActive) {
            lastProgressAtMs = nowMs
            return false
        }
        if (transportDropAtMs <= 0L || transportDropAtMs < callStartedAtMs) {
            // Transport is up (or any drop predated this call); disarm so transient flaps never linger.
            transportDropped = false
            lastProgressAtMs = nowMs
            return false
        }
        if (!transportDropped) {
            transportDropped = true
            // Progress is measured from the drop, so the rx count seen now is
            // the baseline and must not read as a later advance.
            lastRx = rxPackets
            lastProgressAtMs = nowMs
            return false
        }
        if (lastRx < 0L || rxPackets != lastRx) {
            lastRx = rxPackets
            lastProgressAtMs = nowMs
            return false
        }
        return nowMs - lastProgressAtMs >= silentLimitMs
    }

    companion object {
        const val DEFAULT_SILENT_LIMIT_MS = 20_000L
        private const val NO_PACKETS = -1L
    }
}

/**
 * Detects when an active, unmuted call stops transmitting audio packets even
 * though the call itself is not on hold, so the audio device can be reopened
 * automatically rather than transmitting dead silence indefinitely.
 */
internal class AudioTxStallDetector(
    private val stallLimitMs: Long = DEFAULT_STALL_LIMIT_MS,
    private val recoveryCooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private var lastTx = NO_PACKETS
    private var lastProgressAtMs = 0L
    private var lastRecoveryAtMs = 0L

    fun observe(
        nowMs: Long,
        callActive: Boolean,
        onHold: Boolean,
        muted: Boolean,
        audioActive: Boolean,
        txPackets: Long,
    ): Boolean {
        if (!callActive || onHold || muted || !audioActive) {
            lastTx = NO_PACKETS
            lastProgressAtMs = nowMs
            return false
        }
        if (lastTx < 0L || txPackets != lastTx) {
            lastTx = txPackets
            lastProgressAtMs = nowMs
            return false
        }
        if (nowMs - lastProgressAtMs < stallLimitMs) {
            return false
        }
        if (lastRecoveryAtMs > 0L && nowMs - lastRecoveryAtMs < recoveryCooldownMs) {
            return false
        }
        lastRecoveryAtMs = nowMs
        lastProgressAtMs = nowMs
        return true
    }

    companion object {
        const val DEFAULT_STALL_LIMIT_MS = 6_000L
        const val DEFAULT_COOLDOWN_MS = 10_000L
        private const val NO_PACKETS = -1L
    }
}

/**
 * Detects when an active, unheld audio call is actively transmitting outbound RTP
 * but has received zero inbound RTP packets (`rx == 0`) since media activation,
 * triggering a one-shot media re-INVITE recovery to re-negotiate the remote RTP path.
 */
internal class InboundRtpStallDetector(
    private val stallLimitMs: Long = DEFAULT_STALL_LIMIT_MS,
    private val minTxPackets: Long = DEFAULT_MIN_TX_PACKETS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    private var stalledSinceMs = 0L
    private var attempts = 0

    fun observe(
        nowMs: Long,
        callActive: Boolean,
        onHold: Boolean,
        audioActive: Boolean,
        videoActive: Boolean,
        rxPackets: Long,
        txPackets: Long,
    ): Boolean {
        if (attempts >= maxAttempts) return false
        if (!callActive || onHold || !audioActive || videoActive || rxPackets > 0L || txPackets < minTxPackets) {
            stalledSinceMs = 0L
            return false
        }
        if (stalledSinceMs == 0L) {
            stalledSinceMs = nowMs
            return false
        }
        if (nowMs - stalledSinceMs < stallLimitMs) {
            return false
        }
        attempts++
        stalledSinceMs = 0L
        return true
    }

    companion object {
        const val DEFAULT_STALL_LIMIT_MS = 5_000L
        const val DEFAULT_MIN_TX_PACKETS = 25L
        const val DEFAULT_MAX_ATTEMPTS = 1
    }
}
