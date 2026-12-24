package com.tcrrry.lyrics.engine.hook

/** Native Word parsing can discard metadata text; match intact TTML tracks safely. */
internal class NativeSubtitleLookup(ttml: String) {
    data class Tracks(val pronunciation: String?, val translation: String?)
    private fun normalize(value: String): String = LyricsAuxiliaryText.plain(value)
        .replace(Regex("[\\s\\u00a0]+"), "")
        .let(com.tcrrry.lyrics.engine.lyrics.ChineseTextKey::of)
    private val byOriginal: Map<String, Tracks> by lazy { index(ttml) }
    val hasPronunciation: Boolean
    val hasTranslation: Boolean
    private val pronunciation = TtmlSubtitleTrack.subtitleValues(ttml, true)
    private val translation = TtmlSubtitleTrack.subtitleValues(ttml)
    init {
        hasPronunciation = pronunciation.values.any { normalize(it).isNotBlank() }
        hasTranslation = translation.values.any { normalize(it).isNotBlank() }
    }
    // Opening the menu only needs availability, not a per-line text index.
    private fun index(xml: String): Map<String, Tracks> {
        if (!hasPronunciation && !hasTranslation) return emptyMap()
        val paragraphs = Regex("(?is)<p\\b[^>]*>(.*?)</p\\s*>").findAll(xml).take(1000)
        return paragraphs.mapIndexed { index, paragraph ->
            normalize(paragraph.groupValues[1]) to Tracks(pronunciation[index]?.let(LyricsAuxiliaryText::plain),
                translation[index]?.let(LyricsAuxiliaryText::plain))
        }.groupBy({ it.first }, { it.second }).mapValues { (_, tracks) ->
            // Repeated originals may have different readings or translations. Never guess.
            Tracks(tracks.map { it.pronunciation }.distinct().singleOrNull(),
                tracks.map { it.translation }.distinct().singleOrNull())
        }.filterKeys(String::isNotBlank)
    }
    fun forOriginal(original: String): Tracks? = byOriginal[normalize(original)]
}
