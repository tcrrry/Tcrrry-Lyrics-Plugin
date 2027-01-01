package com.tcrrry.lyrics.engine.metadata

import com.tcrrry.lyrics.sources.LyricsTraffic
import android.content.Context
import android.icu.text.Transliterator
import android.os.Build
import com.tcrrry.lyrics.plugin.OfflineTranslationClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Independent catalog, regional search and local translation workers share one request per key. */
internal class MediaMetadataTranslator(
    private val context: Context,
    val cache: MediaMetadataTranslationCache,
    private val transport: ((String) -> String)? = null,
    private val onArtistCached: (artistCacheKey: String, translation: String) -> Unit = { _, _ -> },
) {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private const val CONNECT_TIMEOUT_MS = 2_200
        private const val READ_TIMEOUT_MS = 2_800
        private const val ITUNES_TIMEOUT_MS = 1_800
        private const val MAX_QUEUED_NETWORK = 140
        private const val OFFLINE_BATCH_WINDOW_MS = 90L
        private const val OFFLINE_MAX_BATCH_SIZE = 16
        private const val OFFLINE_REPROBE_COOLDOWN_MS = 60_000L
        private const val ITUNES_BACKOFF_MS = 5L * 60L * 1000L
        private const val ITUNES_MIN_INTERVAL_MS = 2_500L
    }

    private class LifoBlockingDeque<E>(private val deque: LinkedBlockingDeque<E> = LinkedBlockingDeque()) :
        BlockingQueue<E> by deque {
        override fun offer(e: E): Boolean = deque.offerFirst(e)
        override fun offer(e: E, timeout: Long, unit: TimeUnit): Boolean = deque.offerFirst(e, timeout, unit)
        override fun put(e: E) = deque.putFirst(e)
        override fun poll(): E? = deque.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): E? = deque.pollFirst(timeout, unit)
        override fun take(): E = deque.takeFirst()
        fun evictOldest(): E? = deque.pollLast()
    }

    private class PendingRequest(
        val key: String,
        val listeners: CopyOnWriteArrayList<Pair<() -> Boolean, (String) -> Unit>> = CopyOnWriteArrayList(),
        val bestValue: AtomicReference<String?> = AtomicReference(null),
        val bestIsOfficial: AtomicBoolean = AtomicBoolean(false),
    ) {
        val remaining = java.util.concurrent.atomic.AtomicInteger(1)
        fun anyVisible(): Boolean = listeners.any { (visibleCheck, _) -> runCatching { visibleCheck() }.getOrDefault(false) }

        fun deliver(value: String, official: Boolean) {
            if (!official && bestIsOfficial.get()) return
            if (official) bestIsOfficial.set(true)
            val prev = bestValue.getAndSet(value)
            if (prev == value) return
            for ((visibleCheck, callback) in listeners) {
                if (runCatching { visibleCheck() }.getOrDefault(false)) {
                    callback(value)
                }
            }
        }
    }

    private class OfflineBatchItem(
        val key: String,
        val rawText: String,
        val mtInput: String,
        val lang: String,
        val req: PendingRequest,
        val source: String = "offline",
    )

    private class CancellableTask(
        private val onCancel: () -> Unit,
        private val action: () -> Unit,
    ) : Runnable {
        private val ran = AtomicBoolean(false)
        override fun run() {
            if (!ran.compareAndSet(false, true)) return
            action()
        }
        fun cancelEvicted() {
            if (!ran.compareAndSet(false, true)) return
            onCancel()
        }
    }

    private val qqQueue = LifoBlockingDeque<Runnable>()
    private val qqExecutor = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, qqQueue,
        { r -> Thread(r, "tcrrry-title-qq").apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }
    private val networkQueue = LifoBlockingDeque<Runnable>()
    private val networkExecutor = ThreadPoolExecutor(
        4,
        6,
        30L,
        TimeUnit.SECONDS,
        networkQueue,
        { r -> Thread(r, "tcrrry-title-net").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    // Strictly single-threaded offline batch runner so we NEVER hit PluginTranslationRuntime's
    // non-blocking semaphore ("翻译正在忙") and load each MLKit model only ONCE per screen batch.
    private val offlineScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tcrrry-title-mt-batch").apply { isDaemon = true }
    }
    private val offlineBatchLock = Any()
    private val pendingOfflineByLang = LinkedHashMap<String, ArrayList<OfflineBatchItem>>()
    private var pendingOfflineFlush: ScheduledFuture<*>? = null

    private val inFlight = ConcurrentHashMap<String, PendingRequest>()
    private val closed = AtomicBoolean(false)
    @Volatile private var offlineUnavailableUntilMs = 0L
    @Volatile private var itunesBackoffUntilMs = 0L
    @Volatile private var lastItunesCallMs = 0L
    private val appleQueue = LifoBlockingDeque<Runnable>()
    private val apple = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, appleQueue,
        { r -> Thread(r, "tcrrry-catalog").apply { isDaemon = true } })
    private val refreshed = ConcurrentHashMap<String, Long>()

    private fun finish(req: PendingRequest) {
        if (req.remaining.decrementAndGet() == 0) inFlight.remove(req.key, req)
    }

    private fun submit(pool: ThreadPoolExecutor, queue: LifoBlockingDeque<Runnable>, req: PendingRequest, work: () -> Unit) {
        req.remaining.incrementAndGet()
        while (queue.size >= MAX_QUEUED_NETWORK) (queue.evictOldest() as? CancellableTask)?.cancelEvicted()
        val task = CancellableTask({ finish(req) }) {
            try {
                if (!closed.get() && req.anyVisible()) work()
            } catch (_: Exception) {
                // A failed provider must never cancel another provider.
            } finally { finish(req) }
        }
        try { pool.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) { task.cancelEvicted() }
    }

    private fun publish(req: PendingRequest, value: String, source: String) {
        synchronized(cache) {
            if (closed.get()) return
            cache.putHit(req.key, value, source)
            if (cache.getHit(req.key) != value) return
            req.deliver(value, MediaMetadataTranslationCache.quality(source) >= 4)
            if (req.key.startsWith("artist|")) onArtistCached(req.key, value)
        }
    }

    private val latinTransliterator by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { Transliterator.getInstance("Any-Latin; Latin-ASCII") }.getOrNull()
        } else null
    }

    fun needsUpgrade(role: MediaTextRole, text: String, artistContext: String): Boolean {
        val key = MediaMetadataTranslationPolicy.cacheKey(role, text, artistContext)
        return MediaMetadataTranslationCache.quality(cache.get(key)?.source) < 4
    }

    fun cachedHit(role: MediaTextRole, text: String, artistContext: String = ""): String? {
        val key = MediaMetadataTranslationPolicy.cacheKey(role, text, artistContext)
        return cache.getHit(key)
    }

    fun resolveAsync(
        role: MediaTextRole,
        rawText: String,
        artistContext: String = "",
        offlineFallbackEnabled: Boolean = true,
        isStillVisible: () -> Boolean = { true },
        alternate: Pair<String, String>? = null,
        catalogKnown: Boolean = false,
        onResolved: (String) -> Unit,
    ) {
        if (closed.get()) return
        val key = MediaMetadataTranslationPolicy.cacheKey(role, rawText, artistContext)
        val cached = cache.get(key)
        if (cached != null && (cached.translation == null || MediaMetadataTranslationCache.quality(cached.source) >= 4)) {
            cached.translation?.let { if (isStillVisible()) onResolved(it) }
            return
        }
        val now = System.currentTimeMillis()
        if (cached != null && now - (refreshed[key] ?: 0L) < 6 * 3600_000L && !inFlight.containsKey(key)) return

        val created = PendingRequest(key)
        val existing = inFlight.putIfAbsent(key, created)
        val req = existing ?: created
        if (existing != null) req.listeners.removeIf { !it.first() }
        req.listeners.add(isStillVisible to onResolved)
        req.bestValue.get()?.let { value ->
            if (isStillVisible()) onResolved(value)
        }
        if (existing != null) return

        val query = MediaMetadataTranslationPolicy.normalizeQueryText(rawText).ifBlank { rawText.trim() }
        val allowMt = role == MediaTextRole.SONG && offlineFallbackEnabled
        try {
            if (allowMt && MediaMetadataTranslationCache.quality(cached?.source) < 3) {
                val local = MediaMetadataTranslationPolicy.localTitle(query)
                if (local != null) publish(req, local, "lexicon")
                else if (cached == null) enqueueOfflineBatch(rawText, query, req)
            }
            submit(networkExecutor, networkQueue, req) {
                val options = listOfNotNull(query to artistContext, alternate)
                    .filter { it.first.isNotBlank() }.distinct()
                val ne = options.firstNotNullOfOrNull { (name, artist) ->
                    if (closed.get() || !req.anyVisible()) null
                    else runCatching { queryNetEaseStrict(role, name, artist) }.getOrNull()
                }
                if (ne != null) publish(req, ne, "netease")
                else if (!closed.get() && req.anyVisible() && !req.bestIsOfficial.get()) {
                    submit(qqExecutor, qqQueue, req) {
                        if (!req.bestIsOfficial.get()) {
                            val qq = options.firstNotNullOfOrNull { (name, artist) ->
                                if (closed.get() || !req.anyVisible() || req.bestIsOfficial.get()) null
                                else runCatching { queryQqStrict(role, name, artist) }.getOrNull()
                            }
                            if (qq != null) publish(req, qq, "qq")
                        }
                    }
                }
                if (cache.getHit(key) != null) {
                    if (refreshed.size > 15000) refreshed.clear()
                    refreshed[key] = System.currentTimeMillis()
                }
            }
            if (!catalogKnown) submit(apple, appleQueue, req) {
                if (MediaMetadataTranslationCache.quality(cache.get(key)?.source) >= 4) return@submit
                if (System.currentTimeMillis() < itunesBackoffUntilMs) return@submit
                val wait = lastItunesCallMs + ITUNES_MIN_INTERVAL_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                if (!req.anyVisible() || closed.get() || MediaMetadataTranslationCache.quality(cache.get(key)?.source) >= 4) return@submit
                lastItunesCallMs = System.currentTimeMillis()
                val result = queryAmStorefrontByExactId(role, query, artistContext) { japanese ->
                    if (allowMt && !req.bestIsOfficial.get()) {
                        val local = MediaMetadataTranslationPolicy.localTitle(japanese)
                        if (local != null) publish(req, local, "lexicon")
                        else enqueueOfflineBatch(rawText, japanese, req, "jp-mt")
                    }
                }
                if (result != null) publish(req, result, "am")
                else if (!allowMt && !closed.get()) cache.putMiss(key)
            }
        } finally { finish(req) }
    }

    private fun enqueueOfflineBatch(rawText: String, input: String, req: PendingRequest, source: String = "offline") {
        if (!OfflineTranslationClient.installed(context) && System.currentTimeMillis() < offlineUnavailableUntilMs) return
        val mtInput = MediaMetadataTranslationPolicy.prepareForOfflineMt(input)
        val lang = MediaMetadataTranslationPolicy.detectOfflineSourceLanguage(mtInput) ?: return
        val item = OfflineBatchItem(req.key, rawText, mtInput, lang, req, source)
        synchronized(offlineBatchLock) {
            if (closed.get() || offlineScheduler.isShutdown) return
            req.remaining.incrementAndGet()
            val list = pendingOfflineByLang.getOrPut(lang) { ArrayList() }
            list.add(item)
            if (list.size >= OFFLINE_MAX_BATCH_SIZE) {
                pendingOfflineFlush?.cancel(false)
                pendingOfflineFlush = offlineScheduler.schedule(::drainOfflineBatches, 0L, TimeUnit.MILLISECONDS)
            } else if (pendingOfflineFlush == null || pendingOfflineFlush?.isDone == true) {
                pendingOfflineFlush = offlineScheduler.schedule(::drainOfflineBatches, OFFLINE_BATCH_WINDOW_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun drainOfflineBatches() {
        while (!closed.get()) {
            val batch: List<OfflineBatchItem> = synchronized(offlineBatchLock) {
                pendingOfflineFlush = null
                if (pendingOfflineByLang.isEmpty()) return
                val firstEntry = pendingOfflineByLang.entries.iterator().next()
                val langList = firstEntry.value
                // Take the newest (LIFO / visible) items first, up to OFFLINE_MAX_BATCH_SIZE.
                val startIdx = (langList.size - OFFLINE_MAX_BATCH_SIZE).coerceAtLeast(0)
                val slice = ArrayList(langList.subList(startIdx, langList.size))
                langList.subList(startIdx, langList.size).clear()
                if (langList.isEmpty()) pendingOfflineByLang.remove(firstEntry.key)
                slice
            }
            processOfflineBatch(batch)
        }
    }

    private fun processOfflineBatch(rawBatch: List<OfflineBatchItem>, attempt: Int = 0) {
        val active = ArrayList<OfflineBatchItem>(rawBatch.size)
        for (item in rawBatch) {
            if (closed.get()) {
                finish(item.req)
                continue
            }
            if (item.req.bestIsOfficial.get() || MediaMetadataTranslationCache.quality(cache.get(item.key)?.source) >= MediaMetadataTranslationCache.quality(item.source)) {
                finish(item.req)
                continue
            }
            if (!item.req.anyVisible()) {
                // Scrolled off-screen before batch started: skip without caching miss so scrolling back works!
                finish(item.req)
                continue
            }
            active.add(item)
        }
        if (active.isEmpty()) return

        val lang = active[0].lang
        val sanitizedInputs = active.map { it.mtInput.replace('\n', ' ').trim() }
        val joined = sanitizedInputs.joinToString("\n")

        val translatedBlock = runOfflineTranslateWithRetry(lang, joined)
        if (translatedBlock == null) {
            if (!closed.get() && attempt < 2 && OfflineTranslationClient.installed(context)) {
                // Let later languages run while the lyrics service is busy.
                offlineScheduler.schedule({
                    if (active.size > 1) active.chunked((active.size + 1) / 2).forEach { processOfflineBatch(it, attempt + 1) }
                    else processOfflineBatch(active, attempt + 1)
                }, if (attempt == 0) 600L else 1800L, TimeUnit.MILLISECONDS)
            } else for (item in active) finish(item.req)
            return
        }

        val lines = translatedBlock.split('\n')
        if (lines.size == active.size) {
            for (i in active.indices) {
                deliverOfflineResult(active[i], lines[i])
            }
        } else {
            // Rare mismatch in line count: fall back one-by-one sequentially on this same single thread.
            for (item in active) {
                if (closed.get() || item.req.bestIsOfficial.get() || !item.req.anyVisible()) {
                    finish(item.req)
                    continue
                }
                val single = runOfflineTranslateWithRetry(lang, item.mtInput.replace('\n', ' ').trim())
                deliverOfflineResult(item, single)
            }
        }
    }

    private fun deliverOfflineResult(item: OfflineBatchItem, rawCandidate: String?) {
        try {
            if (item.req.bestIsOfficial.get()) return
            val valid = MediaMetadataTranslationPolicy.cleanTranslationCandidate(
                raw = item.rawText,
                candidate = rawCandidate,
                role = MediaTextRole.SONG,
                fromOfflineMt = true,
            )
            if (valid != null) {
                publish(item.req, valid, item.source)
            }
        } finally {
            finish(item.req)
        }
    }

    private fun runOfflineTranslateWithRetry(lang: String, text: String): String? {
        if (text.isBlank() || text.length > 3800) return null
        val now = System.currentTimeMillis()
        if (!OfflineTranslationClient.installed(context) && now < offlineUnavailableUntilMs) return null

        repeat(2) { attempt ->
            try {
                return OfflineTranslationClient.translate(context, lang, text)
            } catch (err: Throwable) {
                val msg = err.message.orEmpty()
                if (attempt == 0 && (msg.contains("忙") || msg.contains("busy", ignoreCase = true))) {
                    // Lyrics translation may be using MLKit right now; wait briefly and retry once.
                    runCatching { Thread.sleep(350L) }
                } else {
                    if (!OfflineTranslationClient.installed(context)) {
                        offlineUnavailableUntilMs = System.currentTimeMillis() + OFFLINE_REPROBE_COOLDOWN_MS
                    }
                    return null
                }
            }
        }
        return null
    }

    private fun queryAmStorefrontByExactId(
        role: MediaTextRole, queryText: String, artistContext: String, onJapanese: (String) -> Unit,
    ): String? {
        val headers = mapOf("Accept" to "application/json", "User-Agent" to USER_AGENT)
        val term = if (role == MediaTextRole.SONG && artistContext.isNotBlank()) "$queryText $artistContext" else queryText
        val entity = if (role == MediaTextRole.ARTIST) "musicArtist" else "song"
        val region = if (MediaMetadataTranslationPolicy.containsKana(queryText)) "jp" else "us"
        val searchUrl = "https://itunes.apple.com/search?term=${encode(term)}&media=music&entity=$entity&limit=5&country=$region"
        val searchRoot = JSONObject(getText(searchUrl, headers, timeoutMs = ITUNES_TIMEOUT_MS, isItunes = true))
        val results = searchRoot.optJSONArray("results") ?: return null

        var exactId = 0L
        var matchedArtistId = 0L
        val candidates = mutableSetOf<Long>()
        var candidateCredit: String? = null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            if (role == MediaTextRole.ARTIST) {
                val candName = item.optString("artistName").trim()
                if (matchesArtistStrictOrRomanized(queryText, candName)) {
                    val id = item.optLong("artistId")
                    if (id > 0) candidates.add(id)
                }
            } else {
                val candTrack = item.optString("trackName").trim()
                val candArtist = item.optString("artistName").trim()
                val titleOk = titleMatches(queryText, candTrack)
                val artistOk = artistContext.isBlank() || matchesArtistStrictOrRomanized(artistContext, candArtist)
                if (titleOk && artistOk) {
                    matchedArtistId = item.optLong("artistId")
                    exactId = item.optLong("trackId", 0L)
                    if (exactId > 0L) break
                }
            }
        }
        if (role == MediaTextRole.ARTIST) {
            exactId = candidates.singleOrNull() ?: 0L
            if (candidates.isNotEmpty() && artistContext.isNotBlank() && (candidates.size > 1 || MediaMetadataTranslationPolicy.containsKana(artistContext)) && !closed.get() &&
                System.currentTimeMillis() >= itunesBackoffUntilMs) {
                val title = MediaMetadataTranslationPolicy.normalizeQueryText(artistContext)
                val jpTerm = encode("$title $queryText")
                val url = "https://itunes.apple.com/search?term=$jpTerm&media=music&entity=song&limit=5&country=jp"
                val rows = JSONObject(getText(url, headers + ("Accept-Language" to "ja"), ITUNES_TIMEOUT_MS, true))
                    .optJSONArray("results") ?: return null
                val confirmed = mutableSetOf<Long>()
                for (n in 0 until rows.length()) {
                    val row = rows.optJSONObject(n) ?: continue
                    val id = row.optLong("artistId")
                    if (id in candidates && titleMatches(title, row.optString("trackName"))) confirmed.add(id)
                }
                exactId = confirmed.singleOrNull() ?: exactId
                if (exactId > 0) for (n in 0 until rows.length()) {
                    val row = rows.optJSONObject(n) ?: continue
                    if (row.optLong("artistId") == exactId && titleMatches(title, row.optString("trackName"))) {
                        candidateCredit = MediaMetadataTranslationPolicy.japaneseArtist(queryText, row.optString("artistName"))
                        if (candidateCredit != null) break
                    }
                }
            }
        }
        if (exactId <= 0L && role == MediaTextRole.SONG && artistContext.isNotBlank() &&
            queryText.matches(Regex("[a-zA-Z]{5,60}")) && !closed.get() &&
            System.currentTimeMillis() >= itunesBackoffUntilMs) {
            val jpUrl = searchUrl.replace("country=us", "country=jp")
            val jp = JSONObject(getText(jpUrl, headers, ITUNES_TIMEOUT_MS, true)).optJSONArray("results") ?: return null
            for (index in 0 until jp.length()) {
                val row = jp.optJSONObject(index) ?: continue
                val title = row.optString("trackName")
                if (titleMatches(queryText, title) && matchesArtistStrictOrRomanized(artistContext, row.optString("artistName"))) {
                    if (MediaMetadataTranslationPolicy.containsKana(title)) onJapanese(title)
                    exactId = row.optLong("trackId")
                    break
                }
            }
        }
        if (exactId <= 0L) return null

        fun storeJapaneseArtist(raw: String, candidate: String?) {
            val value = MediaMetadataTranslationPolicy.japaneseArtist(raw, candidate) ?: return
            val key = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, raw)
            if (closed.get()) return
            cache.putHit(key, value, "jp-artist")
            if (cache.getHit(key) == value) onArtistCached(key, value)
        }
        fun lookup(country: String, language: String): JSONObject? {
            if (closed.get() || System.currentTimeMillis() < itunesBackoffUntilMs) return null
            val url = "https://itunes.apple.com/lookup?id=$exactId&country=$country&lang=$language"
            val result = runCatching {
                JSONObject(getText(url, headers, timeoutMs = ITUNES_TIMEOUT_MS, isItunes = true))
                    .optJSONArray("results")?.optJSONObject(0)
            }.getOrNull() ?: return null
            val field = if (role == MediaTextRole.SONG) "trackId" else "artistId"
            return result.takeIf { it.optLong(field) == exactId }
        }
        if (candidateCredit != null) storeJapaneseArtist(queryText, candidateCredit)
        val cn = lookup("cn", "zh_cn")
        if (role == MediaTextRole.SONG && artistContext.isNotBlank() && cn != null && !closed.get()) {
            val artist = MediaMetadataTranslationPolicy.cleanTranslationCandidate(
                artistContext, cn.optString("artistName"), MediaTextRole.ARTIST,
            )
            if (artist != null && !artist.contains('&') && !artist.contains('、')) {
                val key = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, artistContext)
                cache.putHit(key, artist, "am")
                onArtistCached(key, artist)
            }
        }
        val field = if (role == MediaTextRole.SONG) "trackName" else "artistName"
        val localized = MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, cn?.optString(field), role)
        if (localized != null) return localized
        if (candidateCredit != null) return null
        if (role == MediaTextRole.ARTIST && !closed.get() && System.currentTimeMillis() >= itunesBackoffUntilMs) {
            // Apple artist records can stay romanized even when track credits use Japanese.
            val url = "https://itunes.apple.com/lookup?id=$exactId&country=jp&lang=ja_jp&entity=song&limit=6"
            val rows = JSONObject(getText(url, headers + ("Accept-Language" to "ja"), ITUNES_TIMEOUT_MS, true))
                .optJSONArray("results") ?: return null
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (row.optLong("artistId") != exactId) continue
                val name = MediaMetadataTranslationPolicy.japaneseArtist(queryText, row.optString("artistName")) ?: continue
                storeJapaneseArtist(queryText, name)
                break
            }
            return null
        }
        if (role == MediaTextRole.SONG && artistContext.isNotBlank() && queryText.matches(Regex("[A-Za-z '-]{3,90}"))) {
            val japanese = lookup("jp", "ja_jp") ?: return null
            if (matchedArtistId > 0 && japanese.optLong("artistId") == matchedArtistId) {
                storeJapaneseArtist(artistContext, japanese.optString("artistName"))
            }
            val jp = japanese.optString(field)
            if (MediaMetadataTranslationPolicy.containsKana(jp)) onJapanese(jp)
        }
        return null
    }

    private fun queryNetEaseStrict(role: MediaTextRole, queryText: String, artistContext: String): String? {
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://music.163.com/",
            "User-Agent" to USER_AGENT,
        )
        if (role == MediaTextRole.ARTIST) {
            val root = JSONObject(
                postFormText(
                    "https://music.163.com/api/cloudsearch/pc",
                    headers,
                    mapOf("s" to queryText, "type" to "100", "limit" to "5", "offset" to "0"),
                ),
            )
            if (root.optInt("code", 0) != 200) return null
            val artists = root.optJSONObject("result")?.optJSONArray("artists") ?: return null
            for (i in 0 until artists.length()) {
                val item = artists.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                val trans = item.optString("trans").trim()
                val aliases = item.optJSONArray("alias").toStringList() +
                    item.optJSONArray("transNames").toStringList() + item.optJSONArray("tns").toStringList()

                val exactPrimaryMatch = matchesArtistStrictOrRomanized(queryText, name) || matchesArtistStrictOrRomanized(queryText, trans)
                val aliasMatch = aliases.any { matchesArtistStrictOrRomanized(queryText, it) }
                if (!exactPrimaryMatch && !aliasMatch) continue

                MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, trans, MediaTextRole.ARTIST)?.let { return it }
                aliases.firstNotNullOfOrNull { alias ->
                    MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, alias, MediaTextRole.ARTIST)
                }?.let { return it }
                MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, name, MediaTextRole.ARTIST)?.let { return it }
                if (exactPrimaryMatch) return null
            }
            return null
        }

        val query = if (role == MediaTextRole.SONG && artistContext.isNotBlank()) "$queryText $artistContext" else queryText
        val root = JSONObject(
            postFormText(
                "https://music.163.com/api/cloudsearch/pc",
                headers,
                mapOf("s" to query, "type" to "1", "limit" to "6", "offset" to "0"),
            ),
        )
        if (root.optInt("code", 0) != 200) return null
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return null
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val name = song.optString("name").trim()
            val aliases = song.optJSONArray("alia").toStringList() + song.optJSONArray("alias").toStringList()
            if (!titleMatches(queryText, name) && aliases.none { titleMatches(queryText, it) }) continue

            val ar = song.optJSONArray("ar") ?: song.optJSONArray("artists")
            val matchedArtistObj = if (artistContext.isBlank()) {
                null
            } else {
                findStrictMatchingArtist(artistContext, ar) ?: continue
            }

            if (matchedArtistObj != null && artistContext.isNotBlank()) {
                cacheStrictlyMatchedArtist(artistContext, matchedArtistObj)
            }

            val tns = song.optJSONArray("tns").toStringList() + song.optJSONArray("transNames").toStringList() + aliases
            tns.firstNotNullOfOrNull { cand ->
                MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, cand, MediaTextRole.SONG)
            }?.let { return it }
        }
        return null
    }

    private fun findStrictMatchingArtist(wantedArtist: String, ar: JSONArray?): JSONObject? {
        if (ar == null || ar.length() == 0) return null
        for (i in 0 until ar.length()) {
            val a = ar.optJSONObject(i) ?: continue
            val name = a.optString("name").trim()
            if (matchesArtistStrictOrRomanized(wantedArtist, name)) return a
            if (a.optJSONArray("alias").toStringList().any { matchesArtistStrictOrRomanized(wantedArtist, it) }) return a
            if (a.optJSONArray("tns").toStringList().any { matchesArtistStrictOrRomanized(wantedArtist, it) }) return a
        }
        return null
    }

    private fun cacheStrictlyMatchedArtist(wantedArtist: String, artistObj: JSONObject) {
        val name = artistObj.optString("name").trim()
        val tns = artistObj.optJSONArray("tns").toStringList() + artistObj.optJSONArray("transNames").toStringList() + artistObj.optString("trans")
        val aliases = artistObj.optJSONArray("alias").toStringList()
        val best = tns.firstNotNullOfOrNull {
            MediaMetadataTranslationPolicy.cleanTranslationCandidate(wantedArtist, it, MediaTextRole.ARTIST)
        } ?: aliases.firstNotNullOfOrNull {
            MediaMetadataTranslationPolicy.cleanTranslationCandidate(wantedArtist, it, MediaTextRole.ARTIST)
        } ?: MediaMetadataTranslationPolicy.cleanTranslationCandidate(wantedArtist, name, MediaTextRole.ARTIST)
        if (best != null && !closed.get()) {
            val artistKey = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, wantedArtist)
            cache.putHit(artistKey, best, "netease")
            if (!closed.get() && cache.getHit(artistKey) == best) onArtistCached(artistKey, best)
        }
    }

    private fun queryQqStrict(role: MediaTextRole, queryText: String, artistContext: String): String? {
        val query = if (role == MediaTextRole.SONG && artistContext.isNotBlank()) "$queryText $artistContext" else queryText
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=1&n=10&w=${encode(query)}"
        val root = JSONObject(
            getText(url, mapOf("Accept" to "application/json", "Referer" to "https://y.qq.com/", "User-Agent" to USER_AGENT)),
        )
        val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val song = item.optString("songname").ifBlank { item.optString("fsong") }
            val singers = item.optJSONArray("singer")
            val credited = buildList {
                if (singers != null) for (n in 0 until singers.length()) {
                    singers.optJSONObject(n)?.optString("name")?.takeIf(String::isNotBlank)?.let { add(it) }
                }
                if (isEmpty()) add(item.optString("fsinger"))
            }
            val wantedArtist = if (role == MediaTextRole.ARTIST) queryText else artistContext
            val matched = credited.asSequence().flatMap { it.split(';', '；').asSequence() }
                .map(MediaMetadataTranslationPolicy::nameParts)
                .firstOrNull { parts -> parts.any { matchesArtistStrictOrRomanized(wantedArtist, it) } }
            if (wantedArtist.isNotBlank() && matched == null) continue
            if (role == MediaTextRole.ARTIST) {
                // Stop at the first verified artist. Never borrow a second person's alias.
                return matched?.firstNotNullOfOrNull {
                    MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, it, role)
                }
            }
            val names = MediaMetadataTranslationPolicy.nameParts(song)
            if (!titleMatches(queryText, song) && !titleMatches(queryText, names.first())) continue
            if (matched != null && artistContext.isNotBlank() && !closed.get()) {
                val translated = matched.firstNotNullOfOrNull {
                    MediaMetadataTranslationPolicy.cleanTranslationCandidate(artistContext, it, MediaTextRole.ARTIST)
                }
                if (translated != null) {
                    val key = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, artistContext)
                    cache.putHit(key, translated, "qq")
                    if (cache.getHit(key) == translated) onArtistCached(key, translated)
                }
            }
            (names.drop(1) + item.optString("songtransname") + item.optString("transname"))
                .firstNotNullOfOrNull { MediaMetadataTranslationPolicy.cleanTranslationCandidate(queryText, it, role) }
                ?.let { return it }
        }
        return null
    }

    private fun titleMatches(wanted: String, candidate: String): Boolean {
        if (MediaMetadataTranslationPolicy.songTitlesMatch(wanted, candidate)) return true
        if (!MediaMetadataTranslationPolicy.containsKana(candidate) ||
            MediaMetadataTranslationPolicy.containsHanzi(candidate) || wanted.any { it.code > 127 }) return false
        val latin = latinTransliterator?.let { synchronized(it) { it.transliterate(candidate) } } ?: return false
        return MediaMetadataTranslationPolicy.songTitlesMatch(wanted, latin)
    }

    private fun matchesArtistStrictOrRomanized(wanted: String, candidate: String): Boolean {
        if (MediaMetadataTranslationPolicy.artistNamesMatch(wanted, candidate)) return true
        if ((MediaMetadataTranslationPolicy.containsKana(candidate) || MediaMetadataTranslationPolicy.containsHangul(candidate)) &&
            !MediaMetadataTranslationPolicy.containsHanzi(wanted) &&
            !MediaMetadataTranslationPolicy.containsKana(wanted)
        ) {
            val romanized = latinTransliterator?.let { synchronized(it) { it.transliterate(candidate) } }?.trim().orEmpty()
            if (romanized.isNotEmpty() && MediaMetadataTranslationPolicy.artistNamesMatch(wanted, romanized)) {
                return true
            }
        }
        return false
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(offlineBatchLock) {
            pendingOfflineFlush?.cancel(false)
            pendingOfflineFlush = null
            pendingOfflineByLang.clear()
        }
        inFlight.clear()
        apple.shutdownNow()
        qqExecutor.shutdownNow()
        networkExecutor.shutdownNow()
        offlineScheduler.shutdownNow()
        cache.close()
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null || length() == 0) return emptyList()
        return buildList(length()) {
            for (i in 0 until length()) {
                optString(i).trim().takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun getText(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int = READ_TIMEOUT_MS,
        isItunes: Boolean = false,
    ): String {
        transport?.let { return it(url) }
        LyricsTraffic.begin(LyricsTraffic.Source.NAMES)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = minOf(CONNECT_TIMEOUT_MS, timeoutMs)
            readTimeout = timeoutMs
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            if (isItunes && (code == 403 || code == 429)) {
                itunesBackoffUntilMs = System.currentTimeMillis() + ITUNES_BACKOFF_MS
            }
            if (code !in 200..299) error("HTTP $code")
            BufferedReader(InputStreamReader(LyricsTraffic.count(conn.inputStream, LyricsTraffic.Source.NAMES), Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun postFormText(url: String, headers: Map<String, String>, form: Map<String, String>): String {
        val body = form.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }.toByteArray(Charsets.UTF_8)
        transport?.let { return it(url) }
        LyricsTraffic.begin(LyricsTraffic.Source.NAMES)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            conn.outputStream.use { it.write(body) }
            LyricsTraffic.sent(body.size, LyricsTraffic.Source.NAMES)
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code")
            BufferedReader(InputStreamReader(LyricsTraffic.count(conn.inputStream, LyricsTraffic.Source.NAMES), Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
