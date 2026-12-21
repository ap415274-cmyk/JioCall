package com.pp.jiocall.sip

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.IpVersion
import com.pp.jiocall.data.SrtpMode
import com.pp.jiocall.data.Transport
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the custom SIP options against the local test SIP server
 * (test-sip/sip_test_server.py, reachable from the emulator at 10.0.2.2.nip.io).
 *
 * The test drives the same native PJSIP account path the app uses.  Each case
 * registers, places a call to 1000 (or 1001 for the RTP-only negative), and
 * checks that RTP/SRTP media flows both ways.  Cases marked expectSuccess=false
 * must fail (SRTP mandatory against an RTP-only answer).
 */
@RunWith(AndroidJUnit4::class)
class CustomSipOptionsTest {
    private val tag = "CustomSipTest"
    private lateinit var context: Context

    private data class Result(
        val name: String,
        val ok: Boolean,
        val detail: String,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // This test drives the process-wide native engine directly.  An app-side
        // registration would use the same singleton and register the same user
        // again, so stop the app's engine for the whole run.
        runCatching {
            (context.applicationContext as? com.pp.jiocall.App)?.pauseBackgroundEngineForTest()
        }
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        runCatching { ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { ui.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS) }
        }
        // Android 17+ needs this for local-network SIP servers (10.0.2.2 from the emulator).
        if (Build.VERSION.SDK_INT >= 37) {
            runCatching { ui.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_LOCAL_NETWORK) }
        }
    }

    private fun settings() = AppSettings(
        audioCodecs = "pcmu,pcma",
        userAgent = "JioCallCustomTest/1.0",
    )

    /** Server address. 10.0.2.2.nip.io is the host loopback from the emulator;
     *  pass -e sipTestHost <name> to use another server (for example on a phone). */
    private val host: String by lazy {
        InstrumentationRegistry.getArguments().getString("sipTestHost")?.takeIf { it.isNotBlank() }
            ?: "10.0.2.2.nip.io"
    }

    private fun account(
        case: String,
        transport: Transport,
        port: Int,
        srtp: SrtpMode,
    ): Account {
        val host = this.host
        val user = "case_$case@$host"
        return Account(
            id = 1,
            label = "Custom $case",
            server = "$host:$port",
            proxy = "",
            domain = host,
            username = user,
            password = "testpass",
            authId = user,
            transport = transport,
            registerRefresh = 60,
            keepAlive = 15,
            srtp = srtp,
            ice = false,
            ipVersion = IpVersion.DEFAULT,
            headers = "X-Test-Case: $case",
        )
    }

    private fun runCase(
        name: String,
        transport: Transport,
        port: Int,
        srtp: SrtpMode,
        number: String = "1000",
        expectSuccess: Boolean = true,
    ): Result {
        val account = account(name, transport, port, srtp)
        val settings = settings()
        val registration = AtomicReference(RegState.DISABLED)
        val reason = AtomicReference<String?>(null)
        val code = AtomicReference(0)
        val session = PjsipAccountSession(
            context = context,
            initial = account,
            settings = { settings },
            applyDialPlan = { it },
            onRegistration = { state, reasonText, codeValue ->
                registration.set(state)
                reason.set(reasonText)
                code.set(codeValue)
                Log.i(tag, "$name reg state=$state reason=$reasonText code=$codeValue")
            },
            onIncoming = { incoming -> Log.i(tag, "$name unexpected incoming ${incoming.remoteNumber}") },
            onCallUpdate = { call -> Log.i(tag, "$name call state=${call.state} error=${call.error}") },
            onCredentialRefreshRequested = null,
        )
        session.start()

        val regDeadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < regDeadline &&
            registration.get() != RegState.REGISTERED && registration.get() != RegState.FAILED
        ) {
            Thread.sleep(100)
        }
        if (registration.get() != RegState.REGISTERED) {
            session.stop(unregister = false)
            return Result(
                name,
                false,
                "registration=${registration.get()} reason=${reason.get()} code=${code.get()}",
            )
        }

        val call = session.dial(number)
        if (call == null) {
            session.stop(unregister = false)
            return Result(name, expectSuccess, "dial returned null")
        }

        val callDeadline = System.currentTimeMillis() + 20_000
        var quality: CallQuality? = null
        while (System.currentTimeMillis() < callDeadline) {
            if (call.state == CallState.ACTIVE) {
                quality = call.qualityProvider?.invoke()
                val rx = quality?.packetsRx ?: 0
                val tx = quality?.packetsTx ?: 0
                if (rx > 0 && tx > 0) {
                    Thread.sleep(1_500)
                    val q = call.qualityProvider?.invoke() ?: quality
                    val mediaOk = (q?.packetsRx ?: 0) > 0 && (q?.packetsTx ?: 0) > 0
                    session.hangup(call)
                    val endDeadline = System.currentTimeMillis() + 3_000
                    while (System.currentTimeMillis() < endDeadline &&
                        call.state != CallState.ENDED && call.state != CallState.FAILED
                    ) {
                        Thread.sleep(100)
                    }
                    session.stop(unregister = false)
                    val ok = mediaOk && expectSuccess
                    return Result(
                        name,
                        ok,
                        "ACTIVE codec=${q?.codec} rx=${q?.packetsRx} tx=${q?.packetsTx} " +
                            "mos=${q?.mos} expectedSuccess=$expectSuccess",
                    )
                }
            } else if (call.state == CallState.ENDED || call.state == CallState.FAILED) {
                session.stop(unregister = false)
                return Result(name, !expectSuccess, "call ended early state=${call.state} error=${call.error}")
            }
            Thread.sleep(200)
        }

        session.hangup(call)
        session.stop(unregister = false)
        return Result(name, !expectSuccess, "timeout state=${call.state} error=${call.error} quality=$quality")
    }

    @Test
    fun customSipOptions() {
        val results = mutableListOf<Result>()

        fun add(result: Result) {
            results += result
            Log.i(tag, "CASE ${result.name} ok=${result.ok} ${result.detail}")
        }

        add(runCase("udp_rtp", Transport.UDP, 5060, SrtpMode.DISABLED))
        add(runCase("tcp_rtp", Transport.TCP, 5060, SrtpMode.DISABLED))
        add(runCase("tls_self_signed_rtp", Transport.TLS, 5061, SrtpMode.DISABLED))
        add(runCase("srtp_mandatory", Transport.UDP, 5060, SrtpMode.MANDATORY))
        add(runCase("srtp_optional", Transport.UDP, 5060, SrtpMode.OPTIONAL))
        add(runCase("srtp_disabled", Transport.UDP, 5060, SrtpMode.DISABLED))
        add(runCase("tls_srtp_mandatory", Transport.TLS, 5061, SrtpMode.MANDATORY))
        add(runCase("srtp_mandatory_rtp_only_reject", Transport.UDP, 5060, SrtpMode.MANDATORY, number = "1001", expectSuccess = false))

        val summary = results.joinToString(" | ") { "${it.name}=${if (it.ok) "PASS" else "FAIL"} (${it.detail})" }
        Log.i(tag, "SUMMARY $summary")
        println("CUSTOM_SIP_SUMMARY $summary")
        val failures = results.filterNot { it.ok }
        assertTrue("Custom SIP failures: $failures", failures.isEmpty())
    }
}