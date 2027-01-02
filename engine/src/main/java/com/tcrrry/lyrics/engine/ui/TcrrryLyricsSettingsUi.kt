package com.tcrrry.lyrics.engine.ui
import com.tcrrry.lyrics.plugin.PluginStorage.pluginCacheDir
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.app.Activity
import android.content.Intent
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.model.ModuleSettings
import com.tcrrry.lyrics.engine.hook.LyricsSourceMenuPolicy
import com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus
import com.tcrrry.lyrics.engine.hook.TcrrryLyricsHistory
import com.tcrrry.lyrics.sources.SecretStorage
import com.tcrrry.lyrics.sources.SupplementTranslation
import com.tcrrry.lyrics.sources.TranslationApiProfiles
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Independent lyrics controls with the shared host-aware day/night palette. */
internal object TcrrryLyricsSettingsUi {
    private const val GUIDE_PREFS = "lyrics_operation_guide"
    private var activeGuide: android.app.AlertDialog? = null

    private fun supportsLyricKtControls(): Boolean =
        com.tcrrry.lyrics.plugin.PluginLifetime.context.hostVersionCode in setOf(1626L, 1629L, 1631L, 1635L)

    private fun supportsSettingsGlass(): Boolean =
        Build.VERSION.SDK_INT >= 33 &&
            com.tcrrry.lyrics.plugin.PluginLifetime.context.hostVersionCode in setOf(1609L, 1613L, 1614L, 1622L, 1626L, 1629L, 1631L, 1635L)

    fun render(activity: Activity, parent: LinearLayout, song: CurrentSongDetails?, refreshPage: () -> Unit,
        settings: ModuleSettings, onSettingsChanged: (ModuleSettings) -> Unit,
        readSettings: () -> ModuleSettings = { settings }) {
        val id = song?.appleMusicId ?: 0L
        parent.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        parent.setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 28))

        parent.addView(card(activity).apply {
            addView(title(activity, song?.title ?: "暂无播放歌曲", 19f))
            addView(label(activity, song?.artist.orEmpty(), 13f, SettingsUiTheme.colors(activity).secondary))
            addView(sourceStatusLabel(activity, { CurrentLyricsSourceStatus.description(activity, id) }, songId = id) {
                showSourceSettings(activity, id, song, refreshPage)
            }, fullMargin(activity, 12))
            addView(action(activity, "查看当前匹配信息") {
                showMatchingInformation(activity, id)
            }, fullMargin(activity, 10))
        }, fullMargin(activity, 12))
        parent.addView(title(activity, "设置", 14f), fullMargin(activity, 24))
        parent.addView(menuRow(activity, "歌词偏好", "亮度、排版、边距与匹配优先级") {
            showLyricsPreferences(activity, id, refreshPage)
        }, fullMargin(activity, 8))
        parent.addView(menuRow(activity, "翻译与注音", "补充译文、离线注音与语言包") {
            showLanguageSettings(activity, id, refreshPage)
        }, fullMargin(activity, 12))
        parent.addView(menuRow(activity, "歌词效果", "辉光灵敏度、触发位置与短单元平滑") {
            bubbleDialog(activity, glowSettingsCard(activity, readSettings(), onSettingsChanged, refreshPage, id)).show()
        }, fullMargin(activity, 12))
        parent.addView(menuRow(activity, "更多工具", "睡眠定时、高级电台、双地区名称与外观") {
            showMoreSettings(activity, id)
        }, fullMargin(activity, 12))
        parent.addView(menuRow(activity, "操作说明", "播放页歌词源按钮的三种操作") {
            showOperationGuide(activity, required = false)
        }, fullMargin(activity, 12))

        prepareRenderPresentation(parent)
        maybeShowFirstRunGuide(activity, parent)
    }

    private fun showSourceSettings(activity: Activity, id: Long, song: CurrentSongDetails?, refreshPage: () -> Unit) {
        val body = card(activity)
        val browseWorker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
        val uiHandler = com.tcrrry.lyrics.plugin.PluginHandler()
        val dialog = bubbleDialog(activity, body)
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        var currentId = id
        var currentSong = song
        var discoveredBySource = emptyMap<String, List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>>()
        var lrclibItems = emptyList<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>()
        var loadingLrclib = false
        var lrclibBrowseError: String? = null
        var lrclibAutoSearchedSongId = 0L
        var loadingSources = false
        var browseTriggered = false
        var browseError: String? = null
        var pendingSelection: Pair<String, String>? = null
        var pendingSelectionToken = 0L
        var activeTabSource = (if (currentId > 0L) {
            CurrentLyricsSourceStatus.selectedSource(activity, currentId)
                ?: LyricsSourceMenuPolicy.provider(CurrentLyricsSourceStatus.appliedSource(activity, currentId))
        } else null) ?: policy.sourceOrder(activity).first()
        val expandedTabs = mutableSetOf<String>()
        val maxCollapsedCandidates = 3

        val topBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val tabSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val sourcesContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val lrcLibSlot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val bottomBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(topBox)
        body.addView(tabSlot, fullMargin(activity, 10))
        body.addView(sourcesContainer, fullMargin(activity, 8))
        body.addView(lrcLibSlot)
        body.addView(bottomBox)

        var renderedTabOrder: List<String>? = null
        var tabControl: SettingsSegmentedControl? = null
        var refreshBtnRef: TextView? = null

        fun shortTabLabel(source: String): String = when (source) {
            "网易云音乐" -> "网易云"
            "QQ音乐" -> "QQ"
            "酷狗音乐" -> "酷狗"
            else -> source
        }

        fun mergeCandidates(
            source: String,
            history: List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>,
            discovered: List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>,
        ): List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result> {
            val byId = LinkedHashMap<String, com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>()
            history.asReversed().forEach { item ->
                if (item.source == source && item.recordId.isNotBlank() && item.lyrics.isNotBlank()) {
                    byId.putIfAbsent(item.recordId, item)
                }
            }
            discovered.forEach { item ->
                if (item.source == source && item.recordId.isNotBlank() && item.lyrics.isNotBlank()) {
                    byId.putIfAbsent(item.recordId, item)
                }
            }
            return byId.values.toList()
        }

        fun formatDuration(ms: Long): String {
            if (ms <= 0L) return ""
            val sec = ms / 1000L
            return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
        }

        fun badgePill(text: String, accent: Boolean, muted: Boolean = false): TextView {
            val colors = SettingsUiTheme.colors(activity)
            val textColor = when {
                accent -> colors.primary
                muted -> colors.muted
                else -> colors.secondary
            }
            val bgColor = when {
                accent -> (colors.primary and 0x00FFFFFF) or (0x22 shl 24)
                colors.dark -> 0x1AFFFFFF
                else -> 0x10000000
            }
            val strokeColor = when {
                accent -> (colors.primary and 0x00FFFFFF) or (0x4D shl 24)
                else -> colors.outline
            }
            return TextView(activity).apply {
                this.text = text
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(textColor)
                setPadding(dp(activity, 7), dp(activity, 2), dp(activity, 7), dp(activity, 2))
                background = shape(activity, bgColor, 7, strokeColor)
            }
        }

        fun compactTagButton(caption: String, accent: Boolean, enabled: Boolean, onClick: () -> Unit): TextView {
            val colors = SettingsUiTheme.colors(activity)
            val fill = when {
                accent -> colors.filledAccent
                colors.dark -> 0x22FFFFFF
                else -> colors.raised
            }
            val stroke = if (accent) colors.filledAccent else colors.outline
            val textColor = if (accent) colors.onPrimary else colors.text
            return TextView(activity).apply {
                text = caption
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setPadding(dp(activity, 10), dp(activity, 5), dp(activity, 10), dp(activity, 5))
                minimumHeight = dp(activity, 32)
                background = android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(if (accent) 0x33FFFFFF else (colors.primary and 0x00FFFFFF) or (0x24 shl 24)),
                    shape(activity, fill, 10, stroke),
                    shape(activity, android.graphics.Color.WHITE, 10, android.graphics.Color.WHITE),
                )
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = accent, filled = accent)
                isClickable = true
                isFocusable = true
                isEnabled = enabled
                alpha = if (enabled) 1f else .45f
                setOnClickListener { if (isEnabled) onClick() }
            }
        }

        lateinit var redraw: () -> Unit
        val changed = { refreshPage(); redraw() }

        fun beginPendingSwitch(source: String, recordId: String) {
            pendingSelection = source to recordId
            val token = ++pendingSelectionToken
            uiHandler.postDelayed({
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@postDelayed
                if (pendingSelectionToken == token && pendingSelection == (source to recordId)) {
                    pendingSelection = null
                    redraw()
                }
            }, 8_000L)
        }

        fun selectThirdPartyCandidate(result: com.tcrrry.lyrics.sources.DirectLyricsRepository.Result): Boolean {
            if (currentId <= 0L) return false
            val hostSnapshots = CurrentLyricsSourceStatus.availableHostSourcesProvider?.invoke(currentId).orEmpty()
            if (hostSnapshots.any { it.explicit }) {
                toast(activity, "AM++ 宿主已手动锁定自定义歌词，请先在 AM++ 中取消手动指定")
                return false
            }
            TcrrryLyricsHistory.remember(activity, currentId, result)
            TcrrryLyricsHistory.select(activity, currentId, result)
            val started = CurrentLyricsSourceStatus.refreshImmediately(currentId)
            if (started) {
                beginPendingSwitch(result.source, result.recordId)
            } else {
                pendingSelection = null
            }
            toast(
                activity,
                if (started) "正在切换：${result.source}"
                else "请重新打开歌词页后生效",
            )
            changed()
            return true
        }

        fun showCandidatePreviewDialog(
            result: com.tcrrry.lyrics.sources.DirectLyricsRepository.Result,
        ) {
            val colors = SettingsUiTheme.colors(activity)
            val preview = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.preview(
                result,
                policy.hideOpeningCredits(activity),
            )
            val detail = card(activity).apply {
                addView(title(activity, result.title.ifBlank { currentSong?.title.orEmpty() }, 19f))
                val meta = listOfNotNull(
                    result.source,
                    result.artist.takeIf(String::isNotBlank),
                    result.album.takeIf(String::isNotBlank),
                    formatDuration(result.durationMs).takeIf(String::isNotBlank),
                    if (com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.hasWordTiming(result)) "逐字" else "逐行",
                    if (com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(result.lyrics, result.romanizedLyrics, result.romanizedWordLyrics, result.wordLyrics)) "自带发音" else "无发音",
                    if (result.translatedLyrics.isNotBlank()) "自带译文" else "无译文",
                ).joinToString(" · ")
                addView(label(activity, meta, 12f, colors.secondary), fullMargin(activity, 4))
                addView(label(activity, preview.ifBlank { "（暂无可预览正文）" }, 13f, colors.text).apply {
                    setTextIsSelectable(true)
                }, fullMargin(activity, 12))
            }
            val detailDialog = bubbleDialog(activity, detail)
            detail.addView(action(activity, "选用此版本", emphasized = true) {
                if (selectThirdPartyCandidate(result)) {
                    detailDialog.dismiss()
                }
            }, fullMargin(activity, 12))
            detail.addView(action(activity, "关闭") { detailDialog.dismiss() }, fullMargin(activity, 8))
            detailDialog.show()
        }

        fun renderSourcesContainer(controlsActive: Boolean, selected: String?) {
            val colors = SettingsUiTheme.colors(activity)
            sourcesContainer.removeAllViews()
            if (currentId <= 0L) {
                sourcesContainer.addView(
                    label(activity, "暂无正在播放的歌曲", 13f, colors.secondary),
                    fullMargin(activity, 4),
                )
                return
            }
            val historyEntries = TcrrryLyricsHistory.entries(activity, currentId)
            val hostSnapshots = CurrentLyricsSourceStatus.availableHostSourcesProvider?.invoke(currentId).orEmpty()
            val appliedSource = CurrentLyricsSourceStatus.appliedSource(activity, currentId)
            val appliedProvider = LyricsSourceMenuPolicy.provider(appliedSource)
            val sourcePrefs = activity.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
            val appliedRecord = CurrentLyricsSourceStatus.appliedRecordId(activity, currentId)
                ?: appliedProvider?.let { sourcePrefs.getString("record_${currentId}_$it", null) }
            val hideCredits = policy.hideOpeningCredits(activity)

            val sourceName = activeTabSource
            val isAmpp = sourceName == LyricsSourceMenuPolicy.AMPP
            val thirdPartyItems = if (isAmpp) emptyList()
            else mergeCandidates(sourceName, historyEntries, discoveredBySource[sourceName].orEmpty())
            val itemCount = if (isAmpp) hostSnapshots.size else thirdPartyItems.size

            val statusRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    label(
                        activity,
                        when {
                            itemCount > 0 -> "$sourceName · $itemCount 条"
                            isAmpp -> "AM++ · 等待歌词文档"
                            loadingSources && !isAmpp -> "$sourceName · 检索中…"
                            else -> "$sourceName · 暂无"
                        },
                        12f,
                        colors.secondary,
                    ),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            sourcesContainer.addView(statusRow, fullMargin(activity, 2))

            fun appendExpandToggle(totalCount: Int, isExpanded: Boolean) {
                if (totalCount <= maxCollapsedCandidates) return
                val caption = if (isExpanded) {
                    "收起 ⌃"
                } else {
                    "展开更多（还有 ${totalCount - maxCollapsedCandidates} 条） ⌄"
                }
                val toggleBtn = action(activity, caption) {
                    if (isExpanded) expandedTabs.remove(sourceName) else expandedTabs.add(sourceName)
                    renderSourcesContainer(controlsActive, selected)
                }.apply {
                    minimumHeight = dp(activity, 38)
                }
                sourcesContainer.addView(toggleBtn, fullMargin(activity, 6))
            }

            if (isAmpp) {
                if (hostSnapshots.isEmpty()) {
                    sourcesContainer.addView(
                        label(activity, "尚未收到这首歌的 AM++ 歌词正文。请打开歌词页加载后再查看。", 12.5f, colors.muted),
                        fullMargin(activity, 6),
                    )
                } else {
                    val isExpanded = sourceName in expandedTabs
                    val visibleSnapshots = if (isExpanded || hostSnapshots.size <= maxCollapsedCandidates) {
                        hostSnapshots
                    } else {
                        hostSnapshots.take(maxCollapsedCandidates)
                    }
                    val activeHostIndex = visibleSnapshots.indexOfFirst { it.active }.takeIf { it >= 0 }
                        ?: if (selected == LyricsSourceMenuPolicy.AMPP && visibleSnapshots.isNotEmpty() && hostSnapshots.none { it.active }) 0 else -1
                    visibleSnapshots.forEachIndexed { snapIdx, snap ->
                        val isActive = snapIdx == activeHostIndex
                        val isPending = !isActive && selected == LyricsSourceMenuPolicy.AMPP && hostSnapshots.none { it.active }
                        val highlighted = isActive || isPending
                        val fill = when {
                            highlighted && colors.dark -> 0x36E8345C
                            highlighted -> colors.selected
                            colors.dark -> 0x1EFFFFFF
                            else -> colors.raised
                        }
                        val stroke = if (highlighted) colors.primary else colors.outline
                        val rowCard = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                            background = shape(activity, fill, 13, stroke)
                            SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = highlighted)
                            isClickable = true
                            isFocusable = true
                            isEnabled = controlsActive || !policy.lyricsReplacementEnabled(activity)
                            val topLine = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                addView(
                                    title(activity, snap.label, 14f).apply {
                                        setTextColor(if (highlighted) colors.primary else colors.text)
                                        maxLines = 1
                                        ellipsize = android.text.TextUtils.TruncateAt.END
                                    },
                                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                                )
                                if (isActive) {
                                    addView(badgePill("当前使用", accent = true))
                                } else if (isPending && snapIdx == 0) {
                                    addView(badgePill("切换中…", accent = true))
                                }
                            }
                            addView(topLine)
                            val badges = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                val timingText = when {
                                    snap.isUntimed -> "无时间轴"
                                    snap.isWordTimed -> "逐字"
                                    else -> "逐行"
                                }
                                addView(badgePill(timingText, accent = snap.isWordTimed))
                                addView(
                                    badgePill(
                                        if (snap.hasOwnPronunciation) "自带发音" else "无发音",
                                        accent = snap.hasOwnPronunciation,
                                        muted = !snap.hasOwnPronunciation,
                                    ),
                                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) },
                                )
                                addView(
                                    badgePill(
                                        if (snap.hasOwnTranslation) "自带译文" else "无译文",
                                        accent = snap.hasOwnTranslation,
                                        muted = !snap.hasOwnTranslation,
                                    ),
                                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) },
                                )
                            }
                            addView(badges, fullMargin(activity, 6))
                            if (snap.previewLine.isNotBlank()) {
                                addView(
                                    label(activity, snap.previewLine, 11.5f, colors.muted).apply {
                                        maxLines = 1
                                        ellipsize = android.text.TextUtils.TruncateAt.END
                                    },
                                    fullMargin(activity, 5),
                                )
                            }
                            setOnClickListener {
                                if (!controlsActive) {
                                    toast(activity, "已关闭插件歌词源修改，当前默认跟随宿主歌词")
                                    return@setOnClickListener
                                }
                                CurrentLyricsSourceStatus.selectSource(activity, currentId, LyricsSourceMenuPolicy.AMPP)
                                val started = CurrentLyricsSourceStatus.refreshImmediately(currentId)
                                if (started) {
                                    beginPendingSwitch(LyricsSourceMenuPolicy.AMPP, "")
                                } else {
                                    pendingSelection = null
                                }
                                toast(activity, if (started) "正在切换为 AM++ 歌词" else "请重新打开歌词页后生效")
                                changed()
                            }
                        }
                        sourcesContainer.addView(rowCard, fullMargin(activity, 6))
                    }
                    appendExpandToggle(hostSnapshots.size, isExpanded)
                }
            } else {
                if (thirdPartyItems.isEmpty() && !loadingSources) {
                    sourcesContainer.addView(
                        label(
                            activity,
                            browseError ?: "暂未搜到 $sourceName 可用歌词",
                            12.5f,
                            colors.muted,
                        ),
                        fullMargin(activity, 6),
                    )
                }
                val isExpanded = sourceName in expandedTabs
                val visibleItems = if (isExpanded || thirdPartyItems.size <= maxCollapsedCandidates) {
                    thirdPartyItems
                } else {
                    thirdPartyItems.take(maxCollapsedCandidates)
                }
                val appliedActiveId = if (appliedProvider == sourceName) {
                    appliedRecord?.takeIf(String::isNotBlank)
                } else if (appliedProvider == null && pendingSelection == null && selected == sourceName &&
                    CurrentLyricsSourceStatus.candidateSource(activity, currentId) == "desktop-lyrics:$sourceName"
                ) {
                    sourcePrefs.getString("record_${currentId}_$sourceName", null)?.takeIf(String::isNotBlank)
                } else null
                visibleItems.forEach { result ->
                    val isActive = appliedActiveId != null && result.recordId == appliedActiveId
                    val isPending = !isActive && pendingSelection == (result.source to result.recordId)
                    val highlighted = isActive || isPending
                    val fill = when {
                        highlighted && colors.dark -> 0x36E8345C
                        highlighted -> colors.selected
                        colors.dark -> 0x1EFFFFFF
                        else -> colors.raised
                    }
                    val stroke = if (highlighted) colors.primary else colors.outline
                    val hasWord = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.hasWordTiming(result)
                    val hasPron = com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(result.lyrics, result.romanizedLyrics, result.romanizedWordLyrics, result.wordLyrics)
                    val hasTrans = result.translatedLyrics.isNotBlank()
                    val snippet = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.preview(result, hideCredits)
                        .lineSequence().map(String::trim).firstOrNull { it.isNotBlank() }.orEmpty()

                    val rowCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                        background = shape(activity, fill, 13, stroke)
                        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = highlighted)
                        isClickable = true
                        isFocusable = true
                        isEnabled = controlsActive
                        alpha = if (controlsActive) 1f else .45f
                        val topLine = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(
                                title(activity, result.title.ifBlank { currentSong?.title.orEmpty() }, 14f).apply {
                                    setTextColor(if (highlighted) colors.primary else colors.text)
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                },
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                            )
                            formatDuration(result.durationMs).takeIf(String::isNotBlank)?.let { dur ->
                                addView(
                                    label(activity, dur, 11.5f, colors.secondary).apply {
                                        setPadding(dp(activity, 6), 0, dp(activity, if (highlighted) 6 else 0), 0)
                                    },
                                )
                            }
                            if (isActive) {
                                addView(badgePill("当前使用", accent = true))
                            } else if (isPending) {
                                addView(badgePill("切换中…", accent = true))
                            }
                        }
                        addView(topLine)
                        val subMeta = listOfNotNull(
                            result.artist.takeIf(String::isNotBlank),
                            result.album.takeIf(String::isNotBlank),
                        ).joinToString(" · ")
                        if (subMeta.isNotBlank()) {
                            addView(
                                label(activity, subMeta, 12f, colors.secondary).apply {
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                },
                                fullMargin(activity, 2),
                            )
                        }
                        val badges = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(badgePill(if (hasWord) "逐字" else "逐行", accent = hasWord))
                            addView(
                                badgePill(
                                    if (hasPron) "自带发音" else "无发音",
                                    accent = hasPron,
                                    muted = !hasPron,
                                ),
                                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) },
                            )
                            addView(
                                badgePill(
                                    if (hasTrans) "自带译文" else "无译文",
                                    accent = hasTrans,
                                    muted = !hasTrans,
                                ),
                                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) },
                            )
                        }
                        addView(badges, fullMargin(activity, 6))
                        if (snippet.isNotBlank()) {
                            addView(
                                label(activity, snippet, 11.5f, colors.muted).apply {
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                },
                                fullMargin(activity, 5),
                            )
                        }
                        setOnClickListener {
                            if (!isEnabled) return@setOnClickListener
                            selectThirdPartyCandidate(result)
                        }
                        setOnLongClickListener {
                            showCandidatePreviewDialog(result)
                            true
                        }
                    }
                    sourcesContainer.addView(rowCard, fullMargin(activity, 6))
                }
                appendExpandToggle(thirdPartyItems.size, isExpanded)
            }
        }

        var renderLrcLibSection: ((Boolean) -> Unit)? = null

        fun loadCandidates(forceRefresh: Boolean) {
            val reqId = currentId
            if (reqId <= 0L) return
            val track = CurrentLyricsSourceStatus.currentTrackProvider?.invoke(reqId)
            val queryTitle = track?.title?.takeIf(String::isNotBlank) ?: currentSong?.title.orEmpty()
            val queryArtist = track?.artist?.takeIf(String::isNotBlank) ?: currentSong?.artist.orEmpty()
            if (queryTitle.isBlank()) return
            loadingSources = true
            browseError = null
            val controlsActive = policy.lyricsReplacementEnabled(activity) && reqId > 0L
            refreshBtnRef?.let { btn ->
                btn.text = "刷新中"
                btn.isEnabled = false
                btn.alpha = .45f
            }
            val curSel = CurrentLyricsSourceStatus.selectedSource(activity, reqId)
            renderSourcesContainer(controlsActive, curSel)
            renderLrcLibSection?.invoke(controlsActive)
            browseWorker.execute {
                val repo = com.tcrrry.lyrics.sources.DirectLyricsRepository()
                val outcome = runCatching {
                    repo.browseAllSources(
                        track = queryTitle,
                        artist = queryArtist,
                        album = track?.album.orEmpty(),
                        expectedDurationMs = track?.durationMs ?: 0L,
                        limitPerSource = 5,
                        appleMusicId = reqId,
                        forceRefresh = forceRefresh,
                        onSourceReady = { source, list ->
                            uiHandler.post {
                                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || currentId != reqId) return@post
                                discoveredBySource = discoveredBySource + (source to list)
                                val activeNow = policy.lyricsReplacementEnabled(activity) && currentId > 0L
                                if (source == activeTabSource) {
                                    renderSourcesContainer(
                                        activeNow,
                                        CurrentLyricsSourceStatus.selectedSource(activity, currentId),
                                    )
                                }
                                renderLrcLibSection?.invoke(activeNow)
                            }
                        },
                    )
                }
                uiHandler.post {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || currentId != reqId) return@post
                    loadingSources = false
                    outcome.onSuccess { all ->
                        discoveredBySource = all
                    }.onFailure { err ->
                        browseError = err.message?.take(80) ?: "检索失败"
                    }
                    val nowActive = policy.lyricsReplacementEnabled(activity) && currentId > 0L
                    refreshBtnRef?.let { btn ->
                        btn.text = "刷新"
                        btn.isEnabled = nowActive
                        btn.alpha = if (nowActive) 1f else .45f
                    }
                    renderSourcesContainer(nowActive, CurrentLyricsSourceStatus.selectedSource(activity, currentId))
                    renderLrcLibSection?.invoke(nowActive)
                }
            }
        }

        fun ensureTabBar(order: List<String>) {
            if (activeTabSource !in order) activeTabSource = order.first()
            val selectedIdx = order.indexOf(activeTabSource).coerceAtLeast(0)
            if (renderedTabOrder != order || tabControl == null) {
                renderedTabOrder = order
                tabSlot.removeAllViews()
                tabControl = SettingsSegmentedControl(
                    activity,
                    "歌词源切换",
                    order.map(::shortTabLabel),
                    selectedIdx,
                ) { idx ->
                    activeTabSource = order[idx]
                    val nowActive = policy.lyricsReplacementEnabled(activity) && currentId > 0L
                    renderSourcesContainer(nowActive, CurrentLyricsSourceStatus.selectedSource(activity, currentId))
                }.apply { inlineGlass = true }
                tabSlot.addView(tabControl, fullMargin(activity, 0))
            } else {
                tabControl?.select(selectedIdx)
            }
            tabSlot.visibility = if (currentId > 0L) View.VISIBLE else View.GONE
        }

        redraw = {
            val colors = SettingsUiTheme.colors(activity)
            val replacementEnabled = policy.lyricsReplacementEnabled(activity)
            val controlsActive = replacementEnabled && currentId > 0L
            val selected = if (currentId > 0L) CurrentLyricsSourceStatus.selectedSource(activity, currentId) else null
            val appliedSrc = if (currentId > 0L) CurrentLyricsSourceStatus.appliedSource(activity, currentId) else null
            val candSrc = if (currentId > 0L) CurrentLyricsSourceStatus.candidateSource(activity, currentId) else null
            val appliedProvider = if (currentId > 0L) LyricsSourceMenuPolicy.provider(appliedSrc) else null
            val candProvider = if (currentId > 0L) LyricsSourceMenuPolicy.provider(candSrc) else null
            val provider = appliedProvider ?: selected
            val appliedRec = if (currentId > 0L) CurrentLyricsSourceStatus.appliedRecordId(activity, currentId) else null
            val sourcePrefs = activity.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
            pendingSelection?.let { (pSrc, pRec) ->
                val preparedRec = (appliedProvider ?: candProvider)?.let { sourcePrefs.getString("record_${currentId}_$it", null) }
                val appliedMatched = appliedProvider == pSrc && (pRec.isBlank() || appliedRec == null || appliedRec == pRec)
                val candMatched = appliedProvider == null && candProvider == pSrc && (pRec.isBlank() || preparedRec == pRec)
                if (appliedMatched || candMatched) {
                    pendingSelection = null
                }
            }
            val order = policy.sourceOrder(activity)

            topBox.removeAllViews()
            topBox.addView(
                title(
                    activity,
                    if (currentId > 0L) "${currentSong?.title.orEmpty()} · ${currentSong?.artist.orEmpty()}" else "暂无播放歌曲",
                    15.5f,
                ).apply {
                    setTextColor(colors.text)
                },
                fullMargin(activity, 2),
            )
            topBox.addView(
                sourceStatusLabel(activity, { CurrentLyricsSourceStatus.description(activity, currentId) }, songId = currentId),
                fullMargin(activity, 10),
            )

            if (!replacementEnabled) {
                topBox.addView(
                    label(activity, "已关闭插件歌词源修改（当前跟随 AM++ 宿主选择的歌词）", 12.5f, colors.secondary),
                    fullMargin(activity, 12),
                )
            }
            val isAutoSource = selected == null
            val autoSelectButton = TextView(activity).apply {
                text = "自动选择"
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                minimumHeight = dp(activity, 38)
                setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
                val autoFill = when {
                    isAutoSource && colors.dark -> 0x36E8345C
                    isAutoSource -> colors.selected
                    colors.dark -> 0x22FFFFFF
                    else -> colors.raised
                }
                val autoStroke = if (isAutoSource) colors.primary else colors.outline
                setTextColor(if (isAutoSource) colors.primary else colors.text)
                isSelected = isAutoSource
                background = android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf((colors.primary and 0x00FFFFFF) or (0x24 shl 24)),
                    shape(activity, autoFill, 10, autoStroke),
                    shape(activity, android.graphics.Color.WHITE, 10, android.graphics.Color.WHITE),
                )
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = isAutoSource)
                isClickable = true
                isFocusable = true
                isEnabled = controlsActive
                alpha = if (controlsActive) 1f else .45f
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    if (CurrentLyricsSourceStatus.selectedSource(activity, currentId) == null) {
                        toast(activity, "当前已是自动选择模式")
                        return@setOnClickListener
                    }
                    CurrentLyricsSourceStatus.resetMatching(activity, currentId)
                    pendingSelection = null
                    CurrentLyricsSourceStatus.refreshImmediately(currentId)
                    toast(activity, "已切回自动选择歌词源")
                    changed()
                }
            }
            val sourceOrderButton = compactTagButton("来源顺序", accent = false, enabled = replacementEnabled) {
                showSourceOrderEditor(activity, currentId, changed)
            }.apply {
                textSize = 13f
                minimumHeight = dp(activity, 38)
            }
            val refreshButton = compactTagButton(if (loadingSources) "刷新中" else "刷新", accent = false, enabled = controlsActive && !loadingSources) {
                loadCandidates(forceRefresh = true)
            }.apply {
                textSize = 13f
                minimumHeight = dp(activity, 38)
            }
            refreshBtnRef = refreshButton
            val headerActionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                addView(autoSelectButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 6)
                })
                addView(sourceOrderButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 6)
                })
                addView(refreshButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            topBox.addView(headerActionsRow, fullMargin(activity, 12))

            ensureTabBar(order)
            renderSourcesContainer(controlsActive, selected)

            renderLrcLibSection = { ctrlActive ->
                lrcLibSlot.removeAllViews()
                if (currentId <= 0L) {
                    lrcLibSlot.visibility = View.GONE
                } else {
                    val curSelected = CurrentLyricsSourceStatus.selectedSource(activity, currentId)
                    val curApplied = CurrentLyricsSourceStatus.appliedSource(activity, currentId)
                    val curAppliedProvider = LyricsSourceMenuPolicy.provider(curApplied)
                    val curAppliedRec = CurrentLyricsSourceStatus.appliedRecordId(activity, currentId)
                    val curSourcePrefs = activity.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE)
                    val usingLrcLib = curAppliedProvider == LyricsSourceMenuPolicy.LRCLIB || curSelected == LyricsSourceMenuPolicy.LRCLIB
                    val hostSnapshots = CurrentLyricsSourceStatus.availableHostSourcesProvider?.invoke(currentId).orEmpty()
                    val amHasTimed = hostSnapshots.any { !it.isUntimed }
                    val historyEntries = TcrrryLyricsHistory.entries(activity, currentId)
                    val thirdPartyTimedSources = LyricsSourceMenuPolicy.thirdPartySources.count { src ->
                        mergeCandidates(src, historyEntries, discoveredBySource[src].orEmpty()).any { candidate ->
                            com.tcrrry.lyrics.sources.DirectLyricsRepository.isConfidentTimedCandidate(candidate)
                        }
                    }
                    val showLrcLib = LyricsSourceMenuPolicy.shouldShowLrcLibFallback(
                        usingLrcLib = usingLrcLib,
                        loadingSources = loadingSources,
                        amHasTimed = amHasTimed,
                        thirdPartyTimedSources = thirdPartyTimedSources,
                    )

                    if (!showLrcLib) {
                        lrcLibSlot.visibility = View.GONE
                    } else {
                        lrcLibSlot.visibility = View.VISIBLE
                        val lrclibHistory = historyEntries.filter { it.source == LyricsSourceMenuPolicy.LRCLIB }
                        val mergedLrcLib = mergeCandidates(LyricsSourceMenuPolicy.LRCLIB, lrclibHistory, lrclibItems)
                        if (ctrlActive &&
                            !loadingLrclib &&
                            mergedLrcLib.isEmpty() &&
                            lrclibAutoSearchedSongId != currentId &&
                            policy.lrclibFallbackEnabled(activity)
                        ) {
                            val reqId = currentId
                            val track = CurrentLyricsSourceStatus.currentTrackProvider?.invoke(reqId)
                            val queryTitle = track?.title?.takeIf(String::isNotBlank) ?: currentSong?.title.orEmpty()
                            val queryArtist = track?.artist?.takeIf(String::isNotBlank) ?: currentSong?.artist.orEmpty()
                            if (queryTitle.isNotBlank()) {
                                lrclibAutoSearchedSongId = reqId
                                loadingLrclib = true
                                lrclibBrowseError = null
                                browseWorker.execute {
                                    val list = runCatching {
                                        com.tcrrry.lyrics.sources.DirectLyricsRepository().browseLrcLib(
                                            track = queryTitle,
                                            artist = queryArtist,
                                            album = track?.album.orEmpty(),
                                            expectedDurationMs = track?.durationMs ?: 0L,
                                            limit = 5,
                                        )
                                    }
                                    uiHandler.post {
                                        if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || currentId != reqId) return@post
                                        loadingLrclib = false
                                        list.onSuccess {
                                            lrclibItems = it
                                            if (it.isEmpty()) lrclibBrowseError = "暂无结果"
                                        }.onFailure { err ->
                                            lrclibBrowseError = err.message?.take(60) ?: "检索失败"
                                        }
                                        redraw()
                                    }
                                }
                            }
                        }
                        val lrcCard = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                            val fill = when {
                                usingLrcLib && colors.dark -> 0x2AE8345C
                                usingLrcLib -> colors.selected
                                colors.dark -> 0x16FFFFFF
                                else -> colors.raised
                            }
                            background = shape(activity, fill, 14, if (usingLrcLib) colors.primary else colors.outline)
                            SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = usingLrcLib)
                            val head = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                val infoCol = LinearLayout(activity).apply {
                                    orientation = LinearLayout.VERTICAL
                                    addView(LinearLayout(activity).apply {
                                        orientation = LinearLayout.HORIZONTAL
                                        gravity = Gravity.CENTER_VERTICAL
                                        addView(title(activity, "LRCLIB", 13.5f).apply {
                                            setTextColor(if (usingLrcLib) colors.primary else colors.text)
                                        })
                                        if (usingLrcLib) {
                                            addView(badgePill("当前使用", accent = true), LinearLayout.LayoutParams(-2, -2).apply {
                                                marginStart = dp(activity, 6)
                                            })
                                        }
                                    })
                                    val subText = when {
                                        loadingLrclib -> "检索中…"
                                        lrclibBrowseError != null -> lrclibBrowseError!!
                                        mergedLrcLib.isNotEmpty() -> "${mergedLrcLib.size} 条"
                                        else -> null
                                    }
                                    if (subText != null) {
                                        addView(label(activity, subText, 11.5f, colors.secondary), fullMargin(activity, 2))
                                    }
                                }
                                addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    marginEnd = dp(activity, 8)
                                })
                                addView(compactTagButton(
                                    caption = if (loadingLrclib) "检索中" else if (mergedLrcLib.isEmpty()) "搜索" else "重搜",
                                    accent = usingLrcLib,
                                    enabled = ctrlActive && !loadingLrclib,
                                ) {
                                    val reqId = currentId
                                    if (reqId <= 0L) return@compactTagButton
                                    val track = CurrentLyricsSourceStatus.currentTrackProvider?.invoke(reqId)
                                    val queryTitle = track?.title?.takeIf(String::isNotBlank) ?: currentSong?.title.orEmpty()
                                    val queryArtist = track?.artist?.takeIf(String::isNotBlank) ?: currentSong?.artist.orEmpty()
                                    if (queryTitle.isBlank()) return@compactTagButton
                                    loadingLrclib = true
                                    lrclibBrowseError = null
                                    redraw()
                                    browseWorker.execute {
                                        val list = runCatching {
                                            com.tcrrry.lyrics.sources.DirectLyricsRepository().browseLrcLib(
                                                track = queryTitle,
                                                artist = queryArtist,
                                                album = track?.album.orEmpty(),
                                                expectedDurationMs = track?.durationMs ?: 0L,
                                                limit = 5,
                                            )
                                        }
                                        uiHandler.post {
                                            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || currentId != reqId) return@post
                                            loadingLrclib = false
                                            list.onSuccess {
                                                lrclibItems = it
                                                if (it.isEmpty()) lrclibBrowseError = "暂无结果"
                                            }.onFailure { err ->
                                                lrclibBrowseError = err.message?.take(60) ?: "检索失败"
                                            }
                                            redraw()
                                        }
                                    }
                                })
                            }
                            addView(head)
                            val lrcActiveId = if (curAppliedProvider == LyricsSourceMenuPolicy.LRCLIB) {
                                (curAppliedRec ?: curSourcePrefs.getString("record_${currentId}_${LyricsSourceMenuPolicy.LRCLIB}", null))
                                    ?.takeIf(String::isNotBlank)
                            } else null
                            mergedLrcLib.take(3).forEach { result ->
                                val isActive = lrcActiveId != null && result.recordId == lrcActiveId
                                val isPending = !isActive && pendingSelection == (result.source to result.recordId)
                                val hi = isActive || isPending
                                val itemCard = LinearLayout(activity).apply {
                                    orientation = LinearLayout.VERTICAL
                                    setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                                    background = shape(
                                        activity,
                                        when {
                                            hi && colors.dark -> 0x36E8345C
                                            hi -> colors.selected
                                            colors.dark -> 0x1EFFFFFF
                                            else -> colors.raised
                                        },
                                        11,
                                        if (hi) colors.primary else colors.outline,
                                    )
                                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = hi)
                                    isClickable = true
                                    isFocusable = true
                                    isEnabled = ctrlActive
                                    alpha = if (ctrlActive) 1f else .45f
                                    val rowTop = LinearLayout(activity).apply {
                                        orientation = LinearLayout.HORIZONTAL
                                        gravity = Gravity.CENTER_VERTICAL
                                        addView(title(activity, result.title.ifBlank { currentSong?.title.orEmpty() }, 13.5f).apply {
                                            setTextColor(if (hi) colors.primary else colors.text)
                                            maxLines = 1
                                            ellipsize = android.text.TextUtils.TruncateAt.END
                                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                        formatDuration(result.durationMs).takeIf(String::isNotBlank)?.let { dur ->
                                            addView(label(activity, dur, 11f, colors.secondary).apply {
                                                setPadding(dp(activity, 6), 0, dp(activity, if (hi) 6 else 0), 0)
                                            })
                                        }
                                        if (isActive) addView(badgePill("当前使用", accent = true))
                                        else if (isPending) addView(badgePill("切换中…", accent = true))
                                    }
                                    addView(rowTop)
                                    val subMeta = listOfNotNull(
                                        result.artist.takeIf(String::isNotBlank),
                                        result.album.takeIf(String::isNotBlank),
                                    ).joinToString(" · ")
                                    if (subMeta.isNotBlank()) {
                                        addView(label(activity, subMeta, 11.5f, colors.secondary).apply {
                                            maxLines = 1
                                            ellipsize = android.text.TextUtils.TruncateAt.END
                                        }, fullMargin(activity, 2))
                                    }
                                    val hasTimed = result.lyrics.lineSequence().any { it.trim().startsWith("[") }
                                    val snippet = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.preview(
                                        result,
                                        policy.hideOpeningCredits(activity),
                                    )
                                        .lineSequence().map(String::trim).firstOrNull { it.isNotBlank() }.orEmpty()
                                    addView(LinearLayout(activity).apply {
                                        orientation = LinearLayout.HORIZONTAL
                                        addView(badgePill(if (hasTimed) "逐行时间轴" else "纯文本", accent = hasTimed))
                                        if (snippet.isNotBlank()) {
                                            addView(label(activity, snippet, 11f, colors.muted).apply {
                                                maxLines = 1
                                                ellipsize = android.text.TextUtils.TruncateAt.END
                                                setPadding(dp(activity, 8), 0, 0, 0)
                                            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                        }
                                    }, fullMargin(activity, 4))
                                    setOnClickListener { if (isEnabled) selectThirdPartyCandidate(result) }
                                    setOnLongClickListener { showCandidatePreviewDialog(result); true }
                                }
                                addView(itemCard, fullMargin(activity, 6))
                            }
                        }
                        lrcLibSlot.addView(lrcCard, fullMargin(activity, 10))
                    }
                }
            }
            renderLrcLibSection?.invoke(controlsActive)

            bottomBox.removeAllViews()
            val offsetValue = label(activity, formatOffset(provider?.let { CurrentLyricsSourceStatus.offsetMs(activity, currentId, it) } ?: 0),
                14f, colors.text)
            bottomBox.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(title(activity, "歌词偏移", 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(offsetValue)
            }, fullMargin(activity, 14))
            val slider = offsetSlider(activity, currentId, provider, offsetValue).apply {
                if (!controlsActive) {
                    isEnabled = false
                    alpha = .45f
                }
            }
            bottomBox.addView(slider, fullMargin(activity, 10))
            bottomBox.addView(action(activity, "重置偏移") {
                if (provider != null) {
                    CurrentLyricsSourceStatus.setOffsetMs(activity, currentId, provider, 0)
                    slider.progress = 50
                    CurrentLyricsSourceStatus.refreshSilently(currentId)
                }
            }.apply { isEnabled = slider.isEnabled; alpha = if (isEnabled) 1f else .45f }, fullMargin(activity, 8))

            bottomBox.addView(menuRow(activity, "翻译与发音",
                com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.menuSummary(activity, currentId)) {
                showAuxiliarySourceAdjustDialog(activity, currentId, currentSong, changed)
            }.apply {
                isEnabled = currentId > 0L
                alpha = if (currentId > 0L) 1f else .45f
            }, fullMargin(activity, 14))

            bottomBox.addView(
                checkLyricsSourcesAction(activity),
                fullMargin(activity, 14),
            )
            val masterFill = when {
                replacementEnabled && colors.dark -> 0x34E8345C
                replacementEnabled -> 0xD6FCE8EC.toInt()
                colors.dark -> 0x1EFFFFFF
                else -> 0xCCFFFFFF.toInt()
            }
            val masterStroke = when {
                replacementEnabled && colors.dark -> 0x80FF8BA1.toInt()
                replacementEnabled -> colors.primary
                colors.dark -> 0x38FFFFFF
                else -> 0x22000000
            }
            bottomBox.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
                background = shape(activity, masterFill, 16, masterStroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = replacementEnabled)
                addView(binaryChoice(activity, "插件歌词源修改", replacementEnabled) { enabled ->
                    policy.updateLyricsReplacementEnabled(activity, enabled)
                    if (currentId > 0L) CurrentLyricsSourceStatus.refresh(currentId)
                    toast(activity, if (enabled) "已开启插件歌词源修改" else "已关闭插件歌词源修改，将跟随 AM++ 宿主选择的歌词")
                    changed()
                })
                addView(label(
                    activity,
                    if (replacementEnabled) "开启时自动匹配与切换第三方歌词源"
                    else "已关闭，跟随 AM++ 宿主歌词",
                    12f,
                    if (replacementEnabled) colors.text else colors.secondary,
                ), fullMargin(activity, 8))
            }, fullMargin(activity, 18))
        }
        val songSub = CurrentLyricsSourceStatus.subscribeSongChanges { nextSong ->
            uiHandler.post {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                val nextId = nextSong?.appleMusicId ?: 0L
                if (nextId != currentId || nextSong?.title != currentSong?.title) {
                    currentId = nextId
                    currentSong = nextSong
                    discoveredBySource = emptyMap()
                    lrclibItems = emptyList()
                    loadingLrclib = false
                    lrclibBrowseError = null
                    expandedTabs.clear()
                    browseError = null
                    loadingSources = false
                    pendingSelection = null
                    activeTabSource = (if (currentId > 0L) {
                        CurrentLyricsSourceStatus.selectedSource(activity, currentId)
                            ?: LyricsSourceMenuPolicy.provider(CurrentLyricsSourceStatus.appliedSource(activity, currentId))
                    } else null) ?: policy.sourceOrder(activity).first()
                    redraw()
                    if (currentId > 0L && policy.lyricsReplacementEnabled(activity)) {
                        loadCandidates(forceRefresh = false)
                    }
                    refreshPage()
                }
            }
        }
        val appliedSub = CurrentLyricsSourceStatus.subscribeAppliedChanges { appliedId ->
            uiHandler.post {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                if (appliedId == currentId) redraw()
            }
        }
        val outcomeSub = CurrentLyricsSourceStatus.subscribeRefreshOutcomes { outId, success ->
            uiHandler.post {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                if (outId == currentId) {
                    pendingSelection = null
                    redraw()
                    if (!success) {
                        toast(activity, "切换未生效，请重试或换其他版本")
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            songSub.close()
            appliedSub.close()
            outcomeSub.close()
            browseWorker.shutdownNow()
        }
        redraw()
        dialog.show()
        if (!browseTriggered && currentId > 0L && policy.lyricsReplacementEnabled(activity)) {
            browseTriggered = true
            loadCandidates(forceRefresh = false)
        }
    }

    private fun showLyricsPreferences(activity: Activity, id: Long, refreshPage: () -> Unit) {
        val body = card(activity)
        val dialog = bubbleDialog(activity, body)
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        lateinit var redraw: () -> Unit
        redraw = {
            body.removeAllViews()
            body.addView(title(activity, "歌词偏好", 20f))
            if (supportsLyricKtControls()) {
                body.addView(menuRow(activity, "歌词亮度", "调整正文、发音与译文") {
                    showLyricBrightness(activity)
                }, fullMargin(activity, 14))
                body.addView(menuRow(activity, "歌词排版顺序",
                    policy.lyricLayoutOrder(activity).joinToString(" › ", transform = policy::lyricLayoutSlotLabel)) {
                    showLyricLayoutOrderEditor(activity) {
                        refreshPage()
                        redraw()
                    }
                }, fullMargin(activity, 14))
                val marginSummary = if (policy.customHorizontalMarginEnabled(activity)) {
                    val dpVal = policy.horizontalMarginDp(activity)
                    val syncSuffix = if (policy.syncPlayerHorizontalMargin(activity)) "同步底部" else "仅歌词"
                    "${dpVal}dp · $syncSuffix"
                } else {
                    "跟随原生"
                }
                body.addView(menuRow(activity, "歌词左右边距", marginSummary) {
                    showLyricHorizontalMargin(activity) {
                        redraw()
                    }
                }, fullMargin(activity, 14))
            }
            body.addView(segmentedChoice(activity, "匹配优先级", listOf("质量优先", "逐字优先"),
                if (policy.qualityFirst(activity)) 0 else 1, inlineGlass = true) { which ->
                policy.update(activity, quality = which == 0)
                CurrentLyricsSourceStatus.refreshSilently(id)
                refreshPage()
            }, fullMargin(activity, 14))
            body.addView(segmentedChoice(activity, "发音排版", listOf("整行发音", "字词对应"),
                if (policy.rubyPronunciation(activity)) 1 else 0, inlineGlass = true) { which ->
                val enabled = which == 1
                policy.updateRubyPronunciation(activity, enabled)
                com.tcrrry.lyrics.engine.hook.RubyPronunciationRows.refreshMode(enabled)
                CurrentLyricsSourceStatus.refreshSilently(id)
                refreshPage()
            }, fullMargin(activity, 14))
            body.addView(binaryChoice(activity, "隐藏开头署名", policy.hideOpeningCredits(activity)) { enabled ->
                policy.updateHideOpeningCredits(activity, enabled)
                CurrentLyricsSourceStatus.refreshSilently(id)
                refreshPage()
            }, fullMargin(activity, 14))
            body.addView(menuRow(activity, "自动匹配来源顺序",
                "首选 · " + policy.sourceOrder(activity).first()) {
                showSourceOrderEditor(activity, id) {
                    refreshPage()
                    redraw()
                }
            }, fullMargin(activity, 14))
        }
        redraw()
        dialog.show()
    }

    private fun showLyricBrightness(activity: Activity) {
        val body = card(activity)
        body.addView(title(activity, "歌词亮度", 20f))
        body.addView(lyricContrastControls(activity), fullMargin(activity, 12))
        bubbleDialog(activity, body, compact = true).show()
    }

    private fun showLyricHorizontalMargin(activity: Activity, onChanged: () -> Unit) {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        val dialog = bubbleDialog(activity, body, compact = true)
        lateinit var redraw: () -> Unit
        redraw = {
            body.removeAllViews()
            body.addView(title(activity, "歌词左右边距", 20f))
            val enabled = policy.customHorizontalMarginEnabled(activity)
            val currentDp = policy.horizontalMarginDp(activity)
            val syncPlayer = policy.syncPlayerHorizontalMargin(activity)

            body.addView(binaryChoice(activity, "自定义左右边距", enabled) { checked ->
                policy.updateCustomHorizontalMarginEnabled(activity, checked)
                onChanged()
                redraw()
            }, fullMargin(activity, 14))

            val sliderBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                alpha = if (enabled) 1f else 0.45f
            }
            val valueLabel = label(activity, "${currentDp} dp", 14f, colors.secondary).apply {
                setSingleLine()
                fontFeatureSettings = "tnum"
            }
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    label(activity, "左右留白", 15f, colors.text),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(valueLabel)
            }
            sliderBox.addView(row, fullMargin(activity, 6))
            val slider = settingsSlider(activity).apply {
                min = policy.MIN_HORIZONTAL_MARGIN_DP
                max = policy.MAX_HORIZONTAL_MARGIN_DP
                progress = currentDp
                isEnabled = enabled
                contentDescription = "左右留白"
                minimumHeight = dp(activity, 40)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                        valueLabel.text = "$progress dp"
                        if (fromUser && policy.customHorizontalMarginEnabled(activity)) {
                            policy.updateHorizontalMarginDp(activity, progress)
                            onChanged()
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        if (policy.customHorizontalMarginEnabled(activity)) {
                            policy.updateHorizontalMarginDp(activity, progress)
                            onChanged()
                        }
                    }
                })
            }
            sliderBox.addView(slider)
            sliderBox.addView(
                label(
                    activity,
                    "默认原生约 32dp，歌词页顶部小封面边距约 28.5dp；调至 24–28dp 可更舒展并与顶部自然对齐。",
                    12f,
                    colors.secondary,
                ),
                fullMargin(activity, 4),
            )
            body.addView(sliderBox, fullMargin(activity, 12))

            body.addView(
                binaryChoice(
                    activity,
                    "同步调整播放器底部边距",
                    syncPlayer,
                    enabled = enabled,
                ) { checked ->
                    policy.updateSyncPlayerHorizontalMargin(activity, checked)
                    onChanged()
                    redraw()
                },
                fullMargin(activity, 14),
            )
            body.addView(
                label(
                    activity,
                    "同步联动独立播放器的进度条、控制栏与左下/右下按钮左右边距（不影响顶部封面展开动画）。",
                    12f,
                    colors.secondary,
                ).apply { alpha = if (enabled) 1f else 0.55f },
                fullMargin(activity, 4),
            )

            body.addView(
                label(activity, "恢复默认", 13f, colors.primary).apply {
                    minimumHeight = dp(activity, 44)
                    gravity = Gravity.CENTER
                    setPadding(dp(activity, 8), 0, dp(activity, 8), 0)
                    isFocusable = true
                    setOnClickListener {
                        policy.resetHorizontalMargin(activity)
                        onChanged()
                        redraw()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { gravity = Gravity.END; topMargin = dp(activity, 4) },
            )
        }
        redraw()
        dialog.show()
    }

    internal fun lyricContrastControls(activity: Activity): LinearLayout {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.setPaddingRelative(dp(activity, 8), 0, dp(activity, 8), 0)
        val sliders = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.BrightnessChannel.values().map { channel ->
            addPercentSlider(activity, body, channel.label, channel.progress(activity), 0, 100) {
                channel.save(activity, it)
            }
        }
        body.addView(label(activity, "恢复默认", 13f, SettingsUiTheme.colors(activity).primary).apply {
            minimumHeight = dp(activity, 48)
            gravity = Gravity.CENTER
            setPadding(dp(activity, 8), 0, dp(activity, 8), 0)
            isFocusable = true
            setOnClickListener {
                policy.resetTextBrightness(activity)
                sliders.forEach { it.progress = 50 }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.END })
        return body
    }

    internal fun settingsSlider(activity: Activity): SeekBar {
        val colors = SettingsUiTheme.colors(activity)
        val thickness = dp(activity, 8)
        fun capsule(color: Int) = GradientDrawable().apply {
            cornerRadius = dp(activity, 20).toFloat()
            setColor(color)
        }
        val fill = android.graphics.drawable.ScaleDrawable(capsule(colors.primary), Gravity.LEFT, 1f, -1f)
        val track = android.graphics.drawable.LayerDrawable(arrayOf(capsule(colors.outline), fill)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            for (index in 0..1) {
                setLayerHeight(index, thickness)
                setLayerGravity(index, Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL)
            }
        }
        return SeekBar(activity).apply {
            progressTintList = null
            progressBackgroundTintList = null
            thumbTintList = null
            splitTrack = false
            progressDrawable = track
            thumb = capsule(android.graphics.Color.WHITE).apply {
                setSize(dp(activity, 24), dp(activity, 20))
                setStroke(dp(activity, 1), colors.outline)
            }
            thumbOffset = dp(activity, 12)
            setPaddingRelative(dp(activity, 14), 0, dp(activity, 14), 0)
            minimumHeight = dp(activity, 48)
        }
    }

    private fun addPercentSlider(activity: Activity, body: LinearLayout, name: String, initial: Int, low: Int, high: Int, save: (Int) -> Unit): SeekBar {
        val colors = SettingsUiTheme.colors(activity)
        val value = label(activity, "$initial%", 14f, colors.secondary).apply {
            setSingleLine()
            fontFeatureSettings = "tnum"
        }
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(activity, name, 15f, colors.text),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value)
        }
        body.addView(row, fullMargin(activity, 6))
        return settingsSlider(activity).apply {
            min = low; max = high; progress = initial; contentDescription = name
            minimumHeight = dp(activity, 40)


            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) { value.text = "$progress%" }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) { save(progress) }
            })
            body.addView(this)
        }
    }

    private fun showLanguageSettings(activity: Activity, id: Long, refreshPage: () -> Unit) {
        val body = card(activity)
        val dialog = bubbleDialog(activity, body, compact = true, fixedHeight = true)
        lateinit var redraw: () -> Unit
        redraw = {
            body.removeAllViews()
            body.addView(title(activity, "翻译与注音", 20f))
            renderTranslationSettings(activity, body, id, refreshPage)
            val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
            body.addView(binaryChoice(activity, "繁体转简体", policy.simplifiedChinese(activity)) { enabled ->
                policy.updateSimplifiedChinese(activity, enabled)
                CurrentLyricsSourceStatus.refreshSilently(id)
                refreshPage()
            }, fullMargin(activity, 14))
            val prefs = activity.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
            body.addView(title(activity, "离线注音", 17f), fullMargin(activity, 20))
            body.addView(binaryChoice(activity, "日语注音", prefs.getBoolean("enabled", true)) { enabled ->
                prefs.edit().putBoolean("enabled", enabled).apply()
                CurrentLyricsSourceStatus.refreshSilently(id); refreshPage()
            }, fullMargin(activity, 8))
            if (supportsLyricKtControls()) {
                body.addView(binaryChoice(activity, "日语汉字假名注音", policy.kanjiKanaBelowMain(activity)) { enabled ->
                    policy.updateKanjiKanaBelowMain(activity, enabled)
                }, fullMargin(activity, 8))
            }
            body.addView(binaryChoice(activity, "韩语注音", prefs.getBoolean("korean_enabled", true)) { enabled ->
                prefs.edit().putBoolean("korean_enabled", enabled).apply()
                CurrentLyricsSourceStatus.refreshSilently(id); refreshPage()
            }, fullMargin(activity, 10))
            body.addView(binaryChoice(activity, "当前歌曲粤语注音", prefs.getBoolean("cantonese_$id", false), id > 0L) { enabled ->
                prefs.edit().putBoolean("cantonese_$id", enabled).apply()
                CurrentLyricsSourceStatus.refreshSilently(id); refreshPage()
            }, fullMargin(activity, 10))
        }
        redraw()
        dialog.show()
    }

    private fun showMediaTitleTranslationSettings(activity: Activity, onChanged: () -> Unit) {
        val body = card(activity)
        val colors = SettingsUiTheme.colors(activity)
        val dialog = bubbleDialog(activity, body, compact = true)
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        val hook = com.tcrrry.lyrics.engine.metadata.MediaTitleTranslationHook
        lateinit var redraw: () -> Unit
        redraw = {
            body.removeAllViews()
            body.addView(title(activity, "曲目与歌手双地区名称", 20f))
            body.addView(
                label(
                    activity,
                    "${hook.profile()}\n主名称跟随 AM++。固定中国大陆时补充原地区名称，其他模式补充中国大陆名称。重复名称只显示一次。",
                    12.5f,
                    colors.secondary,
                ),
                fullMargin(activity, 8),
            )
            val enabled = policy.mediaTitleTranslationEnabled(activity)
            body.addView(binaryChoice(activity, "启用双地区名称", enabled) { on ->
                policy.updateMediaTitleTranslationEnabled(activity, on)
                hook.refreshPreferences(activity)
                onChanged()
                redraw()
            }, fullMargin(activity, 12))
            body.addView(binaryChoice(activity, "额外显示中文翻译", policy.extraChineseName(activity), enabled) { on ->
                policy.updateExtraChineseName(activity, on)
                hook.refreshPreferences(activity)
                redraw()
            }, fullMargin(activity, 8))
            body.addView(label(activity,
                "开启后，即使已有两个地区名称，也会尝试从音乐平台或离线扩展补充中文。没有不同的中文译名时不追加。",
                12f, colors.secondary), fullMargin(activity, 8))
            body.addView(action(activity, "清空名称缓存（" + hook.regionalCacheSize() + " 条）") {
                hook.clearRegionalCache()
                hook.clearCache()
                toast(activity, "已清空名称缓存")
                redraw()
            }, fullMargin(activity, 10))
            body.addView(action(activity, "关闭") { dialog.dismiss() }, fullMargin(activity, 10))
        }
        redraw()
        dialog.show()
    }

    private fun showAdvancedRadioSettings(activity: Activity, onChanged: () -> Unit) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        val dialog = bubbleDialog(activity, body, compact = true)
        lateinit var redraw: () -> Unit
        redraw = {
            body.removeAllViews()
            val supported = coordinator.isAdvancedRadioSupported()
            val enabled = supported && coordinator.advancedRadioEnabled(activity)
            body.addView(title(activity, "高级电台", 20f))
            body.addView(
                label(
                    activity,
                    "自定义歌手电台、AM 相似歌手/歌曲无限延伸，以及播放页三点菜单中的「高级电台」。",
                    12.5f,
                    colors.secondary,
                ),
                fullMargin(activity, 8),
            )
            body.addView(
                binaryChoice(activity, "启用高级电台", enabled, supported) { on ->
                    val (ok, msg) = coordinator.setAdvancedRadioEnabled(activity, on)
                    if (!ok) toast(activity, msg)
                    onChanged()
                    redraw()
                },
                fullMargin(activity, 12),
            )
            body.addView(
                action(activity, "打开高级电台面板", emphasized = true) {
                    if (!supported) {
                        toast(activity, "仅适配 Apple Music 7.1.0（1635）")
                        return@action
                    }
                    dialog.dismiss()
                    coordinator.openAdvancedRadioPanel(activity)
                    onChanged()
                }.apply {
                    isEnabled = supported
                    alpha = if (supported) 1f else 0.45f
                },
                fullMargin(activity, 10),
            )
            body.addView(
                label(
                    activity,
                    if (supported) {
                        "若此前安装过独立的「Tcrrry 歌手电台」插件，请在 AM++ 中停用旧独立版以免重复挂载（原有电台与本机听歌记录会自动迁移）。"
                    } else {
                        "当前宿主版本暂不支持高级电台（仅适配 Apple Music 7.1.0 / 1635）。"
                    },
                    12f,
                    colors.secondary,
                ),
                fullMargin(activity, 10),
            )
            body.addView(action(activity, "关闭") { dialog.dismiss() }, fullMargin(activity, 10))
        }
        redraw()
        dialog.show()
    }

    private fun showOutputDeviceIcons(activity: Activity) {
        val routing = dev.kifranei.ampp.media.SystemAudioOutput(activity,
            activity.getSystemService(android.media.AudioManager::class.java)) {}
        val state = try { routing.current() } finally { routing.close() }
        val preferences = dev.kifranei.ampp.media.OutputDevicePreferences
        val body = card(activity)
        val colors = SettingsUiTheme.colors(activity)
        body.addView(title(activity, "听歌设备图标", 20f))
        body.addView(label(activity, state.name ?: "当前使用设备扬声器", 14f, colors.text), fullMargin(activity, 10))
        body.addView(label(activity, "用于播放页的 iOS 媒体控制按钮。选择后记住当前设备，下次连接自动使用。系统无法提供型号的有线耳机可手动选择。", 13f, colors.secondary), fullMargin(activity, 8))
        val dialog = bubbleDialog(activity, body)
        val key = state.deviceKey
        if (key != null) {
            val selected = preferences.selected(activity, key)
            body.addView(action(activity, if (selected == null) "✓ 自动识别" else "自动识别") {
                preferences.save(activity, key, null)
                dialog.dismiss()
            }, fullMargin(activity, 12))
            val factory = dev.kifranei.ampp.media.IosDeviceOutputDrawable.Factory(
                com.tcrrry.lyrics.plugin.PluginLifetime.context, activity.resources)
            val icons = listOf(dev.kifranei.ampp.media.OutputDeviceIcon.EARCLIP,
                dev.kifranei.ampp.media.OutputDeviceIcon.IN_EAR,
                dev.kifranei.ampp.media.OutputDeviceIcon.EARBUDS,
                dev.kifranei.ampp.media.OutputDeviceIcon.OVER_EAR,
                dev.kifranei.ampp.media.OutputDeviceIcon.EARHOOK,
                dev.kifranei.ampp.media.OutputDeviceIcon.WIRED,
                dev.kifranei.ampp.media.OutputDeviceIcon.SPEAKER)
            icons.forEach { icon ->
                val drawable = factory.create().apply { kind = icon; setTint(colors.text) }
                val row = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(android.widget.ImageView(activity).apply { setImageDrawable(drawable) },
                        LinearLayout.LayoutParams(dp(activity, 28), dp(activity, 28)))
                    addView(action(activity, (if (selected == icon) "✓ " else "") + preferences.label(icon)) {
                        preferences.save(activity, key, icon)
                        dialog.dismiss()
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                body.addView(row, fullMargin(activity, 6))
            }
        } else {
            body.addView(label(activity, "连接耳机或音箱后，可为该设备选择图标。", 14f, colors.secondary), fullMargin(activity, 14))
        }
        dialog.show()
    }

    private fun showMoreSettings(activity: Activity, id: Long) {
        val body = card(activity).apply { addView(title(activity, "更多工具", 20f)) }
        body.addView(action(activity, "检查更新") {
            com.tcrrry.lyrics.plugin.ReleaseUpdates.check(activity)
        }, fullMargin(activity, 14))
        body.addView(binaryChoice(activity, "新版本自动提醒", com.tcrrry.lyrics.plugin.ReleaseUpdates.automatic(activity)) { enabled ->
            com.tcrrry.lyrics.plugin.ReleaseUpdates.automatic(activity, enabled)
        }, fullMargin(activity, 14))
        body.addView(binaryChoice(activity, "优化单曲循环覆盖问题", com.tcrrry.lyrics.plugin.PlaybackModeOptimization.enabled(activity)) { enabled ->
            com.tcrrry.lyrics.plugin.PlaybackModeOptimization.setEnabled(activity, enabled)
        }, fullMargin(activity, 14))

        body.addView(binaryChoice(
            activity,
            "强化睡眠定时",
            com.tcrrry.lyrics.plugin.MoreToolsCoordinator.sleepTimerEnabled(activity),
            enabled = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.isSleepTimerSupported(),
        ) { enabled ->
            com.tcrrry.lyrics.plugin.MoreToolsCoordinator.setSleepTimerEnabled(activity, enabled)
        }, fullMargin(activity, 14))

        body.addView(binaryChoice(
            activity,
            "自定义歌单封面修复",
            com.tcrrry.lyrics.plugin.MoreToolsCoordinator.coverFixEnabled(activity),
            enabled = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.isPlaylistCoverSupported(),
        ) { enabled ->
            com.tcrrry.lyrics.plugin.MoreToolsCoordinator.setCoverFixEnabled(activity, enabled)
        }, fullMargin(activity, 14))

        val radioRow = menuRow(activity, "高级电台", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.advancedRadioMenuSummary(activity)) {}
        var radioSummaryView: TextView? = null
        run {
            val leftCol = (radioRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            radioSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        radioRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showAdvancedRadioSettings(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.advancedRadioMenuSummary(activity)
                    radioSummaryView?.text = summary
                    radioRow.contentDescription = "高级电台，$summary"
                }
            }
        }
        body.addView(radioRow, fullMargin(activity, 14))

        val dualPolicy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        fun dualRegionSummary(): String =
            if (dualPolicy.mediaTitleTranslationEnabled(activity)) "已开启 · 自动跟随 AM++" else "已关闭"
        val dualRegionRow = menuRow(activity, "曲目与歌手双地区名称", dualRegionSummary()) {}
        var dualRegionSummaryView: TextView? = null
        run {
            val leftCol = (dualRegionRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            dualRegionSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        dualRegionRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showMediaTitleTranslationSettings(activity) {
                    val summary = dualRegionSummary()
                    dualRegionSummaryView?.text = summary
                    dualRegionRow.contentDescription = "曲目与歌手双地区名称，$summary"
                }
            }
        }
        body.addView(dualRegionRow, fullMargin(activity, 14))

        val listenRow = menuRow(activity, "一起听", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.listenTogetherMenuSummary()) {}
        var listenSummaryView: TextView? = null
        run {
            val leftCol = (listenRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            listenSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        listenRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showListenTogetherDialog(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.listenTogetherMenuSummary()
                    listenSummaryView?.text = summary
                    listenRow.contentDescription = "一起听，$summary"
                }
            }
        }
        body.addView(listenRow, fullMargin(activity, 14))
        body.addView(menuRow(activity, "听歌设备图标", "自动识别耳夹、入耳、耳塞和大耳，也可按设备指定") {
            showOutputDeviceIcons(activity)
        }, fullMargin(activity, 14))


        val kifRow = menuRow(activity, "Kifranei 媒体插件（移植）", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.kifraneiMenuSummary(activity)) {}
        var kifSummaryView: TextView? = null
        run {
            val leftCol = (kifRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            kifSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        kifRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showKifraneiSettings(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.kifraneiMenuSummary(activity)
                    kifSummaryView?.text = summary
                    kifRow.contentDescription = "Kifranei 媒体插件（移植），$summary"
                }
            }
        }
        body.addView(kifRow, fullMargin(activity, 14))

        val autoRow = menuRow(activity, "智能混音（自动过渡）", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.autoTransitionMenuSummary(activity)) {}
        var autoSummaryView: TextView? = null
        run {
            val leftCol = (autoRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            autoSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        autoRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showAutoTransitionSettings(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.autoTransitionMenuSummary(activity)
                    autoSummaryView?.text = summary
                    autoRow.contentDescription = "智能混音（自动过渡），$summary"
                }
            }
        }
        body.addView(autoRow, fullMargin(activity, 14))

        val speedRow = menuRow(activity, "长按倍速播放", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.playbackSpeedMenuSummary(activity)) {}
        var speedSummaryView: TextView? = null
        run {
            val leftCol = (speedRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            speedSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        speedRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showPlaybackSpeedSettings(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.playbackSpeedMenuSummary(activity)
                    speedSummaryView?.text = summary
                    speedRow.contentDescription = "长按倍速播放，$summary"
                }
            }
        }
        body.addView(speedRow, fullMargin(activity, 14))

        val audioEnhancerRow = menuRow(
            activity,
            "XExcent 音质增强插件（移植）",
            com.tcrrry.audioenhancer.UsbExclusiveCoordinator.hubMenuSummary(activity),
        ) {}
        var audioEnhancerSummaryView: TextView? = null
        run {
            val leftCol = (audioEnhancerRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            audioEnhancerSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        audioEnhancerRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showAudioEnhancerHubSettings(activity) {
                    val summary = com.tcrrry.audioenhancer.UsbExclusiveCoordinator.hubMenuSummary(activity)
                    audioEnhancerSummaryView?.text = summary
                    audioEnhancerRow.contentDescription = "XExcent 音质增强插件（移植），$summary"
                }
            }
        }
        body.addView(audioEnhancerRow, fullMargin(activity, 14))

        val exportRow = menuRow(activity, "导出播放列表", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.exportMenuSummary(activity)) {}
        var exportSummaryView: TextView? = null
        run {
            val leftCol = (exportRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            exportSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        exportRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showPlaylistExportSettings(activity) {
                    exportSummaryView?.text = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.exportMenuSummary(activity)
                }
            }
        }
        body.addView(exportRow, fullMargin(activity, 14))

        val logRow = menuRow(activity, "诊断日志", com.tcrrry.lyrics.plugin.MoreToolsCoordinator.diagnosticLogMenuSummary(activity)) {}
        var logSummaryView: TextView? = null
        run {
            val leftCol = (logRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            logSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        logRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showDiagnosticLogDialog(activity) {
                    val summary = com.tcrrry.lyrics.plugin.MoreToolsCoordinator.diagnosticLogMenuSummary(activity)
                    logSummaryView?.text = summary
                    logRow.contentDescription = "诊断日志，$summary"
                }
            }
        }
        body.addView(logRow, fullMargin(activity, 14))

        fun cacheSummary(): String = when (val mb = com.tcrrry.lyrics.engine.hook.LyricsCacheStorage.limitMb(activity)) {
            0 -> "不保存磁盘缓存 · 管理详情与清理"
            1024 -> "上限 1 GB · 管理详情与清理"
            else -> "上限 ${mb} MB · 管理详情与清理"
        }
        val cacheRow = menuRow(activity, "歌词缓存", cacheSummary()) {}
        var cacheSummaryView: TextView? = null
        run {
            val leftCol = (cacheRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
            cacheSummaryView = leftCol?.getChildAt(1) as? TextView
        }
        cacheRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showCacheSettings(activity) {
                    val summary = cacheSummary()
                    cacheSummaryView?.text = summary
                    cacheRow.contentDescription = "歌词缓存，$summary"
                }
            }
        }
        body.addView(cacheRow, fullMargin(activity, 14))
        body.addView(action(activity, "清理补充译文缓存") {
            val folder = java.io.File(activity.pluginCacheDir, "translations")
            folder.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            toast(activity, "补充译文缓存已清理")
            CurrentLyricsSourceStatus.refresh(id)
        }, fullMargin(activity, 14))
        body.addView(action(activity, "设置 Apple Music 链接打开方式") {
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS else Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            runCatching { activity.startActivity(Intent(action, Uri.parse("package:${activity.packageName}"))) }
                .onFailure { toast(activity, "无法打开系统链接设置") }
        }, fullMargin(activity, 8))
        bubbleDialog(activity, body).show()
    }

    internal fun showListenTogetherDialog(activity: Activity, onChanged: () -> Unit = {}) {
        val manager = com.tcrrry.lyrics.listentogether.ListenTogetherManager
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        val initial = manager.snapshot()

        fun formatClock(ms: Long): String {
            val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
            return String.format(Locale.US, "%d:%02d", totalSeconds / 60L, totalSeconds % 60L)
        }

        body.addView(title(activity, "一起听", 20f))
        body.addView(
            label(activity, "关闭面板后房间继续在后台运行", 12.5f, colors.secondary),
            fullMargin(activity, 6),
        )

        if (!initial.supported) {
            val banner = label(
                activity,
                "当前宿主版本暂不支持一起听（目前仅适配 Apple Music 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635），不影响歌词功能",
                12.5f,
                colors.primary,
            ).apply {
                setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
                background = shape(activity, colors.selected, 14, colors.primary)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = true)
            }
            body.addView(banner, fullMargin(activity, 10))
        }

        var selectedMode = manager.preferredMode()

        val lanCodeField = field(activity, "输入 6 位配对码（或粘贴邀请口令）").apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        val lanCreateBtn = action(activity, "创建局域网房间", emphasized = true) {
            manager.startLanRoom()
            onChanged()
        }
        val lanJoinBtn = action(activity, "加入房间") {
            val rawInput = lanCodeField.text.toString()
            val parsedInvite = manager.parseInvite(rawInput)
            if (parsedInvite != null) {
                lanCodeField.setText(parsedInvite.code)
            }
            manager.joinLanByCode(rawInput)
            onChanged()
        }
        val lanPasteBtn = action(activity, "粘贴口令直连") {
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            val clipText = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            val parsedInvite = manager.parseInvite(clipText)
            val parsedRelay = if (parsedInvite == null && clipText.contains("tcrrry-relay://", ignoreCase = true)) {
                manager.parseRelayInvite(clipText)
            } else null
            when {
                parsedInvite != null -> {
                    lanCodeField.setText(parsedInvite.code)
                    manager.joinWithInvite(clipText)
                    onChanged()
                }
                parsedRelay != null -> {
                    manager.joinRelayRoom(clipText)
                    onChanged()
                }
                clipText.matches(Regex("[0-9]{6}")) -> {
                    lanCodeField.setText(clipText)
                    manager.joinLanByCode(clipText)
                    onChanged()
                }
                else -> toast(activity, "剪贴板未发现有效的邀请口令或 6 位配对码")
            }
        }
        val lanPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                label(activity, "同一 Wi-Fi / 热点免服务器直连，开启 VPN 也可使用", 12f, colors.secondary),
                fullMargin(activity, 10),
            )
            addView(lanCodeField, fullMargin(activity, 8))
            addView(pairedActions(activity, lanCreateBtn, lanJoinBtn), fullMargin(activity, 10))
            addView(lanPasteBtn, fullMargin(activity, 8))
        }

        val relayCodeField = field(activity, "输入 6 位房间码（或粘贴中继口令）").apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        val relayCreateBtn = action(activity, "创建房间", emphasized = true) {
            manager.startRelayRoom()
            onChanged()
        }
        val relayJoinBtn = action(activity, "加入房间") {
            val rawInput = relayCodeField.text.toString()
            manager.parseRelayInvite(rawInput)?.let { parsed ->
                relayCodeField.setText(if (parsed.brokerIndex > 0) "${parsed.brokerIndex + 1}-${parsed.code}" else parsed.code)
            }
            manager.joinRelayRoom(rawInput)
            onChanged()
        }
        val relayPasteBtn = action(activity, "粘贴口令直连") {
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            val clipText = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            val parsedRelay = manager.parseRelayInvite(clipText)
            val parsedInvite = if (parsedRelay == null) manager.parseInvite(clipText) else null
            when {
                parsedRelay != null -> {
                    relayCodeField.setText(if (parsedRelay.brokerIndex > 0) "${parsedRelay.brokerIndex + 1}-${parsedRelay.code}" else parsedRelay.code)
                    manager.joinRelayRoom(clipText)
                    onChanged()
                }
                parsedInvite != null -> {
                    manager.joinWithInvite(clipText)
                    onChanged()
                }
                else -> toast(activity, "剪贴板未发现有效的中继口令或 6 位房间码")
            }
        }
        val relayPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                label(activity, "免注册免自建，内置多节点公共免费加密中继（端到端加密），4G/5G 跨网 6 位码秒连。", 12f, colors.secondary),
                fullMargin(activity, 10),
            )
            addView(relayCodeField, fullMargin(activity, 8))
            addView(pairedActions(activity, relayCreateBtn, relayJoinBtn), fullMargin(activity, 10))
            addView(relayPasteBtn, fullMargin(activity, 8))
        }

        val addressField = field(activity, "服务器地址（wss://域名/路径）", initial.savedEndpoint).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        }
        val serverCodeField = field(activity, "输入 6 位配对码（创建房间可留空）").apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
        }
        val serverCreateBtn = action(activity, "创建房间", emphasized = true) {
            manager.joinServer(addressField.text.toString(), "", host = true)
            onChanged()
        }
        val serverJoinBtn = action(activity, "加入房间") {
            val rawInput = serverCodeField.text.toString()
            val parsedInvite = manager.parseInvite(rawInput)
            if (parsedInvite != null) {
                if (manager.shouldRememberCustomEndpoint(parsedInvite.endpoint)) {
                    addressField.setText(parsedInvite.endpoint.toString())
                }
                serverCodeField.setText(parsedInvite.code)
            }
            manager.joinServer(addressField.text.toString(), rawInput, host = false)
            onChanged()
        }
        val serverPasteBtn = action(activity, "粘贴口令直连") {
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            val clipText = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            val parsedInvite = manager.parseInvite(clipText)
            val parsedRelay = if (parsedInvite == null && clipText.contains("tcrrry-relay://", ignoreCase = true)) {
                manager.parseRelayInvite(clipText)
            } else null
            when {
                parsedInvite != null -> {
                    if (manager.shouldRememberCustomEndpoint(parsedInvite.endpoint)) {
                        addressField.setText(parsedInvite.endpoint.toString())
                    }
                    serverCodeField.setText(parsedInvite.code)
                    manager.joinWithInvite(clipText)
                    onChanged()
                }
                parsedRelay != null -> {
                    manager.joinRelayRoom(clipText)
                    onChanged()
                }
                clipText.matches(Regex("[0-9]{6}")) -> {
                    serverCodeField.setText(clipText)
                    manager.joinServer(addressField.text.toString(), clipText, host = false)
                    onChanged()
                }
                else -> toast(activity, "剪贴板未发现有效的邀请口令（tcrrry-listen://...#6位码）或 6 位配对码")
            }
        }
        val serverPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(addressField, fullMargin(activity, 12))
            addView(serverCodeField, fullMargin(activity, 8))
            addView(pairedActions(activity, serverCreateBtn, serverJoinBtn), fullMargin(activity, 10))
            addView(serverPasteBtn, fullMargin(activity, 8))
        }

        val directCreateBtn = action(activity, "发起 IPv6 直连", emphasized = true) {
            manager.startDirectRoom()
            onChanged()
        }
        val directCodeField = field(activity, "输入或粘贴对方的口令").apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false)
            maxLines = 3
            filters = arrayOf(android.text.InputFilter.LengthFilter(
                com.tcrrry.lyrics.listentogether.DirectRoomCode.MAX_INPUT_LENGTH,
            ))
        }
        val directSubmitBtn = action(activity, "提交口令") {
            manager.acceptDirectCode(directCodeField.text.toString().trim())
            onChanged()
        }
        val directOutputTitle = title(activity, "邀请口令", 14f)
        val directOutput = label(activity, "", 12f, colors.text).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
        }
        val directOutputScroll = android.widget.ScrollView(activity).apply {
            background = shape(activity, colors.raised, 14, colors.outline)
            addView(directOutput)
        }
        val directOutputSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(directOutputTitle, fullMargin(activity, 4))
            addView(directOutputScroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 96),
            ).apply { topMargin = dp(activity, 6) })
        }
        val directCopyBtn = action(activity, "复制口令", emphasized = true) {
            val snap = manager.snapshot()
            if (snap.directCode.isNotEmpty()) {
                val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
                val title = if (snap.directReply) "P2P 应答口令" else "P2P 邀请口令"
                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(title, snap.directCode))
                toast(activity, "已复制，发给对方后请让对方输入并提交")
            }
        }
        val directCancelBtn = action(activity, "取消配对") {
            manager.leave(notify = false, status = "未加入房间")
            onChanged()
        }
        val directPairActions = pairedActions(activity, directCopyBtn, directCancelBtn)
        val directPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                label(
                    activity,
                    "仅支持双端均具备公网 IPv6 时无服务器直连（端到端加密）。房主发邀请，成员提交并回传应答，房主再提交应答。\n注：纯 IPv4 宽带/5G 或开启屏蔽 IPv6 的代理时无法打通，请改用「免费中继」或「局域网」。",
                    12f,
                    colors.secondary,
                ),
                fullMargin(activity, 10),
            )
            addView(directCodeField, fullMargin(activity, 8))
            addView(pairedActions(activity, directCreateBtn, directSubmitBtn), fullMargin(activity, 10))
            addView(directOutputSection, fullMargin(activity, 8))
            addView(directPairActions, fullMargin(activity, 8))
        }
        val modeIds = listOf("relay", "lan", "p2p", "server")
        fun showSelectedPanel() {
            relayPanel.visibility = if (selectedMode == "relay") View.VISIBLE else View.GONE
            lanPanel.visibility = if (selectedMode == "lan") View.VISIBLE else View.GONE
            directPanel.visibility = if (selectedMode == "p2p") View.VISIBLE else View.GONE
            serverPanel.visibility = if (selectedMode == "server") View.VISIBLE else View.GONE
        }
        val modeSwitch = SettingsSegmentedControl(
            activity,
            "连接模式",
            listOf("免费中继", "局域网", "IPv6直连", "服务器"),
            selected = modeIds.indexOf(selectedMode).coerceAtLeast(0),
        ) { idx ->
            selectedMode = modeIds[idx]
            manager.setPreferredMode(selectedMode)
            showSelectedPanel()
        }.apply {
            inlineGlass = true
        }
        showSelectedPanel()
        val connectionButtons = listOf(
            relayCreateBtn, relayJoinBtn, relayPasteBtn,
            lanCreateBtn, lanJoinBtn, lanPasteBtn,
            directCreateBtn, directSubmitBtn,
            serverCreateBtn, serverJoinBtn, serverPasteBtn,
        )

        val idleSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(modeSwitch, fullMargin(activity, 12))
            addView(relayPanel)
            addView(lanPanel)
            addView(directPanel)
            addView(serverPanel)
        }
        body.addView(idleSection)

        val roomCodeView = title(activity, "", 18f).apply {
            setTextColor(colors.primary)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val snap = manager.snapshot()
                val code = snap.code ?: return@setOnClickListener
                val copyValue = if (snap.relayRoom && snap.relayBrokerIndex > 0) {
                    "${snap.relayBrokerIndex + 1}-$code"
                } else {
                    code
                }
                val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
                if (clipboard != null) {
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("一起听房间码", copyValue))
                    toast(activity, "已复制房间码：$copyValue")
                }
            }
        }
        val lanEndpointView = label(activity, "", 12f, colors.secondary).apply {
            setLineSpacing(0f, 1.2f)
            visibility = View.GONE
        }
        val statusDetailView = label(activity, "", 13f, colors.text).apply {
            setLineSpacing(0f, 1.25f)
        }
        val noticeView = label(activity, "", 12.5f, colors.primary).apply {
            visibility = View.GONE
        }
        val statusCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            background = shape(activity, colors.raised, 16, colors.outline)
            SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
            addView(roomCodeView)
            addView(lanEndpointView, fullMargin(activity, 4))
            addView(statusDetailView, fullMargin(activity, 4))
            addView(noticeView, fullMargin(activity, 4))
        }
        body.addView(statusCard, fullMargin(activity, 12))
        val syncToggleSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(syncToggleSlot, fullMargin(activity, 10))

        val nicknameHintView = label(
            activity,
            if (initial.detectedAccountName.isNotEmpty()) {
                "已识别 Apple Music 账号名：${initial.detectedAccountName}（可自定义覆盖）"
            } else {
                "用于房间聊天显示，留空则使用默认身份名称"
            },
            12f,
            colors.secondary,
        )
        val nicknameField = field(
            activity,
            if (initial.detectedAccountName.isNotEmpty()) {
                "默认：${initial.detectedAccountName}"
            } else {
                "输入自定义昵称（默认：${initial.effectiveNickname}）"
            },
            initial.customNickname,
        ).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val nicknameSaveBtn = action(activity, "保存") {
            val raw = nicknameField.text.toString()
            manager.setCustomNickname(raw)
            val savedCustom = manager.customNickname()
            nicknameField.setText(savedCustom)
            val resolved = manager.effectiveNickname()
            toast(activity, if (savedCustom.isNotEmpty()) "聊天昵称已设为：$resolved" else "已恢复默认昵称：$resolved")
            onChanged()
        }.apply {
            minimumHeight = dp(activity, 42)
            setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8))
        }
        val nicknameRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(nicknameField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            })
            addView(nicknameSaveBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val nicknameSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title(activity, "我的昵称", 15f), fullMargin(activity, 12))
            addView(nicknameHintView, fullMargin(activity, 3))
            addView(nicknameRow, fullMargin(activity, 8))
        }
        body.addView(nicknameSection)

        val copyBtn = action(activity, "复制邀请口令") {
            val shareText = manager.buildInviteShareText() ?: return@action
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            if (clipboard != null) {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("一起听邀请口令", shareText))
                toast(activity, "已复制邀请口令，发给朋友点「粘贴口令直连」即可")
            }
        }
        val exitBtn = action(activity, "退出房间") {
            manager.leave(notify = true, status = "已退出房间")
            onChanged()
        }
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val copyExitRow = pairedActions(activity, copyBtn, exitBtn)
        val openChatBtn = action(activity, "房间聊天", emphasized = initial.unreadChatCount > 0) {
            showListenTogetherChatDialog(activity)
        }
        val retryBtn = action(activity, "重新加载当前歌曲") {
            manager.retryCurrentTrack()
        }
        val permissionSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val autoAddToggleSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val menuModeSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val restoreHostBtn = action(activity, "恢复使用房主播放器", emphasized = true) {
            manager.sendControl("local")
        }

        val playBtn = action(activity, "播放") { manager.sendControl("play") }
        val pauseBtn = action(activity, "暂停") { manager.sendControl("pause") }
        val backBtn = action(activity, "后退 15 秒") { manager.sendControl("skip", delta = -15_000) }
        val advanceBtn = action(activity, "前进 15 秒") { manager.sendControl("skip", delta = 15_000) }

        var draggingProgress = false
        val progressTimeView = label(activity, "0:00 / 0:00", 12.5f, colors.primary).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val progressSlider = settingsSlider(activity).apply {
            contentDescription = "房间播放进度"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar?) { draggingProgress = true }
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && seekBar != null) {
                        progressTimeView.text = "${formatClock(progress.toLong())} / ${formatClock(seekBar.max.toLong())}"
                    }
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    draggingProgress = false
                    if (seekBar != null) manager.sendSeek(seekBar.progress.toLong())
                }
            })
        }
        val progressSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(title(activity, "播放进度", 14f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(progressTimeView)
            }, fullMargin(activity, 12))
            addView(progressSlider, fullMargin(activity, 6))
        }

        val songField = field(activity, "粘贴 Apple Music 单曲链接或曲库 ID").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
        }
        val switchSongBtn = action(activity, "换到这首歌") {
            val songId = manager.readCatalogId(songField.text.toString())
            if (songId == null) {
                toast(activity, "请粘贴 Apple Music 单曲链接或填写曲库 ID")
            } else {
                manager.sendControl("song", song = songId)
                songField.setText("")
            }
        }
        val controlsSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title(activity, "房间播放控制", 15f), fullMargin(activity, 14))
            addView(pairedActions(activity, playBtn, pauseBtn), fullMargin(activity, 8))
            addView(pairedActions(activity, backBtn, advanceBtn), fullMargin(activity, 8))
            addView(progressSection)
            addView(songField, fullMargin(activity, 12))
            addView(switchSongBtn, fullMargin(activity, 8))
        }

        val sendQueueField = field(activity, "粘贴 Apple Music 单曲 / 专辑 / 歌单链接或 ID").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        val sendNextBtn = action(activity, "下一首插播", emphasized = true) {
            val raw = sendQueueField.text.toString().trim()
            if (raw.isEmpty()) {
                toast(activity, "请粘贴 Apple Music 单曲、专辑或歌单链接")
            } else {
                coordinator.sendListenTogetherLink(raw, "next")
                sendQueueField.setText("")
            }
        }
        val sendTailBtn = action(activity, "加到队尾") {
            val raw = sendQueueField.text.toString().trim()
            if (raw.isEmpty()) {
                toast(activity, "请粘贴 Apple Music 单曲、专辑或歌单链接")
            } else {
                coordinator.sendListenTogetherLink(raw, "tail")
                sendQueueField.setText("")
            }
        }
        val pickPlaylistBtn = action(activity, "从资料库歌单选择发送") {
            showListenTogetherPlaylistPicker(activity)
        }
        val sendQueueHintView = label(
            activity,
            "在歌曲、专辑或播放列表点击「···」也可发送；同步跟听时将同时加入本机与房间其他成员待播，「下一首插播」紧跟当前曲播放",
            12f,
            colors.secondary,
        )
        val sendQueueSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title(activity, "发送歌曲 / 专辑 / 歌单到一起听待播", 15f), fullMargin(activity, 14))
            addView(sendQueueHintView, fullMargin(activity, 4))
            addView(sendQueueField, fullMargin(activity, 10))
            addView(pairedActions(activity, sendNextBtn, sendTailBtn), fullMargin(activity, 8))
            addView(pickPlaylistBtn, fullMargin(activity, 8))
        }

        val receivedQueueList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val receivedQueueSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title(activity, "收到的待播推送", 15f), fullMargin(activity, 14))
            addView(receivedQueueList, fullMargin(activity, 6))
        }

        val roomSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(copyExitRow, fullMargin(activity, 12))
            addView(openChatBtn, fullMargin(activity, 8))
            addView(retryBtn, fullMargin(activity, 8))
            addView(permissionSlot, fullMargin(activity, 10))
            addView(autoAddToggleSlot, fullMargin(activity, 8))
            addView(menuModeSlot, fullMargin(activity, 10))
            addView(restoreHostBtn, fullMargin(activity, 10))
            addView(controlsSection)
            addView(sendQueueSection)
            addView(receivedQueueSection)
        }
        body.addView(roomSection)

        var renderedPermState: Pair<Boolean, Boolean>? = null
        var renderedSyncState: Boolean? = null
        var renderedAutoAddState: Boolean? = null
        var renderedMenuMode: String? = null
        var renderedReceivedKey: String? = null
        fun applySnapshot() {
            val snap = manager.snapshot()
            val showRoomCode = snap.inRoom && snap.code != null && !snap.directRoom
            copyBtn.visibility = if (snap.directRoom) View.GONE else View.VISIBLE
            roomCodeView.visibility = if (showRoomCode) View.VISIBLE else View.GONE
            if (showRoomCode) roomCodeView.text = "房间码 · ${snap.code}"
            val showLan = snap.inRoom && snap.lanHost && snap.lanShareEndpoint.isNotEmpty()
            val showRelay = snap.inRoom && snap.relayRoom
            lanEndpointView.visibility = if (showLan || showRelay) View.VISIBLE else View.GONE
            if (showRelay) {
                lanEndpointView.text = buildString {
                    val nodeLabel = snap.relayNodeName.ifBlank { "正在连接节点" }
                    append("免费加密中继 · ").append(nodeLabel).append("（端到端加密）")
                    if (snap.isHost && snap.relayBrokerIndex > 0 && snap.code != null) {
                        append("\n已自动切换至备用节点 ").append(snap.relayBrokerIndex + 1)
                            .append("，请点「复制邀请口令」或让对方输入 ")
                            .append(snap.relayBrokerIndex + 1).append('-').append(snap.code)
                    }
                }
            } else if (showLan) {
                lanEndpointView.text = buildString {
                    append("局域网地址：").append(snap.lanShareEndpoint)
                    if (snap.lanAlternateEndpoints.isNotEmpty()) {
                        append("\n备用地址：").append(snap.lanAlternateEndpoints.joinToString(" · "))
                    }
                    if (snap.lanShareEndpoint.startsWith("ws://172.")) {
                        append("\n提示：若当前处于 WSA 模拟器 NAT 网段，建议由手机创建房间并从电脑输入 6 位码加入（或在 WSA 开启高级网络）")
                    }
                }
            }
            statusDetailView.text = buildString {
                append(snap.networkStatus)
                if (snap.playerStatus.isNotBlank()) append('\n').append(snap.playerStatus)
            }
            noticeView.visibility = if (snap.notice.isNotBlank()) View.VISIBLE else View.GONE
            if (snap.notice.isNotBlank()) noticeView.text = snap.notice

            val showStatusCard = snap.inRoom || snap.notice.isNotBlank() || snap.networkStatus != "未加入房间"
            statusCard.visibility = if (showStatusCard) View.VISIBLE else View.GONE
            val activeCard = snap.inRoom && snap.connected
            SettingsGlassMaterial.mark(statusCard, SettingsGlassKind.Card, accent = activeCard)

            idleSection.visibility = if (snap.inRoom) View.GONE else View.VISIBLE
            if (!snap.inRoom) showSelectedPanel()
            directPairActions.visibility = if (snap.directPairing) View.VISIBLE else View.GONE
            val hasDirectCode = snap.directCode.isNotBlank()
            directOutputSection.visibility = if (hasDirectCode) View.VISIBLE else View.GONE
            if (directOutput.text.toString() != snap.directCode) {
                directOutput.text = snap.directCode
                directOutputScroll.scrollTo(0, 0)
            }
            directOutputTitle.text = if (snap.directReply) "应答口令" else "邀请口令"
            directCopyBtn.isEnabled = hasDirectCode
            directCopyBtn.text = if (snap.directReply) "复制应答口令" else "复制邀请口令"
            directCodeField.isEnabled = snap.supported
            connectionButtons.forEach { button ->
                button.isEnabled = snap.supported
                button.alpha = if (snap.supported) 1f else .45f
            }

            if (renderedSyncState != snap.syncPlaybackEnabled || syncToggleSlot.childCount == 0) {
                renderedSyncState = snap.syncPlaybackEnabled
                syncToggleSlot.removeAllViews()
                syncToggleSlot.addView(
                    binaryChoice(activity, "同步跟听（关闭后仅互相传歌）", snap.syncPlaybackEnabled) {
                        manager.setSyncPlaybackEnabled(it)
                    },
                )
            }

            roomSection.visibility = if (snap.inRoom) View.VISIBLE else View.GONE
            if (snap.inRoom) {
                val showCopy = manager.buildInviteLink() != null
                copyBtn.visibility = if (showCopy) View.VISIBLE else View.GONE
                (exitBtn.layoutParams as? LinearLayout.LayoutParams)?.marginStart = if (showCopy) dp(activity, 5) else 0
                exitBtn.text = if (snap.isHost) "结束房间" else "退出房间"
                openChatBtn.text = when {
                    snap.unreadChatCount > 0 -> "房间聊天 · ${snap.unreadChatCount} 条新消息"
                    snap.chatMessagesCount > 0 -> "房间聊天（${snap.chatMessagesCount}）"
                    else -> "房间聊天"
                }

                retryBtn.visibility = if (snap.syncPlaybackEnabled && snap.loadStalled) View.VISIBLE else View.GONE

                val showPermission = snap.isHost && snap.groupRoom
                permissionSlot.visibility = if (showPermission) View.VISIBLE else View.GONE
                if (showPermission) {
                    val key = snap.membersCanControl to snap.connected
                    if (renderedPermState != key || permissionSlot.childCount == 0) {
                        renderedPermState = key
                        permissionSlot.removeAllViews()
                        permissionSlot.addView(
                            binaryChoice(activity, "允许除房主外成员控制与传歌", snap.membersCanControl, enabled = snap.connected) {
                                manager.toggleMembersControl()
                            },
                        )
                    }
                } else {
                    renderedPermState = null
                }

                if (renderedAutoAddState != snap.autoAddIncomingQueue || autoAddToggleSlot.childCount == 0) {
                    renderedAutoAddState = snap.autoAddIncomingQueue
                    autoAddToggleSlot.removeAllViews()
                    autoAddToggleSlot.addView(
                        binaryChoice(activity, "收到歌曲自动加入待播", snap.autoAddIncomingQueue) {
                            manager.setAutoAddIncomingQueue(it)
                        },
                    )
                }
                if (renderedMenuMode != snap.menuQueueMode || menuModeSlot.childCount == 0) {
                    renderedMenuMode = snap.menuQueueMode
                    menuModeSlot.removeAllViews()
                    menuModeSlot.addView(
                        segmentedChoice(
                            activity,
                            "展开菜单默认插入位置",
                            listOf("下一首插播", "加到队尾"),
                            selected = if (snap.menuQueueMode == "tail") 1 else 0,
                            inlineGlass = true,
                        ) { idx ->
                            manager.setMenuQueueMode(if (idx == 1) "tail" else "next")
                        },
                    )
                }

                restoreHostBtn.visibility = if (snap.syncPlaybackEnabled && snap.applyingControl) View.VISIBLE else View.GONE
                restoreHostBtn.isEnabled = snap.connected
                restoreHostBtn.alpha = if (snap.connected) 1f else .45f

                controlsSection.visibility = if (snap.syncPlaybackEnabled && snap.canControl) View.VISIBLE else View.GONE
                val showProgress = snap.syncPlaybackEnabled && snap.canControl && snap.durationMs > 0L
                progressSection.visibility = if (showProgress) View.VISIBLE else View.GONE
                if (showProgress && !draggingProgress) {
                    val dur = snap.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val cur = snap.positionMs.coerceIn(0L, dur.toLong()).toInt()
                    if (progressSlider.max != dur) progressSlider.max = dur
                    progressSlider.progress = cur
                    progressTimeView.text = "${formatClock(cur.toLong())} / ${formatClock(dur.toLong())}"
                }

                sendQueueSection.visibility = if (snap.canSendQueue) View.VISIBLE else View.GONE
                sendQueueHintView.text = if (snap.syncPlaybackEnabled) {
                    "在歌曲、专辑或播放列表点击「···」也可发送；同步跟听时将同时加入本机与房间其他成员待播，「下一首插播」紧跟当前曲播放"
                } else {
                    "仅传歌模式 · 仅发给房间内其他在线成员，不改动本机待播；「下一首插播」紧跟当前曲播放"
                }

                val showReceived = snap.receivedQueues.isNotEmpty()
                receivedQueueSection.visibility = if (showReceived) View.VISIBLE else View.GONE
                if (showReceived) {
                    val rKey = snap.receivedQueues.joinToString("|") {
                        "${it.id}:${it.songs.size}:${it.mode}:${it.appliedStatus}"
                    }
                    if (renderedReceivedKey != rKey || receivedQueueList.childCount == 0) {
                        renderedReceivedKey = rKey
                        receivedQueueList.removeAllViews()
                        snap.receivedQueues.forEach { entry ->
                            val rowCard = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                                background = shape(activity, colors.raised, 12, colors.outline)
                                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                                addView(title(activity, entry.title.ifBlank { "待播歌曲" }, 14f))
                                val roleLabel = if (entry.fromRole == "host") "房主" else "成员"
                                val modeLabel = if (entry.mode == "tail") "加到队尾" else "下一首插播"
                                addView(
                                    label(
                                        activity,
                                        "$roleLabel 分享 · ${entry.songs.size} 首 · 默认$modeLabel · ${entry.appliedStatus}",
                                        12f,
                                        colors.secondary,
                                    ),
                                    fullMargin(activity, 3),
                                )
                                val nextApply = action(activity, "插播", emphasized = true) {
                                    manager.applyReceivedQueue(entry.id, true)
                                }.apply { minimumHeight = dp(activity, 38) }
                                val tailApply = action(activity, "加到队尾") {
                                    manager.applyReceivedQueue(entry.id, false)
                                }.apply { minimumHeight = dp(activity, 38) }
                                addView(pairedActions(activity, nextApply, tailApply), fullMargin(activity, 8))
                            }
                            receivedQueueList.addView(rowCard, fullMargin(activity, 8))
                        }
                    }
                } else {
                    renderedReceivedKey = null
                }
            }
        }

        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val stateListener = Runnable { applySnapshot() }
        val periodicTick = object : Runnable {
            override fun run() {
                applySnapshot()
                uiHandler.postDelayed(this, 350L)
            }
        }
        applySnapshot()
        val dialog = bubbleDialog(activity, body)
        manager.addListener(stateListener)
        uiHandler.postDelayed(periodicTick, 350L)
        dialog.setOnDismissListener {
            uiHandler.removeCallbacks(periodicTick)
            manager.removeListener(stateListener)
            onChanged()
        }
        dialog.show()
    }

    internal fun showListenTogetherQuickChatDialog(activity: Activity) {
        showListenTogetherDirectKeyboardInput(activity)
    }

    internal fun showListenTogetherDirectKeyboardInput(activity: Activity) {
        val manager = com.tcrrry.lyrics.listentogether.ListenTogetherManager
        if (!manager.isInRoom()) {
            showListenTogetherDialog(activity)
            return
        }
        ListenTogetherChatOverlay.clearOverlay()
        val colors = SettingsUiTheme.colors(activity)
        val density = activity.resources.displayMetrics.density
        fun px(v: Int): Int = (v * density + 0.5f).toInt()

        val root = android.widget.FrameLayout(activity).apply {
            setPadding(px(12), px(8), px(12), px(10))
            if (Build.VERSION.SDK_INT >= 30) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                    val nav = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                    v.setPadding(px(12), px(8), px(12), maxOf(ime, nav) + px(10))
                    insets
                }
            }
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(14), px(6), px(6), px(6))
            background = GradientDrawable().apply {
                setColor(if (colors.dark) 0xEB222228.toInt() else 0xF5F5F5F7.toInt())
                cornerRadius = px(24).toFloat()
                setStroke(maxOf(1, px(1)), if (colors.dark) 0x38FFFFFF else 0x24000000)
            }
            elevation = px(10).toFloat()
        }

        val inputField = EditText(activity).apply {
            hint = "发一条消息..."
            setTextColor(colors.text)
            setHintTextColor(colors.muted)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            isFocusable = true
            isFocusableInTouchMode = true
            showSoftInputOnFocus = true
            setPadding(px(4), px(8), px(8), px(8))
        }

        val dialog = android.app.Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        fun hideImeAndDismiss() {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(inputField.windowToken, 0)
            dialog.dismiss()
        }

        fun submitChat() {
            val raw = inputField.text.toString()
            if (manager.sendChat(raw)) {
                inputField.setText("")
                hideImeAndDismiss()
            }
        }

        inputField.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submitChat()
                true
            } else {
                false
            }
        }

        val sendBtn = TextView(activity).apply {
            text = "发送"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumHeight = px(36)
            setPadding(px(16), px(7), px(16), px(7))
            background = GradientDrawable().apply {
                setColor(0xFFFA2D48.toInt())
                cornerRadius = px(18).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { submitChat() }
        }

        bar.addView(inputField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = px(6)
        })
        bar.addView(sendBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(bar, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.14f)
            @Suppress("DEPRECATION")
            setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
            )
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }

        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val showIme = Runnable {
            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@Runnable
            inputField.requestFocus()
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(inputField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        dialog.setOnShowListener {
            manager.chatDialogVisible = true
            manager.markChatRead()
            inputField.post(showIme)
            uiHandler.postDelayed(showIme, 120L)
        }
        dialog.setOnDismissListener {
            uiHandler.removeCallbacks(showIme)
            manager.chatDialogVisible = ListenTogetherLyricsChatPane.isOpen()
        }
        dialog.show()
    }

    internal fun showListenTogetherChatDialog(activity: Activity) {
        val manager = com.tcrrry.lyrics.listentogether.ListenTogetherManager
        if (!manager.isInRoom()) {
            showListenTogetherDialog(activity)
            return
        }
        ListenTogetherChatOverlay.clearOverlay()
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, "房间聊天", 20f))
        val subtitleView = label(activity, "", 12.5f, colors.secondary)
        body.addView(subtitleView, fullMargin(activity, 4))

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listBox, fullMargin(activity, 12))

        val composerField = field(activity, "发一条消息...").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
        }
        fun submitChat() {
            val raw = composerField.text.toString()
            if (manager.sendChat(raw)) {
                composerField.setText("")
            }
        }
        composerField.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                submitChat()
                true
            } else {
                false
            }
        }

        val sendBtn = action(activity, "发送", emphasized = true) {
            submitChat()
        }.apply {
            minimumHeight = dp(activity, 44)
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
        }

        val composerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 14))
            addView(composerField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            })
            addView(sendBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                View(activity).apply {
                    setBackgroundColor(if (colors.dark) 0x28FFFFFF else colors.outline)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(activity, 1))),
            )
            addView(composerRow)
        }

        val dialog = bubbleDialog(activity, body, footer = footer, fixedHeight = true)

        var renderedKey = ""
        fun renderMessages() {
            val snap = manager.snapshot()
            subtitleView.text = "房间 ${snap.code.orEmpty()} · 在线 ${snap.onlineCount} 人 · 当前昵称：${snap.effectiveNickname}"
            val messages = manager.chatMessages()
            val key = messages.joinToString("|") { "${it.id}:${it.senderName}:${it.text}" }
            if (key == renderedKey && listBox.childCount > 0) return
            renderedKey = key
            listBox.removeAllViews()
            if (messages.isEmpty()) {
                listBox.addView(
                    label(activity, "还没有聊天记录\n输入消息开始和房间成员聊天", 15f, colors.secondary).apply {
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setLineSpacing(0f, 1.3f)
                        gravity = Gravity.CENTER
                        setPadding(dp(activity, 12), dp(activity, 28), dp(activity, 12), dp(activity, 28))
                    },
                    fullMargin(activity, 8),
                )
            } else {
                messages.forEachIndexed { idx, msg ->
                    val item = buildLyricStyledChatItem(activity, msg, compact = false)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        gravity = if (msg.fromSelf) Gravity.END else Gravity.START
                        topMargin = if (idx == 0) 0 else dp(activity, 10)
                    }
                    listBox.addView(item, lp)
                }
                body.post {
                    (body.parent as? android.widget.ScrollView)?.fullScroll(View.FOCUS_DOWN)
                }
            }
        }

        val listener = Runnable {
            manager.markChatRead()
            renderMessages()
        }
        manager.chatDialogVisible = true
        manager.markChatRead()
        renderMessages()
        manager.addListener(listener)
        dialog.setOnDismissListener {
            manager.removeListener(listener)
            manager.chatDialogVisible = false
        }
        dialog.show()
    }

    private fun buildLyricStyledChatItem(
        activity: Activity,
        message: com.tcrrry.lyrics.listentogether.ListenTogetherManager.ChatMessage,
        compact: Boolean,
    ): LinearLayout {
        val colors = SettingsUiTheme.colors(activity)
        val timeText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.atMs))
        val roleSuffix = if (message.fromRole == "host") " · 房主" else ""
        val headerColor = when {
            message.fromRole == "host" -> if (colors.dark) 0xFFFF5C77.toInt() else colors.primary
            message.fromSelf -> colors.primary
            else -> colors.secondary
        }
        val fillColor = when {
            message.fromSelf -> if (colors.dark) 0x3CE8345C else colors.selected
            colors.dark -> 0x1EFFFFFF
            else -> colors.raised
        }
        val strokeColor = when {
            message.fromSelf -> colors.primary
            colors.dark -> 0x32FFFFFF
            else -> colors.outline
        }

        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(activity, if (compact) 12 else 14),
                dp(activity, if (compact) 8 else 10),
                dp(activity, if (compact) 12 else 14),
                dp(activity, if (compact) 8 else 10),
            )
            background = shape(activity, fillColor, if (compact) 14 else 16, strokeColor)
            SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = message.fromSelf)
            addView(
                label(
                    activity,
                    "${message.senderName}$roleSuffix · $timeText",
                    if (compact) 11.5f else 12f,
                    headerColor,
                ).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                },
            )
            addView(
                label(
                    activity,
                    message.text,
                    if (compact) 14.5f else 17f,
                    colors.text,
                ).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setLineSpacing(0f, 1.2f)
                    if (compact) {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    } else {
                        setTextIsSelectable(true)
                    }
                },
                fullMargin(activity, 3),
            )
        }
    }

    private fun showListenTogetherPlaylistPicker(activity: Activity) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, "选择要发送的资料库歌单", 19f))
        val statusView = label(activity, "正在读取资料库歌单...", 13f, colors.secondary)
        body.addView(statusView, fullMargin(activity, 8))
        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listBox, fullMargin(activity, 8))
        val dialog = bubbleDialog(activity, body, compact = true)
        val closeBtn = action(activity, "关闭") { dialog.dismiss() }
        body.addView(closeBtn, fullMargin(activity, 12))
        var closed = false
        dialog.setOnDismissListener { closed = true }
        dialog.show()

        if (!coordinator.is1626Supported()) {
            statusView.text = "当前 Apple Music 版本暂不支持歌单读取（仅适配 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635）"
            return
        }
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        coordinator.listPlaylistsAsync(
            onSuccess = { playlists ->
                mainHandler.post {
                    if (closed) return@post
                    listBox.removeAllViews()
                    if (playlists.isEmpty()) {
                        statusView.text = "未读到资料库播放列表，请先打开资料库页面同步后重试"
                        return@post
                    }
                    val syncNote = if (com.tcrrry.lyrics.listentogether.ListenTogetherManager.isSyncPlaybackEnabled()) {
                        "同步跟听时将同时加入本机与房间其他成员待播"
                    } else {
                        "仅传歌模式：发给房间内其他在线成员"
                    }
                    statusView.text = "共 ${playlists.size} 个歌单，选择发送方式（$syncNote）"
                    playlists.forEach { pl ->
                        val titleText = pl.title?.trim()?.takeIf { it.isNotEmpty() } ?: "未命名歌单"
                        val countLabel = if (pl.trackCount > 0) "${pl.trackCount} 首歌曲" else "资料库歌单"
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                            background = shape(activity, colors.raised, 12, colors.outline)
                            SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                            addView(title(activity, titleText, 14f))
                            addView(label(activity, countLabel, 12f, colors.secondary), fullMargin(activity, 2))
                            val nextBtn = action(activity, "下一首插播", emphasized = true) {
                                coordinator.sendListenTogetherPlaylist(pl.persistentId, titleText, "next")
                                dialog.dismiss()
                            }.apply { minimumHeight = dp(activity, 38) }
                            val tailBtn = action(activity, "加到队尾") {
                                coordinator.sendListenTogetherPlaylist(pl.persistentId, titleText, "tail")
                                dialog.dismiss()
                            }.apply { minimumHeight = dp(activity, 38) }
                            addView(pairedActions(activity, nextBtn, tailBtn), fullMargin(activity, 8))
                        }
                        listBox.addView(row, fullMargin(activity, 8))
                    }
                }
            },
            onError = { error ->
                mainHandler.post {
                    if (closed) return@post
                    statusView.text = error.message ?: "读取资料库歌单失败"
                }
            },
        )
    }

    internal fun showKifraneiSettings(activity: Activity, onChanged: () -> Unit = {}) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val kifReady = coordinator.isKifraneiSupported()
        val extendedReady = coordinator.isKifraneiExtendedSupported()
        val chromeReady = coordinator.isKifraneiChromeSupported()
        val oplus = coordinator.isOplusRom()
        val initialCfg = coordinator.kifraneiConfig(activity)
        val initialSnap = coordinator.kifraneiConflictSnapshot(activity)
        val body = card(activity).apply { addView(title(activity, "Kifranei 媒体插件（移植）", 20f)) }

        if (!kifReady) {
            body.addView(
                label(activity, "当前 Apple Music 版本暂未适配 Kifranei 媒体增强（不影响歌词功能）", 12.5f, colors.secondary),
                fullMargin(activity, 8),
            )
        }

        if (initialSnap.standaloneEnabled) {
            val conflictMsg = if (initialSnap.parseFallbackAll) {
                "已检测到独立版 AM 媒体增强插件已启用；因未能读取其设置，已保守避让全部 9 项内置移植功能以防止宿主冲突阻止"
            } else {
                "已检测到独立版 AM 媒体增强插件已启用：仅自动避让对方正在使用的 ${initialSnap.yielded.size} 项（如播放页玻璃与资源下载可分别共存）"
            }
            val banner = label(activity, conflictMsg, 12.5f, colors.primary).apply {
                setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
                background = shape(activity, colors.selected, 14, colors.primary)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = true)
            }
            body.addView(banner, fullMargin(activity, 10))
        }

        lateinit var playerGlassToggle: TextView
        lateinit var popupStyleRow: View
        lateinit var popupStyleNote: TextView
        lateinit var playerHandleToggle: TextView
        lateinit var systemCornersToggle: TextView
        lateinit var volumeBarToggle: TextView
        lateinit var iosControlsToggle: TextView
        lateinit var sharingToggle: TextView
        lateinit var downloadsToggle: TextView

        fun setBinaryEnabled(view: TextView, enabled: Boolean) {
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else .45f
        }

        fun setSegmentedEnabled(row: View, enabled: Boolean) {
            row.alpha = if (enabled) 1f else .45f
            val group = (row as? ViewGroup)?.let { vg ->
                (0 until vg.childCount).firstNotNullOfOrNull { idx -> vg.getChildAt(idx) as? SettingsSegmentedControl }
            }
            group?.isEnabled = enabled
        }

        fun refreshControls() {
            val cfg = coordinator.kifraneiConfig(activity)
            val snap = coordinator.kifraneiConflictSnapshot(activity)
            val subActive = kifReady && cfg.masterEnabled
            setBinaryEnabled(playerGlassToggle, subActive && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_GLASS))
            setSegmentedEnabled(popupStyleRow, subActive && cfg.playerGlass && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_GLASS))
            popupStyleNote.alpha = if (subActive && cfg.playerGlass) 1f else .55f
            setBinaryEnabled(playerHandleToggle, subActive && chromeReady && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_CHROME))
            setBinaryEnabled(systemCornersToggle, subActive && chromeReady && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_CHROME))
            setBinaryEnabled(volumeBarToggle, subActive && extendedReady && !oplus && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.VOLUME_BAR))
            setBinaryEnabled(iosControlsToggle, subActive && extendedReady && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.IOS_CONTROLS))
            setBinaryEnabled(sharingToggle, subActive && extendedReady && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.SHARING))
            setBinaryEnabled(downloadsToggle, subActive && extendedReady && !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.CONTENT_DOWNLOADS))
        }

        body.addView(binaryChoice(
            activity,
            "启用 Kifranei 媒体增强",
            initialCfg.masterEnabled,
            enabled = kifReady,
        ) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(masterEnabled = enabled) }
            refreshControls()
            onChanged()
        }, fullMargin(activity, 12))

        body.addView(title(activity, "播放页外观与液态玻璃", 16f), fullMargin(activity, 16))

        val glassYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_GLASS)
        playerGlassToggle = binaryChoice(
            activity,
            "播放页液态玻璃",
            initialCfg.playerGlass,
        ) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(playerGlass = enabled) }
            refreshControls()
            onChanged()
        }
        body.addView(playerGlassToggle, fullMargin(activity, 10))
        if (glassYielded) {
            body.addView(
                label(activity, "独立版 K 插件已开启此项：播放页已自动让位，歌单菜单与排序弹窗继续保留液态玻璃", 12f, colors.secondary),
                fullMargin(activity, 4),
            )
        }

        val styles = listOf(
            dev.kifranei.ampp.media.PopupGlassStyle.BOTTOM_BAR,
            dev.kifranei.ampp.media.PopupGlassStyle.MORE_MENU,
            dev.kifranei.ampp.media.PopupGlassStyle.NO_FROST,
        )
        popupStyleRow = segmentedChoice(
            activity,
            "弹窗液态玻璃样式",
            listOf("同底栏", "同更多菜单", "无磨砂"),
            styles.indexOf(initialCfg.popupGlassStyle).coerceAtLeast(0),
            inlineGlass = true,
        ) { which ->
            val picked = styles.getOrElse(which) { dev.kifranei.ampp.media.PopupGlassStyle.BOTTOM_BAR }
            coordinator.updateKifraneiConfig(activity) { copy(popupGlassStyle = picked) }
            toast(activity, "弹窗样式已设为「${listOf("同底栏", "同更多菜单", "无磨砂").getOrElse(which) { "同底栏" }}」")
        }
        body.addView(popupStyleRow, fullMargin(activity, 12))
        popupStyleNote = label(
            activity,
            if (glassYielded) "当前已同步独立版 K 插件的弹窗磨砂样式"
            else "作用于睡眠定时、排序、删除确认与音质弹窗；更多菜单保持独立效果",
            12f,
            colors.secondary,
        )
        body.addView(popupStyleNote, fullMargin(activity, 4))

        val chromeYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.PLAYER_CHROME)
        playerHandleToggle = binaryChoice(activity, "播放页顶部把手", initialCfg.playerHandle) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(playerHandle = enabled) }
        }
        body.addView(playerHandleToggle, fullMargin(activity, 10))

        systemCornersToggle = binaryChoice(activity, "播放页系统圆角", initialCfg.systemCorners) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(systemCorners = enabled) }
        }
        body.addView(systemCornersToggle, fullMargin(activity, 10))
        body.addView(
            label(
                activity,
                if (chromeYielded) "独立版 K 插件已接管播放页顶部把手/圆角，已自动让位"
                else "滑动切换时贴合屏幕顶部圆角；全屏静止与下拉通知栏/多任务缩放时自动铺满四角，避免四边黑角",
                12f,
                colors.secondary,
            ),
            fullMargin(activity, 4),
        )

        val volumeYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.VOLUME_BAR)
        volumeBarToggle = binaryChoice(
            activity,
            "播放页音量条",
            initialCfg.volumeBar && !oplus,
        ) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(volumeBar = enabled) }
        }
        body.addView(volumeBarToggle, fullMargin(activity, 10))
        if (oplus || volumeYielded) {
            body.addView(
                label(
                    activity,
                    if (oplus) "ColorOS / realme UI / OxygenOS 因系统默认 DPI 原因已自动禁用音量条"
                    else "独立版 K 插件已开启音量条，已自动让位",
                    12f,
                    colors.secondary,
                ),
                fullMargin(activity, 4),
            )
        }

        val iosYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.IOS_CONTROLS)
        iosControlsToggle = binaryChoice(activity, "iOS 媒体控制按钮（输出设备）", initialCfg.iosControls) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(iosControls = enabled) }
        }
        body.addView(iosControlsToggle, fullMargin(activity, 10))
        if (iosYielded) {
            body.addView(
                label(activity, "独立版 K 插件已开启 iOS 音频输出控制，已自动让位", 12f, colors.secondary),
                fullMargin(activity, 4),
            )
        }

        body.addView(title(activity, "分享与资源下载", 16f), fullMargin(activity, 16))

        val sharingYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.SHARING)
        sharingToggle = binaryChoice(activity, "解除分享白名单限制", initialCfg.sharing) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(sharing = enabled) }
            onChanged()
        }
        body.addView(sharingToggle, fullMargin(activity, 10))
        body.addView(
            label(
                activity,
                if (sharingYielded) "独立版 K 插件已开启卡片分享解限，已自动让位"
                else "为歌曲与歌词卡片增加系统图片分享和保存到相册入口",
                12f,
                colors.secondary,
            ),
            fullMargin(activity, 4),
        )

        val downloadsYielded = initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.CONTENT_DOWNLOADS)
        downloadsToggle = binaryChoice(activity, "下载封面、动态封面与原始 TTML", initialCfg.contentDownloads) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(contentDownloads = enabled) }
            onChanged()
        }
        body.addView(downloadsToggle, fullMargin(activity, 10))
        body.addView(
            label(
                activity,
                if (downloadsYielded) "独立版 K 插件已开启资源下载，已自动让位"
                else "艺术家/专辑页可下载封面、MP4 动态封面、字标与简介；播放页更多菜单或长按歌词导出 TTML 至 Download/AM++",
                12f,
                colors.secondary,
            ),
            fullMargin(activity, 4),
        )

        refreshControls()
        bubbleDialog(activity, body).show()
    }

    internal fun showAutoTransitionSettings(activity: Activity, onChanged: () -> Unit = {}) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val initialCfg = coordinator.kifraneiConfig(activity)
        val body = card(activity).apply { addView(title(activity, "智能混音", 20f)) }
        val mix = initialCfg.hostMix
        val tuner = dev.kifranei.ampp.media.HostMixTuner
        val details = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status = label(activity, "", 12f, colors.secondary)
        val mode = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val automatic = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val recent = label(activity, "", 13f, colors.secondary)
        fun refreshMix() {
            val current = coordinator.kifraneiConfig(activity).hostMix
            mode.visibility = if (current.enabled && !current.manual) View.VISIBLE else View.GONE
            automatic.visibility = if (current.smart) View.VISIBLE else View.GONE
            details.visibility = if (!current.smart) View.VISIBLE else View.GONE
            recent.visibility = if (current.enabled) View.VISIBLE else View.GONE
            recent.text = "最近一次决策\n" + tuner.summary()
            val yieldBanner = dev.kifranei.ampp.media.AutoMixDualDeckGuard.bannerText()
            status.text = when {
                yieldBanner != null -> yieldBanner
                !current.enabled -> "开启后自动选择切入点。需同时开启 AM++ 的 AutoMix。"
                !tuner.installed -> "增强暂未接入，请检查版本及插件冲突。"
                current.manual -> "正在使用手动参数，可在更多设置中切回自动。"
                current.smart -> "沉浸优先保留 AM++ 原版转场。修改从下一次计划生效。"
                tuner.applied -> "按个人偏好混音。修改从下一次计划生效。"
                else -> "已接入，等待 AM++ 生成智能转场计划。"
            }
        }
        body.addView(binaryChoice(activity, "AM++ AutoMix 增强", mix.enabled) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(enabled = enabled)) }
            refreshMix()
            onChanged()
        }, fullMargin(activity, 12))
        body.addView(status, fullMargin(activity, 6))
        body.addView(mode, fullMargin(activity, 4))
        mode.addView(binaryChoice(activity, "智能自动", mix.smart) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(smart = enabled)) }
            refreshMix()
            onChanged()
        }, fullMargin(activity, 6))
        mode.addView(automatic, fullMargin(activity, 2))
        automatic.addView(segmentedChoice(activity, "融合偏好", listOf("克制","稍轻","均衡","稍强","沉浸"), mix.blend + 2) { i ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(blend = i - 2)) }
            onChanged()
        }, fullMargin(activity, 10))
        mode.addView(details, fullMargin(activity, 2))
        details.addView(segmentedChoice(activity, "开始时机", listOf("更早", "稍早", "正常", "稍晚", "更晚"), mix.timingBias + 2) { i ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(timingBias = i - 2)) }
            onChanged()
        }, fullMargin(activity, 10))
        details.addView(label(activity, "优先去掉首尾静音，保留轻声前奏和尾奏。合拍时可稍早或稍晚切入。", 12f, colors.secondary), fullMargin(activity, 4))
        details.addView(segmentedChoice(activity, "混音条件", listOf("宽松", "稍宽", "正常", "稍严", "严格"), mix.strictness + 2) { i ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(strictness = i - 2)) }
            onChanged()
        }, fullMargin(activity, 12))
        details.addView(label(activity, "选择「更早」和「宽松」可完全沿用 AM++ 原版计划。", 12f, colors.secondary), fullMargin(activity, 4))
        recent.isClickable = true
        recent.setOnClickListener { refreshMix() }
        body.addView(recent, fullMargin(activity, 12))
        body.addView(action(activity, "混音历史 · 最近 100 次") {
            val history = card(activity)
            history.addView(title(activity, "混音历史", 20f))
            history.addView(label(activity, tuner.historyText(), 13f, colors.text).apply {
                setTextIsSelectable(true)
            }, fullMargin(activity, 10))
            bubbleDialog(activity, history).show()
        }, fullMargin(activity, 10))
        body.addView(action(activity, "更多设置") {
            showMixDetails(activity) { refreshMix(); onChanged() }
        }, fullMargin(activity, 16))
        refreshMix()
        bubbleDialog(activity, body).show()
    }

    private fun showMixDetails(activity: Activity, onChanged: () -> Unit) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val initialCfg = coordinator.kifraneiConfig(activity)
        val initialSnap = coordinator.kifraneiConflictSnapshot(activity)
        val mix = initialCfg.hostMix
        val body = card(activity).apply { addView(title(activity, "更多混音设置", 20f)) }
        val details = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (mix.manual) View.VISIBLE else View.GONE
        }
        body.addView(binaryChoice(activity, "手动设定转场参数", mix.manual) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(manual = enabled)) }
            details.visibility = if (enabled) View.VISIBLE else View.GONE
            onChanged()
        }, fullMargin(activity, 12))
        body.addView(details, fullMargin(activity, 4))
        fun choices(title: String, list: List<Int>, value: Int, unit: String, change: (Int) -> Unit) {
            details.addView(segmentedChoice(activity, title, list.map { "$it$unit" },
                list.indexOf(value).coerceAtLeast(0), nativeOnly = true) { i ->
                change(list[i])
                onChanged()
            }, fullMargin(activity, 10))
        }
        choices("最长混音", listOf(4, 6, 8, 10, 15), mix.seconds, "秒") { n ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(seconds = n)) }
        }
        choices("最多提前", listOf(6, 10, 15, 20, 30), mix.lead, "秒") { n ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(lead = n)) }
        }
        choices("最多跳过前奏", listOf(0, 1, 3, 5, 10), mix.intro, "秒") { n ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(intro = n)) }
        }
        choices("允许变速上限", listOf(0, 1, 2, 3, 5), mix.tempo, "%") { n ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(tempo = n)) }
        }
        choices("混音灵敏度", listOf(20, 40, 65, 80, 100), mix.sensitivity, "%") { n ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(sensitivity = n)) }
        }
        details.addView(label(activity, "灵敏度越低，契合度不足时混音越短。变速超出上限时保持原速。提前量和混音时长取更严格的限制。", 12f, colors.secondary), fullMargin(activity, 6))
        body.addView(binaryChoice(activity, "参考已有歌词保护人声", mix.vocals) { v ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(vocals = v)) }
            onChanged()
        }, fullMargin(activity, 10))
        body.addView(binaryChoice(activity, "歌曲特征与配对记忆", mix.cache) { v ->
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(cache = v)) }
            onChanged()
        }, fullMargin(activity, 10))
        body.addView(label(activity, "只记已有分析数据。完成转场后记住方案，顺序或设置变化时重新计算。命中率见混音历史。", 12f, colors.secondary), fullMargin(activity, 6))
        body.addView(title(activity, "Tcrrry 独立混音", 17f), fullMargin(activity, 20))
        body.addView(label(activity, "同时开启时优先使用 AM++ 自动过渡。关闭宿主自动过渡后，插件按这里保存的设置恢复。", 12.5f, colors.secondary), fullMargin(activity, 8))
        if (!coordinator.isKifraneiExtendedSupported()) {
            body.addView(
                label(activity, "当前 Apple Music 版本暂未适配智能混音", 12.5f, colors.secondary),
                fullMargin(activity, 8),
            )
        } else if (initialSnap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.AUTO_TRANSITION)) {
            val banner = label(
                activity,
                "检测到独立版 Kifranei 插件已开启自动过渡，本插件已自动让位以避免冲突；若想使用本插件版本，请先在独立版 K 插件中关闭自动过渡",
                12.5f,
                colors.primary,
            ).apply {
                setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
                background = shape(activity, colors.selected, 14, colors.primary)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card, accent = true)
            }
            body.addView(banner, fullMargin(activity, 10))
        }

        lateinit var autoTransitionToggle: TextView
        lateinit var autoDurationRow: View
        lateinit var autoShowQueueBtnToggle: TextView
        lateinit var autoAnimateToggle: TextView
        lateinit var autoAppleCurveToggle: TextView
        lateinit var autoAlbumSeqToggle: TextView
        lateinit var autoRepeatOneToggle: TextView
        lateinit var autoSeekTriggerToggle: TextView

        fun setBinaryEnabled(view: TextView, enabled: Boolean) {
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else .45f
        }

        fun setSegmentedEnabled(row: View, enabled: Boolean) {
            row.alpha = if (enabled) 1f else .45f
            val group = (row as? ViewGroup)?.let { vg ->
                (0 until vg.childCount).firstNotNullOfOrNull { idx -> vg.getChildAt(idx) as? SettingsSegmentedControl }
            }
            group?.isEnabled = enabled
        }

        fun refreshAutoControls() {
            val cfg = coordinator.kifraneiConfig(activity)
            val snap = coordinator.kifraneiConflictSnapshot(activity)
            val autoUnlocked = coordinator.isKifraneiExtendedSupported() &&
                !snap.isYielded(dev.kifranei.ampp.media.KifraneiCapability.AUTO_TRANSITION)
            setBinaryEnabled(autoTransitionToggle, autoUnlocked)
            setBinaryEnabled(autoShowQueueBtnToggle, autoUnlocked)
            val autoSubUnlocked = autoUnlocked && cfg.autoTransition
            setSegmentedEnabled(autoDurationRow, autoSubUnlocked)
            setBinaryEnabled(autoAnimateToggle, autoSubUnlocked)
            setBinaryEnabled(autoAppleCurveToggle, autoSubUnlocked)
            setBinaryEnabled(autoAlbumSeqToggle, autoSubUnlocked)
            setBinaryEnabled(autoRepeatOneToggle, autoSubUnlocked)
            setBinaryEnabled(autoSeekTriggerToggle, autoSubUnlocked)
        }

        autoTransitionToggle = binaryChoice(activity, "启用智能混音（自动过渡）", initialCfg.autoTransition) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransition = enabled) }
            refreshAutoControls()
            onChanged()
        }
        body.addView(autoTransitionToggle, fullMargin(activity, 12))
        body.addView(
            label(
                activity,
                "默认关闭；自动接管原生交叉淡化引擎（无需手动关掉系统开关），支持队列快捷按钮与智能进度光效",
                12f,
                colors.secondary,
            ),
            fullMargin(activity, 4),
        )

        val durations = listOf(0, 4, 6, 8, 12)
        val initialDurationIdx = if (initialCfg.autoTransitionDuration <= 0) {
            0
        } else {
            (1 until durations.size).minByOrNull {
                kotlin.math.abs(durations[it] - initialCfg.autoTransitionDuration)
            } ?: 0
        }
        autoDurationRow = segmentedChoice(
            activity,
            "默认淡化时长",
            listOf("自动", "4秒", "6秒", "8秒", "12秒"),
            initialDurationIdx,
            inlineGlass = true,
        ) { which ->
            val sec = durations.getOrElse(which) { 0 }
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionDuration = sec) }
            onChanged()
        }
        body.addView(autoDurationRow, fullMargin(activity, 12))
        body.addView(
            label(activity, "「自动」会根据曲目契合度与尾奏响度在 0~10 秒间动态调节；不好匹配或人声持续到结尾时自动缩至极短或跳过过渡", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        autoShowQueueBtnToggle = binaryChoice(activity, "在播放列表显示过渡图标", initialCfg.autoTransitionShowQueueButton) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionShowQueueButton = enabled) }
        }
        body.addView(autoShowQueueBtnToggle, fullMargin(activity, 10))
        body.addView(
            label(activity, "关闭后将隐藏播放列表顶部的渐入渐出快捷图标", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        autoAnimateToggle = binaryChoice(activity, "切歌封面过渡动画", initialCfg.autoTransitionAnimate) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionAnimate = enabled) }
        }
        body.addView(autoAnimateToggle, fullMargin(activity, 10))

        autoAppleCurveToggle = binaryChoice(activity, "优先使用 Apple 原生过渡曲线", initialCfg.autoTransitionPreferAppleCurve) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionPreferAppleCurve = enabled) }
        }
        body.addView(autoAppleCurveToggle, fullMargin(activity, 10))
        body.addView(
            label(activity, "默认关闭；开启后曲目具备官方过渡数据时保留原生淡化曲线", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        autoAlbumSeqToggle = binaryChoice(activity, "允许同专辑连播过渡", initialCfg.autoTransitionAllowAlbumSequential) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionAllowAlbumSequential = enabled) }
        }
        body.addView(autoAlbumSeqToggle, fullMargin(activity, 10))
        body.addView(
            label(activity, "默认开启；解除系统对同一专辑相邻曲目的淡化限制，大幅提高触发率", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        autoRepeatOneToggle = binaryChoice(activity, "适配单曲循环无缝过渡", initialCfg.autoTransitionAllowSingleRepeat) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionAllowSingleRepeat = enabled) }
        }
        body.addView(autoRepeatOneToggle, fullMargin(activity, 10))
        body.addView(
            label(activity, "默认关闭；开启后允许单曲循环在结尾尝试无缝重接", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        autoSeekTriggerToggle = binaryChoice(activity, "允许拖动进度条触发过渡", initialCfg.autoTransitionAllowSeekTrigger) { enabled ->
            coordinator.updateKifraneiConfig(activity) { copy(autoTransitionAllowSeekTrigger = enabled) }
        }
        body.addView(autoSeekTriggerToggle, fullMargin(activity, 10))
        body.addView(
            label(activity, "默认开启；手动拖动进度条至歌曲末尾过渡区间时，仍可立即触发平滑交叉淡化", 12f, colors.secondary),
            fullMargin(activity, 4),
        )

        val cacheStatusView = label(activity, "", 12f, colors.secondary)
        fun refreshCacheLabel() {
            val (count, bytes) = coordinator.automixCacheStats(activity)
            val kbText = if (bytes <= 0L) "0 KB" else "${kotlin.math.max(1L, (bytes + 1023L) / 1024L)} KB"
            cacheStatusView.text = "独立混音缓存 · $count 首（约 $kbText）\n${dev.kifranei.ampp.media.HostMixTuner.stats()}"
        }
        refreshCacheLabel()
        body.addView(cacheStatusView, fullMargin(activity, 10))
        body.addView(action(activity, "清理歌曲特征、配对及统计（含独立缓存）") {
            coordinator.clearAutomixCache(activity)
            refreshCacheLabel()
            toast(activity, "已请求清理缓存和配对统计")
        }, fullMargin(activity, 8))

        refreshAutoControls()
        bubbleDialog(activity, body).show()
    }

    internal fun showPlaybackSpeedSettings(activity: Activity, onChanged: () -> Unit = {}) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        val dialog = bubbleDialog(activity, body)
        lateinit var redraw: () -> Unit
        redraw = {
            val cfg = coordinator.playbackSpeedConfig(activity)
            val subUnlocked = cfg.enabled
            body.removeAllViews()
            body.addView(title(activity, "长按倍速播放", 20f))
            body.addView(
                label(
                    activity,
                    "在播放页长按「下一首」倍速快进，长按「上一首」慢速播放；短按仍正常切歌",
                    12.5f,
                    colors.secondary,
                ),
                fullMargin(activity, 6),
            )
            body.addView(binaryChoice(activity, "启用长按倍速播放", cfg.enabled) { enabled ->
                coordinator.updatePlaybackSpeedConfig(activity) { copy(enabled = enabled) }
                onChanged()
                redraw()
            }, fullMargin(activity, 14))

            val modeRow = segmentedChoice(
                activity,
                "触发方式",
                listOf("松手恢复", "长按锁定"),
                if (cfg.holdMode) 0 else 1,
                inlineGlass = true,
            ) { which ->
                coordinator.updatePlaybackSpeedConfig(activity) { copy(holdMode = which == 0) }
                onChanged()
            }.apply {
                alpha = if (subUnlocked) 1f else .45f
                (this as? ViewGroup)?.let { vg ->
                    (0 until vg.childCount).map(vg::getChildAt).filterIsInstance<SettingsSegmentedControl>()
                        .forEach { it.isEnabled = subUnlocked }
                }
            }
            body.addView(modeRow, fullMargin(activity, 14))

            val fastValueLabel = label(
                activity,
                com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(cfg.fastSpeed),
                14f,
                colors.primary,
            ).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            body.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                alpha = if (subUnlocked) 1f else .45f
                addView(title(activity, "长按下一首（倍速）", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(fastValueLabel)
            }, fullMargin(activity, 16))

            val fastProgressInit = kotlin.math.round((cfg.fastSpeed - 1.25f) / 0.25f).toInt().coerceIn(0, 7)
            body.addView(settingsSlider(activity).apply {
                max = 7
                progress = fastProgressInit
                isEnabled = subUnlocked
                alpha = if (subUnlocked) 1f else .45f



                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val speed = 1.25f + progress * 0.25f
                        fastValueLabel.text = com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(speed)
                        if (fromUser) {
                            coordinator.updatePlaybackSpeedConfig(activity) { copy(fastSpeed = speed) }
                            onChanged()
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }, fullMargin(activity, 6))

            body.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                alpha = if (subUnlocked) 1f else .45f
                val presets = listOf(1.5f, 2.0f, 2.5f, 3.0f)
                presets.forEachIndexed { idx, preset ->
                    val selected = kotlin.math.abs(cfg.fastSpeed - preset) < 0.01f
                    addView(action(activity, com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(preset), emphasized = selected) {
                        coordinator.updatePlaybackSpeedConfig(activity) { copy(fastSpeed = preset) }
                        onChanged()
                        redraw()
                    }.apply {
                        isEnabled = subUnlocked
                        textSize = 12.5f
                        minimumHeight = dp(activity, 40)
                        setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 6)
                    })
                }
            }, fullMargin(activity, 6))

            val slowValueLabel = label(
                activity,
                com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(cfg.slowSpeed),
                14f,
                colors.primary,
            ).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            body.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                alpha = if (subUnlocked) 1f else .45f
                addView(title(activity, "长按上一首（慢放）", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(slowValueLabel)
            }, fullMargin(activity, 16))

            val slowProgressInit = kotlin.math.round((cfg.slowSpeed - 0.50f) / 0.05f).toInt().coerceIn(0, 8)
            body.addView(settingsSlider(activity).apply {
                max = 8
                progress = slowProgressInit
                isEnabled = subUnlocked
                alpha = if (subUnlocked) 1f else .45f



                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val speed = 0.50f + progress * 0.05f
                        slowValueLabel.text = com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(speed)
                        if (fromUser) {
                            coordinator.updatePlaybackSpeedConfig(activity) { copy(slowSpeed = speed) }
                            onChanged()
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }, fullMargin(activity, 6))

            body.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                alpha = if (subUnlocked) 1f else .45f
                val presets = listOf(0.50f, 0.65f, 0.75f, 0.85f)
                presets.forEachIndexed { idx, preset ->
                    val selected = kotlin.math.abs(cfg.slowSpeed - preset) < 0.01f
                    addView(action(activity, com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.formatSpeed(preset), emphasized = selected) {
                        coordinator.updatePlaybackSpeedConfig(activity) { copy(slowSpeed = preset) }
                        onChanged()
                        redraw()
                    }.apply {
                        isEnabled = subUnlocked
                        textSize = 12.5f
                        minimumHeight = dp(activity, 40)
                        setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 6)
                    })
                }
            }, fullMargin(activity, 6))

            body.addView(binaryChoice(activity, "变速保持原调", cfg.keepPitch, enabled = subUnlocked) { keep ->
                coordinator.updatePlaybackSpeedConfig(activity) { copy(keepPitch = keep) }
            }, fullMargin(activity, 14))
            body.addView(
                label(activity, "关闭后将随倍速同步升降音调（适合听 Slowed / Nightcore 效果）", 12f, colors.secondary),
                fullMargin(activity, 4),
            )

            body.addView(action(activity, "立即恢复 1.0x 原速") {
                coordinator.restoreNormalPlaybackSpeed(activity)
                toast(activity, "已恢复 1.0x 原速")
            }, fullMargin(activity, 14))
        }
        redraw()
        dialog.show()
    }

    internal fun showDiagnosticLogDialog(activity: Activity, onChanged: () -> Unit = {}) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val channels = com.tcrrry.lyrics.plugin.PluginDiagnosticLog.Channel.entries
        var selectedChannel = channels.first()
        var currentTail = ""
        var exporting = false

        val body = card(activity).apply { addView(title(activity, "诊断日志", 20f)) }
        body.addView(
            label(
                activity,
                "常驻轻量记录（单文件自动限额滚动，不影响播放），遇到歌词或混音异常可直接导出发给开发者排查。",
                12.5f,
                colors.secondary,
            ).apply { setLineSpacing(0f, 1.25f) },
            fullMargin(activity, 6),
        )

        val metaView = label(activity, "", 12f, colors.secondary).apply {
            setLineSpacing(0f, 1.2f)
        }
        val logTextView = TextView(activity).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(colors.text)
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        }
        val logScroll = object : android.widget.ScrollView(activity) {
            override fun draw(canvas: android.graphics.Canvas) {
                val saved = canvas.save()
                canvas.clipRect(0, 0, width, height)
                try {
                    super.draw(canvas)
                } finally {
                    canvas.restoreToCount(saved)
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 250),
            ).apply { topMargin = dp(activity, 10) }
            background = shape(activity, colors.raised, 14, colors.outline)
            clipChildren = true
            clipToPadding = true
            clipToOutline = true
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            addView(
                logTextView,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        fun refreshPreview() {
            val info = coordinator.diagnosticLogChannelInfo(activity, selectedChannel)
            val tail = coordinator.diagnosticLogTail(activity, selectedChannel)
            currentTail = tail
            val sizeLabel = com.tcrrry.lyrics.plugin.PluginDiagnosticLog.formatSize(info.sizeBytes)
            val timeLabel = com.tcrrry.lyrics.plugin.PluginDiagnosticLog.formatTimestamp(info.lastModifiedMs)
            metaView.text = if (info.exists) {
                "${selectedChannel.fileName} · $sizeLabel · 更新：$timeLabel"
            } else {
                "${selectedChannel.fileName} · 暂无记录"
            }
            if (tail.isBlank()) {
                logTextView.text = "当前暂无日志记录"
                logTextView.setTextColor(colors.secondary)
            } else {
                logTextView.text = tail
                logTextView.setTextColor(colors.text)
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        body.addView(
            segmentedChoice(
                activity,
                "日志分类",
                channels.map { it.label },
                0,
                inlineGlass = true,
            ) { which ->
                selectedChannel = channels.getOrElse(which) { channels.first() }
                refreshPreview()
            },
            fullMargin(activity, 14),
        )
        body.addView(metaView, fullMargin(activity, 10))
        body.addView(logScroll)

        lateinit var exportBtn: TextView
        exportBtn = action(activity, "导出全部日志到下载目录", emphasized = true) {
            if (exporting) return@action
            exporting = true
            exportBtn.isEnabled = false
            exportBtn.alpha = .6f
            exportBtn.text = "正在导出日志..."
            coordinator.exportDiagnosticLogsAsync(
                activity,
                onSuccess = { path ->
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        exporting = false
                        exportBtn.isEnabled = true
                        exportBtn.alpha = 1f
                        exportBtn.text = "导出全部日志到下载目录"
                        toast(activity, "已导出至：$path")
                    }
                },
                onError = { error ->
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        exporting = false
                        exportBtn.isEnabled = true
                        exportBtn.alpha = 1f
                        exportBtn.text = "导出全部日志到下载目录"
                        toast(activity, "导出失败：${error.message ?: error.javaClass.simpleName}")
                    }
                },
            )
        }
        body.addView(exportBtn, fullMargin(activity, 14))

        val copyBtn = action(activity, "复制当前日志") {
            val header = coordinator.diagnosticLogHeader(activity)
            val payload = if (currentTail.isBlank()) {
                "$header\n\n===== ${selectedChannel.label} =====\n(暂无记录)"
            } else {
                "$header\n\n===== ${selectedChannel.label} (${selectedChannel.fileName}) =====\n$currentTail"
            }
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("tcrrry-diagnostic-log", payload))
            toast(activity, "已复制当前日志到剪贴板")
        }
        val refreshBtn = action(activity, "刷新") {
            refreshPreview()
            onChanged()
            toast(activity, "已刷新")
        }
        body.addView(pairedActions(activity, copyBtn, refreshBtn), fullMargin(activity, 10))

        val clearCurrentBtn = action(activity, "清空当前") {
            coordinator.clearDiagnosticLogs(activity, selectedChannel)
            refreshPreview()
            onChanged()
            toast(activity, "已清空${selectedChannel.label}日志")
        }
        val clearAllBtn = action(activity, "清空全部") {
            coordinator.clearDiagnosticLogs(activity, null)
            refreshPreview()
            onChanged()
            toast(activity, "已清空全部诊断日志")
        }
        body.addView(pairedActions(activity, clearCurrentBtn, clearAllBtn), fullMargin(activity, 10))

        refreshPreview()
        bubbleDialog(activity, body).show()
    }

    internal fun showPlaylistExportSettings(activity: Activity, onChanged: () -> Unit = {}) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity).apply { addView(title(activity, "导出播放列表", 20f)) }
        val handler = com.tcrrry.lyrics.plugin.PluginHandler()
        var closed = false
        var busy = false

        val loadedPlaylists = ArrayList<com.tcrrry.playlisttools.PlaylistModels.PlaylistSummary>()
        val selectedPids = LinkedHashSet<Long>()

        body.addView(binaryChoice(activity, "启用播放列表导出", coordinator.playlistExportEnabled(activity)) { enabled ->
            coordinator.setPlaylistExportEnabled(activity, enabled)
            onChanged()
        }, fullMargin(activity, 14))

        body.addView(binaryChoice(activity, "覆盖同名旧文件", coordinator.exportOverwriteEnabled(activity)) { enabled ->
            coordinator.setExportOverwriteEnabled(activity, enabled)
            onChanged()
        }, fullMargin(activity, 10))
        body.addView(
            label(activity, "重复导出同一歌单时自动覆盖或替换旧文件，避免重复堆积", 12f, colors.secondary),
            fullMargin(activity, 5),
        )

        val formats = listOf(
            com.tcrrry.playlisttools.PlaylistModels.ExportFormat.CSV,
            com.tcrrry.playlisttools.PlaylistModels.ExportFormat.TXT_TITLE_ARTIST,
            com.tcrrry.playlisttools.PlaylistModels.ExportFormat.TXT_ARTIST_TITLE,
        )
        val initialFmtIndex = formats.indexOf(coordinator.playlistExportFormat(activity)).coerceAtLeast(0)
        body.addView(segmentedChoice(
            activity,
            "导出格式（同步原生菜单）",
            listOf("CSV", "TXT 歌名-歌手", "TXT 歌手-歌名"),
            initialFmtIndex,
            inlineGlass = true,
        ) { which ->
            coordinator.setPlaylistExportFormat(activity, formats.getOrElse(which) { com.tcrrry.playlisttools.PlaylistModels.ExportFormat.CSV })
            onChanged()
        }, fullMargin(activity, 14))

        val locationRow = menuRow(activity, "导出位置", coordinator.exportLocationDisplayLabel(activity)) {}
        val locationSummaryView = ((locationRow as? ViewGroup)?.getChildAt(0) as? ViewGroup)?.getChildAt(1) as? TextView
        fun refreshLocationSummary() {
            val label = coordinator.exportLocationDisplayLabel(activity)
            locationSummaryView?.text = label
            locationRow.contentDescription = "导出位置，$label"
        }
        locationRow.setOnClickListener { view ->
            SettingsDialogMotion.from(view) {
                showExportLocationDialog(activity) {
                    refreshLocationSummary()
                    onChanged()
                }
            }
        }
        body.addView(locationRow, fullMargin(activity, 14))

        val countBadge = label(activity, "已选 0", 12.5f, colors.primary).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        body.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title(activity, "资料库歌单", 16f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(countBadge)
        }, fullMargin(activity, 18))

        val statusView = label(activity, "正在读取资料库歌单...", 12.5f, colors.secondary)
        body.addView(statusView, fullMargin(activity, 4))

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        lateinit var copyBtn: TextView
        lateinit var exportBtn: TextView
        lateinit var refreshBtn: TextView
        lateinit var selectAllBtn: TextView
        lateinit var clearBtn: TextView

        fun updateSelectionUi() {
            val total = loadedPlaylists.size
            val selectedCount = selectedPids.size
            countBadge.text = if (total > 0) "已选 $selectedCount/$total" else "已选 $selectedCount"
            exportBtn.text = if (selectedCount > 0) "导出选中 ($selectedCount)" else "导出选中"
        }

        fun updateBusy(nextBusy: Boolean) {
            busy = nextBusy
            val enabled = !nextBusy && coordinator.is1626Supported()
            listOf(refreshBtn, selectAllBtn, clearBtn, copyBtn, exportBtn).forEach { btn ->
                btn.isEnabled = enabled
                btn.alpha = if (enabled) 1f else .45f
            }
        }

        fun paintRow(
            row: LinearLayout,
            checkView: TextView,
            titleView: TextView,
            trackBadge: TextView,
            item: com.tcrrry.playlisttools.PlaylistModels.PlaylistSummary,
            selected: Boolean,
        ) {
            checkView.text = if (selected) "✓" else "○"
            checkView.setTextColor(if (selected) colors.primary else colors.muted)
            titleView.text = item.title
            titleView.setTextColor(if (selected) colors.primary else colors.text)
            trackBadge.text = "${item.trackCount} 首"
            trackBadge.setTextColor(if (selected) colors.primary else colors.secondary)
            val fill = if (selected) colors.selected else colors.raised
            val stroke = if (selected) colors.primary else colors.outline
            val rippleColor = (colors.primary and 0x00FFFFFF) or (0x24 shl 24)
            row.background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                shape(activity, fill, 12, stroke),
                shape(activity, android.graphics.Color.WHITE, 12, android.graphics.Color.WHITE),
            )
            SettingsGlassMaterial.mark(row, SettingsGlassKind.Button, accent = selected)
        }

        fun renderPlaylists() {
            listContainer.removeAllViews()
            updateSelectionUi()
            if (loadedPlaylists.isEmpty()) {
                listContainer.addView(label(activity, "暂无可用歌单", 13f, colors.secondary))
                return
            }
            for (item in loadedPlaylists) {
                val selected = selectedPids.contains(item.persistentId)
                val checkView = label(activity, "", 15f, colors.muted).apply {
                    gravity = Gravity.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                val titleView = title(activity, item.title, 14.5f)
                val trackBadge = label(activity, "", 12.5f, colors.secondary).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(activity, 50)
                    setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
                    isClickable = true
                    isFocusable = true
                    addView(checkView, LinearLayout.LayoutParams(dp(activity, 24), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 8)
                    })
                    addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(activity, 10)
                    })
                    addView(trackBadge)
                }
                paintRow(row, checkView, titleView, trackBadge, item, selected)
                row.setOnClickListener {
                    if (busy) return@setOnClickListener
                    val nowSelected = !selectedPids.contains(item.persistentId)
                    if (nowSelected) selectedPids.add(item.persistentId) else selectedPids.remove(item.persistentId)
                    paintRow(row, checkView, titleView, trackBadge, item, nowSelected)
                    updateSelectionUi()
                }
                listContainer.addView(row, fullMargin(activity, 8))
            }
        }

        fun reloadPlaylists() {
            if (closed || busy) return
            if (!coordinator.is1626Supported()) {
                statusView.text = "当前 Apple Music 版本暂不支持歌单读取（仅适配 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635）"
                updateBusy(false)
                return
            }
            updateBusy(true)
            statusView.text = "正在读取资料库歌单..."
            coordinator.listPlaylistsAsync(
                onSuccess = { result ->
                    handler.post {
                        if (closed) return@post
                        loadedPlaylists.clear()
                        loadedPlaylists.addAll(result)
                        val validPids = result.mapTo(HashSet()) { it.persistentId }
                        selectedPids.retainAll(validPids)
                        renderPlaylists()
                        statusView.text = if (result.isEmpty()) {
                            "未读到资料库播放列表，请先打开资料库页面同步后重试"
                        } else {
                            "共 ${result.size} 个歌单（导出将保持当前歌单排序）"
                        }
                        updateBusy(false)
                    }
                },
                onError = { error ->
                    handler.post {
                        if (closed) return@post
                        statusView.text = error.message ?: error.javaClass.simpleName
                        updateBusy(false)
                    }
                },
            )
        }

        refreshBtn = action(activity, "刷新") { reloadPlaylists() }.apply { minimumHeight = dp(activity, 40) }
        selectAllBtn = action(activity, "全选") {
            if (busy) return@action
            selectedPids.clear()
            loadedPlaylists.forEach { selectedPids.add(it.persistentId) }
            renderPlaylists()
        }.apply { minimumHeight = dp(activity, 40) }
        clearBtn = action(activity, "清空") {
            if (busy) return@action
            selectedPids.clear()
            renderPlaylists()
        }.apply { minimumHeight = dp(activity, 40) }

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(refreshBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 6) })
            addView(selectAllBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 6) })
            addView(clearBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        body.addView(bar, fullMargin(activity, 10))
        body.addView(listContainer, fullMargin(activity, 8))

        copyBtn = action(activity, "复制文本") {
            if (busy || selectedPids.isEmpty()) {
                if (selectedPids.isEmpty()) statusView.text = "请先点击选择至少 1 个歌单"
                return@action
            }
            updateBusy(true)
            statusView.text = "正在生成文本..."
            val artistFirst = coordinator.playlistExportFormat(activity) ==
                com.tcrrry.playlisttools.PlaylistModels.ExportFormat.TXT_ARTIST_TITLE
            coordinator.copySelectedTxtAsync(
                pids = selectedPids.toList(),
                artistFirst = artistFirst,
                onSuccess = { text, playlistCount, trackCount ->
                    handler.post {
                        if (closed) return@post
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("TcrrryPlaylists", text))
                            statusView.text = "已复制 $playlistCount 个歌单（共 $trackCount 首）到剪贴板"
                            toast(activity, "已复制到剪贴板")
                        } else {
                            statusView.text = "系统剪贴板不可用"
                        }
                        updateBusy(false)
                    }
                },
                onError = { error ->
                    handler.post {
                        if (closed) return@post
                        statusView.text = "复制失败：${error.message ?: error.javaClass.simpleName}"
                        updateBusy(false)
                    }
                },
            )
        }

        fun runExport(merged: Boolean) {
            val fmt = coordinator.playlistExportFormat(activity)
            val destLabel = coordinator.exportLocationDisplayLabel(activity)
            updateBusy(true)
            statusView.text = "正在导出到 $destLabel..."
            coordinator.exportSelectedAsync(
                pids = selectedPids.toList(),
                format = fmt,
                merged = merged,
                appContext = activity.applicationContext,
                onSuccess = { files ->
                    handler.post {
                        if (closed) return@post
                        if (files.isEmpty()) {
                            statusView.text = "未匹配到选中的歌单，请刷新后重试"
                        } else if (files.size == 1) {
                            val r = files[0]
                            val overwriteTag = if (r.overwritten) "（已覆盖旧文件）" else ""
                            statusView.text = "导出成功$overwriteTag：${r.displayPath}（${r.trackCount} 首）"
                        } else {
                            val total = files.sumOf { it.trackCount }
                            val overwrittenCount = files.count { it.overwritten }
                            val overwriteTag = if (overwrittenCount > 0) "（含 $overwrittenCount 个覆盖更新）" else ""
                            statusView.text = "已分开导出 ${files.size} 个文件$overwriteTag（共 $total 首）到 $destLabel"
                        }
                        toast(activity, statusView.text.toString())
                        updateBusy(false)
                    }
                },
                onError = { error ->
                    handler.post {
                        if (closed) return@post
                        statusView.text = "导出失败：${error.message ?: error.javaClass.simpleName}"
                        updateBusy(false)
                    }
                },
            )
        }

        exportBtn = action(activity, "导出选中", emphasized = true) {
            if (busy || selectedPids.isEmpty()) {
                if (selectedPids.isEmpty()) statusView.text = "请先点击选择至少 1 个歌单"
                return@action
            }
            if (selectedPids.size == 1) {
                runExport(merged = false)
                return@action
            }
            val modeCard = card(activity).apply {
                addView(title(activity, "选择导出方式", 20f))
                addView(
                    label(
                        activity,
                        "已选择 ${selectedPids.size} 个歌单（将按各自当前排序导出）",
                        13f,
                        colors.secondary,
                    ),
                    fullMargin(activity, 6),
                )
            }
            lateinit var modeDialog: android.app.AlertDialog
            modeCard.addView(action(activity, "分开导出（每个歌单独立文件）") {
                modeDialog.dismiss()
                runExport(merged = false)
            }, fullMargin(activity, 14))
            modeCard.addView(action(activity, "合并导出（合并为单个文件）", emphasized = true) {
                modeDialog.dismiss()
                runExport(merged = true)
            }, fullMargin(activity, 10))
            modeDialog = bubbleDialog(activity, modeCard, compact = true)
            modeDialog.show()
        }

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(pairedActions(activity, copyBtn, exportBtn), fullMargin(activity, 0))
        }

        val dialog = bubbleDialog(activity, body, footer = footer)
        dialog.setOnDismissListener {
            closed = true
            handler.removeCallbacksAndMessages(null)
        }
        updateSelectionUi()
        reloadPlaylists()
        dialog.show()
    }

    private fun showExportLocationDialog(activity: Activity, onLocationUpdated: () -> Unit) {
        val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity).apply { addView(title(activity, "导出位置", 20f)) }

        val infoCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            background = shape(activity, colors.raised, 12, colors.outline)
        }
        infoCard.addView(label(activity, "当前保存目录", 12f, colors.secondary))
        val pathLabel = title(activity, coordinator.exportLocationDisplayLabel(activity), 14.5f)
        infoCard.addView(pathLabel, fullMargin(activity, 3))
        infoCard.addView(
            label(activity, "默认保存在 Download/${com.tcrrry.playlisttools.PlaylistExporter.DOWNLOAD_SUBDIR}，不会改变原默认习惯", 11.5f, colors.muted),
            fullMargin(activity, 5),
        )
        body.addView(infoCard, fullMargin(activity, 12))

        lateinit var resetBtn: TextView
        fun syncUi() {
            pathLabel.text = coordinator.exportLocationDisplayLabel(activity)
            val custom = coordinator.hasCustomExportLocation(activity)
            resetBtn.visibility = if (custom) View.VISIBLE else View.GONE
        }

        val onPicked: (String?) -> Unit = {
            syncUi()
            onLocationUpdated()
        }

        val hasOem = coordinator.hasOemFileManagerPicker(activity)
        if (hasOem) {
            body.addView(action(activity, "使用系统文件管理选择", emphasized = true) {
                if (!coordinator.launchOemDirectoryPicker(activity, onPicked)) {
                    toast(activity, "无法打开系统文件管理器，请尝试目录授权选择")
                }
            }, fullMargin(activity, 14))
            body.addView(action(activity, "系统目录授权选择（任意文件夹）") {
                if (!coordinator.launchSafDirectoryPicker(activity, null, onPicked)) {
                    toast(activity, "无法打开系统目录选择器")
                }
            }, fullMargin(activity, 8))
        } else {
            body.addView(action(activity, "选择导出文件夹", emphasized = true) {
                if (!coordinator.launchSafDirectoryPicker(activity, null, onPicked)) {
                    toast(activity, "无法打开系统目录选择器")
                }
            }, fullMargin(activity, 14))
        }

        body.addView(action(activity, "在文件管理中打开") {
            if (!coordinator.openExportLocationInFileManager(activity)) {
                toast(activity, "未找到可用的文件管理器")
            }
        }, fullMargin(activity, 8))

        resetBtn = action(activity, "恢复默认位置（Download/TcrrryPlaylists）") {
            coordinator.resetExportLocation(activity)
            syncUi()
            onLocationUpdated()
            toast(activity, "已恢复默认导出位置")
        }
        body.addView(resetBtn, fullMargin(activity, 8))
        syncUi()

        bubbleDialog(activity, body, compact = true).show()
    }

    internal fun showCustomSleepTimerDialog(
        activity: Activity,
        initialMinutes: Int,
        activeRemainingMs: Long,
        onConfirm: (Int) -> Unit,
    ) {
        val colors = SettingsUiTheme.colors(activity)
        val clampedInitial = HorizontalMinuteDialView.clampMinutes(initialMinutes)
        var currentMinutes = clampedInitial

        val body = card(activity).apply {
            addView(title(activity, "自定义睡眠定时", 20f).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        if (activeRemainingMs > 0L) {
            body.addView(
                label(
                    activity,
                    "当前剩余 ${com.tcrrry.playlisttools.HardenedSleepTimer.formatRemaining(activeRemainingMs)}",
                    12.5f,
                    colors.secondary,
                ).apply { gravity = Gravity.CENTER_HORIZONTAL },
                fullMargin(activity, 4),
            )
        }

        val readoutView = title(activity, "$currentMinutes 分钟", 32f).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        body.addView(readoutView, fullMargin(activity, 12))

        fun detailLabel(mins: Int): String =
            HorizontalMinuteDialView.formatDurationDetail(mins).ifEmpty { "左右滑动刻度盘调整时长" }

        val detailView = label(activity, detailLabel(currentMinutes), 12f, colors.secondary).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        body.addView(detailView, fullMargin(activity, 2))

        val dialView = HorizontalMinuteDialView(
            context = activity,
            accentColor = colors.primary,
            primaryTextColor = colors.text,
            secondaryTextColor = colors.secondary,
        ).apply {
            setMinutes(clampedInitial, notify = false)
            onMinutesChanged = { next ->
                currentMinutes = next
                readoutView.text = "$next 分钟"
                detailView.text = detailLabel(next)
            }
        }
        body.addView(
            dialView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 92)).apply {
                topMargin = dp(activity, 10)
            },
        )

        lateinit var dialog: android.app.AlertDialog
        val cancelBtn = action(activity, "取消") { dialog.dismiss() }
        val startBtn = action(activity, "开始定时", emphasized = true) {
            onConfirm(HorizontalMinuteDialView.clampMinutes(currentMinutes))
            dialog.dismiss()
        }
        body.addView(pairedActions(activity, cancelBtn, startBtn), fullMargin(activity, 12))
        dialog = bubbleDialog(activity, body, compact = true)
        dialog.show()
    }

    private fun showCacheSettings(activity: Activity, onChanged: () -> Unit = {}) {
        val storage = com.tcrrry.lyrics.engine.hook.LyricsCacheStorage
        val body = card(activity).apply { addView(title(activity, "歌词缓存", 20f)) }
        val value = title(activity, "", 17f)
        fun capacity(mb: Int) = when (mb) { 0 -> "不保存磁盘缓存"; 1024 -> "缓存上限 · 1 GB"; else -> "缓存上限 · $mb MB" }
        value.text = capacity(storage.limitMb(activity))
        body.addView(value, fullMargin(activity, 16))
        val usage = label(activity, "正在统计缓存", 14f, SettingsUiTheme.colors(activity).secondary)
        val handler = com.tcrrry.lyrics.plugin.PluginHandler()
        val worker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
        fun updateUsage(bytes: Long) {
            usage.text = String.format(Locale.getDefault(), "已使用 %.1f MB", bytes / (1024.0 * 1024.0))
        }
        body.addView(settingsSlider(activity).apply {
            max = storage.MAX_MB / 16
            progress = storage.limitMb(activity) / 16


            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) value.text = capacity(progress * 16) }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    storage.setLimitMb(activity, (bar?.progress ?: 4) * 16)
                    onChanged()
                    worker.execute { val remaining = storage.trim(activity); handler.post { if (!activity.isFinishing) updateUsage(remaining) } }
                }
            })
        }, fullMargin(activity, 10))
        body.addView(usage, fullMargin(activity, 8))
        val details = action(activity, "缓存详情") {
            showCacheDetailDialog(activity) { remaining ->
                if (!activity.isFinishing) {
                    updateUsage(remaining)
                    onChanged()
                }
            }
        }
        body.addView(details, fullMargin(activity, 16))
        val clear = action(activity, "清理歌词缓存") {}
        clear.setOnClickListener {
            clear.isEnabled = false
            worker.execute {
                val remaining = storage.clear(activity)
                com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.clearIndexCache()
                handler.post {
                    if (!activity.isFinishing) {
                        updateUsage(remaining)
                        onChanged()
                        clear.isEnabled = true
                        toast(activity, if (remaining == 0L) "歌词缓存已清理" else "部分缓存未能清理，请稍后重试")
                    }
                }
            }
        }
        body.addView(clear, fullMargin(activity, 10))
        worker.execute { val bytes = storage.bytes(activity); handler.post { if (!activity.isFinishing) updateUsage(bytes) } }
        bubbleDialog(activity, body, compact = true).apply { setOnDismissListener { worker.shutdown(); onChanged() } }.show()
    }

    private fun maybeShowFirstRunGuide(activity: Activity, parent: View) {
        if (activity.pluginPreferences(GUIDE_PREFS, Context.MODE_PRIVATE).getBoolean("completed", false)) return
        parent.post {
            if (parent.isAttachedToWindow && !activity.isFinishing &&
                com.tcrrry.lyrics.plugin.PluginLifetime.alive && activeGuide == null &&
                !activity.pluginPreferences(GUIDE_PREFS, Context.MODE_PRIVATE).getBoolean("completed", false)) {
                SettingsSurfaceContext.from(parent) { showOperationGuide(activity, required = true) }
            }
        }
    }

    internal fun showOperationGuide(activity: Activity, required: Boolean) {
        activeGuide?.takeIf { it.isShowing }?.let { return }
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, "操作说明", 20f))
        val steps = listOf(
            Triple("歌词源入口", "播放页的歌词源菜单", "红框内是歌词源入口，名称随来源变化；以下三页介绍单击、双击和长按。"),
            Triple("单击", "切换歌词源", "播放页单击歌词源按钮，按顺序尝试可用来源；当前来源没有结果时会继续尝试。"),
            Triple("双击", "换一个匹配", "播放页双击歌词源按钮，在当前来源寻找另一条匹配记录。"),
            Triple("长按", "打开歌词设置", "播放页长按歌词源按钮，进入这里查看匹配信息、选源和调整偏移。"),
        )
        val pages = android.widget.ViewFlipper(activity).apply {
            minimumHeight = dp(activity, 190)
            measureAllChildren = true
        }
        steps.forEachIndexed { index, (gesture, heading, description) ->
            pages.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(activity, 20), 0, dp(activity, 14))
                if (index == 0) {
                    addView(title(activity, heading, 16f))
                    addView(GuideSourceMenuIllustration(activity), LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 210)).apply { topMargin = dp(activity, 8) })
                } else {
                    addView(label(activity, gesture, 28f, colors.primary).apply {
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    })
                    addView(title(activity, heading, 19f), fullMargin(activity, 13))
                }
                addView(label(activity, description, 14f, colors.secondary), fullMargin(activity, 9))
            })
        }
        body.addView(pages, fullMargin(activity, 6))
        val progress = label(activity, "1 / ${steps.size}", 13f, colors.secondary).apply { gravity = Gravity.CENTER }
        body.addView(progress)
        val controls = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val previous = action(activity, "上一页") {}
        val next = action(activity, "下一页", emphasized = true) {}
        controls.addView(previous, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        controls.addView(next, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(activity, 8) })
        body.addView(controls, fullMargin(activity, 18))
        val dialog = bubbleDialog(activity, body, outsideCancelable = !required, compact = true).apply {
            setCancelable(!required)
            setCanceledOnTouchOutside(!required)
            setOnDismissListener { if (activeGuide === this) activeGuide = null }
        }
        fun move(to: Int) {
            val target = to.coerceIn(0, steps.lastIndex)
            if (target != pages.displayedChild) {
                val direction = if (target > pages.displayedChild) 1f else -1f
                for (index in 0 until pages.childCount) pages.getChildAt(index).clearAnimation()
                val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
                pages.inAnimation = if (animate) guidePageAnimation(entering = true, direction) else null
                pages.outAnimation = if (animate) guidePageAnimation(entering = false, direction) else null
                pages.displayedChild = target
            }
            progress.text = "${pages.displayedChild + 1} / ${steps.size}"
            previous.visibility = if (pages.displayedChild == 0) View.INVISIBLE else View.VISIBLE
            previous.isEnabled = pages.displayedChild > 0
            next.text = if (pages.displayedChild == steps.lastIndex) {
                if (required) "开始使用" else "关闭"
            } else "下一页"
        }
        previous.setOnClickListener { move(pages.displayedChild - 1) }
        next.setOnClickListener {
            if (pages.displayedChild == steps.lastIndex) {
                if (required) activity.pluginPreferences(GUIDE_PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean("completed", true).apply()
                dialog.dismiss()
            } else move(pages.displayedChild + 1)
        }
        var downX = 0f
        var downY = 0f
        pages.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.x - downX) > kotlin.math.abs(event.y - downY))
                        pages.parent.requestDisallowInterceptTouchEvent(true)
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = event.x - downX
                    if (kotlin.math.abs(dx) >= dp(activity, 55) &&
                        kotlin.math.abs(dx) > kotlin.math.abs(event.y - downY))
                        move(pages.displayedChild + if (dx < 0) 1 else -1)
                    pages.parent.requestDisallowInterceptTouchEvent(false)
                }
                android.view.MotionEvent.ACTION_CANCEL -> pages.parent.requestDisallowInterceptTouchEvent(false)
            }
            true
        }
        move(0)
        activeGuide = dialog
        dialog.show()
    }

    private fun guidePageAnimation(entering: Boolean, direction: Float) =
        android.view.animation.AnimationSet(true).apply {
            duration = 240L
            interpolator = android.view.animation.PathInterpolator(.2f, .8f, .2f, 1f)
            addAnimation(android.view.animation.AlphaAnimation(if (entering) 0f else 1f, if (entering) 1f else 0f))
            addAnimation(android.view.animation.TranslateAnimation(
                android.view.animation.Animation.RELATIVE_TO_PARENT, if (entering) direction * .12f else 0f,
                android.view.animation.Animation.RELATIVE_TO_PARENT, if (entering) 0f else -direction * .12f,
                android.view.animation.Animation.RELATIVE_TO_PARENT, 0f,
                android.view.animation.Animation.RELATIVE_TO_PARENT, 0f))
        }

    /** Our glow controls live here, separate from the upstream AM++ page. */
    internal fun glowSettingsCard(activity: Activity, settings: ModuleSettings,
        onSettingsChanged: (ModuleSettings) -> Unit, refreshPage: () -> Unit, songId: Long = 0L): LinearLayout {
        var current = settings
        fun save(next: ModuleSettings) { current = next; onSettingsChanged(next) }
        return card(activity).apply {
            addView(title(activity, "歌词辉光增强", 18f))
            addView(label(activity, "逐字歌词中，灵敏度越高，越短的音也能触发辉光。松手后生效，不改变逐字时间。AM++ 轻量模式会关闭动画。",
                12f, SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 5))
            val value = label(activity, "辉光灵敏度：${current.lyricGlowSensitivity}%", 14f, SettingsUiTheme.colors(activity).text)
            addView(value, fullMargin(activity, 12))
            val sensitivity = settingsSlider(activity).apply {
                max = ModuleSettings.MAX_LYRIC_GLOW_SENSITIVITY - ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY
                progress = current.lyricGlowSensitivity.coerceIn(ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY, ModuleSettings.MAX_LYRIC_GLOW_SENSITIVITY) - ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY
                contentDescription = "辉光灵敏度"
                var dragging = false



                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                        value.text = "辉光灵敏度：${progress + ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY}%"
                        if (fromUser && !dragging) save(current.copy(lyricGlowSensitivity = progress + ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY))
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) { dragging = true }
                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        dragging = false
                        if (bar != null) save(current.copy(lyricGlowSensitivity = bar.progress + ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY))
                    }
                })
            }
            addView(sensitivity, fullMargin(activity, 4))
            addView(label(activity, "50%～500%，越高越容易触发；100% 保留默认门槛。", 12f,
                SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 4))
            addView(action(activity, "恢复默认灵敏度") {
                save(current.copy(lyricGlowSensitivity = 100))
                sensitivity.progress = 100 - ModuleSettings.MIN_LYRIC_GLOW_SENSITIVITY
                refreshPage()
            }, fullMargin(activity, 8))
            val position = action(activity, "辉光触发位置：${current.lyricGlowPosition.displayName}") {}
            position.setOnClickListener { clicked -> SettingsDialogMotion.from(clicked) {
                val choices = com.tcrrry.lyrics.engine.model.LyricGlowPosition.entries
                val body = card(activity).apply { addView(title(activity, "辉光触发位置", 20f)) }
                val picker = bubbleDialog(activity, body, compact = true)
                choices.forEach { choice ->
                    body.addView(action(activity, choice.displayName, emphasized = choice == current.lyricGlowPosition) {
                        save(current.copy(lyricGlowPosition = choice))
                        position.text = "辉光触发位置：${choice.displayName}"
                        picker.dismiss()
                    }, fullMargin(activity, 9))
                }
                picker.show()
            } }
            addView(position, fullMargin(activity, 8))
            addView(label(activity, "句尾优先会减少句中触发；仅句尾按歌词位置判断，不识别人声。", 12f,
                SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 7))
            val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
            addView(binaryChoice(activity, "短单元平滑", policy.smoothShortUnits(activity)) { enabled ->
                policy.update(activity, smooth = enabled)
                if (songId > 0L) CurrentLyricsSourceStatus.refreshSilently(songId)
                refreshPage()
            }, fullMargin(activity, 14))
            addView(label(activity, "默认开启。合并同句内相邻、少于 100ms 的单元，保留完整时间范围。原文不跨英文单词空格；突出发音时，相邻短读音可共用一次高亮。", 12f,
                SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 7))
        }
    }

    /** Persist user input before asynchronous status updates can rebuild the page. */
    internal fun offsetSlider(activity: Activity, id: Long, source: String?, value: TextView,
        tracking: (Boolean) -> Unit = {}): SeekBar {
        val offset = source?.let { CurrentLyricsSourceStatus.offsetMs(activity, id, it) } ?: 0
        val bar = settingsSlider(activity)
        val applyOffset = Runnable {
            if (source == null || id <= 0L) return@Runnable
            CurrentLyricsSourceStatus.refreshSilently(id)
        }
        return bar.apply {
            max = 100
            progress = offset / 100 + 50



            isEnabled = id > 0L && source in LyricsSourceMenuPolicy.thirdPartySources
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val next = (progress - 50) * 100
                    value.text = formatOffset(next)
                    if (fromUser && source != null) {
                        CurrentLyricsSourceStatus.selectSource(activity, id, source)
                        CurrentLyricsSourceStatus.setOffsetMs(activity, id, source, next)
                        removeCallbacks(applyOffset)
                        postDelayed(applyOffset, 250L)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { tracking(true) }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    tracking(false)
                    removeCallbacks(applyOffset)
                    applyOffset.run()
                }
            })
        }
    }

    internal data class HomeSourceCardSummary(
        val sourceName: String,
        val isWordTimed: Boolean,
        val translations: List<String>,
        val pronunciations: List<String>,
    )

    internal fun resolveHomeSourceCardSummary(
        context: Context,
        songId: Long,
        desc: String,
    ): HomeSourceCardSummary {
        if (songId <= 0L) {
            return HomeSourceCardSummary("暂无播放歌曲", false, emptyList(), emptyList())
        }
        val applied = CurrentLyricsSourceStatus.appliedSource(context, songId)
        val rawDoc = CurrentLyricsSourceStatus.activeDocument(songId)
        val normDoc = rawDoc?.let(com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins::normalizeForAuxiliaryPipeline)
        val presentation = rawDoc?.let(com.tcrrry.lyrics.engine.lyrics.DesktopLyricsPresentation::fromTtml)
        val effectiveApplied = if (
            LyricsSourceMenuPolicy.provider(applied) == LyricsSourceMenuPolicy.AMPP &&
            presentation?.source in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES &&
            normDoc != null &&
            com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.read(normDoc)?.translation?.none { it == "native" || it.startsWith("ampp:") } != false
        ) {
            "desktop-lyrics:${presentation!!.source}"
        } else {
            applied
        }
        val primaryPlatform = effectiveApplied?.takeIf { it.startsWith("desktop-lyrics:") }
            ?.substringAfter(':')
            ?.takeIf { it in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES }
        val sourceName = when {
            effectiveApplied?.startsWith("desktop-lyrics:") == true -> effectiveApplied.substringAfter(':')
            effectiveApplied != null -> LyricsSourceMenuPolicy.caption(effectiveApplied)
            else -> desc.ifBlank { "尚未装入" }
        }
        // Always derive word-timed status strictly from the actual active document when present,
        // avoiding stale `desc` badges from an earlier source or mismatched host snapshot.
        val isWordTimed = if (normDoc != null) {
            com.tcrrry.lyrics.engine.hook.TtmlTimingPolicy.isWord(normDoc)
        } else {
            desc.contains("逐字")
        }
        val rawOrigins = rawDoc?.let(com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins::read)
            ?: normDoc?.let(com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins::read)
        val order = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(context)

        val appliedCaption = effectiveApplied?.takeIf {
            LyricsSourceMenuPolicy.provider(it) == LyricsSourceMenuPolicy.AMPP
        }?.let(LyricsSourceMenuPolicy::caption) ?: LyricsSourceMenuPolicy.AMPP
        fun amppLabelForTag(tag: String): String =
            com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.amppOriginCaption(tag, applied) ?: appliedCaption
        fun addDescAmppLabels(target: MutableSet<String>, suffix: String) {
            if ("原生$suffix" in desc) target += "AM++ · 原生"
            if ("AM-Lyrics $suffix" in desc || "AM-Lyrics$suffix" in desc) target += "AM++ · AM-Lyrics"
            if ("AMLL TTML 库 $suffix" in desc || "AMLL TTML 库$suffix" in desc) target += "AM++ · AMLL TTML 库"
            if ("Lunabeat $suffix" in desc || "Lunabeat$suffix" in desc) target += "AM++ · Lunabeat"
            if ("歌词库$suffix" in desc || "AM++ $suffix" in desc) {
                if (target.none { it.startsWith("AM++") }) {
                    target += appliedCaption
                }
            }
        }

        val transItems = linkedSetOf<String>()
        val hasDocTrans = normDoc != null &&
            com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.subtitleValues(normDoc, pronunciation = false)
                .values.any { it.isNotBlank() }
        if (hasDocTrans) {
            val transTags = rawOrigins?.translation.orEmpty()
            if (transTags.isNotEmpty()) {
                transTags.forEach { tag ->
                    when {
                        tag in setOf("native", "author", "custom", LyricsSourceMenuPolicy.AMPP) || tag.startsWith("ampp:") ->
                            transItems += amppLabelForTag(tag)
                        tag in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES ->
                            transItems += tag
                        tag == "source" ->
                            transItems += (presentation?.source?.takeIf {
                                it in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES
                            } ?: primaryPlatform ?: appliedCaption)
                        tag == "api" -> transItems += "API"
                        tag == "offline" -> transItems += "机翻"
                    }
                }
            } else if (presentation != null) {
                val ownOwner = presentation.source.takeIf {
                    it in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES
                } ?: primaryPlatform ?: appliedCaption
                if (presentation.platformTranslation) transItems += ownOwner
                if (presentation.apiTranslation) transItems += "API"
                if (presentation.offlineTranslation) transItems += "机翻"
            } else {
                transItems += (primaryPlatform ?: appliedCaption)
            }
        }
        for (plat in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES) {
            if ("$plat 译文" in desc) transItems += plat
        }
        addDescAmppLabels(transItems, "译文")
        if ("自带译文" in desc || "来源自带译文" in desc) {
            transItems += (primaryPlatform ?: appliedCaption)
        }
        if ("API 译文" in desc || "api译" in desc) transItems += "API"
        if ("机翻译文" in desc || "离线机翻" in desc) transItems += "机翻"

        val orderedTrans = transItems.sortedBy { item ->
            val orderKey = if (item.startsWith("AM++")) LyricsSourceMenuPolicy.AMPP else item
            when (orderKey) {
                in order -> order.indexOf(orderKey)
                "API" -> 100
                "机翻" -> 200
                else -> 50
            }
        }

        val pronItems = linkedSetOf<String>()
        val hasDocPron = normDoc != null &&
            com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.subtitleValues(normDoc, pronunciation = true)
                .values.any { it.isNotBlank() }
        if (hasDocPron) {
            val pronTags = rawOrigins?.pronunciation.orEmpty()
            if (pronTags.isNotEmpty()) {
                pronTags.forEach { tag ->
                    when {
                        tag in setOf("native", "author", "custom", LyricsSourceMenuPolicy.AMPP) || tag.startsWith("ampp:") ->
                            pronItems += amppLabelForTag(tag)
                        tag in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES ->
                            pronItems += tag
                        tag == "source" ->
                            pronItems += (presentation?.source?.takeIf {
                                it in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES
                            } ?: primaryPlatform ?: appliedCaption)
                        tag == "dictionary" -> pronItems += "离线注音"
                    }
                }
            } else if (presentation != null) {
                val ownOwner = presentation.source.takeIf {
                    it in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES
                } ?: primaryPlatform ?: appliedCaption
                if (presentation.nativePronunciation) pronItems += ownOwner
                if (presentation.offlinePronunciation) pronItems += "离线注音"
                if (!presentation.nativePronunciation && !presentation.offlinePronunciation && presentation.pronunciation) {
                    pronItems += ownOwner
                }
            } else {
                pronItems += (primaryPlatform ?: appliedCaption)
            }
        }
        for (plat in com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.PLATFORM_SOURCES) {
            if ("$plat 发音" in desc) pronItems += plat
        }
        addDescAmppLabels(pronItems, "发音")
        if ("自带发音" in desc || "来源自带发音" in desc) {
            pronItems += (primaryPlatform ?: appliedCaption)
        }
        if ("离线注音" in desc || "机翻发音" in desc) pronItems += "离线注音"

        val orderedPron = pronItems.sortedBy { item ->
            val orderKey = if (item.startsWith("AM++")) LyricsSourceMenuPolicy.AMPP else item
            when (orderKey) {
                in order -> order.indexOf(orderKey)
                "离线注音" -> 200
                else -> 50
            }
        }

        return HomeSourceCardSummary(
            sourceName = sourceName,
            isWordTimed = isWordTimed,
            translations = orderedTrans,
            pronunciations = orderedPron,
        )
    }

    /** Keep the complete source visible through framed tags ([源]/[译]/[音]), or wrap when expanded. */
    internal fun sourceStatusLabel(
        activity: Activity,
        description: () -> String,
        expanded: Boolean = false,
        songId: Long = 0L,
        open: (() -> Unit)? = null,
    ): View = LinearLayout(activity).apply {
            val colors = SettingsUiTheme.colors(activity)
            val initialDesc = description()
            if (expanded) {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 48)
                setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                background = android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(colors.outline),
                    shape(activity, colors.selected, 12, colors.primary),
                    shape(activity, android.graphics.Color.WHITE, 12, android.graphics.Color.WHITE),
                )
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = true)
                val fullText = label(activity, initialDesc, 14f, colors.primary).apply {
                    setSingleLine(false)
                    ellipsize = null
                    setLineSpacing(dp(activity, 3).toFloat(), 1f)
                }
                addView(fullText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val arrow = label(activity, "›", 24f, colors.primary).apply { gravity = Gravity.CENTER }
                if (open != null) addView(arrow, LinearLayout.LayoutParams(dp(activity, 28), dp(activity, 32)))
                contentDescription = initialDesc
                isClickable = open != null
                isLongClickable = false
                isFocusable = open != null
                isSoundEffectsEnabled = false
                isHapticFeedbackEnabled = false
                if (open != null) setOnClickListener { SettingsDialogMotion.from(it, open) }
                val container = this
                val update = object : Runnable {
                    override fun run() {
                        if (!container.isAttachedToWindow) return
                        val next = description()
                        if (fullText.text.toString() != next) {
                            fullText.text = next
                            container.contentDescription = next
                        }
                        container.postDelayed(this, 500L)
                    }
                }
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        container.post(update)
                    }
                    override fun onViewDetachedFromWindow(v: View) {
                        container.removeCallbacks(update)
                    }
                })
                return@apply
            }

            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(activity, if (open != null) 88 else 78)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, if (open != null) 10 else 14), dp(activity, 12))
            val entryFill = if (colors.dark) 0x2EE8345C else colors.selected
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(colors.outline),
                shape(activity, entryFill, 16, colors.primary),
                shape(activity, android.graphics.Color.WHITE, 16, android.graphics.Color.WHITE),
            )
            SettingsGlassMaterial.mark(
                this,
                if (open != null) SettingsGlassKind.Button else SettingsGlassKind.Card,
                accent = true,
            )

            fun framedTag(caption: String, accent: Boolean): TextView {
                val tc = if (accent) colors.primary else colors.secondary
                val bg = if (accent) {
                    (colors.primary and 0x00FFFFFF) or (0x22 shl 24)
                } else if (colors.dark) 0x22FFFFFF else 0x10000000
                val st = if (accent) {
                    (colors.primary and 0x00FFFFFF) or (0x7A shl 24)
                } else if (colors.dark) 0x48FFFFFF else 0x33000000
                return TextView(activity).apply {
                    this.text = caption
                    textSize = 11f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    minWidth = dp(activity, 24)
                    setTextColor(tc)
                    setPadding(dp(activity, 6), dp(activity, 2), dp(activity, 6), dp(activity, 2))
                    background = shape(activity, bg, 6, st)
                }
            }

            val rowsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            fun renderStructuredRows(summary: HomeSourceCardSummary) {
                rowsBox.removeAllViews()
                val row1 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(framedTag("源", accent = false))
                    addView(
                        TextView(activity).apply {
                            text = summary.sourceName
                            textSize = 14.5f
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            setTextColor(colors.text)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(
                            if (summary.isWordTimed) ViewGroup.LayoutParams.WRAP_CONTENT else 0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            if (summary.isWordTimed) 0f else 1f,
                        ).apply {
                            marginStart = dp(activity, 8)
                        },
                    )
                    if (summary.isWordTimed) {
                        addView(
                            framedTag("逐字", accent = true),
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) },
                        )
                    }
                }
                rowsBox.addView(row1)

                val transText = summary.translations.joinToString(" · ").ifEmpty { "无" }
                val row2 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(framedTag("译", accent = false))
                    addView(
                        TextView(activity).apply {
                            text = transText
                            textSize = 12.5f
                            setTextColor(if (summary.translations.isNotEmpty()) colors.text else colors.muted)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(activity, 8)
                        },
                    )
                }
                rowsBox.addView(row2, fullMargin(activity, 7))

                val pronText = summary.pronunciations.joinToString(" · ").ifEmpty { "无" }
                val row3 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(framedTag("音", accent = false))
                    addView(
                        TextView(activity).apply {
                            text = pronText
                            textSize = 12.5f
                            setTextColor(if (summary.pronunciations.isNotEmpty()) colors.text else colors.muted)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(activity, 8)
                        },
                    )
                }
                rowsBox.addView(row3, fullMargin(activity, 6))
            }

            var lastDesc = initialDesc
            var lastDocHash = CurrentLyricsSourceStatus.activeDocument(songId)?.hashCode() ?: 0
            var lastOrderKey = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(activity).joinToString(">")
            var lastSummary = resolveHomeSourceCardSummary(activity, songId, initialDesc)
            renderStructuredRows(lastSummary)
            addView(rowsBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val arrow = label(activity, "›", 24f, colors.primary).apply { gravity = Gravity.CENTER }
            if (open != null) {
                addView(arrow, LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 32)).apply {
                    marginStart = dp(activity, 4)
                })
            }
            contentDescription = initialDesc
            isClickable = open != null
            isLongClickable = false
            isFocusable = open != null
            isSoundEffectsEnabled = false
            isHapticFeedbackEnabled = false
            if (open != null) setOnClickListener { SettingsDialogMotion.from(it, open) }
            val label = this
            val update = object : Runnable {
                override fun run() {
                    if (!label.isAttachedToWindow) return
                    val nextDesc = description()
                    val nextDocHash = CurrentLyricsSourceStatus.activeDocument(songId)?.hashCode() ?: 0
                    val nextOrderKey = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(activity).joinToString(">")
                    if (nextDesc != lastDesc || nextDocHash != lastDocHash || nextOrderKey != lastOrderKey) {
                        lastDesc = nextDesc
                        lastDocHash = nextDocHash
                        lastOrderKey = nextOrderKey
                        val nextSummary = resolveHomeSourceCardSummary(activity, songId, nextDesc)
                        if (nextSummary != lastSummary) {
                            lastSummary = nextSummary
                            renderStructuredRows(nextSummary)
                        }
                        label.contentDescription = nextDesc
                    }
                    label.postDelayed(this, 500L)
                }
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    label.post(update)
                    if (open != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        arrow.animate().translationX(dp(activity, 4).toFloat()).setStartDelay(650L)
                            .setDuration(450L).withEndAction {
                                arrow.animate().translationX(0f).setStartDelay(0L).setDuration(450L).start()
                            }.start()
                    }
                }
                override fun onViewDetachedFromWindow(v: View) {
                    label.removeCallbacks(update)
                    arrow.animate().cancel()
                }
            })
        }

    internal fun prepareRenderPresentation(parent: LinearLayout) {
        parent.animate().cancel()
        parent.alpha = 1f
        parent.translationY = 0f
    }

    private fun renderTranslationSettings(
        activity: Activity,
        parent: LinearLayout,
        id: Long,
        refreshPage: () -> Unit,
    ) {
        val prefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val modes = listOf("off", "offline", "api")
        val mode = prefs.getString("mode", "off") ?: "off"
        parent.addView(title(activity, "补充翻译", 17f), fullMargin(activity, 16))
        val details = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        lateinit var refreshDetails: () -> Unit
        refreshDetails = {
            details.removeAllViews()
            when (prefs.getString("mode", "off")) {
                "offline" -> renderOfflineControls(activity, details, id)
                "api" -> renderApiControls(activity, details, id, refreshDetails)
            }
            CurrentLyricsSourceStatus.translationStatus(activity, id).takeIf(String::isNotBlank)?.let { status ->
                details.addView(label(activity, status, 12f, SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 12))
            }
        }
        parent.addView(SettingsSegmentedControl(activity, "补充翻译", listOf("关闭", "离线机翻", "自定义 API"),
            modes.indexOf(mode).coerceAtLeast(0)) { index ->
            prefs.edit().putString("mode", modes[index]).apply()
            CurrentLyricsSourceStatus.refresh(id)
            refreshPage(); refreshDetails()
        }.apply { inlineGlass = true }, fullMargin(activity, 12))
        parent.addView(details, fullMargin(activity, 4))
        refreshDetails()
    }

    private fun renderApiControls(activity: Activity, card: LinearLayout, id: Long, refreshPage: () -> Unit) {
        val prefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val profile = TranslationApiProfiles.find(activity, prefs.getString("active_api_profile", null))
        card.addView(action(activity, "${profile.label}  ⌄") {
            showApiProfilePicker(activity, id, refreshPage)
        }, fullMargin(activity, 12))
        val endpoint = field(activity, "HTTPS 服务地址", prefs.getString(TranslationApiProfiles.endpointKey(profile.id), profile.defaultEndpoint).orEmpty())
        val model = field(activity, "模型名称", prefs.getString(TranslationApiProfiles.modelKey(profile.id), profile.defaultModel).orEmpty())
        val secret = SecretStorage(activity, profile.id)
        val key = field(activity, if (secret.read().isBlank()) "API Key" else "API Key 已保存，留空表示不更改", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        listOf(endpoint, model, key).forEach { card.addView(it, fullMargin(activity, 8)) }
        val status = label(activity, "", 12f, SettingsUiTheme.colors(activity).secondary)
        card.addView(action(activity, "保存并验证连接", emphasized = true) {
            val address = endpoint.text.toString().trim()
            val modelName = model.text.toString().trim()
            if (!address.startsWith("https://") || modelName.isBlank()) {
                status.text = "请填写 HTTPS 地址和模型名称"
                return@action
            }
            val newKey = key.text.toString().trim()
            runCatching { if (newKey.isNotBlank()) secret.save(newKey) }
                .onFailure { status.text = "密钥保存失败：${it.message.orEmpty().take(80)}"; return@action }
            val savedKey = if (newKey.isNotBlank()) newKey else secret.read()
            if (savedKey.isBlank()) { status.text = "请填写 API Key"; return@action }
            prefs.edit().putString("active_api_profile", profile.id)
                .putString(TranslationApiProfiles.endpointKey(profile.id), address)
                .putString(TranslationApiProfiles.modelKey(profile.id), modelName).apply()
            key.setText("")
            status.text = "正在验证翻译服务…"
            com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor().execute {
                val outcome = runCatching { SupplementTranslation(activity.applicationContext).testApi(address, modelName, savedKey) }
                activity.runOnUiThread {
                    if (!activity.isFinishing && com.tcrrry.lyrics.plugin.PluginLifetime.alive) {
                        status.text = outcome.fold(
                            onSuccess = { "连接成功 · 测试译文：$it" },
                            onFailure = { "连接失败：${it.message.orEmpty().take(150)}" },
                        )
                        if (outcome.isSuccess) CurrentLyricsSourceStatus.refresh(id)
                    }
                }
            }
        }, fullMargin(activity, 10))
        card.addView(action(activity, "删除当前 API Key") {
            showConfirmation(activity, "删除 API Key", "删除当前服务的本机密钥？地址和模型会保留。") {
                secret.save("")
                key.setText("")
                status.text = "已删除当前服务的密钥"
            }
        }, fullMargin(activity, 8))
        card.addView(action(activity, "管理当前 API 配置") {
            showApiProfileManagement(activity, profile.id, refreshPage)
        }, fullMargin(activity, 8))
        card.addView(status, fullMargin(activity, 8))
    }

    private fun showApiProfileManagement(activity: Activity, profileId: String, refreshPage: () -> Unit) {
        val profile = TranslationApiProfiles.find(activity, profileId)
        val body = card(activity)
        body.addView(title(activity, profile.label, 19f))
        val dialog = bubbleDialog(activity, body, compact = true)
        body.addView(action(activity, "重命名") {
            dialog.dismiss()
            showTextPrompt(activity, "重命名 API 服务", profile.label) { name ->
                TranslationApiProfiles.rename(activity, profileId, name)
                refreshPage()
            }
        }, fullMargin(activity, 10))
        body.addView(action(activity, "删除此服务及其密钥") {
            dialog.dismiss()
            showConfirmation(activity, "删除 API 配置", "将删除 ${profile.label} 的地址、模型和本机密钥。") {
                TranslationApiProfiles.remove(activity, profileId)
                refreshPage()
            }
        }, fullMargin(activity, 8))
        dialog.show()
    }

    private fun showApiProfilePicker(activity: Activity, id: Long, refreshPage: () -> Unit) {
        val body = card(activity)
        body.addView(title(activity, "选择翻译 API", 19f))
        val prefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
        val dialog = bubbleDialog(activity, body, compact = true)
        TranslationApiProfiles.all(activity).forEach { profile ->
            body.addView(action(activity, profile.label,
                emphasized = prefs.getString("active_api_profile", null) == profile.id) {
                prefs.edit().putString("active_api_profile", profile.id).apply()
                dialog.dismiss()
                refreshPage()
            }, fullMargin(activity, 8))
        }
        body.addView(action(activity, "＋ 添加自定义 API") {
            dialog.dismiss()
            showTextPrompt(activity, "添加 API 服务", "") { name ->
                val added = TranslationApiProfiles.add(activity, name)
                prefs.edit().putString("active_api_profile", added.id).apply()
                refreshPage()
            }
        }, fullMargin(activity, 10))
        dialog.show()
    }

    private fun renderOfflineControls(activity: Activity, card: LinearLayout, id: Long) {
        val backend = com.tcrrry.lyrics.plugin.EmbeddedOfflineModels.find(activity)
        if(backend==null) {
            card.addView(label(activity,"请导入并启用「Tcrrry 离线翻译」插件",12f,SettingsUiTheme.colors(activity).secondary),fullMargin(activity,8))
            return
        }
        val panel=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        card.addView(panel,fullMargin(activity,4))
        renderOfflinePanel(activity,panel,panel,backend)
    }

    private fun field(activity: Activity, hint: String, value: String = "") = EditText(activity).apply {
        this.hint = hint
        setText(value)
        setTextColor(SettingsUiTheme.colors(activity).text)
        setHintTextColor(SettingsUiTheme.colors(activity).muted)
        textSize = 14f
        setSingleLine(true)
        isFocusableInTouchMode = true
        showSoftInputOnFocus = true
        setOnClickListener {
            requestFocus()
            post { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
        }
        setPadding(dp(activity, 14), dp(activity, 9), dp(activity, 14), dp(activity, 9))
        background = shape(activity, SettingsUiTheme.colors(activity).raised, 12, SettingsUiTheme.colors(activity).outline)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Field)
    }

    internal fun showLanguageSearch(activity: Activity, codes: List<String>, selected: String, choose: (String) -> Unit) {
        val body = card(activity).apply { addView(title(activity, "选择原语言", 20f)) }
        val input = field(activity, "搜索语言、English 或代码")
        input.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        body.addView(input, fullMargin(activity, 12))
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(results, fullMargin(activity, 8))
        val dialog = bubbleDialog(activity, body, compact = true, fixedHeight = true)
        fun render(query: String) {
            results.removeAllViews()
            val matches = LanguageSearchPolicy.filter(codes, query)
            if (matches.isEmpty()) results.addView(label(activity, "未找到匹配语言", 14f, SettingsUiTheme.colors(activity).secondary))
            matches.forEach { code ->
                val name = if (code == "auto") "自动判断" else Locale.forLanguageTag(code).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)
                results.addView(action(activity, if (code == "auto") name else "$name · $code", emphasized = code == selected) {
                    dialog.dismiss(); choose(code)
                }, fullMargin(activity, 8))
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render(s.toString()) }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        render("")
        dialog.show()
    }

    internal fun showOfflineModelManager(activity: Activity, backend: com.tcrrry.lyrics.plugin.OfflineModelBackend) {
        showOfflineDownloads(activity, backend)
    }

    private fun languageName(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)
    private fun orderedModels(models: Set<String>) = models.sortedWith(compareBy<String> {
        when(it) { "zh" -> 0;"en" -> 1;else -> 2 }
    }.thenBy { languageName(it) })

    internal fun showOfflineDownloads(activity: Activity, backend: com.tcrrry.lyrics.plugin.OfflineModelBackend, changed: () -> Unit = {}) {
        val body = card(activity).apply { addView(title(activity, "离线翻译", 20f)) }
        val footer=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(activity,18),dp(activity,6),dp(activity,18),dp(activity,12)) }
        val dialog=bubbleDialog(activity,body,footer,compact=true)
        renderOfflinePanel(activity,body,footer,backend,changed)
        footer.addView(action(activity,"关闭") { dialog.dismiss() },fullMargin(activity,8))
        dialog.show()
    }

    internal fun renderOfflinePanel(activity: Activity, body: LinearLayout, footer: LinearLayout,
        backend: com.tcrrry.lyrics.plugin.OfflineModelBackend, changed: () -> Unit = {}) {
        val input = field(activity, "搜索语言、English 或代码").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT
        }
        body.addView(input, fullMargin(activity, 12))
        body.addView(label(activity, "下载语言包需要开启代理；下载完成后可离线使用。", 12f,
            SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 8))
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val languagesList=android.widget.ScrollView(activity).apply { addView(rows);isVerticalScrollBarEnabled=false }
        val bar = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max=100;visibility=View.GONE;progressTintList=ColorStateList.valueOf(SettingsUiTheme.colors(activity).primary)
        }
        body.addView(bar,fullMargin(activity,10))
        val status=label(activity,"正在读取语言状态…",13f,SettingsUiTheme.colors(activity).secondary)
        body.addView(status,fullMargin(activity,8))
        body.addView(languagesList,LinearLayout.LayoutParams(-1,dp(activity,176)).apply { topMargin=dp(activity,8) })
        var busy=true;var connected=false;var installed=emptySet<String>()
        fun active()=body.isAttachedToWindow && !activity.isDestroyed && !activity.isFinishing && com.tcrrry.lyrics.plugin.PluginLifetime.alive
        lateinit var render: () -> Unit
        fun refresh(message: String?=null) {
            backend.query { models,error -> com.tcrrry.lyrics.plugin.PluginHandler().post {
                if(!active()) return@post
                busy=false;connected=models!=null
                if(models!=null) installed=models
                status.text=if(models==null) "请导入并启用「Tcrrry 离线翻译」插件后重开宿主" else error ?: message ?: "搜索需要下载的语言"
                bar.visibility=View.GONE;render()
            } }
        }
        render = {
            rows.removeAllViews()
            val matches=if(input.text.isBlank()) emptyList() else LanguageSearchPolicy.filter(backend.languages.filterNot { it in setOf("en","zh") },input.text.toString())
            languagesList.visibility=if(input.text.isBlank()) View.GONE else View.VISIBLE
            languagesList.layoutParams.height=dp(activity,(matches.size*56).coerceIn(52,176))
            languagesList.requestLayout()
            if(input.text.isNotBlank() && matches.isEmpty()) rows.addView(label(activity,"未找到匹配语言",14f,SettingsUiTheme.colors(activity).secondary))
            matches.forEach { code ->
                val ready=code in installed
                val description=if(ready) "已下载" else "下载"
                val row=action(activity,"${languageName(code)} · $description") {
                    if(busy || !connected || code in setOf("en","zh") || code in installed) return@action
                    busy=true;status.text="正在准备下载${languageName(code)}…";bar.visibility=View.VISIBLE;bar.isIndeterminate=true;render()
                    backend.download(code, { progress -> com.tcrrry.lyrics.plugin.PluginHandler().post {
                        if(!active()) return@post
                        val percent=progress.getInt("percent",-1)
                        bar.isIndeterminate=percent<0
                        if(percent>=0) bar.progress=percent
                        status.text=progress.getString("message") ?: "正在下载${languageName(code)}…"
                    } }) { error -> com.tcrrry.lyrics.plugin.PluginHandler().post {
                        if(!active()) return@post
                        if(error!=null) { busy=false;bar.visibility=View.GONE;status.text=error;render() }
                        else { refresh("${languageName(code)}语言包已就绪");changed() }
                    } }
                }.apply {
                    contentDescription="${languageName(code)}语言包：$description"
                    isEnabled=connected && !busy && !ready && code !in setOf("en","zh")
                    alpha=if(isEnabled) 1f else .55f
                }
                rows.addView(row,fullMargin(activity,5))
            }
        }
        input.addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) { render() }
            override fun afterTextChanged(s:android.text.Editable?)=Unit
        })
        footer.addView(action(activity,"已下载语言包") { showDownloadedModels(activity, backend) { refresh();changed() } },fullMargin(activity,4))
        var verifying=false
        footer.addView(action(activity,"检测离线翻译") {
            if(!verifying) {
                verifying=true;status.text="正在检测离线翻译…"
                Thread {
                    val result=runCatching { com.tcrrry.lyrics.plugin.OfflineTranslationClient.translate(activity,"en","Hello, world") }
                    com.tcrrry.lyrics.plugin.PluginHandler().post {
                        if(!active()) return@post
                        verifying=false
                        status.text=result.fold({ "翻译可用：$it" },{ "检测失败：${it.message}" })
                    }
                }.start()
            }
        },fullMargin(activity,8))
        body.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View) { refresh() }
            override fun onViewDetachedFromWindow(view:View) = Unit
        })
        render()
        if(body.isAttachedToWindow) refresh()
    }

    internal fun showDownloadedModels(activity: Activity, backend: com.tcrrry.lyrics.plugin.OfflineModelBackend, changed: () -> Unit = {}) {
        val body=card(activity).apply { addView(title(activity,"已下载语言包",20f)) }
        val rows=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        body.addView(rows,fullMargin(activity,12))
        val status=label(activity,"正在读取…",13f,SettingsUiTheme.colors(activity).secondary)
        body.addView(status,fullMargin(activity,10))
        val dialog=bubbleDialog(activity,body,compact=true)
        var alive=true;var busy=false
        dialog.setOnDismissListener { alive=false }
        fun active()=alive && dialog.isShowing && !activity.isDestroyed && !activity.isFinishing && com.tcrrry.lyrics.plugin.PluginLifetime.alive
        lateinit var refresh: () -> Unit
        refresh = {
            busy=true
            backend.query { models,error -> com.tcrrry.lyrics.plugin.PluginHandler().post {
                if(!active()) return@post
                rows.removeAllViews();busy=false
                status.text=error ?: if(models.orEmpty().none { it !in setOf("zh","en") }) "尚未下载其他语言包" else "点按语言包可删除，以后可重新下载。"
                models?.filterNot { it in setOf("zh","en") }?.toSet()?.let(::orderedModels)?.forEach { code ->
                    rows.addView(action(activity,"删除${languageName(code)}") {
                        if(busy) return@action
                        showConfirmation(activity,"删除${languageName(code)}语言包","以后需要时可以重新下载，其他语言包将保留。") {
                            if(!active()) return@showConfirmation
                            busy=true;status.text="正在删除${languageName(code)}…"
                            backend.delete(code) { failure -> com.tcrrry.lyrics.plugin.PluginHandler().post {
                                if(!active()) return@post
                                if(failure!=null) { busy=false;status.text=failure }
                                else { refresh();changed() }
                            } }
                        }
                    },fullMargin(activity,6))
                }
            } }
        }
        body.addView(action(activity,"关闭") { dialog.dismiss() },fullMargin(activity,12))
        dialog.show();refresh()
    }

    internal fun updateReminderBody(activity: Activity, heading: String, current: String,
        actions: List<Pair<String, () -> Unit>>): LinearLayout = card(activity).apply {
        addView(title(activity, heading, 20f))
        addView(label(activity, current, 13f, SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 8))
        actions.forEachIndexed { index, (caption, callback) ->
            addView(action(activity, caption, emphasized = index == 0, click = callback), fullMargin(activity, 10))
        }
    }

    private fun showTextPrompt(activity: Activity, heading: String, initial: String, save: (String) -> Unit) {
        val body = card(activity).apply { addView(title(activity, heading, 19f)) }
        val input = field(activity, "服务名称", initial)
        input.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        body.addView(input, fullMargin(activity, 14))
        val dialog = bubbleDialog(activity, body, compact = true)
        val positive = action(activity, "保存", emphasized = true) {
            input.text.toString().trim().takeIf(String::isNotBlank)?.let { name -> dialog.dismiss(); save(name) }
        }
        fun updateEnabled() { positive.isEnabled = input.text.isNotBlank(); positive.alpha = if (positive.isEnabled) 1f else .45f }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateEnabled() }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        input.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE && positive.isEnabled) positive.performClick() else false
        }
        val row = LinearLayout(activity).apply {
            addView(action(activity, "取消") { dialog.dismiss() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(positive, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(activity, 8) })
        }
        body.addView(row, fullMargin(activity, 18))
        updateEnabled()
        dialog.show()
    }

    private fun showConfirmation(activity: Activity, heading: String, message: String, confirm: () -> Unit) {
        val body = card(activity).apply {
            addView(title(activity, heading, 19f))
            addView(label(activity, message, 14f, SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 12))
        }
        val dialog = bubbleDialog(activity, body, compact = true)
        body.addView(LinearLayout(activity).apply {
            addView(action(activity, "取消") { dialog.dismiss() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(action(activity, "删除", emphasized = true) { dialog.dismiss(); confirm() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(activity, 8) })
        }, fullMargin(activity, 18))
        dialog.show()
    }

    internal fun mainDialog(activity: Activity, body: LinearLayout): android.app.AlertDialog {
        val close = action(activity, "关闭") {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 12), dp(activity, 18), dp(activity, 16))
            addView(close, fullMargin(activity, 0))
        }
        val dialog = bubbleDialog(activity, body, footer, mainPage = true)
        close.setOnClickListener { dialog.dismiss() }
        return dialog
    }

    internal fun bubbleDialog(activity: Activity, body: LinearLayout,
        footer: View? = null, outsideCancelable: Boolean = true, compact: Boolean = false,
        fixedHeight: Boolean = false, mainPage: Boolean = false): android.app.AlertDialog {
        val origin = SettingsDialogMotion.origin()
        val returnTarget = SettingsDialogMotion.returnTarget()
        val hostSurface = SettingsSurfaceContext.hostColor
        val palette = SettingsUiTheme.colors(activity)
        val heightFraction = if (compact) .72f else .86f
        val scroll = object : android.widget.ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = (resources.displayMetrics.heightPixels * heightFraction).toInt()
                val available = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) cap
                    else minOf(cap, View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(available,
                    if (fixedHeight) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(activity, 18))
            addView(body)
        }
        val glass = runCatching {
            check(supportsSettingsGlass())
            val plate = SettingsFrostedView(activity)
            val backdrop: SettingsPanelBackdrop = hostSurface?.let { SettingsHostBackdrop(it, activity, plate) }
                ?: SettingsGlassBackdrop(activity, plate)
            plate.backdrop = backdrop
            plate to backdrop
        }.getOrNull()
        if (glass == null) body.background = shape(activity, SettingsUiTheme.colors(activity).surface,
            24, SettingsUiTheme.colors(activity).outline)
        var controls: SettingsGlassControls? = null
        val frame = object : android.widget.FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = View.MeasureSpec.getSize(widthMeasureSpec)
                val maxHeight = minOf((resources.displayMetrics.heightPixels * heightFraction).toInt(),
                    if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
                    else View.MeasureSpec.getSize(heightMeasureSpec))
                footer?.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
                val footerHeight = footer?.measuredHeight ?: 0
                scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec((maxHeight - footerHeight).coerceAtLeast(0), View.MeasureSpec.AT_MOST))
                val height = if (fixedHeight) maxHeight else scroll.measuredHeight + footerHeight
                setMeasuredDimension(width, height)
                glass?.first?.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                controls?.host?.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            }
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                glass?.first?.layout(0, 0, right - left, bottom - top)
                controls?.host?.layout(0, 0, right - left, bottom - top)
                val footerHeight = footer?.measuredHeight ?: 0
                val scrollHeight = bottom - top - footerHeight
                scroll.layout(0, 0, right - left, scrollHeight)
                footer?.layout(0, scrollHeight, right - left, bottom - top)
            }
        }.apply {
            background = GradientDrawable().apply {
                setColor(if (glass != null) android.graphics.Color.TRANSPARENT
                    else SettingsUiTheme.colors(activity).surface)
                cornerRadius = dp(activity, 24).toFloat()
            }
            clipToOutline = true
            alpha = 0f
        }
        if (hostSurface != null) SettingsSurfaceContext.mark(frame, hostSurface)
        if (glass != null) {
            body.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            frame.addView(glass.first, android.widget.FrameLayout.LayoutParams(-1, -1))
            frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { glass.second.close() }
            })
        }
        if (glass != null) {
            frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { controls?.close() }
            })
        }
        frame.addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -2))
        if (footer != null) frame.addView(footer, android.widget.FrameLayout.LayoutParams(-1, -2))
        var closing = false
        var liquidDrag = false
        val overlay = object : android.widget.FrameLayout(activity) {
            override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
                if (closing) return true
                if (controls?.touch(event) == true) {
                    if (!liquidDrag) {
                        val cancel = android.view.MotionEvent.obtain(event)
                        try { cancel.action = android.view.MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel) }
                        finally { cancel.recycle() }
                    }
                    liquidDrag = event.actionMasked != android.view.MotionEvent.ACTION_UP &&
                        event.actionMasked != android.view.MotionEvent.ACTION_CANCEL
                    return true
                }
                return super.dispatchTouchEvent(event)
            }
        }.apply { clipChildren = false; clipToPadding = false }
        val scrim = View(activity).apply { setBackgroundColor(0x33000000); alpha = 0f }
        overlay.addView(scrim, android.widget.FrameLayout.LayoutParams(-1, -1))
        val standardWidth = minOf(activity.resources.displayMetrics.widthPixels - dp(activity, 48), dp(activity, 520))
        val width = if (mainPage) standardWidth else minOf((standardWidth - dp(activity, 24)).coerceAtLeast(1), maxOf(dp(activity, 280),
            minOf(dp(activity, 360), (standardWidth * .86f).toInt())))
        overlay.addView(frame, android.widget.FrameLayout.LayoutParams(width, -2, Gravity.CENTER))
        frame.isClickable = true
        var stopReveal: (() -> Unit)? = null
        return SettingsUiTheme.contentDialog(activity, overlay) { finish ->
            closing = true
            stopReveal?.invoke()
            overlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            SettingsDialogMotion.conceal(frame, scrim, returnTarget?.bounds(), background = glass?.first, complete = finish)
        }.apply {
            setOnShowListener {
                if (outsideCancelable) scrim.setOnClickListener { cancel() }
                if (glass != null) {
                    fun hasSelection(view: View): Boolean = if (view is SettingsSegmentedControl) !view.inlineGlass
                        else view is ViewGroup && (0 until view.childCount).any { hasSelection(view.getChildAt(it)) }
                    val host = if (hasSelection(body)) runCatching {
                        Class.forName("com.kyant.backdrop.catalog.components.LiquidBottomTabsKt", false,
                            SettingsGlassHostView::class.java.classLoader)
                        SettingsGlassHostView(settingsGlassContext(activity, dark = palette.dark))
                    }.getOrElse {
                        android.util.Log.w("TcrrrySettings", "Liquid selection unavailable; retaining native controls", it)
                        null
                    } else null
                    controls = SettingsGlassControls(frame, body, host, glass.second, palette)
                    if (host != null) frame.addView(host, 1, android.widget.FrameLayout.LayoutParams(-1, -1))
                }
                stopReveal = SettingsDialogMotion.reveal(frame, scrim, origin) { ready ->
                    if (glass == null) ready() else glass.second.capture { success ->
                        android.util.Log.i("TcrrrySettings", "glass backdrop capture=$success")
                        if (success) controls?.enable()
                        ready()
                    }
                }
            }
        }
    }

    internal fun showChoiceBubble(activity: Activity, heading: String, choices: List<String>, selected: Int,
        choose: (Int) -> Unit) {
        val body = card(activity).apply { addView(title(activity, heading, 20f)) }
        val dialog = bubbleDialog(activity, body, compact = true)
        choices.forEachIndexed { index, name ->
            body.addView(action(activity, name, emphasized = index == selected) {
                dialog.dismiss(); choose(index)
            }, fullMargin(activity, 9))
        }
        dialog.show()
    }

    internal fun menuRow(activity: Activity, heading: String, summary: String, click: () -> Unit): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(activity, 66)
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(title(activity, heading, 16f))
                addView(label(activity, summary, 12f, SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 3))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(label(activity, "›", 23f, SettingsUiTheme.colors(activity).muted).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(activity, 28), dp(activity, 44)))
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(SettingsUiTheme.colors(activity).selected), null,
                shape(activity, 0xFFFFFFFF.toInt(), 8, 0xFFFFFFFF.toInt()))
            isClickable = true; isFocusable = true
            contentDescription = "$heading，$summary"
            setOnClickListener { SettingsDialogMotion.from(it, click) }
            SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
        }

    private fun settingSwitch(activity: Activity, heading: String, checked: Boolean,
        enabled: Boolean = true, change: (Boolean) -> Unit): View = android.widget.Switch(activity).apply {
        text = heading
        textSize = 15f
        setTextColor(SettingsUiTheme.colors(activity).text)
        isChecked = checked
        isEnabled = enabled
        minimumHeight = dp(activity, 52)
        setPadding(dp(activity, 4), 0, dp(activity, 4), 0)

        trackTintList = ColorStateList.valueOf(if (checked) SettingsUiTheme.colors(activity).primary
            else SettingsUiTheme.colors(activity).outline)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
        setOnCheckedChangeListener { _, value ->
            trackTintList = ColorStateList.valueOf(if (value) SettingsUiTheme.colors(activity).primary
                else SettingsUiTheme.colors(activity).outline)
            change(value)
        }
    }

    internal fun binaryChoice(activity: Activity, heading: String, checked: Boolean,
        enabled: Boolean = true, change: (Boolean) -> Unit): TextView {
        var selected = checked
        val colors = SettingsUiTheme.colors(activity)
        val density = activity.resources.displayMetrics.density
        val button = TextView(activity).apply {
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            minimumHeight = dp(activity, 50)
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            compoundDrawablePadding = dp(activity, 12)
            isClickable = true; isFocusable = true; isEnabled = enabled
            alpha = if (enabled) 1f else .45f
            contentDescription = heading
        }
        fun paint() {
            button.text = heading
            button.isSelected = selected
            button.setTextColor(if (selected) colors.primary else colors.text)
            val fallbackFill = when {
                selected -> if (colors.dark) 0x4CE8345C else colors.selected
                colors.dark -> 0x22FFFFFF
                else -> colors.raised
            }
            val fallbackStroke = when {
                selected -> colors.primary
                colors.dark -> 0x38FFFFFF
                else -> colors.outline
            }
            button.background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(if (colors.dark) 0x28FFFFFF else 0x16000000),
                shape(activity, fallbackFill, 14, fallbackStroke),
                shape(activity, android.graphics.Color.WHITE, 14, android.graphics.Color.WHITE),
            )
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(
                null,
                null,
                BinaryTogglePillDrawable(selected, colors.dark, colors.primary, density),
                null,
            )
            SettingsGlassMaterial.mark(button, SettingsGlassKind.Button, accent = selected)
            if (Build.VERSION.SDK_INT >= 30) button.stateDescription = if (selected) "开启" else "关闭"
        }
        paint()
        button.setOnClickListener {
            if (button.isEnabled) {
                selected = !selected
                paint()
                button.requestLayout()
                change(selected)
            }
        }
        return button
    }

    private class BinaryTogglePillDrawable(
        private val selected: Boolean,
        private val dark: Boolean,
        private val primary: Int,
        private val density: Float,
    ) : android.graphics.drawable.Drawable() {
        private val w = (40f * density).toInt()
        private val h = (24f * density).toInt()
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = maxOf(1f, density)
        }
        private val rect = android.graphics.RectF()

        override fun getIntrinsicWidth(): Int = w
        override fun getIntrinsicHeight(): Int = h

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val left = b.left.toFloat()
            val top = b.top.toFloat()
            val right = left + w
            val bottom = top + h
            val radius = h * 0.5f
            rect.set(left, top, right, bottom)
            fillPaint.color = when {
                selected -> (primary and 0x00FFFFFF) or (0xE8 shl 24)
                dark -> 0x33FFFFFF
                else -> 0x26000000
            }
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
            strokePaint.color = when {
                selected -> 0x66FFFFFF
                dark -> 0x52FFFFFF
                else -> 0x2A000000
            }
            val inset = strokePaint.strokeWidth * 0.5f
            rect.inset(inset, inset)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)

            val thumbRadius = radius - 3f * density
            val cy = top + radius
            val cx = if (selected) right - radius else left + radius
            fillPaint.color = 0x28000000
            canvas.drawCircle(cx, cy + 0.8f * density, thumbRadius, fillPaint)
            fillPaint.color = if (selected || !dark) android.graphics.Color.WHITE else 0xFFEBEBF5.toInt()
            canvas.drawCircle(cx, cy, thumbRadius, fillPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            strokePaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Android")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    internal fun segmentedChoice(activity: Activity, heading: String, choices: List<String>,
        selected: Int, inlineGlass: Boolean = false, nativeOnly: Boolean = false, choose: (Int) -> Unit): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(title(activity, heading, 15f))
        addView(SettingsSegmentedControl(activity, heading, choices, selected, choose).apply {
            this.nativeOnly = nativeOnly
            this.inlineGlass = inlineGlass && !nativeOnly
        }, fullMargin(activity, 10))
    }

    internal fun showMatchingInformation(activity: Activity, id: Long) {
        val body = card(activity).apply {
            addView(title(activity, "当前匹配信息", 20f))
            addView(label(activity, com.tcrrry.lyrics.sources.LyricsTraffic.diagnostics(), 13f,
                SettingsUiTheme.colors(activity).secondary), fullMargin(activity, 10))
            addView(label(activity, CurrentLyricsSourceStatus.matchingInformation(activity, id), 14f,
                SettingsUiTheme.colors(activity).text).apply { setTextIsSelectable(true) }, fullMargin(activity, 12))
        }
        val dialog = bubbleDialog(activity, body, compact = true)
        body.addView(action(activity, "关闭") { dialog.dismiss() }, fullMargin(activity, 12))
        dialog.show()
    }

    private fun checkLyricsSourcesAction(activity: Activity): TextView =
        action(activity, "检测歌词源") {
            showLyricsSourceDiagnostics(activity)
        }

    private fun showLyricsSourceDiagnostics(activity: Activity) {
        val colors = SettingsUiTheme.colors(activity)
        val handler = com.tcrrry.lyrics.plugin.PluginHandler()
        val worker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
        val body = card(activity)
        body.addView(title(activity, "歌词源健康检测", 20f))
        body.addView(
            label(activity, "测试曲目：Lemon - 米津玄师（检测 QQ音乐 与 网易云音乐）", 12.5f, colors.secondary),
            fullMargin(activity, 6),
        )
        val statusSummary = label(activity, "正在检测网络连通性与逐字解析能力…", 13f, colors.secondary)
        body.addView(statusSummary, fullMargin(activity, 10))
        val resultsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = android.animation.LayoutTransition()
        }
        body.addView(resultsBox, fullMargin(activity, 10))

        lateinit var runCheck: () -> Unit
        val retryBtn = action(activity, "重新检测") { runCheck() }
        val closeBtn = action(activity, "关闭", emphasized = true) {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(pairedActions(activity, retryBtn, closeBtn))
        }
        val dialog = bubbleDialog(activity, body, footer = footer, compact = true).apply {
            setOnDismissListener { worker.shutdownNow() }
        }
        closeBtn.setOnClickListener { dialog.dismiss() }

        runCheck = {
            retryBtn.isEnabled = false
            retryBtn.alpha = .45f
            statusSummary.text = "正在并行检测搜索与逐字接口…"
            statusSummary.setTextColor(colors.secondary)
            resultsBox.removeAllViews()
            worker.execute {
                val report = com.tcrrry.lyrics.sources.DirectLyricsRepository().probeLyricsSources()
                handler.post {
                    if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@post
                    retryBtn.isEnabled = true
                    retryBtn.alpha = 1f
                    val okCount = report.items.count { it.status == com.tcrrry.lyrics.sources.DirectLyricsRepository.SourceProbeStatus.OK }
                    val failCount = report.items.count { it.status == com.tcrrry.lyrics.sources.DirectLyricsRepository.SourceProbeStatus.FAILED }
                    statusSummary.text = "检测完成：${okCount}/${report.items.size} 项正常" +
                        if (failCount > 0) "（$failCount 项异常）" else ""
                    statusSummary.setTextColor(colors.text)
                    resultsBox.removeAllViews()
                    val glassFill = if (colors.dark) 0x22FFFFFF else 0xB8FFFFFF.toInt()
                    val glassStroke = if (colors.dark) 0x36FFFFFF else 0x1F000000
                    report.items.forEachIndexed { index, item ->
                        val (badgeText, badgeColor, badgeBg) = when (item.status) {
                            com.tcrrry.lyrics.sources.DirectLyricsRepository.SourceProbeStatus.OK ->
                                Triple("正常", 0xFF30D158.toInt(), 0x2630D158)
                            com.tcrrry.lyrics.sources.DirectLyricsRepository.SourceProbeStatus.DEGRADED ->
                                Triple("降级", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
                            com.tcrrry.lyrics.sources.DirectLyricsRepository.SourceProbeStatus.FAILED ->
                                Triple("异常", 0xFFFF453A.toInt(), 0x26FF453A)
                        }
                        val cardView = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                            background = shape(activity, glassFill, 14, glassStroke)
                            SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                            alpha = 0f
                            translationY = dp(activity, 10).toFloat()
                            val header = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                addView(title(activity, item.name, 14.5f),
                                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                addView(label(activity, "${item.latencyMs} ms", 11.5f, colors.secondary).apply {
                                    setPadding(0, 0, dp(activity, 8), 0)
                                })
                                addView(TextView(activity).apply {
                                    text = badgeText
                                    textSize = 11.5f
                                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                                    setTextColor(badgeColor)
                                    setPadding(dp(activity, 8), dp(activity, 3), dp(activity, 8), dp(activity, 3))
                                    background = shape(activity, badgeBg, 10, badgeColor and 0x00FFFFFF or (0x44 shl 24))
                                })
                            }
                            addView(header)
                            addView(label(activity, item.detail, 12.5f, colors.secondary), fullMargin(activity, 5))
                        }
                        resultsBox.addView(cardView, fullMargin(activity, if (index == 0) 0 else 8))
                        cardView.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(220L)
                            .setStartDelay(index * 45L)
                            .setInterpolator(android.view.animation.DecelerateInterpolator())
                            .start()
                    }
                }
            }
        }
        dialog.show()
        runCheck()
    }

    private fun showCacheDetailDialog(activity: Activity, onUsageChanged: (Long) -> Unit) {
        val colors = SettingsUiTheme.colors(activity)
        val handler = com.tcrrry.lyrics.plugin.PluginHandler()
        val worker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
        val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val body = card(activity)
        body.addView(title(activity, "歌词缓存管理", 20f))
        val summaryView = label(activity, "正在扫描已缓存歌词…", 13f, colors.secondary)
        body.addView(summaryView, fullMargin(activity, 6))

        val searchInput = field(activity, "搜索歌名、歌手、来源、逐字/译文/注音或 ID").apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val clearQueryBtn = TextView(activity).apply {
            text = "清除"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(colors.primary)
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
            background = shape(activity, colors.raised, 10, colors.outline)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { searchInput.setText("") }
        }
        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(clearQueryBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 8) })
        }
        body.addView(searchRow, fullMargin(activity, 12))

        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox, fullMargin(activity, 12))

        val pageSize = 40
        var visibleLimit = pageSize
        var isLoading = true
        var scannedCount = 0
        var totalCount = 0
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        var allEntries = emptyList<com.tcrrry.lyrics.engine.hook.CachedLyricEntry>()
        val clearAllBtn = action(activity, "清空全部", emphasized = true) {}
        val closeBtn = action(activity, "关闭") {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(pairedActions(activity, clearAllBtn, closeBtn))
        }
        val dialog = bubbleDialog(activity, body, footer = footer, fixedHeight = true).apply {
            setOnDismissListener {
                cancelled.set(true)
                handler.removeCallbacksAndMessages(null)
                worker.shutdownNow()
            }
        }
        closeBtn.setOnClickListener { dialog.dismiss() }

        fun makeBadge(text: String, accent: Boolean = false): TextView = TextView(activity).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (accent) colors.primary else colors.secondary)
            setPadding(dp(activity, 7), dp(activity, 2), dp(activity, 7), dp(activity, 2))
            val bg = if (accent) (colors.primary and 0x00FFFFFF) or (0x20 shl 24)
            else if (colors.dark) 0x20FFFFFF else 0x12000000
            val stroke = if (accent) (colors.primary and 0x00FFFFFF) or (0x44 shl 24)
            else colors.outline
            background = shape(activity, bg, 8, stroke)
        }

        fun updateSummary(filteredCount: Int) {
            val totalBytes = allEntries.sumOf { it.sizeBytes }
            val query = searchInput.text?.toString()?.trim().orEmpty()
            summaryView.text = when {
                isLoading && allEntries.isEmpty() -> "正在扫描已缓存歌词…"
                isLoading && totalCount > 0 -> {
                    val progress = "正在加载缓存（$scannedCount / $totalCount）"
                    if (query.isNotEmpty()) "$progress · 当前匹配 $filteredCount 首"
                    else "$progress · 已加载 ${allEntries.size} 首（点击可预览）"
                }
                allEntries.isEmpty() -> "暂无已保存的歌词缓存"
                query.isNotEmpty() -> "匹配 $filteredCount / ${allEntries.size} 首 · 总计 ${com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.formatSize(totalBytes)}"
                else -> "共 ${allEntries.size} 首缓存 · 占用 ${com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.formatSize(totalBytes)}（点击可预览）"
            }
            clearAllBtn.isEnabled = allEntries.isNotEmpty()
            clearAllBtn.alpha = if (allEntries.isNotEmpty()) 1f else .45f
        }

        fun renderList(animateRows: Boolean) {
            val query = searchInput.text?.toString().orEmpty()
            val matches = com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.filterEntries(allEntries, query)
            updateSummary(matches.size)
            listBox.removeAllViews()
            if (matches.isEmpty()) {
                listBox.addView(label(
                    activity,
                    when {
                        isLoading -> "正在扫描缓存目录…"
                        allEntries.isEmpty() -> "当前没有缓存条目，播放歌曲并匹配歌词后会显示在这里"
                        else -> "没有找到与 \"$query\" 匹配的歌词缓存"
                    },
                    13.5f,
                    colors.secondary,
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(activity, 12), dp(activity, 28), dp(activity, 12), dp(activity, 28))
                })
                return
            }
            val shown = matches.take(visibleLimit)
            val rowFill = if (colors.dark) 0x20FFFFFF else 0xC4FFFFFF.toInt()
            val rowStroke = if (colors.dark) 0x36FFFFFF else 0x1F000000
            shown.forEachIndexed { index, entry ->
                lateinit var rowCard: LinearLayout
                val deleteBtn = TextView(activity).apply {
                    text = "删除"
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(0xFFFF453A.toInt())
                    setPadding(dp(activity, 11), dp(activity, 5), dp(activity, 11), dp(activity, 5))
                    background = shape(activity, 0x20FF453A, 10, 0x55FF453A)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        isEnabled = false
                        rowCard.animate()
                            .alpha(0f)
                            .translationX(-dp(activity, 24).toFloat())
                            .setDuration(180L)
                            .setInterpolator(android.view.animation.AccelerateInterpolator())
                            .withEndAction {
                                worker.execute {
                                    val remaining = com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.deleteEntry(activity, entry.appleMusicId)
                                    handler.post {
                                        if (activity.isFinishing || activity.isDestroyed) return@post
                                        allEntries = allEntries.filterNot { it.appleMusicId == entry.appleMusicId }
                                        onUsageChanged(remaining)
                                        renderList(animateRows = false)
                                        toast(activity, "已删除「${entry.title}」的缓存")
                                    }
                                }
                            }
                            .start()
                    }
                }
                rowCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                    background = shape(activity, rowFill, 14, rowStroke)
                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                    isClickable = true
                    isFocusable = true
                    if (animateRows && index < 14) {
                        alpha = 0f
                        translationY = dp(activity, 8).toFloat()
                    }
                    val topRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        val nameBox = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(title(activity, entry.title, 15f).apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            })
                            val metaParts = listOfNotNull(
                                entry.artist.takeIf(String::isNotBlank),
                                entry.source,
                                com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.formatSize(entry.sizeBytes),
                                dateFormat.format(Date(entry.lastModifiedMs)),
                            ).joinToString(" · ")
                            addView(label(activity, metaParts, 12f, colors.secondary).apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            }, fullMargin(activity, 2))
                        }
                        addView(nameBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(activity, 10)
                        })
                        addView(deleteBtn)
                    }
                    addView(topRow)

                    val badges = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(makeBadge(if (entry.isWordTimed) "逐字 ${entry.lineCount}行" else "逐行 ${entry.lineCount}行", accent = entry.isWordTimed))
                        if (entry.hasTranslation) {
                            addView(makeBadge("译文", accent = true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) })
                        }
                        if (entry.hasPronunciation) {
                            addView(makeBadge("注音", accent = true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) })
                        }
                        addView(makeBadge("ID ${entry.appleMusicId}"), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(activity, 6) })
                    }
                    addView(badges, fullMargin(activity, 7))
                    if (entry.previewLine.isNotBlank()) {
                        addView(label(activity, entry.previewLine, 12f, colors.muted).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        }, fullMargin(activity, 5))
                    }
                    setOnClickListener {
                        worker.execute {
                            val preview = com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.readPreview(activity, entry.appleMusicId)
                            handler.post {
                                if (activity.isFinishing || activity.isDestroyed) return@post
                                val detailBody = card(activity).apply {
                                    addView(title(activity, entry.title, 19f))
                                    val sub = listOfNotNull(
                                        entry.artist.takeIf(String::isNotBlank),
                                        entry.source,
                                        "ID ${entry.appleMusicId}",
                                        com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.formatSize(entry.sizeBytes),
                                    ).joinToString(" · ")
                                    addView(label(activity, sub, 12.5f, colors.secondary), fullMargin(activity, 4))
                                    addView(label(activity, preview, 13f, colors.text).apply {
                                        setTextIsSelectable(true)
                                    }, fullMargin(activity, 12))
                                }
                                val previewDialog = bubbleDialog(activity, detailBody, compact = true)
                                val previewDel = action(activity, "删除此缓存") {
                                    previewDialog.dismiss()
                                    worker.execute {
                                        val remaining = com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.deleteEntry(activity, entry.appleMusicId)
                                        handler.post {
                                            if (activity.isFinishing || activity.isDestroyed) return@post
                                            allEntries = allEntries.filterNot { it.appleMusicId == entry.appleMusicId }
                                            onUsageChanged(remaining)
                                            renderList(animateRows = false)
                                            toast(activity, "已删除「${entry.title}」的缓存")
                                        }
                                    }
                                }
                                val previewClose = action(activity, "关闭", emphasized = true) { previewDialog.dismiss() }
                                detailBody.addView(pairedActions(activity, previewDel, previewClose), fullMargin(activity, 14))
                                previewDialog.show()
                            }
                        }
                    }
                }
                listBox.addView(rowCard, fullMargin(activity, if (index == 0) 0 else 9))
                if (animateRows && index < 14) {
                    rowCard.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(200L)
                        .setStartDelay(index * 24L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
            }
            val remainingCount = matches.size - shown.size
            if (remainingCount > 0) {
                listBox.addView(action(activity, "显示更多（还有 $remainingCount 首）") {
                    visibleLimit += pageSize
                    renderList(animateRows = false)
                }, fullMargin(activity, 12))
            }
        }

        val searchRunnable = Runnable {
            visibleLimit = pageSize
            renderList(animateRows = false)
        }
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                val hasText = !s.isNullOrEmpty()
                clearQueryBtn.visibility = if (hasText) View.VISIBLE else View.GONE
                handler.removeCallbacks(searchRunnable)
                handler.postDelayed(searchRunnable, 120L)
            }
        })

        clearAllBtn.setOnClickListener {
            if (allEntries.isEmpty()) return@setOnClickListener
            showConfirmation(
                activity,
                "清空全部歌词缓存",
                "将删除全部 ${allEntries.size} 首歌曲的磁盘歌词与历史匹配记录，确定继续吗？",
            ) {
                clearAllBtn.isEnabled = false
                worker.execute {
                    val remaining = com.tcrrry.lyrics.engine.hook.LyricsCacheStorage.clear(activity)
                    com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.clearIndexCache()
                    handler.post {
                        if (activity.isFinishing || activity.isDestroyed) return@post
                        onUsageChanged(remaining)
                        allEntries = emptyList()
                        isLoading = false
                        renderList(animateRows = false)
                        toast(activity, if (remaining == 0L) "歌词缓存已全部清理" else "部分缓存未能清理，请稍后重试")
                    }
                }
            }
        }

        dialog.show()
        worker.execute {
            com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.listEntriesProgressive(
                activity,
                isCancelled = { cancelled.get() },
            ) { batch, scanned, total, done ->
                handler.post {
                    if (cancelled.get() || activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@post
                    val firstBatch = allEntries.isEmpty() && batch.isNotEmpty()
                    val previousSize = allEntries.size
                    allEntries = batch
                    scannedCount = scanned
                    totalCount = total
                    isLoading = !done
                    val query = searchInput.text?.toString().orEmpty()
                    if (firstBatch || done || previousSize < visibleLimit) {
                        renderList(animateRows = firstBatch)
                    } else {
                        val matchCount = com.tcrrry.lyrics.engine.hook.LyricsCacheInspector.filterEntries(batch, query).size
                        updateSummary(matchCount)
                    }
                }
            }
        }
    }

    private data class AuxChoiceOption(
        val value: String,
        val title: String,
        val badgeText: String,
        val badgeColor: Int,
        val badgeBg: Int,
        val detail: String,
        val keepPickerOpenAndRun: ((redrawPicker: () -> Unit) -> Unit)? = null,
    )

    private fun statusPill(
        activity: Activity,
        text: String,
        color: Int,
        bg: Int,
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 11.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color)
        setPadding(dp(activity, 8), dp(activity, 3), dp(activity, 8), dp(activity, 3))
        background = shape(activity, bg, 10, color and 0x00FFFFFF or (0x44 shl 24))
    }

    private fun showAuxiliaryChoicePicker(
        activity: Activity,
        heading: String,
        isPronunciation: Boolean,
        songTitle: String,
        selectedProvider: () -> String?,
        effectiveProvider: () -> String?,
        optionsProvider: () -> List<AuxChoiceOption>,
        effectiveLabelOverride: ((String) -> String)? = null,
        registerLiveUpdate: ((() -> Unit)?) -> Unit = {},
        onToggleAuto: (Boolean) -> Unit,
        onPickManual: (String) -> Unit,
    ) {
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, heading, 20f))
        if (songTitle.isNotBlank()) {
            body.addView(label(activity, songTitle, 12.5f, colors.secondary), fullMargin(activity, 4))
        }
        val autoSlot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(autoSlot, fullMargin(activity, 10))
        val modeHint = label(activity, "", 12f, colors.secondary)
        body.addView(modeHint, fullMargin(activity, 6))
        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listBox, fullMargin(activity, 10))
        val closeBtn = action(activity, "关闭", emphasized = true) {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(closeBtn)
        }
        val pickerDialog = bubbleDialog(activity, body, footer = footer, compact = true)
        closeBtn.setOnClickListener { pickerDialog.dismiss() }

        lateinit var drawOptions: () -> Unit
        drawOptions = {
            if (pickerDialog.isShowing || listBox.childCount == 0) {
                val selected = selectedProvider()
                val isAuto = selected == null
                val effective = effectiveProvider()
                val options = optionsProvider()

                autoSlot.removeAllViews()
                autoSlot.addView(
                    binaryChoice(activity, "自动选择", isAuto) { enabled ->
                        onToggleAuto(enabled)
                        drawOptions()
                    },
                )

                modeHint.text = if (isAuto) {
                    if (effective != null) {
                        val effectiveName = effectiveLabelOverride?.invoke(effective)
                            ?: com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(effective, isPronunciation)
                        "自动 · 本次：$effectiveName"
                    } else {
                        "自动 · 暂无可用"
                    }
                } else {
                    val manualName = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(selected, isPronunciation)
                    "手动 · $manualName"
                }

                listBox.removeAllViews()
                options.forEachIndexed { index, opt ->
                    val isHighlighted = if (isAuto) opt.value == effective else opt.value == selected
                    val showAutoUsedTag = isAuto && isHighlighted
                    val fill = when {
                        isHighlighted && colors.dark -> 0x36E8345C
                        isHighlighted -> colors.selected
                        colors.dark -> 0x22FFFFFF
                        else -> 0xB8FFFFFF.toInt()
                    }
                    val stroke = if (isHighlighted) colors.primary else if (colors.dark) 0x36FFFFFF else 0x1F000000
                    val optionCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                        background = shape(activity, fill, 14, stroke)
                        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = isHighlighted)
                        isClickable = true
                        isFocusable = true
                        val header = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(
                                label(activity, if (isHighlighted) "◉" else "○", 16f, if (isHighlighted) colors.primary else colors.muted).apply {
                                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                                    setPadding(0, 0, dp(activity, 8), 0)
                                },
                            )
                            addView(
                                title(activity, opt.title, 14.5f).apply {
                                    setTextColor(if (isHighlighted) colors.primary else colors.text)
                                },
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                            )
                            if (showAutoUsedTag) {
                                addView(
                                    statusPill(
                                        activity,
                                        "本次使用",
                                        colors.primary,
                                        (colors.primary and 0x00FFFFFF) or (0x24 shl 24),
                                    ),
                                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(activity, 6) },
                                )
                            }
                            addView(statusPill(activity, opt.badgeText, opt.badgeColor, opt.badgeBg))
                        }
                        addView(header)
                        if (opt.detail.isNotBlank()) {
                            addView(label(activity, opt.detail, 12f, colors.secondary), fullMargin(activity, 4))
                        }
                        setOnClickListener {
                            val customAction = opt.keepPickerOpenAndRun
                            if (customAction != null) {
                                customAction(drawOptions)
                            } else {
                                pickerDialog.dismiss()
                                onPickManual(opt.value)
                            }
                        }
                    }
                    listBox.addView(optionCard, fullMargin(activity, if (index == 0) 0 else 8))
                }
            }
        }

        registerLiveUpdate { if (pickerDialog.isShowing) drawOptions() }
        pickerDialog.setOnDismissListener { registerLiveUpdate(null) }
        drawOptions()
        pickerDialog.show()
    }

    private fun showApiTranslationDetailDialog(
        activity: Activity,
        id: Long,
        song: CurrentSongDetails?,
        onChanged: () -> Unit,
    ) {
        val colors = SettingsUiTheme.colors(activity)
        val uiHandler = com.tcrrry.lyrics.plugin.PluginHandler()
        val body = card(activity)
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title(activity, "API 整首翻译", 20f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val headerBadgeSlot = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        headerRow.addView(headerBadgeSlot)
        body.addView(headerRow)
        body.addView(
            label(activity, "${song?.title.orEmpty()} · ${song?.artist.orEmpty()}", 12.5f, colors.secondary),
            fullMargin(activity, 6),
        )
        val cardsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = android.animation.LayoutTransition()
        }
        body.addView(cardsBox, fullMargin(activity, 12))

        val closeBtn = action(activity, "关闭", emphasized = true) {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(closeBtn)
        }
        val dialog = bubbleDialog(activity, body, footer = footer, compact = true)
        closeBtn.setOnClickListener { dialog.dismiss() }

        var generating = false
        var progressMessage = ""
        val dateFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        lateinit var redraw: () -> Unit

        fun applyApiSelection() {
            CurrentLyricsSourceStatus.reloadAuxiliaries(id, activity) { result ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        toast(activity, result.message)
                        onChanged()
                        if (dialog.isShowing) redraw()
                    }
                }
            }
            onChanged()
            redraw()
        }

        fun triggerOneClickApiTranslation(forceRefresh: Boolean) {
            if (id <= 0L || generating) return
            val rawDoc = CurrentLyricsSourceStatus.activeDocument(id)
            if (rawDoc.isNullOrBlank()) {
                progressMessage = "当前歌曲尚未加载歌词，请先打开歌词页后重试"
                toast(activity, progressMessage)
                redraw()
                return
            }
            val normalized = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawDoc)
            val lines = com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.lines(normalized)
            if (lines.isEmpty() || com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy.isChineseSong(lines)) {
                progressMessage = "当前歌曲为中文或暂无可翻译歌词"
                toast(activity, progressMessage)
                redraw()
                return
            }
            val translatableIndices = lines.indices.filter {
                com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy.needsChineseTranslation(lines[it])
            }
            if (translatableIndices.isEmpty()) {
                progressMessage = "当前歌词行无需补充中文翻译"
                toast(activity, progressMessage)
                redraw()
                return
            }
            val transPrefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
            val profile = TranslationApiProfiles.find(activity, transPrefs.getString("active_api_profile", null))
            val modelName = transPrefs.getString(TranslationApiProfiles.modelKey(profile.id), profile.defaultModel).orEmpty()
            val payload = org.json.JSONArray().apply {
                translatableIndices.forEach { idx ->
                    put(org.json.JSONObject().put("id", idx).put("text", lines[idx]))
                }
            }.toString()

            generating = true
            progressMessage = "正在连接 ${profile.label} 生成整首译文（共 ${translatableIndices.size} 句）…"
            redraw()

            val apiWorker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
            apiWorker.execute {
                val appCtx = activity.applicationContext
                val collected = java.util.concurrent.ConcurrentHashMap<Int, String>()
                val outcome = runCatching {
                    kotlinx.coroutines.runBlocking {
                        SupplementTranslation(appCtx).translateWithApi(
                            payload = payload,
                            profileId = profile.id,
                            forceRefresh = forceRefresh,
                            onProgress = { done, total ->
                                uiHandler.post {
                                    if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                                        progressMessage = "正在生成译文（${profile.label}）… $done / $total 句"
                                        redraw()
                                    }
                                }
                            },
                        ) { row ->
                            val rowId = row.optInt("id", -1)
                            val rowText = row.optString("text").trim()
                            if (rowId in lines.indices) {
                                com.tcrrry.lyrics.engine.lyrics.ChineseSubtitlePolicy.usable(lines[rowId], rowText)?.let {
                                    collected[rowId] = it
                                }
                            }
                        }
                    }
                }
                val savedLines = translatableIndices.mapNotNull { idx ->
                    collected[idx]?.let { com.tcrrry.lyrics.engine.hook.SavedLine(idx, lines[idx], it) }
                }
                val savedOk = if (savedLines.isNotEmpty()) {
                    com.tcrrry.lyrics.engine.hook.SavedSongTranslationStore.save(
                        appCtx,
                        com.tcrrry.lyrics.engine.hook.SavedSongTranslation(
                            songId = id,
                            title = song?.title.orEmpty(),
                            artist = song?.artist.orEmpty(),
                            providerLabel = profile.label,
                            model = modelName,
                            updatedAtMs = System.currentTimeMillis(),
                            entries = savedLines,
                        ),
                    )
                } else false
                if (savedOk) {
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(
                        appCtx,
                        id,
                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED,
                    )
                }
                uiHandler.post {
                    generating = false
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        outcome.onSuccess {
                            progressMessage = if (savedOk) {
                                "已生成并保存 ${savedLines.size}/${translatableIndices.size} 句译文"
                            } else {
                                "模型未返回有效中文译文"
                            }
                        }.onFailure { err ->
                            val partialNote = if (savedOk) "（已保存已完成部分 ${savedLines.size} 句）" else ""
                            progressMessage = "生成失败：${err.message?.take(120) ?: err.javaClass.simpleName}$partialNote"
                        }
                        if (savedOk) {
                            applyApiSelection()
                        } else {
                            toast(activity, progressMessage)
                            if (dialog.isShowing) redraw()
                        }
                    }
                }
                apiWorker.shutdown()
            }
        }

        redraw = {
            val transPref = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, id)
            val saved = com.tcrrry.lyrics.engine.hook.SavedSongTranslationStore.read(activity, id)
            val transPrefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
            val profile = TranslationApiProfiles.find(activity, transPrefs.getString("active_api_profile", null))
            val modelName = transPrefs.getString(TranslationApiProfiles.modelKey(profile.id), profile.defaultModel).orEmpty()
            val endpoint = transPrefs.getString(TranslationApiProfiles.endpointKey(profile.id), profile.defaultEndpoint).orEmpty()
            val hasApiKey = SecretStorage(activity, profile.id).read().isNotBlank()
            val apiReady = endpoint.startsWith("https://") && modelName.isNotBlank() && hasApiKey

            val (topBadgeText, topBadgeColor, topBadgeBg) = when {
                generating -> Triple("生成中", 0xFF0A84FF.toInt(), 0x260A84FF)
                saved != null -> Triple("已保存 ${saved.entries.size} 句", 0xFF30D158.toInt(), 0x2630D158)
                !hasApiKey -> Triple("未填密钥", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
                !endpoint.startsWith("https://") || modelName.isBlank() -> Triple("配置不全", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
                else -> Triple("已配置·未生成", 0xFF0A84FF.toInt(), 0x260A84FF)
            }
            headerBadgeSlot.removeAllViews()
            headerBadgeSlot.addView(statusPill(activity, topBadgeText, topBadgeColor, topBadgeBg))

            cardsBox.removeAllViews()
            val glassFill = if (colors.dark) 0x22FFFFFF else 0xB8FFFFFF.toInt()
            val glassStroke = if (colors.dark) 0x36FFFFFF else 0x1F000000

            // Card 1: API 服务配置
            val configCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                background = shape(activity, glassFill, 14, glassStroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(title(activity, "API 服务配置", 14.5f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(
                        statusPill(
                            activity,
                            when {
                                !hasApiKey -> "未填密钥"
                                !apiReady -> "配置不全"
                                else -> "已配置"
                            },
                            if (apiReady) 0xFF30D158.toInt() else 0xFFFF9F0A.toInt(),
                            if (apiReady) 0x2630D158 else 0x26FF9F0A,
                        ),
                    )
                })
                val configInfo = buildList {
                    add("服务：${profile.label}")
                    add("模型：${modelName.ifBlank { "未填写" }}")
                    add("密钥：${if (hasApiKey) "已保存" else "未填写 API Key"}")
                }.joinToString(" · ")
                addView(label(activity, configInfo, 12.5f, colors.secondary), fullMargin(activity, 5))
                val switchBtn = action(activity, "切换 API") {
                    showApiProfilePicker(activity, id) { redraw() }
                }.apply {
                    minimumHeight = dp(activity, 40)
                    isEnabled = !generating
                    alpha = if (isEnabled) 1f else .45f
                }
                val editConfigBtn = action(activity, "配置密钥与地址", emphasized = !apiReady) {
                    showLanguageSettings(activity, id) { redraw() }
                }.apply {
                    minimumHeight = dp(activity, 40)
                    isEnabled = !generating
                    alpha = if (isEnabled) 1f else .45f
                }
                addView(pairedActions(activity, switchBtn, editConfigBtn), fullMargin(activity, 8))
            }
            cardsBox.addView(configCard, fullMargin(activity, 0))

            // Card 2: 本曲生成与保存
            val genCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                background = shape(activity, glassFill, 14, glassStroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(title(activity, "本曲生成与保存", 14.5f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(
                        statusPill(
                            activity,
                            when {
                                generating -> "生成中"
                                saved != null && transPref == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED -> "已启用"
                                saved != null -> "已保存"
                                else -> "未生成"
                            },
                            when {
                                generating -> 0xFF0A84FF.toInt()
                                saved != null -> 0xFF30D158.toInt()
                                else -> 0xFF8E8E93.toInt()
                            },
                            when {
                                generating -> 0x260A84FF
                                saved != null -> 0x2630D158
                                else -> 0x268E8E93
                            },
                        ),
                    )
                })
                val bodyText = if (saved != null) {
                    "已保存 ${saved.entries.size} 句 · ${saved.providerLabel} · ${dateFormat.format(Date(saved.updatedAtMs))}\n切换当前歌曲的歌词源或版本时会自动匹配"
                } else {
                    "无需开启全局机翻，一键调用 API 生成整首译文并永久保存"
                }
                addView(label(activity, bodyText, 12.5f, colors.secondary), fullMargin(activity, 5))
                if (progressMessage.isNotBlank()) {
                    addView(
                        label(
                            activity,
                            progressMessage,
                            12f,
                            if (progressMessage.startsWith("生成失败")) 0xFFFF453A.toInt() else colors.primary,
                        ),
                        fullMargin(activity, 5),
                    )
                }
                if (saved != null) {
                    val useSavedBtn = action(
                        activity,
                        if (transPref == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED) "当前已启用" else "启用已保存译文",
                        emphasized = transPref != com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED,
                    ) {
                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(
                            activity,
                            id,
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED,
                        )
                        toast(activity, "译文已设为：API")
                        applyApiSelection()
                    }.apply {
                        minimumHeight = dp(activity, 40)
                        isEnabled = !generating && transPref != com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED
                        alpha = if (isEnabled) 1f else .55f
                    }
                    val deleteBtn = action(activity, "删除已保存") {
                        com.tcrrry.lyrics.engine.hook.SavedSongTranslationStore.delete(activity, id)
                        if (transPref == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED) {
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(activity, id, null)
                        }
                        progressMessage = "已删除本曲保存的 API 译文"
                        toast(activity, progressMessage)
                        applyApiSelection()
                    }.apply {
                        minimumHeight = dp(activity, 40)
                        isEnabled = !generating
                        alpha = if (isEnabled) 1f else .45f
                    }
                    addView(pairedActions(activity, useSavedBtn, deleteBtn), fullMargin(activity, 8))
                }
                val generateCaption = when {
                    generating -> "正在生成整首译文…"
                    saved != null -> "重新使用 API 生成整首译文并覆盖保存"
                    else -> "一键使用 API 生成整首译文并保存"
                }
                addView(
                    action(activity, generateCaption, emphasized = true) {
                        triggerOneClickApiTranslation(forceRefresh = saved != null)
                    }.apply {
                        minimumHeight = dp(activity, 42)
                        isEnabled = !generating && id > 0L
                        alpha = if (isEnabled) 1f else .45f
                    },
                    fullMargin(activity, 8),
                )
            }
            cardsBox.addView(genCard, fullMargin(activity, 8))
        }

        redraw()
        dialog.show()
    }

    private fun showAuxiliarySourceAdjustDialog(
        activity: Activity,
        id: Long,
        song: CurrentSongDetails?,
        onChanged: () -> Unit,
    ) {
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        val browseWorker = com.tcrrry.lyrics.plugin.PluginExecutors.newSingleThreadExecutor()
        val uiHandler = com.tcrrry.lyrics.plugin.PluginHandler()
        body.addView(title(activity, "翻译与发音", 20f))
        val songLine = label(activity, "", 12.5f, colors.secondary)
        body.addView(songLine, fullMargin(activity, 6))
        val summaryLine = label(activity, "", 13f, colors.text)
        body.addView(summaryLine, fullMargin(activity, 10))
        val cardsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = android.animation.LayoutTransition()
        }
        body.addView(cardsBox, fullMargin(activity, 10))

        val reloadBtn = action(activity, "重新装载") {}
        val closeBtn = action(activity, "关闭", emphasized = true) {}
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
            addView(pairedActions(activity, reloadBtn, closeBtn))
        }
        val dialog = bubbleDialog(activity, body, footer = footer, compact = true)
        closeBtn.setOnClickListener { dialog.dismiss() }

        var currentId = id
        var currentSong = song
        var discovered = emptyMap<String, List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result>>()
        val alignmentCache = HashMap<String, com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.AlignmentAnalysis>()
        var cachedAlignmentSongId = id
        var probingPlatforms = false
        var browseCompleted = false
        var browseError: String? = null
        var activePickerRedraw: (() -> Unit)? = null
        var activeDetailRedraw: (() -> Unit)? = null

        lateinit var redraw: () -> Unit

        fun formatSignedSec(ms: Long): String {
            val sec = kotlin.math.abs(ms) / 1000.0
            val sign = if (ms >= 0L) "+" else "-"
            return String.format(Locale.US, "%s%.1fs", sign, sec)
        }

        fun fetchPlatformAvailability(forceRefresh: Boolean = false) {
            val reqId = currentId
            if (reqId <= 0L) return
            if (cachedAlignmentSongId != reqId) {
                alignmentCache.clear()
                cachedAlignmentSongId = reqId
            }
            val track = CurrentLyricsSourceStatus.currentTrackProvider?.invoke(reqId)
            val queryTitle = track?.title?.takeIf(String::isNotBlank) ?: currentSong?.title.orEmpty()
            val queryArtist = track?.artist?.takeIf(String::isNotBlank) ?: currentSong?.artist.orEmpty()
            if (queryTitle.isBlank()) return
            probingPlatforms = true
            browseError = null
            redraw()
            activePickerRedraw?.invoke()
            activeDetailRedraw?.invoke()
            browseWorker.execute {
                val outcome = runCatching {
                    com.tcrrry.lyrics.sources.DirectLyricsRepository().browseAllSources(
                        track = queryTitle,
                        artist = queryArtist,
                        album = track?.album.orEmpty(),
                        expectedDurationMs = track?.durationMs ?: 0L,
                        limitPerSource = 5,
                        appleMusicId = reqId,
                        forceRefresh = forceRefresh,
                    )
                }
                val precomputed = HashMap<String, com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.AlignmentAnalysis>()
                outcome.getOrNull()?.let { all ->
                    all.values.flatten().forEach { item ->
                        if (item.score >= 50 && item.lyrics.isNotBlank()) {
                            TcrrryLyricsHistory.remember(activity, reqId, item)
                        }
                    }
                    val doc = CurrentLyricsSourceStatus.activeDocument(reqId)
                    if (!doc.isNullOrBlank()) {
                        val docHash = doc.hashCode()
                        for ((src, items) in all) {
                            val ov = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference
                                .platformOverride(activity, reqId, src)
                            val transPick = items.firstOrNull { it.translatedLyrics.isNotBlank() }
                            val pronPick = items.firstOrNull {
                                com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(it.lyrics, it.romanizedLyrics, it.romanizedWordLyrics, it.wordLyrics)
                            }
                            for (pick in listOfNotNull(transPick, pronPick).distinctBy { it.recordId }) {
                                val cacheKey = "$docHash|${pick.source}|${pick.recordId}|${ov.offsetMs}|${ov.forceAlign}"
                                runCatching {
                                    com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.analyzeAlignment(
                                        primary = doc,
                                        source = pick,
                                        manualOffsetMs = ov.offsetMs,
                                        forceAlign = ov.forceAlign,
                                    )
                                }.getOrNull()?.let { precomputed[cacheKey] = it }
                            }
                        }
                    }
                }
                uiHandler.post {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed || currentId != reqId) return@post
                    probingPlatforms = false
                    browseCompleted = true
                    outcome.onSuccess { all ->
                        discovered = all
                        browseError = null
                        if (cachedAlignmentSongId == reqId) {
                            alignmentCache.putAll(precomputed)
                        }
                    }.onFailure { err ->
                        browseError = err.message?.take(60) ?: err.javaClass.simpleName
                    }
                    redraw()
                    activePickerRedraw?.invoke()
                    activeDetailRedraw?.invoke()
                }
            }
        }

        fun candidatesForPlatform(source: String): List<com.tcrrry.lyrics.sources.DirectLyricsRepository.Result> {
            val ovRec = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference
                .platformOverride(activity, currentId, source).recordId
            val merged = (TcrrryLyricsHistory.entries(activity, currentId).filter { it.source == source } +
                discovered[source].orEmpty()).distinctBy { it.recordId }
            return if (ovRec != null) {
                merged.sortedByDescending { it.recordId == ovRec }
            } else merged
        }

        fun hasAmppTrack(isPronunciation: Boolean): Boolean {
            val hostHas = CurrentLyricsSourceStatus.availableHostSourcesProvider?.invoke(currentId).orEmpty().any {
                if (isPronunciation) it.hasOwnPronunciation else it.hasOwnTranslation
            }
            if (hostHas) return true
            val hostDocsHas = CurrentLyricsSourceStatus.hostDocumentsProvider?.invoke(currentId).orEmpty().any { raw ->
                val norm = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(raw)
                val cleaned = if (isPronunciation) com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.cleanRedundantPronunciation(norm) else norm
                com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.subtitleValues(cleaned, isPronunciation).values.any { it.isNotBlank() }
            }
            if (hostDocsHas) return true
            val appliedProvider = LyricsSourceMenuPolicy.provider(CurrentLyricsSourceStatus.appliedSource(activity, currentId))
            if (appliedProvider == LyricsSourceMenuPolicy.AMPP) {
                val rawDoc = CurrentLyricsSourceStatus.activeDocument(currentId)
                if (!rawDoc.isNullOrBlank()) {
                    val origins = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.read(rawDoc)
                    val set = if (isPronunciation) origins?.pronunciation else origins?.translation
                    if (set != null && set.any { it in setOf("native", "author", "custom", LyricsSourceMenuPolicy.AMPP) || it.startsWith("ampp:") }) {
                        return true
                    }
                    val norm = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(rawDoc)
                    val cleaned = if (isPronunciation) com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.cleanRedundantPronunciation(norm) else norm
                    if (com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.subtitleValues(cleaned, isPronunciation).values.any { it.isNotBlank() }) {
                        return true
                    }
                }
            }
            return false
        }

        fun applyAuxiliaryChange(msg: String?) {
            if (currentId > 0L) {
                reloadBtn.isEnabled = false
                reloadBtn.alpha = .45f
            }
            CurrentLyricsSourceStatus.reloadAuxiliaries(currentId, activity) { result ->
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    toast(activity, result.message)
                    onChanged()
                    if (dialog.isShowing) {
                        reloadBtn.isEnabled = currentId > 0L
                        reloadBtn.alpha = if (reloadBtn.isEnabled) 1f else .45f
                        redraw()
                        activePickerRedraw?.invoke()
                        activeDetailRedraw?.invoke()
                    }
                }
            }
            if (!msg.isNullOrBlank()) {
                toast(activity, msg)
            }
            onChanged()
            redraw()
        }

        fun auxHealthBadge(
            status: com.tcrrry.lyrics.engine.hook.AuxCheckStatus?,
            countText: String,
        ): Triple<String, Int, Int> = when (status) {
            com.tcrrry.lyrics.engine.hook.AuxCheckStatus.OK ->
                Triple("正常 $countText", 0xFF30D158.toInt(), 0x2630D158)
            com.tcrrry.lyrics.engine.hook.AuxCheckStatus.PARTIAL ->
                Triple("部分 $countText", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
            com.tcrrry.lyrics.engine.hook.AuxCheckStatus.FAILED ->
                Triple(if (countText.isNotBlank()) "失败 $countText" else "失败", 0xFFFF453A.toInt(), 0x26FF453A)
            com.tcrrry.lyrics.engine.hook.AuxCheckStatus.NOT_NEEDED ->
                Triple("无需", 0xFF8E8E93.toInt(), 0x268E8E93)
            com.tcrrry.lyrics.engine.hook.AuxCheckStatus.LOADING ->
                Triple("装载中", 0xFF0A84FF.toInt(), 0x260A84FF)
            null ->
                Triple("未加载", 0xFF8E8E93.toInt(), 0x268E8E93)
        }

        data class PlatformStatusInfo(
            val badgeText: String,
            val badgeColor: Int,
            val badgeBg: Int,
            val detailText: String,
        )

        fun platformStatusInfo(source: String, isPronunciation: Boolean): PlatformStatusInfo {
            val loadedCounts = com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.loadedLineCounts(
                activity,
                currentId,
                isPronunciation,
            )
            val loaded = loadedCounts[source] ?: 0
            val ov = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.platformOverride(activity, currentId, source)
            val kind = if (isPronunciation) "发音" else "译文"
            if (loaded > 0) {
                val extra = buildList {
                    if (ov.offsetMs != 0L) add("偏移 ${formatSignedSec(ov.offsetMs)}")
                    if (ov.forceAlign) add("强制对齐")
                }.joinToString(" · ")
                return PlatformStatusInfo(
                    badgeText = "已加载 $loaded 句",
                    badgeColor = 0xFF30D158.toInt(),
                    badgeBg = 0x2630D158,
                    detailText = extra,
                )
            }
            val candidates = candidatesForPlatform(source)
            if (candidates.isEmpty()) {
                return when {
                    probingPlatforms -> PlatformStatusInfo(
                        "检索中", 0xFF0A84FF.toInt(), 0x260A84FF, "",
                    )
                    !browseCompleted -> PlatformStatusInfo(
                        "未检索", 0xFF8E8E93.toInt(), 0x268E8E93, "",
                    )
                    browseError != null -> PlatformStatusInfo(
                        "搜索失败", 0xFFFF453A.toInt(), 0x26FF453A,
                        "搜索失败 · 点进重试 ›",
                    )
                    else -> PlatformStatusInfo(
                        "未找到", 0xFF8E8E93.toInt(), 0x268E8E93, "",
                    )
                }
            }
            val auxCandidates = candidates.filter {
                if (isPronunciation) com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(it.lyrics, it.romanizedLyrics, it.romanizedWordLyrics, it.wordLyrics)
                else it.translatedLyrics.isNotBlank()
            }
            if (auxCandidates.isEmpty()) {
                return PlatformStatusInfo(
                    badgeText = "无$kind",
                    badgeColor = 0xFF8E8E93.toInt(),
                    badgeBg = 0x268E8E93,
                    detailText = "",
                )
            }
            val rawDoc = CurrentLyricsSourceStatus.activeDocument(currentId)
            if (rawDoc.isNullOrBlank()) {
                return PlatformStatusInfo(
                    badgeText = "已找到",
                    badgeColor = 0xFF0A84FF.toInt(),
                    badgeBg = 0x260A84FF,
                    detailText = "",
                )
            }
            val pick = auxCandidates.first()
            if (cachedAlignmentSongId != currentId) {
                alignmentCache.clear()
                cachedAlignmentSongId = currentId
            }
            if (alignmentCache.size > 64) alignmentCache.clear()
            val cacheKey = "${rawDoc.hashCode()}|${pick.source}|${pick.recordId}|${ov.offsetMs}|${ov.forceAlign}"
            val analysis = alignmentCache.getOrPut(cacheKey) {
                com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.analyzeAlignment(
                    primary = rawDoc,
                    source = pick,
                    manualOffsetMs = ov.offsetMs,
                    forceAlign = ov.forceAlign,
                )
            }
            val autoBest = maxOf(analysis.directMatched, analysis.shiftedMatched)
            return when {
                ov.forceAlign && analysis.forceMatched > 0 -> PlatformStatusInfo(
                    "可强制 ${analysis.forceMatched} 句", 0xFF0A84FF.toInt(), 0x260A84FF, "",
                )
                analysis.shiftedMatched > analysis.directMatched && analysis.autoShiftMs != 0L -> PlatformStatusInfo(
                    "自动微调 $autoBest 句", 0xFF30D158.toInt(), 0x2630D158, "",
                )
                analysis.directMatched > 0 -> PlatformStatusInfo(
                    "可对齐 ${analysis.directMatched} 句", 0xFF0A84FF.toInt(), 0x260A84FF, "",
                )
                else -> {
                    val deltaHint = analysis.medianDeltaMs?.let { "差 ${formatSignedSec(it)} · " }.orEmpty()
                    PlatformStatusInfo(
                        "已找到·未对齐", 0xFFFF9F0A.toInt(), 0x26FF9F0A,
                        "${deltaHint}点进调整偏移或强制使用 ›",
                    )
                }
            }
        }

        fun showPlatformAuxDetailDialog(
            source: String,
            isPronunciation: Boolean,
            onPickerRedraw: () -> Unit,
        ) {
            val detailBody = card(activity)
            val kindLabel = if (isPronunciation) "发音" else "译文"
            detailBody.addView(title(activity, "$source ${kindLabel}详情", 20f))
            val subtitleView = label(activity, "", 12.5f, colors.secondary)
            detailBody.addView(subtitleView, fullMargin(activity, 4))
            val contentBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutTransition = android.animation.LayoutTransition()
            }
            detailBody.addView(contentBox, fullMargin(activity, 10))

            val useBtn = action(activity, "使用此来源", emphasized = true) {}
            val closeDetailBtn = action(activity, "关闭") {}
            val detailFooter = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 16))
                addView(pairedActions(activity, useBtn, closeDetailBtn))
            }
            val detailDialog = bubbleDialog(activity, detailBody, footer = detailFooter, compact = true)
            closeDetailBtn.setOnClickListener { detailDialog.dismiss() }

            var expandedList = false

            fun miniStepBtn(caption: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(activity).apply {
                text = caption
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(if (accent) colors.primary else colors.text)
                setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
                minimumHeight = dp(activity, 34)
                val fill = if (accent) colors.selected else if (colors.dark) 0x22FFFFFF else colors.raised
                val stroke = if (accent) colors.primary else colors.outline
                background = shape(activity, fill, 9, stroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = accent)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }

            lateinit var redrawDetail: () -> Unit
            redrawDetail = {
                val ov = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.platformOverride(activity, currentId, source)
                val activePref = if (isPronunciation) {
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.pronunciationSource(activity, currentId)
                } else {
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, currentId)
                }
                val loaded = com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.loadedLineCounts(
                    activity, currentId, isPronunciation,
                )[source] ?: 0
                val candidates = candidatesForPlatform(source)
                val auxCandidates = candidates.filter {
                    if (isPronunciation) com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(it.lyrics, it.romanizedLyrics, it.romanizedWordLyrics, it.wordLyrics)
                    else it.translatedLyrics.isNotBlank()
                }
                val activeCand = ov.recordId?.let { recId -> candidates.firstOrNull { it.recordId == recId } }
                    ?: auxCandidates.firstOrNull()
                    ?: candidates.firstOrNull()
                val rawDoc = CurrentLyricsSourceStatus.activeDocument(currentId)
                val analysis = if (!rawDoc.isNullOrBlank() && activeCand != null) {
                    com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.analyzeAlignment(
                        primary = rawDoc,
                        source = activeCand,
                        manualOffsetMs = ov.offsetMs,
                        forceAlign = ov.forceAlign,
                    )
                } else null

                subtitleView.text = "${currentSong?.title.orEmpty()} · " + if (loaded > 0) {
                    "已加载 $loaded 句$kindLabel"
                } else {
                    platformStatusInfo(source, isPronunciation).badgeText
                }

                contentBox.removeAllViews()
                val glassFill = if (colors.dark) 0x22FFFFFF else 0xB8FFFFFF.toInt()
                val glassStroke = if (colors.dark) 0x36FFFFFF else 0x1F000000

                // Card 1: 对齐校正与强制使用
                val alignCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                    background = shape(activity, glassFill, 14, glassStroke)
                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                    addView(LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(title(activity, "对齐校正与强制使用", 14.5f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        val autoBestDetail = if (analysis == null) 0 else maxOf(analysis.directMatched, analysis.shiftedMatched)
                        val alignBadge = when {
                            analysis == null -> Triple("待分析", 0xFF8E8E93.toInt(), 0x268E8E93)
                            ov.forceAlign -> Triple("强制 ${analysis.forceMatched}/${analysis.totalPrimaryLines}", 0xFF0A84FF.toInt(), 0x260A84FF)
                            ov.offsetMs != 0L -> Triple("校正 ${analysis.shiftedMatched}/${analysis.totalPrimaryLines}", 0xFF30D158.toInt(), 0x2630D158)
                            analysis.shiftedMatched > analysis.directMatched && analysis.autoShiftMs != 0L ->
                                Triple("自动微调 $autoBestDetail/${analysis.totalPrimaryLines}", 0xFF30D158.toInt(), 0x2630D158)
                            analysis.directMatched > 0 -> Triple("对齐 ${analysis.directMatched}/${analysis.totalPrimaryLines}", 0xFF30D158.toInt(), 0x2630D158)
                            analysis.autoShiftMs != 0L -> Triple("差${formatSignedSec(analysis.autoShiftMs)}", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
                            else -> Triple("未对齐", 0xFFFF453A.toInt(), 0x26FF453A)
                        }
                        addView(statusPill(activity, alignBadge.first, alignBadge.second, alignBadge.third))
                    })
                    val alignSummary = when {
                        rawDoc.isNullOrBlank() -> "暂无主歌词"
                        activeCand == null -> "暂无候选歌词"
                        analysis == null -> "正在分析…"
                        ov.forceAlign -> "已开启强制使用：对齐 ${analysis.forceMatched}/${analysis.totalPrimaryLines} 句"
                        ov.offsetMs != 0L -> "偏移 ${formatSignedSec(ov.offsetMs)} · 对齐 ${analysis.shiftedMatched}/${analysis.totalPrimaryLines} 句"
                        analysis.shiftedMatched > analysis.directMatched && analysis.autoShiftMs != 0L ->
                            "自动微调 ${formatSignedSec(analysis.autoShiftMs)} · 对齐 ${analysis.shiftedMatched}/${analysis.totalPrimaryLines} 句"
                        analysis.directMatched >= maxOf(3, analysis.totalPrimaryLines / 3) ->
                            "自动对齐 ${analysis.directMatched}/${analysis.totalPrimaryLines} 句"
                        else ->
                            "对齐 ${analysis.directMatched}/${analysis.totalPrimaryLines} 句（可调偏移或强制使用）"
                    }
                    addView(label(activity, alignSummary, 12f, colors.secondary), fullMargin(activity, 5))

                    val offLabel = label(
                        activity,
                        if (ov.offsetMs == 0L) "时间轴偏移：0.0s（自动校正）" else "时间轴偏移：${formatSignedSec(ov.offsetMs)}",
                        12.5f,
                        colors.text,
                    )
                    addView(offLabel, fullMargin(activity, 8))

                    val stepRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        val steps = listOf("-1s" to -1_000L, "-0.5s" to -500L, "归零" to 0L, "+0.5s" to 500L, "+1s" to 1_000L)
                        steps.forEachIndexed { idx, (lbl, delta) ->
                            val btn = miniStepBtn(lbl, accent = delta == 0L && ov.offsetMs == 0L) {
                                val nextOff = if (delta == 0L) 0L else (ov.offsetMs + delta).coerceIn(-15_000L, 15_000L)
                                com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPlatformOverride(
                                    activity, currentId, source, ov.copy(offsetMs = nextOff),
                                )
                                redrawDetail()
                            }
                            addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (idx > 0) marginStart = dp(activity, 4)
                            })
                        }
                    }
                    addView(stepRow, fullMargin(activity, 6))

                    if (analysis != null && kotlin.math.abs(analysis.autoShiftMs) >= 500L && analysis.autoShiftMs != ov.offsetMs) {
                        addView(
                            action(activity, "应用检测偏移（${formatSignedSec(analysis.autoShiftMs)}）") {
                                com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPlatformOverride(
                                    activity, currentId, source, ov.copy(offsetMs = analysis.autoShiftMs),
                                )
                                redrawDetail()
                            }.apply { minimumHeight = dp(activity, 38) },
                            fullMargin(activity, 6),
                        )
                    }

                    addView(
                        binaryChoice(activity, "强制使用", ov.forceAlign) { enabled ->
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPlatformOverride(
                                activity, currentId, source, ov.copy(forceAlign = enabled),
                            )
                            redrawDetail()
                        },
                        fullMargin(activity, 8),
                    )
                }
                contentBox.addView(alignCard, fullMargin(activity, 0))

                // Card 2: 可选平台版本
                val candCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                    background = shape(activity, glassFill, 14, glassStroke)
                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
                    addView(LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(
                            title(activity, "可选${source}版本（${candidates.size}）", 14.5f),
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                        )
                        addView(
                            miniStepBtn(if (probingPlatforms) "搜索中" else "重新搜索", accent = false) {
                                if (!probingPlatforms) fetchPlatformAvailability(forceRefresh = true)
                            }.apply { isEnabled = !probingPlatforms },
                        )
                    })

                    if (candidates.isEmpty()) {
                        addView(
                            label(
                                activity,
                                when {
                                    probingPlatforms -> "正在搜索 $source 歌词版本…"
                                    browseError != null -> "搜索失败：$browseError"
                                    else -> "未搜到 $source 歌词版本，可点右上角「重新搜索」"
                                },
                                12f,
                                colors.secondary,
                            ),
                            fullMargin(activity, 6),
                        )
                    } else {
                        val visible = if (expandedList || candidates.size <= 3) candidates else candidates.take(3)
                        visible.forEachIndexed { idx, cand ->
                            val hasKind = if (isPronunciation) {
                                com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(cand.lyrics, cand.romanizedLyrics, cand.romanizedWordLyrics, cand.wordLyrics)
                            } else cand.translatedLyrics.isNotBlank()
                            val selectedThis = cand.recordId == activeCand?.recordId
                            val cAnalysis = if (hasKind && !rawDoc.isNullOrBlank()) {
                                com.tcrrry.lyrics.engine.hook.CrossSourceAuxiliary.analyzeAlignment(
                                    rawDoc, cand, manualOffsetMs = ov.offsetMs, forceAlign = ov.forceAlign,
                                )
                            } else null
                            val (cb, cc, cbg) = when {
                                !hasKind -> Triple("无$kindLabel", 0xFF8E8E93.toInt(), 0x268E8E93)
                                cAnalysis == null -> Triple("含$kindLabel", 0xFF0A84FF.toInt(), 0x260A84FF)
                                ov.forceAlign && cAnalysis.forceMatched > 0 -> Triple("强制 ${cAnalysis.forceMatched}句", 0xFF0A84FF.toInt(), 0x260A84FF)
                                cAnalysis.shiftedMatched > cAnalysis.directMatched && cAnalysis.autoShiftMs != 0L ->
                                    Triple("微调 ${cAnalysis.shiftedMatched}句", 0xFF30D158.toInt(), 0x2630D158)
                                cAnalysis.directMatched > 0 -> Triple("可对齐 ${cAnalysis.directMatched}句", 0xFF30D158.toInt(), 0x2630D158)
                                else -> Triple("仅强制 ${cAnalysis.forceMatched}句", 0xFFFF9F0A.toInt(), 0x26FF9F0A)
                            }
                            val cFill = if (selectedThis) colors.selected else if (colors.dark) 0x1AFFFFFF else 0x88FFFFFF.toInt()
                            val cStroke = if (selectedThis) colors.primary else colors.outline
                            val candItem = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(activity, 11), dp(activity, 9), dp(activity, 11), dp(activity, 9))
                                background = shape(activity, cFill, 12, cStroke)
                                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = selectedThis)
                                isClickable = true
                                isFocusable = true
                                addView(LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    addView(label(activity, if (selectedThis) "◉" else "○", 14f, if (selectedThis) colors.primary else colors.muted).apply {
                                        setPadding(0, 0, dp(activity, 6), 0)
                                    })
                                    addView(
                                        title(activity, cand.title.ifBlank { currentSong?.title.orEmpty() }, 13.5f).apply {
                                            setTextColor(if (selectedThis) colors.primary else colors.text)
                                            maxLines = 1
                                            ellipsize = android.text.TextUtils.TruncateAt.END
                                        },
                                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                                    )
                                    addView(statusPill(activity, cb, cc, cbg))
                                })
                                val meta = listOfNotNull(
                                    cand.artist.takeIf(String::isNotBlank),
                                    cand.album.takeIf(String::isNotBlank),
                                ).joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    addView(label(activity, meta, 11.5f, colors.secondary).apply {
                                        maxLines = 1
                                        ellipsize = android.text.TextUtils.TruncateAt.END
                                    }, fullMargin(activity, 3))
                                }
                                setOnClickListener {
                                    TcrrryLyricsHistory.remember(activity, currentId, cand)
                                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPlatformOverride(
                                        activity, currentId, source, ov.copy(recordId = cand.recordId),
                                    )
                                    if (isPronunciation) {
                                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPronunciationSource(activity, currentId, source)
                                    } else {
                                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(activity, currentId, source)
                                    }
                                    applyAuxiliaryChange("${kindLabel}已选用 $source 指定版本，正在装载…")
                                    redrawDetail()
                                    onPickerRedraw()
                                }
                            }
                            addView(candItem, fullMargin(activity, if (idx == 0) 8 else 6))
                        }
                        if (candidates.size > 3) {
                            addView(
                                action(
                                    activity,
                                    if (expandedList) "收起 ⌃" else "展开更多（还有 ${candidates.size - 3} 条） ⌄",
                                ) {
                                    expandedList = !expandedList
                                    redrawDetail()
                                }.apply { minimumHeight = dp(activity, 36) },
                                fullMargin(activity, 6),
                            )
                        }
                    }
                }
                contentBox.addView(candCard, fullMargin(activity, 8))

                useBtn.text = if (activePref == source) "重新装载此来源" else "使用此来源"
            }

            useBtn.setOnClickListener {
                if (currentId <= 0L) return@setOnClickListener
                val ov = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.platformOverride(activity, currentId, source)
                val candidates = candidatesForPlatform(source)
                val chosenCand = ov.recordId?.let { recId -> candidates.firstOrNull { it.recordId == recId } }
                    ?: candidates.firstOrNull {
                        if (isPronunciation) com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.hasUsablePronunciation(it.lyrics, it.romanizedLyrics, it.romanizedWordLyrics, it.wordLyrics)
                        else it.translatedLyrics.isNotBlank()
                    }
                if (chosenCand != null) {
                    TcrrryLyricsHistory.remember(activity, currentId, chosenCand)
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPlatformOverride(
                        activity, currentId, source, ov.copy(recordId = chosenCand.recordId),
                    )
                }
                if (isPronunciation) {
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPronunciationSource(activity, currentId, source)
                } else {
                    com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(activity, currentId, source)
                }
                detailDialog.dismiss()
                applyAuxiliaryChange("${kindLabel}已设为：$source")
                onPickerRedraw()
            }

            activeDetailRedraw = { if (detailDialog.isShowing) redrawDetail() }
            detailDialog.setOnDismissListener { activeDetailRedraw = null }
            redrawDetail()
            detailDialog.show()
        }

        fun buildTranslationOptions(): List<AuxChoiceOption> {
            val saved = com.tcrrry.lyrics.engine.hook.SavedSongTranslationStore.read(activity, currentId)
            val transPrefs = activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE)
            val transMode = transPrefs.getString("mode", "off") ?: "off"
            val profile = TranslationApiProfiles.find(activity, transPrefs.getString("active_api_profile", null))
            val modelName = transPrefs.getString(TranslationApiProfiles.modelKey(profile.id), profile.defaultModel).orEmpty()
            val endpoint = transPrefs.getString(TranslationApiProfiles.endpointKey(profile.id), profile.defaultEndpoint).orEmpty()
            val hasApiKey = SecretStorage(activity, profile.id).read().isNotBlank()
            val apiConfigured = endpoint.startsWith("https://") && modelName.isNotBlank() && hasApiKey
            val offlineInstalled = com.tcrrry.lyrics.plugin.EmbeddedOfflineModels.find(activity) != null
            val loadedCounts = com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.loadedLineCounts(activity, currentId, isPronunciation = false)
            val hasAmpp = hasAmppTrack(isPronunciation = false)
            val amppLoaded = loadedCounts[com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP] ?: 0
            val qqInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ, isPronunciation = false)
            val neInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE, isPronunciation = false)
            val kgInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU, isPronunciation = false)
            val apiLoaded = loadedCounts[com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED] ?: 0
            val offlineLoaded = loadedCounts[com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.OFFLINE] ?: 0

            return listOf(
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP,
                    title = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP,
                    badgeText = when {
                        amppLoaded > 0 -> "已加载 $amppLoaded 句"
                        hasAmpp -> "有译文"
                        else -> "无译文"
                    },
                    badgeColor = when {
                        amppLoaded > 0 -> 0xFF30D158.toInt()
                        hasAmpp -> 0xFF0A84FF.toInt()
                        else -> 0xFF8E8E93.toInt()
                    },
                    badgeBg = when {
                        amppLoaded > 0 -> 0x2630D158
                        hasAmpp -> 0x260A84FF
                        else -> 0x268E8E93
                    },
                    detail = "",
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ,
                    title = "QQ音乐",
                    badgeText = qqInfo.badgeText,
                    badgeColor = qqInfo.badgeColor,
                    badgeBg = qqInfo.badgeBg,
                    detail = qqInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ,
                            isPronunciation = false,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE,
                    title = "网易云音乐",
                    badgeText = neInfo.badgeText,
                    badgeColor = neInfo.badgeColor,
                    badgeBg = neInfo.badgeBg,
                    detail = neInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE,
                            isPronunciation = false,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU,
                    title = "酷狗音乐",
                    badgeText = kgInfo.badgeText,
                    badgeColor = kgInfo.badgeColor,
                    badgeBg = kgInfo.badgeBg,
                    detail = kgInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU,
                            isPronunciation = false,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED,
                    title = "API",
                    badgeText = when {
                        apiLoaded > 0 -> "已加载 $apiLoaded 句"
                        saved != null -> "已保存 ${saved.entries.size} 句"
                        !hasApiKey -> "未填密钥"
                        !apiConfigured -> "配置不全"
                        else -> "已配置·未生成"
                    },
                    badgeColor = when {
                        apiLoaded > 0 -> 0xFF30D158.toInt()
                        saved != null || apiConfigured -> 0xFF0A84FF.toInt()
                        else -> 0xFFFF9F0A.toInt()
                    },
                    badgeBg = when {
                        apiLoaded > 0 -> 0x2630D158
                        saved != null || apiConfigured -> 0x260A84FF
                        else -> 0x26FF9F0A
                    },
                    detail = when {
                        !hasApiKey -> "点进填写密钥 ›"
                        !apiConfigured -> "点进补全配置 ›"
                        else -> ""
                    },
                    keepPickerOpenAndRun = { redrawPicker ->
                        showApiTranslationDetailDialog(activity, currentId, currentSong) {
                            onChanged()
                            redraw()
                            redrawPicker()
                        }
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.OFFLINE,
                    title = "机翻",
                    badgeText = when {
                        offlineLoaded > 0 -> "已补 $offlineLoaded 句"
                        !offlineInstalled -> "未安装"
                        transMode == "off" -> "可用·未开启"
                        else -> "可用·未触发"
                    },
                    badgeColor = when {
                        offlineLoaded > 0 -> 0xFF30D158.toInt()
                        !offlineInstalled -> 0xFFFF9F0A.toInt()
                        transMode == "off" -> 0xFF8E8E93.toInt()
                        else -> 0xFF0A84FF.toInt()
                    },
                    badgeBg = when {
                        offlineLoaded > 0 -> 0x2630D158
                        !offlineInstalled -> 0x26FF9F0A
                        transMode == "off" -> 0x268E8E93
                        else -> 0x260A84FF
                    },
                    detail = if (offlineInstalled) "" else "需先安装「Tcrrry 离线翻译」插件",
                ),
            )
        }

        fun buildPronunciationOptions(): List<AuxChoiceOption> {
            val pronPrefs = activity.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
            val offlinePronReady = pronPrefs.getBoolean("enabled", true) ||
                pronPrefs.getBoolean("korean_enabled", true) ||
                pronPrefs.getBoolean("cantonese_$currentId", false)
            val loadedCounts = com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.loadedLineCounts(activity, currentId, isPronunciation = true)
            val hasAmpp = hasAmppTrack(isPronunciation = true)
            val amppLoaded = loadedCounts[com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP] ?: 0
            val qqInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ, isPronunciation = true)
            val neInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE, isPronunciation = true)
            val kgInfo = platformStatusInfo(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU, isPronunciation = true)
            val offlineLoaded = loadedCounts[com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.OFFLINE] ?: 0

            return listOf(
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP,
                    title = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP,
                    badgeText = when {
                        amppLoaded > 0 -> "已加载 $amppLoaded 句"
                        hasAmpp -> "有发音"
                        else -> "无发音"
                    },
                    badgeColor = when {
                        amppLoaded > 0 -> 0xFF30D158.toInt()
                        hasAmpp -> 0xFF0A84FF.toInt()
                        else -> 0xFF8E8E93.toInt()
                    },
                    badgeBg = when {
                        amppLoaded > 0 -> 0x2630D158
                        hasAmpp -> 0x260A84FF
                        else -> 0x268E8E93
                    },
                    detail = "",
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ,
                    title = "QQ音乐",
                    badgeText = qqInfo.badgeText,
                    badgeColor = qqInfo.badgeColor,
                    badgeBg = qqInfo.badgeBg,
                    detail = qqInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ,
                            isPronunciation = true,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE,
                    title = "网易云音乐",
                    badgeText = neInfo.badgeText,
                    badgeColor = neInfo.badgeColor,
                    badgeBg = neInfo.badgeBg,
                    detail = neInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.NETEASE,
                            isPronunciation = true,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU,
                    title = "酷狗音乐",
                    badgeText = kgInfo.badgeText,
                    badgeColor = kgInfo.badgeColor,
                    badgeBg = kgInfo.badgeBg,
                    detail = kgInfo.detailText,
                    keepPickerOpenAndRun = { redrawPicker ->
                        showPlatformAuxDetailDialog(
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.KUGOU,
                            isPronunciation = true,
                            redrawPicker,
                        )
                    },
                ),
                AuxChoiceOption(
                    value = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.OFFLINE,
                    title = "机翻",
                    badgeText = when {
                        offlineLoaded > 0 -> "已补 $offlineLoaded 句"
                        !offlinePronReady -> "未开启"
                        else -> "可用·未触发"
                    },
                    badgeColor = when {
                        offlineLoaded > 0 -> 0xFF30D158.toInt()
                        !offlinePronReady -> 0xFFFF9F0A.toInt()
                        else -> 0xFF0A84FF.toInt()
                    },
                    badgeBg = when {
                        offlineLoaded > 0 -> 0x2630D158
                        !offlinePronReady -> 0x26FF9F0A
                        else -> 0x260A84FF
                    },
                    detail = if (offlinePronReady) "" else "本地注音开关均已关闭",
                ),
            )
        }

        redraw = {
            val transPref = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, currentId)
            val pronPref = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.pronunciationSource(activity, currentId)
            val effectiveTrans = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectiveTranslationSource(activity, currentId)
            val effectivePron = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectivePronunciationSource(activity, currentId)
            val saved = com.tcrrry.lyrics.engine.hook.SavedSongTranslationStore.read(activity, currentId)
            val snapshot = com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.inspect(activity, currentId)
            val transItem = snapshot.items.firstOrNull { it.title == "译文装载" }
            val pronItem = snapshot.items.firstOrNull { it.title == "发音装载" }

            songLine.text = "${currentSong?.title.orEmpty()} · ${currentSong?.artist.orEmpty()}\n${snapshot.sourceDescription}"
            summaryLine.text = snapshot.summaryLine()
            summaryLine.setTextColor(
                if (snapshot.failureReasons.isNotEmpty() && snapshot.needsTranslationLines > 0 && snapshot.translatedLines == 0) {
                    0xFFFF453A.toInt()
                } else {
                    colors.text
                },
            )
            reloadBtn.isEnabled = currentId > 0L
            reloadBtn.alpha = if (reloadBtn.isEnabled) 1f else .45f

            val autoCrossSource = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.autoCrossSourceSupplement(activity)

            cardsBox.removeAllViews()
            val glassFill = if (colors.dark) 0x22FFFFFF else 0xB8FFFFFF.toInt()
            val glassStroke = if (colors.dark) 0x36FFFFFF else 0x1F000000

            // Card 1: 译文（合并装载检测 + 来源调整）
            val transCount = if (snapshot.hasDocument && snapshot.needsTranslationLines > 0) {
                "${snapshot.translatedLines}/${snapshot.needsTranslationLines}"
            } else ""
            val (transBadgeText, transBadgeColor, transBadgeBg) = auxHealthBadge(transItem?.status, transCount)
            val transStrategyText = if (transPref == null) {
                val activeLabel = effectiveTrans?.let {
                    if (it == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP) {
                        com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.detailedAmppLabel(activity, currentId, isPronunciation = false)
                    } else {
                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(it, false)
                    }
                } ?: "未命中"
                "自动 · $activeLabel"
            } else {
                val manualLabel = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(transPref, false)
                val savedNote = if (transPref == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.API_SAVED && saved != null) {
                    " · ${saved.entries.size} 句"
                } else ""
                "手动 · $manualLabel$savedNote"
            }
            val transDetailText = if (!snapshot.hasDocument ||
                transItem?.status == com.tcrrry.lyrics.engine.hook.AuxCheckStatus.FAILED ||
                transItem?.status == com.tcrrry.lyrics.engine.hook.AuxCheckStatus.PARTIAL
            ) {
                transItem?.detail ?: "尚未检测到译文"
            } else ""

            val transCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                background = shape(activity, glassFill, 14, glassStroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
                isClickable = true
                isFocusable = true
                isEnabled = currentId > 0L
                alpha = if (isEnabled) 1f else .5f
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(title(activity, "译文", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(statusPill(activity, transBadgeText, transBadgeColor, transBadgeBg))
                    addView(
                        label(activity, "›", 20f, colors.muted).apply {
                            gravity = Gravity.CENTER
                        },
                        LinearLayout.LayoutParams(dp(activity, 20), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(activity, 6)
                        },
                    )
                })
                addView(label(activity, transStrategyText, 12.5f, colors.text), fullMargin(activity, 4))
                if (transDetailText.isNotBlank()) {
                    addView(label(activity, transDetailText, 12f, colors.secondary), fullMargin(activity, 4))
                }
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    showAuxiliaryChoicePicker(
                        activity = activity,
                        heading = "选择译文来源",
                        isPronunciation = false,
                        songTitle = currentSong?.title.orEmpty(),
                        selectedProvider = { com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, currentId) },
                        effectiveProvider = {
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectiveTranslationSource(activity, currentId)
                        },
                        optionsProvider = ::buildTranslationOptions,
                        effectiveLabelOverride = { eff ->
                            if (eff == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP) {
                                com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.detailedAmppLabel(activity, currentId, isPronunciation = false)
                            } else com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(eff, false)
                        },
                        registerLiveUpdate = { listener -> activePickerRedraw = listener },
                        onToggleAuto = { auto ->
                            val currentEffective = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectiveTranslationSource(activity, currentId)
                            val res = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setAutoTranslation(activity, currentId, auto, currentEffective)
                            val msg = if (auto) {
                                "译文已设为：自动"
                            } else {
                                "译文已设为手动：${com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(res, false)}"
                            }
                            applyAuxiliaryChange(msg)
                        },
                        onPickManual = { chosen ->
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setTranslationSource(activity, currentId, chosen)
                            applyAuxiliaryChange(
                                "译文已设为：${com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(chosen, false)}",
                            )
                        },
                    )
                }
            }
            cardsBox.addView(transCard, fullMargin(activity, 0))

            // Card 2: 发音（合并装载检测 + 来源调整）
            val pronCount = if (snapshot.hasDocument && snapshot.totalLines > 0) {
                "${snapshot.pronunciationLines}/${snapshot.totalLines}"
            } else ""
            val (pronBadgeText, pronBadgeColor, pronBadgeBg) = auxHealthBadge(pronItem?.status, pronCount)
            val pronStrategyText = if (pronPref == null) {
                val activeLabel = effectivePron?.let {
                    if (it == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP) {
                        com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.detailedAmppLabel(activity, currentId, isPronunciation = true)
                    } else {
                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(it, true)
                    }
                } ?: "未命中"
                "自动 · $activeLabel"
            } else {
                val manualLabel = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(pronPref, true)
                "手动 · $manualLabel"
            }
            val pronDetailText = if (!snapshot.hasDocument ||
                pronItem?.status == com.tcrrry.lyrics.engine.hook.AuxCheckStatus.FAILED ||
                pronItem?.status == com.tcrrry.lyrics.engine.hook.AuxCheckStatus.PARTIAL
            ) {
                pronItem?.detail ?: "尚未检测到发音"
            } else ""

            val pronCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 13), dp(activity, 11), dp(activity, 13), dp(activity, 11))
                background = shape(activity, glassFill, 14, glassStroke)
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
                isClickable = true
                isFocusable = true
                isEnabled = currentId > 0L
                alpha = if (isEnabled) 1f else .5f
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(title(activity, "发音", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(statusPill(activity, pronBadgeText, pronBadgeColor, pronBadgeBg))
                    addView(
                        label(activity, "›", 20f, colors.muted).apply {
                            gravity = Gravity.CENTER
                        },
                        LinearLayout.LayoutParams(dp(activity, 20), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(activity, 6)
                        },
                    )
                })
                addView(label(activity, pronStrategyText, 12.5f, colors.text), fullMargin(activity, 4))
                if (pronDetailText.isNotBlank()) {
                    addView(label(activity, pronDetailText, 12f, colors.secondary), fullMargin(activity, 4))
                }
                setOnClickListener {
                    if (!isEnabled) return@setOnClickListener
                    showAuxiliaryChoicePicker(
                        activity = activity,
                        heading = "选择发音来源",
                        isPronunciation = true,
                        songTitle = currentSong?.title.orEmpty(),
                        selectedProvider = { com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.pronunciationSource(activity, currentId) },
                        effectiveProvider = {
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectivePronunciationSource(activity, currentId)
                        },
                        optionsProvider = ::buildPronunciationOptions,
                        effectiveLabelOverride = { eff ->
                            if (eff == com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.AMPP) {
                                com.tcrrry.lyrics.engine.hook.AuxiliaryLoadDiagnostics.detailedAmppLabel(activity, currentId, isPronunciation = true)
                            } else com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(eff, true)
                        },
                        registerLiveUpdate = { listener -> activePickerRedraw = listener },
                        onToggleAuto = { auto ->
                            val currentEffective = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.resolveEffectivePronunciationSource(activity, currentId)
                            val res = com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setAutoPronunciation(activity, currentId, auto, currentEffective)
                            val msg = if (auto) {
                                "发音已设为：自动"
                            } else {
                                "发音已设为手动：${com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(res, true)}"
                            }
                            applyAuxiliaryChange(msg)
                        },
                        onPickManual = { chosen ->
                            com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setPronunciationSource(activity, currentId, chosen)
                            applyAuxiliaryChange(
                                "发音已设为：${com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.label(chosen, true)}",
                            )
                        },
                    )
                }
            }
            cardsBox.addView(pronCard, fullMargin(activity, 8))

            // Bottom compact toggle: 自动用其他源补齐
            val autoCrossRow = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    binaryChoice(activity, "自动用其他源补齐", autoCrossSource) { enabled ->
                        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setAutoCrossSourceSupplement(activity, enabled)
                        applyAuxiliaryChange(
                            if (enabled) "已开启自动用其他源补齐"
                            else "已关闭自动用其他源补齐",
                        )
                    }.apply {
                        textSize = 13f
                        minimumHeight = dp(activity, 38)
                        setPadding(dp(activity, 12), dp(activity, 7), dp(activity, 10), dp(activity, 7))
                    },
                )
                addView(
                    label(
                        activity,
                        if (autoCrossSource) "AM++ / QQ / 网易云 / 酷狗 → API → 机翻"
                        else "仅用当前或手动来源",
                        11f,
                        colors.muted,
                    ).apply {
                        setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
                    },
                    fullMargin(activity, 3),
                )
            }
            cardsBox.addView(autoCrossRow, fullMargin(activity, 10))
        }

        reloadBtn.setOnClickListener {
            if (currentId <= 0L) {
                toast(activity, "请先播放歌曲后重试")
                return@setOnClickListener
            }
            summaryLine.text = "正在重新装载当前歌曲的译文和发音…"
            summaryLine.setTextColor(colors.secondary)
            applyAuxiliaryChange(msg = null)
        }

        val songSub = CurrentLyricsSourceStatus.subscribeSongChanges { nextSong ->
            uiHandler.post {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                val nextId = nextSong?.appleMusicId ?: 0L
                if (nextId != currentId || nextSong?.title != currentSong?.title) {
                    currentId = nextId
                    currentSong = nextSong
                    discovered = emptyMap()
                    browseCompleted = false
                    browseError = null
                    probingPlatforms = false
                    redraw()
                    activePickerRedraw?.invoke()
                    activeDetailRedraw?.invoke()
                    if (currentId > 0L) fetchPlatformAvailability()
                }
            }
        }
        val appliedSub = CurrentLyricsSourceStatus.subscribeAppliedChanges { appliedId ->
            uiHandler.post {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                if (appliedId == currentId) {
                    redraw()
                    activePickerRedraw?.invoke()
                    activeDetailRedraw?.invoke()
                }
            }
        }

        dialog.setOnDismissListener {
            songSub.close()
            appliedSub.close()
            browseWorker.shutdownNow()
        }
        redraw()
        dialog.show()
        fetchPlatformAvailability()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun showSourceOrderEditor(activity: Activity, id: Long, refreshPage: () -> Unit) {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        val items = policy.sourceOrder(activity).toMutableList()
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, "自动匹配来源顺序", 20f))
        body.addView(label(activity, "长按或拖动右侧图标调整顺序；质量优先按此顺序首选，逐字优先按此顺序先找逐字再找逐行",
            12f, colors.secondary), fullMargin(activity, 6))
        val dialog = bubbleDialog(activity, body, compact = true)

        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        fun drawRows() {
            rows.removeAllViews()
            items.forEachIndexed { index, source ->
                val rank = label(activity, "${index + 1}.", 14f, colors.primary).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    minimumWidth = dp(activity, 24)
                }
                val name = title(activity, source, 15f)
                val handle = label(activity, "☰", 18f, colors.secondary).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 4), dp(activity, 6))
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(activity, 48)
                    setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                    background = shape(activity, colors.raised, 12, colors.outline)
                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
                    addView(rank)
                    addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(activity, 6)
                    })
                    addView(handle)
                }
                fun startDrag() = row.startDragAndDrop(null, View.DragShadowBuilder(row), row, 0)
                row.setOnLongClickListener { startDrag() }
                handle.setOnTouchListener { _, event ->
                    event.actionMasked == android.view.MotionEvent.ACTION_DOWN && startDrag()
                }
                rows.addView(row, fullMargin(activity, 8))
            }
        }

        // Plugin ZIPs ship DEX and assets without the RecyclerView Android resource table.
        rows.setOnDragListener { _, event ->
            val dragged = event.localState as? View
            val from = rows.indexOfChild(dragged)
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> from >= 0
                android.view.DragEvent.ACTION_DRAG_ENTERED,
                android.view.DragEvent.ACTION_DRAG_LOCATION,
                android.view.DragEvent.ACTION_DROP -> {
                    if (from !in items.indices) return@setOnDragListener false
                    var to = items.lastIndex
                    for (index in items.indices) {
                        if (event.y < rows.getChildAt(index).bottom) {
                            to = index
                            break
                        }
                    }
                    if (event.action == android.view.DragEvent.ACTION_DROP) {
                        if (from != to) items.add(to, items.removeAt(from))
                        rows.post { drawRows() }
                    } else {
                        for (index in items.indices) {
                            rows.getChildAt(index).alpha = if (index == to) 0.7f else 1f
                        }
                    }
                    true
                }
                android.view.DragEvent.ACTION_DRAG_EXITED,
                android.view.DragEvent.ACTION_DRAG_ENDED -> {
                    for (index in 0 until rows.childCount) rows.getChildAt(index).alpha = 1f
                    true
                }
                else -> false
            }
        }
        drawRows()
        body.addView(rows, fullMargin(activity, 8))
        val reset = action(activity, "恢复默认") {
            policy.resetSourceOrder(activity)
            CurrentLyricsSourceStatus.refreshSilently(id)
            dialog.dismiss()
            toast(activity, "已恢复默认歌词源顺序")
            refreshPage()
        }
        val save = action(activity, "保存顺序", emphasized = true) {
            policy.updateSourceOrder(activity, items)
            CurrentLyricsSourceStatus.refreshSilently(id)
            dialog.dismiss()
            toast(activity, "已更新歌词源顺序")
            refreshPage()
        }
        body.addView(pairedActions(activity, reset, save), fullMargin(activity, 12))
        dialog.show()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun showLyricLayoutOrderEditor(activity: Activity, onChanged: () -> Unit) {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        val items = policy.lyricLayoutOrder(activity).toMutableList()
        val colors = SettingsUiTheme.colors(activity)
        val body = card(activity)
        body.addView(title(activity, "歌词排版顺序", 20f))
        body.addView(label(activity, "长按拖动或点击右侧箭头调整上下位置；其中「平假名」需开启「翻译与注音 → 日语汉字假名注音」后显示",
            12f, colors.secondary), fullMargin(activity, 6))
        val dialog = bubbleDialog(activity, body, compact = true)

        val preview = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
            background = shape(activity, colors.raised, 12, colors.outline)
        }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        fun drawPreview() {
            preview.removeAllViews()
            preview.addView(label(activity, "效果预览", 11f, colors.secondary))
            items.forEach { slot ->
                val (sample, sizeSp, color, weight) = when (slot) {
                    com.tcrrry.lyrics.lyrickt.LyricLineSlot.PRONUNCIATION -> listOf("yozora  ·  发音", 12f, colors.secondary, 500)
                    com.tcrrry.lyrics.lyrickt.LyricLineSlot.MAIN -> listOf("夜空  ·  正文", 17f, colors.text, 700)
                    com.tcrrry.lyrics.lyrickt.LyricLineSlot.KANA -> listOf("よぞら  ·  平假名", 11f, colors.secondary, 600)
                    com.tcrrry.lyrics.lyrickt.LyricLineSlot.TRANSLATION -> listOf("仰望夜空  ·  翻译", 12f, colors.secondary, 500)
                }
                val text = label(activity, sample as String, sizeSp as Float, color as Int).apply {
                    typeface = if ((weight as Int) >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                preview.addView(text, fullMargin(activity, 3))
            }
        }

        lateinit var drawRows: () -> Unit
        fun moveSlot(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices || from == to) return
            items.add(to, items.removeAt(from))
            drawPreview()
            drawRows()
        }

        drawRows = {
            rows.removeAllViews()
            items.forEachIndexed { index, slot ->
                val rank = label(activity, "${index + 1}.", 14f, colors.primary).apply {
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    minimumWidth = dp(activity, 24)
                }
                val name = title(activity, policy.lyricLayoutSlotLabel(slot), 15f)
                fun arrowButton(symbol: String, desc: String, enabled: Boolean, step: Int) = label(
                    activity, symbol, 14f, colors.primary,
                ).apply {
                    contentDescription = desc
                    gravity = Gravity.CENTER
                    minimumWidth = dp(activity, 34)
                    minimumHeight = dp(activity, 34)
                    alpha = if (enabled) 1f else 0.28f
                    isClickable = enabled
                    isEnabled = enabled
                    setOnClickListener { if (enabled) moveSlot(index, index + step) }
                }
                val up = arrowButton("↑", "上移${policy.lyricLayoutSlotLabel(slot)}", index > 0, -1)
                val down = arrowButton("↓", "下移${policy.lyricLayoutSlotLabel(slot)}", index < items.lastIndex, 1)
                val handle = label(activity, "☰", 18f, colors.secondary).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 4), dp(activity, 6))
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(activity, 48)
                    setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                    background = shape(activity, colors.raised, 12, colors.outline)
                    SettingsGlassMaterial.mark(this, SettingsGlassKind.Button)
                    addView(rank)
                    addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(activity, 6)
                    })
                    addView(up)
                    addView(down)
                    addView(handle)
                }
                fun startDrag() = row.startDragAndDrop(null, View.DragShadowBuilder(row), row, 0)
                row.setOnLongClickListener { startDrag() }
                handle.setOnTouchListener { _, event ->
                    event.actionMasked == android.view.MotionEvent.ACTION_DOWN && startDrag()
                }
                rows.addView(row, fullMargin(activity, 8))
            }
        }

        rows.setOnDragListener { _, event ->
            val dragged = event.localState as? View
            val from = rows.indexOfChild(dragged)
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> from >= 0
                android.view.DragEvent.ACTION_DRAG_ENTERED,
                android.view.DragEvent.ACTION_DRAG_LOCATION,
                android.view.DragEvent.ACTION_DROP -> {
                    if (from !in items.indices) return@setOnDragListener false
                    var to = items.lastIndex
                    for (index in items.indices) {
                        if (event.y < rows.getChildAt(index).bottom) {
                            to = index
                            break
                        }
                    }
                    if (event.action == android.view.DragEvent.ACTION_DROP) {
                        if (from != to) items.add(to, items.removeAt(from))
                        rows.post { drawPreview(); drawRows() }
                    } else {
                        for (index in items.indices) {
                            rows.getChildAt(index).alpha = if (index == to) 0.7f else 1f
                        }
                    }
                    true
                }
                android.view.DragEvent.ACTION_DRAG_EXITED,
                android.view.DragEvent.ACTION_DRAG_ENDED -> {
                    for (index in 0 until rows.childCount) rows.getChildAt(index).alpha = 1f
                    true
                }
                else -> false
            }
        }

        drawPreview()
        drawRows()
        body.addView(preview, fullMargin(activity, 10))
        body.addView(rows, fullMargin(activity, 8))
        val reset = action(activity, "恢复默认") {
            policy.resetLyricLayoutOrder(activity)
            dialog.dismiss()
            toast(activity, "已恢复默认排版顺序")
            onChanged()
        }
        val save = action(activity, "保存顺序", emphasized = true) {
            policy.updateLyricLayoutOrder(activity, items)
            dialog.dismiss()
            toast(activity, "已更新歌词排版顺序")
            onChanged()
        }
        body.addView(pairedActions(activity, reset, save), fullMargin(activity, 12))
        dialog.show()
    }

    internal fun card(activity: Activity) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(activity, 18), dp(activity, 18), dp(activity, 18), dp(activity, 18))
        val colors = SettingsUiTheme.colors(activity)
        val glass = supportsSettingsGlass()
        val surface = if (glass) colors.surface and 0x00FFFFFF or (0xA6 shl 24) else colors.surface
        background = shape(activity, surface, 18, colors.outline)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
    }

    internal fun title(activity: Activity, value: String, size: Float) = label(activity, value, size, SettingsUiTheme.colors(activity).text).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    internal fun label(activity: Activity, value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        setSingleLine(false)
    }

    internal fun chip(activity: Activity, value: String, selected: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(if (selected) SettingsUiTheme.colors(activity).primary else SettingsUiTheme.colors(activity).text)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
        minimumHeight = dp(activity, 46)
        background = shape(activity, if (selected) SettingsUiTheme.colors(activity).selected else SettingsUiTheme.colors(activity).raised, 12, if (selected) SettingsUiTheme.colors(activity).primary else SettingsUiTheme.colors(activity).outline)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = selected)
    }

    /** Equal-width controls keep their full labels and independent touch targets. */
    internal fun pairedActions(activity: Activity, first: View, second: View): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            addView(first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 5)
            })
            addView(second, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(activity, 5)
            })
        }

    internal fun action(activity: Activity, value: String, emphasized: Boolean = false, click: () -> Unit) =
        chip(activity, value, emphasized).apply {
            minimumHeight = dp(activity, 48)
            if (emphasized) { setTextColor(SettingsUiTheme.colors(activity).onPrimary); background = shape(activity, SettingsUiTheme.colors(activity).filledAccent, 12, SettingsUiTheme.colors(activity).filledAccent) }
            SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = emphasized, filled = emphasized)
            val rippleColor = if (emphasized) 0x33FFFFFF else
                (SettingsUiTheme.colors(activity).primary and 0x00FFFFFF) or (0x24 shl 24)
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(rippleColor), background,
                shape(activity, android.graphics.Color.WHITE, 12, android.graphics.Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener { SettingsDialogMotion.from(it, click) }
        }

    internal fun shape(activity: Activity, color: Int, radius: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(activity, radius).toFloat()
        setStroke(dp(activity, 1), stroke)
    }

    internal fun fullMargin(activity: Activity, top: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(activity, top) }

    private fun formatOffset(value: Int): String = String.format(Locale.US, "%+.1fs", value / 1000f)
    internal fun dp(activity: Activity, value: Int) = (activity.resources.displayMetrics.density * value + 0.5f).toInt()
    internal fun toast(activity: Activity, message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
