package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import android.content.Context
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter
import com.tcrrry.lyrics.engine.model.CustomLyricsSources
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.Executors

data class DesktopLyricsTrack(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val appleMusicId: Long = 0L,
    val explicitSource: Boolean = false,
)

/** Runs the original Desktop Lyrics provider search off the Apple Music hook thread. */
internal class DesktopLyricsSource(
    private val context: Context,
    private val customRepository: DirectLyricsRepository? = null,
) {
    private val orderProvider: () -> List<String> = {
        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(context) ?: emptyList()
    }
    private val lrclibProvider: () -> Boolean = {
        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lrclibFallbackEnabled(context)
    }
    private val repository by lazy { customRepository ?: DirectLyricsRepository(false, orderProvider, lrclibProvider) }
    private val wordRepository by lazy { customRepository ?: DirectLyricsRepository(true, orderProvider, lrclibProvider) }
    private val supplement = DesktopLyricsSupplement(context)
    private val completedTranslations = TranslationOutcomeCache()
    private val translationRevisions = ConcurrentHashMap<Long, Int>()
    private val translating = ConcurrentHashMap.newKeySet<String>()
    private val autoAuxFetchedKeys = ConcurrentHashMap.newKeySet<String>()
    private val activeTranslationKeys = ConcurrentHashMap<Long, String>()
    private val translationExecutor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(2, 2, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2), { task ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, "tcrrry-lyrics-translation").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy())
    private class SearchState {
        val first = CompletableFuture<DirectLyricsRepository.Result>()
        @Volatile var final: DirectLyricsRepository.Result? = null
        @Volatile var deliveredBeforeFinal = false
        var delivered: DirectLyricsRepository.Result? = null
        @Volatile var finishedAtMs: Long = 0L
        @Volatile var job: FutureTask<Unit>? = null
    }
    private val searches = ConcurrentHashMap<String, SearchState>()
    private val retryCounts = ConcurrentHashMap<String, Int>()
    private val retryExecutor = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "tcrrry-lyrics-retry").apply { isDaemon = true }
    }
    private val searchExecutor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(2, 2, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2), { task ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, "tcrrry-lyrics-search").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy())

    private fun isStillCurrentSong(id: Long): Boolean {
        val cur = CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId
        return cur == null || cur == id
    }

    // Keep completed matches for replay, cancel only unfinished searches.
    fun onTrackChanged(id: Long?) {
        if (id == null) return
        val prefix = "$id|"
        searches.forEach { (key, state) ->
            if (!key.startsWith(prefix) && state.final == null && searches.remove(key, state)) {
                state.job?.let { job ->
                    job.cancel(true)
                    searchExecutor.remove(job)
                }
                state.first.complete(DirectLyricsRepository.Result())
                retryCounts.remove(key)
            }
        }
    }

    fun invalidate(appleMusicId: Long) {
        activeTranslationKeys.remove(appleMusicId)
        translationRevisions.compute(appleMusicId) { _, previous -> (previous ?: 0) + 1 }
        completedTranslations.invalidate(appleMusicId)
        val prefix = "$appleMusicId|"
        searches.entries.filter { it.key.startsWith(prefix) }.forEach {
            if (searches.remove(it.key, it.value)) {
                it.value.job?.cancel(true)
                it.value.first.complete(DirectLyricsRepository.Result())
            }
        }
        autoAuxFetchedKeys.filter { it.startsWith(prefix) }.forEach(autoAuxFetchedKeys::remove)
        retryCounts.keys.filter { it.startsWith(prefix) }.forEach(retryCounts::remove)
    }

    fun invalidateAuxiliaries(appleMusicId: Long) {
        activeTranslationKeys.remove(appleMusicId)
        translationRevisions.compute(appleMusicId) { _, previous -> (previous ?: 0) + 1 }
        completedTranslations.invalidate(appleMusicId)
        val prefix = "$appleMusicId|"
        autoAuxFetchedKeys.filter { it.startsWith(prefix) }.forEach(autoAuxFetchedKeys::remove)
        translating.filter { it.startsWith(prefix) }.forEach(translating::remove)
    }

    fun fetch(track: DesktopLyricsTrack): AutoLyricsCandidate? {
        CurrentLyricsSourceStatus.rememberMatchInput(context, track)
        if (track.title.isBlank() || track.artist.isBlank()) return null
        val selected = CurrentLyricsSourceStatus.selectedSource(context, track.appleMusicId)
        val excluded = selected?.let { CurrentLyricsSourceStatus.excludedRecords(context, track.appleMusicId, it) }.orEmpty()
        val customOrder = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(context).orEmpty()
        val lrclibOn = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lrclibFallbackEnabled(context)
        val key = listOf(track.appleMusicId, track.title, track.artist, track.album, track.durationMs, selected, excluded.sorted(), com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(context), customOrder, lrclibOn).joinToString("|")
        val result = if (selected == null) findAuto(track, key) else {
            val saved = TcrrryLyricsHistory.selected(context, track.appleMusicId, selected)
                ?: TcrrryLyricsHistory.best(context, track.appleMusicId, selected, excluded,
                    wordFirst = !com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(context))
            saved?.let { found ->
                repository.completeQqLyrics(found).also { repaired ->
                    if (repaired !== found) TcrrryLyricsHistory.remember(context, track.appleMusicId, repaired)
                }
            }
                ?: repository.rematch(selected, track.title, track.artist, track.album,
                    track.durationMs, excluded, track.appleMusicId)?.also {
                    TcrrryLyricsHistory.remember(context, track.appleMusicId, it)
                }
        } ?: return null
        ModernXposedRuntime.log(
            "Desktop Lyrics provider result source=${result.source.ifBlank { "none" }} " +
                "score=${result.score} lines=${result.lyrics.lineSequence().count()} " +
                "word=${result.wordLyrics.isNotBlank()} translation=${result.translatedLyrics.isNotBlank()}",
        )
        CurrentLyricsSourceStatus.rememberRecord(
            context, track.appleMusicId, result.source, result.recordId,
        )
        CurrentLyricsSourceStatus.rememberMatchResult(context, track.appleMusicId, result)
        val offset = CurrentLyricsSourceStatus.offsetMs(context, track.appleMusicId, result.source)
        val estimated = DesktopLyricsTtmlConverter.estimatedLines(result, track.durationMs)
        val translationPrefs = context.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val mode = translationPrefs.getString("mode", "off").orEmpty()
        val transPref = AuxiliarySourcePreference.translationSource(context, track.appleMusicId)
        val pronPref = AuxiliarySourcePreference.pronunciationSource(context, track.appleMusicId)
        val autoCrossSource = AuxiliarySourcePreference.autoCrossSourceSupplement(context)
        val sourceOrder = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(context)
        val hideCredits = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.hideOpeningCredits(context)
        val smoothUnits = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.smoothShortUnits(context)
        val qqOv = AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.QQ)
        val neOv = AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.NETEASE)
        val kgOv = AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.KUGOU)
        val overrideKey = "${qqOv.recordId.orEmpty()}:${qqOv.offsetMs}:${qqOv.forceAlign}|" +
            "${neOv.recordId.orEmpty()}:${neOv.offsetMs}:${neOv.forceAlign}|" +
            "${kgOv.recordId.orEmpty()}:${kgOv.offsetMs}:${kgOv.forceAlign}"
        val savedTranslation = if (transPref == AuxiliarySourcePreference.API_SAVED || transPref == null) {
            SavedSongTranslationStore.read(context, track.appleMusicId)
        } else null
        val amppHostDocs = if (
            transPref == AuxiliarySourcePreference.AMPP ||
            pronPref == AuxiliarySourcePreference.AMPP ||
            (autoCrossSource && (transPref == null || pronPref == null))
        ) {
            CurrentLyricsSourceStatus.hostDocumentsProvider?.invoke(track.appleMusicId).orEmpty()
        } else emptyList()
        val amppHostSignature = if (amppHostDocs.isEmpty()) "" else amppHostDocs.joinToString(",") { it.hashCode().toString() }
        val allowOwnTrans = transPref == null || transPref == result.source
        val allowOwnPron = pronPref == null || pronPref == result.source
        val rawBuiltInTtml = if ((allowOwnTrans && result.translatedLyrics.isNotBlank()) ||
            (allowOwnPron && (result.romanizedLyrics.isNotBlank() || result.romanizedWordLyrics.isNotBlank()))
        ) {
            DesktopLyricsTtmlConverter.convert(
                result,
                track.durationMs,
                offset,
                primaryPronunciation = false,
                smoothShortUnits = smoothUnits,
                hideOpeningCredits = hideCredits,
            )
        } else null
        val builtInTransIndices = if (allowOwnTrans && rawBuiltInTtml != null && result.translatedLyrics.isNotBlank()) {
            TtmlSubtitleTrack.subtitleValues(rawBuiltInTtml, pronunciation = false).keys
        } else emptySet()
        val builtInPronIndices = if (allowOwnPron && rawBuiltInTtml != null &&
            (result.romanizedLyrics.isNotBlank() || result.romanizedWordLyrics.isNotBlank())
        ) {
            TtmlSubtitleTrack.subtitleValues(rawBuiltInTtml, pronunciation = true).keys
        } else emptySet()
        val otherPlatformOrder = sourceOrder.filter {
            it in AuxiliarySourcePreference.PLATFORM_SOURCES && it != result.source
        }
        val waitingAutoPlatformCheck = autoCrossSource &&
            (transPref == null || pronPref == null) &&
            otherPlatformOrder.any { provider ->
                val hasCached = TcrrryLyricsHistory.selected(context, track.appleMusicId, provider) != null ||
                    TcrrryLyricsHistory.best(context, track.appleMusicId, provider) != null
                !hasCached && !autoAuxFetchedKeys.contains("${track.appleMusicId}|$provider")
            }
        val skipAutoSupplement = (transPref != null && transPref != AuxiliarySourcePreference.OFFLINE) ||
            (transPref == null && waitingAutoPlatformCheck)
        val effectiveTranslationMode = if (transPref == AuxiliarySourcePreference.OFFLINE) "offline" else mode
        val supplementBase = if (transPref != null && transPref != result.source) {
            result.copy(translatedLyrics = "")
        } else result
        val translationKey = "$key|${result.source}|${result.recordId}|$effectiveTranslationMode|${translationRevisions[track.appleMusicId] ?: 0}|" +
            "${translationPrefs.getString("active_api_profile", "")}|" +
            "${transPref.orEmpty()}|${pronPref.orEmpty()}|$autoCrossSource|${sourceOrder.joinToString(">")}|" +
            "${savedTranslation?.updatedAtMs ?: 0L}|$overrideKey|$amppHostSignature|auto-v4|" +
            "${result.lyrics.hashCode()}|${result.wordLyrics.hashCode()}|${result.translatedLyrics.hashCode()}|${result.romanizedLyrics.hashCode()}|${result.romanizedWordLyrics.hashCode()}"
        activeTranslationKeys[track.appleMusicId] = translationKey
        val translationOutcome = completedTranslations[translationKey]
        val complete = if (!skipAutoSupplement && effectiveTranslationMode in setOf("api", "offline")) {
            translationOutcome?.also {
                CurrentLyricsSourceStatus.rememberTranslationStatus(context, track.appleMusicId, it.status)
                AuxiliaryLoadDiagnostics.recordMachineTranslation(
                    track.appleMusicId,
                    effectiveTranslationMode,
                    added = it.result.supplementalTranslationStarts.size,
                    skippedReason = if (it.result.supplementalTranslationStarts.isEmpty() && !it.retryable) it.status else null,
                    error = if (it.retryable) it.status else null,
                )
            }?.result ?: supplementBase.also {
                if (translating.add(translationKey)) {
                    AuxiliaryLoadDiagnostics.markWorkQueued(track.appleMusicId)
                    CurrentLyricsSourceStatus.rememberTranslationStatus(context, track.appleMusicId, "正在检查平台译文并补充缺失句子")
                    runCatching { translationExecutor.execute {
                        try {
                            val filled = supplement.fill(supplementBase, effectiveTranslationMode, estimated)
                            if (activeTranslationKeys[track.appleMusicId] == translationKey) {
                                completedTranslations[translationKey] = filled
                                CurrentLyricsSourceStatus.rememberTranslationStatus(context, track.appleMusicId, filled.status)
                                AuxiliaryLoadDiagnostics.recordMachineTranslation(
                                    track.appleMusicId,
                                    effectiveTranslationMode,
                                    added = filled.result.supplementalTranslationStarts.size,
                                    skippedReason = if (filled.result.supplementalTranslationStarts.isEmpty() && !filled.retryable) filled.status else null,
                                    error = if (filled.retryable) filled.status else null,
                                )
                                if (DesktopLyricsUpdatePolicy.changed(supplementBase, filled.result, track.durationMs) &&
                                    isStillCurrentSong(track.appleMusicId)) {
                                    CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                                }
                                AuxiliaryLoadDiagnostics.markFinished(context, track.appleMusicId)
                            }
                        } finally { translating.remove(translationKey) }
                    } }.onFailure {
                        translating.remove(translationKey)
                        if (activeTranslationKeys[track.appleMusicId] == translationKey) {
                            CurrentLyricsSourceStatus.rememberTranslationStatus(context, track.appleMusicId, "补译队列繁忙，请稍后重试")
                            AuxiliaryLoadDiagnostics.recordMachineTranslation(track.appleMusicId, effectiveTranslationMode, error = "补译队列繁忙，请稍后重试")
                            AuxiliaryLoadDiagnostics.markFinished(context, track.appleMusicId)
                        }
                    }
                }
            }
        } else supplementBase.also {
            val statusMsg = when {
                transPref == AuxiliarySourcePreference.API_SAVED && savedTranslation != null -> "已使用一键保存的 API 译文"
                transPref == AuxiliarySourcePreference.AMPP -> "已指定译文来源：AM++"
                transPref != null -> "已指定译文来源：$transPref"
                else -> "补充翻译已关闭"
            }
            CurrentLyricsSourceStatus.rememberTranslationStatus(context, track.appleMusicId, statusMsg)
        }
        val pronunciationBase = if (pronPref != null && pronPref != result.source) {
            complete.copy(romanizedLyrics = "", romanizedWordLyrics = "")
        } else complete
        val pronunciationEnabled = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
            .getBoolean("enabled", true)
        val primaryPronunciation = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
            .getBoolean("primary", false) && NativeLyricsEmphasisVisibility.visible(context)
        val shouldRunDictionary = pronPref == AuxiliarySourcePreference.OFFLINE ||
            (pronPref == null && pronunciationEnabled)
        val allowLangPron = pronPref == null || pronPref == AuxiliarySourcePreference.OFFLINE
        val withJapanesePronunciation = if (shouldRunDictionary) runCatching {
            com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.fill(pronunciationBase, estimated)
        }.getOrElse {
            ModernXposedRuntime.log("Japanese pronunciation unavailable: ${it.javaClass.simpleName}")
            pronunciationBase
        } else pronunciationBase
        val withPronunciation = if (allowLangPron) runCatching {
            com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.fill(context, track.appleMusicId, withJapanesePronunciation)
        }.getOrElse {
            ModernXposedRuntime.log("Language pronunciation unavailable: ${it.javaClass.simpleName}")
            withJapanesePronunciation
        } else withJapanesePronunciation
        val baseTtml = DesktopLyricsTtmlConverter.convert(withPronunciation, track.durationMs, offset, primaryPronunciation,
            smoothUnits,
            hideOpeningCredits = hideCredits) ?: run {
            CurrentLyricsSourceStatus.rememberMatchStatus(context, track.appleMusicId, "已找到 ${result.source}，歌词格式转换失败")
            return null
        }
        val (ttml, pendingRemoteFetch) = applyAuxiliarySourceOverrides(
            track = track,
            primaryResult = result,
            baseTtml = baseTtml,
            transPref = transPref,
            pronPref = pronPref,
            savedTranslation = savedTranslation,
            autoCrossSource = autoCrossSource,
            sourceOrder = sourceOrder,
            builtInTransIndices = builtInTransIndices,
            builtInPronIndices = builtInPronIndices,
            hasMachineOfflineTrans = complete.supplementalTranslationStarts.isNotEmpty() && effectiveTranslationMode == "offline",
            hasMachineApiTrans = complete.supplementalTranslationStarts.isNotEmpty() && effectiveTranslationMode == "api",
            hasDictPron = withPronunciation.supplementalPronunciationStarts.isNotEmpty(),
            shouldTriggerRefreshOnFetchMiss = transPref == null && waitingAutoPlatformCheck && effectiveTranslationMode in setOf("api", "offline"),
        )
        val ttmlWithMeta = ttml.replaceFirst("?>", "?>" + com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.cacheMarker(pronunciationEnabled, primaryPronunciation) +
            com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.marker(context, track.appleMusicId) +
            TranslationOutcomeCache.marker(skipAutoSupplement || effectiveTranslationMode !in setOf("api", "offline") || translationOutcome?.retryable == false) +
            "<!--tcrrry-aux-pref-v1 ${transPref.orEmpty()}|${pronPref.orEmpty()}|$autoCrossSource|${savedTranslation?.updatedAtMs ?: 0L}|$overrideKey|$amppHostSignature-->")
        CurrentLyricsSourceStatus.rememberMatchStatus(context, track.appleMusicId, "已找到 ${result.source}，正在装载歌词")
        if (!pendingRemoteFetch && (skipAutoSupplement || effectiveTranslationMode !in setOf("api", "offline") || translationOutcome != null)) {
            AuxiliaryLoadDiagnostics.markFinished(context, track.appleMusicId, ttmlWithMeta)
        }
        return AutoLyricsCandidate(
            source = "${CustomLyricsSources.DESKTOP_LYRICS}:${result.source}",
            ttml = ttmlWithMeta,
            displayName = "${track.title} - ${track.artist}",
        )
    }

    private fun applyAuxiliarySourceOverrides(
        track: DesktopLyricsTrack,
        primaryResult: DirectLyricsRepository.Result,
        baseTtml: String,
        transPref: String?,
        pronPref: String?,
        savedTranslation: SavedSongTranslation?,
        autoCrossSource: Boolean,
        sourceOrder: List<String>,
        builtInTransIndices: Set<Int>,
        builtInPronIndices: Set<Int>,
        hasMachineOfflineTrans: Boolean,
        hasMachineApiTrans: Boolean,
        hasDictPron: Boolean,
        shouldTriggerRefreshOnFetchMiss: Boolean,
    ): Pair<String, Boolean> {
        var doc = baseTtml
        val pendingRemoteProviders = linkedSetOf<String>()

        val platformOverrides = mapOf(
            AuxiliarySourcePreference.QQ to AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.QQ),
            AuxiliarySourcePreference.NETEASE to AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.NETEASE),
            AuxiliarySourcePreference.KUGOU to AuxiliarySourcePreference.platformOverride(context, track.appleMusicId, AuxiliarySourcePreference.KUGOU),
        )

        fun loadTaggedHostDocs(id: Long): List<Pair<String, String>> =
            CurrentLyricsSourceStatus.hostTaggedDocumentsProvider?.invoke(id)
                ?: CurrentLyricsSourceStatus.hostDocumentsProvider?.invoke(id).orEmpty()
                    .map { AuxiliarySourcePreference.AMPP to it }

        fun loadCandidateFor(provider: String, enqueueIfMissing: Boolean): DirectLyricsRepository.Result? {
            val ov = platformOverrides[provider]
            if (ov?.recordId != null) {
                val matched = TcrrryLyricsHistory.entries(context, track.appleMusicId)
                    .firstOrNull { it.source == provider && it.recordId == ov.recordId }
                if (matched != null) return matched
            }
            if (provider == primaryResult.source) return primaryResult
            return TcrrryLyricsHistory.selected(context, track.appleMusicId, provider)
                ?: TcrrryLyricsHistory.best(
                    context,
                    track.appleMusicId,
                    provider,
                    wordFirst = !com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(context),
                )
                ?: run {
                    if (enqueueIfMissing) pendingRemoteProviders += provider
                    null
                }
        }

        val initialTransMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = false)
        val initialMachineTransIndices = if (hasMachineOfflineTrans || hasMachineApiTrans) {
            initialTransMap.keys - builtInTransIndices
        } else emptySet()
        val initialOfflineTransIndices = if (hasMachineOfflineTrans) {
            initialMachineTransIndices
        } else emptySet()
        val initialPronMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = true)
        val initialDictPronIndices = if (hasDictPron) {
            initialPronMap.keys - builtInPronIndices
        } else emptySet()
        val transOwner = mutableMapOf<Int, String>().apply {
            builtInTransIndices.forEach { if (!initialTransMap[it].isNullOrBlank()) put(it, primaryResult.source) }
            val machineOwner = if (hasMachineApiTrans) AuxiliarySourcePreference.API_SAVED else AuxiliarySourcePreference.OFFLINE
            initialMachineTransIndices.forEach { if (!initialTransMap[it].isNullOrBlank()) put(it, machineOwner) }
        }
        val pronOwner = mutableMapOf<Int, String>().apply {
            builtInPronIndices.forEach { if (!initialPronMap[it].isNullOrBlank()) put(it, primaryResult.source) }
            initialDictPronIndices.forEach { if (!initialPronMap[it].isNullOrBlank()) put(it, AuxiliarySourcePreference.OFFLINE) }
        }

        val replacedOfflineTrans = mutableSetOf<Int>()
        val replacedDictPron = mutableSetOf<Int>()
        val crossTransIndices = mutableSetOf<Int>()
        val docLines = TtmlSubtitleTrack.lines(doc)

        when {
            transPref == AuxiliarySourcePreference.API_SAVED && savedTranslation != null -> {
                val matched = SavedSongTranslationStore.matchLines(savedTranslation, docLines)
                if (matched.isNotEmpty()) {
                    TtmlSubtitleTrack.attach(doc, matched, overwrite = true)?.let { updated ->
                        doc = updated
                        transOwner.clear()
                        matched.keys.forEach { transOwner[it] = AuxiliarySourcePreference.API_SAVED }
                        AuxiliaryLoadDiagnostics.recordMachineTranslation(track.appleMusicId, "api", added = matched.size)
                    }
                }
            }
            transPref == AuxiliarySourcePreference.AMPP -> {
                val hostDocs = loadTaggedHostDocs(track.appleMusicId)
                for ((hostProv, hostDoc) in hostDocs) {
                    val enriched = CrossSourceAuxiliary.enrichFromTtmlSource(
                        doc,
                        hostDoc,
                        includeTranslation = true,
                        includePronunciation = false,
                        overwriteTranslation = true,
                    )
                    if (enriched != doc) {
                        doc = enriched
                        val tag = TtmlAuxiliaryOrigins.originTagForHostProvenance(hostProv)
                        transOwner.clear()
                        TtmlSubtitleTrack.subtitleValues(doc, pronunciation = false).keys.forEach {
                            transOwner[it] = tag
                        }
                        break
                    }
                }
            }
            transPref in AuxiliarySourcePreference.PLATFORM_SOURCES -> {
                val ov = platformOverrides[transPref]
                val hasCustomOverride = ov != null && ((ov.recordId != null && ov.recordId != primaryResult.recordId) || ov.offsetMs != 0L || ov.forceAlign)
                if (transPref != primaryResult.source || hasCustomOverride) {
                    val candidate = loadCandidateFor(transPref!!, enqueueIfMissing = true)
                    if (candidate != null) {
                        val beforeCount = TtmlSubtitleTrack.subtitleValues(doc).size
                        val enriched = CrossSourceAuxiliary.enrich(
                            doc,
                            candidate,
                            includeTranslation = true,
                            includePronunciation = false,
                            overwriteTranslation = true,
                            manualOffsetMs = ov?.offsetMs ?: 0L,
                            forceAlign = ov?.forceAlign == true,
                        )
                        if (enriched != doc) {
                            doc = enriched
                            transOwner.clear()
                            TtmlSubtitleTrack.subtitleValues(doc).keys.forEach {
                                transOwner[it] = candidate.source
                            }
                            val afterCount = TtmlSubtitleTrack.subtitleValues(doc).size
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                matchedSource = candidate.source,
                                matchedScore = candidate.score,
                                addedTranslation = afterCount.coerceAtLeast(beforeCount),
                            )
                        } else if (candidate.translatedLyrics.isNotBlank()) {
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                matchedSource = candidate.source,
                                matchedScore = candidate.score,
                                unalignedReason = "文本或时间轴未能对齐（点进 ${candidate.source} 详情可调整偏移或强制使用）",
                            )
                        }
                    }
                }
            }
            transPref == null -> {
                val otherSources = sourceOrder.filter {
                    (it == AuxiliarySourcePreference.AMPP || it in AuxiliarySourcePreference.PLATFORM_SOURCES) &&
                        it != primaryResult.source
                }
                val needsMoreTrans = docLines.indices.any { idx ->
                    idx !in builtInTransIndices && com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy.needsChineseTranslation(docLines[idx])
                }
                if (autoCrossSource && needsMoreTrans) {
                    val hostDocs = if (AuxiliarySourcePreference.AMPP in otherSources) {
                        loadTaggedHostDocs(track.appleMusicId)
                    } else emptyList()
                    for (provider in otherSources) {
                        val replaceable = initialOfflineTransIndices - replacedOfflineTrans
                        val beforeMap = TtmlSubtitleTrack.subtitleValues(doc)
                        if (provider == AuxiliarySourcePreference.AMPP) {
                            for ((hostProv, hostDoc) in hostDocs) {
                                val enriched = CrossSourceAuxiliary.enrichFromTtmlSource(
                                    doc,
                                    hostDoc,
                                    includeTranslation = true,
                                    includePronunciation = false,
                                    overwriteTranslation = false,
                                    replaceTranslationIndices = replaceable,
                                )
                                if (enriched != doc) {
                                    doc = enriched
                                    val afterMap = TtmlSubtitleTrack.subtitleValues(doc)
                                    val touched = afterMap.keys.filter { idx ->
                                        idx !in builtInTransIndices && (beforeMap[idx] != afterMap[idx] || idx !in initialTransMap.keys)
                                    }
                                    crossTransIndices += touched
                                    replacedOfflineTrans += touched.filter { it in initialOfflineTransIndices }
                                    val tag = TtmlAuxiliaryOrigins.originTagForHostProvenance(hostProv)
                                    touched.forEach { transOwner[it] = tag }
                                    break
                                }
                            }
                            continue
                        }
                        val shouldQueue = !autoAuxFetchedKeys.contains("${track.appleMusicId}|$provider")
                        val candidate = loadCandidateFor(provider, enqueueIfMissing = shouldQueue) ?: continue
                        val ov = platformOverrides[provider]
                        val enriched = CrossSourceAuxiliary.enrich(
                            doc,
                            candidate,
                            includeTranslation = true,
                            includePronunciation = false,
                            overwriteTranslation = false,
                            replaceTranslationIndices = replaceable,
                            manualOffsetMs = ov?.offsetMs ?: 0L,
                            forceAlign = ov?.forceAlign == true,
                        )
                        if (enriched != doc) {
                            doc = enriched
                            val afterMap = TtmlSubtitleTrack.subtitleValues(doc)
                            val touched = afterMap.keys.filter { idx ->
                                idx !in builtInTransIndices && (beforeMap[idx] != afterMap[idx] || idx !in initialTransMap.keys)
                            }
                            crossTransIndices += touched
                            replacedOfflineTrans += touched.filter { it in initialOfflineTransIndices }
                            touched.forEach { transOwner[it] = candidate.source }
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                matchedSource = candidate.source,
                                matchedScore = candidate.score,
                                addedTranslation = touched.size,
                            )
                        }
                    }
                }
                if (savedTranslation != null) {
                    val currentMap = TtmlSubtitleTrack.subtitleValues(doc)
                    val apiMatched = SavedSongTranslationStore.matchLines(savedTranslation, docLines)
                        .filterKeys { idx ->
                            idx !in builtInTransIndices &&
                                idx !in crossTransIndices &&
                                (currentMap[idx].isNullOrBlank() || idx in (initialOfflineTransIndices - replacedOfflineTrans))
                        }
                    if (apiMatched.isNotEmpty()) {
                        val attached = TtmlSubtitleTrack.attach(
                            doc,
                            apiMatched,
                            overwrite = false,
                            replaceIndices = initialOfflineTransIndices - replacedOfflineTrans,
                        )
                        if (attached != null && attached != doc) {
                            doc = attached
                            replacedOfflineTrans += apiMatched.keys.filter { it in initialOfflineTransIndices }
                            apiMatched.keys.forEach { transOwner[it] = AuxiliarySourcePreference.API_SAVED }
                            AuxiliaryLoadDiagnostics.recordMachineTranslation(track.appleMusicId, "api", added = apiMatched.size)
                        }
                    }
                }
            }
        }

        when {
            pronPref == AuxiliarySourcePreference.AMPP -> {
                val hostDocs = loadTaggedHostDocs(track.appleMusicId)
                for ((hostProv, hostDoc) in hostDocs) {
                    val enriched = CrossSourceAuxiliary.enrichFromTtmlSource(
                        doc,
                        hostDoc,
                        includeTranslation = false,
                        includePronunciation = true,
                        overwritePronunciation = true,
                    )
                    if (enriched != doc) {
                        doc = enriched
                        val tag = TtmlAuxiliaryOrigins.originTagForHostProvenance(hostProv)
                        pronOwner.clear()
                        TtmlSubtitleTrack.subtitleValues(doc, pronunciation = true).keys.forEach {
                            pronOwner[it] = tag
                        }
                        break
                    }
                }
            }
            pronPref in AuxiliarySourcePreference.PLATFORM_SOURCES -> {
                val ov = platformOverrides[pronPref]
                val hasCustomOverride = ov != null && ((ov.recordId != null && ov.recordId != primaryResult.recordId) || ov.offsetMs != 0L || ov.forceAlign)
                if (pronPref != primaryResult.source || hasCustomOverride) {
                    val candidate = loadCandidateFor(pronPref!!, enqueueIfMissing = true)
                    if (candidate != null) {
                        val beforeCount = TtmlSubtitleTrack.subtitleValues(doc, true).size
                        val enriched = CrossSourceAuxiliary.enrich(
                            doc,
                            candidate,
                            includeTranslation = false,
                            includePronunciation = true,
                            overwritePronunciation = true,
                            manualOffsetMs = ov?.offsetMs ?: 0L,
                            forceAlign = ov?.forceAlign == true,
                        )
                        if (enriched != doc) {
                            doc = enriched
                            pronOwner.clear()
                            TtmlSubtitleTrack.subtitleValues(doc, true).keys.forEach {
                                pronOwner[it] = candidate.source
                            }
                            val afterCount = TtmlSubtitleTrack.subtitleValues(doc, true).size
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                matchedSource = candidate.source,
                                matchedScore = candidate.score,
                                addedPronunciation = afterCount.coerceAtLeast(beforeCount),
                            )
                        }
                    }
                }
            }
            pronPref == null && autoCrossSource -> {
                val otherSources = sourceOrder.filter {
                    (it == AuxiliarySourcePreference.AMPP || it in AuxiliarySourcePreference.PLATFORM_SOURCES) &&
                        it != primaryResult.source
                }
                val yueEnabled = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
                    .getBoolean("cantonese_${track.appleMusicId}", false)
                val needsRemotePron = docLines.indices.any { idx ->
                    val lineText = docLines[idx]
                    idx !in builtInPronIndices && (
                        lineText.any { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' || it in '\uAC00'..'\uD7A3' } ||
                            (yueEnabled && run {
                                var hasHan = false
                                var i = 0
                                while (i < lineText.length) {
                                    val cp = Character.codePointAt(lineText, i)
                                    if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                                        hasHan = true
                                        break
                                    }
                                    i += Character.charCount(cp)
                                }
                                hasHan
                            })
                    )
                }
                val needsMorePron = docLines.indices.any { it !in builtInPronIndices }
                if (needsMorePron) {
                    val hostDocs = if (AuxiliarySourcePreference.AMPP in otherSources) {
                        loadTaggedHostDocs(track.appleMusicId)
                    } else emptyList()
                    for (provider in otherSources) {
                        val replaceable = initialDictPronIndices - replacedDictPron
                        val beforeMap = TtmlSubtitleTrack.subtitleValues(doc, true)
                        if (provider == AuxiliarySourcePreference.AMPP) {
                            for ((hostProv, hostDoc) in hostDocs) {
                                val enriched = CrossSourceAuxiliary.enrichFromTtmlSource(
                                    doc,
                                    hostDoc,
                                    includeTranslation = false,
                                    includePronunciation = true,
                                    overwritePronunciation = false,
                                    replacePronunciationIndices = replaceable,
                                )
                                if (enriched != doc) {
                                    doc = enriched
                                    val afterMap = TtmlSubtitleTrack.subtitleValues(doc, true)
                                    val touched = afterMap.keys.filter { idx ->
                                        idx !in builtInPronIndices && (beforeMap[idx] != afterMap[idx] || idx !in initialPronMap.keys)
                                    }
                                    replacedDictPron += touched.filter { it in initialDictPronIndices }
                                    val tag = TtmlAuxiliaryOrigins.originTagForHostProvenance(hostProv)
                                    touched.forEach { pronOwner[it] = tag }
                                    break
                                }
                            }
                            continue
                        }
                        val shouldQueue = needsRemotePron && !autoAuxFetchedKeys.contains("${track.appleMusicId}|$provider")
                        val candidate = loadCandidateFor(provider, enqueueIfMissing = shouldQueue) ?: continue
                        val ov = platformOverrides[provider]
                        val enriched = CrossSourceAuxiliary.enrich(
                            doc,
                            candidate,
                            includeTranslation = false,
                            includePronunciation = true,
                            overwritePronunciation = false,
                            replacePronunciationIndices = replaceable,
                            manualOffsetMs = ov?.offsetMs ?: 0L,
                            forceAlign = ov?.forceAlign == true,
                        )
                        if (enriched != doc) {
                            doc = enriched
                            val afterMap = TtmlSubtitleTrack.subtitleValues(doc, true)
                            val touched = afterMap.keys.filter { idx ->
                                idx !in builtInPronIndices && (beforeMap[idx] != afterMap[idx] || idx !in initialPronMap.keys)
                            }
                            replacedDictPron += touched.filter { it in initialDictPronIndices }
                            touched.forEach { pronOwner[it] = candidate.source }
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                matchedSource = candidate.source,
                                matchedScore = candidate.score,
                                addedPronunciation = touched.size,
                            )
                        }
                    }
                }
            }
        }

        var queuedRemoteFetch = false
        if (pendingRemoteProviders.isNotEmpty()) {
            val providersToFetch = pendingRemoteProviders.toList()
            providersToFetch.forEach { autoAuxFetchedKeys.add("${track.appleMusicId}|$it") }
            val fetchKey = "${track.appleMusicId}|aux|${providersToFetch.joinToString(",")}"
            if (translating.add(fetchKey)) {
                AuxiliaryLoadDiagnostics.markWorkQueued(track.appleMusicId)
                queuedRemoteFetch = true
                runCatching {
                    searchExecutor.execute {
                        var foundAny = false
                        try {
                            for (provider in providersToFetch) {
                                val fetched = repository.fetchBestFromSource(
                                    provider,
                                    track.title,
                                    track.artist,
                                    track.album,
                                    track.durationMs,
                                    appleMusicId = track.appleMusicId,
                                )
                                if (fetched != null) {
                                    TcrrryLyricsHistory.remember(context, track.appleMusicId, fetched)
                                    foundAny = true
                                }
                            }
                            if (foundAny || shouldTriggerRefreshOnFetchMiss) {
                                if (isStillCurrentSong(track.appleMusicId)) {
                                    CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                                }
                            } else {
                                AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                    id = track.appleMusicId,
                                    error = "未在 ${providersToFetch.joinToString("/")} 找到可用的翻译/发音歌词",
                                )
                                AuxiliaryLoadDiagnostics.markFinished(context, track.appleMusicId)
                            }
                        } catch (error: Throwable) {
                            AuxiliaryLoadDiagnostics.recordPlatformLookup(
                                id = track.appleMusicId,
                                error = error.message?.take(80) ?: error.javaClass.simpleName,
                            )
                            if (shouldTriggerRefreshOnFetchMiss) {
                                if (isStillCurrentSong(track.appleMusicId)) {
                                    CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                                }
                            } else {
                                AuxiliaryLoadDiagnostics.markFinished(context, track.appleMusicId)
                            }
                        } finally {
                            translating.remove(fetchKey)
                        }
                    }
                }.onFailure {
                    queuedRemoteFetch = false
                    translating.remove(fetchKey)
                    AuxiliaryLoadDiagnostics.recordPlatformLookup(track.appleMusicId, error = "搜索队列繁忙")
                }
            }
        }

        val finalTransMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = false)
        val finalPronMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = true)
        val activeTransOwners = transOwner.filterKeys { !finalTransMap[it].isNullOrBlank() }
        val activePronOwners = pronOwner.filterKeys { !finalPronMap[it].isNullOrBlank() }
        fun ownerToDiagKey(owner: String): String = when {
            owner in setOf("native", "author", "custom") || owner.startsWith("ampp:") -> AuxiliarySourcePreference.AMPP
            else -> owner
        }
        val transCounts = activeTransOwners.values.groupingBy(::ownerToDiagKey).eachCount()
        val pronCounts = activePronOwners.values.groupingBy(::ownerToDiagKey).eachCount()
        AuxiliaryLoadDiagnostics.recordOriginLineCounts(track.appleMusicId, isPronunciation = false, transCounts)
        AuxiliaryLoadDiagnostics.recordOriginLineCounts(track.appleMusicId, isPronunciation = true, pronCounts)
        fun ownerToTransTag(owner: String): String = when (owner) {
            AuxiliarySourcePreference.API_SAVED -> "api"
            AuxiliarySourcePreference.OFFLINE -> "offline"
            else -> owner
        }
        fun ownerToPronTag(owner: String): String = when (owner) {
            AuxiliarySourcePreference.OFFLINE -> "dictionary"
            else -> owner
        }
        val origins = TtmlAuxiliaryOrigins(
            translation = activeTransOwners.values.mapTo(linkedSetOf(), ::ownerToTransTag),
            pronunciation = activePronOwners.values.mapTo(linkedSetOf(), ::ownerToPronTag),
        )
        val finalDoc = if (origins.translation.isNotEmpty() || origins.pronunciation.isNotEmpty()) {
            origins.attach(doc)
        } else doc
        return finalDoc to queuedRemoteFetch
    }

    private fun findAuto(track: DesktopLyricsTrack, key: String): DirectLyricsRepository.Result? {
        searches[key]?.let { old ->
            if (shouldRetryEmptyLyricsSearch(old.final, old.finishedAtMs, System.currentTimeMillis()))
                searches.remove(key, old)
        }
        val wordFirst = !com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(context)
        val autoRepository = if (wordFirst) wordRepository else repository
        val fresh = SearchState()
        val previous = searches.putIfAbsent(key, fresh)
        val state = previous ?: fresh.also {
                CurrentLyricsSourceStatus.rememberMatchStatus(context, track.appleMusicId,
                    "三源并行搜索中 · 时长 ${track.durationMs / 1000} 秒")
                val job = FutureTask<Unit> search@{
                    // Debounce remote misses only. Local cache hits bypass this job.
                    if (searches[key] !== fresh) return@search
                    Thread.sleep(280L)
                    if (searches[key] !== fresh) return@search
                    val found = runCatching {
                        autoRepository.resolveLyrics(track.title, track.artist, track.album, track.durationMs, track.appleMusicId) { partial ->
                            if (searches[key] === fresh && partial.lyrics.isNotBlank()) {
                                TcrrryLyricsHistory.remember(context, track.appleMusicId, partial)
                                val refresh = synchronized(fresh) {
                                    fresh.first.complete(partial) && fresh.deliveredBeforeFinal && fresh.delivered == null
                                }
                                if (refresh && searches[key] === fresh && isStillCurrentSong(track.appleMusicId)) {
                                    CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                                }
                            }
                        }
                    }.onFailure { error ->
                        if (searches[key] !== fresh) return@search
                        ModernXposedRuntime.log("Desktop Lyrics search failed id=${track.appleMusicId}: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
                    }.getOrDefault(DirectLyricsRepository.Result())
                    if (searches[key] !== fresh) return@search
                    (listOf(found) + found.alternatives).filter { it.lyrics.isNotBlank() }
                        .forEach { TcrrryLyricsHistory.remember(context, track.appleMusicId, it) }
                    val refresh = synchronized(fresh) {
                        val previous = fresh.delivered ?: fresh.first.getNow(null)
                        val customOrder = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(context).orEmpty()
                        fresh.final = DesktopLyricsUpdatePolicy.choose(previous, found, track.durationMs, wordFirst, customOrder)
                        fresh.finishedAtMs = System.currentTimeMillis()
                        fresh.deliveredBeforeFinal &&
                            DesktopLyricsUpdatePolicy.changed(fresh.delivered, fresh.final!!, track.durationMs)
                    }
                    fresh.first.complete(found)
                    if (searches.size > 128) searches.entries.firstOrNull {
                        it.key != key && it.value.final != null
                    }?.let { searches.remove(it.key, it.value) }
                    if (searches[key] === fresh) {
                        if (refresh && isStillCurrentSong(track.appleMusicId)) {
                            CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                        }
                        if (fresh.final?.lyrics.isNullOrBlank()) {
                            val attempt = retryCounts.merge(key, 1, Int::plus) ?: 1
                            CurrentLyricsSourceStatus.rememberMatchStatus(context, track.appleMusicId,
                                if (attempt <= 2) "本轮三源未返回可用歌词，将自动重试"
                                else "三源暂未找到可用歌词，请重新匹配")
                            if (attempt <= 2) retryExecutor.schedule({
                                if (searches.remove(key, fresh) && isStillCurrentSong(track.appleMusicId)) {
                                    CurrentLyricsSourceStatus.refreshSilently(track.appleMusicId)
                                }
                            }, if (attempt == 1) 12L else 30L, TimeUnit.SECONDS)
                        } else retryCounts.remove(key)
                    }
                }
                fresh.job = job
                runCatching { searchExecutor.execute(job) }.onFailure {
                    fresh.final = DirectLyricsRepository.Result()
                    fresh.finishedAtMs = System.currentTimeMillis()
                    fresh.first.complete(DirectLyricsRepository.Result())
                    searches.remove(key, fresh)
                    CurrentLyricsSourceStatus.rememberMatchStatus(context, track.appleMusicId, "搜索队列繁忙，请重新匹配")
                }
        }
        val first = if (state.deliveredBeforeFinal) state.first.getNow(null) else
            runCatching { state.first.get(4, TimeUnit.SECONDS) }.onFailure {
                if (it is InterruptedException) Thread.currentThread().interrupt()
            }.getOrNull()
        return synchronized(state) {
            (state.final ?: first).also {
                state.delivered = it
                state.deliveredBeforeFinal = state.final == null
            }
        }?.takeIf { it.lyrics.isNotBlank() }
    }
}

internal fun shouldRetryEmptyLyricsSearch(result: DirectLyricsRepository.Result?, finishedAtMs: Long, nowMs: Long): Boolean =
    result != null && result.lyrics.isBlank() && finishedAtMs > 0L && nowMs - finishedAtMs >= 10_000L
