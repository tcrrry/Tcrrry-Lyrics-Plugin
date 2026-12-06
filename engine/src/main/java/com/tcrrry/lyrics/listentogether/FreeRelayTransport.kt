package com.tcrrry.lyrics.listentogether

import android.os.Handler
import android.os.Looper
import org.java_websocket.WebSocket
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.framing.Framedata
import org.java_websocket.handshake.ServerHandshake
import org.java_websocket.protocols.Protocol
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class RelayBroker(
    val index: Int,
    val label: String,
    val uri: String,
)

internal sealed class RelayEvent {
    data class Ready(val brokerIndex: Int, val brokerLabel: String) : RelayEvent()
    data class Reconnecting(val attempt: Int) : RelayEvent()
    data class Reconnected(val brokerIndex: Int, val brokerLabel: String) : RelayEvent()
    data class Message(val senderId: String, val text: String) : RelayEvent()
    data class Closed(val reason: String) : RelayEvent()
    data class Failed(val reason: String) : RelayEvent()
}

internal sealed class MqttPacket {
    data class ConnAck(val returnCode: Int) : MqttPacket()
    data class SubAck(val packetId: Int) : MqttPacket()
    data class Publish(val topic: String, val payload: ByteArray) : MqttPacket()
    data object PingResp : MqttPacket()
}

/** Minimal MQTT 3.1.1 wire codec for binary WebSocket (`mqtt` subprotocol) frames. */
internal object Mqtt311Codec {
    private const val PROTOCOL_NAME = "MQTT"

    fun encodeConnect(clientId: String, keepAliveSec: Int = 45): ByteArray {
        val body = ByteArrayOutputStream()
        writeUtf8(body, PROTOCOL_NAME)
        body.write(0x04) // MQTT 3.1.1
        body.write(0x02) // Clean Session
        body.write((keepAliveSec ushr 8) and 0xFF)
        body.write(keepAliveSec and 0xFF)
        writeUtf8(body, clientId)
        return frame(0x10, body.toByteArray())
    }

    fun encodeSubscribe(packetId: Int, topic: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write((packetId ushr 8) and 0xFF)
        body.write(packetId and 0xFF)
        writeUtf8(body, topic)
        body.write(0x00) // QoS 0
        return frame(0x82, body.toByteArray())
    }

    fun encodePublish(topic: String, payload: ByteArray): ByteArray {
        val topicBytes = topic.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(10 + topicBytes.size + payload.size)
        out.write(0x30) // PUBLISH QoS 0, no DUP, no RETAIN
        encodeRemainingLength(2 + topicBytes.size + payload.size, out)
        out.write((topicBytes.size ushr 8) and 0xFF)
        out.write(topicBytes.size and 0xFF)
        out.write(topicBytes)
        out.write(payload)
        return out.toByteArray()
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    fun encodeDisconnect(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    private fun frame(headerByte: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(5 + body.size)
        out.write(headerByte)
        encodeRemainingLength(body.size, out)
        out.write(body)
        return out.toByteArray()
    }

    private fun writeUtf8(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    internal fun encodeRemainingLength(length: Int, out: ByteArrayOutputStream) {
        var value = length
        do {
            var encoded = value % 128
            value /= 128
            if (value > 0) encoded = encoded or 0x80
            out.write(encoded)
        } while (value > 0)
    }
}

/** Stateful MQTT 3.1.1 packet framer supporting split and coalesced WebSocket binary frames. */
internal class MqttStreamDecoder {
    private var buffer = ByteArray(4_096)
    private var readPos = 0
    private var writePos = 0

    fun feed(chunk: ByteBuffer): List<MqttPacket> {
        val copy = chunk.slice()
        val incomingLen = copy.remaining()
        if (incomingLen == 0) return emptyList()
        ensureCapacity(incomingLen)
        copy.get(buffer, writePos, incomingLen)
        writePos += incomingLen

        val out = ArrayList<MqttPacket>()
        while (true) {
            val available = writePos - readPos
            if (available < 2) break
            val b0 = buffer[readPos].toInt() and 0xFF

            var idx = readPos + 1
            var multiplier = 1
            var remainingLength = 0
            var lengthComplete = false
            var lengthBytes = 0
            while (idx < writePos) {
                val digit = buffer[idx].toInt() and 0xFF
                idx++
                lengthBytes++
                remainingLength += (digit and 0x7F) * multiplier
                if ((digit and 0x80) == 0) {
                    lengthComplete = true
                    break
                }
                if (lengthBytes >= 4) {
                    throw IllegalStateException("Malformed MQTT remaining length")
                }
                multiplier *= 128
            }
            if (!lengthComplete) break
            if (remainingLength < 0 || remainingLength > MAX_PACKET_BODY_BYTES) {
                throw IllegalStateException("MQTT packet exceeds limit: $remainingLength")
            }

            val headerLen = idx - readPos
            val totalLen = headerLen + remainingLength
            if (available < totalLen) break

            val packetType = (b0 ushr 4) and 0x0F
            val bodyStart = idx
            val bodyEnd = idx + remainingLength
            parsePacket(packetType, b0 and 0x0F, bodyStart, bodyEnd)?.let { out += it }

            readPos += totalLen
            if (readPos == writePos) {
                readPos = 0
                writePos = 0
            }
        }
        return out
    }

    private fun parsePacket(packetType: Int, flags: Int, start: Int, end: Int): MqttPacket? {
        val len = end - start
        return when (packetType) {
            2 -> if (len >= 2) MqttPacket.ConnAck(buffer[start + 1].toInt() and 0xFF) else null
            9 -> if (len >= 2) {
                val packetId = ((buffer[start].toInt() and 0xFF) shl 8) or (buffer[start + 1].toInt() and 0xFF)
                MqttPacket.SubAck(packetId)
            } else null
            13 -> MqttPacket.PingResp
            3 -> {
                if (len < 2) return null
                val qos = (flags ushr 1) and 0x03
                val topicLen = ((buffer[start].toInt() and 0xFF) shl 8) or (buffer[start + 1].toInt() and 0xFF)
                val minOffset = 2 + topicLen + if (qos > 0) 2 else 0
                if (minOffset > len) return null
                val topic = String(buffer, start + 2, topicLen, Charsets.UTF_8)
                val payloadStart = start + minOffset
                val payload = buffer.copyOfRange(payloadStart, end)
                MqttPacket.Publish(topic, payload)
            }
            else -> null
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (writePos + needed <= buffer.size) return
        val unconsumed = writePos - readPos
        if (unconsumed + needed > MAX_BUFFER_BYTES) {
            throw IllegalStateException("MQTT stream buffer overflow")
        }
        if (unconsumed + needed <= buffer.size) {
            System.arraycopy(buffer, readPos, buffer, 0, unconsumed)
            readPos = 0
            writePos = unconsumed
            return
        }
        var nextSize = buffer.size
        while (nextSize < unconsumed + needed) nextSize *= 2
        val expanded = ByteArray(nextSize.coerceAtMost(MAX_BUFFER_BYTES))
        System.arraycopy(buffer, readPos, expanded, 0, unconsumed)
        buffer = expanded
        readPos = 0
        writePos = unconsumed
    }

    private companion object {
        const val MAX_PACKET_BODY_BYTES = 128 * 1024
        const val MAX_BUFFER_BYTES = 256 * 1024
    }
}

/** End-to-end AES-256-GCM encryption and opaque topic derivation for public MQTT relay rooms. */
internal object RelayCrypto {
    private const val SENDER_ID_BYTES = 8
    private const val SEQ_BYTES = 8
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val HEADER_BYTES = SENDER_ID_BYTES + SEQ_BYTES
    internal const val MAX_PLAINTEXT_BYTES = 36_000

    fun normalizeSenderId(raw: String): String {
        val ascii = raw.filter { it.code in 0x21..0x7E }
        return if (ascii.length >= SENDER_ID_BYTES) ascii.substring(0, SENDER_ID_BYTES) else ascii.padEnd(SENDER_ID_BYTES, '0')
    }

    fun deriveKey(roomCode: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("tcrrry-lt-relay-key-v1:$roomCode".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    fun topicPrefix(roomCode: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("tcrrry-lt-relay-topic-v1:$roomCode".toByteArray(Charsets.UTF_8))
        val hex = hash.joinToString("") { "%02x".format(it) }
        return "tcrrry-lt-v1/${hex.substring(0, 24)}"
    }

    fun encrypt(
        key: SecretKeySpec,
        topic: String,
        senderId: String,
        seq: Long,
        plaintext: String,
        rng: SecureRandom = SecureRandom(),
    ): ByteArray {
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        require(plainBytes.size <= MAX_PLAINTEXT_BYTES) { "Payload too large for relay" }
        val normalizedId = normalizeSenderId(senderId).toByteArray(Charsets.US_ASCII)
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .put(normalizedId)
            .putLong(seq)
            .array()
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
        cipher.updateAAD(topic.toByteArray(Charsets.UTF_8))
        cipher.updateAAD(header)
        val ciphertext = cipher.doFinal(plainBytes)
        return ByteArray(HEADER_BYTES + IV_BYTES + ciphertext.size).apply {
            System.arraycopy(header, 0, this, 0, HEADER_BYTES)
            System.arraycopy(iv, 0, this, HEADER_BYTES, IV_BYTES)
            System.arraycopy(ciphertext, 0, this, HEADER_BYTES + IV_BYTES, ciphertext.size)
        }
    }

    fun decrypt(
        key: SecretKeySpec,
        topic: String,
        wire: ByteArray,
    ): Triple<String, Long, String>? {
        val minLen = HEADER_BYTES + IV_BYTES + TAG_BYTES
        val maxLen = minLen + MAX_PLAINTEXT_BYTES
        if (wire.size !in minLen..maxLen) return null
        val senderId = String(wire, 0, SENDER_ID_BYTES, Charsets.US_ASCII)
        val seq = ByteBuffer.wrap(wire, SENDER_ID_BYTES, SEQ_BYTES).long
        if (seq <= 0L) return null
        val iv = wire.copyOfRange(HEADER_BYTES, HEADER_BYTES + IV_BYTES)
        val cipherOffset = HEADER_BYTES + IV_BYTES
        val cipherLen = wire.size - cipherOffset
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
            cipher.updateAAD(topic.toByteArray(Charsets.UTF_8))
            cipher.updateAAD(wire, 0, HEADER_BYTES)
            cipher.doFinal(wire, cipherOffset, cipherLen)
        } catch (_: Exception) {
            return null
        }
        return Triple(senderId, seq, String(plaintext, Charsets.UTF_8))
    }
}

/**
 * Multi-node public free MQTT-over-WSS relay transport with end-to-end AES-256-GCM encryption.
 * Zero user registration and zero personal server infrastructure required.
 */
internal class FreeRelayTransport(
    private val roomCode: String,
    private val isHost: Boolean,
    clientId: String,
    preferredBrokerIndex: Int = 0,
    private val brokers: List<RelayBroker> = DEFAULT_BROKERS,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val maxReconnectWindowMs: Long = DEFAULT_MAX_RECONNECT_WINDOW_MS,
    private val eventDispatcher: ((Runnable) -> Unit)? = null,
    private val onEvent: (RelayEvent) -> Unit,
) {
    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }
    private val rng = SecureRandom()
    private val localSenderId = RelayCrypto.normalizeSenderId(clientId)
    private val sessionKey = RelayCrypto.deriveKey(roomCode)
    private val topicRoot = RelayCrypto.topicPrefix(roomCode)
    private val c2hTopic = "$topicRoot/c2h"
    private fun h2cTopic(id: String) = "$topicRoot/h2c/${RelayCrypto.normalizeSenderId(id)}"
    private val subscribeTopic = if (isHost) c2hTopic else h2cTopic(localSenderId)

    private val brokerOrder: List<RelayBroker> = buildBrokerOrder(brokers, preferredBrokerIndex)
    private val txSeq = AtomicLong(1L)
    private val lastRxSeqBySender = ConcurrentHashMap<String, Long>()
    private val closed = AtomicBoolean(false)

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tcrrry-relay-sched").apply { isDaemon = true }
    }

    @Volatile private var attemptCursor = 0
    @Volatile private var activeSocket: WebSocketClient? = null
    @Volatile private var handshakeCompleted = false
    @Volatile private var hasEverBeenReady = false
    @Volatile private var ready = false
    @Volatile private var currentBroker: RelayBroker = brokerOrder.first()
    @Volatile private var connectTimeoutFuture: ScheduledFuture<*>? = null
    @Volatile private var reconnectFuture: ScheduledFuture<*>? = null
    @Volatile private var keepaliveFuture: ScheduledFuture<*>? = null
    @Volatile private var reconnectStartedMs = 0L
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastActivityMs = System.currentTimeMillis()
    private val stateLock = Any()

    init {
        scheduler.execute { startNextAttempt() }
    }

    fun isReady(): Boolean = ready && !closed.get()

    fun activeBrokerIndex(): Int = currentBroker.index

    fun activeBrokerLabel(): String = currentBroker.label

    fun triggerReconnectNow() {
        val oldWs: WebSocketClient?
        synchronized(stateLock) {
            if (closed.get() || !hasEverBeenReady) return
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            connectTimeoutFuture?.cancel(false)
            connectTimeoutFuture = null
            keepaliveFuture?.cancel(false)
            keepaliveFuture = null
            oldWs = activeSocket
            activeSocket = null
            handshakeCompleted = false
            ready = false
            val now = System.currentTimeMillis()
            if (reconnectStartedMs == 0L) reconnectStartedMs = now
            if (now - reconnectStartedMs > maxReconnectWindowMs) {
                if (closed.compareAndSet(false, true)) {
                    runCatching { scheduler.shutdown() }
                    emit(RelayEvent.Closed("免费中继重连超时，请重新加入"))
                }
                return
            }
            reconnectAttempt++
        }
        runCatching { oldWs?.close() }
        scheduler.execute { connectSameBroker() }
    }

    fun sendToHost(text: String) {
        if (!isReady() || isHost) return
        publishEncrypted(c2hTopic, text)
    }

    fun sendToGuest(guestId: String, text: String) {
        if (!isReady() || !isHost) return
        publishEncrypted(h2cTopic(guestId), text)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready = false
        val ws = synchronized(stateLock) {
            connectTimeoutFuture?.cancel(false)
            connectTimeoutFuture = null
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            keepaliveFuture?.cancel(false)
            keepaliveFuture = null
            activeSocket.also { activeSocket = null }
        }
        scheduler.execute {
            if (ws != null && ws.isOpen) {
                runCatching { ws.send(Mqtt311Codec.encodeDisconnect()) }
            }
            runCatching { ws?.close() }
            runCatching { scheduler.shutdown() }
        }
    }

    private fun publishEncrypted(topic: String, text: String) {
        val ws = activeSocket ?: return
        if (!ws.isOpen || !isReady()) return
        val wirePayload = runCatching {
            RelayCrypto.encrypt(sessionKey, topic, localSenderId, txSeq.getAndIncrement(), text, rng)
        }.getOrNull() ?: return
        val mqttFrame = Mqtt311Codec.encodePublish(topic, wirePayload)
        runCatching { ws.send(mqttFrame) }
    }

    private fun startNextAttempt() {
        val wsToOpen: WebSocketClient
        val broker: RelayBroker
        synchronized(stateLock) {
            if (closed.get() || handshakeCompleted || hasEverBeenReady) return
            if (attemptCursor >= brokerOrder.size) {
                if (closed.compareAndSet(false, true)) {
                    runCatching { scheduler.shutdown() }
                    emit(RelayEvent.Failed("所有免费中继节点均暂时不可达，请检查网络或改用局域网/服务器"))
                }
                return
            }
            broker = brokerOrder[attemptCursor++]
            currentBroker = broker
            val wsClient = createWebSocket(broker, MqttStreamDecoder())
            activeSocket = wsClient
            wsToOpen = wsClient
            connectTimeoutFuture?.cancel(false)
            connectTimeoutFuture = scheduler.schedule(
                { handleAttemptFailure(wsToOpen) },
                connectTimeoutMs,
                TimeUnit.MILLISECONDS,
            )
        }
        runCatching {
            wsToOpen.connectionLostTimeout = 0
            wsToOpen.connect()
        }.onFailure {
            handleAttemptFailure(wsToOpen)
        }
    }

    private fun connectSameBroker() {
        val wsToOpen: WebSocketClient
        val broker: RelayBroker
        synchronized(stateLock) {
            if (closed.get() || handshakeCompleted || activeSocket != null) return
            broker = currentBroker
            val wsClient = createWebSocket(broker, MqttStreamDecoder())
            activeSocket = wsClient
            wsToOpen = wsClient
            connectTimeoutFuture?.cancel(false)
            connectTimeoutFuture = scheduler.schedule(
                { handleRuntimeFailure(wsToOpen) },
                connectTimeoutMs,
                TimeUnit.MILLISECONDS,
            )
        }
        runCatching {
            wsToOpen.connectionLostTimeout = 0
            wsToOpen.connect()
        }.onFailure {
            handleRuntimeFailure(wsToOpen)
        }
    }

    private fun createWebSocket(broker: RelayBroker, decoder: MqttStreamDecoder): WebSocketClient {
        val draft = Draft_6455(emptyList(), listOf(Protocol("mqtt")))
        val suffix = "%04x".format(rng.nextInt(0x10000))
        val mqttClientId = "tcrrry-$localSenderId-$suffix"

        return object : WebSocketClient(URI.create(broker.uri), draft, emptyMap(), connectTimeoutMs.toInt()) {
            override fun onOpen(handshake: ServerHandshake) {
                if (closed.get() || activeSocket !== this) return
                lastActivityMs = System.currentTimeMillis()
                runCatching { send(Mqtt311Codec.encodeConnect(mqttClientId, KEEP_ALIVE_SEC)) }
                    .onFailure { handleRuntimeFailure(this) }
            }

            override fun onMessage(bytes: ByteBuffer) {
                if (closed.get() || activeSocket !== this) return
                lastActivityMs = System.currentTimeMillis()
                val packets = try {
                    decoder.feed(bytes)
                } catch (_: Exception) {
                    handleRuntimeFailure(this)
                    return
                }
                for (pkt in packets) {
                    handlePacket(this, broker, pkt)
                }
            }

            override fun onMessage(message: String?) {
                // MQTT-over-WebSocket operates strictly on binary frames.
            }

            override fun onWebsocketPong(conn: WebSocket?, f: Framedata?) {
                if (closed.get() || activeSocket !== this) return
                lastActivityMs = System.currentTimeMillis()
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                handleRuntimeFailure(this)
            }

            override fun onError(ex: Exception?) {
                handleRuntimeFailure(this)
            }
        }
    }

    private fun handlePacket(ws: WebSocketClient, broker: RelayBroker, packet: MqttPacket) {
        if (closed.get() || activeSocket !== ws) return
        when (packet) {
            is MqttPacket.ConnAck -> {
                if (packet.returnCode == 0) {
                    runCatching { ws.send(Mqtt311Codec.encodeSubscribe(1, subscribeTopic)) }
                        .onFailure { handleRuntimeFailure(ws) }
                } else {
                    handleRuntimeFailure(ws)
                }
            }
            is MqttPacket.SubAck -> {
                val event = synchronized(stateLock) {
                    if (closed.get() || activeSocket !== ws || handshakeCompleted) return
                    connectTimeoutFuture?.cancel(false)
                    connectTimeoutFuture = null
                    reconnectFuture?.cancel(false)
                    reconnectFuture = null
                    val wasReconnect = hasEverBeenReady
                    handshakeCompleted = true
                    hasEverBeenReady = true
                    ready = true
                    reconnectStartedMs = 0L
                    reconnectAttempt = 0
                    lastActivityMs = System.currentTimeMillis()
                    keepaliveFuture?.cancel(false)
                    keepaliveFuture = scheduler.scheduleWithFixedDelay(
                        { sendKeepalivePing() },
                        PING_INTERVAL_MS,
                        PING_INTERVAL_MS,
                        TimeUnit.MILLISECONDS,
                    )
                    if (wasReconnect) RelayEvent.Reconnected(broker.index, broker.label)
                    else RelayEvent.Ready(broker.index, broker.label)
                }
                emit(event)
            }
            is MqttPacket.Publish -> {
                if (!ready) return
                val decrypted = RelayCrypto.decrypt(sessionKey, packet.topic, packet.payload) ?: return
                val (senderId, seq, text) = decrypted
                if (senderId == localSenderId) return
                synchronized(lastRxSeqBySender) {
                    val last = lastRxSeqBySender[senderId] ?: 0L
                    if (seq <= last) return
                    lastRxSeqBySender[senderId] = seq
                }
                emit(RelayEvent.Message(senderId, text))
            }
            is MqttPacket.PingResp -> Unit
        }
    }

    private fun sendKeepalivePing() {
        val ws = activeSocket ?: return
        if (closed.get() || !handshakeCompleted || !ws.isOpen) return
        val idleMs = System.currentTimeMillis() - lastActivityMs
        if (idleMs > IDLE_DISCONNECT_MS) {
            handleRuntimeFailure(ws)
            return
        }
        runCatching { ws.sendPing() }
        runCatching { ws.send(Mqtt311Codec.encodePingReq()) }
            .onFailure { handleRuntimeFailure(ws) }
    }

    private fun handleRuntimeFailure(ws: WebSocketClient) {
        val shouldFailoverInitial: Boolean
        val attemptToEmit: Int
        synchronized(stateLock) {
            if (closed.get() || activeSocket !== ws) return
            if (!hasEverBeenReady) {
                shouldFailoverInitial = true
                attemptToEmit = 0
            } else {
                shouldFailoverInitial = false
                connectTimeoutFuture?.cancel(false)
                connectTimeoutFuture = null
                keepaliveFuture?.cancel(false)
                keepaliveFuture = null
                activeSocket = null
                handshakeCompleted = false
                ready = false
                val now = System.currentTimeMillis()
                if (reconnectStartedMs == 0L) reconnectStartedMs = now
                if (now - reconnectStartedMs > maxReconnectWindowMs) {
                    if (closed.compareAndSet(false, true)) {
                        runCatching { scheduler.shutdown() }
                        emit(RelayEvent.Closed("免费中继重连超时，请重新加入"))
                    }
                    return
                }
                reconnectAttempt++
                attemptToEmit = reconnectAttempt
                val delayMs = minOf(
                    MAX_RECONNECT_BACKOFF_MS,
                    reconnectBaseDelayMs shl minOf(reconnectAttempt - 1, 4),
                )
                reconnectFuture?.cancel(false)
                reconnectFuture = scheduler.schedule({ connectSameBroker() }, delayMs, TimeUnit.MILLISECONDS)
            }
        }
        if (shouldFailoverInitial) {
            handleAttemptFailure(ws)
            return
        }
        runCatching { ws.close() }
        emit(RelayEvent.Reconnecting(attemptToEmit))
    }

    private fun handleAttemptFailure(ws: WebSocketClient) {
        val shouldRetry: Boolean
        synchronized(stateLock) {
            if (closed.get() || activeSocket !== ws || handshakeCompleted || hasEverBeenReady) return
            connectTimeoutFuture?.cancel(false)
            connectTimeoutFuture = null
            activeSocket = null
            shouldRetry = true
        }
        if (shouldRetry) {
            runCatching { ws.close() }
            scheduler.execute { startNextAttempt() }
        }
    }

    private fun emit(event: RelayEvent) {
        val task = Runnable { onEvent(event) }
        val custom = eventDispatcher
        if (custom != null) custom.invoke(task) else mainHandler.post(task)
    }

    companion object {
        private const val KEEP_ALIVE_SEC = 35
        private const val PING_INTERVAL_MS = 15_000L
        private const val IDLE_DISCONNECT_MS = 45_000L
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 6_000L
        private const val DEFAULT_RECONNECT_BASE_DELAY_MS = 500L
        private const val MAX_RECONNECT_BACKOFF_MS = 8_000L
        private const val DEFAULT_MAX_RECONNECT_WINDOW_MS = 165_000L

        val DEFAULT_BROKERS = listOf(
            RelayBroker(0, "EMQX 国内", "wss://broker-cn.emqx.io:8084/mqtt"),
            RelayBroker(1, "EMQX 国际", "wss://broker.emqx.io:8084/mqtt"),
            RelayBroker(2, "HiveMQ", "wss://broker.hivemq.com:8884/mqtt"),
            RelayBroker(3, "Mosquitto", "wss://test.mosquitto.org:8881/"),
        )

        internal fun buildBrokerOrder(brokers: List<RelayBroker>, preferredIndex: Int): List<RelayBroker> {
            require(brokers.isNotEmpty())
            val start = preferredIndex.coerceIn(0, brokers.lastIndex)
            return List(brokers.size) { offset -> brokers[(start + offset) % brokers.size] }
        }
    }
}
