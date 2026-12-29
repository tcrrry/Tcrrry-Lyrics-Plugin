package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import com.tcrrry.lyrics.sing.SingConfig
import com.tcrrry.lyrics.sing.SingCoordinator
import com.tcrrry.lyrics.sing.SingModelCatalog
import com.tcrrry.lyrics.sing.SingModelEntry
import com.tcrrry.lyrics.sing.SingModelIntegrity
import com.tcrrry.lyrics.sing.SingModelVersion
import com.tcrrry.lyrics.sing.SingUiState
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt

private var activeMixerDialogRef: WeakReference<AlertDialog>? = null

/**
 * Immediate pressed feedback on ACTION_DOWN (scale + pressed state) so the
 * visual starts with the vibration, not after click dispatch + state render.
 * Returns false so the normal click still fires on ACTION_UP.
 */
private fun View.immediatePressedFeedback() {
    setOnTouchListener { v, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.isPressed = true
                v.animate().cancel()
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70L).start()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                v.animate().cancel()
                v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
            }
        }
        false
    }
}

internal fun showSingSettings(activity: Activity, onChanged: () -> Unit = {}) {
    val ui = TcrrryLyricsSettingsUi
    val colors = SettingsUiTheme.colors(activity)
    val controller = SingCoordinator.controller()
    if (!SingCoordinator.isSupported() || controller == null) {
        val body = ui.card(activity).apply {
            addView(ui.title(activity, "人声分离（Sing）", 20f))
            addView(
                ui.label(
                    activity,
                    "当前宿主版本暂不支持实时人声分离（仅适配 Apple Music 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635），不影响歌词功能。",
                    13.5f,
                    colors.secondary,
                ),
                ui.fullMargin(activity, 10),
            )
        }
        val dlg = ui.bubbleDialog(activity, body, compact = true)
        body.addView(ui.action(activity, "关闭") { dlg.dismiss() }, ui.fullMargin(activity, 12))
        dlg.show()
        return
    }

    val body = ui.card(activity)
    body.addView(ui.title(activity, "人声分离（Sing）", 20f))
    val subtitleView = ui.label(
        activity,
        "实时神经分离人声与伴奏 · 液态玻璃适配版",
        12.5f,
        colors.secondary,
    )
    body.addView(subtitleView, ui.fullMargin(activity, 4))

    // Conflict alert banner (shown when AudioEnhancer Sing is active)
    val conflictBanner = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(activity, 12), ui.dp(activity, 10), ui.dp(activity, 12), ui.dp(activity, 10))
        val bgColor = if (colors.dark) 0x3CE8345C else 0x1FE0294E
        background = ui.shape(activity, bgColor, 12, colors.primary)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = true)
        visibility = View.GONE
    }
    val conflictTitle = ui.title(activity, "已自动关闭 · AudioEnhancer 正在使用人声分离", 13.5f).apply {
        setTextColor(colors.primary)
    }
    val conflictDesc = ui.label(
        activity,
        "检测到 AudioEnhancer 已开启人声分离功能。为避免音频处理器链冲突，本插件已自动关闭人声分离；如需改用本插件，请先在 AudioEnhancer 中关闭「人声分离」。",
        12f,
        colors.text,
    )
    conflictBanner.addView(conflictTitle)
    conflictBanner.addView(conflictDesc, ui.fullMargin(activity, 4))
    body.addView(conflictBanner, ui.fullMargin(activity, 12))

    // Master switch container (rebuilt cleanly only when checked/enabled state changes)
    val masterHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(masterHolder, ui.fullMargin(activity, 12))

    // Status + quick controls container
    val statusView = ui.label(activity, "", 12.5f, colors.secondary)
    body.addView(statusView, ui.fullMargin(activity, 8))

    val downloadWrap = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    val downloadLabel = ui.label(activity, "", 12f, colors.primary)
    val downloadBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
    }
    val cancelDownloadBtn = ui.action(activity, "取消下载") { controller.cancelDownload() }
    downloadWrap.addView(downloadLabel)
    downloadWrap.addView(downloadBar, ui.fullMargin(activity, 4))
    downloadWrap.addView(cancelDownloadBtn, ui.fullMargin(activity, 6))
    body.addView(downloadWrap, ui.fullMargin(activity, 8))

    // Quick action buttons
    var separationBtn: TextView? = null
    var modelSummaryView: TextView? = null
    val activeSection = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    body.addView(activeSection, ui.fullMargin(activity, 10))

    lateinit var refreshUi: (SingUiState) -> Unit
    var syncingUi = false
    var renderedMasterChecked: Boolean? = null
    var renderedMasterConflict: Boolean? = null

    fun rebuildMasterSwitch(checked: Boolean, conflict: Boolean) {
        if (renderedMasterChecked == checked && renderedMasterConflict == conflict) return
        renderedMasterChecked = checked
        renderedMasterConflict = conflict
        masterHolder.removeAllViews()
        masterHolder.addView(
            ui.binaryChoice(
                activity,
                "启用人声分离（Sing）",
                checked,
                enabled = !conflict || checked,
            ) { next ->
                // binaryChoice has already painted the new state; post the heavy
                // start/stop work so that frame draws before hooks install.
                masterHolder.alpha = .6f
                masterHolder.post {
                    val (ok, msg) = SingCoordinator.setModuleEnabled(activity, next)
                    masterHolder.alpha = 1f
                    if (msg.isNotBlank()) ui.toast(activity, msg)
                    if (!ok) {
                        renderedMasterChecked = null
                    }
                    onChanged()
                    refreshUi(controller.state())
                }
            },
        )
    }

    // Active controls inside activeSection
    separationBtn = ui.action(activity, "开启实时人声分离", emphasized = true) {
        val snap = controller.state()
        if (!snap.moduleEnabled) {
            ui.toast(activity, "请先打开上方「启用人声分离」总开关")
            return@action
        }
        val target = !(snap.separationActive || snap.separationPending)
        // Optimistic feedback first, heavy toggle work after the frame draws.
        separationBtn?.apply {
            text = when {
                target && !snap.engineReady -> "引擎加载中...将自动开启"
                target -> "停止实时人声分离"
                else -> "开启实时人声分离"
            }
            // Keep enabled: disabling mid-press cancels the ripple/pressed anim.
            alpha = .6f
        }
        separationBtn?.post {
            val msg = controller.toggleSeparationFromUi(target)
            if (msg.isNotBlank()) ui.toast(activity, msg)
            onChanged()
            refreshUi(controller.state())
        }
    }
    separationBtn?.immediatePressedFeedback()
    activeSection.addView(separationBtn)

    val modelRow = ui.menuRow(activity, "神经网络模型", "点击选择或下载分离模型") {}
    run {
        val leftCol = (modelRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
        modelSummaryView = leftCol?.getChildAt(1) as? TextView
    }
    modelRow.setOnClickListener { view ->
        SettingsDialogMotion.from(view) {
            showSingModelDialog(activity, onChanged)
        }
    }
    activeSection.addView(modelRow, ui.fullMargin(activity, 8))

    val mixerBtn = ui.action(activity, "打开双轨实时混音浮窗") {
        showSingMixerOverlay(activity)
    }
    activeSection.addView(mixerBtn, ui.fullMargin(activity, 8))

    // Dual stem sliders card content
    activeSection.addView(ui.title(activity, "实时双轨混音", 16f), ui.fullMargin(activity, 16))

    fun makePercentRow(name: String, initialPct: Int): Pair<LinearLayout, TextView> {
        val pctView = ui.label(activity, "$initialPct%", 13.5f, colors.secondary).apply {
            setSingleLine()
            fontFeatureSettings = "tnum"
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ui.label(activity, name, 14.5f, colors.text),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(pctView)
        }
        return row to pctView
    }

    val initCfg = controller.state().config
    val (vocalHeader, vocalPctView) = makePercentRow("人声音量", (initCfg.vocalVolume * 100f).roundToInt())
    activeSection.addView(vocalHeader, ui.fullMargin(activity, 8))
    val vocalSlider = ui.settingsSlider(activity).apply {
        min = 0
        max = 100
        progress = (initCfg.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
        disallowParentInterceptOnTouch()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                vocalPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    controller.setVocalVolume(progress / 100f)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                controller.flushPendingConfigPersist()
            }
        })
    }
    activeSection.addView(vocalSlider, ui.fullMargin(activity, 2))

    val (instHeader, instPctView) = makePercentRow("伴奏音量", (initCfg.accompanimentVolume * 100f).roundToInt())
    activeSection.addView(instHeader, ui.fullMargin(activity, 6))
    val instSlider = ui.settingsSlider(activity).apply {
        min = 0
        max = 100
        progress = (initCfg.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
        disallowParentInterceptOnTouch()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                instPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    controller.setAccompanimentVolume(progress / 100f)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                controller.flushPendingConfigPersist()
            }
        })
    }
    activeSection.addView(instSlider, ui.fullMargin(activity, 2))

    val presets = listOf(
        Triple("纯伴奏", 0f, 1f),
        Triple("低原唱", 0.45f, 1f),
        Triple("均衡", 1f, 1f),
        Triple("纯人声", 1f, 0f),
    )
    val presetButtons = ArrayList<TextView>(presets.size)
    val presetRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    presets.forEachIndexed { idx, (caption, vGain, aGain) ->
        val btn = ui.chip(activity, caption, selected = false).apply {
            textSize = 12f
            setSingleLine(true)
            maxLines = 1
            minimumHeight = ui.dp(activity, 38)
            setPadding(ui.dp(activity, 2), ui.dp(activity, 6), ui.dp(activity, 2), ui.dp(activity, 6))
            isClickable = true
            isFocusable = true
            immediatePressedFeedback()
            setOnClickListener {
                // Optimistic selected style this frame; engine/config work next frame.
                presetButtons.forEachIndexed { i, tv ->
                    val selected = i == idx
                    tv.setTextColor(if (selected) colors.primary else colors.text)
                    tv.background = ui.shape(
                        activity,
                        if (selected) colors.selected else colors.raised,
                        12,
                        if (selected) colors.primary else colors.outline,
                    )
                    SettingsGlassMaterial.mark(tv, SettingsGlassKind.Button, accent = selected)
                }
                post { controller.setStemVolumes(vGain, aGain) }
            }
        }
        presetButtons += btn
        presetRow.addView(
            btn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (idx == 0) 0 else ui.dp(activity, 3)
                marginEnd = if (idx == presets.lastIndex) 0 else ui.dp(activity, 3)
            },
        )
    }
    activeSection.addView(presetRow, ui.fullMargin(activity, 8))

    // Real-time buffer & pipeline monitor card
    val monitorCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(activity, 14), ui.dp(activity, 12), ui.dp(activity, 14), ui.dp(activity, 12))
        val fill = if (colors.dark) 0x20FFFFFF else colors.raised
        background = ui.shape(activity, fill, 14, colors.outline)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Card)
    }
    val monitorHeader = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    monitorHeader.addView(
        ui.title(activity, "实时缓存监视器", 15f),
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    val monitorStateBadge = ui.label(activity, "待机", 11.5f, colors.secondary).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(ui.dp(activity, 8), ui.dp(activity, 2), ui.dp(activity, 8), ui.dp(activity, 2))
        background = ui.shape(activity, if (colors.dark) 0x1AFFFFFF else 0x10000000, 8, colors.outline)
    }
    monitorHeader.addView(monitorStateBadge)
    monitorCard.addView(monitorHeader)

    val metricRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
    }
    fun makeMetricBox(titleLabel: String): Pair<LinearLayout, TextView> {
        val valView = ui.title(activity, "0.0s", 17f).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(activity, 8), ui.dp(activity, 6), ui.dp(activity, 8), ui.dp(activity, 6))
            background = ui.shape(activity, if (colors.dark) 0x14FFFFFF else 0x0A000000, 10, colors.outline)
            addView(ui.label(activity, titleLabel, 11f, colors.secondary))
            addView(valView, ui.fullMargin(activity, 2))
        }
        return box to valView
    }
    val (cushionBox, cushionValView) = makeMetricBox("实时缓冲")
    val (vocalBox, vocalReadyValView) = makeMetricBox("人声就绪")
    val (inferBox, inferValView) = makeMetricBox("单块推理")
    inferValView.text = "0ms"
    metricRow.addView(cushionBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginEnd = ui.dp(activity, 4)
    })
    metricRow.addView(vocalBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = ui.dp(activity, 2)
        marginEnd = ui.dp(activity, 2)
    })
    metricRow.addView(inferBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = ui.dp(activity, 4)
    })
    monitorCard.addView(metricRow, ui.fullMargin(activity, 10))

    val monitorCountersView = ui.label(activity, "", 12f, colors.secondary).apply {
        fontFeatureSettings = "tnum"
    }
    val monitorChainView = ui.label(activity, "", 11.5f, colors.muted)
    monitorCard.addView(monitorCountersView, ui.fullMargin(activity, 8))
    monitorCard.addView(monitorChainView, ui.fullMargin(activity, 4))
    activeSection.addView(monitorCard, ui.fullMargin(activity, 12))

    // Purity & quality controls
    val purityModes = listOf(
        SingConfig.PurityMode.OFF,
        SingConfig.PurityMode.STANDARD,
        SingConfig.PurityMode.DEEP,
    )
    activeSection.addView(
        ui.segmentedChoice(
            activity,
            "人声纯净度",
            listOf("关闭", "自然净化", "深度净化"),
            purityModes.indexOf(initCfg.purityMode).coerceAtLeast(0),
            inlineGlass = true,
        ) { idx ->
            val msg = controller.updateConfig({ it.copy(purityMode = purityModes[idx]) })
            if (msg.isNotBlank()) ui.toast(activity, msg)
        },
        ui.fullMargin(activity, 14),
    )

    val qualityModes = listOf(
        SingConfig.QualityMode.STANDARD,
        SingConfig.QualityMode.HIGH,
        SingConfig.QualityMode.ULTRA,
    )
    activeSection.addView(
        ui.segmentedChoice(
            activity,
            "分离精度档位",
            listOf("标准 1×", "高质量 2×", "极致 4×"),
            qualityModes.indexOf(initCfg.qualityMode).coerceAtLeast(0),
            inlineGlass = true,
        ) { idx ->
            val msg = controller.updateConfig({ it.copy(qualityMode = qualityModes[idx]) })
            if (msg.isNotBlank()) ui.toast(activity, msg)
        },
        ui.fullMargin(activity, 12),
    )

    activeSection.addView(ui.title(activity, "混音与控制选项", 16f), ui.fullMargin(activity, 14))
    activeSection.addView(
        ui.binaryChoice(activity, "保留双声道和声", initCfg.preserveSide) { v ->
            controller.updateConfig({ it.copy(preserveSide = v) })
        },
        ui.fullMargin(activity, 8),
    )
    activeSection.addView(
        ui.label(
            activity,
            "消主唱时保留左右声道和声，听纯人声时自动保持完整立体声",
            11.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 2),
    )
    activeSection.addView(
        ui.binaryChoice(activity, "双向人声滑块（中点原曲，上推纯人声）", initCfg.twoWaySlider) { v ->
            controller.updateConfig({ it.copy(twoWaySlider = v) })
        },
        ui.fullMargin(activity, 8),
    )
    activeSection.addView(
        ui.binaryChoice(activity, "允许原生滑块彻底关闭人声", initCfg.allowZeroFloor) { v ->
            controller.updateConfig({ it.copy(allowZeroFloor = v) })
        },
        ui.fullMargin(activity, 8),
    )
    activeSection.addView(
        ui.binaryChoice(activity, "平滑人声音量渐变", initCfg.smoothVocalRamp) { v ->
            controller.updateConfig({ it.copy(smoothVocalRamp = v) })
        },
        ui.fullMargin(activity, 8),
    )

    // Hardware & performance
    activeSection.addView(ui.title(activity, "硬件加速与性能", 16f), ui.fullMargin(activity, 14))
    val targets = listOf(
        SingConfig.HardwareTarget.AUTO to "自动（推荐 · NPU / GPU 优先）",
        SingConfig.HardwareTarget.NPU to "NPU（QNN Hexagon HTP）",
        SingConfig.HardwareTarget.GPU to "GPU（OpenCL / Vulkan）",
        SingConfig.HardwareTarget.NNAPI to "NNAPI 系统神经网络加速",
        SingConfig.HardwareTarget.CPU to "CPU（多线程 XNNPACK / NEON）",
    )
    val hardwareSummaryView = ui.label(
        activity,
        "当前目标：${targets.firstOrNull { it.first == initCfg.hardwareTarget }?.second ?: initCfg.hardwareTarget.label}",
        12.5f,
        colors.secondary,
    )
    val hardwareBtn = ui.action(activity, "切换硬件加速后端") {
        val current = controller.state().config.hardwareTarget
        val selectedIdx = targets.indexOfFirst { it.first == current }.coerceAtLeast(0)
        ui.showChoiceBubble(activity, "硬件加速目标", targets.map { it.second }, selectedIdx) { idx ->
            val target = targets[idx].first
            val msg = controller.updateConfig({ it.copy(hardwareTarget = target) }, reloadBackend = true)
            hardwareSummaryView.text = "当前目标：${targets[idx].second}"
            ui.toast(activity, msg)
        }
    }
    activeSection.addView(hardwareSummaryView, ui.fullMargin(activity, 6))
    activeSection.addView(hardwareBtn, ui.fullMargin(activity, 6))

    activeSection.addView(
        ui.binaryChoice(activity, "省电自适应模式（Eco）", initCfg.ecoMode) { v ->
            controller.updateConfig({ it.copy(ecoMode = v) })
        },
        ui.fullMargin(activity, 8),
    )
    activeSection.addView(
        ui.binaryChoice(activity, "MNN FP16 低精度推理", initCfg.mnnLowPrecision) { v ->
            val msg = controller.updateConfig({ it.copy(mnnLowPrecision = v) }, reloadBackend = true)
            ui.toast(activity, msg)
        },
        ui.fullMargin(activity, 8),
    )

    val maxCores = minOf(controller.deviceProfile.cpuCores.coerceAtLeast(2), SingConfig.MAX_CPU_THREADS)
    val (threadHeader, threadCountView) = makePercentRow("CPU 推理线程数", initCfg.cpuThreads)
    threadCountView.text = "${initCfg.cpuThreads} 线程"
    activeSection.addView(threadHeader, ui.fullMargin(activity, 8))
    val threadSlider = ui.settingsSlider(activity).apply {
        min = 1
        max = maxCores
        progress = initCfg.cpuThreads.coerceIn(1, maxCores)
        disallowParentInterceptOnTouch()
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                threadCountView.text = "$progress 线程"
                if (fromUser && !syncingUi) {
                    controller.updateConfig({ it.copy(cpuThreads = progress) }, reloadBackend = false)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val p = progress
                val msg = controller.updateConfig({ it.copy(cpuThreads = p) }, reloadBackend = true)
                if (msg.isNotBlank()) ui.toast(activity, msg)
            }
        })
    }
    activeSection.addView(threadSlider, ui.fullMargin(activity, 2))

    val benchBtn = ui.action(activity, "实测各后端推理速度") {
        val msg = controller.runBackendBenchmarkAsync()
        ui.toast(activity, msg)
    }
    val benchSummaryView = ui.label(activity, "", 12f, colors.secondary).apply {
        visibility = View.GONE
    }
    activeSection.addView(benchBtn, ui.fullMargin(activity, 10))
    activeSection.addView(benchSummaryView, ui.fullMargin(activity, 6))

    refreshUi = { rawState ->
        if (rawState.autoDisabledByConflict && !controller.hasConflictWithAudioEnhancer()) {
            controller.clearConflictIfResolved()
        }
        val state = controller.state()
        syncingUi = true
        try {
            val conflictNow = controller.hasConflictWithAudioEnhancer()
            conflictBanner.visibility = if (conflictNow) View.VISIBLE else View.GONE
            if (conflictNow && state.conflictReason.isNotBlank()) {
                conflictDesc.text = "${state.conflictReason}。如需在本插件中使用人声分离，请先在 AudioEnhancer 中关闭「人声分离」。"
            }
            rebuildMasterSwitch(state.moduleEnabled, conflictNow)

            val resolved = controller.resolveConfiguredVersion(state.config)
            val modelName = resolved?.let { (m, v) -> "${m.name} (${v.precisionBadge})" } ?: "未选择模型"
            val integrity = resolved?.let { (_, v) -> controller.modelManager.quickIntegrityCheck(v) }
            val readyText = when (integrity) {
                SingModelIntegrity.READY -> if (controller.modelManager.isReusedFromSiblingOnly(resolved.second)) "已就绪（复用 AudioEnhancer）" else "已就绪"
                SingModelIntegrity.MISSING -> "未下载"
                SingModelIntegrity.SIZE_MISMATCH, SingModelIntegrity.CORRUPTED -> "模型文件异常"
                null -> "尚未选择模型"
            }
            modelSummaryView?.text = if (resolved != null) {
                "$modelName · ${resolved.second.sizeFormatted} · $readyText"
            } else {
                "尚未选择模型，点击下载或管理本地模型"
            }

            val mon = state.monitor
            val nonStereoAtmos = state.separationActive && mon.rawChannelCount > 2
            statusView.setTextColor(
                when {
                    state.lastError.isNotBlank() -> colors.primary
                    nonStereoAtmos -> colors.primary
                    state.separationActive -> colors.primary
                    else -> colors.secondary
                },
            )
            statusView.text = when {
                state.lastError.isNotBlank() -> state.lastError
                nonStereoAtmos -> "当前音轨为 ${mon.rawChannelCount} 声道（可能为杜比全景声），请关闭杜比后使用"
                !state.moduleEnabled -> "默认关闭 · 启用后按需加载/复用模型，不影响正常播放"
                state.separationActive -> "实时分离运行中 · ${state.backendSummary}"
                state.separationPending -> "引擎加载中，加载完成后将自动开启人声分离"
                state.engineLoading -> "正在初始化引擎：${state.lastMessage.ifBlank { modelName }}"
                state.engineReady -> "引擎就绪：${state.backendSummary}（$readyText）"
                else -> "${state.lastMessage.ifBlank { readyText }} · $modelName"
            }

            val prog = state.downloadProgress
            if (state.isDownloading && prog != null) {
                downloadWrap.visibility = View.VISIBLE
                val pct = (prog.fraction * 100f).roundToInt().coerceIn(0, 100)
                downloadLabel.text = "${prog.stage} ($pct%)"
                downloadBar.progress = pct
            } else {
                downloadWrap.visibility = View.GONE
            }

            activeSection.visibility = if (state.moduleEnabled || resolved != null) View.VISIBLE else View.GONE
            separationBtn.apply {
                // Stay tappable while loading: tap queues auto-enable, tap again cancels it.
                isEnabled = state.moduleEnabled && !conflictNow
                alpha = if (isEnabled) 1f else .5f
                text = when {
                    state.separationActive -> "停止实时人声分离"
                    state.separationPending -> "引擎加载中...点击取消自动开启"
                    state.engineLoading -> "开启实时人声分离（引擎加载中）"
                    else -> "开启实时人声分离"
                }
            }

            val vPct = (state.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
            val aPct = (state.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
            vocalPctView.text = "$vPct%"
            instPctView.text = "$aPct%"
            if (vocalSlider.progress != vPct) vocalSlider.progress = vPct
            if (instSlider.progress != aPct) instSlider.progress = aPct

            presets.forEachIndexed { idx, (_, pv, pa) ->
                val selected = abs(state.config.vocalVolume - pv) <= 0.02f &&
                    abs(state.config.accompanimentVolume - pa) <= 0.02f
                val tv = presetButtons[idx]
                tv.setTextColor(if (selected) colors.primary else colors.text)
                tv.background = ui.shape(
                    activity,
                    if (selected) colors.selected else colors.raised,
                    12,
                    if (selected) colors.primary else colors.outline,
                )
                SettingsGlassMaterial.mark(tv, SettingsGlassKind.Button, accent = selected)
            }

            benchBtn.isEnabled = state.moduleEnabled && !state.isBenchmarking
            benchBtn.alpha = if (benchBtn.isEnabled) 1f else .5f
            benchBtn.text = if (state.isBenchmarking) "正在实测后端速度..." else "实测各后端推理速度"
            if (state.benchmarkSummary.isNotBlank()) {
                benchSummaryView.visibility = View.VISIBLE
                benchSummaryView.text = state.benchmarkSummary
            } else {
                benchSummaryView.visibility = View.GONE
            }

            monitorStateBadge.text = when {
                conflictNow -> "已避让"
                nonStereoAtmos -> "非立体声"
                mon.active -> "实时分离中"
                state.engineLoading -> "加载中"
                state.moduleEnabled -> "待机"
                else -> "未启用"
            }
            monitorStateBadge.setTextColor(if (mon.active || nonStereoAtmos) colors.primary else colors.secondary)
            monitorStateBadge.background = ui.shape(
                activity,
                if (mon.active || nonStereoAtmos) (colors.primary and 0x00FFFFFF) or (0x22 shl 24) else if (colors.dark) 0x1AFFFFFF else 0x10000000,
                8,
                if (mon.active || nonStereoAtmos) colors.primary else colors.outline,
            )
            cushionValView.text = String.format(Locale.US, "%.1fs", mon.cushionSec)
            vocalReadyValView.text = String.format(Locale.US, "%.1fs", mon.vocalSec)
            inferValView.text = "${mon.inferMs}ms"
            cushionValView.setTextColor(if (mon.active) colors.text else colors.muted)
            vocalReadyValView.setTextColor(if (mon.active) colors.text else colors.muted)
            inferValView.setTextColor(if (mon.active) colors.text else colors.muted)

            monitorCountersView.setTextColor(
                if (mon.lastError.isNotBlank() || nonStereoAtmos) colors.primary else colors.secondary,
            )
            monitorCountersView.text = when {
                nonStereoAtmos ->
                    "检测到 ${mon.rawChannelCount} 声道音频流（如杜比全景声），实时人声分离仅支持立体声，已自动直通播放；关闭杜比后即可生效。"
                mon.active -> buildString {
                    append(
                        String.format(
                            Locale.US,
                            "欠载 %d · 反压 %d · 重置 %d · 实际 %s · %s",
                            mon.underrunCount,
                            mon.backpressureCount,
                            mon.resetCount,
                            mon.effectiveQualityLabel.ifBlank { state.config.qualityMode.label },
                            mon.purityLabel.ifBlank { state.config.purityMode.label },
                        ),
                    )
                    if (mon.lastError.isNotBlank()) append("\n异常：${mon.lastError}")
                }
                else -> "开启实时人声分离后，此处每 0.5 秒实时刷新缓存秒数与推理耗时"
            }
            monitorChainView.text = buildString {
                append("硬件：${state.deviceSummary}")
                if (mon.active || mon.providerShort != "未加载") {
                    append("\n后端：${mon.providerShort} · 通道：${mon.pathLabel}")
                }
                if (state.activeChainSummary.isNotBlank()) {
                    append("\n链路：${state.activeChainSummary}")
                }
            }
        } finally {
            syncingUi = false
        }
    }

    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(ui.dp(activity, 18), ui.dp(activity, 8), ui.dp(activity, 18), ui.dp(activity, 14))
    }
    val dialog = ui.bubbleDialog(activity, body, footer, mainPage = true)
    footer.addView(ui.action(activity, "关闭") { dialog.dismiss() })

    val uiHandler = Handler(Looper.getMainLooper())
    val sub = controller.observe(Consumer { next ->
        uiHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                refreshUi(next)
            }
        }
    })
    val ticker = object : Runnable {
        override fun run() {
            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return
            val s = controller.state()
            if (s.separationActive || s.moduleEnabled || s.hasConflictWithUi(controller)) {
                refreshUi(s)
            }
            uiHandler.postDelayed(this, 500L)
        }
    }
    dialog.setOnDismissListener {
        uiHandler.removeCallbacks(ticker)
        runCatching { sub.close() }
        onChanged()
    }
    refreshUi(controller.state())
    dialog.show()
    uiHandler.postDelayed(ticker, 500L)
}

private fun SingUiState.hasConflictWithUi(controller: com.tcrrry.lyrics.sing.SingController): Boolean =
    controller.hasConflictWithAudioEnhancer() || autoDisabledByConflict

internal fun showSingModelDialog(activity: Activity, onChanged: () -> Unit = {}) {
    val ui = TcrrryLyricsSettingsUi
    val colors = SettingsUiTheme.colors(activity)
    val controller = SingCoordinator.controller() ?: return

    val body = ui.card(activity)
    body.addView(ui.title(activity, "神经网络分离模型", 20f))
    body.addView(
        ui.label(activity, "已精选 3 款主力模型并自动匹配本机最佳精度；优先复用已下载模型，无需重复占用空间。", 12f, colors.secondary),
        ui.fullMargin(activity, 4),
    )

    val uiHandler = Handler(Looper.getMainLooper())
    val checkBtn = ui.action(activity, "检查目录更新") {
        controller.checkCatalogUpdatesAsync()
        ui.toast(activity, "正在检查模型目录更新...")
    }
    val verifyBtn = ui.action(activity, "校验当前模型") {
        ui.toast(activity, "正在校验 SHA-256…")
        Thread {
            val msg = controller.verifySelectedModelIntegrity()
            uiHandler.post {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    ui.toast(activity, msg)
                }
            }
        }.apply { isDaemon = true }.start()
    }
    body.addView(ui.pairedActions(activity, checkBtn, verifyBtn), ui.fullMargin(activity, 10))

    val downloadWrap = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    val downloadLabel = ui.label(activity, "", 12f, colors.primary)
    val downloadBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
    downloadWrap.addView(downloadLabel)
    downloadWrap.addView(downloadBar, ui.fullMargin(activity, 4))
    downloadWrap.addView(ui.action(activity, "取消下载") { controller.cancelDownload() }, ui.fullMargin(activity, 6))
    body.addView(downloadWrap, ui.fullMargin(activity, 8))

    var showAdvancedVariants = false
    val modelsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(modelsContainer, ui.fullMargin(activity, 10))
    lateinit var advancedToggleBtn: TextView

    fun confirmDeleteModel(ver: SingModelVersion) {
        val confirmBody = ui.card(activity).apply {
            addView(ui.title(activity, "删除本地模型", 18f))
            addView(
                ui.label(
                    activity,
                    "确定删除本地模型 ${ver.fileName}（${ver.sizeFormatted}）？\n不会删除 AudioEnhancer 中的共享文件，之后可随时重新下载。",
                    13f,
                    colors.secondary,
                ),
                ui.fullMargin(activity, 8),
            )
        }
        val confirmDlg = ui.bubbleDialog(activity, confirmBody, compact = true)
        val cancelBtn = ui.action(activity, "取消") { confirmDlg.dismiss() }
        val delConfirmBtn = ui.action(activity, "确认删除", emphasized = true) {
            confirmDlg.dismiss()
            val msg = controller.deleteModel(ver)
            ui.toast(activity, msg)
            onChanged()
        }
        confirmBody.addView(ui.pairedActions(activity, cancelBtn, delConfirmBtn), ui.fullMargin(activity, 12))
        confirmDlg.show()
    }

    fun renderModels(state: SingUiState) {
        val prog = state.downloadProgress
        if (state.isDownloading && prog != null) {
            downloadWrap.visibility = View.VISIBLE
            val pct = (prog.fraction * 100f).roundToInt().coerceIn(0, 100)
            downloadLabel.text = "${prog.stage} ($pct%)"
            downloadBar.progress = pct
        } else {
            downloadWrap.visibility = View.GONE
        }

        fun isLocalVersion(ver: SingModelVersion): Boolean =
            controller.modelManager.quickIntegrityCheck(ver) != SingModelIntegrity.MISSING ||
                controller.modelManager.isDeletableLocally(ver)

        modelsContainer.removeAllViews()
        val visibleModels = SingModelCatalog.visibleModelsForUi(
            models = state.catalog.models,
            selectedModelId = state.config.selectedModelId,
        ) { entry -> entry.versions.any(::isLocalVersion) }

        visibleModels.forEach { entry ->
            val modelBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ui.dp(activity, 12), ui.dp(activity, 10), ui.dp(activity, 12), ui.dp(activity, 10))
                val isCurrentModel = state.config.selectedModelId == entry.id
                background = ui.shape(
                    activity,
                    if (isCurrentModel) colors.selected else colors.raised,
                    14,
                    if (isCurrentModel) colors.primary else colors.outline,
                )
                SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = isCurrentModel)
            }
            val titleSuffix = when {
                entry.isDefaultModel -> "（推荐）"
                !SingModelCatalog.isCuratedModel(entry.id) -> "（已存旧模型）"
                else -> ""
            }
            modelBox.addView(ui.title(activity, "${entry.name}$titleSuffix · ${entry.familyName}", 14.5f))
            modelBox.addView(ui.label(activity, entry.description, 12f, colors.secondary), ui.fullMargin(activity, 3))

            val versionsToRender = if (showAdvancedVariants) {
                SingModelCatalog.advancedDisplayVersions(
                    model = entry,
                    selectedModelId = state.config.selectedModelId,
                    selectedVersionFile = state.config.selectedVersionFile,
                    isLocalVersion = ::isLocalVersion,
                )
            } else {
                listOfNotNull(
                    SingModelCatalog.primaryDisplayVersion(
                        model = entry,
                        profile = controller.deviceProfile,
                        target = state.config.hardwareTarget,
                        selectedModelId = state.config.selectedModelId,
                        selectedVersionFile = state.config.selectedVersionFile,
                        isLocalVersion = ::isLocalVersion,
                    ),
                )
            }

            versionsToRender.forEach { ver ->
                val integrity = controller.modelManager.quickIntegrityCheck(ver)
                val deletableLocally = controller.modelManager.isDeletableLocally(ver)
                val reusedSiblingOnly = controller.modelManager.isReusedFromSiblingOnly(ver)
                val isSelected = state.config.selectedModelId == entry.id &&
                    (state.config.selectedVersionFile == ver.fileName ||
                        (state.config.selectedVersionFile.isBlank() &&
                            SingModelCatalog.selectRecommendedVersion(entry, controller.deviceProfile, state.config.hardwareTarget).fileName == ver.fileName))

                val verWrap = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, ui.dp(activity, 8), 0, ui.dp(activity, 2))
                }
                val versionPrefix = if (!showAdvancedVariants) {
                    if (state.config.selectedModelId == entry.id &&
                        state.config.selectedVersionFile.isNotBlank() &&
                        state.config.selectedVersionFile == ver.fileName
                    ) {
                        "当前版本："
                    } else {
                        "自动匹配："
                    }
                } else {
                    ""
                }
                verWrap.addView(ui.label(activity, "$versionPrefix${ver.shortDisplayTitle} · ${ver.sizeFormatted}", 12.5f, colors.text))

                val actionRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val stText = when (integrity) {
                    SingModelIntegrity.READY -> when {
                        isSelected && reusedSiblingOnly -> "当前选中 · 复用自 AudioEnhancer"
                        isSelected -> "当前选中"
                        reusedSiblingOnly -> "已就绪 · 复用自 AudioEnhancer"
                        else -> "已下载（本地）"
                    }
                    SingModelIntegrity.MISSING -> "未下载"
                    SingModelIntegrity.SIZE_MISMATCH -> "文件不完整"
                    SingModelIntegrity.CORRUPTED -> "校验损坏"
                }
                actionRow.addView(
                    ui.label(
                        activity,
                        stText,
                        11.5f,
                        if (integrity == SingModelIntegrity.READY && isSelected) colors.primary else colors.muted,
                    ),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = ui.dp(activity, 8)
                    },
                )

                fun makeCompactBtn(text: String, selectedStyle: Boolean, enabled: Boolean = true, onClick: () -> Unit) =
                    ui.chip(activity, text, selected = selectedStyle).apply {
                        textSize = 12f
                        setSingleLine(true)
                        minimumHeight = ui.dp(activity, 34)
                        setPadding(ui.dp(activity, 12), ui.dp(activity, 4), ui.dp(activity, 12), ui.dp(activity, 4))
                        isClickable = enabled
                        isFocusable = true
                        alpha = if (enabled) 1f else .5f
                        setOnClickListener { if (enabled) onClick() }
                    }

                if (integrity == SingModelIntegrity.READY) {
                    actionRow.addView(
                        makeCompactBtn(if (isSelected) "已选" else "选用", selectedStyle = isSelected) {
                            val msg = controller.selectModel(entry.id, ver.fileName)
                            ui.toast(activity, msg)
                            onChanged()
                        },
                    )
                    if (deletableLocally) {
                        val delBtn = makeCompactBtn("删除", selectedStyle = false) {
                            confirmDeleteModel(ver)
                        }.apply {
                            setTextColor(colors.primary)
                        }
                        actionRow.addView(
                            delBtn,
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(activity, 6) },
                        )
                    }
                } else {
                    val canDownload = !state.isDownloading && ver.url.isNotBlank()
                    val dlCaption = when {
                        ver.url.isBlank() -> "无下载地址"
                        integrity == SingModelIntegrity.MISSING -> "下载"
                        else -> "重下"
                    }
                    actionRow.addView(
                        makeCompactBtn(dlCaption, selectedStyle = ver.url.isNotBlank(), enabled = canDownload) {
                            controller.downloadModelAsync(entry, ver, autoSelect = true)
                        },
                    )
                    if (deletableLocally) {
                        val delBtn = makeCompactBtn("删除", selectedStyle = false) {
                            confirmDeleteModel(ver)
                        }.apply {
                            setTextColor(colors.primary)
                        }
                        actionRow.addView(
                            delBtn,
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(activity, 6) },
                        )
                    }
                }
                verWrap.addView(actionRow, ui.fullMargin(activity, 4))
                modelBox.addView(verWrap)
            }
            modelsContainer.addView(modelBox, ui.fullMargin(activity, 8))
        }
    }

    advancedToggleBtn = ui.action(activity, "高级：手动选择格式与精度 ▾") {
        showAdvancedVariants = !showAdvancedVariants
        advancedToggleBtn.text = if (showAdvancedVariants) "收起格式与精度选项 ▴" else "高级：手动选择格式与精度 ▾"
        renderModels(controller.state())
    }
    body.addView(advancedToggleBtn, ui.fullMargin(activity, 8))

    val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(ui.dp(activity, 18), ui.dp(activity, 8), ui.dp(activity, 18), ui.dp(activity, 14))
    }
    val dialog = ui.bubbleDialog(activity, body, footer, mainPage = true)
    footer.addView(ui.action(activity, "关闭") { dialog.dismiss() })

    val sub = controller.observe(Consumer { next ->
        uiHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                renderModels(next)
            }
        }
    })
    dialog.setOnDismissListener {
        runCatching { sub.close() }
        onChanged()
    }
    renderModels(controller.state())
    dialog.show()
}

internal fun showSingMixerOverlay(activity: Activity, anchor: View? = null) {
    val controller = SingCoordinator.controller() ?: return
    if (activity.isFinishing || activity.isDestroyed) return

    activeMixerDialogRef?.get()?.let { existing ->
        if (existing.isShowing) runCatching { existing.dismiss() }
    }

    fun showInner() {
        val ui = TcrrryLyricsSettingsUi
        val colors = SettingsUiTheme.colors(activity)
        val body = ui.card(activity)

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.title(activity, "人声分离混音", 18.5f))
        }
        val statusView = ui.label(activity, "", 12f, colors.secondary).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(statusView, ui.fullMargin(activity, 2))
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        var syncingUi = false
        var currentActive = false
        val activePill = ui.chip(activity, "开启分离", selected = false).apply {
            minimumHeight = ui.dp(activity, 36)
            setPadding(ui.dp(activity, 12), ui.dp(activity, 6), ui.dp(activity, 12), ui.dp(activity, 6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (syncingUi) return@setOnClickListener
                val target = !currentActive
                // Optimistic feedback first; render() via observer settles the state.
                text = when {
                    target && !controller.state().engineReady -> "加载中"
                    target -> "分离已开"
                    else -> "开启分离"
                }
                // Keep enabled so the pressed/ripple animation is not cancelled.
                alpha = .6f
                post {
                    val msg = controller.toggleSeparationFromUi(target)
                    if (msg.isNotBlank()) ui.toast(activity, msg)
                }
            }
        }
        activePill.immediatePressedFeedback()
        headerRow.addView(activePill)
        body.addView(headerRow)

        val monitorStrip = ui.label(activity, "", 11.5f, colors.secondary).apply {
            fontFeatureSettings = "tnum"
            setPadding(ui.dp(activity, 10), ui.dp(activity, 6), ui.dp(activity, 10), ui.dp(activity, 6))
            background = ui.shape(activity, if (colors.dark) 0x16FFFFFF else 0x0A000000, 10, colors.outline)
            visibility = View.GONE
        }
        body.addView(monitorStrip, ui.fullMargin(activity, 8))

        fun sliderBlock(labelText: String, initialPct: Int): Pair<SeekBar, TextView> {
            val pctView = ui.label(activity, "$initialPct%", 14f, colors.secondary).apply {
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = "tnum"
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    ui.label(activity, labelText, 14.5f, colors.text),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(pctView)
            }
            body.addView(row, ui.fullMargin(activity, 12))
            val bar = ui.settingsSlider(activity).apply {
                min = 0
                max = 100
                progress = initialPct
                disallowParentInterceptOnTouch()
            }
            body.addView(bar, ui.fullMargin(activity, 2))
            return bar to pctView
        }

        val initCfg = controller.state().config
        val (vocalBar, vocalPctView) = sliderBlock("人声", (initCfg.vocalVolume * 100f).roundToInt())
        val (instBar, instPctView) = sliderBlock("伴奏", (initCfg.accompanimentVolume * 100f).roundToInt())

        val presets = listOf(
            Triple("纯伴奏", 0f, 1f),
            Triple("低原唱", 0.45f, 1f),
            Triple("均衡", 1f, 1f),
            Triple("纯人声", 1f, 0f),
        )
        val presetViews = ArrayList<TextView>(presets.size)
        val presetRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        presets.forEachIndexed { idx, (labelText, v, a) ->
            val btn = ui.chip(activity, labelText, selected = false).apply {
                textSize = 12f
                setSingleLine(true)
                maxLines = 1
                minimumHeight = ui.dp(activity, 38)
                setPadding(ui.dp(activity, 2), ui.dp(activity, 6), ui.dp(activity, 2), ui.dp(activity, 6))
                isClickable = true
                isFocusable = true
                immediatePressedFeedback()
                setOnClickListener {
                    // Optimistic selected style this frame; work next frame.
                    presetViews.forEachIndexed { i, tv ->
                        val selected = i == idx
                        tv.setTextColor(if (selected) colors.primary else colors.text)
                        tv.background = ui.shape(
                            activity,
                            if (selected) colors.selected else colors.raised,
                            12,
                            if (selected) colors.primary else colors.outline,
                        )
                        SettingsGlassMaterial.mark(tv, SettingsGlassKind.Button, accent = selected)
                    }
                    post { controller.setStemVolumes(v, a) }
                }
            }
            presetViews += btn
            presetRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = if (idx == 0) 0 else ui.dp(activity, 3)
                    marginEnd = if (idx == presets.lastIndex) 0 else ui.dp(activity, 3)
                },
            )
        }
        body.addView(presetRow, ui.fullMargin(activity, 12))

        fun stylePresets(vocalVol: Float, instVol: Float) {
            presets.forEachIndexed { idx, (_, pv, pa) ->
                val selected = abs(vocalVol - pv) <= 0.02f && abs(instVol - pa) <= 0.02f
                val tv = presetViews[idx]
                tv.setTextColor(if (selected) colors.primary else colors.text)
                tv.background = ui.shape(
                    activity,
                    if (selected) colors.selected else colors.raised,
                    12,
                    if (selected) colors.primary else colors.outline,
                )
                SettingsGlassMaterial.mark(tv, SettingsGlassKind.Button, accent = selected)
            }
        }

        vocalBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                vocalPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    val v = progress / 100f
                    stylePresets(v, instBar.progress / 100f)
                    controller.setVocalVolume(v)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                controller.flushPendingConfigPersist()
            }
        })

        instBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                instPctView.text = "$progress%"
                if (fromUser && !syncingUi) {
                    val a = progress / 100f
                    stylePresets(vocalBar.progress / 100f, a)
                    controller.setAccompanimentVolume(a)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                controller.flushPendingConfigPersist()
            }
        })

        fun render(state: SingUiState) {
            syncingUi = true
            try {
                currentActive = state.separationActive || state.separationPending
                activePill.isEnabled = !state.autoDisabledByConflict
                activePill.alpha = if (activePill.isEnabled) 1f else .5f
                activePill.text = when {
                    state.autoDisabledByConflict -> "已互斥关闭"
                    state.separationActive -> "分离已开"
                    state.separationPending -> "加载中·将自动开启"
                    state.engineLoading -> "开启分离"
                    else -> "开启分离"
                }
                val pillOn = state.separationActive || state.separationPending
                activePill.setTextColor(if (pillOn) colors.onPrimary else colors.text)
                activePill.background = ui.shape(
                    activity,
                    if (pillOn) colors.filledAccent else colors.raised,
                    18,
                    if (pillOn) colors.filledAccent else colors.outline,
                )
                SettingsGlassMaterial.mark(activePill, SettingsGlassKind.Button, accent = pillOn, filled = pillOn)

                val vPct = (state.config.vocalVolume * 100f).roundToInt().coerceIn(0, 100)
                val aPct = (state.config.accompanimentVolume * 100f).roundToInt().coerceIn(0, 100)
                vocalPctView.text = "$vPct%"
                instPctView.text = "$aPct%"
                if (vocalBar.progress != vPct) vocalBar.progress = vPct
                if (instBar.progress != aPct) instSliderSafeSet(instBar, aPct)
                stylePresets(state.config.vocalVolume, state.config.accompanimentVolume)

                statusView.text = if (state.autoDisabledByConflict) state.conflictReason else state.backendSummary
                val mon = state.monitor
                if (mon.active) {
                    monitorStrip.visibility = View.VISIBLE
                    monitorStrip.text = String.format(
                        Locale.US,
                        "实时缓冲 %.1fs · 人声 %.1fs · 推理 %dms · 欠载 %d",
                        mon.cushionSec,
                        mon.vocalSec,
                        mon.inferMs,
                        mon.underrunCount,
                    )
                } else {
                    monitorStrip.visibility = View.GONE
                }
            } finally {
                syncingUi = false
            }
        }

        val dialog = ui.bubbleDialog(activity, body, compact = true, mainPage = true)
        val uiHandler = Handler(Looper.getMainLooper())
        val sub = controller.observe(Consumer { next ->
            uiHandler.post {
                if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    render(next)
                }
            }
        })
        val ticker = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return
                val s = controller.state()
                if (s.separationActive) {
                    render(s)
                }
                uiHandler.postDelayed(this, 500L)
            }
        }
        dialog.setOnDismissListener {
            uiHandler.removeCallbacks(ticker)
            runCatching { sub.close() }
            if (activeMixerDialogRef?.get() === dialog) {
                activeMixerDialogRef = null
            }
        }
        render(controller.state())
        activeMixerDialogRef = WeakReference(dialog)
        dialog.show()
        uiHandler.postDelayed(ticker, 500L)
    }

    if (anchor != null) {
        SettingsDialogMotion.from(anchor) { showInner() }
    } else {
        showInner()
    }
}

private fun instSliderSafeSet(bar: SeekBar, value: Int) {
    bar.progress = value
}

private fun SeekBar.disallowParentInterceptOnTouch() {
    setOnTouchListener { v, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.parent?.requestDisallowInterceptTouchEvent(false)
        }
        false
    }
}
