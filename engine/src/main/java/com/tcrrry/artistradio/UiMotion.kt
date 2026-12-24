package com.tcrrry.artistradio

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.HardwareRenderer
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Color palette faithfully aligned with Tcrrry-Lyrics-Plugin (`SettingsColors`),
 * adapting cleanly between Apple Music Dark & Light appearance.
 */
internal data class RadioColors(
    val dark: Boolean,
    val background: Int,
    val surface: Int,
    val raised: Int,
    val text: Int,
    val secondary: Int,
    val muted: Int,
    val outline: Int,
    val primary: Int,
    val selected: Int,
    val disabled: Int,
) {
    val filledAccent: Int = 0xFFD62447.toInt()
    val onPrimary: Int = 0xFFFFFFFF.toInt()
    val destructive: Int = if (dark) 0xFFFF5E78.toInt() else 0xFFD62447.toInt()
    val coolAccent: Int = if (dark) 0xFF8EA8D8.toInt() else 0xFF4B6B9E.toInt()

    companion object {
        val Light = RadioColors(
            dark = false,
            background = 0xFFF2F2F7.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            raised = 0xFFF5F5F8.toInt(),
            text = 0xFF1C1C1E.toInt(),
            secondary = 0xFF55555D.toInt(),
            muted = 0xFF696971.toInt(),
            outline = 0xFFD1D1D6.toInt(),
            primary = 0xFFC91D40.toInt(),
            selected = 0xFFFCE8EC.toInt(),
            disabled = 0xFFE4E4E9.toInt(),
        )

        val Dark = RadioColors(
            dark = true,
            background = 0xFF0B0B0C.toInt(),
            surface = 0xFF1C1C1E.toInt(),
            raised = 0xFF2C2C2E.toInt(),
            text = 0xFFF5F5F7.toInt(),
            secondary = 0xFFB7B7BF.toInt(),
            muted = 0xFF9999A2.toInt(),
            outline = 0xFF444448.toInt(),
            primary = 0xFFFF6B83.toInt(),
            selected = 0xFF3B2029.toInt(),
            disabled = 0xFF353538.toInt(),
        )

        fun resolve(dark: Boolean): RadioColors = if (dark) Dark else Light
    }
}

internal object RadioTheme {
    fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    fun colors(context: Context): RadioColors = RadioColors.resolve(isDark(context))

    fun unwrapActivity(context: Context): Activity? {
        var cur: Context? = context
        var guard = 0
        while (cur != null && guard++ < 12) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return null
    }

    fun dp(context: Context, value: Int): Int = (context.resources.displayMetrics.density * value + 0.5f).toInt()
    fun dpF(context: Context, value: Float): Float = context.resources.displayMetrics.density * value

    fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    fun blend(a: Int, b: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val inv = 1f - f
        return Color.argb(
            (Color.alpha(a) * inv + Color.alpha(b) * f + 0.5f).toInt(),
            (Color.red(a) * inv + Color.red(b) * f + 0.5f).toInt(),
            (Color.green(a) * inv + Color.green(b) * f + 0.5f).toInt(),
            (Color.blue(a) * inv + Color.blue(b) * f + 0.5f).toInt(),
        )
    }
}

/**
 * Clean variable-weight system typography matching Tcrrry-Lyrics-Plugin,
 * respecting the host device's system sans-serif family with tabular numerals (`tnum`).
 */
internal object RadioType {
    val regular: Typeface by lazy { Typeface.create(Typeface.SANS_SERIF, 400, false) }
    val medium: Typeface by lazy { Typeface.create(Typeface.SANS_SERIF, 500, false) }
    val semiBold: Typeface by lazy { Typeface.create(Typeface.SANS_SERIF, 600, false) }
    val bold: Typeface by lazy { Typeface.create(Typeface.SANS_SERIF, 700, false) }

    fun applyTitle(tv: TextView, sizeSp: Float, color: Int, strong: Boolean = false): TextView = tv.apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = if (strong) bold else semiBold
        letterSpacing = if (sizeSp >= 22f) -0.02f else -0.01f
        includeFontPadding = false
    }

    fun applyMedium(tv: TextView, sizeSp: Float, color: Int): TextView = tv.apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = medium
        includeFontPadding = false
    }

    fun applyBody(tv: TextView, sizeSp: Float, color: Int): TextView = tv.apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = regular
        setLineSpacing(0f, 1.18f)
        includeFontPadding = false
    }

    fun applyNumeric(tv: TextView, sizeSp: Float, color: Int, weight: Int = 600): TextView = tv.apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = when {
            weight >= 700 -> bold
            weight >= 600 -> semiBold
            weight >= 500 -> medium
            else -> regular
        }
        fontFeatureSettings = "tnum"
        includeFontPadding = false
    }
}

/**
 * Shared glass surface materials & press animations matching `SettingsGlassControls`.
 */
internal object RadioGlass {
    val easeOut = PathInterpolator(0.18f, 0.78f, 0.20f, 1.0f)
    val easeSheetOut = PathInterpolator(0.18f, 0.88f, 0.22f, 1.0f)
    val easeIn = PathInterpolator(0.40f, 0.0f, 0.20f, 1.0f)
    val springOvershoot = PathInterpolator(0.22f, 1.14f, 0.36f, 1.0f)

    fun layer(
        context: Context,
        topBottom: IntArray,
        radiusDp: Float,
        strokeColor: Int,
        strokeDp: Float = 1f,
    ): GradientDrawable = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, topBottom).apply {
        cornerRadius = RadioTheme.dpF(context, radiusDp)
        val strokePx = RadioTheme.dpF(context, strokeDp).roundToInt().coerceAtLeast(1)
        if (Color.alpha(strokeColor) > 0) setStroke(strokePx, strokeColor)
    }

    fun solid(
        context: Context,
        color: Int,
        radiusDp: Float,
        strokeColor: Int = Color.TRANSPARENT,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = RadioTheme.dpF(context, radiusDp)
        if (Color.alpha(strokeColor) > 0) setStroke(RadioTheme.dp(context, 1).coerceAtLeast(1), strokeColor)
    }

    fun card(context: Context, colors: RadioColors, radiusDp: Float = 18f, onFrost: Boolean = false): Drawable =
        if (colors.dark) {
            if (onFrost) layer(context, intArrayOf(0x1EFFFFFF, 0x0EFFFFFF), radiusDp, 0x30FFFFFF)
            else layer(context, intArrayOf(0xFF232329.toInt(), 0xFF1C1C21.toInt()), radiusDp, 0x26FFFFFF)
        } else {
            if (onFrost) layer(context, intArrayOf(0xD4FFFFFF.toInt(), 0xAEFFFFFF.toInt()), radiusDp, 0x1C000000)
            else layer(context, intArrayOf(0xFFFFFFFF.toInt(), 0xFFFBFBFD.toInt()), radiusDp, 0x16000000)
        }

    fun field(context: Context, colors: RadioColors, focused: Boolean = false, radiusDp: Float = 14f): Drawable {
        val stroke = when {
            focused -> RadioTheme.withAlpha(colors.primary, if (colors.dark) 0xB8 else 0x88)
            colors.dark -> 0x30FFFFFF
            else -> 0x1E000000
        }
        return if (colors.dark) {
            layer(context, intArrayOf(0xFF24242A.toInt(), 0xFF1E1E24.toInt()), radiusDp, stroke)
        } else {
            layer(context, intArrayOf(0xFFFFFFFF.toInt(), 0xFFF7F7FA.toInt()), radiusDp, stroke)
        }
    }

    fun button(
        context: Context,
        colors: RadioColors,
        filled: Boolean = false,
        accent: Boolean = false,
        destructive: Boolean = false,
        onFrost: Boolean = false,
        radiusDp: Float = 14f,
    ): Drawable {
        val base = when {
            filled && destructive -> layer(
                context,
                intArrayOf(0xFFEA3057.toInt(), 0xFFC51B3F.toInt()),
                radiusDp,
                if (colors.dark) 0x4CFFFFFF else 0x33FFFFFF,
            )
            filled -> if (colors.dark) {
                layer(context, intArrayOf(0xFFEA3057.toInt(), 0xFFC51B3F.toInt()), radiusDp, 0x4CFFFFFF)
            } else {
                layer(context, intArrayOf(0xFFE0294E.toInt(), 0xFFC01B3C.toInt()), radiusDp, 0x33FFFFFF)
            }
            destructive -> if (colors.dark) {
                layer(context, intArrayOf(0x46E8345C, 0x2AC01B40), radiusDp, 0x68FF7A94)
            } else {
                layer(context, intArrayOf(0xE6FCE8EC.toInt(), 0xCEF8D3DC.toInt()), radiusDp, 0x50C91D40)
            }
            accent -> if (colors.dark) {
                layer(context, intArrayOf(0x5EE8345C, 0x38C01B40), radiusDp, 0x78FF8BA1)
            } else {
                layer(context, intArrayOf(0xE0FCE8EC.toInt(), 0xC4F8D3DC.toInt()), radiusDp, 0x55C91D40)
            }
            colors.dark -> if (onFrost) {
                layer(context, intArrayOf(0x2AFFFFFF, 0x16FFFFFF), radiusDp, 0x3EFFFFFF)
            } else {
                layer(context, intArrayOf(0xFF28282F.toInt(), 0xFF212127.toInt()), radiusDp, 0x28FFFFFF)
            }
            else -> if (onFrost) {
                layer(context, intArrayOf(0xE0FFFFFF.toInt(), 0xB8FFFFFF.toInt()), radiusDp, 0x22000000)
            } else {
                layer(context, intArrayOf(0xFFFFFFFF.toInt(), 0xFFF4F4F8.toInt()), radiusDp, 0x1A000000)
            }
        }
        val rippleColor = when {
            filled -> 0x33FFFFFF
            colors.dark -> 0x28FFFFFF
            else -> 0x16000000
        }
        val mask = solid(context, Color.WHITE, radiusDp)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask)
    }

    fun badge(context: Context, colors: RadioColors, accent: Boolean = false, cool: Boolean = false): Drawable {
        val fill = when {
            accent -> RadioTheme.withAlpha(colors.primary, if (colors.dark) 0x2C else 0x1C)
            cool -> RadioTheme.withAlpha(colors.coolAccent, if (colors.dark) 0x2B else 0x18)
            colors.dark -> 0x1EFFFFFF
            else -> 0x10000000
        }
        val stroke = when {
            accent -> RadioTheme.withAlpha(colors.primary, if (colors.dark) 0x5C else 0x42)
            cool -> RadioTheme.withAlpha(colors.coolAccent, if (colors.dark) 0x52 else 0x38)
            colors.dark -> 0x26FFFFFF
            else -> 0x16000000
        }
        return solid(context, fill, 999f, stroke)
    }

    fun attachLyricsPressScale(view: View) {
        view.stateListAnimator = StateListAnimator().apply {
            fun animation(scale: Float, time: Long) = ObjectAnimator.ofPropertyValuesHolder(
                view,
                PropertyValuesHolder.ofFloat(View.SCALE_X, scale),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, scale),
            ).apply {
                duration = time
                interpolator = DecelerateInterpolator()
            }
            addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), animation(0.985f, 100L))
            addState(intArrayOf(), animation(1f, 160L))
        }
    }

    fun attachPressScale(view: View, pressedScale: Float = 0.975f) {
        view.stateListAnimator = StateListAnimator().apply {
            val down = ObjectAnimator.ofPropertyValuesHolder(
                view,
                PropertyValuesHolder.ofFloat(View.SCALE_X, pressedScale),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, pressedScale),
            ).apply {
                duration = 95L
                interpolator = DecelerateInterpolator()
            }
            val up = ObjectAnimator.ofPropertyValuesHolder(
                view,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
            ).apply {
                duration = 175L
                interpolator = springOvershoot
            }
            addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), down)
            addState(intArrayOf(), up)
        }
    }
}

/**
 * Pure readability-calibrated frost wash computation (matching `SettingsFrostedPalette`).
 * Exposed internally so JVM tests can verify dark & light WCAG contrast calibration.
 */
internal object RadioFrostedPalette {
    fun defaultWash(dark: Boolean): Int = Color.argb(
        if (dark) 136 else 168,
        if (dark) 24 else 250,
        if (dark) 24 else 250,
        if (dark) 28 else 252,
    )

    fun compositeRgb(bgR: Int, bgG: Int, bgB: Int, fgR: Int, fgG: Int, fgB: Int, alpha: Float): Triple<Int, Int, Int> {
        val inv = 1f - alpha
        return Triple(
            (bgR * inv + fgR * alpha + 0.5f).toInt().coerceIn(0, 255),
            (bgG * inv + fgG * alpha + 0.5f).toInt().coerceIn(0, 255),
            (bgB * inv + fgB * alpha + 0.5f).toInt().coerceIn(0, 255),
        )
    }

    private fun linearChannel(c: Int): Float {
        val s = c / 255f
        return if (s <= 0.03928f) s / 12.92f else Math.pow(((s + 0.055) / 1.055), 2.4).toFloat()
    }

    internal fun relativeLuminance(r: Int, g: Int, b: Int): Float =
        0.2126f * linearChannel(r) + 0.7152f * linearChannel(g) + 0.0722f * linearChannel(b)

    fun computeWashAlpha(samples: IntArray, dark: Boolean): Float {
        val textColor = if (dark) RadioColors.Dark.text else RadioColors.Light.text
        val fgLum = relativeLuminance(
            (textColor shr 16) and 0xFF,
            (textColor shr 8) and 0xFF,
            textColor and 0xFF,
        )
        val baseR = if (dark) 24 else 250
        val baseG = if (dark) 24 else 250
        val baseB = if (dark) 28 else 252
        val start = if (dark) 0.42f else 0.58f
        if (samples.isEmpty()) return start
        for (step in 0..18) {
            val alpha = (start + step * 0.02f).coerceAtMost(0.80f)
            val readable = samples.count { sample ->
                val (r, g, b) = compositeRgb(
                    (sample shr 16) and 0xFF,
                    (sample shr 8) and 0xFF,
                    sample and 0xFF,
                    baseR,
                    baseG,
                    baseB,
                    alpha,
                )
                val bgLum = relativeLuminance(r, g, b)
                (maxOf(bgLum, fgLum) + 0.05f) / (minOf(bgLum, fgLum) + 0.05f) >= 4.5f
            }
            if (readable >= samples.size * 0.9f || alpha >= 0.80f) return alpha
        }
        return 0.80f
    }

    fun wash(samples: IntArray, dark: Boolean): Int {
        val alpha = (computeWashAlpha(samples, dark) * 255f + 0.5f).toInt().coerceIn(0, 255)
        val r = if (dark) 24 else 250
        val g = if (dark) 24 else 250
        val b = if (dark) 28 else 252
        return (alpha shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/** Android 12+ offscreen GPU RenderEffect blur, matching `SettingsFrostedBitmap`. */
internal object RadioFrostedBitmap {
    fun blur(source: Bitmap, radius: Float): Bitmap {
        val reader = ImageReader.newInstance(
            source.width,
            source.height,
            PixelFormat.RGBA_8888,
            1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        val node = RenderNode("ArtistRadioFrost")
        val renderer = HardwareRenderer()
        try {
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(node)
            node.setPosition(0, 0, source.width, source.height)
            val r = radius.coerceAtLeast(0.5f)
            node.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.MIRROR))
            val canvas = node.beginRecording()
            canvas.drawBitmap(source, 0f, 0f, null)
            node.endRecording()
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            val image = reader.acquireNextImage() ?: error("No frost image produced")
            image.use {
                val buffer = image.hardwareBuffer ?: error("No hardware buffer")
                buffer.use {
                    val hw = Bitmap.wrapHardwareBuffer(buffer, null) ?: error("wrapHardwareBuffer failed")
                    try {
                        return hw.copy(Bitmap.Config.ARGB_8888, false) ?: error("Bitmap copy failed")
                    } finally {
                        hw.recycle()
                    }
                }
            }
        } finally {
            renderer.destroy()
            node.discardDisplayList()
            reader.close()
        }
    }
}

/** Captures and blurs the window behind a bubble dialog once so scrolling & animations stay 60/120fps. */
internal class RadioFrostedBackdrop(
    private val hostWindow: Window,
    private val dark: Boolean,
    private val consumer: View,
) : AutoCloseable {
    private val source = hostWindow.decorView
    private val width = source.width
    private val height = source.height
    private val scale = if (width > 0 && height > 0) minOf(1f, 384f / maxOf(width, height)) else 1f
    private val main = Handler(Looper.getMainLooper())
    private var input: Bitmap? = if (width > 0 && height > 0) {
        Bitmap.createBitmap((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    } else null
    private var snapshot: Bitmap? = null
    @Volatile private var closed = false
    private var copying = false
    private var worker: Thread? = null
    private val sourcePos = IntArray(2)
    private val targetPos = IntArray(2)
    var washColor: Int = RadioLiquidPalette.defaultWash(dark)
        private set
    val hasSnapshot: Boolean get() = snapshot != null

    fun capture(ready: (Boolean) -> Unit) {
        val target = input ?: return ready(false)
        if (closed || copying || worker != null || width <= 0 || height <= 0) return ready(false)
        copying = true
        try {
            PixelCopy.request(hostWindow, target, { result ->
                copying = false
                if (closed) {
                    recycleInput()
                    return@request
                }
                if (result != PixelCopy.SUCCESS) {
                    recycleInput()
                    ready(false)
                    return@request
                }
                input = null
                val density = consumer.resources.displayMetrics.density
                worker = Thread({
                    var out: Bitmap? = null
                    var wash = RadioLiquidPalette.defaultWash(dark)
                    try {
                        if (!closed) {
                            out = runCatching {
                                RadioFrostedBitmap.blur(target, 28f * density * scale)
                            }.getOrElse {
                                Bitmap.createScaledBitmap(
                                    target,
                                    (target.width * 48f / target.height.coerceAtLeast(1)).toInt().coerceAtLeast(1),
                                    48,
                                    true,
                                )
                            }
                            val bmp = out
                            val samples = IntArray(144) { idx ->
                                bmp.getPixel(
                                    ((idx % 12 + 0.5f) * bmp.width / 12).toInt().coerceIn(0, bmp.width - 1),
                                    ((idx / 12 + 0.5f) * bmp.height / 12).toInt().coerceIn(0, bmp.height - 1),
                                )
                            }
                            wash = RadioLiquidPalette.wash(samples, dark)
                        }
                    } finally {
                        target.recycle()
                        val finalBmp = out
                        val finalWash = wash
                        main.post {
                            worker = null
                            if (closed) {
                                finalBmp?.recycle()
                                return@post
                            }
                            snapshot = finalBmp
                            washColor = finalWash
                            consumer.invalidate()
                            ready(finalBmp != null)
                        }
                    }
                }, "ArtistFM-Frost").apply { isDaemon = true; start() }
            }, main)
        } catch (_: Throwable) {
            copying = false
            recycleInput()
            ready(false)
        }
    }

    fun drawNative(canvas: Canvas, view: View, paint: Paint, destination: RectF): Boolean {
        val bmp = snapshot ?: return false
        if (closed || bmp.isRecycled) return false
        source.getLocationOnScreen(sourcePos)
        RadioDialogMotion.layoutPositionOnScreen(view, targetPos)
        val x = (targetPos[0] - sourcePos[0]).toFloat()
        val y = (targetPos[1] - sourcePos[1]).toFloat()
        destination.set(-x, -y, width - x, height - y)
        paint.color = Color.WHITE
        canvas.drawBitmap(bmp, null, destination, paint)
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        snapshot?.takeIf { !it.isRecycled }?.recycle()
        snapshot = null
        worker?.interrupt()
        if (!copying) recycleInput()
    }

    private fun recycleInput() {
        input?.takeIf { !it.isRecycled }?.recycle()
        input = null
    }
}

/**
 * Frosted glass background view with readability-calibrated wash, top specular sheen,
 * and 1dp luminous border — matching `SettingsFrostedView` in Tcrrry-Lyrics-Plugin.
 */
internal class RadioFrostedView(context: Context, private val radiusDp: Float = 24f) : View(context) {
    var backdrop: RadioFrostedBackdrop? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val target = RectF()
    private val edge = RectF()
    private var sheenW = -1
    private var sheenH = -1
    private var sheenDark = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val colors = RadioTheme.colors(context)
        val dark = colors.dark
        val material = backdrop
        val drewSnapshot = material != null && material.drawNative(canvas, this, paint, target)
        if (!drewSnapshot) {
            canvas.drawColor(colors.surface)
        } else {
            paint.shader = null
            paint.color = material.washColor
            paint.style = Paint.Style.FILL
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }

        val w = width.toFloat()
        val h = height.toFloat()
        val radius = RadioTheme.dpF(context, radiusDp)
        if (w > 0f && h > 0f) {
            if (sheenW != width || sheenH != height || sheenDark != dark) {
                sheenW = width
                sheenH = height
                sheenDark = dark
                sheenPaint.shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    h * 0.36f,
                    if (dark) 0x1EFFFFFF else 0x38FFFFFF,
                    0x00FFFFFF,
                    Shader.TileMode.CLAMP,
                )
            }
            edge.set(0f, 0f, w, h)
            canvas.drawRoundRect(edge, radius, radius, sheenPaint)
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        paint.color = if (dark) 0x52FFFFFF else 0x90FFFFFF.toInt()
        val inset = paint.strokeWidth * 0.5f
        edge.set(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(edge, radius, radius, paint)
        paint.style = Paint.Style.FILL
    }
}

/**
 * Frozen-layer container morph exit animation matching `SettingsContainerMorph`.
 * Shrinks and softens the closing bubble dialog smoothly back into its anchor view.
 */
internal class RadioContainerMorph private constructor(
    private val content: Bitmap,
    private val softened: Bitmap,
    private val plate: Bitmap,
    private val start: RectF,
    private val end: RectF,
    private val radius: Float,
    private val opacity: Float,
) : Drawable(), AutoCloseable {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path()
    private val imageBounds = RectF()
    private val containerBounds = RectF(start)
    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            containerBounds.set(
                lerp(start.left, end.left, field),
                lerp(start.top, end.top, field),
                lerp(start.right, end.right, field),
                lerp(start.bottom, end.bottom, field),
            )
            invalidateSelf()
        }
    private var closed = false

    override fun draw(canvas: Canvas) {
        if (closed) return
        val bounds = containerBounds
        val corner = lerp(radius, minOf(radius * 0.5f, end.width() * 0.5f, end.height() * 0.5f), progress)
        clip.reset()
        clip.addRoundRect(bounds, corner, corner, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clip)
        val scale = maxOf(bounds.width() / content.width, bounds.height() / content.height)
        imageBounds.set(
            bounds.centerX() - content.width * scale * 0.5f,
            bounds.centerY() - content.height * scale * 0.5f,
            bounds.centerX() + content.width * scale * 0.5f,
            bounds.centerY() + content.height * scale * 0.5f,
        )
        val containerOpacity = opacity * (1f - smooth((progress - 0.62f) / 0.38f))
        val contentOpacity = 1f - smooth(progress / 0.72f)
        fun layer(bmp: Bitmap, a: Float) {
            paint.alpha = (255f * a).toInt().coerceIn(0, 255)
            if (paint.alpha > 0 && !bmp.isRecycled) canvas.drawBitmap(bmp, null, imageBounds, paint)
        }
        layer(plate, containerOpacity)
        val softness = smooth(progress / 0.5f)
        layer(content, containerOpacity * contentOpacity * (1f - softness))
        layer(softened, containerOpacity * contentOpacity * softness)
        canvas.restoreToCount(save)
    }

    override fun close() {
        if (closed) return
        closed = true
        if (!content.isRecycled) content.recycle()
        if (!softened.isRecycled) softened.recycle()
        if (!plate.isRecycled) plate.recycle()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private fun lerp(a: Float, b: Float, p: Float): Float = a + (b - a) * p
        private fun smooth(p: Float): Float = p.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

        fun capture(panel: View, parent: View, target: Rect, background: View?): RadioContainerMorph {
            check(panel.width > 0 && panel.height > 0)
            val owned = mutableListOf<Bitmap>()
            try {
                val factor = minOf(1f, 768f / maxOf(panel.width, panel.height))
                fun snap(draw: (Canvas) -> Unit): Bitmap {
                    val bmp = Bitmap.createBitmap(
                        (panel.width * factor).toInt().coerceAtLeast(1),
                        (panel.height * factor).toInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888,
                    )
                    owned += bmp
                    val canvas = Canvas(bmp)
                    canvas.scale(bmp.width.toFloat() / panel.width, bmp.height.toFloat() / panel.height)
                    draw(canvas)
                    return bmp
                }
                val content = snap(panel::draw)
                val plate = snap { canvas ->
                    if (background != null) background.draw(canvas) else panel.background?.draw(canvas)
                }
                val softScale = minOf(1f, 64f / maxOf(content.width, content.height))
                val softened = Bitmap.createScaledBitmap(
                    content,
                    (content.width * softScale).toInt().coerceAtLeast(1),
                    (content.height * softScale).toInt().coerceAtLeast(1),
                    true,
                )
                if (softened !== content) owned += softened
                val origin = IntArray(2)
                val parentOrigin = IntArray(2)
                panel.getLocationOnScreen(origin)
                parent.getLocationOnScreen(parentOrigin)
                val start = RectF(
                    (origin[0] - parentOrigin[0]).toFloat(),
                    (origin[1] - parentOrigin[1]).toFloat(),
                    origin[0] - parentOrigin[0] + panel.width * panel.scaleX,
                    origin[1] - parentOrigin[1] + panel.height * panel.scaleY,
                )
                val end = RectF(target).apply { offset(-parentOrigin[0].toFloat(), -parentOrigin[1].toFloat()) }
                return RadioContainerMorph(
                    content,
                    softened,
                    plate,
                    start,
                    end,
                    24f * panel.resources.displayMetrics.density * panel.scaleX,
                    panel.alpha,
                ).apply { setBounds(0, 0, parent.width, parent.height) }
            } catch (t: Throwable) {
                owned.forEach { if (!it.isRecycled) it.recycle() }
                throw t
            }
        }
    }
}

/**
 * Click-origin reveal & container-morph conceal engine matching `SettingsDialogMotion`.
 */
internal object RadioDialogMotion {
    private var clickOrigin: Rect? = null
    private var closeTarget: ReturnTarget? = null

    internal class ReturnTarget private constructor(
        private val ref: WeakReference<View>?,
        private val saved: Rect?,
    ) {
        constructor(view: View) : this(WeakReference(view), bounds(view))
        constructor(rect: Rect) : this(null, Rect(rect).takeUnless { it.isEmpty })

        fun bounds(): Rect? {
            val current = ref?.get()
            return if (current != null && current.isAttachedToWindow) {
                if (!current.isShown) return null
                val loc = IntArray(2)
                current.getLocationOnScreen(loc)
                Rect().takeIf { current.getLocalVisibleRect(it) && !it.isEmpty }?.apply {
                    offset(loc[0], loc[1])
                }
            } else saved?.let(::Rect)
        }

        companion object {
            private fun bounds(view: View): Rect? {
                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height).takeUnless { it.isEmpty }
            }
        }
    }

    fun from(view: View?, action: () -> Unit) {
        if (view == null) {
            action()
            return
        }
        val prevOrigin = clickOrigin
        val prevTarget = closeTarget
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        clickOrigin = Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height).takeUnless { it.isEmpty }
        closeTarget = ReturnTarget(view)
        try {
            action()
        } finally {
            clickOrigin = prevOrigin
            closeTarget = prevTarget
        }
    }

    fun withOrigin(origin: Rect?, action: () -> Unit) {
        val prevOrigin = clickOrigin
        val prevTarget = closeTarget
        val valid = origin?.takeUnless { it.isEmpty }
        clickOrigin = valid?.let(::Rect)
        closeTarget = valid?.let { ReturnTarget(it) }
        try {
            action()
        } finally {
            clickOrigin = prevOrigin
            closeTarget = prevTarget
        }
    }

    fun origin(): Rect? = clickOrigin?.let(::Rect)
    fun returnTarget(): ReturnTarget? = closeTarget

    fun layoutPositionOnScreen(view: View, result: IntArray) {
        var node = view
        var x = 0
        var y = 0
        while (true) {
            val parent = node.parent as? View ?: break
            x += node.left - parent.scrollX
            y += node.top - parent.scrollY
            node = parent
        }
        node.getLocationOnScreen(result)
        result[0] += x
        result[1] += y
    }

    private fun anchor(panel: View, origin: Rect?) {
        val loc = IntArray(2)
        layoutPositionOnScreen(panel, loc)
        panel.pivotX = origin?.let { it.exactCenterX() - loc[0] } ?: (panel.width * 0.5f)
        panel.pivotY = origin?.let { it.exactCenterY() - loc[1] } ?: (panel.height * 0.5f)
    }

    fun reveal(
        panel: View,
        scrim: View,
        origin: Rect?,
        background: View? = null,
        prepare: ((() -> Unit) -> Unit),
    ): () -> Unit {
        var started = false
        var stopped = false
        fun animate() {
            if (started || stopped || !panel.isAttachedToWindow) return
            started = true
            if (!ValueAnimator.areAnimatorsEnabled()) {
                panel.alpha = 1f
                scrim.alpha = 1f
                return
            }
            val startScale = if (origin == null) 0.92f else 0.08f
            anchor(panel, origin)
            background?.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            background?.buildLayer()
            panel.scaleX = startScale
            panel.scaleY = startScale
            if (origin != null) panel.alpha = 1f
            panel.translationX = 0f
            panel.translationY = 0f
            panel.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationX(0f)
                .translationY(0f)
                .setDuration(if (origin == null) 240L else 340L)
                .setInterpolator(RadioGlass.easeOut)
                .start()
            scrim.animate().alpha(1f).setDuration(240L).start()
        }

        val timeout = Runnable { animate() }
        panel.alpha = 0f
        scrim.alpha = 0f
        val preDraw = object : ViewTreeObserver.OnPreDrawListener {
            private var previous: Rect? = null
            private var rootWidth = 0
            private var rootHeight = 0
            override fun onPreDraw(): Boolean {
                if (stopped) return true
                val loc = IntArray(2)
                layoutPositionOnScreen(panel, loc)
                val bounds = Rect(loc[0], loc[1], loc[0] + panel.width, loc[1] + panel.height)
                val root = panel.rootView
                val stable = panel.width > 0 && panel.height > 0 && bounds == previous &&
                    root.width == rootWidth && root.height == rootHeight
                previous = bounds
                rootWidth = root.width
                rootHeight = root.height
                if (!stable) {
                    panel.postInvalidateOnAnimation()
                    return true
                }
                panel.viewTreeObserver.removeOnPreDrawListener(this)
                prepare {
                    if (!stopped) {
                        panel.postOnAnimation {
                            panel.postOnAnimation {
                                panel.removeCallbacks(timeout)
                                animate()
                            }
                        }
                    }
                }
                panel.postDelayed(timeout, 180L)
                return true
            }
        }
        panel.viewTreeObserver.addOnPreDrawListener(preDraw)
        fun stop() {
            stopped = true
            if (panel.viewTreeObserver.isAlive) panel.viewTreeObserver.removeOnPreDrawListener(preDraw)
            panel.removeCallbacks(timeout)
            panel.animate().withEndAction(null).cancel()
            scrim.animate().cancel()
        }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                stop()
                background?.setLayerType(View.LAYER_TYPE_NONE, null)
            }
        })
        return ::stop
    }

    fun conceal(panel: View, scrim: View, origin: Rect?, background: View? = null, complete: () -> Unit) {
        if (!panel.isAttachedToWindow || panel.alpha <= 0f || !ValueAnimator.areAnimatorsEnabled()) {
            complete()
            return
        }
        val parent = panel.parent as? View
        val morph = if (parent != null && origin != null && !origin.isEmpty) {
            runCatching { RadioContainerMorph.capture(panel, parent, origin, background) }.getOrNull()
        } else null
        if (morph != null && parent != null) {
            parent.overlay.add(morph)
            panel.alpha = 0f
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340L
                interpolator = PathInterpolator(0.20f, 0f, 0f, 1f)
                addUpdateListener { morph.progress = it.animatedValue as Float }
            }
            var finished = false
            lateinit var detach: View.OnAttachStateChangeListener
            fun finish() {
                if (finished) return
                finished = true
                panel.removeOnAttachStateChangeListener(detach)
                parent.overlay.remove(morph)
                morph.close()
                complete()
            }
            detach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    animator.cancel()
                    finish()
                }
            }
            panel.addOnAttachStateChangeListener(detach)
            animator.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
            })
            animator.start()
            scrim.animate().alpha(0f).setDuration(300L).start()
            return
        }
        panel.animate()
            .alpha(0f)
            .scaleX(panel.scaleX * 0.96f)
            .scaleY(panel.scaleY * 0.96f)
            .setDuration(220L)
            .setInterpolator(RadioGlass.easeIn)
            .withEndAction {
                panel.alpha = 0f
                complete()
            }
            .start()
        scrim.animate().alpha(0f).setDuration(180L).start()
    }
}

/**
 * Full-featured frosted bubble dialog & secondary menu builders matching `TcrrryLyricsSettingsUi`.
 * Zero raw `AlertDialog.Builder` anywhere!
 */
internal object RadioDialogs {
    internal data class ActionItem(
        val icon: String,
        val title: String,
        val subtitle: String = "",
        val emphasized: Boolean = false,
        val destructive: Boolean = false,
        val onClick: () -> Unit,
    )

    internal data class ChoiceItem(
        val title: String,
        val subtitle: String = "",
        val badge: String = "",
    )

    fun createBubbleDialog(
        context: Context,
        body: LinearLayout,
        backdropWindow: Window? = null,
        compact: Boolean = false,
        mainPage: Boolean = false,
        outsideCancelable: Boolean = true,
        track: ((Dialog) -> Unit)? = null,
    ): Dialog {
        val origin = RadioDialogMotion.origin()
        val returnTarget = RadioDialogMotion.returnTarget()
        val colors = RadioTheme.colors(context)
        val density = context.resources.displayMetrics.density
        val heightFraction = if (compact) 0.72f else 0.86f

        val scroll = object : ScrollView(context) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                val cap = (resources.displayMetrics.heightPixels * heightFraction).toInt()
                val avail = if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) cap
                else minOf(cap, MeasureSpec.getSize(hSpec))
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(RadioTheme.dp(context, 18))
            addView(body)
        }

        val frostWindow = backdropWindow ?: RadioTheme.unwrapActivity(context)?.window
        val plate = RadioFrostedView(context, 24f)
        val backdrop = frostWindow?.let { w ->
            runCatching {
                if (w.decorView.width > 0 && w.decorView.height > 0) RadioFrostedBackdrop(w, colors.dark, plate)
                else null
            }.getOrNull()
        }
        plate.backdrop = backdrop

        val frame = object : FrameLayout(context) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                val w = MeasureSpec.getSize(wSpec)
                val maxH = minOf(
                    (resources.displayMetrics.heightPixels * heightFraction).toInt(),
                    if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(hSpec),
                )
                scroll.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST),
                )
                val h = scroll.measuredHeight
                setMeasuredDimension(w, h)
                plate.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                plate.layout(0, 0, r - l, b - t)
                scroll.layout(0, 0, r - l, b - t)
            }
        }.apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = 24f * density
            }
            clipToOutline = true
            isClickable = true
            alpha = 0f
            elevation = 16f * density
            addView(plate, FrameLayout.LayoutParams(-1, -1))
            addView(scroll, FrameLayout.LayoutParams(-1, -2))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    backdrop?.close()
                }
            })
        }

        val scrim = View(context).apply {
            setBackgroundColor(0x33000000)
            alpha = 0f
        }
        val overlay = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            addView(scrim, FrameLayout.LayoutParams(-1, -1))
            val standardWidth = minOf(resources.displayMetrics.widthPixels - RadioTheme.dp(context, 48), RadioTheme.dp(context, 520))
            val width = if (mainPage) {
                standardWidth
            } else {
                minOf(
                    (standardWidth - RadioTheme.dp(context, 24)).coerceAtLeast(1),
                    maxOf(RadioTheme.dp(context, 280), minOf(RadioTheme.dp(context, 360), (standardWidth * 0.86f).toInt())),
                )
            }
            addView(frame, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }

        var stopReveal: (() -> Unit)? = null
        val themeRes = if (colors.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
        val dialog = object : Dialog(context, themeRes) {
            private var closing = false
            private var completing = false

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                @Suppress("DEPRECATION")
                window?.apply {
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setWindowAnimations(0)
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setGravity(Gravity.FILL)
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    decorView.setPadding(0, 0, 0, 0)
                    RadioTheme.unwrapActivity(context)?.window?.decorView?.systemUiVisibility?.let {
                        decorView.systemUiVisibility = it
                    }
                    statusBarColor = Color.TRANSPARENT
                    navigationBarColor = Color.TRANSPARENT
                    if (Build.VERSION.SDK_INT >= 29) {
                        isStatusBarContrastEnforced = false
                        isNavigationBarContrastEnforced = false
                    }
                }
                setContentView(overlay)
                window?.clearFlags(
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                )
            }

            override fun dismiss() {
                val act = RadioTheme.unwrapActivity(context)
                if (completing || !isShowing || act?.isFinishing == true || act?.isDestroyed == true) {
                    backdrop?.close()
                    super.dismiss()
                    return
                }
                if (!closing) {
                    closing = true
                    stopReveal?.invoke()
                    overlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    RadioDialogMotion.conceal(frame, scrim, returnTarget?.bounds(), background = plate) {
                        completing = true
                        backdrop?.close()
                        if (isShowing) super.dismiss()
                    }
                }
            }
        }

        dialog.setCancelable(outsideCancelable)
        dialog.setOnShowListener {
            if (outsideCancelable) scrim.setOnClickListener { dialog.dismiss() }
            stopReveal = RadioDialogMotion.reveal(frame, scrim, origin, background = plate) { ready ->
                if (backdrop == null) ready() else backdrop.capture { ready() }
            }
        }
        track?.invoke(dialog)
        return dialog
    }

    fun bubbleBody(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val p = RadioTheme.dp(context, 18)
        setPadding(p, RadioTheme.dp(context, 18), p, RadioTheme.dp(context, 18))
    }

    fun bubbleButton(
        context: Context,
        text: String,
        filled: Boolean = false,
        accent: Boolean = false,
        destructive: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val colors = RadioTheme.colors(context)
        return TextView(context).apply {
            this.text = text
            RadioType.applyMedium(
                this,
                14.5f,
                when {
                    filled -> colors.onPrimary
                    destructive -> colors.destructive
                    accent -> colors.primary
                    else -> colors.text
                },
            )
            gravity = Gravity.CENTER
            minimumHeight = RadioTheme.dp(context, 48)
            setPadding(RadioTheme.dp(context, 12), RadioTheme.dp(context, 8), RadioTheme.dp(context, 12), RadioTheme.dp(context, 8))
            background = RadioGlass.button(context, colors, filled = filled, accent = accent, destructive = destructive, onFrost = true, radiusDp = 14f)
            RadioGlass.attachLyricsPressScale(this)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
    }

    fun pairedActions(context: Context, first: View, second: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        addView(first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = RadioTheme.dp(context, 5)
        })
        addView(second, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = RadioTheme.dp(context, 5)
        })
    }

    fun showActionBubble(
        context: Context,
        title: String,
        subtitle: String = "",
        items: List<ActionItem>,
        backdropWindow: Window? = null,
        track: ((Dialog) -> Unit)? = null,
    ): Dialog {
        val colors = RadioTheme.colors(context)
        val body = bubbleBody(context)
        body.addView(TextView(context).apply {
            text = title
            RadioType.applyTitle(this, 19f, colors.text)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (subtitle.isNotBlank()) {
            body.addView(
                TextView(context).apply {
                    text = subtitle
                    RadioType.applyBody(this, 12.5f, colors.secondary)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 4) },
            )
        }
        lateinit var dialog: Dialog
        items.forEachIndexed { idx, item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = RadioTheme.dp(context, 50)
                setPadding(RadioTheme.dp(context, 14), RadioTheme.dp(context, 10), RadioTheme.dp(context, 14), RadioTheme.dp(context, 10))
                background = RadioGlass.button(
                    context,
                    colors,
                    filled = item.emphasized,
                    destructive = item.destructive,
                    onFrost = true,
                    radiusDp = 14f,
                )
                RadioGlass.attachPressScale(this)
                isClickable = true
                isFocusable = true

                if (item.icon.isNotEmpty()) {
                    addView(
                        TextView(context).apply {
                            text = item.icon
                            RadioType.applyMedium(
                                this,
                                15f,
                                when {
                                    item.emphasized -> colors.onPrimary
                                    item.destructive -> colors.destructive
                                    else -> colors.primary
                                },
                            )
                            gravity = Gravity.CENTER
                        },
                        LinearLayout.LayoutParams(RadioTheme.dp(context, 26), RadioTheme.dp(context, 26)).apply {
                            marginEnd = RadioTheme.dp(context, 10)
                        },
                    )
                }

                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply {
                    text = item.title
                    RadioType.applyMedium(
                        this,
                        15f,
                        when {
                            item.emphasized -> colors.onPrimary
                            item.destructive -> colors.destructive
                            else -> colors.text
                        },
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (item.subtitle.isNotBlank()) {
                    col.addView(
                        TextView(context).apply {
                            text = item.subtitle
                            RadioType.applyBody(
                                this,
                                12f,
                                if (item.emphasized) RadioTheme.withAlpha(colors.onPrimary, 0xCC) else colors.secondary,
                            )
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 2) },
                    )
                }
                addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    dialog.dismiss()
                    RadioDialogMotion.from(v) { item.onClick() }
                }
            }
            body.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = RadioTheme.dp(context, if (idx == 0) 14 else 8)
                },
            )
        }
        dialog = createBubbleDialog(context, body, backdropWindow = backdropWindow, compact = true, track = track)
        body.addView(
            bubbleButton(context, "取消") { dialog.dismiss() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 12) },
        )
        dialog.show()
        return dialog
    }

    fun showChoiceBubble(
        context: Context,
        title: String,
        subtitle: String = "",
        choices: List<ChoiceItem>,
        selectedIndex: Int = -1,
        extraAction: Pair<String, () -> Unit>? = null,
        backdropWindow: Window? = null,
        track: ((Dialog) -> Unit)? = null,
        onSelect: (Int) -> Unit,
    ): Dialog {
        val colors = RadioTheme.colors(context)
        val body = bubbleBody(context)
        body.addView(TextView(context).apply {
            text = title
            RadioType.applyTitle(this, 19f, colors.text)
        })
        if (subtitle.isNotBlank()) {
            body.addView(
                TextView(context).apply {
                    text = subtitle
                    RadioType.applyBody(this, 12.5f, colors.secondary)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 4) },
            )
        }
        lateinit var dialog: Dialog
        choices.forEachIndexed { idx, choice ->
            val selected = idx == selectedIndex
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = RadioTheme.dp(context, 48)
                setPadding(RadioTheme.dp(context, 14), RadioTheme.dp(context, 10), RadioTheme.dp(context, 14), RadioTheme.dp(context, 10))
                background = RadioGlass.button(context, colors, accent = selected, onFrost = true, radiusDp = 14f)
                RadioGlass.attachPressScale(this)
                isClickable = true
                isFocusable = true

                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply {
                    text = choice.title
                    RadioType.applyMedium(this, 14.5f, if (selected) colors.primary else colors.text)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (choice.subtitle.isNotBlank()) {
                    col.addView(
                        TextView(context).apply {
                            text = choice.subtitle
                            RadioType.applyBody(this, 12f, if (selected) RadioTheme.withAlpha(colors.primary, 0xCC) else colors.secondary)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 2) },
                    )
                }
                addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                if (choice.badge.isNotBlank()) {
                    addView(
                        TextView(context).apply {
                            text = choice.badge
                            RadioType.applyNumeric(this, 11.5f, colors.secondary, 500)
                        },
                        LinearLayout.LayoutParams(-2, -2).apply { marginEnd = RadioTheme.dp(context, 8) },
                    )
                }
                if (selected) {
                    addView(TextView(context).apply {
                        text = "✓"
                        RadioType.applyTitle(this, 16f, colors.primary, strong = true)
                    })
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dialog.dismiss()
                    onSelect(idx)
                }
            }
            body.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = RadioTheme.dp(context, if (idx == 0) 14 else 8)
                },
            )
        }
        dialog = createBubbleDialog(context, body, backdropWindow = backdropWindow, compact = true, track = track)
        if (extraAction != null) {
            body.addView(
                bubbleButton(context, extraAction.first, accent = true) {
                    dialog.dismiss()
                    extraAction.second()
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 10) },
            )
        }
        dialog.show()
        return dialog
    }

    fun showConfirmBubble(
        context: Context,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean = false,
        backdropWindow: Window? = null,
        track: ((Dialog) -> Unit)? = null,
        onConfirm: () -> Unit,
    ): Dialog {
        val colors = RadioTheme.colors(context)
        val body = bubbleBody(context)
        body.addView(TextView(context).apply {
            text = title
            RadioType.applyTitle(this, 19f, colors.text)
        })
        if (message.isNotBlank()) {
            body.addView(
                TextView(context).apply {
                    text = message
                    RadioType.applyBody(this, 14f, colors.secondary)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 10) },
            )
        }
        val dialog = createBubbleDialog(context, body, backdropWindow = backdropWindow, compact = true, track = track)
        val cancelBtn = bubbleButton(context, "取消") { dialog.dismiss() }
        val okBtn = bubbleButton(context, confirmLabel, filled = true, destructive = destructive) {
            dialog.dismiss()
            onConfirm()
        }
        body.addView(
            pairedActions(context, cancelBtn, okBtn),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 18) },
        )
        dialog.show()
        return dialog
    }

    /**
     * Presents the main Artist Radio sheet with Apple Music / AM++ Now Playing pull-up &
     * interactive top-handle drag/collapse mechanics, proper edge-to-edge navigation-bar inset
     * handling, synchronized liquid-glass backdrop tracking, and zero background flash.
     */
    fun presentRadioSheet(
        context: Context,
        app: ArtistRadio,
        editGroup: Group? = null,
        onDismissed: () -> Unit = {},
    ): Dialog {
        val colors = RadioTheme.colors(context)
        val dm = context.resources.displayMetrics
        val dp = dm.density
        val sheetW = dm.widthPixels.coerceAtMost((560 * dp).roundToInt())
        val sheetH = (dm.heightPixels * 0.91f).roundToInt()

        lateinit var dialog: Dialog
        lateinit var panel: Panel

        val scrim = View(context).apply {
            setBackgroundColor(if (colors.dark) 0x7A000000 else 0x5C000000)
            alpha = 0f
        }
        val sheetTopRadiusPx = 26f * dp
        val sheetContainer = RadioDraggableSheetLayout(context).apply {
            clipChildren = true
            clipToPadding = false
            isClickable = true
            elevation = 20f * dp
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(
                        0,
                        0,
                        view.width,
                        view.height + sheetTopRadiusPx.roundToInt() + 1,
                        sheetTopRadiusPx,
                    )
                }
            }
            clipToOutline = true
        }
        val overlay = FrameLayout(context).apply {
            addView(scrim, FrameLayout.LayoutParams(-1, -1))
            addView(sheetContainer, FrameLayout.LayoutParams(sheetW, sheetH, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }

        val themeRes = if (colors.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
        var closing = false
        var completing = false
        var dismissNow: () -> Unit = {}

        fun requestAnimatedDismiss(velocityY: Float = 0f) {
            val act = RadioTheme.unwrapActivity(context)
            if (completing || !dialog.isShowing || !ValueAnimator.areAnimatorsEnabled() || act?.isFinishing == true || act?.isDestroyed == true) {
                dismissNow()
                return
            }
            if (closing) return
            closing = true
            overlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            sheetContainer.animateClose(velocityY = velocityY, targetHeightFallback = sheetH) {
                completing = true
                sheetContainer.alpha = 0f
                scrim.alpha = 0f
                if (dialog.isShowing) dismissNow()
            }
        }

        dialog = object : Dialog(context, themeRes) {
            init {
                dismissNow = { super.dismiss() }
            }

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                @Suppress("DEPRECATION")
                window?.apply {
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setWindowAnimations(0)
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setGravity(Gravity.FILL)
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    decorView.setPadding(0, 0, 0, 0)
                    statusBarColor = Color.TRANSPARENT
                    navigationBarColor = Color.TRANSPARENT
                    if (Build.VERSION.SDK_INT >= 29) {
                        isStatusBarContrastEnforced = false
                        isNavigationBarContrastEnforced = false
                    }
                }
                setContentView(overlay)
                window?.clearFlags(
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                )
            }

            override fun dismiss() {
                requestAnimatedDismiss(0f)
            }
        }

        panel = Panel(
            c = context,
            app = app,
            dismiss = { requestAnimatedDismiss(0f) },
            windowProvider = { dialog.window },
        )
        if (editGroup != null) panel.open(editGroup)
        panel.mountGlass(sheetContainer)
        sheetContainer.addView(panel.root, FrameLayout.LayoutParams(-1, -1))

        sheetContainer.isClosing = { closing || completing }
        sheetContainer.onDismissRequested = { velocityY -> requestAnimatedDismiss(velocityY) }
        sheetContainer.onMotionStateChanged = { busy -> panel.setMotionBusy(busy) }
        sheetContainer.onTranslationChanged = { ty ->
            val h = sheetContainer.height.takeIf { it > 0 }?.toFloat() ?: sheetH.toFloat()
            val progress = RadioSheetPullPolicy.sheetProgress(ty, h)
            scrim.alpha = progress
            panel.setGlassTranslationY(ty)
        }

        overlay.setOnApplyWindowInsetsListener { _, insets ->
            val navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
            panel.setBottomInset(maxOf(navBottom, imeBottom))
            insets
        }

        scrim.setOnClickListener { requestAnimatedDismiss(0f) }
        dialog.setOnKeyListener { _, key, event ->
            key == KeyEvent.KEYCODE_BACK && (event.action == KeyEvent.ACTION_DOWN || panel.back())
        }
        dialog.setOnDismissListener {
            panel.close()
            onDismissed()
        }
        sheetContainer.setImmediateOffset(sheetH.toFloat())
        dialog.setOnShowListener {
            if (closing || completing || !dialog.isShowing) return@setOnShowListener
            if (ValueAnimator.areAnimatorsEnabled()) {
                panel.setMotionBusy(true)
                panel.prepareGlass(timeoutMs = 150L) {
                    if (dialog.isShowing && !closing && !completing) {
                        sheetContainer.post {
                            if (dialog.isShowing && !closing && !completing) {
                                sheetContainer.animateOpen(sheetH)
                                sheetContainer.alpha = 1f
                            }
                        }
                    }
                }
            } else {
                sheetContainer.alpha = 1f
                sheetContainer.setImmediateOffset(0f)
            }
        }
        dialog.show()
        return dialog
    }
}

/**
 * Pure pull-up / drag-to-collapse physics & threshold policy ported from Apple Music 7.1.0 (1635)
 * `PlayerBottomSheetBehavior` and AM++ `PlayerPageChromeIntegration`.
 * Kept free of Android UI dependencies so JVM unit tests verify gesture thresholds deterministically.
 */
internal object RadioSheetPullPolicy {
    const val HANDLE_ZONE_DP = 36f
    const val HEADER_ZONE_DP = 88f
    const val NESTED_PULL_LATCH_FRAMES = 3
    const val OPEN_DURATION_MS = 340L
    const val MAX_OVERPULL_DP = 18f

    fun applyDragOffset(rawDy: Float, sheetHeight: Float, density: Float): Float {
        val maxDown = sheetHeight.coerceAtLeast(1f)
        if (rawDy >= 0f) return rawDy.coerceAtMost(maxDown)
        val cap = (MAX_OVERPULL_DP * density.coerceAtLeast(1f)).coerceAtLeast(1f)
        val pull = -rawDy
        return -(cap * (1f - exp((-pull / (cap * 2.6f)).toDouble()).toFloat()))
    }

    fun shouldDismiss(
        dragOffsetY: Float,
        velocityY: Float,
        sheetHeight: Float,
        density: Float,
    ): Boolean {
        if (dragOffsetY <= 0f) return false
        val d = density.coerceAtLeast(1f)
        val h = sheetHeight.coerceAtLeast(1f)
        if (velocityY >= 900f * d) return true
        if (velocityY >= 520f * d && dragOffsetY >= h * 0.12f) return true
        if (velocityY <= -700f * d) return false
        return dragOffsetY >= minOf(h * 0.28f, 180f * d)
    }

    fun settleDurationMs(
        remainingPx: Float,
        velocityPxPerSec: Float,
        dismissing: Boolean,
    ): Long {
        val dist = abs(remainingPx).coerceAtLeast(1f)
        val speed = abs(velocityPxPerSec)
        if (dismissing) {
            val projected = if (speed > 200f) ((dist / speed) * 1000f).roundToInt().toLong() else 250L
            return projected.coerceIn(145L, 290L)
        }
        val projected = if (speed > 200f) ((dist / speed) * 1000f).roundToInt().toLong() else 240L
        return projected.coerceIn(210L, 300L)
    }

    fun sheetProgress(offsetY: Float, sheetHeight: Float): Float {
        val h = sheetHeight.coerceAtLeast(1f)
        return (1f - offsetY.coerceAtLeast(0f) / h).coerceIn(0f, 1f)
    }
}

/**
 * Interactive bottom-sheet container porting Apple Music 7.1.0 (1635) `PlayerBottomSheetBehavior`
 * semantics: full-sheet pull-up open, 1:1 top-handle & header drag, 3-frame overscroll handoff
 * when a scrollable child reaches top, upward rubber-band resistance, horizontal control protection,
 * and velocity-matched slide-down collapse synchronized with the frosted backdrop & scrim.
 */
internal class RadioDraggableSheetLayout(context: Context) : FrameLayout(context) {
    // Dialog.OnShowListener is posted asynchronously and can run after the first draw.
    // Measure normally, but never expose the fully expanded sheet on that first frame.
    init { alpha = 0f }
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val handleZonePx = RadioSheetPullPolicy.HANDLE_ZONE_DP * density
    private val headerZonePx = RadioSheetPullPolicy.HEADER_ZONE_DP * density
    private val openInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val closeInterpolator = PathInterpolator(0.32f, 0.72f, 0f, 1f)
    private val locTmp = IntArray(2)

    var onTranslationChanged: (Float) -> Unit = {}
    var onDismissRequested: (Float) -> Unit = {}
    var onMotionStateChanged: (Boolean) -> Unit = {}
    var isClosing: () -> Boolean = { false }

    private var settleAnimator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragOriginRawY = 0f
    private var dragStartTranslation = 0f
    private var inHandleZone = false
    private var inHeaderZone = false
    private var touchOnHorizontalControl = false
    private var dragging = false
    private var nestedPullFrames = 0

    fun setImmediateOffset(offsetY: Float) {
        settleAnimator?.cancel()
        settleAnimator = null
        applyTranslation(offsetY)
    }

    fun animateOpen(targetHeightFallback: Int) {
        settleAnimator?.cancel()
        settleAnimator = null
        if (!ValueAnimator.areAnimatorsEnabled()) {
            applyTranslation(0f)
            onMotionStateChanged(false)
            return
        }
        onMotionStateChanged(true)
        val startY = height.takeIf { it > 0 }?.toFloat() ?: targetHeightFallback.toFloat().coerceAtLeast(1f)
        applyTranslation(startY)
        settleAnimator = ValueAnimator.ofFloat(startY, 0f).apply {
            duration = RadioSheetPullPolicy.OPEN_DURATION_MS
            interpolator = openInterpolator
            addUpdateListener { applyTranslation(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                        onMotionStateChanged(false)
                    }
                }
            })
            start()
        }
    }

    fun animateClose(velocityY: Float = 0f, targetHeightFallback: Int = 0, onFinished: () -> Unit) {
        settleAnimator?.cancel()
        settleAnimator = null
        onMotionStateChanged(true)
        val endY = height.takeIf { it > 0 }?.toFloat() ?: targetHeightFallback.toFloat().coerceAtLeast(1f)
        val startY = translationY
        if (!ValueAnimator.areAnimatorsEnabled() || startY >= endY - 1f) {
            applyTranslation(endY)
            onFinished()
            return
        }
        var completed = false
        fun finishOnce() {
            if (completed) return
            completed = true
            onFinished()
        }
        val dur = RadioSheetPullPolicy.settleDurationMs(endY - startY, velocityY, dismissing = true)
        settleAnimator = ValueAnimator.ofFloat(startY, endY).apply {
            duration = dur
            interpolator = closeInterpolator
            addUpdateListener { applyTranslation(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) settleAnimator = null
                    finishOnce()
                }
            })
            start()
        }
    }

    private fun snapBack(velocityY: Float) {
        settleAnimator?.cancel()
        settleAnimator = null
        val startY = translationY
        if (!ValueAnimator.areAnimatorsEnabled() || abs(startY) < 0.5f) {
            applyTranslation(0f)
            onMotionStateChanged(false)
            return
        }
        onMotionStateChanged(true)
        val dur = RadioSheetPullPolicy.settleDurationMs(startY, velocityY, dismissing = false)
        settleAnimator = ValueAnimator.ofFloat(startY, 0f).apply {
            duration = dur
            interpolator = openInterpolator
            addUpdateListener { applyTranslation(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) {
                        settleAnimator = null
                        onMotionStateChanged(false)
                    }
                }
            })
            start()
        }
    }

    private fun applyTranslation(ty: Float) {
        translationY = ty
        onTranslationChanged(ty)
    }

    private fun addRawVelocityEvent(ev: MotionEvent) {
        val vt = velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }
        val copy = MotionEvent.obtain(ev)
        try {
            copy.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
            vt.addMovement(copy)
        } finally {
            copy.recycle()
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun rawXFor(ev: MotionEvent, pointerIndex: Int): Float =
        if (Build.VERSION.SDK_INT >= 29 && pointerIndex in 0 until ev.pointerCount) ev.getRawX(pointerIndex) else ev.rawX

    private fun rawYFor(ev: MotionEvent, pointerIndex: Int): Float =
        if (Build.VERSION.SDK_INT >= 29 && pointerIndex in 0 until ev.pointerCount) ev.getRawY(pointerIndex) else ev.rawY

    private fun hitTest(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        view.getLocationOnScreen(locTmp)
        val x = locTmp[0].toFloat()
        val y = locTmp[1].toFloat()
        return rawX >= x && rawX <= x + view.width && rawY >= y && rawY <= y + view.height
    }

    private fun isHorizontalControlAt(view: View, rawX: Float, rawY: Float): Boolean {
        if (!hitTest(view, rawX, rawY)) return false
        if (view is SeekBar ||
            view is AnimatedCapsuleSlider ||
            view is AnimatedSegmentedControl ||
            view is RadioLiquidSegmentedControl ||
            view is HorizontalScrollView ||
            view is EditText
        ) return true
        if (view !== this && (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))) return true
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isHorizontalControlAt(view.getChildAt(i), rawX, rawY)) return true
            }
        }
        return false
    }

    private fun canChildScrollUp(view: View, rawX: Float, rawY: Float): Boolean {
        if (!hitTest(view, rawX, rawY)) return false
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (canChildScrollUp(view.getChildAt(i), rawX, rawY)) return true
            }
        }
        return view !== this && view.canScrollVertically(-1)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isClosing()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (settleAnimator?.isRunning == true) {
                    settleAnimator?.cancel()
                    settleAnimator = null
                }
                recycleVelocityTracker()
                addRawVelocityEvent(ev)
                activePointerId = ev.getPointerId(0)
                downRawX = ev.rawX
                downRawY = ev.rawY
                dragOriginRawY = ev.rawY
                dragStartTranslation = translationY
                inHandleZone = ev.y <= handleZonePx
                inHeaderZone = ev.y <= headerZonePx
                touchOnHorizontalControl = !inHandleZone && isHorizontalControlAt(this, ev.rawX, ev.rawY)
                dragging = false
                nestedPullFrames = 0
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchOnHorizontalControl) return false
                val idx = ev.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                addRawVelocityEvent(ev)
                val rx = rawXFor(ev, idx)
                val ry = rawYFor(ev, idx)
                val dx = rx - downRawX
                val dy = ry - downRawY
                if (!inHandleZone && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                    return false
                }
                val startDrag = when {
                    inHandleZone -> abs(dy) > touchSlop && abs(dy) >= abs(dx)
                    inHeaderZone -> dy > touchSlop && dy > abs(dx) * 1.2f
                    else -> {
                        if (dy > touchSlop && dy > abs(dx) * 1.35f && !canChildScrollUp(this, rx, ry)) {
                            nestedPullFrames++
                            nestedPullFrames >= RadioSheetPullPolicy.NESTED_PULL_LATCH_FRAMES || dy > touchSlop * 2.5f
                        } else {
                            if (dy < 0f) nestedPullFrames = 0
                            false
                        }
                    }
                }
                if (startDrag) {
                    dragging = true
                    onMotionStateChanged(true)
                    dragOriginRawY = ry
                    dragStartTranslation = translationY
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                nestedPullFrames = 0
                activePointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (isClosing()) return false
        addRawVelocityEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                downRawX = ev.rawX
                downRawY = ev.rawY
                dragOriginRawY = ev.rawY
                dragStartTranslation = translationY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = ev.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                val ry = rawYFor(ev, idx)
                if (!dragging) {
                    val dy = ry - downRawY
                    if ((inHandleZone && abs(dy) > touchSlop) || (inHeaderZone && dy > touchSlop)) {
                        dragging = true
                        onMotionStateChanged(true)
                        dragOriginRawY = ry
                        dragStartTranslation = translationY
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    val rawDy = dragStartTranslation + (ry - dragOriginRawY)
                    val offset = RadioSheetPullPolicy.applyDragOffset(rawDy, height.toFloat(), density)
                    applyTranslation(offset)
                    return true
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val liftedIdx = ev.actionIndex
                if (ev.getPointerId(liftedIdx) == activePointerId) {
                    val newIdx = if (liftedIdx == 0) 1 else 0
                    if (newIdx < ev.pointerCount) {
                        activePointerId = ev.getPointerId(newIdx)
                        dragOriginRawY = rawYFor(ev, newIdx)
                        dragStartTranslation = translationY
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val vt = velocityTracker
                val vy = if (vt != null) {
                    vt.computeCurrentVelocity(1000)
                    if (activePointerId != MotionEvent.INVALID_POINTER_ID) vt.getYVelocity(activePointerId) else vt.yVelocity
                } else 0f
                recycleVelocityTracker()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                nestedPullFrames = 0
                if (dragging) {
                    dragging = false
                    val shouldClose = ev.actionMasked == MotionEvent.ACTION_UP &&
                        RadioSheetPullPolicy.shouldDismiss(translationY, vy, height.toFloat(), density)
                    if (shouldClose) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onDismissRequested(vy)
                    } else {
                        snapBack(vy)
                    }
                    return true
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        settleAnimator = null
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }
}
