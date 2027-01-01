package dev.kifranei.ampp.media

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.math.roundToInt

/**
 * Restores Tcrrry/Kifranei's dynamic iOS audio-output device icon (headphones, AirPods,
 * earclip, speaker, wired, etc.) and live device-name caption inside AM++ 1.7.6's
 * standalone Compose player ([dev.amenhancer.player.PlayerIconsKt.Icon] for [Glyph.Output]).
 */
internal class StandaloneAudioOutputBridge : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val registrations = ArrayList<PluginRegistration>()
    private val inOutputIcon = ThreadLocal<Long?>()
    private var audioObserver: SystemAudioOutput? = null
    private var drawable: IosDeviceOutputDrawable? = null
    private var appContext: Context? = null
    private var refreshPlayersFn: (() -> Unit)? = null

    @Volatile private var currentState: AudioOutputState = AudioOutputState(null, OutputDeviceIcon.SYSTEM, null)
    @Volatile private var closed = false
    @Volatile private var installed = false

    val isActive: Boolean get() = installed && !closed

    fun install(context: PluginContext): Boolean {
        val loader = context.javaClass.classLoader ?: return false
        val app = context.application
        appContext = app
        return runCatching {
            val iconsKt = loader.loadClass("dev.amenhancer.player.PlayerIconsKt")
            val glyphClass = loader.loadClass("dev.amenhancer.player.Glyph")
            val iconMethod = iconsKt.declaredMethods.firstOrNull {
                it.name.startsWith("Icon") && it.parameterTypes.size >= 4 && it.parameterTypes[0] == glyphClass
            } ?: return false
            val canvasKt = loader.loadClass("androidx.compose.foundation.CanvasKt")
            val canvasMethod = canvasKt.declaredMethods.firstOrNull {
                it.name == "Canvas" && it.parameterTypes.size == 4
            } ?: return false
            val onDrawInterface = canvasMethod.parameterTypes[1]
            val drawScopeClass = loader.loadClass("androidx.compose.ui.graphics.drawscope.DrawScope")
            val getDrawContext = drawScopeClass.getMethod("getDrawContext")
            val drawContextClass = getDrawContext.returnType
            val getCanvas = drawContextClass.getMethod("getCanvas")
            val getSize = drawContextClass.declaredMethods.first { it.name.startsWith("getSize") && it.parameterTypes.isEmpty() }
            val androidCanvasKt = loader.loadClass("androidx.compose.ui.graphics.AndroidCanvas_androidKt")
            val getNativeCanvas = androidCanvasKt.getMethod("getNativeCanvas", getCanvas.returnType)

            val runtimeClass = runCatching { loader.loadClass("dev.amenhancer.module.hook.FragmentContentRuntime") }.getOrNull()
            val runtimeInstance = runCatching { runtimeClass?.getDeclaredField("INSTANCE")?.get(null) }.getOrNull()
            val refreshPlayers = runCatching { runtimeClass?.getMethod("refreshPlayers") }.getOrNull()
            if (runtimeInstance != null && refreshPlayers != null) {
                refreshPlayersFn = { main.post { if (!closed) runCatching { refreshPlayers.invoke(runtimeInstance) } } }
            }

            drawable = runCatching {
                IosDeviceOutputDrawable.Factory(context, app.resources).create()
            }.getOrNull()

            val audioManager = app.getSystemService(AudioManager::class.java)
            if (audioManager != null) {
                val obs = SystemAudioOutput(app, audioManager) {
                    refreshState()
                }
                audioObserver = obs
                refreshState()
            }

            val density = app.resources.displayMetrics.density
            val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 10f * app.resources.displayMetrics.scaledDensity
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                textAlign = Paint.Align.CENTER
            }

            registrations += context.hooks.hook(iconMethod, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (closed || !isFeatureEnabled(app)) return
                    val glyph = call.arguments.firstOrNull() as? Enum<*> ?: return
                    if (glyph.name != "Output") return
                    val colorLong = (call.arguments.getOrNull(2) as? Long) ?: 0L
                    inOutputIcon.set(colorLong)
                }
                override fun after(call: PluginCall) {
                    inOutputIcon.remove()
                }
            })

            registrations += context.hooks.hook(canvasMethod, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (closed) return
                    val colorLong = inOutputIcon.get() ?: return
                    val originalOnDraw = call.arguments.getOrNull(1) ?: return
                    val proxy = Proxy.newProxyInstance(
                        onDrawInterface.classLoader,
                        arrayOf(onDrawInterface),
                    ) { _, method, args ->
                        if (method.name == "invoke" && args != null && args.size == 1 && args[0] != null) {
                            val drawn = runCatching {
                                drawCustomOutput(
                                    drawScope = args[0],
                                    colorLong = colorLong,
                                    getDrawContext = getDrawContext,
                                    getCanvas = getCanvas,
                                    getSize = getSize,
                                    getNativeCanvas = getNativeCanvas,
                                    captionPaint = captionPaint,
                                    density = density,
                                )
                            }.getOrDefault(false)
                            if (!drawn) method.invoke(originalOnDraw, args[0])
                            Unit
                        } else {
                            method.invoke(originalOnDraw, *(args ?: emptyArray()))
                        }
                    }
                    call.arguments[1] = proxy
                }
            })

            context.onClose(::close)
            installed = true
            context.log("AM++ 独立播放器听歌设备图标与名称已接入", null)
            true
        }.onFailure {
            close()
            context.log("AM++ 独立播放器听歌设备图标接入失败", it)
        }.getOrDefault(false)
    }

    private fun isFeatureEnabled(app: Context): Boolean {
        val cfg = KifraneiAppearanceBridge.config(app)
        return cfg.masterEnabled && cfg.iosControls
    }

    private fun refreshState() {
        val obs = audioObserver ?: return
        val next = runCatching { obs.current() }.getOrNull() ?: return
        if (next != currentState) {
            currentState = next
            drawable?.kind = next.icon
            refreshPlayersFn?.invoke()
        }
    }

    private fun drawCustomOutput(
        drawScope: Any,
        colorLong: Long,
        getDrawContext: Method,
        getCanvas: Method,
        getSize: Method,
        getNativeCanvas: Method,
        captionPaint: TextPaint,
        density: Float,
    ): Boolean {
        val iconDrawable = drawable ?: return false
        val drawCtx = getDrawContext.invoke(drawScope) ?: return false
        val composeCanvas = getCanvas.invoke(drawCtx) ?: return false
        val nativeCanvas = getNativeCanvas.invoke(null, composeCanvas) as? android.graphics.Canvas ?: return false
        val sizePacked = (getSize.invoke(drawCtx) as? Long) ?: return false
        val width = Float.fromBits((sizePacked ushr 32).toInt())
        val height = Float.fromBits((sizePacked and 0xFFFFFFFFL).toInt())
        if (!width.isFinite() || !height.isFinite() || width <= 1f || height <= 1f) return false

        val state = currentState
        val caption = state.name?.trim()?.takeIf { it.isNotBlank() }
        iconDrawable.kind = state.icon
        val argb = composeColorToArgb(colorLong)
        iconDrawable.setTint(argb)
        iconDrawable.alpha = Color.alpha(argb)
        val iconOffsetY = if (caption != null) (-3.5f * density).roundToInt() else 0
        iconDrawable.setBounds(0, iconOffsetY, width.roundToInt(), height.roundToInt() + iconOffsetY)
        iconDrawable.draw(nativeCanvas)

        if (caption != null) {
            val maxCaptionWidth = 104f * density
            val clipped = TextUtils.ellipsize(caption, captionPaint, maxCaptionWidth, TextUtils.TruncateAt.END).toString()
            captionPaint.color = argb
            captionPaint.alpha = (Color.alpha(argb) * 0.92f).roundToInt().coerceIn(0, 255)
            val fm = captionPaint.fontMetrics
            val baseline = height + iconOffsetY + (1.5f * density) - fm.ascent
            nativeCanvas.drawText(clipped, width / 2f, baseline, captionPaint)
        }
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        installed = false
        main.removeCallbacksAndMessages(null)
        registrations.forEach { runCatching { it.close() } }
        registrations.clear()
        runCatching { audioObserver?.close() }
        audioObserver = null
        drawable = null
        refreshPlayersFn = null
    }

    companion object {
        internal fun composeColorToArgb(colorLong: Long): Int {
            // Compose sRGB Color stores 0xAARRGGBB in the upper 32 bits when colorSpace id == 0.
            if ((colorLong and 0x3FL) == 0L && colorLong != 0L) {
                return (colorLong ushr 32).toInt()
            }
            return Color.WHITE
        }
    }
}
