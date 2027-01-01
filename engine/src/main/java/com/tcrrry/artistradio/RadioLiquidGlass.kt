package com.tcrrry.artistradio

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.amenhancer.plugin.api.PluginContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JavaModifier
import java.net.JarURLConnection
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exact translucent frosted wash calibration matching `Tcrrry-Lyrics-Plugin`'s
 * `SettingsFrostedPalette` (`0.32..0.72` dark rgb(28,28,32), `0.52..0.72` light rgb(250,250,250)).
 */
internal object RadioLiquidPalette {
    const val BLUR_DP = 28f

    fun defaultWash(dark: Boolean): Int =
        if (dark) ((100 shl 24) or (28 shl 16) or (28 shl 8) or 32)
        else ((140 shl 24) or (250 shl 16) or (250 shl 8) or 250)

    fun computeWashAlpha(samples: IntArray, dark: Boolean): Float {
        val textColor = if (dark) RadioColors.Dark.text else RadioColors.Light.text
        val fgLum = RadioFrostedPalette.relativeLuminance(
            (textColor shr 16) and 0xFF,
            (textColor shr 8) and 0xFF,
            textColor and 0xFF,
        )
        val baseR = if (dark) 28 else 250
        val baseG = if (dark) 28 else 250
        val baseB = if (dark) 32 else 250
        val start = if (dark) 0.32f else 0.52f
        if (samples.isEmpty()) return start
        for (step in 0..18) {
            val alpha = (start + step * 0.02f).coerceAtMost(0.72f)
            val readable = samples.count { sample ->
                val (r, g, b) = RadioFrostedPalette.compositeRgb(
                    (sample shr 16) and 0xFF,
                    (sample shr 8) and 0xFF,
                    sample and 0xFF,
                    baseR,
                    baseG,
                    baseB,
                    alpha,
                )
                val bgLum = RadioFrostedPalette.relativeLuminance(r, g, b)
                (maxOf(bgLum, fgLum) + 0.05f) / (minOf(bgLum, fgLum) + 0.05f) >= 4.5f
            }
            if (readable >= samples.size * 0.9f || alpha >= 0.72f) return alpha
        }
        return 0.72f
    }

    fun wash(samples: IntArray, dark: Boolean): Int {
        val alpha = (computeWashAlpha(samples, dark) * 255f).toInt().coerceIn(0, 255)
        val r = if (dark) 28 else 250
        val g = if (dark) 28 else 250
        val b = if (dark) 32 else 250
        return (alpha shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * Exact public Compose ABIs verified across AM++ 1012 / 1017 / 1024 / 1.7.1 / 1.7.2+ embedded modules,
 * identical to `Tcrrry-Lyrics-Plugin`'s `HostLiquidControls`.
 * All Compose & Backdrop classes are `compileOnly` and loaded strictly from AM++'s parent ClassLoader.
 */
internal object RadioHostLiquidControls {
    private const val prefix = "com.kyant.backdrop.catalog.components."
    private val loader get() = RadioHostLiquidControls::class.java.classLoader
    private const val f0 = "kotlin.jvm.functions.Function0"
    private const val f1 = "kotlin.jvm.functions.Function1"
    private const val f3 = "kotlin.jvm.functions.Function3"
    private const val composer = "androidx.compose.runtime.Composer"

    private val tabsBase = listOf(
        f0, f1, "com.kyant.backdrop.Backdrop", "int",
        "androidx.compose.ui.Modifier", "long", f1, f1, "float", "float", "float", f3,
    )
    internal val tabsLegacy = tabsBase + listOf(f3, composer, "int", "int", "int")
    internal val tabs1017 = tabsBase + listOf(
        f0, "kotlin.jvm.functions.Function2", f0,
        "float", "float", "boolean", f3, composer, "int", "int", "int",
    )
    internal val tabs1024 = tabs1017.dropLast(5) + listOf(f3) + tabs1017.takeLast(5)
    internal val tabs171 = tabs1017.dropLast(5) +
        listOf("kotlin.jvm.functions.Function2", "boolean", f3) + tabs1017.takeLast(5) + "int"
    internal val tabs172 = tabsBase.take(9) +
        listOf(
            "float", "boolean", "float", f3, f0, "kotlin.jvm.functions.Function2", f0,
            "float", "float", "boolean", f3, "boolean", f3, "kotlin.jvm.functions.Function4",
            composer, "int", "int", "int", "int",
        )
    internal val tabs176 = tabsBase.take(9) +
        listOf(
            "float", "boolean", "float", f3, f0, "kotlin.jvm.functions.Function2", f0,
            "float", "float", "boolean", "com.kyant.backdrop.MaterialSampler", f0, f3,
            "kotlin.jvm.functions.Function4", composer, "int", "int", "int", "int",
        )
    internal val tabLegacy = listOf(
        "androidx.compose.foundation.layout.RowScope", f0,
        "androidx.compose.ui.Modifier", f3, composer, "int", "int",
    )
    internal val tab1017 = tabLegacy.take(3) + "androidx.compose.ui.graphics.Shape" + tabLegacy.drop(3)
    internal val tab172 = tab1017.take(4) + "java.lang.Integer" + tab1017.drop(4)

    internal val tabSignatures: List<Pair<String, List<String>>> = listOf(
        "LiquidBottomTab" to tab172,
        "LiquidBottomTab" to tab1017,
        "LiquidBottomTab" to tabLegacy,
    )
    internal val tabsSignatures: List<Pair<String, List<String>>> = listOf(
        "LiquidBottomTabs-gSoOK5k" to tabs176,
        "LiquidBottomTabs-gSoOK5k" to tabs172,
        "LiquidBottomTabs-_qkcEIo" to tabs171,
        "LiquidBottomTabs-zD62xY4" to tabs1024,
        "LiquidBottomTabs-g4fP9js" to tabs1017,
        "LiquidBottomTabs-AKObu6Q" to tabsLegacy,
    )

    internal fun matches(method: Method, name: String, parameters: List<String>): Boolean =
        method.name == name &&
            JavaModifier.isStatic(method.modifiers) &&
            JavaModifier.isPublic(method.modifiers) &&
            method.returnType == Void.TYPE &&
            method.parameterTypes.map { it.name } == parameters

    internal fun select(methods: Array<Method>, signatures: List<Pair<String, List<String>>>): Method =
        signatures.firstNotNullOfOrNull { (name, params) -> methods.singleOrNull { matches(it, name, params) } }
            ?: error("Unsupported host Liquid control ABI")

    val tabs: Method by lazy {
        select(Class.forName(prefix + "LiquidBottomTabsKt", false, loader).declaredMethods, tabsSignatures)
    }
    val tab: Method by lazy {
        select(Class.forName(prefix + "LiquidBottomTabKt", false, loader).declaredMethods, tabSignatures)
    }

    fun isHostLiquidAvailable(): Boolean =
        Build.VERSION.SDK_INT >= 33 && runCatching {
            tabs
            tab
            true
        }.getOrDefault(false)
}

@OptIn(InternalComposeApi::class)
@Composable
internal fun RadioHostLiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    modifier: Modifier,
    accentOverride: ComposeColor,
    panelHeight: Dp,
    panelBlur: Dp,
    diffusion: Float = 0.5f,
    clear: Boolean = false,
    refractionContent: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable RowScope.(idleAccentIndex: Int?) -> Unit,
) {
    val method = RadioHostLiquidControls.tabs
    if (method.parameterCount == RadioHostLiquidControls.tabs176.size) {
        val is176 = method.parameterTypes[20] != Boolean::class.javaPrimitiveType
        method.invoke(
            null,
            selectedTabIndex,
            onTabSelected,
            backdrop,
            tabsCount,
            modifier,
            accentOverride.value.toLong(),
            null,
            { _: Int -> true },
            panelHeight.value,
            diffusion,
            clear,
            0f,
            null,
            { 0f },
            null,
            null,
            1f,
            1f,
            false,
            null,
            if (is176) null else false,
            refractionContent,
            content,
            currentComposer,
            0,
            0,
            0,
            0,
        )
        return
    }
    val legacyContent: @Composable RowScope.() -> Unit = { content(selectedTabIndex()) }
    val arguments = mutableListOf<Any?>(
        selectedTabIndex, onTabSelected, backdrop, tabsCount,
        modifier, accentOverride.value.toLong(), null, { _: Int -> true }, panelHeight.value,
        panelBlur.value, 0f, null,
    )
    val is171 = method.parameterCount == RadioHostLiquidControls.tabs171.size
    if (is171 || method.parameterCount in setOf(RadioHostLiquidControls.tabs1017.size, RadioHostLiquidControls.tabs1024.size)) {
        arguments.addAll(listOf({ 0f }, null, null, 1f, 1f, false))
    }
    if (method.parameterCount == RadioHostLiquidControls.tabs1024.size) arguments.add(null)
    if (is171) arguments.addAll(listOf(null, false, null))
    arguments.addAll(listOf(legacyContent, currentComposer, 0, 0, 0))
    if (is171) arguments.add(0)
    method.invoke(null, *arguments.toTypedArray())
}

@OptIn(InternalComposeApi::class)
@Composable
internal fun RowScope.RadioHostLiquidBottomTab(
    onClick: (() -> Unit)?,
    cellIndex: Int? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val method = RadioHostLiquidControls.tab
    val withCellIndex = method.parameterCount == RadioHostLiquidControls.tab172.size
    val withShape = withCellIndex || method.parameterCount == RadioHostLiquidControls.tab1017.size
    val effectiveClick: Any? = if (withCellIndex) onClick else (onClick ?: {})
    val arguments = mutableListOf<Any?>(this, effectiveClick, Modifier)
    if (withShape) arguments.add(null)
    if (withCellIndex) arguments.add(cellIndex)
    // Shape uses the host's own default capsule ($default = 4).
    arguments.addAll(listOf(content, currentComposer, 0, if (withShape) 4 else 0))
    method.invoke(null, *arguments.toTypedArray())
}

/**
 * Self-contained Compose host with its own Lifecycle, SavedStateRegistry, Recomposer and optional bleed
 * margin (`bleedDp = 32`), identical to `Tcrrry-Lyrics-Plugin`'s `SettingsGlassHostView`.
 */
internal class RadioGlassHostView(context: Context, bleedDp: Int = 0) : FrameLayout(context) {
    private val bleed = (bleedDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(0)
    private var owner = Owner()
    private var scope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    val compose = ComposeView(context).apply {
        id = View.generateViewId()
        clipChildren = false
        clipToPadding = false
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
    }

    init {
        clipChildren = false
        clipToPadding = false
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        addView(compose, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun content(block: @Composable () -> Unit) {
        if (bleed <= 0) {
            compose.setContent(block)
        } else {
            compose.setContent {
                val pad = with(LocalDensity.current) { bleed.toDp() }
                Box(Modifier.fillMaxSize().padding(pad)) { block() }
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (bleed <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val measuredW = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(widthMeasureSpec)
        } else 0
        val measuredH = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else 0
        setMeasuredDimension(measuredW, measuredH)
        if (compose.visibility != View.GONE && measuredW > 0 && measuredH > 0) {
            compose.measure(
                MeasureSpec.makeMeasureSpec(measuredW + bleed * 2, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredH + bleed * 2, MeasureSpec.EXACTLY),
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (bleed <= 0) {
            super.onLayout(changed, left, top, right, bottom)
            return
        }
        if (compose.visibility != View.GONE) {
            compose.layout(-bleed, -bleed, width + bleed, height + bleed)
        }
    }

    override fun onAttachedToWindow() {
        if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            owner = Owner()
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val dispatcher = AndroidUiDispatcher.CurrentThread
        val active = Recomposer(dispatcher).also { recomposer = it }
        scope = CoroutineScope(dispatcher + SupervisorJob()).also {
            it.launch { active.runRecomposeAndApplyChanges() }
        }
        compose.setParentCompositionContext(active)
        super.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        compose.disposeComposition()
        recomposer?.cancel()
        scope?.cancel()
        recomposer = null
        scope = null
        owner.registry.currentState = Lifecycle.State.DESTROYED
        super.onDetachedFromWindow()
    }

    private class Owner : LifecycleOwner, SavedStateRegistryOwner {
        val registry = LifecycleRegistry(this)
        private val controller = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
        init {
            controller.performAttach()
            controller.performRestore(null)
            registry.currentState = Lifecycle.State.CREATED
        }
    }
}

private data class CachedRadioGlassModule(
    val info: android.content.pm.ApplicationInfo,
    val resources: Resources,
)

private data class RadioGlassThemeKey(
    val hostPackage: String,
    val dark: Boolean?,
    val uiMode: Int,
    val densityDpi: Int,
    val fontScale: Float,
)

private data class CachedRadioGlassResources(
    val resources: Resources,
    val theme: Resources.Theme,
)

internal object RadioGlassResources {
    private val moduleLock = Any()
    private val moduleCache = ConcurrentHashMap<String, CachedRadioGlassModule>()
    private val themeCache = ConcurrentHashMap<RadioGlassThemeKey, CachedRadioGlassResources>()

    fun moduleNames(hostPackage: String): List<String> =
        if (hostPackage == "com.tcrrry.ampplyrics.coexist") listOf("dev.amenhancer.module.coexist")
        else listOf("dev.amenhancer.module", "dev.amenhancer.module.debug")

    private fun resolveModule(context: Context): CachedRadioGlassModule {
        val hostPackage = context.packageName
        moduleCache[hostPackage]?.let { return it }
        return synchronized(moduleLock) {
            moduleCache[hostPackage]?.let { return@synchronized it }
            val names = moduleNames(hostPackage)
            val info = PluginContext::class.java.classLoader?.getResources("AndroidManifest.xml")?.asSequence()
                ?.firstNotNullOfOrNull { resource ->
                    runCatching {
                        val jar = resource.openConnection() as? JarURLConnection ?: return@runCatching null
                        val file = File(jar.jarFileURL.toURI())
                        context.packageManager.getPackageArchiveInfo(file.path, 0)?.applicationInfo
                            ?.takeIf { it.packageName in names }?.apply {
                                sourceDir = file.path
                                publicSourceDir = file.path
                            }
                    }.getOrNull()
                } ?: names.firstNotNullOfOrNull { name ->
                runCatching { context.packageManager.getApplicationInfo(name, 0) }.getOrNull()
            } ?: error("AM++ glass resources unavailable")
            val resources = context.packageManager.getResourcesForApplication(info)
            CachedRadioGlassModule(info, resources).also { moduleCache[hostPackage] = it }
        }
    }

    fun prewarm(context: Context) {
        runCatching { resolveModule(context.applicationContext ?: context) }
    }

    fun createGlassContext(activity: Context, dark: Boolean? = null): Context {
        val module = resolveModule(activity)
        val hostConfig = activity.resources.configuration
        val key = RadioGlassThemeKey(
            hostPackage = activity.packageName,
            dark = dark,
            uiMode = hostConfig.uiMode,
            densityDpi = hostConfig.densityDpi,
            fontScale = hostConfig.fontScale,
        )
        val cached = themeCache[key] ?: run {
            val config = Configuration(hostConfig).apply {
                if (dark != null) {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                }
            }
            @Suppress("DEPRECATION")
            val isolated = Resources(module.resources.assets, activity.resources.displayMetrics, config)
            val fallbackTheme = if (dark == true) android.R.style.Theme_Material_NoActionBar
            else android.R.style.Theme_Material_Light_NoActionBar
            val theme = isolated.newTheme().apply {
                applyStyle(module.info.theme.takeIf { it != 0 } ?: fallbackTheme, true)
            }
            CachedRadioGlassResources(isolated, theme).also { prev ->
                themeCache.putIfAbsent(key, prev)
            }
        }
        val isolated = cached.resources
        val theme = cached.theme
        return object : ContextWrapper(activity) {
            override fun getResources() = isolated
            override fun getAssets() = isolated.assets
            override fun getTheme() = theme
            override fun getClassLoader() = RadioGlassResources::class.java.classLoader!!
        }
    }
}

/**
 * Shared frosted backdrop powering BOTH the native `RadioLiquidFrostedView` background
 * and live refracting AM++ `HostLiquidBottomTabs` controls — identical to `SettingsGlassBackdrop`.
 */
internal class RadioLiquidBackdrop(
    private val hostWindow: Window,
    private val dark: Boolean,
    private val consumer: View,
) : Backdrop, AutoCloseable {
    private val source = hostWindow.decorView
    private val width = source.width.also { check(it > 0) }
    private val height = source.height.also { check(it > 0) }
    private val scale = minOf(1f, 384f / maxOf(width, height))
    private val main = Handler(Looper.getMainLooper())
    private var input: Bitmap? = Bitmap.createBitmap(
        (width * scale).toInt().coerceAtLeast(1),
        (height * scale).toInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    private var snapshot: Bitmap? = null
    private var image by mutableStateOf<ImageBitmap?>(null)
    @Volatile private var closed = false
    private var copying = false
    private var worker: Thread? = null
    private val sourcePosition = IntArray(2)
    private val targetPosition = IntArray(2)

    var washColor: Int = RadioLiquidPalette.defaultWash(dark)
        private set
    val hasSnapshot: Boolean get() = snapshot != null
    override val isCoordinatesDependent: Boolean = true
    @Volatile
    var yOffsetPx: Float = 0f

    fun capture(ready: (Boolean) -> Unit) {
        val target = input ?: return ready(false)
        if (closed || copying || worker != null) return ready(false)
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
                    var output: Bitmap? = null
                    var wash = RadioLiquidPalette.defaultWash(dark)
                    try {
                        if (!closed) {
                            output = runCatching {
                                RadioFrostedBitmap.blur(target, RadioLiquidPalette.BLUR_DP * density * scale)
                            }.getOrElse {
                                Bitmap.createScaledBitmap(
                                    target,
                                    (target.width * 48f / target.height.coerceAtLeast(1)).toInt().coerceAtLeast(1),
                                    48,
                                    true,
                                )
                            }
                            val bmp = output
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
                        val finalBmp = output
                        val finalWash = wash
                        main.post {
                            worker = null
                            if (closed) {
                                finalBmp?.recycle()
                                return@post
                            }
                            snapshot = finalBmp
                            image = finalBmp?.asImageBitmap()
                            washColor = finalWash
                            consumer.invalidate()
                            ready(finalBmp != null)
                        }
                    }
                }, "ArtistFM-LiquidFrost").apply { isDaemon = true; start() }
            }, main)
        } catch (_: Throwable) {
            copying = false
            recycleInput()
            ready(false)
        }
    }

    fun drawNative(canvas: Canvas, view: View, paint: Paint, destination: RectF, yOffsetPx: Float = 0f): Boolean {
        val bmp = snapshot ?: return false
        if (closed || bmp.isRecycled) return false
        source.getLocationOnScreen(sourcePosition)
        RadioDialogMotion.layoutPositionOnScreen(view, targetPosition)
        val x = (targetPosition[0] - sourcePosition[0]).toFloat()
        val y = (targetPosition[1] - sourcePosition[1]).toFloat() + yOffsetPx
        destination.set(-x, -y, width - x, height - y)
        paint.color = Color.WHITE
        canvas.drawBitmap(bmp, null, destination, paint)
        return true
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        if (closed || coordinates == null || !coordinates.isAttached) return
        RadioDialogMotion.layoutPositionOnScreen(consumer, targetPosition)
        val local = coordinates.localToRoot(Offset.Zero)
        drawAtScreenOrigin(targetPosition[0].toFloat() + local.x, targetPosition[1].toFloat() + local.y + yOffsetPx)
    }

    internal fun DrawScope.drawAtScreenOrigin(screenX: Float, screenY: Float) {
        if (closed) return
        val captured = image
        if (captured != null) {
            source.getLocationOnScreen(sourcePosition)
            val x = screenX - sourcePosition[0].toFloat()
            val y = screenY - sourcePosition[1].toFloat()
            withTransform({
                translate(-x, -y)
                scale(width.toFloat() / captured.width, height.toFloat() / captured.height, Offset.Zero)
            }) { drawImage(captured) }
            drawRect(ComposeColor(washColor))
        } else {
            drawRect(ComposeColor(RadioColors.resolve(dark).surface))
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        image = null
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
 * Exact `Tcrrry-Lyrics-Plugin` `SettingsFrostedView`:
 * 24dp corners, 28dp GPU RenderEffect blurred backdrop, translucent WCAG 4.5:1 wash,
 * 36%-height top specular sheen, and 1dp luminous border (`0x52FFFFFF` / `0x90FFFFFF`).
 */
internal class RadioLiquidFrostedView(
    context: Context,
    private val radiusDp: Float = 24f,
    private val topOnly: Boolean = false,
) : View(context) {
    var backdrop: RadioLiquidBackdrop? = null
    var yOffsetPx: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                backdrop?.yOffsetPx = value
                invalidate()
            }
        }
    private val radiusPx = RadioTheme.dpF(context, radiusDp)
    private val topRadii = floatArrayOf(radiusPx, radiusPx, radiusPx, radiusPx, 0f, 0f, 0f, 0f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val target = RectF()
    private val edge = RectF()
    private val borderPath = Path()
    private var sheenWidth = -1
    private var sheenHeight = -1
    private var sheenDark = false
    private var borderWidth = -1
    private var borderHeight = -1

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (topOnly) {
                    outline.setRoundRect(0, 0, view.width, view.height + radiusPx.toInt() + 1, radiusPx)
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
        }
        clipToOutline = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val colors = RadioTheme.colors(context)
        val dark = colors.dark

        // Hardware clipToOutline clips the top rounded corners cleanly at GPU level without per-frame clipPath stencil flicker.
        val material = backdrop
        val drewSnapshot = material != null && material.drawNative(canvas, this, paint, target, yOffsetPx)
        if (!drewSnapshot) {
            canvas.drawColor(colors.surface)
        } else {
            paint.shader = null
            paint.color = material.washColor
            paint.style = Paint.Style.FILL
            canvas.drawRect(0f, 0f, w, h, paint)
        }

        if (sheenWidth != width || sheenHeight != height || sheenDark != dark) {
            sheenWidth = width
            sheenHeight = height
            sheenDark = dark
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h * 0.36f,
                if (dark) 0x1EFFFFFF else 0x38FFFFFF,
                0x00FFFFFF,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w, h * 0.36f, sheenPaint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = resources.displayMetrics.density
        paint.color = if (dark) 0x52FFFFFF else 0x90FFFFFF.toInt()
        val inset = paint.strokeWidth * 0.5f
        if (topOnly) {
            if (borderWidth != width || borderHeight != height) {
                borderWidth = width
                borderHeight = height
                borderPath.reset()
                edge.set(inset, inset, w - inset, h + radiusPx)
                borderPath.addRoundRect(edge, topRadii, Path.Direction.CW)
            }
            canvas.drawPath(borderPath, paint)
        } else {
            edge.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(edge, radiusPx, radiusPx, paint)
        }
        paint.style = Paint.Style.FILL
    }
}

@Composable
private fun RadioLiquidSegments(
    group: RadioLiquidSegmentedControl,
    backdrop: Backdrop,
    colors: RadioColors,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val accent = ComposeColor(colors.primary)
    val foreground = ComposeColor(colors.text)
    val horizPadding = if (group.choices.size >= 4) 3.dp else 8.dp
    val measuredH = group.measuredHeightPx
    val panelHeight = if (measuredH > 0) with(density) { measuredH.toDp() } else 56.dp

    val tabContent: @Composable RowScope.(Boolean, Int?) -> Unit = { refraction, idleAccentIndex ->
        group.choices.forEachIndexed { index, caption ->
            val idleSelected = index == idleAccentIndex
            RadioHostLiquidBottomTab(
                onClick = if (refraction) null else {
                    { if (group.isAttachedToWindow) group.select(index) }
                },
                cellIndex = index,
            ) {
                BasicText(
                    caption,
                    Modifier.padding(horizontal = horizPadding),
                    maxLines = 1,
                    softWrap = false,
                    style = TextStyle(
                        color = if (idleSelected) accent else foreground,
                        fontSize = with(density) { group.labels[index].textSize.toSp() },
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        }
    }

    val composeView = LocalView.current
    var surfaceCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val surfaceLayer = rememberLayerBackdrop {
        val coords = surfaceCoords
        if (backdrop is RadioLiquidBackdrop && coords != null && coords.isAttached) {
            val viewPos = IntArray(2)
            RadioDialogMotion.layoutPositionOnScreen(composeView, viewPos)
            val local = coords.localToRoot(Offset.Zero)
            with(backdrop) {
                drawAtScreenOrigin(viewPos[0].toFloat() + local.x, viewPos[1].toFloat() + local.y)
            }
        } else {
            with(backdrop) { drawBackdrop(this@rememberLayerBackdrop, coords, null) }
        }
    }
    val bleedPx = with(density) { 40.dp.roundToPx() }
    Box(modifier) {
        Spacer(
            Modifier
                .layout { measurable, constraints ->
                    val w = (constraints.maxWidth + bleedPx * 2).coerceAtLeast(1)
                    val h = (constraints.maxHeight + bleedPx * 2).coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(w, h))
                    layout(0, 0) { placeable.place(-bleedPx, -bleedPx) }
                }
                .onGloballyPositioned { surfaceCoords = it }
                .layerBackdrop(surfaceLayer),
        )
        RadioHostLiquidBottomTabs(
            selectedTabIndex = { group.selectedIndex },
            onTabSelected = { if (group.isAttachedToWindow) group.select(it) },
            backdrop = surfaceLayer,
            tabsCount = group.choices.size,
            modifier = Modifier.fillMaxSize(),
            accentOverride = accent,
            panelHeight = panelHeight,
            panelBlur = 4.dp,
            diffusion = 0.5f,
            clear = false,
            refractionContent = { tabContent(true, null) },
        ) { idleAccentIndex ->
            tabContent(false, idleAccentIndex)
        }
    }
}

/**
 * Exact `Tcrrry-Lyrics-Plugin` `SettingsSegmentedControl`:
 * - Uses AM++ host real refracting `LiquidBottomTabs` (inline glass with `bleedDp = 32`) on Android 13+ AM++
 * - Seamlessly falls back to matching frosted native capsule with horizontal drag scrubbing if host glass is unavailable.
 */
internal class RadioLiquidSegmentedControl(
    context: Context,
    val heading: String,
    val choices: List<String>,
    selected: Int,
    private val choose: (Int) -> Unit,
) : FrameLayout(context) {
    private var liquid: RadioGlassHostView? = null
    private val nativeLabels = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    var selectedIndex by mutableIntStateOf(selected.coerceIn(choices.indices))
        private set
    internal var measuredHeightPx by mutableIntStateOf(0)
        private set
    var glassActive: Boolean = false
        set(value) {
            field = value
            paintSelection()
        }

    val labels: List<TextView> = choices.map { caption ->
        TextView(context).apply {
            text = caption
            textSize = if (choices.size >= 4) 11.5f else 13f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            maxLines = 1
            minimumHeight = dp(48)
            val horiz = if (choices.size >= 4) dp(4) else dp(8)
            setPadding(horiz, dp(10), horiz, dp(10))
            isClickable = true
            isFocusable = true
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        require(choices.size >= 2)
        clipChildren = false
        clipToPadding = false
        nativeLabels.clipChildren = false
        nativeLabels.clipToPadding = false
        nativeLabels.setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(nativeLabels, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        labels.forEachIndexed { index, label ->
            label.setOnClickListener { select(index) }
            nativeLabels.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        paintSelection()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != measuredHeightPx) measuredHeightPx = h
    }

    fun attachInlineGlass(backdrop: Backdrop, colors: RadioColors, hostContext: Context) {
        if (liquid != null) return
        clipChildren = false
        clipToPadding = false
        // Disable clipping on intermediate layout wrappers up to ScrollView so the liquid lens can bloom past bounds.
        var ancestor = parent
        while (ancestor is ViewGroup && ancestor !is ScrollView) {
            ancestor.clipChildren = false
            ancestor.clipToPadding = false
            ancestor = ancestor.parent
        }
        val host = RadioGlassHostView(hostContext, bleedDp = 32)
        host.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        host.content { RadioLiquidSegments(this, backdrop, colors, Modifier.fillMaxSize()) }
        addView(host, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        liquid = host
        glassActive = true
    }

    fun releaseInlineGlass() {
        liquid?.let(::removeView)
        liquid = null
        glassActive = false
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
        labels.forEach { it.isEnabled = enabled }
    }

    fun select(index: Int, notify: Boolean = true) {
        if (!isEnabled) return
        if (index !in choices.indices || index == selectedIndex) return
        selectedIndex = index
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        paintSelection()
        if (notify) choose(index)
    }

    private fun paintSelection() {
        val colors = RadioTheme.colors(context)
        background = if (glassActive) {
            null
        } else {
            val fill = if (colors.dark) 0x22FFFFFF else 0xD8FFFFFF.toInt()
            val stroke = if (colors.dark) 0x34FFFFFF else 0x1E000000
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1).coerceAtLeast(1), stroke)
            }
        }
        labels.forEachIndexed { index, label ->
            label.isSelected = index == selectedIndex
            label.contentDescription = "$heading：${choices[index]}"
            if (Build.VERSION.SDK_INT >= 30) {
                label.stateDescription = if (label.isSelected) "已选择" else "未选择"
            }
            label.setTextColor(
                when {
                    glassActive -> Color.TRANSPARENT
                    label.isSelected -> colors.primary
                    else -> colors.text
                },
            )
            label.background = if (glassActive || !label.isSelected) {
                null
            } else {
                val pillFill = if (colors.dark) 0x5EE8345C else colors.selected
                val pillStroke = if (colors.dark) 0x78FF8BA1 else 0x55C91D40
                GradientDrawable().apply {
                    setColor(pillFill)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1).coerceAtLeast(1), pillStroke)
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (liquid != null || glassActive) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.y - downY) > slop && abs(event.y - downY) > abs(event.x - downX)) {
                    return super.dispatchTouchEvent(event)
                }
                if (abs(event.x - downX) > slop) {
                    if (!dragging) {
                        val cancel = MotionEvent.obtain(event)
                        try {
                            cancel.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancel)
                        } finally {
                            cancel.recycle()
                        }
                    }
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                val usable = (width - paddingLeft - paddingRight).coerceAtLeast(1)
                val visual = (((event.x - paddingLeft) / usable) * choices.size).toInt().coerceIn(choices.indices)
                select(if (layoutDirection == View.LAYOUT_DIRECTION_RTL) choices.lastIndex - visual else visual)
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(event)
    }
}

/**
 * Walks [root] and attaches live AM++ Liquid Glass to every [RadioLiquidSegmentedControl].
 * Fails silently back to the native frosted pill if host glass is unavailable.
 */
internal fun attachRadioLiquidControls(
    root: View,
    backdrop: RadioLiquidBackdrop?,
    colors: RadioColors,
    hostContext: Context?,
) {
    if (backdrop == null || hostContext == null) return
    if (!RadioHostLiquidControls.isHostLiquidAvailable()) return
    fun visit(view: View) {
        if (view is RadioLiquidSegmentedControl) {
            runCatching { view.attachInlineGlass(backdrop, colors, hostContext) }
            return
        }
        if (view is ViewGroup && view !is RadioGlassHostView) {
            for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
    }
    visit(root)
}

internal fun releaseRadioLiquidControls(root: View) {
    fun visit(view: View) {
        if (view is RadioLiquidSegmentedControl) {
            view.releaseInlineGlass()
            return
        }
        if (view is ViewGroup && view !is RadioGlassHostView) {
            for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
    }
    visit(root)
}
