package com.tcrrry.lyrics.listentogether

import android.content.ComponentName
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.os.Handler
import android.os.Message
import android.os.SystemClock
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Playback reflection bridge for verified Apple Music builds 1626 and 1629.
 * Preserves local seek serial tracking, queue item selection, and multi-attempt catalog loading.
 */
internal class ListenTogetherPlaybackHost(
    private val context: PluginContext,
    private val main: Handler,
) : AutoCloseable {

    fun interface Callback {
        fun onResult(sample: Sample?, status: String)
    }

    interface NativeControlListener {
        fun onNativePlayPause(playing: Boolean)
        fun onNativeSeek(positionMs: Long)
        fun onNativeSongChange(songId: String)
    }

    class Sample(
        val song: String?,
        val title: String,
        val position: Long,
        val duration: Long,
        val playing: Boolean,
        val ready: Boolean,
        val rate: Double,
        val seekSerial: Long,
    ) {
        val elapsed: Long = SystemClock.elapsedRealtime()
    }

    private val hooks = ArrayList<PluginRegistration>()
    private val serviceType: Class<*>
    private val localController: Class<*>
    private val owner: Field
    private val manager: Field
    private val facade: Field
    private val controller: Field
    private val currentItem: Method
    private val getItem: Method
    private val getSong: Method
    private val getTitle: Method
    private val isLive: Method
    private val isEpisode: Method
    private val isVideo: Method
    private val allItems: Method
    private val queueId: Method
    private val skipToItem: Method
    private val startItemIndex: Method
    private val getPosition: Method
    private val getDuration: Method
    private val getRate: Method
    private val isBuffering: Method
    private val isPlaying: Method
    private val wantsPlay: Method
    private val getPlaybackState: Method
    private val play: Method
    private val pause: Method
    private val seek: Method
    private val prepareWithType: Method
    private val addQueueItems: Method
    private val build: Method
    private val builder: Constructor<*>

    @Volatile private var service: Any? = null
    @Volatile private var generation: Int = 0
    private var browser: MediaBrowser? = null
    @Volatile private var transport: MediaController.TransportControls? = null
    @Volatile private var closed: Boolean = false
    private val timing = FollowTiming()
    private val manualSeekSerial = AtomicLong()
    private val syncingControl = ThreadLocal<Boolean>()
    private var appliedSeekRevision: Long = 0L
    @Volatile private var loadingSong: String? = null
    private var controlledSong: String? = null
    private var lastSyncedSong: String? = null
    @Volatile private var requestedAt: Long = 0L
    @Volatile private var loadAttempts: Int = 0
    private var loggedPlaybackFailure: Boolean = false
    private var activeGeneration: Int = -1
    @Volatile var nativeControlListener: NativeControlListener? = null
    @Volatile var allowNativeGuestControl: Boolean = false

    init {
        val loader = context.hostClassLoader
        serviceType = loader.loadClass(SERVICE)
        localController = loader.loadClass("${PREFIX}controller.LocalMediaPlayerController")
        val ctrl = loader.loadClass("${PREFIX}controller.MediaPlayerController")
        val queue = loader.loadClass("${PREFIX}model.PlayerQueueItem")
        val media = loader.loadClass("${PREFIX}model.PlayerMediaItem")
        val provider = loader.loadClass("${PREFIX}queue.PlaybackQueueItemProvider")
        val providerBuilder = loader.loadClass("${PREFIX}queue.StorePlaybackQueueItemProvider\$Builder")
        owner = accessibleField(serviceType, "x")
        manager = accessibleField(
            serviceType,
            when (context.hostVersionCode) {
                1635L -> "M"
                1629L, 1631L -> "P"
                else -> "Q"
            },
        )
        facade = accessibleField(serviceType, if (context.hostVersionCode == 1635L) "L" else "M")
        controller = accessibleField(manager.type, "h")
        getItem = queue.getMethod("getItem")
        queueId = queue.getMethod("getPlaybackQueueId")
        allItems = ctrl.getMethod("getAllQueueItems")
        skipToItem = ctrl.getMethod("skipToQueueItemWithId", Long::class.javaPrimitiveType)
        getSong = media.getMethod("getSubscriptionStoreId")
        getTitle = media.getMethod("getTitle")
        isLive = media.getMethod("isLiveRadio")
        isEpisode = media.getMethod("isRadioEpisode")
        isVideo = media.getMethod("isMediaKindVideo")
        currentItem = ctrl.getMethod("getCurrentItem")
        getPosition = ctrl.getMethod("getCurrentPosition")
        getDuration = ctrl.getMethod("getDuration")
        getRate = ctrl.getMethod("getPlaybackRate")
        isBuffering = ctrl.getMethod("isBuffering")
        isPlaying = facade.type.getMethod("isPlaying")
        wantsPlay = facade.type.getMethod("getPlayWhenReady")
        getPlaybackState = facade.type.getMethod("getPlaybackState")
        play = ctrl.getMethod("play")
        pause = ctrl.getMethod("pause")
        seek = ctrl.getMethod("seekToPosition", Long::class.javaPrimitiveType)
        prepareWithType = ctrl.getMethod(
            "prepare",
            provider,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        addQueueItems = ctrl.getMethod("addQueueItems", provider, Int::class.javaPrimitiveType)
        builder = providerBuilder.getConstructor(Array<String>::class.java)
        build = providerBuilder.getMethod("build")
        startItemIndex = providerBuilder.getMethod("startItemIndex", Int::class.javaPrimitiveType)

        try {
            observeService(serviceType.getDeclaredMethod("onCreate"), destroying = false)
            observeService(serviceType.getDeclaredMethod("handleMessage", Message::class.java), destroying = false)
            observeService(serviceType.getDeclaredMethod("onDestroy"), destroying = true)

            val localSeek = localController.getMethod("seekToPosition", Long::class.javaPrimitiveType)
            hooks += context.hooks.observe(localSeek, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (syncingControl.get() != true && call.throwable == null) {
                        manualSeekSerial.incrementAndGet()
                        if (allowNativeGuestControl) {
                            val pos = (call.arguments.firstOrNull() as? Number)?.toLong()
                            if (pos != null && pos in 0L..86_400_000L) {
                                main.post { nativeControlListener?.onNativeSeek(pos) }
                            }
                        }
                    }
                }
            })

            runCatching {
                val localPlay = localController.getMethod("play")
                hooks += context.hooks.observe(localPlay, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (syncingControl.get() != true && call.throwable == null && allowNativeGuestControl) {
                            main.post { nativeControlListener?.onNativePlayPause(true) }
                        }
                    }
                })
            }

            runCatching {
                val localPause = localController.getMethod("pause")
                hooks += context.hooks.observe(localPause, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (syncingControl.get() != true && call.throwable == null && allowNativeGuestControl) {
                            main.post { nativeControlListener?.onNativePlayPause(false) }
                        }
                    }
                })
            }

            val lookup = loader.loadClass("${PREFIX}queue.LookupHelper")
            val resolve = lookup.getDeclaredMethod("lookupItemsBlocking", Array<String>::class.java, String::class.java)
            hooks += context.hooks.observe(resolve, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val pending = loadingSong ?: return
                    val ids = call.arguments.firstOrNull() as? Array<*> ?: return
                    if (ids.any { it == pending }) {
                        val result = call.result
                        val count = (result as? Map<*, *>)?.size ?: 0
                        val msg = "ListenTogether lookup $pending -> $count result(s)"
                        context.log(msg, call.throwable)
                        if (call.throwable != null || count == 0) {
                            PluginDiagnosticLog.record(msg, call.throwable)
                        }
                    }
                }
            })
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun observeService(method: Method, destroying: Boolean) {
        hooks += context.hooks.observe(method, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (closed || call.throwable != null) return
                if (destroying) {
                    if (service === call.receiver) service = null
                } else {
                    service = call.receiver
                }
            }
        })
    }

    fun connect() {
        generation++
        findRunningService()
        if (browser != null) return
        val connection = MediaBrowser(
            context.application,
            ComponentName(context.hostPackageName, SERVICE),
            object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    findRunningService()
                    val active = browser ?: return
                    if (active.isConnected) {
                        runCatching {
                            transport = MediaController(context.application, active.sessionToken).transportControls
                        }
                    }
                }

                override fun onConnectionSuspended() {
                    transport = null
                }

                override fun onConnectionFailed() {
                    transport = null
                    browser = null
                    context.log("Apple Music media browser connection unavailable", null)
                    PluginDiagnosticLog.record("ListenTogether MediaBrowser connection failed")
                }
            },
            null,
        )
        browser = connection
        runCatching { connection.connect() }.onFailure { error ->
            browser = null
            transport = null
            context.log("MediaBrowser connect threw", error)
        }
    }

    fun disconnect() {
        generation++
        transport = null
        val activeBrowser = browser
        browser = null
        if (activeBrowser != null) {
            runCatching { activeBrowser.disconnect() }
        }
    }

    fun resetTrackLoad() {
        loadingSong = null
        lastSyncedSong = null
        loadAttempts = 0
        requestedAt = 0L
    }

    private inline fun <T> withSyncingControl(block: () -> T): T {
        syncingControl.set(true)
        return try {
            block()
        } finally {
            syncingControl.remove()
        }
    }

    fun isLoadStalled(): Boolean =
        loadingSong != null && requestedAt > 0L && SystemClock.elapsedRealtime() - requestedAt >= LOAD_STALL_WARN_MS

    fun enqueueTracks(songs: List<String>, playNext: Boolean, callback: (Boolean, String) -> Unit) {
        if (closed) {
            callback(false, "插件已停用")
            return
        }
        val valid = songs.filter { RoomState.isSong(it) }.take(ListenTogetherTrackResolver.MAX_SHARED_TRACKS)
        if (valid.isEmpty()) {
            callback(false, "未找到可加入待播的有效歌曲")
            return
        }
        findRunningService()
        val active = service
        if (active == null) {
            callback(false, "请先在 Apple Music 中启动播放后再添加到待播")
            return
        }
        val handler = try {
            owner.get(active) as? Handler
        } catch (_: IllegalAccessException) {
            null
        }
        if (handler == null) {
            callback(false, "Apple Music 播放服务暂未就绪")
            return
        }
        val posted = handler.post {
            var ok = false
            var message = ""
            try {
                val player = controller.get(manager.get(active))
                if (!localController.isInstance(player)) {
                    message = "等待本机 Apple Music 播放器"
                } else {
                    val req = builder.newInstance(valid.toTypedArray())
                    startItemIndex.invoke(req, 0)
                    val providerObj = build.invoke(req)
                    val hasCurrent = currentItem.invoke(player) != null
                    if (hasCurrent) {
                        addQueueItems.invoke(
                            player,
                            providerObj,
                            if (playNext) INSERTION_AFTER_CURRENT else INSERTION_AT_END,
                        )
                    } else {
                        prepareWithType.invoke(player, providerObj, INSERTION_KEEP_AND_REPLACE, false)
                    }
                    ok = true
                    PluginDiagnosticLog.record(
                        "ListenTogether enqueued ${valid.size} track(s) mode=${if (playNext) "next" else "tail"}",
                    )
                }
            } catch (error: Throwable) {
                context.log("ListenTogether enqueueTracks failed", error)
                PluginDiagnosticLog.record("ListenTogether enqueueTracks failed", error)
                message = error.message?.takeIf { it.isNotBlank() } ?: "添加待播失败"
            }
            main.post {
                if (!closed) callback(ok, message)
            }
        }
        if (!posted) {
            callback(false, "Apple Music 播放服务已停止")
        }
    }

    fun update(
        target: RoomState?,
        serverOffset: Long,
        follower: Boolean,
        syncReady: Boolean,
        pauseForOffline: Boolean,
        nativeAcknowledgedSeekRevision: Long?,
        callback: Callback,
    ) {
        val active = service
        val request = generation
        if (active == null) {
            findRunningService()
            callback.onResult(null, "等待 Apple Music 播放服务，可先手动播放一首歌")
            return
        }
        val handler = try {
            owner.get(active) as? Handler
        } catch (_: IllegalAccessException) {
            callback.onResult(null, "Apple Music 播放服务不可用")
            return
        }
        val posted = handler != null && handler.post {
            if (closed || request != generation || active !== service) return@post
            var sample: Sample? = null
            var status = ""
            try {
                val player = controller.get(manager.get(active))
                val state = facade.get(active)
                if (!localController.isInstance(player) || state == null) {
                    status = "等待本机 Apple Music 播放器"
                } else {
                    sample = samplePlayer(player, state)
                    if (activeGeneration != request) {
                        loadingSong = null
                        controlledSong = null
                        lastSyncedSong = null
                        loadAttempts = 0
                        requestedAt = 0L
                        loggedPlaybackFailure = false
                        appliedSeekRevision = 0L
                        timing.resetDrift()
                        activeGeneration = request
                    }
                    if (!syncReady) timing.resetDrift()
                    if (follower && (syncReady || pauseForOffline)) {
                        status = followPlayer(player, state, sample, target, serverOffset, syncReady, nativeAcknowledgedSeekRevision)
                    }
                }
            } catch (e: Throwable) {
                if (!loggedPlaybackFailure) {
                    loggedPlaybackFailure = true
                    context.log("Apple Music playback bridge failed", e)
                    PluginDiagnosticLog.record("ListenTogether playback bridge failed", e)
                }
                status = "Apple Music 未能执行跟播，请确认歌曲可播放"
            }
            val report = sample
            val display = status
            main.post {
                if (!closed && request == generation) callback.onResult(report, display)
            }
        }
        if (!posted) {
            callback.onResult(null, "Apple Music 播放服务已停止")
        }
    }

    private fun samplePlayer(player: Any, state: Any): Sample {
        val queueItem = currentItem.invoke(player)
        val songItem = if (queueItem == null) null else getItem.invoke(queueItem)
        var song: String? = null
        var title = ""
        if (songItem != null &&
            isLive.invoke(songItem) != true &&
            isEpisode.invoke(songItem) != true &&
            isVideo.invoke(songItem) != true
        ) {
            val id = getSong.invoke(songItem) as? String
            if (RoomState.isSong(id)) {
                song = id
                title = (getTitle.invoke(songItem) as? String).orEmpty()
            }
        }
        val duration = max(0L, (getDuration.invoke(player) as Number).toLong())
        val where = max(0L, (getPosition.invoke(player) as Number).toLong())
        var rate = (getRate.invoke(player) as Number).toDouble()
        if (!rate.isFinite() || rate < 0.25 || rate > 4.0) rate = 1.0
        val ready = isBuffering.invoke(player) != true &&
            (getPlaybackState.invoke(state) as Number).toInt() == 3
        return Sample(
            song = song,
            title = title,
            position = where,
            duration = duration,
            playing = isPlaying.invoke(state) == true,
            ready = ready,
            rate = rate,
            seekSerial = manualSeekSerial.get(),
        )
    }

    private fun followPlayer(
        player: Any,
        state: Any,
        sample: Sample,
        target: RoomState?,
        offset: Long,
        online: Boolean,
        nativeAcknowledgedSeekRevision: Long?,
    ): String {
        val now = SystemClock.elapsedRealtime()
        if (!online || target == null || target.song == null) {
            if (RoomState.isSong(sample.song) &&
                (sample.song == loadingSong || sample.song == controlledSong)
            ) {
                if (wantsPlay.invoke(state) == true) withSyncingControl { pause.invoke(player) }
            }
            loadingSong = null
            lastSyncedSong = null
            loadAttempts = 0
            return if (online) "等待房主播放可同步的曲库歌曲" else "房主已离线，等待重新连接"
        }
        if (target.song != sample.song) {
            if (allowNativeGuestControl &&
                loadingSong == null &&
                lastSyncedSong != null &&
                lastSyncedSong == target.song &&
                RoomState.isSong(sample.song)
            ) {
                val switchedSong = sample.song!!
                lastSyncedSong = null
                controlledSong = switchedSong
                main.post { nativeControlListener?.onNativeSongChange(switchedSong) }
                return "正在同步切歌 · ${sample.title.ifEmpty { switchedSong }}"
            }
            if (target.song != loadingSong) {
                loadingSong = target.song
                loadAttempts = 0
                requestedAt = 0L
            }
            val shouldAttempt = when (loadAttempts) {
                0 -> true
                1 -> now - requestedAt >= RETRY_FIRST_MS
                2 -> now - requestedAt >= RETRY_SECOND_MS
                else -> false
            }
            if (shouldAttempt) {
                if (loadAttempts != 0 || !selectQueuedTrack(player, state, target)) {
                    // Use INSERTION_TYPE_KEEP_AND_REPLACE (6) instead of TransportControls.playFromMediaId
                    // or 2-arg prepare() (which pass INSERTION_TYPE_REPLACE = 1) so Apple Music switches
                    // immediately without blocking on the "Keep Playing / Clear Up Next" modal prompt.
                    val request = builder.newInstance(arrayOf(target.song))
                    startItemIndex.invoke(request, 0)
                    withSyncingControl {
                        prepareWithType.invoke(
                            player,
                            build.invoke(request),
                            INSERTION_KEEP_AND_REPLACE,
                            target.playing,
                        )
                    }
                }
                requestedAt = now
                loadAttempts++
                val msg = "ListenTogether requested track ${target.song} (attempt $loadAttempts)"
                context.log(msg, null)
                if (loadAttempts > 1) PluginDiagnosticLog.record(msg)
            }
            return if (now - requestedAt > LOAD_STALL_WARN_MS) {
                "Apple Music 加载超时 · ${target.title.ifEmpty { target.song }}"
            } else {
                "正在加载 ${target.title.ifEmpty { target.song }}"
            }
        }
        val destination = target.positionAt(now + offset)
        val justLoaded = target.song == loadingSong
        if (justLoaded && !sample.ready && now - requestedAt < LOAD_STALL_WARN_MS) {
            return "正在缓冲 ${target.title}"
        }
        if (!sample.ready) return "等待播放器就绪 · ${target.title}"
        val skipInitialSongSeek = justLoaded && target.command == "song" && target.position == 0L && target.duration == 0L
        val nativeSeekAlreadyApplied = !justLoaded && target.seekRevision == nativeAcknowledgedSeekRevision &&
            kotlin.math.abs(destination - sample.position) <= 1_250L
        if (skipInitialSongSeek || nativeSeekAlreadyApplied) {
            appliedSeekRevision = target.seekRevision
        } else {
            val align = justLoaded || target.song != controlledSong || target.seekRevision > appliedSeekRevision
            if (timing.shouldSeek(destination - sample.position, align, now)) {
                if (destination != sample.position) {
                    withSyncingControl { seek.invoke(player, destination) }
                }
                appliedSeekRevision = target.seekRevision
            }
        }
        val wants = wantsPlay.invoke(state) == true
        if (wants != target.playing) {
            withSyncingControl {
                if (target.playing) play.invoke(player) else pause.invoke(player)
            }
        }
        if (justLoaded) {
            context.log("Catalog track ready ${target.song}", null)
        }
        loadingSong = null
        loadAttempts = 0
        controlledSong = target.song
        lastSyncedSong = target.song
        return (if (target.playing) "正在跟听 · " else "房主已暂停 · ") + target.title
    }

    private fun selectQueuedTrack(player: Any, state: Any, target: RoomState): Boolean {
        val items = allItems.invoke(player) as? List<*> ?: return false
        for (queued in items) {
            if (queued == null) continue
            val item = getItem.invoke(queued) ?: continue
            if (isLive.invoke(item) == true || isEpisode.invoke(item) == true || isVideo.invoke(item) == true) {
                continue
            }
            if (target.song == getSong.invoke(item)) {
                withSyncingControl {
                    if (!target.playing && wantsPlay.invoke(state) == true) pause.invoke(player)
                    skipToItem.invoke(player, (queueId.invoke(queued) as Number).toLong())
                }
                context.log("Selected existing queue track ${target.song}", null)
                return true
            }
        }
        return false
    }

    private fun findRunningService() {
        if (service != null) return
        runCatching {
            val thread = Class.forName("android.app.ActivityThread")
            val current = thread.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }
            val services = accessibleField(thread, "mServices").get(current.invoke(null)) as? Map<*, *> ?: return
            for (candidate in services.values) {
                if (serviceType.isInstance(candidate)) {
                    service = candidate
                    return
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        disconnect()
        hooks.forEach { runCatching { it.close() } }
        hooks.clear()
        service = null
    }

    companion object {
        private const val SERVICE = "com.apple.android.music.player.MediaPlaybackService"
        private const val PREFIX = "com.apple.android.music.playback."
        private const val RETRY_FIRST_MS = 8_500L
        private const val RETRY_SECOND_MS = 18_000L
        private const val LOAD_STALL_WARN_MS = 15_000L
        private const val INSERTION_AT_END = 2
        private const val INSERTION_AFTER_CURRENT = 3
        private const val INSERTION_KEEP_AND_REPLACE = 6

        private fun accessibleField(type: Class<*>, name: String): Field =
            type.getDeclaredField(name).apply { isAccessible = true }
    }
}
