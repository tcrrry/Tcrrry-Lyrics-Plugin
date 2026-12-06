package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter
import java.text.Normalizer

/** Exact text and mutually unique nearby times; never replace the primary word-timed body. */
internal object CrossSourceAuxiliary {
    private data class Row(val start: Long, val text: String, val key: String, val raw: String, val index: Int)
    private val paragraphs = Regex("(?is)<p\\b([^>]*)>(.*?)</p\\s*>")
    private val tags = Regex("<[^>]+>")
    private fun normalized(text: String) = com.tcrrry.lyrics.engine.lyrics.ChineseTextKey.of(Normalizer.normalize(text, Normalizer.Form.NFKC).filterNot(Char::isWhitespace))
    private fun time(text: String): Long? = runCatching {
        if (text.endsWith("ms")) return@runCatching text.dropLast(2).toDouble().toLong()
        if (text.endsWith("s")) return@runCatching (text.dropLast(1).toDouble() * 1000).toLong()
        (text.split(':').fold(0.0) { value, part -> value * 60 + part.toDouble() } * 1000).toLong()
    }.getOrNull()
    private fun rows(ttml: String) = paragraphs.findAll(ttml).mapIndexedNotNull { index, match ->
        val begin = Regex("\\bbegin\\s*=\\s*[\"']([^\"']+)").find(match.groupValues[1])?.groupValues?.get(1)
        // Native Word TTML can carry timings only on its child spans.
        val start = begin?.let(::time) ?: NativeLyricsTimedWords.parse(match.groupValues[2])?.words?.firstOrNull()?.first
            ?: return@mapIndexedNotNull null
        val key = Regex("\\bitunes:key\\s*=\\s*[\"']([^\"']+)").find(match.groupValues[1])?.groupValues?.get(1).orEmpty()
        val text = LyricsAuxiliaryText.plain(tags.replace(match.groupValues[2], ""))
        Row(start, normalized(text), key, text, index)
    }.toList()
    private fun track(ttml: String, name: String): Map<String, String> {
        val block = Regex("(?is)<$name\\b[^>]*>(.*?)</$name>").find(ttml)?.groupValues?.get(1) ?: return emptyMap()
        return Regex("(?is)<text for=[\"']([^\"']+)[\"']>(.*?)</text>").findAll(block).associate {
            it.groupValues[1] to it.groupValues[2].replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        }
    }
    fun dictionary(context: android.content.Context, id: Long, primary: String): String {
        val original = rows(primary)
        if (original.isEmpty()) return primary
        val lyrics = original.joinToString("\n") {
            val time = java.lang.String.format(java.util.Locale.US, "[%02d:%02d.%03d]", it.start / 60000, it.start / 1000 % 60, it.start % 1000)
            time + it.raw
        }
        val existing=track(primary,"transliteration")
        val nativeReadings=original.mapNotNull { row -> existing[row.key]?.takeIf(String::isNotBlank)?.let { reading ->
            java.lang.String.format(java.util.Locale.US,"[%02d:%02d.%03d]%s",row.start/60000,row.start/1000%60,row.start%1000,reading)
        } }.joinToString("\n")
        var source = DirectLyricsRepository.Result(lyrics = lyrics,romanizedLyrics=nativeReadings)
        source = com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.fill(context, id, source)
        if (context.pluginPreferences("japanese_pronunciation", android.content.Context.MODE_PRIVATE).getBoolean("enabled", true))
            source = com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.fill(source)
        // Read back the generated LRC directly. A TTML round-trip can drop empty
        // rows or re-group timestamps, which must not shift the native row keys.
        val readings = DesktopLyricsTtmlConverter.pronunciationEntries(source).groupBy { it.first }
        val values = original.mapNotNull { row ->
            readings[row.start]?.map { it.second }?.distinct()?.singleOrNull()?.let { row.index to it }
        }.toMap()
        return TtmlSubtitleTrack.attachPronunciation(primary, values) ?: primary
    }

    fun enrichFromTtml(primary: String, previous: String): String {
        val target = rows(primary)
        val old = rows(previous)
        val translated = TtmlSubtitleTrack.subtitleValues(previous)
        val readings = TtmlSubtitleTrack.subtitleValues(previous, true)
        val pairs = target.mapNotNull { row ->
            val other = old.singleOrNull { it.text == row.text && row.text.isNotBlank() &&
                kotlin.math.abs(it.start - row.start) <= 1200L } ?: return@mapNotNull null
            if (target.count { it.text == other.text && kotlin.math.abs(it.start - other.start) <= 1200L } != 1)
                return@mapNotNull null
            row.index to other.index
        }
        val ordered = pairs.filter { (a, b) -> pairs.none { (c, d) -> (c < a && d > b) || (c > a && d < b) } }
        var result = TtmlSubtitleTrack.attach(primary, ordered.mapNotNull { (a, b) -> translated[b]?.let { a to it } }.toMap()) ?: primary
        result = TtmlSubtitleTrack.attachPronunciation(result, ordered.mapNotNull { (a, b) -> readings[b]?.let { a to it } }.toMap()) ?: result
        if (result != primary) {
            val current = TtmlAuxiliaryOrigins.read(primary) ?: TtmlAuxiliaryOrigins.original(AutoLyricsCachePolicy.readSource(primary).orEmpty(), primary)
            val old = TtmlAuxiliaryOrigins.read(previous) ?: TtmlAuxiliaryOrigins.original(AutoLyricsCachePolicy.readSource(previous).orEmpty(), previous)
            val addedTranslation = TtmlSubtitleTrack.subtitleValues(result).keys - TtmlSubtitleTrack.subtitleValues(primary).keys
            val addedReading = TtmlSubtitleTrack.subtitleValues(result, true).keys - TtmlSubtitleTrack.subtitleValues(primary, true).keys
            result = current.copy(
                translation = current.translation + if (addedTranslation.isNotEmpty()) old.translation else emptySet(),
                pronunciation = current.pronunciation + if (addedReading.isNotEmpty()) old.pronunciation else emptySet()
            ).attach(result)
        }
        return result
    }

    fun enrich(primary: String, source: DirectLyricsRepository.Result): String {
        val supplement = DesktopLyricsTtmlConverter.convert(source) ?: return primary
        val targetRows = rows(primary); val otherRows = rows(supplement)
        val translations = track(supplement, "translation"); val pronunciation = track(supplement, "transliteration")
        fun nearby(left: Row, right: Row) = left.text.isNotBlank() && left.text == right.text &&
            kotlin.math.abs(left.start - right.start) <= 1200L
        // A chorus can repeat minutes later without ambiguity. Reject only when
        // either occurrence could map to more than one nearby row, or order crosses.
        val pairs = targetRows.mapIndexedNotNull { index, row ->
            val other = otherRows.indices.singleOrNull { nearby(row, otherRows[it]) } ?: return@mapIndexedNotNull null
            if (targetRows.count { nearby(it, otherRows[other]) } != 1) return@mapIndexedNotNull null
            index to other
        }
        val matched = pairs.filter { (index, other) -> pairs.none { (i, o) ->
            (i < index && o > other) || (i > index && o < other)
        } }.associate { (index, other) -> index to otherRows[other].key }
        // A Chinese platform pronunciation track already identifies one syllable per Han glyph.
        // Do not require enabling the offline dictionary to annotate that existing provider track.
        val japaneseRoot=TtmlOriginalLanguage.read(primary)?.startsWith("ja",true)==true
        if(!japaneseRoot && source.source in setOf("QQ音乐","网易云音乐") &&
            otherRows.any { Regex("[\\p{IsHan}]").containsMatchIn(it.raw) } &&
            otherRows.none { Regex("[ぁ-ゖァ-ヺ가-힣]").containsMatchIn(it.raw) }) {
            com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.rememberChineseProviderRows(
                targetRows.map { it.start to it.raw },
                matched.mapNotNull { (index,key) -> pronunciation[key]?.takeIf(String::isNotBlank)?.let {
                    targetRows[index].start to LyricsAuxiliaryText.plain(it)
                } })
        }
        var result = TtmlSubtitleTrack.attach(primary, matched.mapNotNull { (index, key) -> translations[key]?.let { targetRows[index].index to it } }.toMap()) ?: primary
        result = TtmlSubtitleTrack.attachPronunciation(result, matched.mapNotNull { (index, key) -> pronunciation[key]?.let { targetRows[index].index to it } }.toMap()) ?: result
        return result
    }
}
