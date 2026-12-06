package com.tcrrry.lyrics.listentogether

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Kotlin UDP hole-punching peer for cross-network Listen Together P2P.
 *
 * Replaces offscreen WebView WebRTC to avoid the 15s ICE abort timer during manual
 * code exchange, bypasses VPN TUN routing via [LanBypassNetwork], enforces IPv4 STUN
 * discovery with NAT keepalive, and delivers ordered, AES-256-GCM authenticated
 * room messages up to 32 KiB.
 */
internal class DirectUdpPeer(
    private val context: Context?,
    private val session: String,
    private val initialOffer: DirectRoomCode?,
    private val onEvent: (String, String) -> Unit,
    stunServers: List<Pair<String, Int>>? = null,
    private val allowLoopbackCandidate: Boolean = false,
    private val eventDispatcher: ((Runnable) -> Unit)? = null,
    private val ipv6Only: Boolean = true,
    private val localIpv6Provider: (() -> List<String>)? = null,
) : DirectTransport {

    private val resolvedStunServers: List<Pair<String, Int>> =
        stunServers ?: if (ipv6Only) DEFAULT_IPV6_STUN_SERVERS else DEFAULT_STUN_SERVERS

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()
    private val sendLock = Object()
    private val roleByte: Byte = if (initialOffer == null) 0 else 1
    private val expectedRemoteRole: Byte = if (initialOffer == null) 1 else 0
    private val aadSessionBytes = session.toByteArray(Charsets.UTF_8)

    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var sessionKey: SecretKeySpec? = null
    @Volatile private var ready = false
    @Volatile private var openEmitted = false
    @Volatile private var closeEmitted = false
    @Volatile private var closed = false
    @Volatile private var activePeer: InetSocketAddress? = null
    @Volatile private var punchTargets: List<InetSocketAddress> = emptyList()
    @Volatile private var stunKeepaliveTargets: List<Pair<InetSocketAddress, InetSocketAddress>> = emptyList()
    @Volatile private var localNatType: String = "unk"
    @Volatile private var localSecretBase64: String = ""

    @Volatile private var txPunchCount = 0
    @Volatile private var sendErrCount = 0
    @Volatile private var rxRawCount = 0
    @Volatile private var rxAuthCount = 0
    @Volatile private var rxDropCount = 0
    @Volatile private var rxStunOkCount = 0
    @Volatile private var stunPortDrifted = false
    @Volatile private var pendingAckBursts = 0

    private var txSeq = 0L
    private var maxRxSeq = -1L
    private var rxWindowMask = 0L
    private var nextOutgoingMsgId = 1
    private var nextExpectedIncomingMsgId = 1

    private val unackedChunks = ConcurrentHashMap<ChunkKey, PendingChunk>()
    private val incomingFragments = HashMap<Int, IncomingMessage>()
    private val completedMessages = HashMap<Int, String>()

    private data class ChunkKey(val msgId: Int, val chunkIndex: Int)

    private class PendingChunk(
        val msgId: Int,
        val chunkIndex: Int,
        val chunkCount: Int,
        val data: ByteArray,
        val createdAtMs: Long,
        @Volatile var lastSentAtMs: Long = 0L,
    )

    private class IncomingMessage(val chunkCount: Int, val createdAtMs: Long) {
        val parts = arrayOfNulls<ByteArray>(chunkCount)
        var receivedCount = 0
    }

    init {
        Thread({ startup() }, "tcrrry-p2p-udp-init").apply {
            isDaemon = true
            start()
        }
    }

    override fun isReady(): Boolean = ready && !closed

    override fun diagnosticSummary(): String =
        "role=${if (initialOffer == null) "host" else "guest"} nat=$localNatType targets=${punchTargets.size} " +
            "txPunch=$txPunchCount sendErr=$sendErrCount rxRaw=$rxRawCount rxAuth=$rxAuthCount " +
            "rxDrop=$rxDropCount stunOk=$rxStunOkCount drifted=$stunPortDrifted"

    override fun acceptAnswer(payload: String) {
        if (closed || initialOffer != null) return
        val answer = runCatching {
            val json = JSONObject(payload)
            require(json.optString("session") == session)
            val arr = json.getJSONArray("candidates")
            val candidates = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val ep = arr.getString(i)
                val valid = if (ipv6Only) DirectRoomCode.isValidIpv6Endpoint(ep) else DirectRoomCode.isValidEndpoint(ep)
                if (valid) candidates += ep
            }
            val secret = json.getString("secret")
            val nat = json.optString("nat", "unk")
            Triple(secret, candidates, nat)
        }.getOrNull() ?: run {
            emitSafe("failed")
            return
        }
        val (saltB64, candidates, remoteNat) = answer
        if (candidates.isEmpty() || localSecretBase64.isEmpty()) {
            emitSafe("failed")
            return
        }
        val key = deriveSessionKey(localSecretBase64, session, saltB64)
        sessionKey = key
        punchTargets = buildPunchTargets(candidates, includeSymmetricProbe = (remoteNat == "sym" || localNatType == "sym"))
        synchronized(sendLock) {
            sendLock.notifyAll()
        }
    }

    override fun send(message: String) {
        if (!isReady()) return
        val bytes = message.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_MESSAGE_BYTES) return
        val chunkCount = ((bytes.size + CHUNK_PAYLOAD_BYTES - 1) / CHUNK_PAYLOAD_BYTES).coerceAtLeast(1)
        val msgId = synchronized(sendLock) {
            val id = nextOutgoingMsgId++
            val now = uptimeMs()
            for (index in 0 until chunkCount) {
                val from = index * CHUNK_PAYLOAD_BYTES
                val to = minOf(from + CHUNK_PAYLOAD_BYTES, bytes.size)
                val slice = Arrays.copyOfRange(bytes, from, to)
                unackedChunks[ChunkKey(id, index)] = PendingChunk(id, index, chunkCount, slice, now)
            }
            sendLock.notifyAll()
            id
        }
        if (msgId <= 0) return
    }

    override fun close() {
        val wasClosed: Boolean
        synchronized(sendLock) {
            wasClosed = closed
            closed = true
            ready = false
            sendLock.notifyAll()
        }
        if (wasClosed) return
        // If startup hasn't created or started sendLoop yet, closing socket safely here on background
        // is fine; Socket.close() itself is non-network I/O and safe on any thread.
        if (!openEmitted) {
            runCatching { socket?.close() }
        }
    }

    private fun startup() {
        val offer = initialOffer
        if (offer != null) {
            if (!offer.isUdpV3() || offer.session != session || offer.candidates.isEmpty()) {
                emitSafe("failed")
                return
            }
            if (ipv6Only && offer.candidates.none { DirectRoomCode.isValidIpv6Endpoint(it) }) {
                emitSafe("failed")
                return
            }
        }

        if (ipv6Only) {
            startupIpv6(offer)
            return
        }

        val physicalInternet = LanBypassNetwork.findPhysicalInternetNetwork(context)
        var selectedSocket: DatagramSocket? = null
        var bypassedVpn = false
        var stunResults = ArrayList<Pair<InetSocketAddress, InetSocketAddress>>()

        if (resolvedStunServers.isNotEmpty() && physicalInternet != null) {
            val probeSocket = runCatching { DatagramSocket(InetSocketAddress("0.0.0.0", 0)) }.getOrNull()
            if (probeSocket != null) {
                val bound = LanBypassNetwork.bindUdpToNetwork(physicalInternet, probeSocket)
                if (bound) {
                    val results = queryStunServers(probeSocket, physicalInternet)
                    if (results.isNotEmpty()) {
                        selectedSocket = probeSocket
                        bypassedVpn = true
                        stunResults = results
                    } else {
                        runCatching { probeSocket.close() }
                    }
                } else {
                    runCatching { probeSocket.close() }
                }
            }
        }

        if (selectedSocket == null) {
            val fallbackSocket = runCatching { DatagramSocket(InetSocketAddress("0.0.0.0", 0)) }.getOrElse {
                emitSafe("failed")
                return
            }
            selectedSocket = fallbackSocket
            if (resolvedStunServers.isNotEmpty()) {
                stunResults = queryStunServers(fallbackSocket, network = null)
            }
        }

        if (closed) {
            runCatching { selectedSocket.close() }
            return
        }

        val localPort = selectedSocket.localPort
        val srflxCandidates = LinkedHashSet<String>()
        for ((_, mapped) in stunResults) {
            val ip = (mapped.address as? Inet4Address)?.hostAddress ?: continue
            if (mapped.port in 1..65535) {
                srflxCandidates += "$ip:${mapped.port}"
            }
        }

        val hostCandidates = LinkedHashSet<String>()
        for (lanIp in detectLocalLanIpv4()) {
            hostCandidates += "$lanIp:$localPort"
        }
        if (allowLoopbackCandidate) {
            hostCandidates += "127.0.0.1:$localPort"
        }

        val allCandidates = ArrayList<String>(12)
        srflxCandidates.forEach { if (allCandidates.size < 12) allCandidates += it }
        hostCandidates.forEach { if (allCandidates.size < 12 && it !in allCandidates) allCandidates += it }

        if (allCandidates.isEmpty()) {
            runCatching { selectedSocket.close() }
            emitSafe("no-candidates")
            return
        }

        val nat = classifyNat(stunResults.map { it.second })
        finishStartup(selectedSocket, allCandidates, srflxCandidates.size, hostCandidates.size, nat, bypassedVpn, stunResults, offer)
    }

    private fun startupIpv6(offer: DirectRoomCode?) {
        val physicalIpv6 = LanBypassNetwork.findPhysicalIpv6InternetNetwork(context)
        val udpSocket = runCatching {
            DatagramSocket(InetSocketAddress(InetAddress.getByName("::"), 0))
        }.getOrElse {
            emitSafe("no-ipv6")
            return
        }
        val bypassedVpn = physicalIpv6 != null && LanBypassNetwork.bindUdpToNetwork(physicalIpv6, udpSocket)
        var stunResults = ArrayList<Pair<InetSocketAddress, InetSocketAddress>>()
        if (resolvedStunServers.isNotEmpty()) {
            stunResults = queryStunServers(udpSocket, if (bypassedVpn) physicalIpv6 else null)
        }
        if (closed) {
            runCatching { udpSocket.close() }
            return
        }

        val localPort = udpSocket.localPort
        val srflxCandidates = LinkedHashSet<String>()
        for ((_, mapped) in stunResults) {
            val addr = mapped.address as? Inet6Address ?: continue
            if (!LanBypassNetwork.isGlobalUnicastIpv6(addr)) continue
            val ip = addr.hostAddress?.substringBefore('%') ?: continue
            if (mapped.port in 1..65535) {
                srflxCandidates += "[$ip]:${mapped.port}"
            }
        }

        val hostCandidates = LinkedHashSet<String>()
        val localIps = localIpv6Provider?.invoke() ?: detectLocalGlobalIpv6()
        for (v6 in localIps) {
            hostCandidates += "[$v6]:$localPort"
        }
        if (allowLoopbackCandidate) {
            hostCandidates += "[::1]:$localPort"
        }

        val allCandidates = ArrayList<String>(12)
        srflxCandidates.forEach { if (allCandidates.size < 12) allCandidates += it }
        hostCandidates.forEach { if (allCandidates.size < 12 && it !in allCandidates) allCandidates += it }

        if (allCandidates.isEmpty()) {
            runCatching { udpSocket.close() }
            emitSafe("no-ipv6")
            return
        }

        finishStartup(udpSocket, allCandidates, srflxCandidates.size, hostCandidates.size, "v6", bypassedVpn, stunResults, offer)
    }

    private fun finishStartup(
        selectedSocket: DatagramSocket,
        allCandidates: List<String>,
        srflxCount: Int,
        hostCount: Int,
        nat: String,
        bypassedVpn: Boolean,
        stunResults: List<Pair<InetSocketAddress, InetSocketAddress>>,
        offer: DirectRoomCode?,
    ) {

        localNatType = nat
        stunKeepaliveTargets = stunResults.toList()
        socket = selectedSocket

        val code = if (offer == null) {
            val secretBytes = ByteArray(32).also { rng.nextBytes(it) }
            val secret = Base64.encodeToString(secretBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            localSecretBase64 = secret
            DirectRoomCode(
                session = session,
                kind = "offer",
                sdp = "",
                version = 3,
                secret = secret,
                candidates = allCandidates,
                nat = nat,
            )
        } else {
            val saltBytes = ByteArray(16).also { rng.nextBytes(it) }
            val salt = Base64.encodeToString(saltBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            sessionKey = deriveSessionKey(offer.secret, session, salt)
            punchTargets = buildPunchTargets(
                offer.candidates,
                includeSymmetricProbe = (offer.nat == "sym" || nat == "sym"),
            )
            DirectRoomCode(
                session = session,
                kind = "answer",
                sdp = "",
                version = 3,
                secret = salt,
                candidates = allCandidates,
                nat = nat,
            )
        }

        val gatheredStats = JSONObject()
            .put("host", hostCount)
            .put("srflx", srflxCount)
            .put("nat", nat)
            .put("bypassVpn", bypassedVpn)
            .toString()

        emitSafe("ready")
        emitSafe("gathered", gatheredStats)
        emitSafe("description", code.encode())

        startIoLoops(selectedSocket)
    }

    private fun startIoLoops(udpSocket: DatagramSocket) {
        val recvThread = Thread({ receiveLoop(udpSocket) }, "tcrrry-p2p-udp-recv").apply {
            isDaemon = true
        }
        val sendThread = Thread({ sendLoop(udpSocket) }, "tcrrry-p2p-udp-send").apply {
            isDaemon = true
        }
        recvThread.start()
        sendThread.start()
    }

    private fun receiveLoop(udpSocket: DatagramSocket) {
        runCatching { udpSocket.soTimeout = 120 }
        val buf = ByteArray(2048)
        while (!closed && !udpSocket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                udpSocket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            if (closed || packet.length < HEADER_SIZE) continue
            val sender = packet.socketAddress as? InetSocketAddress ?: continue
            if (isStunPacket(buf, packet.length)) {
                val mapped = parseStunResponse(buf, packet.length, txId = null)
                if (mapped != null) {
                    rxStunOkCount++
                    val initial = stunKeepaliveTargets.firstOrNull { it.first == sender }?.second
                    if (initial != null && (initial.port != mapped.port || initial.address != mapped.address)) {
                        stunPortDrifted = true
                    }
                }
                continue
            }
            rxRawCount++
            handleIncomingPacket(buf, packet.length, sender)
        }
    }

    private fun sendLoop(udpSocket: DatagramSocket) {
        val loopStartAt = uptimeMs()
        var lastStunKeepaliveAt = loopStartAt
        var lastPunchAt = 0L
        var lastAckBurstAt = 0L
        var lastPingAt = 0L
        var lastRecvSnapshot = loopStartAt

        while (!closed && !udpSocket.isClosed) {
            val now = uptimeMs()
            val key = sessionKey
            val currentPeer = activePeer
            val targets = punchTargets
            val keepaliveTargets = stunKeepaliveTargets

            if (key == null) {
                // Host waiting for Answer: keep all NAT pinholes warm with periodic STUN binding packets.
                if (keepaliveTargets.isNotEmpty() && now - lastStunKeepaliveAt >= STUN_KEEPALIVE_INTERVAL_MS) {
                    for ((server, _) in keepaliveTargets) {
                        sendStunKeepalive(udpSocket, server)
                    }
                    lastStunKeepaliveAt = now
                }
            } else if (!ready) {
                // Active hole punching: Guest punches indefinitely without 15s cutoff; Host punches briskly after Answer.
                val punchInterval = if (initialOffer != null && now - loopStartAt > 2_000L) {
                    PUNCH_GUEST_WAIT_INTERVAL_MS
                } else {
                    PUNCH_ACTIVE_INTERVAL_MS
                }
                if (targets.isNotEmpty() && (lastPunchAt == 0L || now - lastPunchAt >= punchInterval)) {
                    for (target in targets) {
                        sendEncryptedPacket(udpSocket, key, PKT_PUNCH, ByteArray(0), target)
                    }
                    txPunchCount++
                    lastPunchAt = now
                }
                if (keepaliveTargets.isNotEmpty() && now - lastStunKeepaliveAt >= STUN_KEEPALIVE_INTERVAL_MS) {
                    for ((server, _) in keepaliveTargets) {
                        sendStunKeepalive(udpSocket, server)
                    }
                    lastStunKeepaliveAt = now
                }
            } else {
                // Connected session.
                if (currentPeer != null) {
                    if (pendingAckBursts > 0 && (lastAckBurstAt == 0L || now - lastAckBurstAt >= 80L)) {
                        sendEncryptedPacket(udpSocket, key, PKT_PUNCH_ACK, ByteArray(0), currentPeer)
                        pendingAckBursts--
                        lastAckBurstAt = now
                    }
                    // Retransmit unacked DATA chunks.
                    for (chunk in unackedChunks.values) {
                        if (now - chunk.createdAtMs > RELIABLE_SEND_TIMEOUT_MS) {
                            emitClosedOnce("closed")
                            break
                        }
                        if (chunk.lastSentAtMs == 0L || now - chunk.lastSentAtMs >= RETRANSMIT_INTERVAL_MS) {
                            val payload = encodeDataChunk(chunk.msgId, chunk.chunkIndex, chunk.chunkCount, chunk.data)
                            sendEncryptedPacket(udpSocket, key, PKT_DATA, payload, currentPeer)
                            chunk.lastSentAtMs = now
                        }
                    }
                    if (now - lastPingAt >= HEARTBEAT_INTERVAL_MS) {
                        sendEncryptedPacket(udpSocket, key, PKT_PING, ByteArray(0), currentPeer)
                        lastPingAt = now
                    }
                }
                synchronized(sendLock) {
                    if (lastActivityAtMs > 0L) lastRecvSnapshot = lastActivityAtMs
                }
                if (now - lastRecvSnapshot > SESSION_IDLE_TIMEOUT_MS) {
                    emitClosedOnce("closed")
                    break
                }
            }

            if (ready && !openEmitted) {
                openEmitted = true
            }

            val sleepMs = when {
                unackedChunks.isNotEmpty() -> 35L
                key != null && !ready -> 110L
                else -> 250L
            }
            synchronized(sendLock) {
                if (!closed && unackedChunks.values.none { it.lastSentAtMs == 0L }) {
                    runCatching { sendLock.wait(sleepMs) }
                }
            }
        }

        // Send best-effort encrypted CLOSE packets off the Main thread before closing UDP socket.
        val key = sessionKey
        val currentPeer = activePeer
        if (key != null && currentPeer != null && !udpSocket.isClosed) {
            repeat(2) {
                runCatching { sendEncryptedPacket(udpSocket, key, PKT_CLOSE, ByteArray(0), currentPeer) }
            }
        }
        runCatching { udpSocket.close() }
    }

    @Volatile private var lastActivityAtMs = 0L

    private fun handleIncomingPacket(buf: ByteArray, length: Int, sender: InetSocketAddress) {
        val key = sessionKey ?: run { rxDropCount++; return }
        if (buf[0] != MAGIC_0 || buf[1] != MAGIC_1 || buf[2] != MAGIC_2 || buf[3] != MAGIC_3) { rxDropCount++; return }
        if (buf[4] != WIRE_VERSION) { rxDropCount++; return }
        val pktType = buf[5]
        val senderRole = buf[6]
        if (senderRole != expectedRemoteRole) { rxDropCount++; return }

        val pktSeq = ByteBuffer.wrap(buf, 7, 8).long
        if (pktSeq < 0L) { rxDropCount++; return }
        synchronized(sendLock) {
            if (!isAcceptableReplaySeq(pktSeq)) { rxDropCount++; return }
        }

        val nonce = buildNonce(senderRole, pktSeq)
        val ciphertextLen = length - HEADER_SIZE
        if (ciphertextLen < GCM_TAG_BYTES) { rxDropCount++; return }
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BYTES * 8, nonce))
            cipher.updateAAD(aadSessionBytes)
            cipher.updateAAD(buf, 0, HEADER_SIZE)
            cipher.doFinal(buf, HEADER_SIZE, ciphertextLen)
        } catch (_: Exception) {
            rxDropCount++
            return
        }

        val now = uptimeMs()
        val becameOpen: Boolean
        synchronized(sendLock) {
            if (!isAcceptableReplaySeq(pktSeq)) { rxDropCount++; return }
            markReplaySeqSeen(pktSeq)
            rxAuthCount++
            lastActivityAtMs = now
            if (pktType == PKT_CLOSE) {
                ready = false
                emitClosedOnce("closed")
                return
            }
            activePeer = sender
            becameOpen = !ready && (pktType == PKT_PUNCH || pktType == PKT_PUNCH_ACK || pktType == PKT_DATA || pktType == PKT_PING)
            if (becameOpen) {
                ready = true
                pendingAckBursts = 2
            }
        }

        if (becameOpen) {
            openEmitted = true
            emitSafe("open")
            synchronized(sendLock) { sendLock.notifyAll() }
        }

        when (pktType) {
            PKT_PUNCH -> {
                val udpSocket = socket
                if (udpSocket != null && !udpSocket.isClosed) {
                    sendEncryptedPacket(udpSocket, key, PKT_PUNCH_ACK, ByteArray(0), sender)
                }
            }
            PKT_PING -> {
                val udpSocket = socket
                if (udpSocket != null && !udpSocket.isClosed) {
                    sendEncryptedPacket(udpSocket, key, PKT_PONG, ByteArray(0), sender)
                }
            }
            PKT_ACK -> handleIncomingAck(plaintext)
            PKT_DATA -> handleIncomingData(plaintext, key, sender)
            else -> Unit
        }
    }

    private fun handleIncomingAck(payload: ByteArray) {
        if (payload.size != 6) return
        val bb = ByteBuffer.wrap(payload)
        val msgId = bb.int
        val chunkIndex = bb.short.toInt() and 0xFFFF
        unackedChunks.remove(ChunkKey(msgId, chunkIndex))
    }

    private fun handleIncomingData(payload: ByteArray, key: SecretKeySpec, sender: InetSocketAddress) {
        if (payload.size < 8) return
        val bb = ByteBuffer.wrap(payload)
        val msgId = bb.int
        val chunkIndex = bb.short.toInt() and 0xFFFF
        val chunkCount = bb.short.toInt() and 0xFFFF
        if (msgId <= 0 || chunkCount !in 1..MAX_CHUNKS_PER_MESSAGE || chunkIndex !in 0 until chunkCount) return

        val ackPayload = ByteBuffer.allocate(6).putInt(msgId).putShort(chunkIndex.toShort()).array()
        socket?.takeIf { !it.isClosed }?.let { udp ->
            sendEncryptedPacket(udp, key, PKT_ACK, ackPayload, sender)
        }

        val delivered = ArrayList<String>()
        synchronized(sendLock) {
            if (msgId < nextExpectedIncomingMsgId || completedMessages.containsKey(msgId)) return
            val now = uptimeMs()
            incomingFragments.entries.removeIf { now - it.value.createdAtMs > 30_000L }
            if (incomingFragments.size >= MAX_INFLIGHT_MESSAGES && !incomingFragments.containsKey(msgId)) return
            val entry = incomingFragments.getOrPut(msgId) { IncomingMessage(chunkCount, now) }
            if (entry.chunkCount != chunkCount) return
            if (entry.parts[chunkIndex] == null) {
                val slice = ByteArray(payload.size - 8)
                System.arraycopy(payload, 8, slice, 0, slice.size)
                entry.parts[chunkIndex] = slice
                entry.receivedCount++
            }
            if (entry.receivedCount == entry.chunkCount) {
                incomingFragments.remove(msgId)
                var totalSize = 0
                for (part in entry.parts) totalSize += part?.size ?: 0
                if (totalSize <= MAX_MESSAGE_BYTES) {
                    val assembled = ByteArray(totalSize)
                    var pos = 0
                    for (part in entry.parts) {
                        val bytes = part ?: continue
                        System.arraycopy(bytes, 0, assembled, pos, bytes.size)
                        pos += bytes.size
                    }
                    completedMessages[msgId] = String(assembled, Charsets.UTF_8)
                }
                while (true) {
                    val nextText = completedMessages.remove(nextExpectedIncomingMsgId) ?: break
                    nextExpectedIncomingMsgId++
                    delivered += nextText
                }
            }
        }
        for (text in delivered) {
            emitSafe("message", text)
        }
    }

    private fun isAcceptableReplaySeq(seq: Long): Boolean {
        if (seq > maxRxSeq) return true
        val delta = maxRxSeq - seq
        if (delta >= 64L) return false
        return (rxWindowMask and (1L shl delta.toInt())) == 0L
    }

    private fun markReplaySeqSeen(seq: Long) {
        if (seq > maxRxSeq) {
            val shift = seq - maxRxSeq
            rxWindowMask = if (shift >= 64L) 1L else ((rxWindowMask shl shift.toInt()) or 1L)
            maxRxSeq = seq
        } else {
            val delta = (maxRxSeq - seq).toInt()
            if (delta in 0..63) {
                rxWindowMask = rxWindowMask or (1L shl delta)
            }
        }
    }

    private fun sendEncryptedPacket(
        udpSocket: DatagramSocket,
        key: SecretKeySpec,
        type: Byte,
        payload: ByteArray,
        target: InetSocketAddress,
    ) {
        if (udpSocket.isClosed) return
        val seq: Long
        val ciphertext: ByteArray
        val header = ByteArray(HEADER_SIZE)
        synchronized(sendLock) {
            seq = txSeq++
            header[0] = MAGIC_0
            header[1] = MAGIC_1
            header[2] = MAGIC_2
            header[3] = MAGIC_3
            header[4] = WIRE_VERSION
            header[5] = type
            header[6] = roleByte
            ByteBuffer.wrap(header, 7, 8).putLong(seq)
            val nonce = buildNonce(roleByte, seq)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BYTES * 8, nonce))
            cipher.updateAAD(aadSessionBytes)
            cipher.updateAAD(header)
            ciphertext = cipher.doFinal(payload)
        }
        val wire = ByteArray(HEADER_SIZE + ciphertext.size)
        System.arraycopy(header, 0, wire, 0, HEADER_SIZE)
        System.arraycopy(ciphertext, 0, wire, HEADER_SIZE, ciphertext.size)
        try {
            udpSocket.send(DatagramPacket(wire, wire.size, target))
        } catch (_: Exception) {
            sendErrCount++
        }
    }

    private fun buildNonce(role: Byte, seq: Long): ByteArray {
        val nonce = ByteArray(12)
        nonce[0] = role
        ByteBuffer.wrap(nonce, 1, 8).putLong(seq)
        return nonce
    }

    private fun encodeDataChunk(msgId: Int, chunkIndex: Int, chunkCount: Int, data: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + data.size)
        buf.putInt(msgId)
        buf.putShort(chunkIndex.toShort())
        buf.putShort(chunkCount.toShort())
        buf.put(data)
        return buf.array()
    }

    private fun queryStunServers(
        udpSocket: DatagramSocket,
        network: android.net.Network?,
    ): ArrayList<Pair<InetSocketAddress, InetSocketAddress>> {
        val out = ArrayList<Pair<InetSocketAddress, InetSocketAddress>>()
        for ((host, port) in resolvedStunServers) {
            if (closed) break
            val addr: InetAddress = if (ipv6Only) {
                LanBypassNetwork.resolveIpv6(network, host)
            } else {
                LanBypassNetwork.resolveIpv4(network, host)
            } ?: continue
            val server = InetSocketAddress(addr, port)
            val mapped = querySingleStun(udpSocket, server)
            if (mapped != null) {
                out += server to mapped
                if (out.size >= 2) break
            }
        }
        return out
    }

    private fun querySingleStun(udpSocket: DatagramSocket, server: InetSocketAddress): InetSocketAddress? {
        val prevTimeout = runCatching { udpSocket.soTimeout }.getOrDefault(0)
        return try {
            udpSocket.soTimeout = STUN_TIMEOUT_MS
            val txId = ByteArray(12).also { rng.nextBytes(it) }
            val req = ByteBuffer.allocate(20)
                .putShort(0x0001)
                .putShort(0x0000)
                .putInt(STUN_MAGIC_COOKIE)
                .put(txId)
                .array()
            udpSocket.send(DatagramPacket(req, req.size, server))
            val replyBuf = ByteArray(1024)
            repeat(4) {
                val packet = DatagramPacket(replyBuf, replyBuf.size)
                udpSocket.receive(packet)
                if (packet.address != server.address || packet.port != server.port) return@repeat
                val parsed = parseStunResponse(replyBuf, packet.length, txId)
                if (parsed != null) return parsed
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { udpSocket.soTimeout = prevTimeout }
        }
    }

    private fun sendStunKeepalive(udpSocket: DatagramSocket, server: InetSocketAddress) {
        val txId = ByteArray(12).also { rng.nextBytes(it) }
        val req = ByteBuffer.allocate(20)
            .putShort(0x0001)
            .putShort(0x0000)
            .putInt(STUN_MAGIC_COOKIE)
            .put(txId)
            .array()
        runCatching { udpSocket.send(DatagramPacket(req, req.size, server)) }
    }

    private fun isStunPacket(buf: ByteArray, length: Int): Boolean {
        if (length < 20) return false
        val cookie = ByteBuffer.wrap(buf, 4, 4).int
        return (buf[0].toInt() and 0xC0) == 0 && cookie == STUN_MAGIC_COOKIE
    }

    private fun parseStunResponse(buf: ByteArray, length: Int, txId: ByteArray?): InetSocketAddress? {
        if (length < 20) return null
        val bb = ByteBuffer.wrap(buf, 0, length)
        if (bb.short.toInt() != 0x0101) return null
        val msgLen = bb.short.toInt() and 0xFFFF
        if (bb.int != STUN_MAGIC_COOKIE || msgLen > bb.remaining() - 12) return null
        val echoed = ByteArray(12)
        bb.get(echoed)
        if (txId != null && !Arrays.equals(txId, echoed)) return null

        val end = 20 + msgLen
        var mappedFallback: InetSocketAddress? = null
        while (bb.position() + 4 <= end) {
            val attrType = bb.short.toInt() and 0xFFFF
            val attrLen = bb.short.toInt() and 0xFFFF
            val padded = (attrLen + 3) and 3.inv()
            val pos = bb.position()
            if (pos + padded > end) break
            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen == 8) {
                val family = bb.short.toInt() and 0xFFFF
                if (family == 0x0001) {
                    val rawPort = bb.short.toInt() and 0xFFFF
                    val rawAddr = bb.int
                    val port = if (attrType == 0x0020) rawPort xor (STUN_MAGIC_COOKIE ushr 16) else rawPort
                    val addrInt = if (attrType == 0x0020) rawAddr xor STUN_MAGIC_COOKIE else rawAddr
                    if (port in 1..65535) {
                        val addr = InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(addrInt).array())
                        val parsed = InetSocketAddress(addr, port)
                        if (attrType == 0x0020) return parsed
                        mappedFallback = parsed
                    }
                }
            } else if ((attrType == 0x0020 || attrType == 0x0001) && attrLen == 20) {
                val family = bb.short.toInt() and 0xFFFF
                if (family == 0x0002) {
                    val rawPort = bb.short.toInt() and 0xFFFF
                    val addrBytes = ByteArray(16)
                    bb.get(addrBytes)
                    val port = if (attrType == 0x0020) rawPort xor (STUN_MAGIC_COOKIE ushr 16) else rawPort
                    if (attrType == 0x0020) {
                        val cookieBytes = ByteBuffer.allocate(4).putInt(STUN_MAGIC_COOKIE).array()
                        for (i in 0 until 4) addrBytes[i] = (addrBytes[i].toInt() xor cookieBytes[i].toInt()).toByte()
                        for (i in 0 until 12) addrBytes[4 + i] = (addrBytes[4 + i].toInt() xor echoed[i].toInt()).toByte()
                    }
                    if (port in 1..65535) {
                        val addr = InetAddress.getByAddress(addrBytes)
                        val parsed = InetSocketAddress(addr, port)
                        if (attrType == 0x0020) return parsed
                        mappedFallback = parsed
                    }
                }
            }
            bb.position(pos + padded)
        }
        return mappedFallback
    }

    private fun detectLocalLanIpv4(): List<String> {
        val result = LinkedHashSet<String>()
        result.addAll(LanBypassNetwork.physicalLanIpv4Addresses(context))
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
                if (LanBypassNetwork.isVpnInterfaceName(nif.name.orEmpty())) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !LanBypassNetwork.isFakeIpV4(addr)) {
                        val ip = addr.hostAddress ?: continue
                        if (LocalRoomServer.isPrivateLanHost(ip) && !ip.startsWith("127.")) {
                            result += ip
                        }
                    }
                }
            }
        }
        return result.toList()
    }

    private fun detectLocalGlobalIpv6(): List<String> {
        val result = LinkedHashSet<String>()
        result.addAll(LanBypassNetwork.physicalGlobalIpv6Addresses(context))
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                // Note: do NOT skip isPointToPoint because cellular IPv6 interfaces often set IFF_POINTOPOINT.
                if (!nif.isUp || nif.isLoopback) continue
                if (LanBypassNetwork.isTunnelInterfaceName(nif.name.orEmpty())) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && LanBypassNetwork.isGlobalUnicastIpv6(addr)) {
                        val ip = addr.hostAddress?.substringBefore('%')
                        if (!ip.isNullOrBlank()) result += ip
                    }
                }
            }
        }
        return result.toList()
    }

    private fun buildPunchTargets(candidates: List<String>, includeSymmetricProbe: Boolean): List<InetSocketAddress> {
        val seen = LinkedHashSet<InetSocketAddress>()
        val primary = ArrayList<InetSocketAddress>()
        for (item in candidates) {
            if (item.startsWith("[")) {
                val closeIdx = item.indexOf("]:")
                if (closeIdx <= 1 || closeIdx + 2 >= item.length) continue
                val host = item.substring(1, closeIdx)
                val port = item.substring(closeIdx + 2).toIntOrNull() ?: continue
                if (port !in 1..65535 || !host.contains(':')) continue
                val inet = runCatching { InetAddress.getByName(host) as? Inet6Address }.getOrNull() ?: continue
                val addr = InetSocketAddress(inet, port)
                if (seen.add(addr)) primary += addr
                continue
            }
            val idx = item.lastIndexOf(':')
            if (idx <= 0 || idx >= item.length - 1) continue
            val host = item.substring(0, idx)
            val port = item.substring(idx + 1).toIntOrNull() ?: continue
            if (port !in 1..65535) continue
            val octets = host.split('.')
            val inet = if (octets.size == 4) {
                runCatching {
                    InetAddress.getByAddress(host, ByteArray(4) { octets[it].toInt().toByte() })
                }.getOrNull()
            } else {
                runCatching { InetAddress.getByName(host) }.getOrNull()
            } ?: continue
            val addr = InetSocketAddress(inet, port)
            if (seen.add(addr)) primary += addr
        }
        if (includeSymmetricProbe) {
            for (ep in primary) {
                val addr = ep.address as? Inet4Address ?: continue
                if (LocalRoomServer.isPrivateLanHost(addr.hostAddress.orEmpty())) continue
                for (delta in intArrayOf(1, -1, 2, -2)) {
                    val p = ep.port + delta
                    if (p in 1..65535 && seen.size < 20) {
                        seen.add(InetSocketAddress(addr, p))
                    }
                }
            }
        }
        return seen.toList()
    }

    private fun deriveSessionKey(secretB64: String, sessionId: String, saltB64: String): SecretKeySpec {
        val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        val secret = Base64.decode(secretB64, flags)
        val salt = Base64.decode(saltB64, flags)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(secret)
        digest.update(sessionId.toByteArray(Charsets.UTF_8))
        digest.update(salt)
        return SecretKeySpec(digest.digest(), "AES")
    }

    private fun emitClosedOnce(reason: String) {
        synchronized(sendLock) {
            if (closeEmitted) return
            closeEmitted = true
            closed = true
            ready = false
            sendLock.notifyAll()
        }
        emitSafe(reason)
    }

    private fun emitSafe(type: String, value: String = "") {
        val task = Runnable {
            if (!closeEmitted || type == "closed" || type == "failed" || type == "no-candidates" || type == "no-ipv6") {
                onEvent(type, value)
            }
        }
        val custom = eventDispatcher
        if (custom != null) custom.invoke(task) else mainHandler.post(task)
    }

    private fun uptimeMs(): Long = System.nanoTime() / 1_000_000L

    companion object {
        val DEFAULT_IPV6_STUN_SERVERS = listOf(
            "stun.cloudflare.com" to 3478,
            "stun.l.google.com" to 19302,
        )

        val DEFAULT_STUN_SERVERS = listOf(
            "stun.miwifi.com" to 3478,
            "stun.qq.com" to 3478,
            "stun.chat.bilibili.com" to 3478,
            "stun.cloudflare.com" to 3478,
            "stun.l.google.com" to 19302,
        )

        internal fun classifyNat(mapped: List<InetSocketAddress>): String {
            if (mapped.isEmpty()) return "lan"
            val byIp = mapped.groupBy { it.address?.hostAddress ?: it.hostString }
            var sawSameIpSamePort = false
            for (entries in byIp.values) {
                if (entries.size >= 2) {
                    if (entries.map { it.port }.distinct().size > 1) return "sym"
                    sawSameIpSamePort = true
                }
            }
            return if (sawSameIpSamePort) "cone" else "unk"
        }

        private const val STUN_MAGIC_COOKIE = 0x2112A442
        private const val STUN_TIMEOUT_MS = 1_200
        private const val STUN_KEEPALIVE_INTERVAL_MS = 2_500L
        private const val PUNCH_ACTIVE_INTERVAL_MS = 120L
        private const val PUNCH_GUEST_WAIT_INTERVAL_MS = 350L
        private const val HEARTBEAT_INTERVAL_MS = 4_000L
        private const val SESSION_IDLE_TIMEOUT_MS = 20_000L
        private const val RETRANSMIT_INTERVAL_MS = 220L
        private const val RELIABLE_SEND_TIMEOUT_MS = 15_000L

        private const val MAX_MESSAGE_BYTES = 32_768
        private const val CHUNK_PAYLOAD_BYTES = 960
        private const val MAX_CHUNKS_PER_MESSAGE = 40
        private const val MAX_INFLIGHT_MESSAGES = 64

        private const val HEADER_SIZE = 17
        private const val GCM_TAG_BYTES = 16
        private const val MAGIC_0: Byte = 'T'.code.toByte()
        private const val MAGIC_1: Byte = 'P'.code.toByte()
        private const val MAGIC_2: Byte = '2'.code.toByte()
        private const val MAGIC_3: Byte = 'P'.code.toByte()
        private const val WIRE_VERSION: Byte = 1

        private const val PKT_PUNCH: Byte = 1
        private const val PKT_PUNCH_ACK: Byte = 2
        private const val PKT_DATA: Byte = 3
        private const val PKT_ACK: Byte = 4
        private const val PKT_PING: Byte = 5
        private const val PKT_PONG: Byte = 6
        private const val PKT_CLOSE: Byte = 7
    }
}
