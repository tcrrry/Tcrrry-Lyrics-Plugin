package dev.kifranei.ampp.media

import android.content.Context
import dev.amenhancer.plugin.api.PluginContext
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

/**
 * Media-notification lyrics delivery for the integrated Tcrrry build.
 *
 * Tcrrry 1.4.x already owns the Kifranei appearance features (glass, auto-transition,
 * sharing, downloads) with its own coexistence/interlock logic in KifraneiAppearanceBridge.
 * This bridge adds only the missing capability: writing the current lyric into the
 * MediaSession title for Bluetooth/car/system-media display.
 *
 * It deliberately has no "lyrics source" selector — lyrics always come from the host's
 * native TTML channel, which Tcrrry itself feeds, so the two plugins stay in series.
 */
internal object AmLyricDeliveryBridge {
    private const val PREFS_NAME = "am_lyric_delivery"
    private const val KEY_MEDIA_NOTIFICATION = "media_notification_lyrics"

    private var runtime: PluginContext? = null
    private var installed = false

    fun mediaNotificationEnabled(context: Context): Boolean =
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MEDIA_NOTIFICATION, true)

    fun setMediaNotificationEnabled(context: Context, enabled: Boolean) {
        context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MEDIA_NOTIFICATION, enabled).apply()
    }

    fun attach(context: PluginContext) {
        runtime = context
        MediaRuntime.context = context
    }

    fun start() {
        val context = runtime ?: return
        val app = context.application
        if (!mediaNotificationEnabled(app)) {
            context.log("AM lyric delivery: media notification lyrics disabled", null)
            return
        }
        if (installed) return
        val build = TargetBuild(context.hostPackageName, context.hostVersionName, context.hostVersionCode)
        val options = SystemLyricDeliveryIntegration.Options(mediaNotificationLyrics = true)
        runCatching {
            val resource = context.claimResource("shared:applemusic-system-lyric-delivery", true)
            val result = try {
                SystemLyricDeliveryIntegration(app, context.hostClassLoader, build, options).install()
            } catch (error: Throwable) { resource.close(); throw error }
            if (result is TargetCapabilityInstall.Unsupported) resource.close()
            installed = result is TargetCapabilityInstall.Active
            context.log("AM lyric delivery: ${result.message}", null)
        }.onFailure {
            // Fail open: this capability never affects Tcrrry's own lyrics.
            context.log("AM lyric delivery skipped: ${it.message}", it)
        }
    }

    fun stop() {
        installed = false
        runtime = null
    }
}
