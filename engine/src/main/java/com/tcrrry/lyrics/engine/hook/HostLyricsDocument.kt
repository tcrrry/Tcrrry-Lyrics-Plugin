package com.tcrrry.lyrics.engine.hook

/** A copied host result; no host/native pointers or preferences are retained. */
internal data class HostLyricsDocument(val id: Long, val ttml: String, val source: String?, val explicit: Boolean,
    val standalone: Boolean = false) {
    fun pinned(selected: String?): Boolean = explicit && (!standalone || selected == null ||
        LyricsSourceMenuPolicy.normalize(selected) == LyricsSourceMenuPolicy.AMPP)

    val provenance: String get() = "ampp:" + (source ?: "unknown")

    private data class Decision(val candidate: String?, val xml: String,
        val quality: Boolean, val order: List<String>, val wins: Boolean)
    @Volatile private var decision: Decision? = null

    fun wins(enabled: Boolean, selected: String?, candidate: String?, candidateTtml: String?,
        qualityFirst: Boolean, order: List<String>): Boolean {
        if (!enabled || pinned(selected)) return true
        if (selected != null) return LyricsSourceMenuPolicy.normalize(selected) == LyricsSourceMenuPolicy.AMPP
        if (candidateTtml == null || LyricsSourceMenuPolicy.provider(candidate) == LyricsSourceMenuPolicy.AMPP) return true
        decision?.let {
            if (it.candidate == candidate && it.quality == qualityFirst && it.order == order &&
                it.xml == candidateTtml) return it.wins
        }
        return NativeLyricsPreferencePolicy.nativeBeatsCandidate(qualityFirst, null, ttml,
            candidate, candidateTtml, false, order).also {
            decision = Decision(candidate, candidateTtml, qualityFirst, order.toList(), it)
        }
    }
}
