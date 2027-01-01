package com.tcrrry.lyrics.engine.lyrics
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.content.Context
import com.tcrrry.lyrics.engine.hook.LyricsSourceMenuPolicy
import com.tcrrry.lyrics.lyrickt.LyricLineSlot
import org.json.JSONArray

/** Independent Tcrrry settings; deliberately outside upstream ModuleSettings. */
internal object LyricsPreference {
    val defaultSourceOrder: List<String> = listOf(
        LyricsSourceMenuPolicy.AMPP,
        "网易云音乐",
        "QQ音乐",
        "酷狗音乐",
    )

    private fun prefs(context: Context) = context.pluginPreferences("tcrrry_lyrics_policy", Context.MODE_PRIVATE)
    fun qualityFirst(context: Context) = prefs(context).getBoolean("quality_first", false)
    fun lyricsReplacementEnabled(context: Context) = prefs(context).getBoolean("lyrics_replacement_enabled", true)
    fun updateLyricsReplacementEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("lyrics_replacement_enabled", enabled)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun smoothShortUnits(context: Context) = prefs(context).getBoolean("smooth_short_units", true)
    fun rubyPronunciation(context: Context) = prefs(context).getBoolean("ruby_pronunciation", false)
    fun lyricContrast(context: Context) = prefs(context).getInt("lyric_contrast", 80).coerceIn(0, 100)
    fun updateLyricContrast(context: Context, percent: Int) {
        prefs(context).edit().putInt("lyric_contrast", percent.coerceIn(0, 100)).apply()
    }
    fun pronunciationBrightness(context: Context) = prefs(context).getInt("pronunciation_brightness", 60).coerceIn(0, 100)
    fun translationBrightness(context: Context) = prefs(context).getInt("translation_brightness", 70).coerceIn(0, 100)
    const val DEFAULT_HIGHLIGHT_BRIGHTNESS = 94
    const val DEFAULT_BASE_BRIGHTNESS = 10
    const val DEFAULT_AUXILIARY_BRIGHTNESS = 25
    fun highlightBrightness(context: Context) = prefs(context).getInt("body_highlight_brightness", DEFAULT_HIGHLIGHT_BRIGHTNESS).coerceIn(0, 100)
    fun baseBrightness(context: Context): Int {
        val saved = prefs(context)
        val inherited = if (saved.contains("lyric_contrast")) 60 - lyricContrast(context) / 2 else DEFAULT_BASE_BRIGHTNESS
        return saved.getInt("body_base_brightness", inherited).coerceIn(0, 100)
    }
    fun auxiliaryBrightness(context: Context): Int {
        val saved = prefs(context)
        if (saved.contains("auxiliary_text_brightness")) {
            return saved.getInt("auxiliary_text_brightness", DEFAULT_AUXILIARY_BRIGHTNESS).coerceIn(0, 100)
        }
        val old = listOf("pronunciation_brightness", "translation_brightness").filter(saved::contains)
        val inherited = if (old.isEmpty()) DEFAULT_AUXILIARY_BRIGHTNESS else
            old.map { saved.getInt(it, DEFAULT_AUXILIARY_BRIGHTNESS).coerceIn(0, 100) }.average().toInt()
        return saved.getInt("auxiliary_text_brightness", inherited).coerceIn(0, 100)
    }
    fun updateHighlightBrightness(context: Context, percent: Int) { prefs(context).edit().putInt("body_highlight_brightness", percent.coerceIn(0,100)).apply() }
    fun updateBaseBrightness(context: Context, percent: Int) { prefs(context).edit().putInt("body_base_brightness", percent.coerceIn(0,100)).apply() }
    fun updateAuxiliaryBrightness(context: Context, percent: Int) { prefs(context).edit().putInt("auxiliary_text_brightness", percent.coerceIn(0,100)).apply() }
    enum class BrightnessChannel(val label: String, val key: String, val midpoint: Int) {
        HIGHLIGHT("已唱正文", "body_highlight_brightness", DEFAULT_HIGHLIGHT_BRIGHTNESS),
        BASE("待唱正文", "body_base_brightness", DEFAULT_BASE_BRIGHTNESS),
        AUXILIARY("发音与译文", "auxiliary_text_brightness", DEFAULT_AUXILIARY_BRIGHTNESS);

        fun progress(context: Context): Int {
            val absolute = when (this) {
                HIGHLIGHT -> highlightBrightness(context)
                BASE -> baseBrightness(context)
                AUXILIARY -> auxiliaryBrightness(context)
            }
            val inferred = if (absolute <= midpoint) (absolute * 50 + midpoint / 2) / midpoint
                else 50 + ((absolute - midpoint) * 50 + (100 - midpoint) / 2) / (100 - midpoint)
            return prefs(context).getInt(key + "_slider", inferred).coerceIn(0, 100)
        }

        fun save(context: Context, progress: Int) {
            val level = progress.coerceIn(0, 100)
            val absolute = if (level <= 50) (level * midpoint + 25) / 50
                else midpoint + ((level - 50) * (100 - midpoint) + 25) / 50
            prefs(context).edit().putInt(key, absolute).putInt(key + "_slider", level).apply()
        }
    }
    fun resetTextBrightness(context: Context) {
        prefs(context).edit().putInt("body_highlight_brightness", DEFAULT_HIGHLIGHT_BRIGHTNESS)
            .putInt("body_base_brightness", DEFAULT_BASE_BRIGHTNESS)
            .putInt("auxiliary_text_brightness", DEFAULT_AUXILIARY_BRIGHTNESS)
            .apply { BrightnessChannel.values().forEach { remove(it.key + "_slider") } }.apply()
    }
    fun updatePronunciationBrightness(context: Context, percent: Int) {
        prefs(context).edit().putInt("pronunciation_brightness", percent.coerceIn(0, 100)).apply()
    }
    fun updateTranslationBrightness(context: Context, percent: Int) {
        prefs(context).edit().putInt("translation_brightness", percent.coerceIn(0, 100)).apply()
    }
    const val MIN_HORIZONTAL_MARGIN_DP = 12
    const val MAX_HORIZONTAL_MARGIN_DP = 36
    const val DEFAULT_HORIZONTAL_MARGIN_DP = 26

    fun customHorizontalMarginEnabled(context: Context): Boolean =
        prefs(context).getBoolean("lyric_horizontal_margin_enabled", false)

    fun updateCustomHorizontalMarginEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("lyric_horizontal_margin_enabled", enabled).apply()
    }

    fun horizontalMarginDp(context: Context): Int =
        prefs(context).getInt("lyric_horizontal_margin_dp", DEFAULT_HORIZONTAL_MARGIN_DP)
            .coerceIn(MIN_HORIZONTAL_MARGIN_DP, MAX_HORIZONTAL_MARGIN_DP)

    fun updateHorizontalMarginDp(context: Context, dp: Int) {
        prefs(context).edit()
            .putInt("lyric_horizontal_margin_dp", dp.coerceIn(MIN_HORIZONTAL_MARGIN_DP, MAX_HORIZONTAL_MARGIN_DP))
            .apply()
    }

    fun syncPlayerHorizontalMargin(context: Context): Boolean =
        prefs(context).getBoolean("lyric_horizontal_margin_sync_player", true)

    fun updateSyncPlayerHorizontalMargin(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("lyric_horizontal_margin_sync_player", enabled).apply()
    }

    fun effectiveHorizontalMarginDp(context: Context): Float? =
        if (customHorizontalMarginEnabled(context)) horizontalMarginDp(context).toFloat() else null

    fun effectivePlayerMarginDp(context: Context): Float? =
        if (customHorizontalMarginEnabled(context) && syncPlayerHorizontalMargin(context)) {
            horizontalMarginDp(context).toFloat()
        } else {
            null
        }

    fun resetHorizontalMargin(context: Context) {
        prefs(context).edit()
            .putBoolean("lyric_horizontal_margin_enabled", false)
            .putInt("lyric_horizontal_margin_dp", DEFAULT_HORIZONTAL_MARGIN_DP)
            .putBoolean("lyric_horizontal_margin_sync_player", true)
            .apply()
    }

    fun observeGlow(context: Context, changed: () -> Unit): AutoCloseable {
        val values = context.applicationContext.pluginPreferences("ampp-embedded-settings", Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "lyric_glow_sensitivity" || key == "lyric_glow_position") changed()
        }
        values.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { values.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun observeAppearance(context: Context, changed: () -> Unit): AutoCloseable {
        val values = prefs(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf("lyric_contrast", "pronunciation_brightness", "translation_brightness",
                "body_highlight_brightness", "body_base_brightness", "auxiliary_text_brightness",
                "kanji_kana_below_main", "lyric_layout_order", "ruby_pronunciation",
                "lyric_horizontal_margin_enabled", "lyric_horizontal_margin_dp",
                "lyric_horizontal_margin_sync_player")) changed()
        }
        values.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { values.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun hideOpeningCredits(context: Context) = prefs(context).getBoolean("hide_opening_credits", false)
    fun lrclibFallbackEnabled(context: Context) = prefs(context).getBoolean("lrclib_fallback_enabled", true)
    fun updateLrclibFallbackEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("lrclib_fallback_enabled", enabled)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun simplifiedChinese(context: Context) = prefs(context).getBoolean("simplified_chinese", false)
    fun normalizeSourceOrder(raw: List<String>): List<String> {
        val valid = LyricsSourceMenuPolicy.sources.toSet()
        val seen = LinkedHashSet<String>()
        raw.forEach { value -> LyricsSourceMenuPolicy.normalize(value)?.let { if (it in valid) seen += it } }
        defaultSourceOrder.forEach { seen += it }
        return seen.toList()
    }
    @Volatile private var cachedSourceOrder: Pair<String, List<String>>? = null
    @Volatile private var cachedLyricLayoutOrder: Pair<String, List<LyricLineSlot>>? = null

    fun customSourceOrder(context: Context): List<String>? {
        val raw = prefs(context).getString("source_order", null)?.takeIf(String::isNotBlank) ?: return null
        cachedSourceOrder?.takeIf { it.first == raw }?.let { return it.second }
        val parsed = runCatching {
            val array = JSONArray(raw)
            buildList { for (i in 0 until array.length()) add(array.optString(i)) }
        }.getOrNull() ?: return null
        return normalizeSourceOrder(parsed).also { cachedSourceOrder = raw to it }
    }
    fun sourceOrder(context: Context): List<String> = customSourceOrder(context) ?: defaultSourceOrder
    fun updateSourceOrder(context: Context, order: List<String>) {
        val normalized = normalizeSourceOrder(order)
        val json = JSONArray().apply { normalized.forEach(::put) }.toString()
        prefs(context).edit().putString("source_order", json)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun resetSourceOrder(context: Context) {
        prefs(context).edit().remove("source_order")
            .putInt("revision", revision(context) + 1).apply()
    }
    fun updateSimplifiedChinese(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("simplified_chinese", enabled)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun updateHideOpeningCredits(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("hide_opening_credits", enabled)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun forceRepeatReset(context: Context) = true
    fun updateRubyPronunciation(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("ruby_pronunciation", enabled)
            .putInt("revision", revision(context) + 1).apply()
    }
    fun kanjiKanaBelowMain(context: Context) = prefs(context).getBoolean("kanji_kana_below_main", false)
    fun updateKanjiKanaBelowMain(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("kanji_kana_below_main", enabled).apply()
    }
    val defaultLyricLayoutOrder: List<LyricLineSlot> = LyricLineSlot.DEFAULT_ORDER
    fun normalizeLyricLayoutOrder(raw: List<LyricLineSlot>): List<LyricLineSlot> = LyricLineSlot.normalize(raw)
    fun lyricLayoutSlotLabel(slot: LyricLineSlot): String = when (slot) {
        LyricLineSlot.PRONUNCIATION -> "发音"
        LyricLineSlot.MAIN -> "正文"
        LyricLineSlot.KANA -> "平假名"
        LyricLineSlot.TRANSLATION -> "翻译"
    }
    fun lyricLayoutOrder(context: Context): List<LyricLineSlot> {
        val raw = prefs(context).getString("lyric_layout_order", null)?.takeIf(String::isNotBlank)
            ?: return defaultLyricLayoutOrder
        cachedLyricLayoutOrder?.takeIf { it.first == raw }?.let { return it.second }
        val parsed = runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    LyricLineSlot.fromKey(array.optString(i))?.let(::add)
                }
            }
        }.getOrNull() ?: return defaultLyricLayoutOrder
        return normalizeLyricLayoutOrder(parsed).also { cachedLyricLayoutOrder = raw to it }
    }
    fun updateLyricLayoutOrder(context: Context, order: List<LyricLineSlot>) {
        val normalized = normalizeLyricLayoutOrder(order)
        val json = JSONArray().apply { normalized.forEach { put(it.key) } }.toString()
        prefs(context).edit().putString("lyric_layout_order", json).apply()
    }
    fun resetLyricLayoutOrder(context: Context) {
        prefs(context).edit().remove("lyric_layout_order").apply()
    }
    fun revision(context: Context) = prefs(context).getInt("revision", 0)
    fun update(context: Context, quality: Boolean = qualityFirst(context), smooth: Boolean = smoothShortUnits(context)) {
        prefs(context).edit().putBoolean("quality_first", quality).putBoolean("smooth_short_units", smooth)
            .putInt("revision", revision(context) + 1).apply()
    }

    fun originalRegionFirst(context: Context) = prefs(context).getBoolean("regional_original_first", true)
    fun updateOriginalRegionFirst(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("regional_original_first", enabled).apply()
    }
    fun regionalParentheses(context: Context) = prefs(context).getBoolean("regional_parentheses", true)
    fun updateRegionalParentheses(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("regional_parentheses", enabled).apply()
    }
    fun extraChineseName(context: Context) = prefs(context).getBoolean("regional_extra_chinese", false)
    fun updateExtraChineseName(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("regional_extra_chinese", enabled).apply()
    }
    fun regionalTranslationFallback(context: Context) = prefs(context).getBoolean("regional_translation_fallback", false)
    fun updateRegionalTranslationFallback(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("regional_translation_fallback", enabled).apply()
    }
    fun mediaTitleTranslationEnabled(context: Context) = prefs(context).getBoolean("media_title_translation_enabled", true)
    fun updateMediaTitleTranslationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_title_translation_enabled", enabled).apply()
    }
    fun mediaTitleTranslateSongs(context: Context) = prefs(context).getBoolean("media_title_translate_songs", true)
    fun updateMediaTitleTranslateSongs(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_title_translate_songs", enabled).apply()
    }
    fun mediaTitleTranslateArtists(context: Context) = prefs(context).getBoolean("media_title_translate_artists", true)
    fun updateMediaTitleTranslateArtists(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_title_translate_artists", enabled).apply()
    }
    fun mediaArtistReading(context: Context) = prefs(context).getBoolean("media_artist_reading", true)
    fun updateMediaArtistReading(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_artist_reading", enabled).apply()
    }
    fun mediaTitleIncludePlayer(context: Context) = prefs(context).getBoolean("media_title_include_player", true)
    fun updateMediaTitleIncludePlayer(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_title_include_player", enabled).apply()
    }
    fun mediaTitleOfflineFallback(context: Context) = prefs(context).getBoolean("media_title_offline_fallback", true)
    fun updateMediaTitleOfflineFallback(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("media_title_offline_fallback", enabled).apply()
    }
}
