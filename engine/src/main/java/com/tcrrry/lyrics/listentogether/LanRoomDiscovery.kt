package com.tcrrry.lyrics.listentogether

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

/**
 * Zero-config UDP LAN room discovery so guests in the same Wi-Fi/hotspot can join
 * using only the 6-digit pairing code even while VPNs are active on either device.
 */
internal object LanRoomDiscovery {
    const val DISCOVERY_PORT = 8769
    private const val PROBE_PREFIX = "TCRRRY_LT_FIND:"
    private const val REPLY_TYPE = "tcrrry_lan_found"

    data class DiscoveredRoom(
        val hostIp: String,
        val port: Int,
        val code: String,
    )

    class Responder(
        private val context: Context?,
        private val portProvider: () -> Int,
        private val hasRoom: (String) -> Boolean,
        private val lanIpsProvider: () -> List<String>,
        private val discoveryPort: Int = DISCOVERY_PORT,
    ) {
        @Volatile private var stopped = false
        private var socket: DatagramSocket? = null
        private var thread: Thread? = null

        fun start() {
            if (stopped || discoveryPort <= 0) return
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 600
                bind(InetSocketAddress("0.0.0.0", discoveryPort))
            }
            if (context != null) {
                LanBypassNetwork.bindUdpToPhysicalLan(context, sock)
            }
            socket = sock
            val worker = Thread({
                val buf = ByteArray(1024)
                while (!stopped && !sock.isClosed) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
                        if (!raw.startsWith(PROBE_PREFIX)) continue
                        val requestedCode = raw.removePrefix(PROBE_PREFIX).trim()
                        if (!requestedCode.matches(Regex("[0-9]{6}"))) continue
                        if (!hasRoom(requestedCode)) continue
                        val wsPort = portProvider()
                        if (wsPort <= 0) continue

                        val ips = lanIpsProvider()
                        val replyJson = JSONObject()
                            .put("type", REPLY_TYPE)
                            .put("code", requestedCode)
                            .put("port", wsPort)
                            .put("ips", JSONArray(ips))
                            .toString()
                        val bytes = replyJson.toByteArray(StandardCharsets.UTF_8)
                        val replyPacket = DatagramPacket(bytes, bytes.size, packet.address, packet.port)

                        // Reply directly from the listening socket so the source port stays
                        // discoveryPort (required by Hyper-V NAT / stateful firewalls) while
                        // still routing out the bound physical LAN interface.
                        val sentDirect = runCatching {
                            sock.send(replyPacket)
                            true
                        }.getOrDefault(false)
                        if (!sentDirect && !packet.address.isLoopbackAddress &&
                            LanBypassNetwork.findPhysicalLanNetwork(context) != null
                        ) {
                            runCatching {
                                DatagramSocket().use { bypassed ->
                                    if (LanBypassNetwork.bindUdpToPhysicalLan(context, bypassed)) {
                                        bypassed.send(replyPacket)
                                    }
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Throwable) {
                        if (stopped) break
                    }
                }
            }, "tcrrry-lan-discovery-responder").apply {
                isDaemon = true
                start()
            }
            thread = worker
        }

        fun stop() {
            stopped = true
            runCatching { socket?.close() }
            socket = null
            thread = null
        }
    }

    private val DIRECT_LAN_PATTERN = Regex(
        "^([0-9]{1,3}(?:\\.[0-9]{1,3}){3})(?::([0-9]{1,5}))?#([0-9]{6})$",
    )

    internal fun parseDirectLanInput(raw: String): Pair<String, String>? {
        val match = DIRECT_LAN_PATTERN.matchEntire(raw.trim()) ?: return null
        val host = match.groupValues[1]
        if (!LocalRoomServer.isPrivateLanHost(host)) return null
        val portRaw = match.groupValues[2]
        val port = if (portRaw.isEmpty()) LocalRoomServer.PREFERRED_PORT else (portRaw.toIntOrNull() ?: return null)
        if (port !in 1..65535) return null
        val code = match.groupValues[3]
        return "ws://$host:$port/group/ws" to code
    }

    fun discover(
        context: Context?,
        code: String,
        timeoutMs: Long = 3_200L,
        discoveryPort: Int = DISCOVERY_PORT,
        includeLoopback: Boolean = false,
        preferredHostIp: String = "",
        probeCommonSubnets: Boolean = !includeLoopback,
    ): DiscoveredRoom? {
        val cleanCode = code.trim()
        if (!cleanCode.matches(Regex("[0-9]{6}")) || discoveryPort <= 0) return null
        val probeBytes = (PROBE_PREFIX + cleanCode).toByteArray(StandardCharsets.UTF_8)
        val broadcastTargets = collectBroadcastTargets(includeLoopback)
        val wave1Targets = buildWave1UnicastTargets(context, preferredHostIp)
        val scannedPrefixes = wave1Targets.mapTo(HashSet()) { it.substringBeforeLast('.') }
        val wave2Targets = if (probeCommonSubnets) buildCommonSubnetTargets(scannedPrefixes) else emptyList()

        return runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 30
                if (!(includeLoopback && context == null)) {
                    LanBypassNetwork.bindUdpToPhysicalLan(context, sock)
                }

                fun sendProbe(addr: InetAddress) {
                    runCatching {
                        sock.send(DatagramPacket(probeBytes, probeBytes.size, addr, discoveryPort))
                    }
                }

                fun pollReplies(recvBuf: ByteArray, deadline: Long, maxPollMs: Long): DiscoveredRoom? {
                    val pollEnd = minOf(deadline, System.currentTimeMillis() + maxPollMs)
                    while (System.currentTimeMillis() <= pollEnd) {
                        try {
                            val packet = DatagramPacket(recvBuf, recvBuf.size)
                            sock.receive(packet)
                            val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                            val json = JSONObject(raw)
                            if (json.optString("type") != REPLY_TYPE) continue
                            if (json.optString("code") != cleanCode) continue
                            val wsPort = json.optInt("port", -1)
                            if (wsPort !in 1..65535) continue

                            val senderIp = (packet.address as? Inet4Address)?.hostAddress.orEmpty()
                            val advertisedIps = json.optJSONArray("ips")?.let { arr ->
                                (0 until arr.length()).mapNotNull { i ->
                                    arr.optString(i).takeIf { LocalRoomServer.isPrivateLanHost(it) && !it.startsWith("127.") }
                                }
                            }.orEmpty()
                            val chosenIp = when {
                                LocalRoomServer.isPrivateLanHost(senderIp) &&
                                    (!senderIp.startsWith("127.") || includeLoopback) -> senderIp
                                advertisedIps.isNotEmpty() -> advertisedIps.first()
                                else -> continue
                            }
                            return DiscoveredRoom(chosenIp, wsPort, cleanCode)
                        } catch (_: SocketTimeoutException) {
                            return null
                        } catch (_: Exception) {
                        }
                    }
                    return null
                }

                fun sweepTargets(ips: List<String>, recvBuf: ByteArray, deadline: Long): DiscoveredRoom? {
                    var count = 0
                    for (ip in ips) {
                        if (System.currentTimeMillis() >= deadline) return null
                        runCatching { InetAddress.getByName(ip) }.getOrNull()?.let(::sendProbe)
                        count++
                        if (count % 64 == 0) {
                            pollReplies(recvBuf, deadline, 25L)?.let { return it }
                        }
                    }
                    return pollReplies(recvBuf, deadline, 35L)
                }

                val recvBuf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + timeoutMs

                // Wave 1: preferred last host, broadcast targets, and own LAN subnet(s).
                if (LocalRoomServer.isPrivateLanHost(preferredHostIp) && !preferredHostIp.startsWith("127.")) {
                    runCatching { InetAddress.getByName(preferredHostIp) }.getOrNull()?.let(::sendProbe)
                }
                for (addr in broadcastTargets) sendProbe(addr)
                pollReplies(recvBuf, deadline, 60L)?.let { return it }

                if (wave1Targets.isNotEmpty()) {
                    sweepTargets(wave1Targets, recvBuf, deadline)?.let { return it }
                }

                // Wave 2: scan common home/dorm/hotspot /24 subnets (helps WSA Hyper-V NAT reach phone).
                if (wave2Targets.isNotEmpty() && System.currentTimeMillis() < deadline) {
                    sweepTargets(wave2Targets, recvBuf, deadline)?.let { return it }
                }

                // Wait out remaining window with a final broadcast/preferred pulse if still open.
                var lastPulse = System.currentTimeMillis()
                while (System.currentTimeMillis() < deadline) {
                    if (System.currentTimeMillis() - lastPulse >= 500L) {
                        lastPulse = System.currentTimeMillis()
                        if (LocalRoomServer.isPrivateLanHost(preferredHostIp) && !preferredHostIp.startsWith("127.")) {
                            runCatching { InetAddress.getByName(preferredHostIp) }.getOrNull()?.let(::sendProbe)
                        }
                        for (addr in broadcastTargets) sendProbe(addr)
                    }
                    pollReplies(recvBuf, deadline, 250L)?.let { return it }
                }
                null
            }
        }.getOrNull()
    }

    private fun buildWave1UnicastTargets(context: Context?, preferredHostIp: String): List<String> {
        val selfIps = LocalRoomServer.detectLanAddresses(context).toSet()
        val ordered = LinkedHashSet<String>()
        fun addSubnet(ip: String) {
            if (!LocalRoomServer.isPrivateLanHost(ip) || ip.startsWith("127.")) return
            val prefix = ip.substringBeforeLast('.')
            for (host in 1..254) {
                val candidate = "$prefix.$host"
                if (candidate !in selfIps) ordered += candidate
            }
        }
        if (LocalRoomServer.isPrivateLanHost(preferredHostIp) && !preferredHostIp.startsWith("127.")) {
            addSubnet(preferredHostIp)
        }
        for (selfIp in selfIps) {
            addSubnet(selfIp)
        }
        return ordered.toList()
    }

    private fun buildCommonSubnetTargets(alreadyScannedPrefixes: Set<String>): List<String> {
        val commonPrefixes = listOf(
            "10.0.0" to (1..254),
            "192.168.1" to (1..254),
            "192.168.0" to (1..254),
            "192.168.31" to (1..254),
            "192.168.3" to (1..254),
            "192.168.43" to (1..254),
            "172.20.10" to (1..14),
        )
        val result = ArrayList<String>(1600)
        for ((prefix, range) in commonPrefixes) {
            if (prefix in alreadyScannedPrefixes) continue
            for (host in range) {
                result += "$prefix.$host"
            }
        }
        return result
    }

    private fun collectBroadcastTargets(includeLoopback: Boolean): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                if (!up || LanBypassNetwork.isVpnInterfaceName(iface.name)) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) result += bcast
                }
            }
        }
        runCatching { result += InetAddress.getByName("255.255.255.255") }
        if (includeLoopback) {
            runCatching { result += InetAddress.getByName("127.0.0.1") }
        }
        return result.toList()
    }
}
