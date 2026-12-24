package dev.kifranei.ampp.addon.share

import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

/** Same release3 semantics: song-row WeChat/QQ uses the Apple Music page link by default. */
internal object AddonSharePreferences {
    private const val PREFS = "tcrrry_addon_sharing"
    private const val KEY_SHARE_WITH_LINK = "share_with_link"

    fun linkSharingEnabled(context: Context): Boolean =
        runCatching { context.pluginPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHARE_WITH_LINK, true) }
            .getOrDefault(true)

    fun setLinkSharingEnabled(context: Context, enabled: Boolean) {
        runCatching {
            context.pluginPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_SHARE_WITH_LINK, enabled).apply()
        }
    }
}
