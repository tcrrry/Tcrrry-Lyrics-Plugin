package com.tcrrry.lyrics.sources

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import java.util.zip.InflaterInputStream

/** Decodes KuGou KRC encrypted payloads into canonical line, word, translation, and pronunciation tracks. */
internal object KugouKrcDecoder {
    internal data class ParsedKrc(
        val lineLyrics: String = "",
        val wordLyrics: String = "",
        val translatedLyrics: String = "",
        val romanizedLyrics: String = "",
        val romanizedWordLyrics: String = "",
    )

    private data class WordSpan(val absStart: Long, val duration: Long, val text: String)
    private data class TimedLine(val start: Long, val duration: Long, val plainText: String, val words: List<WordSpan>)

    private val xorKey = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71,
        81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105,
    )
    private val magic = byteArrayOf('k'.code.toByte(), 'r'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte())
    private val linePattern = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val wordPattern = Regex("""<(\d+),(\d+)(?:,\d+)?>""")
    private val lrcLinePattern = Regex("""^\[\d{1,3}:\d{2}(?:[.:]\d+)?]""")

    private const val MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024

    fun decodeBase64(base64Payload: String): String {
        val raw = Base64.getDecoder().decode(base64Payload.trim())
        if (raw.size <= magic.size || !raw.sliceArray(0 until magic.size).contentEquals(magic)) {
            throw IllegalArgumentException("Invalid KRC payload header")
        }
        val xored = ByteArray(raw.size - magic.size)
        for (i in xored.indices) {
            xored[i] = (raw[i + magic.size].toInt() xor (xorKey[i % xorKey.size].toInt() and 0xFF)).toByte()
        }
        val out = ByteArrayOutputStream()
        InflaterInputStream(ByteArrayInputStream(xored)).use { input ->
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_DECOMPRESSED_BYTES) throw IllegalStateException("KRC payload too large")
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")
    }

    fun decodeAndParse(base64Payload: String): ParsedKrc = parse(decodeBase64(base64Payload))

    fun parse(krcText: String): ParsedKrc {
        val normalized = krcText.replace("\r", "")
        val timedLines = mutableListOf<TimedLine>()
        var languageBase64: String? = null
        val fallbackLrcLines = mutableListOf<String>()

        for (raw in normalized.lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("[language:") && trimmed.endsWith("]")) {
                languageBase64 = trimmed.substring("[language:".length, trimmed.length - 1).trim()
                continue
            }
            val match = linePattern.matchEntire(trimmed)
            if (match == null) {
                if (lrcLinePattern.containsMatchIn(trimmed)) fallbackLrcLines += trimmed
                continue
            }
            val lineStart = match.groupValues[1].toLongOrNull() ?: continue
            val lineDuration = match.groupValues[2].toLongOrNull() ?: continue
            val body = match.groupValues[3]
            val markers = wordPattern.findAll(body).toList()
            val words = mutableListOf<WordSpan>()
            if (markers.isNotEmpty()) {
                for (i in markers.indices) {
                    val marker = markers[i]
                    val relStart = marker.groupValues[1].toLongOrNull() ?: continue
                    val rawDur = marker.groupValues[2].toLongOrNull() ?: 0L
                    val textEnd = markers.getOrNull(i + 1)?.range?.first ?: body.length
                    val text = body.substring(marker.range.last + 1, textEnd)
                    if (text.isNotEmpty()) {
                        // Preserve sung characters even when KRC encodes zero-duration syllabic splits.
                        val effectiveDur = if (rawDur > 0L) rawDur else if (text.isNotBlank()) 1L else 0L
                        words += WordSpan(lineStart + relStart, effectiveDur, text)
                    }
                }
            }
            val plain = wordPattern.replace(body, "").trim()
            timedLines += TimedLine(lineStart, lineDuration, plain, words)
        }

        if (timedLines.isEmpty() && fallbackLrcLines.isNotEmpty()) {
            return ParsedKrc(lineLyrics = fallbackLrcLines.joinToString("\n"))
        }

        val lineLyrics = timedLines.mapNotNull { line ->
            if (line.plainText.isBlank()) null else "${formatLrcTime(line.start)}${line.plainText}"
        }.joinToString("\n")

        val wordLyrics = timedLines.mapNotNull { line ->
            if (line.words.isEmpty() || line.plainText.isBlank()) null
            else {
                val tokens = line.words.joinToString("") { "(${it.absStart},${it.duration})${it.text}" }
                "[${line.start},${line.duration}]$tokens"
            }
        }.joinToString("\n")

        var translatedLyrics = ""
        var romanizedLyrics = ""
        var romanizedWordLyrics = ""

        if (!languageBase64.isNullOrBlank()) {
            val langJson = runCatching {
                val decoded = Base64.getDecoder().decode(languageBase64)
                JSONObject(String(decoded, Charsets.UTF_8))
            }.getOrNull()
            val tracks = langJson?.optJSONArray("content")
            if (tracks != null) {
                for (tIdx in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(tIdx) ?: continue
                    val type = track.optInt("type", -1)
                    val lyricContent = track.optJSONArray("lyricContent") ?: continue
                    when (type) {
                        1 -> if (translatedLyrics.isBlank()) {
                            val rows = mutableListOf<String>()
                            val limit = minOf(timedLines.size, lyricContent.length())
                            for (i in 0 until limit) {
                                val line = timedLines[i]
                                if (line.plainText.isBlank()) continue
                                val cell = lyricContent.optJSONArray(i) ?: continue
                                val joined = buildString {
                                    for (j in 0 until cell.length()) append(cell.optString(j))
                                }.trim()
                                if (isUsableKrcTranslation(joined)) {
                                    rows += "${formatLrcTime(line.start)}$joined"
                                }
                            }
                            if (rows.isNotEmpty()) translatedLyrics = rows.joinToString("\n")
                        }
                        0 -> if (romanizedLyrics.isBlank()) {
                            val lrcRows = mutableListOf<String>()
                            val wordRows = mutableListOf<String>()
                            val limit = minOf(timedLines.size, lyricContent.length())
                            for (i in 0 until limit) {
                                val line = timedLines[i]
                                if (line.plainText.isBlank()) continue
                                val cell = lyricContent.optJSONArray(i) ?: continue
                                val parts = buildList {
                                    for (j in 0 until cell.length()) add(cell.optString(j))
                                }
                                val joined = parts.joinToString("").replace(Regex("\\s+"), " ").trim()
                                if (joined.isNotBlank()) {
                                    lrcRows += "${formatLrcTime(line.start)}$joined"
                                    if (parts.size == line.words.size && line.words.isNotEmpty()) {
                                        val wordRow = line.words.indices.joinToString("") { idx ->
                                            val w = line.words[idx]
                                            "(${w.absStart},${w.duration})${parts[idx]}"
                                        }
                                        wordRows += "[${line.start},${line.duration}]$wordRow"
                                    }
                                }
                            }
                            if (lrcRows.isNotEmpty()) romanizedLyrics = lrcRows.joinToString("\n")
                            if (wordRows.isNotEmpty()) romanizedWordLyrics = wordRows.joinToString("\n")
                        }
                    }
                }
            }
        }

        return ParsedKrc(
            lineLyrics = lineLyrics,
            wordLyrics = wordLyrics,
            translatedLyrics = translatedLyrics,
            romanizedLyrics = romanizedLyrics,
            romanizedWordLyrics = romanizedWordLyrics,
        )
    }

    private fun isUsableKrcTranslation(text: String): Boolean {
        if (text.isBlank() || text == "//") return false
        return !text.contains("以下歌词翻译由") &&
            !text.contains("TME享有本翻译作品的著作权") &&
            !text.contains("QQ音乐享有本翻译作品的著作权")
    }

    private fun formatLrcTime(milliseconds: Long): String {
        val safe = milliseconds.coerceAtLeast(0L)
        val minutes = safe / 60_000L
        val seconds = (safe / 1_000L) % 60L
        val millis = safe % 1_000L
        return "[%02d:%02d.%03d]".format(Locale.US, minutes, seconds, millis)
    }
}
