package com.pp.jiocall.jio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.pp.jiocall.data.JioMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale

/**
 * Talking to a JioFiber/AirFiber router for SIP credentials.
 *
 * The requests themselves live in [RouterHttp], byte for byte what RusTone
 * sends: `request_account` on port 8080 like its `ureq` HTTP client, the
 * credentials service on port 8443 like its hand-written HTTPS request. The
 * credentials service uses HTTPS with the router's self-signed certificate, so
 * its TLS accepts any certificate: these requests only ever go to the router
 * on the local network. Everything blocks, so it runs on IO.
 */
class JioClient(private val context: Context) {

    /** This device's name, as the router and app know it. */
    fun hostname(): String {
        return (context.applicationContext as? com.pp.jiocall.App)?.deviceName
            ?: defaultDeviceName()
    }

    companion object {
        internal fun defaultDeviceName(): String {
            val model = runCatching { Build.MODEL.trim() }.getOrDefault("")
            val brand = runCatching { Build.BRAND.trim() }.getOrDefault("")
                .replaceFirstChar { it.uppercase() }
            return when {
                model.isEmpty() -> brand.ifEmpty { "Android" }
                brand.isEmpty() || model.startsWith(brand, ignoreCase = true) -> model
                else -> "$brand $model"
            }
        }
    }

    /** Where to look for the router, numeric addresses first: this device's
     *  default gateway, then the usual router addresses, then the router name.
     *  The name (`jiofiber.local.html`) only resolves through the router's own
     *  DNS; Private DNS or a custom DNS on the phone makes it fail, so it must
     *  never be the only or first choice. */
    fun candidates(): List<String> {
        val hosts = mutableListOf<String>()
        val manager = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        if (hasVpn(manager)) {
            // Over a VPN the router is reached through the tunnel route (192.168.29.0/24),
            // so try the Jio addresses before a possibly foreign Wi-Fi gateway.
            hosts += JioRouter.ROUTER_FALLBACK_IPS
            gateway()?.let { hosts += it }
        } else {
            gateway()?.let { hosts += it }
            hosts += JioRouter.ROUTER_FALLBACK_IPS
        }
        hosts += JioRouter.ROUTER_NAME
        return hosts.distinct()
    }

    /** The active network's default IPv4 gateway on Wi-Fi/LAN, avoiding cellular or VPN routes. */
    private fun gateway(): String? {
        val manager = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        val active = if (manager != null) runCatching { manager.activeNetwork }.getOrNull() else null
        val caps = if (manager != null && active != null) {
            runCatching { manager.getNetworkCapabilities(active) }.getOrNull()
        } else {
            null
        }
        if (manager != null && active != null && caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            ipv4Gateway(manager, active)?.let { return it }
        }
        wifiGateway()?.let { return it }
        if (manager != null && active != null &&
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) != true &&
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        ) {
            ipv4Gateway(manager, active)?.let { return it }
        }
        return null
    }

    /** True when any VPN network is active (NetBird, WireGuard, Tailscale and so on). */
    private fun hasVpn(manager: ConnectivityManager?): Boolean {
        if (manager == null) return false
        @Suppress("DEPRECATION")
        val networks = runCatching { manager.allNetworks }.getOrNull().orEmpty()
        return networks.any { net ->
            runCatching {
                manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }.getOrDefault(false)
        }
    }

    private fun ipv4Gateway(manager: ConnectivityManager, network: Network): String? {
        val properties = runCatching { manager.getLinkProperties(network) }.getOrNull() ?: return null
        return properties.routes.firstOrNull {
            it.isDefaultRoute && it.gateway is Inet4Address
        }?.gateway?.hostAddress?.takeIf { it.isNotBlank() }
    }

    /** Older fallback: the Wi-Fi DHCP gateway, as the official Jio app reads it. */
    @Suppress("DEPRECATION")
    private fun wifiGateway(): String? = runCatching {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        val gateway = wifi.dhcpInfo?.gateway ?: return null
        if (gateway == 0) return null
        "${gateway and 0xFF}.${(gateway shr 8) and 0xFF}.${(gateway shr 16) and 0xFF}.${(gateway shr 24) and 0xFF}"
    }.getOrNull()

    /** Turns a router name into its numeric IP. Requests and the saved SIP
     *  proxy then keep working when DNS cannot resolve the name. */
    fun numericHost(host: String): String {
        val target = host.trim()
        if (target.isEmpty()) return target
        return runCatching {
            val addresses = InetAddress.getAllByName(target)
            (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress ?: target
        }.getOrDefault(target)
    }

    /** The first candidate that describes a voice line. */
    suspend fun discover(): Pair<String, JioRouter.RouterAccount>? = withContext(Dispatchers.IO) {
        for (host in candidates()) {
            val account = runCatching {
                requestAccount(host, retryConnectionFailures = false, ioTimeoutMs = 4_000)
            }.getOrNull()
            if (account != null) return@withContext numericHost(host) to account
        }
        null
    }

    /** `http://<host>:8080/request_account`: the router's voice line. */
    suspend fun requestAccount(
        host: String,
        retryConnectionFailures: Boolean = true,
        ioTimeoutMs: Int = 8_000,
    ): JioRouter.RouterAccount = withContext(Dispatchers.IO) {
        val target = host.trim()
        if (target.isEmpty()) throw JioException("enter the router's address")
        var response: RouterHttp.Response? = null
        var lastError: JioException? = null
        for (attempt in 0 until 3) {
            try {
                val answer = RouterHttp.getAccount(target, JioRouter.ACCOUNT_PORT, ioTimeoutMs = ioTimeoutMs)
                response = answer
                if (answer.status !in 500..599 || attempt == 2) break
            } catch (e: JioException) {
                lastError = e
                if (!retryConnectionFailures || attempt == 2) throw e
            }
            delay(250L * (attempt + 1))
        }
        val answer = response ?: throw lastError ?: JioException("$target did not answer")
        val resolved = if (answer.status == 400) bareHostRetry(target, ioTimeoutMs) ?: answer else answer
        if (resolved.status !in 200..299) {
            throw JioException(requestAccountError(target, resolved.status, resolved.body), resolved.status)
        }
        JioRouter.parseRouterAccount(resolved.body)
            ?: throw JioException("$target has no SIP voice line")
    }

    /** The old hand-written request (bare `Host`, `Connection: close`), tried
     *  only when the RusTone/`ureq` request gets 400, for an ONT that wants
     *  the other shape. Returns null when it also says 400 (or cannot be
     *  sent), so the caller reports the original answer. */
    private suspend fun bareHostRetry(target: String, ioTimeoutMs: Int): RouterHttp.Response? {
        val answer = runCatching {
            RouterHttp.get(
                target,
                JioRouter.ACCOUNT_PORT,
                "/request_account",
                ioTimeoutMs = ioTimeoutMs,
            )
        }.getOrNull() ?: return null
        return answer.takeIf { it.status != 400 }
    }

    /** What a credentials request got. */
    sealed interface CredentialsAnswer {
        data class Credentials(val credentials: JioRouter.Credentials) : CredentialsAnswer

        /** The router refused (for permanent credentials: this device isn't
         *  registered yet). [detail] is the router's own answer, if it said. */
        data class Refused(val status: Int, val detail: String = "") : CredentialsAnswer
    }

    /** Asks the router for this device's credentials. */
    suspend fun requestCredentials(host: String, name: String, mode: JioMode): CredentialsAnswer =
        withContext(Dispatchers.IO) {
            val query = JioRouter.encodedQuery(JioRouter.credentialsQuery(name, mode, register = false))
            val response = httpsGetWithRetry(host, "/?$query")
            if (response.status != 200) {
                return@withContext CredentialsAnswer.Refused(response.status, shortDetail(response.body))
            }
            CredentialsAnswer.Credentials(JioRouter.parseCredentials(response.body))
        }

    /** New credentials of the kind an account already has (no OTP: a device
     *  the router no longer knows has to be connected again). */
    suspend fun renewCredentials(host: String, name: String, mode: JioMode): JioRouter.Credentials =
        when (val answer = requestCredentials(host, name, mode)) {
            is CredentialsAnswer.Credentials -> answer.credentials
            is CredentialsAnswer.Refused -> if (mode == JioMode.PERMANENT) {
                throw JioException(
                    "the router no longer has this device registered (${answer.status}); use Connect JioFiber/AirFiber again",
                    answer.status,
                )
            } else {
                throw JioException(
                    "the router refused new credentials (${answer.status})${detailSuffix(answer.detail)}",
                    answer.status,
                )
            }
        }

    /** Renews credentials, trying the saved router address first and then the
     *  usual router addresses (the gateway may have changed after a reboot).
     *  Returns the address that answered and the credentials. */
    suspend fun renewCredentialsAtAnyHost(
        preferredHost: String,
        name: String,
        mode: JioMode,
    ): Pair<String, JioRouter.Credentials> {
        val preferred = preferredHost.trim()
        val numeric = candidates().filterNot { it.equals(JioRouter.ROUTER_NAME, ignoreCase = true) }
        // An old account may still name jiofiber.local.html. Try numeric
        // addresses first so a broken DNS cannot block the renewal.
        val hosts = if (preferred.isEmpty() || preferred.equals(JioRouter.ROUTER_NAME, ignoreCase = true)) {
            (numeric + JioRouter.ROUTER_NAME).distinct()
        } else {
            (listOf(preferred) + numeric + JioRouter.ROUTER_NAME).distinct()
        }
        var firstError: Exception? = null
        var lastError: Exception? = null
        for ((index, host) in hosts.withIndex()) {
            try {
                val credentials = renewCredentials(host, name, mode)
                return numericHost(host) to credentials
            } catch (e: JioException) {
                // If a reachable router explicitly refused this device (401/403), probing
                // unrelated fallback IPs will not recover credentials and only wastes timeouts.
                if (e.status == 401 || e.status == 403) throw e
                if (index == 0) firstError = e
                lastError = e
            } catch (e: Exception) {
                if (index == 0) firstError = e
                lastError = e
            }
        }
        throw firstError ?: lastError ?: JioException("no JioFiber/AirFiber router answered")
    }

    /** An OTP on its way: where to, and the router's session for checking it. */
    data class OtpSession(val sentTo: String?, internal val cookie: String)

    /** Registers this device for permanent credentials; the router sends an
     *  OTP to the line's mobile number. */
    suspend fun registerDevice(host: String, name: String): OtpSession = withContext(Dispatchers.IO) {
        // URL-encode spaces/special chars so multi-word Android model names don't break HTTP request lines,
        // while keeping the router's expected trailing `&`.
        val query = JioRouter.encodedQuery(JioRouter.credentialsQuery(name, JioMode.PERMANENT, register = true)) + "&"
        val response = httpsGetWithRetry(host, "/?$query")
        if (response.status != 200) {
            throw JioException(
                "the router didn't register this device (${response.status})${detailSuffix(response.body)}",
                response.status,
            )
        }
        OtpSession(
            sentTo = response.header("X-AMN"),
            cookie = response.header("Set-Cookie").orEmpty().substringBefore(';').trim(),
        )
    }

    /** Checks the OTP; on success the device is registered. */
    suspend fun verifyOtp(host: String, session: OtpSession, otp: String) = withContext(Dispatchers.IO) {
        val code = otp.trim()
        if (code.isEmpty() || !code.all { it.isDigit() }) throw JioException("enter the OTP's digits")
        val headers = if (session.cookie.isNotEmpty()) listOf("Cookie" to session.cookie) else emptyList()
        val response = httpsGetWithRetry(host, "/?OTP=$code", headers)
        if (response.status != 200) {
            throw JioException(
                "the router didn't accept the OTP (${response.status})${detailSuffix(response.body)}",
                response.status,
            )
        }
        Unit
    }

    /** Whether the router still answers; used by the credential refresh. */
    suspend fun isReachable(host: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { requestAccount(host) }.isSuccess
    }

    private fun httpsGet(
        host: String,
        path: String,
        headers: List<Pair<String, String>> = emptyList(),
    ): RouterHttp.Response = RouterHttp.get(
        host = host,
        port = JioRouter.PROVISIONING_PORT,
        path = path,
        headers = headers,
        secure = true,
    )

    /** Retries short 5xx answers (a busy router answers 502 while its voice
     *  service restarts) and quick connection failures a few times. */
    private suspend fun httpsGetWithRetry(
        host: String,
        path: String,
        headers: List<Pair<String, String>> = emptyList(),
    ): RouterHttp.Response {
        var lastResponse: RouterHttp.Response? = null
        var lastError: JioException? = null
        for (attempt in 0 until 3) {
            try {
                val response = httpsGet(host, path, headers)
                lastResponse = response
                if (response.status !in 500..599) return response
            } catch (e: JioException) {
                lastError = e
                if (attempt == 2) throw e
            }
            if (attempt < 2) delay(350L * (attempt + 1))
        }
        return lastResponse ?: throw lastError ?: JioException("the router did not answer")
    }

}

/** What `request_account` failures tell the person holding the phone: the
 *  status, the router's own words, and — for the ONT models that answer the
 *  normal request 400 — what to do about it. */
internal fun requestAccountError(target: String, status: Int, body: String): String {
    val hint = when (status) {
        400 -> ". Something answered, but not like a Jio voice router: make sure the phone is on the " +
            "JioFiber/AirFiber Wi-Fi (not mobile data or a guest network), or the VPN is connected " +
            "to the home network, and that this address opens your ONT's page in a browser"
        else -> ""
    }
    return "$target answered $status${detailSuffix(body)}$hint"
}

private fun detailSuffix(body: String): String {
    val text = shortDetail(body)
    return if (text.isEmpty()) "" else ": $text"
}

private fun shortDetail(body: String): String {
    val text = body.trim().replace(Regex("\\s+"), " ")
    return if (text.isEmpty() || text.length > 200) "" else text
}
