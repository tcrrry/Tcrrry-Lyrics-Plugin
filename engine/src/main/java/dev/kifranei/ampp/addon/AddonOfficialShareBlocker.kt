package dev.kifranei.ampp.addon

import android.app.Application
import dev.kifranei.ampp.addon.share.AddonCardSharingFeature
import dev.kifranei.ampp.addon.share.AddonCardSharingIntegration
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginScope
import dev.kifranei.ampp.media.TargetBuild
import dev.kifranei.ampp.media.TargetCapabilityInstall

/**
 * Replaces the old 1.4.8 card-sharing slot with the tested release3 implementation, and
 * removes release3's already-removed LyricsMoreShareIntegration which pushed the native
 * lyric-share controls out of view.
 */
internal class AddonOfficialShareBlocker(
    private val pluginLoader: ClassLoader,
    private val hostLoader: ClassLoader,
    private val application: Application,
    private val build: TargetBuild,
) {
    private val scope = PluginScope()

    fun install() {
        try {
            val targetType = pluginLoader.loadClass("dev.kifranei.ampp.media.CardSharingTarget")
            val featureInstall = pluginLoader.loadClass("dev.kifranei.ampp.media.CardSharingFeature")
                .getDeclaredMethod("install", targetType)
            check(MediaRuntime.hookMethod(featureInstall, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val outcome: TargetCapabilityInstall = runCatching {
                        AddonCardSharingFeature().install(
                            AddonCardSharingIntegration(application, hostLoader, build),
                        )
                    }.getOrElse {
                        TargetCapabilityInstall.Unsupported("Add-on card sharing failed: ${it.message}")
                    }
                    param.result = outcome
                }
            }, scope))

            val lyricsMoreInstall = pluginLoader.loadClass("dev.kifranei.ampp.media.LyricsMoreShareIntegration")
                .getDeclaredMethod("install")
            check(MediaRuntime.hookMethod(lyricsMoreInstall, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = TargetCapabilityInstall.Unsupported("Disabled by add-on share layout")
                }
            }, scope))
            scope.activate()
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
    }

    fun close() {
        scope.close()
    }
}
