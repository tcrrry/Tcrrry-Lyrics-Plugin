package com.tcrrry.lyrics.engine.metadata

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import java.util.concurrent.Executors

/** Same Apple song ID for all display modes. Never use display translations as catalog identities. */
internal class RegionalTranslations(
    private val store: RegionalCreditStore,
    private val translator: MediaMetadataTranslator,
    private val enabled: () -> Boolean,
    private val offline: () -> Boolean,
    private val repaint: () -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "regional-translation-index").apply { isDaemon = true } }
    private val last = LruCache<String, Long>(1024)
    @Volatile private var generation = 0
    @Volatile private var closed = false
    private val refresh = Runnable { if (!closed && enabled()) repaint() }
    private var scheduled = false
    private val render = Runnable { scheduled = false; refresh.run() }
    private var count = 0
    private val hits = linkedMapOf<String, Int>()
    private var elapsed = 0L

    private val latest = android.util.LruCache<String, String>(512)
    fun prepare(id: String, pair: DualCatalog.Credit) {
        if (closed || !enabled() || (id.toLongOrNull() ?: 0) <= 0) return
        val now = SystemClock.elapsedRealtime()
        val signature = "$id|$pair"
        if (latest.put(id, signature) != signature) last.remove(signature)
        if ((last.get(signature) ?: 0L) > now) return
        last.put(signature, now + 300000L)
        val token = generation
        val wall = System.currentTimeMillis()
        val roles = MediaTextRole.values().filter { role ->
            val candidate = options(pair, role).firstOrNull() ?: return@filter false
            val existing = store.label(MediaMetadataTranslationPolicy.cacheKey(role, candidate.first, candidate.second))
            existing == null || (existing.quality < 4 && wall - existing.updated >= 6 * 3600000L)
        }
        if (roles.isEmpty()) return
        worker.execute {
            fun alive() = !closed && token == generation && latest.get(id) == signature && enabled() && SystemClock.elapsedRealtime() - now < 45000L
            if (!alive()) return@execute
            for (role in roles) {
                val candidates = options(pair, role)
                val (text, context) = candidates.firstOrNull() ?: continue
                val key = MediaMetadataTranslationPolicy.cacheKey(role, text, context)
                fun accept(value: String) {
                    val hit = translator.cache.get(key) ?: return
                    if (hit.translation != value || !alive()) return
                    main.post {
                        if (!alive()) return@post
                        store.remember(id, role, value, hit.source)
                        hits[hit.source] = (hits[hit.source] ?: 0) + 1
                        elapsed += SystemClock.elapsedRealtime() - now
                        if (++count % 20 == 0) PluginDiagnosticLog.record(
                            "名称翻译写入 count=$count meanMs=" + elapsed / count + " sources=$hits")
                        if (!scheduled) {
                            scheduled = true
                            main.postDelayed(render, 120)
                        }
                    }
                }
                translator.cache.getHit(key)?.let(::accept)
                if (!alive()) return@execute
                translator.resolveAsync(role, text, context, offline(), ::alive, candidates.getOrNull(1),
                    catalogKnown = true, onResolved = ::accept)
            }
        }
    }

    fun cancel() {
        generation++
        last.evictAll()
        main.removeCallbacksAndMessages(null)
        scheduled = false
    }
    override fun close() {
        closed = true
        cancel()
        worker.shutdownNow()
    }
    companion object {
        fun options(pair: DualCatalog.Credit, role: MediaTextRole): List<Pair<String,String>> {
            val original = pair.originalTitle to pair.originalArtist
            val mainland = pair.title to pair.artist
            val options = if (role == MediaTextRole.SONG) listOf(original, mainland)
                else listOf(mainland, original).map { it.second to it.first }
            return options.filter { (text, _) ->
                MediaMetadataTranslationPolicy.isEligibleForTranslation(text, role)
            }.distinctBy { if (role == MediaTextRole.ARTIST) it.first else it.toString() }
        }
    }
}
