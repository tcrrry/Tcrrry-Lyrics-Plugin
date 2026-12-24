package dev.kifranei.ampp.addon

import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginScope
import dev.kifranei.ampp.media.TargetCapabilityInstall

/**
 * Stops the stock 1.4.8 player-menu slot from competing with the add-on menu.
 *
 * Both implementations hook Dialog.show; leaving the stock one active produced two captures,
 * double captures against a window that had no surface yet, and occasional native fallback.
 * Only the slot's install() result is overridden at runtime; the 1.4.8 DEX is never edited.
 */
internal class AddonOfficialMenuBlocker(private val loader: ClassLoader) {
    private val scope = PluginScope()

    fun install() {
        try {
            val method = loader.loadClass("dev.kifranei.ampp.media.PlayerMoreMenuIntegration")
                .getDeclaredMethod("install")
            check(MediaRuntime.hookMethod(method, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = TargetCapabilityInstall.Unsupported("Add-on player menu is active")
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
