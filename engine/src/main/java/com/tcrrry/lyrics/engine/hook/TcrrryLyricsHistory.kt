package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginFilesDir
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.content.Context
import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Keeps the original provider payload so a saved version can be restored offline. */
internal object TcrrryLyricsHistory {
    private val memoryLock = Any()
    private val diskLock = Any()
    private val diskSynced = HashMap<String, Pair<Long, Long>>()
    private val memoryBySong = object : LinkedHashMap<String, MutableMap<String, DirectLyricsRepository.Result>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<String, DirectLyricsRepository.Result>>?): Boolean {
            val evict = size > 8
            if (evict && eldest != null) diskSynced.remove(eldest.key)
            return evict
        }
    }

    private fun file(context: Context, id: Long) = File(context.pluginFilesDir, "tcrrry-lyrics-history/$id.json")
    private fun memoryKey(context: Context, id: Long) = "${context.pluginFilesDir.absolutePath}|$id"

    internal fun clearMemory(context: Context? = null, id: Long = 0L) = synchronized(memoryLock) {
        when {
            context == null -> {
                memoryBySong.clear()
                diskSynced.clear()
            }
            id > 0L -> {
                val key = memoryKey(context, id)
                memoryBySong.remove(key)
                diskSynced.remove(key)
            }
            else -> {
                val prefix = "${context.pluginFilesDir.absolutePath}|"
                memoryBySong.keys.filter { it.startsWith(prefix) }.forEach(memoryBySong::remove)
                diskSynced.keys.filter { it.startsWith(prefix) }.forEach(diskSynced::remove)
            }
        }
    }

    fun entries(context: Context, id: Long): List<DirectLyricsRepository.Result> {
        val mKey = memoryKey(context, id)
        val f = file(context, id)
        val stamp = if (f.isFile) f.lastModified() to f.length() else -1L to -1L
        synchronized(memoryLock) {
            if (diskSynced[mKey] == stamp) {
                return memoryBySong[mKey]?.values?.toList().orEmpty()
            }
        }
        val disk = synchronized(diskLock) {
            runCatching {
                if (!f.isFile || f.length() > 8 * 1024 * 1024) return@runCatching emptyList()
                val array = JSONArray(f.readText())
                (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::decode) }
            }.getOrDefault(emptyList())
        }
        return synchronized(memoryLock) {
            val existingMem = memoryBySong[mKey]?.values?.toList().orEmpty()
            val merged = LinkedHashMap<String, DirectLyricsRepository.Result>()
            disk.forEach { merged["${it.source}\u0000${it.recordId}"] = it }
            existingMem.forEach { merged["${it.source}\u0000${it.recordId}"] = it }
            memoryBySong[mKey] = merged
            diskSynced[mKey] = stamp
            merged.values.toList()
        }
    }

    fun remember(context: Context, id: Long, result: DirectLyricsRepository.Result) {
        if (id <= 0 || result.recordId.isBlank() || result.lyrics.isBlank()) return
        val mKey = memoryKey(context, id)
        synchronized(memoryLock) {
            val songMap = memoryBySong.getOrPut(mKey) { LinkedHashMap() }
            val key = "${result.source}\u0000${result.recordId}"
            songMap.remove(key)
            songMap[key] = result
        }
        val epoch = LyricsCacheStorage.epoch
        synchronized(diskLock) {
            val destination = file(context, id)
            val written = LyricsCacheStorage.store(context, epoch) { runCatching {
                val disk = if (destination.isFile && destination.length() <= 8 * 1024 * 1024) {
                    runCatching {
                        val array = JSONArray(destination.readText())
                        (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::decode) }
                    }.getOrDefault(emptyList())
                } else emptyList()
                val mem = synchronized(memoryLock) { memoryBySong[mKey]?.values?.toList().orEmpty() }
                val merged = LinkedHashMap<String, DirectLyricsRepository.Result>()
                disk.forEach { merged["${it.source}\u0000${it.recordId}"] = it }
                mem.forEach { merged["${it.source}\u0000${it.recordId}"] = it }
                val all = merged.values.toList()
                destination.parentFile?.mkdirs()
                val pending = File(destination.parentFile, "$id.tmp")
                pending.writeText(JSONArray().apply {
                    all.forEach { put(it.toJson().apply { remove("alternatives") }) }
                }.toString())
                java.nio.file.Files.move(pending.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                true
            }.getOrDefault(false) }
            if (written && destination.isFile) {
                synchronized(memoryLock) {
                    diskSynced[mKey] = destination.lastModified() to destination.length()
                }
            }
        }
    }

    fun selected(context: Context, id: Long, source: String?): DirectLyricsRepository.Result? {
        if (source == null) return null
        val record = context.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
            .getString("version_${id}_$source", null) ?: return null
        synchronized(memoryLock) {
            memoryBySong[memoryKey(context, id)]?.get("$source\u0000$record")
        }?.let { return it }
        return entries(context, id).firstOrNull { it.source == source && it.recordId == record }
    }

    fun best(context: Context, id: Long, source: String, excluded: Set<String> = emptySet(),
             wordFirst: Boolean = false): DirectLyricsRepository.Result? =
        entries(context, id).filter {
            it.source == source && it.lyrics.isNotBlank() && it.recordId !in excluded
        }.maxByOrNull { DirectLyricsRepository.qualityRank(it, wordFirst) }

    fun select(context: Context, id: Long, result: DirectLyricsRepository.Result) {
        CurrentLyricsSourceStatus.selectSource(context, id, result.source)
        val prefs = context.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
        val excludedKey = "excluded_${id}_${result.source}"
        val updatedExcluded = prefs.getStringSet(excludedKey, emptySet())
            ?.filterNot { it == result.recordId }
            ?.toSet()
        val editor = prefs.edit().putString("version_${id}_${result.source}", result.recordId)
        if (updatedExcluded.isNullOrEmpty()) editor.remove(excludedKey) else editor.putStringSet(excludedKey, updatedExcluded)
        editor.apply()
    }

    private fun decode(value: JSONObject) = DirectLyricsRepository.Result(
        lyrics = value.optString("lyrics"), translatedLyrics = value.optString("translatedLyrics"),
        wordLyrics = value.optString("wordLyrics"), durationMs = value.optLong("duration"),
        romanizedLyrics = value.optString("romanizedLyrics"),
        romanizedWordLyrics = value.optString("romanizedWordLyrics"),
        source = value.optString("source"), recordId = value.optString("recordId"),
        title = value.optString("title"), artist = value.optString("artist"), score = value.optInt("matchScore"),
        album = value.optString("album"),
    )
}
