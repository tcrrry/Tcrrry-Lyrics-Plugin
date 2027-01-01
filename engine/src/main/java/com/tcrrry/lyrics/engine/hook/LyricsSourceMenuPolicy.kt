package com.tcrrry.lyrics.engine.hook

/** Only the displayed recording's applied source describes the active lyrics. */
internal object LyricsSourceMenuPolicy {
    const val AMPP = "AM++"
    const val NATIVE = "Apple Music 原生"
    const val AUTHOR = "AM++ 作者整理库"
    const val LRCLIB = "LRCLIB"
    val thirdPartySources = listOf("QQ音乐", "网易云音乐", "酷狗音乐")
    val allThirdPartySources = thirdPartySources + listOf(LRCLIB)
    val sources = thirdPartySources + listOf(AMPP)
    val selectableSources = sources + listOf(LRCLIB)
    fun normalize(source: String?): String? = when (source) {
        NATIVE, AUTHOR, "AM-Lyrics", "AM++ · AM-Lyrics", AMPP -> AMPP
        else -> source
    }
    fun provider(applied: String?): String? = when (applied) {
        "APPLE_NATIVE", NATIVE, AUTHOR, "AM-Lyrics", "AM++ · AM-Lyrics", AMPP -> AMPP
        com.tcrrry.lyrics.engine.model.CustomLyricsSources.AM_LYRICS -> AMPP
        else -> if (applied?.startsWith("ampp:") == true) AMPP else applied?.takeIf { it.startsWith("desktop-lyrics:") }
            ?.substringAfter(':')?.takeIf { it in allThirdPartySources }
    }
    fun next(applied: String?, selected: String?, order: List<String> = sources): String {
        val list = if (order.isEmpty()) sources else order
        val current = normalize(selected)?.takeIf { it in list } ?: provider(applied)?.takeIf { it in list }
        return list[(list.indexOf(current) + 1) % list.size]
    }
    fun cycleOrder(applied: String?, selected: String?, order: List<String> = sources): List<String> {
        val list = if (order.isEmpty()) sources else order
        val first = list.indexOf(next(applied, selected, list))
        return list.drop(first) + list.take(first)
    }
    fun caption(applied: String?): String = when (applied) {
        "APPLE_NATIVE", NATIVE, "ampp:am-native" -> "AM++ · 原生"
        com.tcrrry.lyrics.engine.model.CustomLyricsSources.AM_LYRICS, "ampp:am-lyrics" -> "AM++ · AM-Lyrics"
        "ampp:amll-ttml-db" -> "AM++ · AMLL TTML 库"
        "ampp:lunabeat-ttml-hub" -> "AM++ · Lunabeat"
        "ampp:qq-music" -> "AM++ · QQ音乐"
        "ampp:netease-music" -> "AM++ · 网易云音乐"
        "ampp:manual" -> "AM++ · 自定义 TTML"
        else -> if (applied?.startsWith("ampp:") == true) "AM++" else provider(applied) ?: when (applied) {
            "manual" -> "手动歌词"
            "automatic-cache" -> "缓存来源未记录"
            com.tcrrry.lyrics.engine.model.CustomLyricsSources.AMLL -> "AMLL TTML 库"
            com.tcrrry.lyrics.engine.model.CustomLyricsSources.LUNABEAT -> "Lunabeat 歌词库"
            else -> "来源尚未确认"
        }
    }
    fun canAct(menuSongId: Long, currentSongId: Long?): Boolean = menuSongId > 0 && menuSongId == currentSongId

    /**
     * Keep the 4-tab picker clean on well-covered tracks, and surface LRCLIB whenever
     * regular timed-lyrics coverage is scarce (<= 1 timed source across AM++ and the 3 Chinese sources).
     */
    fun shouldShowLrcLibFallback(
        usingLrcLib: Boolean,
        loadingSources: Boolean,
        amHasTimed: Boolean,
        thirdPartyTimedSources: Int,
    ): Boolean {
        if (usingLrcLib) return true
        if (loadingSources) return false
        val timedTotal = (if (amHasTimed) 1 else 0) + thirdPartyTimedSources.coerceAtLeast(0)
        return timedTotal <= 1
    }
}
