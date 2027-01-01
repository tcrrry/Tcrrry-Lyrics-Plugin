package com.tcrrry.lyrics.plugin

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.widget.Toast
import com.tcrrry.artistradio.ArtistRadio
import com.tcrrry.artistradio.RadioDialogs
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginRegistration
import java.io.File
import java.io.InputStream
import java.lang.ref.WeakReference

/**
 * Coordinates the integrated Advanced Radio (高级电台) module inside Tcrrry-Lyrics-Plugin:
 * - Lives in isolated `artist_radio/` data & cache subdirectories so it never collides with lyrics storage.
 * - On first boot, non-destructively migrates saved stations & local listening history from standalone
 *   `com.tcrrry.artistradio` if present.
 * - Supports live enable/disable and direct sheet launch from 「更多工具 → 高级电台」.
 */
internal object AdvancedRadioCoordinator {
    private const val PREFS_NAME = "tcrrry_advanced_radio_module"
    private const val KEY_ENABLED = "enabled"
    private const val SUBDIR = "artist_radio"
    private const val LEGACY_PLUGIN_ID = "com.tcrrry.artistradio"
    private const val MIGRATION_MARKER = ".migrated_from_standalone"

    @Volatile private var runtime: PluginContext? = null
    @Volatile private var hostSupported = false
    @Volatile private var instance: ArtistRadio? = null
    private var openSheetRef: WeakReference<Dialog>? = null

    private class ScopedRadioContext(
        private val delegate: PluginContext,
        private val scopedDataDir: File,
        private val scopedCacheDir: File,
    ) : PluginContext {
        override fun getApplication(): Application = delegate.application
        override fun getHostClassLoader(): ClassLoader = delegate.hostClassLoader
        override fun getHostPackageName(): String = delegate.hostPackageName
        override fun getHostVersionName(): String = delegate.hostVersionName
        override fun getHostVersionCode(): Long = delegate.hostVersionCode
        override fun getHooks(): PluginHooks = delegate.hooks
        override fun getDataDirectory(): File = scopedDataDir
        override fun getCacheDirectory(): File = scopedCacheDir
        override fun openAsset(path: String): InputStream = delegate.openAsset(path)
        override fun log(message: String, throwable: Throwable?) = delegate.log(message, throwable)
        // Lifecycle is owned strictly by AdvancedRadioCoordinator.close() so toggle OFF/ON never leaks callbacks.
        override fun onClose(action: Runnable) = Unit
        override fun claimResource(key: String, exclusive: Boolean): PluginRegistration =
            delegate.claimResource(key, exclusive)
    }

    internal fun migrateStandaloneDataIfNeeded(targetDataDir: File, legacyDataDir: File?): Int {
        if (legacyDataDir == null || !legacyDataDir.isDirectory) return 0
        val marker = File(targetDataDir, MIGRATION_MARKER)
        val existingStations = File(targetDataDir, "stations.json")
        if (marker.exists() || existingStations.exists()) return 0
        targetDataDir.mkdirs()
        var copied = 0
        legacyDataDir.listFiles()?.forEach { src ->
            if (!src.isFile) return@forEach
            val name = src.name
            val eligible = (name.startsWith("stations") || name.startsWith("heard")) && name.endsWith(".json")
            if (!eligible) return@forEach
            val dst = File(targetDataDir, name)
            if (!dst.exists()) {
                runCatching {
                    src.copyTo(dst, overwrite = false)
                    copied++
                }
            }
        }
        runCatching { marker.writeText("migrated=$copied\n") }
        return copied
    }

    @Synchronized
    fun attach(context: PluginContext) {
        runtime = context
        hostSupported = context.hostPackageName in setOf("com.apple.android.music", "com.tcrrry.ampplyrics.coexist") &&
            context.hostVersionCode == 1635L
    }

    @Synchronized
    fun start() {
        val ctx = runtime ?: return
        if (!hostSupported || !isEnabled(ctx.application)) return
        ensureRunningLocked(ctx)
    }

    @Synchronized
    fun close() {
        runCatching { openSheetRef?.get()?.dismiss() }
        openSheetRef = null
        val cur = instance
        instance = null
        if (cur != null) {
            runCatching { cur.onStop() }
        }
        runtime = null
        hostSupported = false
    }

    fun isSupported(): Boolean = hostSupported

    fun isEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    private fun persistEnabled(context: Context, enabled: Boolean) {
        runCatching {
            context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .apply()
        }
    }

    @Synchronized
    private fun ensureRunningLocked(ctx: PluginContext): ArtistRadio? {
        instance?.takeUnless { it.stopped }?.let { return it }
        return runCatching {
            val dataDir = File(ctx.dataDirectory, SUBDIR).apply { mkdirs() }
            val cacheDir = File(ctx.cacheDirectory, SUBDIR).apply { mkdirs() }
            val legacyDir = ctx.dataDirectory.parentFile?.let { File(it, LEGACY_PLUGIN_ID) }
            val migrated = migrateStandaloneDataIfNeeded(dataDir, legacyDir)
            if (migrated > 0) {
                PluginDiagnosticLog.record("高级电台：已自动迁移旧独立版数据（$migrated 个文件）")
            }
            val scoped = ScopedRadioContext(ctx, dataDir, cacheDir)
            val radio = ArtistRadio()
            radio.onLoad(scoped)
            radio.onStart()
            instance = radio
            PluginDiagnosticLog.record("高级电台模块已启动（电台数=${radio.groups.size}）")
            radio
        }.onFailure { err ->
            ctx.log("高级电台启动失败（歌词核心不受影响）", err)
            PluginDiagnosticLog.record("高级电台启动失败：${err.message}")
        }.getOrNull()
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val ctx = runtime
        if (!hostSupported || ctx == null) {
            return false to "仅支持 Apple Music 7.1.0（1635）"
        }
        persistEnabled(context, enabled)
        return if (enabled) {
            val started = ensureRunningLocked(ctx) != null
            if (started) true to "已启用高级电台"
            else false to "高级电台启动失败，请查看诊断日志"
        } else {
            runCatching { openSheetRef?.get()?.dismiss() }
            openSheetRef = null
            val cur = instance
            instance = null
            if (cur != null) runCatching { cur.onStop() }
            PluginDiagnosticLog.record("高级电台模块已关闭")
            true to "已关闭高级电台"
        }
    }

    fun openQuickSheet(activity: Activity, anchor: android.view.View? = null): Boolean {
        val ctx = runtime
        if (!hostSupported || ctx == null) {
            Toast.makeText(activity, "高级电台仅适配 Apple Music 7.1.0（1635）", Toast.LENGTH_SHORT).show()
            return false
        }
        val radio = synchronized(this) {
            if (!isEnabled(activity)) persistEnabled(activity, true)
            ensureRunningLocked(ctx)
        } ?: run {
            Toast.makeText(activity, "高级电台未就绪，请稍后重试", Toast.LENGTH_SHORT).show()
            return false
        }
        if (activity.isFinishing || activity.isDestroyed) return false
        return radio.openCurrentQuickSheet(activity, anchor)
    }

    fun openPanel(activity: Activity): Boolean {
        val ctx = runtime
        if (!hostSupported || ctx == null) {
            Toast.makeText(activity, "高级电台仅适配 Apple Music 7.1.0（1635）", Toast.LENGTH_SHORT).show()
            return false
        }
        val radio = synchronized(this) {
            if (!isEnabled(activity)) persistEnabled(activity, true)
            ensureRunningLocked(ctx)
        } ?: run {
            Toast.makeText(activity, "高级电台未就绪，请稍后重试", Toast.LENGTH_SHORT).show()
            return false
        }
        if (activity.isFinishing || activity.isDestroyed) return false
        runCatching { openSheetRef?.get()?.dismiss() }
        val sheet = runCatching {
            RadioDialogs.presentRadioSheet(activity, radio) {
                openSheetRef = null
            }
        }.getOrNull()
        if (sheet == null) {
            Toast.makeText(activity, "无法打开高级电台面板", Toast.LENGTH_SHORT).show()
            return false
        }
        openSheetRef = WeakReference(sheet)
        return true
    }

    fun menuSummary(context: Context): String {
        if (!hostSupported) return "仅适配 Apple Music 7.1.0 (1635)"
        if (!isEnabled(context)) return "已关闭"
        val cur = instance
        val count = cur?.groups?.size ?: 0
        return if (count > 0) "已开启 · $count 个电台" else "已开启 · 自定义电台与相似延伸"
    }
}
