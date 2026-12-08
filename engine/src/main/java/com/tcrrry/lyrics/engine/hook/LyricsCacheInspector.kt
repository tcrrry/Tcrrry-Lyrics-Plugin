package com.tcrrry.lyrics.engine.hook

import android.content.Context
import com.tcrrry.lyrics.engine.lyrics.CustomLyricsFilePolicy
import com.tcrrry.lyrics.engine.model.CustomLyricsSources
import com.tcrrry.lyrics.metadata.amprovider.xposed.MediaMetadataCache
import com.tcrrry.lyrics.plugin.PluginStorage.pluginFilesDir
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal data class CachedLyricEntry(
    val appleMusicId: Long,
    val title: String,
    val artist: String,
    val source: String,
    val isWordTimed: Boolean,
    val hasTranslation: Boolean,
    val hasPronunciation: Boolean,
    val lineCount: Int,
    val previewLine: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

internal object LyricsCacheInspector {
    private val lyricFileName = Regex("^lyric_([1-9][0-9]*)\\.ttml$")
    private val timingAttrRegex = Regex("""(?is)\b(?:[A-Za-z_][\w.-]*:)?timing\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private const val FIRST_CHUNK_SIZE = 24
    private const val SUBSEQUENT_CHUNK_SIZE = 48

    private data class CandidateFile(
        val id: Long,
        val file: File,
        val lyricSizeBytes: Long,
        val lyricLastModifiedMs: Long,
        val sidecarBytes: Long,
        val historyJsonFile: File?,
        val historyJsonLastModifiedMs: Long,
    )

    private data class FastTtmlSummary(
        val isWordTimed: Boolean,
        val hasTranslation: Boolean,
        val hasPronunciation: Boolean,
        val lineCount: Int,
        val previewLine: String,
    )

    private data class EntryFingerprint(
        val lyricSizeBytes: Long,
        val lyricLastModifiedMs: Long,
        val sidecarBytes: Long,
        val historyJsonLastModifiedMs: Long,
        val entry: CachedLyricEntry,
    )

    private val indexCache = ConcurrentHashMap<Long, EntryFingerprint>()

    fun clearIndexCache() {
        indexCache.clear()
    }

    fun listEntries(context: Context): List<CachedLyricEntry> =
        listEntriesProgressive(context) { _, _, _, _ -> }

    fun listEntriesProgressive(
        context: Context,
        isCancelled: () -> Boolean = { false },
        onProgress: (entries: List<CachedLyricEntry>, scanned: Int, total: Int, done: Boolean) -> Unit,
    ): List<CachedLyricEntry> {
        val dir = LyricsCacheStorage.automaticDirectory(context)
        val allFiles = dir.listFiles().orEmpty()
        val historyTtmlBytesById = HashMap<Long, Long>()
        val rawLyricFiles = ArrayList<Triple<Long, File, Long>>()

        for (file in allFiles) {
            if (!file.isFile) continue
            val name = file.name
            val lyricMatch = lyricFileName.matchEntire(name)
            if (lyricMatch != null) {
                val len = file.length()
                if (len > 0L) {
                    val id = lyricMatch.groupValues[1].toLongOrNull()
                    if (id != null) {
                        rawLyricFiles.add(Triple(id, file, len))
                    }
                }
                continue
            }
            if (name.startsWith("history_") && name.endsWith(".ttml")) {
                val sep = name.indexOf('_', startIndex = 8)
                if (sep > 8) {
                    val id = name.substring(8, sep).toLongOrNull()
                    if (id != null) {
                        historyTtmlBytesById[id] = (historyTtmlBytesById[id] ?: 0L) + file.length()
                    }
                }
            }
        }

        val historyDir = File(context.pluginFilesDir, "tcrrry-lyrics-history")
        val historyJsonById = HashMap<Long, Triple<File, Long, Long>>()
        if (historyDir.isDirectory) {
            historyDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val name = file.name
                    if (name.endsWith(".json")) {
                        val id = name.substring(0, name.length - 5).toLongOrNull()
                        if (id != null) {
                            historyJsonById[id] = Triple(file, file.length(), file.lastModified())
                        }
                    }
                }
            }
        }

        val activeIds = HashSet<Long>(rawLyricFiles.size)
        val candidates = ArrayList<CandidateFile>(rawLyricFiles.size)
        for ((id, file, lyricLen) in rawLyricFiles) {
            activeIds.add(id)
            val jsonInfo = historyJsonById[id]
            val sidecarBytes = (historyTtmlBytesById[id] ?: 0L) + (jsonInfo?.second ?: 0L)
            candidates.add(
                CandidateFile(
                    id = id,
                    file = file,
                    lyricSizeBytes = lyricLen,
                    lyricLastModifiedMs = file.lastModified(),
                    sidecarBytes = sidecarBytes,
                    historyJsonFile = jsonInfo?.first,
                    historyJsonLastModifiedMs = jsonInfo?.third ?: 0L,
                ),
            )
        }

        val staleKeys = indexCache.keys.filter { it !in activeIds }
        staleKeys.forEach { indexCache.remove(it) }

        if (candidates.isEmpty()) {
            if (!isCancelled()) onProgress(emptyList(), 0, 0, true)
            return emptyList()
        }

        candidates.sortByDescending { it.lyricLastModifiedMs }

        val total = candidates.size
        val results = ArrayList<CachedLyricEntry>(total)
        var offset = 0
        var chunkSize = FIRST_CHUNK_SIZE
        val workersCount = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
        val pool = if (candidates.size >= 8) Executors.newFixedThreadPool(workersCount) else null
        try {
            while (offset < total) {
                if (isCancelled()) return results
                val end = minOf(total, offset + chunkSize)
                val slice = candidates.subList(offset, end)
                val uncachedCount = slice.count { candidate ->
                    val cached = indexCache[candidate.id]
                    cached == null ||
                        cached.lyricSizeBytes != candidate.lyricSizeBytes ||
                        cached.lyricLastModifiedMs != candidate.lyricLastModifiedMs ||
                        cached.sidecarBytes != candidate.sidecarBytes ||
                        cached.historyJsonLastModifiedMs != candidate.historyJsonLastModifiedMs
                }
                val chunkEntries: List<CachedLyricEntry> = if (pool != null && uncachedCount >= 8) {
                    val futures = slice.map { candidate ->
                        pool.submit(Callable { inspectCandidate(candidate) })
                    }
                    futures.map { it.get() }
                } else {
                    slice.map { candidate -> inspectCandidate(candidate) }
                }
                results.addAll(chunkEntries)
                offset = end
                chunkSize = SUBSEQUENT_CHUNK_SIZE
                if (isCancelled()) return results
                val done = offset >= total
                onProgress(results.toList(), offset, total, done)
            }
        } finally {
            pool?.shutdownNow()
        }
        return results
    }

    private fun inspectCandidate(candidate: CandidateFile): CachedLyricEntry {
        val existing = indexCache[candidate.id]
        if (existing != null &&
            existing.lyricSizeBytes == candidate.lyricSizeBytes &&
            existing.lyricLastModifiedMs == candidate.lyricLastModifiedMs &&
            existing.sidecarBytes == candidate.sidecarBytes &&
            existing.historyJsonLastModifiedMs == candidate.historyJsonLastModifiedMs
        ) {
            return existing.entry
        }

        val ttml = runCatching {
            FileInputStream(candidate.file).use { input ->
                CustomLyricsFilePolicy.readBounded(input).toString(Charsets.UTF_8)
            }
        }.getOrDefault("")
        val rawSource = AutoLyricsCachePolicy.readSource(ttml)
        val source = friendlySource(rawSource, ttml)
        val metadata = runCatching { MediaMetadataCache.getMetadataById(candidate.id.toString()) }.getOrNull()
        val metaTitle = metadata?.title?.takeIf(String::isNotBlank)
            ?: metadata?.originalTitle?.takeIf(String::isNotBlank)
        val metaArtist = metadata?.artist?.takeIf(String::isNotBlank)
            ?: metadata?.originalArtist?.takeIf(String::isNotBlank)

        val historyPair = if (metaTitle == null) {
            candidate.historyJsonFile?.let { readHistoryTitleArtistFast(it, source) }
        } else {
            null
        }
        val title = metaTitle ?: historyPair?.first?.takeIf(String::isNotBlank) ?: "歌曲 #${candidate.id}"
        val artist = metaArtist ?: historyPair?.second?.takeIf(String::isNotBlank) ?: ""

        val summary = scanTtmlFast(ttml)
        val entry = CachedLyricEntry(
            appleMusicId = candidate.id,
            title = title,
            artist = artist,
            source = source,
            isWordTimed = summary.isWordTimed,
            hasTranslation = summary.hasTranslation,
            hasPronunciation = summary.hasPronunciation,
            lineCount = summary.lineCount,
            previewLine = summary.previewLine,
            sizeBytes = candidate.lyricSizeBytes + candidate.sidecarBytes,
            lastModifiedMs = candidate.lyricLastModifiedMs,
        )
        indexCache[candidate.id] = EntryFingerprint(
            lyricSizeBytes = candidate.lyricSizeBytes,
            lyricLastModifiedMs = candidate.lyricLastModifiedMs,
            sidecarBytes = candidate.sidecarBytes,
            historyJsonLastModifiedMs = candidate.historyJsonLastModifiedMs,
            entry = entry,
        )
        return entry
    }

    private fun readHistoryTitleArtistFast(jsonFile: File, preferredSource: String): Pair<String, String>? = runCatching {
        if (!jsonFile.isFile || jsonFile.length() > 8 * 1024 * 1024) return@runCatching null
        val array = org.json.JSONArray(jsonFile.readText())
        var fallback: Pair<String, String>? = null
        for (index in 0 until array.length()) {
            val obj = array.optJSONObject(index) ?: continue
            val itemTitle = obj.optString("title")
            if (itemTitle.isBlank()) continue
            val itemArtist = obj.optString("artist")
            val itemSource = obj.optString("source")
            if (fallback == null) {
                fallback = itemTitle to itemArtist
            }
            if (itemSource.isNotBlank() && preferredSource.contains(itemSource)) {
                return@runCatching itemTitle to itemArtist
            }
        }
        fallback
    }.getOrNull()

    private fun scanTtmlFast(ttml: String): FastTtmlSummary {
        if (ttml.isBlank()) {
            return FastTtmlSummary(
                isWordTimed = false,
                hasTranslation = false,
                hasPronunciation = false,
                lineCount = 0,
                previewLine = "",
            )
        }
        val headerLimit = minOf(ttml.length, 8192)
        val ttStart = ttml.indexOf("<tt", ignoreCase = true)
        val isWordTimed = if (ttStart in 0 until headerLimit) {
            val ttEnd = ttml.indexOf('>', ttStart)
            if (ttEnd in (ttStart + 3) until headerLimit) {
                val rootHeader = ttml.substring(ttStart, ttEnd + 1)
                val match = timingAttrRegex.find(rootHeader)
                val timingValue = match?.groups?.get(1)?.value ?: match?.groups?.get(2)?.value
                timingValue?.trim().equals("Word", ignoreCase = true)
            } else {
                false
            }
        } else {
            false
        }

        val hasTranslation = hasTrackContentFast(ttml, "<translations", "</translations") ||
            ttml.indexOf("x-translation", ignoreCase = true) >= 0
        val hasPronunciation = hasTrackContentFast(ttml, "<transliterations", "</transliterations") ||
            ttml.indexOf("x-roman", ignoreCase = true) >= 0

        val bodyOpen = ttml.indexOf("<body", ignoreCase = true)
        val bodyStart = if (bodyOpen >= 0) {
            val bodyTagEnd = ttml.indexOf('>', bodyOpen)
            if (bodyTagEnd >= 0) bodyTagEnd + 1 else 0
        } else {
            0
        }
        val bodyClose = ttml.indexOf("</body", bodyStart, ignoreCase = true)
        val scanEnd = if (bodyClose > bodyStart) bodyClose else ttml.length

        var lineCount = 0
        var previewLine = ""
        var pos = bodyStart
        while (pos < scanEnd) {
            val pIdx = ttml.indexOf("<p", pos, ignoreCase = true)
            if (pIdx < 0 || pIdx >= scanEnd) break
            val nextPos = pIdx + 2
            if (nextPos >= scanEnd) break
            val nextCh = ttml[nextPos]
            if (nextCh != '>' && !nextCh.isWhitespace()) {
                pos = nextPos
                continue
            }
            val openEnd = ttml.indexOf('>', nextPos)
            if (openEnd < 0 || openEnd >= scanEnd) break
            val closeStart = ttml.indexOf("</p", openEnd + 1, ignoreCase = true)
            if (closeStart < 0 || closeStart > scanEnd) break
            lineCount++
            if (previewLine.isEmpty()) {
                val candidate = extractPlainParagraphPreview(ttml, openEnd + 1, closeStart)
                if (candidate.isNotEmpty()) {
                    previewLine = candidate
                }
            }
            pos = closeStart + 3
        }

        return FastTtmlSummary(
            isWordTimed = isWordTimed,
            hasTranslation = hasTranslation,
            hasPronunciation = hasPronunciation,
            lineCount = lineCount,
            previewLine = previewLine,
        )
    }

    private fun hasTrackContentFast(ttml: String, openTag: String, closeTag: String): Boolean {
        val openIdx = ttml.indexOf(openTag, ignoreCase = true)
        if (openIdx < 0) return false
        val headerEnd = ttml.indexOf('>', openIdx)
        if (headerEnd < 0) return false
        val closeIdx = ttml.indexOf(closeTag, headerEnd + 1, ignoreCase = true)
        if (closeIdx <= headerEnd) return false
        var insideTag = false
        for (i in (headerEnd + 1) until closeIdx) {
            val ch = ttml[i]
            if (ch == '<') {
                insideTag = true
            } else if (ch == '>') {
                insideTag = false
            } else if (!insideTag && !ch.isWhitespace()) {
                return true
            }
        }
        return false
    }

    private fun extractPlainParagraphPreview(ttml: String, start: Int, end: Int): String {
        val raw = StringBuilder()
        var insideTag = false
        for (i in start until end) {
            val ch = ttml[i]
            when {
                ch == '<' -> {
                    insideTag = true
                    if (raw.isNotEmpty() && !raw.last().isWhitespace()) raw.append(' ')
                }
                ch == '>' -> insideTag = false
                !insideTag -> raw.append(ch)
            }
        }
        val decoded = decodeBasicXmlEntities(raw.toString())
        val collapsed = StringBuilder(decoded.length)
        var pendingSpace = false
        for (ch in decoded) {
            if (ch.isWhitespace()) {
                if (collapsed.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    collapsed.append(' ')
                    pendingSpace = false
                }
                collapsed.append(ch)
            }
        }
        return collapsed.toString()
    }

    private fun decodeBasicXmlEntities(text: String): String {
        if (!text.contains('&')) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '&') {
                val semi = text.indexOf(';', i + 1)
                if (semi in (i + 2)..(i + 12)) {
                    val entity = text.substring(i + 1, semi)
                    val replacement: String? = when (entity) {
                        "amp" -> "&"
                        "lt" -> "<"
                        "gt" -> ">"
                        "quot" -> "\""
                        "apos" -> "'"
                        else -> if (entity.startsWith("#")) {
                            val code = if (entity.startsWith("#x", ignoreCase = true)) {
                                entity.substring(2).toIntOrNull(16)
                            } else {
                                entity.substring(1).toIntOrNull(10)
                            }
                            code?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) }
                        } else {
                            null
                        }
                    }
                    if (replacement != null) {
                        sb.append(replacement)
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    fun filterEntries(entries: List<CachedLyricEntry>, query: String): List<CachedLyricEntry> {
        val tokens = query.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return entries
        return entries.filter { entry ->
            val tags = buildList {
                add(if (entry.isWordTimed) "逐字" else "逐行")
                if (entry.hasTranslation) {
                    add("译文")
                    add("翻译")
                }
                if (entry.hasPronunciation) {
                    add("注音")
                    add("发音")
                }
            }.joinToString(" ")
            val searchable = listOf(
                entry.title,
                entry.artist,
                entry.source,
                entry.appleMusicId.toString(),
                entry.previewLine,
                tags,
            ).joinToString("\n").lowercase(Locale.ROOT)
            tokens.all { searchable.contains(it) }
        }
    }

    fun deleteEntry(context: Context, appleMusicId: Long): Long {
        indexCache.remove(appleMusicId)
        return LyricsCacheStorage.deleteSong(context, appleMusicId)
    }

    fun readPreview(context: Context, appleMusicId: Long): String {
        val file = File(LyricsCacheStorage.automaticDirectory(context), "lyric_$appleMusicId.ttml")
        if (!file.isFile) return "缓存文件已不存在"
        val ttml = runCatching {
            FileInputStream(file).use { input -> CustomLyricsFilePolicy.readBounded(input).toString(Charsets.UTF_8) }
        }.getOrDefault("")
        if (ttml.isBlank()) return "无法读取缓存内容"
        val lines = TtmlSubtitleTrack.lines(ttml)
        if (lines.isEmpty()) return "（无可显示歌词行）"
        val translations = TtmlSubtitleTrack.subtitleValues(ttml, false)
        val pronunciations = TtmlSubtitleTrack.subtitleValues(ttml, true)
        return buildString {
            lines.take(24).forEachIndexed { index, text ->
                if (index > 0) append("\n")
                append(text)
                pronunciations[index]?.takeIf(String::isNotBlank)?.let { append("\n  〔注音〕").append(it) }
                translations[index]?.takeIf(String::isNotBlank)?.let { append("\n  〔译文〕").append(it) }
            }
            if (lines.size > 24) {
                append("\n\n…… 共 ").append(lines.size).append(" 行（仅展示前 24 行）")
            }
        }
    }

    internal fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }

    internal fun friendlySource(rawSource: String?, ttml: String): String {
        val presentationSource = if (rawSource.isNullOrBlank()) {
            com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation.fromTtml(ttml)?.source
        } else {
            null
        }
        return when {
            rawSource == "APPLE_NATIVE" -> "Apple Music 原生"
            rawSource == CustomLyricsSources.AM_LYRICS -> "AM++ · AM-Lyrics"
            rawSource == CustomLyricsSources.AMLL -> "AMLL 词库"
            rawSource == CustomLyricsSources.LUNABEAT -> "Lunabeat"
            rawSource?.startsWith("${CustomLyricsSources.DESKTOP_LYRICS}:") == true ->
                rawSource.substringAfter(':')
            !rawSource.isNullOrBlank() -> rawSource
            !presentationSource.isNullOrBlank() -> presentationSource
            else -> "已缓存歌词"
        }
    }
}
