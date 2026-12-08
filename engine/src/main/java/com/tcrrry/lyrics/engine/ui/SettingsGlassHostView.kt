package com.tcrrry.lyrics.engine.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.amenhancer.plugin.api.PluginContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.net.JarURLConnection
import kotlin.math.roundToInt

/** Own Compose owners keep the settings glass independent of host AndroidX internals. */
internal class SettingsGlassHostView(context: Context, bleedDp: Int = 0) : FrameLayout(context) {
    private val bleed = (bleedDp * resources.displayMetrics.density).roundToInt().coerceAtLeast(0)
    internal val bleedPx: Int get() = bleed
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
        } else {
            0
        }
        val measuredH = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            0
        }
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
        scope = CoroutineScope(dispatcher + SupervisorJob()).also { it.launch { active.runRecomposeAndApplyChanges() } }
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

private data class CachedGlassModule(
    val info: android.content.pm.ApplicationInfo,
    val resources: Resources,
)

private data class GlassThemeKey(
    val hostPackage: String,
    val dark: Boolean?,
    val uiMode: Int,
    val densityDpi: Int,
    val fontScale: Float,
)

private data class CachedGlassResources(
    val resources: Resources,
    val theme: Resources.Theme,
)

private val glassModuleLock = Any()
private val glassModuleCache = java.util.concurrent.ConcurrentHashMap<String, CachedGlassModule>()
private val glassThemeCache = java.util.concurrent.ConcurrentHashMap<GlassThemeKey, CachedGlassResources>()

internal fun settingsGlassModuleNames(hostPackage: String): List<String> =
    if (hostPackage == "com.tcrrry.ampplyrics.coexist") listOf("dev.amenhancer.module.coexist")
    else listOf("dev.amenhancer.module", "dev.amenhancer.module.debug")

private fun resolveGlassModule(context: Context): CachedGlassModule {
    val hostPackage = context.packageName
    glassModuleCache[hostPackage]?.let { return it }
    return synchronized(glassModuleLock) {
        glassModuleCache[hostPackage]?.let { return@synchronized it }
        val names = settingsGlassModuleNames(hostPackage)
        // Prefer the loaded module archive: an installed ordinary module may be a different build.
        val info = PluginContext::class.java.classLoader!!.getResources("AndroidManifest.xml").asSequence()
            .firstNotNullOfOrNull { resource ->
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
        CachedGlassModule(info, resources).also { glassModuleCache[hostPackage] = it }
    }
}

internal fun prewarmSettingsGlassContext(context: Context) {
    runCatching { resolveGlassModule(context.applicationContext ?: context) }
}

internal fun settingsGlassContext(activity: Context, dark: Boolean? = null): Context {
    val module = resolveGlassModule(activity)
    val hostConfig = activity.resources.configuration
    val key = GlassThemeKey(
        hostPackage = activity.packageName,
        dark = dark,
        uiMode = hostConfig.uiMode,
        densityDpi = hostConfig.densityDpi,
        fontScale = hostConfig.fontScale,
    )
    val cached = glassThemeCache[key] ?: run {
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
        CachedGlassResources(isolated, theme).also { prev ->
            glassThemeCache.putIfAbsent(key, prev)
        }
    }
    val isolated = cached.resources
    val theme = cached.theme
    return object : ContextWrapper(activity) {
        override fun getResources() = isolated
        override fun getAssets() = isolated.assets
        override fun getTheme() = theme
        override fun getClassLoader() = SettingsGlassHostView::class.java.classLoader!!
    }
}
