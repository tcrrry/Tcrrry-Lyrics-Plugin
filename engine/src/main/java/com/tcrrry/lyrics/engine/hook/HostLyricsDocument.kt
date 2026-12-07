package com.tcrrry.lyrics.engine.hook

/** A copied host result; no host/native pointers or preferences are retained. */
internal data class HostLyricsDocument(val id: Long, val ttml: String, val source: String?, val explicit: Boolean) {
    val provenance: String get() = "ampp:" + (source ?: "unknown")

    fun wins(enabled: Boolean, selected: String?, candidate: String?, candidateTtml: String?,
        qualityFirst: Boolean, order: List<String>): Boolean {
        if (!enabled || explicit) return true
        if (selected != null) return LyricsSourceMenuPolicy.normalize(selected) == LyricsSourceMenuPolicy.AMPP
        if (candidateTtml == null || LyricsSourceMenuPolicy.provider(candidate) == LyricsSourceMenuPolicy.AMPP) return true
        return NativeLyricsPreferencePolicy.nativeBeatsCandidate(qualityFirst, null, ttml,
            candidate, candidateTtml, false, order)
    }
}
