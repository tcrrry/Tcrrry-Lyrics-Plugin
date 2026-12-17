package com.tcrrry.lyrics.listentogether

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.widget.Toast
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import com.tcrrry.playlisttools.LibraryPlaylistReader
import dev.amenhancer.plugin.api.PluginContext
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Coordinates the multi-person "Listen Together" WebSocket room session and playback follow loop.
 * Deliberately starts with no default server URL so users enter their own endpoint before joining.
 */
internal object ListenTogetherManager {
    private const val SESSION_RESTORE_LIMIT_MS = 165_000L
    private const val ENDPOINT_FILE_NAME = "listen-together-endpoint.txt"
    private const val RESUME_FILE_NAME = "listen-together-room.json"
    private const val PREFS_NAME = "listen_together_prefs"
    private const val KEY_AUTO_ADD_QUEUE = "auto_add_queue"
    private const val KEY_MENU_QUEUE_MODE = "menu_queue_mode"
    private const val KEY_UI_MODE = "ui_mode"
    private const val KEY_LAST_LAN_HOST_IP = "last_lan_host_ip"
    private const val MAX_RECEIVED_QUEUES = 20
    private const val MAX_CHAT_MESSAGES = 100
    private const val INVITE_SCHEME = "tcrrry-listen://"
    private const val RELAY_INVITE_SCHEME = "tcrrry-relay://"
    private const val MAX_RELAY_GUESTS = 16
    private const val DIRECT_PREPARE_TIMEOUT_MS = 25_000L
    private const val DIRECT_PAIRING_TIMEOUT_MS = 180_000L
    private val PATH_PATTERN = Regex("^/[A-Za-z0-9._~/@-]*$")
    private val INVITE_IN_TEXT_PATTERN = Regex(
        "tcrrry-listen://((?:wss?)://[^#\\s\"'<>()\\[\\]{},;!?，。；！？）】」』]+)#([0-9]{6})",
        RegexOption.IGNORE_CASE,
    )
    private val RELAY_INVITE_PATTERN = Regex("tcrrry-relay://([0-9]+)#([0-9]{6})", RegexOption.IGNORE_CASE)
    private val RELAY_NODE_CODE_PATTERN = Regex("^([1-9])-([0-9]{6})$")

    enum class EndpointSaveStatus { SAVED, CLEARED, INVALID }

    data class ParsedInvite(val endpoint: URI, val code: String)

    data class ParsedRelayInvite(val brokerIndex: Int, val code: String)

    data class QueueShareEntry(
        val id: Long,
        val kind: String,
        val mode: String,
        val title: String,
        val songs: List<String>,
        val fromRole: String,
        val atMs: Long,
        val appliedStatus: String,
    )

    data class ChatMessage(
        val id: Long,
        val senderId: String,
        val fromRole: String,
        val senderName: String,
        val text: String,
        val atMs: Long,
        val fromSelf: Boolean,
    )

    fun interface ChatListener {
        fun onChatMessage(message: ChatMessage)
    }

    data class UiSnapshot(
        val supported: Boolean,
        val inRoom: Boolean,
        val isHost: Boolean,
        val connected: Boolean,
        val groupRoom: Boolean,
        val membersCanControl: Boolean,
        val canControl: Boolean,
        val canSendQueue: Boolean,
        val syncPlaybackEnabled: Boolean,
        val autoAddIncomingQueue: Boolean,
        val menuQueueMode: String,
        val applyingControl: Boolean,
        val onlineCount: Int,
        val peerOnline: Boolean,
        val code: String?,
        val savedEndpoint: String,
        val lanHost: Boolean,
        val directRoom: Boolean,
        val directPairing: Boolean,
        val directCode: String,
        val directReply: Boolean,
        val lanShareEndpoint: String,
        val lanAlternateEndpoints: List<String>,
        val networkStatus: String,
        val playerStatus: String,
        val notice: String,
        val songTitle: String,
        val durationMs: Long,
        val positionMs: Long,
        val playing: Boolean,
        val loadStalled: Boolean,
        val receivedQueues: List<QueueShareEntry>,
        val chatMessagesCount: Int,
        val unreadChatCount: Int,
        val customNickname: String,
        val detectedAccountName: String,
        val effectiveNickname: String,
        val latestChatPreview: String,
        val relayRoom: Boolean = false,
        val relayNodeName: String = "",
        val relayBrokerIndex: Int = 0,
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Runnable>()
    private val chatListeners = CopyOnWriteArraySet<ChatListener>()
    private val receivedQueues = ArrayList<QueueShareEntry>()
    private val chatMessages = ArrayList<ChatMessage>()

    private var runtime: PluginContext? = null
    private var playback: ListenTogetherPlaybackHost? = null
    private var localServer: LocalRoomServer? = null
    private var directPeer: DirectTransport? = null
    private var directSession: String? = null
    private var directHost = false
    private var directCode = ""
    private var directAnswerApplied = false
    private var directNatType = ""
    private var directGateway: DirectGuestGateway? = null
    private var pendingDirectJoin: JSONObject? = null
    private var directPageReady = false
    private val directTimeout = Runnable {
        val status = when {
            !directPageReady -> "IPv6 直连初始化超时，未生成配对口令"
            directAnswerApplied -> "已收到应答，当前双端公网 IPv6 直连未能打通，请改用「免费中继」或「局域网」"
            directCode.isEmpty() -> "公网 IPv6 地址收集超时，请确认网络支持 IPv6 或改用「免费中继」"
            directHost -> "等待对方应答超时，请重新发起 IPv6 直连"
            else -> "等待房主提交应答超时，请重新配对"
        }
        endDirectRoom(status)
    }
    private var relayTransport: FreeRelayTransport? = null
    private var relayHost = false
    private var relayBrokerIndex = 0
    private var relayNodeName = ""
    private val relayGateways = HashMap<String, RelayGuestGateway>()
    private var lanHost = false
    private var lanShareEndpoint = ""
    private var lanAlternateEndpoints: List<String> = emptyList()
    @Volatile private var lanDiscoverGeneration = 0L
    private var usedLanBypassSocketFactory = false
    private var retriedWithoutLanBypass = false
    private var syncPlaybackEnabled = true
    @Volatile private var suspendLocalMix = false
    private var endpointFile: File? = null
    private var resumeFile: AtomicFile? = null
    private var supportedHost = false
    @Volatile private var stopped = false

    private var socket: RoomConnection? = null
    private var connectTimeout: Runnable? = null
    private var endpoint: URI? = null
    private var action: String? = null
    private var requestedCode: String? = null
    private var token: String? = null
    private var code: String? = null
    private var role: String? = null
    private var selfMemberId: String = ""
    private var unreadChatCount: Int = 0
    @Volatile var chatDialogVisible: Boolean = false

    private var networkStatus = "未加入房间"
    private var playerStatus = ""
    private var notice = ""
    private var connected = false
    private var peerOnline = false
    private var calibrated = false
    private var samplePending = false

    private var offset = 0L
    private var lastPing = 0L
    private var bestRtt = Long.MAX_VALUE
    private var calibratedAt = 0L
    private var lastPong = 0L
    private var lastResumeSave = 0L
    private var epoch = 0L
    private var hostAppliedEpoch = 0L
    private var missingSince = -1L
    private var groupRoom = false
    private var membersCanControl = false
    private var onlineCount = 0
    private var reconnectStarted = 0L
    private var reconnectCount = 0
    private var nextSampleRequest = 0L
    private var state: RoomState? = null
    private var sent: ListenTogetherPlaybackHost.Sample? = null
    private var guestControlHoldUntilMs = 0L
    internal data class PendingSeek(
        val id: String, val song: String, val position: Long, val afterRevision: Long,
        val until: Long, val native: Boolean,
    ) {
        fun acknowledgedBy(state: RoomState): Boolean =
            state.controlled && state.command == "seek" && state.song == song &&
                state.seekRevision > afterRevision &&
                if (state.seekRequestId.isNotEmpty()) state.seekRequestId == id else state.position == position
    }

    private var pendingSeek: PendingSeek? = null
    private var nativeAcknowledgedSeekRevision: Long? = null
    private var pendingNativeSeekMs: Long? = null
    private val flushNativeSeek = Runnable {
        val pos = pendingNativeSeekMs ?: return@Runnable
        pendingNativeSeekMs = null
        if (canGuestNativeControl()) {
            guestControlHoldUntilMs = SystemClock.elapsedRealtime() + 2_500L
            submitSeek(pos, native = true)
        }
    }

    private val ticker = Runnable { tick() }
    private val reconnect = Runnable { connect() }

    @Synchronized
    fun attach(context: PluginContext, playbackSupported: Boolean) {
        closeInternal(notifyServer = false, status = "未加入房间")
        runtime = context
        stopped = false
        supportedHost = false
        syncPlaybackEnabled = true
        val dir = context.dataDirectory
        endpointFile = File(dir, ENDPOINT_FILE_NAME)
        resumeFile = AtomicFile(File(dir, RESUME_FILE_NAME))
        if (playbackSupported) {
            runCatching {
                playback = ListenTogetherPlaybackHost(context, main).also { host ->
                    host.nativeControlListener = object : ListenTogetherPlaybackHost.NativeControlListener {
                        override fun onNativePlayPause(playing: Boolean) {
                            if (canGuestNativeControl()) {
                                guestControlHoldUntilMs = SystemClock.elapsedRealtime() + 2_500L
                                sendControl(if (playing) "play" else "pause")
                            }
                        }

                        override fun onNativeSeek(positionMs: Long) {
                            if (canGuestNativeControl()) {
                                guestControlHoldUntilMs = SystemClock.elapsedRealtime() + 2_500L
                                pendingNativeSeekMs = positionMs
                                main.removeCallbacks(flushNativeSeek)
                                main.postDelayed(flushNativeSeek, 200L)
                            }
                        }

                        override fun onNativeSongChange(songId: String) {
                            if (canGuestNativeControl() && RoomState.isSong(songId)) {
                                guestControlHoldUntilMs = SystemClock.elapsedRealtime() + 4_000L
                                sendControl("song", song = songId)
                            }
                        }
                    }
                }
                supportedHost = true
            }.onFailure { error ->
                playback = null
                supportedHost = false
                context.log("ListenTogether playback host unavailable", error)
                PluginDiagnosticLog.record("ListenTogether playback host unavailable", error)
            }
        }
    }

    @Synchronized
    fun start() {
        if (stopped || !supportedHost || action != null) return
        val resume = resumeFile ?: return
        try {
            val saved = JSONObject(String(resume.readFully(), StandardCharsets.UTF_8))
            val age = System.currentTimeMillis() - saved.getLong("savedAt")
            val resumeToken = saved.getString("token")
            if (age < 0L || age > SESSION_RESTORE_LIMIT_MS || !resumeToken.matches(Regex("[A-Za-z0-9_-]{43}"))) {
                resume.delete()
                return
            }
            val parsed = parseEndpoint(saved.getString("endpoint"))
            if (shouldRememberCustomEndpoint(parsed) && parsed.toString() != savedEndpoint()) {
                resume.delete()
                return
            }
            runOnMain {
                if (stopped || action != null) return@runOnMain
                endpoint = parsed
                token = resumeToken
                action = "resume"
                networkStatus = "正在恢复房间"
                runtime?.log("Restoring recent listen-together room", null)
                PluginDiagnosticLog.record("ListenTogether restoring session")
                playback?.connect()
                connect()
                main.post(ticker)
                notifyListeners()
            }
        } catch (_: FileNotFoundException) {
            // No active session saved.
        } catch (_: Exception) {
            resume.delete()
        }
    }

    @Synchronized
    fun close() {
        stopped = true
        val task = Runnable { closeInternal(notifyServer = true, status = "插件已停用") }
        if (Looper.myLooper() == main.looper) task.run() else main.post(task)
    }

    private fun closeInternal(notifyServer: Boolean, status: String) {
        leaveInternal(notifyServer, status)
        syncPlaybackEnabled = true
        playback?.close()
        playback = null
    }

    fun isSupported(): Boolean = supportedHost

    fun isInRoom(): Boolean = !stopped && (action != null || connected) && code != null

    fun addListener(listener: Runnable) {
        listeners += listener
    }

    fun removeListener(listener: Runnable) {
        listeners -= listener
    }

    fun addChatListener(listener: ChatListener) {
        chatListeners += listener
    }

    fun removeChatListener(listener: ChatListener) {
        chatListeners -= listener
    }

    fun chatMessages(): List<ChatMessage> = chatMessages.toList()

    fun unreadChatCount(): Int = unreadChatCount

    fun latestChatMessage(): ChatMessage? = chatMessages.lastOrNull()

    fun markChatRead() {
        runOnMain {
            if (unreadChatCount != 0) {
                unreadChatCount = 0
                notifyListeners()
            }
        }
    }

    fun customNickname(): String = ListenTogetherProfileHelper.customNickname(runtime?.application)

    fun detectedAccountName(): String =
        ListenTogetherProfileHelper.detectedAccountName(runtime?.application, runtime?.hostClassLoader)

    fun effectiveNickname(): String {
        val hostLike = role == "host" || (role == null && action == "create")
        val resolved = ListenTogetherProfileHelper.resolvedNickname(
            runtime?.application,
            runtime?.hostClassLoader,
            hostLike,
        )
        return resolved.ifEmpty { if (hostLike) "房主" else "成员" }
    }

    fun setCustomNickname(raw: String) {
        ListenTogetherProfileHelper.saveCustomNickname(runtime?.application, raw)
        runOnMain {
            if (connected) {
                send(json("profile").put("name", effectiveNickname()))
            }
            notifyListeners()
        }
    }

    fun sendChat(rawText: String): Boolean {
        val clean = LocalRoomServer.sanitizeChatText(rawText)
        if (clean.isEmpty()) return false
        if (!connected || action == null) {
            showToast("当前未连接到一起听房间", Toast.LENGTH_SHORT)
            return false
        }
        send(json("chat").put("text", clean))
        return true
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching { listener.run() } }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    fun savedEndpoint(): String {
        val file = endpointFile ?: return ""
        return try {
            if (!file.isFile) return ""
            val raw = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) "" else parseEndpoint(raw).toString()
        } catch (_: Exception) {
            ""
        }
    }

    fun saveEndpoint(raw: String): EndpointSaveStatus {
        val file = endpointFile ?: return EndpointSaveStatus.INVALID
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            runCatching { file.delete() }
            notifyListeners()
            return EndpointSaveStatus.CLEARED
        }
        val parsed = try {
            parseEndpoint(trimmed)
        } catch (_: IllegalArgumentException) {
            return EndpointSaveStatus.INVALID
        }
        return try {
            file.parentFile?.mkdirs()
            Files.write(file.toPath(), parsed.toString().toByteArray(StandardCharsets.UTF_8))
            notifyListeners()
            EndpointSaveStatus.SAVED
        } catch (_: Exception) {
            EndpointSaveStatus.INVALID
        }
    }

    fun join(rawEndpoint: String, roomCode: String, host: Boolean) {
        runOnMain {
            if (!supportedHost) {
                notice = "当前 Apple Music 版本暂不支持一起听"
                notifyListeners()
                return@runOnMain
            }
            val parsed = try {
                parseEndpoint(rawEndpoint)
            } catch (_: IllegalArgumentException) {
                notice = "请先填写有效的房间服务地址（公网用 wss://，局域网可用 ws://私网IP:端口/group/ws）"
                notifyListeners()
                return@runOnMain
            }
            val cleanCode = roomCode.trim()
            if (!host && !cleanCode.matches(Regex("[0-9]{6}"))) {
                notice = "请输入 6 位数字房间码或粘贴邀请口令"
                notifyListeners()
                return@runOnMain
            }
            if (shouldRememberCustomEndpoint(parsed)) {
                saveEndpoint(parsed.toString())
            }
            leaveInternal(notify = true, status = "")
            endpoint = parsed
            action = if (host) "create" else "join"
            requestedCode = cleanCode
            networkStatus = "正在连接房间服务"
            notice = ""
            playback?.connect()
            connect()
            main.post(ticker)
            notifyListeners()
        }
    }

    fun preferredMode(): String {
        val stored = runCatching {
            runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(KEY_UI_MODE, null)
        }.getOrNull()
        if (stored == "quick") return "p2p"
        if (stored == "lan" || stored == "relay" || stored == "server" || stored == "p2p") return stored
        return if (savedEndpoint().isNotBlank()) "server" else "relay"
    }

    fun setPreferredMode(mode: String) {
        val clean = when (mode) {
            "lan", "server", "p2p" -> mode
            else -> "relay"
        }
        runCatching {
            runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putString(KEY_UI_MODE, clean)?.apply()
        }
    }

    internal fun shouldRememberCustomEndpoint(endpoint: URI): Boolean =
        "wss".equals(endpoint.scheme, ignoreCase = true)

    fun startDirectRoom() {
        runOnMain { beginDirectPairing(null) }
    }

    fun acceptDirectCode(raw: String) {
        runOnMain {
            if (action != null) return@runOnMain
            val input = DirectRoomCode.parse(raw)
            when {
                input == null -> {
                    notice = "请输入完整的 P2P 邀请或应答口令"
                    notifyListeners()
                }
                !input.isUdpV3() -> {
                    notice = "该口令来自旧版直连协议，请两端更新到同一版本后重新发起直连"
                    notifyListeners()
                }
                input.kind == "offer" -> beginDirectPairing(input)
                directHost && directSession == input.session && directCode.isNotEmpty() && !directAnswerApplied -> {
                    directAnswerApplied = true
                    directCode = ""
                    networkStatus = "正在尝试 P2P 打洞直连"
                    main.removeCallbacks(directTimeout)
                    main.postDelayed(directTimeout, 30_000L)
                    directPeer?.acceptAnswer(input.v3PayloadJson())
                    notifyListeners()
                }
                else -> {
                    notice = "口令与本次邀请不匹配，请重新复制或发起直连"
                    notifyListeners()
                }
            }
        }
    }

    private fun beginDirectPairing(offer: DirectRoomCode?) {
        val context = runtime ?: return
        if (!supportedHost || stopped) return
        leaveInternal(notify = true, status = "")
        setPreferredMode("p2p")
        val session = offer?.session ?: UUID.randomUUID().toString().replace("-", "")
        directSession = session
        directHost = offer == null
        directNatType = offer?.nat.orEmpty()
        networkStatus = "正在准备 P2P 配对口令"
        directPeer = DirectUdpPeer(context.application, session, offer, { type, value ->
            if (!stopped && directSession == session) handleDirectEvent(session, type, value)
        })
        PluginDiagnosticLog.record("ListenTogether P2P preparing role=${if (directHost) "host" else "guest"} transport=udp")
        main.postDelayed(directTimeout, DIRECT_PREPARE_TIMEOUT_MS)
        notifyListeners()
    }

    private fun handleDirectEvent(session: String, type: String, value: String) {
        when (type) {
            "ready" -> {
                directPageReady = true
                PluginDiagnosticLog.record("ListenTogether P2P UDP ready")
            }
            "gathered" -> {
                val info = runCatching { JSONObject(value) }.getOrNull() ?: return
                val nat = info.optString("nat", "unk")
                if (nat.isNotEmpty()) directNatType = nat
                PluginDiagnosticLog.record(
                    "ListenTogether P2P candidates host=${info.optInt("host")} srflx=${info.optInt("srflx")} nat=$nat bypassVpn=${info.optBoolean("bypassVpn")}",
                )
            }
            "description" -> {
                if (action != null || directAnswerApplied) return
                directCode = value
                main.removeCallbacks(directTimeout)
                main.postDelayed(directTimeout, DIRECT_PAIRING_TIMEOUT_MS)
                networkStatus = if (directHost) "请发送邀请口令，收到应答后提交" else "请把应答口令发回房主"
                notifyListeners()
            }
            "open" -> startPairedDirectRoom()
            "message" -> if (directHost) {
                forwardDirectGuestMessage(value)
            } else {
                socket?.let { receive(it, value) }
            }
            "closed" -> endDirectRoom("IPv6 直连已结束")
            "no-ipv6" -> endDirectRoom("当前网络未检测到公网 IPv6 地址（仅支持双端公网 IPv6 直连），请改用「免费中继」或「局域网」")
            "no-candidates" -> endDirectRoom("未找到可用于直连的公网 IPv6 地址，请改用「免费中继」或「局域网」")
            "failed" -> endDirectRoom("IPv6 直连未能打通（仅支持双端公网 IPv6 直连），请改用「免费中继」或「局域网」")
        }
    }

    private fun startPairedDirectRoom() {
        if (action != null) return
        val peer = directPeer ?: return
        val openDiag = peer.diagnosticSummary()
        if (openDiag.isNotEmpty()) PluginDiagnosticLog.record("ListenTogether P2P open $openDiag")
        main.removeCallbacks(directTimeout)
        directCode = ""
        networkStatus = "直连已建立，正在进入房间"
        if (directHost) {
            val server = try {
                LocalRoomServer(0, discoveryPort = 0, bindHost = "127.0.0.1").also { it.startAndWait() }
            } catch (_: Exception) {
                endDirectRoom("直连房间启动失败")
                return
            }
            localServer = server
            endpoint = URI.create("ws://127.0.0.1:${server.actualPort}/group/ws")
            action = "create"
            requestedCode = ""
            connect()
        } else {
            action = "join"
            requestedCode = null
            val connection = DirectConnection(peer)
            socket = connection
            connectTimeout = Runnable { if (socket === connection && !connected) drop(connection) }
                .also { main.postDelayed(it, 12_000L) }
            onRoomConnected(connection)
        }
        playback?.connect()
        main.post(ticker)
        notifyListeners()
    }

    private fun forwardDirectGuestMessage(raw: String) {
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (data.optString("type")) {
            "join" -> {
                if (directGateway != null || pendingDirectJoin != null) return
                pendingDirectJoin = JSONObject().put("type", "join").put("name", data.optString("name"))
                attachDirectGuest()
            }
            "state", "permission", "resume", "create" -> return
            else -> directGateway?.takeIf { it.isOpen }?.let { gateway ->
                runCatching { gateway.send(raw) }.onFailure { endDirectRoom("P2P 房间通信失败") }
            }
        }
    }

    private fun attachDirectGuest() {
        val join = pendingDirectJoin ?: return
        val roomCode = code ?: return
        val target = endpoint ?: return
        pendingDirectJoin = null
        val gateway = DirectGuestGateway(target, join.put("code", roomCode).toString())
        directGateway = gateway
        try {
            gateway.connect()
        } catch (_: RuntimeException) {
            endDirectRoom("P2P 成员进入房间失败")
        }
    }

    private fun endDirectRoom(status: String) {
        val diag = directPeer?.diagnosticSummary().orEmpty()
        val suffix = if (diag.isNotEmpty()) " ($diag)" else ""
        PluginDiagnosticLog.record("ListenTogether P2P ended: $status$suffix")
        leaveInternal(notify = false, status = status)
        notifyListeners()
    }

    fun joinServer(rawEndpoint: String, rawCode: String, host: Boolean) {
        runOnMain {
            if (!host) {
                val invite = parseInvite(rawCode)
                if (invite != null) {
                    setPreferredMode("server")
                    join(invite.endpoint.toString(), invite.code, host = false)
                    return@runOnMain
                }
            }
            val parsed = try {
                parseEndpoint(rawEndpoint)
            } catch (_: IllegalArgumentException) {
                notice = "请输入有效的服务器地址（wss://域名/路径）"
                notifyListeners()
                return@runOnMain
            }
            setPreferredMode("server")
            join(parsed.toString(), rawCode, host)
        }
    }

    fun joinLanByCode(rawCodeOrInvite: String) {
        runOnMain {
            if (!supportedHost) {
                notice = "当前 Apple Music 版本暂不支持一起听"
                notifyListeners()
                return@runOnMain
            }
            val invite = parseInvite(rawCodeOrInvite)
            if (invite != null) {
                join(invite.endpoint.toString(), invite.code, host = false)
                return@runOnMain
            }
            val directLan = LanRoomDiscovery.parseDirectLanInput(rawCodeOrInvite)
            if (directLan != null) {
                setPreferredMode("lan")
                join(directLan.first, directLan.second, host = false)
                return@runOnMain
            }
            val cleanCode = rawCodeOrInvite.trim()
            if (!cleanCode.matches(Regex("[0-9]{6}"))) {
                notice = "请输入 6 位数字配对码（或 房主IP#$cleanCode / 粘贴邀请口令）"
                notifyListeners()
                return@runOnMain
            }
            setPreferredMode("lan")
            leaveInternal(notify = true, status = "")
            val gen = ++lanDiscoverGeneration
            val appCtx = runtime?.application
            val preferredHost = lastLanHostIp()
            networkStatus = "正在局域网搜索房间 $cleanCode..."
            notice = ""
            notifyListeners()

            Thread({
                val found = LanRoomDiscovery.discover(
                    context = appCtx,
                    code = cleanCode,
                    preferredHostIp = preferredHost,
                )
                main.post {
                    if (stopped || gen != lanDiscoverGeneration || action != null) return@post
                    if (found != null) {
                        join("ws://${found.hostIp}:${found.port}/group/ws", found.code, host = false)
                    } else {
                        networkStatus = "未加入房间"
                        notice = "未在局域网发现房间 $cleanCode（若电脑使用 WSA 模拟器，请由手机建房再从电脑加入，或粘贴口令 / 输入 房主IP#$cleanCode 直连）"
                        notifyListeners()
                    }
                }
            }, "tcrrry-lan-discover").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun joinWithInvite(rawInvite: String): ParsedInvite? {
        val invite = parseInvite(rawInvite)
        if (invite == null) {
            runOnMain {
                notice = "未识别到有效的邀请口令"
                notifyListeners()
            }
            return null
        }
        join(invite.endpoint.toString(), invite.code, host = false)
        return invite
    }

    fun startLanRoom() {
        runOnMain {
            if (!supportedHost) {
                notice = "当前 Apple Music 版本暂不支持一起听"
                notifyListeners()
                return@runOnMain
            }
            val appCtx = runtime?.application
            val ips = LocalRoomServer.detectLanAddresses(appCtx)
            if (ips.isEmpty()) {
                notice = "未检测到可用局域网 IP，请先连接 Wi-Fi 或开启热点"
                notifyListeners()
                return@runOnMain
            }
            setPreferredMode("lan")
            leaveInternal(notify = true, status = "")
            val server = try {
                LocalRoomServer(LocalRoomServer.PREFERRED_PORT, appCtx).also { it.startAndWait() }
            } catch (_: Exception) {
                runCatching { LocalRoomServer(0, appCtx).also { it.startAndWait() } }.getOrElse { error ->
                    PluginDiagnosticLog.record("ListenTogether LAN server failed to start", error)
                    notice = "本机局域网房间启动失败"
                    notifyListeners()
                    return@runOnMain
                }
            }
            localServer = server
            val port = server.actualPort
            lanHost = true
            lanShareEndpoint = "ws://${ips.first()}:$port/group/ws"
            lanAlternateEndpoints = ips.drop(1).map { "ws://$it:$port/group/ws" }
            endpoint = URI.create("ws://127.0.0.1:$port/group/ws")
            action = "create"
            requestedCode = ""
            networkStatus = "正在启动局域网房间"
            notice = ""
            PluginDiagnosticLog.record("ListenTogether LAN server started on port $port")
            playback?.connect()
            connect()
            main.post(ticker)
            notifyListeners()
        }
    }

    fun startRelayRoom() {
        runOnMain {
            if (!supportedHost) {
                notice = "当前 Apple Music 版本暂不支持一起听"
                notifyListeners()
                return@runOnMain
            }
            setPreferredMode("relay")
            leaveInternal(notify = true, status = "")
            val server = try {
                LocalRoomServer(0, discoveryPort = 0, bindHost = "127.0.0.1").also { it.startAndWait() }
            } catch (error: Exception) {
                PluginDiagnosticLog.record("ListenTogether relay local server failed to start", error)
                notice = "本机免费中继房间启动失败"
                notifyListeners()
                return@runOnMain
            }
            localServer = server
            relayHost = true
            relayBrokerIndex = 0
            relayNodeName = "正在连接免费中继..."
            endpoint = URI.create("ws://127.0.0.1:${server.actualPort}/group/ws")
            action = "create"
            requestedCode = ""
            networkStatus = "正在创建免费中继房间..."
            notice = ""
            PluginDiagnosticLog.record("ListenTogether relay local room started on port ${server.actualPort}")
            playback?.connect()
            connect()
            main.post(ticker)
            notifyListeners()
        }
    }

    private fun attachRelayHostTransport(roomCode: String) {
        if (!relayHost || relayTransport != null || stopped) return
        val transport = FreeRelayTransport(
            roomCode = roomCode,
            isHost = true,
            clientId = "host0000",
            preferredBrokerIndex = 0,
        ) { event ->
            if (stopped || !relayHost || code != roomCode) return@FreeRelayTransport
            when (event) {
                is RelayEvent.Ready -> {
                    relayBrokerIndex = event.brokerIndex
                    relayNodeName = event.brokerLabel
                    PluginDiagnosticLog.record("ListenTogether relay host ready node=${event.brokerIndex}")
                    notifyListeners()
                }
                is RelayEvent.Reconnecting -> {
                    PluginDiagnosticLog.record("ListenTogether relay host reconnecting attempt=${event.attempt}")
                }
                is RelayEvent.Reconnected -> {
                    relayBrokerIndex = event.brokerIndex
                    relayNodeName = event.brokerLabel
                    PluginDiagnosticLog.record("ListenTogether relay host reconnected node=${event.brokerIndex}")
                    notifyListeners()
                }
                is RelayEvent.Message -> forwardRelayGuestMessage(event.senderId, event.text)
                is RelayEvent.Closed -> {
                    leaveInternal(notify = false, status = event.reason)
                    notifyListeners()
                }
                is RelayEvent.Failed -> {
                    leaveInternal(notify = false, status = event.reason)
                    notifyListeners()
                }
            }
        }
        relayTransport = transport
    }

    private fun forwardRelayGuestMessage(senderId: String, raw: String) {
        val roomCode = code ?: return
        val target = endpoint ?: return
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (data.optString("type")) {
            "join" -> {
                if (relayGateways.containsKey(senderId) || relayGateways.size >= MAX_RELAY_GUESTS) return
                val joinMsg = JSONObject()
                    .put("type", "join")
                    .put("code", roomCode)
                    .put("name", data.optString("name"))
                    .toString()
                val gateway = RelayGuestGateway(senderId, target, joinMsg)
                relayGateways[senderId] = gateway
                runCatching { gateway.connect() }.onFailure {
                    relayGateways.remove(senderId, gateway)
                    runCatching { gateway.close() }
                }
            }
            "resume" -> {
                val resumeToken = data.optString("token")
                if (resumeToken.isBlank() || resumeToken == this.token) return
                val oldGateway = relayGateways.remove(senderId)
                if (oldGateway == null && relayGateways.size >= MAX_RELAY_GUESTS) return
                val resumeMsg = JSONObject()
                    .put("type", "resume")
                    .put("token", resumeToken)
                    .put("name", data.optString("name"))
                    .toString()
                val gateway = RelayGuestGateway(senderId, target, resumeMsg)
                relayGateways[senderId] = gateway
                runCatching { oldGateway?.close() }
                runCatching { gateway.connect() }.onFailure {
                    relayGateways.remove(senderId, gateway)
                    runCatching { gateway.close() }
                }
            }
            "state", "permission", "create" -> return
            else -> {
                val gateway = relayGateways[senderId] ?: return
                if (gateway.isOpen) {
                    runCatching { gateway.send(raw) }
                }
            }
        }
    }

    fun joinRelayRoom(rawInput: String) {
        runOnMain {
            if (!supportedHost) {
                notice = "当前 Apple Music 版本暂不支持一起听"
                notifyListeners()
                return@runOnMain
            }
            val invite = parseInvite(rawInput)
            if (invite != null) {
                join(invite.endpoint.toString(), invite.code, host = false)
                return@runOnMain
            }
            val parsed = parseRelayInvite(rawInput)
            if (parsed == null) {
                notice = "请输入 6 位数字房间码（或粘贴中继邀请口令）"
                notifyListeners()
                return@runOnMain
            }
            setPreferredMode("relay")
            leaveInternal(notify = true, status = "")
            val guestId = UUID.randomUUID().toString().replace("-", "").take(8)
            relayHost = false
            relayBrokerIndex = parsed.brokerIndex
            relayNodeName = "正在连接免费中继..."
            action = "join"
            requestedCode = parsed.code
            networkStatus = "正在通过免费中继加入房间 ${parsed.code}..."
            notice = ""

            lateinit var transport: FreeRelayTransport
            transport = FreeRelayTransport(
                roomCode = parsed.code,
                isHost = false,
                clientId = guestId,
                preferredBrokerIndex = parsed.brokerIndex,
            ) { event ->
                if (stopped || relayTransport !== transport) return@FreeRelayTransport
                when (event) {
                    is RelayEvent.Ready -> {
                        relayBrokerIndex = event.brokerIndex
                        relayNodeName = event.brokerLabel
                        val connection = RelayConnection(transport)
                        socket = connection
                        cancelConnectTimeout()
                        connectTimeout = Runnable { if (socket === connection && !connected) drop(connection) }
                            .also { main.postDelayed(it, 12_000L) }
                        onRoomConnected(connection)
                        notifyListeners()
                    }
                    is RelayEvent.Reconnecting -> {
                        if (!connected) {
                            networkStatus = "免费中继连接中断，正在自动重连..."
                            notifyListeners()
                        }
                    }
                    is RelayEvent.Reconnected -> {
                        relayBrokerIndex = event.brokerIndex
                        relayNodeName = event.brokerLabel
                        val conn = socket
                        if (connected) {
                            ping(SystemClock.elapsedRealtime())
                        } else if (conn != null) {
                            cancelConnectTimeout()
                            connectTimeout = Runnable { if (socket === conn && !connected) drop(conn) }
                                .also { main.postDelayed(it, 12_000L) }
                            onRoomConnected(conn)
                        }
                        notifyListeners()
                    }
                    is RelayEvent.Message -> socket?.let { receive(it, event.text) }
                    is RelayEvent.Closed -> {
                        leaveInternal(notify = false, status = event.reason)
                        notifyListeners()
                    }
                    is RelayEvent.Failed -> {
                        leaveInternal(notify = false, status = event.reason)
                        notifyListeners()
                    }
                }
            }
            relayTransport = transport
            playback?.connect()
            main.post(ticker)
            notifyListeners()
        }
    }

    fun buildInviteLink(): String? {
        if (directPeer != null) return null
        val currentCode = code ?: return null
        if (relayHost || relayTransport != null) {
            return "$RELAY_INVITE_SCHEME$relayBrokerIndex#$currentCode"
        }
        val shareEndpoint = if (lanHost && lanShareEndpoint.isNotEmpty()) lanShareEndpoint else endpoint?.toString()
        if (shareEndpoint.isNullOrBlank()) return null
        return "$INVITE_SCHEME$shareEndpoint#$currentCode"
    }

    fun buildInviteShareText(): String? {
        val link = buildInviteLink() ?: return null
        return "一起来听歌：$link（复制整段，在「歌词设置 → 更多工具 → 一起听」点「粘贴口令直连」）"
    }

    fun leave(notify: Boolean = true, status: String = "已退出房间") {
        runOnMain {
            leaveInternal(notify, status)
            notifyListeners()
        }
    }

    fun toggleMembersControl() {
        runOnMain {
            if (isHost() && groupRoom && connected) {
                send(json("permission").put("shared", !membersCanControl))
            }
        }
    }

    fun sendControl(kind: String, song: String? = null, delta: Int = 0) {
        runOnMain {
            if (!canControl() || (kind == "local" && !isHost())) return@runOnMain
            notice = ""
            if (role == "guest") {
                guestControlHoldUntilMs = SystemClock.elapsedRealtime() + if (kind == "song") 4_000L else 2_500L
            }
            val message = json("control").put("command", kind)
            if (song != null) message.put("song", song)
            if (delta != 0) message.put("delta", delta)
            send(message)
            notifyListeners()
        }
    }

    fun sendSeek(positionMs: Long) {
        runOnMain { submitSeek(positionMs, native = false) }
    }

    private fun submitSeek(positionMs: Long, native: Boolean) {
        val current = state ?: return
        val song = current.song ?: return
        if (!canControl()) return
        notice = ""
        val now = SystemClock.elapsedRealtime()
        val position = positionMs.coerceIn(0L, current.duration.takeIf { it > 0L } ?: 86_400_000L)
        val request = PendingSeek(
            UUID.randomUUID().toString().replace("-", ""), song, position, current.seekRevision,
            now + 2_500L, native,
        )
        pendingSeek = request
        if (role == "guest") guestControlHoldUntilMs = request.until
        send(json("control").put("command", "seek").put("position", position).put("seekRequestId", request.id))
        notifyListeners()
    }

    fun retryCurrentTrack() {
        runOnMain {
            playback?.resetTrackLoad()
            notice = "正在重新加载当前歌曲"
            notifyListeners()
        }
    }

    fun clearNotice() {
        runOnMain {
            if (notice.isNotEmpty()) {
                notice = ""
                notifyListeners()
            }
        }
    }

    fun snapshot(): UiSnapshot {
        val current = state
        val stalled = playback?.isLoadStalled() == true && playerStatus.contains("超时")
        val pos = if (current != null && current.duration > 0L) {
            val now = SystemClock.elapsedRealtime()
            pendingSeek?.takeIf { !it.native && it.song == current.song && now < it.until }?.position
                ?: current.positionAt(now + offset)
        } else 0L
        return UiSnapshot(
            supported = supportedHost,
            inRoom = action != null,
            isHost = isHost(),
            connected = connected,
            groupRoom = groupRoom,
            membersCanControl = membersCanControl,
            canControl = canControl(),
            canSendQueue = canSendQueueNow(),
            syncPlaybackEnabled = syncPlaybackEnabled,
            autoAddIncomingQueue = autoAddIncomingQueue(),
            menuQueueMode = menuQueueMode(),
            applyingControl = applyingControl(),
            onlineCount = onlineCount,
            peerOnline = peerOnline,
            code = code,
            savedEndpoint = savedEndpoint(),
            lanHost = lanHost,
            directRoom = directPeer != null && action != null,
            directPairing = directPeer != null && action == null,
            directCode = directCode,
            directReply = directPeer != null && !directHost,
            lanShareEndpoint = lanShareEndpoint,
            lanAlternateEndpoints = lanAlternateEndpoints,
            networkStatus = networkStatus,
            playerStatus = playerStatus,
            notice = notice,
            songTitle = current?.title.orEmpty(),
            durationMs = current?.duration ?: 0L,
            positionMs = pos,
            playing = current?.playing == true,
            loadStalled = stalled,
            receivedQueues = receivedQueues.toList(),
            chatMessagesCount = chatMessages.size,
            unreadChatCount = unreadChatCount,
            customNickname = customNickname(),
            detectedAccountName = detectedAccountName(),
            effectiveNickname = effectiveNickname(),
            latestChatPreview = chatMessages.lastOrNull()?.let { "${it.senderName}：${it.text}" }.orEmpty(),
            relayRoom = (relayHost || relayTransport != null) && action != null,
            relayNodeName = relayNodeName,
            relayBrokerIndex = relayBrokerIndex,
        )
    }

    fun autoAddIncomingQueue(): Boolean = runCatching {
        runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getBoolean(KEY_AUTO_ADD_QUEUE, true)
    }.getOrNull() ?: true

    fun setAutoAddIncomingQueue(enabled: Boolean) {
        runCatching {
            runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putBoolean(KEY_AUTO_ADD_QUEUE, enabled)?.apply()
        }
        notifyListeners()
    }

    fun menuQueueMode(): String = runCatching {
        runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_MENU_QUEUE_MODE, "tail")
    }.getOrNull()?.takeIf { it == "next" } ?: "tail"

    fun setMenuQueueMode(mode: String) {
        val clean = if (mode == "next") "next" else "tail"
        runCatching {
            runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putString(KEY_MENU_QUEUE_MODE, clean)?.apply()
        }
        notifyListeners()
    }

    fun isSyncPlaybackEnabled(): Boolean = syncPlaybackEnabled

    // Read by audio-engine hooks, including while the room socket reconnects.
    internal fun shouldSuspendLocalMix(): Boolean = !stopped && suspendLocalMix

    fun setSyncPlaybackEnabled(enabled: Boolean) {
        runOnMain {
            if (syncPlaybackEnabled == enabled) return@runOnMain
            syncPlaybackEnabled = enabled
            suspendLocalMix = enabled && role == "guest"
            if (!enabled) {
                playback?.resetTrackLoad()
                playerStatus = "仅传歌模式（已关闭播放同步）"
            } else {
                sent = null
                missingSince = -1L
                nextSampleRequest = 0L
                playerStatus = ""
            }
            notifyListeners()
        }
    }

    fun canSendQueueNow(): Boolean =
        !stopped && supportedHost && action != null && connected && (isHost() || (membersCanControl && peerOnline))

    internal fun shouldEnqueueLocallyOnSend(): Boolean = syncPlaybackEnabled

    fun sendQueuePayload(kind: String, title: String, songs: List<String>, mode: String, skippedCount: Int = 0) {
        runOnMain {
            if (!canSendQueueNow()) {
                val msg = if (!connected || action == null) "当前未连接到一起听房间" else "房主未开放成员控制与传歌权限"
                notice = msg
                showToast(msg, Toast.LENGTH_SHORT)
                notifyListeners()
                return@runOnMain
            }
            val valid = songs.filter { RoomState.isSong(it) }.take(ListenTogetherTrackResolver.MAX_SHARED_TRACKS)
            if (valid.isEmpty()) {
                notice = "未找到可发送的有效 Apple Music 曲目"
                showToast(notice, Toast.LENGTH_SHORT)
                notifyListeners()
                return@runOnMain
            }
            val cleanMode = if (mode == "next") "next" else "tail"
            val cleanKind = if (kind in setOf("song", "album", "playlist")) kind else "song"
            val cleanTitle = title.trim().ifBlank { valid.first() }.take(120)
            send(
                json("queue")
                    .put("kind", cleanKind)
                    .put("mode", cleanMode)
                    .put("title", cleanTitle)
                    .put("songs", JSONArray(valid)),
            )
            val syncLocal = shouldEnqueueLocallyOnSend()
            if (syncLocal) {
                val playNext = cleanMode == "next"
                playback?.enqueueTracks(valid, playNext) { ok, err ->
                    if (!ok) {
                        notice = "已发送至房间，但本机待播写入失败：${err.ifBlank { "未知原因" }}"
                        showToast(notice, Toast.LENGTH_LONG)
                        notifyListeners()
                    }
                }
            }
            val skipNote = if (skippedCount > 0) "（已跳过 $skippedCount 首本地或受限曲目）" else ""
            notice = if (syncLocal) {
                "正在同步加入本机并发送《$cleanTitle》（${valid.size} 首）$skipNote"
            } else {
                "正在发送《$cleanTitle》（${valid.size} 首）$skipNote"
            }
            showToast(notice, Toast.LENGTH_SHORT)
            notifyListeners()
        }
    }

    fun sendFromActionSheetTarget(rawTarget: Any, reader: LibraryPlaylistReader?, executor: ExecutorService?) {
        if (!canSendQueueNow()) {
            showToast("当前未连接到可传歌的一起听房间", Toast.LENGTH_SHORT)
            return
        }
        val mode = menuQueueMode()
        val task = Runnable {
            val resolved = runCatching {
                ListenTogetherTrackResolver.resolveActionSheetTarget(rawTarget, reader)
            }.getOrNull()
            if (resolved == null || resolved.songs.isEmpty()) {
                runOnMain {
                    showToast("未能识别可发送的 Apple Music 曲目（请确认已入库或有曲库 ID）", Toast.LENGTH_LONG)
                }
            } else {
                sendQueuePayload(resolved.kind, resolved.title, resolved.songs, mode, resolved.skippedCount)
            }
        }
        showToast("正在解析待发送曲目...", Toast.LENGTH_SHORT)
        if (executor != null) executor.execute(task) else Thread(task, "tcrrry-resolve-queue").start()
    }

    fun sendFromLinkOrId(
        rawInput: String,
        mode: String,
        reader: LibraryPlaylistReader?,
        executor: ExecutorService?,
    ) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            showToast("请粘贴 Apple Music 单曲、专辑或歌单链接", Toast.LENGTH_SHORT)
            return
        }
        val parsed = ListenTogetherTrackResolver.parseLink(trimmed)
        if (parsed == null) {
            showToast("未识别到有效的 Apple Music 单曲、专辑或歌单链接", Toast.LENGTH_SHORT)
            return
        }
        if (parsed is ListenTogetherTrackResolver.ParsedLink.Song) {
            sendQueuePayload("song", parsed.id, listOf(parsed.id), mode)
            return
        }
        showToast("正在读取列表曲目...", Toast.LENGTH_SHORT)
        val task = Runnable {
            val resolved = runCatching {
                ListenTogetherTrackResolver.resolveLink(trimmed, reader)
            }.getOrNull()
            if (resolved == null || resolved.songs.isEmpty()) {
                runOnMain {
                    showToast("未能读取到该专辑或歌单的可播曲目", Toast.LENGTH_LONG)
                }
            } else {
                sendQueuePayload(resolved.kind, resolved.title, resolved.songs, mode, resolved.skippedCount)
            }
        }
        if (executor != null) executor.execute(task) else Thread(task, "tcrrry-resolve-link").start()
    }

    fun sendLibraryPlaylist(
        persistentId: Long,
        title: String,
        mode: String,
        reader: LibraryPlaylistReader?,
        executor: ExecutorService?,
    ) {
        if (reader == null) {
            showToast("当前资料库读取器不可用", Toast.LENGTH_SHORT)
            return
        }
        showToast("正在读取歌单《$title》...", Toast.LENGTH_SHORT)
        val task = Runnable {
            val resolved = runCatching {
                val bundle = reader.readPlaylistForExport(persistentId, "", "", title) ?: return@runCatching null
                ListenTogetherTrackResolver.fromTracks("playlist", bundle.summary.title, bundle.tracks)
            }.getOrNull()
            if (resolved == null || resolved.songs.isEmpty()) {
                runOnMain {
                    showToast("未能在歌单《$title》中找到可发送的 Apple Music 曲目", Toast.LENGTH_LONG)
                }
            } else {
                sendQueuePayload("playlist", resolved.title, resolved.songs, mode, resolved.skippedCount)
            }
        }
        if (executor != null) executor.execute(task) else Thread(task, "tcrrry-send-playlist").start()
    }

    fun applyReceivedQueue(entryId: Long, playNext: Boolean) {
        runOnMain {
            val index = receivedQueues.indexOfFirst { it.id == entryId }
            if (index < 0) return@runOnMain
            val entry = receivedQueues[index]
            val hostBridge = playback
            if (hostBridge == null) {
                showToast("播放控制器不可用", Toast.LENGTH_SHORT)
                return@runOnMain
            }
            hostBridge.enqueueTracks(entry.songs, playNext) { ok, errMsg ->
                val modeLabel = if (playNext) "下一首插播" else "加到队尾"
                val statusText = if (ok) "已$modeLabel（${entry.songs.size} 首）" else "加入失败：$errMsg"
                val curIdx = receivedQueues.indexOfFirst { it.id == entryId }
                if (curIdx >= 0) {
                    receivedQueues[curIdx] = receivedQueues[curIdx].copy(appliedStatus = statusText)
                }
                notice = if (ok) "已将《${entry.title}》$modeLabel" else statusText
                showToast(notice, Toast.LENGTH_SHORT)
                notifyListeners()
            }
        }
    }

    private fun showToast(message: String, duration: Int) {
        val app = runtime?.application ?: return
        runOnMain {
            runCatching { Toast.makeText(app, message, duration).show() }
        }
    }

    fun menuSummary(): String {
        if (!supportedHost) return "需 Apple Music 7.0.3（1626）、7.1.0-beta（1629、1631）或 7.1.0（1635）"
        val currentCode = code
        return when {
            action != null && currentCode != null -> buildString {
                append(
                    when {
                        relayHost -> "中继房主"
                        lanHost -> "局域网房主"
                        isHost() -> "房主"
                        else -> "跟听"
                    },
                )
                append(" · 房间 ").append(currentCode)
                if (groupRoom && onlineCount > 0) append(" · 在线 ").append(onlineCount).append(" 人")
            }
            action != null -> networkStatus.ifBlank { "正在连接房间" }
            else -> "未加入房间 · 点击创建或加入"
        }
    }

    private fun connect() {
        if (stopped || action == null || socket != null) return
        val target = endpoint ?: return
        calibrated = false
        bestRtt = Long.MAX_VALUE
        cancelConnectTimeout()
        val opening = RoomSocket(target)
        val host = target.host.orEmpty()
        usedLanBypassSocketFactory = false
        if (directPeer == null && "ws".equals(target.scheme, ignoreCase = true) && !retriedWithoutLanBypass) {
            val bypassed = LanBypassNetwork.socketFactoryForLan(runtime?.application, host)
            if (bypassed != null) {
                runCatching {
                    opening.setSocketFactory(bypassed)
                    usedLanBypassSocketFactory = true
                }
            }
        }
        socket = opening
        opening.connectionLostTimeout = 30
        opening.connect()
        val timeout = Runnable {
            if (socket === opening && !connected) drop(opening)
        }
        connectTimeout = timeout
        main.postDelayed(timeout, 12_000L)
    }

    private fun cancelConnectTimeout() {
        connectTimeout?.let { main.removeCallbacks(it) }
        connectTimeout = null
    }

    private fun drop(source: RoomConnection?) {
        if (source == null || socket !== source || stopped) return
        if (directPeer != null) {
            endDirectRoom("IPv6 直连已断开，请重新交换口令")
            return
        }
        if (relayHost || relayTransport != null) {
            if (!relayHost && token != null && relayTransport != null) {
                cancelConnectTimeout()
                connected = false
                networkStatus = "免费中继连接中断，正在自动重连..."
                relayTransport?.triggerReconnectNow()
                notifyListeners()
                return
            }
            val status = if (token == null && !relayHost) {
                "未找到中继房间 ${requestedCode.orEmpty()}，请确认房主已创建且房间码一致"
            } else {
                "免费中继连接已断开，请重新加入"
            }
            leaveInternal(notify = false, status = status)
            notifyListeners()
            return
        }
        cancelConnectTimeout()
        socket = null
        connected = false
        runCatching { source.close() }
        if (token == null) {
            if (usedLanBypassSocketFactory && !retriedWithoutLanBypass && action != null) {
                retriedWithoutLanBypass = true
                usedLanBypassSocketFactory = false
                PluginDiagnosticLog.record("ListenTogether LAN bypass socket failed; retrying via default route")
                connect()
                return
            }
            leaveInternal(notify = false, status = "房间服务连接失败，请检查地址和网络")
            notifyListeners()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (reconnectStarted == 0L) reconnectStarted = now
        if (now - reconnectStarted > SESSION_RESTORE_LIMIT_MS) {
            leaveInternal(notify = false, status = "重连超时，请重新加入")
            notifyListeners()
            return
        }
        networkStatus = "连接中断，正在重连"
        val delay = min(10_000L, 1000L shl min(reconnectCount++, 4))
        main.postDelayed(reconnect, delay)
        notifyListeners()
    }

    private fun receive(source: RoomConnection, message: String) {
        if (socket !== source || stopped) return
        try {
            processServerMessage(JSONObject(message), fromLiveSocket = true)
        } catch (failure: Exception) {
            PluginDiagnosticLog.record("ListenTogether invalid server payload", failure)
            leaveInternal(notify = false, status = "房间服务返回了无效数据")
            notifyListeners()
        }
    }

    internal fun processServerMessageForTest(data: JSONObject) {
        processServerMessage(data, fromLiveSocket = false)
    }

    private fun processServerMessage(data: JSONObject, fromLiveSocket: Boolean) {
        when (data.getString("type")) {
            "welcome" -> {
                cancelConnectTimeout()
                connected = true
                reconnectStarted = 0L
                reconnectCount = 0
                token = data.getString("token")
                role = data.getString("role")
                suspendLocalMix = syncPlaybackEnabled && role == "guest"
                selfMemberId = data.optString("selfId")
                runtime?.log("ListenTogether connected as $role", null)
                PluginDiagnosticLog.record("ListenTogether connected as $role")
                code = data.getString("code")
                if (directHost) attachDirectGuest()
                if (relayHost) attachRelayHostTransport(code!!)
                groupRoom = data.has("epoch")
                if (groupRoom) readRoomInfo(data)
                else peerOnline = data.optBoolean(if (isHost()) "guestOnline" else "hostOnline")
                readState(data.optJSONObject("state"))
                loadChatHistory(data.optJSONArray("chatHistory"))
                saveLastLanHostIfApplicable()
                lastPong = SystemClock.elapsedRealtime()
                saveResume(lastPong)
                sent = null
                playback?.resetTrackLoad()
                if (fromLiveSocket) ping(lastPong)
                refreshStatus()
                notifyListeners()
            }
            "room" -> if (groupRoom) {
                readRoomInfo(data)
                refreshStatus()
                notifyListeners()
            }
            "state" -> {
                readState(data)
                notifyListeners()
            }
            "notice" -> {
                notice = data.optString("message")
                notifyListeners()
            }
            "queue" -> handleIncomingQueue(data)
            "chat" -> handleIncomingChat(data)
            "profileAck" -> notifyListeners()
            "queueAck" -> {
                val title = data.optString("title")
                val count = data.optInt("count")
                val delivered = data.optInt("delivered")
                val modeLabel = if (data.optString("mode") == "next") "下一首插播" else "加到队尾"
                notice = if (shouldEnqueueLocallyOnSend()) {
                    if (delivered > 0) {
                        "已同步加入本机并发送《$title》（$count 首 · $modeLabel）给 $delivered 位成员"
                    } else {
                        "已加入本机待播《$title》（$count 首 · $modeLabel），当前暂无其他在线成员"
                    }
                } else {
                    if (delivered > 0) {
                        "已发送《$title》（$count 首 · $modeLabel）给 $delivered 位成员（仅传歌模式）"
                    } else {
                        "已发出《$title》（$count 首 · $modeLabel），当前暂无其他在线成员"
                    }
                }
                showToast(notice, Toast.LENGTH_SHORT)
                notifyListeners()
            }
            "peer" -> {
                peerOnline = data.getBoolean("online")
                if (isHost() && peerOnline) sent = null
                refreshStatus()
                notifyListeners()
            }
            "pong" -> calibrate(data)
            "ended", "error" -> {
                val reason = data.optString("message", "房间已结束")
                runtime?.log("ListenTogether server ended: $reason", null)
                PluginDiagnosticLog.record("ListenTogether server ${data.getString("type")}: $reason")
                leaveInternal(notify = false, status = reason)
                notifyListeners()
            }
        }
    }

    private fun lastLanHostIp(): String = runCatching {
        runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_LAST_LAN_HOST_IP, "")
    }.getOrNull()?.takeIf { LocalRoomServer.isPrivateLanHost(it) && !it.startsWith("127.") }.orEmpty()

    private fun saveLastLanHostIfApplicable() {
        val current = endpoint ?: return
        if (!"ws".equals(current.scheme, ignoreCase = true)) return
        val host = current.host.orEmpty()
        if (!LocalRoomServer.isPrivateLanHost(host) || host.startsWith("127.")) return
        runCatching {
            runtime?.application?.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putString(KEY_LAST_LAN_HOST_IP, host)?.apply()
        }
    }

    private fun readState(data: JSONObject?) {
        if (data == null || (isHost() && !groupRoom)) return
        val latest = RoomState(data)
        val previous = state
        if (previous == null || latest.revision > previous.revision) {
            val pending = pendingSeek
            if (pending != null && pending.acknowledgedBy(latest) && SystemClock.elapsedRealtime() < pending.until) {
                if (pending.native) nativeAcknowledgedSeekRevision = latest.seekRevision
                pendingSeek = null
            } else if (pending != null && pending.song != latest.song) {
                pendingSeek = null
            }
            if (latest.epoch != epoch || (latest.controlled && (previous == null || !previous.controlled))) {
                sent = null
                if (pendingSeek == null && pendingNativeSeekMs == null) guestControlHoldUntilMs = 0L
            }
            if (previous != null && (latest.song != previous.song || latest.seekRevision != previous.seekRevision)) {
                playback?.resetTrackLoad()
            }
            state = latest
            epoch = latest.epoch
        }
    }

    private fun readRoomInfo(data: JSONObject) {
        membersCanControl = data.optBoolean("shared")
        onlineCount = data.optInt("online")
        peerOnline = data.optBoolean("hostOnline")
        epoch = max(epoch, data.optLong("epoch"))
    }

    private fun canControl(): Boolean =
        groupRoom && connected && (isHost() || (membersCanControl && peerOnline))

    internal fun canGuestNativeControl(): Boolean =
        role == "guest" && syncPlaybackEnabled && canControl() && calibrated && state != null

    private fun applyingControl(): Boolean {
        val current = state
        return isHost() && groupRoom && current != null && current.controlled && current.epoch != hostAppliedEpoch
    }

    private fun calibrate(data: JSONObject) {
        val now = SystemClock.elapsedRealtime()
        val sentAt = data.getLong("t")
        val rtt = now - sentAt
        if (sentAt != lastPing || rtt < 0L || rtt > 10_000L) return
        lastPong = now
        if (now - lastResumeSave >= 20_000L) saveResume(now)
        if (!calibrated || rtt <= bestRtt + 15L || now - calibratedAt >= 90_000L) {
            offset = data.getLong("now") - (sentAt + rtt / 2L)
            bestRtt = rtt
            calibratedAt = now
            calibrated = true
        }
    }

    private fun saveResume(now: Long) {
        if (lanHost || directPeer != null || relayHost || relayTransport != null) return
        val resume = resumeFile ?: return
        val activeEndpoint = endpoint ?: return
        val activeToken = token ?: return
        lastResumeSave = now
        var output: FileOutputStream? = null
        try {
            resume.baseFile.parentFile?.mkdirs()
            val saved = JSONObject()
                .put("endpoint", activeEndpoint.toString())
                .put("token", activeToken)
                .put("savedAt", System.currentTimeMillis())
            output = resume.startWrite()
            output.write(saved.toString().toByteArray(StandardCharsets.UTF_8))
            resume.finishWrite(output)
        } catch (_: Exception) {
            if (output != null) resume.failWrite(output)
        }
    }

    private fun ping(now: Long) {
        lastPing = now
        send(json("ping").put("t", now))
    }

    private fun isHost(): Boolean = role == "host"

    private fun refreshStatus() {
        networkStatus = if (groupRoom) {
            buildString {
                append("在线 ").append(onlineCount).append(" 人 · ")
                append(if (membersCanControl) "成员可控制" else "仅房主控制")
                if (!peerOnline) append(" · 房主离线")
            }
        } else {
            if (isHost()) {
                if (peerOnline) "朋友已加入" else "等待朋友连接"
            } else {
                if (peerOnline) "已加入跟听" else "房主已离线，等待重连"
            }
        }
    }

    private fun tick() {
        if (action == null || stopped) return
        val now = SystemClock.elapsedRealtime()
        if (connected && now - lastPong > 22_000L) {
            drop(socket)
        } else if (connected && now - lastPing >= if (calibrated) 6_000L else 1_500L) {
            ping(now)
        }
        if (action == null) return
        if (!syncPlaybackEnabled) {
            missingSince = -1L
            playerStatus = "仅传歌模式（已关闭播放同步）"
            main.postDelayed(ticker, 400L)
            return
        }
        val follow = role == "guest" || applyingControl()
        val syncReady = connected && calibrated && (isHost() || peerOnline)
        if (syncReady) missingSince = -1L else if (missingSince < 0L) missingSince = now
        val pauseForOffline = role == "guest" && !syncReady && FollowTiming.pauseForOffline(missingSince, now)
        if (!syncReady && follow && state != null && !pauseForOffline) {
            playerStatus = "连接暂时中断，保持当前播放"
        }
        val bridge = playback
        bridge?.allowNativeGuestControl = canGuestNativeControl()
        val guestHoldingControl = role == "guest" && now < guestControlHoldUntilMs
        val effectiveFollow = (role == "guest" && !guestHoldingControl) || applyingControl()
        if (bridge != null && (!samplePending || now >= nextSampleRequest)) {
            samplePending = true
            nextSampleRequest = now + 3_000L
            val target = state
            val requestedEpoch = epoch
            bridge.update(target, offset, effectiveFollow, syncReady, pauseForOffline, nativeAcknowledgedSeekRevision) { sample, status ->
                samplePending = false
                if (requestedEpoch != epoch) return@update
                if (isHost() && connected && calibrated && sample != null) {
                    if (applyingControl()) {
                        if (applied(sample, target)) {
                            hostAppliedEpoch = requestedEpoch
                            publish(sample)
                        } else {
                            playerStatus = status
                        }
                    } else if (!effectiveFollow) {
                        publish(sample)
                    }
                } else if (syncReady || pauseForOffline) {
                    playerStatus = status
                }
            }
        }
        main.postDelayed(ticker, 400L)
    }

    internal fun isControlAppliedForTest(
        sample: ListenTogetherPlaybackHost.Sample,
        target: RoomState?,
        clockOffsetMs: Long = 0L,
    ): Boolean = applied(sample, target, clockOffsetMs)

    private fun applied(
        sample: ListenTogetherPlaybackHost.Sample,
        target: RoomState?,
        clockOffsetMs: Long = offset,
    ): Boolean {
        if (target == null || sample.song != target.song || !sample.ready || sample.playing != target.playing) {
            return false
        }
        if (target.command == "song" && target.position == 0L && target.duration == 0L) {
            return true
        }
        val tolerance = if (target.preciseControl) 1_250L else FollowTiming.DRIFT_TOLERANCE_MS
        return abs(sample.position - target.positionAt(sample.elapsed + clockOffsetMs)) <= tolerance
    }

    private fun publish(sample: ListenTogetherPlaybackHost.Sample) {
        playerStatus = if (sample.song == null) {
            "等待播放可同步的 Apple Music 曲库歌曲"
        } else {
            (if (sample.playing) "正在共享 · " else "已暂停 · ") + sample.title
        }
        val previous = sent
        val explicitSeek = previous != null && sample.song != null && sample.song == previous.song &&
            previous.seekSerial != sample.seekSerial
        if (!explicitSeek && previous != null && sample.elapsed - previous.elapsed < 3_000L &&
            previous.song == sample.song && previous.playing == sample.playing &&
            abs(previous.rate - sample.rate) < 0.02 &&
            abs(
                RoomState.project(
                    previous.position, previous.duration, previous.elapsed,
                    sample.elapsed, previous.playing, previous.rate,
                ) - sample.position,
            ) < 400L
        ) {
            return
        }
        sent = sample
        send(
            json("state")
                .put("epoch", epoch)
                .put("seek", explicitSeek)
                .put("song", sample.song ?: JSONObject.NULL)
                .put("title", sample.title)
                .put("position", min(86_400_000L, sample.position))
                .put("duration", min(86_400_000L, sample.duration))
                .put("playing", sample.playing)
                .put("rate", sample.rate)
                .put("at", sample.elapsed + offset),
        )
    }

    private fun send(message: Message) {
        val active = socket ?: return
        if (!active.isReady()) return
        try {
            active.send(message.value.toString())
        } catch (_: RuntimeException) {
            drop(active)
        }
    }

    private fun leaveInternal(notify: Boolean, status: String) {
        lanDiscoverGeneration++
        usedLanBypassSocketFactory = false
        retriedWithoutLanBypass = false
        main.removeCallbacks(ticker)
        main.removeCallbacks(reconnect)
        cancelConnectTimeout()
        val old = socket
        socket = null
        if (old != null) {
            if (notify && old.isReady()) {
                runCatching { old.send(json("leave").value.toString()) }
            }
            runCatching { old.close() }
        }
        main.removeCallbacks(directTimeout)
        directSession = null
        directHost = false
        directCode = ""
        directAnswerApplied = false
        directNatType = ""
        directPageReady = false
        pendingDirectJoin = null
        val gateway = directGateway
        directGateway = null
        runCatching { gateway?.close() }
        val peer = directPeer
        directPeer = null
        runCatching { peer?.close() }
        val rGateways = relayGateways.values.toList()
        relayGateways.clear()
        rGateways.forEach { runCatching { it.close() } }
        val rTransport = relayTransport
        relayTransport = null
        runCatching { rTransport?.close() }
        relayHost = false
        relayBrokerIndex = 0
        relayNodeName = ""
        main.removeCallbacks(flushNativeSeek)
        pendingNativeSeekMs = null
        pendingSeek = null
        nativeAcknowledgedSeekRevision = null
        guestControlHoldUntilMs = 0L
        playback?.allowNativeGuestControl = false
        playback?.disconnect()
        playback?.resetTrackLoad()
        localServer?.stopCleanly()
        localServer = null
        lanHost = false
        lanShareEndpoint = ""
        lanAlternateEndpoints = emptyList()
        action = null
        requestedCode = null
        token = null
        role = null
        suspendLocalMix = false
        code = null
        selfMemberId = ""
        unreadChatCount = 0
        chatDialogVisible = false
        chatMessages.clear()
        runCatching { resumeFile?.delete() }
        connected = false
        calibrated = false
        peerOnline = false
        samplePending = false
        reconnectStarted = 0L
        reconnectCount = 0
        epoch = 0L
        hostAppliedEpoch = 0L
        missingSince = -1L
        groupRoom = false
        membersCanControl = false
        onlineCount = 0
        notice = ""
        state = null
        sent = null
        receivedQueues.clear()
        networkStatus = status
        playerStatus = ""
    }

    private fun handleIncomingQueue(data: JSONObject) {
        val rawSongs = data.optJSONArray("songs") ?: return
        val songs = ArrayList<String>(rawSongs.length())
        for (i in 0 until rawSongs.length()) {
            val id = rawSongs.optString(i)
            if (RoomState.isSong(id)) songs += id
        }
        if (songs.isEmpty()) return
        val id = data.optLong("id", SystemClock.elapsedRealtime())
        val kind = data.optString("kind", "song")
        val mode = if (data.optString("mode") == "next") "next" else "tail"
        val title = data.optString("title").ifBlank { songs.first() }
        val fromRole = data.optString("fromRole", "host")
        val senderLabel = if (fromRole == "host") "房主" else "房间成员"
        val modeLabel = if (mode == "next") "下一首插播" else "加到队尾"
        val autoAdd = autoAddIncomingQueue()

        val entry = QueueShareEntry(
            id = id,
            kind = kind,
            mode = mode,
            title = title,
            songs = songs,
            fromRole = fromRole,
            atMs = System.currentTimeMillis(),
            appliedStatus = if (autoAdd) "正在加入待播（${songs.size} 首）..." else "待手动加入（${songs.size} 首）",
        )
        receivedQueues.removeAll { it.id == id }
        receivedQueues.add(0, entry)
        while (receivedQueues.size > MAX_RECEIVED_QUEUES) {
            receivedQueues.removeAt(receivedQueues.lastIndex)
        }

        val hostBridge = playback
        if (autoAdd && hostBridge != null) {
            hostBridge.enqueueTracks(songs, playNext = (mode == "next")) { ok, errMsg ->
                val finalStatus = if (ok) "已自动$modeLabel（${songs.size} 首）" else "加入失败：$errMsg"
                val idx = receivedQueues.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    receivedQueues[idx] = receivedQueues[idx].copy(appliedStatus = finalStatus)
                }
                val toastText = if (ok) {
                    "收到${senderLabel}分享的《$title》（${songs.size} 首），已$modeLabel"
                } else {
                    "收到《$title》但$finalStatus"
                }
                notice = toastText
                showToast(toastText, Toast.LENGTH_LONG)
                notifyListeners()
            }
        } else {
            val toastText = "收到${senderLabel}分享的《$title》（${songs.size} 首），可在一起听页加入待播"
            notice = toastText
            showToast(toastText, Toast.LENGTH_LONG)
            notifyListeners()
        }
    }

    private fun parseChatEntry(data: JSONObject): ChatMessage? {
        val text = LocalRoomServer.sanitizeChatText(data.optString("text"))
        if (text.isEmpty()) return null
        val id = data.optLong("id", SystemClock.elapsedRealtime())
        val senderId = data.optString("senderId")
        val fromRole = data.optString("fromRole", "guest")
        val rawName = LocalRoomServer.sanitizeName(data.optString("name"))
        val senderName = rawName.ifEmpty { if (fromRole == "host") "房主" else "成员" }
        val atMs = data.optLong("at", System.currentTimeMillis())
        val fromSelf = senderId.isNotEmpty() && senderId == selfMemberId
        return ChatMessage(
            id = id,
            senderId = senderId,
            fromRole = fromRole,
            senderName = senderName,
            text = text,
            atMs = atMs,
            fromSelf = fromSelf,
        )
    }

    private fun loadChatHistory(array: JSONArray?) {
        if (array == null) return
        chatMessages.clear()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val parsed = parseChatEntry(item) ?: continue
            if (chatMessages.none { it.id == parsed.id }) {
                chatMessages += parsed
            }
        }
        while (chatMessages.size > MAX_CHAT_MESSAGES) {
            chatMessages.removeAt(0)
        }
        unreadChatCount = 0
    }

    private fun handleIncomingChat(data: JSONObject) {
        val msg = parseChatEntry(data) ?: return
        if (chatMessages.any { it.id == msg.id }) return
        chatMessages += msg
        while (chatMessages.size > MAX_CHAT_MESSAGES) {
            chatMessages.removeAt(0)
        }
        if (!msg.fromSelf && !chatDialogVisible) {
            unreadChatCount++
        }
        notifyListeners()
        chatListeners.forEach { listener -> runCatching { listener.onChatMessage(msg) } }
    }

    private interface RoomConnection {
        fun isReady(): Boolean
        fun send(text: String)
        fun close()
    }

    private class DirectConnection(private val peer: DirectTransport) : RoomConnection {
        override fun isReady(): Boolean = peer.isReady()
        override fun send(text: String) = peer.send(text)
        override fun close() = peer.close()
    }

    private class RelayConnection(private val transport: FreeRelayTransport) : RoomConnection {
        override fun isReady(): Boolean = transport.isReady()
        override fun send(text: String) = transport.sendToHost(text)
        override fun close() = transport.close()
    }

    private class RelayGuestGateway(
        private val guestId: String,
        uri: URI,
        private val join: String,
    ) : WebSocketClient(uri, Draft_6455(), emptyMap(), 8_000) {

        init {
            connectionLostTimeout = 30
        }

        override fun onOpen(handshake: ServerHandshake) {
            main.post {
                if (relayGateways[guestId] === this && isOpen) send(join)
            }
        }

        override fun onMessage(text: String) {
            main.post {
                if (relayGateways[guestId] === this) {
                    relayTransport?.sendToGuest(guestId, text)
                }
            }
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            main.post {
                if (relayGateways[guestId] === this) {
                    relayGateways.remove(guestId)
                }
            }
        }

        override fun onError(error: Exception) {
            main.post {
                if (relayGateways[guestId] === this) {
                    relayGateways.remove(guestId)
                }
            }
        }
    }

    private fun onRoomConnected(connection: RoomConnection) {
        if (socket !== connection || stopped) return
        val activeToken = token
        val nickname = effectiveNickname()
        val msg = if (activeToken != null) {
            json("resume").put("token", activeToken).put("name", nickname)
        } else {
            json(action ?: return).also {
                if (action == "join") it.put("code", requestedCode)
                it.put("name", nickname)
            }
        }
        send(msg)
    }

    private class DirectGuestGateway(uri: URI, private val join: String) :
        WebSocketClient(uri, Draft_6455(), emptyMap(), 8_000) {

        override fun onOpen(handshake: ServerHandshake) {
            main.post {
                if (directGateway === this && isOpen) send(join)
            }
        }

        override fun onMessage(text: String) {
            main.post { if (directGateway === this) directPeer?.send(text) }
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            main.post { if (directGateway === this) endDirectRoom("成员已离开 P2P 房间") }
        }

        override fun onError(error: Exception) {
            main.post { if (directGateway === this) endDirectRoom("P2P 房间通信失败") }
        }
    }

    private class RoomSocket(uri: URI) :
        WebSocketClient(uri, Draft_6455(), emptyMap(), 8_000), RoomConnection {

        override fun isReady(): Boolean = isOpen

        override fun onOpen(handshake: ServerHandshake) {
            main.post { onRoomConnected(this) }
        }

        override fun onMessage(text: String) {
            main.post { receive(this, text) }
        }

        override fun onClose(closeCode: Int, reason: String?, remote: Boolean) {
            main.post {
                if (ListenTogetherManager.socket === this) {
                    runtime?.log("ListenTogether socket closed ($closeCode)", null)
                    PluginDiagnosticLog.record("ListenTogether socket closed ($closeCode)")
                }
                drop(this)
            }
        }

        override fun onError(error: Exception) {
            PluginDiagnosticLog.record("ListenTogether socket error: ${error.javaClass.simpleName}", null)
        }
    }

    private fun json(type: String): Message = Message().put("type", type)

    private class Message {
        val value = JSONObject()
        fun put(key: String, item: Any?): Message {
            try {
                value.put(key, item)
            } catch (impossible: JSONException) {
                throw IllegalStateException(impossible)
            }
            return this
        }
    }

    internal fun parseEndpoint(raw: String): URI {
        val trimmed = raw.trim()
        val parsed = URI.create(trimmed)
        val scheme = parsed.scheme
        val host = parsed.host
        val path = parsed.path
        val schemeOk = when {
            "wss".equals(scheme, ignoreCase = true) -> true
            "ws".equals(scheme, ignoreCase = true) -> host != null && LocalRoomServer.isPrivateLanHost(host)
            else -> false
        }
        if (!schemeOk ||
            host.isNullOrBlank() ||
            parsed.userInfo != null ||
            parsed.fragment != null ||
            parsed.query != null ||
            path.isNullOrEmpty() ||
            path == "/" ||
            !PATH_PATTERN.matches(path)
        ) {
            throw IllegalArgumentException("Invalid ListenTogether WebSocket endpoint")
        }
        return parsed
    }

    internal fun parseInvite(raw: String): ParsedInvite? {
        val match = INVITE_IN_TEXT_PATTERN.find(raw.trim()) ?: return null
        val rawEndpoint = match.groupValues[1]
        val roomCode = match.groupValues[2]
        return try {
            ParsedInvite(parseEndpoint(rawEndpoint), roomCode)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun parseRelayInvite(raw: String): ParsedRelayInvite? {
        val trimmed = raw.trim()
        val inviteMatch = RELAY_INVITE_PATTERN.find(trimmed)
        if (inviteMatch != null) {
            val brokerIdx = inviteMatch.groupValues[1].toIntOrNull() ?: return null
            if (brokerIdx !in FreeRelayTransport.DEFAULT_BROKERS.indices) return null
            return ParsedRelayInvite(brokerIdx, inviteMatch.groupValues[2])
        }
        val nodeMatch = RELAY_NODE_CODE_PATTERN.matchEntire(trimmed)
        if (nodeMatch != null) {
            val nodeNum = nodeMatch.groupValues[1].toIntOrNull() ?: return null
            val brokerIdx = nodeNum - 1
            if (brokerIdx !in FreeRelayTransport.DEFAULT_BROKERS.indices) return null
            return ParsedRelayInvite(brokerIdx, nodeMatch.groupValues[2])
        }
        if (trimmed.matches(Regex("[0-9]{6}"))) {
            return ParsedRelayInvite(0, trimmed)
        }
        return null
    }

    internal fun readCatalogId(raw: String): String? =
        (ListenTogetherTrackResolver.parseLink(raw) as? ListenTogetherTrackResolver.ParsedLink.Song)?.id
}
