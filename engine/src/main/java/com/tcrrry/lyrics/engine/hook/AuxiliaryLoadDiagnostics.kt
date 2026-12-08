package com.tcrrry.lyrics.engine.hook

import android.content.Context
import com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import java.util.concurrent.ConcurrentHashMap

internal enum class AuxCheckStatus {
    OK,
    PARTIAL,
    FAILED,
    NOT_NEEDED,
    LOADING,
}

internal data class AuxDiagnosticItem(
    val title: String,
    val status: AuxCheckStatus,
    val detail: String,
)

internal data class AuxSongSnapshot(
    val songId: Long,
    val sourceDescription: String,
    val hasDocument: Boolean,
    val totalLines: Int,
    val needsTranslationLines: Int,
    val translatedLines: Int,
    val pronunciationLines: Int,
    val isChineseSong: Boolean,
    val inProgress: Boolean,
    val items: List<AuxDiagnosticItem>,
    val failureReasons: List<String>,
) {
    fun summaryLine(): String = when {
        songId <= 0L -> "暂无正在播放的歌曲"
        !hasDocument -> "尚未检测到当前歌曲的歌词文档"
        inProgress -> "正在装载译文和发音…（当前译文 $translatedLines/$needsTranslationLines 句，发音 $pronunciationLines 句）"
        isChineseSong -> "中文歌曲（无需译文）· 发音 $pronunciationLines/$totalLines 句"
        else -> "译文 $translatedLines/$needsTranslationLines 句 · 发音 $pronunciationLines/$totalLines 句"
    }

    fun reloadFeedbackMessage(): String {
        if (songId <= 0L) return "请先播放歌曲后重试"
        if (!hasDocument) return "装载失败：${failureReasons.firstOrNull() ?: "当前歌曲尚未加载歌词"}"
        val reason = failureReasons.firstOrNull()
        return when {
            needsTranslationLines > 0 && translatedLines == 0 && pronunciationLines == 0 ->
                "装载失败：译文与发音均未加载（${reason ?: "请打开「翻译与发音」查看详情"}）"
            needsTranslationLines > 0 && translatedLines == 0 ->
                "译文装载失败：${reason ?: "未获取到有效译文"}（发音 $pronunciationLines 句）"
            needsTranslationLines > 0 && translatedLines < needsTranslationLines ->
                "部分装载：译文 $translatedLines/$needsTranslationLines 句，发音 $pronunciationLines 句" +
                    (reason?.let { "（$it）" }.orEmpty())
            isChineseSong ->
                "装载完成：发音 $pronunciationLines 句（中文歌曲无需译文）"
            else ->
                "装载完成：译文 $translatedLines/$needsTranslationLines 句，发音 $pronunciationLines 句"
        }
    }
}

internal data class AuxReloadResult(
    val started: Boolean,
    val success: Boolean,
    val message: String,
    val snapshot: AuxSongSnapshot?,
)

/** Per-song diagnostic ledger for pronunciation and translation loading/reloading. */
internal object AuxiliaryLoadDiagnostics {
    internal data class AttemptState(
        val inProgress: Boolean = false,
        val dictionaryAttempted: Boolean = false,
        val dictionaryAdded: Int = 0,
        val dictionaryError: String? = null,
        val platformAttempted: Boolean = false,
        val platformSkippedReason: String? = null,
        val platformMatchedSource: String? = null,
        val platformMatchedScore: Int = 0,
        val platformAddedTranslation: Int = 0,
        val platformAddedPronunciation: Int = 0,
        val platformError: String? = null,
        val platformUnalignedReason: String? = null,
        val machineAttempted: Boolean = false,
        val machineMode: String = "off",
        val machineAdded: Int = 0,
        val machineSkippedReason: String? = null,
        val machineError: String? = null,
        val translationLineCounts: Map<String, Int> = emptyMap(),
        val pronunciationLineCounts: Map<String, Int> = emptyMap(),
        val lastError: String? = null,
    )

    private val states = ConcurrentHashMap<Long, AttemptState>()
    private val waiters = ConcurrentHashMap<Long, MutableList<(AuxReloadResult) -> Unit>>()

    fun clearAll() {
        states.clear()
        waiters.clear()
    }

    fun clearSong(id: Long) {
        if (id > 0L) {
            states.remove(id)
            waiters.remove(id)
        }
    }

    fun markStarted(id: Long) {
        if (id <= 0L) return
        states[id] = AttemptState(inProgress = true)
    }

    fun markWorkQueued(id: Long) {
        if (id <= 0L) return
        states.compute(id) { _, prev -> (prev ?: AttemptState()).copy(inProgress = true) }
    }

    fun recordLocalPronunciation(id: Long, added: Int, error: String? = null) {
        if (id <= 0L) return
        states.compute(id) { _, prev ->
            (prev ?: AttemptState()).copy(
                dictionaryAttempted = true,
                dictionaryAdded = added,
                dictionaryError = error?.take(120),
                lastError = error?.take(120) ?: prev?.lastError,
            )
        }
    }

    fun recordPlatformLookup(
        id: Long,
        matchedSource: String? = null,
        matchedScore: Int = 0,
        addedTranslation: Int = 0,
        addedPronunciation: Int = 0,
        error: String? = null,
        unalignedReason: String? = null,
        skippedReason: String? = null,
    ) {
        if (id <= 0L) return
        states.compute(id) { _, prev ->
            (prev ?: AttemptState()).copy(
                platformAttempted = skippedReason == null,
                platformSkippedReason = skippedReason,
                platformMatchedSource = matchedSource,
                platformMatchedScore = matchedScore,
                platformAddedTranslation = addedTranslation,
                platformAddedPronunciation = addedPronunciation,
                platformError = error?.take(120),
                platformUnalignedReason = unalignedReason?.take(120),
                lastError = error?.take(120) ?: unalignedReason?.take(120) ?: prev?.lastError,
            )
        }
    }

    fun recordMachineTranslation(
        id: Long,
        mode: String,
        added: Int = 0,
        skippedReason: String? = null,
        error: String? = null,
    ) {
        if (id <= 0L) return
        states.compute(id) { _, prev ->
            (prev ?: AttemptState()).copy(
                machineAttempted = true,
                machineMode = mode,
                machineAdded = added,
                machineSkippedReason = skippedReason?.take(120),
                machineError = error?.take(120),
                lastError = error?.take(120) ?: prev?.lastError,
            )
        }
    }

    fun recordOriginLineCounts(id: Long, isPronunciation: Boolean, counts: Map<String, Int>) {
        if (id <= 0L) return
        val clean = counts.filterValues { it > 0 }.toMap()
        states.compute(id) { _, prev ->
            val base = prev ?: AttemptState()
            if (isPronunciation) base.copy(pronunciationLineCounts = clean)
            else base.copy(translationLineCounts = clean)
        }
    }

    fun recordedLineCounts(id: Long, isPronunciation: Boolean): Map<String, Int> {
        if (id <= 0L) return emptyMap()
        val st = states[id] ?: return emptyMap()
        val raw = if (isPronunciation) st.pronunciationLineCounts else st.translationLineCounts
        return raw.filterValues { it > 0 }
    }

    fun registerReloadWaiter(id: Long, callback: (AuxReloadResult) -> Unit) {
        if (id <= 0L) return
        waiters.compute(id) { _, list ->
            (list ?: mutableListOf()).apply { add(callback) }
        }
    }

    fun markFinished(
        context: Context,
        id: Long,
        ttmlOverride: String? = null,
        immediateFailure: String? = null,
    ) {
        if (id <= 0L) return
        states.compute(id) { _, prev ->
            (prev ?: AttemptState()).copy(
                inProgress = false,
                lastError = immediateFailure?.take(150) ?: prev?.lastError,
            )
        }
        val callbacks = waiters.remove(id)?.toList().orEmpty()
        if (callbacks.isEmpty()) return
        val snapshot = inspect(context, id, ttmlOverride)
        val message = immediateFailure ?: snapshot.reloadFeedbackMessage()
        val success = immediateFailure == null && snapshot.hasDocument &&
            (snapshot.needsTranslationLines == 0 || snapshot.translatedLines > 0)
        val result = AuxReloadResult(
            started = immediateFailure == null,
            success = success,
            message = message,
            snapshot = snapshot,
        )
        callbacks.forEach { cb -> runCatching { cb(result) } }
    }

    fun menuSummary(context: Context, id: Long): String {
        if (id <= 0L) return "暂无播放歌曲"
        val snapshot = inspect(context, id)
        if (!snapshot.hasDocument) return AuxiliarySourcePreference.summary(context, id)
        val transPart = when {
            snapshot.isChineseSong || snapshot.needsTranslationLines == 0 -> "译文：无需"
            snapshot.translatedLines == 0 -> "译文缺失(0/${snapshot.needsTranslationLines})"
            else -> "译文 ${snapshot.translatedLines}/${snapshot.needsTranslationLines}"
        }
        val pronPart = "发音 ${snapshot.pronunciationLines}/${snapshot.totalLines}"
        return "$transPart · $pronPart"
    }

    fun loadedLineCounts(
        context: Context,
        id: Long,
        isPronunciation: Boolean,
        ttmlOverride: String? = null,
    ): Map<String, Int> {
        if (id <= 0L) return emptyMap()
        val rawDoc = ttmlOverride ?: CurrentLyricsSourceStatus.activeDocument(id) ?: return emptyMap()
        if (rawDoc.isBlank()) return emptyMap()
        val doc = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawDoc)
        val totalLoaded = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = isPronunciation)
            .values.count { it.isNotBlank() }
        if (totalLoaded == 0) return emptyMap()

        val origins = TtmlAuxiliaryOrigins.read(rawDoc) ?: TtmlAuxiliaryOrigins.read(doc)
        val originSet = if (isPronunciation) origins?.pronunciation else origins?.translation
        val attempt = states[id] ?: AttemptState()
        val counts = linkedMapOf<String, Int>()
        val amppTags = setOf("native", "author", "custom", AuxiliarySourcePreference.AMPP)
        val presentation = DesktopLyricsPresentation.fromTtml(rawDoc)
        val legacySourceOwner = presentation?.source?.takeIf { it in AuxiliarySourcePreference.PLATFORM_SOURCES }
            ?: AuxiliarySourcePreference.AMPP

        if (originSet.isNullOrEmpty()) {
            val key = when {
                !isPronunciation && presentation?.apiTranslation == true -> AuxiliarySourcePreference.API_SAVED
                !isPronunciation && presentation?.offlineTranslation == true -> AuxiliarySourcePreference.OFFLINE
                isPronunciation && presentation?.offlinePronunciation == true && !presentation.nativePronunciation ->
                    AuxiliarySourcePreference.OFFLINE
                else -> legacySourceOwner
            }
            counts[key] = totalLoaded
            return counts
        }

        val mappedKeys = originSet.mapNotNull { tag ->
            when {
                !isPronunciation && tag == "api" -> AuxiliarySourcePreference.API_SAVED
                !isPronunciation && tag == "offline" -> AuxiliarySourcePreference.OFFLINE
                isPronunciation && tag == "dictionary" -> AuxiliarySourcePreference.OFFLINE
                tag in AuxiliarySourcePreference.PLATFORM_SOURCES -> tag
                tag in amppTags || tag.startsWith("ampp:") -> AuxiliarySourcePreference.AMPP
                tag == "source" -> legacySourceOwner
                else -> null
            }
        }.distinct()

        if (mappedKeys.size <= 1) {
            counts[mappedKeys.firstOrNull() ?: legacySourceOwner] = totalLoaded
            return counts
        }

        val recorded = if (isPronunciation) attempt.pronunciationLineCounts else attempt.translationLineCounts
        val recordedMatches = recorded.filterKeys { it in mappedKeys }.filterValues { it > 0 }
        if (recordedMatches.isNotEmpty() && recordedMatches.values.sum() <= totalLoaded) {
            return recordedMatches
        }

        var accounted = 0
        fun alloc(key: String, requested: Int) {
            val remaining = (totalLoaded - accounted).coerceAtLeast(0)
            val n = requested.coerceAtMost(remaining)
            if (n > 0) {
                counts[key] = n
                accounted += n
            }
        }
        if (!isPronunciation) {
            if (AuxiliarySourcePreference.OFFLINE in mappedKeys && attempt.machineMode == "offline" && attempt.machineAdded > 0) {
                alloc(AuxiliarySourcePreference.OFFLINE, attempt.machineAdded)
            }
            if (AuxiliarySourcePreference.API_SAVED in mappedKeys) {
                val n = if (attempt.machineMode == "api" && attempt.machineAdded > 0) attempt.machineAdded else (totalLoaded - accounted)
                alloc(AuxiliarySourcePreference.API_SAVED, n)
            }
            for (plat in AuxiliarySourcePreference.PLATFORM_SOURCES) {
                if (plat in mappedKeys) {
                    val n = if (attempt.platformMatchedSource == plat && attempt.platformAddedTranslation > 0) {
                        attempt.platformAddedTranslation
                    } else (totalLoaded - accounted)
                    alloc(plat, n)
                }
            }
            if (AuxiliarySourcePreference.AMPP in mappedKeys) {
                alloc(AuxiliarySourcePreference.AMPP, totalLoaded - accounted)
            }
            if (AuxiliarySourcePreference.OFFLINE in mappedKeys && AuxiliarySourcePreference.OFFLINE !in counts) {
                alloc(AuxiliarySourcePreference.OFFLINE, totalLoaded - accounted)
            }
        } else {
            if (AuxiliarySourcePreference.OFFLINE in mappedKeys && attempt.dictionaryAdded > 0) {
                alloc(AuxiliarySourcePreference.OFFLINE, attempt.dictionaryAdded)
            }
            for (plat in AuxiliarySourcePreference.PLATFORM_SOURCES) {
                if (plat in mappedKeys) {
                    val n = if (attempt.platformMatchedSource == plat && attempt.platformAddedPronunciation > 0) {
                        attempt.platformAddedPronunciation
                    } else (totalLoaded - accounted)
                    alloc(plat, n)
                }
            }
            if (AuxiliarySourcePreference.AMPP in mappedKeys) {
                alloc(AuxiliarySourcePreference.AMPP, totalLoaded - accounted)
            }
            if (AuxiliarySourcePreference.OFFLINE in mappedKeys && AuxiliarySourcePreference.OFFLINE !in counts) {
                alloc(AuxiliarySourcePreference.OFFLINE, totalLoaded - accounted)
            }
        }
        return counts
    }

    fun detailedAmppLabel(
        context: Context,
        id: Long,
        isPronunciation: Boolean,
        ttmlOverride: String? = null,
    ): String {
        val applied = CurrentLyricsSourceStatus.appliedSource(context, id)
        val rawDoc = ttmlOverride ?: CurrentLyricsSourceStatus.activeDocument(id)
        val origins = rawDoc?.takeIf { it.isNotBlank() }?.let { doc ->
            TtmlAuxiliaryOrigins.read(doc)
                ?: TtmlAuxiliaryOrigins.read(TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(doc))
        }
        val tags = if (isPronunciation) origins?.pronunciation else origins?.translation
        val captions = tags.orEmpty().mapNotNull {
            TtmlAuxiliaryOrigins.amppOriginCaption(it, applied)
        }.distinct()
        if (captions.isNotEmpty()) return captions.joinToString(" / ")
        if (applied != null && LyricsSourceMenuPolicy.provider(applied) == LyricsSourceMenuPolicy.AMPP) {
            return LyricsSourceMenuPolicy.caption(applied)
        }
        return AuxiliarySourcePreference.AMPP
    }

    fun inspect(context: Context, id: Long, ttmlOverride: String? = null): AuxSongSnapshot {
        val desc = CurrentLyricsSourceStatus.description(context, id)
        if (id <= 0L) {
            return AuxSongSnapshot(
                songId = id,
                sourceDescription = desc,
                hasDocument = false,
                totalLines = 0,
                needsTranslationLines = 0,
                translatedLines = 0,
                pronunciationLines = 0,
                isChineseSong = false,
                inProgress = false,
                items = listOf(
                    AuxDiagnosticItem("译文装载", AuxCheckStatus.FAILED, "暂无正在播放的歌曲"),
                    AuxDiagnosticItem("发音装载", AuxCheckStatus.FAILED, "暂无正在播放的歌曲"),
                ),
                failureReasons = listOf("暂无正在播放的歌曲"),
            )
        }
        val attempt = states[id] ?: AttemptState()
        val rawDoc = ttmlOverride ?: CurrentLyricsSourceStatus.activeDocument(id)
        if (rawDoc.isNullOrBlank()) {
            val status = if (attempt.inProgress) AuxCheckStatus.LOADING else AuxCheckStatus.FAILED
            val reason = attempt.lastError ?: "当前歌曲尚未加载歌词（请先打开歌词页或等待歌词匹配）"
            return AuxSongSnapshot(
                songId = id,
                sourceDescription = desc,
                hasDocument = false,
                totalLines = 0,
                needsTranslationLines = 0,
                translatedLines = 0,
                pronunciationLines = 0,
                isChineseSong = false,
                inProgress = attempt.inProgress,
                items = listOf(
                    AuxDiagnosticItem("译文装载", status, if (attempt.inProgress) "正在等待歌词与译文装载…" else reason),
                    AuxDiagnosticItem("发音装载", status, if (attempt.inProgress) "正在等待歌词与发音装载…" else reason),
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云）", status, attempt.platformError ?: attempt.platformSkippedReason ?: "等待歌词加载"),
                    AuxDiagnosticItem("机翻回退（离线 / API）", status, attempt.machineError ?: "等待歌词加载"),
                ),
                failureReasons = if (attempt.inProgress) emptyList() else listOf(reason),
            )
        }

        val doc = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawDoc)
        val lines = TtmlSubtitleTrack.lines(doc)
        val totalLines = lines.size
        val isChineseSong = ChineseSubtitlePolicy.isChineseSong(lines)
        val needsTranslationLines = if (isChineseSong) 0 else lines.count { ChineseSubtitlePolicy.needsChineseTranslation(it) }
        val translatedMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = false)
        val pronunciationMap = TtmlSubtitleTrack.subtitleValues(doc, pronunciation = true)
        val translatedLines = lines.indices.count { !translatedMap[it].isNullOrBlank() }
        val pronunciationLines = lines.indices.count { !pronunciationMap[it].isNullOrBlank() }

        val origins = TtmlAuxiliaryOrigins.read(rawDoc) ?: TtmlAuxiliaryOrigins.read(doc)
        val presentation = DesktopLyricsPresentation.fromTtml(rawDoc)

        val transPrefs = context.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val translationMode = transPrefs.getString("mode", "off") ?: "off"
        val pronPrefs = context.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
        val jpPronEnabled = pronPrefs.getBoolean("enabled", true)
        val koPronEnabled = pronPrefs.getBoolean("korean_enabled", true)
        val yuePronEnabled = pronPrefs.getBoolean("cantonese_$id", false)

        val failureReasons = mutableListOf<String>()

        fun originNames(set: Set<String>?, isPron: Boolean): String = set.orEmpty().mapNotNull {
            TtmlAuxiliaryOrigins.amppOriginCaption(it) ?: when (it) {
                "source" -> if (isPron) "来源发音" else "来源译文"
                "dictionary" -> "离线注音"
                "offline" -> "离线机翻"
                "api" -> "API 翻译"
                "QQ音乐", "网易云音乐", "酷狗音乐" -> "$it"
                else -> null
            }
        }.distinct().joinToString("、")

        // 1. Platform enrichment status
        val platformItem = when {
            isChineseSong -> AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.NOT_NEEDED, "中文歌曲无需跨源补译")
            attempt.platformError != null -> {
                val msg = "请求失败：${attempt.platformError}"
                failureReasons += "跨源搜索失败（${attempt.platformError}）"
                AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, msg)
            }
            attempt.platformAttempted -> when {
                attempt.platformAddedTranslation > 0 || attempt.platformAddedPronunciation > 0 ->
                    AuxDiagnosticItem(
                        "跨源补齐（QQ / 网易云 / 酷狗）",
                        AuxCheckStatus.OK,
                        "已从 ${attempt.platformMatchedSource ?: "第三方平台"} 补齐译文 ${attempt.platformAddedTranslation} 句、发音 ${attempt.platformAddedPronunciation} 句",
                    )
                attempt.platformUnalignedReason != null -> {
                    val msg = "${attempt.platformMatchedSource ?: "第三方"} 已匹配（评分 ${attempt.platformMatchedScore}），但未能合并：${attempt.platformUnalignedReason}"
                    failureReasons += msg
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, msg)
                }
                attempt.platformMatchedSource != null -> {
                    val msg = "${attempt.platformMatchedSource} 未返回有效译文/发音，或评分低于 50（当前评分 ${attempt.platformMatchedScore}）"
                    failureReasons += msg
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, msg)
                }
                else -> {
                    val msg = "QQ音乐 / 网易云音乐 / 酷狗音乐均未找到高置信度匹配（需评分 ≥ 50 且时间轴/文本可对齐）"
                    failureReasons += msg
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, msg)
                }
            }
            attempt.platformSkippedReason != null -> {
                if (attempt.platformSkippedReason.contains("缺少")) {
                    failureReasons += attempt.platformSkippedReason
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, attempt.platformSkippedReason)
                } else {
                    AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.NOT_NEEDED, attempt.platformSkippedReason)
                }
            }
            translatedLines >= needsTranslationLines && needsTranslationLines > 0 ->
                AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.OK, "已有译文完整覆盖，无需跨源补齐")
            attempt.inProgress ->
                AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.LOADING, "正在搜索 QQ / 网易云 / 酷狗…")
            needsTranslationLines > 0 && translatedLines == 0 -> {
                val msg = "尚未触发跨源检索（可点击「重新装载」强制检索）"
                failureReasons += msg
                AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.FAILED, msg)
            }
            else -> AuxDiagnosticItem("跨源补齐（QQ / 网易云 / 酷狗）", AuxCheckStatus.NOT_NEEDED, "未触发跨源补齐")
        }

        // 2. Machine translation fallback status
        val transPref = AuxiliarySourcePreference.translationSource(context, id)
        val savedTrans = SavedSongTranslationStore.read(context, id)
        val modeLabel = when (translationMode) {
            "api" -> "自定义 API 翻译"
            "offline" -> "离线机翻"
            else -> "补充翻译"
        }
        val machineItem = when {
            isChineseSong || needsTranslationLines == 0 ->
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.NOT_NEEDED, "当前歌曲无需机翻")
            transPref == AuxiliarySourcePreference.API_SAVED && savedTrans != null ->
                AuxDiagnosticItem(
                    "机翻回退（离线 / API）",
                    AuxCheckStatus.OK,
                    "已启用一键保存的 API 译文（${savedTrans.providerLabel} · ${savedTrans.entries.size} 句，点击可重新生成或管理）",
                )
            translationMode == "off" -> {
                if (translatedLines < needsTranslationLines) {
                    val msg = "补充翻译当前为「关闭」，点击此处可直接使用 API 一键生成整首译文并保存"
                    failureReasons += msg
                    AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.FAILED, msg)
                } else {
                    AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.NOT_NEEDED, "补充翻译已关闭（已有译文，点击可使用 API 一键重译保存）")
                }
            }
            attempt.machineError != null -> {
                val msg = "$modeLabel 失败：${attempt.machineError}"
                failureReasons += msg
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.FAILED, msg)
            }
            attempt.machineAdded > 0 ->
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.OK, "$modeLabel 已补译 ${attempt.machineAdded} 句")
            attempt.machineSkippedReason != null ->
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.NOT_NEEDED, "$modeLabel：${attempt.machineSkippedReason}")
            translatedLines >= needsTranslationLines ->
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.OK, "$modeLabel 就绪（已有译文完整覆盖）")
            attempt.inProgress ->
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.LOADING, "正在执行 $modeLabel…")
            else -> {
                val msg = "$modeLabel 未产出译文（可能歌词无需翻译或接口未返回有效结果）"
                failureReasons += msg
                AuxDiagnosticItem("机翻回退（离线 / API）", AuxCheckStatus.FAILED, msg)
            }
        }

        // 3. Translation loaded status
        val transOriginText = originNames(origins?.translation, isPron = false).ifBlank {
            listOfNotNull(
                "自带译文".takeIf { presentation?.platformTranslation == true },
                "api译".takeIf { presentation?.apiTranslation == true },
                "机翻译文".takeIf { presentation?.offlineTranslation == true },
            ).joinToString("、").ifBlank { "已装载" }
        }
        val translationItem = when {
            isChineseSong || needsTranslationLines == 0 ->
                AuxDiagnosticItem("译文装载", AuxCheckStatus.NOT_NEEDED, "中文歌曲或纯器乐，无需中文译文")
            translatedLines >= needsTranslationLines ->
                AuxDiagnosticItem("译文装载", AuxCheckStatus.OK, "已装载 $translatedLines/$needsTranslationLines 句（来源：$transOriginText）")
            translatedLines > 0 ->
                AuxDiagnosticItem("译文装载", AuxCheckStatus.PARTIAL, "已装载 $translatedLines/$needsTranslationLines 句（来源：$transOriginText），缺失 ${needsTranslationLines - translatedLines} 句")
            attempt.inProgress ->
                AuxDiagnosticItem("译文装载", AuxCheckStatus.LOADING, "正在装载译文（共 $needsTranslationLines 句待译）…")
            else -> {
                val detail = "未装载译文（0/$needsTranslationLines 句）。" +
                    (failureReasons.firstOrNull()?.let { "原因：$it" } ?: "请点击「重新装载」或开启离线机翻")
                AuxDiagnosticItem("译文装载", AuxCheckStatus.FAILED, detail)
            }
        }

        // 4. Pronunciation loaded status
        val hasJapanese = lines.any { Regex("[ぁ-ゖァ-ヺ]").containsMatchIn(it) }
        val hasKorean = lines.any { Regex("[가-힣]").containsMatchIn(it) }
        val hasHan = lines.any { Regex("[\\p{IsHan}]").containsMatchIn(it) }
        val needsPronunciation = hasJapanese || hasKorean || (yuePronEnabled && hasHan)
        val pronTargetLines = lines.count { line ->
            Regex("[ぁ-ゖァ-ヺ가-힣]").containsMatchIn(line) || (yuePronEnabled && Regex("[\\p{IsHan}]").containsMatchIn(line))
        }
        val pronOriginText = originNames(origins?.pronunciation, isPron = true).ifBlank {
            listOfNotNull(
                "自带发音".takeIf { presentation?.nativePronunciation == true },
                "离线注音".takeIf { presentation?.offlinePronunciation == true },
            ).joinToString("、").ifBlank { "已装载" }
        }
        val pronItem = when {
            pronunciationLines > 0 && (pronTargetLines == 0 || pronunciationLines >= pronTargetLines) ->
                AuxDiagnosticItem("发音装载", AuxCheckStatus.OK, "已装载 $pronunciationLines/$totalLines 句（来源：$pronOriginText）")
            pronunciationLines > 0 ->
                AuxDiagnosticItem("发音装载", AuxCheckStatus.PARTIAL, "已装载 $pronunciationLines/$totalLines 句（来源：$pronOriginText），部分外语行缺少注音")
            !needsPronunciation ->
                AuxDiagnosticItem("发音装载", AuxCheckStatus.NOT_NEEDED, "当前曲目无需日/韩/粤注音")
            attempt.inProgress ->
                AuxDiagnosticItem("发音装载", AuxCheckStatus.LOADING, "正在生成离线注音 / 获取平台发音…")
            else -> {
                val switchesOff = buildList {
                    if (hasJapanese && !jpPronEnabled) add("日语注音开关已关闭")
                    if (hasKorean && !koPronEnabled) add("韩语注音开关已关闭")
                    if (hasHan && !hasJapanese && !hasKorean && !yuePronEnabled) add("粤语注音未开启")
                }
                val reason = attempt.dictionaryError
                    ?: switchesOff.takeIf { it.isNotEmpty() }?.joinToString("、")
                    ?: "未检测到可用发音轨，可点击「重新装载」生成离线注音"
                failureReasons += "发音未装载：$reason"
                AuxDiagnosticItem("发音装载", AuxCheckStatus.FAILED, "未装载发音。原因：$reason")
            }
        }

        return AuxSongSnapshot(
            songId = id,
            sourceDescription = desc,
            hasDocument = true,
            totalLines = totalLines,
            needsTranslationLines = needsTranslationLines,
            translatedLines = translatedLines,
            pronunciationLines = pronunciationLines,
            isChineseSong = isChineseSong,
            inProgress = attempt.inProgress,
            items = listOf(translationItem, pronItem, platformItem, machineItem),
            failureReasons = failureReasons.distinct(),
        )
    }
}
