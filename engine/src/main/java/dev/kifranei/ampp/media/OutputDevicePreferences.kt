package dev.kifranei.ampp.media

import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import java.security.MessageDigest
import java.util.Locale

internal object OutputDevicePreferences {
    private fun prefs(context: Context) = context.pluginPreferences("output_device_icons", Context.MODE_PRIVATE)
    fun key(route: AudioOutputRoute): String {
        val identity = route.address?.takeIf(String::isNotBlank)
            ?: BluetoothOutputName.clean(route.name).orEmpty()
        val value = "${if (route.isBluetooth) "bluetooth" else route.kind.name}:${identity.lowercase(Locale.ROOT)}"
        return MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    fun selected(context: Context, key: String): OutputDeviceIcon? {
        val value = prefs(context).getString(key, null)
        return OutputDeviceIcon.entries.firstOrNull { it.name == value }?.let(::category)
    }
    fun save(context: Context, key: String, icon: OutputDeviceIcon?) {
        prefs(context).edit().apply {
            if (icon == null) remove(key) else putString(key, category(icon).name)
        }.apply()
    }
    // Preview builds stored brand-specific values. Preserve them as the corresponding category.
    fun category(icon: OutputDeviceIcon): OutputDeviceIcon = when (icon) {
        OutputDeviceIcon.AIRPODS -> OutputDeviceIcon.EARBUDS
        OutputDeviceIcon.AIRPODS_PRO -> OutputDeviceIcon.IN_EAR
        OutputDeviceIcon.XIAOMI_CLIP -> OutputDeviceIcon.EARCLIP
        else -> icon
    }
    fun label(icon: OutputDeviceIcon): String = when (category(icon)) {
        OutputDeviceIcon.SYSTEM -> "系统输出"
        OutputDeviceIcon.HEADPHONES -> "通用耳机"
        OutputDeviceIcon.SPEAKER -> "音箱"
        OutputDeviceIcon.EARCLIP -> "耳夹式"
        OutputDeviceIcon.IN_EAR -> "入耳式"
        OutputDeviceIcon.EARBUDS -> "耳塞 / 半入耳"
        OutputDeviceIcon.OVER_EAR -> "头戴大耳"
        OutputDeviceIcon.EARHOOK -> "耳挂 / 开放式"
        OutputDeviceIcon.WIRED -> "有线耳机"
        else -> error("Unmapped legacy output category")
    }
}
