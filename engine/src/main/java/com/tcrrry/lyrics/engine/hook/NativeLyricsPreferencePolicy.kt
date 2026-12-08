package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.engine.model.CustomLyricsSources

internal object NativeLyricsPreferencePolicy {
    fun refreshForNativeDocument(preferNative: Boolean, selectedSource: String?, preparedTiming: TtmlTimingMode?, preparing: Boolean): Boolean =
        preferNative || (selectedSource == null && !preparing && preparedTiming != TtmlTimingMode.WORD)
    fun preferNative(qualityFirst: Boolean, selectedSource: String?, nativeTtml: String? = null,
        hasCustomLyrics: Boolean = false): Boolean {
        if (LyricsSourceMenuPolicy.normalize(selectedSource) == LyricsSourceMenuPolicy.AMPP) return true
        if (selectedSource != null || hasCustomLyrics) return false
        if (nativeTtml != null && TtmlTimingPolicy.isExplicitlyUntimed(nativeTtml)) return false
        return qualityFirst || nativeTtml?.let(TtmlTimingPolicy::hasTimedWords) == true
    }
    /** Only automatic word-first matching can fall back to the original line document. */
    fun useNativeLineFallback(selectedSource: String?, nativeTtml: String?, candidateTtml: String?,
        hasCustomLyrics: Boolean = false): Boolean {
        if (selectedSource != null || hasCustomLyrics || nativeTtml == null || !hasContent(nativeTtml)) return false
        if (TtmlTimingPolicy.isExplicitlyUntimed(nativeTtml) &&
            candidateTtml != null &&
            !TtmlTimingPolicy.isExplicitlyUntimed(candidateTtml)
        ) {
            return false
        }
        return candidateTtml == null || !TtmlTimingPolicy.hasTimedWords(candidateTtml)
    }

    fun sourceRank(source: String?, sourceOrder: List<String>): Int {
        if (sourceOrder.isEmpty()) {
            return if (source == "APPLE_NATIVE" || LyricsSourceMenuPolicy.provider(source) == LyricsSourceMenuPolicy.AMPP) 0 else 1
        }
        val mapped = when (source) {
            "APPLE_NATIVE", LyricsSourceMenuPolicy.NATIVE -> LyricsSourceMenuPolicy.AMPP
            CustomLyricsSources.AM_LYRICS, LyricsSourceMenuPolicy.AUTHOR -> LyricsSourceMenuPolicy.AMPP
            else -> LyricsSourceMenuPolicy.provider(source)
        } ?: return Int.MAX_VALUE
        val index = sourceOrder.map(LyricsSourceMenuPolicy::normalize).indexOf(mapped)
        return if (index >= 0) index else Int.MAX_VALUE
    }

    fun preferNativeBeforeSearch(
        qualityFirst: Boolean,
        selectedSource: String?,
        nativeTtml: String?,
        hasCustomLyrics: Boolean,
        sourceOrder: List<String>,
    ): Boolean {
        if (sourceOrder.isEmpty()) return preferNative(qualityFirst, selectedSource, nativeTtml, hasCustomLyrics)
        if (LyricsSourceMenuPolicy.normalize(selectedSource) == LyricsSourceMenuPolicy.AMPP) return true
        if (selectedSource != null || hasCustomLyrics) return false
        if (nativeTtml != null && TtmlTimingPolicy.isExplicitlyUntimed(nativeTtml)) return false
        if (sourceRank("APPLE_NATIVE", sourceOrder) != 0) return false
        return qualityFirst || nativeTtml?.let(TtmlTimingPolicy::hasTimedWords) == true
    }

    fun nativeBeatsCandidate(
        qualityFirst: Boolean,
        selectedSource: String?,
        nativeTtml: String?,
        candidateSource: String?,
        candidateTtml: String?,
        hasCustomLyrics: Boolean,
        sourceOrder: List<String>,
    ): Boolean {
        if (nativeTtml == null || !hasContent(nativeTtml)) return false
        if (LyricsSourceMenuPolicy.normalize(selectedSource) == LyricsSourceMenuPolicy.AMPP) return true
        if (selectedSource != null || hasCustomLyrics) return false
        if (candidateTtml == null) return true
        if (TtmlTimingPolicy.isExplicitlyUntimed(nativeTtml) && !TtmlTimingPolicy.isExplicitlyUntimed(candidateTtml)) {
            return false
        }
        val nativeRank = sourceRank("APPLE_NATIVE", sourceOrder)
        val candidateRank = sourceRank(candidateSource, sourceOrder)
        if (qualityFirst) return nativeRank < candidateRank
        val nativeWord = TtmlTimingPolicy.hasTimedWords(nativeTtml)
        val candidateWord = TtmlTimingPolicy.hasTimedWords(candidateTtml)
        return if (nativeWord != candidateWord) nativeWord else nativeRank < candidateRank
    }

    fun refreshForNativeDocument(
        qualityFirst: Boolean,
        selectedSource: String?,
        nativeTtml: String?,
        hasCustomLyrics: Boolean,
        preparedSource: String?,
        preparedTiming: TtmlTimingMode?,
        preparing: Boolean,
        sourceOrder: List<String>,
    ): Boolean {
        if (selectedSource != null && LyricsSourceMenuPolicy.normalize(selectedSource) != LyricsSourceMenuPolicy.AMPP) return false
        if (hasCustomLyrics && LyricsSourceMenuPolicy.normalize(selectedSource) != LyricsSourceMenuPolicy.AMPP) return false
        if (preparedTiming != null && preparedSource == "APPLE_NATIVE") return false
        if (LyricsSourceMenuPolicy.normalize(selectedSource) == LyricsSourceMenuPolicy.AMPP) return true
        if (nativeTtml == null || !hasContent(nativeTtml)) return false
        if (TtmlTimingPolicy.isExplicitlyUntimed(nativeTtml)) return false
        if (preparedTiming != null) {
            val nativeRank = sourceRank("APPLE_NATIVE", sourceOrder)
            val preparedRank = sourceRank(preparedSource, sourceOrder)
            if (qualityFirst) return nativeRank < preparedRank
            val nativeWord = TtmlTimingPolicy.hasTimedWords(nativeTtml)
            val preparedWord = preparedTiming == TtmlTimingMode.WORD
            return if (nativeWord != preparedWord) nativeWord else nativeRank < preparedRank
        }
        return false
    }

    fun retainsExisting(qualityFirst: Boolean, previousSource: String, previousTtml: String,
        incomingSource: String?, incomingTtml: String?, sourceOrder: List<String>): Boolean {
        if (incomingTtml == null || !hasContent(incomingTtml)) return true
        if (!qualityFirst) {
            val oldWord = TtmlTimingPolicy.hasTimedWords(previousTtml)
            val newWord = TtmlTimingPolicy.hasTimedWords(incomingTtml)
            if (oldWord != newWord) return oldWord
        }
        return sourceRank(previousSource, sourceOrder) < sourceRank(incomingSource, sourceOrder)
    }

    private val paragraph = Regex("(?is)<p\\b[^>]*>(.*?)</p\\s*>")
    private val markup = Regex("<[^>]+>")
    fun hasContent(ttml: String): Boolean = paragraph.findAll(ttml).any {
        markup.replace(it.groupValues[1], "").any(Char::isLetterOrDigit)
    }
}
