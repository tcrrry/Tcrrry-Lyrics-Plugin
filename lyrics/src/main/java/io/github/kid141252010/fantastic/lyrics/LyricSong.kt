package com.tcrrry.lyrics.lyrickt

/**
 * A parsed lyric document in audio-timeline milliseconds.
 *
 * [LyricLine.main] is the primary voice and [LyricLine.background] is the
 * Apple-style XBG voice belonging to the same line. Original word and paragraph
 * timings are retained so a renderer can implement pre-entry and tail behavior
 * without reconstructing them from display timings.
 */
public data class LyricSong(
    val timing: String = "None",
    val duration: Long = 0,
    val lines: List<LyricLine> = emptyList(),
    val credits: List<String> = emptyList(),
    val audioOffsets: Map<String, Long> = emptyMap(),
    val translationAutomatic: Boolean = false,
    val pronunciationAutomatic: Boolean = false,
    val language: String = "",
    val agents: Map<String, LyricAgent> = emptyMap(),
)

public data class LyricLine(
    val begin: Long,
    val end: Long,
    val main: LyricVoice,
    val background: LyricVoice = LyricVoice(),
    val duetRightAligned: Boolean? = null,
    val narrow: Boolean = false,
    val paragraphBegin: Long? = null,
    val paragraphEnd: Long? = null,
    /** Stable Apple TTML line key when one was present in the source. */
    val key: String? = null,
    /** Apple TTML agent identity such as a singer or group id. */
    val agent: String? = null,
)

public data class LyricVoice(
    val text: String = "",
    val tokens: List<LyricToken> = emptyList(),
    val translation: String = "",
    val pronunciation: String = "",
    /** Explicit voice-container timing when supplied by the input, in milliseconds. */
    val begin: Long? = null,
    val end: Long? = null,
    val agent: String? = null,
    /** Renders this voice as an instant full-line glowing highlight without word-by-word sweep. */
    val fullLineGlow: Boolean = false,
    /** Uptime deadline until which a freshly injected full-line glow stays brightly illuminated. */
    val freshHighlightUntilUptimeMs: Long = 0L,
    /** Uptime timestamp when this sub-lyric arrived so the row can play a one-shot entrance animation. */
    val entranceAtUptimeMs: Long = 0L,
)

public data class LyricToken(
    val begin: Long,
    val end: Long,
    val text: String,
    val spaceAfter: Boolean = false,
    val pronunciation: String = "",
    val ruby: List<LyricRuby> = emptyList(),
    val kanaRuby: List<LyricKanaRuby> = emptyList(),
) {
    public val isTimed: Boolean get() = begin != 0L || end != 0L
}

public data class LyricKanaRuby(
    val start: Int,
    val end: Int,
    val text: String,
)

public data class LyricRuby(
    val text: String,
    val begin: Long? = null,
    val end: Long? = null,
)

public data class LyricAgent(
    val type: String = "",
    val name: String = "",
)

public enum class LyricLineSlot(public val key: String) {
    PRONUNCIATION("pronunciation"),
    MAIN("main"),
    KANA("kana"),
    TRANSLATION("translation");

    public companion object {
        public val DEFAULT_ORDER: List<LyricLineSlot> = listOf(PRONUNCIATION, MAIN, KANA, TRANSLATION)

        public fun normalize(raw: List<LyricLineSlot>): List<LyricLineSlot> {
            val seen = LinkedHashSet<LyricLineSlot>(entries.size)
            raw.forEach { seen += it }
            DEFAULT_ORDER.forEach { seen += it }
            return seen.toList()
        }

        public fun fromKey(key: String): LyricLineSlot? = entries.firstOrNull { it.key == key }
    }
}
