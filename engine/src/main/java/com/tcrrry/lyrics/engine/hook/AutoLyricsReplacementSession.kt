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
    fun cachePolicy(id: Long): AutoLyricsCachePolicy {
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
        val translationIndex = options.length()
        fun settings(lang: String?) = org.json.JSONObject().apply {
            val keys = (translationValues.keys + listOfNotNull(lang?.let { "last_language" })).sorted()
            keys.forEach { key -> put(key, if (key == "last_language") lang else translationValues[key]) }
        }
        options.put(settings(null))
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
        val quality = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.qualityFirst(application)
        val smooth = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.smoothShortUnits(application)
        val han = "han-auxiliary-comparison-3"
        val estimated = "estimated-desktop-timeline-1"
        val current = options.put(han).put(estimated).toString()
        // Only on mismatch. Legacy combinations use the same settings snapshot,
        // never reread preferences, translation files or per-source offsets.
        return AutoLyricsCachePolicy(quality, smooth, current) {
            sequence {
                for (lang in listOf(null, "ja", "ko", "ru", "ar", "zh", "en")) {
                    val variant = org.json.JSONArray(current).put(translationIndex, settings(lang))
                    if (lang != null) yield(AutoLyricsCachePolicy(quality, smooth, variant.toString()))
                    repeat(2) {
                        variant.remove(variant.length() - 1)
                        yield(AutoLyricsCachePolicy(quality, smooth, variant.toString()))
                    }
                }
            }
        }
    }
    val cache = object : AutoLyricsCache by diskCache {
        private val requests = ThreadLocal<Triple<Long, Long, AutoLyricsCachePolicy>>()
        override fun write(appleMusicId: Long, ttml: String): Boolean {
            val request = requests.get()?.takeIf { it.first == appleMusicId } ?: return false
            val stamped = request.third.stamp(ttml)
            if (request.second != LyricsCacheStorage.epoch || !cachePolicy(appleMusicId).matches(stamped)) return false
            return LyricsCacheStorage.store(application, request.second) {
                val previous = diskCache.peek(appleMusicId)
                if (previous == stamped) return@store true
                if (previous != null && request.third.accepts(previous) &&
                    AutoLyricsCachePolicy.keepTranslatedDocument(previous, stamped)) true
                else diskCache.write(appleMusicId, stamped)
            }
        }
        override fun hasEntry(appleMusicId: Long): Boolean =
            LyricsCacheStorage.limitMb(application) > 0 && diskCache.hasEntry(appleMusicId)

        override fun matchesCurrentPolicy(appleMusicId: Long, ttml: String): Boolean {
            if (appleMusicId <= 0L || LyricsCacheStorage.limitMb(application) == 0) return false
            return cachePolicy(appleMusicId).accepts(ttml)
        }

        override fun readValidForCurrentPolicy(appleMusicId: Long): String? {
            if (appleMusicId <= 0L || LyricsCacheStorage.limitMb(application) == 0) return null
            val policy = cachePolicy(appleMusicId)
            val cached = diskCache.peek(appleMusicId) ?: return null
            return cached.takeIf(policy::accepts)
        }

        override fun writeHostEnriched(appleMusicId: Long, source: String, ttml: String): Boolean {
            if (appleMusicId <= 0L || LyricsCacheStorage.limitMb(application) == 0) return false
            if (!TtmlInputPolicy.isAcceptable(ttml)) return false
            if (AutoLyricsCachePolicy.isEnrichmentIncomplete(ttml)) return false
            val epoch = LyricsCacheStorage.epoch
            val policy = cachePolicy(appleMusicId)
            val stamped = policy.stamp(AutoLyricsCachePolicy.stampSource(ttml, source))
            if (epoch != LyricsCacheStorage.epoch || !cachePolicy(appleMusicId).matches(stamped)) return false
            return LyricsCacheStorage.store(application, epoch) {
                val previous = diskCache.peek(appleMusicId)
                if (previous == stamped) return@store true
                if (previous != null && policy.accepts(previous) &&
                    AutoLyricsCachePolicy.keepTranslatedDocument(previous, stamped)) true
                else diskCache.write(appleMusicId, stamped)
            }
        }

        override fun read(appleMusicId: Long) = readForRequest(appleMusicId, false)

        override fun finishRequest() { requests.remove() }

        override fun readForRequest(appleMusicId: Long, refreshing: Boolean): String? {
            val request = Triple(appleMusicId, LyricsCacheStorage.epoch, cachePolicy(appleMusicId))
            requests.set(request)
            if (LyricsCacheStorage.limitMb(application) == 0) return null
            if (refreshing && CurrentLyricsSourceStatus.selectedSource(application, appleMusicId) != null) return null
            return (if (refreshing) diskCache.peek(appleMusicId) else diskCache.read(appleMusicId))?.let { cached ->
                val source = AutoLyricsCachePolicy.readSource(cached)
                // A failed or pending optional subtitle must not hide already matched lyrics.
                if (!request.third.accepts(cached)) {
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
                // A forced refresh only needs a comparison baseline, not another enrichment job.
                if (refreshing) return cached
                TtmlSubtitleTrack.cleanRedundantPronunciation(TtmlSubtitleTrack.cleanChineseSubtitles(cached)).let { cleaned ->
                    val restored = diskCache.enrichFromHistory(appleMusicId, cleaned)
                    val normalized = if (request.third.matches(restored)) restored else request.third.stamp(restored)
                    if (normalized != cached) LyricsCacheStorage.store(application, request.second) {
                        // A refresh may have published newer translations while we were reading.
                        if (diskCache.peek(appleMusicId) != cached) false else diskCache.write(appleMusicId, normalized)
                    }
                    if ((source == "APPLE_NATIVE" || source == CustomLyricsSources.AM_LYRICS ||
                            source?.startsWith("ampp:") == true) &&
                        !AutoLyricsCachePolicy.isEnrichmentExplicitlyComplete(normalized) &&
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
        preload = { id -> if (LyricsCacheStorage.limitMb(application) > 0) diskCache.preload(id) },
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
    fun matchesCurrentPolicy(appleMusicId: Long, ttml: String): Boolean = false
    fun readValidForCurrentPolicy(appleMusicId: Long): String? = null
    fun writeHostEnriched(appleMusicId: Long, source: String, ttml: String): Boolean = false
    fun read(appleMusicId: Long): String?
    fun readForRequest(appleMusicId: Long, refreshing: Boolean): String? = read(appleMusicId)
    fun finishRequest() {}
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
    val preload: (Long) -> Unit = {},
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

    private data class Warm(val id: Long, val stamp: Long, val length: Long, val epoch: Long, val body: String)
    @Volatile private var warm: Warm? = null

    // No index mutation, network enrichment or native parsing on the speculation path.
    fun preload(id: Long) {
        val file = lyricFile(id) ?: return
        val epoch = LyricsCacheStorage.epoch
        val stamp = file.lastModified()
        val length = file.length()
        if (length !in 1L..MAX_TTML_BYTES) return
        val body = runCatching { FileInputStream(file).use {
            CustomLyricsFilePolicy.readBounded(it).toString(Charsets.UTF_8)
        } }.getOrNull() ?: return
        synchronized(this) {
            if (stamp == file.lastModified() && length == file.length() && epoch == LyricsCacheStorage.epoch) {
                warm = Warm(id, stamp, length, epoch, body)
                com.tcrrry.lyrics.sources.LyricsTraffic.warmed.incrementAndGet()
            }
        }
    }

    @Synchronized fun peek(appleMusicId: Long): String? {
        val file = lyricFile(appleMusicId) ?: return null
        if (!file.isFile || file.length() !in 1L..MAX_TTML_BYTES) return null
        return runCatching {
            FileInputStream(file).use { input -> CustomLyricsFilePolicy.readBounded(input).toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    @Synchronized override fun read(appleMusicId: Long): String? {
        val file = lyricFile(appleMusicId) ?: return null
        val prepared = warm?.takeIf { it.id == appleMusicId && it.epoch == LyricsCacheStorage.epoch &&
            it.stamp == file.lastModified() && it.length == file.length() }
        val result = prepared?.body ?: peek(appleMusicId) ?: return null
        if (prepared != null) {
            warm = null
            com.tcrrry.lyrics.sources.LyricsTraffic.used.incrementAndGet()
        }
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
        if (warm?.id == appleMusicId) warm = null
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
        if (warm?.id == appleMusicId) warm = null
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
    fetchCandidate: (Long) -> AutoLyricsCandidate? = { null },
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
    private val fetchWithExisting: (Long, String?) -> AutoLyricsCandidate? = { id, _ -> fetchCandidate(id) },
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
    private var startedGeneration: Long? = null
    private var deferredRefresh: Long? = null
    private var followUpGeneration: Long? = null
    private data class Recent(val id: Long, val document: String, val epoch: Long,
        val pointer: java.lang.ref.WeakReference<Any>)
    private val recent = LinkedHashMap<Long, Recent>()
    private var recentPresentation: String? = null
    private var recentEpoch = -1L

    private fun merged() {
        com.tcrrry.lyrics.sources.LyricsTraffic.lyricMerges.incrementAndGet()
    }

    private fun remember(id: Long, document: String?, pointer: Any?) {
        if (pointer == null || document == null || document.length > 256_000 ||
            recentEpoch != LyricsCacheStorage.epoch) return
        recent.remove(id)
        recent[id] = Recent(id, document, recentEpoch, java.lang.ref.WeakReference(pointer))
        if (recent.size > 2) recent.remove(recent.keys.first())
    }

    /** Invalidates in-flight results and native pointers only when playback changes. */
    fun onSongChanged(appleMusicId: Long?) {
        synchronized(lock) {
            if (activeSongKnown == (appleMusicId != null) && activeAppleMusicId == appleMusicId) return
            activeAppleMusicId?.let { id ->
                remember(id, documents[id] ?: refreshDocument, pointers[id] ?: refreshBackup?.second)
            }
            resetLocked(appleMusicId)
        }
    }

    private fun resetLocked(id: Long?) {
        generation++
        activeSongKnown = id != null
        activeAppleMusicId = id
        pending.clear()
        checkingCacheGeneration = null
        startedGeneration = null
        deferredRefresh = null
        followUpGeneration = null
        jobs.values.forEach { it.cancel(true) }
        jobs.clear()
        failedUntil.clear()
        activeTakeovers.clear()
        refreshBackup = null
        refreshDocument = null
        documents.clear()
        refreshGeneration = null
        refreshTag = null
        synchronized(pointers) { pointers.clear() }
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

    // Explicit switches and tagged source cycles always supersede pending work.
    fun refreshCurrent(appleMusicId: Long, completionTag: Long? = null) {
        refresh(appleMusicId, completionTag, automatic = false)
    }

    fun refreshAutomatically(id: Long) {
        refresh(id, null, automatic = true)
    }

    private fun refresh(id: Long, tag: Long?, automatic: Boolean, after: Long? = null) {
        synchronized(lock) {
            if (id <= 0 || !isCurrentSongLocked(id) || !isAllowed(id) ||
                (after != null && generation != after)) return
            if (automatic && pending[id] == generation) {
                merged()
                // Queued refreshes already see the latest inputs. During a running
                // search, fold auxiliary arrivals into at most one trailing pass.
                if (startedGeneration != generation && refreshGeneration != generation) {
                    refreshGeneration = generation
                    checkingCacheGeneration = null
                } else if (startedGeneration == generation && refreshTag == null && followUpGeneration != generation) {
                    deferredRefresh = generation
                }
                return
            }
            val old = readyReplacementFor(id)
            val oldDocument = documents[id] ?: refreshDocument
            resetLocked(id)
            refreshBackup = old?.let { id to it }
            refreshDocument = oldDocument
            refreshGeneration = generation
            refreshTag = tag
            if (after != null) followUpGeneration = generation
            request(id)
        }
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
            if (pending[appleMusicId] == requestGeneration) { merged(); return }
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
            val bypassCache = synchronized(lock) {
                if (!isCurrentRequestLocked(appleMusicId, requestGeneration)) return
                startedGeneration = requestGeneration
                refreshGeneration == requestGeneration
            }
            val baseline = runCatching { cache.readForRequest(appleMusicId, bypassCache) }.getOrNull()
            val cached = baseline.takeUnless { bypassCache }
            if (!bypassCache) com.tcrrry.lyrics.sources.LyricsTraffic.reads.incrementAndGet()
            if (cached != null) com.tcrrry.lyrics.sources.LyricsTraffic.hits.incrementAndGet()
            logger("automatic lyrics cache id=$appleMusicId hit=${cached != null}")
            if (cached != null && isCurrentRequest(appleMusicId, requestGeneration)) {
                val restoredSource = AutoLyricsCachePolicy.readSource(cached) ?: CustomLyricsSources.AUTO_CACHE
                val candidate = AutoLyricsCandidate(restoredSource, cached)
                logger(
                    "automatic lyrics cache parse begin id=$appleMusicId source=$restoredSource bytes=${cached.length}",
                )
                // Deliver cached TTML to LyricKt immediately without waiting for slow Apple JNI parse.
                if (TtmlInputPolicy.isAcceptable(candidate.ttml)) {
                    onCandidatePrepared?.invoke(appleMusicId, candidate)
                    candidateNotified = true
                }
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
                    if (!candidateNotified) {
                        onCandidatePrepared?.invoke(appleMusicId, candidate)
                        candidateNotified = true
                    }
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
                val candidate = runCatching { fetchWithExisting(appleMusicId, baseline) }.getOrNull()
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
                removePointerIf(appleMusicId, preparedPointer, requestGeneration)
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
                        removePointerIf(appleMusicId, preparedPointer, requestGeneration)
                    }
                }
                AutoLyricsPublishResult.ALREADY_CONFIGURED -> {
                    runCatching { cache.delete(appleMusicId) }
                    removePointerIf(appleMusicId, preparedPointer, requestGeneration)
                }
                AutoLyricsPublishResult.FAILED -> {
                    removePointerIf(appleMusicId, preparedPointer, requestGeneration)
                    markFailedIfCurrent(appleMusicId, requestGeneration)
                }
            }
        } finally {
            cache.finishRequest()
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
            val follow = synchronized(lock) {
                if (checkingCacheGeneration == requestGeneration) checkingCacheGeneration = null
                if (pending[appleMusicId] == requestGeneration) {
                    pending.remove(appleMusicId)
                    jobs.remove(appleMusicId)
                }
                deferredRefresh == requestGeneration && isCurrentRequestLocked(appleMusicId, requestGeneration)
            }
            if (follow) refresh(appleMusicId, null, automatic = true, after = requestGeneration)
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
        val document = AutoLyricsCachePolicy.parseIdentity(ttml) + "\u0000$source\u0000$key"
        val currentEpoch = LyricsCacheStorage.epoch
        val changedPresentation: Boolean
        synchronized(lock) {
            if (isCurrentRequestLocked(appleMusicId, requestGeneration)) {
                changedPresentation = key != recentPresentation || currentEpoch != recentEpoch
                if (changedPresentation) {
                    recent.clear()
                    recentPresentation = key
                    recentEpoch = currentEpoch
                }
                val previous = synchronized(pointers) { pointers[appleMusicId] }
                    ?: refreshBackup?.takeIf { it.first == appleMusicId }?.second
                val oldDocument = documents[appleMusicId] ?: refreshDocument
                val retained = if (changedPresentation) null else if (oldDocument == document) previous else recent[appleMusicId]?.takeIf {
                    it.id == appleMusicId && it.epoch == LyricsCacheStorage.epoch && it.document == document
                }?.pointer?.get()
                if (retained != null &&
                    runCatching { isAlive(retained) && isPrepared(retained, appleMusicId) }.getOrDefault(false)) {
                    if (retained !== previous) remember(appleMusicId, oldDocument, previous)
                    synchronized(pointers) { pointers[appleMusicId] = retained }
                    documents[appleMusicId] = document
                    com.tcrrry.lyrics.sources.LyricsTraffic.reused.incrementAndGet()
                    logger("automatic lyrics unchanged document retained id=$appleMusicId")
                    return retained
                }
            } else return null
        }
        val parseStart = System.nanoTime()
        logger("automatic lyrics native parse begin source=$source id=$appleMusicId")
        val pointer = runCatching { parseTtml(ttml) }.getOrNull() ?: run {
            logger("automatic lyrics native parse failed source=$source id=$appleMusicId")
            return null
        }
        com.tcrrry.lyrics.sources.LyricsTraffic.parsed((System.nanoTime() - parseStart) / 1_000_000)
        logger("automatic lyrics native parse end source=$source id=$appleMusicId elapsedMs=${(System.nanoTime() - parseStart) / 1_000_000}")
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
            if (!isCurrentRequestLocked(appleMusicId, requestGeneration) || presentationKey() != key) {
                false
            } else {
                if (!changedPresentation) remember(appleMusicId, documents[appleMusicId] ?: refreshDocument,
                    pointers[appleMusicId] ?: refreshBackup?.second)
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

    private fun removePointerIf(appleMusicId: Long, pointer: Any?, ticket: Long) {
        if (pointer == null) return
        synchronized(lock) {
            if (ticket != generation) return
            synchronized(pointers) {
                if (pointers[appleMusicId] === pointer) {
                    pointers.remove(appleMusicId)
                    documents.remove(appleMusicId)
                }
            }
        }
    }

    private companion object {
        const val CACHE_CAPACITY = 32
        const val DEFAULT_RETRY_COOLDOWN_MS = 30_000L
    }
}
