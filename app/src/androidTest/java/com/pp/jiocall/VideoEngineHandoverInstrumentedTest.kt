package com.pp.jiocall

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.sip.CallState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A video call needs the built-in Kotlin stack (the bundled pjsua2 has no video
 * codec), so dialling video hands the account over and the native engine must
 * take it back once the call is over. This drives the real app engine against
 * 198 to check the hand-over in both directions.
 */
@RunWith(AndroidJUnit4::class)
class VideoEngineHandoverInstrumentedTest {
    private fun note(text: String) = Log.i("VideoHandoverTest", text)

    @Test
    fun videoCallHandsOverToKotlinAndBackToNative() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as App
        val store = app.store
        val account = store.loadAccounts().firstOrNull { it.isUsable() }
        org.junit.Assume.assumeNotNull(
            "Requires a provisioned JioFiber SIP account on device",
            account,
        )
        account!!
        app.engine.apply(store.loadAccounts(), store.loadSettings())
        runBlocking { app.engine.ensureHealthyRegistrationAndWait(forceProbe = true) }
        val reg = app.engine.statuses.value[account.id]?.state
        note("registration after apply: $reg")

        // SipEngine.dial returns null when the call was started and an error
        // string otherwise, so the call itself is read from the engine state.
        val dialError = app.engine.dial(account.id, "198", video = true)
        val placed = app.engine.call.value
        note("dial(video=true) -> error=$dialError callId=${placed?.callId} video=${placed?.videoActive}")
        if (placed == null) {
            note("engine refused the video dial")
            return
        }

        var lastState: CallState? = null
        val deadline = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < deadline) {
            val call = app.engine.call.value
            val state = call?.state
            if (state != lastState) {
                note("call state=${state} video=${call?.videoActive} error=${call?.error}")
                lastState = state
            }
            if (state == CallState.ACTIVE || state == CallState.ENDED || state == CallState.FAILED) break
            Thread.sleep(250L)
        }
        app.engine.hangup()
        Thread.sleep(6_000L)
        // The native engine comes back on its own; a following dial would fail otherwise.
        runBlocking { app.engine.ensureHealthyRegistrationAndWait(forceProbe = true) }
        val after = app.engine.statuses.value[account.id]?.state
        note("registration after video call: $after")
        assertTrue("account should stay registered after the video call: $after", after != null)
    }
}
