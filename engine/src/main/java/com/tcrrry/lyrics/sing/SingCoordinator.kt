package com.tcrrry.lyrics.sing

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import com.tcrrry.lyrics.engine.ui.showSingMixerOverlay
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.amenhancer.plugin.api.PluginContext

/** Coordinates the standalone Sing vocal-separation module inside Tcrrry-Lyrics-Plugin. */
internal object SingCoordinator {
    private const val PREFS_NAME = "tcrrry_sing_module"
    private const val KEY_ENABLED = "enabled"

    @Volatile private var runtime: PluginContext? = null
    @Volatile private var singController: SingController? = null
    @Volatile private var hostSupported = false

    @Synchronized
    fun attach(context: PluginContext) {
        runtime = context
        val pkgOk = context.hostPackageName in setOf("com.apple.android.music", "com.tcrrry.ampplyrics.coexist")
        val verOk = (context.hostVersionCode == 1626L && context.hostVersionName == "7.0.3") ||
            (context.hostVersionCode in setOf(1629L, 1631L) && context.hostVersionName == "7.1.0-beta") ||
            (context.hostVersionCode == 1635L && context.hostVersionName == "7.1.0")
        hostSupported = pkgOk && verOk
        if (!hostSupported) {
            singController = null
            return
        }
        val app = context.application
        singController = SingController(
            runtime = context,
            onOpenMixer = { anchorView ->
                val activity = findActivity(anchorView.context)
                if (activity != null) {
                    Handler(Looper.getMainLooper()).post {
                        runCatching { showSingMixerOverlay(activity, anchorView) }
                    }
                }
            },
            onForceDisablePersist = {
                persistEnabled(app, false)
                runCatching { StandaloneSingBridge.close() }
                PluginDiagnosticLog.record("Sing 自动关闭：检测到 AudioEnhancer 已开启人声分离")
            }
        )
    }

    @Synchronized
    fun start() {
        val ctx = runtime ?: return
        val controller = singController ?: return
        if (!hostSupported) return
        val app = ctx.application
        if (!isModuleEnabled(app)) return
        if (ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ctx.dataDirectory)) {
            persistEnabled(app, false)
            runCatching { StandaloneSingBridge.close() }
            controller.markAutoDisabledByConflict(showToastNotice = true)
            PluginDiagnosticLog.record("Sing 启动检查：AudioEnhancer 人声分离已启用，自动关闭本插件人声分离")
            return
        }
        val started = runCatching { controller.start() }.getOrElse { err ->
            ctx.log("Sing 模块启动失败", err)
            PluginDiagnosticLog.record("Sing 启动失败: ${err.message}")
            false
        }
        if (started) {
            StandaloneSingBridge.install(ctx)
            PluginDiagnosticLog.record("Sing 人声分离模块已启动")
        }
    }

    @Synchronized
    fun close() {
        runCatching { StandaloneSingBridge.close() }
        runCatching { singController?.close() }
        singController = null
        runtime = null
        hostSupported = false
    }

    fun isSupported(): Boolean = hostSupported && singController != null

    fun isSeparationActive(): Boolean = singController?.isSeparationActiveNow() == true

    fun controller(): SingController? = singController

    fun isModuleEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    private fun persistEnabled(context: Context?, enabled: Boolean) {
        context ?: return
        runCatching {
            context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .commit()
        }
    }

    fun isAudioEnhancerConflictActive(): Boolean {
        val ctx = runtime ?: return false
        return ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ctx.dataDirectory)
    }

    @Synchronized
    fun setModuleEnabled(context: Context, enable: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        val controller = singController
        if (!hostSupported || ctx == null || controller == null) {
            return false to "当前宿主版本暂不支持实时人声分离（仅适配 Apple Music 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635）"
        }
        if (enable && ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ctx.dataDirectory)) {
            persistEnabled(context, false)
            controller.markAutoDisabledByConflict(showToastNotice = false)
            return false to "AudioEnhancer 当前已开启人声分离，为避免冲突已自动保持关闭。如需改用本插件，请先在 AudioEnhancer 中关闭「人声分离」"
        }
        persistEnabled(context, enable)
        return if (enable) {
            val started = runCatching { controller.start() }.getOrElse { err ->
                ctx.log("开启 Sing 模块失败", err)
                persistEnabled(context, false)
                return false to "开启人声分离失败：${err.message ?: err.javaClass.simpleName}"
            }
            if (!started) {
                persistEnabled(context, false)
                runCatching { StandaloneSingBridge.close() }
                false to SingController.CONFLICT_MESSAGE
            } else {
                StandaloneSingBridge.install(ctx)
                PluginDiagnosticLog.record("Sing 模块已手动开启")
                true to "人声分离已启用（支持双击原生麦克风打开混音浮窗 / 上下拖动调节）"
            }
        } else {
            runCatching { StandaloneSingBridge.close() }
            controller.stop()
            PluginDiagnosticLog.record("Sing 模块已手动关闭")
            true to "人声分离已关闭"
        }
    }

    fun menuSummary(context: Context): String {
        val controller = singController
            ?: return "当前宿主版本暂不支持（仅适配 7.0.3 / 1626、7.1.0-beta / 1629、1631 与 7.1.0 / 1635）"
        controller.clearConflictIfResolved()
        val snap = controller.state()
        return when {
            isAudioEnhancerConflictActive() -> "已自动避让 · AudioEnhancer 人声分离运行中"
            snap.autoDisabledByConflict -> "已自动关闭 · 与 AudioEnhancer 互斥避让"
            !isModuleEnabled(context) -> "已关闭 · 点击开启实时人声与伴奏分离"
            snap.separationActive -> "实时分离中 · ${snap.backendSummary}"
            snap.engineLoading -> "正在加载推理引擎..."
            snap.engineReady -> "已启用 · ${snap.backendSummary}"
            else -> "已启用 · 点击配置或下载分离模型"
        }
    }

    private fun findActivity(context: Context?): Activity? {
        var cur: Context? = context
        repeat(12) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }
}
