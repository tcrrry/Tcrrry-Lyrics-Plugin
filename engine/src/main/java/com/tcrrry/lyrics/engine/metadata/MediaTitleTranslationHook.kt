package com.tcrrry.lyrics.engine.metadata

import android.app.Application
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.SpannableString
import android.text.style.ReplacementSpan
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import com.tcrrry.lyrics.plugin.PluginStorage.pluginFilesDir
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import java.io.File
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Display-layer song & artist Chinese translation hook for Apple Music external lists
 * (playlists, albums, library, search, queue, home grids) and optionally player/mini-player.
 *
 * Never modifies underlying media model objects or view tags (DataBinding-safe),
 * and uses O(1) resource-ID filtering + WeakHashMap state to keep scrolling 120fps.
 */
internal object MediaTitleTranslationHook {

    private const val CUSTOM_TEXT_VIEW_CLASS = "com.apple.android.music.common.views.CustomTextView"

    private data class BoundState(
        val rawText: String,
        val generation: Long,
        var artistCacheKey: String? = null,
        var segment: SubtitleSegment? = null,
        var nativeName: String? = null,
        var shown: String? = null,
        var chinese: String? = null,
        var translationStarted: Boolean = false,
        var requestVersion: Long = 0,
        var requestAt: Long = 0,
        var searchName: String? = null,
        var lastId: String? = null,
        var pairedContext: String? = null,
        var pendingRunnable: Runnable? = null,
    )

    private data class TargetClassification(
        val role: MediaTextRole,
        val isPlayerSurface: Boolean,
        val siblingSubtitleId: Int,
        val isSubtitleField: Boolean,
    )

    // RecyclerView may bind detached holders well before they enter the window.
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            val state = synchronized(viewStates) { viewStates[v as? TextView ?: return] }
            state?.pendingRunnable?.let {
                mainHandler.removeCallbacks(it)
                // Apply a prepared name before RecyclerView draws its first frame.
                if (catalog?.ready(v as TextView) == true) it.run() else mainHandler.post(it)
            }
        }
        override fun onViewDetachedFromWindow(v: View) = Unit
    }

    @Volatile private var artistReading = true
    private var parentheses = true
    private var catalog: DualCatalog? = null
    @Volatile private var extraChinese = false
    private val installed = AtomicBoolean(false)
    private val applying = ThreadLocal.withInitial { false }
    private val generationCounter = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val viewStates = WeakHashMap<TextView, BoundState>()

    @Volatile private var appRef: Application? = null
    @Volatile private var translator: MediaMetadataTranslator? = null
    @Volatile private var hookHandle: AutoCloseable? = null
    @Volatile private var standaloneHookHandle: AutoCloseable? = null
    private var standaloneRefreshHandle: (() -> Unit)? = null
    private var standaloneRefreshPending = false
    private val standaloneRefreshTask = Runnable {
        standaloneRefreshPending = false
        if (installed.get()) runCatching { standaloneRefreshHandle?.invoke() }
    }

    // Cached preferences for zero-IPC hot-path reads
    @Volatile var enabled: Boolean = true
    @Volatile var offlineFallbackEnabled: Boolean = true

    // Pre-resolved Apple Music resource IDs
    private var idTitle = 0
    private var idSubtitle = 0
    private var idArtist = 0
    private var idTitleView = 0
    private var idSubtitleView = 0
    private var idGridACSubtitle = 0
    private var idTitleGridD2 = 0
    private var idSubtitleD2 = 0
    private var idTitleGridE = 0
    private var idSubtitleE = 0
    private var idArtistName = 0
    private var idArtistTitle = 0
    private fun isHeader(id: Int) = id != 0 && (id == idCollectionHeaderArtist ||
        id == idCollectionHeaderTitle || id == idArtistName || id == idArtistTitle)
    private var idCollectionHeaderTitle = 0
    private var idCollectionHeaderArtist = 0
    private var idTextMetadataContainer = 0
    private var idMiniPlayerTitle = 0
    private var idMiniPlayerArtist = 0
    private var idMiniPlayerSubtitle = 0

    // Parent / sibling context IDs
    private var idCollectionListItem = 0
    private var idUpnextItemContainer = 0
    private var idHistoryItemContainer = 0
    private var idSmallListDItem = 0
    private var idCollectionPageHeader = 0
    private var idPlayerContainer = 0
    private var idMiniPlayerContent = 0
    private var idCurrentPlayerItem = 0
    private var idSwipingGridAStandard = 0
    private var idSwipingGridACatalog = 0
    private var idGridD2Container = 0
    private var idSelectTrackCheckbox = 0
    private var idArtworkArea = 0
    private var idArtwork = 0
    private var idArtworkView = 0
    private var idEyebrow = 0
    private var idSecondarySubtitle = 0
    private var idDancingBar = 0
    private var idListFavoriteIconStatus = 0
    private var idFullPlayerSongImage = 0

    @Volatile private var watchedIds: IntArray = IntArray(0)

    fun install(runtime: PluginContext) {
        if (!installed.compareAndSet(false, true)) return
        val app = runtime.application
        appRef = app
        refreshPreferences(app)
        resolveIds(app)
        runCatching { File(app.pluginFilesDir, "media-title-translations-v1.json").delete() }
        runCatching { File(app.pluginFilesDir, "media-title-translations-v2.json").delete() }
        runCatching { File(app.pluginFilesDir, "media-title-translations-v3.json").delete() }
        val names = RegionalCreditStore(File(app.pluginFilesDir, "dual-catalog-v1.sqlite"))
        val cacheFile = File(app.pluginFilesDir, "media-title-translations-v4.json")
        translator = MediaMetadataTranslator(
            context = app,
            cache = MediaMetadataTranslationCache(cacheFile, shared = names),
            onArtistCached = { artistKey, translation ->
                mainHandler.post { broadcastArtistTranslation(artistKey, translation) }
            },
        )

        val chinese = RegionalTranslations(names, checkNotNull(translator),
            { enabled && extraChinese }, { offlineFallbackEnabled }, ::refreshVisible)
        catalog = DualCatalog(runtime, { enabled }, ::refreshVisible, names, ::renderBoundRow, chinese)
            .also { it.install() }
        CatalogLyricNames.provider = { id -> names.lyricPairs(id) }

        runCatching {
            val setText = TextView::class.java.getDeclaredMethod(
                "setText",
                CharSequence::class.java,
                TextView.BufferType::class.java,
            )
            hookHandle = runtime.hooks.hook(setText, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (!enabled || applying.get() == true) return
                    val view = call.receiver as? TextView ?: return
                    val viewId = view.id
                    if (viewId == View.NO_ID || !isWatchedId(viewId)) return
                    if (!isHeader(viewId) && view.javaClass.name != CUSTOM_TEXT_VIEW_CLASS &&
                        !(viewId == idTitle && hasAncestorId(view, idCollectionListItem))) return

                    view.removeOnAttachStateChangeListener(attachment)
                    synchronized(viewStates) { viewStates.remove(view)?.pendingRunnable?.let(mainHandler::removeCallbacks) }
                    val incoming = call.arguments[0] as? CharSequence
                    if (incoming.isNullOrBlank()) {
                        if ((view.transformationMethod as? Decoration)?.marquee != null) clearDisplay(view)
                        return
                    }
                    val raw = incoming.toString()
                    if (raw.isBlank()) {
                        synchronized(viewStates) { viewStates.remove(view) }
                        return
                    }

                    val classification = classify(view, viewId)
                    if (classification == null && view.isAttachedToWindow) return

                    trackText(view, raw, classification)
                }
            })
        }.onFailure { err ->
            runtime.log("曲目与歌手中文翻译 Hook 安装失败", err)
        }
        installStandalonePlayerHook(runtime)
    }

    private fun scheduleStandaloneRefresh() {
        if (!installed.get() || standaloneRefreshHandle == null || standaloneRefreshPending) return
        standaloneRefreshPending = true
        mainHandler.postDelayed(standaloneRefreshTask, 80L)
    }

    private fun installStandalonePlayerHook(runtime: PluginContext) {
        val loader = runtime.javaClass.classLoader ?: return
        runCatching {
            val playbackKt = loader.loadClass("dev.amenhancer.module.hook.StandalonePlaybackKt")
            val trackClass = loader.loadClass("dev.amenhancer.module.hook.PlaybackTrack")
            val withAlias = playbackKt.declaredMethods.firstOrNull {
                it.name == "withAlias" && it.parameterTypes.size == 2 && it.parameterTypes[0] == trackClass
            } ?: return@runCatching
            val titleField = trackClass.getDeclaredField("title").apply { isAccessible = true }
            val artistField = trackClass.getDeclaredField("artist").apply { isAccessible = true }
            val catalogIdField = trackClass.getDeclaredField("catalogId").apply { isAccessible = true }
            val copyMethod = trackClass.declaredMethods.first {
                it.name == "copy" && it.parameterTypes.size == 9
            }
            val queueIdField = trackClass.getDeclaredField("queueId").apply { isAccessible = true }
            val mediaIdField = trackClass.getDeclaredField("mediaId").apply { isAccessible = true }
            val queuedField = trackClass.getDeclaredField("queued").apply { isAccessible = true }
            val continuousField = trackClass.getDeclaredField("continuous").apply { isAccessible = true }
            val artworkUriField = trackClass.getDeclaredField("artworkUri").apply { isAccessible = true }
            val explicitField = trackClass.getDeclaredField("explicit").apply { isAccessible = true }

            val runtimeClass = runCatching { loader.loadClass("dev.amenhancer.module.hook.FragmentContentRuntime") }.getOrNull()
            val runtimeInstance = runCatching { runtimeClass?.getDeclaredField("INSTANCE")?.get(null) }.getOrNull()
            val refreshPlayers = runCatching { runtimeClass?.getMethod("refreshPlayers") }.getOrNull()
            if (runtimeInstance != null && refreshPlayers != null) {
                standaloneRefreshHandle = { runCatching { refreshPlayers.invoke(runtimeInstance) } }
            }

            standaloneHookHandle = runtime.hooks.hook(withAlias, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (!enabled || call.throwable != null) return
                    val track = call.result ?: return
                    if (!trackClass.isInstance(track)) return
                    runCatching {
                        val rawTitle = titleField.get(track) as? String ?: return@runCatching
                        val rawArtist = artistField.get(track) as? String ?: ""
                        val catalogId = (catalogIdField.get(track) as? String)?.takeIf { it.isNotBlank() }
                        val base = call.arguments[0]
                        if (catalogId != null && base !== track && trackClass.isInstance(base) &&
                            catalogId == catalogIdField.get(base) && queueIdField.getLong(base) == queueIdField.getLong(track) &&
                            (catalogId.toLongOrNull() == com.tcrrry.lyrics.plugin.PlayerContinuity.queueSong ||
                                catalogId.toLongOrNull() == com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId)) {
                            catalog?.observePlayerPair(catalogId, DualCatalog.Credit(titleField.get(base) as String,
                                artistField.get(base) as String), DualCatalog.Credit(rawTitle, rawArtist))
                        }
                        val decoratedTitle = decorateStandaloneText(catalogId, rawTitle, rawArtist, isSong = true)
                        val decoratedArtist = decorateStandaloneText(catalogId, rawArtist, rawTitle, isSong = false)
                        if (decoratedTitle != rawTitle || decoratedArtist != rawArtist) {
                            call.returnResult(
                                copyMethod.invoke(
                                    track,
                                    queueIdField.getLong(track),
                                    mediaIdField.get(track),
                                    decoratedTitle,
                                    decoratedArtist,
                                    queuedField.getBoolean(track),
                                    continuousField.getBoolean(track),
                                    artworkUriField.get(track),
                                    explicitField.getBoolean(track),
                                    catalogIdField.get(track),
                                )
                            )
                        }
                    }
                }
            })
            runtime.log("AM++ 独立播放器双语/多地区标题已接入", null)
        }
    }

    internal fun matchingCredit(pair: DualCatalog.Credit?, raw: String, song: Boolean): DualCatalog.Credit? {
        if (pair == null || raw.isBlank()) return null
        val names = if (song) listOf(pair.title, pair.originalTitle) else listOf(pair.artist, pair.originalArtist)
        return pair.takeIf { names.any { it.trim().equals(raw.trim(), ignoreCase = true) } }
    }

    internal fun pairedCredit(credit: DualCatalog.Credit?, raw: String, paired: String, song: Boolean) =
        matchingCredit(credit, raw, song)?.takeIf {
            paired.isBlank() || matchingCredit(it, paired, !song) != null ||
                (if (song) it.artist.isBlank() && it.originalArtist.isBlank()
                 else it.title.isBlank() && it.originalTitle.isBlank())
        }

    internal fun decorateStandaloneText(
        catalogId: String?,
        primaryText: String,
        pairedText: String,
        isSong: Boolean,
    ): String {
        if (!enabled || primaryText.isBlank()) return primaryText
        val role = if (isSong) MediaTextRole.SONG else MediaTextRole.ARTIST
        val cat = catalog
        val credit = if (!catalogId.isNullOrBlank()) {
            cat?.getById(catalogId, if (isSong) primaryText else pairedText, if (isSong) pairedText else primaryText)
        } else null
        val trusted = pairedCredit(credit, primaryText, pairedText, isSong)
        val nativeName = RegionalNames.different(primaryText, cat?.companionName(trusted, isSong))

        var chinese: String? = null
        if (extraChinese) {
            val stored = if (isSong) cat?.knownTitle(primaryText, pairedText) else null
            chinese = stored?.text ?: when {
                isSong && offlineFallbackEnabled -> MediaMetadataTranslationPolicy.localTitle(primaryText)
                !isSong -> cat?.knownArtist(primaryText) ?: nativeName?.let { cat?.knownArtist(it) }
                else -> null
            }
            val search = when {
                chinese != null -> null
                MediaMetadataTranslationPolicy.isEligibleForTranslation(primaryText, role) -> primaryText
                else -> nativeName?.takeIf { MediaMetadataTranslationPolicy.isEligibleForTranslation(it, role) }
            }
            if (search != null) {
                val contextArtist = if (isSong) pairedText.ifBlank { trusted?.artist.orEmpty() } else pairedText
                val cached = translator?.cachedHit(role, search, contextArtist)
                fun visibleTrack(): Boolean {
                    val id = catalogId?.toLongOrNull() ?: return false
                    return id == com.tcrrry.lyrics.plugin.PlayerContinuity.queueSong ||
                        id == com.tcrrry.lyrics.plugin.PlayerContinuity.upcoming ||
                        id == com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId
                }
                chinese = cached?.takeIf { !MediaMetadataTranslationPolicy.containsKana(it) }
                    ?: if (!isSong && artistReading) MediaMetadataTranslationPolicy.artistReading(search) else null
                if (visibleTrack() && (cached == null || translator?.needsUpgrade(role, search, contextArtist) == true)) {
                    translator?.resolveAsync(
                        role = role,
                        rawText = search,
                        artistContext = contextArtist,
                        offlineFallbackEnabled = offlineFallbackEnabled,
                        isStillVisible = { installed.get() && enabled && extraChinese && visibleTrack() },
                    ) { translated ->
                        if (!MediaMetadataTranslationPolicy.containsKana(translated) &&
                            !MediaMetadataTranslationPolicy.containsHangul(translated) &&
                            MediaMetadataTranslationPolicy.containsHanzi(translated)
                        ) {
                            mainHandler.post { scheduleStandaloneRefresh() }
                        }
                    }
                }
            }
        }
        val names = RegionalNames.additions(primaryText, nativeName, if (extraChinese) chinese else null)
        if (names.isEmpty()) return primaryText
        val suffix = RegionalNames.suffix(names, parentheses)
        return if (primaryText.endsWith(suffix)) primaryText else primaryText + suffix
    }

    fun refreshPreferences(context: android.content.Context) {
        parentheses = LyricsPreference.regionalParentheses(context)
        extraChinese = LyricsPreference.extraChineseName(context)
        enabled = LyricsPreference.mediaTitleTranslationEnabled(context)
        artistReading = LyricsPreference.mediaArtistReading(context)
        offlineFallbackEnabled = LyricsPreference.mediaTitleOfflineFallback(context)
        if (catalog != null) mainHandler.post {
            catalog?.onSettingsChanged()
            synchronized(viewStates) { viewStates.values.forEach { it.translationStarted = false; it.chinese = null } }
            refreshVisible()
        }
    }

    // Run after both labels have been bound. A recycled row may still have its old ID
    // inside setText, so never apply a stored value directly in the before hook.
    private fun beforeNextDraw(view: TextView, task: Runnable) {
        val observer = view.viewTreeObserver
        if (!observer.isAlive) { mainHandler.post(task); return }
        observer.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                else if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(this)
                if (installed.get() && view.isAttachedToWindow && view.width > 0 &&
                    synchronized(viewStates) { viewStates[view]?.pendingRunnable === task }) {
                    task.run()
                }
                return true
            }
        })
    }

    private fun trackText(view: TextView, raw: String, classification: TargetClassification?) {
        val gen = generationCounter.incrementAndGet()
        synchronized(viewStates) {
            viewStates[view] = BoundState(raw, gen)
        }

        // Defer lookup by one frame tick so sibling title & subtitle finish binding in the same RecyclerView row.
        val target = java.lang.ref.WeakReference(view)
        val runnable = Runnable {
            val current = target.get() ?: return@Runnable
            val role = classify(current, current.id) ?: classification ?: return@Runnable
            processDeferred(current, raw, gen, role)
        }
        synchronized(viewStates) {
            val state = viewStates[view]
            if (state != null && state.generation == gen) {
                state.pendingRunnable = runnable
            }
        }
        view.addOnAttachStateChangeListener(attachment)
        if (view.isAttachedToWindow) {
            if (catalog?.ready(view) == true) beforeNextDraw(view, runnable)
            else mainHandler.post(runnable)
        }
    }

    private fun renderBoundRow(root: View) {
        if (!enabled || !root.isAttachedToWindow) return
        fun render(view: View, depth: Int) {
            if (view is TextView) {
                if (view.id == idTitle && (root.id == idCollectionListItem || hasAncestorId(view, idCollectionListItem)) &&
                    synchronized(viewStates) { viewStates[view]?.rawText != view.text?.toString() }) {
                    val raw = view.text?.toString().orEmpty()
                    if (raw.isNotBlank()) trackText(view, raw, TargetClassification(MediaTextRole.SONG, false, idSubtitle, false))
                }
                val state = synchronized(viewStates) { viewStates[view] }
                if ((state == null || state.rawText != view.text.toString()) && view.text.isNotBlank()) {
                    classify(view, view.id)?.let { trackText(view, view.text.toString(), it) }
                }
                val task = synchronized(viewStates) { viewStates[view]?.pendingRunnable } ?: return
                mainHandler.removeCallbacks(task)
                task.run()
            } else if (view is ViewGroup && depth < 5) {
                for (i in 0 until view.childCount) render(view.getChildAt(i), depth + 1)
            }
        }
        render(root, 0)
    }

    private fun refreshVisible() {
        scheduleStandaloneRefresh()
        val states = synchronized(viewStates) { viewStates.entries.map { it.key to it.value } }
        states.forEach { (view, state) ->
            if (!enabled) clearDisplay(view)
            if (enabled && view.isAttachedToWindow && view.isShown) {
                state.pendingRunnable?.run()
            }
        }
    }

    fun profile() = catalog?.profile() ?: "等待读取 AM++ 地区"

    fun regionalCacheSize() = catalog?.cacheSize() ?: 0
    fun clearRegionalCache() = catalog?.clearCache()

    fun cacheHitCount(): Int = translator?.cache?.hitCount() ?: 0

    fun clearCache() {
        translator?.cache?.clear()
    }

    fun close() {
        if (!installed.compareAndSet(true, false)) return
        runCatching { hookHandle?.close() }
        hookHandle = null
        runCatching { standaloneHookHandle?.close() }
        standaloneHookHandle = null
        standaloneRefreshHandle = null
        standaloneRefreshPending = false
        CatalogLyricNames.provider = null
        catalog?.close()
        catalog = null
        mainHandler.removeCallbacksAndMessages(null)
        val tracked = synchronized(viewStates) { viewStates.keys.toList() }
        val restore = Runnable { tracked.forEach(::clearDisplay) }
        if (Looper.myLooper() == Looper.getMainLooper()) restore.run() else mainHandler.post(restore)
        synchronized(viewStates) {
            viewStates.keys.forEach { it.removeOnAttachStateChangeListener(attachment) }
            viewStates.values.forEach { it.pendingRunnable?.let(mainHandler::removeCallbacks) }
            viewStates.clear()
        }
        translator?.close()
        translator = null
        appRef = null
    }

    private fun processDeferred(
        view: TextView,
        raw: String,
        gen: Long,
        classification: TargetClassification,
    ) {
        if (!enabled || !view.isAttachedToWindow) return
        val currentState = synchronized(viewStates) { viewStates[view] } ?: return
        if (currentState.generation != gen || currentState.rawText != raw || view.text.toString() != raw) return

        val siblingRaw = readSiblingRawText(view, classification.siblingSubtitleId)
        val headerField = isHeader(view.id)

        // Refine role for search rows where subtitle is literally "艺人" / "Artist".
        val effectiveRole = if (!classification.isSubtitleField &&
            classification.role == MediaTextRole.SONG &&
            MediaMetadataTranslationPolicy.isArtistRowSubtitle(siblingRaw)
        ) {
            MediaTextRole.ARTIST
        } else {
            classification.role
        }

        val segment = if (classification.isSubtitleField) {
            MediaMetadataTranslationPolicy.extractSubtitleSegment(raw, regional = true) ?: return clearDisplay(view)
        } else null

        val queryTarget = segment?.core ?: raw
        val artistContext = if (effectiveRole == MediaTextRole.SONG) {
            MediaMetadataTranslationPolicy.extractArtistContext(siblingRaw).ifBlank {
                catalog?.songArtist(view).orEmpty()
            }
        } else {
            // Keep the paired title available even if the song already has a translation.
            val pairedId = when (view.id) {
                idCollectionHeaderArtist -> idCollectionHeaderTitle
                idSubtitle, idArtist -> idTitle
                idSubtitleView -> idTitleView
                idSubtitleD2 -> idTitleGridD2
                idSubtitleE -> idTitleGridE
                idMiniPlayerArtist, idMiniPlayerSubtitle -> idMiniPlayerTitle
                else -> 0
            }
            readSiblingRawText(view, pairedId).orEmpty().trim()
        }

        val isSong = effectiveRole == MediaTextRole.SONG
        val credit = if (headerField) null else catalog?.get(view, classification.isPlayerSurface,
            if (isSong) queryTarget else artistContext, if (isSong) artistContext else queryTarget)
        // AM++ owns the leading text, including any later host-side correction.
        val trusted = pairedCredit(credit, queryTarget, artistContext, isSong)
        currentState.nativeName = RegionalNames.different(queryTarget, catalog?.companionName(trusted, isSong))
        val lookupContext = if (isSong && artistContext.isBlank()) trusted?.artist.orEmpty() else artistContext
        val id = if (headerField) null else catalog?.boundId(view)
        if (currentState.lastId != id || currentState.pairedContext != lookupContext) {
            currentState.requestVersion++
            currentState.pairedContext = lookupContext
            currentState.lastId = id
            currentState.translationStarted = false
            currentState.chinese = null
            currentState.artistCacheKey = null
        }
        // A recycled row can retain the previous song ID. Artist labels must match by name.
        if (extraChinese && !isSong) {
            catalog?.knownArtist(queryTarget)?.let {
                currentState.requestVersion++
                currentState.translationStarted = false
                currentState.artistCacheKey = null
                currentState.chinese = it
                renderNames(view, currentState, segment)
                return
            }
        }
        if (extraChinese && isSong && id != null) {
            val stored = catalog?.knownTitle(queryTarget, lookupContext)
            if (stored != null) {
                currentState.requestVersion++
                currentState.translationStarted = false
                // Commit a complete line once. Higher-ranked results are kept for the next bind.
                if (currentState.chinese != stored.text) {
                    currentState.chinese = stored.text
                    currentState.artistCacheKey = null
                }
                renderNames(view, currentState, segment)
                return
            }
        }
        val search = when {
            !extraChinese -> null
            MediaMetadataTranslationPolicy.isEligibleForTranslation(queryTarget, effectiveRole) -> queryTarget
            else -> currentState.nativeName?.takeIf {
                MediaMetadataTranslationPolicy.isEligibleForTranslation(it, effectiveRole)
            }
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (currentState.searchName != search ||
            (currentState.translationStarted && currentState.chinese == null && now - currentState.requestAt >= 30_000L)) {
            currentState.requestVersion++
            currentState.searchName = search
            currentState.translationStarted = false
            currentState.artistCacheKey = null
            currentState.chinese = null
        }
        if (search == null && extraChinese) {
            currentState.chinese = when {
                !isSong -> catalog?.knownArtist(queryTarget)
                offlineFallbackEnabled -> MediaMetadataTranslationPolicy.localTitle(queryTarget)
                else -> null
            }
        }
        if (search == null || currentState.translationStarted) {
            renderNames(view, currentState, segment)
            return
        }
        currentState.requestAt = now
        val version = ++currentState.requestVersion
        currentState.translationStarted = true

        if (effectiveRole == MediaTextRole.ARTIST) {
            synchronized(viewStates) {
                val st = viewStates[view]
                if (st != null && st.generation == gen) {
                    st.artistCacheKey = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, search)
                    st.segment = segment
                }
            }
        }

        // Check cache again now that we have the fresh sibling artist context!
        val cached = translator?.cachedHit(effectiveRole, search, lookupContext)
        currentState.chinese = cached?.takeIf { !MediaMetadataTranslationPolicy.containsKana(it) }
            ?: if (!isSong && artistReading) MediaMetadataTranslationPolicy.artistReading(search) else null
        renderNames(view, currentState, segment)
        if (cached != null && translator?.needsUpgrade(effectiveRole, search, lookupContext) != true) return
        val target = java.lang.ref.WeakReference(view)
        translator?.resolveAsync(
            role = effectiveRole,
            rawText = search,
            artistContext = lookupContext,
            offlineFallbackEnabled = offlineFallbackEnabled,
            isStillVisible = {
                val current = target.get()
                current != null && enabled && extraChinese && current.isAttachedToWindow && synchronized(viewStates) {
                    val st = viewStates[current]
                    st != null && st.generation == gen && st.requestVersion == version && st.rawText == raw
                }
            },
        ) { translated ->
            mainHandler.post {
                val current = target.get() ?: return@post
                if (synchronized(viewStates) { viewStates[current]?.requestVersion } != version) return@post
                if (!headerField && catalog?.boundId(current) != id) return@post
                if (isSong && readSiblingRawText(current, classification.siblingSubtitleId) != siblingRaw) return@post
                applyOnMainThread(current, raw, gen, translated, segment)
            }
        }
    }

    private fun broadcastArtistTranslation(artistKey: String, translated: String) {
        if (!enabled || !extraChinese || translator?.cache?.getHit(artistKey) != translated) return
        val targets = synchronized(viewStates) {
            viewStates.entries.mapNotNull { (view, st) ->
                if (st.artistCacheKey == artistKey && view.isAttachedToWindow) {
                    Triple(view, st.rawText to st.generation, st.segment)
                } else null
            }
        }
        for ((view, rawAndGen, seg) in targets) {
            applyOnMainThread(view, rawAndGen.first, rawAndGen.second, translated, seg)
        }
    }

    private fun applyOnMainThread(
        view: TextView,
        raw: String,
        gen: Long,
        translated: String,
        segment: SubtitleSegment?,
    ) {
        if (!enabled || !view.isAttachedToWindow) return
        val currentState = synchronized(viewStates) { viewStates[view] } ?: return
        if (currentState.generation != gen || currentState.rawText != raw || view.text.toString() != raw) return
        if (currentState.lastId != null && currentState.lastId != catalog?.boundId(view)) return

        if (!extraChinese || !currentState.translationStarted ||
            MediaMetadataTranslationPolicy.containsKana(translated) ||
            MediaMetadataTranslationPolicy.containsHangul(translated) ||
            !MediaMetadataTranslationPolicy.containsHanzi(translated)) return
        currentState.chinese = translated
        renderNames(view, currentState, segment)
    }

    private fun renderNames(view: TextView, state: BoundState, segment: SubtitleSegment?) {
        val primary = segment?.core ?: state.rawText
        val reading = if (extraChinese && artistReading && state.artistCacheKey != null &&
            state.chinese == null && state.nativeName == null && catalog?.waiting(view) != true)
            MediaMetadataTranslationPolicy.artistReading(primary) else null
        val names = RegionalNames.additions(primary, state.nativeName, if (extraChinese) state.chinese ?: reading else null)
        if (names.isEmpty()) clearDisplay(view) else showDisplay(view, state.rawText, names, segment, primary)
    }

    // Decoration stays out of TextView.getText(), so AM++ sees its own unmodified
    // value when diffing a recycled row. Repeated bindings reuse the same transform.
    internal class Decoration(
        val original: android.text.method.TransformationMethod?,
        val raw: String,
        val display: CharSequence,
        val player: Boolean = false,
        val marquee: NativeMarquee? = null,
    ) : android.text.method.TransformationMethod {
        override fun getTransformation(source: CharSequence?, view: View?): CharSequence? {
            val base = original?.getTransformation(source, view) ?: source ?: return null
            if (source.toString() != raw || base.isEmpty() || base.length != raw.length || view !is TextView) return base
            // CustomTextView uses layout line offsets to slice getText() during pre-draw.
            // Keep every offset in the original string and only replace the painted glyphs.
            return SpannableString(base).apply {
                setSpan(RegionSpan(view, display, player), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        override fun onFocusChanged(view: View?, sourceText: CharSequence?, focused: Boolean,
            direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
            original?.onFocusChanged(view, sourceText, focused, direction, previouslyFocusedRect)
        }
    }

    // Keep AM's TextView, its single-line transformation and its frame clock.
    // Mini-player variants use END instead of MARQUEE. Restore their defaults on reuse.
    internal class NativeMarquee(view: TextView) {
        private val mode = view.ellipsize
        private val repeat = view.marqueeRepeatLimit
        private val scrolling = view.isHorizontallyScrollable
        private val selected = view.isSelected
        private val fade = view.isHorizontalFadingEdgeEnabled

        fun applyTo(view: TextView) {
            if (!view.isHorizontallyScrollable) view.setHorizontallyScrolling(true)
            if (view.ellipsize != TextUtils.TruncateAt.MARQUEE) view.ellipsize = TextUtils.TruncateAt.MARQUEE
            view.marqueeRepeatLimit = -1
            view.isHorizontalFadingEdgeEnabled = true
            if (!view.isSelected) view.isSelected = true
        }

        fun restore(view: TextView) {
            if (!selected && view.isSelected) view.isSelected = false
            view.marqueeRepeatLimit = repeat
            if (view.ellipsize != mode) view.ellipsize = mode
            if (view.isHorizontallyScrollable != scrolling) view.setHorizontallyScrolling(scrolling)
            view.isHorizontalFadingEdgeEnabled = fade
        }
    }

    internal class RegionSpan(view: TextView, val label: CharSequence,
        private val player: Boolean = false) : ReplacementSpan() {
        private val owner = java.lang.ref.WeakReference(view)
        private var layout: StaticLayout? = null
        private var layoutWidth = 0
        private var paintSize = 0f
        private var paintColor = 0
        private var typeface: android.graphics.Typeface? = null

        private fun width(): Int {
            val view = owner.get() ?: return 0
            return (view.width - view.compoundPaddingLeft - view.compoundPaddingRight).coerceAtLeast(0)
        }

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) paint.getFontMetricsInt(fm)
            val desired = kotlin.math.ceil(Layout.getDesiredWidth(label, TextPaint(paint))).toInt().coerceAtLeast(1)
            // The parent constrains the viewport. Clamping the span here makes
            // TextView.canMarquee() see a line that never overflows.
            if (player) return desired
            val available = width()
            return if (available > 0) minOf(desired, available) else desired
        }

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
            top: Int, y: Int, bottom: Int, paint: Paint) {
            val available = width()
            if (available <= 0) return
            var line = layout
            if (line == null || layoutWidth != available || paintSize != paint.textSize ||
                paintColor != paint.color || typeface !== paint.typeface) {
                val tp = TextPaint(paint)
                val clipped = if (player) label else TextUtils.ellipsize(label, tp, available.toFloat(), TextUtils.TruncateAt.END)
                val lineWidth = if (player) kotlin.math.ceil(Layout.getDesiredWidth(label, tp)).toInt().coerceAtLeast(1) else available
                line = StaticLayout.Builder.obtain(clipped, 0, clipped.length, tp, lineWidth)
                    .setIncludePad(false).setMaxLines(1).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                layout = line
                layoutWidth = available
                paintSize = paint.textSize
                paintColor = paint.color
                typeface = paint.typeface
            }
            if (line.lineCount == 0) return
            val save = canvas.save()
            try {
                canvas.translate(x, (y - line.getLineBaseline(0)).toFloat())
                line.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }

    private fun clearDisplay(view: TextView) {
        synchronized(viewStates) { viewStates[view]?.shown = null }
        val old = view.transformationMethod as? Decoration ?: return
        applying.set(true)
        try {
            old.marquee?.restore(view)
            view.transformationMethod = old.original
        } finally { applying.set(false) }
    }

    private fun showDisplay(view: TextView, raw: String, name: String, segment: SubtitleSegment?, primary: String = segment?.core ?: raw) {
        if (view.text?.toString() != raw || view.isTextSelectable) return
        if (view.width <= 0) {
            val task = synchronized(viewStates) { viewStates[view]?.pendingRunnable } ?: return
            beforeNextDraw(view, task)
            return
        }
        val old = view.transformationMethod
        val state = synchronized(viewStates) { viewStates[view] } ?: return
        val header = idTextMetadataContainer != 0 && (view.parent as? View)?.id == idTextMetadataContainer
        val player = header || classify(view, view.id)?.isPlayerSurface == true
        val key = primary + RegionalNames.suffix(name, parentheses)
        if (old is Decoration && old.player == player && old.raw == raw && state.shown == key) return
        state.shown = key
        val styled = buildStyledText(view, primary, name, segment)
        if (old is Decoration && old.player == player && old.raw == raw && android.text.TextUtils.equals(old.display, styled)) return
        val base = if (old is Decoration) old.original else old
        applying.set(true)
        try {
            val previous = (old as? Decoration)?.marquee
            if (!player) previous?.restore(view)
            val marquee = if (player) previous ?: NativeMarquee(view) else null
            marquee?.applyTo(view)
            view.transformationMethod = Decoration(base, raw, styled, player, marquee)
        } finally { applying.set(false) }
    }

    private fun buildStyledText(
        view: TextView,
        raw: String,
        translated: String,
        segment: SubtitleSegment?,
    ): CharSequence {
        val baseColor = view.currentTextColor
        val mutedAlpha = (Color.alpha(baseColor) * 0.68f).toInt().coerceIn(80, 220)
        val mutedColor = Color.argb(mutedAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

        val builder = SpannableStringBuilder()
        builder.append(segment?.prefix.orEmpty()).append(raw)
        val start = builder.length
        builder.append(RegionalNames.suffix(translated, parentheses))
        if (builder.length > start) {
            builder.setSpan(RelativeSizeSpan(if (segment == null) 0.86f else 0.88f), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(ForegroundColorSpan(mutedColor), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        builder.append(segment?.suffix.orEmpty())
        return builder
    }

    private fun readSiblingRawText(view: TextView, siblingId: Int): String? {
        if (siblingId == 0) return null
        var parent = view.parent as? ViewGroup ?: return null
        repeat(3) {
            if (parent is android.widget.AbsListView || parent.javaClass.name.contains("RecyclerView")) return null
            val sibling = parent.findViewById<View>(siblingId) as? TextView
            if (sibling != null && sibling !== view && sibling.visibility == View.VISIBLE) {
                val state = synchronized(viewStates) { viewStates[sibling] }
                val visible = sibling.text?.toString()
                return if (state != null && state.shown == visible) state.rawText else visible
            }
            if (parent.id == idCollectionListItem) return null
            parent = parent.parent as? ViewGroup ?: return null
        }
        return null
    }

    private fun classify(view: TextView, id: Int): TargetClassification? {
        // Unique, unambiguous IDs first (O(1), no parent traversal needed!)
        when (id) {
            idMiniPlayerTitle -> return TargetClassification(
                role = MediaTextRole.SONG,
                isPlayerSurface = true,
                siblingSubtitleId = if (hasAncestorOrSibling(view, idMiniPlayerContent)) idMiniPlayerArtist else idMiniPlayerSubtitle,
                isSubtitleField = false,
            )
            idMiniPlayerArtist, idMiniPlayerSubtitle -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = true,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idArtistName, idArtistTitle -> return TargetClassification(MediaTextRole.ARTIST, false, 0, false)
            idCollectionHeaderTitle -> return TargetClassification(
                role = MediaTextRole.SONG,
                isPlayerSurface = false,
                siblingSubtitleId = idCollectionHeaderArtist,
                isSubtitleField = false,
            )
            idCollectionHeaderArtist -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = false,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idTitleView -> return TargetClassification(
                role = MediaTextRole.SONG,
                isPlayerSurface = false,
                siblingSubtitleId = idSubtitleView,
                isSubtitleField = false,
            )
            idSubtitleView -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = false,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idGridACSubtitle -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = false,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idTitleGridD2 -> return TargetClassification(
                role = MediaTextRole.SONG,
                isPlayerSurface = false,
                siblingSubtitleId = idSubtitleD2,
                isSubtitleField = false,
            )
            idSubtitleD2 -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = false,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idTitleGridE -> return TargetClassification(
                role = MediaTextRole.SONG,
                isPlayerSurface = false,
                siblingSubtitleId = idSubtitleE,
                isSubtitleField = false,
            )
            idSubtitleE -> return TargetClassification(
                role = MediaTextRole.ARTIST,
                isPlayerSurface = false,
                siblingSubtitleId = 0,
                isSubtitleField = true,
            )
            idArtist -> {
                if (hasAncestorId(view, idHistoryItemContainer)) {
                    return TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
                return null
            }
        }

        // Shared IDs (`title`, `subtitle`) MUST verify their enclosing media row/card container
        // so we never touch buttons, action sheets, dialogs, or settings screens.
        if (id == idTitle || id == idSubtitle) {
            val parent = view.parent as? ViewGroup ?: return null
            val grandParent = parent.parent as? ViewGroup
            val pId = parent.id
            val gpId = grandParent?.id ?: View.NO_ID

            // 1. Playlist / Album / Chart track rows (`collection_list_item`)
            if (pId == idCollectionListItem || gpId == idCollectionListItem || hasAncestorId(view, idCollectionListItem)) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            // 2. Up Next Queue & History rows
            if (pId == idUpnextItemContainer || gpId == idUpnextItemContainer) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            if (pId == idHistoryItemContainer || gpId == idHistoryItemContainer) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idArtist, isSubtitleField = false)
                } else null
            }
            // 3. Library items (`small_list_d_item`)
            if (pId == idSmallListDItem || gpId == idSmallListDItem || (grandParent?.parent as? ViewGroup)?.id == idSmallListDItem) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            // 4. Full Player (`music_player.xml` -> `player_container`)
            if (pId == idPlayerContainer || gpId == idPlayerContainer ||
                (idFullPlayerSongImage != 0 && parent.findViewById<View>(idFullPlayerSongImage) != null)
            ) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = true, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = true, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            // 5. Search result rows (`search_list_a.xml`: has eyebrow / secondary_subtitle / dancing_bar)
            if ((idEyebrow != 0 && parent.findViewById<View>(idEyebrow) != null) ||
                (idSecondarySubtitle != 0 && parent.findViewById<View>(idSecondarySubtitle) != null) ||
                (idDancingBar != 0 && parent.findViewById<View>(idDancingBar) != null)
            ) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            // 6. Recommended song rows (`ep_recommended_song.xml`)
            if ((idSelectTrackCheckbox != 0 && parent.findViewById<View>(idSelectTrackCheckbox) != null) ||
                (idArtworkArea != 0 && parent.findViewById<View>(idArtworkArea) != null)
            ) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
            // 7. Grid A/C cards (`grid_a_c.xml`)
            if (id == idTitle && idGridACSubtitle != 0 && parent.findViewById<View>(idGridACSubtitle) != null) {
                return TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idGridACSubtitle, isSubtitleField = false)
            }
            // 8. Artist list rows (`ep_room_artist_list_item.xml`: artwork + list_favorite_icon_status, no subtitle)
            if (id == idTitle &&
                idArtwork != 0 && parent.findViewById<View>(idArtwork) != null &&
                idListFavoriteIconStatus != 0 && parent.findViewById<View>(idListFavoriteIconStatus) != null &&
                (idSubtitle == 0 || parent.findViewById<View>(idSubtitle) == null)
            ) {
                return TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = false)
            }
            // 9. Artist page "Top Songs" / lockup rows & Epoxy MediaEntity rows (artwork + title + subtitle,
            //    or a row already bound to a verified numeric Apple Music catalog ID by EarlyRowBinding).
            val hasArtworkContainer = (idArtwork != 0 && (parent.findViewById<View>(idArtwork) != null || grandParent?.findViewById<View>(idArtwork) != null)) ||
                (idArtworkView != 0 && (parent.findViewById<View>(idArtworkView) != null || grandParent?.findViewById<View>(idArtworkView) != null)) ||
                (idArtworkArea != 0 && grandParent?.findViewById<View>(idArtworkArea) != null)
            val hasSubtitleSibling = idSubtitle != 0 && (parent.findViewById<View>(idSubtitle) != null || grandParent?.findViewById<View>(idSubtitle) != null)
            if ((hasArtworkContainer && hasSubtitleSibling) || catalog?.boundId(view) != null) {
                return if (id == idTitle) {
                    TargetClassification(MediaTextRole.SONG, isPlayerSurface = false, siblingSubtitleId = idSubtitle, isSubtitleField = false)
                } else {
                    TargetClassification(MediaTextRole.ARTIST, isPlayerSurface = false, siblingSubtitleId = 0, isSubtitleField = true)
                }
            }
        }
        return null
    }

    private fun hasAncestorId(view: View, targetId: Int): Boolean {
        if (targetId == 0) return false
        var cur = view.parent as? View
        repeat(4) {
            if (cur == null) return false
            if (cur!!.id == targetId) return true
            cur = cur!!.parent as? View
        }
        return false
    }

    private fun hasAncestorOrSibling(view: View, targetId: Int): Boolean = hasAncestorId(view, targetId)

    private fun isWatchedId(id: Int): Boolean {
        val ids = watchedIds
        for (i in ids.indices) {
            if (ids[i] == id) return true
        }
        return false
    }

    private fun resolveIds(app: Application) {
        val res = app.resources
        val pkg = app.packageName
        fun id(name: String): Int = res.getIdentifier(name, "id", pkg)

        idTitle = id("title")
        idSubtitle = id("subtitle")
        idArtist = id("artist")
        idTitleView = id("titleView")
        idSubtitleView = id("subtitleView")
        idGridACSubtitle = id("grid_a_c_subtitle")
        idTitleGridD2 = id("title_grid_d2")
        idSubtitleD2 = id("subtitle_d2")
        idTitleGridE = id("title_grid_e")
        idSubtitleE = id("subtitle_e")
        idArtistName = id("artist_name")
        idArtistTitle = id("artist_title")
        idCollectionHeaderTitle = id("collection_header_title")
        idCollectionHeaderArtist = id("collection_header_artist")
        idTextMetadataContainer = id("text_metadata_container")
        idMiniPlayerTitle = id("mini_player_title")
        idMiniPlayerArtist = id("mini_player_artist")
        idMiniPlayerSubtitle = id("mini_player_subtitle")

        idCollectionListItem = id("collection_list_item")
        idUpnextItemContainer = id("upnext_item_container")
        idHistoryItemContainer = id("history_item_container")
        idSmallListDItem = id("small_list_d_item")
        idCollectionPageHeader = id("collection_page_header")
        idPlayerContainer = id("player_container")
        idMiniPlayerContent = id("mini_player_content")
        idCurrentPlayerItem = id("current_player_item")
        idSwipingGridAStandard = id("swiping_grid_a_standard_container")
        idSwipingGridACatalog = id("swiping_grid_a_catalog_only_container")
        idGridD2Container = id("grid_d2_container")
        idSelectTrackCheckbox = id("select_track_checkbox")
        idArtworkArea = id("artwork_area")
        idArtwork = id("artwork")
        idArtworkView = id("artwork_view")
        idEyebrow = id("eyebrow")
        idSecondarySubtitle = id("secondary_subtitle")
        idDancingBar = id("dancing_bar")
        idListFavoriteIconStatus = id("list_favorite_icon_status")
        idFullPlayerSongImage = id("fullplayerSongImage")

        watchedIds = listOf(
            idTitle, idSubtitle, idArtist,
            idTitleView, idSubtitleView, idGridACSubtitle,
            idTitleGridD2, idSubtitleD2, idTitleGridE, idSubtitleE,
            idCollectionHeaderTitle, idCollectionHeaderArtist, idArtistName, idArtistTitle,
            idMiniPlayerTitle, idMiniPlayerArtist, idMiniPlayerSubtitle,
        ).filter { it != 0 }.distinct().toIntArray()
    }
}
