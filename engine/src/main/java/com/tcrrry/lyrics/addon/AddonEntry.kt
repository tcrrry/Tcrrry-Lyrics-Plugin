package com.tcrrry.lyrics.addon

import android.content.Context
import dev.amenhancer.plugin.api.AmppPlugin
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginSettingsSession
import dev.kifranei.ampp.addon.AddonMediaNotificationSourceHook
import dev.kifranei.ampp.addon.AddonOfficialMenuBlocker
import dev.kifranei.ampp.addon.AddonOfficialShareBlocker
import dev.kifranei.ampp.addon.AddonPlayerMoreMenuIntegration
import dev.kifranei.ampp.addon.share.AddonSharePreferences
import dev.kifranei.ampp.media.AmLyricDeliveryBridge
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.TargetBuild

/**
 * Thin add-on entry for the official 1.4.8 package.
 *
 * The original LyricsPlugin class and every other class shipped in 1.4.8 stay byte-for-byte
 * untouched. This entry delegates the original plugin lifecycle and adds the already-tested
 * release3 features: the custom glass ⋯ menu and the media-notification lyric bridge.
 */
class AddonEntry : AmppPlugin() {
    private var runtime: PluginContext? = null
    private var delegate: AmppPlugin? = null
    private var menu: AddonPlayerMoreMenuIntegration? = null
    private var settingsInjector: AddonKifraneiSettingsInjector? = null
    private var menuBlocker: AddonOfficialMenuBlocker? = null
    private var shareBlocker: AddonOfficialShareBlocker? = null
    private var sourceHook: AddonMediaNotificationSourceHook? = null

    override fun onLoad(context: PluginContext) {
        runtime = context
        MediaRuntime.context = context
        // Block the stock 1.4.8 menu slot before the delegate can install it. Official classes
        // live in this plugin's DexClassLoader, not the host class loader.
        runCatching {
            val blocker = AddonOfficialMenuBlocker(javaClass.classLoader!!)
            blocker.install()
            menuBlocker = blocker
        }.onFailure { context.log("1.4.8 addon official-menu blocker skipped: ${it.message}", it) }

        val build = TargetBuild(context.hostPackageName, context.hostVersionName, context.hostVersionCode)
        runCatching {
            val blocker = AddonOfficialShareBlocker(
                javaClass.classLoader!!,
                context.hostClassLoader,
                context.application,
                build,
            )
            blocker.install()
            shareBlocker = blocker
        }.onFailure { context.log("1.4.8 addon share blocker skipped: ${it.message}", it) }

        val original = javaClass.classLoader!!.loadClass("com.tcrrry.lyrics.plugin.LyricsPlugin")
            .getDeclaredConstructor().newInstance() as AmppPlugin
        delegate = original
        original.onLoad(context)

        // Same attach point as the tested release3 LyricsPlugin.onLoad().
        runCatching { AmLyricDeliveryBridge.attach(context) }
            .onFailure { context.log("AM lyric delivery attach skipped: ${it.message}", it) }
        runCatching {
            val hook = AddonMediaNotificationSourceHook(javaClass.classLoader!!)
            hook.install()
            sourceHook = hook
        }.onFailure { context.log("1.4.8 addon lyric-pointer bridge skipped: ${it.message}", it) }
        context.onClose { closeAddon() }
    }

    override fun onStart() {
        val context = runtime ?: return
        delegate?.onStart()

        val build = TargetBuild(context.hostPackageName, context.hostVersionName, context.hostVersionCode)
        runCatching {
            val installed = AddonPlayerMoreMenuIntegration(build)
            installed.install()
            menu = installed
        }.onFailure { context.log("1.4.8 addon menu skipped: ${it.message}", it) }

        // Exact release3 bridge lifecycle; reads its own am_lyric_delivery switch.
        runCatching { AmLyricDeliveryBridge.start() }
            .onFailure { context.log("AM lyric delivery start failed: ${it.message}", it) }

        runCatching {
            val injector = AddonKifraneiSettingsInjector(
                context,
                { AmLyricDeliveryBridge.mediaNotificationEnabled(context.application) },
                { value ->
                    AmLyricDeliveryBridge.setMediaNotificationEnabled(context.application, value)
                },
                { AddonSharePreferences.linkSharingEnabled(context.application) },
                { value ->
                    AddonSharePreferences.setLinkSharingEnabled(context.application, value)
                },
            )
            injector.install()
            settingsInjector = injector
        }.onFailure { context.log("1.4.8 addon settings switch skipped: ${it.message}", it) }
    }

    override fun onStop() {
        closeAddon()
        runCatching { AmLyricDeliveryBridge.stop() }
        delegate?.onStop()
        delegate = null
        runtime = null
    }

    override fun createSettings(context: Context): PluginSettingsSession =
        delegate?.createSettings(context)
            ?: throw IllegalStateException("Original Tcrrry plugin is not loaded")

    private fun closeAddon() {
        settingsInjector?.close()
        settingsInjector = null
        menu?.close()
        menu = null
        menuBlocker?.close()
        menuBlocker = null
        shareBlocker?.close()
        shareBlocker = null
        sourceHook?.close()
        sourceHook = null
    }
}
