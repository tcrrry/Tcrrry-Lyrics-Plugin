package com.tcrrry.lyrics.listentogether

import android.content.Context
import android.os.Build
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

/** Resolves and stores the member's display nickname for Listen Together rooms and chat. */
internal object ListenTogetherProfileHelper {
    private const val PREFS_NAME = "listen_together_prefs"
    private const val KEY_CUSTOM_NICKNAME = "custom_nickname"
    private const val PRIMARY_ACCOUNT_CLASS = "com.apple.android.music.commerce.jsinterface.account.PrimaryAccount"

    @Volatile private var cachedAccountLoaded = false
    @Volatile private var cachedAccountName: String = ""

    fun sanitizeNickname(raw: String?): String {
        if (raw == null) return ""
        val cleaned = raw.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ").trim().take(24)
        if (cleaned.equals("null", ignoreCase = true)) return ""
        return cleaned
    }

    fun customNickname(context: Context?): String {
        if (context == null) return ""
        return runCatching {
            val stored = context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CUSTOM_NICKNAME, "")
            sanitizeNickname(stored)
        }.getOrDefault("")
    }

    fun saveCustomNickname(context: Context?, raw: String): String {
        val clean = sanitizeNickname(raw)
        if (context != null) {
            runCatching {
                val editor = context.pluginPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                if (clean.isEmpty()) editor.remove(KEY_CUSTOM_NICKNAME)
                else editor.putString(KEY_CUSTOM_NICKNAME, clean)
                editor.apply()
            }
        }
        return clean
    }

    fun detectedAccountName(context: Context?, hostClassLoader: ClassLoader?): String {
        if (cachedAccountLoaded) return cachedAccountName
        val app = context ?: return ""
        val loader = hostClassLoader ?: app.classLoader
        val detected = runCatching {
            val clazz = Class.forName(PRIMARY_ACCOUNT_CLASS, false, loader)
            val ctor = clazz.getConstructor(Context::class.java)
            val account = ctor.newInstance(app)
            val userName = runCatching { clazz.getMethod("getUserName").invoke(account) as? String }.getOrNull()
            val firstName = runCatching { clazz.getMethod("getFirstName").invoke(account) as? String }.getOrNull()
            val lastName = runCatching { clazz.getMethod("getLastName").invoke(account) as? String }.getOrNull()
            composeAccountDisplayName(userName, firstName, lastName)
        }.getOrNull().orEmpty()
        cachedAccountName = detected
        cachedAccountLoaded = true
        return detected
    }

    internal fun composeAccountDisplayName(
        userName: String?,
        firstName: String?,
        lastName: String?,
    ): String {
        fun cleanField(raw: String?): String {
            val trimmed = sanitizeNickname(raw)
            if (trimmed.isEmpty() || trimmed.contains("@")) return ""
            return trimmed
        }
        val full = cleanField(userName)
        if (full.isNotEmpty()) return full
        val first = cleanField(firstName)
        val last = cleanField(lastName)
        if (first.isEmpty()) return last
        if (last.isEmpty()) return first
        val combined = if (containsCjk(first) || containsCjk(last)) "$last$first" else "$first $last"
        return sanitizeNickname(combined)
    }

    internal fun deviceFallbackName(model: String? = Build.MODEL): String {
        val clean = sanitizeNickname(model)
        if (clean.isEmpty() || clean.equals("unknown", ignoreCase = true)) return ""
        return clean
    }

    fun resolvedNickname(
        context: Context?,
        hostClassLoader: ClassLoader?,
        isHost: Boolean,
    ): String {
        val custom = customNickname(context)
        if (custom.isNotEmpty()) return custom
        val account = detectedAccountName(context, hostClassLoader)
        if (account.isNotEmpty()) return account
        val device = deviceFallbackName()
        if (device.isNotEmpty()) return device
        return if (isHost) "房主" else ""
    }

    internal fun resetCacheForTest() {
        cachedAccountLoaded = false
        cachedAccountName = ""
    }

    private fun containsCjk(text: String): Boolean =
        text.any { ch ->
            ch in '\u4E00'..'\u9FFF' ||
                ch in '\u3040'..'\u30FF' ||
                ch in '\uAC00'..'\uD7AF'
        }
}
