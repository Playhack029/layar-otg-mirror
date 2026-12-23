package com.example.layarotgmirror

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {
    data class IpCandidate(
        val interfaceName: String,
        val label: String,
        val address: String,
        val priority: Int
    )

    private val ignoredPrefixes = listOf(
        "rmnet", "ccmni", "pdp", "wwan", "tun", "ppp", "dummy", "sit", "ip6tnl", "clat", "lo"
    )

    fun getLocalIpv4Candidates(): List<IpCandidate> {
        val result = mutableListOf<IpCandidate>()
        try {
            val rawInterfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            val interfaces = Collections.list(rawInterfaces)
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                if (ignoredPrefixes.any { name.startsWith(it) }) continue
                val (label, priority) = classifyInterface(name)
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        result.add(IpCandidate(intf.name, label, ip, priority))
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever was collected safely
        }
        return result.sortedWith(compareBy({ it.priority }, { it.interfaceName }))
    }

    private fun classifyInterface(name: String): Pair<String, Int> {
        return when {
            name.startsWith("rndis") || name.startsWith("usb") ||
                name.startsWith("ncm") || name.startsWith("ecm") ||
                name.startsWith("eth") -> "USB Tethering" to 1

            name.startsWith("ap") || name.startsWith("swlan") ||
                name.startsWith("softap") || name.startsWith("tether") -> "Hotspot" to 2

            name.startsWith("wlan") -> "Wi-Fi" to 3

            else -> "Jaringan Lokal" to 4
        }
    }
}
