package com.tcrrry.lyrics.listentogether

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import javax.net.SocketFactory

/**
 * Resolves the underlying physical Wi-Fi / Ethernet / hotspot Android [Network]
 * so LAN room sockets and UDP discovery bypass active TUN VPN routes.
 */
internal object LanBypassNetwork {
    private val VPN_PREFIXES = listOf("tun", "tap", "ppp", "utun", "clash", "mihomo", "sing", "dummy", "rmnet", "ccmni")
    private val TUNNEL_ONLY_PREFIXES = listOf("tun", "tap", "ppp", "utun", "clash", "mihomo", "sing", "dummy")

    fun isVpnInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        return VPN_PREFIXES.any { lower.startsWith(it) }
    }

    fun isTunnelInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        return TUNNEL_ONLY_PREFIXES.any { lower.startsWith(it) }
    }

    fun findPhysicalLanNetwork(context: Context?): Network? {
        if (context == null) return null
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            var bestPriority = Int.MAX_VALUE
            var bestNetwork: Network? = null
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                val priority = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                    else -> continue
                }
                if (priority < bestPriority) {
                    val hasPrivateV4 = cm.getLinkProperties(network)?.linkAddresses?.any { la ->
                        val addr = la.address
                        addr is Inet4Address && !addr.isLoopbackAddress &&
                            LocalRoomServer.isPrivateLanHost(addr.hostAddress.orEmpty())
                    } == true
                    if (hasPrivateV4) {
                        bestPriority = priority
                        bestNetwork = network
                    }
                }
            }
            bestNetwork
        }.getOrNull()
    }

    fun physicalLanIpv4Addresses(context: Context?): List<String> {
        if (context == null) return emptyList()
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            val ranked = ArrayList<Pair<Int, String>>()
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                val priority = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                    else -> continue
                }
                val linkProps = cm.getLinkProperties(network) ?: continue
                for (la in linkProps.linkAddresses) {
                    val addr = la.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (LocalRoomServer.isPrivateLanHost(ip) && !ip.startsWith("127.")) {
                        ranked += priority to ip
                    }
                }
            }
            ranked.sortedBy { it.first }.map { it.second }.distinct()
        }.getOrDefault(emptyList())
    }

    fun socketFactoryForLan(context: Context?, host: String): SocketFactory? {
        if (context == null || host.isBlank() || host.startsWith("127.")) return null
        if (!LocalRoomServer.isPrivateLanHost(host)) return null
        return findPhysicalLanNetwork(context)?.socketFactory
    }

    fun bindUdpToPhysicalLan(context: Context?, socket: DatagramSocket): Boolean {
        val network = findPhysicalLanNetwork(context) ?: return false
        return bindUdpToNetwork(network, socket)
    }

    fun findPhysicalInternetNetwork(context: Context?): Network? {
        if (context == null) return null
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            var bestPriority = Int.MAX_VALUE
            var bestNetwork: Network? = null
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val basePriority = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
                    else -> continue
                }
                val priority = if (network == active) basePriority else basePriority + 1
                if (priority < bestPriority) {
                    bestPriority = priority
                    bestNetwork = network
                }
            }
            bestNetwork
        }.getOrNull()
    }

    fun isFakeIpV4(addr: Inet4Address): Boolean {
        val bytes = addr.address
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        // Clash / Mihomo Fake-IP default pool 198.18.0.0/15 (RFC 2544)
        return first == 198 && (second == 18 || second == 19)
    }

    internal fun selectIpv4From(addresses: Array<out InetAddress>?, allowFakeIp: Boolean): Inet4Address? {
        val v4s = addresses?.filterIsInstance<Inet4Address>().orEmpty()
        return v4s.firstOrNull { !isFakeIpV4(it) } ?: if (allowFakeIp) v4s.firstOrNull() else null
    }

    fun resolveIpv4(network: Network?, host: String): Inet4Address? {
        // Explicit physical network bypass cannot route Clash/Mihomo 198.18.0.0/15 Fake-IPs.
        if (network != null) {
            return selectIpv4From(runCatching { network.getAllByName(host) }.getOrNull(), allowFakeIp = false)
        }
        // Default route (e.g. WSA behind Windows Mihomo TUN) relies on Fake-IP resolution when present.
        return selectIpv4From(runCatching { InetAddress.getAllByName(host) }.getOrNull(), allowFakeIp = true)
    }

    fun bindUdpToNetwork(network: Network?, socket: DatagramSocket): Boolean {
        if (network == null) return false
        return runCatching {
            network.bindSocket(socket)
            true
        }.getOrDefault(false)
    }

    fun isGlobalUnicastIpv6(addr: Inet6Address): Boolean {
        if (addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress ||
            addr.isAnyLocalAddress
        ) {
            return false
        }
        val bytes = addr.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xE0) == 0x20
    }

    fun findPhysicalIpv6InternetNetwork(context: Context?): Network? {
        if (context == null) return null
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            var bestPriority = Int.MAX_VALUE
            var bestNetwork: Network? = null
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val hasGlobalV6 = cm.getLinkProperties(network)?.linkAddresses?.any { la ->
                    val addr = la.address
                    addr is Inet6Address && isGlobalUnicastIpv6(addr)
                } == true
                if (!hasGlobalV6) continue
                val basePriority = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
                    else -> continue
                }
                val priority = if (network == active) basePriority else basePriority + 1
                if (priority < bestPriority) {
                    bestPriority = priority
                    bestNetwork = network
                }
            }
            bestNetwork
        }.getOrNull()
    }

    fun physicalGlobalIpv6Addresses(context: Context?): List<String> {
        if (context == null) return emptyList()
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            val ranked = ArrayList<Pair<Int, String>>()
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val priority = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                    else -> continue
                }
                val linkProps = cm.getLinkProperties(network) ?: continue
                for (la in linkProps.linkAddresses) {
                    val addr = la.address
                    if (addr is Inet6Address && isGlobalUnicastIpv6(addr)) {
                        val ip = addr.hostAddress?.substringBefore('%')
                        if (!ip.isNullOrBlank()) ranked += priority to ip
                    }
                }
            }
            ranked.sortedBy { it.first }.map { it.second }.distinct()
        }.getOrDefault(emptyList())
    }

    fun resolveIpv6(network: Network?, host: String): Inet6Address? {
        val addrs = if (network != null) {
            runCatching { network.getAllByName(host) }.getOrNull()
        } else {
            runCatching { InetAddress.getAllByName(host) }.getOrNull()
        } ?: return null
        return addrs.filterIsInstance<Inet6Address>().firstOrNull { isGlobalUnicastIpv6(it) }
    }
}
