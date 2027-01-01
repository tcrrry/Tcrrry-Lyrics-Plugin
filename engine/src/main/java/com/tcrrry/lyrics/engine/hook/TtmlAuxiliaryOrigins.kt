package com.tcrrry.lyrics.engine.hook

/** Facts about the auxiliary rows on this exact document, independent of primary lyric source. */
internal data class TtmlAuxiliaryOrigins(val translation: Set<String> = emptySet(), val pronunciation: Set<String> = emptySet()) {
    fun marker() = "<!--tcrrry-aux-v1 translation=${translation.sorted().joinToString(",")} pronunciation=${pronunciation.sorted().joinToString(",")}-->"
    fun attach(ttml: String): String {
        val clean = ttml.replace(pattern, "")
        return if (clean.startsWith("<?xml")) clean.replaceFirst("?>", "?>${marker()}") else marker() + clean
    }
    fun detail(): String = (translation.mapNotNull { when (it) {
        "native" -> "原生译文"; "author" -> "AM-Lyrics 译文"; "custom" -> "自带译文"; "source" -> "来源自带译文"; "offline" -> "机翻译文"; "api" -> "API 译文"
        "ampp:amll-ttml-db" -> "AMLL TTML 库 译文"; "ampp:lunabeat-ttml-hub" -> "Lunabeat 译文"
        "ampp:qq-music" -> "AM++ · QQ音乐 译文"
        "ampp:netease-music" -> "AM++ · 网易云音乐 译文"
        AuxiliarySourcePreference.AMPP -> "AM++ 译文"
        "QQ音乐", "网易云音乐", "酷狗音乐" -> "$it 译文"; else -> null
    } } + pronunciation.mapNotNull { when (it) {
        "native" -> "原生发音"; "author" -> "AM-Lyrics 发音"; "custom" -> "自带发音"; "source" -> "来源自带发音"; "dictionary" -> "离线注音"
        "ampp:amll-ttml-db" -> "AMLL TTML 库 发音"; "ampp:lunabeat-ttml-hub" -> "Lunabeat 发音"
        "ampp:qq-music" -> "AM++ · QQ音乐 发音"
        "ampp:netease-music" -> "AM++ · 网易云音乐 发音"
        AuxiliarySourcePreference.AMPP -> "AM++ 发音"
        "QQ音乐", "网易云音乐", "酷狗音乐" -> "$it 发音"; else -> null
    } }).joinToString(" · ")
    companion object {
        private val pattern = Regex("<!--tcrrry-aux-v1 translation=([^ ]*) pronunciation=([^ ]*)-->")
        private val inlineRolePattern = Regex("""(?i)\bttm:role\s*=\s*["']x-(?:translation|roman)["']""")
        internal fun normalizeForAuxiliaryPipeline(ttml: String): String {
            if (!inlineRolePattern.containsMatchIn(ttml)) return ttml
            val withMetadata = if (Regex("""(?is)<metadata\b""").containsMatchIn(ttml)) {
                ttml
            } else {
                val headTag = Regex("""(?is)<head\b[^>]*>""").find(ttml)
                if (headTag != null) {
                    ttml.substring(0, headTag.range.last + 1) + "<metadata></metadata>" + ttml.substring(headTag.range.last + 1)
                } else {
                    val bodyStart = Regex("""(?is)<body\b""").find(ttml)?.range?.first ?: return ttml
                    ttml.substring(0, bodyStart) + "<head><metadata></metadata></head>" + ttml.substring(bodyStart)
                }
            }
            val converted = com.tcrrry.lyrics.engine.lyrics.AmllTtmlFormatConverter.toAppleFormat(withMetadata)
            return if (converted.converted) TtmlOriginalLanguage.preserve(ttml, converted.ttml) else ttml
        }
        fun read(ttml: String): TtmlAuxiliaryOrigins? = pattern.find(ttml.take(2048))?.let {
            TtmlAuxiliaryOrigins(it.groupValues[1].split(',').filter(String::isNotBlank).toSet(),
                it.groupValues[2].split(',').filter(String::isNotBlank).toSet())
        }
        fun originTagForHostProvenance(provenance: String?): String = when {
            provenance == "APPLE_NATIVE" || provenance == LyricsSourceMenuPolicy.NATIVE || provenance == "ampp:am-native" -> "native"
            provenance == com.tcrrry.lyrics.engine.model.CustomLyricsSources.AM_LYRICS || provenance == "ampp:am-lyrics" -> "author"
            provenance == "ampp:amll-ttml-db" -> "ampp:amll-ttml-db"
            provenance == "ampp:lunabeat-ttml-hub" -> "ampp:lunabeat-ttml-hub"
            provenance == "ampp:manual" || provenance == "manual" -> "custom"
            provenance?.startsWith("ampp:") == true -> provenance
            else -> AuxiliarySourcePreference.AMPP
        }

        fun amppOriginCaption(tag: String, fallbackApplied: String? = null): String? = when {
            tag == "native" || tag == "ampp:am-native" -> "AM++ · 原生"
            tag == "author" || tag == "ampp:am-lyrics" -> "AM++ · AM-Lyrics"
            tag == "ampp:amll-ttml-db" -> "AM++ · AMLL TTML 库"
            tag == "ampp:lunabeat-ttml-hub" -> "AM++ · Lunabeat"
            tag == "custom" || tag == "ampp:manual" -> {
                val appliedCaption = fallbackApplied?.takeIf {
                    it != "ampp:manual" && LyricsSourceMenuPolicy.provider(it) == LyricsSourceMenuPolicy.AMPP
                }?.let(LyricsSourceMenuPolicy::caption)?.takeIf { it != LyricsSourceMenuPolicy.AMPP }
                appliedCaption ?: "AM++ · 自定义 TTML"
            }
            tag == AuxiliarySourcePreference.AMPP -> {
                fallbackApplied?.takeIf {
                    LyricsSourceMenuPolicy.provider(it) == LyricsSourceMenuPolicy.AMPP
                }?.let(LyricsSourceMenuPolicy::caption) ?: LyricsSourceMenuPolicy.AMPP
            }
            tag.startsWith("ampp:") -> LyricsSourceMenuPolicy.caption(tag)
            else -> null
        }

        fun original(source: String, ttml: String): TtmlAuxiliaryOrigins {
            val normalized = normalizeForAuxiliaryPipeline(ttml)
            val origin = when {
                source == "APPLE_NATIVE" || source == LyricsSourceMenuPolicy.NATIVE || source == "ampp:am-native" -> "native"
                source == com.tcrrry.lyrics.engine.model.CustomLyricsSources.AM_LYRICS || source == "ampp:am-lyrics" -> "author"
                source == "ampp:amll-ttml-db" -> "ampp:amll-ttml-db"
                source == "ampp:lunabeat-ttml-hub" -> "ampp:lunabeat-ttml-hub"
                source == "ampp:manual" || source == "manual" || source == LyricsSourceMenuPolicy.AMPP -> "custom"
                source.startsWith("ampp:") -> source
                source.removePrefix("${com.tcrrry.lyrics.engine.model.CustomLyricsSources.DESKTOP_LYRICS}:") in AuxiliarySourcePreference.PLATFORM_SOURCES ->
                    source.removePrefix("${com.tcrrry.lyrics.engine.model.CustomLyricsSources.DESKTOP_LYRICS}:")
                else -> "source"
            }
            return TtmlAuxiliaryOrigins(
                if (TtmlSubtitleTrack.subtitleValues(normalized).isNotEmpty()) setOf(origin) else emptySet(),
                if (TtmlSubtitleTrack.subtitleValues(normalized, true).isNotEmpty()) setOf(origin) else emptySet())
        }
    }
}

/** Keep the source language when exposing auxiliary tracks uses a synthetic ko root. */
internal object TtmlOriginalLanguage {
    private val marker=Regex("<!--tcrrry-source-language-v1 ([A-Za-z0-9-]+)-->")
    private val root=Regex("""(?is)<tt\b[^>]*\bxml:lang\s*=\s*["']([A-Za-z0-9-]+)["']""")
    fun read(ttml:String):String? = marker.find(ttml.take(2048))?.groupValues?.get(1)
        ?: root.find(ttml)?.groupValues?.get(1)
    fun preserve(original:String,rendered:String):String {
        if(marker.containsMatchIn(rendered.take(2048))) return rendered
        val language=read(original) ?: return rendered
        val comment="<!--tcrrry-source-language-v1 $language-->"
        return if(rendered.startsWith("<?xml")) rendered.replaceFirst("?>","?>$comment") else comment+rendered
    }
}
