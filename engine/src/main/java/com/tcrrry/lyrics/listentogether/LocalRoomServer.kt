package com.tcrrry.lyrics.listentogether

import android.content.Context
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Lightweight on-device WebSocket room server implementing Listen Together protocol v2
 * for serverless same-Wi-Fi, hotspot, or private-LAN listening sessions.
 */
internal class LocalRoomServer(
    port: Int = PREFERRED_PORT,
    private val appContext: Context? = null,
    private val discoveryPort: Int = LanRoomDiscovery.DISCOVERY_PORT,
    bindHost: String = "0.0.0.0",
) : WebSocketServer(InetSocketAddress(bindHost, port)) {

    private class SocketSession(val openedAt: Long) {
        var member: Member? = null
        var windowStart: Long = 0L
        var windowCount: Int = 0
    }

    private class Member(
        val room: Room,
        val role: String,
        val id: String,
        val token: String,
        var name: String,
    ) {
        var socket: WebSocket? = null
        var offlineAt: Long = 0L

        fun displayName(): String =
            name.ifEmpty { if (role == "host") "房主" else "成员 ${id.removePrefix("m")}" }
    }

    private class Room(
        val code: String,
        val inviteUntil: Long,
        val created: Long,
    ) {
        lateinit var host: Member
        val members: LinkedHashSet<Member> = LinkedHashSet()
        val chatHistory: ArrayDeque<JSONObject> = ArrayDeque()
        var state: JSONObject? = null
        var revision: Long = 0L
        var epoch: Long = 0L
        var seekRev: Long = 0L
        var queueSeq: Long = 0L
        var memberSeq: Int = 0
        var chatSeq: Long = 0L
        var shared: Boolean = false
    }

    private val stateLock = Any()
    private val rooms = HashMap<String, Room>()
    private val tokens = HashMap<String, Member>()
    private val sessions = ConcurrentHashMap<WebSocket, SocketSession>()
    private val random = SecureRandom()
    private val startedLatch = CountDownLatch(1)
    @Volatile private var startFailure: Exception? = null
    @Volatile var actualPort: Int = -1
        private set
    private var housekeeping: Timer? = null
    private var discoveryResponder: LanRoomDiscovery.Responder? = null

    init {
        isReuseAddr = true
        connectionLostTimeout = 30
    }

    fun hasActiveRoom(code: String): Boolean = synchronized(stateLock) { rooms.containsKey(code) }

    fun startAndWait(timeoutMs: Long = 3_000L): Int {
        start()
        if (!startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            stopCleanly()
            throw IllegalStateException("LAN room server timed out while starting")
        }
        startFailure?.let { failure ->
            stopCleanly()
            throw IllegalStateException("LAN room server failed to start", failure)
        }
        val boundPort = actualPort
        if (boundPort <= 0) {
            stopCleanly()
            throw IllegalStateException("LAN room server did not bind a valid port")
        }
        return boundPort
    }

    fun stopCleanly() {
        runCatching { discoveryResponder?.stop() }
        discoveryResponder = null
        runCatching { housekeeping?.cancel() }
        housekeeping = null
        val toClose = synchronized(stateLock) {
            rooms.clear()
            tokens.clear()
            sessions.keys.toList()
        }
        for (ws in toClose) {
            runCatching { ws.close(1000, "Server stopped") }
        }
        sessions.clear()
        runCatching { stop(1_000) }
    }

    override fun onStart() {
        actualPort = port
        housekeeping = Timer("tcrrry-lan-room-housekeeping", true).apply {
            scheduleAtFixedRate(
                object : TimerTask() {
                    override fun run() {
                        runHousekeeping()
                    }
                },
                HOUSEKEEPING_INTERVAL_MS,
                HOUSEKEEPING_INTERVAL_MS,
            )
        }
        if (discoveryPort > 0) {
            runCatching {
                LanRoomDiscovery.Responder(
                    context = appContext,
                    portProvider = { actualPort },
                    hasRoom = ::hasActiveRoom,
                    lanIpsProvider = { detectLanAddresses(appContext) },
                    discoveryPort = discoveryPort,
                ).also {
                    it.start()
                    discoveryResponder = it
                }
            }
        }
        startedLatch.countDown()
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val resource = handshake.resourceDescriptor?.substringBefore('?').orEmpty()
        if (resource !in VALID_PATHS) {
            conn.close(1008, "Unsupported path")
            return
        }
        sessions[conn] = SocketSession(System.currentTimeMillis())
    }

    override fun onMessage(conn: WebSocket, message: String) {
        if (message.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            reject(conn, "消息过大")
            return
        }
        val data = try {
            JSONObject(message)
        } catch (_: Exception) {
            reject(conn, "消息格式无效")
            return
        }
        val type = data.optString("type")
        if (type.isEmpty()) {
            reject(conn, "消息格式无效")
            return
        }
        val now = System.currentTimeMillis()
        val session = sessions[conn] ?: return
        val outgoing = ArrayList<Pair<WebSocket?, String>>()
        val toClose = ArrayList<Pair<WebSocket?, Int>>()

        synchronized(stateLock) {
            if (now - session.windowStart >= 1_000L) {
                session.windowStart = now
                session.windowCount = 0
            }
            if (++session.windowCount > 16) {
                outgoing += conn to JSONObject().put("type", "error").put("message", "发送过于频繁").toString()
                toClose += conn to 1008
                return@synchronized
            }
            val member = session.member
            if (member == null) {
                enter(conn, session, data, now, outgoing, toClose)
                return@synchronized
            }
            if (member.socket !== conn) return@synchronized
            val room = member.room
            when (type) {
                "ping" -> {
                    val t = data.optLong("t", -1L)
                    if (t >= 0L) {
                        outgoing += conn to JSONObject().put("type", "pong").put("t", t).put("now", now).toString()
                    }
                }
                "leave" -> {
                    if (member.role == "host") {
                        endRoom(room, "房主已结束房间", outgoing, toClose)
                    } else {
                        removeMember(member, "已退出房间", outgoing, toClose)
                        queuePresence(room, outgoing)
                    }
                }
                "permission" -> {
                    if (member.role == "host" && data.has("shared")) {
                        val shared = data.opt("shared")
                        if (shared is Boolean) {
                            room.shared = shared
                            queuePresence(room, outgoing)
                        }
                    }
                }
                "control" -> handleControl(member, data, now, outgoing)
                "queue" -> handleQueue(member, data, now, outgoing)
                "profile" -> {
                    if (data.has("name")) {
                        member.name = sanitizeName(data.optString("name"))
                        outgoing += conn to JSONObject()
                            .put("type", "profileAck")
                            .put("selfId", member.id)
                            .put("name", member.displayName())
                            .toString()
                    }
                }
                "chat" -> handleChat(member, data, now, outgoing)
                "state" -> if (member.role == "host") handlePublish(room, data, now, outgoing)
            }
        }
        flush(outgoing, toClose)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        val session = sessions.remove(conn) ?: return
        val outgoing = ArrayList<Pair<WebSocket?, String>>()
        synchronized(stateLock) {
            val member = session.member ?: return@synchronized
            if (member.socket !== conn) return@synchronized
            member.socket = null
            member.offlineAt = System.currentTimeMillis()
            queuePresence(member.room, outgoing)
        }
        flush(outgoing, emptyList())
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        if (conn == null && startedLatch.count > 0L) {
            startFailure = ex
            startedLatch.countDown()
        }
    }

    private fun enter(
        conn: WebSocket,
        session: SocketSession,
        data: JSONObject,
        now: Long,
        outgoing: MutableList<Pair<WebSocket?, String>>,
        toClose: MutableList<Pair<WebSocket?, Int>>,
    ) {
        when (val type = data.optString("type")) {
            "resume" -> {
                val resumeToken = data.optString("token")
                val member = if (resumeToken.isNotEmpty()) tokens[resumeToken] else null
                if (member == null || now - member.room.created >= ROOM_LIFETIME_MS ||
                    (member.offlineAt > 0L && now - member.offlineAt > RECONNECT_GRACE_MS) ||
                    (member.room.host.offlineAt > 0L && now - member.room.host.offlineAt > RECONNECT_GRACE_MS)
                ) {
                    outgoing += conn to JSONObject().put("type", "error").put("message", "房间已结束或会话已过期").toString()
                    toClose += conn to 1008
                    return
                }
                val resumedName = sanitizeName(data.optString("name"))
                if (resumedName.isNotEmpty()) member.name = resumedName
                attachMember(conn, session, member, outgoing, toClose)
            }
            "create" -> {
                if (rooms.size >= MAX_ROOMS) {
                    outgoing += conn to JSONObject().put("type", "error").put("message", "房间已满，请稍后再试").toString()
                    toClose += conn to 1008
                    return
                }
                var code: String
                do {
                    code = String.format("%06d", random.nextInt(1_000_000))
                } while (rooms.containsKey(code))
                val room = Room(code = code, inviteUntil = now + INVITE_LIFETIME_MS, created = now)
                room.host = makeMember(room, "host", data.optString("name"))
                rooms[code] = room
                attachMember(conn, session, room.host, outgoing, toClose)
            }
            "join" -> {
                val code = data.optString("code")
                val room = rooms[code]
                if (room == null || room.inviteUntil < now || room.host.socket == null) {
                    outgoing += conn to JSONObject().put("type", "error").put("message", "房间码无效、已过期或房主离线").toString()
                    toClose += conn to 1008
                    return
                }
                if (room.members.size >= MAX_MEMBERS) {
                    outgoing += conn to JSONObject().put("type", "error").put("message", "房间人数已满").toString()
                    toClose += conn to 1008
                    return
                }
                val guest = makeMember(room, "guest", data.optString("name"))
                attachMember(conn, session, guest, outgoing, toClose)
            }
            else -> {
                outgoing += conn to JSONObject().put("type", "error").put("message", "无效的房间请求: $type").toString()
                toClose += conn to 1008
            }
        }
    }

    private fun attachMember(
        conn: WebSocket,
        session: SocketSession,
        member: Member,
        outgoing: MutableList<Pair<WebSocket?, String>>,
        toClose: MutableList<Pair<WebSocket?, Int>>,
    ) {
        val oldSocket = member.socket
        if (oldSocket != null && oldSocket !== conn) {
            sessions[oldSocket]?.member = null
            toClose += oldSocket to 4001
        }
        session.member = member
        member.socket = conn
        member.offlineAt = 0L
        val room = member.room
        val historyArray = JSONArray()
        for (entry in room.chatHistory) historyArray.put(entry)
        val welcome = JSONObject()
            .put("type", "welcome")
            .put("role", member.role)
            .put("selfId", member.id)
            .put("name", member.displayName())
            .put("code", room.code)
            .put("token", member.token)
            .put("expires", room.inviteUntil)
            .put("shared", room.shared)
            .put("online", room.members.count { it.socket != null })
            .put("hostOnline", room.host.socket != null)
            .put("epoch", room.epoch)
            .put("state", room.state ?: JSONObject.NULL)
            .put("chatHistory", historyArray)
        outgoing += conn to welcome.toString()
        queuePresence(room, outgoing)
    }

    private fun makeMember(room: Room, role: String, rawName: String): Member {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val memberToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val id = "m${++room.memberSeq}"
        return Member(room, role, id, memberToken, sanitizeName(rawName)).also {
            room.members += it
            tokens[memberToken] = it
        }
    }

    private fun handlePublish(
        room: Room,
        data: JSONObject,
        now: Long,
        outgoing: MutableList<Pair<WebSocket?, String>>,
    ) {
        if (data.optLong("epoch", -1L) != room.epoch) return
        val song = if (data.isNull("song")) null else data.optString("song")
        if (song != null && !RoomState.isSong(song)) return
        val position = data.optLong("position", -1L)
        val duration = data.optLong("duration", -1L)
        val playingObj = data.opt("playing")
        val rate = data.optDouble("rate", Double.NaN)
        val at = data.optDouble("at", Double.NaN)
        if (position !in 0L..MAX_POSITION_MS || duration !in 0L..MAX_POSITION_MS ||
            playingObj !is Boolean || !rate.isFinite() || rate < 0.25 || rate > 4.0 || !at.isFinite()
        ) {
            return
        }
        val prevSong = room.state?.let { if (it.isNull("song")) null else it.optString("song") }
        if (data.optBoolean("seek") && song != null && song == prevSong) {
            ++room.seekRev
        }
        val next = JSONObject()
            .put("song", song ?: JSONObject.NULL)
            .put("position", position)
            .put("duration", duration)
            .put("playing", song != null && playingObj)
            .put("rate", rate)
            .put("at", max(now - 3_000L, min(now, at.roundToLong())))
            .put("title", data.optString("title").take(120))
        emitState(room, next, "player", null, outgoing)
    }

    private fun handleControl(
        member: Member,
        data: JSONObject,
        now: Long,
        outgoing: MutableList<Pair<WebSocket?, String>>,
    ) {
        val room = member.room
        if (member.role != "host" && (!room.shared || room.host.socket == null)) {
            outgoing += member.socket to JSONObject().put("type", "notice").put("message", "房主当前未开放成员控制").toString()
            return
        }
        val current = room.state
        val kind = data.optString("command")
        if (kind == "local" && member.role == "host") {
            ++room.epoch
            if (current != null) emitState(room, current, "player", null, outgoing)
            else queuePresence(room, outgoing)
            return
        }
        val next = JSONObject()
        if (kind == "song") {
            val song = data.optString("song")
            if (!RoomState.isSong(song)) return
            next.put("song", song)
                .put("title", song)
                .put("position", 0L)
                .put("duration", 0L)
                .put("playing", true)
                .put("rate", 1.0)
        } else {
            if (kind !in setOf("play", "pause", "seek", "skip")) return
            val currentSong = current?.let { if (it.isNull("song")) null else it.optString("song") }
            if (current == null || currentSong == null) {
                outgoing += member.socket to JSONObject().put("type", "notice").put("message", "请先选一首歌").toString()
                return
            }
            val currentPlaying = current.optBoolean("playing")
            val currentRate = current.optDouble("rate", 1.0)
            val currentAt = current.optLong("at")
            val currentPos = current.optLong("position")
            val currentDur = current.optLong("duration")
            val elapsed = if (currentPlaying) max(0L, now - currentAt) * currentRate else 0.0
            val limit = if (currentDur > 0L) currentDur else MAX_POSITION_MS
            val delta = if (kind == "skip") data.optLong("delta", 0L) else 0L
            if (kind == "skip" && delta !in setOf(-15_000L, 15_000L)) return
            val targetPos = if (kind == "seek") {
                val p = data.optLong("position", -1L)
                if (p !in 0L..MAX_POSITION_MS) return
                p
            } else {
                max(0L, (currentPos + elapsed).roundToLong() + delta)
            }
            next.put("song", currentSong)
                .put("title", current.optString("title"))
                .put("position", min(limit, targetPos))
                .put("duration", currentDur)
                .put("playing", if (kind == "seek" || kind == "skip") currentPlaying else kind == "play")
                .put("rate", currentRate)
        }
        ++room.epoch
        if (kind in setOf("seek", "skip", "song")) ++room.seekRev
        next.put("at", now).put("command", kind)
        val seekRequestId = data.optString("seekRequestId")
        if (kind == "seek" && RoomState.isSeekRequestId(seekRequestId)) next.put("seekRequestId", seekRequestId)
        emitState(room, next, "control", kind, outgoing)
    }

    private fun handleQueue(
        member: Member,
        data: JSONObject,
        now: Long,
        outgoing: MutableList<Pair<WebSocket?, String>>,
    ) {
        val room = member.room
        if (member.role != "host" && (!room.shared || room.host.socket == null)) {
            outgoing += member.socket to JSONObject().put("type", "notice").put("message", "房主当前未开放成员控制").toString()
            return
        }
        val rawSongs = data.optJSONArray("songs") ?: return
        val songs = ArrayList<String>(min(200, rawSongs.length()))
        for (i in 0 until rawSongs.length()) {
            val id = rawSongs.optString(i)
            if (RoomState.isSong(id)) {
                songs += id
                if (songs.size >= 200) break
            }
        }
        if (songs.isEmpty()) {
            outgoing += member.socket to JSONObject().put("type", "notice").put("message", "未找到可发送的有效曲目 ID").toString()
            return
        }
        val kind = data.optString("kind").takeIf { it in VALID_QUEUE_KINDS } ?: "song"
        val mode = if (data.optString("mode") == "next") "next" else "tail"
        val title = data.optString("title").trim().take(120)
        val id = ++room.queueSeq
        val payload = JSONObject()
            .put("type", "queue")
            .put("id", id)
            .put("kind", kind)
            .put("mode", mode)
            .put("title", title)
            .put("songs", org.json.JSONArray(songs))
            .put("fromRole", member.role)
            .put("at", now)
            .toString()
        var delivered = 0
        for (peer in room.members) {
            if (peer !== member && peer.socket != null) {
                outgoing += peer.socket to payload
                delivered++
            }
        }
        val ack = JSONObject()
            .put("type", "queueAck")
            .put("id", id)
            .put("kind", kind)
            .put("mode", mode)
            .put("title", title)
            .put("count", songs.size)
            .put("delivered", delivered)
            .toString()
        outgoing += member.socket to ack
    }

    private fun handleChat(
        member: Member,
        data: JSONObject,
        now: Long,
        outgoing: MutableList<Pair<WebSocket?, String>>,
    ) {
        val text = sanitizeChatText(data.optString("text"))
        if (text.isEmpty()) return
        val room = member.room
        val entry = JSONObject()
            .put("type", "chat")
            .put("id", ++room.chatSeq)
            .put("senderId", member.id)
            .put("fromRole", member.role)
            .put("name", member.displayName())
            .put("text", text)
            .put("at", now)
        room.chatHistory.addLast(entry)
        while (room.chatHistory.size > MAX_CHAT_HISTORY) {
            room.chatHistory.removeFirst()
        }
        val encoded = entry.toString()
        for (peer in room.members) {
            if (peer.socket != null) {
                outgoing += peer.socket to encoded
            }
        }
    }

    private fun emitState(
        room: Room,
        payload: JSONObject,
        origin: String,
        command: String?,
        outgoing: MutableList<Pair<WebSocket?, String>>,
    ) {
        val stateObj = JSONObject(payload.toString())
            .put("type", "state")
            .put("rev", ++room.revision)
            .put("epoch", room.epoch)
            .put("seekRev", room.seekRev)
            .put("origin", origin)
        if (command != null) stateObj.put("command", command)
        room.state = stateObj
        val encoded = stateObj.toString()
        for (member in room.members) outgoing += member.socket to encoded
    }

    private fun queuePresence(room: Room, outgoing: MutableList<Pair<WebSocket?, String>>) {
        val msg = JSONObject()
            .put("type", "room")
            .put("shared", room.shared)
            .put("online", room.members.count { it.socket != null })
            .put("hostOnline", room.host.socket != null)
            .put("epoch", room.epoch)
            .toString()
        for (member in room.members) outgoing += member.socket to msg
    }

    private fun removeMember(
        member: Member,
        message: String,
        outgoing: MutableList<Pair<WebSocket?, String>>,
        toClose: MutableList<Pair<WebSocket?, Int>>,
    ) {
        member.room.members.remove(member)
        tokens.remove(member.token)
        val sock = member.socket
        if (sock != null) {
            outgoing += sock to JSONObject().put("type", "ended").put("message", message).toString()
            toClose += sock to 1000
        }
        member.socket = null
    }

    private fun endRoom(
        room: Room,
        message: String,
        outgoing: MutableList<Pair<WebSocket?, String>>,
        toClose: MutableList<Pair<WebSocket?, Int>>,
    ) {
        rooms.remove(room.code)
        for (member in room.members.toList()) {
            removeMember(member, message, outgoing, toClose)
        }
    }

    private fun reject(conn: WebSocket, message: String) {
        runCatching {
            if (conn.isOpen) {
                conn.send(JSONObject().put("type", "error").put("message", message).toString())
            }
            conn.close(1008, message)
        }
    }

    private fun flush(outgoing: List<Pair<WebSocket?, String>>, toClose: List<Pair<WebSocket?, Int>>) {
        for ((ws, payload) in outgoing) {
            if (ws != null) {
                runCatching { if (ws.isOpen) ws.send(payload) }
            }
        }
        for ((ws, closeCode) in toClose) {
            if (ws != null) {
                runCatching {
                    if (closeCode == 4001) ws.close(closeCode, "Replaced")
                    else ws.close(closeCode)
                }
            }
        }
    }

    private fun runHousekeeping() {
        val now = System.currentTimeMillis()
        val outgoing = ArrayList<Pair<WebSocket?, String>>()
        val toClose = ArrayList<Pair<WebSocket?, Int>>()
        synchronized(stateLock) {
            for ((ws, session) in sessions) {
                if (session.member == null && now - session.openedAt > HANDSHAKE_TIMEOUT_MS) {
                    toClose += ws to 1008
                }
            }
            for (room in rooms.values.toList()) {
                if (now - room.created >= ROOM_LIFETIME_MS ||
                    (room.host.offlineAt > 0L && now - room.host.offlineAt >= RECONNECT_GRACE_MS)
                ) {
                    endRoom(room, "房间已过期", outgoing, toClose)
                    continue
                }
                for (member in room.members.toList()) {
                    if (member.role == "guest" && member.offlineAt > 0L && now - member.offlineAt >= RECONNECT_GRACE_MS) {
                        removeMember(member, "会话已过期", outgoing, toClose)
                    }
                }
            }
        }
        flush(outgoing, toClose)
    }

    companion object {
        const val PREFERRED_PORT = 8768
        private const val INVITE_LIFETIME_MS = 5 * 60_000L
        private const val ROOM_LIFETIME_MS = 8 * 60 * 60_000L
        private const val RECONNECT_GRACE_MS = 3 * 60_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val HOUSEKEEPING_INTERVAL_MS = 15_000L
        private const val MAX_ROOMS = 200
        private const val MAX_MEMBERS = 48
        private const val MAX_POSITION_MS = 86_400_000L
        private const val MAX_PAYLOAD_BYTES = 32768
        private const val MAX_NAME_LENGTH = 24
        private const val MAX_CHAT_LENGTH = 300
        private const val MAX_CHAT_HISTORY = 50
        private val VALID_PATHS = setOf("/ws", "/group/ws")
        private val VALID_QUEUE_KINDS = setOf("song", "album", "playlist")

        internal fun sanitizeName(raw: String): String =
            raw.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").trim().take(MAX_NAME_LENGTH)

        internal fun sanitizeChatText(raw: String): String =
            raw.replace("\r\n", "\n")
                .replace(Regex("[\\u0000-\\u0009\\u000B-\\u001F\\u007F]"), "")
                .trim()
                .take(MAX_CHAT_LENGTH)

        fun isPrivateLanHost(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val value = parts[i].toIntOrNull() ?: return false
                if (value !in 0..255) return false
                octets[i] = value
            }
            val a = octets[0]
            val b = octets[1]
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }

        fun detectLanAddresses(context: Context? = null): List<String> {
            val ordered = LinkedHashSet<String>()
            for (ip in LanBypassNetwork.physicalLanIpv4Addresses(context)) {
                ordered += ip
            }
            val candidates = ArrayList<Pair<Int, String>>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                if (!up || LanBypassNetwork.isVpnInterfaceName(iface.name)) continue
                val name = iface.name.lowercase()
                val priority = when {
                    name.startsWith("wlan") || name.startsWith("ap") ||
                        name.startsWith("swlan") || name.startsWith("softap") ||
                        name.startsWith("wifi") -> 0
                    name.startsWith("eth") || name.startsWith("en") ||
                        name.startsWith("rndis") || name.startsWith("usb") -> 1
                    name.startsWith("wg") || name.startsWith("tailscale") || name.startsWith("zt") -> 2
                    else -> 3
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (isPrivateLanHost(ip) && !ip.startsWith("127.")) {
                        candidates += priority to ip
                    }
                }
            }
            for ((_, ip) in candidates.sortedBy { it.first }) {
                ordered += ip
            }
            return ordered.toList()
        }
    }
}
