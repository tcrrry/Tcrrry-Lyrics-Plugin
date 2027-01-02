package com.tcrrry.lyrics.engine.hook

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.tcrrry.lyrics.engine.config.TargetConfigClient
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsFilePolicy
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsFileReader
import com.tcrrry.lyrics.engine.model.CustomLyricsEntry
import com.tcrrry.lyrics.engine.model.CustomLyricsSources
import com.tcrrry.lyrics.metadata.amprovider.xposed.MediaMetadataCache
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Apple Music 6.5.0 adapter for user-managed, offline ID -> TTML mappings. */
internal class AppleMusicCustomLyricsTarget(
    private val application: Application,
    private val config: TargetConfigClient,
    private val symbols: TargetSymbolResolver,
    private val currentSong: CurrentSongIdentityCache,
    private val autoLyricsRuntime: AutoLyricsRuntime? = null,
    private val lyricKt: PluginLyricKtBridge? = null,
    private val reconcileSong: ((Any) -> Long?)? = null,
    private val metadataType: Class<*>? = null,
    private val converterMethod: java.lang.reflect.Method? = null,
) : CustomLyricsTarget {
    @Volatile private var hostDocument: HostLyricsDocument? = null
    @Volatile private var enrichedHost: Pair<HostLyricsDocument, HostLyricsDocument>? = null
    private var installedResult: TargetCapabilityInstall? = null
    private val registration = HookRegistrationScope()
    @Synchronized override fun install(): TargetCapabilityInstall {
        installedResult?.let { return it }
        return try {
            installOnce().also { result ->
                if (result is TargetCapabilityInstall.Active) registration.activate()
                else if (result.message.startsWith("Custom lyric I2 replacement installed")) registration.activate()
                else registration.close()
                installedResult = result
            }
        } catch (error: Throwable) { registration.close(); throw error }
    }
    private fun hook(method: java.lang.reflect.Executable, callback: ModernMethodHook): Boolean =
        ModernXposedRuntime.hookMethod(method, callback, registration)
    private fun installOnce(): TargetCapabilityInstall {
        val installMethodResolution = symbols.resolve(AppleMusicSymbols.LyricsInstallMethod)
        val installMethod = installMethodResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(installMethodResolution.summary)
        if (!runCatching {
                installMethod.isAccessible = true
                true
            }.getOrDefault(false)
        ) {
            return TargetCapabilityInstall.Degraded(
                "PlayerLyricsViewFragment.I2 could not be made accessible; " +
                    installMethodResolution.summary,
            )
        }
        val ptrResolution = symbols.resolve(AppleMusicSymbols.SongInfoPtr)
        val ptrClass = ptrResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(ptrResolution.summary)
        val nativeResolution = symbols.resolve(AppleMusicSymbols.SongInfoNative)
        val nativeClass = nativeResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(nativeResolution.summary)
        val parserResolution = symbols.resolve(AppleMusicSymbols.TtmlParserNative)
        val parserClass = parserResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(parserResolution.summary)
        val parseMethodResolution = symbols.resolve(AppleMusicSymbols.TtmlSongInfoFromTtml)
        val parseMethod = parseMethodResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(parseMethodResolution.summary)
        val seam = CurrentItemIdentitySeam(symbols)
        seam.resolve(installMethod)?.let { diagnostic ->
            return TargetCapabilityInstall.Degraded(diagnostic)
        }
        val nativeParser = TtmlNativeParser.create(
            parserClass = parserClass,
            parseMethod = parseMethod,
            ptrClass = ptrClass,
            nativeClass = nativeClass,
        ) ?: return TargetCapabilityInstall.Degraded(
            "TTML native parser surface was unavailable; " +
                listOf(
                    parserResolution.summary,
                    parseMethodResolution.summary,
                    ptrResolution.summary,
                    nativeResolution.summary,
                ).joinToString("; "),
        )
        val parser = OpaqueTtmlParser(nativeParser)
        val timingObservations = TtmlTimingObservationRegistry()
        val parsingReplacement = ThreadLocal<Boolean>()
        val parseReplacement: (String) -> Any? = { ttml ->
            parsingReplacement.set(true)
            try {
                val sanitized = if (com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation.fromTtml(ttml)?.primaryPronunciation == true) {
                    ttml
                } else {
                    TtmlSubtitleTrack.cleanRedundantPronunciation(ttml)
                }
                parser.parse(ChineseLyricsDisplay.render(sanitized,
                    com.tcrrry.lyrics.engine.lyrics.LyricsPreference.simplifiedChinese(application)))
            } finally { parsingReplacement.remove() }
        }
        val nativeText = com.tcrrry.lyrics.metadata.amprovider.xposed.internal.WeakIdentityMap<Any, String>()
        val preparedSource = java.util.concurrent.ConcurrentHashMap<Long, String>()
        val preparedDocument = java.util.concurrent.ConcurrentHashMap<Long, String>()
        val importedNativeText = java.util.concurrent.ConcurrentHashMap<Long, String>()
        NativeLyricsAuxiliaryControls.documentFallback = { ptr -> parser.documentOf(ptr) ?: nativeText[ptr] }
        registration.onClose {
            preparedDocument.clear()
            importedNativeText.clear()
            NativeLyricsAuxiliaryControls.documentFallback = null
        }
        val nativeEnrichment = FallbackLyricsTranslation(application,
            isCurrent = { id -> registration.isActive && currentSong.current()?.details?.appleMusicId == id })
        val nativePointers = com.tcrrry.lyrics.metadata.amprovider.xposed.internal.WeakIdentityMap<Any, Boolean>()
        val nativeById = java.util.Collections.synchronizedMap(object : java.util.LinkedHashMap<Long, Any>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?) = size > 8
        })
        fun hasImportedLyrics(id: Long): Boolean = importedNativeText.containsKey(id) ||
            currentSong.current()?.takeIf { it.details.appleMusicId == id }?.item
                ?.let { itemString(it, "customLyrics") } != null
        fun preferNative(id: Long): Boolean = NativeLyricsPreferencePolicy.preferNativeBeforeSearch(
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
            CurrentLyricsSourceStatus.selectedSource(application, id),
            nativeById[id]?.let(nativeText::get), hasImportedLyrics(id),
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty())
        fun replacementEnabled(): Boolean =
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(application)

        fun pinned(doc: HostLyricsDocument?): Boolean = doc != null && doc.explicit &&
            doc.pinned(CurrentLyricsSourceStatus.selectedSource(application, doc.id))

        val fileReader = CustomLyricsFileReader { fileId ->
            config.openFile(fileId)?.let { input ->
                runCatching {
                    input.use(CustomLyricsFilePolicy::readBounded)
                }.getOrNull()
            }
        }
        val mainHandler = com.tcrrry.lyrics.plugin.PluginHandler(Looper.getMainLooper())
        var lookupFinished: (Long) -> Unit = {}
        var cacheCheckFinished: (Long, Boolean) -> Unit = { _, _ -> }
        val missingMetadataRetries = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        var activeFragment: WeakReference<Any>? = null
        lateinit var readyReapply: CustomLyricsReadyReapply
        var publishToPage: (Long) -> Unit = { id -> readyReapply.onReplacementPublished(id) }
        var showHostIfPreferredRef: (String?, String?) -> Boolean = { _, _ -> false }
        var retryReadyPage: (Long) -> Unit = {}
        var pageHasReplacement: (Long) -> Boolean = { false }
        val userRefreshes = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val scheduledRefreshes = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val exhaustedLookupIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val configuredManualIds = runCatching {
            config.customLyricsManifest().entries
                .filter { it.enabled && it.source != CustomLyricsSources.AUTO_CACHE }
                .mapTo(mutableSetOf(), CustomLyricsEntry::appleMusicId)
        }.getOrDefault(emptySet())
        val session = CustomLyricsReplacementSession(
            index = CustomLyricsIndexProvider {
                config.customLyricsManifest().entries
                    .filter { it.source != CustomLyricsSources.AUTO_CACHE }
                    .associateBy(CustomLyricsEntry::appleMusicId)
            },
            presentationKey = { "simplified=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.simplifiedChinese(application)}" },
            readTtml = fileReader::read,
            parseTtml = parseReplacement,
            isAlive = parser::isAlive,
            verifyPtr = parser::isValid,
            readAdamId = parser::adamIdOf,
            bindAdamId = parser::bindAdamId,
            onReplacementPublished = { appleMusicId ->
                mainHandler.post { if (registration.isActive) publishToPage(appleMusicId) }
            },
            executor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(1),
                { runnable -> Thread(runnable, "ampp-custom-lyrics").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            ),
            logger = ModernXposedRuntime::log,
        )
        val autoSession = autoLyricsRuntime?.let { runtime ->
            AutoLyricsReplacementSession(
                onLookupFinished = { id, hasReplacement ->
                    mainHandler.post {
                        if (registration.isActive) {
                            lookupFinished(id)
                            if (!hasReplacement) {
                                AuxiliaryLoadDiagnostics.markFinished(application, id)
                            }
                            if (!hasReplacement &&
                                currentSong.current()?.details?.appleMusicId == id &&
                                session.readyReplacementFor(id) == null &&
                                nativeById[id]?.let(parser::isAlive) != true
                            ) {
                                exhaustedLookupIds.add(id)
                                lyricKt?.onLookupExhausted(id)
                            } else if (hasReplacement) {
                                exhaustedLookupIds.remove(id)
                            }
                        }
                    }
                },
                onCacheCheckFinished = { id, hit -> mainHandler.post { if (registration.isActive) cacheCheckFinished(id, hit) } },
                fetchWithExisting = fetch@{ appleMusicId, baseline ->
                    if (!replacementEnabled() || pinned(hostDocument?.takeIf { it.id == appleMusicId })) return@fetch null
                    val policyRevision = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.revision(application)
                    val current = currentSong.current()
                        ?.takeIf { it.details.appleMusicId == appleMusicId }
                    val metadata = MediaMetadataCache.getMetadataById(appleMusicId.toString())
                    val details = current?.details
                    val track = if (details != null || metadata != null) {
                        val item = current?.item
                        DesktopLyricsTrack(
                            appleMusicId = appleMusicId,
                            explicitSource = CurrentLyricsSourceStatus.selectedSource(application, appleMusicId) != null,
                            title = details?.title?.takeIf(String::isNotBlank)
                                ?: item?.let { itemString(it, "getTitle") ?: itemString(it, "getName") }
                                ?: metadata?.title?.takeIf(String::isNotBlank)
                                ?: metadata?.originalTitle.orEmpty(),
                            artist = details?.artist?.takeIf(String::isNotBlank)
                                ?: item?.let { itemString(it, "getArtistName") ?: itemString(it, "getArtist") }
                                ?: metadata?.artist?.takeIf(String::isNotBlank)
                                ?: metadata?.originalArtist.orEmpty(),
                            album = item?.let(::itemAlbum)
                                ?: metadata?.originalAlbum.orEmpty(),
                            durationMs = readPlaybackDurationMs(item) ?: preferredSongDurationMs(metadata?.duration,
                                item?.let { itemNumber(it, "getDuration") }),
                        )
                    } else null
                    if (track == null || track.title.isBlank() || track.artist.isBlank()) {
                        CurrentLyricsSourceStatus.rememberMatchStatus(application, appleMusicId, "等待完整歌曲信息后重试")
                        if (missingMetadataRetries.add(appleMusicId)) {
                            mainHandler.postDelayed({ CurrentLyricsSourceStatus.refreshSilently(appleMusicId) }, 3_000L)
                        }
                    } else missingMetadataRetries.remove(appleMusicId)
                    ModernXposedRuntime.log(
                        "Desktop Lyrics lookup id=$appleMusicId " +
                            "title=${track?.title.orEmpty().take(48)} " +
                            "artist=${track?.artist.orEmpty().take(48)} " +
                            "album=${track?.album.orEmpty().take(48)} " +
                            "durationMs=${track?.durationMs ?: 0L}",
                    )
                    track?.let { CurrentLyricsSourceStatus.rememberMatchInput(application, it) }
                    val selected = CurrentLyricsSourceStatus.selectedSource(application, appleMusicId)
                    val existing = baseline.takeIf { selected == null }
                    val nativeDocument = nativeById[appleMusicId]?.let(nativeText::get)
                    val searched = when {
                        preferNative(appleMusicId) && nativeDocument != null ->
                            nativeEnrichment.enrichWithTrack(appleMusicId, AutoLyricsCandidate("APPLE_NATIVE", nativeDocument), track)
                        selected == LyricsSourceMenuPolicy.AMPP -> null
                        else -> runtime.resolver.fetch(appleMusicId, track)
                    }
                    if (Thread.currentThread().isInterrupted ||
                        !registration.isActive ||
                        currentSong.current()?.details?.appleMusicId != appleMusicId
                    ) {
                        return@fetch null
                    }
                    val latestNativeDocument = nativeById[appleMusicId]?.let(nativeText::get) ?: nativeDocument
                    val resolved = when {
                        NativeLyricsPreferencePolicy.nativeBeatsCandidate(
                            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
                            selected, latestNativeDocument, searched?.source, searched?.ttml,
                            hasImportedLyrics(appleMusicId),
                            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty()) ->
                            nativeEnrichment.enrichWithTrack(appleMusicId, AutoLyricsCandidate("APPLE_NATIVE", latestNativeDocument!!), track)
                        searched != null -> searched
                        latestNativeDocument != null &&
                            NativeLyricsPreferencePolicy.hasContent(latestNativeDocument) &&
                            CurrentLyricsSourceStatus.sourceCycleTicket(appleMusicId) == null ->
                            nativeEnrichment.enrichWithTrack(appleMusicId, AutoLyricsCandidate("APPLE_NATIVE", latestNativeDocument), track)
                        else -> null
                    }
                    if (policyRevision != com.tcrrry.lyrics.engine.lyrics.LyricsPreference.revision(application)) return@fetch null
                    ModernXposedRuntime.log(
                        "Desktop Lyrics lookup result id=$appleMusicId source=${resolved?.source ?: "none"}",
                    )
                    val existingSource = existing?.let(AutoLyricsCachePolicy::readSource)
                    val chosen = if (selected == null && existing != null && existingSource != null &&
                        NativeLyricsPreferencePolicy.retainsExisting(
                            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
                            existingSource, existing, resolved?.source, resolved?.ttml,
                            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty())) {
                        ModernXposedRuntime.log("lyrics retained id=$appleMusicId reason=candidate-not-better old=$existingSource new=${resolved?.source}")
                        AutoLyricsCandidate(existingSource, existing)
                    } else resolved
                    chosen?.let { raw ->
                        val needHistoryEnrich = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.autoCrossSourceSupplement(application) &&
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(application, appleMusicId) == null &&
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.pronunciationSource(application, appleMusicId) == null &&
                            (TtmlSubtitleTrack.subtitleValues(raw.ttml, false).isEmpty() ||
                                TtmlSubtitleTrack.subtitleValues(raw.ttml, true).isEmpty())
                        val candidate = raw.copy(
                            ttml = if (needHistoryEnrich) runtime.cache.enrichFromHistory(appleMusicId, raw.ttml) else raw.ttml,
                        )
                        ModernXposedRuntime.log("lyrics selection id=$appleMusicId selected=$selected candidate=${candidate.source} " +
                            "mode=${TtmlTimingPolicy.metadataOf(candidate.ttml).timingMode} " +
                            "translations=${TtmlSubtitleTrack.subtitleValues(candidate.ttml).size}")

                        val details = currentSong.current()
                            ?.takeIf { it.details.appleMusicId == appleMusicId }
                            ?.details
                        val displayName = listOfNotNull(
                            details?.title?.takeIf(String::isNotBlank),
                            details?.artist?.takeIf(String::isNotBlank),
                        ).joinToString(" - ").ifBlank { null }
                        candidate.copy(displayName = displayName)
                    }
                },
                cache = runtime.cache,
                onTaggedRefreshFinished = { id, success, cycleTicket ->
                    mainHandler.post {
                        val stillCurrent = currentSong.current()?.details?.appleMusicId == id
                        val hostSelected = hostDocument?.let { it.id == id && (pinned(it) ||
                            CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP) } == true
                        val next = if (stillCurrent) CurrentLyricsSourceStatus.continueSourceCycle(
                            application, id, cycleTicket, success || hostSelected) else null
                        if (!stillCurrent) CurrentLyricsSourceStatus.cancelSourceCycle(id)
                        if (next != null) {
                            CurrentLyricsSourceStatus.rememberMatchStatus(application, id, "上一来源暂无结果，正在尝试 $next")
                            android.widget.Toast.makeText(application, "继续尝试 · $next", android.widget.Toast.LENGTH_SHORT).show()
                            if (CurrentLyricsSourceStatus.refresh(id)) return@post
                            CurrentLyricsSourceStatus.cancelSourceCycle(id)
                        }
                        CurrentLyricsSourceStatus.notifyRefreshOutcome(id, success || hostSelected)
                        if (userRefreshes.remove(id) && stillCurrent) {
                            android.widget.Toast.makeText(application,
                                if (!success) "未找到新的可靠歌词，已保留当前歌词"
                                else if (pageHasReplacement(id)) "歌词已更新" else "歌词已准备好，打开歌词页即可查看",
                                android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onCandidatePrepared = { id, candidate ->
                    exhaustedLookupIds.remove(id)
                    preparedSource[id] = candidate.source
                    if (preparedDocument.size >= 8 && !preparedDocument.containsKey(id)) {
                        preparedDocument.keys.firstOrNull()?.let(preparedDocument::remove)
                    }
                    preparedDocument[id] = candidate.ttml
                    CurrentLyricsSourceStatus.rememberMatchStatus(application, id, "歌词已准备好，等待歌词页装载")
                    CurrentLyricsSourceStatus.rememberCandidate(
                        application, id, candidate.source, candidate.ttml,
                    )
                    mainHandler.post {
                        if (registration.isActive && currentSong.current()?.details?.appleMusicId == id) {
                            if (!showHostIfPreferredRef(candidate.source, candidate.ttml)) {
                                lyricKt?.onDocumentReady(id, candidate.ttml)
                                if (lyricKt?.standaloneBridge?.isActive == true) {
                                    CurrentLyricsSourceStatus.rememberCandidate(
                                        application, id, candidate.source, candidate.ttml,
                                    )
                                    CurrentLyricsSourceStatus.recordApplied(
                                        application, id, session.readyReplacementFor(id) != null,
                                    )
                                }
                            }
                        }
                    }
                },
                parseTtml = parseReplacement,
                presentationKey = { "simplified=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.simplifiedChinese(application)}" },
                isAlive = parser::isAlive,
                verifyPtr = parser::isValid,
                readAdamId = parser::adamIdOf,
                bindAdamId = parser::bindAdamId,
                onReplacementPublished = { appleMusicId ->
                    mainHandler.post { if (registration.isActive) {
                        publishToPage(appleMusicId)
                        retryReadyPage(appleMusicId)
                    } }
                },
                // Keep automatic results outside manual mappings so a later
                // Desktop Lyrics lookup can supersede an older fallback.
                publisher = null,
                isAllowed = { appleMusicId ->
                    replacementEnabled() &&
                        appleMusicId !in runtime.suppressedIds &&
                        appleMusicId !in configuredManualIds &&
                        !session.isMapped(appleMusicId) &&
                        session.readyReplacementFor(appleMusicId) == null
                },
                executor = runtime.executor,
                upgradeLineCache = false,
                shouldCacheSource = { source ->
                    source == "APPLE_NATIVE" ||
                        source.startsWith("ampp:") ||
                        source == CustomLyricsSources.AM_LYRICS ||
                        source == CustomLyricsSources.AMLL ||
                        source == CustomLyricsSources.LUNABEAT ||
                        source.startsWith(CustomLyricsSources.DESKTOP_LYRICS)
                },
                logger = { message ->
                    ModernXposedRuntime.log(message)
                    if (message.startsWith("automatic lyrics pointer") || message.startsWith("automatic lyrics native parse failed") ||
                        message.startsWith("automatic lyrics candidate rejected")) {
                        Regex("\\bid=(\\d+)").find(message)?.groupValues?.get(1)?.toLongOrNull()?.let { id ->
                            CurrentLyricsSourceStatus.rememberMatchStatus(application, id, "歌词已找到，Apple Music 装载失败；请重新匹配")
                        }
                    }
                },
            )
        }
        fun currentTrackFor(appleMusicId: Long): DesktopLyricsTrack? {
            val current = currentSong.current()?.takeIf { it.details.appleMusicId == appleMusicId }
            val metadata = MediaMetadataCache.getMetadataById(appleMusicId.toString())
            val details = current?.details
            if (details == null && metadata == null) return null
            val item = current?.item
            return DesktopLyricsTrack(
                appleMusicId = appleMusicId,
                explicitSource = CurrentLyricsSourceStatus.selectedSource(application, appleMusicId) != null,
                title = details?.title?.takeIf(String::isNotBlank)
                    ?: item?.let { itemString(it, "getTitle") ?: itemString(it, "getName") }
                    ?: metadata?.title?.takeIf(String::isNotBlank)
                    ?: metadata?.originalTitle.orEmpty(),
                artist = details?.artist?.takeIf(String::isNotBlank)
                    ?: item?.let { itemString(it, "getArtistName") ?: itemString(it, "getArtist") }
                    ?: metadata?.artist?.takeIf(String::isNotBlank)
                    ?: metadata?.originalArtist.orEmpty(),
                album = item?.let(::itemAlbum) ?: metadata?.originalAlbum.orEmpty(),
                durationMs = readPlaybackDurationMs(item) ?: preferredSongDurationMs(
                    metadata?.duration,
                    item?.let { itemNumber(it, "getDuration") },
                ),
            )
        }
        val hostEnrichmentExecutor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(4),
            { runnable ->
                Thread({
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                    runnable.run()
                }, "ampp-host-enrichment").apply { isDaemon = true }
            },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )
        val normalizedHost = java.util.concurrent.atomic.AtomicReference<Pair<HostLyricsDocument, HostLyricsDocument>?>()
        fun fastPrepareHost(raw: HostLyricsDocument): HostLyricsDocument {
            normalizedHost.get()?.takeIf { it.first == raw }?.let { return it.second }
            val normalized = TtmlSubtitleTrack.cleanRedundantPronunciation(
                TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(raw.ttml),
            )
            val prepared = if (TtmlAuxiliaryOrigins.read(normalized) == null) {
                TtmlAuxiliaryOrigins.original(raw.provenance, normalized).attach(normalized)
            } else normalized
            val result = if (prepared == raw.ttml) raw else raw.copy(ttml = prepared)
            normalizedHost.set(raw to result)
            return result
        }
        fun isReusableCachedHost(
            raw: HostLyricsDocument,
            base: HostLyricsDocument,
            rawTrans: Int,
            rawPron: Int,
            candSource: String?,
            candXml: String,
        ): Boolean {
            if (!AutoLyricsCachePolicy.sameHostSource(candSource, raw.provenance)) return false
            if (AutoLyricsCachePolicy.isEnrichmentIncomplete(candXml)) return false
            if (!AutoLyricsCachePolicy.matchesHostLyrics(candXml, base.ttml)) return false
            val candTrans = TtmlSubtitleTrack.subtitleValues(candXml, false).size
            val candPron = TtmlSubtitleTrack.subtitleValues(candXml, true).size
            if (candTrans < rawTrans || candPron < rawPron) return false
            return AutoLyricsCachePolicy.isEnrichmentExplicitlyComplete(candXml) ||
                candTrans > rawTrans || candPron > rawPron
        }
        fun findReusableCachedHost(raw: HostLyricsDocument): HostLyricsDocument? {
            val cache = autoLyricsRuntime?.cache ?: return null
            val base = fastPrepareHost(raw)
            val rawTrans = TtmlSubtitleTrack.subtitleValues(base.ttml, false).size
            val rawPron = TtmlSubtitleTrack.subtitleValues(base.ttml, true).size
            val memXml = preparedDocument[raw.id]
                ?: autoSession?.readyReplacementFor(raw.id)?.let(parser::documentOf)
            if (memXml != null && cache.matchesCurrentPolicy(raw.id, memXml)) {
                val memSrc = preparedSource[raw.id] ?: AutoLyricsCachePolicy.readSource(memXml)
                if (isReusableCachedHost(raw, base, rawTrans, rawPron, memSrc, memXml)) {
                    return raw.copy(ttml = memXml)
                }
            }
            val diskXml = cache.readValidForCurrentPolicy(raw.id) ?: return null
            val diskSrc = AutoLyricsCachePolicy.readSource(diskXml)
            return if (isReusableCachedHost(raw, base, rawTrans, rawPron, diskSrc, diskXml)) {
                raw.copy(ttml = diskXml)
            } else null
        }
        fun effectiveHost(raw: HostLyricsDocument): HostLyricsDocument =
            enrichedHost?.takeIf { it.first == raw }?.second ?: fastPrepareHost(raw)
        fun preferredHost(id: Long, candidateSource: String? = preparedSource[id], candidateXml: String? =
            autoSession?.readyReplacementFor(id)?.let(parser::documentOf)): HostLyricsDocument? =
            hostDocument?.takeIf { it.id == id && currentSong.current()?.details?.appleMusicId == id &&
                (pinned(it) || !replacementEnabled() || session.readyReplacementFor(id) == null) &&
                it.wins(replacementEnabled(), CurrentLyricsSourceStatus.selectedSource(application, id),
                    candidateSource, candidateXml,
                    com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
                    com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(application)) }?.let(::effectiveHost)
        NativeLyricsAuxiliaryControls.pageDocument = { page ->
            seam.currentItemAdamIdOf(page)?.let { preferredHost(it)?.ttml }
        }
        registration.onClose {
            NativeLyricsAuxiliaryControls.pageDocument = null
            hostEnrichmentExecutor.shutdownNow()
            enrichedHost = null
            CurrentLyricsSourceStatus.activeDocumentProvider = null
            CurrentLyricsSourceStatus.availableHostSourcesProvider = null
            CurrentLyricsSourceStatus.hostDocumentsProvider = null
            CurrentLyricsSourceStatus.hostTaggedDocumentsProvider = null
            CurrentLyricsSourceStatus.currentTrackProvider = null
        }
        fun showHostIfPreferred(
            candidateSource: String? = null,
            candidateXml: String? = null,
        ): Boolean {
            val id = currentSong.current()?.details?.appleMusicId ?: return false
            val host = if (candidateXml != null) {
                preferredHost(id, candidateSource, candidateXml)
            } else {
                preferredHost(id)
            } ?: return false
            lyricKt?.onDocumentReady(id, host.ttml)
            CurrentLyricsSourceStatus.recordHostApplied(application, host)
            return true
        }
        showHostIfPreferredRef = ::showHostIfPreferred
        fun scheduleHostEnrichment(raw: HostLyricsDocument, forceReload: Boolean = false) {
            if (!forceReload) {
                val reusable = findReusableCachedHost(raw)
                if (reusable != null) {
                    val prevXml = enrichedHost?.takeIf { it.first == raw }?.second?.ttml
                    val visualChanged = enrichedHost?.first != raw || prevXml == null ||
                        AutoLyricsCachePolicy.parseIdentity(prevXml) != AutoLyricsCachePolicy.parseIdentity(reusable.ttml)
                    enrichedHost = raw to reusable
                    if (visualChanged) {
                        showHostIfPreferred()
                        activeFragment?.get()?.let(NativeLyricsAuxiliaryControls::forceRebindVisiblePage)
                    }
                    AuxiliaryLoadDiagnostics.markFinished(application, raw.id, reusable.ttml)
                    return
                }
            }
            AuxiliaryLoadDiagnostics.markWorkQueued(raw.id)
            runCatching {
                hostEnrichmentExecutor.execute {
                    if (!registration.isActive || hostDocument != raw || currentSong.current()?.details?.appleMusicId != raw.id) {
                        return@execute
                    }
                    if (!forceReload && preferredHost(raw.id) == null) {
                        return@execute
                    }
                    if (forceReload) nativeEnrichment.invalidate(raw.id)
                    val base = fastPrepareHost(raw)
                    runCatching { NativeLyricsAuxiliaryControls.pageLookupFor(base.ttml) }
                    val enriched = nativeEnrichment.enrichWithTrack(
                        raw.id,
                        AutoLyricsCandidate(raw.provenance, base.ttml),
                        currentTrackFor(raw.id),
                    )
                    val updatedDoc = raw.copy(ttml = enriched.ttml)
                    if (registration.isActive && hostDocument == raw && updatedDoc.ttml != base.ttml) {
                        runCatching { NativeLyricsAuxiliaryControls.pageLookupFor(updatedDoc.ttml) }
                    }
                    if (registration.isActive && hostDocument == raw &&
                        currentSong.current()?.details?.appleMusicId == raw.id &&
                        !AutoLyricsCachePolicy.isEnrichmentIncomplete(updatedDoc.ttml)
                    ) {
                        val stored = runCatching {
                            autoLyricsRuntime?.cache?.writeHostEnriched(raw.id, raw.provenance, updatedDoc.ttml) == true
                        }.getOrDefault(false)
                        if (stored) {
                            ModernXposedRuntime.log("host enrichment cache write id=${raw.id} source=${raw.provenance} bytes=${updatedDoc.ttml.length}")
                            autoLyricsRuntime?.cache?.readValidForCurrentPolicy(raw.id)?.let { persisted ->
                                preparedSource[raw.id] = raw.provenance
                                preparedDocument[raw.id] = persisted
                            }
                        }
                    }
                    mainHandler.post {
                        if (!registration.isActive || hostDocument != raw || currentSong.current()?.details?.appleMusicId != raw.id) {
                            return@post
                        }
                        val prevXml = enrichedHost?.takeIf { it.first == raw }?.second?.ttml
                        val visualChanged = enrichedHost?.first != raw || prevXml == null ||
                            AutoLyricsCachePolicy.parseIdentity(prevXml) != AutoLyricsCachePolicy.parseIdentity(updatedDoc.ttml)
                        enrichedHost = raw to updatedDoc
                        if (visualChanged) {
                            showHostIfPreferred()
                            activeFragment?.get()?.let(NativeLyricsAuxiliaryControls::forceRebindVisiblePage)
                        }
                    }
                }
            }.onFailure {
                AuxiliaryLoadDiagnostics.markFinished(application, raw.id, immediateFailure = "后台补全队列繁忙，请重试")
            }
        }
        lyricKt?.documentOverride = { id, xml ->
            val prepared = autoSession?.readyReplacementFor(id)?.let(parser::documentOf)
            val candidateSource = if (prepared != null) preparedSource[id] else "APPLE_NATIVE"
            val candidateXml = prepared ?: xml
            preferredHost(id, candidateSource, candidateXml)?.let { host ->
                CurrentLyricsSourceStatus.recordHostApplied(application, host)
                host.ttml
            } ?: xml
        }
        val hostSubscription = currentSong.addListener { next ->
            val nextId = next?.details?.appleMusicId
            if (hostDocument?.id != nextId) {
                hostDocument = null
                enrichedHost = null
            } else if (nextId != null && nextId > 0L) {
                hostDocument?.let { active ->
                    if (preferredHost(nextId) != null) {
                        val currentEnriched = enrichedHost?.takeIf { it.first == active }?.second
                        val alreadyComplete = currentEnriched != null &&
                            !AutoLyricsCachePolicy.isEnrichmentIncomplete(currentEnriched.ttml)
                        if (!alreadyComplete) {
                            val reusable = findReusableCachedHost(active)
                            if (reusable != null) {
                                enrichedHost = active to reusable
                                showHostIfPreferred()
                                AuxiliaryLoadDiagnostics.markFinished(application, active.id, reusable.ttml)
                            } else {
                                scheduleHostEnrichment(active)
                            }
                        }
                    }
                }
            }
        }
        registration.onClose {
            hostSubscription.close()
            hostDocument = null
            enrichedHost = null
            lyricKt?.documentOverride = null
        }
        fun acceptHost(document: HostLyricsDocument?) {
            val expectedId = currentSong.current()?.details?.appleMusicId
            val update = Runnable {
                if (registration.isActive && currentSong.current()?.details?.appleMusicId == expectedId) {
                    val nextDoc = document?.takeIf { it.id == currentSong.current()?.details?.appleMusicId }
                    if (hostDocument == nextDoc) return@Runnable
                    val previous = hostDocument
                    val reusable = nextDoc?.let(::findReusableCachedHost)
                    enrichedHost = when {
                        nextDoc == null -> null
                        reusable != null -> nextDoc to reusable
                        enrichedHost?.first == nextDoc -> enrichedHost
                        else -> null
                    }
                    hostDocument = nextDoc
                    if (showHostIfPreferred()) {
                        if (nextDoc != null) {
                            if (reusable != null) {
                                ModernXposedRuntime.log("host enrichment reused disk cache id=${nextDoc.id} source=${nextDoc.provenance}")
                                AuxiliaryLoadDiagnostics.markFinished(application, nextDoc.id, reusable.ttml)
                            } else {
                                scheduleHostEnrichment(nextDoc)
                            }
                        }
                    } else {
                        currentSong.current()?.details?.appleMusicId?.let { id ->
                            if (previous?.id == id && previous.standalone && previous.explicit &&
                                nextDoc == null && replacementEnabled()) autoSession?.ensureRequested(id)
                            publishToPage(id)
                        }
                    }
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) update.run() else mainHandler.post(update)
        }
        val standalone = lyricKt?.standaloneBridge
        if (standalone != null) {
            standalone.hostSelection = { id, doc ->
                if (registration.isActive && currentSong.current()?.details?.appleMusicId == id) {
                    ModernXposedRuntime.log("AM++ standalone selected id=$id source=${doc?.source} manual=${doc?.explicit}")
                    acceptHost(doc)
                }
            }
            registration.onClose { standalone.hostSelection = null }
        }
        if (standalone?.supportsHostSelection != true) {
            HostLyricsDocumentBridge.install(registration, { currentSong.current()?.details?.appleMusicId },
                nativeDocument = { ptr -> nativeText[ptr] },
                isPluginDocument = { xml -> xml.contains("<!--tcrrry-") ||
                    currentSong.current()?.details?.appleMusicId?.let { id ->
                        session.readyReplacementFor(id)?.let(parser::documentOf) == xml ||
                            autoSession?.readyReplacementFor(id)?.let(parser::documentOf) == xml
                    } == true }, deliver = ::acceptHost)
        }
        val readyReplacementFor: (Long) -> Any? = { appleMusicId ->
            if (!replacementEnabled()) {
                parser.unwrap(nativeById[appleMusicId]?.takeIf(parser::isAlive))
            } else {
                parser.unwrap(session.readyReplacementFor(appleMusicId)
                    ?: (if (preferNative(appleMusicId)) {
                        if (preparedSource[appleMusicId] == "APPLE_NATIVE") autoSession?.readyReplacementFor(appleMusicId)
                            ?: nativeById[appleMusicId]?.takeIf(parser::isAlive)
                        else nativeById[appleMusicId]?.takeIf(parser::isAlive)
                    } else null)
                    ?: autoSession?.readyReplacementFor(appleMusicId))
            }
        }
        val isTracking: (Long) -> Boolean = { appleMusicId ->
            replacementEnabled() && (session.isTracking(appleMusicId) || autoSession?.isTracking(appleMusicId) == true)
        }
        val reloadAuxiliaries: (Long) -> Boolean = { id ->
            if (registration.isActive && currentSong.current()?.details?.appleMusicId == id && id > 0L) {
                AuxiliaryLoadDiagnostics.markStarted(id)
                nativeEnrichment.invalidate(id)
                autoLyricsRuntime?.invalidateAuxiliaries?.invoke(id)
                RubyPronunciationRows.clearCache()
                NativeLyricsPronunciationSubtitle.clearCachedSong(id)
                enrichedHost = null
                preparedDocument.remove(id)
                autoLyricsRuntime?.cache?.delete(id)
                val activeHost = hostDocument?.takeIf {
                    it.id == id && (pinned(it) || !replacementEnabled() ||
                        CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP)
                }
                when {
                    activeHost != null -> {
                        scheduleHostEnrichment(activeHost, forceReload = true)
                    }
                    session.isMapped(id) -> {
                        session.ensureRequested(id)
                        publishToPage(id)
                        AuxiliaryLoadDiagnostics.markFinished(
                            application,
                            id,
                            session.readyReplacementFor(id)?.let(parser::documentOf),
                        )
                    }
                    replacementEnabled() && autoSession != null -> {
                        autoSession.refreshCurrent(id)
                    }
                    else -> {
                        val nativeDoc = nativeById[id]?.let(nativeText::get)
                        if (nativeDoc != null) {
                            runCatching {
                                hostEnrichmentExecutor.execute {
                                    if (!registration.isActive || currentSong.current()?.details?.appleMusicId != id) return@execute
                                    val enriched = nativeEnrichment.enrichWithTrack(
                                        id,
                                        AutoLyricsCandidate("APPLE_NATIVE", nativeDoc),
                                        currentTrackFor(id),
                                    )
                                    mainHandler.post {
                                        if (registration.isActive && currentSong.current()?.details?.appleMusicId == id) {
                                            lyricKt?.onDocumentReady(id, enriched.ttml)
                                            CurrentLyricsSourceStatus.recordNativeApplied(application, id, enriched.ttml)
                                            activeFragment?.get()?.let(NativeLyricsAuxiliaryControls::forceRebindVisiblePage)
                                        }
                                    }
                                }
                            }.onFailure {
                                AuxiliaryLoadDiagnostics.markFinished(application, id, immediateFailure = "后台装载队列繁忙，请重试")
                            }
                        } else {
                            AuxiliaryLoadDiagnostics.markFinished(
                                application,
                                id,
                                immediateFailure = "当前歌曲尚未加载歌词，请先打开歌词页后重试",
                            )
                        }
                    }
                }
                mainHandler.post {
                    if (registration.isActive && currentSong.current()?.details?.appleMusicId == id) {
                        activeFragment?.get()?.let(NativeLyricsAuxiliaryControls::forceRebindVisiblePage)
                    }
                }
                true
            } else false
        }
        CurrentLyricsSourceStatus.activeDocumentProvider = { id ->
            preferredHost(id)?.ttml
                ?: session.readyReplacementFor(id)?.let(parser::documentOf)
                ?: autoSession?.readyReplacementFor(id)?.let(parser::documentOf)
                ?: nativeById[id]?.let(nativeText::get)
        }
        CurrentLyricsSourceStatus.currentTrackProvider = ::currentTrackFor
        CurrentLyricsSourceStatus.hostDocumentsProvider = { id ->
            if (id <= 0L) emptyList() else listOfNotNull(
                hostDocument?.takeIf { it.id == id }?.ttml,
                nativeById[id]?.let(nativeText::get),
            ).distinct()
        }
        CurrentLyricsSourceStatus.hostTaggedDocumentsProvider = { id ->
            if (id <= 0L) emptyList() else listOfNotNull(
                hostDocument?.takeIf { it.id == id }?.let { (it.provenance ?: AuxiliarySourcePreference.AMPP) to it.ttml },
                nativeById[id]?.let(nativeText::get)?.let { "APPLE_NATIVE" to it },
            ).distinctBy { it.second }
        }
        CurrentLyricsSourceStatus.availableHostSourcesProvider = { id ->
            if (id <= 0L) emptyList() else buildList {
                val applied = CurrentLyricsSourceStatus.appliedSource(application, id)
                val hostActive = LyricsSourceMenuPolicy.provider(applied) == LyricsSourceMenuPolicy.AMPP
                fun buildSnapshot(
                    label: String,
                    provenance: String,
                    rawTtml: String,
                    explicit: Boolean,
                    active: Boolean,
                ): CurrentLyricsSourceStatus.HostSourceSnapshot {
                    val normalized = TtmlSubtitleTrack.cleanRedundantPronunciation(
                        TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawTtml),
                    )
                    val previewLine = TtmlSubtitleTrack.lines(normalized)
                        .firstOrNull { it.isNotBlank() }
                        .orEmpty()
                    return CurrentLyricsSourceStatus.HostSourceSnapshot(
                        label = label,
                        provenance = provenance,
                        isWordTimed = TtmlTimingPolicy.isWord(normalized),
                        isUntimed = TtmlTimingPolicy.isExplicitlyUntimed(normalized),
                        hasOwnPronunciation = TtmlSubtitleTrack.subtitleValues(normalized, true).isNotEmpty(),
                        hasOwnTranslation = TtmlSubtitleTrack.subtitleValues(normalized, false).isNotEmpty(),
                        previewLine = previewLine,
                        explicit = explicit,
                        active = active,
                    )
                }
                val host = hostDocument?.takeIf { it.id == id }
                if (host != null) {
                    add(
                        buildSnapshot(
                            label = LyricsSourceMenuPolicy.caption(host.provenance),
                            provenance = host.provenance,
                            rawTtml = host.ttml,
                            explicit = host.explicit && !host.standalone,
                            active = applied == host.provenance || (!replacementEnabled() && hostActive) ||
                                (host.source == "am-native" && applied in setOf("APPLE_NATIVE", "Apple Music 原生")),
                        ),
                    )
                }
                val nativeDoc = nativeById[id]?.let(nativeText::get)
                    ?: if (preparedSource[id] == "APPLE_NATIVE")
                        autoSession?.readyReplacementFor(id)?.let(parser::documentOf) else null
                if (nativeDoc != null && host?.provenance != "ampp:am-native" && host?.ttml != nativeDoc) {
                    add(
                        buildSnapshot(
                            label = "AM++ · Apple Music 原生",
                            provenance = "APPLE_NATIVE",
                            rawTtml = nativeDoc,
                            explicit = false,
                            active = applied == "Apple Music 原生" || applied == "APPLE_NATIVE",
                        ),
                    )
                }
            }
        }
        // Only profiles with a complete, audited result contract use this path.
        // Older hosts retain their existing installer adapter, never both at once.
        val resultProfile = (symbols.resolve(AppleMusicSymbols.LyricsViewModel) as? TargetResolution.Found)
            ?.takeIf { it.match == SymbolMatch.VERSION_PROFILE }?.profileId
            ?.let { id -> com.tcrrry.lyrics.host.applemusic.AppleMusicHostProfiles.all.singleOrNull { it.id == id } }
        val pageIdentity = NativeLyricsPageIdentity.resolve(
            installMethod.declaringClass,
            seam,
            currentSong,
            metadataTypeHint = metadataType,
            converterHint = converterMethod,
        )
        fun rememberImportedItem(item: Any, id: Long) {
            val text = itemString(item, "customLyrics")?.takeIf { it.length <= 512_000 } ?: return
            if (importedNativeText[id] == text) return
            if (importedNativeText.size >= 8) importedNativeText.keys.firstOrNull()?.let(importedNativeText::remove)
            importedNativeText[id] = text
            // An earlier metadata-only lookup may already be complete. Retry once
            // when the actual load item first supplies its custom lyrics.
            mainHandler.post { if (registration.isActive && currentSong.current()?.details?.appleMusicId == id)
                CurrentLyricsSourceStatus.refreshSilently(id) }
        }
        lyricKt?.shouldHoldNativeWhileLoading = { id ->
            registration.isActive && replacementEnabled() && !pinned(hostDocument?.takeIf { it.id == id }) &&
                ((autoSession != null && id !in exhaustedLookupIds) ||
                    session.isTracking(id) || autoSession?.isTracking(id) == true ||
                    session.readyReplacementFor(id) != null || autoSession?.readyReplacementFor(id) != null)
        }
        registration.onClose { lyricKt?.shouldHoldNativeWhileLoading = null }
        if (resultProfile?.document?.has("lyricResultSubmission") == true) {
            var bridgeRef: LyricsResultSubmissionBridge? = null
            HostLyricsSubmissionGuard.install(
                scope = registration,
                ownedPointer = {
                    if (!replacementEnabled() || pinned(hostDocument)) null
                    else currentSong.current()?.details?.appleMusicId?.let { id ->
                        parser.unwrap(session.readyReplacementFor(id) ?: autoSession?.readyReplacementFor(id))
                    }
                },
                isPublishing = { replacementEnabled() && !pinned(hostDocument) && bridgeRef?.isPublishingOnCurrentThread() == true },
                secondaryOwnedPointer = { if (!replacementEnabled() || pinned(hostDocument)) null else
                    bridgeRef?.selectedPointerSnapshot()?.takeIf { parser.isAlive(it) && parser.documentOf(it) != null } },
            )
            val installedPointer = installMethod.declaringClass.declaredFields
                .filter { it.type == ptrClass }.singleOrNull()?.apply { isAccessible = true }
            lateinit var resultBridge: LyricsResultSubmissionBridge
            val selectReplacement: (Long, Any?) -> Any? = { id, original ->
                // Register the verified native result, never one of our own parses.
                if (original != null && nativePointers[original] == true) {
                    val previous = nativeById.put(id, original)
                    val changed = previous !== original &&
                        (previous == null || nativeText[previous] != nativeText[original])
                    if (changed && replacementEnabled()) mainHandler.post {
                        val prepared = autoSession?.readyReplacementFor(id)
                        ModernXposedRuntime.log("lyrics native comparison id=$id source=${preparedSource[id]} " +
                            "selected=${CurrentLyricsSourceStatus.selectedSource(application, id)} " +
                            "old=${prepared?.let { parser.documentOf(it) }?.let(TtmlTimingPolicy::metadataOf)?.timingMode} " +
                            "new=${nativeText[original]?.let(TtmlTimingPolicy::metadataOf)?.timingMode} " +
                            "quality=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application)} " +
                            "order=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application)}")
                        val lateNativeFallbackReady = prepared == null &&
                            autoSession?.isTracking(id) != true &&
                            CurrentLyricsSourceStatus.sourceCycleTicket(id) == null &&
                            nativeText[original]?.let(NativeLyricsPreferencePolicy::hasContent) == true
                        if (registration.isActive && replacementEnabled() && currentSong.current()?.details?.appleMusicId == id &&
                            autoSession?.awaitingCachedReplacement(id) != true &&
                            !(prepared != null && preparedSource[id] == "APPLE_NATIVE") &&
                            (lateNativeFallbackReady || NativeLyricsPreferencePolicy.refreshForNativeDocument(
                                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
                                CurrentLyricsSourceStatus.selectedSource(application, id),
                                nativeText[original], hasImportedLyrics(id), preparedSource[id],
                                prepared?.let { parser.documentOf(it)?.let(TtmlTimingPolicy::metadataOf)?.timingMode
                                    ?: timingObservations.metadataOf(parser.unwrap(it))?.timingMode },
                                prepared == null && autoSession?.isTracking(id) == true,
                                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty()))) {
                            ModernXposedRuntime.log("lyrics refresh reason=late-native id=$id previous=${preparedSource[id]}")
                            autoSession?.refreshAutomatically(id)
                        }
                    }
                }
                if (!replacementEnabled()) {
                    original ?: parser.unwrap(nativeById[id]?.takeIf(parser::isAlive))
                } else {
                    val manual = session.replacementFor(id)
                    val native = if (preferNative(id)) {
                        (if (preparedSource[id] == "APPLE_NATIVE") autoSession?.readyReplacementFor(id) else null)
                            ?: nativeById[id]?.takeIf(parser::isAlive)
                    } else null
                    val automatic = if (manual == null && native == null) autoSession?.replacementFor(id) else null
                    if (manual == null && automatic != null) autoSession?.markTakeoverApplied(id)
                    parser.unwrap(manual ?: native ?: automatic)
                }
            }
            resultBridge = LyricsResultSubmissionBridge.create(symbols, registration, currentSong,
                seam::currentItemAdamIdOf, selectReplacement, parser::isAlive, parser::documentOf,
                ModernXposedRuntime::log)
                ?: return TargetCapabilityInstall.Degraded("Native lyric result contract unavailable; original lyrics retained")
            bridgeRef = resultBridge
            resultBridge.awaitingCachedReplacement = { id ->
                replacementEnabled() && autoSession?.awaitingCachedReplacement(id) == true
            }
            resultBridge.pageIdentityReconciler = { fragment ->
                currentSong.current()?.let { snapshot ->
                    seam.currentItemOf(fragment)?.let { item ->
                        pageIdentity?.canonicalIdForItem(fragment, snapshot, item)?.let { rememberImportedItem(item, it) }
                    }
                    pageIdentity?.restoreLibraryAlias(fragment, snapshot)
                } == true
            }
            resultBridge.requestIdentityResolver = { item ->
                val fragment = activeFragment?.get()
                val snapshot = currentSong.current()
                val canonical = if (fragment != null && snapshot != null) pageIdentity?.canonicalIdForItem(fragment, snapshot, item) else null
                val id = canonical ?: seam.detailsOfItem(item)?.appleMusicId
                if (id != null && id == snapshot?.details?.appleMusicId) {
                    rememberImportedItem(item, id)
                }
                canonical
            }
            registration.onClose(resultBridge::close)
            val emptyState = NativeLyricsEmptyState()
            registration.onClose { emptyState.clear() }
            resultBridge.pageContentObserver = { fragment, id, hasContent ->
                if (hasContent || preferredHost(id) != null) emptyState.clear(finished = true)
                else if (currentSong.current()?.details?.appleMusicId == id) {
                    val root = fragment.javaClass.getMethod("getView").invoke(fragment) as? android.view.View
                    if (root != null) emptyState.show(root,
                        NativeLyricsEmptyState.message(currentSong.current()?.details?.title.orEmpty()))
                }
            }
            lookupFinished = resultBridge::onLookupFinished
            cacheCheckFinished = { id, hit -> if (!hit) resultBridge.onCacheCheckFinished(id) }
            // Result submission owns installation; seek/repeat recovery only restarts native playback events.
            NativeLyricsPlaybackRecovery.resolve(installMethod.declaringClass,
                nativeDisplay = { fragment -> lyricKt?.ownsDisplay(fragment) != true }) { fragment ->
                currentSong.current()?.details?.appleMusicId?.takeIf { it > 0L && it == seam.currentItemAdamIdOf(fragment) }
            }?.let { recovery ->
                resultBridge.pageObserver = recovery::watch
                registration.onClose(recovery::close)
            }
            pageHasReplacement = { id ->
                val fragment = activeFragment?.get()
                val installed = runCatching { fragment?.let { installedPointer?.get(it) } }.getOrNull()
                val ready = readyReplacementFor(id)
                val selected = resultBridge.selectedPointerSnapshot()?.takeIf { parser.isAlive(it) && nativePointers[it] != true }
                fragment != null && installedPointer != null && (
                    shouldReportAppliedLyrics(id, seam.currentItemAdamIdOf(fragment), installed, ready) ||
                        shouldReportAppliedLyrics(id, seam.currentItemAdamIdOf(fragment), installed, selected) ||
                        (id > 0L && seam.currentItemAdamIdOf(fragment) == id && installed != null &&
                            nativePointers[installed] != true && ready != null &&
                            parser.documentOf(installed)?.let { it == parser.documentOf(ready) } == true)
                    )
            }
            fun syncResultStatus(fragment: Any) {
                if (showHostIfPreferred()) return
                val id = seam.currentItemAdamIdOf(fragment) ?: return
                if (currentSong.current()?.details?.appleMusicId != id) return
                if (lyricKt?.standaloneBridge?.isActive == true && replacementEnabled()) {
                    val manual = session.readyReplacementFor(id)
                    val auto = autoSession?.readyReplacementFor(id)
                    val ready = manual ?: auto
                    val xml = ready?.let(parser::documentOf)
                    if (xml != null) {
                        if (manual == null) {
                            val src = preparedSource[id]
                                ?: AutoLyricsCachePolicy.readSource(xml)
                                ?: "APPLE_NATIVE"
                            CurrentLyricsSourceStatus.rememberCandidate(application, id, src, xml)
                        }
                        CurrentLyricsSourceStatus.recordApplied(application, id, manual != null)
                        return
                    }
                }
                val installed = runCatching { installedPointer?.get(fragment) }.getOrNull()
                val nativeCandidate = nativeById[id]?.let(parser::unwrap)
                    ?: installed?.takeIf { nativePointers[it] == true }
                val nativeDoc = nativeById[id]?.let(nativeText::get)
                    ?: installed?.takeIf { nativePointers[it] == true }?.let(nativeText::get)
                val nativeRecorded = CurrentLyricsSourceStatus.recordNativeIfInstalled(
                    application, id, id, installed, nativeCandidate, nativeDoc,
                )
                if (!nativeRecorded && pageHasReplacement(id)) {
                    CurrentLyricsSourceStatus.recordApplied(application, id, session.readyReplacementFor(id) != null)
                }
            }
            publishToPage = { id ->
                resultBridge.onReplacementPublished(id)
                val xml = if (currentSong.current()?.details?.appleMusicId == id) {
                    readyReplacementFor(id)?.let(parser::documentOf)?.also { doc ->
                        lyricKt?.onDocumentReady(id, doc)
                    }
                } else null
                // Status observes the installed pointer; publication alone isn't an install,
                // except when the LyricKt overlay renders directly or the fragment isn't attached (e.g. inside Settings).
                if (!showHostIfPreferred()) {
                    val frag = activeFragment?.get()
                    frag?.let(::syncResultStatus)
                    if (currentSong.current()?.details?.appleMusicId == id && xml != null &&
                        (frag == null || !pageHasReplacement(id))) {
                        val manual = session.readyReplacementFor(id) != null
                        if (!manual) {
                            val src = preparedSource[id]
                                ?: AutoLyricsCachePolicy.readSource(xml)
                                ?: "APPLE_NATIVE"
                            CurrentLyricsSourceStatus.rememberCandidate(application, id, src, xml)
                        }
                        CurrentLyricsSourceStatus.recordApplied(application, id, manual)
                    }
                }
            }
            // Ready results are retried by owner/request recovery in the bridge.
            // No manual Fragment installer calls, metadata replay or timing repairs.
            retryReadyPage = {}
            val parserHooked = hook(parseMethod, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ttml = param.args.firstOrNull() as? String ?: return
                    val pointer = param.result ?: return
                    runCatching {
                        timingObservations.record(pointer, TtmlTimingPolicy.metadataOf(ttml), parser.adamIdOf(pointer))
                        if (!parser.isModuleParse() && parsingReplacement.get() != true &&
                            !ttml.contains("<!--tcrrry-") && NativeLyricsPreferencePolicy.hasContent(ttml)) {
                            NativeLyricsPronunciationSubtitle.remember(pointer, ttml)
                            nativePointers[pointer] = true
                            nativeText[pointer] = ttml
                        }
                    }.onFailure { ModernXposedRuntime.log("Native result TTML observation failed", it) }
                }
            })
            if (!hook(installMethod, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.thisObject?.let { fragment ->
                        activeFragment = WeakReference(fragment)
                        reconcileSong?.invoke(fragment)
                            ?: seam.currentItemOf(fragment)?.let { item -> currentSong.bootstrap(item, seam.detailsOfItem(item)) }
                        resultBridge.attach(fragment)
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    param.thisObject?.let { fragment ->
                        val installed = param.args.firstOrNull()
                        val id = seam.currentItemAdamIdOf(fragment) ?: 0L
                        if (installed != null && id > 0L) {
                            val doc = parser.documentOf(installed) ?: nativeText[installed]
                            if (doc != null) NativeLyricsPronunciationSubtitle.rememberForSong(id, installed, doc)
                        }
                        resultBridge.onInstalled(fragment, installed)
                        if (id > 0L) lyricKt?.onInstalled(fragment, id, installed,
                            installed?.let { parser.documentOf(it) ?: nativeText[it] })
                        syncResultStatus(fragment)
                        NativeLyricsAuxiliaryControls.synchronize(fragment)
                    }
                }
            })) return TargetCapabilityInstall.Degraded("Native lyric result installer observation unavailable")
            CurrentLyricsSourceStatus.installPageHandler { fragment ->
                if (installMethod.declaringClass.isInstance(fragment)) {
                    activeFragment = WeakReference(fragment)
                    reconcileSong?.invoke(fragment)
                    resultBridge.attach(fragment)
                    seam.currentItemAdamIdOf(fragment)?.takeIf { currentSong.current()?.details?.appleMusicId == it }?.let { id ->
                        val alreadyInstalled = installedPointer?.get(fragment)
                        if (!replacementEnabled()) {
                            val native = nativeById[id]?.takeIf(parser::isAlive)?.let(parser::unwrap)
                            if (native != null && alreadyInstalled !== native) publishToPage(id)
                            else NativeLyricsAuxiliaryControls.synchronize(fragment)
                            return@let
                        }
                        session.ensureRequested(id)
                        val ready = session.readyReplacementFor(id) ?: autoSession?.readyReplacementFor(id)
                        if (ready == null) autoSession?.ensureRequested(id)
                        if (alreadyInstalled != null && alreadyInstalled === parser.unwrap(ready)) {
                            NativeLyricsAuxiliaryControls.synchronize(fragment)
                        } else {
                            publishToPage(id)
                        }
                    }
                }
            }
            val availability = symbols.resolve(AppleMusicSymbols.LyricsAvailabilityPredicate)
            val availabilityHooked = availability.valueOrNull()?.let { method ->
                hook(method, object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result == true || !replacementEnabled()) return
                        val id = seam.detailsOfItem(param.args.firstOrNull())?.appleMusicId ?: return
                        session.ensureRequested(id); autoSession?.ensureRequested(id)
                        if (shouldExposeCustomLyrics(false, id,
                                session.replacementOrPrepareFor(id) != null || autoSession?.replacementOrPrepareFor(id) != null,
                                session.isTracking(id) || autoSession?.isTracking(id) == true)) param.result = true
                    }
                })
            } == true
            if (!availabilityHooked) return TargetCapabilityInstall.Degraded("Native lyric result availability contract unavailable")
            session.start()
            val resultScheduledRunnables = java.util.concurrent.ConcurrentHashMap<Long, Runnable>()
            CurrentLyricsSourceStatus.installRefreshHandler { id, userInitiated ->
                val rawHost = hostDocument
                if (currentSong.current()?.details?.appleMusicId == id &&
                    rawHost != null && rawHost.id == id &&
                    (pinned(rawHost) || !replacementEnabled() ||
                        CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP ||
                        (!userInitiated && preferredHost(id) != null))) {
                    CurrentLyricsSourceStatus.cancelSourceCycle(id)
                    scheduleHostEnrichment(rawHost, forceReload = userInitiated)
                    showHostIfPreferred()
                    CurrentLyricsSourceStatus.notifyRefreshOutcome(id, true)
                    true
                } else if (!replacementEnabled()) {
                    if (currentSong.current()?.details?.appleMusicId == id) {
                        publishToPage(id)
                        nativeById[id]?.let(parser::isAlive) == true
                    } else false
                } else if (currentSong.current()?.details?.appleMusicId == id && session.isMapped(id)) {
                    session.ensureRequested(id)
                    publishToPage(id)
                    true
                } else if (currentSong.current()?.details?.appleMusicId == id && autoSession != null && !session.isMapped(id)) {
                    if (userInitiated) {
                        userRefreshes.add(id)
                        resultScheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                        scheduledRefreshes.remove(id)
                    }
                    if (scheduledRefreshes.add(id)) {
                        val task = Runnable {
                            resultScheduledRunnables.remove(id)
                            scheduledRefreshes.remove(id)
                            if (registration.isActive && currentSong.current()?.details?.appleMusicId == id && !session.isMapped(id)) {
                                val sel = CurrentLyricsSourceStatus.selectedSource(application, id)
                                if (userInitiated && (sel == null || TcrrryLyricsHistory.selected(application, id, sel) == null)) {
                                    autoLyricsRuntime?.invalidateSearch?.invoke(id)
                                }
                                exhaustedLookupIds.remove(id)
                                if (userInitiated) autoSession.refreshCurrent(id, CurrentLyricsSourceStatus.sourceCycleTicket(id))
                                else autoSession.refreshAutomatically(id)
                            } else userRefreshes.remove(id)
                        }
                        resultScheduledRunnables[id] = task
                        val delayMs = if (userInitiated) 100L else 450L
                        mainHandler.postDelayed(task, delayMs)
                    }
                    true
                } else false
            }
            CurrentLyricsSourceStatus.installImmediateRefreshHandler { id ->
                val rawHost = hostDocument
                if (currentSong.current()?.details?.appleMusicId == id &&
                    rawHost != null && rawHost.id == id &&
                    (pinned(rawHost) || !replacementEnabled() ||
                        CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP)) {
                    resultScheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                    scheduledRefreshes.remove(id)
                    userRefreshes.remove(id)
                    CurrentLyricsSourceStatus.cancelSourceCycle(id)
                    scheduleHostEnrichment(rawHost, forceReload = false)
                    showHostIfPreferred()
                    CurrentLyricsSourceStatus.notifyRefreshOutcome(id, true)
                    true
                } else if (!replacementEnabled()) {
                    if (currentSong.current()?.details?.appleMusicId == id) {
                        publishToPage(id)
                        nativeById[id]?.let(parser::isAlive) == true
                    } else false
                } else if (currentSong.current()?.details?.appleMusicId == id && session.isMapped(id)) {
                    session.ensureRequested(id)
                    publishToPage(id)
                    true
                } else if (currentSong.current()?.details?.appleMusicId == id && autoSession != null && !session.isMapped(id)) {
                    resultScheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                    scheduledRefreshes.remove(id)
                    userRefreshes.remove(id)
                    exhaustedLookupIds.remove(id)
                    autoSession.refreshCurrent(id, CurrentLyricsSourceStatus.sourceCycleTicket(id))
                    true
                } else false
            }
            CurrentLyricsSourceStatus.installAuxiliaryReloadHandler(reloadAuxiliaries)
            var requestedDetails: com.tcrrry.lyrics.engine.CurrentSongDetails? = null
            val subscription = currentSong.addListener { current ->
                val id = current?.details?.appleMusicId
                if (id != null && requestedDetails == current.details) return@addListener
                requestedDetails = current?.details
                id?.let(exhaustedLookupIds::remove)
                CurrentLyricsSourceStatus.cancelSourceCycleUnless(id)
                resultBridge.onSongChanged(id)
                autoSession?.onSongChanged(id)
                autoLyricsRuntime?.trackChanged?.invoke(id)
                if (replacementEnabled()) {
                    id?.let { if (it > 0L) lyricKt?.beginLoading(it) }
                    id?.let(session::ensureRequested)
                    id?.let { if (session.readyReplacementFor(it) == null) autoSession?.ensureRequested(it) }
                }
            }
            registration.onClose(subscription::close)
            return TargetCapabilityInstall.Active("Native lyric ViewModel result channel installed; " +
                "profile=${resultProfile.id}; timingHooked=$parserHooked; presentation preserved")
        }
        val fragmentUsable = fragmentIsAddedPredicate(installMethod.declaringClass)
        var refreshPageIdentity: (Any) -> Unit = { }
        var installPublishedReplacement: (Any, Any) -> Unit = { fragment, replacement -> installMethod.invoke(fragment, replacement) }
        readyReapply = CustomLyricsReadyReapply(
            installMethod = installMethod,
            seam = seam,
            readyReplacementFor = readyReplacementFor,
            isFragmentUsable = fragmentUsable,
            currentSong = currentSong,
            logger = ModernXposedRuntime::log,
            installReplacement = { fragment, replacement -> installPublishedReplacement(fragment, replacement) },
        )
        // I2 is not guaranteed to run on every static/custom-lyrics page.
        // Track the visible page independently and compare the native pointer
        // before applying, rather than relying solely on an earlier I2 miss.
        val installedPointer = installMethod.declaringClass.declaredFields
            .filter { it.type == ptrClass }.singleOrNull()?.apply { isAccessible = true }
        val timedPage = NativeTimedLyricsPage.resolve(installMethod.declaringClass, installMethod.name)
        val contentTransition = LyricsContentTransition()
        registration.onClose(contentTransition::close)
        installPublishedReplacement = { fragment, replacement ->
            val id = seam.currentItemAdamIdOf(fragment)
            val view = timedPage?.contentView(fragment)
            val existing = installedPointer?.get(fragment)
            if (view != null && existing != null && existing !== replacement &&
                id != null && currentSong.current()?.details?.appleMusicId == id) {
                contentTransition.run(view, valid = {
                    registration.isActive && currentSong.current()?.details?.appleMusicId == id &&
                        seam.currentItemAdamIdOf(fragment) == id
                }) { installMethod.invoke(fragment, replacement) }
            } else installMethod.invoke(fragment, replacement)
        }
        fun ownsReplacement(id: Long, pointer: Any?): Boolean = pointer != null &&
            (parser.unwrap(session.readyReplacementFor(id)) === pointer ||
                parser.unwrap(autoSession?.readyReplacementFor(id)) === pointer)
        fun repairTimedPage(fragment: Any): Boolean {
            val id = seam.currentItemAdamIdOf(fragment) ?: return false
            if (currentSong.current()?.details?.appleMusicId != id) return false
            val installed = installedPointer?.get(fragment) ?: return false
            if (!ownsReplacement(id, installed) || timedPage?.repair(fragment, id, installed) != true) return false
            ModernXposedRuntime.log("Timed replacement page restored id=$id")
            return true
        }
        val immediateAnchor = NativeLyricsImmediateAnchor.resolve(installMethod.declaringClass, installMethod.name)?.also { anchor ->
            anchor.ownsReplacement = { fragment, pointer ->
                val id = seam.currentItemAdamIdOf(fragment)
                id != null && currentSong.current()?.details?.appleMusicId == id && ownsReplacement(id, pointer)
            }
            anchor.currentSongId = { fragment ->
                currentSong.current()?.details?.appleMusicId?.takeIf { it > 0L && it == seam.currentItemAdamIdOf(fragment) }
            }
            anchor.isCurrentSong = { fragment ->
                LyricReplayRecovery.sameSong(currentSong.current()?.details?.appleMusicId,
                    seam.currentItemAdamIdOf(fragment), anchor.nativeDocumentId(fragment))
            }
        }
        pageHasReplacement = { id ->
            val fragment = activeFragment?.get()
            val replacement = readyReplacementFor(id)
            fragment != null && installedPointer != null && shouldReportAppliedLyrics(
                id, seam.currentItemAdamIdOf(fragment),
                runCatching { installedPointer.get(fragment) }.getOrNull(), replacement,
            )
        }
        fun syncAppliedStatus(id: Long) {
            val rawNative = nativeById[id]?.let(parser::unwrap)
            val fragment = activeFragment?.get()
            val installed = runCatching { fragment?.let { installedPointer?.get(it) } }.getOrNull()
            // Actual installed pointer identity determines source even when the user
            // prefers third-party lyrics but no matching replacement was available.
            val nativeRecorded = CurrentLyricsSourceStatus.recordNativeIfInstalled(application, id,
                fragment?.let(seam::currentItemAdamIdOf), installed, rawNative, nativeById[id]?.let(nativeText::get))
            if (!nativeRecorded && pageHasReplacement(id)) {
                CurrentLyricsSourceStatus.recordApplied(application, id, session.readyReplacementFor(id) != null)
            }
        }
        publishToPage = { id ->
            activeFragment?.get()?.let { fragment ->
                if (fragmentUsable(fragment) && currentSong.current()?.details?.appleMusicId == id) {
                    refreshPageIdentity(fragment)
                }
                val replacement = readyReplacementFor(id)
                if (fragmentUsable(fragment) && currentSong.current()?.details?.appleMusicId == id &&
                    seam.currentItemAdamIdOf(fragment) == id && replacement != null &&
                    (installedPointer == null || runCatching { installedPointer.get(fragment) !== replacement }.getOrDefault(false))) {
                    readyReapply.recordMiss(fragment, id)
                }
            }
            readyReapply.onReplacementPublished(id)
            activeFragment?.get()?.let { fragment ->
                runCatching { if (repairTimedPage(fragment)) immediateAnchor?.schedule(fragment) }
                    .onFailure { ModernXposedRuntime.log("Timed replacement page recovery failed open", it) }
            }
            // A cache candidate may acquire its metadata after its pointer is
            // already installed. Reconcile the verified page even if I2 needn't run again.
            syncAppliedStatus(id)
        }
        // A ready notification can race view attachment or the host's own loading update.
        // Retry the existing installation path finitely; never redo search or clear native data.
        var pageRetryTicket = 0L
        retryReadyPage = { id ->
            val ticket = ++pageRetryTicket
            val page = activeFragment?.get()?.let(::WeakReference)
            for (delay in listOf(100L, 400L, 1_200L, 3_000L)) mainHandler.postDelayed({
                val fragment = page?.get()
                if (registration.isActive && ticket == pageRetryTicket && fragment != null &&
                    activeFragment?.get() === fragment && fragmentUsable(fragment) &&
                    currentSong.current()?.details?.appleMusicId == id) {
                    publishToPage(id)
                }
            }, delay)
        }
        val metadataRefresh = NativeLyricsMetadataRefresh.resolveReplay(installMethod.declaringClass)?.let { replay ->
            NativeLyricsMetadataRefresh(currentSong, seam::currentItemAdamIdOf,
                { page -> activeFragment?.get() === page && fragmentUsable(page) },
                dispatch = { action -> mainHandler.post {
                    if (registration.isActive) runCatching(action)
                        .onFailure { ModernXposedRuntime.log("Lyrics metadata recovery failed open", it) }
                } }, replay = replay, recovered = { fragment, id ->
                    ModernXposedRuntime.log("Lyrics page identity recovered id=$id")
                    LyricsPlaybackDiagnostics.record("page-metadata-recovered", "id=$id")
                    if (replacementEnabled()) {
                        session.ensureRequested(id)
                        autoSession?.ensureRequested(id)
                    }
                    publishToPage(id)
                    immediateAnchor?.schedule(fragment)
                }, authoritative = { page, snapshot -> pageIdentity?.isAuthoritative(page, snapshot) == true },
                restoreAlias = { page, snapshot -> pageIdentity?.restoreLibraryAlias(page, snapshot) == true })
        }
        refreshPageIdentity = { page -> metadataRefresh?.schedule(page) }
        // Apple's library callback can overwrite getId() after b2/w2 have already
        // completed. Observe that exact callback, not arbitrary library mutations.
        if (pageIdentity != null) runCatching {
            val consumer = Class.forName(installMethod.declaringClass.name + "\$e", false, installMethod.declaringClass.classLoader)
            val owner = consumer.getDeclaredField("a").apply { isAccessible = true }
            check(owner.type == installMethod.declaringClass)
            val accept = consumer.getDeclaredMethod("accept", Any::class.java)
            hook(accept, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val fragment = owner.get(param.thisObject) ?: return
                    if (fragment === activeFragment?.get() && fragmentUsable(fragment)) {
                        metadataRefresh?.schedule(fragment)
                    }
                }
            })
        }.onFailure { ModernXposedRuntime.log("Lyrics library identity observer unavailable", it) }
        // The native menu knows which exact lyrics page the user is acting on.
        // Capture it before changing source; retain the proven r18 I2/reapply path.
        CurrentLyricsSourceStatus.installPageHandler { fragment ->
            if (installMethod.declaringClass.isInstance(fragment)) {
                activeFragment = WeakReference(fragment)
                metadataRefresh?.schedule(fragment)
                seam.currentItemAdamIdOf(fragment)?.let { id ->
                    if (currentSong.current()?.details?.appleMusicId == id) {
                        if (replacementEnabled()) {
                            session.ensureRequested(id)
                            autoSession?.ensureRequested(id)
                        }
                        publishToPage(id)
                    }
                }
            }
        }
        runCatching { installMethod.declaringClass.getMethod("onResume").declaringClass }.getOrNull()?.let { owner ->
            ModernXposedRuntime.hookAllMethods(owner, "onResume", object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val fragment = param.thisObject?.takeIf(installMethod.declaringClass::isInstance) ?: return
                    activeFragment = WeakReference(fragment)
                    metadataRefresh?.schedule(fragment)
                    runCatching { immediateAnchor?.watch(fragment); immediateAnchor?.schedule(fragment) }
                        .onFailure { ModernXposedRuntime.log("Lyrics focus recovery registration failed open", it) }
                    seam.currentItemAdamIdOf(fragment)?.let { id ->
                        if (replacementEnabled()) {
                            session.ensureRequested(id)
                            autoSession?.ensureRequested(id)
                        }
                        publishToPage(id)
                    }
                }
            })
        }
        val parserHooked = runCatching {
            parseMethod.isAccessible = true
            hook(parseMethod, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val ttml = param.args.getOrNull(0) as? String ?: return@runCatching
                        val pointer = param.result
                        val metadata = TtmlTimingPolicy.metadataOf(ttml)
                        val appleMusicId = pointer?.let(parser::adamIdOf)
                        timingObservations.record(pointer, metadata, appleMusicId)
                        // Only observed, nonempty original documents qualify. Synthetic
                        // parsed replacement pointers must never become native candidates.
                        if (pointer != null && parsingReplacement.get() != true && !ttml.contains("<!--tcrrry-") &&
                            NativeLyricsPreferencePolicy.hasContent(ttml)) {
                            NativeLyricsPronunciationSubtitle.remember(pointer, ttml)
                            nativePointers[pointer] = true
                            nativeText[pointer] = ttml
                        }
                        if (
                            replacementEnabled() &&
                            appleMusicId != null &&
                            currentSong.current()?.details?.appleMusicId == appleMusicId &&
                            session.readyReplacementFor(appleMusicId) == null
                        ) {
                            autoSession?.ensureRequested(appleMusicId)
                        }
                    }.onFailure { error ->
                        ModernXposedRuntime.log("custom lyrics TTML timing observation failed: $error")
                    }
                }
            })
        }.isSuccess
        val itemUpdateContext = LyricsItemUpdateContext()
        val hooked = runCatching {
            hook(installMethod, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    itemUpdateContext.markAppleInvokedI2()
                    param.extras["anchor-previous-pointer"] = runCatching { installedPointer?.get(param.thisObject) }.getOrNull()
                    runCatching {
                        if (!acceptsLyricsInstallArguments(param.args, ptrClass)) return@runCatching
                        val original = param.args[0]
                        val publishedCurrent = currentSong.current()
                        if (publishedCurrent != null && param.thisObject != null && fragmentUsable(param.thisObject)) {
                            if (pageIdentity?.restoreLibraryAlias(param.thisObject, publishedCurrent) == true) {
                                ModernXposedRuntime.log("Lyrics library alias restored id=${publishedCurrent.details.appleMusicId}")
                            }
                        }
                        val fragmentAdamId = seam.currentItemAdamIdOf(param.thisObject)
                        val publishedAdamId = publishedCurrent?.details?.appleMusicId
                        val adamId = selectLyricsInjectionAdamId(
                            original = original,
                            fragmentAdamId = fragmentAdamId,
                            publishedAdamId = publishedAdamId,
                        )
                        ModernXposedRuntime.log(
                            "Desktop Lyrics I2 original=${original != null} fragmentId=${fragmentAdamId ?: 0L} " +
                                "currentId=${publishedAdamId ?: 0L} selectedId=${adamId ?: 0L}",
                        )
                        adamId ?: return@runCatching
                        param.thisObject?.let { activeFragment = WeakReference(it) }
                        val enabled = replacementEnabled()
                        val manualReplacement = if (enabled) session.replacementFor(adamId) else null
                        val timingMetadata = timingObservations.metadataOf(original)
                        if (original != null && nativePointers[original] == true) {
                            val previous = nativeById.put(adamId, original)
                            val changed = previous !== original &&
                                (previous == null || nativeText[previous] != nativeText[original])
                            if (changed && enabled) mainHandler.post {
                                val prepared = autoSession?.readyReplacementFor(adamId)
                                ModernXposedRuntime.log("lyrics native comparison id=$adamId source=${preparedSource[adamId]} " +
                                    "selected=${CurrentLyricsSourceStatus.selectedSource(application, adamId)} " +
                                    "old=${prepared?.let { parser.documentOf(it) }?.let(TtmlTimingPolicy::metadataOf)?.timingMode} " +
                                    "new=${nativeText[original]?.let(TtmlTimingPolicy::metadataOf)?.timingMode} " +
                                    "quality=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application)} " +
                                    "order=${com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application)}")
                                if (registration.isActive && replacementEnabled() && currentSong.current()?.details?.appleMusicId == adamId &&
                                    !(prepared != null && preparedSource[adamId] == "APPLE_NATIVE") &&
                                    NativeLyricsPreferencePolicy.refreshForNativeDocument(
                                        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
                                        CurrentLyricsSourceStatus.selectedSource(application, adamId),
                                        nativeText[original], hasImportedLyrics(adamId), preparedSource[adamId],
                                        prepared?.let { parser.documentOf(it)?.let(TtmlTimingPolicy::metadataOf)?.timingMode
                                    ?: timingObservations.metadataOf(parser.unwrap(it))?.timingMode },
                                        prepared == null && autoSession?.isTracking(adamId) == true,
                                        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty())) {
                                    ModernXposedRuntime.log("lyrics refresh reason=late-native id=$adamId previous=${preparedSource[adamId]}")
                                    autoSession?.refreshAutomatically(adamId)
                                }
                            }
                        }
                        val native = if (!enabled) {
                            nativeById[adamId]?.takeIf(parser::isAlive)
                        } else if (preferNative(adamId)) {
                            (if (preparedSource[adamId] == "APPLE_NATIVE") autoSession?.readyReplacementFor(adamId) else null)
                                ?: nativeById[adamId]?.takeIf(parser::isAlive)
                        } else null
                        val autoEligible = enabled && autoSession != null && native == null
                        val autoReplacement = if (enabled && manualReplacement == null && native == null) {
                            autoSession?.replacementFor(adamId)
                        } else null
                        // User-managed mappings win. Automatic native Word lyrics
                        // take precedence in both preference modes.
                        val replacement = manualReplacement ?: native ?: autoReplacement
                        ModernXposedRuntime.log(
                            "Desktop Lyrics I2 choice id=$adamId manual=${manualReplacement != null} " +
                                "auto=${autoReplacement != null} tracking=${autoSession?.isTracking(adamId) == true}",
                        )
                        val tracking = session.isTracking(adamId) ||
                            (autoEligible && autoSession?.isTracking(adamId) == true)
                        val needsRebind = original == null &&
                            publishedCurrent != null &&
                            publishedAdamId != null &&
                            publishedAdamId != fragmentAdamId
                        val canRebind = currentSong.canRebind(fragmentAdamId, publishedAdamId)
                        if (
                            needsRebind && tracking && canRebind &&
                            (fragmentAdamId == null || session.isMapped(adamId))
                        ) {
                            val rebound = param.thisObject?.let { fragment ->
                                seam.bindCurrentItemOf(fragment, publishedCurrent.item)
                            } == true
                            if (!rebound) return@runCatching
                        }
                        if (replacement == null) {
                            if (shouldRecordReadyLateMiss(original, replacement) && tracking) {
                                param.thisObject?.let { readyReapply.recordMiss(it, adamId) }
                            }
                        } else {
                            if (manualReplacement == null && autoReplacement != null) {
                                autoSession?.markTakeoverApplied(adamId)
                            }
                            param.thisObject?.let { readyReapply.dismiss(it) }
                            if (fragmentAdamId == adamId && installedPointer != null &&
                                runCatching { installedPointer.get(param.thisObject) === parser.unwrap(replacement) }.getOrDefault(false)) {
                                // Apple's I2 clears timing offsets before its own
                                // same-pointer early return. Avoid that redundant reset.
                                param.result = null
                                return@runCatching
                            }
                            if (replacement !== original) {
                                param.args[0] = parser.unwrap(replacement)
                            }
                        }
                    }.onFailure { error ->
                        ModernXposedRuntime.log("custom lyrics I2 replacement hook failed: $error")
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    // Installation may run after onResume, or the plugin may be
                    // enabled on an already visible page. Watch once the actual
                    // pointer/binding exists, independently of metadata refresh.
                    param.thisObject?.let { fragment ->
                        metadataRefresh?.schedule(fragment)
                        runCatching { immediateAnchor?.watch(fragment) }
                            .onFailure { ModernXposedRuntime.log("Lyrics install recovery registration failed open", it) }
                    }
                    if (param.thisObject !== activeFragment?.get()) return
                    runCatching {
                        val fragment = param.thisObject
                        if (fragment != null) {
                            val installed = param.args.firstOrNull()
                            val id = seam.currentItemAdamIdOf(fragment) ?: 0L
                            if (installed != null && id > 0L) {
                                val doc = parser.documentOf(installed) ?: nativeText[installed]
                                if (doc != null) NativeLyricsPronunciationSubtitle.rememberForSong(id, installed, doc)
                            }
                            NativeLyricsAuxiliaryControls.synchronize(fragment)
                        }
                        param.thisObject?.let(::repairTimedPage)
                        param.thisObject?.let(seam::currentItemAdamIdOf)?.let(::syncAppliedStatus)
                        if (fragment != null && installedPointer?.get(fragment) !== param.extras["anchor-previous-pointer"]) {
                            immediateAnchor?.schedule(fragment)
                        }
                    }.onFailure { ModernXposedRuntime.log("applied lyrics status reconciliation failed", it) }
                }
            })
        }.isSuccess
        if (!hooked) {
            return TargetCapabilityInstall.Degraded(
                "PlayerLyricsViewFragment.I2 could not be hooked; ${installMethodResolution.summary}",
            )
        }
        // Native view-model callbacks can bind a static/empty adapter long after
        // publication. Observe that actual UI bind, not only the w2 pointer setter.
        // Post until the native bind finishes; a repair's own B2 must not enqueue itself.
        timedPage?.let { page ->
            runCatching {
                hook(page.bindingMethod, object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || page.isRepairing) return
                        val fragment = param.thisObject ?: return
                        val ref = WeakReference(fragment)
                        mainHandler.post {
                            val current = ref.get() ?: return@post
                            if (!registration.isActive || activeFragment?.get() !== current) return@post
                            runCatching {
                                if (repairTimedPage(current)) immediateAnchor?.schedule(current)
                            }.onFailure { ModernXposedRuntime.log("Timed replacement binding recovery failed open", it) }
                        }
                    }
                })
            }.onFailure { ModernXposedRuntime.log("Timed replacement binding observer unavailable", it) }
        }
        val itemUpdateResolution = symbols.resolve(AppleMusicSymbols.LyricsItemUpdateMethod)
        val itemUpdateMethod = itemUpdateResolution.valueOrNull()
        if (itemUpdateMethod != null) {
            val headerRefresh = NativeLyricsHeaderRefresh.resolve(installMethod.declaringClass, seam)
            val headerFlags = runCatching { ItemUpdateFlags(itemUpdateMethod.parameterTypes[2]) }.getOrNull()
            val coordinator = runCatching {
                LyricsItemUpdateCoordinator(
                    installMethod = installMethod,
                    flags = ItemUpdateFlags(itemUpdateMethod.parameterTypes[2]),
                    seam = seam,
                    readyReplacementFor = readyReplacementFor,
                    isTracking = isTracking,
                    isFragmentUsable = fragmentUsable,
                    readyReapply = readyReapply,
                    logger = ModernXposedRuntime::log,
                )
            }.getOrNull()
            if (coordinator != null) {
                val itemUpdateHooked = runCatching {
                    hook(itemUpdateMethod, object : ModernMethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            itemUpdateContext.enterO2()
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                val fragment = param.thisObject
                                val appleInvokedI2 = itemUpdateContext.appleInvokedI2DuringO2()
                                val flagsHolder = param.args.getOrNull(2)
                                if (fragment != null && param.throwable == null && headerRefresh?.refresh(
                                        fragment, param.args.getOrNull(1), headerFlags?.isItemChanged(flagsHolder) == true) == true) {
                                    LyricsPlaybackDiagnostics.record("header-refresh", "id=${seam.currentItemAdamIdOf(fragment)}")
                                }
                                itemUpdateContext.reentering {
                                    runCatching {
                                        fragment?.let { currentFragment ->
                                            coordinator.onItemUpdate(
                                                fragment = currentFragment,
                                                flagsHolder = flagsHolder,
                                                appleInvokedI2 = appleInvokedI2,
                                            )
                                        }
                                    }.onFailure { error ->
                                        ModernXposedRuntime.log(
                                            "custom lyrics item update hook failed: $error",
                                        )
                                    }
                                }
                            } finally {
                                itemUpdateContext.exitO2()
                            }
                        }
                    })
                }.isSuccess
                if (!itemUpdateHooked) {
                    ModernXposedRuntime.log(
                        "PlayerLyricsViewFragment.o2 could not be hooked; " +
                            itemUpdateResolution.summary,
                    )
                }
            }
        }
        val availabilityResolution = symbols.resolve(AppleMusicSymbols.LyricsAvailabilityPredicate)
        val availabilityMethod = availabilityResolution.valueOrNull()
        val availabilityHooked = availabilityMethod != null && runCatching {
            availabilityMethod.isAccessible = true
            hook(availabilityMethod, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val nativeLyricsAvailable = param.result as? Boolean ?: return@runCatching
                        if (nativeLyricsAvailable || !replacementEnabled()) return@runCatching
                        val appleMusicId = seam.detailsOfItem(param.args.getOrNull(0))?.appleMusicId
                        appleMusicId?.let { id ->
                            session.ensureRequested(id)
                            autoSession?.ensureRequested(id)
                        }
                        val replacementReady = appleMusicId != null &&
                            (session.replacementOrPrepareFor(appleMusicId) != null ||
                                autoSession?.replacementOrPrepareFor(appleMusicId) != null)
                        val replacementPending = appleMusicId != null &&
                            (session.isTracking(appleMusicId) || autoSession?.isTracking(appleMusicId) == true)
                        if (
                            shouldExposeCustomLyrics(
                                nativeLyricsAvailable = nativeLyricsAvailable,
                                appleMusicId = appleMusicId,
                                replacementReady = replacementReady,
                                replacementPending = replacementPending,
                            )
                        ) {
                            param.result = true
                        }
                    }.onFailure { error ->
                        ModernXposedRuntime.log("custom lyrics availability hook failed: $error")
                    }
                }
            })
        }.isSuccess
        session.start()
        val scheduledRunnables = java.util.concurrent.ConcurrentHashMap<Long, Runnable>()
        CurrentLyricsSourceStatus.installRefreshHandler { id, userInitiated ->
            val rawHost = hostDocument
            if (currentSong.current()?.details?.appleMusicId == id &&
                rawHost != null && rawHost.id == id &&
                (pinned(rawHost) || !replacementEnabled() ||
                    CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP ||
                    (!userInitiated && preferredHost(id) != null))) {
                CurrentLyricsSourceStatus.cancelSourceCycle(id)
                scheduleHostEnrichment(rawHost, forceReload = userInitiated)
                showHostIfPreferred()
                true
            } else if (!replacementEnabled()) {
                if (currentSong.current()?.details?.appleMusicId == id) {
                    activeFragment?.get()?.let { readyReapply.recordMiss(it, id) }
                    publishToPage(id)
                    nativeById[id]?.let(parser::isAlive) == true
                } else false
            } else if (currentSong.current()?.details?.appleMusicId == id && autoSession != null && !session.isMapped(id)) {
                if (userInitiated) {
                    userRefreshes.add(id)
                    scheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                    scheduledRefreshes.remove(id)
                }
                if (scheduledRefreshes.add(id)) {
                    val task = Runnable {
                        scheduledRunnables.remove(id)
                        scheduledRefreshes.remove(id)
                        if (currentSong.current()?.details?.appleMusicId == id && !session.isMapped(id)) {
                            val sel = CurrentLyricsSourceStatus.selectedSource(application, id)
                            if (userInitiated && (sel == null || TcrrryLyricsHistory.selected(application, id, sel) == null)) {
                                autoLyricsRuntime?.invalidateSearch?.invoke(id)
                            }
                            activeFragment?.get()?.let { readyReapply.recordMiss(it, id) }
                            if (userInitiated) autoSession.refreshCurrent(id, CurrentLyricsSourceStatus.sourceCycleTicket(id))
                            else autoSession.refreshAutomatically(id)
                        } else userRefreshes.remove(id)
                    }
                    scheduledRunnables[id] = task
                    mainHandler.postDelayed(task, 200L)
                }
                true
            } else false
        }
        CurrentLyricsSourceStatus.installImmediateRefreshHandler { id ->
            val rawHost = hostDocument
            if (currentSong.current()?.details?.appleMusicId == id &&
                rawHost != null && rawHost.id == id &&
                (pinned(rawHost) || !replacementEnabled() ||
                    CurrentLyricsSourceStatus.selectedSource(application, id) == LyricsSourceMenuPolicy.AMPP)) {
                scheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                scheduledRefreshes.remove(id)
                userRefreshes.remove(id)
                CurrentLyricsSourceStatus.cancelSourceCycle(id)
                scheduleHostEnrichment(rawHost, forceReload = false)
                showHostIfPreferred()
                CurrentLyricsSourceStatus.notifyRefreshOutcome(id, true)
                true
            } else if (!replacementEnabled()) {
                if (currentSong.current()?.details?.appleMusicId == id) {
                    activeFragment?.get()?.let { readyReapply.recordMiss(it, id) }
                    publishToPage(id)
                    nativeById[id]?.let(parser::isAlive) == true
                } else false
            } else if (currentSong.current()?.details?.appleMusicId == id && autoSession != null && !session.isMapped(id)) {
                scheduledRunnables.remove(id)?.let(mainHandler::removeCallbacks)
                scheduledRefreshes.remove(id)
                userRefreshes.remove(id)
                if (rawHost != null && rawHost.id == id && preferredHost(id) != null) {
                    enrichedHost = null
                    scheduleHostEnrichment(rawHost, forceReload = false)
                }
                activeFragment?.get()?.let { readyReapply.recordMiss(it, id) }
                autoSession.refreshCurrent(id, CurrentLyricsSourceStatus.sourceCycleTicket(id))
                true
            } else false
        }
        CurrentLyricsSourceStatus.installAuxiliaryReloadHandler(reloadAuxiliaries)
        var requestedDetails: com.tcrrry.lyrics.engine.CurrentSongDetails? = null
        val identitySubscription = currentSong.addListener { current ->
            activeFragment?.get()?.let { metadataRefresh?.schedule(it) }
            val appleMusicId = current?.details?.appleMusicId
            if (appleMusicId != null && requestedDetails == current.details) return@addListener
            requestedDetails = current?.details
            val enabled = replacementEnabled()
            CurrentLyricsSourceStatus.cancelSourceCycleUnless(appleMusicId)
            ModernXposedRuntime.log(
                "Desktop Lyrics song id=${appleMusicId ?: 0L} " +
                    "enabled=$enabled " +
                    "auto=${autoSession != null} " +
                    "suppressed=${appleMusicId in (autoLyricsRuntime?.suppressedIds ?: emptySet())} " +
                    "manual=${appleMusicId in configuredManualIds} " +
                    "mapped=${appleMusicId?.let(session::isMapped) ?: false}",
            )
            if (enabled) appleMusicId?.let(session::ensureRequested)
            autoSession?.onSongChanged(appleMusicId)
            autoLyricsRuntime?.trackChanged?.invoke(appleMusicId)
            appleMusicId?.let { id ->
                ModernXposedRuntime.log(
                    "Desktop Lyrics eligibility id=$id manualReady=${session.readyReplacementFor(id) != null} " +
                        "manualMapped=${session.isMapped(id)}",
                )
                if (enabled) {
                    val holdForPlugin = session.isMapped(id) ||
                        (autoSession != null && !preferNative(id) &&
                            (autoLyricsRuntime.cache.hasEntry(id) || autoSession.isTracking(id) || session.readyReplacementFor(id) == null))
                    if (holdForPlugin) lyricKt?.beginLoading(id)
                }
                if (enabled && session.readyReplacementFor(id) == null) autoSession?.ensureRequested(id)
            }
        }
        registration.onClose(identitySubscription::close)
        if (!availabilityHooked) {
            return TargetCapabilityInstall.Degraded(
                "Custom lyric I2 replacement installed, but unavailable-lyrics entry could not be enabled; " +
                    availabilityResolution.summary,
            )
        }
        return TargetCapabilityInstall.Active(
            "Custom lyric ID mappings installed" +
                (if (autoSession != null) " with Desktop Lyrics preferred auto TTML" else "") + "; " +
                listOf(
                    installMethodResolution.summary,
                    availabilityResolution.summary,
                    itemUpdateResolution.summary,
                    ptrResolution.summary,
                    nativeResolution.summary,
                    parserResolution.summary,
                    parseMethodResolution.summary,
                    "timingHooked=$parserHooked",
                    seam.fieldSummary.orEmpty(),
                ).joinToString("; "),
        )
    }

}

private fun itemString(item: Any, method: String): String? = runCatching {
    item.javaClass.getMethod(method).invoke(item) as? String
}.getOrNull()?.trim()?.takeIf(String::isNotEmpty)

/** Apple Music PlaybackItem stores the album title as its collection name. */
internal fun itemAlbum(item: Any): String? =
    itemString(item, "getCollectionName")
        ?: itemString(item, "getAlbumName") ?: itemString(item, "getAlbumTitle") ?: runCatching {
        item.javaClass.getMethod("getAlbum").invoke(item)
    }.getOrNull()?.let { album ->
        (album as? String)?.trim()?.takeIf(String::isNotEmpty)
            ?: itemString(album, "getName") ?: itemString(album, "getTitle")
    } ?: runCatching {
        item.javaClass.getMethod("getAttributes").invoke(item)
    }.getOrNull()?.let { attributes -> itemString(attributes, "getAlbumName") }

private fun itemNumber(item: Any, method: String): Long? = runCatching {
    (item.javaClass.getMethod(method).invoke(item) as? Number)?.toLong()
}.getOrNull()?.takeIf { it > 0L }

private fun normalizedSongDurationMs(value: Long): Long =
    if (value in 1L..999L) value * 1_000L else value

internal fun preferredSongDurationMs(mediaDurationMs: Long?, itemDuration: Long?): Long =
    mediaDurationMs?.takeIf { it > 0L }?.let(::normalizedSongDurationMs) ?: itemDuration?.takeIf { it > 0L }
        ?.let(::normalizedSongDurationMs) ?: 0L

/** PlaybackItem duration is seconds: the native metadata converter divides milliseconds by 1000. */
internal fun readPlaybackDurationMs(item: Any?): Long? = item?.let {
    runCatching {
        val method = it.javaClass.getMethod("getPlaybackDuration").apply { isAccessible = true }
        val seconds = (method.invoke(it) as? Number)?.toLong() ?: return@runCatching null
        if (seconds <= 0L || seconds > Long.MAX_VALUE / 1_000L) null else seconds * 1_000L
    }.getOrNull()
}

internal fun selectLyricsInjectionAdamId(
    original: Any?,
    fragmentAdamId: Long?,
    publishedAdamId: Long?,
): Long? = if (
    original == null &&
    publishedAdamId != null &&
    publishedAdamId > 0L &&
    publishedAdamId != fragmentAdamId
) {
    publishedAdamId
} else {
    fragmentAdamId
}

/**
 * Apple emits a null SongInfoPtr when a playback item has no native lyrics,
 * and a live SongInfoPtr otherwise. Both forms can be recorded by the
 * ready-late reapply ledger while their custom replacement is preparing; the
 * ledger applies the same current-item and lifecycle gates to both.
 */
internal fun acceptsLyricsInstallArguments(args: Array<Any?>, ptrClass: Class<*>): Boolean =
    args.isNotEmpty() && (args[0] == null || ptrClass.isInstance(args[0]))

/**
 * Automatic lookup is fail-open for a missing native pointer and opt-in only
 * when the parser seam proved that the original document is not Word-timed or
 * is a foreign Word-timed document without a translation track. An unobserved
 * live pointer is left untouched rather than guessing.
 */
internal fun shouldTryAutoLyrics(
    original: Any?,
    metadata: TtmlDocumentMetadata?,
): Boolean = original == null ||
    shouldTryAutoLyricsForMetadata(metadata)

internal fun shouldTryAutoLyricsForMetadata(metadata: TtmlDocumentMetadata?): Boolean =
    metadata?.timingMode == TtmlTimingMode.NON_WORD || metadata?.needsTranslationFallback == true

internal fun shouldPrepareAutomaticLyrics(
    manualReplacement: Any?,
    autoEligible: Boolean,
): Boolean = manualReplacement == null && autoEligible

internal fun shouldExposeCustomLyrics(
    nativeLyricsAvailable: Boolean,
    appleMusicId: Long?,
    replacementReady: Boolean,
    replacementPending: Boolean = false,
): Boolean = nativeLyricsAvailable ||
    (appleMusicId != null && appleMusicId > 0L && (replacementReady || replacementPending))
