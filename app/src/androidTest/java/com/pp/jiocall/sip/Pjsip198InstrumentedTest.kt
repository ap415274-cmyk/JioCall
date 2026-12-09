package com.pp.jiocall.sip

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.data.Store
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/**
 * Drives the bundled pjsua2 stack (`PjsipAccountSession`) against service number
 * 198 with the account already provisioned in the app, so the native engine is
 * exercised end to end: TLS REGISTER, INVITE, SDP answer, AMR media, hangup.
 *
 * Not part of the shipped app. Run one method with
 * `adb shell am instrument -w -e class \
 *  com.pp.jiocall.sip.Pjsip198InstrumentedTest#pjsua2SurvivesALong198Call \
 *  com.pp.jiocall.test/androidx.test.runner.AndroidJUnitRunner`
 */
@RunWith(AndroidJUnit4::class)
class Pjsip198InstrumentedTest {
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private lateinit var session: PjsipAccountSession

    private fun note(text: String) {
        events += text
        Log.i("Pjsip198Test", text)
    }

    private fun dumpSip(tag: String) {
        for (packet in SipLogBuffer.getLogs().takeLast(16)) {
            note("$tag SIP ${packet.direction} ${packet.remote}: ${packet.firstLine}")
        }
    }

    /** Starts pjsua2 with the app's provisioned account and waits for REGISTERED. */
    private fun startNativeSession(): Context {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = Store(context)
        val account = store.loadAccounts().firstOrNull { it.isUsable() }
            ?: throw AssertionError("No provisioned account in the app")
        note(
            "start: account=${account.username} server=${account.server} transport=${account.transport} " +
                "proxy=${account.proxy} codecs=${store.loadSettings().codecs()}",
        )
        session = PjsipAccountSession(
            context = context,
            initial = account,
            settings = { store.loadSettings() },
            applyDialPlan = { it },
            onRegistration = { state, reason, code -> note("reg state=$state code=$code reason=$reason") },
            onIncoming = { call -> note("incoming ${call.remoteNumber}") },
            onCallUpdate = { call -> note("call state=${call.state} error=${call.error}") },
            onCredentialRefreshRequested = null,
        )
        session.start()
        note("pjsua2 loaded=${PjsipRuntime.isAvailable()}")

        val regDeadline = System.currentTimeMillis() + 30_000L
        while (System.currentTimeMillis() < regDeadline &&
            session.registrationState != RegState.REGISTERED &&
            session.registrationState != RegState.FAILED
        ) {
            Thread.sleep(200L)
        }
        note("registration=${session.registrationState}")
        dumpSip("register")
        if (session.registrationState != RegState.REGISTERED) {
            session.stop(unregister = false)
            throw AssertionError("pjsua2 did not register: ${session.registrationState} — $events")
        }
        return context
    }

    private fun quality(call: SipCall): String =
        runCatching { call.qualityProvider?.invoke()?.toString() }.getOrNull() ?: "quality unavailable"

    @Test
    fun pjsua2RegistersAndDials198() {
        startNativeSession()
        try {
            val call = session.dial("198") ?: throw AssertionError("dial(198) returned null")
            val callDeadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < callDeadline &&
                call.state != CallState.ACTIVE &&
                call.state != CallState.ENDED &&
                call.state != CallState.FAILED
            ) {
                Thread.sleep(200L)
            }
            note("dialing 198 -> state=${call.state} error=${call.error}")
            if (call.state == CallState.ACTIVE) {
                repeat(5) {
                    Thread.sleep(3_000L)
                    note("media quality=${quality(call)}")
                }
            }
            dumpSip("call")
            session.hangup(call)
            Thread.sleep(2_500L)
            note("outcome: state=${call.state} error=${call.error}")
            // With the codecs the bundled .so can decode (G.711 only) Jio answers the
            // AMR-only service number with 488 Not Acceptable Here; that rejection is
            // exactly why AMR accounts run on the Kotlin RTP engine instead.
            assertTrue(
                "pjsua2 must either reach the 198 IVR or be rejected by Jio, not fail locally — $events",
                call.state == CallState.ACTIVE || call.error.orEmpty().contains("488"),
            )
        } finally {
            session.stop(unregister = false)
        }
    }

    /**
     * The 198 IVR holds the call for about two minutes before it sends BYE, which
     * makes it the natural soak test for the native AMR codec: the old bundled
     * libpjsua2.so aborted in the AMR-NB decoder (`basic_op.c` `div_s()`
     * "Division Error") seconds into media. The jf-landline library in `jniLibs`
     * is built without those assertions and has to stay up for the whole call.
     */
    @Test
    fun pjsua2SurvivesALong198Call() {
        startNativeSession()
        try {
            val call = session.dial("198") ?: throw AssertionError("dial(198) returned null")
            val startedAt = System.currentTimeMillis()
            var failed = false
            var best = 0
            while (System.currentTimeMillis() - startedAt < 200_000L) {
                Thread.sleep(10_000L)
                val q = quality(call)
                note("t=${(System.currentTimeMillis() - startedAt) / 1000}s state=${call.state} $q")
                Regex("packetsRx=(\\d+)").find(q)?.groupValues?.get(1)?.toIntOrNull()?.let { best = maxOf(best, it) }
                if (call.state == CallState.ENDED || call.state == CallState.FAILED) {
                    failed = call.state == CallState.FAILED
                    break
                }
            }
            dumpSip("soak")
            note("soak done: state=${call.state} error=${call.error} maxPacketsRx=$best")
            session.hangup(call)
            Thread.sleep(2_000L)
            assertTrue("pjsua2 received no media from 198 — $events", best > 50)
            assertTrue("pjsua2 call failed: ${call.error} — $events", !failed)
        } finally {
            session.stop(unregister = false)
        }
    }
}
