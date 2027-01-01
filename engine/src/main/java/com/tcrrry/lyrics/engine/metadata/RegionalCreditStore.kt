package com.tcrrry.lyrics.engine.metadata

import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import java.io.File
import java.util.concurrent.Executors

/** Main-thread index. The worker owns SQLite, including startup, eviction and close. */
internal class RegionalCreditStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    data class Row(val value: DualCatalog.Credit, val expires: Long)
    private val index = android.util.LruCache<String, Row>(15000)
    data class Translation(val text: String, val source: String, val updated: Long) {
        val quality get() = MediaMetadataTranslationCache.quality(source)
    }
    private val translations = android.util.LruCache<String, Translation>(30000)
    private val changed = linkedMapOf<String, Translation>()
    fun label(key: String) = translations.get("text|$key")
    fun rememberLabel(key: String, text: String, source: String) {
        val token = version
        if (closed) return
        main.post {
            if (!closed && version == token) saveTranslation("text|$key", text, source)
        }
    }
    fun translation(id: String, role: MediaTextRole) = translations.get("$id:$role")
    fun remember(id: String, role: MediaTextRole, text: String, source: String): Boolean {
        if (closed || (id.toLongOrNull() ?: 0) <= 0 || source == "jp-artist" ||
            !MediaMetadataTranslationPolicy.containsHanzi(text) || MediaMetadataTranslationPolicy.containsKana(text) ||
            MediaMetadataTranslationPolicy.containsHangul(text) || text.startsWith("音译·")) return false
        return saveTranslation("$id:$role", text, source)
    }
    private fun saveTranslation(key: String, text: String, source: String): Boolean {
        val old = translations.get(key)
        val next = Translation(text, source, clock())
        if (next.quality == 0 || (old != null && old.quality > next.quality)) return false
        if (old?.text == text && old.source == source && next.updated - old.updated < 3600000L) return false
        translations.put(key, next)
        if (dirty.isEmpty() && changed.isEmpty()) main.postDelayed(commit, 250)
        changed[key] = next
        return true
    }
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dual-names-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var db: SQLiteDatabase? = null
    @Volatile private var version = 0
    @Volatile private var closed = false
    private var writes = 0
    private val dirty = linkedMapOf<String, Row>()
    private val commit = Runnable { flush() }

    private fun io(action: (SQLiteDatabase) -> Unit) {
        worker.execute {
            runCatching {
                val sql = db ?: SQLiteDatabase.openOrCreateDatabase(file, null).also {
                    it.execSQL("CREATE TABLE IF NOT EXISTS names(k TEXT PRIMARY KEY,t TEXT,a TEXT,ot TEXT,oa TEXT,expires INTEGER)")
                    it.execSQL("CREATE TABLE IF NOT EXISTS chinese(k TEXT PRIMARY KEY,value TEXT,source TEXT,updated INTEGER)")
                    db = it
                }
                action(sql)
            }.onFailure { PluginDiagnosticLog.record("双地区缓存读写失败", it) }
        }
    }

    fun load(ready: () -> Unit) {
        val generation = version
        io { sql ->
            val loaded = ArrayList<Pair<String, Row>>()
            sql.rawQuery("SELECT k,t,a,ot,oa,expires FROM names ORDER BY rowid DESC LIMIT 15000", null).use { c ->
                while (c.moveToNext()) {
                    val value = DualCatalog.Credit(c.getString(1), c.getString(2), c.getString(3), c.getString(4))
                    loaded.add(c.getString(0) to Row(value, c.getLong(5)))
                }
            }
            val zh = ArrayList<Pair<String, Translation>>()
            sql.rawQuery("SELECT k,value,source,updated FROM chinese ORDER BY rowid DESC LIMIT 30000", null).use { c ->
                while (c.moveToNext()) zh.add(c.getString(0) to Translation(c.getString(1), c.getString(2), c.getLong(3)))
            }
            main.post {
                if (!closed && generation == version) {
                    for ((key, row) in loaded.asReversed()) if (index.get(key) == null) index.put(key, row)
                    for ((key, row) in zh.asReversed()) {
                        val fresh = translations.get(key)
                        if (fresh == null || row.quality > fresh.quality) {
                            translations.put(key, row)
                            if (fresh != null) changed[key] = row
                        }
                    }
                    ready()
                }
            }
        }
    }

    // LruCache.get is synchronized. Lyrics workers never touch SQLite or the display translations.
    fun lyricPairs(id: Long): List<Pair<String, String>> {
        if (closed || id <= 0) return emptyList()
        return listOf("0-1-true:", "1-0-true:", "1-1-true:", "6-1-false:").mapNotNull { get(it + id)?.value }
            .flatMap { listOf(it.originalTitle to it.originalArtist, it.title to it.artist) }
            .filter { it.first.isNotBlank() && it.second.isNotBlank() }.distinct()
    }
    fun size() = index.size() + translations.size()
    fun get(key: String) = index.get(key)
    fun put(key: String, credit: DualCatalog.Credit, expectOriginal: Boolean) {
        if (closed) return
        val old = get(key)?.value
        val value = DualCatalog.Credit(
            credit.title.ifBlank { old?.title.orEmpty() },
            credit.artist.ifBlank { old?.artist.orEmpty() },
            credit.originalTitle.ifBlank { old?.originalTitle.orEmpty() },
            credit.originalArtist.ifBlank { old?.originalArtist.orEmpty() })
        if (value == DualCatalog.Credit("", "")) return
        val partial = credit.title.isBlank() || credit.artist.isBlank() ||
            (expectOriginal && (credit.originalTitle.isBlank() || credit.originalArtist.isBlank()))
        val row = Row(value, clock() + if (partial) 3600000L else 30L * 86400000L)
        index.put(key, row)
        if (dirty.isEmpty() && changed.isEmpty()) main.postDelayed(commit, 250)
        dirty[key] = row
    }

    private fun flush() {
        if (dirty.isEmpty() && changed.isEmpty()) return
        val zh = changed.toMap()
        changed.clear()
        val batch = dirty.toMap()
        dirty.clear()
        io { sql ->
            sql.beginTransaction()
            try {
                zh.forEach { (key, row) ->
                    sql.execSQL("INSERT OR REPLACE INTO chinese VALUES (?,?,?,?)",
                        arrayOf<Any>(key, row.text, row.source, row.updated))
                }
                if (writes % 20 == 0) sql.execSQL("DELETE FROM chinese WHERE rowid < (SELECT rowid FROM chinese ORDER BY rowid DESC LIMIT 1 OFFSET 29999)")
                batch.forEach { (key, row) ->
                    val c = row.value
                    sql.execSQL("INSERT OR REPLACE INTO names VALUES (?,?,?,?,?,?)",
                        arrayOf<Any>(key,c.title,c.artist,c.originalTitle,c.originalArtist,row.expires))
                }
                if (writes++ % 20 == 0) sql.execSQL("DELETE FROM names WHERE rowid < (SELECT rowid FROM names ORDER BY rowid DESC LIMIT 1 OFFSET 14999)")
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
    }
    fun clear() {
        version++
        index.evictAll()
        translations.evictAll()
        changed.clear()
        dirty.clear()
        main.removeCallbacks(commit)
        io { it.delete("names", null, null); it.delete("chinese", null, null) }
    }
    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        flush()
        worker.execute { db?.close() }
        worker.shutdown()
    }
    internal fun awaitClosed() = worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
}
