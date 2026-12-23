package com.winktv.server

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object LanAddressResolver {
    data class AddressCandidate(
        val interfaceName: String,
        val displayName: String,
        val ip: String,
        val isSiteLocal: Boolean
    )

    private val virtualNamePrefixes = listOf(
        "tun", "tap", "ppp", "docker", "dummy", "p2p", "rmnet", "ccmni", "veth",
        "vbox", "vmnet", "utun", "wg", "zt", "tailscale"
    )

    private val virtualDisplayKeywords = listOf(
        "vethernet", "hyper-v", "wsl", "vmware", "virtualbox", "vbox", "tailscale",
        "wireguard", "zerotier", "loopback", "teredo", "isatap", "docker",
        "tap-windows", "wintun", "ppp adapter", "virtual adapter"
    )

    fun isVirtualInterface(name: String, displayName: String = ""): Boolean {
        val lowerName = name.lowercase(Locale.ROOT)
        val lowerDisplay = displayName.lowercase(Locale.ROOT)
        if (lowerName == "lo" || (lowerName.startsWith("lo") && lowerName.length > 2 && lowerName[2].isDigit())) {
            return true
        }
        if (virtualNamePrefixes.any { lowerName.startsWith(it) }) {
            return true
        }
        return virtualDisplayKeywords.any { lowerDisplay.contains(it) }
    }

    /** 優先選擇實體區域網路（乙太網路 / Wi-Fi + site-local IPv4），並排除 Windows 虛擬網卡。 */
    fun rankAndFilter(candidates: List<AddressCandidate>): List<String> =
        candidates
            .filter { !isVirtualInterface(it.interfaceName, it.displayName) }
            .sortedByDescending { candidate ->
                val lowerName = candidate.interfaceName.lowercase()
                val lowerDisplay = candidate.displayName.lowercase()
                val ifaceBonus = when {
                    lowerName.startsWith("eth") || lowerName.startsWith("en") ||
                        lowerDisplay.contains("ethernet") || lowerDisplay.contains("gigabit") ||
                        lowerDisplay.contains("pcie") || lowerDisplay.contains("乙太網路") -> 30
                    lowerName.startsWith("wlan") || lowerDisplay.contains("wi-fi") ||
                        lowerDisplay.contains("wireless") || lowerDisplay.contains("無線") -> 25
                    else -> 0
                }
                val siteBonus = if (candidate.isSiteLocal) 50 else 0
                ifaceBonus + siteBonus
            }
            .map { it.ip }
            .distinct()

    fun ipv4Addresses(): List<String> = try {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
        val candidates = interfaces.flatMap { nic ->
            nic.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                .mapNotNull { addr ->
                    addr.hostAddress?.let { ip ->
                        AddressCandidate(
                            interfaceName = nic.name.orEmpty(),
                            displayName = nic.displayName.orEmpty(),
                            ip = ip,
                            isSiteLocal = addr.isSiteLocalAddress
                        )
                    }
                }
        }
        rankAndFilter(candidates)
    } catch (_: Exception) {
        emptyList()
    }
}
