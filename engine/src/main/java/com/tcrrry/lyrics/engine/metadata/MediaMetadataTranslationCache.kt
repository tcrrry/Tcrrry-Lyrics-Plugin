package com.tcrrry.lyrics.engine.metadata

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Thread-safe persistent local cache for translated song titles and artist names.
 * - Positive hits persist permanently on disk across app restarts (up to [MAX_ENTRIES])
 *   until the user manually clears the cache in settings.
 * - Negative misses stay memory-only with a short [MISS_TTL_MS] so transient network
 *   or busy-translator conditions never permanently block a title.
 */
internal class MediaMetadataTranslationCache(
    private val cacheFile: File,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val shared: RegionalCreditStore? = null,
) {
    data class Entry(
        val translation: String?,
        val source: String,
        val updatedAtMs: Long,
    )

    companion object {
        fun quality(source: String?) = when (source) {
            "am" -> 5
            "netease", "qq" -> 4
            "lexicon", "jp-artist" -> 3
            "jp-mt" -> 2
            "offline" -> 1
            else -> 0
        }
        private const val MAX_ENTRIES = 15_000
        private const val MISS_TTL_MS = 5L * 60L * 1000L
        private const val FLUSH_DEBOUNCE_MS = 800L
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val ioLock = Any()
    private val flusher: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tcrrry-title-cache").apply { isDaemon = true }
    }
    @Volatile private var pendingFlush: ScheduledFuture<*>? = null
    @Volatile private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(ioLock) {
            if (loaded) return
            runCatching {
                if (!cacheFile.isFile || cacheFile.length() > 16L * 1024L * 1024L) return@runCatching
                val root = JSONObject(cacheFile.readText(Charsets.UTF_8))
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = root.optJSONObject(key) ?: continue
                    val trans = obj.optString("t", "").takeIf(String::isNotBlank) ?: continue
                    val src = obj.optString("s", "")
                    val ts = obj.optLong("u", 0L)
                    if (key.startsWith("artist|") && src != "jp-artist" &&
                        !MediaMetadataTranslationPolicy.plausibleArtist(trans)) continue
                    entries[key] = Entry(trans, src, ts)
                }
            }
            loaded = true
        }
    }

    fun get(key: String): Entry? {
        ensureLoaded()
        val saved = shared?.label(key)
        val entry = entries[key]
        if (saved != null && (entry == null || quality(entry.source) < saved.quality)) {
            return Entry(saved.text, saved.source, saved.updated)
        }
        if (entry == null) return null
        if (entry.translation == null && clockMs() - entry.updatedAtMs > MISS_TTL_MS) {
            entries.remove(key, entry)
            return null
        }
        return entry
    }

    fun getHit(key: String): String? = get(key)?.translation

    @Synchronized fun putHit(key: String, translation: String, source: String) {
        ensureLoaded()
        val clean = translation.trim()
        if (clean.isEmpty()) return
        if (quality(get(key)?.source) > quality(source)) return
        entries[key] = Entry(clean, source, clockMs())
        if (shared == null) scheduleFlush() else {
            // The previous JSON cache is import-only. New lookups and ID rows share one database.
            shared.rememberLabel(key, clean, source)
            if (entries.size > MAX_ENTRIES + 512) entries.keys.take(512).forEach { entries.remove(it) }
        }
    }

    @Synchronized fun putMiss(key: String) {
        ensureLoaded()
        val existing = entries[key]
        if (existing?.translation != null) return
        // Memory-only short-TTL miss: never persisted to disk.
        entries[key] = Entry(null, "miss", clockMs())
    }

    fun hitCount(): Int {
        ensureLoaded()
        return entries.values.count { it.translation != null }
    }

    fun clear() {
        synchronized(ioLock) {
            entries.clear()
            pendingFlush?.cancel(false)
            pendingFlush = null
            runCatching { if (cacheFile.exists()) cacheFile.delete() }
        }
    }

    fun flushNow() {
        synchronized(ioLock) {
            pendingFlush?.cancel(false)
            pendingFlush = null
            writeLocked()
        }
    }

    fun close() {
        if (shared == null) runCatching { flushNow() }
        flusher.shutdownNow()
    }

    private fun scheduleFlush() {
        synchronized(ioLock) {
            if (flusher.isShutdown) return
            pendingFlush?.cancel(false)
            pendingFlush = flusher.schedule({
                synchronized(ioLock) { writeLocked() }
            }, FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun writeLocked() {
        runCatching {
            val hits = entries.entries
                .filter { it.value.translation != null }
                .sortedByDescending { it.value.updatedAtMs }
                .take(MAX_ENTRIES)
            if (entries.size > MAX_ENTRIES + 512) {
                val keepKeys = hits.mapTo(HashSet(hits.size)) { it.key }
                entries.entries.removeIf { it.value.translation != null && it.key !in keepKeys }
            }
            val root = JSONObject()
            for ((k, v) in hits) {
                root.put(
                    k,
                    JSONObject()
                        .put("t", v.translation.orEmpty())
                        .put("s", v.source)
                        .put("u", v.updatedAtMs),
                )
            }
            cacheFile.parentFile?.mkdirs()
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
