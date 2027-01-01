package com.tcrrry.lyrics.engine.hook

import android.os.Handler
import android.os.Looper
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Field

/**
 * Optionally synchronizes AM++ 1.7.6 standalone portrait player's horizontal margin
 * ([dev.amenhancer.player.PortraitGeometry.inset] and [dev.amenhancer.player.PortraitGeometry.controls])
 * with Tcrrry's custom lyric horizontal margin setting so the progress bar, transport controls,
 * volume slider, cover title row, and bottom-left/bottom-right tool buttons stay aligned.
 */
internal object StandalonePlayerMarginBridge {
    private const val MIN_WIDTH_DP = 200f
    private const val MIN_CONTROLS_DP = 120f
    private const val MAX_INSET_FRACTION = 0.20f

    private val lock = Any()
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val registrations = ArrayList<PluginRegistration>()

    @Volatile private var installed = false
    @Volatile private var observer: AutoCloseable? = null
    @Volatile private var lastObservedPlayerMargin: Float? = null

    internal fun computeAdjustedPortraitMargins(widthDp: Float, requestedInsetDp: Float): Pair<Float, Float>? {
        if (!widthDp.isFinite() || !requestedInsetDp.isFinite() || widthDp < MIN_WIDTH_DP) return null
        val maxInset = minOf(LyricsPreference.MAX_HORIZONTAL_MARGIN_DP.toFloat(), widthDp * MAX_INSET_FRACTION)
        val minInset = LyricsPreference.MIN_HORIZONTAL_MARGIN_DP.toFloat().coerceAtMost(maxInset)
        val inset = requestedInsetDp.coerceIn(minInset, maxInset)
        val controls = (widthDp - inset * 2f).coerceAtLeast(MIN_CONTROLS_DP)
        return inset to controls
    }

    fun install(context: PluginContext): Boolean = synchronized(lock) {
        if (installed) return true
        val loader = context.javaClass.classLoader ?: return false
        val app = context.application ?: return false
        return runCatching {
            val geometryClass = loader.loadClass("dev.amenhancer.player.PortraitGeometry")
            val ctor = geometryClass.getDeclaredConstructor(
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val widthField: Field = geometryClass.getDeclaredField("width").apply { isAccessible = true }
            val insetField: Field = geometryClass.getDeclaredField("inset").apply { isAccessible = true }
            val controlsField: Field = geometryClass.getDeclaredField("controls").apply { isAccessible = true }

            val runtimeClass = runCatching { loader.loadClass("dev.amenhancer.module.hook.FragmentContentRuntime") }.getOrNull()
            val runtimeInstance = runCatching { runtimeClass?.getDeclaredField("INSTANCE")?.get(null) }.getOrNull()
            val refreshMethod = runCatching { runtimeClass?.getMethod("refreshPlayers") }.getOrNull()

            registrations += context.hooks.hook(ctor, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (call.throwable != null) return
                    val target = call.receiver ?: return
                    val requested = LyricsPreference.effectivePlayerMarginDp(app) ?: return
                    runCatching {
                        val width = widthField.getFloat(target)
                        val adjusted = computeAdjustedPortraitMargins(width, requested) ?: return
                        insetField.setFloat(target, adjusted.first)
                        controlsField.setFloat(target, adjusted.second)
                    }
                }
            })

            lastObservedPlayerMargin = LyricsPreference.effectivePlayerMarginDp(app)
            observer = LyricsPreference.observeAppearance(app) {
                val next = LyricsPreference.effectivePlayerMarginDp(app)
                if (next != lastObservedPlayerMargin) {
                    lastObservedPlayerMargin = next
                    if (runtimeInstance != null && refreshMethod != null) {
                        main.post {
                            if (installed) runCatching { refreshMethod.invoke(runtimeInstance) }
                        }
                    }
                }
            }

            installed = true
            context.onClose(::close)
            context.log("AM++ 独立播放器边距联动桥已接入", null)
            true
        }.onFailure {
            close()
        }.getOrDefault(false)
    }

    fun close() = synchronized(lock) {
        installed = false
        lastObservedPlayerMargin = null
        observer?.let { runCatching { it.close() } }
        observer = null
        registrations.forEach { runCatching { it.close() } }
        registrations.clear()
    }
}
