package com.pp.jiocall.sip

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.App
import com.pp.jiocall.data.Account
import com.pp.jiocall.data.AppSettings
import com.pp.jiocall.data.JioMode
import com.pp.jiocall.data.Provisioning
import com.pp.jiocall.data.Transport
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Self-contained 127.0.0.1 test for the native PJSIP session: a REGISTER that
 * gets 502 Bad Gateway must trigger a credential refresh, and a restart or a
 * credential update with the same values must send a fresh REGISTER and recover.
 */
@RunWith(AndroidJUnit4::class)
class PjsipRegistrationRecoveryInstrumentedTest {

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
    fun pjsipRecoversFrom502AndReRegistersAfterSameCredentialUpdate() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        PjsipRuntime.ensureInitialized(listOf("AMR", "PCMA"), ctx)
            ?: throw AssertionError("Native PJSIP runtime unavailable")

        val failRegister = AtomicBoolean(true)
        val server = FakeRegisterServer { failRegister.get() }
        val events = CopyOnWriteArrayList<Pair<RegState, Int>>()
        val refreshCalls = AtomicInteger(0)

        val account = Account(
            id = 901L,
            label = "RegRecovery",
            server = "127.0.0.1:${server.port}",
            proxy = "",
            domain = "127.0.0.1",
            username = "+911234567890",
            password = "pass-1",
            authId = "",
            transport = Transport.TCP,
            registerRefresh = 60,
            keepAlive = 15,
            enabled = true,
            provisioning = Provisioning(
                router = "192.168.29.1",
                mode = JioMode.TEMPORARY,
                autoRefresh = true,
                expiresAt = (System.currentTimeMillis() / 1000L) + 3600L,
            ),
        )

        val session = PjsipAccountSession(
            context = ctx,
            initial = account,
            settings = { AppSettings(audioCodecs = "AMR/8000/1 PCMU/8000/1") },
            applyDialPlan = { it },
            onRegistration = { state, _, code -> events += state to code },
            onIncoming = {},
            onCallUpdate = {},
            onCredentialRefreshRequested = { _, _ -> refreshCalls.incrementAndGet() },
        )

        try {
            session.start()
            awaitCondition(12_000L, "REGISTER #1 returns 502; events=$events") {
                events.any { it.first == RegState.FAILED && it.second == 502 }
            }
            assertTrue("502 must request fresh credentials", refreshCalls.get() >= 1)

            // First recovery: restart from FAILED must actually recreate/register.
            failRegister.set(false)
            session.ensureHealthyRegistration(forceProbe = true)
            awaitCondition(12_000L, "REGISTER #2 returns 200 after FAILED; events=$events, regs=${server.registerCount.get()}") {
                session.registrationState == RegState.REGISTERED && server.registerCount.get() >= 2
            }

            // Same credentials again (router renewal may return the same values):
            // a probe gets 502, then updateAccount must re-register cleanly.
            failRegister.set(true)
            session.updateAccount(account)
            awaitCondition(12_000L, "REGISTER #3 returns 502; events=$events, regs=${server.registerCount.get()}") {
                session.registrationState == RegState.FAILED && server.registerCount.get() >= 3
            }
            failRegister.set(false)
            session.updateAccount(account)
            awaitCondition(12_000L, "REGISTER #4 returns 200 after same-credential update; events=$events, regs=${server.registerCount.get()}") {
                session.registrationState == RegState.REGISTERED && server.registerCount.get() >= 4
            }
        } finally {
            session.stop(unregister = false)
            server.close()
        }
    }

    private fun awaitCondition(timeoutMs: Long, message: String, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50L)
        }
        assertTrue("Timed out after ${timeoutMs}ms: $message", predicate())
    }

    private class FakeRegisterServer(private val shouldFail: () -> Boolean) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        @Volatile private var running = true
        val port: Int get() = server.localPort
        val registerCount = AtomicInteger(0)

        init {
            Thread {
                while (running) {
                    try {
                        val socket = server.accept()
                        Thread { serve(socket) }.apply { isDaemon = true; start() }
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        private fun serve(socket: Socket) {
            runCatching {
                socket.use { conn ->
                    val input = BufferedInputStream(conn.getInputStream())
                    val out = conn.getOutputStream()
                    while (running) {
                        val request = readRequest(input) ?: break
                        if (!request.startsWith("REGISTER ", ignoreCase = true)) continue
                        registerCount.incrementAndGet()
                        val code = if (shouldFail()) "502 Bad Gateway" else "200 OK"
                        val to = header(request, "To").orEmpty()
                        val taggedTo = if (to.contains("tag=", ignoreCase = true)) to else "$to;tag=srvtag"
                        val response = buildString {
                            append("SIP/2.0 ").append(code).append("\r\n")
                            for (name in listOf("Via", "From", "Call-ID", "CSeq")) {
                                header(request, name)?.let { append(name).append(": ").append(it).append("\r\n") }
                            }
                            append("To: ").append(taggedTo).append("\r\n")
                            append("Contact: <sip:srv@127.0.0.1:").append(conn.localPort).append(";transport=tcp>;expires=60\r\n")
                            append("Expires: 60\r\n")
                            append("Content-Length: 0\r\n\r\n")
                        }
                        synchronized(out) {
                            out.write(response.toByteArray(Charsets.ISO_8859_1))
                            out.flush()
                        }
                    }
                }
            }
        }

        private fun readRequest(input: BufferedInputStream): String? {
            val lines = mutableListOf<String>()
            while (true) {
                val line = readLine(input) ?: return if (lines.isEmpty()) null else lines.joinToString("\r\n")
                if (line.isEmpty()) {
                    if (lines.isEmpty()) continue
                    return lines.joinToString("\r\n") + "\r\n\r\n"
                }
                lines += line
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                if (b == '\n'.code) {
                    val text = out.toString("ISO-8859-1")
                    return if (text.endsWith("\r")) text.dropLast(1) else text
                }
                out.write(b)
            }
        }

        private fun header(request: String, name: String): String? =
            request.split("\r\n")
                .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()

        override fun close() {
            running = false
            runCatching { server.close() }
        }
    }
}
