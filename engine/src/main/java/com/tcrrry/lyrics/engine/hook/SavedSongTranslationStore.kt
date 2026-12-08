package com.tcrrry.lyrics.engine.hook

import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginFilesDir
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.Locale

internal data class SavedLine(
    val index: Int,
    val original: String,
    val translation: String,
)

internal data class SavedSongTranslation(
    val songId: Long,
    val title: String,
    val artist: String,
    val providerLabel: String,
    val model: String,
    val updatedAtMs: Long,
    val entries: List<SavedLine>,
)

/** Persists per-song full translations generated via one-click API so they survive restarts and work offline. */
internal object SavedSongTranslationStore {
    private fun file(context: Context, songId: Long): File =
        File(context.pluginFilesDir, "tcrrry-saved-translations/$songId.json")

    @Synchronized
    fun save(context: Context, record: SavedSongTranslation): Boolean {
        if (record.songId <= 0L || record.entries.isEmpty()) return false
        return runCatching {
            val dest = file(context, record.songId)
            dest.parentFile?.mkdirs()
            val payload = JSONObject()
                .put("songId", record.songId)
                .put("title", record.title)
                .put("artist", record.artist)
                .put("providerLabel", record.providerLabel)
                .put("model", record.model)
                .put("updatedAtMs", record.updatedAtMs)
                .put(
                    "entries",
                    JSONArray().apply {
                        record.entries.forEach { line ->
                            put(
                                JSONObject()
                                    .put("index", line.index)
                                    .put("original", line.original)
                                    .put("translation", line.translation),
                            )
                        }
                    },
                )
            val tmp = File(dest.parentFile, "${record.songId}.tmp")
            tmp.writeText(payload.toString(), Charsets.UTF_8)
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun read(context: Context, songId: Long): SavedSongTranslation? {
        if (songId <= 0L) return null
        val source = file(context, songId)
        if (!source.isFile || source.length() > 2 * 1024 * 1024) return null
        return runCatching {
            val obj = JSONObject(source.readText(Charsets.UTF_8))
            val rawEntries = obj.optJSONArray("entries") ?: return@runCatching null
            val entries = buildList {
                for (i in 0 until rawEntries.length()) {
                    val row = rawEntries.optJSONObject(i) ?: continue
                    val idx = row.optInt("index", -1)
                    val orig = row.optString("original")
                    val trans = row.optString("translation").trim()
                    if (idx >= 0 && trans.isNotBlank()) {
                        add(SavedLine(idx, orig, trans))
                    }
                }
            }
            if (entries.isEmpty()) return@runCatching null
            SavedSongTranslation(
                songId = obj.optLong("songId", songId),
                title = obj.optString("title"),
                artist = obj.optString("artist"),
                providerLabel = obj.optString("providerLabel"),
                model = obj.optString("model"),
                updatedAtMs = obj.optLong("updatedAtMs", source.lastModified()),
                entries = entries,
            )
        }.getOrNull()
    }

    @Synchronized
    fun delete(context: Context, songId: Long): Boolean {
        if (songId <= 0L) return false
        val target = file(context, songId)
        return !target.exists() || target.delete()
    }

    fun matchLines(saved: SavedSongTranslation, currentLines: List<String>): Map<Int, String> {
        if (currentLines.isEmpty() || saved.entries.isEmpty()) return emptyMap()
        val normalizedCurrent = currentLines.map(::normalizeLine)
        val matched = LinkedHashMap<Int, String>()

        // Pass 1: exact index + normalized line text match.
        saved.entries.forEach { entry ->
            if (entry.index in normalizedCurrent.indices) {
                val expected = normalizeLine(entry.original)
                if (expected.isNotBlank() && expected == normalizedCurrent[entry.index]) {
                    matched[entry.index] = entry.translation
                }
            }
        }

        // Pass 2: match shifted lines by normalized original text (supports switching between sources/versions).
        val byNormalizedText = LinkedHashMap<String, MutableList<String>>()
        saved.entries.forEach { entry ->
            val key = normalizeLine(entry.original)
            if (key.isNotBlank()) {
                byNormalizedText.getOrPut(key) { mutableListOf() }.add(entry.translation)
            }
        }
        normalizedCurrent.forEachIndexed { index, key ->
            if (index !in matched && key.isNotBlank()) {
                val translations = byNormalizedText[key]
                if (!translations.isNullOrEmpty()) {
                    val value = if (translations.size == 1) translations[0] else translations.removeAt(0)
                    matched[index] = value
                }
            }
        }

        // Fallback: if nothing matched by text and line count matches identically, map by index.
        if (matched.isEmpty() && saved.entries.size == currentLines.size) {
            saved.entries.forEach { entry ->
                if (entry.index in currentLines.indices && entry.translation.isNotBlank()) {
                    matched[entry.index] = entry.translation
                }
            }
        }
        return matched
    }

    private fun normalizeLine(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), "")
}
