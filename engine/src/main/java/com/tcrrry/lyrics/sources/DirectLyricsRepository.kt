package com.tcrrry.lyrics.sources

import android.icu.text.Transliterator
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Resolves lyrics directly from public music services. No request is routed through
 * a Lobsta/Tcrrry-owned server. MediaSession artwork remains the preferred cover;
 * QQ Music and NetEase artwork are only used when the player did not publish one.
 */
class DirectLyricsRepository @JvmOverloads constructor(
    private val wordFirst: Boolean = false,
    private val sourceOrder: () -> List<String> = { emptyList() },
    private val lrclibFallbackEnabled: () -> Boolean = { true },
) {
    private fun rank(result: Result): Int = qualityRank(result, wordFirst, sourceOrder())
    private val latinTransliterator by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Transliterator.getInstance("Any-Latin; NFD; [:Nonspacing Mark:] Remove; NFC")
        } else null
    }
    data class PronunciationUnit(val start: Int, val end: Int, val text: String)
    data class Result(
        val lyrics: String = "",
        val translatedLyrics: String = "",
        val wordLyrics: String = "",
        val durationMs: Long = 0L,
        val cover: String = "",
        val source: String = "",
        val recordId: String = "",
        val title: String = "",
        val artist: String = "",
        val score: Int = 0,
        val alternatives: List<Result> = emptyList(),
        val romanizedLyrics: String = "",
        val romanizedWordLyrics: String = "",
        val supplementalTranslationKind: String = "",
        val supplementalTranslationStarts: Set<Long> = emptySet(),
        val supplementalPronunciationStarts: Set<Long> = emptySet(),
        val supplementalPronunciationLanguages: Map<Long, String> = emptyMap(),
        val supplementalPronunciationUnits: Map<Long, List<PronunciationUnit>> = emptyMap(),
        val album: String = "",
    ) {
        private fun candidateJson(): JSONObject = JSONObject()
            .put("lyrics", lyrics)
            .put("translatedLyrics", translatedLyrics)
            .put("wordLyrics", wordLyrics)
            .put("romanizedLyrics", romanizedLyrics)
            .put("romanizedWordLyrics", romanizedWordLyrics)
            .put("duration", durationMs)
            .put("cover", cover)
            .put("source", source)
            .put("recordId", recordId)
            .put("title", title)
            .put("artist", artist)
            .put("album", album)
            .put("matchScore", score)

        fun toJson(): JSONObject = candidateJson().put(
            "alternatives",
            JSONArray().apply {
                put(candidateJson())
                alternatives.forEach { put(it.candidateJson()) }
            }
        )
    }

    private data class JsonMatch(val value: JSONObject, val score: Int)
    private data class SearchPlan(val track: String, val query: String, val includesArtist: Boolean)
    private data class ResolvedIdentity(val track: String, val artist: String, val album: String)
    internal data class QqRichLyrics(
        val lineLyrics: String,
        val translatedLyrics: String,
        val wordLyrics: String,
        val romanizedLyrics: String,
        val romanizedWordLyrics: String,
    )
    enum class SourceProbeStatus { OK, DEGRADED, FAILED }
    data class SourceProbeItem(
        val name: String,
        val provider: String,
        val status: SourceProbeStatus,
        val latencyMs: Long,
        val detail: String,
    )
    data class SourceProbeReport(
        val probeTrack: String,
        val items: List<SourceProbeItem>,
        val checkedAtMs: Long,
    )
    private val excludedRecords = ThreadLocal<Set<String>>()

    fun rematch(source: String, track: String, artist: String, album: String,
                durationMs: Long, excluded: Set<String>, appleMusicId: Long = 0L): Result? {
        excludedRecords.set(excluded.toSet())
        try {
            fun query(title: String, singer: String, albumName: String): Result? = when (source) {
                "QQ音乐" -> queryQqMusic(title, singer, true, durationMs, album = albumName)
                "网易云音乐" -> queryNetEase(title, singer, true, durationMs, album = albumName)
                "酷狗音乐" -> queryKugou(title, singer, durationMs)
                "LRCLIB" -> queryLrcLib(title, singer, albumName, durationMs)
                else -> null
            }
            val direct = query(track, artist, album)
            if (direct != null && direct.score >= MIN_ACCEPTABLE_SCORE) return direct
            val identity = resolveLocalizedIdentity(track, artist, album, durationMs, appleMusicId) ?: return null
            return query(identity.track, identity.artist, identity.album.ifBlank { album })
                ?.takeIf { it.score >= MIN_ACCEPTABLE_SCORE }
        } finally { excludedRecords.remove() }
    }

    private fun providerKey(url: String): String = when {
        URL(url).host.endsWith("music.163.com") -> "netease"
        URL(url).host.endsWith("qq.com") -> "qq"
        URL(url).host.endsWith("kugou.com") -> "kugou"
        URL(url).host.endsWith("lrclib.net") -> "lrclib"
        else -> URL(url).host
    }

    private fun checkProvider(url: String) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Lyrics search cancelled")
        if ((providerCooldown[providerKey(url)] ?: 0L) > System.nanoTime()) {
            throw IllegalStateException("Provider cooling down after request failure")
        }
    }

    private fun checkStatus(url: String, status: Int) {
        if (status == 405 || status == 429 || status == 503) {
            val seconds = if (status == 503) 15L else 60L
            providerCooldown[providerKey(url)] = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            throw IllegalStateException("Provider status=$status; cooldown=${seconds}s")
        }
    }

    private val executor = com.tcrrry.lyrics.plugin.PluginExecutors.newFixedThreadPool(8) { runnable ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "direct-lyrics").apply { isDaemon = true }
    }

    internal fun hasTimedLines(lyrics: String): Boolean = hasTimedLyricsText(lyrics)

    private fun tryLrcLibFallback(
        track: String,
        artist: String,
        album: String,
        expectedDurationMs: Long,
        existing: List<Result>,
        onPartial: (Result) -> Unit,
        alternateTrack: String = "",
        alternateArtist: String = "",
    ): Result? {
        if (!lrclibFallbackEnabled()) return null
        val timedExistingCount = existing.count { isConfidentTimedCandidate(it) }
        if (timedExistingCount >= 2) return null
        val queries = buildList {
            add(track to artist)
            if (alternateTrack.isNotBlank() &&
                (normalize(alternateTrack) != normalize(track) || normalize(alternateArtist) != normalize(artist))
            ) {
                add(alternateTrack to alternateArtist.ifBlank { artist })
            }
        }
        val lrcLib = queries.firstNotNullOfOrNull { (qTrack, qArtist) ->
            runCatching {
                querySource("LRCLIB", qTrack) {
                    queryLrcLib(qTrack, qArtist, album, expectedDurationMs)
                }
            }.getOrNull()?.takeIf { isUsableLyrics(it.lyrics) && it.score >= MIN_ACCEPTABLE_SCORE }
        } ?: return null
        val lrcHasTimed = hasTimedLines(lrcLib.lyrics)
        if (!lrcHasTimed && existing.isNotEmpty()) return null
        onPartial(lrcLib.copy(alternatives = emptyList()))
        val combined = if (timedExistingCount == 0 && lrcHasTimed) {
            (listOf(lrcLib) + existing).distinctBy { "${it.source}\u0000${it.recordId}" }
        } else {
            (existing + lrcLib).distinctBy { "${it.source}\u0000${it.recordId}" }
        }
        return combined.first().copy(
            alternatives = combined.drop(1).map { it.copy(alternatives = emptyList()) },
        )
    }

    fun resolveLyrics(
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
        appleMusicId: Long = 0L,
        onPartial: (Result) -> Unit = {},
    ): Result {
        val direct = resolveFromProviders(track, artist, expectedDurationMs, album = album, onCandidate = onPartial)
        val current = (listOf(direct) + direct.alternatives).filter { isUsableLyrics(it.lyrics) }
        // A usable lyric is not proof that all providers found the correct identity.
        val incomplete = current.size < 3 || current.any(::needsEnrichment)
        if (current.isNotEmpty() && !incomplete) {
            return tryLrcLibFallback(track, artist, album, expectedDurationMs, current, onPartial) ?: direct
        }
        if (current.isNotEmpty()) onPartial(direct)

        val identity = runCatching {
            resolveLocalizedIdentity(track, artist, album, expectedDurationMs, appleMusicId)
        }.onFailure { error ->
            Log.w(
                LOG_TAG,
                "Lyrics identity bridge failed for ${track.take(48)}: " +
                    "${error.javaClass.simpleName}: ${error.message.orEmpty().take(80)}"
            )
        }.getOrNull() ?: return tryLrcLibFallback(track, artist, album, expectedDurationMs, current, onPartial) ?: direct
        if (normalize(identity.track) == normalize(track) &&
            normalize(identity.artist) == normalize(artist)
        ) return tryLrcLibFallback(track, artist, album, expectedDurationMs, current, onPartial) ?: direct

        Log.i(
            LOG_TAG,
            "Lyrics identity bridge ${track.take(40)} / ${artist.take(32)} -> " +
                "${identity.track.take(40)} / ${identity.artist.take(32)}"
        )
        val retrySources = setOf("网易云音乐", "QQ音乐", "酷狗音乐").filter { source ->
            current.none { it.source == source } || current.any { it.source == source && needsEnrichment(it) }
        }.toSet()
        val retried = resolveFromProviders(
            identity.track,
            identity.artist,
            expectedDurationMs,
            retrySources,
            album = identity.album.ifBlank { album },
            onCandidate = onPartial,
        )
        val combined = (current + retried + retried.alternatives)
            .filter { isUsableLyrics(it.lyrics) }
            .sortedByDescending(::rank).distinctBy { it.source }
        val fallback = tryLrcLibFallback(
            track = identity.track.ifBlank { track },
            artist = identity.artist.ifBlank { artist },
            album = identity.album.ifBlank { album },
            expectedDurationMs = expectedDurationMs,
            existing = combined,
            onPartial = onPartial,
            alternateTrack = track,
            alternateArtist = artist,
        )
        if (fallback != null) return fallback
        val best = combined.firstOrNull() ?: return direct
        return best.copy(alternatives = combined.drop(1).map { it.copy(alternatives = emptyList()) })
    }

    private fun resolveFromProviders(track: String, artist: String, expectedDurationMs: Long,
                                     sources: Set<String> = setOf("网易云音乐", "QQ音乐", "酷狗音乐"),
                                     album: String = "",
                                     onCandidate: (Result) -> Unit = {}): Result {
        val available = ConcurrentHashMap<String, Result>()
        val remember: (Result) -> Unit = { result ->
            available.compute(result.source) { _, previous ->
                if (previous == null || rank(result) > rank(previous) ||
                    (previous.recordId.isNotBlank() && previous.recordId == result.recordId &&
                        previous.romanizedLyrics.isBlank() && result.romanizedLyrics.isNotBlank())) result else previous
            }
            if (isUsableLyrics(result.lyrics) && result.score >= MIN_ACCEPTABLE_SCORE) {
                runCatching { onCandidate(result.copy(alternatives = emptyList())) }
            }
        }
        val completion = ExecutorCompletionService<Result?>(executor)
        val futures = listOfNotNull(
            runCatching { completion.submit(Callable {
                if ("QQ音乐" in sources) querySource("QQ", track) {
                    queryQqMusic(track, artist, includeLyrics = true, expectedDurationMs, remember, album = album)
                } else null
            }) }.getOrNull(),
            runCatching { completion.submit(Callable {
                if ("网易云音乐" in sources) querySource("NetEase", track) {
                    queryNetEase(track, artist, includeLyrics = true, expectedDurationMs, remember, album = album)
                } else null
            }) }.getOrNull(),
            runCatching { completion.submit(Callable {
                if ("酷狗音乐" in sources) querySource("Kugou", track) {
                    queryKugou(track, artist, expectedDurationMs, remember)
                } else null
            }) }.getOrNull(),
        )
        if (futures.isEmpty()) return Result()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LYRICS_DEADLINE_MS)
        val candidates = mutableListOf<Result>()
        var completed = 0
        var firstCandidateAt = 0L

        try {
            while (completed < futures.size) {
                val candidateDeadline = if (firstCandidateAt == 0L) {
                    deadline
                } else {
                    minOf(deadline, firstCandidateAt + TimeUnit.MILLISECONDS.toNanos(SOURCE_GRACE_MS))
                }
                val remaining = candidateDeadline - System.nanoTime()
                if (remaining <= 0L) break
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                completed++
                val candidate = runCatching { future.get() }.getOrNull()
                    ?.takeIf { isUsableLyrics(it.lyrics) && it.score >= MIN_ACCEPTABLE_SCORE }
                if (candidate != null) {
                    candidates += candidate
                    runCatching { onCandidate(candidate.copy(alternatives = emptyList())) }
                    if (firstCandidateAt == 0L) firstCandidateAt = System.nanoTime()
                }
            }
        } finally {
            futures.forEach { it.cancel(true) }
        }
        val ranked = (candidates + available.values.toList())
            .sortedByDescending(::rank)
            .distinctBy { it.source }
            .distinctBy { "${it.source}\u0000${it.lyrics}" }
            .sortedByDescending(::rank)
        val primary = ranked.firstOrNull() ?: return Result()
        return primary.copy(alternatives = ranked.drop(1))
    }

    fun resolveCover(track: String, artist: String): String {
        val completion = ExecutorCompletionService<Result?>(executor)
        val futures = listOfNotNull(
            runCatching {
                completion.submit(Callable { queryQqMusic(track, artist, includeLyrics = false) })
            }.getOrNull(),
            runCatching {
                completion.submit(Callable { queryNetEase(track, artist, includeLyrics = false) })
            }.getOrNull()
        )
        if (futures.isEmpty()) return ""
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COVER_DEADLINE_MS)
        var best: Result? = null

        try {
            repeat(futures.size) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return@repeat
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: return@repeat
                val candidate = runCatching { future.get() }.getOrNull()
                    ?.takeIf { it.cover.isNotBlank() && it.score >= MIN_ACCEPTABLE_SCORE }
                if (candidate != null && (best == null || candidate.score > best!!.score)) {
                    best = candidate
                }
                if (candidate != null && candidate.score >= EXACT_MATCH_SCORE) {
                    return candidate.cover
                }
            }
        } finally {
            futures.forEach { it.cancel(true) }
        }
        return best?.cover.orEmpty()
    }

    fun fetchBestFromSource(
        source: String,
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
        appleMusicId: Long = 0L,
    ): Result? {
        if (track.isBlank()) return null
        return runCatching {
            rematch(source, track, artist, album, expectedDurationMs, emptySet(), appleMusicId)
        }.getOrNull()
    }

    fun browseAllSources(
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
        limitPerSource: Int = 5,
        forceRefresh: Boolean = false,
        appleMusicId: Long = 0L,
        onSourceReady: (String, List<Result>) -> Unit = { _, _ -> },
    ): Map<String, List<Result>> {
        if (track.isBlank()) return emptyMap()
        val cacheKey = "$appleMusicId|${normalize(track)}|${normalize(artist)}|${expectedDurationMs / 2_000L}"
        val nowMs = System.currentTimeMillis()
        if (!forceRefresh) {
            browseCache[cacheKey]?.takeIf { nowMs - it.cachedAtMs <= BROWSE_CACHE_TTL_MS }?.let { cached ->
                cached.results.forEach { (source, list) ->
                    runCatching { onSourceReady(source, list) }
                }
                return cached.results
            }
        }
        val collected = ConcurrentHashMap<String, List<Result>>()
        val pool = Executors.newFixedThreadPool(3) { runnable ->
            Thread(runnable, "browse-sources").apply { isDaemon = true }
        }
        try {
            val futures = listOf(
                pool.submit(Callable {
                    val list = runCatching {
                        browseQqCandidates(track, artist, album, expectedDurationMs, limitPerSource, appleMusicId)
                    }.getOrDefault(emptyList())
                    collected["QQ音乐"] = list
                    runCatching { onSourceReady("QQ音乐", list) }
                }),
                pool.submit(Callable {
                    val list = runCatching {
                        browseNetEaseCandidates(track, artist, album, expectedDurationMs, limitPerSource, appleMusicId)
                    }.getOrDefault(emptyList())
                    collected["网易云音乐"] = list
                    runCatching { onSourceReady("网易云音乐", list) }
                }),
                pool.submit(Callable {
                    val list = runCatching {
                        browseKugouCandidates(track, artist, expectedDurationMs, limitPerSource)
                    }.getOrDefault(emptyList())
                    collected["酷狗音乐"] = list
                    runCatching { onSourceReady("酷狗音乐", list) }
                }),
            )
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12L)
            futures.forEach { future ->
                val remaining = deadline - System.nanoTime()
                if (remaining > 0L) {
                    runCatching { future.get(remaining, TimeUnit.NANOSECONDS) }
                }
            }
        } finally {
            pool.shutdownNow()
        }
        val snapshot = mapOf(
            "QQ音乐" to collected["QQ音乐"].orEmpty(),
            "网易云音乐" to collected["网易云音乐"].orEmpty(),
            "酷狗音乐" to collected["酷狗音乐"].orEmpty(),
        )
        if (browseCache.size >= 24) {
            browseCache.keys.firstOrNull()?.let(browseCache::remove)
        }
        browseCache[cacheKey] = CachedBrowse(nowMs, snapshot)
        return snapshot
    }

    fun browseLrcLib(
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
        limit: Int = 5,
    ): List<Result> {
        if (track.isBlank()) return emptyList()
        val initial = browseLrcLibCandidates(track, artist, album, expectedDurationMs, limit)
        if (initial.any { hasTimedLines(it.lyrics) } || expectedDurationMs <= 0L) return initial
        val localized = runCatching {
            resolveLocalizedIdentity(track, artist, album, expectedDurationMs)
        }.getOrNull() ?: return initial
        if (normalize(localized.track) == normalize(track) && normalize(localized.artist) == normalize(artist)) {
            return initial
        }
        val extra = browseLrcLibCandidates(
            track = localized.track,
            artist = localized.artist,
            album = localized.album.ifBlank { album },
            expectedDurationMs = expectedDurationMs,
            limit = limit,
        )
        return (extra + initial)
            .distinctBy { it.recordId }
            .sortedWith(
                compareByDescending<Result> { hasTimedLines(it.lyrics) }
                    .thenByDescending { it.score }
                    .thenByDescending { lyricBodyScore(it.lyrics) },
            )
            .take(limit)
    }

    private fun lrcLibHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to LRCLIB_USER_AGENT,
    )

    private fun queryLrcLib(
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
    ): Result? {
        val candidates = browseLrcLibCandidates(track, artist, album, expectedDurationMs, limit = 8)
        val excluded = excludedRecords.get().orEmpty()
        return candidates.firstOrNull { it.recordId !in excluded && it.score >= MIN_ACCEPTABLE_SCORE }
    }

    private fun browseLrcLibCandidates(
        track: String,
        artist: String,
        album: String,
        expectedDurationMs: Long,
        limit: Int,
    ): List<Result> {
        val collected = LinkedHashMap<String, Result>()
        val headers = lrcLibHeaders()
        if (expectedDurationMs > 0L && artist.isNotBlank()) {
            val sec = kotlin.math.round(expectedDurationMs / 1000.0).toLong().coerceAtLeast(1L)
            val getUrl = buildString {
                append("$LRCLIB_BASE/api/get?track_name=${encode(track)}&artist_name=${encode(artist)}")
                if (album.isNotBlank()) append("&album_name=${encode(album)}")
                append("&duration=$sec")
            }
            runCatching {
                val raw = getText(getUrl, headers).trim()
                if (raw.startsWith("{")) {
                    parseLrcLibRecord(JSONObject(raw), track, artist, album, expectedDurationMs)?.let {
                        collected.putIfAbsent(it.recordId, it)
                    }
                }
            }
        }
        val searchUrls = buildList {
            if (artist.isNotBlank()) {
                if (album.isNotBlank()) {
                    add("$LRCLIB_BASE/api/search?track_name=${encode(track)}&artist_name=${encode(artist)}&album_name=${encode(album)}")
                }
                add("$LRCLIB_BASE/api/search?track_name=${encode(track)}&artist_name=${encode(artist)}")
            }
            val q = listOf(track, artist).filter(String::isNotBlank).joinToString(" ")
            add("$LRCLIB_BASE/api/search?q=${encode(q)}")
        }
        for (url in searchUrls) {
            if (collected.size >= limit) break
            runCatching {
                val raw = getText(url, headers).trim()
                if (raw.startsWith("[")) {
                    parseLrcLibArray(JSONArray(raw), track, artist, album, expectedDurationMs)
                        .filter { it.score >= MIN_ACCEPTABLE_SCORE }
                        .forEach { collected.putIfAbsent(it.recordId, it) }
                }
            }
        }
        return collected.values
            .sortedWith(
                compareByDescending<Result> { hasTimedLines(it.lyrics) }
                    .thenByDescending { it.score }
                    .thenByDescending { lyricBodyScore(it.lyrics) },
            )
            .take(limit)
    }

    internal fun parseLrcLibArray(
        array: JSONArray,
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
    ): List<Result> = buildList {
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            parseLrcLibRecord(obj, track, artist, album, expectedDurationMs)?.let(::add)
        }
    }

    internal fun parseLrcLibRecord(
        obj: JSONObject,
        track: String,
        artist: String,
        album: String = "",
        expectedDurationMs: Long = 0L,
    ): Result? {
        if (obj.optBoolean("instrumental", false)) return null
        val synced = obj.optString("syncedLyrics").trim().takeIf { isUsableLyrics(it) }.orEmpty()
        val plain = obj.optString("plainLyrics").trim().takeIf { isUsableLyrics(it) }.orEmpty()
        val lyrics = synced.ifEmpty { plain }
        if (lyrics.isEmpty()) return null
        val candidateTrack = obj.optString("trackName").ifBlank { obj.optString("name") }.trim()
        val candidateArtist = obj.optString("artistName").trim()
        val candidateAlbum = obj.optString("albumName").trim()
        val durationSec = obj.optDouble("duration", 0.0)
        val candidateDurationMs = if (durationSec > 0.0 && durationSec.isFinite()) {
            (durationSec * 1000.0).toLong()
        } else 0L
        var score = platformMatchScore(
            track = track,
            artist = artist,
            candidateTrack = candidateTrack,
            candidateArtist = candidateArtist,
            expectedDurationMs = expectedDurationMs,
            candidateDurationMs = candidateDurationMs,
        )
        if (album.isNotBlank() && candidateAlbum.isNotBlank()) {
            val wantedAlb = normalize(album)
            val foundAlb = normalize(candidateAlbum)
            if (wantedAlb.isNotBlank() && (wantedAlb == foundAlb || wantedAlb in foundAlb || foundAlb in wantedAlb)) {
                score += 6
            }
        }
        val idNum = obj.optLong("id", 0L)
        val recordId = if (idNum > 0L) "lrclib-$idNum" else "lrclib-${candidateTrack.hashCode()}-${candidateArtist.hashCode()}"
        return Result(
            lyrics = lyrics,
            durationMs = candidateDurationMs,
            source = "LRCLIB",
            recordId = recordId,
            title = candidateTrack,
            artist = candidateArtist,
            album = candidateAlbum,
            score = score.coerceAtLeast(0),
        )
    }

    private fun browseQqCandidates(
        track: String,
        artist: String,
        album: String,
        expectedDurationMs: Long,
        limit: Int,
        appleMusicId: Long = 0L,
    ): List<Result> {
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://y.qq.com/",
            "User-Agent" to USER_AGENT,
        )
        val rawItems = mutableListOf<Pair<String, JSONObject>>()
        for (plan in searchPlans(track, artist).take(2)) {
            val (songs, _) = searchQqSongs(plan.query, maxOf(15, searchResultLimit(plan.track)), headers)
            if (songs.length() > 0) {
                for (i in 0 until songs.length()) songs.optJSONObject(i)?.let { rawItems += plan.track to it }
                break
            }
        }
        fun scoreQqBatch(
            items: List<Pair<String, JSONObject>>,
            qArtist: String,
            qAlbum: String,
        ): List<Pair<JSONObject, Int>> {
            val uniqueMap = LinkedHashMap<String, Pair<String, JSONObject>>()
            for ((chosenTrack, item) in items) {
                val mid = item.optString("songmid")
                val songId = item.optLong("songid", 0L)
                if (mid.isBlank() || mid == "0" || songId <= 0L) continue
                uniqueMap.putIfAbsent(mid, chosenTrack to item)
            }
            val list = uniqueMap.values.toList()
            val albumMatches = if (expectedDurationMs > 0L && qAlbum.isNotBlank()) {
                list.count { (_, item) ->
                    val name = item.optString("songname").ifBlank { item.optString("songorig") }
                    val singers = item.optJSONArray("singer").joinNames("name")
                    val candAlbum = item.optString("albumname")
                    val durationMs = item.optLong("interval", 0L) * 1000L
                    versionTags(name) == versionTags(track) &&
                        albumIdentityMatchScore(track, qArtist, qAlbum, name, singers, candAlbum,
                            expectedDurationMs, durationMs, uniqueDurationMatch = true) > 0
                } == 1
            } else false
            return list.mapIndexed { i, (chosenTrack, item) ->
                val name = item.optString("songname").ifBlank { item.optString("songorig") }
                val singers = item.optJSONArray("singer").joinNames("name")
                val candAlbum = item.optString("albumname")
                val durationMs = item.optLong("interval", 0L) * 1000L
                val albumScore = if (versionTags(name) == versionTags(track)) {
                    albumIdentityMatchScore(track, qArtist, qAlbum, name, singers, candAlbum,
                        expectedDurationMs, durationMs, uniqueDurationMatch = albumMatches)
                } else 0
                val baseScore = maxOf(
                    platformMatchScore(track, artist, name, singers, expectedDurationMs, durationMs),
                    platformMatchScore(chosenTrack, artist, name, singers, expectedDurationMs, durationMs),
                    platformMatchScore(chosenTrack, qArtist, name, singers, expectedDurationMs, durationMs),
                    rankedSearchFallbackScore(chosenTrack, qArtist, name, singers, expectedDurationMs, durationMs, i),
                    albumScore,
                )
                item to (baseScore + if (i < 5) (5 - i) else 0)
            }
        }
        var activeArtist = artist
        var activeAlbum = album
        var scored = scoreQqBatch(rawItems, activeArtist, activeAlbum).toMutableList()
        if ((scored.maxOfOrNull { it.second } ?: 0) < 75 && expectedDurationMs > 0L) {
            val identity = runCatching { resolveLocalizedIdentity(track, artist, album, expectedDurationMs, appleMusicId) }.getOrNull()
            if (identity != null) {
                activeArtist = identity.artist.ifBlank { artist }
                activeAlbum = identity.album.ifBlank { album }
                val (idSongs, _) = searchQqSongs("${identity.track} $activeArtist".trim(), 15, headers)
                for (i in 0 until idSongs.length()) idSongs.optJSONObject(i)?.let { rawItems += identity.track to it }
            }
            val cleanAlbum = coreAlbum(activeAlbum)
            val queryArtist = activeArtist.ifBlank { artist }
            if (queryArtist.isNotBlank() && cleanAlbum.isNotBlank()) {
                val (albSongs, _) = searchQqSongs("$queryArtist $cleanAlbum", 20, headers)
                for (i in 0 until albSongs.length()) albSongs.optJSONObject(i)?.let { rawItems += track to it }
            }
            if (rawItems.isNotEmpty()) {
                scored = scoreQqBatch(rawItems, queryArtist, activeAlbum).toMutableList()
            }
        }
        if (scored.isEmpty()) return emptyList()
        val picks = scored.distinctBy { it.first.optString("songmid") }.sortedByDescending { it.second }.take(limit)
        if (picks.isEmpty()) return emptyList()
        val detailPool = Executors.newFixedThreadPool(minOf(3, picks.size)) { r ->
            Thread(r, "qq-browse-detail").apply { isDaemon = true }
        }
        return try {
            val futures = picks.map { (song, score) ->
                detailPool.submit(Callable<Result?> {
                    val songId = song.optLong("songid", 0L)
                    val songMid = song.optString("songmid")
                    val albumMid = song.optString("albummid")
                    val albumId = song.optLong("albumid", 0L)
                    val cover = when {
                        albumMid.isNotBlank() && !albumMid.all(Char::isDigit) ->
                            "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg"
                        albumId > 0L ->
                            "https://y.gtimg.cn/music/photo/album_500/${albumId % 100}/500_albumpic_${albumId}_0.jpg"
                        else -> ""
                    }
                    val richLyrics = runCatching { queryQqRichLyrics(songId, headers, track, song) }.getOrNull()
                    if (richLyrics != null && isUsableLyrics(richLyrics.lineLyrics)) {
                        completeQqLyrics(
                            Result(
                                lyrics = richLyrics.lineLyrics,
                                translatedLyrics = richLyrics.translatedLyrics,
                                wordLyrics = richLyrics.wordLyrics,
                                romanizedLyrics = richLyrics.romanizedLyrics,
                                romanizedWordLyrics = richLyrics.romanizedWordLyrics,
                                durationMs = song.optLong("interval", 0L) * 1000L,
                                cover = cover,
                                source = "QQ音乐",
                                recordId = songMid,
                                title = song.optString("songname"),
                                album = song.optString("albumname"),
                                artist = song.optJSONArray("singer").joinNames("name"),
                                score = score + 5,
                            ),
                        )
                    } else {
                        val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                            "?songmid=${encode(songMid)}&format=json&nobase64=1&trans=1"
                        val lyricRoot = runCatching { parseJsonFlexible(getBytes(lyricUrl, headers)) }.getOrNull()
                        val lyrics = lyricRoot?.optString("lyric")?.let(::unescapeHtml).orEmpty()
                        if (!isUsableLyrics(lyrics) || isTitleOnlyLyrics(lyrics, track)) null
                        else Result(
                            lyrics = lyrics,
                            translatedLyrics = unescapeHtml(lyricRoot?.optString("trans").orEmpty()),
                            romanizedLyrics = runCatching {
                                decodeQqRomanizedTrack(lyricRoot?.optString("roma").orEmpty())
                            }.getOrDefault(""),
                            durationMs = song.optLong("interval", 0L) * 1000L,
                            cover = cover,
                            source = "QQ音乐",
                            recordId = songMid,
                            title = song.optString("songname"),
                            album = song.optString("albumname"),
                            artist = song.optJSONArray("singer").joinNames("name"),
                            score = score + 5,
                        )
                    }
                })
            }
            futures.mapNotNull { runCatching { it.get(7L, TimeUnit.SECONDS) }.getOrNull() }
                .sortedByDescending(::rank)
        } finally {
            detailPool.shutdownNow()
        }
    }

    private fun browseNetEaseCandidates(
        track: String,
        artist: String,
        album: String,
        expectedDurationMs: Long,
        limit: Int,
        appleMusicId: Long = 0L,
    ): List<Result> {
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://music.163.com/",
            "User-Agent" to USER_AGENT,
        )
        val rawItems = mutableListOf<Pair<String, JSONObject>>()
        for (plan in searchPlans(track, artist).take(2)) {
            val root = runCatching { searchNetEase(plan.query, type = 1, limit = 15) }.getOrNull() ?: continue
            val parsed = netEaseSongs(root)
            if (parsed.length() > 0) {
                for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let { rawItems += plan.track to it }
                break
            }
        }
        fun scoreNeBatch(
            items: List<Pair<String, JSONObject>>,
            qArtist: String,
            qAlbum: String,
        ): List<Pair<JSONObject, Int>> {
            val uniqueMap = LinkedHashMap<Long, Pair<String, JSONObject>>()
            for ((chosenTrack, item) in items) {
                val id = item.optLong("id", 0L)
                if (id <= 0L) continue
                uniqueMap.putIfAbsent(id, chosenTrack to item)
            }
            val list = uniqueMap.values.toList()
            val albumMatches = if (expectedDurationMs > 0L && qAlbum.isNotBlank()) {
                list.count { (_, item) ->
                    val name = item.optString("name")
                    val artists = (item.optJSONArray("artists") ?: item.optJSONArray("ar")).joinNames("name")
                    val candAlbum = (item.optJSONObject("album") ?: item.optJSONObject("al"))?.optString("name").orEmpty()
                    val durationMs = item.optLong("duration", item.optLong("dt", 0L))
                    versionTags(name) == versionTags(track) &&
                        albumIdentityMatchScore(track, qArtist, qAlbum, name, artists, candAlbum,
                            expectedDurationMs, durationMs, uniqueDurationMatch = true) > 0
                } == 1
            } else false
            return list.mapIndexed { i, (chosenTrack, item) ->
                val name = item.optString("name")
                val artists = (item.optJSONArray("artists") ?: item.optJSONArray("ar")).joinNames("name")
                val candAlbum = (item.optJSONObject("album") ?: item.optJSONObject("al"))?.optString("name").orEmpty()
                val durationMs = item.optLong("duration", item.optLong("dt", 0L))
                val albumScore = if (versionTags(name) == versionTags(track)) {
                    albumIdentityMatchScore(track, qArtist, qAlbum, name, artists, candAlbum,
                        expectedDurationMs, durationMs, uniqueDurationMatch = albumMatches)
                } else 0
                val baseScore = maxOf(
                    platformMatchScore(track, artist, name, artists, expectedDurationMs, durationMs),
                    platformMatchScore(chosenTrack, artist, name, artists, expectedDurationMs, durationMs),
                    platformMatchScore(chosenTrack, qArtist, name, artists, expectedDurationMs, durationMs),
                    rankedSearchFallbackScore(chosenTrack, qArtist, name, artists, expectedDurationMs, durationMs, i),
                    albumScore,
                )
                item to (baseScore + if (i < 5) (5 - i) else 0)
            }
        }
        var activeArtist = artist
        var activeAlbum = album
        var scored = scoreNeBatch(rawItems, activeArtist, activeAlbum).toMutableList()
        if ((scored.maxOfOrNull { it.second } ?: 0) < 75 && expectedDurationMs > 0L) {
            val identity = runCatching { resolveLocalizedIdentity(track, artist, album, expectedDurationMs, appleMusicId) }.getOrNull()
            if (identity != null) {
                activeArtist = identity.artist.ifBlank { artist }
                activeAlbum = identity.album.ifBlank { album }
                val root = runCatching { searchNetEase("${identity.track} $activeArtist".trim(), type = 1, limit = 15) }.getOrNull()
                if (root != null) {
                    val parsed = netEaseSongs(root)
                    for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let { rawItems += identity.track to it }
                }
            }
            val cleanAlbum = coreAlbum(activeAlbum)
            val queryArtist = activeArtist.ifBlank { artist }
            if (queryArtist.isNotBlank() && cleanAlbum.isNotBlank()) {
                val root = runCatching { searchNetEase("$queryArtist $cleanAlbum", type = 1, limit = 20) }.getOrNull()
                if (root != null) {
                    val parsed = netEaseSongs(root)
                    for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let { rawItems += track to it }
                }
            }
            if (rawItems.isNotEmpty()) {
                scored = scoreNeBatch(rawItems, queryArtist, activeAlbum).toMutableList()
            }
        }
        if (scored.isEmpty()) return emptyList()
        val picks = scored.distinctBy { it.first.optLong("id", 0L) }.sortedByDescending { it.second }.take(limit)
        if (picks.isEmpty()) return emptyList()
        val detailPool = Executors.newFixedThreadPool(minOf(3, picks.size)) { r ->
            Thread(r, "ne-browse-detail").apply { isDaemon = true }
        }
        return try {
            val futures = picks.map { (song, score) ->
                detailPool.submit(Callable<Result?> {
                    val songId = song.optLong("id", 0L)
                    val lyricRoot = fetchNetEaseLyricJson(songId, headers) ?: return@Callable null
                    val wordLyrics = netEaseWordLyrics(lyricRoot)
                    val lyrics = netEaseLineLyrics(lyricRoot, wordLyrics)
                    if (!isUsableLyrics(lyrics)) return@Callable null
                    val album = song.optJSONObject("album") ?: song.optJSONObject("al")
                    Result(
                        lyrics = lyrics,
                        translatedLyrics = netEaseTranslatedLyrics(lyricRoot),
                        romanizedLyrics = netEaseRomanizedLyrics(lyricRoot),
                        romanizedWordLyrics = netEaseRomanizedWordLyrics(lyricRoot),
                        wordLyrics = wordLyrics,
                        durationMs = song.optLong("duration", song.optLong("dt", 0L)),
                        cover = album?.optString("picUrl").orEmpty(),
                        source = "网易云音乐",
                        recordId = songId.toString(),
                        title = song.optString("name"),
                        album = album?.optString("name").orEmpty(),
                        artist = (song.optJSONArray("artists") ?: song.optJSONArray("ar")).joinNames("name"),
                        score = score + 5,
                    )
                })
            }
            futures.mapNotNull { runCatching { it.get(7L, TimeUnit.SECONDS) }.getOrNull() }
                .sortedByDescending(::rank)
        } finally {
            detailPool.shutdownNow()
        }
    }

    private fun searchKugouCandidates(
        track: String,
        artist: String,
        expectedDurationMs: Long,
    ): List<Pair<JSONObject, Int>> {
        val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
        )
        val queries = buildList {
            val variants = searchTrackVariants(track)
            if (artist.isNotBlank()) {
                variants.forEach { v -> add("$artist - $v") }
                variants.forEach { v -> add("$v $artist") }
            } else {
                variants.forEach { v -> add(v) }
            }
        }.distinct().take(4)

        var rawCandidates = JSONArray()
        for (q in queries) {
            val urls = buildList {
                if (expectedDurationMs > 0L) {
                    add("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${encode(q)}&duration=$expectedDurationMs")
                }
                add("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${encode(q)}")
            }
            for (url in urls) {
                val list = runCatching {
                    JSONObject(getText(url, headers)).optJSONArray("candidates")
                }.getOrNull()
                if (list != null && list.length() > 0) {
                    rawCandidates = list
                    break
                }
            }
            if (rawCandidates.length() > 0) break
        }
        if (rawCandidates.length() == 0) return emptyList()

        val seenIds = HashSet<String>()
        val scored = mutableListOf<Pair<JSONObject, Int>>()
        for (i in 0 until rawCandidates.length()) {
            val item = rawCandidates.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            val accesskey = item.optString("accesskey").trim()
            if (id.isBlank() || accesskey.isBlank() || !seenIds.add(id)) continue
            val song = item.optString("song").ifBlank { track }
            val singer = item.optString("singer")
            if (versionTags(song) != versionTags(track)) continue
            val candDurationMs = item.optLong("duration", 0L)
            val baseScore = maxOf(
                platformMatchScore(track, artist, song, singer, expectedDurationMs, candDurationMs),
                rankedSearchFallbackScore(track, artist, song, singer, expectedDurationMs, candDurationMs, i),
            )
            val wordBonus = if (item.optInt("krctype", 0) == 2) 3 else 0
            scored += item to (baseScore + wordBonus)
        }
        return scored.sortedByDescending { it.second }
    }

    private fun downloadKugouResult(
        item: JSONObject,
        score: Int,
        track: String,
    ): Result? {
        val id = item.optString("id").trim()
        val accesskey = item.optString("accesskey").trim()
        if (id.isBlank() || accesskey.isBlank()) return null
        val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
        )
        val url = "https://lyrics.kugou.com/download?ver=1&client=pc&id=${encode(id)}" +
            "&accesskey=${encode(accesskey)}&fmt=krc&charset=utf8"
        val root = runCatching { JSONObject(getText(url, headers)) }.getOrNull() ?: return null
        val content = root.optString("content").trim()
        if (content.isBlank()) return null
        val fmt = root.optString("fmt", "krc").lowercase(Locale.ROOT)
        val parsed = if (fmt == "lrc") {
            val decoded = runCatching {
                String(java.util.Base64.getDecoder().decode(content), Charsets.UTF_8)
            }.getOrDefault("")
            KugouKrcDecoder.ParsedKrc(lineLyrics = decoded)
        } else {
            runCatching { KugouKrcDecoder.decodeAndParse(content) }.getOrElse {
                val plain = runCatching {
                    String(java.util.Base64.getDecoder().decode(content), Charsets.UTF_8)
                }.getOrDefault("")
                KugouKrcDecoder.parse(plain)
            }
        }
        if (!isUsableLyrics(parsed.lineLyrics) || isTitleOnlyLyrics(parsed.lineLyrics, track)) return null
        return Result(
            lyrics = parsed.lineLyrics,
            translatedLyrics = parsed.translatedLyrics,
            wordLyrics = parsed.wordLyrics,
            romanizedLyrics = parsed.romanizedLyrics,
            romanizedWordLyrics = parsed.romanizedWordLyrics,
            durationMs = item.optLong("duration", 0L),
            source = "酷狗音乐",
            recordId = id,
            title = item.optString("song").ifBlank { track },
            artist = item.optString("singer"),
            score = score + 5,
        )
    }

    private fun browseKugouCandidates(
        track: String,
        artist: String,
        expectedDurationMs: Long,
        limit: Int,
    ): List<Result> {
        val picks = searchKugouCandidates(track, artist, expectedDurationMs).take(limit)
        if (picks.isEmpty()) return emptyList()
        val detailPool = Executors.newFixedThreadPool(minOf(3, picks.size)) { r ->
            Thread(r, "kg-browse-detail").apply { isDaemon = true }
        }
        return try {
            val futures = picks.map { (item, score) ->
                detailPool.submit(Callable<Result?> { downloadKugouResult(item, score, track) })
            }
            futures.mapNotNull { runCatching { it.get(7L, TimeUnit.SECONDS) }.getOrNull() }
                .sortedByDescending(::rank)
        } finally {
            detailPool.shutdownNow()
        }
    }

    private fun queryKugou(
        track: String,
        artist: String,
        expectedDurationMs: Long = 0L,
        onCandidate: (Result) -> Unit = {},
    ): Result? {
        val excluded = excludedRecords.get().orEmpty()
        val ranked = searchKugouCandidates(track, artist, expectedDurationMs)
            .filter { (item, score) ->
                val id = item.optString("id").trim()
                id.isNotBlank() && id !in excluded && score >= MIN_ACCEPTABLE_SCORE
            }
        if (ranked.isEmpty()) return null

        var best: Result? = null
        var firstItem: JSONObject? = null
        var extraTried = 0
        for ((item, score) in ranked.take(MAX_LYRIC_CANDIDATES_PER_QUERY)) {
            if (firstItem != null) {
                if (extraTried >= 3 || !sameRecording(
                        firstItem.optString("song"),
                        item.optString("song"),
                        firstItem.optString("singer"),
                        item.optString("singer"),
                        firstItem.optLong("duration", 0L),
                        item.optLong("duration", 0L),
                        toleranceMs = 8_000L,
                    )
                ) {
                    return best
                }
                extraTried++
            }
            val result = downloadKugouResult(item, score, track) ?: continue
            onCandidate(result)
            if (best == null || rank(result) > rank(best)) best = result
            if (!isUsableLyrics(result.wordLyrics) || !needsEnrichment(result)) {
                if (!needsEnrichment(result)) return best
            }
            if (firstItem == null) firstItem = item
        }
        return best
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun querySource(source: String, track: String, block: () -> Result?): Result? {
        return try {
            val result = block()
            Log.d(
                LOG_TAG,
                "Lyrics provider=$source track=${track.take(48)} " +
                    "candidate=${result != null} score=${result?.score ?: 0}"
            )
            result
        } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(
                LOG_TAG,
                "Lyrics provider=$source track=${track.take(48)} failed: " +
                    "${error.javaClass.simpleName}: ${error.message.orEmpty().take(80)}"
            )
            null
        }
    }

    internal fun parseQqNewPlatformList(list: JSONArray): JSONArray {
        val normalized = JSONArray()
        fun appendItem(item: JSONObject) {
            val rawF = item.optString("f")
            if (rawF.isNotBlank() && !rawF.startsWith("@@")) {
                val parts = rawF.split('|')
                val songId = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
                val songMid = parts.getOrNull(20)?.trim().orEmpty()
                if (songId > 0L && songMid.isNotBlank() && songMid != "0") {
                    val songName = unescapeHtml(item.optString("fsong")).trim()
                        .ifBlank { unescapeHtml(parts.getOrElse(1) { "" }).trim() }
                    val songOrig = unescapeHtml(parts.getOrElse(1) { "" }).trim()
                    val singerNames = buildList {
                        unescapeHtml(item.optString("fsinger")).trim().takeIf(String::isNotBlank)?.let(::add)
                        unescapeHtml(item.optString("fsinger2")).trim().takeIf(String::isNotBlank)?.let(::add)
                        if (isEmpty()) {
                            unescapeHtml(parts.getOrElse(3) { "" })
                                .split(';', '/')
                                .map(String::trim)
                                .filter(String::isNotBlank)
                                .forEach(::add)
                        }
                    }.distinct()
                    val singers = JSONArray().apply {
                        singerNames.forEach { name -> put(JSONObject().put("name", name)) }
                    }
                    val albumId = parts.getOrElse(4) { "" }.trim().toLongOrNull() ?: 0L
                    val highlightedAlbum = unescapeHtml(
                        item.optString("albumName_hilight").replace(HTML_TAG_REGEX, ""),
                    ).trim()
                    val albumName = highlightedAlbum.ifBlank {
                        unescapeHtml(parts.getOrElse(5) { "" }).trim()
                    }
                    val interval = parts.getOrElse(7) { "" }.trim().toLongOrNull() ?: 0L
                    val albumMid = parts.getOrElse(22) { "" }.trim()
                    normalized.put(
                        JSONObject()
                            .put("songid", songId)
                            .put("songmid", songMid)
                            .put("songname", songName)
                            .put("songorig", songOrig)
                            .put("interval", interval)
                            .put("albumid", albumId)
                            .put("albummid", albumMid)
                            .put("albumname", albumName)
                            .put("singer", singers),
                    )
                }
            }
            val grp = item.optJSONArray("grp")
            if (grp != null) {
                for (j in 0 until grp.length()) {
                    grp.optJSONObject(j)?.let(::appendItem)
                }
            }
        }
        for (i in 0 until list.length()) {
            list.optJSONObject(i)?.let(::appendItem)
        }
        return normalized
    }

    internal fun parseQqSmartboxList(list: JSONArray): JSONArray {
        val normalized = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val songId = item.optLong("id", 0L).takeIf { it > 0L }
                ?: item.optString("id").trim().toLongOrNull() ?: 0L
            val songMid = item.optString("mid").trim()
            if (songId <= 0L || songMid.isBlank() || songMid == "0") continue
            val songName = unescapeHtml(item.optString("name")).trim()
            val singers = JSONArray().apply {
                unescapeHtml(item.optString("singer"))
                    .split('/')
                    .map(String::trim)
                    .filter(String::isNotBlank)
                    .forEach { put(JSONObject().put("name", it)) }
            }
            normalized.put(
                JSONObject()
                    .put("songid", songId)
                    .put("songmid", songMid)
                    .put("songname", songName)
                    .put("songorig", songName)
                    .put("interval", 0L)
                    .put("albumid", 0L)
                    .put("albummid", "")
                    .put("albumname", "")
                    .put("singer", singers),
            )
        }
        return normalized
    }

    private fun searchQqSongs(
        query: String,
        limit: Int,
        headers: Map<String, String>,
        throwOnFailure: Boolean = false,
    ): Pair<JSONArray, String> {
        var primaryError: Throwable? = null

        val newPlatformUrl = "https://c.y.qq.com/soso/fcgi-bin/music_search_new_platform" +
            "?format=json&p=1&n=$limit&w=${encode(query)}"
        val newList = runCatching {
            val root = JSONObject(getText(newPlatformUrl, headers))
            val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: JSONArray()
            parseQqNewPlatformList(list)
        }.onFailure { if (primaryError == null) primaryError = it }.getOrNull()
        if (newList != null && newList.length() > 0) {
            return newList to "new_platform"
        }

        val smartboxUrl = "https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg" +
            "?key=${encode(query)}&format=json"
        val smartboxList = runCatching {
            val root = JSONObject(getText(smartboxUrl, headers))
            val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("itemlist") ?: JSONArray()
            parseQqSmartboxList(list)
        }.onFailure { if (primaryError == null) primaryError = it }.getOrNull()
        if (smartboxList != null && smartboxList.length() > 0) {
            return smartboxList to "smartbox"
        }

        for (ep in listOf("search_for_qq_cp", "client_search_cp")) {
            val legacyUrl = "https://c.y.qq.com/soso/fcgi-bin/$ep?format=json&p=1&n=$limit&w=${encode(query)}"
            val legacyList = runCatching {
                val root = JSONObject(getText(legacyUrl, headers))
                root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list")
            }.onFailure { if (primaryError == null) primaryError = it }.getOrNull()
            if (legacyList != null && legacyList.length() > 0) {
                return legacyList to "legacy"
            }
        }

        if (throwOnFailure && primaryError != null) throw primaryError!!
        return JSONArray() to "none"
    }

    private fun queryQqMusic(
        track: String,
        artist: String,
        includeLyrics: Boolean,
        expectedDurationMs: Long = 0L,
        onCandidate: (Result) -> Unit = {},
        album: String = "",
    ): Result? {
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://y.qq.com/",
            "User-Agent" to USER_AGENT
        )
        fun fetchQqResult(song: JSONObject, score: Int): Result? {
            val albumMid = song.optString("albummid")
            val albumId = song.optLong("albumid", 0L)
            val cover = when {
                albumMid.isNotBlank() && !albumMid.all(Char::isDigit) ->
                    "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg"
                albumId > 0L ->
                    "https://y.gtimg.cn/music/photo/album_500/${albumId % 100}/500_albumpic_${albumId}_0.jpg"
                else -> ""
            }
            if (!includeLyrics) return Result(cover = cover, source = "QQ音乐", score = score)

            val songMid = song.optString("songmid")
            val richLyrics = song.optLong("songid", 0L).takeIf { it > 0L }?.let { songId ->
                runCatching { queryQqRichLyrics(songId, headers, track, song) }
                    .onFailure { error ->
                        Log.w(
                            LOG_TAG,
                            "QQ QRC failed for $songId: ${error.javaClass.simpleName}: " +
                                error.message.orEmpty().take(80)
                        )
                    }
                    .getOrNull()
            }
            if (richLyrics != null && isUsableLyrics(richLyrics.lineLyrics)) {
                return OptionalQqPronunciation.enrich(completeQqLyrics(Result(
                    lyrics = richLyrics.lineLyrics,
                    translatedLyrics = richLyrics.translatedLyrics,
                    wordLyrics = richLyrics.wordLyrics,
                    romanizedLyrics = richLyrics.romanizedLyrics,
                    romanizedWordLyrics = richLyrics.romanizedWordLyrics,
                    durationMs = song.optLong("interval", 0L) * 1000L,
                    cover = cover,
                    source = "QQ音乐",
                    recordId = songMid,
                    title = song.optString("songname"),
                    album = song.optString("albumname"),
                    artist = song.optJSONArray("singer").joinNames("name"),
                    score = score + 5
                )), { queryQqPronunciation(song.optLong("songid"), headers, song) }, onCandidate)
            }

            val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                "?songmid=${encode(songMid)}&format=json&nobase64=1&trans=1"
            val lyricRoot = parseJsonFlexible(getBytes(lyricUrl, headers))
            val lyrics = lyricRoot?.optString("lyric")?.let(::unescapeHtml).orEmpty()
            if (!isUsableLyrics(lyrics) || isTitleOnlyLyrics(lyrics, track)) return null
            return OptionalQqPronunciation.enrich(Result(
                lyrics = lyrics,
                translatedLyrics = unescapeHtml(lyricRoot?.optString("trans").orEmpty()),
                romanizedLyrics = runCatching {
                    decodeQqRomanizedTrack(lyricRoot?.optString("roma").orEmpty())
                }.getOrDefault(""),
                durationMs = song.optLong("interval", 0L) * 1000L,
                cover = cover,
                source = "QQ音乐",
                recordId = songMid,
                title = song.optString("songname"),
                album = song.optString("albumname"),
                artist = song.optJSONArray("singer").joinNames("name"),
                score = score + 5
            ), { queryQqPronunciation(song.optLong("songid"), headers, song) }, onCandidate)
        }

        planLoop@ for (plan in searchPlans(track, artist)) {
            val searchTrack = plan.track
            val (songs, _) = searchQqSongs(plan.query, searchResultLimit(searchTrack), headers)
            if (songs.length() == 0) continue
            val rejectedSongMids = mutableSetOf<String>()
            var best: Result? = null
            var firstSong: JSONObject? = null
            var extraTried = false
            while (rejectedSongMids.size < MAX_LYRIC_CANDIDATES_PER_QUERY) {
                val match = firstJsonMatch(
                    songs,
                    track,
                    searchTrack,
                    artist,
                    allowRankFallback = plan.includesArtist,
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationMs = { it.optLong("interval", 0L) * 1000L },
                    album = album,
                    candidateAlbum = { it.optString("albumname") },
                    isUsable = { item ->
                        val mid = item.optString("songmid")
                        mid !in rejectedSongMids && mid !in excludedRecords.get().orEmpty() &&
                            (!includeLyrics || (mid.isNotBlank() && mid != "0"))
                    }
                ) { item ->
                    val singers = item.optJSONArray("singer").joinNames("name")
                    Triple(item.optString("songname").ifBlank { item.optString("songorig") }, singers, item)
                } ?: run { if (best != null) return best; null } ?: continue@planLoop
                val song = match.value
                if (firstSong != null) {
                    if (extraTried || !sameRecording(
                        firstSong!!.optString("songname"), song.optString("songname"),
                        firstSong!!.optJSONArray("singer").joinNames("name"), song.optJSONArray("singer").joinNames("name"),
                        firstSong!!.optLong("interval", 0L) * 1000L, song.optLong("interval", 0L) * 1000L
                    )) return best
                    extraTried = true
                }
                val result = fetchQqResult(song, match.score)
                if (!includeLyrics && result != null) return result
                val songMid = song.optString("songmid")
                if (result == null) {
                    rejectedSongMids += songMid
                    continue
                }
                if (best == null || rank(result) > rank(best!!)) best = result
                if (firstSong != null || !needsEnrichment(result)) return best
                firstSong = song
                rejectedSongMids += songMid
                continue
            }
            if (best != null) return best
        }

        val cleanAlbum = coreAlbum(album)
        if (artist.isNotBlank() && cleanAlbum.isNotBlank() && expectedDurationMs > 0L) {
            val (songs, _) = searchQqSongs("$artist $cleanAlbum", 20, headers)
            if (songs.length() > 0) {
                val excluded = excludedRecords.get().orEmpty()
                val usable = (0 until songs.length()).mapNotNull { songs.optJSONObject(it) }.filter { item ->
                    val mid = item.optString("songmid")
                    val name = item.optString("songname").ifBlank { item.optString("songorig") }
                    mid !in excluded && (!includeLyrics || (mid.isNotBlank() && mid != "0")) &&
                        versionTags(name) == versionTags(track)
                }
                val uniqueDurMatch = usable.count { item ->
                    val name = item.optString("songname").ifBlank { item.optString("songorig") }
                    val singers = item.optJSONArray("singer").joinNames("name")
                    val candAlbum = item.optString("albumname")
                    val durationMs = item.optLong("interval", 0L) * 1000L
                    albumIdentityMatchScore(track, artist, album, name, singers, candAlbum,
                        expectedDurationMs, durationMs, uniqueDurationMatch = true) > 0
                } == 1
                val picked = usable.mapNotNull { item ->
                    val name = item.optString("songname").ifBlank { item.optString("songorig") }
                    val singers = item.optJSONArray("singer").joinNames("name")
                    val candAlbum = item.optString("albumname")
                    val durationMs = item.optLong("interval", 0L) * 1000L
                    val s = maxOf(
                        platformMatchScore(track, artist, name, singers, expectedDurationMs, durationMs),
                        albumIdentityMatchScore(track, artist, album, name, singers, candAlbum,
                            expectedDurationMs, durationMs, uniqueDurationMatch = uniqueDurMatch),
                    )
                    if (s >= MIN_ACCEPTABLE_SCORE) item to s else null
                }.maxByOrNull { it.second }
                if (picked != null) {
                    fetchQqResult(picked.first, picked.second)?.let { return it }
                }
            }
        }
        return null
    }

    private fun queryQqRichLyrics(
        songId: Long,
        headers: Map<String, String>,
        track: String,
        song: JSONObject? = null,
    ): QqRichLyrics? {
        val musicu = runCatching { queryQqMusicuRichLyrics(songId, headers, track, song) }
            .onFailure { error ->
                Log.w(
                    LOG_TAG,
                    "QQ musicu QRC failed for $songId: ${error.javaClass.simpleName}: " +
                        error.message.orEmpty().take(80),
                )
            }
            .getOrNull()
        if (musicu != null && musicu.wordLyrics.isNotBlank()) {
            return musicu
        }
        val legacy = runCatching { queryQqLegacyDownloadRichLyrics(songId, headers, track) }.getOrNull()
        return when {
            musicu == null -> legacy
            legacy == null -> musicu
            legacy.wordLyrics.isNotBlank() -> legacy.copy(
                translatedLyrics = legacy.translatedLyrics.ifBlank { musicu.translatedLyrics },
                romanizedLyrics = legacy.romanizedLyrics.ifBlank { musicu.romanizedLyrics },
                romanizedWordLyrics = legacy.romanizedWordLyrics.ifBlank { musicu.romanizedWordLyrics },
            )
            else -> musicu.copy(
                translatedLyrics = musicu.translatedLyrics.ifBlank { legacy.translatedLyrics },
                romanizedLyrics = musicu.romanizedLyrics.ifBlank { legacy.romanizedLyrics },
                romanizedWordLyrics = musicu.romanizedWordLyrics.ifBlank { legacy.romanizedWordLyrics },
            )
        }
    }

    private fun queryQqMusicuRichLyrics(
        songId: Long,
        headers: Map<String, String>,
        track: String,
        song: JSONObject? = null,
    ): QqRichLyrics? {
        fun b64(text: String): String = java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val songName = song?.optString("songname").orEmpty().ifBlank { track }
        val singerName = song?.optJSONArray("singer")?.joinNames("name").orEmpty()
        val albumName = song?.optString("albumname").orEmpty()
        val interval = song?.optLong("interval", 0L) ?: 0L
        val request = JSONObject()
            .put("comm", JSONObject().put("ct", 19).put("cv", 2111))
            .put(
                "request",
                JSONObject()
                    .put("module", "music.musichallSong.PlayLyricInfo")
                    .put("method", "GetPlayLyricInfo")
                    .put(
                        "param",
                        JSONObject()
                            .put("songID", songId)
                            .put("songName", b64(songName))
                            .put("singerName", b64(singerName))
                            .put("albumName", b64(albumName))
                            .put("interval", interval)
                            .put("crypt", 1)
                            .put("ct", 19)
                            .put("cv", 2111)
                            .put("type", 0)
                            .put("qrc", 1)
                            .put("qrc_t", 0)
                            .put("lrc_t", 0)
                            .put("trans", 1)
                            .put("trans_t", 0)
                            .put("roma", 1)
                            .put("roma_t", 0),
                    ),
            )
        val body = postText(
            "https://u.y.qq.com/cgi-bin/musicu.fcg",
            headers + ("Referer" to "https://y.qq.com/") + ("User-Agent" to "QQMusic/2111"),
            request.toString().toByteArray(Charsets.UTF_8),
            "application/json; charset=UTF-8",
        )
        return parseQqMusicuRichLyrics(body, track)
    }

    internal fun parseQqMusicuRichLyrics(responseBody: String, track: String): QqRichLyrics? {
        val root = runCatching { JSONObject(responseBody) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val req = root.optJSONObject("request") ?: root.optJSONObject("req") ?: return null
        if (req.optInt("code", -1) != 0) return null
        val data = req.optJSONObject("data") ?: return null
        val rawLyric = data.optString("lyric")
        if (rawLyric.isBlank()) return null
        val original = extractQqLyricContent(decodeQqTrack(rawLyric))
        val lineLyrics = qrcToLineLrc(original)
        if (!isUsableLyrics(lineLyrics) || isTitleOnlyLyrics(lineLyrics, track)) return null

        val translatedPayload = data.optString("trans")
            .takeIf { it.isNotBlank() }
            ?.let(::decodeQqTrack)
            ?.let(::extractQqLyricContent)
            .orEmpty()
        val translated = cleanQqTranslation(qrcToLineLrc(translatedPayload))

        val romaPayload = data.optString("roma")
            .takeIf { it.isNotBlank() }
            ?.let(::decodeQqTrack)
            ?.let(::extractQqLyricContent)
            .orEmpty()
        val romanized = qrcToLineLrc(romaPayload)
        val romanizedWord = qrcToCanonicalWordLyrics(romaPayload)
        val hasWordTiming = QRC_WORD_LINE_REGEX.containsMatchIn(original) &&
            QRC_WORD_MARKER_REGEX.containsMatchIn(original)

        return QqRichLyrics(
            lineLyrics = lineLyrics,
            translatedLyrics = translated,
            wordLyrics = if (hasWordTiming) qrcToCanonicalWordLyrics(original) else "",
            romanizedLyrics = romanized,
            romanizedWordLyrics = romanizedWord,
        )
    }

    private fun queryQqLegacyDownloadRichLyrics(songId: Long, headers: Map<String, String>, track: String): QqRichLyrics? {
        val response = postFormText(
            "https://c.y.qq.com/qqmusic/fcgi-bin/lyric_download.fcg",
            headers + ("Referer" to "https://c.y.qq.com/"),
            mapOf(
                "version" to "15",
                "miniversion" to "82",
                "lrctype" to "4",
                "roma" to "1",
                "musicid" to songId.toString()
            )
        )
        if (!QQ_LEGACY_RESULT_OK_REGEX.containsMatchIn(response)) return null

        val encryptedOriginal = extractQqTrack(response, "content")
        if (encryptedOriginal.isBlank()) return null
        val originalPayload = decodeQqTrack(encryptedOriginal)
        val original = extractQqLyricContent(originalPayload)
        val lineLyrics = qrcToLineLrc(original)
        if (!isUsableLyrics(lineLyrics) || isTitleOnlyLyrics(lineLyrics, track)) return null

        val translatedPayload = extractQqTrack(response, "contentts")
            .takeIf { it.isNotBlank() }
            ?.let(::decodeQqTrack)
            ?.let(::extractQqLyricContent)
            .orEmpty()
        val translated = cleanQqTranslation(qrcToLineLrc(translatedPayload))
        val romanized = qqRomanizedLyrics(response)
        val hasWordTiming = QRC_WORD_LINE_REGEX.containsMatchIn(original) &&
            QRC_WORD_MARKER_REGEX.containsMatchIn(original)

        return QqRichLyrics(
            lineLyrics = lineLyrics,
            translatedLyrics = translated,
            wordLyrics = if (hasWordTiming) qrcToCanonicalWordLyrics(original) else "",
            romanizedLyrics = romanized,
            romanizedWordLyrics = qqRomanizedWordLyrics(response),
        )
    }

    fun probeLyricsSources(): SourceProbeReport {
        val probeTrack = "Lemon"
        val probeArtist = "米津玄师"
        val qqHeaders = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://y.qq.com/",
            "User-Agent" to USER_AGENT,
        )
        val neHeaders = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://music.163.com/",
            "User-Agent" to USER_AGENT,
        )
        val query = "$probeTrack $probeArtist"

        var qqSong: JSONObject? = null
        val qqSearchItem = runProbe("QQ音乐 · 搜索接口", "QQ音乐") {
            val (list, channel) = searchQqSongs(query, 3, qqHeaders, throwOnFailure = true)
            val hit = list.optJSONObject(0)
            qqSong = hit
            val id = hit?.optLong("songid", 0L) ?: 0L
            if (hit != null && id > 0L) {
                val suffix = if (channel == "smartbox") " · 备源" else ""
                SourceProbeStatus.OK to "匹配：${hit.optString("songname")} (ID $id)$suffix"
            } else {
                SourceProbeStatus.FAILED to "搜索无结果"
            }
        }

        val neCandidateIds = mutableListOf<Long>()
        val neSearchItem = runProbe("网易云音乐 · 搜索接口", "网易云音乐") {
            val root = searchNetEase(query, type = 1, limit = 5)
            val songs = netEaseSongs(root)
            for (i in 0 until songs.length()) {
                val entry = songs.optJSONObject(i) ?: continue
                val sid = entry.optLong("id", 0L)
                val sname = entry.optString("name")
                if (sid > 0L && normalize(probeTrack) in normalize(sname)) {
                    neCandidateIds += sid
                }
            }
            val hit = songs.optJSONObject(0)
            val primaryId = hit?.optLong("id", 0L) ?: 0L
            if (hit != null && primaryId > 0L) {
                if (primaryId !in neCandidateIds) neCandidateIds.add(0, primaryId)
                SourceProbeStatus.OK to "匹配：${hit.optString("name")} (ID $primaryId)"
            } else {
                SourceProbeStatus.FAILED to "搜索无结果"
            }
        }

        val targetQqSong = qqSong
        val targetQqId = targetQqSong?.optLong("songid", 0L)?.takeIf { it > 0L } ?: 213086592L
        val probeNeIds = buildList {
            neCandidateIds.forEach { if (it > 0L && it !in this) add(it) }
            if (536622304L !in this) add(536622304L)
            if (1466598056L !in this) add(1466598056L)
        }.take(4)

        val probePool = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "lyrics-source-probe").apply { isDaemon = true }
        }
        return try {
            val musicuFuture = probePool.submit(Callable {
                runProbe("QQ音乐 · 逐字主源 (musicu)", "QQ音乐") {
                    val rich = queryQqMusicuRichLyrics(targetQqId, qqHeaders, probeTrack, targetQqSong)
                    when {
                        rich == null -> SourceProbeStatus.FAILED to "未返回可解码歌词"
                        rich.wordLyrics.isNotBlank() -> SourceProbeStatus.OK to buildQqProbeSummary(rich)
                        else -> SourceProbeStatus.DEGRADED to "仅逐行歌词（缺少逐字时间轴）"
                    }
                }
            })
            val legacyFuture = probePool.submit(Callable {
                runProbe("QQ音乐 · 逐字备源 (lyric_download)", "QQ音乐") {
                    val rich = queryQqLegacyDownloadRichLyrics(targetQqId, qqHeaders, probeTrack)
                    when {
                        rich == null -> SourceProbeStatus.FAILED to "未返回可解码歌词"
                        rich.wordLyrics.isNotBlank() -> SourceProbeStatus.OK to buildQqProbeSummary(rich)
                        else -> SourceProbeStatus.DEGRADED to "仅逐行歌词（缺少逐字时间轴）"
                    }
                }
            })
            val netEaseFuture = probePool.submit(Callable {
                runProbe("网易云音乐 · 歌词接口 (LRC / YRC)", "网易云音乐") {
                    var bestLineCandidate: Triple<Long, String, String>? = null
                    for (candidateId in probeNeIds) {
                        val root = runCatching { fetchNetEaseLyricJson(candidateId, neHeaders) }.getOrNull() ?: continue
                        val word = netEaseWordLyrics(root)
                        val line = netEaseLineLyrics(root, word)
                        val trans = netEaseTranslatedLyrics(root)
                        val roma = netEaseRomanizedLyrics(root)
                        if (isUsableLyrics(word)) {
                            val parts = buildList {
                                add("YRC逐字")
                                if (trans.isNotBlank()) add("译文")
                                if (roma.isNotBlank()) add("罗马音")
                            }
                            return@runProbe SourceProbeStatus.OK to "可用：${parts.joinToString(" / ")} (ID $candidateId)"
                        }
                        if (bestLineCandidate == null && isUsableLyrics(line)) {
                            bestLineCandidate = Triple(candidateId, trans, roma)
                        }
                    }
                    if (bestLineCandidate != null) {
                        SourceProbeStatus.DEGRADED to "LRC逐行可用（当前样本无YRC逐字，ID ${bestLineCandidate.first}）"
                    } else {
                        SourceProbeStatus.FAILED to "未返回可用歌词"
                    }
                }
            })
            val kugouFuture = probePool.submit(Callable {
                runProbe("酷狗音乐 · 逐字接口 (KRC)", "酷狗音乐") {
                    val hit = queryKugou(probeTrack, probeArtist, 255_000L)
                    when {
                        hit == null -> SourceProbeStatus.FAILED to "未返回可用歌词"
                        hit.wordLyrics.isNotBlank() -> {
                            val parts = buildList {
                                add("KRC逐字")
                                if (hit.translatedLyrics.isNotBlank()) add("译文")
                                if (hit.romanizedLyrics.isNotBlank()) add("罗马音")
                            }
                            SourceProbeStatus.OK to "可用：${parts.joinToString(" / ")}"
                        }
                        else -> SourceProbeStatus.DEGRADED to "LRC逐行可用（缺少KRC逐字）"
                    }
                }
            })
            val items = listOf(
                qqSearchItem,
                musicuFuture.get(8L, TimeUnit.SECONDS),
                legacyFuture.get(8L, TimeUnit.SECONDS),
                neSearchItem,
                netEaseFuture.get(8L, TimeUnit.SECONDS),
                kugouFuture.get(8L, TimeUnit.SECONDS),
            )
            SourceProbeReport(
                probeTrack = "$probeTrack - $probeArtist",
                items = items,
                checkedAtMs = System.currentTimeMillis(),
            )
        } finally {
            probePool.shutdownNow()
        }
    }

    private fun buildQqProbeSummary(rich: QqRichLyrics): String {
        val parts = buildList {
            if (rich.wordLyrics.isNotBlank()) add("QRC逐字") else add("LRC逐行")
            if (rich.translatedLyrics.isNotBlank()) add("译文")
            if (rich.romanizedLyrics.isNotBlank()) add("罗马音")
        }
        return "可用：${parts.joinToString(" / ")}"
    }

    private fun runProbe(
        name: String,
        provider: String,
        block: () -> Pair<SourceProbeStatus, String>,
    ): SourceProbeItem {
        val startNs = System.nanoTime()
        return try {
            val (status, detail) = block()
            val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val adjusted = if (status == SourceProbeStatus.OK && ms >= 2_500L) {
                SourceProbeStatus.DEGRADED to "$detail（响应较慢）"
            } else {
                status to detail
            }
            SourceProbeItem(name, provider, adjusted.first, ms, adjusted.second)
        } catch (error: Throwable) {
            val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val msg = error.message?.take(60)?.ifBlank { null } ?: error.javaClass.simpleName
            SourceProbeItem(name, provider, SourceProbeStatus.FAILED, ms, "请求失败：$msg")
        }
    }

    internal fun completeQqLyrics(result: Result): Result = QqLyricsCompleteness.repair(result) {
        val url="https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
            "?songmid=${encode(result.recordId)}&format=json&nobase64=1&trans=1"
        val response=parseJsonFlexible(getBytes(url, mapOf("Referer" to "https://y.qq.com/", "User-Agent" to USER_AGENT)))
        response?.optString("lyric")?.let(::unescapeHtml).orEmpty()
    }

    internal fun qqRomanizedLyrics(response: String): String = runCatching {
        decodeQqRomanizedTrack(extractQqTrack(response, "contentroma"))
    }.getOrDefault("")

    internal fun qqRomanizedWordLyrics(response: String): String = runCatching {
        extractQqTrack(response, "contentroma").takeIf(String::isNotBlank)
            ?.let(::decodeQqTrack)?.let(::extractQqLyricContent)
            ?.let(::qrcToCanonicalWordLyrics).orEmpty()
    }.getOrDefault("")

    internal fun decodeQqRomanizedTrack(payload: String): String =
        payload.takeIf(String::isNotBlank)?.let(::decodeQqTrack)
            ?.let(::extractQqLyricContent)?.let(::qrcToLineLrc).orEmpty()

    private fun queryQqPronunciation(songId: Long, headers: Map<String, String>, song: JSONObject): String {
        fun b64(text: String): String = java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val request = JSONObject().put("comm", JSONObject().put("ct", 19).put("cv", 2111))
            .put("request", JSONObject().put("module", "music.musichallSong.PlayLyricInfo")
                .put("method", "GetPlayLyricInfo").put("param", JSONObject()
                    .put("songID", songId).put("songName", b64(song.optString("songname")))
                    .put("singerName", b64(song.optJSONArray("singer").joinNames("name")))
                    .put("albumName", b64(song.optString("albumname")))
                    .put("interval", song.optLong("interval")).put("crypt", 1)
                    .put("ct", 19).put("cv", 2111).put("type", 0)
                    .put("qrc", 0).put("qrc_t", 0).put("lrc_t", 0)
                    .put("trans", 0).put("trans_t", 0).put("roma", 1).put("roma_t", 0)))
        val response = JSONObject(postText("https://u.y.qq.com/cgi-bin/musicu.fcg", headers,
            request.toString().toByteArray(Charsets.UTF_8), "application/json; charset=UTF-8"))
        val result = response.optJSONObject("request") ?: return ""
        if (response.optInt("code", -1) != 0 || result.optInt("code", -1) != 0) return ""
        return decodeQqRomanizedTrack(result.optJSONObject("data")?.optString("roma").orEmpty())
    }

    private fun extractQqTrack(response: String, tag: String): String {
        val safeTag = Regex.escape(tag)
        return Regex(
            "<$safeTag(?:\\s[^>]*)?><!\\[CDATA\\[(.*?)]]></$safeTag>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).find(response)?.groupValues?.getOrNull(1).orEmpty().trim()
    }

    private fun decodeQqTrack(payload: String): String {
        val normalized = payload.trim()
        return if (normalized.length >= 16 && normalized.length % 2 == 0 &&
            normalized.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        ) {
            QqQrcDecoder.decode(normalized)
        } else {
            normalized
        }
    }

    private fun extractQqLyricContent(payload: String): String {
        val content = QQ_LYRIC_CONTENT_REGEX.find(payload)?.groupValues?.getOrNull(1) ?: payload
        return unescapeHtml(content).replace("&#10;", "\n").replace("&#13;", "")
    }

    // QQ places each timestamp after its text; the renderer expects it before.
    private fun qrcToCanonicalWordLyrics(payload: String): String {
        val linePattern = QRC_LINE_REGEX
        val markerPattern = QRC_CAPTURE_MARKER_REGEX
        return payload.replace("\r", "").lineSequence().mapNotNull { raw ->
            val line = linePattern.matchEntire(raw.trim()) ?: return@mapNotNull null
            val body = line.groupValues[3]
            val markers = markerPattern.findAll(body).toList()
            if (markers.isEmpty()) return@mapNotNull null
            var cursor = 0
            val converted = buildString {
                for (marker in markers) {
                    val text = body.substring(cursor, marker.range.first)
                    append("(${marker.groupValues[1]},${marker.groupValues[2]})")
                    append(text)
                    cursor = marker.range.last + 1
                }
                append(body.substring(cursor))
            }
            "[${line.groupValues[1]},${line.groupValues[2]}]$converted"
        }.joinToString("\n")
    }

    private fun qrcToLineLrc(payload: String): String {
        if (payload.isBlank()) return ""
        val qrcLine = QRC_LINE_REGEX
        val wordMarker = QRC_WORD_MARKER_REGEX
        return payload.replace("\r", "").lineSequence().mapNotNull { raw ->
            val line = raw.trim()
            val match = qrcLine.matchEntire(line)
            if (match == null) {
                line.takeIf { LRC_LINE_START_REGEX.containsMatchIn(it) }
            } else {
                val start = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val text = match.groupValues[3].replace(wordMarker, "").trim()
                if (text.isBlank()) null else "${formatLrcTime(start)}$text"
            }
        }.joinToString("\n")
    }

    private fun formatLrcTime(milliseconds: Long): String {
        val safe = milliseconds.coerceAtLeast(0L)
        val minutes = safe / 60_000L
        val seconds = (safe / 1_000L) % 60L
        val millis = safe % 1_000L
        return "[%02d:%02d.%03d]".format(Locale.US, minutes, seconds, millis)
    }

    private fun cleanQqTranslation(lyrics: String): String = lyrics.lineSequence()
        .filterNot { line ->
            val text = line.replace(LRC_PREFIX_TAGS_REGEX, "").trim()
            text == "//" || text.contains("QQ音乐享有本翻译作品的著作权") ||
                text.contains("TME享有本翻译作品的著作权")
        }
        .joinToString("\n")

    private fun md5Hex(input: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    internal fun fetchNetEaseLyricEapi(songId: Long): JSONObject? = runCatching {
        val urlPath = "/api/song/lyric/v1"
        val payload = JSONObject()
            .put("id", songId)
            .put("cp", false)
            .put("tv", 0)
            .put("lv", 0)
            .put("rv", 0)
            .put("kv", 0)
            .put("yv", 0)
            .put("ytv", 0)
            .put("yrv", 0)
            .put("os", "pc")
            .put("header", "{}")
            .toString()
        val digest = md5Hex("nobody${urlPath}use${payload}md5forencrypt")
        val plain = "${urlPath}-36cd479b6b5-${payload}-36cd479b6b5-${digest}"
        val keySpec = javax.crypto.spec.SecretKeySpec(NETEASE_EAPI_KEY, "AES")
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec)
        val hex = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
        val body = "params=$hex".toByteArray(Charsets.UTF_8)
        val raw = postBytes(
            url = "https://interface3.music.163.com/eapi/song/lyric/v1",
            headers = mapOf(
                "Accept" to "application/json",
                "Referer" to "https://music.163.com/",
                "User-Agent" to "NeteaseMusic/9.1.65",
            ),
            body = body,
            contentType = "application/x-www-form-urlencoded",
        )
        if (raw.isEmpty()) return@runCatching null
        val jsonText = if (raw[0] == '{'.code.toByte()) {
            String(raw, Charsets.UTF_8)
        } else {
            val dec = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
            dec.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec)
            String(dec.doFinal(raw), Charsets.UTF_8)
        }
        JSONObject(jsonText).takeIf { it.optInt("code", 200) == 200 }
    }.getOrNull()

    private fun fetchNetEaseLyricJson(songId: Long, headers: Map<String, String>): JSONObject? {
        fun merge(target: JSONObject?, extra: JSONObject?): JSONObject? {
            if (extra == null) return target
            if (target == null) return extra
            for (field in listOf("yrc", "ytlrc", "yromalrc", "klyric", "lrc", "tlyric", "romalrc")) {
                val extraObj = extra.optJSONObject(field)
                if (extraObj != null && extraObj.optString("lyric").isNotBlank() &&
                    target.optJSONObject(field)?.optString("lyric").isNullOrBlank()
                ) {
                    target.put(field, extraObj)
                }
            }
            return target
        }

        val primaryUrl = "https://music.163.com/api/song/lyric?os=pc&id=$songId" +
            "&lv=-1&kv=-1&tv=-1&yv=-1&rv=-1"
        val primary = runCatching { JSONObject(getText(primaryUrl, headers)) }.getOrNull()
        val hasPrimaryYrc = primary?.optJSONObject("yrc")?.optString("lyric").orEmpty().isNotBlank()
        if (hasPrimaryYrc) return primary

        val v1Url = "https://interface3.music.163.com/api/song/lyric/v1?id=$songId" +
            "&cp=false&tv=0&lv=0&rv=0&kv=0&yv=0&ytv=0&yrv=0"
        val v1 = runCatching { JSONObject(getText(v1Url, headers)) }.getOrNull()
        var merged = merge(primary, v1)
        if (merged?.optJSONObject("yrc")?.optString("lyric").isNullOrBlank()) {
            val eapi = fetchNetEaseLyricEapi(songId)
            merged = merge(merged, eapi)
        }
        return merged
    }

    internal fun netEaseWordLyrics(root: JSONObject): String =
        root.optJSONObject("yrc")?.optString("lyric").orEmpty()
            .ifBlank { root.optJSONObject("klyric")?.optString("lyric").orEmpty() }

    internal fun netEaseTranslatedLyrics(root: JSONObject): String {
        val hasYrc = root.optJSONObject("yrc")?.optString("lyric").orEmpty().isNotBlank()
        val ytlrc = root.optJSONObject("ytlrc")?.optString("lyric").orEmpty()
        val tlyric = root.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        return if (hasYrc) ytlrc.ifBlank { tlyric } else tlyric.ifBlank { ytlrc }
    }

    internal fun netEaseLineLyrics(root: JSONObject, wordLyrics: String = netEaseWordLyrics(root)): String {
        val rawLrc = root.optJSONObject("lrc")?.optString("lyric").orEmpty()
        val looksLikeJsonCreditsOnly = rawLrc.trimStart().startsWith("{") && !LRC_CONTAINS_TIME_REGEX.containsMatchIn(rawLrc)
        if (!looksLikeJsonCreditsOnly && isUsableLyrics(rawLrc)) return rawLrc
        return qrcToLineLrc(wordLyrics).takeIf(::isUsableLyrics) ?: rawLrc
    }

    private fun queryNetEase(
        track: String,
        artist: String,
        includeLyrics: Boolean,
        expectedDurationMs: Long = 0L,
        onCandidate: (Result) -> Unit = {},
        album: String = "",
    ): Result? {
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://music.163.com/",
            "User-Agent" to USER_AGENT
        )
        fun fetchNeResult(song: JSONObject, score: Int): Result? {
            val albumObj = song.optJSONObject("album") ?: song.optJSONObject("al")
            var cover = albumObj?.optString("picUrl").orEmpty()
            val songId = song.optLong("id", 0L)
            if (cover.isBlank()) {
                val detailUrl = "https://music.163.com/api/song/detail/?id=$songId&ids=[$songId]"
                val detail = runCatching { JSONObject(getText(detailUrl, headers)) }.getOrNull()
                val detailSong = detail?.optJSONArray("songs")?.optJSONObject(0)
                cover = (detailSong?.optJSONObject("album") ?: detailSong?.optJSONObject("al"))
                    ?.optString("picUrl").orEmpty()
            }
            if (!includeLyrics) return Result(cover = cover, source = "网易云音乐", score = score)

            val lyricRoot = fetchNetEaseLyricJson(songId, headers) ?: return null
            val wordLyrics = netEaseWordLyrics(lyricRoot)
            val lyrics = netEaseLineLyrics(lyricRoot, wordLyrics)
            if (!isUsableLyrics(lyrics)) return null
            return Result(
                lyrics = lyrics,
                translatedLyrics = netEaseTranslatedLyrics(lyricRoot),
                romanizedLyrics = netEaseRomanizedLyrics(lyricRoot),
                romanizedWordLyrics = netEaseRomanizedWordLyrics(lyricRoot),
                wordLyrics = wordLyrics,
                durationMs = song.optLong("duration", song.optLong("dt", 0L)),
                cover = cover,
                source = "网易云音乐",
                recordId = songId.toString(),
                title = song.optString("name"),
                album = albumObj?.optString("name").orEmpty(),
                artist = (song.optJSONArray("artists") ?: song.optJSONArray("ar")).joinNames("name"),
                score = score + 5
            )
        }

        planLoop@ for (plan in searchPlans(track, artist)) {
            val searchTrack = plan.track
            val root = searchNetEase(plan.query, type = 1, limit = searchResultLimit(searchTrack))
            val songs = netEaseSongs(root)
            val rejectedSongIds = mutableSetOf<Long>()
            var best: Result? = null
            var firstSong: JSONObject? = null
            var extraAttempts = 0
            while (rejectedSongIds.size < MAX_NETEASE_CANDIDATES_PER_QUERY) {
                val match = firstJsonMatch(
                    songs,
                    track,
                    searchTrack,
                    artist,
                    allowRankFallback = plan.includesArtist,
                    expectedDurationMs = expectedDurationMs,
                    candidateDurationMs = { it.optLong("duration", it.optLong("dt", 0L)) },
                    album = album,
                    candidateAlbum = { (it.optJSONObject("album") ?: it.optJSONObject("al"))?.optString("name").orEmpty() },
                    isUsable = { item ->
                        val id = item.optLong("id", 0L)
                        id > 0L && id !in rejectedSongIds && id.toString() !in excludedRecords.get().orEmpty()
                    }
                ) { item ->
                    val artists = (item.optJSONArray("artists") ?: item.optJSONArray("ar")).joinNames("name")
                    Triple(item.optString("name"), artists, item)
                } ?: run { if (best != null) return best; null } ?: continue@planLoop
                val song = match.value
                if (firstSong != null) {
                    if (extraAttempts >= 5 || !sameRecording(
                        firstSong!!.optString("name"), song.optString("name"),
                        firstSong!!.optJSONArray("artists").joinNames("name"), song.optJSONArray("artists").joinNames("name"),
                        firstSong!!.optLong("duration", 0L), song.optLong("duration", 0L),
                        toleranceMs = 8_000L,
                    )) return best
                    extraAttempts++
                }
                val songId = song.optLong("id", 0L)
                val result = fetchNeResult(song, match.score)
                if (result == null) {
                    rejectedSongIds += songId
                    continue
                }
                if (!includeLyrics) return result
                onCandidate(result)
                if (best == null || rank(result) > rank(best!!)) best = result
                val missingWordTiming = result.score >= IDENTITY_STRONG_SCORE &&
                    coverage(result.lyrics, result.wordLyrics) < 80
                if (!needsEnrichment(result) && !missingWordTiming) return best
                if (firstSong == null) firstSong = song
                rejectedSongIds += songId
                continue
            }
            if (best != null) return best
        }

        val cleanAlbum = coreAlbum(album)
        if (artist.isNotBlank() && cleanAlbum.isNotBlank() && expectedDurationMs > 0L) {
            val root = runCatching { searchNetEase("$artist $cleanAlbum", type = 1, limit = 20) }.getOrNull()
            val songs = root?.let(::netEaseSongs) ?: JSONArray()
            if (songs.length() > 0) {
                val excluded = excludedRecords.get().orEmpty()
                val usable = (0 until songs.length()).mapNotNull { songs.optJSONObject(it) }.filter { item ->
                    val id = item.optLong("id", 0L)
                    val name = item.optString("name")
                    id > 0L && id.toString() !in excluded && versionTags(name) == versionTags(track)
                }
                val uniqueDurMatch = usable.count { item ->
                    val name = item.optString("name")
                    val artists = (item.optJSONArray("artists") ?: item.optJSONArray("ar")).joinNames("name")
                    val candAlbum = (item.optJSONObject("album") ?: item.optJSONObject("al"))?.optString("name").orEmpty()
                    val durationMs = item.optLong("duration", item.optLong("dt", 0L))
                    albumIdentityMatchScore(track, artist, album, name, artists, candAlbum,
                        expectedDurationMs, durationMs, uniqueDurationMatch = true) > 0
                } == 1
                val picked = usable.mapNotNull { item ->
                    val name = item.optString("name")
                    val artists = (item.optJSONArray("artists") ?: item.optJSONArray("ar")).joinNames("name")
                    val candAlbum = (item.optJSONObject("album") ?: item.optJSONObject("al"))?.optString("name").orEmpty()
                    val durationMs = item.optLong("duration", item.optLong("dt", 0L))
                    val s = maxOf(
                        platformMatchScore(track, artist, name, artists, expectedDurationMs, durationMs),
                        albumIdentityMatchScore(track, artist, album, name, artists, candAlbum,
                            expectedDurationMs, durationMs, uniqueDurationMatch = uniqueDurMatch),
                    )
                    if (s >= MIN_ACCEPTABLE_SCORE) item to s else null
                }.maxByOrNull { it.second }
                if (picked != null) {
                    fetchNeResult(picked.first, picked.second)?.let {
                        onCandidate(it)
                        return it
                    }
                }
            }
        }
        return null
    }

    private fun searchNetEase(query: String, type: Int, limit: Int): JSONObject {
        // The old /api/search/get/web now returns an encrypted result string.
        // Public cloudsearch accepts an ordinary form without login or cookies.
        val url = "https://music.163.com/api/cloudsearch/pc"
        val root = JSONObject(postFormText(url, mapOf(
            "Accept" to "application/json",
            "Referer" to "https://music.163.com/",
            "User-Agent" to USER_AGENT
        ), mapOf("s" to query, "type" to type.toString(), "limit" to limit.toString(), "offset" to "0")))
        checkStatus(url, root.optInt("code", 0))
        return root
    }

    internal fun netEaseSongs(root: JSONObject): JSONArray {
        val result = root.opt("result")
        require(result == null || result == JSONObject.NULL || result is JSONObject) {
            "Unsupported NetEase search result format"
        }
        val songs = (result as? JSONObject)?.optJSONArray("songs") ?: return JSONArray()
        return JSONArray().apply {
            for (i in 0 until songs.length()) {
                val song = songs.optJSONObject(i) ?: continue
                // Normalize cloudsearch's ar/al/dt for all downstream paths,
                // including recording comparisons and persisted artist metadata.
                put(JSONObject(song.toString()).apply {
                    if (optJSONArray("artists") == null) put("artists", song.optJSONArray("ar") ?: JSONArray())
                    if (optJSONObject("album") == null) song.optJSONObject("al")?.let { put("album", it) }
                    if (!has("duration")) put("duration", song.optLong("dt", 0L))
                })
            }
        }
    }

    internal fun netEaseRomanizedLyrics(root: JSONObject): String =
        (if (root.optJSONObject("yrc")?.optString("lyric").orEmpty().isNotBlank())
            sequenceOf("yromalrc", "romalrc", "rromalrc") else sequenceOf("romalrc", "yromalrc", "rromalrc"))
            .map { root.optJSONObject(it)?.optString("lyric").orEmpty() }
            .firstOrNull(String::isNotBlank)?.let(::qrcToLineLrc).orEmpty()

    internal fun netEaseRomanizedWordLyrics(root: JSONObject): String =
        sequenceOf("yromalrc", "rromalrc", "romalrc")
            .map { root.optJSONObject(it)?.optString("lyric").orEmpty() }
            .firstOrNull { YRC_WORD_LINE_REGEX.containsMatchIn(it) }
            .orEmpty()

    private fun firstJsonMatch(
        array: JSONArray,
        track: String,
        searchTrack: String,
        artist: String,
        allowRankFallback: Boolean = true,
        expectedDurationMs: Long = 0L,
        candidateDurationMs: (JSONObject) -> Long = { 0L },
        album: String = "",
        candidateAlbum: (JSONObject) -> String = { "" },
        isUsable: (JSONObject) -> Boolean = { true },
        fields: (JSONObject) -> Triple<String, String, JSONObject>
    ): JsonMatch? {
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (!isUsable(item)) continue
            val (title, singer, value) = fields(item)
            if (versionTags(title) != versionTags(track)) continue
            val candDur = candidateDurationMs(item)
            val originalScore = platformMatchScore(
                track, artist, title, singer, expectedDurationMs, candDur
            )
            val variantScore = if (normalize(searchTrack) != normalize(track)) {
                platformMatchScore(
                    searchTrack, artist, title, singer, expectedDurationMs, candDur
                )
            } else {
                originalScore
            }
            val rankScore = if (allowRankFallback) rankedSearchFallbackScore(
                searchTrack,
                artist,
                title,
                singer,
                expectedDurationMs,
                candDur,
                index
            ) else 0
            val albumScore = if (album.isNotBlank()) {
                albumIdentityMatchScore(
                    track, artist, album,
                    title, singer, candidateAlbum(item),
                    expectedDurationMs, candDur,
                    uniqueDurationMatch = false,
                )
            } else 0
            val score = maxOf(
                originalScore,
                variantScore,
                rankScore,
                albumScore
            )
            if (score >= MIN_ACCEPTABLE_SCORE && score > bestScore) {
                best = value
                bestScore = score
            }
        }
        return best?.let { JsonMatch(it, bestScore) }
    }

    private fun searchTrackVariants(track: String): List<String> {
        val simplified = track
            .replace(PARENS_GROUP_REGEX, " ")
            .replace(BRACKETS_GROUP_REGEX, " ")
            .trim()
        return listOf(track.trim(), simplified)
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun searchPlans(track: String, artist: String): List<SearchPlan> {
        val variants = searchTrackVariants(track)
        return buildList {
            variants.forEach { variant ->
                add(SearchPlan(variant, "$variant $artist".trim(), includesArtist = artist.isNotBlank()))
            }
            if (artist.isNotBlank()) {
                variants.forEach { variant ->
                    add(SearchPlan(variant, variant, includesArtist = false))
                }
            }
        }.distinctBy { it.query }
    }

    /**
     * The iTunes catalogue is used only as an identity bridge after all lyric
     * providers fail. It is especially useful when a player exposes localized
     * English or Chinese metadata while lyric providers index Japanese names.
     * No preview audio or artwork is downloaded.
     */
    private fun resolveLocalizedIdentity(
        track: String,
        artist: String,
        album: String,
        expectedDurationMs: Long,
        appleMusicId: Long = 0L,
    ): ResolvedIdentity? {
        if (expectedDurationMs <= 0L) return null
        com.tcrrry.lyrics.engine.metadata.CatalogLyricNames.alternate(appleMusicId, track, artist, ::versionTags)
            ?.let { (name, singer) -> return ResolvedIdentity(name, singer, album) }
        val cacheKey = listOf(track, artist, album, (expectedDurationMs / 2_000L).toString())
            .joinToString("\u0000") { normalize(it) }
        identityCache[cacheKey]?.let { return it }

        val query = "$track $artist".trim()
        val url = "https://itunes.apple.com/search?term=${encode(query)}" +
            "&media=music&entity=song&limit=20&country=jp&lang=ja_jp"
        val root = JSONObject(
            getText(
                url,
                mapOf("Accept" to "application/json", "User-Agent" to USER_AGENT)
            )
        )
        val results = root.optJSONArray("results") ?: return null
        val ranked = buildList {
            for (index in 0 until results.length()) {
                val item = results.optJSONObject(index) ?: continue
                if (item.optString("kind") != "song") continue
                val candidateTrack = item.optString("trackName")
                val candidateArtist = item.optString("artistName")
                val candidateAlbum = item.optString("collectionName")
                val candidateDuration = item.optLong("trackTimeMillis", 0L)
                val durationDelta = kotlin.math.abs(expectedDurationMs - candidateDuration)
                if (candidateTrack.isBlank() || candidateArtist.isBlank() || durationDelta > 15_000L) continue

                val inputVersions = versionTags(track)
                val candidateVersions = versionTags(candidateTrack)
                if (candidateVersions.any { it !in inputVersions }) continue

                val durationPoints = when (durationDelta) {
                    in 0L..3_000L -> 40
                    in 3_001L..8_000L -> 32
                    else -> 20
                }
                val titlePoints = (textSimilarity(coreTitle(track), coreTitle(candidateTrack)) * 35).toInt()
                val artistPoints = (textSimilarity(artist, candidateArtist) * 20).toInt()
                val albumPoints = (textSimilarity(album, candidateAlbum) * 20).toInt()
                val rankPoints = (10 - index).coerceAtLeast(0)
                add(
                    Pair(
                        ResolvedIdentity(candidateTrack, candidateArtist, candidateAlbum),
                        durationPoints + titlePoints + artistPoints + albumPoints + rankPoints
                    )
                )
            }
        }.groupBy { "${normalize(it.first.track)}\u0000${normalize(it.first.artist)}" }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.second } }
            .sortedByDescending { it.second }

        val best = ranked.firstOrNull() ?: return null
        val secondScore = ranked.getOrNull(1)?.second ?: Int.MIN_VALUE
        if (best.second < IDENTITY_MIN_SCORE) return null
        if (secondScore != Int.MIN_VALUE && best.second < IDENTITY_STRONG_SCORE &&
            best.second - secondScore < IDENTITY_MIN_MARGIN
        ) return null
        if (identityCache.size >= 128) identityCache.keys.firstOrNull()?.let(identityCache::remove)
        identityCache[cacheKey] = best.first
        return best.first
    }

    internal fun coreAlbum(value: String): String = value
        .replace(PARENS_GROUP_REGEX, " ")
        .replace(BRACKETS_GROUP_REGEX, " ")
        .replace(ALBUM_SUFFIX_DASH_REGEX, "")
        .replace(ALBUM_SUFFIX_SPACE_REGEX, "")
        .trim()

    internal fun albumIdentityMatchScore(
        track: String,
        artist: String,
        album: String,
        candidateTrack: String,
        candidateArtist: String,
        candidateAlbum: String,
        expectedDurationMs: Long,
        candidateDurationMs: Long,
        uniqueDurationMatch: Boolean,
    ): Int {
        if (expectedDurationMs <= 0L || candidateDurationMs <= 0L) return 0
        val durationDelta = kotlin.math.abs(expectedDurationMs - candidateDurationMs)
        if (durationDelta > 4_000L) return 0
        val wantedAlbum = normalize(coreAlbum(album))
        val foundAlbum = normalize(coreAlbum(candidateAlbum))
        if (wantedAlbum.length < 2 || foundAlbum.length < 2) return 0
        val albumMatches = wantedAlbum == foundAlbum ||
            (minOf(wantedAlbum.length, foundAlbum.length) >= 3 && (wantedAlbum in foundAlbum || foundAlbum in wantedAlbum))
        if (!albumMatches) return 0
        val wantedArtist = normalize(artist)
        val foundArtist = normalize(candidateArtist)
        val wantedLatinArtist = normalize(latinizeIfAvailable(artist))
        val foundLatinArtist = normalize(latinizeIfAvailable(candidateArtist))
        val latinArtistContains = wantedLatinArtist.isNotBlank() && foundLatinArtist.isNotBlank() &&
            minOf(wantedLatinArtist.length, foundLatinArtist.length) >= 4 &&
            (wantedLatinArtist in foundLatinArtist || foundLatinArtist in wantedLatinArtist)
        val artistMatches = wantedArtist.isNotBlank() && foundArtist.isNotBlank() &&
            (wantedArtist == foundArtist || wantedArtist in foundArtist || foundArtist in wantedArtist ||
                artistTokensMatch(artist, candidateArtist) ||
                latinArtistContains || latinSimilarity(artist, candidateArtist) >= 0.58)
        if (!artistMatches) return 0
        val titleSim = maxOf(textSimilarity(coreTitle(track), coreTitle(candidateTrack)), latinSimilarity(track, candidateTrack))
        val durationBonus = durationScore(expectedDurationMs, candidateDurationMs)
        return when {
            titleSim >= 0.50 -> 88 + durationBonus
            uniqueDurationMatch && durationDelta <= 3_000L -> 84 + durationBonus
            else -> 0
        }
    }

    private fun coreTitle(value: String): String = value
        .replace(PARENS_GROUP_REGEX, " ")
        .replace(BRACKETS_GROUP_REGEX, " ")
        .replace(FEAT_SUFFIX_REGEX, " ")
        .trim()

    private fun textSimilarity(first: String, second: String): Double {
        val left = normalize(first)
        val right = normalize(second)
        if (left.isBlank() || right.isBlank()) return 0.0
        if (left == right) return 1.0
        if (left in right || right in left) {
            return minOf(left.length, right.length).toDouble() / maxOf(left.length, right.length)
        }
        return latinSimilarity(first, second).coerceAtLeast(
            1.0 - editDistance(left, right).toDouble() / maxOf(left.length, right.length).toDouble()
        )
    }

    private fun versionTags(value: String): Set<String> {
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return buildSet {
            if (VERSION_LIVE_REGEX.containsMatchIn(normalized)) add("live")
            if (VERSION_INST_REGEX.containsMatchIn(normalized)) add("instrumental")
            if (VERSION_REMIX_REGEX.containsMatchIn(normalized)) add("remix")
            if (VERSION_ACOUSTIC_REGEX.containsMatchIn(normalized)) add("acoustic")
            if (VERSION_KARAOKE_REGEX.containsMatchIn(normalized)) add("karaoke")
        }
    }

    private fun searchResultLimit(track: String): Int {
        val searchableLength = normalize(track).length
        return if (searchableLength <= 3) 30 else 12
    }

    /**
     * Provider rank is useful evidence only when duration is very close. It is
     * deliberately combined with either the queried title or the artist, so a
     * random first result can never pass on rank alone.
     */
    private fun rankedSearchFallbackScore(
        searchTrack: String,
        artist: String,
        candidateTrack: String,
        candidateArtist: String,
        expectedDurationMs: Long,
        candidateDurationMs: Long,
        resultIndex: Int
    ): Int {
        if (expectedDurationMs <= 0L || candidateDurationMs <= 0L) return 0
        val durationDelta = kotlin.math.abs(expectedDurationMs - candidateDurationMs)
        if (durationDelta > 8_000L) return 0

        val wantedTitle = titleIdentityKey(searchTrack)
        val foundTitle = titleIdentityKey(candidateTrack)
        val titleExact = wantedTitle.isNotBlank() && wantedTitle == foundTitle
        val wantedArtist = normalize(artist)
        val foundArtist = normalize(candidateArtist)
        val artistStrong = wantedArtist.isNotBlank() && foundArtist.isNotBlank() &&
            (wantedArtist == foundArtist || wantedArtist in foundArtist || foundArtist in wantedArtist ||
                artistTokensMatch(artist, candidateArtist) ||
                latinSimilarity(artist, candidateArtist) >= 0.58)
        val durationBonus = durationScore(expectedDurationMs, candidateDurationMs)
        val crossScriptArtist = wantedArtist.isNotBlank() && foundArtist.isNotBlank() &&
            (containsCjk(artist) != containsCjk(candidateArtist))

        // Handles provider-localized stage names and symbolic titles such as
        // "MIREI" -> "當山みれい" and "Haruki Hamano" -> "浜野はるき", while rejecting
        // unrelated same-script artists (e.g. "Haruki Hamano" vs "Cuco").
        if (titleExact && resultIndex <= 8 && (artistStrong || crossScriptArtist)) {
            return 82 + durationBonus - resultIndex.coerceAtMost(8)
        }
        // Handles localized titles such as "Till I Know What Love Is" -> "愛を知るまでは"
        // when the artist, version tags, close duration and top search rank agree.
        if (artistStrong && resultIndex <= 2 &&
            (containsCjk(searchTrack) != containsCjk(candidateTrack)) &&
            versionTags(searchTrack) == versionTags(candidateTrack) &&
            durationDelta <= 4_000L &&
            excludedRecords.get() == null) {
            return 84 + durationBonus - resultIndex
        }
        return 0
    }

    internal fun artistTokensMatch(first: String, second: String): Boolean {
        fun tokenize(raw: String): List<String> = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .split(ARTIST_TOKEN_SPLIT_REGEX)
            .map { it.replace(NON_ALNUM_REGEX, "") }
            .filter { it.length >= 2 }
            .distinct()
        fun matchesTokenSets(a: List<String>, b: List<String>): Boolean {
            if (a.size < 2 || b.size < 2) return false
            val setA = a.toSet()
            val setB = b.toSet()
            return setA == setB || setA.containsAll(setB) || setB.containsAll(setA)
        }
        if (matchesTokenSets(tokenize(first), tokenize(second))) return true
        val latinA = tokenize(latinizeIfAvailable(first))
        val latinB = tokenize(latinizeIfAvailable(second))
        return matchesTokenSets(latinA, latinB)
    }

    internal fun matchScoreForTest(track: String, artist: String, candidateTrack: String, candidateArtist: String): Int =
        matchScore(track, artist, candidateTrack, candidateArtist)

    internal fun rankedSearchFallbackScoreForTest(
        searchTrack: String,
        artist: String,
        candidateTrack: String,
        candidateArtist: String,
        expectedDurationMs: Long,
        candidateDurationMs: Long,
        resultIndex: Int,
    ): Int = rankedSearchFallbackScore(
        searchTrack, artist, candidateTrack, candidateArtist, expectedDurationMs, candidateDurationMs, resultIndex,
    )

    private fun matchScore(track: String, artist: String, candidateTrack: String, candidateArtist: String): Int {
        val wantedTrack = normalize(track)
        val foundTrack = normalize(candidateTrack)
        val wantedArtist = normalize(artist)
        val foundArtist = normalize(candidateArtist)
        if (wantedTrack.isBlank() || foundTrack.isBlank()) return 0
        val tokenArtistMatch = artistTokensMatch(artist, candidateArtist)
        if (
            wantedArtist.isNotBlank() &&
            foundArtist.isNotBlank() &&
            wantedArtist !in foundArtist &&
            foundArtist !in wantedArtist &&
            !tokenArtistMatch
        ) return 0

        val titleScore = when {
            wantedTrack == foundTrack -> 80
            wantedTrack.length >= 4 && (wantedTrack in foundTrack || foundTrack in wantedTrack) -> 62
            commonPrefixRatio(wantedTrack, foundTrack) >= 0.72 -> 50
            else -> 0
        }
        val artistScore = when {
            wantedArtist.isBlank() -> 12
            wantedArtist == foundArtist || tokenArtistMatch -> 20
            wantedArtist.length >= 2 && (wantedArtist in foundArtist || foundArtist in wantedArtist) -> 17
            else -> 0
        }
        return titleScore + artistScore
    }

    private fun platformMatchScore(
        track: String,
        artist: String,
        candidateTrack: String,
        candidateArtist: String,
        expectedDurationMs: Long = 0L,
        candidateDurationMs: Long = 0L
    ): Int {
        val strict = matchScore(track, artist, candidateTrack, candidateArtist)
        val durationBonus = durationScore(expectedDurationMs, candidateDurationMs)
        if (strict >= MIN_ACCEPTABLE_SCORE) return strict + durationBonus

        val wantedTitle = titleIdentityKey(track)
        val foundTitle = titleIdentityKey(candidateTrack)
        val titleExact = wantedTitle.isNotBlank() && wantedTitle == foundTitle
        val titleLatinSimilarity = latinSimilarity(track, candidateTrack)
        val artistLatinSimilarity = latinSimilarity(artist, candidateArtist)
        val wantedLatinArtist = normalize(latinizeIfAvailable(artist))
        val foundLatinArtist = normalize(latinizeIfAvailable(candidateArtist))
        val latinArtistContains = wantedLatinArtist.isNotBlank() && foundLatinArtist.isNotBlank() &&
            minOf(wantedLatinArtist.length, foundLatinArtist.length) >= 4 &&
            (wantedLatinArtist in foundLatinArtist || foundLatinArtist in wantedLatinArtist)
        val artistLatinMatched = artistLatinSimilarity >= 0.58 || latinArtistContains || artistTokensMatch(artist, candidateArtist)
        val durationReliable = expectedDurationMs > 0L && candidateDurationMs > 0L &&
            kotlin.math.abs(expectedDurationMs - candidateDurationMs) <= 12_000L

        if (!durationReliable) return strict
        if (titleExact && artistLatinMatched) return 88 + durationBonus
        if (titleLatinSimilarity >= 0.56 &&
            (normalize(artist) == normalize(candidateArtist) || artistLatinMatched)
        ) return 84 + durationBonus
        return strict
    }

    private fun containsCjk(value: String): Boolean =
        value.any { it in '\u3040'..'\u30FF' || it in '\u3400'..'\u9FFF' || it in '\uAC00'..'\uD7AF' }

    private fun durationScore(expectedMs: Long, candidateMs: Long): Int {
        if (expectedMs <= 0L || candidateMs <= 0L) return 0
        return when (kotlin.math.abs(expectedMs - candidateMs)) {
            in 0L..3_000L -> 12
            in 3_001L..8_000L -> 8
            in 8_001L..15_000L -> 4
            in 15_001L..35_000L -> -5
            else -> -25
        }
    }

    private fun latinSimilarity(first: String, second: String): Double {
        val left = normalize(latinizeIfAvailable(first))
        val right = normalize(latinizeIfAvailable(second))
        if (left.isBlank() || right.isBlank()) return 0.0
        if (left == right) return 1.0
        val distance = editDistance(left, right)
        return 1.0 - distance.toDouble() / maxOf(left.length, right.length).toDouble()
    }

    private fun latinizeIfAvailable(value: String): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            latinTransliterator?.transliterate(value) ?: value
        } else value

    private fun editDistance(first: String, second: String): Int {
        var previous = IntArray(second.length + 1) { it }
        for (i in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = i + 1
            for (j in second.indices) {
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (first[i] == second[j]) 0 else 1
                )
            }
            previous = current
        }
        return previous[second.length]
    }

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(VERSION_BRACKET_REGEX, "")
        .replace(NON_ALNUM_REGEX, "")

    private fun titleIdentityKey(value: String): String {
        val alphanumeric = normalize(value)
        if (alphanumeric.isNotBlank()) return alphanumeric
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(WHITESPACE_REGEX, "")
    }

    private fun commonPrefixRatio(first: String, second: String): Double {
        val limit = minOf(first.length, second.length)
        var same = 0
        while (same < limit && first[same] == second[same]) same++
        return same.toDouble() / maxOf(first.length, second.length).toDouble()
    }

    private fun sameRecording(title: String, otherTitle: String, artist: String, otherArtist: String,
                              duration: Long, otherDuration: Long, toleranceMs: Long = 3_000L): Boolean =
        titleIdentityKey(title) == titleIdentityKey(otherTitle) &&
            normalize(artist).isNotBlank() && normalize(artist) == normalize(otherArtist) &&
            versionTags(title) == versionTags(otherTitle) && duration > 0 && otherDuration > 0 &&
            kotlin.math.abs(duration - otherDuration) <= toleranceMs

    private fun needsEnrichment(result: Result): Boolean = result.score >= EXACT_MATCH_SCORE &&
        (coverage(result.lyrics, result.wordLyrics) < 80 ||
            (result.lyrics.any { it in 'a'..'z' || it in 'A'..'Z' || it in '\u3040'..'\u30ff' || it in '\uac00'..'\ud7af' } &&
                coverage(result.lyrics, result.translatedLyrics) < 80))

    private fun isTitleOnlyLyrics(value: String, track: String): Boolean {
        val lines = value.lineSequence().map { it.replace(LRC_PREFIX_TAGS_REGEX, "").trim() }
            .filter { it.isNotBlank() }.toList()
        if (lines.size != 1) return false
        val title = lines[0].split(TITLE_ARTIST_DASH_REGEX, limit = 2)[0]
        return titleIdentityKey(title) == titleIdentityKey(track)
    }

    private fun JSONArray?.joinNames(key: String): String {
        if (this == null) return ""
        return buildList {
            for (index in 0 until length()) {
                optJSONObject(index)?.optString(key)?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }.joinToString("/")
    }

    private fun getText(url: String, headers: Map<String, String>): String {
        val text = getBytes(url, headers).toString(Charsets.UTF_8)
        if (text.trimStart().startsWith("{")) {
            runCatching { JSONObject(text) }.getOrNull()?.let { checkStatus(url, it.optInt("code", 0)) }
        }
        return text
    }

    private fun postFormText(
        url: String,
        headers: Map<String, String>,
        fields: Map<String, String>
    ): String {
        val body = fields.entries.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }.toByteArray(Charsets.UTF_8)
        return postText(url, headers, body, "application/x-www-form-urlencoded; charset=UTF-8")
    }

    private fun postText(url: String, headers: Map<String, String>, body: ByteArray, contentType: String): String =
        String(postBytes(url, headers, body, contentType), Charsets.UTF_8)

    private fun postBytes(url: String, headers: Map<String, String>, body: ByteArray, contentType: String): ByteArray {
        checkProvider(url)
        LyricsTraffic.begin()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", contentType)
            connection.setFixedLengthStreamingMode(body.size)
            headers.forEach(connection::setRequestProperty)
            connection.outputStream.use { it.write(body) }
            LyricsTraffic.sent(body.size)
            val status = connection.responseCode
            checkStatus(url, status)
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    LyricsTraffic.received(read)
                    total += read
                    if (total > MAX_RESPONSE_BYTES) throw IllegalStateException("Response too large")
                    output.write(buffer, 0, read)
                }
                return output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun getBytes(url: String, headers: Map<String, String>): ByteArray {
        checkProvider(url)
        LyricsTraffic.begin()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.useCaches = true
            headers.forEach(connection::setRequestProperty)
            val status = connection.responseCode
            checkStatus(url, status)
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    LyricsTraffic.received(read)
                    total += read
                    if (total > MAX_RESPONSE_BYTES) throw IllegalStateException("Response too large")
                    output.write(buffer, 0, read)
                }
                return output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun parseJsonFlexible(bytes: ByteArray): JSONObject? {
        return runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrElse {
            runCatching { JSONObject(bytes.toString(Charset.forName("GBK"))) }.getOrNull()
        }
    }

    private fun unescapeHtml(value: String): String = value
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        internal fun coverage(original: String, extra: String): Int {
            if (!isUsableLyrics(extra)) return 0
            fun timedLines(text: String): Int = text.lineSequence().count {
                TIMED_LINE_PREFIX_REGEX.containsMatchIn(it.trim())
            }
            val base = timedLines(original).coerceAtLeast(1)
            return (timedLines(extra) * 100 / base).coerceIn(0, 100)
        }

        @JvmOverloads
        internal fun qualityRank(result: Result, wordFirst: Boolean = false, sourceOrder: List<String> = emptyList()): Int {
            val confidenceBand = if (result.score >= EXACT_MATCH_SCORE) 2 else 1
            val timed = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.hasWordTiming(result)
            if (sourceOrder.isNotEmpty()) {
                val index = sourceOrder.indexOf(result.source)
                val orderWeight = if (index >= 0) sourceOrder.size - index else 0
                val detailScore = (if (timed) coverage(result.lyrics, result.wordLyrics) * 1_000 else 0) +
                    coverage(result.lyrics, result.translatedLyrics) * 200 +
                    coverage(result.lyrics, result.romanizedLyrics) * 50 +
                    result.score * 100 + lyricBodyScore(result.lyrics)
                if (wordFirst) {
                    return (if (timed) 20_000_000 else 0) + confidenceBand * 5_000_000 + orderWeight * 300_000 + detailScore
                }
                return confidenceBand * 10_000_000 + orderWeight * 300_000 +
                    coverage(result.lyrics, result.translatedLyrics) * 200 +
                    coverage(result.lyrics, result.wordLyrics) * 100 +
                    coverage(result.lyrics, result.romanizedLyrics) * 50 +
                    result.score * 100 + lyricBodyScore(result.lyrics)
            }
            if (wordFirst) {
                return confidenceBand * 1_000_000 + (if (timed) 200_000 else 0) +
                    (if (timed) coverage(result.lyrics, result.wordLyrics) * 1_000 else 0) +
                    coverage(result.lyrics, result.translatedLyrics) * 200 +
                    coverage(result.lyrics, result.romanizedLyrics) * 50 +
                    result.score * 100 + lyricBodyScore(result.lyrics) +
                    (if (result.source == "网易云音乐") 4 else if (result.source == "QQ音乐") 3 else if (result.source == "酷狗音乐") 2 else 0)
            }
            return confidenceBand * 100_000 +
            coverage(result.lyrics, result.translatedLyrics) * 200 +
            coverage(result.lyrics, result.wordLyrics) * 100 +
            coverage(result.lyrics, result.romanizedLyrics) * 50 +
            result.score * 100 +
            lyricBodyScore(result.lyrics) +
            when (result.source) {
                "网易云音乐" -> 4
                "QQ音乐" -> 3
                "酷狗音乐" -> 2
                else -> 0
            }
        }

        private fun isUsableLyrics(value: String): Boolean {
            val normalized = value.trim()
            if (normalized.isEmpty() || normalized.equals("null", true) ||
                normalized.equals("undefined", true)
            ) return false

            val meaningful = normalized.lineSequence()
                .map { it.replace(LRC_PREFIX_TAGS_REGEX, "").trim() }
                .filter { it.isNotBlank() }
                .filterNot { EXTENDED_CREDIT_LINE_REGEX.containsMatchIn(it) }
                .toList()
            if (meaningful.isEmpty()) return false
            val body = meaningful.asSequence()
                .joinToString("")
                .replace(PUNCT_SPACE_STRIP_REGEX, "")
            if (body.length <= 48 && PLACEHOLDER_LYRICS.any { it.matches(body) }) return false
            return true
        }

        private fun lyricBodyScore(lyrics: String): Int {
            val count = lyrics.lineSequence().count { raw ->
                val text = raw.replace(LRC_PREFIX_TAGS_REGEX, "").trim()
                text.isNotBlank() && !CORE_CREDIT_LINE_REGEX.containsMatchIn(text) &&
                    !text.contains("纯音乐，请欣赏")
            }
            return count.coerceAtMost(40) * 3
        }

        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val QRC_WORD_LINE_REGEX = Regex("^\\[\\d+,\\d+]", RegexOption.MULTILINE)
        private val QRC_WORD_MARKER_REGEX = Regex("\\(\\d+,\\d+(?:,\\d+)?\\)")
        private val QRC_LINE_REGEX = Regex("^\\[(\\d+),(\\d+)](.*)$")
        private val QRC_CAPTURE_MARKER_REGEX = Regex("\\((\\d+),(\\d+)(?:,\\d+)?\\)")
        private val LRC_LINE_START_REGEX = Regex("^\\[\\d{1,3}:\\d{2}(?:[.:]\\d+)?]")
        private val LRC_CONTAINS_TIME_REGEX = Regex("\\[\\d{1,3}:\\d{2}")
        private val LRC_PREFIX_TAGS_REGEX = Regex("^(\\[[^]]+])+")
        private val QQ_LEGACY_RESULT_OK_REGEX = Regex("<result>\\s*0\\s*</result>")
        private val QQ_LYRIC_CONTENT_REGEX = Regex("LyricContent=\\\"(.*?)\\\"", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val YRC_WORD_LINE_REGEX = Regex("^\\[\\d+,\\d+](?:\\(\\d+,\\d+(?:,\\d+)?\\))", RegexOption.MULTILINE)
        private val PARENS_GROUP_REGEX = Regex("\\s*[（(][^）)]*[）)]\\s*")
        private val BRACKETS_GROUP_REGEX = Regex("\\s*[【\\[].*?[】\\]]\\s*")
        private val ALBUM_SUFFIX_DASH_REGEX = Regex("\\s*[-–—]\\s*(?:EP|E\\.P\\.|Single|Deluxe(?:\\s+Edition)?|Remaster(?:ed)?)\\s*$", RegexOption.IGNORE_CASE)
        private val ALBUM_SUFFIX_SPACE_REGEX = Regex("\\s+(?:EP|E\\.P\\.|Single)\\s*$", RegexOption.IGNORE_CASE)
        private val FEAT_SUFFIX_REGEX = Regex("\\s*(?:-|/)?\\s*(?:feat\\.?|ft\\.?|with)\\s+.+$", RegexOption.IGNORE_CASE)
        private val VERSION_LIVE_REGEX = Regex("\\blive\\b|现场|ライヴ|ライブ")
        private val VERSION_INST_REGEX = Regex("instrumental|伴奏|纯音乐|純音楽|off\\s*vocal")
        private val VERSION_REMIX_REGEX = Regex("remix|リミックス")
        private val VERSION_ACOUSTIC_REGEX = Regex("acoustic|アコースティック")
        private val VERSION_KARAOKE_REGEX = Regex("karaoke|カラオケ")
        private val VERSION_BRACKET_REGEX = Regex("[（(\\[].*?(live|remaster|版|伴奏|纯音乐|翻唱).*?[）)\\]]", RegexOption.IGNORE_CASE)
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TITLE_ARTIST_DASH_REGEX = Regex("\\s+[-–—]\\s+")
        private val TIMED_LINE_PREFIX_REGEX = Regex("^\\[(?:\\d+:\\d+|\\d+,\\d+)")
        private val EXTENDED_CREDIT_LINE_REGEX = Regex("^(?:作词|作詞|作曲|编曲|編曲|词|詞|曲|制作人|製作人|混音|母带|录音|演唱|歌手|composer|lyricist|arranger|producer)\\s*[:：]", RegexOption.IGNORE_CASE)
        private val CORE_CREDIT_LINE_REGEX = Regex("^(作词|作詞|作曲|编曲|編曲|词|詞|曲|composer|lyricist|arranger)\\s*[:：]", RegexOption.IGNORE_CASE)
        private val PUNCT_SPACE_STRIP_REGEX = Regex("[\\s,，。.!！?？、]")


        private const val LOG_TAG = "DesktopLyrics"
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 6_000
        private const val LYRICS_DEADLINE_MS = 10_000L
        private const val SOURCE_GRACE_MS = 9_000L
        private const val COVER_DEADLINE_MS = 6_000L
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MIN_ACCEPTABLE_SCORE = 50
        internal const val CONFIDENT_TIMED_SOURCE_SCORE = 60
        private const val EXACT_MATCH_SCORE = 95
        private const val IDENTITY_MIN_SCORE = 50
        private const val IDENTITY_STRONG_SCORE = 75
        private const val IDENTITY_MIN_MARGIN = 5
        private const val MAX_LYRIC_CANDIDATES_PER_QUERY = 6
        private const val MAX_NETEASE_CANDIDATES_PER_QUERY = 8
        private val NETEASE_EAPI_KEY = "e82ckenh8dichen8".toByteArray(Charsets.US_ASCII)
        private val PLACEHOLDER_LYRICS = listOf(
            Regex("^(?:此|该)?歌曲(?:为)?(?:一首)?(?:没有填词的|无歌词的)?纯音乐请您?欣赏$"),
            Regex("^纯音乐请您?欣赏$"),
            Regex("^(?:暂无|暂未匹配到|没有|无)歌词$"),
            Regex("^歌词暂无$")
        )
        private const val BROWSE_CACHE_TTL_MS = 120_000L
        private data class CachedBrowse(val cachedAtMs: Long, val results: Map<String, List<Result>>)
        private val browseCache = ConcurrentHashMap<String, CachedBrowse>()
        private val identityCache = ConcurrentHashMap<String, ResolvedIdentity>()
        private val providerCooldown = ConcurrentHashMap<String, Long>()

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
        private const val LRCLIB_BASE = "https://lrclib.net"
        private const val LRCLIB_USER_AGENT = "Tcrrry-Lyrics-Plugin/1.5.0 (https://github.com/tcrrry)"
        private val ARTIST_TOKEN_SPLIT_REGEX = Regex("""[\s/,&·・•\-_()+]+""")

        internal fun hasTimedLyricsText(lyrics: String): Boolean =
            lyrics.lineSequence().any { TIMED_LINE_PREFIX_REGEX.containsMatchIn(it.trim()) }

        /**
         * A third-party candidate only counts as a real timed lyrics source when it has both
         * timestamps and a confident match score (excluding wrong-song browse noise).
         */
        internal fun isConfidentTimedCandidate(candidate: Result): Boolean =
            candidate.score >= CONFIDENT_TIMED_SOURCE_SCORE && hasTimedLyricsText(candidate.lyrics)
    }
}
