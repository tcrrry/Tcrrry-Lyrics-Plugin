package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.tcrrry.audioenhancer.UsbExclusiveConfig
import com.tcrrry.audioenhancer.UsbExclusiveCoordinator
import com.tcrrry.audioenhancer.UsbOutput
import com.tcrrry.audioenhancer.UsbVolume
import com.tcrrry.lyrics.sing.SingCoordinator
import java.util.function.Consumer

/**
 * Hub dialog for "XExcent 音质增强插件（移植）" containing two secondary windows:
 * 1. 人声分离 (Sing)
 * 2. USB 独占增强 (XExcent 1.7.9-smart.2 USB Exclusive + Smart USB + Quality Badge Details)
 */
internal fun showAudioEnhancerHubSettings(activity: Activity, onChanged: () -> Unit = {}) {
    val ui = TcrrryLyricsSettingsUi
    val colors = SettingsUiTheme.colors(activity)
    val body = ui.card(activity)
    body.addView(ui.title(activity, "XExcent 音质增强插件（移植）", 20f))
    body.addView(
        ui.label(
            activity,
            "集成实时人声分离与智能 USB 独占直出 · 液态玻璃适配版",
            12.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 4),
    )

    val singRow = ui.menuRow(activity, "人声分离", SingCoordinator.menuSummary(activity)) {}
    var singSummaryView: TextView? = null
    run {
        val leftCol = (singRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
        singSummaryView = leftCol?.getChildAt(1) as? TextView
    }
    singRow.setOnClickListener { view ->
        SettingsDialogMotion.from(view) {
            showSingSettings(activity) {
                val summary = SingCoordinator.menuSummary(activity)
                singSummaryView?.text = summary
                singRow.contentDescription = "人声分离，$summary"
                onChanged()
            }
        }
    }
    body.addView(singRow, ui.fullMargin(activity, 14))

    val usbRow = ui.menuRow(activity, "USB 独占增强", UsbExclusiveCoordinator.menuSummary(activity)) {}
    var usbSummaryView: TextView? = null
    run {
        val leftCol = (usbRow as? ViewGroup)?.getChildAt(0) as? ViewGroup
        usbSummaryView = leftCol?.getChildAt(1) as? TextView
    }
    usbRow.setOnClickListener { view ->
        SettingsDialogMotion.from(view) {
            showUsbExclusiveSettings(activity) {
                val summary = UsbExclusiveCoordinator.menuSummary(activity)
                usbSummaryView?.text = summary
                usbRow.contentDescription = "USB 独占增强，$summary"
                onChanged()
            }
        }
    }
    body.addView(usbRow, ui.fullMargin(activity, 12))

    body.addView(
        ui.label(
            activity,
            "人声分离源自 22cms（Sing for Android）；USB 独占直出、智能独占及底层传输移植自 XExcent AudioEnhancer 1.7.9 与 NeriPlayer（GPL-3.0）。若同时安装了独立版 AudioEnhancer，对应冲突模块会自动避让。",
            11.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 14),
    )

    val dlg = ui.bubbleDialog(activity, body, compact = true)
    body.addView(ui.action(activity, "完成", emphasized = true) { dlg.dismiss() }, ui.fullMargin(activity, 14))
    dlg.setOnDismissListener { onChanged() }
    dlg.show()
}

/**
 * Secondary settings window for "USB 独占增强" (UAC 1.0/2.0 direct output, Smart USB Exclusive,
 * live signal path inspection, hardware DAC volume, and enhanced player audio quality details).
 */
internal fun showUsbExclusiveSettings(activity: Activity, onChanged: () -> Unit = {}) {
    val ui = TcrrryLyricsSettingsUi
    val colors = SettingsUiTheme.colors(activity)
    if (!UsbExclusiveCoordinator.isSupported()) {
        val body = ui.card(activity).apply {
            addView(ui.title(activity, "USB 独占增强", 20f))
            addView(
                ui.label(
                    activity,
                    "当前宿主版本暂不支持 USB 独占增强（仅适配 Apple Music 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635）。",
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

    val main = Handler(Looper.getMainLooper())
    val body = ui.card(activity)
    body.addView(ui.title(activity, "USB 独占增强", 20f))
    body.addView(
        ui.label(
            activity,
            "UAC 1.0 / 2.0 绕过系统 SRC · 内置智能 USB 独占（smart.2）",
            12.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 4),
    )

    // Conflict banner when standalone AudioEnhancer USB is active
    val conflictBanner = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(activity, 12), ui.dp(activity, 10), ui.dp(activity, 12), ui.dp(activity, 10))
        val bgColor = if (colors.dark) 0x3CE8345C else 0x1FE0294E
        background = ui.shape(activity, bgColor, 12, colors.primary)
        SettingsGlassMaterial.mark(this, SettingsGlassKind.Button, accent = true)
        visibility = View.GONE
    }
    conflictBanner.addView(
        ui.title(activity, "已自动避让 · 独立版 AudioEnhancer 正在使用 USB 输出", 13.5f).apply {
            setTextColor(colors.primary)
        },
    )
    conflictBanner.addView(
        ui.label(
            activity,
            "检测到独立版 AudioEnhancer 已开启 USB 音频输出。为避免双插件抢占 DAC 或重复 Hook，本插件已自动停用 USB 独占；如需改用内置版，请先在独立版中关闭「音频输出」。",
            12f,
            colors.text,
        ),
        ui.fullMargin(activity, 4),
    )
    body.addView(conflictBanner, ui.fullMargin(activity, 12))

    // Error / status text
    val statusView = ui.label(activity, "", 12f, colors.secondary)

    // Master switch holder
    val masterHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(masterHolder, ui.fullMargin(activity, 12))
    body.addView(statusView, ui.fullMargin(activity, 6))

    // Collapsible live signal path card
    var signalPathExpanded = false
    val signalCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(activity, 14), ui.dp(activity, 12), ui.dp(activity, 14), ui.dp(activity, 12))
        val bg = if (colors.dark) 0x22FFFFFF else 0x12000000
        val border = if (colors.dark) 0x24FFFFFF else 0x1A000000
        background = ui.shape(activity, bg, 14, border)
    }
    val signalHeaderRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val signalHeaderLeft = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    signalHeaderLeft.addView(ui.title(activity, "当前输出链路", 14.5f))
    val signalBadgeRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val signalDot = View(activity).apply {
        val sz = ui.dp(activity, 8)
        layoutParams = LinearLayout.LayoutParams(sz, sz).apply { rightMargin = ui.dp(activity, 6) }
        background = ui.shape(activity, colors.secondary, 4, 0)
    }
    val signalBadgeText = ui.label(activity, "未启用", 12.5f, colors.secondary).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    signalBadgeRow.addView(signalDot)
    signalBadgeRow.addView(signalBadgeText)
    signalHeaderLeft.addView(signalBadgeRow, ui.fullMargin(activity, 3))
    signalHeaderRow.addView(
        signalHeaderLeft,
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    val signalChevron = ui.label(activity, "展开 ▾", 12f, colors.secondary)
    signalHeaderRow.addView(signalChevron)
    signalCard.addView(signalHeaderRow)

    val signalDetailsContainer = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    fun detailRow(label: String): TextView {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val k = ui.label(activity, label, 12f, colors.secondary).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(activity, 70), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val v = ui.label(activity, "未确认", 12f, colors.text).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(k)
        row.addView(v)
        signalDetailsContainer.addView(row, ui.fullMargin(activity, 6))
        return v
    }
    val deviceVal = detailRow("USB 设备")
    val inputPcmVal = detailRow("输入 PCM")
    val dacNegVal = detailRow("DAC 协商")
    val procVal = detailRow("数字处理")
    val volPathVal = detailRow("音量路径")
    val transportVal = detailRow("传输状态")
    val detailNoteVal = ui.label(activity, "", 11.5f, colors.secondary)
    signalDetailsContainer.addView(detailNoteVal, ui.fullMargin(activity, 8))
    signalCard.addView(signalDetailsContainer, ui.fullMargin(activity, 6))
    signalCard.setOnClickListener {
        signalPathExpanded = !signalPathExpanded
        signalDetailsContainer.visibility = if (signalPathExpanded) View.VISIBLE else View.GONE
        signalChevron.text = if (signalPathExpanded) "收起 ▴" else "展开 ▾"
    }
    body.addView(signalCard, ui.fullMargin(activity, 12))

    // USB exclusive options container
    body.addView(ui.title(activity, "USB 独占输出", 16f), ui.fullMargin(activity, 16))
    val exclusiveSwitchHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(exclusiveSwitchHolder, ui.fullMargin(activity, 8))

    val smartUsbHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(smartUsbHolder, ui.fullMargin(activity, 10))
    body.addView(
        ui.label(
            activity,
            "智能 USB 独占：检测到其他媒体播放时自动暂停并释放 DAC，安静 2 秒后尝试恢复；手动暂停 3 秒后释放且不自动播放。切换时其他应用可能短暂外放。",
            11.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 4),
    )

    // DAC permission & rescan button
    val rescanBtn = ui.action(activity, "USB DAC 授权与设备重检") {
        if (!UsbExclusiveCoordinator.isMasterEnabled(activity)) {
            ui.toast(activity, "请先开启上方「启用 USB 音频输出」")
            return@action
        }
        val prompted = UsbExclusiveCoordinator.requestUsbPermission()
        ui.toast(
            activity,
            if (prompted) "已发起 USB 访问权限请求或设备扫描"
            else "当前设备已授权或未检测到待授权的 USB 音频设备",
        )
    }
    body.addView(rescanBtn, ui.fullMargin(activity, 12))

    // Hardware volume slider section (shown when active)
    val volumeWrap = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    val volumeLabel = ui.label(activity, "USB DAC 音量", 13f, colors.text).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    var currentVolumeObj: UsbVolume.View? = null
    var updatingVolumeBar = false
    val volumeSeek = SeekBar(activity).apply {
        max = 100
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingVolumeBar) return
                val vol = currentVolumeObj ?: return
                volumeLabel.text = "USB DAC 音量：$progress / ${vol.max}"
                UsbExclusiveCoordinator.setUsbExclusiveVolume(vol, progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }
    volumeWrap.addView(volumeLabel)
    volumeWrap.addView(volumeSeek, ui.fullMargin(activity, 4))
    body.addView(volumeWrap, ui.fullMargin(activity, 12))

    // Secondary switches holder (systemVolumeLink, hardwareVolume, spatialAudioPolicy)
    val advancedSwitchHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    body.addView(advancedSwitchHolder, ui.fullMargin(activity, 12))

    // Player Audio Quality Badge Details Enhancement section
    body.addView(ui.title(activity, "播放页音质详情增强", 16f), ui.fullMargin(activity, 16))
    body.addView(
        ui.binaryChoice(
            activity,
            "增强播放页音质详情弹窗",
            UsbExclusiveCoordinator.isQualityDetailsEnhanced(activity),
        ) { enabled ->
            UsbExclusiveCoordinator.setQualityDetailsEnhanced(activity, enabled)
            ui.toast(activity, if (enabled) "已开启播放页音质详情增强" else "已恢复原生音质详情弹窗")
            onChanged()
        },
        ui.fullMargin(activity, 8),
    )
    body.addView(
        ui.label(
            activity,
            "开启后，点击播放界面音质标识（无损 / 高解析度无损 / 杜比全景声）将在原生液态玻璃卡片中展示更详细的歌曲音频规格、USB 独占链路信息，并提供 USB 独占快速开关。",
            11.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 4),
    )

    // System Bit-Perfect fallback section
    body.addView(ui.title(activity, "系统逐比特输出（实验性）", 16f), ui.fullMargin(activity, 16))
    val bitPerfectHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val bitPerfectStatusLabel = ui.label(activity, "", 11.5f, colors.secondary)
    body.addView(bitPerfectHolder, ui.fullMargin(activity, 8))
    body.addView(bitPerfectStatusLabel, ui.fullMargin(activity, 4))

    body.addView(
        ui.label(
            activity,
            "移植自 XExcent AudioEnhancer 1.7.9-smart.2 与 NeriPlayer USB 引擎（GPL-3.0）。拔插 DAC 或切换路由前请留意耳机音量安全。",
            11.5f,
            colors.secondary,
        ),
        ui.fullMargin(activity, 14),
    )

    var lastExclusiveStatus: UsbOutput.Status = UsbExclusiveCoordinator.exclusiveStatus()
    var lastBitPerfectStatus: UsbOutput.Status = UsbExclusiveCoordinator.bitPerfectStatus()

    var renderedStateKey: String? = null

    fun refreshAll(forceRebuildSwitches: Boolean = false) {
        val conflict = UsbExclusiveCoordinator.isConflictActive()
        val master = UsbExclusiveCoordinator.isMasterEnabled(activity) && !conflict
        val exclusive = UsbExclusiveCoordinator.isExclusiveEnabled(activity)
        val bitPerfect = UsbExclusiveCoordinator.isBitPerfectEnabled(activity)
        val cfg = UsbExclusiveCoordinator.exclusiveConfig()

        conflictBanner.visibility = if (conflict || UsbExclusiveCoordinator.autoDisabledReason().isNotBlank()) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val err = UsbExclusiveCoordinator.lastErrorMessage()
        val exMsg = lastExclusiveStatus.message.orEmpty()
        statusView.text = when {
            err.isNotBlank() -> err
            !master -> "开启总开关后可启用 USB 独占直出、智能独占或系统逐比特输出。"
            exMsg.isNotBlank() -> exMsg
            else -> "已启用，正在检测 USB 音频设备…"
        }
        statusView.setTextColor(if (err.isNotBlank()) colors.primary else colors.secondary)

        // Update live signal path card
        val sp = lastExclusiveStatus.signalPath
        val live = master && (sp?.liveTransfer() == true || lastExclusiveStatus.active)
        signalDot.background = ui.shape(
            activity,
            if (live) 0xFF30D158.toInt() else if (master) 0xFFFF9F0A.toInt() else colors.secondary,
            4,
            0,
        )
        signalBadgeText.text = when {
            !master -> "未启用"
            sp != null -> sp.headerBadge()
            exMsg.isNotBlank() -> exMsg
            else -> "正在检测"
        }
        signalBadgeText.setTextColor(if (live) colors.text else colors.secondary)
        deviceVal.text = sp?.deviceLine() ?: "未确认"
        inputPcmVal.text = sp?.inputPcmLine() ?: "未确认"
        dacNegVal.text = sp?.dacNegotiationLine() ?: "未确认"
        procVal.text = sp?.processingLine() ?: "未确认"
        volPathVal.text = sp?.volumePathLine() ?: "未确认"
        transportVal.text = sp?.transportLine() ?: "未确认"
        detailNoteVal.text = sp?.detailNote()?.takeIf { it.isNotBlank() } ?: exMsg

        // Update hardware volume slider
        val vol = lastExclusiveStatus.volume
        if (master && lastExclusiveStatus.active && vol != null && vol.max > 0) {
            currentVolumeObj = vol
            volumeWrap.visibility = View.VISIBLE
            updatingVolumeBar = true
            volumeSeek.max = vol.max
            volumeSeek.progress = vol.value.coerceIn(0, vol.max)
            updatingVolumeBar = false
            val tag = if (vol.verified) "硬件直控" else "软件衰减"
            volumeLabel.text = "USB DAC 音量（$tag）：${vol.value} / ${vol.max}"
        } else {
            currentVolumeObj = null
            volumeWrap.visibility = View.GONE
        }

        bitPerfectStatusLabel.text = when {
            master && exclusive -> "当前由「USB 独占直出」优先接管；关闭 USB 独占后恢复此实验性系统模式。"
            lastBitPerfectStatus.message.isNotBlank() -> lastBitPerfectStatus.message
            !master -> "启用 USB 音频输出后可配置（需 Android 14+ 支持）。"
            else -> "正在检测系统逐比特能力"
        }

        val stateKey = "$conflict|$master|$exclusive|$bitPerfect|${cfg.smartUsb}|${cfg.systemVolumeLink}|${cfg.hardwareVolume}|${cfg.spatialAudioPolicy}|${lastBitPerfectStatus.supported}"
        if (!forceRebuildSwitches && renderedStateKey == stateKey) return
        renderedStateKey = stateKey

        masterHolder.removeAllViews()
        masterHolder.addView(
            ui.binaryChoice(
                activity,
                "启用 USB 音频输出",
                master,
                enabled = !conflict || master,
            ) { next ->
                val (_, msg) = UsbExclusiveCoordinator.setMasterEnabled(activity, next)
                if (msg.isNotBlank()) ui.toast(activity, msg)
                onChanged()
                refreshAll(forceRebuildSwitches = true)
            },
        )

        exclusiveSwitchHolder.removeAllViews()
        exclusiveSwitchHolder.addView(
            ui.binaryChoice(
                activity,
                "USB 独占直出（UAC 1.0 / 2.0）",
                exclusive,
                enabled = master,
            ) { next ->
                val (_, msg) = UsbExclusiveCoordinator.setExclusiveEnabled(activity, next)
                if (msg.isNotBlank()) ui.toast(activity, msg)
                onChanged()
                refreshAll(forceRebuildSwitches = true)
            },
        )

        smartUsbHolder.removeAllViews()
        smartUsbHolder.addView(
            ui.binaryChoice(
                activity,
                "智能 USB 独占（实验性）",
                cfg.smartUsb,
                enabled = master && exclusive,
            ) { next ->
                val msg = UsbExclusiveCoordinator.updateExclusiveConfig(cfg.withSmartUsb(next))
                if (msg.isNotBlank()) ui.toast(activity, msg)
                onChanged()
                refreshAll(forceRebuildSwitches = true)
            },
        )

        advancedSwitchHolder.removeAllViews()
        val exControlsEnabled = master && exclusive
        advancedSwitchHolder.addView(
            ui.binaryChoice(
                activity,
                "USB 系统音量联动",
                cfg.systemVolumeLink,
                enabled = exControlsEnabled,
            ) { next ->
                val msg = UsbExclusiveCoordinator.updateExclusiveConfig(cfg.withSystemVolumeLink(next))
                if (msg.isNotBlank()) ui.toast(activity, msg)
                refreshAll(forceRebuildSwitches = true)
            },
        )
        advancedSwitchHolder.addView(
            ui.binaryChoice(
                activity,
                "DAC 硬件音量直控",
                cfg.hardwareVolume,
                enabled = exControlsEnabled,
            ) { next ->
                val msg = UsbExclusiveCoordinator.updateExclusiveConfig(cfg.withHardwareVolume(next))
                if (msg.isNotBlank()) ui.toast(activity, msg)
                refreshAll(forceRebuildSwitches = true)
            },
            ui.fullMargin(activity, 10),
        )
        val fallbackSpatial = cfg.spatialAudioPolicy == UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK
        advancedSwitchHolder.addView(
            ui.binaryChoice(
                activity,
                "空间音频放行回系统音频",
                fallbackSpatial,
                enabled = exControlsEnabled,
            ) { allow ->
                val policy = if (allow) {
                    UsbExclusiveConfig.SpatialAudioPolicy.SYSTEM_FALLBACK
                } else {
                    UsbExclusiveConfig.SpatialAudioPolicy.BLOCK_SPATIAL
                }
                val msg = UsbExclusiveCoordinator.updateExclusiveConfig(cfg.withSpatialAudioPolicy(policy))
                if (msg.isNotBlank()) ui.toast(activity, msg)
                refreshAll(forceRebuildSwitches = true)
            },
            ui.fullMargin(activity, 10),
        )

        bitPerfectHolder.removeAllViews()
        bitPerfectHolder.addView(
            ui.binaryChoice(
                activity,
                "系统逐比特输出（Android 14+）",
                bitPerfect,
                enabled = master && !exclusive && (bitPerfect || lastBitPerfectStatus.supported),
            ) { next ->
                val (_, msg) = UsbExclusiveCoordinator.setBitPerfectEnabled(activity, next)
                if (msg.isNotBlank()) ui.toast(activity, msg)
                onChanged()
                refreshAll(forceRebuildSwitches = true)
            },
        )
    }

    refreshAll(forceRebuildSwitches = true)

    val exSub = UsbExclusiveCoordinator.observeExclusiveStatus(Consumer { next ->
        if (next != null) {
            main.post {
                lastExclusiveStatus = next
                refreshAll(forceRebuildSwitches = false)
            }
        }
    })
    val bpSub = UsbExclusiveCoordinator.observeBitPerfectStatus(Consumer { next ->
        if (next != null) {
            main.post {
                lastBitPerfectStatus = next
                refreshAll(forceRebuildSwitches = false)
            }
        }
    })

    val dlg = ui.bubbleDialog(activity, body)
    body.addView(ui.action(activity, "完成", emphasized = true) { dlg.dismiss() }, ui.fullMargin(activity, 14))
    dlg.setOnDismissListener {
        runCatching { exSub.close() }
        runCatching { bpSub.close() }
        onChanged()
    }
    dlg.show()
}
