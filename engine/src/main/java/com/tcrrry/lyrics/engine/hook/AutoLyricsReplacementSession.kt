package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginFilesDir
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.app.Application
import android.content.Context
import com.tcrrry.lyrics.engine.config.EmbeddedConfigurationSession
import com.tcrrry.lyrics.engine.config.EmbeddedContentManager
import com.tcrrry.lyrics.engine.config.HostPrivateEmbeddedStorage
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsDraft
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsFilePolicy
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsSaveResult
import com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy
import com.tcrrry.lyrics.engine.lyrics.source.AmLyricsClient
import com.tcrrry.lyrics.engine.lyrics.source.AmllTtmlClient
import com.tcrrry.lyrics.engine.lyrics.source.AutoLyricsSourceResolver
import com.tcrrry.lyrics.engine.lyrics.source.FileLunabeatCatalogCache
import com.tcrrry.lyrics.engine.lyrics.source.HttpLyricTransport
import com.tcrrry.lyrics.engine.lyrics.source.LunabeatClient
import com.tcrrry.lyrics.engine.model.CustomLyricsSources
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import org.json.JSONArray


internal fun createAutoLyricsRuntime(
    application: Application,
    suppressedIds: Set<Long> = emptySet(),
): AutoLyricsRuntime {
    val root = LyricsCacheStorage.automaticDirectory(application)
    // The previous cache may contain a prematurely selected or rejected candidate.
    runCatching { File(application.pluginFilesDir, "ampp-auto-lyrics-desktop-v6").deleteRecursively() }
    val lyricTransport = HttpLyricTransport(
        connectTimeoutMs = 4_000,
        readTimeoutMs = 8_000,
        maxResponseBytes = TtmlInputPolicy.MAX_TTML_BYTES,
    )
    val indexTransport = HttpLyricTransport(
        connectTimeoutMs = 4_000,
        readTimeoutMs = 8_000,
        maxResponseBytes = LunabeatClient.INDEX_MAX_BYTES,
    )
    val lunabeat = LunabeatClient(
        indexTransport = indexTransport,
        lyricsTransport = lyricTransport,
        cache = FileLunabeatCatalogCache(File(root, "lunabeat")),
    )
    val desktopLyrics = DesktopLyricsSource(application)
    val fallbackTranslation = FallbackLyricsTranslation(application)
    val resolver = AutoLyricsSourceResolver.fixed(
        amll = AmllTtmlClient(lyricTransport),
        amLyrics = AmLyricsClient(lyricTransport),
        includeAuthorSource = false,
        lunabeat = lunabeat,
        desktopLyrics = desktopLyrics::fetch,
        fallbackTranslation = fallbackTranslation::enrich,
        qualityFirst = { com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application) },
        sourceOrder = { com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty() },
    )
    val diskCache = FileAutoLyricsCache(root)
    fun cachePolicy(
        id: Long,
        legacyLanguage: String? = null,
        includeEstimatedTimelineTag: Boolean = true,
        includeHanComparisonTag: Boolean = true,
    ): AutoLyricsCachePolicy {
        val selected = CurrentLyricsSourceStatus.selectedSource(application, id)
        val sourcePrefs = application.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
        val options = org.json.JSONArray().put(selected)
        for (source in LyricsSourceMenuPolicy.selectableSources) {
            options.put(sourcePrefs.getString("version_${id}_$source", null))
                .put(CurrentLyricsSourceStatus.excludedRecords(application, id, source).sorted().toString())
                .put(CurrentLyricsSourceStatus.offsetMs(application, id, source))
        }
        val translationValues = application.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).all
            .filterKeys { it != "last_language" }.toSortedMap()
        options.put(org.json.JSONObject().apply {
            val keys = (translationValues.keys + listOfNotNull(legacyLanguage?.let { "last_language" })).sorted()
            keys.forEach { key -> put(key, if (key == "last_language") legacyLanguage else translationValues[key]) }
        })
        val pronunciationPrefs = application.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
        val effectivePrimary = pronunciationPrefs.getBoolean("primary", false) &&
            NativeLyricsEmphasisVisibility.visible(application)
        options.put(org.json.JSONObject().apply {
            put("enabled", pronunciationPrefs.getBoolean("enabled", true))
            put("korean_enabled", pronunciationPrefs.getBoolean("korean_enabled", true))
            put("cantonese_$id", pronunciationPrefs.getBoolean("cantonese_$id", false))
            put("effective_primary", effectivePrimary)
        })
        options.put(com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(application).orEmpty().joinToString(">"))
        options.put(com.tcrrry.lyrics.engine.lyrics.LyricsPreference.hideOpeningCredits(application))
        options.put(com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lrclibFallbackEnabled(application))
        options.put(AuxiliarySourcePreference.translationSource(application, id).orEmpty())
        options.put(AuxiliarySourcePreference.pronunciationSource(application, id).orEmpty())
        options.put(AuxiliarySourcePreference.autoCrossSourceSupplement(application))
        val qqOv = AuxiliarySourcePreference.platformOverride(application, id, AuxiliarySourcePreference.QQ)
        val neOv = AuxiliarySourcePreference.platformOverride(application, id, AuxiliarySourcePreference.NETEASE)
        val kgOv = AuxiliarySourcePreference.platformOverride(application, id, AuxiliarySourcePreference.KUGOU)
        options.put("${qqOv.recordId.orEmpty()}:${qqOv.offsetMs}:${qqOv.forceAlign}")
        options.put("${neOv.recordId.orEmpty()}:${neOv.offsetMs}:${neOv.forceAlign}")
        options.put("${kgOv.recordId.orEmpty()}:${kgOv.offsetMs}:${kgOv.forceAlign}")
        options.put(SavedSongTranslationStore.read(application, id)?.updatedAtMs ?: 0L)
        options.put("opening-credits-raw-text-2")
        options.put("qq-completeness-1")
        options.put("ampp-final-delivery-1")
        options.put("aux-origin-ampp-v1")
        if (includeHanComparisonTag) options.put("han-auxiliary-comparison-3")
        if (includeEstimatedTimelineTag) options.put("estimated-desktop-timeline-1")
        return AutoLyricsCachePolicy(
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application),
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.smoothShortUnits(application), options.toString())
    }
    val cache = object : AutoLyricsCache by diskCache {
        private val requests = ThreadLocal<Triple<Long, Long, AutoLyricsCachePolicy>>()
        override fun write(appleMusicId: Long, ttml: String): Boolean {
            val request = requests.get()?.takeIf { it.first == appleMusicId } ?: return false
            val stamped = request.third.stamp(ttml)
            if (!cachePolicy(appleMusicId).matches(stamped)) return false
            return LyricsCacheStorage.store(application, request.second) {
                val previous = diskCache.peek(appleMusicId)
                if (previous != null && matchesCachePolicy(appleMusicId, previous, request.third) &&
                    AutoLyricsCachePolicy.keepTranslatedDocument(previous, stamped)) true
                else diskCache.write(appleMusicId, stamped)
            }
        }
        override fun hasEntry(appleMusicId: Long): Boolean =
            LyricsCacheStorage.limitMb(application) > 0 && diskCache.hasEntry(appleMusicId)

        private fun matchesCachePolicy(id: Long, document: String, policy: AutoLyricsCachePolicy): Boolean {
            if (policy.matches(document)) return true
            // Accept cached documents stamped just before internal algorithm tags were
            // appended (e.g. estimated-desktop-timeline-1 / han-auxiliary-comparison-3) so
            // updates preserve user translations/pronunciations; read() re-stamps cleanly.
            val legacyTagCombos = listOf(
                false to true,
                false to false,
            )
            if (legacyTagCombos.any { (est, han) ->
                    cachePolicy(id, includeEstimatedTimelineTag = est, includeHanComparisonTag = han).matches(document)
                }) return true
            // Legacy builds hashed the last detected language. Only tolerate changes
            // to that field, keeping source and all rendering preferences checked.
            return listOf("ja", "ko", "ru", "ar", "zh", "en").any { lang ->
                cachePolicy(id, lang).matches(document) ||
                    legacyTagCombos.any { (est, han) ->
                        cachePolicy(id, lang, includeEstimatedTimelineTag = est, includeHanComparisonTag = han).matches(document)
                    }
            }
        }

        override fun read(appleMusicId: Long): String? {
            val request = Triple(appleMusicId, LyricsCacheStorage.epoch, cachePolicy(appleMusicId))
            requests.set(request)
            if (LyricsCacheStorage.limitMb(application) == 0) return null
            return diskCache.read(appleMusicId)?.let { cached ->
                val source = AutoLyricsCachePolicy.readSource(cached)
                // A failed or pending optional subtitle must not hide already matched lyrics.
                if (!matchesCachePolicy(appleMusicId, cached, request.third)) {
                    ModernXposedRuntime.log("automatic lyrics cache policy mismatch id=$appleMusicId source=${source ?: "unknown"}")
                    return null
                }
                // Native/author TTML can get a presentation marker when asynchronous
                // subtitles are added, but only the desktop pipeline stamps these
                // two dictionary markers. The full cache policy still checks both.
                val desktop = source?.startsWith("${CustomLyricsSources.DESKTOP_LYRICS}:") == true ||
                    (source == null && com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation.fromTtml(cached)
                        ?.source in LyricsSourceMenuPolicy.allThirdPartySources)
                if (desktop) {
                    val prefs = application.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
                    if (!com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.cacheMatches(
                            cached, prefs.getBoolean("enabled", true),
                            prefs.getBoolean("primary", false) && NativeLyricsEmphasisVisibility.visible(application)) ||
                        !cached.take(8192).contains(
                            com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.marker(application, appleMusicId))) {
                        ModernXposedRuntime.log("automatic lyrics desktop pronunciation stamp mismatch id=$appleMusicId source=${source ?: "unknown"}")
                        return null
                    }
                }
                TtmlSubtitleTrack.cleanRedundantPronunciation(TtmlSubtitleTrack.cleanChineseSubtitles(cached)).let { cleaned ->
                    val restored = diskCache.enrichFromHistory(appleMusicId, cleaned)
                    val normalized = if (request.third.matches(restored)) restored else request.third.stamp(restored)
                    if (normalized != cached) LyricsCacheStorage.store(application, request.second) {
                        // A refresh may have published newer translations while we were reading.
                        if (diskCache.peek(appleMusicId) != cached) false else diskCache.write(appleMusicId, normalized)
                    }
                    if (source in setOf("APPLE_NATIVE", CustomLyricsSources.AM_LYRICS) &&
                        TtmlSubtitleTrack.subtitleValues(normalized).isEmpty()) {
                        val enriched = fallbackTranslation.enrich(appleMusicId, AutoLyricsCandidate(source!!, normalized)).ttml
                        if (enriched != normalized) {
                            val stamped = request.third.stamp(enriched)
                            LyricsCacheStorage.store(application, request.second) {
                                val current = diskCache.peek(appleMusicId)
                                if (current != normalized && current != cached) false else diskCache.write(appleMusicId, stamped)
                            }
                            stamped
                        } else normalized
                    } else normalized
                }
            }
        }
    }
    val executor = com.tcrrry.lyrics.plugin.PluginExecutors.pool(
        4,
        6,
        30L,
        TimeUnit.SECONDS,
        // Song changes must not wait for the previous song's fallback network requests.
        ArrayBlockingQueue(8),
        { runnable ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                runnable.run()
            }, "ampp-auto-lyrics-desktop-v14-japanese-r1").apply { isDaemon = true }
        },
        // Rejection is handled by ensureRequested, which clears its pending marker.
        ThreadPoolExecutor.AbortPolicy(),
    )
    return AutoLyricsRuntime(
        resolver = resolver,
        cache = cache,
        executor = executor,
        publisher = null,
        suppressedIds = suppressedIds,
        trackChanged = desktopLyrics::onTrackChanged,
        invalidateSearch = { id ->
            desktopLyrics.invalidate(id)
            resolver.invalidate(id)
        },
        invalidateAuxiliaries = { id ->
            desktopLyrics.invalidateAuxiliaries(id)
            fallbackTranslation.invalidate(id)
        },
    )
}




/** A validated candidate returned by one of the automatic lyric sources. */
data class AutoLyricsCandidate(
    val source: String,
    val ttml: String,
    val displayName: String? = null,
)

/** Persistent TTML cache. Only the inexpensive file-existence hint is used on the UI path. */
interface AutoLyricsCache {
    fun hasEntry(appleMusicId: Long): Boolean = false
    fun read(appleMusicId: Long): String?
    fun write(appleMusicId: Long, ttml: String): Boolean
    fun delete(appleMusicId: Long): Boolean = false
    fun cachedIds(): List<Long> = emptyList()
    fun enrichFromHistory(id: Long, document: String): String = document
}

enum class AutoLyricsPublishResult {
    PUBLISHED,
    ALREADY_CONFIGURED,
    FAILED,
}

/** Publishes a validated automatic lyric into the normal configured index. */
fun interface AutoLyricsPublisher {
    fun publish(appleMusicId: Long, candidate: AutoLyricsCandidate): AutoLyricsPublishResult
}

/** No-op cache used when a target adapter cannot provide host-private storage. */
object DisabledAutoLyricsCache : AutoLyricsCache {
    override fun read(appleMusicId: Long): String? = null
    override fun write(appleMusicId: Long, ttml: String): Boolean = false
}

/** Target-process wiring for the opt-in automatic resolver. */
data class AutoLyricsRuntime(
    val resolver: AutoLyricsSourceResolver,
    val cache: AutoLyricsCache,
    val executor: Executor,
    val publisher: AutoLyricsPublisher? = null,
    val suppressedIds: Set<Long> = emptySet(),
    val invalidateSearch: (Long) -> Unit = {},
    val invalidateAuxiliaries: (Long) -> Unit = {},
    val trackChanged: (Long?) -> Unit = {},
)

/**
 * Small atomic file cache kept outside the user-managed custom-lyrics index.
 * The raw TTML is useful across Apple Music process restarts; native pointers
 * are deliberately never persisted because their JavaCPP address is process
 * local. A compact ID index bounds disk growth and lets old files be removed.
 */
class FileAutoLyricsCache(
    private val directory: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxBytes: Long = MAX_CACHE_BYTES,
) : AutoLyricsCache {
    private val indexFile = File(directory, INDEX_FILE_NAME)

    override fun hasEntry(appleMusicId: Long): Boolean = lyricFile(appleMusicId)?.isFile == true

    @Synchronized fun peek(appleMusicId: Long): String? {
        val file = lyricFile(appleMusicId) ?: return null
        if (!file.isFile || file.length() !in 1L..MAX_TTML_BYTES) return null
        return runCatching {
            FileInputStream(file).use { input -> CustomLyricsFilePolicy.readBounded(input).toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    @Synchronized override fun read(appleMusicId: Long): String? {
        val file = lyricFile(appleMusicId) ?: return null
        val result = peek(appleMusicId) ?: return null
        return runCatching {
            file.setLastModified(System.currentTimeMillis())
            val ids = readIds().toMutableList()
            if (ids.remove(appleMusicId)) {
                ids.add(appleMusicId)
                writeIndex(ids)
            }
            result
        }.getOrNull()
    }

    @Synchronized override fun delete(appleMusicId: Long): Boolean {
        if (appleMusicId <= 0L) return false
        val file = lyricFile(appleMusicId) ?: return false
        return runCatching {
            val deleted = file.isFile && file.delete()
            directory.listFiles()?.filter { it.name.startsWith("history_${appleMusicId}_") && it.extension == "ttml" }?.forEach(File::delete)
            if (deleted) writeIndex(readIds().filterNot { it == appleMusicId })
            deleted
        }.getOrDefault(false)
    }

    override fun cachedIds(): List<Long> = readIds()

    @Synchronized override fun write(appleMusicId: Long, ttml: String): Boolean {
        if (
            appleMusicId <= 0L ||
            !TtmlInputPolicy.isAcceptable(ttml)
        ) return false
        val bytes = ttml.toByteArray(Charsets.UTF_8)
        val file = lyricFile(appleMusicId) ?: return false
        if (bytes.size > MAX_TTML_BYTES || bytes.size > maxBytes) return false
        return runCatching {
            if (!directory.exists() && !directory.mkdirs()) return@runCatching false
            val previous = peek(appleMusicId)
            if (previous != null && previous != ttml) archivePrevious(appleMusicId, previous)
            atomicWrite(file, bytes)
            val ids = readIds().toMutableList().apply {
                remove(appleMusicId)
                add(appleMusicId)
            }
            var totalBytes = ids.sumOf { lyricFile(it)?.takeIf(File::isFile)?.length() ?: 0L }
            while (ids.size > maxEntries.coerceAtLeast(1) || totalBytes > maxBytes.coerceAtLeast(1L)) {
                val oldest = ids.removeAt(0)
                val oldFile = lyricFile(oldest)
                totalBytes -= oldFile?.takeIf(File::isFile)?.length() ?: 0L
                oldFile?.delete()
                directory.listFiles()?.filter { it.name.startsWith("history_${oldest}_") && it.extension == "ttml" }?.forEach(File::delete)
            }
            writeIndex(ids)
            true
        }.getOrDefault(false)
    }

    @Synchronized override fun enrichFromHistory(id: Long, document: String): String {
        var result = document
        val files = directory.listFiles()?.filter { it.name.startsWith("history_${id}_") && it.extension == "ttml" }.orEmpty()
        for (file in files.sortedByDescending(File::lastModified)) {
            val old = runCatching {
                if (file.length() !in 1L..MAX_TTML_BYTES) null else file.readText(Charsets.UTF_8)
            }.getOrNull() ?: continue
            result = CrossSourceAuxiliary.enrichFromTtml(result, old)
        }
        peek(id)?.let { result = CrossSourceAuxiliary.enrichFromTtml(result, it) }
        return result
    }

    private fun archivePrevious(id: Long, previous: String) {
        val source = AutoLyricsCachePolicy.readSource(previous) ?: "unknown"
        val tag = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        val archive = File(directory, "history_${id}_$tag.ttml")
        val retained = if (archive.isFile && archive.length() in 1L..MAX_TTML_BYTES)
            CrossSourceAuxiliary.enrichFromTtml(previous, archive.readText(Charsets.UTF_8)) else previous
        atomicWrite(archive, retained.toByteArray(Charsets.UTF_8))
        atomicWrite(File(directory, "history_${id}_previous.ttml"), previous.toByteArray(Charsets.UTF_8))
    }

    private fun readIds(): List<Long> = runCatching {
        if (!indexFile.isFile || indexFile.length() !in 1L..MAX_INDEX_BYTES) {
            return@runCatching emptyList()
        }
        val array = JSONArray(indexFile.readText(Charsets.UTF_8))
        buildList {
            for (index in 0 until array.length()) {
                array.optLong(index, -1L).takeIf { it > 0L }?.let(::add)
            }
        }.distinct()
    }.getOrDefault(emptyList())

    private fun writeIndex(ids: List<Long>) {
        val index = JSONArray().apply { ids.forEach(::put) }
        atomicWrite(indexFile, index.toString().toByteArray(Charsets.UTF_8))
    }

    private fun lyricFile(appleMusicId: Long): File? = appleMusicId
        .takeIf { it > 0L }
        ?.let { File(directory, "$FILE_PREFIX$it$FILE_SUFFIX") }

    private fun atomicWrite(destination: File, bytes: ByteArray) {
        val pending = File.createTempFile("pending_", ".tmp", directory)
        try {
            FileOutputStream(pending).use { output ->
                output.write(bytes)
                output.flush()
            }
            try {
                Files.move(
                    pending.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    pending.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            pending.delete()
        }
    }

    private companion object {
        const val FILE_PREFIX = "lyric_"
        const val FILE_SUFFIX = ".ttml"
        const val INDEX_FILE_NAME = "index.json"
        const val MAX_ENTRIES = 50_000
        const val MAX_CACHE_BYTES = 2L * 1024 * 1024 * 1024
        const val MAX_TTML_BYTES = 512 * 1024L
        const val MAX_INDEX_BYTES = 1024 * 1024L
    }
}

/**
 * Prepares automatic replacements off-hook. The I2 path only checks the
 * bounded native-pointer cache and queues this session when it is cold.
 */
class AutoLyricsReplacementSession(
    private val fetchCandidate: (Long) -> AutoLyricsCandidate?,
    private val cache: AutoLyricsCache,
    private val parseTtml: (String) -> Any?,
    private val isAlive: (Any?) -> Boolean,
    private val verifyPtr: (Any?) -> Boolean,
    private val readAdamId: (Any) -> Long?,
    private val bindAdamId: (Any, Long) -> Boolean,
    private val onReplacementPublished: ((Long) -> Unit)? = null,
    private val onCandidatePrepared: ((Long, AutoLyricsCandidate) -> Unit)? = null,
    private val onCacheCheckFinished: ((Long, Boolean) -> Unit)? = null,
    private val onRefreshFinished: ((Long, Boolean) -> Unit)? = null,
    private val publisher: AutoLyricsPublisher? = null,
    private val isAllowed: (Long) -> Boolean = { true },
    private val executor: Executor,
    private val logger: (String) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS,
    private val onTaggedRefreshFinished: ((Long, Boolean, Long?) -> Unit)? = null,
    private val presentationKey: () -> String = { "" },
    private val onLookupFinished: ((Long, Boolean) -> Unit)? = null,
    private val upgradeLineCache: Boolean = true,
    private val shouldCacheSource: (String) -> Boolean = { it.startsWith(CustomLyricsSources.DESKTOP_LYRICS) },
) {
    private val pointers = object : LinkedHashMap<Long, Any>(CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?): Boolean =
            size > CACHE_CAPACITY
    }
    private val lock = Any()
    private val pending = mutableMapOf<Long, Long>()
    private val jobs = mutableMapOf<Long, FutureTask<Unit>>()
    private val failedUntil = mutableMapOf<Long, Long>()
    private var generation = 0L
    private var activeSongKnown = false
    private var activeAppleMusicId: Long? = null
    private val activeTakeovers = mutableSetOf<Long>()
    private var refreshBackup: Pair<Long, Any>? = null
    private val documents = mutableMapOf<Long, String>()
    private var refreshDocument: String? = null
    private var checkingCacheGeneration: Long? = null
    private var refreshGeneration: Long? = null
    private var refreshTag: Long? = null

    /** Invalidates in-flight results and native pointers only when playback changes. */
    fun onSongChanged(appleMusicId: Long?) {
        val changed = synchronized(lock) {
            val sameSong = activeSongKnown == (appleMusicId != null) &&
                activeAppleMusicId == appleMusicId
            if (!sameSong) {
                generation += 1L
                activeSongKnown = appleMusicId != null
                activeAppleMusicId = appleMusicId
                pending.clear()
                checkingCacheGeneration = null
                jobs.values.forEach { it.cancel(true) }
                jobs.clear()
                failedUntil.clear()
                activeTakeovers.clear()
                refreshBackup = null
                refreshDocument = null
                documents.clear()
                refreshGeneration = null
                refreshTag = null
            }
            !sameSong
        }
        if (changed) {
            synchronized(pointers) {
                pointers.clear()
            }
        }
    }

    fun replacementFor(appleMusicId: Long): Any? {
        if (appleMusicId <= 0L || !isCurrentSong(appleMusicId) || !isAllowed(appleMusicId)) return null
        readyReplacementFor(appleMusicId)?.let { return it }
        request(appleMusicId)
        return readyReplacementFor(appleMusicId)
    }

    fun ensureRequested(appleMusicId: Long) {
        if (appleMusicId > 0L && isCurrentSong(appleMusicId) && isAllowed(appleMusicId)) {
            request(appleMusicId)
        }
    }

    fun refreshCurrent(appleMusicId: Long, completionTag: Long? = null) {
        if (!isCurrentSong(appleMusicId)) return
        val old = readyReplacementFor(appleMusicId) ?: refreshBackup?.takeIf { it.first == appleMusicId }?.second
        val oldDocument = synchronized(lock) { documents[appleMusicId] ?: refreshDocument }
        // Keep the previous disk result until a new document replaces it. Changed source
        // preferences still invalidate old entries through the cache policy stamp.
        onSongChanged(null)
        onSongChanged(appleMusicId)
        synchronized(lock) {
            refreshBackup = old?.let { appleMusicId to it }
            refreshDocument = oldDocument
            refreshGeneration = generation
            refreshTag = completionTag
        }
        ensureRequested(appleMusicId)
    }

    internal fun awaitingCachedReplacement(appleMusicId: Long): Boolean {
        val checking = synchronized(lock) {
            isCurrentSongLocked(appleMusicId) && checkingCacheGeneration == generation &&
                pending[appleMusicId] == generation
        }
        return checking && runCatching { cache.hasEntry(appleMusicId) }.getOrDefault(false)
    }

    fun isTracking(appleMusicId: Long): Boolean = synchronized(lock) {
        appleMusicId > 0L && isCurrentSongLocked(appleMusicId) && isAllowed(appleMusicId) &&
            (appleMusicId in pending || synchronized(pointers) { appleMusicId in pointers })
    }

    fun readyReplacementFor(appleMusicId: Long): Any? {
        if (appleMusicId <= 0L || !isAllowed(appleMusicId)) return null
        synchronized(lock) {
            if (!isCurrentSongLocked(appleMusicId)) return null
            synchronized(pointers) {
                val pointer = pointers[appleMusicId]
                    ?: refreshBackup?.takeIf { it.first == appleMusicId }?.second ?: return null
                if (runCatching { isAlive(pointer) }.getOrDefault(false)) return pointer
                pointers.remove(appleMusicId)
            }
        }
        return null
    }

    fun replacementOrPrepareFor(appleMusicId: Long): Any? = replacementFor(appleMusicId)

    /** Records that an automatic pointer has actually been installed into I2. */
    fun markTakeoverApplied(appleMusicId: Long) {
        synchronized(lock) {
            if (isCurrentSongLocked(appleMusicId)) activeTakeovers += appleMusicId
        }
    }

    /**
     * Keeps an already-visible automatic pointer across an unrelated native
     * refresh for the same song. A newly observed higher-quality native
     * document is allowed to win; an unknown pointer fails open to the current
     * automatic display once takeover has already happened.
     */
    fun takeoverReplacementFor(
        appleMusicId: Long,
        original: Any?,
        metadata: TtmlDocumentMetadata?,
    ): Any? {
        val replacement = readyReplacementFor(appleMusicId) ?: return null
        if (replacement === original) return replacement
        synchronized(lock) {
            if (appleMusicId !in activeTakeovers) return null
        }
        if (metadata?.timingMode == TtmlTimingMode.NON_WORD ||
            metadata?.needsTranslationFallback == true ||
            metadata == null
        ) {
            return replacement
        }
        synchronized(lock) { activeTakeovers.remove(appleMusicId) }
        return null
    }

    private fun request(appleMusicId: Long) {
        synchronized(lock) {
            if (!isCurrentSongLocked(appleMusicId)) {
                logger("automatic lyrics skipped stale song id=$appleMusicId")
                return
            }
            val requestGeneration = generation
            if (pending[appleMusicId] == requestGeneration) return
            synchronized(pointers) {
                if (appleMusicId in pointers) return
            }
            val retryAt = failedUntil[appleMusicId] ?: 0L
            if (retryAt > nowMs()) return
            pending[appleMusicId] = requestGeneration
            if (refreshGeneration != requestGeneration) checkingCacheGeneration = requestGeneration
            logger("automatic lyrics queued id=$appleMusicId generation=$requestGeneration")
            try {
                val job = FutureTask<Unit> { prepare(appleMusicId, requestGeneration) }
                jobs[appleMusicId] = job
                // FutureTask.cancel does not remove it from a bounded executor's
                // queue. Rapid refreshes otherwise reject the newest source.
                (executor as? ThreadPoolExecutor)?.purge()
                executor.execute(job)
            } catch (_: RejectedExecutionException) {
                if (pending[appleMusicId] == requestGeneration) pending.remove(appleMusicId)
                if (checkingCacheGeneration == requestGeneration) checkingCacheGeneration = null
                jobs.remove(appleMusicId)
                logger("automatic lyrics prepare was rejected for $appleMusicId")
                if (refreshGeneration == requestGeneration) {
                    markFailedIfCurrent(appleMusicId, requestGeneration)
                    val tag = refreshTag
                    refreshGeneration = null
                    refreshTag = null
                    onRefreshFinished?.invoke(appleMusicId, false)
                    onTaggedRefreshFinished?.invoke(appleMusicId, false, tag)
                }
            }
        }
    }

    private fun prepare(appleMusicId: Long, requestGeneration: Long) {
        var published = false
        var preparedCandidate: AutoLyricsCandidate? = null
        var preparedPointer: Any? = null
        var candidateNotified = false
        try {
            if (!isCurrentRequest(appleMusicId, requestGeneration)) {
                logger("automatic lyrics cancelled before fetch id=$appleMusicId")
                return
            }
            // Read also snapshots the write policy. An explicit refresh bypasses the value,
            // while leaving a valid earlier file available if the replacement fails.
            val bypassCache = synchronized(lock) { refreshGeneration == requestGeneration }
            val cached = runCatching { cache.read(appleMusicId) }.getOrNull().takeUnless { bypassCache }
            logger("automatic lyrics cache id=$appleMusicId hit=${cached != null}")
            if (cached != null && isCurrentRequest(appleMusicId, requestGeneration)) {
                val restoredSource = AutoLyricsCachePolicy.readSource(cached) ?: CustomLyricsSources.AUTO_CACHE
                val candidate = AutoLyricsCandidate(restoredSource, cached)
                logger(
                    "automatic lyrics cache parse begin id=$appleMusicId source=$restoredSource bytes=${cached.length}",
                )
                preparedPointer = preparePointer(
                    candidate.ttml,
                    appleMusicId,
                    source = candidate.source,
                    requestGeneration = requestGeneration,
                )
                logger("automatic lyrics cache parse end id=$appleMusicId ready=${preparedPointer != null}")
                published = preparedPointer != null
                if (published) {
                    preparedCandidate = candidate
                    onCandidatePrepared?.invoke(appleMusicId, candidate)
                    candidateNotified = true
                }
            }
            synchronized(lock) {
                if (checkingCacheGeneration == requestGeneration) checkingCacheGeneration = null
            }
            if (isCurrentRequest(appleMusicId, requestGeneration)) {
                onCacheCheckFinished?.invoke(appleMusicId, published)
            }
            val upgradeCache = upgradeLineCache && published && cached != null &&
                TtmlTimingPolicy.metadataOf(cached).timingMode == TtmlTimingMode.NON_WORD
            if (upgradeCache && isCurrentRequest(appleMusicId, requestGeneration)) {
                if (!candidateNotified) {
                    onCandidatePrepared?.invoke(appleMusicId, preparedCandidate!!)
                    candidateNotified = true
                }
                onReplacementPublished?.invoke(appleMusicId)
            }
            if ((!published || upgradeCache) && isCurrentRequest(appleMusicId, requestGeneration)) {
                logger("automatic lyrics fetching id=$appleMusicId")
                val candidate = runCatching { fetchCandidate(appleMusicId) }.getOrNull()
                if (candidate == null) logger("automatic lyrics no candidate id=$appleMusicId")
                if (candidate != null && isCurrentRequest(appleMusicId, requestGeneration) &&
                    (!upgradeCache || TtmlTimingPolicy.metadataOf(candidate.ttml).timingMode == TtmlTimingMode.WORD)) {
                    val freshPointer = preparePointer(
                        candidate.ttml,
                        appleMusicId,
                        candidate.source,
                        requestGeneration,
                    )
                    if (freshPointer != null) {
                        preparedPointer = freshPointer
                        published = true
                        preparedCandidate = candidate
                        candidateNotified = false
                        logger("automatic lyrics prepared source=${candidate.source} id=$appleMusicId")
                        if (shouldCacheSource(candidate.source) && isCurrentRequest(appleMusicId, requestGeneration)) {
                            val written = runCatching {
                                cache.write(appleMusicId, AutoLyricsCachePolicy.stampSource(candidate.ttml, candidate.source))
                            }.getOrDefault(false)
                            logger("automatic lyrics cache write id=$appleMusicId source=${candidate.source} stored=$written")
                        }
                    }
                }
            }
            if (!published || preparedCandidate == null ||
                !isCurrentRequest(appleMusicId, requestGeneration)
            ) {
                removePointerIf(appleMusicId, preparedPointer)
                if (!published || preparedCandidate == null) {
                    markFailedIfCurrent(appleMusicId, requestGeneration)
                }
                return
            }
            val publishResult = publisher?.let {
                runCatching { it.publish(appleMusicId, preparedCandidate!!) }
                    .getOrDefault(AutoLyricsPublishResult.FAILED)
            }
            when (publishResult) {
                null,
                AutoLyricsPublishResult.PUBLISHED -> {
                    if (publishResult == AutoLyricsPublishResult.PUBLISHED) {
                        runCatching { cache.delete(appleMusicId) }
                    }
                    if (isCurrentRequest(appleMusicId, requestGeneration)) {
                        if (!candidateNotified) {
                            onCandidatePrepared?.invoke(appleMusicId, preparedCandidate)
                            candidateNotified = true
                        }
                        onReplacementPublished?.invoke(appleMusicId)
                        synchronized(lock) {
                            if (isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                                failedUntil.remove(appleMusicId)
                            }
                        }
                    } else {
                        removePointerIf(appleMusicId, preparedPointer)
                    }
                }
                AutoLyricsPublishResult.ALREADY_CONFIGURED -> {
                    runCatching { cache.delete(appleMusicId) }
                    removePointerIf(appleMusicId, preparedPointer)
                }
                AutoLyricsPublishResult.FAILED -> {
                    removePointerIf(appleMusicId, preparedPointer)
                    markFailedIfCurrent(appleMusicId, requestGeneration)
                }
            }
        } finally {
            val completion = synchronized(lock) {
                if (refreshGeneration == requestGeneration && isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                    val tag = refreshTag
                    refreshGeneration = null
                    refreshTag = null
                    if (published) { refreshBackup = null; refreshDocument = null }
                    true to tag
                } else false to null
            }
            if (completion.first) {
                onRefreshFinished?.invoke(appleMusicId, published)
                onTaggedRefreshFinished?.invoke(appleMusicId, published, completion.second)
            }
            synchronized(lock) {
                if (checkingCacheGeneration == requestGeneration) checkingCacheGeneration = null
                if (pending[appleMusicId] == requestGeneration) {
                    pending.remove(appleMusicId)
                    jobs.remove(appleMusicId)
                }
            }
            if (isCurrentRequest(appleMusicId, requestGeneration))
                onLookupFinished?.invoke(appleMusicId, readyReplacementFor(appleMusicId) != null)
        }
    }

    private fun preparePointer(
        ttml: String,
        appleMusicId: Long,
        source: String,
        requestGeneration: Long,
    ): Any? {
        if (!TtmlInputPolicy.isAcceptable(ttml)) {
            logger("automatic lyrics candidate rejected as invalid TTML source=$source id=$appleMusicId")
            return null
        }
        val key = presentationKey()
        val document = AutoLyricsCachePolicy.strip(ttml).let { if (key.isEmpty()) it else "$it\u0000$key" }
        synchronized(lock) {
            if (isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                val previous = synchronized(pointers) { pointers[appleMusicId] }
                    ?: refreshBackup?.takeIf { it.first == appleMusicId }?.second
                if (previous != null && (documents[appleMusicId] ?: refreshDocument) == document &&
                    runCatching { isAlive(previous) && isPrepared(previous, appleMusicId) }.getOrDefault(false)) {
                    synchronized(pointers) { pointers[appleMusicId] = previous }
                    documents[appleMusicId] = document
                    logger("automatic lyrics unchanged document retained id=$appleMusicId")
                    return previous
                }
            }
        }
        logger("automatic lyrics native parse begin source=$source id=$appleMusicId")
        val pointer = runCatching { parseTtml(ttml) }.getOrNull() ?: run {
            logger("automatic lyrics native parse failed source=$source id=$appleMusicId")
            return null
        }
        logger("automatic lyrics native parse end source=$source id=$appleMusicId")
        if (!isPrepared(pointer, appleMusicId) && !runCatching {
                bindAdamId(pointer, appleMusicId)
            }.getOrDefault(false)
        ) {
            logger("automatic lyrics pointer binding failed source=$source id=$appleMusicId")
            return null
        }
        if (!isPrepared(pointer, appleMusicId)) {
            logger("automatic lyrics pointer was unusable source=$source id=$appleMusicId")
            return null
        }
        val accepted = synchronized(lock) {
            if (!isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                false
            } else {
                synchronized(pointers) { pointers[appleMusicId] = pointer }
                documents[appleMusicId] = document
                true
            }
        }
        return pointer.takeIf { accepted }
    }

    private fun markFailedIfCurrent(appleMusicId: Long, requestGeneration: Long) {
        synchronized(lock) {
            if (isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                refreshBackup?.takeIf { it.first == appleMusicId }?.let { (_, pointer) ->
                    synchronized(pointers) { pointers[appleMusicId] = pointer }
                    refreshDocument?.let { documents[appleMusicId] = it }
                }
                refreshBackup = null
                refreshDocument = null
                failedUntil[appleMusicId] = nowMs() + retryCooldownMs
            }
        }
    }

    private fun isPrepared(pointer: Any?, appleMusicId: Long): Boolean = runCatching {
        pointer != null && verifyPtr(pointer) && readAdamId(pointer) == appleMusicId
    }.getOrDefault(false)

    private fun isCurrentSong(appleMusicId: Long): Boolean = synchronized(lock) {
        isCurrentSongLocked(appleMusicId)
    }

    private fun isCurrentSongLocked(appleMusicId: Long): Boolean =
        !activeSongKnown || activeAppleMusicId == appleMusicId

    private fun isCurrentRequest(appleMusicId: Long, requestGeneration: Long): Boolean =
        synchronized(lock) { isCurrentRequestLocked(appleMusicId, requestGeneration) }

    private fun isCurrentRequestLocked(appleMusicId: Long, requestGeneration: Long): Boolean =
        generation == requestGeneration &&
            isCurrentSongLocked(appleMusicId) &&
            isAllowed(appleMusicId)

    private fun removePointerIf(appleMusicId: Long, pointer: Any?) {
        if (pointer == null) return
        synchronized(pointers) {
            if (pointers[appleMusicId] === pointer) pointers.remove(appleMusicId)
        }
    }

    private companion object {
        const val CACHE_CAPACITY = 32
        const val DEFAULT_RETRY_COOLDOWN_MS = 30_000L
    }
}
