package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.content.Context
import com.tcrrry.lyrics.sources.SupplementTranslation
import com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation
import com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

private const val INTERMEDIATE_EMIT_INTERVAL_MS = 6_000L
private val TRANSLITERATIONS_BLOCK_REGEX = Regex("(?is)<transliterations\\b[^>]*>.*?</transliterations\\s*>")

/** Adds a Chinese subtitle track to AM++ fallback lyrics after the original is already visible. */
internal class FallbackLyricsTranslation(private val context: Context,
    private val platformLookup: ((DesktopLyricsTrack) -> List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>)? = null,
    private val worker: java.util.concurrent.Executor? = null,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val networkWorker: java.util.concurrent.Executor? = null,
    private val translateRows: ((String, (JSONObject) -> Unit) -> Unit)? = null,
    private val isCurrent: (Long) -> Boolean = { true },
) {
    private data class Cached(val candidate: AutoLyricsCandidate, val retryAt: Long)
    private val completed = ConcurrentHashMap<String, Cached>()
    private val readings = ConcurrentHashMap<String, AutoLyricsCandidate>()
    private val platformRepository by lazy { com.tcrrry.lyrics.sources.DirectLyricsRepository() }
    private val working = ConcurrentHashMap.newKeySet<String>()

    fun invalidate(appleMusicId: Long) {
        val prefix = "$appleMusicId|"
        readings.keys.filter { it.startsWith(prefix) }.forEach(readings::remove)
        completed.keys.filter { it.startsWith(prefix) }.forEach(completed::remove)
        working.filter { it.startsWith(prefix) }.forEach(working::remove)
    }

    private fun isHostOrNativeSource(source: String): Boolean =
        source == "APPLE_NATIVE" ||
            source == com.tcrrry.lyrics.engine.model.CustomLyricsSources.AM_LYRICS ||
            source.startsWith("ampp:")

    private fun present(candidate: AutoLyricsCandidate, complete: Boolean = true): AutoLyricsCandidate {
        val primary = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
            .getBoolean("primary", false) && NativeLyricsEmphasisVisibility.visible(context)
        val tracked = if (TtmlAuxiliaryOrigins.read(candidate.ttml) == null && isHostOrNativeSource(candidate.source))
            TtmlAuxiliaryOrigins.original(candidate.source, candidate.ttml).attach(candidate.ttml) else candidate.ttml
        val rendered = if (isHostOrNativeSource(candidate.source))
            NativeLyricsPhoneticPresentation.render(tracked, primary,
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.smoothShortUnits(context)) else tracked
        val stamped = AutoLyricsCachePolicy.stampEnrichmentComplete(rendered, complete)
        return if (stamped == candidate.ttml) candidate else candidate.copy(ttml = stamped)
    }
    private val executor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(2, 2, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2), { task ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, "ampp-fallback-translation").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy())
    private val platformExecutor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(2, 2, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2), { task ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, "ampp-platform-auxiliary").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy())

    fun enrich(id: Long, rawCandidate: AutoLyricsCandidate): AutoLyricsCandidate = enrichWithTrack(id, rawCandidate, null)

    fun enrichWithTrack(id: Long, rawCandidate: AutoLyricsCandidate, playbackTrack: DesktopLyricsTrack?): AutoLyricsCandidate {
        val normalizedRaw = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawCandidate.ttml)
        val baseWithOrigins = if (TtmlAuxiliaryOrigins.read(normalizedRaw) == null && isHostOrNativeSource(rawCandidate.source))
            TtmlAuxiliaryOrigins.original(rawCandidate.source, normalizedRaw).attach(normalizedRaw) else normalizedRaw
        val cleaned = TtmlSubtitleTrack.cleanRedundantPronunciation(
            TtmlSubtitleTrack.cleanChineseSubtitles(baseWithOrigins),
        )
        val baseCandidate = if (cleaned == rawCandidate.ttml) rawCandidate else rawCandidate.copy(ttml = cleaned)
        val pronunciationPrefs = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
        val transPref = AuxiliarySourcePreference.translationSource(context, id)
        val pronPref = AuxiliarySourcePreference.pronunciationSource(context, id)
        val qqOverride = AuxiliarySourcePreference.platformOverride(context, id, AuxiliarySourcePreference.QQ)
        val neOverride = AuxiliarySourcePreference.platformOverride(context, id, AuxiliarySourcePreference.NETEASE)
        val kgOverride = AuxiliarySourcePreference.platformOverride(context, id, AuxiliarySourcePreference.KUGOU)
        val platformOverrides = mapOf(
            AuxiliarySourcePreference.QQ to qqOverride,
            AuxiliarySourcePreference.NETEASE to neOverride,
            AuxiliarySourcePreference.KUGOU to kgOverride,
        )
        val overrideKey = "${qqOverride.recordId.orEmpty()}:${qqOverride.offsetMs}:${qqOverride.forceAlign}|" +
            "${neOverride.recordId.orEmpty()}:${neOverride.offsetMs}:${neOverride.forceAlign}|" +
            "${kgOverride.recordId.orEmpty()}:${kgOverride.offsetMs}:${kgOverride.forceAlign}"
        val autoCrossSource = AuxiliarySourcePreference.autoCrossSourceSupplement(context)
        val savedTranslation = if (transPref == AuxiliarySourcePreference.API_SAVED || transPref == null) {
            SavedSongTranslationStore.read(context, id)
        } else null
        val readingKey = "$id|${baseCandidate.source}|${pronunciationPrefs.getBoolean("enabled", true)}|" +
            "${pronunciationPrefs.getBoolean("korean_enabled", true)}|${pronunciationPrefs.getBoolean("cantonese_$id", false)}|" +
            "${transPref.orEmpty()}|${pronPref.orEmpty()}|$autoCrossSource|${savedTranslation?.updatedAtMs ?: 0L}|$overrideKey|" +
            MessageDigest.getInstance("SHA-256").digest(cleaned.toByteArray()).joinToString("") { "%02x".format(it) }
        val savedApiMap = if (savedTranslation != null) {
            SavedSongTranslationStore.matchLines(savedTranslation, TtmlSubtitleTrack.lines(baseCandidate.ttml))
        } else emptyMap()
        // enrich is called by the lyrics-fetch worker, never by the playback/UI hook.
        // Local readings must be available in the first published native document,
        // even when platform lookup or machine translation blocks/fails later.
        var dictOnlyMap: Map<Int, String> = emptyMap()
        val withLocalReadings = readings[readingKey] ?: runCatching {
            var workingCandidate = baseCandidate
            if (transPref == AuxiliarySourcePreference.API_SAVED && savedApiMap.isNotEmpty()) {
                val attached = TtmlSubtitleTrack.attach(workingCandidate.ttml, savedApiMap, overwrite = true)
                if (attached != null) {
                    val origins = (TtmlAuxiliaryOrigins.read(attached)
                        ?: TtmlAuxiliaryOrigins.original(workingCandidate.source, attached))
                        .copy(translation = setOf("api"))
                    workingCandidate = workingCandidate.copy(ttml = origins.attach(attached))
                }
            }
            val beforePronMap = TtmlSubtitleTrack.subtitleValues(workingCandidate.ttml, true)
            val beforePronCount = beforePronMap.size
            val result = when {
                pronPref == AuxiliarySourcePreference.AMPP ||
                    pronPref in AuxiliarySourcePreference.PLATFORM_SOURCES -> workingCandidate
                pronPref == AuxiliarySourcePreference.OFFLINE -> {
                    val stripped = TRANSLITERATIONS_BLOCK_REGEX
                        .replace(workingCandidate.ttml, "")
                    val dictionary = CrossSourceAuxiliary.dictionary(context, id, stripped)
                    dictOnlyMap = TtmlSubtitleTrack.subtitleValues(dictionary, true)
                    if (dictionary == stripped) workingCandidate else {
                        val origins = (TtmlAuxiliaryOrigins.read(dictionary)
                            ?: TtmlAuxiliaryOrigins.read(workingCandidate.ttml)
                            ?: TtmlAuxiliaryOrigins.original(workingCandidate.source, workingCandidate.ttml))
                            .copy(pronunciation = setOf("dictionary"))
                        workingCandidate.copy(ttml = origins.attach(dictionary))
                    }
                }
                else -> {
                    val dictionary = CrossSourceAuxiliary.dictionary(context, id, workingCandidate.ttml)
                    val afterMap = TtmlSubtitleTrack.subtitleValues(dictionary, true)
                    dictOnlyMap = afterMap.filterKeys { it !in beforePronMap.keys }
                    if (dictionary == workingCandidate.ttml) workingCandidate else {
                        val origins = TtmlAuxiliaryOrigins.read(dictionary)
                            ?: TtmlAuxiliaryOrigins.read(workingCandidate.ttml)
                            ?: TtmlAuxiliaryOrigins.original(workingCandidate.source, workingCandidate.ttml)
                        workingCandidate.copy(ttml = origins.copy(pronunciation = origins.pronunciation + "dictionary").attach(dictionary))
                    }
                }
            }
            val afterPronCount = TtmlSubtitleTrack.subtitleValues(result.ttml, true).size
            AuxiliaryLoadDiagnostics.recordLocalPronunciation(id, (afterPronCount - beforePronCount).coerceAtLeast(0))
            if (readings.size >= 64) readings.keys.firstOrNull()?.let(readings::remove)
            ModernXposedRuntime.log("local pronunciation id=$id source=${baseCandidate.source} " +
                "rows=${TtmlSubtitleTrack.lines(baseCandidate.ttml).size} " +
                "before=$beforePronCount after=$afterPronCount")
            readings[readingKey] = result
            result
        }.getOrElse {
            AuxiliaryLoadDiagnostics.recordLocalPronunciation(id, 0, it.message ?: it.javaClass.simpleName)
            ModernXposedRuntime.log("local pronunciation supplementation failed; retained source lyrics", it)
            baseCandidate
        }
        val basePronMapForSync = TtmlSubtitleTrack.subtitleValues(baseCandidate.ttml, true)
        if (dictOnlyMap.isEmpty() && pronPref != AuxiliarySourcePreference.AMPP && pronPref !in AuxiliarySourcePreference.PLATFORM_SOURCES) {
            val allAfter = TtmlSubtitleTrack.subtitleValues(withLocalReadings.ttml, true)
            dictOnlyMap = if (pronPref == AuxiliarySourcePreference.OFFLINE) allAfter else allAfter.filterKeys { it !in basePronMapForSync.keys }
        }
        val candidate = withLocalReadings
        val progressBaseCandidate = if (pronPref == null && dictOnlyMap.isNotEmpty()) baseCandidate else candidate
        val prefs = context.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val mode = prefs.getString("mode", "off") ?: "off"
        val explicitPlatformNeeded = transPref in AuxiliarySourcePreference.PLATFORM_SOURCES ||
            pronPref in AuxiliarySourcePreference.PLATFORM_SOURCES
        val quality = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(context) ||
            isHostOrNativeSource(candidate.source) ||
            explicitPlatformNeeded
        val transLocallyFinalized = transPref in setOf(
            AuxiliarySourcePreference.AMPP,
            AuxiliarySourcePreference.OFFLINE,
            AuxiliarySourcePreference.API_SAVED,
        )
        val pronLocallyFinalized = pronPref in setOf(
            AuxiliarySourcePreference.AMPP,
            AuxiliarySourcePreference.OFFLINE,
        )
        val allowPlatform = explicitPlatformNeeded ||
            (autoCrossSource && quality && !(transLocallyFinalized && pronLocallyFinalized))
        val effectiveMachineMode = when {
            transPref == AuxiliarySourcePreference.OFFLINE -> "offline"
            transPref == AuxiliarySourcePreference.AMPP ||
                (transPref == AuxiliarySourcePreference.API_SAVED && savedTranslation != null) -> "off"
            else -> mode
        }
        if (transPref == AuxiliarySourcePreference.API_SAVED && savedTranslation != null) {
            AuxiliaryLoadDiagnostics.recordMachineTranslation(
                id = id,
                mode = "api",
                added = TtmlSubtitleTrack.subtitleValues(candidate.ttml).size,
            )
        }
        val revision = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.revision(context)
        val candidateLines = if (effectiveMachineMode in setOf("api", "offline") && transPref != AuxiliarySourcePreference.OFFLINE) {
            TtmlSubtitleTrack.lines(candidate.ttml)
        } else emptyList()
        val existingTrans = if (candidateLines.isNotEmpty()) TtmlSubtitleTrack.subtitleValues(candidate.ttml) else emptyMap()
        val machineNeeded = effectiveMachineMode in setOf("api", "offline") &&
            (transPref == AuxiliarySourcePreference.OFFLINE ||
                candidateLines.indices.any { idx ->
                    ChineseSubtitlePolicy.needsChineseTranslation(candidateLines[idx]) &&
                        existingTrans[idx].isNullOrBlank() &&
                        (transPref != null || savedApiMap[idx].isNullOrBlank())
                })
        if (!allowPlatform && !explicitPlatformNeeded && !machineNeeded) {
            val earlyCandidate = if (transPref == null && savedApiMap.isNotEmpty()) {
                val attached = TtmlSubtitleTrack.attach(candidate.ttml, savedApiMap, overwrite = false)
                if (attached != null && attached != candidate.ttml) {
                    val origins = (TtmlAuxiliaryOrigins.read(attached)
                        ?: TtmlAuxiliaryOrigins.read(candidate.ttml)
                        ?: TtmlAuxiliaryOrigins.original(candidate.source, candidate.ttml))
                    val addedApi = origins.copy(translation = origins.translation + "api").attach(attached)
                    AuxiliaryLoadDiagnostics.recordMachineTranslation(id, "api", added = savedApiMap.size)
                    candidate.copy(ttml = addedApi)
                } else candidate
            } else candidate
            if (!explicitPlatformNeeded && !autoCrossSource && (transPref == null || pronPref == null)) {
                AuxiliaryLoadDiagnostics.recordPlatformLookup(id, skippedReason = "已关闭「自动用其他源补齐」")
            }
            val presented = present(earlyCandidate)
            AuxiliaryLoadDiagnostics.markFinished(context, id, presented.ttml)
            return presented
        }
        val lines = TtmlSubtitleTrack.lines(candidate.ttml)
        if (lines.isEmpty()) {
            val presented = present(candidate)
            AuxiliaryLoadDiagnostics.markFinished(context, id, presented.ttml)
            return presented
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(candidate.ttml.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        val metadata = com.tcrrry.lyrics.metadata.amprovider.xposed.MediaMetadataCache.getMetadataById(id.toString())
        val track = playbackTrack?.takeIf { (it.appleMusicId == 0L || it.appleMusicId == id) &&
            it.title.isNotBlank() && it.artist.isNotBlank() }
            ?: CurrentLyricsSourceStatus.currentTrackProvider?.invoke(id)?.takeIf {
                (it.appleMusicId == 0L || it.appleMusicId == id) && it.title.isNotBlank() && it.artist.isNotBlank()
            }
            ?: metadata?.let {
                DesktopLyricsTrack(it.title?.takeIf(String::isNotBlank) ?: it.originalTitle.orEmpty(),
                    it.artist?.takeIf(String::isNotBlank) ?: it.originalArtist.orEmpty(), it.originalAlbum.orEmpty(),
                    preferredSongDurationMs(it.duration, null), id)
            }?.takeIf { it.title.isNotBlank() && it.artist.isNotBlank() }
        val identity = track?.let { JSONObject().put("title", it.title).put("artist", it.artist)
            .put("album", it.album).put("duration", it.durationMs).toString() }.orEmpty()
        val sourceOrder = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(context)
        val key = "$id|${candidate.source}|$digest|$effectiveMachineMode|$revision|" +
            "${pronunciationPrefs.getBoolean("enabled", true)}|${pronunciationPrefs.getBoolean("korean_enabled", true)}|${pronunciationPrefs.getBoolean("cantonese_$id", false)}|" +
            "${transPref.orEmpty()}|${pronPref.orEmpty()}|$autoCrossSource|${sourceOrder.joinToString(">")}|" +
            "${savedTranslation?.updatedAtMs ?: 0L}|$overrideKey|" +
            "${prefs.getString("active_api_profile", "")}|auto-v4|$identity"
        val cached = completed[key]
        if (cached != null && now() < cached.retryAt) {
            val finalDoc = present(cached.candidate, complete = !working.contains(key) && !(allowPlatform && track == null))
            if (!working.contains(key)) {
                if (allowPlatform && track == null) {
                    AuxiliaryLoadDiagnostics.recordPlatformLookup(
                        id = id,
                        skippedReason = "缺少当前歌曲的歌名/歌手元数据，无法自动跨源搜索",
                    )
                }
                AuxiliaryLoadDiagnostics.markFinished(context, id, finalDoc.ttml)
            }
            return finalDoc
        }
        if (working.add(key)) {
            AuxiliaryLoadDiagnostics.markWorkQueued(id)
            val progress = AuxiliaryEnrichmentProgress(
                base = progressBaseCandidate,
                mode = effectiveMachineMode,
                preferredTranslationSource = transPref,
                preferredPronunciationSource = pronPref,
                platformOverrides = platformOverrides,
                savedApiTranslations = savedApiMap,
                dictionaryPronunciations = dictOnlyMap,
                allowAutoPlatform = autoCrossSource || explicitPlatformNeeded,
            )
            val state = Any()
            var platformDone = !(allowPlatform || explicitPlatformNeeded)
            var platformFailed = false
            var machineDone = effectiveMachineMode !in setOf("api", "offline")
            var machineFailed = false
            var lastDocument = candidate.ttml
            var lastEmission = Long.MIN_VALUE
            fun active() = com.tcrrry.lyrics.plugin.PluginLifetime.alive && isCurrent(id) &&
                revision == com.tcrrry.lyrics.engine.lyrics.LyricsPreference.revision(context)
            fun publish(force: Boolean, markDone: Boolean = false) {
                if (!active()) {
                    if (markDone) working.remove(key)
                    return
                }
                var notifyForCompletion = false
                val changed = synchronized(state) {
                    val finished = platformDone && machineDone
                    val time = now()
                    if (!force && lastEmission != Long.MIN_VALUE && time - lastEmission < INTERMEDIATE_EMIT_INTERVAL_MS) return
                    val result = progress.candidate()
                    val retry = when {
                        !finished -> Long.MAX_VALUE
                        machineFailed -> time + 5_000L
                        (allowPlatform || explicitPlatformNeeded) &&
                            (platformFailed || (progress.missingPlatform() && TtmlSubtitleTrack.subtitleValues(result.ttml).isEmpty())) ->
                            time + 30_000L
                        else -> Long.MAX_VALUE
                    }
                    if (completed.size >= 64) completed.keys.firstOrNull()?.let(completed::remove)
                    completed[key] = Cached(result, retry)
                    if (markDone) working.remove(key)
                    notifyForCompletion = markDone && finished && retry == Long.MAX_VALUE && isHostOrNativeSource(candidate.source)
                    val different = result.ttml != lastDocument
                    lastDocument = result.ttml
                    lastEmission = time
                    different
                }
                val selected = CurrentLyricsSourceStatus.selectedSource(context, id)
                val appliedProvider = LyricsSourceMenuPolicy.provider(CurrentLyricsSourceStatus.appliedSource(context, id))
                val candidateProvider = LyricsSourceMenuPolicy.provider(candidate.source)
                val ownsDisplay = when {
                    appliedProvider != null && appliedProvider != candidateProvider -> false
                    selected != null -> selected == candidateProvider ||
                        (candidateProvider == LyricsSourceMenuPolicy.AMPP &&
                            (appliedProvider == null || appliedProvider == LyricsSourceMenuPolicy.AMPP))
                    else -> true
                }
                // Refresh re-runs current-source arbitration; it does not force this
                // candidate into the host. A previous source's status may still be
                // recorded while this first result is being prepared.
                if ((changed || notifyForCompletion) && ownsDisplay)
                    CurrentLyricsSourceStatus.refreshSilently(id)
            }
            fun finish(machine: Boolean, failed: Boolean = false) {
                val done = synchronized(state) {
                    if (machine) {
                        machineDone = true
                        machineFailed = failed
                    } else {
                        platformDone = true
                        platformFailed = failed
                    }
                    platformDone && machineDone
                }
                try {
                    publish(true, markDone = done)
                } finally {
                    if (done) {
                        working.remove(key)
                        val finalPresented = present(
                            completed[key]?.candidate ?: progress.candidate(),
                            complete = !((allowPlatform || explicitPlatformNeeded) && track == null),
                        )
                        AuxiliaryLoadDiagnostics.markFinished(context, id, finalPresented.ttml)
                    }
                }
            }
            fun machine() {
                if (effectiveMachineMode !in setOf("api", "offline")) return
                runCatching { (worker ?: executor).execute {
                    var failed = false
                    try {
                        if (!active()) return@execute
                        val payload = progress.missingPayload()
                        val missingCount = JSONArray(payload).length()
                        if (missingCount > 0) {
                            var added = 0
                            val accept: (JSONObject) -> Unit = { row ->
                                if (!active()) throw kotlinx.coroutines.CancellationException("歌曲或翻译设置已变更")
                                if (progress.machineRow(row)) added++
                                publish(false)
                            }
                            if (translateRows != null) translateRows.invoke(payload, accept)
                            else {
                                if (effectiveMachineMode == "offline") EmbeddedMlKit.initialize(context)
                                runBlocking {
                                    SupplementTranslation(context).translateWithMode(
                                        payload = payload,
                                        modeOverride = effectiveMachineMode,
                                        emit = accept,
                                    )
                                }
                            }
                            AuxiliaryLoadDiagnostics.recordMachineTranslation(
                                id = id,
                                mode = effectiveMachineMode,
                                added = added,
                                error = if (added == 0) "模型未返回可用的中文译文" else null,
                            )
                        } else {
                            AuxiliaryLoadDiagnostics.recordMachineTranslation(id, effectiveMachineMode, added = 0, skippedReason = "已有译文覆盖全部需要翻译的行")
                        }
                    } catch (error: Exception) {
                        failed = true
                        if (error !is kotlinx.coroutines.CancellationException) {
                            AuxiliaryLoadDiagnostics.recordMachineTranslation(
                                id = id,
                                mode = effectiveMachineMode,
                                added = 0,
                                error = error.message?.take(120).orEmpty().ifBlank { error.javaClass.simpleName },
                            )
                            ModernXposedRuntime.log("auxiliary translation incomplete; retained completed rows", error)
                        }
                    } finally { finish(true, failed) }
                } }.onFailure {
                    AuxiliaryLoadDiagnostics.recordMachineTranslation(id, effectiveMachineMode, 0, error = "翻译任务队列已满")
                    finish(true, true)
                }
            }
            // Local work and platform IO have independent bounded queues. A slow
            // provider, including a previous song's search, cannot hold up local readings/translation.
            if (effectiveMachineMode == "offline" || !(allowPlatform || explicitPlatformNeeded)) machine()
            if (allowPlatform || explicitPlatformNeeded) {
                runCatching { (networkWorker ?: worker ?: platformExecutor).execute {
                    var failed = false
                    try {
                        if (!active()) return@execute
                        if (track != null) {
                            val results = if (platformLookup != null) {
                                platformLookup.invoke(track)
                            } else {
                                val wantedSources = buildSet {
                                    if (transPref in AuxiliarySourcePreference.PLATFORM_SOURCES) {
                                        add(transPref!!)
                                    }
                                    if (pronPref in AuxiliarySourcePreference.PLATFORM_SOURCES) {
                                        add(pronPref!!)
                                    }
                                }
                                fun findCachedCandidate(src: String): com.tcrrry.lyrics.sources.DirectLyricsRepository.Result? {
                                    val ov = platformOverrides[src]
                                    val byOverride = ov?.recordId?.let { recId ->
                                        TcrrryLyricsHistory.entries(context, id).firstOrNull {
                                            it.source == src && it.recordId == recId
                                        }
                                    }
                                    return byOverride
                                        ?: TcrrryLyricsHistory.selected(context, id, src)
                                        ?: TcrrryLyricsHistory.best(context, id, src)
                                }
                                fun findPreferredCandidate(src: String): com.tcrrry.lyrics.sources.DirectLyricsRepository.Result? =
                                    findCachedCandidate(src)
                                        ?: platformRepository.fetchBestFromSource(
                                            src, track.title, track.artist, track.album, track.durationMs, appleMusicId = id,
                                        )?.also { TcrrryLyricsHistory.remember(context, id, it) }
                                if (wantedSources.isNotEmpty() && transPref != null && pronPref != null) {
                                    wantedSources.mapNotNull(::findPreferredCandidate)
                                } else {
                                    val cachedByProvider = AuxiliarySourcePreference.PLATFORM_SOURCES
                                        .associateWith(::findCachedCandidate)
                                    val cachedList = cachedByProvider.values.filterNotNull()
                                    val cachedCoversWanted = wantedSources.all { cachedByProvider[it] != null }
                                    val currentTrans = if (existingTrans.isNotEmpty()) existingTrans
                                        else TtmlSubtitleTrack.subtitleValues(candidate.ttml)
                                    val needsTrans = transPref == null &&
                                        lines.indices.any { idx ->
                                            ChineseSubtitlePolicy.needsChineseTranslation(lines[idx]) &&
                                                currentTrans[idx].isNullOrBlank()
                                        }
                                    val cachedHasTrans = !needsTrans || cachedList.any {
                                        it.score >= 50 && it.translatedLyrics.isNotBlank()
                                    }
                                    val autoResults = if (cachedByProvider.values.all { it != null } ||
                                        (!autoCrossSource && cachedCoversWanted) ||
                                        (cachedList.isNotEmpty() && cachedCoversWanted && cachedHasTrans)
                                    ) {
                                        cachedList.toMutableList()
                                    } else {
                                        val fetched = platformRepository.resolveLyrics(
                                            track.title, track.artist, track.album, track.durationMs, appleMusicId = id,
                                        ).let { listOf(it) + it.alternatives }
                                            .filter { it.lyrics.isNotBlank() }
                                            .toMutableList()
                                        fetched.filter { it.score >= 50 }
                                            .forEach { TcrrryLyricsHistory.remember(context, id, it) }
                                        cachedByProvider.forEach { (src, cached) ->
                                            if (cached != null && fetched.none { it.source == src }) {
                                                fetched += cached
                                            }
                                        }
                                        fetched
                                    }
                                    wantedSources.forEach { src ->
                                        val preferred = findCachedCandidate(src)
                                        if (preferred != null) {
                                            autoResults.removeAll { it.source == src }
                                            autoResults += preferred
                                        } else if (autoResults.none { it.source == src && it.score >= 50 }) {
                                            platformRepository.fetchBestFromSource(
                                                src, track.title, track.artist, track.album, track.durationMs, appleMusicId = id,
                                            )?.let {
                                                TcrrryLyricsHistory.remember(context, id, it)
                                                autoResults.removeAll { r -> r.source == src }
                                                autoResults += it
                                            }
                                        }
                                    }
                                    autoResults
                                }
                            }
                            val eligible = results.filter {
                                it.source in AuxiliarySourcePreference.PLATFORM_SOURCES &&
                                    (it.score >= 50 ||
                                        platformOverrides[it.source]?.recordId == it.recordId ||
                                        platformOverrides[it.source]?.forceAlign == true)
                            }
                            val orderedResults = results.sortedWith(
                                compareBy<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>(
                                    { sourceOrder.indexOf(it.source).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } },
                                    { -it.score },
                                ),
                            )
                            val beforeDoc = progress.candidate().ttml
                            val beforeTrans = TtmlSubtitleTrack.subtitleValues(beforeDoc).size
                            val beforePron = TtmlSubtitleTrack.subtitleValues(beforeDoc, true).size
                            orderedResults.forEach(progress::platformResult)
                            val afterDoc = progress.candidate().ttml
                            val addedTrans = (TtmlSubtitleTrack.subtitleValues(afterDoc).size - beforeTrans).coerceAtLeast(0)
                            val addedPron = (TtmlSubtitleTrack.subtitleValues(afterDoc, true).size - beforePron).coerceAtLeast(0)
                            val best = eligible.maxByOrNull { it.score }
                            val unalignedReason = if (best != null && addedTrans == 0 && addedPron == 0) {
                                val hasRemoteAux = best.translatedLyrics.isNotBlank() || best.romanizedLyrics.isNotBlank() || best.romanizedWordLyrics.isNotBlank()
                                if (!hasRemoteAux) "第三方匹配歌词本身不含译文或发音"
                                else {
                                    val ov = platformOverrides[best.source]
                                    val analysis = CrossSourceAuxiliary.analyzeAlignment(
                                        beforeDoc,
                                        best,
                                        manualOffsetMs = ov?.offsetMs ?: 0L,
                                        forceAlign = ov?.forceAlign == true,
                                    )
                                    val deltaMs = analysis.medianDeltaMs
                                    if (deltaMs != null && kotlin.math.abs(deltaMs) > 1200L) {
                                        val sign = if (deltaMs > 0L) "+" else "-"
                                        val sec = String.format(java.util.Locale.US, "%.1f", kotlin.math.abs(deltaMs) / 1000.0)
                                        "时间轴差 $sign${sec} 秒导致未对齐（点进 ${best.source} 详情可校正偏移或强制使用）"
                                    } else {
                                        "逐行文本或时间轴偏差超过 1.2 秒（点进 ${best.source} 详情可调整偏移或强制使用）"
                                    }
                                }
                            } else null
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = id,
                                matchedSource = best?.source,
                                matchedScore = best?.score ?: results.maxOfOrNull { it.score } ?: 0,
                                addedTranslation = addedTrans,
                                addedPronunciation = addedPron,
                                unalignedReason = unalignedReason,
                            )
                        } else {
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = id,
                                skippedReason = "缺少当前歌曲的歌名/歌手元数据，无法自动跨源搜索",
                            )
                        }
                    } catch (error: Exception) {
                        failed = true
                        AuxiliaryLoadDiagnostics.recordPlatformLookup(
                            id = id,
                            error = error.message?.take(120).orEmpty().ifBlank { error.javaClass.simpleName },
                        )
                        ModernXposedRuntime.log("platform auxiliary lookup unavailable; retained local results", error)
                    } finally {
                        finish(false, failed)
                        // Paid API translation keeps its provider-first policy.
                        if (effectiveMachineMode == "api") machine()
                    }
                } }.onFailure {
                    AuxiliaryLoadDiagnostics.recordPlatformLookup(id, error = "跨源搜索队列繁忙")
                    finish(false, true)
                    if (effectiveMachineMode == "api") machine()
                }
            } else if (effectiveMachineMode !in setOf("api", "offline")) {
                val skipMsg = if (!autoCrossSource && (transPref == null || pronPref == null)) {
                    "已关闭「自动用其他源补齐」"
                } else {
                    "质量优先未开启且未选择宿主/原生来源"
                }
                AuxiliaryLoadDiagnostics.recordPlatformLookup(id, skippedReason = skipMsg)
                finish(false)
            } else {
                val skipMsg = if (!autoCrossSource && (transPref == null || pronPref == null)) {
                    "已关闭「自动用其他源补齐」"
                } else {
                    "质量优先未开启且未选择宿主/原生来源"
                }
                AuxiliaryLoadDiagnostics.recordPlatformLookup(id, skippedReason = skipMsg)
            }
        }
        // An inline/fast completion may happen before the first candidate is published.
        // Re-read the cache instead of returning the snapshot taken before enqueueing.
        return present(
            completed[key]?.candidate ?: cached?.candidate ?: candidate,
            complete = !working.contains(key) && !((allowPlatform || explicitPlatformNeeded) && track == null),
        )
    }
}

/** Textual edits preserve syllable timing and whitespace in Apple's original body. */
internal object TtmlSubtitleTrack {
    private val paragraph = Regex("(?is)<p\\b([^>]*)>(.*?)</p\\s*>")
    private val key = Regex("\\bitunes:key\\s*=\\s*([\"'])(.*?)\\1", RegexOption.IGNORE_CASE)
    private val markup = Regex("(?is)<[^>]+>")
    private val root = Regex("(?is)<tt\\b[^>]*>")

    fun cleanChineseSubtitles(ttml: String): String {
        val track = Regex("(?is)<translations\\b[^>]*>.*?</translations\\s*>").find(ttml) ?: return ttml
        // The embedded cache only supplies Chinese subtitle tracks. Preserve
        // other language tracks from the upstream TTML sources.
        if (!Regex("xml:lang\\s*=\\s*[\"']zh(?:-Hans|-CN)?[\"']", RegexOption.IGNORE_CASE)
                .containsMatchIn(track.value)) return ttml
        val rows = lines(ttml)
        val paragraphs = paragraph.findAll(ttml).toList()
        val ids = paragraphs.mapIndexed { index, match ->
            key.find(match.groupValues[1])?.groupValues?.get(2) ?: "TcrrryL${index + 1}"
        }
        val entries = Regex("(?is)<text\\b[^>]*\\bfor=[\"']([^\"']+)[\"'][^>]*>(.*?)</text>")
            .findAll(track.value).associate { it.groupValues[1] to LyricsAuxiliaryText.plain(it.groupValues[2]) }
        val useful = ids.mapIndexedNotNull { index, id ->
            ChineseSubtitlePolicy.usable(rows.getOrElse(index) { "" }, entries[id])?.let { index to it }
        }.toMap()
        if (!ChineseSubtitlePolicy.isChineseSong(rows) && useful.isNotEmpty() &&
            useful.size == entries.values.count { it.isNotBlank() }) return ttml
        val without = ttml.removeRange(track.range)
        val rebuilt = attach(without, useful)
        if (rebuilt != null) return rebuilt
        // Remove the forced foreign language used solely to expose the subtitle button.
        val tag = root.find(without) ?: return without
        return without.replaceRange(tag.range, tag.value.replace(
            Regex("xml:lang\\s*=\\s*[\"']ko[\"']"), "xml:lang=\"zh\""))
    }

    fun cleanRedundantPronunciation(ttml: String): String {
        val track = auxiliaryBlock(ttml, pronunciation = true) ?: return ttml
        val rows = lines(ttml)
        val paragraphs = paragraph.findAll(ttml).take(1000).toList()
        val originalByKey = paragraphs.mapIndexed { index, match ->
            val id = key.find(match.groupValues[1])?.groupValues?.get(2) ?: "TcrrryL${index + 1}"
            id to rows.getOrElse(index) { "" }
        }.toMap()
        val entries = auxiliaryEntries.findAll(track.value).toList()
        val langAttrRegex = Regex("""\bxml:lang\s*=\s*(["'])(.*?)\1""", RegexOption.IGNORE_CASE)
        val rootLang = TtmlOriginalLanguage.read(ttml) ?: root.find(ttml)?.value?.let { tag ->
            langAttrRegex.find(tag)?.groupValues?.get(2)
        }
        val trackLang = Regex("""<transliteration\b([^>]*)>""", RegexOption.IGNORE_CASE).find(track.value)?.groupValues?.get(1)?.let { attrs ->
            langAttrRegex.find(attrs)?.groupValues?.get(2)
        }
        val hasHangul = rows.any { Regex("[가-힣]").containsMatchIn(it) }
        val effectiveRootLang = rootLang?.takeUnless { it.equals("ko", ignoreCase = true) && !hasHangul }
        val effectiveTrackLang = trackLang?.takeUnless { it.equals("ko-Latn", ignoreCase = true) && !hasHangul }
        val pronByKey = entries.mapNotNull { entry ->
            val id = auxiliaryFor.find(entry.groupValues[1])?.groupValues?.get(2) ?: return@mapNotNull null
            val plain = LyricsAuxiliaryText.plain(entry.groupValues[2]).takeIf(String::isNotBlank) ?: return@mapNotNull null
            id to plain
        }.toMap()
        val scopePairs = paragraphs.mapIndexed { index, match ->
            val id = key.find(match.groupValues[1])?.groupValues?.get(2) ?: "TcrrryL${index + 1}"
            rows.getOrElse(index) { "" } to pronByKey[id]
        }
        val songScope = PronunciationSubtitlePolicy.classifySong(scopePairs, effectiveRootLang, effectiveTrackLang)
        var block = track.value
        var changed = false
        var usefulCount = 0
        entries.asReversed().forEach { entry ->
            val id = auxiliaryFor.find(entry.groupValues[1])?.groupValues?.get(2)
            val plain = LyricsAuxiliaryText.plain(entry.groupValues[2])
            if (plain.isBlank()) return@forEach
            val orig = id?.let(originalByKey::get)
            if (orig != null && PronunciationSubtitlePolicy.usable(orig, plain, songScope) == null) {
                val start = entry.range.first + entry.value.indexOf('>') + 1
                val end = entry.range.first + entry.value.lastIndexOf('<')
                if (start in 0..end && end <= block.length) {
                    block = block.substring(0, start) + " " + block.substring(end)
                    changed = true
                } else {
                    usefulCount++
                }
            } else {
                usefulCount++
            }
        }
        if (!changed) return ttml
        if (usefulCount > 0) return ttml.replaceRange(track.range, block)
        var result = ttml.removeRange(track.range)
        val old = DesktopLyricsPresentation.fromTtml(result)
        if (old?.pronunciation == true) {
            val updated = old.copy(
                pronunciation = false,
                primaryPronunciation = false,
                nativePronunciation = false,
                offlinePronunciation = false,
                offlinePronunciationLanguages = emptySet(),
            ).marker()
            result = result.replace(Regex("<!--tcrrry-lyrics-v1 .*?-->"), updated)
        }
        TtmlAuxiliaryOrigins.read(result)?.takeIf { it.pronunciation.isNotEmpty() }?.let { origins ->
            result = origins.copy(pronunciation = emptySet()).attach(result)
        }
        if (auxiliaryBlock(result, pronunciation = false) == null) {
            val tag = root.find(result)
            if (tag != null &&
                Regex("""\bxml:lang\s*=\s*["']ko["']""", RegexOption.IGNORE_CASE).containsMatchIn(tag.value) &&
                !hasHangul) {
                val origLang = TtmlOriginalLanguage.read(ttml)?.takeUnless { it.equals("ko", ignoreCase = true) }
                val updatedTag = if (origLang != null) {
                    tag.value.replace(Regex("""\bxml:lang\s*=\s*["']ko["']""", RegexOption.IGNORE_CASE), "xml:lang=\"${escape(origLang)}\"")
                } else {
                    tag.value.replace(Regex("""\s*\bxml:lang\s*=\s*["']ko["']""", RegexOption.IGNORE_CASE), "")
                }
                result = result.replaceRange(tag.range, updatedTag)
            }
        }
        return result
    }

    fun lines(ttml: String): List<String> = paragraph.findAll(ttml).map { match ->
        LyricsAuxiliaryText.plain(markup.replace(match.groupValues[2], " "))
            .replace(Regex("\\s+"), " ").trim()
    }.take(1000).toList()

    private val auxiliaryEntries = Regex("""(?is)<text\b([^>]*)>(.*?)</text\s*>""")
    private val emptyAuxiliary = Regex("""(?is)<text\b([^>]*)/\s*>""")
    private val auxiliaryFor = Regex("""\bfor\s*=\s*(["'])(.*?)\1""")
    private fun auxiliaryBlock(ttml: String, pronunciation: Boolean): MatchResult? =
        Regex(if (pronunciation) """(?is)<transliterations\b[^>]*>.*?</transliterations\s*>"""
              else """(?is)<translations\b[^>]*>.*?</translations\s*>""").find(ttml)

    fun subtitleValues(ttml: String, pronunciation: Boolean = false): Map<Int, String> {
        val block = auxiliaryBlock(ttml, pronunciation) ?: run {
            val normalized = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(ttml)
            if (normalized === ttml || normalized == ttml) return emptyMap()
            auxiliaryBlock(normalized, pronunciation) ?: return emptyMap()
        }
        val values = auxiliaryEntries.findAll(block.value).associate { entry ->
            auxiliaryFor.find(entry.groupValues[1])?.groupValues?.get(2).orEmpty() to
                markup.replace(entry.groupValues[2], "").trim()
        }
        return paragraph.findAll(ttml).take(1000).mapIndexedNotNull { index, match ->
            val id = key.find(match.groupValues[1])?.groupValues?.get(2) ?: "TcrrryL${index + 1}"
            values[id]?.takeIf(String::isNotBlank)?.let { index to it }
        }.toMap()
    }

    fun attach(
        ttml: String,
        translated: Map<Int, String>,
        overwrite: Boolean = false,
        replaceIndices: Set<Int> = emptySet(),
    ): String? =
        attachTrack(ttml, translated, false, overwrite, replaceIndices)
    fun attachPronunciation(
        ttml: String,
        values: Map<Int, String>,
        overwrite: Boolean = false,
        replaceIndices: Set<Int> = emptySet(),
    ): String? =
        attachTrack(ttml, values, true, overwrite, replaceIndices)
    private fun attachTrack(
        ttml: String,
        translated: Map<Int, String>,
        pronunciation: Boolean,
        overwrite: Boolean = false,
        replaceIndices: Set<Int> = emptySet(),
    ): String? {
        val original = lines(ttml)
        if (!pronunciation && ChineseSubtitlePolicy.isChineseSong(original)) return null
        val pronScope = if (pronunciation) {
            val langAttrRegex = Regex("""\bxml:lang\s*=\s*(["'])(.*?)\1""", RegexOption.IGNORE_CASE)
            val rootLang = TtmlOriginalLanguage.read(ttml) ?: root.find(ttml)?.value?.let { tag ->
                langAttrRegex.find(tag)?.groupValues?.get(2)
            }
            val hasHangul = original.any { Regex("[가-힣]").containsMatchIn(it) }
            val effectiveRootLang = rootLang?.takeUnless { it.equals("ko", ignoreCase = true) && !hasHangul }
            PronunciationSubtitlePolicy.classifySong(
                original.mapIndexed { index, line -> line to translated[index] },
                effectiveRootLang,
                transliterationLanguage = null,
            )
        } else PronunciationSubtitlePolicy.SongPronunciationScope.OTHER
        val useful = translated.mapNotNull { (index, value) ->
            original.getOrNull(index)?.let {
                if (pronunciation) PronunciationSubtitlePolicy.usable(it, value, pronScope) else ChineseSubtitlePolicy.usable(it, value)
            }?.let { index to it }
        }.toMap()
        if (useful.isEmpty()) return null
        val matches = paragraph.findAll(ttml).take(1000).toList()
        if (matches.isEmpty()) return null
        val keys = matches.mapIndexed { index, match ->
            key.find(match.groupValues[1])?.groupValues?.get(2) ?: "TcrrryL${index + 1}"
        }
        val indexByKey = keys.withIndex().associate { (index, k) -> k to index }
        val existingBlock = auxiliaryBlock(ttml, pronunciation)
        if (overwrite && existingBlock != null) {
            val stripped = ttml.removeRange(existingBlock.range)
            return attachTrack(stripped, useful, pronunciation, overwrite = false)
        }
        val existing = existingBlock
        if (existing != null) {
            // Keep every populated native entry byte-for-byte; replace blanks or explicitly replaceable fallback rows only.
            val desired = useful.mapKeys { keys[it.key] }
            val entries = auxiliaryEntries.findAll(existing.value).toList()
            val present = (entries.asSequence() + emptyAuxiliary.findAll(existing.value))
                .mapNotNull { auxiliaryFor.find(it.groupValues[1])?.groupValues?.get(2) }.toSet()
            var block = existing.value
            var changed = false
            entries.asReversed().forEach { entry ->
                val id = auxiliaryFor.find(entry.groupValues[1])?.groupValues?.get(2)
                val value = desired[id]
                val replaceable = markup.replace(entry.groupValues[2], "").isBlank() ||
                    (id != null && indexByKey[id] in replaceIndices)
                if (value != null && replaceable) {
                    val start = entry.range.first + entry.value.indexOf('>') + 1
                    val end = entry.range.first + entry.value.lastIndexOf('<')
                    block = block.substring(0, start) + escape(value) + block.substring(end)
                    changed = true
                }
            }
            emptyAuxiliary.findAll(block).toList().asReversed().forEach { entry ->
                val id = auxiliaryFor.find(entry.groupValues[1])?.groupValues?.get(2)
                desired[id]?.let { value ->
                    block = block.replaceRange(entry.range, "<text${entry.groupValues[1]}>${escape(value)}</text>")
                    changed = true
                }
            }
            val missing = desired.filterKeys { it !in present }
            if (missing.isNotEmpty()) {
                val closing = if (pronunciation) "</transliteration>" else "</translation>"
                val at = block.indexOf(closing)
                if (at < 0) return null
                val added = missing.entries.joinToString("") { "<text for=\"${escape(it.key)}\">${escape(it.value)}</text>" }
                block = block.substring(0, at) + added + block.substring(at)
                changed = true
            }
            return if (changed) ttml.replaceRange(existing.range, block) else null
        }
        var modified = ttml
        for (index in matches.indices.reversed()) {
            if (key.containsMatchIn(matches[index].groupValues[1])) continue
            val at = matches[index].range.first + matches[index].value.indexOf('>')
            modified = modified.substring(0, at) + " itunes:key=\"${keys[index]}\"" + modified.substring(at)
        }
        val entries = keys.mapIndexed { index, value ->
            "<text for=\"${escape(value)}\">${escape(useful[index].orEmpty().ifBlank { " " })}</text>"
        }.joinToString("")
        val track = if (pronunciation) "<transliterations><transliteration xml:lang=\"ko-Latn\">" +
            entries + "</transliteration></transliterations>" else
            "<translations><translation type=\"subtitle\" xml:lang=\"zh-Hans\">" + entries + "</translation></translations>"
        val metadata = Regex("(?is)<iTunesMetadata\\b[^>]*>").find(modified)
        modified = if (metadata != null) {
            val at = metadata.range.last + 1
            modified.substring(0, at) + track + modified.substring(at)
        } else {
            val container = "<iTunesMetadata xmlns=\"http://music.apple.com/lyric-ttml-internal\">" +
                track + "</iTunesMetadata>"
            val metadataTag = Regex("(?is)<metadata\\b[^>]*>").find(modified)
            val headTag = Regex("(?is)<head\\b[^>]*>").find(modified)
            val insertion = when {
                metadataTag != null -> metadataTag.range.last + 1 to container
                headTag != null -> headTag.range.last + 1 to "<metadata>$container</metadata>"
                else -> (Regex("(?is)<body\\b").find(modified)?.range?.first ?: return null) to
                    "<head><metadata>$container</metadata></head>"
            }
            modified.substring(0, insertion.first) + insertion.second + modified.substring(insertion.first)
        }
        val rootMatch = root.find(modified) ?: return null
        var tag = rootMatch.value
        if (!tag.contains("xmlns:itunes=")) {
            tag = tag.dropLast(1) + " xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\">"
        }
        tag = if (Regex("\\bxml:lang\\s*=").containsMatchIn(tag)) {
            tag.replace(Regex("\\bxml:lang\\s*=\\s*([\"']).*?\\1"), "xml:lang=\"ko\"")
        } else tag.dropLast(1) + " xml:lang=\"ko\">"
        return TtmlOriginalLanguage.preserve(ttml,modified.replaceRange(rootMatch.range, tag))
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")
}
