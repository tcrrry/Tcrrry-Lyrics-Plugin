package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation
import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.json.JSONArray
import org.json.JSONObject

/** Merge independent local/network completion in strict priority order: AM++ / QQ / 网易云 / 酷狗 → API → 机翻. */
internal class AuxiliaryEnrichmentProgress(
    private val base: AutoLyricsCandidate,
    private val mode: String?,
    private val preferredTranslationSource: String? = null,
    private val preferredPronunciationSource: String? = null,
    private val platformOverrides: Map<String, AuxiliarySourcePreference.PlatformAuxOverride> = emptyMap(),
    private val savedApiTranslations: Map<Int, String> = emptyMap(),
    private val dictionaryPronunciations: Map<Int, String> = emptyMap(),
    private val allowAutoPlatform: Boolean = true,
) {
    private var platform = base.ttml
    private var origins = TtmlAuxiliaryOrigins.read(base.ttml) ?: TtmlAuxiliaryOrigins.original(base.source, base.ttml)
    private val machine = mutableMapOf<Int, String>()
    private val lines = TtmlSubtitleTrack.lines(base.ttml)

    @Synchronized fun missingPayload(): String {
        if (preferredTranslationSource == AuxiliarySourcePreference.AMPP ||
            preferredTranslationSource == AuxiliarySourcePreference.API_SAVED
        ) return "[]"
        val existing = if (preferredTranslationSource == AuxiliarySourcePreference.OFFLINE) emptyMap()
        else TtmlSubtitleTrack.subtitleValues(platform)
        val savedCover = if (preferredTranslationSource == null) savedApiTranslations else emptyMap()
        return JSONArray().apply {
            lines.forEachIndexed { index, text ->
                if (existing[index].isNullOrBlank() && savedCover[index].isNullOrBlank() &&
                    ChineseSubtitlePolicy.needsChineseTranslation(text)
                ) {
                    put(JSONObject().put("id", index).put("text", text))
                }
            }
        }.toString()
    }

    @Synchronized fun machineRow(row: JSONObject): Boolean {
        val index = row.optInt("id", -1)
        val text = row.optString("text")
        val usable = if (index in lines.indices) ChineseSubtitlePolicy.usable(lines[index], text) else null
        if (usable != null) {
            machine[index] = usable
            return true
        }
        return false
    }

    @Synchronized fun platformResult(source: DirectLyricsRepository.Result) {
        if (source.source !in AuxiliarySourcePreference.PLATFORM_SOURCES) return
        val ov = platformOverrides[source.source]
        val explicitAccept = ov != null && (ov.recordId == source.recordId || ov.forceAlign)
        if (source.score < 50 && !explicitAccept) return
        val allowTrans = when (preferredTranslationSource) {
            null -> allowAutoPlatform
            source.source -> true
            else -> false
        }
        val allowPron = when (preferredPronunciationSource) {
            null -> allowAutoPlatform
            source.source -> true
            else -> false
        }
        if (!allowTrans && !allowPron) return
        val overwriteTrans = preferredTranslationSource == source.source
        val overwritePron = preferredPronunciationSource == source.source
        val beforeTrans = TtmlSubtitleTrack.subtitleValues(platform)
        val beforePron = TtmlSubtitleTrack.subtitleValues(platform, true)
        val next = CrossSourceAuxiliary.enrich(
            primary = platform,
            source = source,
            includeTranslation = allowTrans,
            includePronunciation = allowPron,
            overwriteTranslation = overwriteTrans,
            overwritePronunciation = overwritePron,
            manualOffsetMs = ov?.offsetMs ?: 0L,
            forceAlign = ov?.forceAlign == true,
        )
        val afterTrans = TtmlSubtitleTrack.subtitleValues(next)
        val afterPron = TtmlSubtitleTrack.subtitleValues(next, true)
        val nextTransOrigins = when {
            overwriteTrans && afterTrans.isNotEmpty() -> setOf(source.source)
            afterTrans.keys != beforeTrans.keys -> origins.translation + source.source
            else -> origins.translation
        }
        val nextPronOrigins = when {
            overwritePron && afterPron.isNotEmpty() -> setOf(source.source)
            afterPron.keys != beforePron.keys -> origins.pronunciation + source.source
            else -> origins.pronunciation
        }
        origins = origins.copy(translation = nextTransOrigins, pronunciation = nextPronOrigins)
        platform = next
    }

    @Synchronized fun missingPlatform(): Boolean {
        if (preferredTranslationSource == AuxiliarySourcePreference.AMPP ||
            preferredTranslationSource == AuxiliarySourcePreference.OFFLINE ||
            preferredTranslationSource == AuxiliarySourcePreference.API_SAVED
        ) return false
        if (preferredTranslationSource == null && !allowAutoPlatform) return false
        val existing = TtmlSubtitleTrack.subtitleValues(platform)
        return lines.indices.any { ChineseSubtitlePolicy.needsChineseTranslation(lines[it]) && existing[it].isNullOrBlank() }
    }

    @Synchronized fun candidate(): AutoLyricsCandidate {
        val forceOffline = preferredTranslationSource == AuxiliarySourcePreference.OFFLINE
        val existingTrans = TtmlSubtitleTrack.subtitleValues(platform)
        val existingPron = TtmlSubtitleTrack.subtitleValues(platform, true)
        var text = platform
        var transOrigins = origins.translation
        var pronOrigins = origins.pronunciation

        // 1. Translation priority: 自带/QQ/网易云 (platform) -> 已保存 API -> 在线/离线机翻
        val apiAdditions = when (preferredTranslationSource) {
            null -> savedApiTranslations.filterKeys { existingTrans[it].isNullOrBlank() }
            else -> emptyMap()
        }
        if (apiAdditions.isNotEmpty()) {
            val attached = TtmlSubtitleTrack.attach(text, apiAdditions, overwrite = false)
            if (attached != null && attached != text) {
                text = attached
                transOrigins = transOrigins + "api"
            }
        }
        val transAfterApi = if (apiAdditions.isEmpty()) existingTrans else TtmlSubtitleTrack.subtitleValues(text)
        val machineAdditions = when {
            preferredTranslationSource == AuxiliarySourcePreference.AMPP ||
                preferredTranslationSource == AuxiliarySourcePreference.API_SAVED -> emptyMap()
            forceOffline -> machine.toMap()
            else -> machine.filterKeys { transAfterApi[it].isNullOrBlank() }
        }
        if (machineAdditions.isNotEmpty()) {
            val attached = TtmlSubtitleTrack.attach(text, machineAdditions, overwrite = forceOffline)
            if (attached != null) {
                text = attached
                val tag = if (mode == "api") "api" else "offline"
                transOrigins = if (forceOffline) setOf(tag) else transOrigins + tag
            }
        }

        // 2. Pronunciation priority: 自带/QQ/网易云 (platform) -> 离线注音 (dictionary)
        val forceDict = preferredPronunciationSource == AuxiliarySourcePreference.OFFLINE
        val dictAdditions = when {
            preferredPronunciationSource == AuxiliarySourcePreference.AMPP -> emptyMap()
            forceDict -> dictionaryPronunciations
            else -> dictionaryPronunciations.filterKeys { existingPron[it].isNullOrBlank() }
        }
        if (dictAdditions.isNotEmpty()) {
            val attached = TtmlSubtitleTrack.attachPronunciation(text, dictAdditions, overwrite = forceDict)
            if (attached != null) {
                text = attached
                pronOrigins = if (forceDict) setOf("dictionary") else pronOrigins + "dictionary"
            }
        }

        val finalOrigins = origins.copy(translation = transOrigins, pronunciation = pronOrigins)
        if (text != base.ttml && "<transliterations" in text && DesktopLyricsPresentation.fromTtml(text) == null) {
            val marker = DesktopLyricsPresentation(
                source = "未知",
                wordTimed = TtmlTimingPolicy.isWord(text),
                platformTranslation = existingTrans.isNotEmpty(),
                apiTranslation = apiAdditions.isNotEmpty() || (machineAdditions.isNotEmpty() && mode == "api"),
                offlineTranslation = machineAdditions.isNotEmpty() && mode == "offline",
                pronunciation = true,
            ).marker()
            text = if (text.startsWith("<?xml")) text.replaceFirst("?>", "?>$marker") else marker + text
        }
        return if (text != base.ttml) base.copy(ttml = finalOrigins.attach(text)) else base
    }
}
