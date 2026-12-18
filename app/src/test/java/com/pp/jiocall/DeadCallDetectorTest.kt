package com.pp.jiocall

import com.pp.jiocall.sip.AudioTxStallDetector
import com.pp.jiocall.sip.DeadCallDetector
import com.pp.jiocall.sip.InboundRtpStallDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * The dead-call watchdog must only ever end a call that is provably dead:
 * a transport drop during the call plus inbound RTP stopping. Every case
 * where the call is still healthy must stay untouched.
 */
class DeadCallDetectorTest {

    private val callStart = 1_000L

    private fun DeadCallDetector.feed(
        nowMs: Long,
        rxPackets: Long,
        dropAtMs: Long = 5_000L,
        active: Boolean = true,
        hold: Boolean = false,
        audio: Boolean = true,
    ): Boolean = observe(
        nowMs = nowMs,
        callActive = active,
        onHold = hold,
        audioActive = audio,
        transportDropAtMs = dropAtMs,
        callStartedAtMs = callStart,
        rxPackets = rxPackets,
    )

    @Test
    fun `transport drop with stalled RTP ends the call after the silent limit`() {
        val detector = DeadCallDetector()

        // Drop seen at 5s: latched, not ended yet.
        assertFalse(detector.feed(5_000, rxPackets = 10))

        // RTP frozen at 10 packets; every tick before 25s stays alive.
        for (t in 7_000L..23_000L step 2_000L) {
            assertFalse("must not end at ${t}ms", detector.feed(t, rxPackets = 10))
        }

        // 20s of silence after the drop: dead.
        assertTrue(detector.feed(25_000, rxPackets = 10))
    }

    @Test
    fun `RTP still flowing after a drop never ends the call`() {
        val detector = DeadCallDetector()
        var rx = 10L
        for (t in 5_000L..125_000L step 2_000L) {
            assertFalse("must not end at ${t}ms", detector.feed(t, rxPackets = rx))
            rx += 100
        }
    }

    @Test
    fun `a held call is never ended even with no RTP`() {
        val detector = DeadCallDetector()
        for (t in 5_000L..125_000L step 2_000L) {
            assertFalse(detector.feed(t, rxPackets = 10, hold = true))
        }
    }

    @Test
    fun `silence without a transport drop never ends the call`() {
        val detector = DeadCallDetector()
        for (t in 0L..120_000L step 2_000L) {
            assertFalse(
                "silence alone must never end a call (${t}ms)",
                detector.feed(t, rxPackets = 0, dropAtMs = 0L),
            )
        }
    }

    @Test
    fun `a transport drop from before the call is ignored`() {
        val detector = DeadCallDetector()
        for (t in 5_000L..125_000L step 2_000L) {
            assertFalse(detector.feed(t, rxPackets = 10, dropAtMs = callStart - 500))
        }
    }

    @Test
    fun `RTP resuming restarts the stall clock`() {
        val detector = DeadCallDetector()
        assertFalse(detector.feed(5_000, rxPackets = 10))

        // 18s of silence, still inside the limit.
        for (t in 7_000L..23_000L step 2_000L) {
            assertFalse(detector.feed(t, rxPackets = 10))
        }

        // RTP comes back: progress restarts.
        assertFalse(detector.feed(25_000, rxPackets = 20))
        for (t in 27_000L..43_000L step 2_000L) {
            assertFalse("must not end at ${t}ms", detector.feed(t, rxPackets = 20))
        }

        // 20s after the last progress again: dead.
        assertTrue(detector.feed(45_000, rxPackets = 20))
    }

    @Test
    fun `an inactive call is never ended by the detector`() {
        val detector = DeadCallDetector()
        for (t in 5_000L..125_000L step 2_000L) {
            assertFalse(detector.feed(t, rxPackets = 10, active = false))
        }
    }

    @Test
    fun `inactive audio media is treated as no evidence, not as death`() {
        val detector = DeadCallDetector()
        for (t in 5_000L..125_000L step 2_000L) {
            assertFalse(detector.feed(t, rxPackets = 10, audio = false))
        }
    }

    @Test
    fun `tx stall triggers recovery once after stall limit when unmuted and active`() {
        val detector = AudioTxStallDetector(stallLimitMs = 6_000L, recoveryCooldownMs = 10_000L)
        assertFalse(detector.observe(1_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 100L))
        assertFalse(detector.observe(5_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 100L))
        assertTrue(detector.observe(7_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 100L))
        // Cooldown suppresses immediate repeat until cooldown elapses
        assertFalse(detector.observe(13_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 100L))
        assertTrue(detector.observe(17_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 100L))
    }

    @Test
    fun `muted or advancing tx never triggers stall recovery`() {
        val detector = AudioTxStallDetector(stallLimitMs = 6_000L, recoveryCooldownMs = 10_000L)
        for (t in 0L..30_000L step 2_000L) {
            assertFalse(detector.observe(t, callActive = true, onHold = false, muted = true, audioActive = true, txPackets = 0L))
        }
        var tx = 1L
        for (t in 32_000L..60_000L step 2_000L) {
            assertFalse(detector.observe(t, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = tx))
            tx += 50L
        }
    }

    @Test
    fun `transport reconnect disarms dead-call watchdog so later silence never ends call`() {
        val detector = DeadCallDetector()
        // Drop detected at 5s while RX=10.
        assertFalse(detector.feed(5_000L, rxPackets = 10L, dropAtMs = 5_000L))
        assertFalse(detector.feed(9_000L, rxPackets = 10L, dropAtMs = 5_000L))

        // Transport recovers at 11s -> transportDownSinceMs returns to 0L.
        assertFalse(detector.feed(11_000L, rxPackets = 10L, dropAtMs = 0L))

        // Even 60s of IVR/DTX silence afterward must never end the call while transport is up.
        for (t in 13_000L..75_000L step 2_000L) {
            assertFalse("must stay alive at ${t}ms", detector.feed(t, rxPackets = 10L, dropAtMs = 0L))
        }
    }

    @Test
    fun `usable IP signature filters loopback and link-local and detects real IP changes`() {
        val addrs = listOf(
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("169.254.1.2"),
            InetAddress.getByName("192.168.29.54"),
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("0.0.0.0"),
        )
        val sig = App.collectUsableIpSignature(addrs)
        assertEquals("192.168.29.54", sig)

        assertFalse(App.shouldNotifyIpChange(sig, "192.168.29.54"))
        assertFalse(App.shouldNotifyIpChange(sig, ""))
        assertTrue(App.shouldNotifyIpChange(sig, "192.168.29.99"))
        assertTrue(App.shouldNotifyIpChange("", sig))
    }

    @Test
    fun `inbound rx=0 stall with active tx triggers one-shot media recovery after 5s`() {
        val detector = InboundRtpStallDetector(stallLimitMs = 5_000L, minTxPackets = 25L, maxAttempts = 1)
        assertFalse(detector.observe(1_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 40L))
        assertFalse(detector.observe(3_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 140L))
        assertFalse(detector.observe(5_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 240L))
        // Triggers once at 6_000L (5_000ms elapsed since stall began at 1_000L)
        assertTrue(detector.observe(6_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 290L))
        // Subsequent ticks do not re-trigger past maxAttempts=1
        assertFalse(detector.observe(12_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 590L))
    }

    @Test
    fun `inbound recovery stays disarmed when rx flows, held, or video active`() {
        val detector = InboundRtpStallDetector(stallLimitMs = 5_000L, minTxPackets = 25L, maxAttempts = 1)
        assertFalse(detector.observe(1_000L, callActive = true, onHold = false, audioActive = true, videoActive = true, rxPackets = 0L, txPackets = 100L))
        assertFalse(detector.observe(7_000L, callActive = true, onHold = true, audioActive = true, videoActive = false, rxPackets = 0L, txPackets = 200L))
        assertFalse(detector.observe(13_000L, callActive = true, onHold = false, audioActive = true, videoActive = false, rxPackets = 5L, txPackets = 300L))
    }

    @Test
    fun `stream counter reset after re-invite rebaselines tx and rx stall detectors`() {
        val txDetector = AudioTxStallDetector(stallLimitMs = 6_000L, recoveryCooldownMs = 10_000L)
        assertFalse(txDetector.observe(1_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 398L))
        // Media re-init resets PJSIP stream tx counter back to 0 and resumes at 50 pkts/2s.
        assertFalse(txDetector.observe(3_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 0L))
        assertFalse(txDetector.observe(5_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 50L))
        assertFalse(txDetector.observe(7_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 150L))
        assertFalse(txDetector.observe(9_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 250L))
        // If TX genuinely stalls at 250 for 6s afterward, detector must still fire.
        assertFalse(txDetector.observe(11_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 250L))
        assertTrue(txDetector.observe(15_000L, callActive = true, onHold = false, muted = false, audioActive = true, txPackets = 250L))

        val deadDetector = DeadCallDetector(silentLimitMs = 20_000L)
        assertFalse(deadDetector.feed(1_000L, rxPackets = 500L, dropAtMs = 500L))
        assertFalse(deadDetector.feed(3_000L, rxPackets = 10L, dropAtMs = 500L))
        assertFalse(deadDetector.feed(15_000L, rxPackets = 20L, dropAtMs = 500L))
        assertFalse(deadDetector.feed(22_000L, rxPackets = 30L, dropAtMs = 500L))
    }
}
