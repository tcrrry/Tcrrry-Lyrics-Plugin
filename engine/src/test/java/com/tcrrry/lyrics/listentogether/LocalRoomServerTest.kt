package com.tcrrry.lyrics.listentogether

import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LocalRoomServerTest {
    private var server: LocalRoomServer? = null
    private val clients = mutableListOf<TestClient>()

    private class TestClient(uri: URI) : WebSocketClient(uri, Draft_6455(), emptyMap(), 5_000) {
        val messages = LinkedBlockingQueue<JSONObject>()
        val closedQueue = LinkedBlockingQueue<Int>()

        override fun onOpen(handshakedata: ServerHandshake) = Unit
        override fun onMessage(message: String) {
            messages += JSONObject(message)
        }
        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            closedQueue += code
        }
        override fun onError(ex: Exception) = Unit

        fun take(type: String, predicate: (JSONObject) -> Boolean = { true }): JSONObject {
            val deadline = System.currentTimeMillis() + 4_500L
            while (System.currentTimeMillis() < deadline) {
                val msg = messages.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (msg.optString("type") == type && predicate(msg)) return msg
            }
            throw AssertionError("Timed out waiting for message type=$type")
        }
    }

    private fun connectClient(port: Int): TestClient =
        TestClient(URI.create("ws://127.0.0.1:$port/group/ws")).also {
            clients += it
            assertTrue(it.connectBlocking(4, TimeUnit.SECONDS))
        }

    @After
    fun tearDown() {
        clients.forEach { runCatching { it.closeBlocking() } }
        clients.clear()
        server?.stopCleanly()
        server = null
    }

    @Test fun lanServerSupportsCreateJoinPermissionsControlPingAndLeave() {
        val lan = LocalRoomServer(0).also { server = it }
        val port = lan.startAndWait()
        assertTrue(port > 0)

        val host = connectClient(port)
        host.send(JSONObject().put("type", "create").toString())
        val hostWelcome = host.take("welcome")
        val roomCode = hostWelcome.getString("code")
        assertTrue(roomCode.matches(Regex("[0-9]{6}")))
        assertEquals("host", hostWelcome.getString("role"))
        assertEquals(1, hostWelcome.getInt("online"))
        assertFalse(hostWelcome.getBoolean("shared"))

        host.send(
            JSONObject()
                .put("type", "state")
                .put("epoch", 0)
                .put("song", "1440857781")
                .put("title", "Me")
                .put("position", 4_200)
                .put("duration", 190_000)
                .put("playing", true)
                .put("rate", 1.0)
                .put("at", System.currentTimeMillis())
                .toString(),
        )
        val rev1 = host.take("state") { it.optLong("rev") == 1L }
        assertEquals("1440857781", rev1.getString("song"))

        host.send(JSONObject().put("type", "ping").put("t", 7788L).toString())
        val pong = host.take("pong")
        assertEquals(7788L, pong.getLong("t"))

        val guest = connectClient(port)
        guest.send(JSONObject().put("type", "join").put("code", roomCode).toString())
        val guestWelcome = guest.take("welcome")
        assertEquals("guest", guestWelcome.getString("role"))
        assertEquals(2, guestWelcome.getInt("online"))
        assertEquals("1440857781", guestWelcome.getJSONObject("state").getString("song"))

        // Guest cannot control before permission is granted.
        guest.send(JSONObject().put("type", "control").put("command", "pause").toString())
        assertEquals("房主当前未开放成员控制", guest.take("notice").getString("message"))

        // Host grants member control -> guest switches song.
        host.send(JSONObject().put("type", "permission").put("shared", true).toString())
        assertTrue(guest.take("room") { it.optBoolean("shared") }.getBoolean("shared"))

        guest.send(JSONObject().put("type", "control").put("command", "song").put("song", "1732459901").toString())
        val switched = host.take("state") { it.optLong("epoch") == 1L && it.optString("command") == "song" }
        assertEquals("1732459901", switched.getString("song"))

        val requestId = "1234567890abcdef1234567890abcdef"
        guest.send(JSONObject().put("type", "control").put("command", "seek")
            .put("position", 12_345L).put("seekRequestId", requestId).toString())
        for (client in listOf(host, guest)) {
            val seek = client.take("state") { it.optString("command") == "seek" }
            assertEquals(12_345L, seek.getLong("position"))
            assertEquals(requestId, RoomState(seek).seekRequestId)
        }

        // Guest leaving keeps room alive for host; host leaving ends room.
        val secondGuest = connectClient(port)
        secondGuest.send(JSONObject().put("type", "join").put("code", roomCode).toString())
        secondGuest.take("welcome")

        guest.send(JSONObject().put("type", "leave").toString())
        guest.take("ended")
        assertEquals(2, host.take("room") { it.optInt("online") == 2 }.getInt("online"))

        host.send(JSONObject().put("type", "leave").toString())
        secondGuest.take("ended")
    }

    @Test fun queueBroadcastsToOtherOnlineMembersAndEnforcesPermission() {
        val lan = LocalRoomServer(0).also { server = it }
        val port = lan.startAndWait()
        assertTrue(port > 0)

        val host = connectClient(port)
        host.send(JSONObject().put("type", "create").toString())
        val roomCode = host.take("welcome").getString("code")

        val guest1 = connectClient(port)
        val guest2 = connectClient(port)

        guest1.send(JSONObject().put("type", "join").put("code", roomCode).toString())
        guest1.take("welcome")
        guest2.send(JSONObject().put("type", "join").put("code", roomCode).toString())
        guest2.take("welcome")

        // Before host grants permission, guest queue send must be rejected.
        guest1.send(
            JSONObject()
                .put("type", "queue")
                .put("kind", "song")
                .put("mode", "next")
                .put("title", "Blocked Song")
                .put("songs", org.json.JSONArray(listOf("1732459901")))
                .toString(),
        )
        assertEquals("房主当前未开放成员控制", guest1.take("notice").getString("message"))

        // Host sends album to others: guest1 and guest2 receive it, host gets queueAck.
        host.send(
            JSONObject()
                .put("type", "queue")
                .put("kind", "album")
                .put("mode", "tail")
                .put("title", "Sample Album")
                .put("songs", org.json.JSONArray(listOf("1440857781", "1732459901")))
                .toString(),
        )
        val hostAck = host.take("queueAck")
        assertEquals(2, hostAck.getInt("count"))
        assertEquals(2, hostAck.getInt("delivered"))

        val q1 = guest1.take("queue")
        assertEquals("album", q1.getString("kind"))
        assertEquals("tail", q1.getString("mode"))
        assertEquals("Sample Album", q1.getString("title"))
        assertEquals("host", q1.getString("fromRole"))
        assertEquals(2, q1.getJSONArray("songs").length())

        val q2 = guest2.take("queue")
        assertEquals("Sample Album", q2.getString("title"))
        assertEquals(q1.getLong("id"), q2.getLong("id"))

        // Host grants permission -> guest1 sends playlist -> host and guest2 receive it.
        host.send(JSONObject().put("type", "permission").put("shared", true).toString())
        guest1.take("room") { it.optBoolean("shared") }
        guest2.take("room") { it.optBoolean("shared") }

        guest1.send(
            JSONObject()
                .put("type", "queue")
                .put("kind", "playlist")
                .put("mode", "next")
                .put("title", "Road Trip")
                .put("songs", org.json.JSONArray(listOf("1440857781")))
                .toString(),
        )
        val guestAck = guest1.take("queueAck")
        assertEquals(1, guestAck.getInt("count"))
        assertEquals(2, guestAck.getInt("delivered"))
        val hostReceived = host.take("queue")
        assertEquals("guest", hostReceived.getString("fromRole"))
        assertEquals("playlist", hostReceived.getString("kind"))
        assertEquals("next", hostReceived.getString("mode"))
        assertEquals("Road Trip", guest2.take("queue").getString("title"))
    }

    @Test fun lanDiscoveryFindsRunningRoomBySixDigitCodeAndFiltersVpnNames() {
        assertTrue(LanBypassNetwork.isVpnInterfaceName("tun0"))
        assertTrue(LanBypassNetwork.isVpnInterfaceName("clash-meta"))
        assertFalse(LanBypassNetwork.isVpnInterfaceName("wlan0"))

        val udpPort = java.net.DatagramSocket(0).use { it.localPort }
        val lan = LocalRoomServer(0, appContext = null, discoveryPort = udpPort).also { server = it }
        val wsPort = lan.startAndWait()
        val host = connectClient(wsPort)
        host.send(JSONObject().put("type", "create").toString())
        val roomCode = host.take("welcome").getString("code")

        val found = LanRoomDiscovery.discover(
            context = null,
            code = roomCode,
            timeoutMs = 1_500L,
            discoveryPort = udpPort,
            includeLoopback = true,
        )
        assertEquals(roomCode, found?.code)
        assertEquals(wsPort, found?.port)

        val missing = LanRoomDiscovery.discover(
            context = null,
            code = "000000".takeIf { it != roomCode } ?: "999999",
            timeoutMs = 400L,
            discoveryPort = udpPort,
            includeLoopback = true,
        )
        assertEquals(null, missing)

        val directDefaultPort = LanRoomDiscovery.parseDirectLanInput("10.0.0.143#$roomCode")
        assertEquals("ws://10.0.0.143:8768/group/ws" to roomCode, directDefaultPort)
        val directCustomPort = LanRoomDiscovery.parseDirectLanInput("192.168.1.9:9900#$roomCode")
        assertEquals("ws://192.168.1.9:9900/group/ws" to roomCode, directCustomPort)
        assertEquals(null, LanRoomDiscovery.parseDirectLanInput("8.8.8.8#$roomCode"))
        assertEquals(null, LanRoomDiscovery.parseDirectLanInput(roomCode))

        val preferred = LanRoomDiscovery.discover(
            context = null,
            code = roomCode,
            timeoutMs = 1_500L,
            discoveryPort = udpPort,
            includeLoopback = true,
            preferredHostIp = "127.0.0.1",
            probeCommonSubnets = false,
        )
        assertEquals(roomCode, preferred?.code)
        assertEquals(wsPort, preferred?.port)
    }

    @Test fun chatBroadcastsProfileUpdatesAndHistoryWithoutSharePermission() {
        val lan = LocalRoomServer(0).also { server = it }
        val port = lan.startAndWait()
        assertTrue(port > 0)

        val host = connectClient(port)
        host.send(JSONObject().put("type", "create").put("name", "Alice").toString())
        val hostWelcome = host.take("welcome")
        val roomCode = hostWelcome.getString("code")
        assertEquals("m1", hostWelcome.getString("selfId"))
        assertEquals("Alice", hostWelcome.getString("name"))
        assertEquals(0, hostWelcome.getJSONArray("chatHistory").length())

        val guest1 = connectClient(port)
        guest1.send(JSONObject().put("type", "join").put("code", roomCode).put("name", "Bob").toString())
        val g1Welcome = guest1.take("welcome")
        assertEquals("m2", g1Welcome.getString("selfId"))
        assertEquals("Bob", g1Welcome.getString("name"))

        // Guest can send chat even though room.shared == false.
        guest1.send(JSONObject().put("type", "chat").put("text", "  Hello LAN  ").toString())
        val hostGotChat = host.take("chat")
        val g1GotEcho = guest1.take("chat")
        assertEquals("m2", hostGotChat.getString("senderId"))
        assertEquals("Bob", hostGotChat.getString("name"))
        assertEquals("Hello LAN", hostGotChat.getString("text"))
        assertEquals(hostGotChat.getLong("id"), g1GotEcho.getLong("id"))

        // Update nickname via profile message.
        host.send(JSONObject().put("type", "profile").put("name", "DJ Alice").toString())
        assertEquals("DJ Alice", host.take("profileAck").getString("name"))

        host.send(JSONObject().put("type", "chat").put("text", "Next track!").toString())
        val g1GotHostChat = guest1.take("chat")
        assertEquals("m1", g1GotHostChat.getString("senderId"))
        assertEquals("DJ Alice", g1GotHostChat.getString("name"))
        assertEquals("Next track!", g1GotHostChat.getString("text"))

        // Late joiner gets full chatHistory on welcome.
        val guest2 = connectClient(port)
        guest2.send(JSONObject().put("type", "join").put("code", roomCode).toString())
        val g2Welcome = guest2.take("welcome")
        val history = g2Welcome.getJSONArray("chatHistory")
        assertEquals(2, history.length())
        assertEquals("Hello LAN", history.getJSONObject(0).getString("text"))
        assertEquals("DJ Alice", history.getJSONObject(1).getString("name"))
    }
}
