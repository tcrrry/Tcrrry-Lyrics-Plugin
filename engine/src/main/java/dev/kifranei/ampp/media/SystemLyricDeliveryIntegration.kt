package dev.kifranei.ampp.media

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.Html
import io.github.proify.lyricon.lyric.model.Song

/**
 * Captures Apple Music lyrics / position with the same contracts as [LyriconIntegration]
 * (independent of whether Lyricon is installed) and fans out to media-notification
 * lyrics — this plugin's system lyric sink. An optional external [LyricSource] can
 * replace the native lyric document while keeping the same delivery surface.
 */
internal class SystemLyricDeliveryIntegration(
    private val application: Application,
    private val loader: ClassLoader,
    private val build: TargetBuild,
    private val options: Options,
) {
    data class Options(
        val mediaNotificationLyrics: Boolean,
    ) {
        val anyEnabled get() = mediaNotificationLyrics
    }

    private var result: TargetCapabilityInstall? = null
    private val main = Handler(Looper.getMainLooper())
    private val currentSong = CurrentSongCache()
    private var playback: PlaybackState? = null
    private var session: MediaSession? = null
    private var song: Song? = null
    private var songMeta: LiveLyricSongMeta? = null
    private var lastLineKey: String? = null
    private var lastPublishTraceMs = 0L
    /** Pulls the plugin's own third-party lyric document when Apple Music has none. */
    private var externalAdopt: (() -> Unit)? = null
    private var adoptTicker = 0
    @Volatile private var running = false

    private val mediaNotification = MediaNotificationLyricBridge()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            // 1.5.3 no longer routes every platform playback transition through the old hook.
            // Reconcile with the live controller so the delivery clock starts even when the
            // setPlaybackState callback is skipped by the host's newer Media3 session.
            val live = runCatching { session?.controller?.playbackState }.getOrNull()
            if (live != null) {
                val wasPlaying = playback?.state == PlaybackState.STATE_PLAYING
                val nowPlaying = live.state == PlaybackState.STATE_PLAYING
                playback = live
                if (wasPlaying && !nowPlaying) {
                    lastLineKey = null
                    fanout(null, position(), playing = false)
                }
            }
            val playing = playback?.state == PlaybackState.STATE_PLAYING
            if (playing && screenOn()) publish(force = false)
            main.postDelayed(this, if (playing && screenOn()) 50L else 250L)
        }
    }

    @Synchronized fun install(): TargetCapabilityInstall {
        result?.let { return it }
        if (!options.anyEnabled) return TargetCapabilityInstall.Unsupported("No system lyric sinks enabled")
        if (Build.VERSION.SDK_INT < 28) return TargetCapabilityInstall.Unsupported("System lyric delivery needs Android 9+")
        val profile = PluginProfiles.find(build.packageName, build.versionName, build.versionCode)
        val names = profile?.document?.optJSONObject("lyricon")
            ?: AddonLyriconContract.lyricon(build)
            ?: return TargetCapabilityInstall.Unsupported("No verified Lyricon contract for ${build.displayName}")
        val hasInstallContract = profile?.document?.optJSONObject("indexed")
            ?.optJSONObject("methodContracts")?.has("lyrics-install-method") == true
        val scope = PluginScope()
        return try {
            val model = loader.loadClass(names.getString("viewModelClass"))
            val pointer = loader.loadClass("com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr")
            val item = loader.loadClass(names.getString("itemClass"))
            val buildLyrics = model.getDeclaredMethod(names.getString("buildMethod"), pointer).apply { isAccessible = true }
            val loadLyrics = model.getDeclaredMethod(names.getString("loadMethod"), item).apply { isAccessible = true }
            val installLyrics = if (hasInstallContract) PluginProfiles.method("lyrics-install-method")
                else AddonLyriconContract.installMethod(loader)
            val installedPointer = installLyrics.declaringClass.getDeclaredField(names.getString("installedPointerField"))
                .apply { check(type == pointer); isAccessible = true }
            val constructor = model.getConstructor(Application::class.java)
            val nativeType = loader.loadClass("com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoNative")
            val unwrap = pointer.getMethod("get")
            val selectTranslation = nativeType.getMethod("setTranslation", String::class.java)
            val systemLanguage = model.getMethod("getCurrentSystemLyricsLanguage")
            val pronunciationLanguages = nativeType.getMethod("getPronunciationLanguages")
            val selectPronunciation = nativeType.getMethod("setPronunciation", String::class.java)
            val matchPronunciation = loader.loadClass(names.getString("localeUtilClass"))
                .getMethod("matchToSystemLyricsScript", pronunciationLanguages.returnType)
            val requestModel = constructor.newInstance(application)
            var requestedId: String? = null
            val parser = LyriconNativeSongParser { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString() }
            val songs = object : LinkedHashMap<String, Song>(16, .75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>?): Boolean = size > 16
            }
            val installedIds = HashSet<String>()

            // Apple Music ships no native lyric for some catalog items. The plugin's own sources
            // (desktop-lyrics / QQ ...) still resolve one, and the engine hands us the pointer it
            // prepared, so adopt it as if it were native and let the same sink deliver it.
            externalAdopt = adopt@{
                val id = songMeta?.id?.toLongOrNull() ?: return@adopt
                if (!songs[id.toString()]?.lyrics.isNullOrEmpty()) return@adopt
                val pointer = MediaNotificationLyricSource.pointerFor(id) ?: return@adopt
                val parsed = runCatching { parser.parse(pointer) }.getOrNull() ?: return@adopt
                if (parsed.lyrics.isNullOrEmpty()) return@adopt
                if (parsed.id != null && parsed.id != id.toString()) return@adopt
                songs[id.toString()] = parsed
                if (id.toString() == songMeta?.id) {
                    song = parsed
                    lastLineKey = null
                    MediaRuntime.log("system lyric adopted third-party document id=$id")
                }
            }

            fun request() {
                val current = currentSong.current() ?: return
                val id = current.details.appleMusicId.toString()
                if (songs[id]?.lyrics.isNullOrEmpty().not() || requestedId == id || !item.isInstance(current.item)) return
                requestedId = id
                runCatching { loadLyrics.invoke(requestModel, current.item) }
                    .onFailure { requestedId = null; MediaRuntime.log("system lyric request failed", it) }
            }

            fun capture(pointerValue: Any?, installed: Boolean = false) {
                if (pointerValue == null) {
                    MediaRuntime.log("system lyric capture: null pointer (installed=$installed)")
                    return
                }
                runCatching {
                    val parsed = parser.parse(pointerValue) ?: run {
                        MediaRuntime.log("system lyric capture: parser returned nothing")
                        return@runCatching
                    }
                    val id = parsed.id ?: run {
                        MediaRuntime.log("system lyric capture: parsed without id, lines=${parsed.lyrics?.size}")
                        return@runCatching
                    }
                    MediaRuntime.log("system lyric capture: id=$id lines=${parsed.lyrics?.size} installed=$installed")
                    if (!installed && id in installedIds) return@runCatching
                    songs[id] = parsed
                    installedIds.retainAll(songs.keys)
                    if (installed) installedIds += id
                    main.post {
                        if (!scope.isActive) return@post
                        if (id == songMeta?.id) {
                            song = parsed
                            lastLineKey = null
                            publish(force = true)
                        }
                    }
                }.onFailure { MediaRuntime.log("system lyric snapshot failed", it) }
            }

            fun hook(method: java.lang.reflect.Method, callback: PluginMethodHook) {
                check(MediaRuntime.observeMethod(method, callback, scope))
            }

            val publishMeta = PluginProfiles.method("player-metadata-publish-method")
            val converter = PluginProfiles.method("metadata-to-playback-item-method")
            val getId = item.getMethod("getId")
            hook(publishMeta, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    runCatching {
                        val raw = param.args.firstOrNull()
                        val playbackItem = converter.invoke(null, raw)
                        if (playbackItem == null) {
                            MediaRuntime.log("system lyric snapshot skipped: converted item is null", null)
                            return@runCatching
                        }
                        val id = (getId.invoke(playbackItem) as? String)?.toLongOrNull() ?: return@runCatching
                        currentSong.publish(playbackItem, id)
                        MediaRuntime.log("system lyric current song captured: id=$id", null)
                    }.onFailure { MediaRuntime.log("system lyric current song snapshot failed", it) }
                }
            })
            hook(buildLyrics, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable == null && param.thisObject === requestModel) runCatching {
                        val ptr = param.args.getOrNull(0) ?: return@runCatching
                        val language = systemLanguage.invoke(param.thisObject) as String
                        val native = unwrap.invoke(ptr) ?: return@runCatching
                        selectTranslation.invoke(native, language)
                        // Pronunciation is written into Apple's own lyric document, so injecting it
                        // here also lit up the 发音 rows the user never asked for (visible in the
                        // lyrics page and in the media widget). Honour the plugin's own 发音 switch.
                        if (com.tcrrry.lyrics.engine.lyrics.LyricsPreference.rubyPronunciation(application)) {
                            val pronunciation = matchPronunciation.invoke(null, pronunciationLanguages.invoke(native)) as? String
                            if (pronunciation != null) selectPronunciation.invoke(native, pronunciation)
                        }
                    }.onFailure { MediaRuntime.log("system lyric translation selection failed", it) }
                    if (param.throwable == null) capture(param.args.getOrNull(0))
                }
            })
            hook(installLyrics, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable == null) runCatching {
                        capture(installedPointer.get(param.thisObject), installed = true)
                    }.onFailure { MediaRuntime.log("system lyric installed snapshot failed", it) }
                }
            })
            // Apple Music publishes session metadata once per track. When the plugin loads while a
            // song is already playing, that call happened before the hook existed, so the sink had
            // neither a session nor a base metadata and stayed silent until the next track. Both
            // hooks feed this one path, and the playback-state hook re-reads through the controller
            // so a missed publication can always be recovered.
            fun adoptMetadata(owner: MediaSession?, metadata: MediaMetadata?) {
                if (!scope.isActive) return
                session = owner
                mediaNotification.attachSession(owner, metadata)
                val rawId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
                val id = rawId ?: currentSong.current()?.details?.appleMusicId?.toString()
                val meta = id?.let {
                    LiveLyricSongMeta(
                        id = it,
                        title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
                        artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
                        durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                    )
                }
                val changed = meta?.id != songMeta?.id
                songMeta = meta
                if (changed) {
                    requestedId = null
                    lastLineKey = null
                    song = id?.let { songs[it] }
                }
                request()
                if (changed) publish(force = true)
            }

            hook(MediaSession::class.java.getDeclaredMethod("setMetadata", MediaMetadata::class.java), object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val metadata = param.args.getOrNull(0) as? MediaMetadata
                    val owner = param.thisObject as? MediaSession
                    main.post {
                        if (!scope.isActive) return@post
                        adoptMetadata(owner, metadata)
                        if (metadata == null) {
                            playback = null
                            fanout(null, position(), playing = false)
                        }
                        if (running) { main.removeCallbacks(tick); main.post(tick) }
                    }
                }
            })
            hook(MediaSession::class.java.getDeclaredMethod("setPlaybackState", PlaybackState::class.java), object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val value = param.args.getOrNull(0) as? PlaybackState
                    val owner = param.thisObject as? MediaSession
                    main.post {
                        if (!scope.isActive || (session != null && session !== owner)) return@post
                        playback = value
                        // Metadata was published before this plugin was attached; read it back.
                        if (session == null || songMeta == null) {
                            val current = runCatching { owner?.controller?.metadata }.getOrNull()
                            adoptMetadata(owner, current)
                        }
                        val playing = value?.state == PlaybackState.STATE_PLAYING
                        main.removeCallbacks(tick)
                        if (!playing) {
                            lastLineKey = null
                            fanout(null, position(), playing = false)
                        } else if (screenOn()) {
                            publish(force = true)
                        }
                        // Keep the polling fallback alive across every transition.
                        if (running) { main.removeCallbacks(tick); main.post(tick) }
                    }
                }
            })

            if (options.mediaNotificationLyrics) mediaNotification.setEnabled(true)

            scope.onClose {
                running = false
                externalAdopt = null
                main.post {
                    main.removeCallbacksAndMessages(null)
                    mediaNotification.destroy()
                    playback = null
                    session = null
                }
            }
            val screen = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    main.removeCallbacks(tick)
                    if (running) main.post(tick)
                }
            }
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            if (Build.VERSION.SDK_INT >= 33) application.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
            else application.registerReceiver(screen, filter)
            scope.onClose { application.unregisterReceiver(screen) }
            val subscription = currentSong.addListener { main.post { if (scope.isActive) request() } }
            scope.onClose(subscription::close)
            scope.activate()
            running = scope.isActive
            if (running) main.post(tick)

            val parts = buildList {
                if (options.mediaNotificationLyrics) add("媒体通知歌词")
            }
            TargetCapabilityInstall.Active("系统歌词投递已接入：${parts.joinToString("、")}")
                .also { result = it }
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
    }


    private fun publish(force: Boolean) {
        val playing = playback?.state == PlaybackState.STATE_PLAYING
        // Once per ~1s of playback, try to borrow the plugin's third-party lyric document.
        if (playing && ++adoptTicker % 20 == 0) externalAdopt?.invoke()
        val pos = position()
        val line = if (playing) LiveLyricIndexer.lineAt(song, pos) else null
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublishTraceMs >= 1000L) {
            lastPublishTraceMs = now
            MediaRuntime.log(
                "delivery probe: playing=$playing state=${playback?.state} pos=$pos song=${song != null} " +
                    "lines=${song?.lyrics?.size} meta=${songMeta?.id} line=${line != null} " +
                    "sink=${options.mediaNotificationLyrics}"
            )
        }
        val key = line?.let { "${it.beginMs}:${it.text}:${it.secondary.orEmpty()}" }
        if (!force && key != null && key == lastLineKey) return
        if (key != null) lastLineKey = key
        fanout(line, pos, playing)
    }

    private fun fanout(line: LiveLyricLine?, positionMs: Long, playing: Boolean) {
        runCatching { if (options.mediaNotificationLyrics) mediaNotification.onLyric(songMeta, line, positionMs, playing) }
            .onFailure { MediaRuntime.log("media notification lyric sink threw", it) }
    }

    private fun screenOn(): Boolean =
        (application.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    private fun position(): Long {
        val value = playback ?: return 0L
        val elapsed = if (value.state == PlaybackState.STATE_PLAYING && value.lastPositionUpdateTime > 0)
            (SystemClock.elapsedRealtime() - value.lastPositionUpdateTime).coerceAtLeast(0) else 0L
        return (value.position + elapsed * value.playbackSpeed).toLong().coerceAtLeast(0)
    }
}
