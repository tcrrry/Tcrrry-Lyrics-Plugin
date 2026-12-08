package com.tcrrry.lyrics.engine.hook

import android.content.Context
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

/** Per-song overrides for translation and pronunciation origin selection. */
internal object AuxiliarySourcePreference {
    private const val PREFS = "ampp-current-lyrics-source"
    private const val KEY_AUTO_CROSS_SOURCE = "aux_auto_cross_source_supplement"
    const val AMPP = com.tcrrry.lyrics.engine.hook.LyricsSourceMenuPolicy.AMPP
    const val QQ = "QQ音乐"
    const val NETEASE = "网易云音乐"
    const val KUGOU = "酷狗音乐"
    const val API_SAVED = "api_saved"
    const val OFFLINE = "offline"

    val PLATFORM_SOURCES = setOf(QQ, NETEASE, KUGOU)
    private val VALID_TRANSLATION = setOf(AMPP, QQ, NETEASE, KUGOU, API_SAVED, OFFLINE)
    private val VALID_PRONUNCIATION = setOf(AMPP, QQ, NETEASE, KUGOU, OFFLINE)
    private val AMPP_ORIGINS = setOf("native", "author", "custom", AMPP)

    internal data class PlatformAuxOverride(
        val recordId: String? = null,
        val offsetMs: Long = 0L,
        val forceAlign: Boolean = false,
    )

    fun autoCrossSourceSupplement(context: Context): Boolean =
        context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CROSS_SOURCE, true)

    fun setAutoCrossSourceSupplement(context: Context, enabled: Boolean) {
        context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CROSS_SOURCE, enabled)
            .apply()
    }

    fun translationSource(context: Context, id: Long): String? {
        if (id <= 0L) return null
        return context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("aux_trans_$id", null)
            ?.takeIf { it in VALID_TRANSLATION }
    }

    fun lastManualTranslationSource(context: Context, id: Long): String? {
        if (id <= 0L) return null
        return context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("aux_trans_last_manual_$id", null)
            ?.takeIf { it in VALID_TRANSLATION }
    }

    fun setTranslationSource(context: Context, id: Long, value: String?) {
        if (id <= 0L) return
        val editor = context.pluginPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val valid = value?.takeIf { it in VALID_TRANSLATION }
        if (valid == null) {
            editor.remove("aux_trans_$id")
        } else {
            editor.putString("aux_trans_$id", valid)
            editor.putString("aux_trans_last_manual_$id", valid)
        }
        editor.apply()
    }

    fun setAutoTranslation(context: Context, id: Long, auto: Boolean, fallbackEffective: String? = null): String? {
        if (id <= 0L) return null
        if (auto) {
            setTranslationSource(context, id, null)
            return null
        }
        val restored = lastManualTranslationSource(context, id)
            ?: fallbackEffective?.takeIf { it in VALID_TRANSLATION }
            ?: AMPP
        setTranslationSource(context, id, restored)
        return restored
    }

    fun pronunciationSource(context: Context, id: Long): String? {
        if (id <= 0L) return null
        return context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("aux_pron_$id", null)
            ?.takeIf { it in VALID_PRONUNCIATION }
    }

    fun lastManualPronunciationSource(context: Context, id: Long): String? {
        if (id <= 0L) return null
        return context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("aux_pron_last_manual_$id", null)
            ?.takeIf { it in VALID_PRONUNCIATION }
    }

    fun setPronunciationSource(context: Context, id: Long, value: String?) {
        if (id <= 0L) return
        val editor = context.pluginPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val valid = value?.takeIf { it in VALID_PRONUNCIATION }
        if (valid == null) {
            editor.remove("aux_pron_$id")
        } else {
            editor.putString("aux_pron_$id", valid)
            editor.putString("aux_pron_last_manual_$id", valid)
        }
        editor.apply()
    }

    fun setAutoPronunciation(context: Context, id: Long, auto: Boolean, fallbackEffective: String? = null): String? {
        if (id <= 0L) return null
        if (auto) {
            setPronunciationSource(context, id, null)
            return null
        }
        val restored = lastManualPronunciationSource(context, id)
            ?: fallbackEffective?.takeIf { it in VALID_PRONUNCIATION }
            ?: AMPP
        setPronunciationSource(context, id, restored)
        return restored
    }

    private fun resolveEffectiveAuxiliarySource(
        context: Context,
        id: Long,
        ttmlOverride: String?,
        isPronunciation: Boolean,
    ): String? {
        if (id <= 0L) return null
        val rawDoc = ttmlOverride ?: CurrentLyricsSourceStatus.activeDocument(id) ?: return null
        if (rawDoc.isBlank()) return null
        val doc = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawDoc)
        val hasLines = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = isPronunciation).values.any { it.isNotBlank() }
        if (!hasLines) return null
        val presentation = DesktopLyricsPresentation.fromTtml(rawDoc)
        val legacySourceOwner = presentation?.source?.takeIf { it in PLATFORM_SOURCES } ?: AMPP
        val orderedTopTier = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(context)
            .filter { it == AMPP || it in PLATFORM_SOURCES }
            .ifEmpty { listOf(AMPP, NETEASE, QQ, KUGOU) }
        val rawOrigins = TtmlAuxiliaryOrigins.read(rawDoc) ?: TtmlAuxiliaryOrigins.read(doc)
        val origins = (if (isPronunciation) rawOrigins?.pronunciation else rawOrigins?.translation).orEmpty()
        if (origins.isNotEmpty()) {
            val mapped = origins.mapNotNull { tag ->
                when {
                    tag in AMPP_ORIGINS -> AMPP
                    tag in PLATFORM_SOURCES -> tag
                    tag == "source" -> legacySourceOwner
                    !isPronunciation && tag == "api" -> API_SAVED
                    !isPronunciation && tag == "offline" -> OFFLINE
                    isPronunciation && tag == "dictionary" -> OFFLINE
                    else -> null
                }
            }.distinct()
            val topPresent = mapped.filter { it == AMPP || it in PLATFORM_SOURCES }
            if (topPresent.isNotEmpty()) {
                if (topPresent.size == 1) return topPresent.first()
                val recorded = AuxiliaryLoadDiagnostics.recordedLineCounts(id, isPronunciation)
                val byOrder = orderedTopTier.filter { it in topPresent } + topPresent.filter { it !in orderedTopTier }
                return byOrder.maxByOrNull { recorded[it] ?: 0 }
                    ?.takeIf { (recorded[it] ?: 0) > 0 }
                    ?: byOrder.first()
            }
            if (!isPronunciation && API_SAVED in mapped) return API_SAVED
            if (OFFLINE in mapped) return OFFLINE
        }
        return if (isPronunciation) {
            when {
                presentation?.nativePronunciation == true -> legacySourceOwner
                presentation?.offlinePronunciation == true -> OFFLINE
                else -> legacySourceOwner
            }
        } else {
            when {
                presentation?.platformTranslation == true -> legacySourceOwner
                presentation?.apiTranslation == true -> API_SAVED
                presentation?.offlineTranslation == true -> OFFLINE
                else -> legacySourceOwner
            }
        }
    }

    fun resolveEffectiveTranslationSource(
        context: Context,
        id: Long,
        ttmlOverride: String? = null,
    ): String? = resolveEffectiveAuxiliarySource(context, id, ttmlOverride, isPronunciation = false)

    fun resolveEffectivePronunciationSource(
        context: Context,
        id: Long,
        ttmlOverride: String? = null,
    ): String? = resolveEffectiveAuxiliarySource(context, id, ttmlOverride, isPronunciation = true)

    fun platformOverride(context: Context, id: Long, source: String): PlatformAuxOverride {
        if (id <= 0L || source.isBlank()) return PlatformAuxOverride()
        val prefs = context.pluginPreferences(PREFS, Context.MODE_PRIVATE)
        return PlatformAuxOverride(
            recordId = prefs.getString("aux_plat_rec_${id}_$source", null)?.takeIf(String::isNotBlank),
            offsetMs = prefs.getLong("aux_plat_off_${id}_$source", 0L).coerceIn(-15_000L, 15_000L),
            forceAlign = prefs.getBoolean("aux_plat_force_${id}_$source", false),
        )
    }

    fun setPlatformOverride(
        context: Context,
        id: Long,
        source: String,
        override: PlatformAuxOverride,
    ) {
        if (id <= 0L || source.isBlank()) return
        val editor = context.pluginPreferences(PREFS, Context.MODE_PRIVATE).edit()
        val rec = override.recordId?.takeIf(String::isNotBlank)
        if (rec == null) editor.remove("aux_plat_rec_${id}_$source") else editor.putString("aux_plat_rec_${id}_$source", rec)
        val clampedOff = override.offsetMs.coerceIn(-15_000L, 15_000L)
        if (clampedOff == 0L) editor.remove("aux_plat_off_${id}_$source") else editor.putLong("aux_plat_off_${id}_$source", clampedOff)
        if (!override.forceAlign) editor.remove("aux_plat_force_${id}_$source") else editor.putBoolean("aux_plat_force_${id}_$source", true)
        editor.apply()
    }

    fun clearSong(context: Context, id: Long) {
        if (id <= 0L) return
        val editor = context.pluginPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("aux_trans_$id")
            .remove("aux_pron_$id")
            .remove("aux_trans_last_manual_$id")
            .remove("aux_pron_last_manual_$id")
        for (src in PLATFORM_SOURCES) {
            editor.remove("aux_plat_rec_${id}_$src")
                .remove("aux_plat_off_${id}_$src")
                .remove("aux_plat_force_${id}_$src")
        }
        editor.apply()
    }

    fun label(value: String?, isPronunciation: Boolean): String = when (value) {
        AMPP -> AMPP
        API_SAVED -> "API"
        OFFLINE -> "机翻"
        QQ -> QQ
        NETEASE -> NETEASE
        KUGOU -> KUGOU
        else -> "自动"
    }

    fun summary(context: Context, id: Long): String {
        if (id <= 0L) return "暂无播放歌曲"
        val trans = label(translationSource(context, id), isPronunciation = false)
        val pron = label(pronunciationSource(context, id), isPronunciation = true)
        return "译文：$trans · 发音：$pron"
    }
}
