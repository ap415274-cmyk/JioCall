package com.pp.jiocall.sip

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale

/**
 * Picks the local IPv4 address for SIP and RTP with VPN tunnels in mind
 * (NetBird, WireGuard, Tailscale and other Android VPN apps).
 *
 * The kernel routing table is the source of truth: a UDP socket is connected
 * to the destination and the OS picks the source address and interface
 * (Wi-Fi, Ethernet, cellular or a VPN tunnel interface such as tun0, wt0 or
 * wg0). No packets are sent by [DatagramSocket.connect].
 *
 * When the routing probe is not available, interfaces are scanned and VPN
 * tunnel names are preferred, then Wi-Fi / Ethernet, then anything else.
 * This matches the routing logic of the jf-landline appliance.
 */
internal object LocalAddress {

    /** Source IPv4 address the kernel would use to reach [targetHost]:[targetPort], or "". */
    fun resolveIp(targetHost: String?, targetPort: Int): String {
        val host = cleanHost(targetHost)
        if (host.isNotEmpty()) {
            try {
                val socket = DatagramSocket()
                try {
                    socket.connect(InetAddress.getByName(host), if (targetPort > 0) targetPort else 5068)
                    val local = socket.localAddress
                    if (local != null && !local.isAnyLocalAddress && !local.isLoopbackAddress) {
                        val ip = local.hostAddress?.substringBefore('%')
                        if (!ip.isNullOrEmpty() && ip != "0.0.0.0") return ip
                    }
                } finally {
                    runCatching { socket.close() }
                }
            } catch (_: Exception) {
                // Fall through to the interface scan.
            }
        }
        return fallbackIp()
    }

    /** Compares two IP strings, treating equivalent IPv6 spellings as the same address. */
    fun sameAddress(a: String, b: String): Boolean {
        if (a == b) return true
        return runCatching {
            InetAddress.getByName(a.trim()) == InetAddress.getByName(b.trim())
        }.getOrDefault(false)
    }

    private fun fallbackIp(): String {
        try {
            val tunnels = mutableListOf<String>()
            val lan = mutableListOf<String>()
            val other = mutableListOf<String>()
            for (intf in NetworkInterface.getNetworkInterfaces() ?: return "") {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name?.lowercase(Locale.US).orEmpty()
                for (addr in intf.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress?.substringBefore('%') ?: continue
                    if (ip.isEmpty() || ip == "0.0.0.0") continue
                    when {
                        isTunnelName(name) -> tunnels += ip
                        name.contains("wlan") || name.contains("eth") || name.contains("wifi") -> lan += ip
                        else -> other += ip
                    }
                }
            }
            return tunnels.firstOrNull() ?: lan.firstOrNull() ?: other.firstOrNull() ?: ""
        } catch (_: Exception) {
            return ""
        }
    }

    private fun isTunnelName(name: String): Boolean =
        name.contains("tun") || name.contains("wt") || name.contains("wg") ||
            name.contains("vpn") || name.contains("ppp") || name.contains("ipsec")

    private fun cleanHost(raw: String?): String {
        var host = raw?.trim().orEmpty()
        if (host.startsWith("sip:", true) || host.startsWith("sips:", true)) host = host.substringAfter(':')
        host = host.trim().removePrefix("<").removeSuffix(">")
        host = host.substringBefore(';')
        if (host.startsWith("[")) return host.substringAfter('[').substringBefore(']')
        // A bare IPv6 literal has more than one colon; keep it whole.
        if (host.count { it == ':' } > 1) return host.trim()
        val colon = host.indexOf(':')
        if (colon != -1) host = host.substring(0, colon)
        return host.trim()
    }
}
