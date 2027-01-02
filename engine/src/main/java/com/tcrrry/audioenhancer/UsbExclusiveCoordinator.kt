package com.tcrrry.audioenhancer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.tcrrry.lyrics.plugin.PluginDiagnosticLog
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.amenhancer.plugin.api.PluginContext
import java.util.function.Consumer

/**
 * Coordinates the ported XExcent AudioEnhancer 1.7.9-smart.2 USB Exclusive & Smart USB engine
 * inside Tcrrry-Lyrics-Plugin, preserving route authority lifecycle, volume safety, and
 * automatic yield when standalone `com.excent.audioenhancer` owns USB output.
 */
internal object UsbExclusiveCoordinator {
    private const val PREFS_NAME = "tcrrry_usb_exclusive"
    private const val KEY_MASTER_ENABLED = "usb_master_enabled"
    private const val KEY_EXCLUSIVE_ENABLED = "usb_exclusive_enabled"
    private const val KEY_BIT_PERFECT_ENABLED = "usb_bit_perfect_enabled"
    private const val KEY_QUALITY_DETAILS_ENHANCED = "quality_details_enhanced"
    const val CONFLICT_MESSAGE =
        "检测到独立版 AudioEnhancer 已开启 USB 音频输出，已自动停用内置 USB 独占以避免冲突"

    @Volatile private var runtime: PluginContext? = null
    @Volatile private var hostSupported = false
    @Volatile private var started = false
    @Volatile private var routeAuthority: AudioRouteAuthority? = null
    @Volatile private var controller: AudioOutputController? = null
    @Volatile private var conflictWatcher: AutoCloseable? = null
    @Volatile private var clockStatusSub: AutoCloseable? = null
    @Volatile private var globalSessionHook: AutoCloseable? = null
    @Volatile private var exclusiveStreamingActive = false
    @Volatile private var exclusiveDualDeckBlocked = false
    @Volatile private var autoDisabledByConflict = false
    @Volatile private var lastError = ""

    @Synchronized
    fun attach(context: PluginContext) {
        runtime = context
        val pkgOk = context.hostPackageName in setOf("com.apple.android.music", "com.tcrrry.ampplyrics.coexist")
        val verOk = (context.hostVersionCode == 1626L && context.hostVersionName == "7.0.3") ||
            (context.hostVersionCode in setOf(1629L, 1631L) && context.hostVersionName == "7.1.0-beta") ||
            (context.hostVersionCode == 1635L && context.hostVersionName == "7.1.0")
        hostSupported = pkgOk && verOk
        AudioStreamTelemetry.attach(context)
    }

    /**
     * Must be invoked in `onStart()` (after AM++ activates the plugin scope), never in `onLoad()`.
     */
    @Synchronized
    fun start() {
        val ctx = runtime ?: return
        if (!hostSupported || started) return
        started = true
        val app = ctx.application
        if (ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory)) {
            if (isMasterEnabled(app)) {
                persistMaster(app, false)
                autoDisabledByConflict = true
                lastError = CONFLICT_MESSAGE
                PluginDiagnosticLog.record("USB 独占启动避让：$CONFLICT_MESSAGE")
            }
            return
        }
        autoDisabledByConflict = false
        val masterOn = isMasterEnabled(app)
        // If standalone AudioEnhancer is installed & enabled while our own USB output is OFF,
        // avoid pre-installing AudioTrack lifecycle hooks so we never interfere with XExcent.
        if (!masterOn && ExternalUsbConflictGuard.isAudioEnhancerPluginEnabled(ctx.dataDirectory)) {
            return
        }
        val authority = AudioRouteAuthority(ctx)
        routeAuthority = authority
        runCatching { authority.installAndProbe() }
            .onFailure { ctx.log("USB 音轨生命周期监听未就绪", it) }
        ensureGlobalSessionHookLocked(ctx)
        startConflictWatcherLocked(ctx)

        if (masterOn) {
            applyCurrentSettingsLocked(app)
        }
    }

    @Synchronized
    fun close() {
        started = false
        runCatching { conflictWatcher?.close() }
        conflictWatcher = null
        runCatching { clockStatusSub?.close() }
        clockStatusSub = null
        runCatching { globalSessionHook?.close() }
        globalSessionHook = null
        com.tcrrry.audioenhancer.host.SmartSessionHook.clearObservedSession()
        exclusiveStreamingActive = false
        exclusiveDualDeckBlocked = false
        val c = controller
        controller = null
        val auth = routeAuthority
        routeAuthority = null
        if (c != null) {
            runCatching { c.close() }
        } else if (auth != null) {
            runCatching { auth.close() }
        }
        AudioStreamTelemetry.close()
        runtime = null
        hostSupported = false
    }

    fun isSupported(): Boolean = hostSupported && runtime != null

    fun isExclusiveStreamingActive(): Boolean = exclusiveStreamingActive

    /**
     * Lock-free signal for dual-deck mixers (AM++ AutoMix & Tcrrry AutoTransition):
     * true whenever a physical USB DAC is actively held or armed for single-endpoint exclusive output.
     * False on speaker/Bluetooth/unplugged/Dolby-bypass/disabled so AutoMix continues working normally.
     */
    fun isExclusiveDualDeckBlocked(): Boolean = exclusiveDualDeckBlocked

    fun isConflictActive(): Boolean {
        val ctx = runtime ?: return false
        return ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory)
    }

    @Synchronized
    fun clearConflictIfResolved() {
        val ctx = runtime ?: return
        if (!ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory) && autoDisabledByConflict) {
            autoDisabledByConflict = false
            if (lastError == CONFLICT_MESSAGE) lastError = ""
        }
    }

    fun autoDisabledReason(): String {
        clearConflictIfResolved()
        return if (autoDisabledByConflict) CONFLICT_MESSAGE else ""
    }

    fun lastErrorMessage(): String = lastError

    fun isMasterEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_MASTER_ENABLED, false)

    fun isExclusiveEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_EXCLUSIVE_ENABLED, true)

    fun isBitPerfectEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_BIT_PERFECT_ENABLED, false)

    fun isQualityDetailsEnhanced(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_QUALITY_DETAILS_ENHANCED, true)

    fun setQualityDetailsEnhanced(context: Context, enabled: Boolean) {
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_QUALITY_DETAILS_ENHANCED, enabled)
            .apply()
    }

    @Synchronized
    fun setMasterEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        if (!hostSupported || ctx == null) {
            return false to "当前宿主版本暂不支持 USB 独占增强"
        }
        if (enabled && ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory)) {
            persistMaster(context, false)
            autoDisabledByConflict = true
            lastError = CONFLICT_MESSAGE
            return false to CONFLICT_MESSAGE
        }
        autoDisabledByConflict = false
        persistMaster(context, enabled)
        return applyCurrentSettingsLocked(context)
    }

    @Synchronized
    fun setExclusiveEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        if (!hostSupported || ctx == null) return false to "当前宿主版本暂不支持 USB 独占增强"
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_EXCLUSIVE_ENABLED, enabled)
            .commit()
        if (!isMasterEnabled(context)) {
            return true to (if (enabled) "已保存 USB 独占直出（开启总开关后生效）" else "已关闭 USB 独占直出")
        }
        return applyCurrentSettingsLocked(context)
    }

    @Synchronized
    fun setBitPerfectEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        if (!hostSupported || ctx == null) return false to "当前宿主版本暂不支持 USB 独占增强"
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BIT_PERFECT_ENABLED, enabled)
            .commit()
        if (!isMasterEnabled(context)) {
            return true to (if (enabled) "已保存系统逐比特输出" else "已关闭系统逐比特输出")
        }
        return applyCurrentSettingsLocked(context)
    }

    /**
     * One-tap USB Exclusive toggle designed for the player Audio Quality Details popup.
     */
    @Synchronized
    fun quickToggleExclusive(context: Context, enable: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        if (!hostSupported || ctx == null) return false to "当前宿主版本暂不支持 USB 独占"
        if (enable && ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory)) {
            autoDisabledByConflict = true
            return false to CONFLICT_MESSAGE
        }
        autoDisabledByConflict = false
        val prefs = context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (enable) {
            prefs.putBoolean(KEY_MASTER_ENABLED, true)
            prefs.putBoolean(KEY_EXCLUSIVE_ENABLED, true)
        } else {
            prefs.putBoolean(KEY_EXCLUSIVE_ENABLED, false)
            if (!isBitPerfectEnabled(context)) {
                prefs.putBoolean(KEY_MASTER_ENABLED, false)
            }
        }
        prefs.commit()
        val (ok, msg) = applyCurrentSettingsLocked(context)
        return ok to if (ok) {
            if (enable) "已开启 USB 独占直出" else "已关闭 USB 独占直出"
        } else {
            msg
        }
    }

    fun isExclusiveEffectivelyChecked(context: Context): Boolean =
        isMasterEnabled(context) && isExclusiveEnabled(context) && !isConflictActive()

    @Synchronized
    fun exclusiveConfig(): UsbExclusiveConfig {
        val c = controller
        if (c != null) return c.exclusiveConfig()
        val ctx = runtime ?: return UsbExclusiveConfig.defaults()
        return UsbExclusiveConfig.Store(ctx.dataDirectory).read()
    }

    @Synchronized
    fun updateExclusiveConfig(updated: UsbExclusiveConfig): String {
        val ctx = runtime ?: return "模块未就绪"
        val prev = exclusiveConfig()
        val c = controller
        if (c != null) {
            return runCatching {
                c.updateExclusiveConfig(updated)
                UsbExclusiveConfig.updateToast(prev, updated)
            }.getOrElse { err ->
                ctx.log("更新 USB 独占配置失败", err)
                "更新设置失败：${err.message ?: err.javaClass.simpleName}"
            }
        }
        return runCatching {
            UsbExclusiveConfig.Store(ctx.dataDirectory).write(updated)
            UsbExclusiveConfig.updateToast(prev, updated)
        }.getOrElse { err ->
            ctx.log("写入 USB 独占配置失败", err)
            "保存设置失败：${err.message ?: err.javaClass.simpleName}"
        }
    }

    @Synchronized
    fun exclusiveStatus(): UsbOutput.Status {
        val c = controller ?: return UsbOutput.Status(false, "USB 独占增强未启用")
        return runCatching { c.exclusiveStatus() }
            .getOrElse { UsbOutput.Status(false, "正在检测 USB DAC") }
    }

    @Synchronized
    fun bitPerfectStatus(): UsbOutput.Status {
        val c = controller ?: return UsbOutput.Status(false, "USB 音频输出未启用")
        return runCatching { c.bitPerfectStatus() }
            .getOrElse { UsbOutput.Status(false, "正在检测系统逐比特输出") }
    }

    @Synchronized
    fun observeExclusiveStatus(observer: Consumer<UsbOutput.Status>): AutoCloseable {
        val c = controller
        if (c != null) return c.observeExclusiveStatus(observer)
        observer.accept(exclusiveStatus())
        return AutoCloseable {}
    }

    @Synchronized
    fun observeBitPerfectStatus(observer: Consumer<UsbOutput.Status>): AutoCloseable {
        val c = controller
        if (c != null) return c.observeBitPerfectStatus(observer)
        observer.accept(bitPerfectStatus())
        return AutoCloseable {}
    }

    @Synchronized
    fun requestUsbPermission(): Boolean {
        val c = controller ?: return false
        return runCatching { c.requestUsbPermission() }.getOrDefault(false)
    }

    @Synchronized
    fun setUsbExclusiveVolume(vol: UsbVolume.View, index: Int) {
        val c = controller ?: return
        runCatching { c.setExclusiveVolume(vol, index) }
    }

    fun menuSummary(context: Context): String {
        if (!isSupported()) return "当前宿主版本暂不支持"
        clearConflictIfResolved()
        if (isConflictActive()) return "已自动避让 · 独立版 AudioEnhancer 运行中"
        if (autoDisabledByConflict) return "已自动关闭 · 与独立版 AudioEnhancer 互斥"
        if (!isMasterEnabled(context)) return "已关闭 · UAC 1.0/2.0 绕过 SRC 与智能独占"
        val status = exclusiveStatus()
        val cfg = exclusiveConfig()
        val smartTag = if (cfg.smartUsb) " · 智能独占" else ""
        return when {
            status.active -> "独占直出中$smartTag · ${status.signalPath?.headerBadge() ?: status.message}"
            isExclusiveEnabled(context) -> "已启用$smartTag · ${status.message.ifBlank { "等待 USB DAC 连接" }}"
            isBitPerfectEnabled(context) -> "系统逐比特模式 · ${bitPerfectStatus().message}"
            else -> "已启用总开关 · 请开启 USB 独占直出"
        }
    }

    fun hubMenuSummary(context: Context): String {
        clearConflictIfResolved()
        val singConflict = com.tcrrry.lyrics.sing.SingCoordinator.isAudioEnhancerConflictActive()
        val singActive = !singConflict && com.tcrrry.lyrics.sing.SingCoordinator.isSeparationActive()
        val singEnabled = !singConflict && com.tcrrry.lyrics.sing.SingCoordinator.isModuleEnabled(context)
        val usbConflict = isConflictActive()
        val usbOn = !usbConflict && isMasterEnabled(context)
        val usbActive = usbOn && exclusiveStatus().active
        val parts = ArrayList<String>(2)
        parts += when {
            singConflict -> "人声分离已避让"
            singActive -> "人声分离运行中"
            singEnabled -> "人声分离已开"
            else -> "人声分离已关"
        }
        parts += when {
            usbConflict -> "USB 独占已避让"
            usbActive -> if (exclusiveConfig().smartUsb) "USB 智能独占中" else "USB 独占直出中"
            usbOn -> if (exclusiveConfig().smartUsb) "USB 智能独占待机" else "USB 独占已开"
            else -> "USB 独占已关"
        }
        return parts.joinToString(" · ")
    }

    private fun ensureGlobalSessionHookLocked(ctx: PluginContext) {
        if (globalSessionHook != null) return
        runCatching {
            globalSessionHook = com.tcrrry.audioenhancer.host.SmartSessionHook.installGlobal(ctx)
        }.onFailure { ctx.log("Smart USB 全局媒体会话监听未就绪", it) }
    }

    private fun ensureControllerLocked(ctx: PluginContext): AudioOutputController {
        ensureGlobalSessionHookLocked(ctx)
        controller?.let { return it }
        val authority = routeAuthority ?: AudioRouteAuthority(ctx).also {
            routeAuthority = it
            runCatching { it.installAndProbe() }
        }
        val created = AudioOutputController(ctx, UsbExclusiveConfig.Store(ctx.dataDirectory), authority)
        controller = created
        runCatching { clockStatusSub?.close() }
        clockStatusSub = runCatching {
            created.observeExclusiveStatus { st ->
                val stage = st?.signalPath?.stage
                val liveNow = st?.active == true || st?.signalPath?.liveTransfer() == true
                val dualBlocked = liveNow || stage in setOf(
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.IDLE_READY,
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.PREPARING,
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.WAITING_INPUT,
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.PAUSED,
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.DRAINING,
                    com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy.Stage.TRANSFERRING,
                )
                val prev = exclusiveStreamingActive
                exclusiveStreamingActive = liveNow
                exclusiveDualDeckBlocked = dualBlocked
                if (liveNow != prev) {
                    com.tcrrry.lyrics.sing.SingClockSync.notifyClockResync()
                }
            }
        }.getOrNull()
        return created
    }

    private fun applyCurrentSettingsLocked(context: Context): Pair<Boolean, String> {
        val ctx = runtime ?: return false to "模块未就绪"
        val master = isMasterEnabled(context)
        val exclusive = isExclusiveEnabled(context)
        val bitPerfect = isBitPerfectEnabled(context)
        if (master && ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ctx.dataDirectory)) {
            persistMaster(context, false)
            autoDisabledByConflict = true
            lastError = CONFLICT_MESSAGE
            return false to CONFLICT_MESSAGE
        }
        if (HookGroup.installBlocked(ctx)) {
            lastError = "Hook 注销未确认，请重启 Apple Music 后重试"
            return false to lastError
        }
        val snapshot = Settings(master, exclusive, bitPerfect)
        return try {
            if (master) {
                val ctrl = ensureControllerLocked(ctx)
                ctrl.apply(snapshot)
                startConflictWatcherLocked(ctx)
                lastError = ""
                PluginDiagnosticLog.record("USB 独占增强已应用: exclusive=$exclusive bitPerfect=$bitPerfect smart=${ctrl.exclusiveConfig().smartUsb}")
                true to "已保存并应用 USB 独占设置"
            } else {
                controller?.apply(snapshot)
                if (controller == null && routeAuthority == null) {
                    stopConflictWatcherLocked()
                }
                lastError = ""
                PluginDiagnosticLog.record("USB 独占增强已关闭")
                true to "已关闭 USB 音频输出"
            }
        } catch (err: Throwable) {
            lastError = err.message ?: err.javaClass.simpleName
            ctx.log("应用 USB 独占设置失败", err)
            PluginDiagnosticLog.record("USB 独占应用失败: $lastError")
            false to "应用 USB 设置失败：$lastError"
        }
    }

    private fun startConflictWatcherLocked(ctx: PluginContext) {
        if (conflictWatcher != null) return
        conflictWatcher = ExternalUsbConflictGuard.watchAudioEnhancer(ctx.dataDirectory) {
            autoDisableDueToConflict()
        }
    }

    private fun stopConflictWatcherLocked() {
        runCatching { conflictWatcher?.close() }
        conflictWatcher = null
    }

    private fun autoDisableDueToConflict() {
        val ctx = runtime ?: return
        val wasActive: Boolean
        synchronized(this) {
            wasActive = isMasterEnabled(ctx.application) || controller != null || routeAuthority != null
            autoDisabledByConflict = true
            lastError = CONFLICT_MESSAGE
            persistMaster(ctx.application, false)
            stopConflictWatcherLocked()
            runCatching { clockStatusSub?.close() }
            clockStatusSub = null
            runCatching { globalSessionHook?.close() }
            globalSessionHook = null
            com.tcrrry.audioenhancer.host.SmartSessionHook.clearObservedSession()
            exclusiveStreamingActive = false
            exclusiveDualDeckBlocked = false
            val c = controller
            controller = null
            val auth = routeAuthority
            routeAuthority = null
            if (c != null) {
                runCatching { c.apply(Settings(false, false, false)) }
                runCatching { c.close() }
            } else if (auth != null) {
                runCatching { auth.close() }
            }
        }
        if (wasActive) {
            PluginDiagnosticLog.record("USB 独占运行期避让：$CONFLICT_MESSAGE")
            Handler(Looper.getMainLooper()).post {
                runCatching { Toast.makeText(ctx.application, CONFLICT_MESSAGE, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun persistMaster(context: Context, enabled: Boolean) {
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MASTER_ENABLED, enabled)
            .commit()
    }
}
