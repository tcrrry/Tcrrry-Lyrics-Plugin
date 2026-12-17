package com.tcrrry.lyrics.engine.hook

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import com.tcrrry.lyrics.lyrickt.DefaultLyricInkTheme
import com.tcrrry.lyrics.lyrickt.LyricInkTheme
import com.tcrrry.lyrics.lyrickt.LyricTypography
import java.lang.reflect.Method

internal data class HostLyricStyle(
    val typeface: Typeface? = null,
    val weight: Int = 0,
    val typography: LyricTypography = LyricTypography(),
)

/** Reads the module's current lyric settings and its shared font loader, without using host views. */
internal class HostLyricTypography(loader: ClassLoader?) {
    private val config = runCatching {
        val owner = Class.forName("dev.amenhancer.module.config.TargetConfigClient", false, loader)
        val companion = checkNotNull(owner.getField("Companion").get(null))
        val settings = companion.javaClass.getMethod("currentSettings")
        val fontManifest = settings.returnType.getMethod("getFontManifest")
        val fontEnabled = fontManifest.returnType.getMethod("getEnabled")
        val typography = runCatching { settings.returnType.getMethod("getLyricsTypography") }.getOrNull()
        val typographyClass = typography?.returnType
        Config(companion, settings, fontManifest, fontEnabled, typography,
            typographyClass?.getMethod("getFontWeight"),
            typographyClass?.getMethod("getTextSizeOffsetSp"),
            typographyClass?.getMethod("getLineSpacingOffsetDp"))
    }.getOrNull()
    private val fontSessionDelegate = runCatching {
        Class.forName("dev.amenhancer.module.hook.FeatureInstallation", false, loader)
            .getDeclaredField("lyricsTypefaceSession\$delegate").apply { isAccessible = true }
    }.getOrNull()
    private var fontAccess: FontAccess? = null
    private var lastFontRequest: Any? = null
    val available get() = config != null

    fun read(): HostLyricStyle = runCatching {
        val api = config ?: return HostLyricStyle()
        val settings = api.settings.invoke(api.companion)
        val typography = api.typography?.invoke(settings)
        val manifest = checkNotNull(api.fontManifest.invoke(settings))
        val font = if (api.fontEnabled.invoke(manifest) == true) {
            readFont(manifest)
        } else {
            null
        }
        HostLyricStyle(
            typeface = font,
            weight = api.fontWeight.number(typography).coerceIn(0, 1000),
            typography = LyricTypography(
                textSizeOffsetSp = api.textSizeOffset.number(typography).coerceIn(-10, 16).toFloat(),
                lineSpacingOffsetDp = api.lineSpacingOffset.number(typography).coerceIn(-12, 24).toFloat(),
            ),
        )
    }.getOrDefault(HostLyricStyle())

    private fun readFont(manifest: Any): Typeface? = runCatching {
        val access = fontAccess ?: run {
            // The host registers its resource session before plugins load. Never initialize it here.
            val delegate = fontSessionDelegate?.get(null) as? Lazy<*> ?: return null
            if (!delegate.isInitialized()) return null
            val session = delegate.value ?: return null
            val controllerField = session.javaClass.getDeclaredField("loadController")
                .apply { isAccessible = true }
            val controller = checkNotNull(controllerField.get(session))
            FontAccess(session, session.javaClass.getMethod("prepare"), controller,
                controller.javaClass.getMethod("readyValue")).also { fontAccess = it }
        }
        if (lastFontRequest != manifest) {
            // prepare() requests only the host's asynchronous, verified font load.
            access.prepare.invoke(access.session)
            lastFontRequest = manifest
        }
        access.readyValue.invoke(access.controller) as? Typeface
    }.getOrNull()

    private fun Method?.number(instance: Any?): Int =
        if (instance == null) 0 else (this?.invoke(instance) as? Int) ?: 0

    private data class Config(
        val companion: Any,
        val settings: Method,
        val fontManifest: Method,
        val fontEnabled: Method,
        val typography: Method?,
        val fontWeight: Method?,
        val textSizeOffset: Method?,
        val lineSpacingOffset: Method?,
    )

    private data class FontAccess(
        val session: Any,
        val prepare: Method,
        val controller: Any,
        val readyValue: Method,
    )
}

internal class HostLyricTypefaceTheme : LyricInkTheme by DefaultLyricInkTheme {
    private val variants = HashMap<Int, Typeface>()
    var base: Typeface? = null
        set(value) {
            if (field === value) return
            field = value
            variants.clear()
        }

    override fun typeface(context: Context, sizeSp: Float, weight: Int, exactWeight: Boolean): Typeface? {
        val font = base
        if (font == null) {
            if (!exactWeight && weight >= 700) {
                return if (Build.VERSION.SDK_INT >= 28) {
                    runCatching { Typeface.create(Typeface.DEFAULT_BOLD, weight.coerceIn(700, 1000), false) }
                        .getOrDefault(Typeface.DEFAULT_BOLD)
                } else {
                    Typeface.DEFAULT_BOLD
                }
            }
            return DefaultLyricInkTheme.typeface(context, sizeSp, weight, exactWeight)
        }
        return variants.getOrPut(weight) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 28) {
                    Typeface.create(font, weight.coerceIn(1, 1000), false)
                } else {
                    Typeface.create(font, if (weight >= 700) Typeface.BOLD else Typeface.NORMAL)
                }
            }.getOrDefault(font)
        }
    }
}
