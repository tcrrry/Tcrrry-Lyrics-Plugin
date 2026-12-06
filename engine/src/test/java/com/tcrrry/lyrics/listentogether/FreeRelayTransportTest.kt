package com.tcrrry.lyrics.listentogether

import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.protocols.Protocol
import org.java_websocket.server.WebSocketServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FreeRelayTransportTest {

    @Test fun mqttCodecAndStreamDecoderHandleLargeSplitAndCoalescedFrames() {
        val connect = Mqtt311Codec.encodeConnect("client-1")
        val sub = Mqtt311Codec.encodeSubscribe(7, "tcrrry/test")
        val bigPayload = ByteArray(24_000) { (it and 0xFF).toByte() }
        val bigPublish = Mqtt311Codec.encodePublish("tcrrry/data", bigPayload)
        val ping = Mqtt311Codec.encodePingReq()

        assertTrue(connect.isNotEmpty())
        assertTrue(sub.isNotEmpty())
        assertTrue(ping.contentEquals(byteArrayOf(0xC0.toByte(), 0x00)))

        // Feed simulated server packets split awkwardly and coalesced together.
        val connAck = byteArrayOf(0x20, 0x02, 0x00, 0x00)
        val subAck = byteArrayOf(0x90.toByte(), 0x03, 0x00, 0x07, 0x00)
        val pingResp = byteArrayOf(0xD0.toByte(), 0x00)
        val wireStream = ByteArrayOutputStream().apply {
            write(connAck)
            write(subAck)
            write(bigPublish)
            write(pingResp)
        }.toByteArray()

        val decoder = MqttStreamDecoder()
        val decoded = ArrayList<MqttPacket>()
        var offset = 0
        val chunkSizes = intArrayOf(1, 2, 3, 5, 17, 1_024, 4_096, 8_192)
        var step = 0
        while (offset < wireStream.size) {
            val size = minOf(chunkSizes[step++ % chunkSizes.size], wireStream.size - offset)
            decoded += decoder.feed(ByteBuffer.wrap(wireStream, offset, size))
            offset += size
        }

        assertEquals(4, decoded.size)
        assertEquals(MqttPacket.ConnAck(0), decoded[0])
        assertEquals(MqttPacket.SubAck(7), decoded[1])
        val pub = decoded[2] as MqttPacket.Publish
        assertEquals("tcrrry/data", pub.topic)
        assertTrue(bigPayload.contentEquals(pub.payload))
        assertEquals(MqttPacket.PingResp, decoded[3])
    }

    @Test fun relayCryptoEncryptsOpaqueTopicsAndRejectsTamperingOrWrongCode() {
        val code = "482916"
        val topic = RelayCrypto.topicPrefix(code) + "/c2h"
        assertFalse(topic.contains(code))

        val key = RelayCrypto.deriveKey(code)
        val wrongKey = RelayCrypto.deriveKey("999999")
        val cipher = RelayCrypto.encrypt(key, topic, "ab12cd34", 1L, """{"type":"chat","text":"hi"}""", SecureRandom())

        val ok = RelayCrypto.decrypt(key, topic, cipher)
        assertNotNull(ok)
        assertEquals("ab12cd34", ok!!.first)
        assertEquals(1L, ok.second)
        assertEquals("""{"type":"chat","text":"hi"}""", ok.third)

        // Wrong key fails authentication
        assertNull(RelayCrypto.decrypt(wrongKey, topic, cipher))
        // Wrong topic AAD fails authentication
        assertNull(RelayCrypto.decrypt(key, topic + "x", cipher))
        // Bit flip fails authentication
        val tampered = cipher.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
        assertNull(RelayCrypto.decrypt(key, topic, tampered))
    }

    @Test fun freeRelayTransportFailsOverToHealthyBrokerAndDeliversOrderedE2eeMessages() {
        val deadPort = ServerSocket(0).use { it.localPort }
        val mockBroker = MockMqttWsServer().apply { start() }
        assertTrue("Mock broker should bind port", mockBroker.awaitStarted(5_000L))

        val brokers = listOf(
            RelayBroker(0, "死节点测试", "ws://127.0.0.1:$deadPort/mqtt"),
            RelayBroker(1, "本地模拟中继", "ws://127.0.0.1:${mockBroker.port}/mqtt"),
        )
        val immediateDispatch: (Runnable) -> Unit = { it.run() }

        val hostReady = CountDownLatch(1)
        val hostReadyIdx = CopyOnWriteArrayList<Int>()
        val hostMessages = CopyOnWriteArrayList<Pair<String, String>>()
        val hostMsgLatch = CountDownLatch(2)

        val guestReady = CountDownLatch(1)
        val guestMessages = CopyOnWriteArrayList<String>()
        val guestMsgLatch = CountDownLatch(1)

        val roomCode = "739204"
        val host = FreeRelayTransport(
            roomCode = roomCode,
            isHost = true,
            clientId = "host0000",
            preferredBrokerIndex = 0,
            brokers = brokers,
            connectTimeoutMs = 2_000L,
            eventDispatcher = immediateDispatch,
        ) { event ->
            when (event) {
                is RelayEvent.Ready -> {
                    hostReadyIdx += event.brokerIndex
                    hostReady.countDown()
                }
                is RelayEvent.Message -> {
                    hostMessages += event.senderId to event.text
                    hostMsgLatch.countDown()
                }
                else -> Unit
            }
        }

        val guest = FreeRelayTransport(
            roomCode = roomCode,
            isHost = false,
            clientId = "g1a2b3c4",
            preferredBrokerIndex = 0,
            brokers = brokers,
            connectTimeoutMs = 2_000L,
            eventDispatcher = immediateDispatch,
        ) { event ->
            when (event) {
                is RelayEvent.Ready -> guestReady.countDown()
                is RelayEvent.Message -> {
                    guestMessages += event.text
                    guestMsgLatch.countDown()
                }
                else -> Unit
            }
        }

        try {
            assertTrue("Host should failover to broker 1", hostReady.await(8, TimeUnit.SECONDS))
            assertTrue("Guest should failover to broker 1", guestReady.await(8, TimeUnit.SECONDS))
            assertEquals(listOf(1), hostReadyIdx.toList())
            assertEquals(1, host.activeBrokerIndex())
            assertEquals("本地模拟中继", host.activeBrokerLabel())

            val small = """{"type":"join","code":"$roomCode","name":"Guest"}"""
            val big = """{"type":"queue","songs":["${"1234567890,".repeat(2100)}"]}"""
            guest.sendToHost(small)
            guest.sendToHost(big)

            assertTrue("Host should receive decrypted small + 20KB messages", hostMsgLatch.await(8, TimeUnit.SECONDS))
            assertEquals(listOf("g1a2b3c4" to small, "g1a2b3c4" to big), hostMessages.toList())

            val reply = """{"type":"welcome","role":"guest","code":"$roomCode","payload":"${"y".repeat(4_000)}"}"""
            host.sendToGuest("g1a2b3c4", reply)
            assertTrue("Guest should receive decrypted reply from Host", guestMsgLatch.await(8, TimeUnit.SECONDS))
            assertEquals(listOf(reply), guestMessages.toList())
        } finally {
            host.close()
            guest.close()
            runCatching { mockBroker.stop(1_000) }
        }
    }

    @Test fun freeRelayTransportAutoReconnectsAfterDropPreservingMonotonicSeq() {
        val mockBroker = MockMqttWsServer().apply { start() }
        assertTrue("Mock broker should bind port", mockBroker.awaitStarted(5_000L))

        val brokers = listOf(RelayBroker(0, "本地模拟中继", "ws://127.0.0.1:${mockBroker.port}/mqtt"))
        val immediateDispatch: (Runnable) -> Unit = { it.run() }

        val hostReady = CountDownLatch(1)
        val hostMessages = CopyOnWriteArrayList<Pair<String, String>>()
        val hostMsg1 = CountDownLatch(1)
        val hostMsg2 = CountDownLatch(2)

        val guestReady = CountDownLatch(1)
        val guestReconnecting = CountDownLatch(1)
        val guestReconnected = CountDownLatch(1)
        val guestClosed = CopyOnWriteArrayList<String>()

        val roomCode = "815429"
        val host = FreeRelayTransport(
            roomCode = roomCode,
            isHost = true,
            clientId = "host0000",
            preferredBrokerIndex = 0,
            brokers = brokers,
            connectTimeoutMs = 2_000L,
            reconnectBaseDelayMs = 80L,
            eventDispatcher = immediateDispatch,
        ) { event ->
            when (event) {
                is RelayEvent.Ready -> hostReady.countDown()
                is RelayEvent.Message -> {
                    hostMessages += event.senderId to event.text
                    hostMsg1.countDown()
                    hostMsg2.countDown()
                }
                else -> Unit
            }
        }

        val guest = FreeRelayTransport(
            roomCode = roomCode,
            isHost = false,
            clientId = "re12co34",
            preferredBrokerIndex = 0,
            brokers = brokers,
            connectTimeoutMs = 2_000L,
            reconnectBaseDelayMs = 80L,
            eventDispatcher = immediateDispatch,
        ) { event ->
            when (event) {
                is RelayEvent.Ready -> guestReady.countDown()
                is RelayEvent.Reconnecting -> guestReconnecting.countDown()
                is RelayEvent.Reconnected -> guestReconnected.countDown()
                is RelayEvent.Closed -> guestClosed += event.reason
                else -> Unit
            }
        }

        try {
            assertTrue(hostReady.await(5, TimeUnit.SECONDS))
            assertTrue(guestReady.await(5, TimeUnit.SECONDS))

            val first = """{"type":"chat","text":"before-drop"}"""
            guest.sendToHost(first)
            assertTrue(hostMsg1.await(5, TimeUnit.SECONDS))

            // Simulate public broker dropping Guest WebSocket after ~60s idle.
            mockBroker.dropSubscribersForSuffix("/h2c/re12co34")

            assertTrue("Guest should emit Reconnecting", guestReconnecting.await(5, TimeUnit.SECONDS))
            assertTrue("Guest should auto-reconnect cleanly", guestReconnected.await(5, TimeUnit.SECONDS))
            assertTrue("Guest should not close during auto-reconnect", guestClosed.isEmpty())
            assertTrue(guest.isReady())

            // Next encrypted message uses seq=2 and must be accepted by Host without replay rejection.
            val second = """{"type":"chat","text":"after-reconnect"}"""
            guest.sendToHost(second)
            assertTrue(hostMsg2.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("re12co34" to first, "re12co34" to second), hostMessages.toList())
        } finally {
            host.close()
            guest.close()
            runCatching { mockBroker.stop(1_000) }
        }
    }

    private class MockMqttWsServer : WebSocketServer(
        InetSocketAddress("127.0.0.1", 0),
        listOf(Draft_6455(emptyList(), listOf(Protocol("mqtt")))),
    ) {
        private val startedLatch = CountDownLatch(1)
        private val decoders = ConcurrentHashMap<WebSocket, MqttStreamDecoder>()
        private val subs = ConcurrentHashMap<String, MutableSet<WebSocket>>()

        fun awaitStarted(timeoutMs: Long): Boolean = startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun dropSubscribersForSuffix(suffix: String) {
            subs.entries.filter { it.key.endsWith(suffix) }.forEach { (_, sockets) ->
                sockets.toList().forEach { ws -> runCatching { ws.close(1001, "Broker recycle") } }
            }
        }

        override fun onStart() {
            startedLatch.countDown()
        }

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            decoders[conn] = MqttStreamDecoder()
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            decoders.remove(conn)
            subs.values.forEach { it.remove(conn) }
        }

        override fun onMessage(conn: WebSocket, message: String) = Unit

        override fun onMessage(conn: WebSocket, bytes: ByteBuffer) {
            val decoder = decoders[conn] ?: return
            val packets = parseClientFrames(decoder, bytes)
            for (pkt in packets) {
                when (pkt) {
                    is ClientFrame.Connect -> conn.send(byteArrayOf(0x20, 0x02, 0x00, 0x00))
                    is ClientFrame.Subscribe -> {
                        subs.computeIfAbsent(pkt.topic) { ConcurrentHashMap.newKeySet() }.add(conn)
                        conn.send(
                            byteArrayOf(
                                0x90.toByte(),
                                0x03,
                                (pkt.packetId ushr 8).toByte(),
                                pkt.packetId.toByte(),
                                0x00,
                            ),
                        )
                    }
                    is ClientFrame.Publish -> {
                        val wire = Mqtt311Codec.encodePublish(pkt.topic, pkt.payload)
                        subs[pkt.topic]?.forEach { target ->
                            if (target.isOpen) target.send(wire)
                        }
                    }
                    is ClientFrame.PingReq -> conn.send(byteArrayOf(0xD0.toByte(), 0x00))
                }
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception) = Unit

        private sealed class ClientFrame {
            data object Connect : ClientFrame()
            data class Subscribe(val packetId: Int, val topic: String) : ClientFrame()
            data class Publish(val topic: String, val payload: ByteArray) : ClientFrame()
            data object PingReq : ClientFrame()
        }

        private val clientAccum = ConcurrentHashMap<WebSocket, ByteArrayOutputStream>()

        private fun parseClientFrames(unused: MqttStreamDecoder, bytes: ByteBuffer): List<ClientFrame> {
            // Reassemble per-packet from ByteBuffer (mock test helper parses raw client frames directly)
            val arr = ByteArray(bytes.remaining()).also { bytes.slice().get(it) }
            val result = ArrayList<ClientFrame>()
            var pos = 0
            while (pos + 2 <= arr.size) {
                val b0 = arr[pos].toInt() and 0xFF
                var idx = pos + 1
                var mult = 1
                var rem = 0
                while (idx < arr.size) {
                    val d = arr[idx++].toInt() and 0xFF
                    rem += (d and 0x7F) * mult
                    if ((d and 0x80) == 0) break
                    mult *= 128
                }
                if (idx + rem > arr.size) break
                when ((b0 ushr 4) and 0x0F) {
                    1 -> result += ClientFrame.Connect
                    8 -> {
                        val pid = ((arr[idx].toInt() and 0xFF) shl 8) or (arr[idx + 1].toInt() and 0xFF)
                        val tLen = ((arr[idx + 2].toInt() and 0xFF) shl 8) or (arr[idx + 3].toInt() and 0xFF)
                        val topic = String(arr, idx + 4, tLen, Charsets.UTF_8)
                        result += ClientFrame.Subscribe(pid, topic)
                    }
                    3 -> {
                        val tLen = ((arr[idx].toInt() and 0xFF) shl 8) or (arr[idx + 1].toInt() and 0xFF)
                        val topic = String(arr, idx + 2, tLen, Charsets.UTF_8)
                        val payload = arr.copyOfRange(idx + 2 + tLen, idx + rem)
                        result += ClientFrame.Publish(topic, payload)
                    }
                    12 -> result += ClientFrame.PingReq
                }
                pos = idx + rem
            }
            return result
        }
    }
}
