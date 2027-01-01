package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.Toast
import android.widget.TextView
import com.tcrrry.lyrics.engine.ModuleConstants
import com.tcrrry.lyrics.engine.ui.SettingsDialogMotion
import com.tcrrry.lyrics.engine.ui.settingsGlassContext
import dev.kifranei.ampp.media.DialogWindowBackdrop
import dev.kifranei.ampp.media.GlassPlayerMoreMenu
import dev.kifranei.ampp.media.GlassPopupMotion
import dev.kifranei.ampp.media.PluginGlassHostView
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/** Extends only Apple's lyrics translations popup; native auxiliary rows remain owned by Apple. */
internal object NativeLyricsSourceMenu {
    private const val ROW_TAG = "tcrrry_native_lyrics_source_row"
    private const val SPLIT_ACTIONS_TAG = "tcrrry_lyrics_split_actions_row"
    private const val EMPHASIS_TAG = "tcrrry_lyrics_emphasis_row"
    private const val CHAT_TAG = "tcrrry_listen_chat_row"
    private const val CHAT_DIVIDER_TAG = "tcrrry_listen_chat_divider"
    private const val DIVIDER_TAG = "tcrrry_native_lyrics_source_divider"
    private const val MENU_SCROLL_TAG = "tcrrry_lyrics_menu_scroll"
    private val PLUGIN_TAGS = setOf(ROW_TAG, SPLIT_ACTIONS_TAG, EMPHASIS_TAG, CHAT_TAG, CHAT_DIVIDER_TAG, DIVIDER_TAG)
    private val anchors = Collections.synchronizedMap(WeakHashMap<View, Int>())
    private val cachedButtonId = java.util.concurrent.atomic.AtomicInteger(0)
    private val cachedPopupMenuId = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var hasBackdropClass: Boolean? = null
    private class ReusableGlassSurface(
        val activityRef: WeakReference<Activity>,
        val host: PluginGlassHostView,
        val backdrop: DialogWindowBackdrop,
    ) {
        fun matches(activity: Activity, width: Int, height: Int): Boolean =
            activityRef.get() === activity &&
                !backdrop.isClosed &&
                backdrop.sourceWidthPx == width &&
                backdrop.sourceHeightPx == height &&
                host.parent == null
        fun dispose() {
            (host.parent as? ViewGroup)?.removeView(host)
            backdrop.close()
            host.dispose()
        }
    }
    @Volatile private var reusableSurface: ReusableGlassSurface? = null
    @Volatile private var lifecycleCallbacksInstalled = false

    private fun resolveButtonId(view: View): Int {
        val cached = cachedButtonId.get()
        if (cached != 0) return cached
        val resolved = view.resources.getIdentifier("translations_button", "id", ModuleConstants.RESOURCE_PACKAGE)
        if (resolved != 0) cachedButtonId.set(resolved)
        return resolved
    }

    private fun resolvePopupMenuId(view: View): Int {
        val cached = cachedPopupMenuId.get()
        if (cached != 0) return cached
        val resolved = view.resources.getIdentifier("translations_popup_menu", "id", ModuleConstants.RESOURCE_PACKAGE)
        if (resolved != 0) cachedPopupMenuId.set(resolved)
        return resolved
    }

    private fun ensureLifecycleCleanup(activity: Activity) {
        if (lifecycleCallbacksInstalled) return
        synchronized(this) {
            if (lifecycleCallbacksInstalled) return
            lifecycleCallbacksInstalled = true
            activity.application?.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, savedInstanceState: android.os.Bundle?) = Unit
                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityResumed(a: Activity) = Unit
                override fun onActivityPaused(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, outState: android.os.Bundle) = Unit
                override fun onActivityDestroyed(a: Activity) {
                    val current = reusableSurface ?: return
                    if (current.activityRef.get() === a) {
                        reusableSurface = null
                        runCatching { current.dispose() }
                    }
                }
            })
        }
    }

    private fun backdropAvailable(): Boolean {
        hasBackdropClass?.let { return it }
        val ok = runCatching {
            Class.forName("com.kyant.backdrop.DrawBackdropModifierKt", false, NativeLyricsSourceMenu::class.java.classLoader)
        }.isSuccess
        hasBackdropClass = ok
        return ok
    }

    internal class MaxHeightMenuScrollView(
        context: Context,
        var maxHeightPx: Int,
    ) : android.widget.ScrollView(context) {
        var savedBackground: Drawable? = null
        var savedElevation: Float = 0f

        init {
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            isVerticalScrollBarEnabled = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength((14 * resources.displayMetrics.density).toInt())
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            if (Build.VERSION.SDK_INT >= 29) {
                val density = resources.displayMetrics.density
                verticalScrollbarThumbDrawable = GradientDrawable().apply {
                    setColor(0x66FFFFFF)
                    cornerRadius = 2f * density
                    setSize((3 * density).toInt().coerceAtLeast(1), (24 * density).toInt())
                }
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = maxHeightPx.coerceAtLeast(1)
            val boundedHeight = when (MeasureSpec.getMode(heightMeasureSpec)) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(minOf(cap, MeasureSpec.getSize(heightMeasureSpec)), MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, boundedHeight)
        }
    }

    internal class GlassMenuPopupContainer(
        context: Context,
        val menu: LinearLayout,
        maxHeightPx: Int,
        private val anchor: View,
    ) : FrameLayout(context) {
        var savedBackground: Drawable? = null
        var savedElevation: Float = 0f
        var savedPopupBackground: Drawable? = null
        var savedAnimationStyle: Int = 0
        var savedPopupWidth: Int = ViewGroup.LayoutParams.WRAP_CONTENT
        var savedPopupHeight: Int = ViewGroup.LayoutParams.WRAP_CONTENT
        var preferredAbove: Boolean = false
        var heightAnimator: ValueAnimator? = null

        val scrollView = MaxHeightMenuScrollView(context, maxHeightPx)
        private val cornerPx = 22f * resources.displayMetrics.density
        private var glassHost: PluginGlassHostView? = null
        private var backdrop: DialogWindowBackdrop? = null
        private var isReusableGlass = false
        private var motion: GlassPopupMotion.Controller? = null
        private var closed = false
        private var treeObserver: ViewTreeObserver? = null

        val card: FrameLayout = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val exactHeight = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                val targetExactH = if (exactHeight) MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1) else 0
                val scrollHeightSpec = if (exactHeight) {
                    MeasureSpec.makeMeasureSpec(targetExactH, MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                measureChild(scrollView, widthMeasureSpec, scrollHeightSpec)
                val w = scrollView.measuredWidth.coerceAtLeast(1)
                val h = if (exactHeight) targetExactH else scrollView.measuredHeight.coerceAtLeast(1)
                glassHost?.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
                setMeasuredDimension(w, h)
            }
        }.apply {
            isClickable = true
            elevation = 14f * resources.displayMetrics.density
            background = GradientDrawable().apply {
                cornerRadius = cornerPx
                setColor(0xCC2C2C2E.toInt())
                setStroke((resources.displayMetrics.density).toInt().coerceAtLeast(1), 0x36FFFFFF)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                    outline.alpha = 0.35f
                }
            }
            clipToOutline = true
        }

        private val preDraw = ViewTreeObserver.OnPreDrawListener {
            refreshBackdropPosition()
            revealIfReady()
            true
        }

        init {
            clipChildren = false
            clipToPadding = false
            installLiveGlassIfSupported()
            card.addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            if (ValueAnimator.areAnimatorsEnabled()) {
                card.alpha = 0f
            }
        }

        private fun installLiveGlassIfSupported() {
            val activity = findActivity(context) ?: return
            if (Build.VERSION.SDK_INT < 33 || activity.isFinishing || activity.isDestroyed) return
            val decor = activity.window?.decorView ?: return
            if (!decor.isAttachedToWindow || decor.width <= 0 || decor.height <= 0) return
            if (!backdropAvailable()) return
            ensureLifecycleCleanup(activity)

            val existing = reusableSurface
            val surface: ReusableGlassSurface
            val ownedReusable: Boolean
            if (existing != null && existing.matches(activity, decor.width, decor.height)) {
                surface = existing
                ownedReusable = true
            } else {
                if (existing != null && existing.host.parent == null) {
                    reusableSurface = null
                    runCatching { existing.dispose() }
                }
                val glassCtx = runCatching { settingsGlassContext(activity, dark = true) }.getOrNull() ?: return
                val canCache = existing == null || existing.host.parent == null
                val host = PluginGlassHostView(glassCtx, bleedDp = 0, reusable = canCache).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    isClickable = false
                    isFocusable = false
                }
                val liveBackdrop = runCatching {
                    DialogWindowBackdrop(
                        activity = activity,
                        consumer = host,
                        live = true,
                        maxBufferDim = 480f,
                        liveIntervalMs = 260L,
                        reusable = canCache,
                    )
                }.getOrNull() ?: run {
                    host.dispose()
                    return
                }
                host.content {
                    GlassPlayerMoreMenu(liveBackdrop, dark = true, cornerRadiusDp = 22f)
                }
                surface = ReusableGlassSurface(WeakReference(activity), host, liveBackdrop)
                ownedReusable = canCache
                if (canCache) reusableSurface = surface
            }

            val host = surface.host
            val liveBackdrop = surface.backdrop
            val started = runCatching {
                var readyResult = true
                liveBackdrop.capture { ok ->
                    readyResult = ok
                    if (!ok && !closed) {
                        card.background = GradientDrawable().apply {
                            cornerRadius = cornerPx
                            setColor(0xCC2C2C2E.toInt())
                            setStroke((resources.displayMetrics.density).toInt().coerceAtLeast(1), 0x36FFFFFF)
                        }
                    }
                }
                readyResult
            }.getOrDefault(false)
            if (!started) {
                if (ownedReusable && reusableSurface === surface) reusableSurface = null
                runCatching { surface.dispose() }
                return
            }
            glassHost = host
            backdrop = liveBackdrop
            isReusableGlass = ownedReusable
            card.background = GradientDrawable().apply {
                cornerRadius = cornerPx
                setColor(0x522C2C2E)
            }
            card.addView(host, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        private fun revealIfReady() {
            if (closed || motion != null || card.width <= 1 || card.height <= 1 || !isAttachedToWindow) return
            val containerLoc = IntArray(2)
            val anchorLoc = IntArray(2)
            getLocationOnScreen(containerLoc)
            anchor.getLocationOnScreen(anchorLoc)
            val style = when {
                preferredAbove -> GlassPopupMotion.Style.BOTTOM_LEFT_MENU
                anchorLoc[1] == 0 && anchor.height == 0 || containerLoc[1] >= anchorLoc[1] ->
                    GlassPopupMotion.Style.TOP_LEFT_MENU
                else -> GlassPopupMotion.Style.BOTTOM_LEFT_MENU
            }
            val controller = GlassPopupMotion.Controller(style, card)
            motion = controller
            controller.prepareHidden()
            controller.revealIfNeeded(card.width, card.height)
        }

        fun refreshBackdropPosition() {
            backdrop?.refreshPosition()
        }

        fun canAnimateDismiss(): Boolean =
            !closed && isAttachedToWindow && card.isAttachedToWindow &&
                motion?.isDismissing != true && ValueAnimator.areAnimatorsEnabled()

        fun animateDismiss(onComplete: () -> Unit) {
            heightAnimator?.cancel()
            heightAnimator = null
            card.isClickable = false
            val controller = motion
            if (controller != null) {
                controller.conceal(onComplete)
            } else {
                onComplete()
            }
        }

        fun closeResources() {
            if (closed) return
            closed = true
            heightAnimator?.cancel()
            heightAnimator = null
            motion?.cancel()
            treeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
            treeObserver = null
            val activeBackdrop = backdrop
            val activeHost = glassHost
            backdrop = null
            glassHost = null
            val activity = findActivity(context)
            val keepWarm = isReusableGlass &&
                activeBackdrop != null &&
                activeHost != null &&
                !activeBackdrop.isClosed &&
                activity != null &&
                !activity.isFinishing &&
                !activity.isDestroyed &&
                reusableSurface?.host === activeHost
            if (keepWarm) {
                activeBackdrop?.pause()
                activeHost?.let { card.removeView(it) }
            } else {
                if (activeHost != null && reusableSurface?.host === activeHost) {
                    reusableSurface = null
                }
                activeBackdrop?.close()
                activeHost?.let {
                    card.removeView(it)
                    it.dispose()
                }
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!closed) {
                treeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
                treeObserver = viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
                post { revealIfReady() }
            }
        }

        override fun onDetachedFromWindow() {
            closeResources()
            super.onDetachedFromWindow()
        }
    }

    internal fun activeAnchorView(): View? {
        val snapshot = synchronized(anchors) { anchors.keys.toList() }
        return snapshot.asReversed().firstOrNull { button ->
            if (!button.isAttachedToWindow || button.windowVisibility != View.VISIBLE ||
                button.width <= 0 || button.height <= 0 || button.visibility == View.GONE
            ) {
                return@firstOrNull false
            }
            val act = findActivity(button.context) ?: return@firstOrNull true
            !act.isFinishing && !act.isDestroyed
        }
    }

    internal fun registerAnchor(button: View) {
        if (!anchors.containsKey(button)) anchors[button] = button.visibility
        // GONE means no provider subtitles; INVISIBLE belongs to the native immersive controls.
        if (button.visibility != View.INVISIBLE) button.visibility = View.VISIBLE
    }

    internal fun unregisterAnchor(button: View) { anchors.remove(button); anchorPages.remove(button) }

    internal fun requestedVisibility(view: Any?, requested: Int): Int =
        if (anchors.containsKey(view) && requested == View.GONE) View.VISIBLE else requested

    private val anchorPages = Collections.synchronizedMap(WeakHashMap<View, WeakReference<Any>>())

    internal fun registerPage(button: View, fragment: Any) {
        anchorPages[button] = WeakReference(fragment)
    }

    internal fun publishAnchorPage(button: View) {
        anchorPages[button]?.get()?.let(CurrentLyricsSourceStatus::rememberVisiblePage)
    }

    private val menus = Collections.synchronizedMap(WeakHashMap<LinearLayout, WeakReference<View>>())
    private val expandedMenus = Collections.synchronizedMap(WeakHashMap<LinearLayout, Boolean>())
    private val dismissBypass = ThreadLocal<PopupWindow?>()
    @Volatile private var activeStandalonePopup: WeakReference<PopupWindow>? = null

    fun dismissStandalonePopup() {
        val current = activeStandalonePopup?.get()
        activeStandalonePopup = null
        if (current != null && current.isShowing) {
            runCatching { current.dismiss() }
        }
    }

    fun cleanupPluginRows() {
        dismissStandalonePopup()
        menus.keys.toList().forEach { menu ->
            (0 until menu.childCount).map(menu::getChildAt).forEach { child ->
                child.visibility = View.VISIBLE
                child.alpha = 1f
            }
            NativeLyricsAuxiliaryControls.restoreMenu(menu)
            (0 until menu.childCount).map(menu::getChildAt).filter {
                it.tag in PLUGIN_TAGS
            }.forEach(menu::removeView)
        }
        menus.clear()
        expandedMenus.clear()
        anchors.toMap().forEach { (button, visibility) -> if (button.visibility == View.VISIBLE && visibility == View.GONE) button.visibility=visibility }
        anchors.keys.toList().forEach { button ->
            fun walk(view:View) { if(view is ViewGroup) for(child in (0 until view.childCount).map(view::getChildAt)) {
                if (child.tag in PLUGIN_TAGS) view.removeView(child) else walk(child)
            } }
            walk(button.rootView)
        }
        anchors.clear();anchorPages.clear()
    }

    fun install(loader: ClassLoader, currentId: () -> Long?, openSettings: (Activity) -> Unit, build: TargetBuild = TargetBuild.UNKNOWN) {
        val host1635 = build.versionCode == 1635L && build.versionName == "7.1.0"
        val host1629 = host1635 || (build.versionCode in setOf(1629L, 1631L) && build.versionName == "7.1.0-beta")
        NativeLyricsPronunciation.install(loader)
        if (!host1629) NativeLyricsPronunciationSubtitle.install(loader, build)
        val fragment = loader.lyricsClass("com.apple.android.music.player.fragment.PlayerLyricsViewFragment")
        val boundAnchorSupported = host1629 || (((build.versionCode in setOf(1609L,1613L) && build.versionName == "7.0.0-beta") || (build.versionCode == 1614L && build.versionName == "7.0.0") || (build.versionCode == 1622L && build.versionName == "7.0.1") ||
                (build.versionCode == 1626L && build.versionName == "7.0.3")))
        val anchorField = if (host1635) "i0" else if (host1629) "l0" else "o0"
        val bindingField = if (host1635) "e0" else if (host1629) "h0" else "n0"
        val boundButton: ((Any) -> View?)? = if (boundAnchorSupported) {
            runCatching {
                val binding = fragment.lyricsDeclaredField(bindingField).apply { isAccessible = true }
                val button = binding.type.lyricsDeclaredField(anchorField).apply { isAccessible = true }
                require(button.type == ImageView::class.java)
                val resolve: (Any) -> View? = { page -> binding.get(page)?.let { button.get(it) as? View } }
                resolve
            }.onFailure { ModernXposedRuntime.log("native lyrics anchor binding unavailable", it) }.getOrNull()
        } else null
        var application: WeakReference<Context>? = null
        val visibilityObserver = loader.lyricsClass("com.apple.android.music.player.fragment.PlayerLyricsViewFragment\$37")
        ModernXposedRuntime.hookMethod(visibilityObserver.getDeclaredMethod("onChanged", java.lang.Boolean::class.java),
            object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val context = application?.get() ?: return
                    val native = param.args[0] as? Boolean ?: return
                    param.args[0] = NativeLyricsEmphasisVisibility.effective(context, native)
                }
            })
        fun bind(root: View?, fragment: Any?) {
            root ?: return
            val context = root.context.applicationContext
            application = WeakReference(context)
            runCatching {
                val field = fragment?.javaClass?.declaredFields?.singleOrNull {
                    it.type.name == "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel"
                }?.apply { isAccessible = true }
                val model = field?.get(fragment) ?: return@runCatching null
                NativeLyricsAuxiliaryControls.restorePronunciation(context, model)
            }.onFailure { ModernXposedRuntime.log("saved pronunciation visibility restoration failed", it) }
            val id = resolveButtonId(root)
            val button = fragment?.let { boundButton?.invoke(it) } ?: root.findViewById<View>(id) ?: return
            registerAnchor(button)
            if (fragment != null) {
                registerPage(button, fragment)
                publishAnchorPage(button)
            }
        }
        // Apple Music calls ImageView's override directly. Hook that entry too:
        // an optimized super-call need not pass through the View method hook.
        for (type in listOf(View::class.java, ImageView::class.java)) {
            ModernXposedRuntime.hookMethod(type.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType),
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.args[0] = requestedVisibility(param.thisObject, param.args[0] as Int)
                    }
                })
        }
        if (boundAnchorSupported) {
            runCatching { installBindingAnchorHooks(fragment.lyricsDeclaredField(bindingField).type, anchorField) }
                .onFailure { ModernXposedRuntime.log("early lyrics menu anchor unavailable", it) }
        }
        ModernXposedRuntime.hookAllMethods(fragment, "onCreateView", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) { bind(param.result as? View, param.thisObject) }
        })
        ModernXposedRuntime.hookAllMethods(fragment, "onResume", object : ModernMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                bind(runCatching { param.thisObject?.let { ModernXposedRuntime.callMethod(it, "getView") as? View } }.getOrNull(), param.thisObject)
            }
        })
        ModernXposedRuntime.hookAllMethods(fragment, "onDestroyView", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val root = runCatching { param.thisObject?.let { ModernXposedRuntime.callMethod(it, "getView") as? View } }.getOrNull()
                    ?: return
                val id = resolveButtonId(root)
                root.findViewById<View>(id)?.let(::unregisterAnchor)
            }
        })
        // 1606 invokes the three-argument overload directly. Cover each public
        // entry instead of relying on optimized framework delegation to the fourth.
        installPopupHooks(currentId, openSettings)
        NativeLyricsAuxiliaryControls.install(loader)
        if (boundButton != null) {
            // Do not publish/reapply lyrics from F2: that can recursively invoke F2.
            installAvailabilityAnchorHooks(fragment, boundButton, if (host1629) "G2" else "F2")
        }
        runCatching {
            val click = loader.lyricsClass(if (host1629) "com.apple.android.music.player.fragment.q" else "com.apple.android.music.player.fragment.b0")
            val page = click.lyricsDeclaredField("a").apply { isAccessible = true }
            ModernXposedRuntime.hookMethod(click.getDeclaredMethod("onClick", View::class.java), object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val fragment = page.get(param.thisObject) ?: return@runCatching
                        val button = param.args[0] as View
                        bind(button.rootView, fragment)
                        registerAnchor(button)
                        registerPage(button, fragment)
                        publishAnchorPage(button)
                    }.onFailure { ModernXposedRuntime.log("lyrics menu page binding failed", it) }
                }
            })
        }.onFailure { ModernXposedRuntime.log("lyrics menu click seam unavailable", it) }
        ModernXposedRuntime.log("native lyrics source menu installed")
    }

    internal fun installBindingAnchorHooks(binding: Class<*>, fieldName: String = "o0") {
        // Register before onCreateView finishes wiring synchronous observers and
        // native availability/control transitions, rather than waiting for its return.
        val button = binding.lyricsDeclaredField(fieldName).apply { isAccessible = true }
        require(button.type == ImageView::class.java)
        for (constructor in binding.declaredConstructors) {
            ModernXposedRuntime.hookMethod(constructor, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    (button.get(param.thisObject) as? View)?.let(::registerAnchor)
                }
            })
        }
    }

    internal fun installAvailabilityAnchorHooks(fragment: Class<*>, buttonForPage: (Any) -> View?,
        evaluator: String = "F2",
        onBound: (View, Any) -> Unit = { button, page -> registerAnchor(button); registerPage(button, page) }) {
        var reports = 0
        val methods = ModernXposedRuntime.hookAllMethods(fragment, evaluator, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive) return
                val page = param.thisObject ?: return
                val button = buttonForPage(page) ?: return
                param.extras["anchor"] = button
                param.extras["immersive"] = button.visibility == View.INVISIBLE
                registerAnchor(button)
                registerPage(button, page)
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null || !com.tcrrry.lyrics.plugin.PluginLifetime.alive) return
                val button = param.extras["anchor"] as? View ?: return
                val page = param.thisObject ?: return
                val previous = button.visibility
                // Native F2 hides no-auxiliary songs again. Reconcile after that
                // write even when ART's compiled framework call bypassed our hook.
                if (param.extras["immersive"] == true) button.visibility = View.INVISIBLE
                else registerAnchor(button)
                onBound(button, page)
                if (reports++ < 8) ModernXposedRuntime.log(
                    "lyrics source anchor after $evaluator: $previous -> ${button.visibility}, immersive=${param.extras["immersive"]}")
            }
        })
        require(methods.isNotEmpty()) { "Missing native lyrics availability update" }
    }

    internal fun installPopupHooks(currentId: () -> Long?, openSettings: (Activity) -> Unit) {
        ModernXposedRuntime.hookMethod(PopupWindow::class.java.getDeclaredMethod("dismiss"), object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val popup = param.thisObject as? PopupWindow ?: return
                if (dismissBypass.get() === popup || !popup.isShowing) return
                val container = popup.contentView as? GlassMenuPopupContainer ?: return
                if (container.tag != MENU_SCROLL_TAG || !container.canAnimateDismiss()) return
                param.result = null
                container.animateDismiss {
                    dismissBypass.set(popup)
                    try {
                        if (popup.isShowing) popup.dismiss()
                    } finally {
                        dismissBypass.remove()
                    }
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                val popup = param.thisObject as? PopupWindow ?: return
                if (!popup.isShowing) {
                    val menu = restoreWrappedMenu(popup) ?: unwrapMenu(popup.contentView)
                    menu?.let { m ->
                        (0 until m.childCount).map(m::getChildAt).forEach { child ->
                            if (child.tag !in PLUGIN_TAGS) {
                                child.visibility = View.VISIBLE
                                child.alpha = 1f
                            }
                        }
                        NativeLyricsAuxiliaryControls.restoreMenu(m)
                        expandedMenus.remove(m)
                    }
                }
            }
        })
        // Framework overloads can delegate 1 -> 3 -> 4. Build and measure once per
        // popup, while allowing another independent popup to open reentrantly.
        val opening = Collections.synchronizedMap(WeakHashMap<PopupWindow, Boolean>())
        for (method in PopupWindow::class.java.declaredMethods.filter { it.name == "showAsDropDown" }) {
            ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val anchor = param.args.firstOrNull() as? View ?: return
                    val popup = param.thisObject as? PopupWindow ?: return
                    val menu = unwrapMenu(popup.contentView) ?: return
                    val id = resolvePopupMenuId(menu)
                    val buttonId = resolveButtonId(anchor)
                    if (id == 0 || menu.id != id || (!anchors.containsKey(anchor) && (buttonId == 0 || anchor.id != buttonId))) return
                    if (opening.put(popup, true) == true) return
                    param.extras["ownsOpening"] = true
                    runCatching {
                        registerAnchor(anchor)
                        publishAnchorPage(anchor)
                        // Opening the menu is read-only. Replaying LiveData here
                        // would rebind the lyric page just to read two switches.
                        buildPopupLayout(menu, popup, anchor, anchorPages[anchor]?.get(), currentId, openSettings)
                        wrapMenuIfOverflowing(popup, menu, anchor, forceWrap = true)
                    }.onFailure { ModernXposedRuntime.log("lyrics source menu extension failed open", it) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val popup = param.thisObject as? PopupWindow ?: return
                    if (param.extras["ownsOpening"] != true) return
                    opening.remove(popup)
                    val menu = unwrapMenu(popup.contentView) ?: return
                    val owned = menus[menu]?.get() ?: return
                    val anchor = param.args.firstOrNull() as? View ?: return
                    if (popup.isShowing && menu.findViewWithTag<View>(ROW_TAG) !== owned) {
                        // Another embedded menu hook can replace the same tagged row
                        // after our before-hook, leaving its buttons bound to a different
                        // source session. Reclaim only that row on this verified popup.
                        runCatching {
                            buildPopupLayout(menu, popup, anchor, anchorPages[anchor]?.get(), currentId, openSettings)
                            resizePopupAfterToggle(popup, menu, anchor)
                            ensurePopupPlacementAfterShow(popup, menu, anchor)
                        }.onFailure { ModernXposedRuntime.log("lyrics source menu ownership recovery failed", it) }
                        return
                    }
                    if (expandedMenus[menu] != true) {
                        val lateHostRows = (0 until menu.childCount)
                            .map(menu::getChildAt)
                            .filter { child ->
                                child is TextView &&
                                    child.tag != null &&
                                    child.tag.javaClass == Any::class.java &&
                                    child.tag !in PLUGIN_TAGS &&
                                    child.visibility != View.GONE
                            }
                        if (lateHostRows.isNotEmpty()) {
                            runCatching {
                                moveHostLyricsMenuToBottom(menu)
                                lateHostRows.forEach { it.visibility = View.GONE }
                                if (popup.isShowing) {
                                    resizePopupAfterToggle(popup, menu, anchor)
                                }
                            }.onFailure { ModernXposedRuntime.log("lyrics source menu late host row sync failed", it) }
                        }
                    }
                    ensurePopupPlacementAfterShow(popup, menu, anchor)
                }
            })
        }
    }

    private fun unwrapMenu(contentView: View?): LinearLayout? = when {
        contentView is LinearLayout -> contentView
        contentView is GlassMenuPopupContainer && contentView.tag == MENU_SCROLL_TAG -> contentView.menu
        contentView is MaxHeightMenuScrollView && contentView.tag == MENU_SCROLL_TAG ->
            (0 until contentView.childCount).firstNotNullOfOrNull { contentView.getChildAt(it) as? LinearLayout }
        else -> null
    }

    private fun restoreWrappedMenu(popup: PopupWindow): LinearLayout? {
        val content = popup.contentView
        if (content is GlassMenuPopupContainer && content.tag == MENU_SCROLL_TAG) {
            val menu = content.menu
            content.closeResources()
            content.scrollView.removeView(menu)
            menu.background = content.savedBackground
            menu.elevation = content.savedElevation
            popup.setBackgroundDrawable(content.savedPopupBackground)
            popup.animationStyle = content.savedAnimationStyle
            popup.width = content.savedPopupWidth
            popup.height = content.savedPopupHeight
            popup.contentView = menu
            return menu
        }
        val wrapper = content as? MaxHeightMenuScrollView ?: return null
        if (wrapper.tag != MENU_SCROLL_TAG) return null
        val menu = (0 until wrapper.childCount).firstNotNullOfOrNull { wrapper.getChildAt(it) as? LinearLayout }
            ?: return null
        wrapper.removeView(menu)
        menu.background = wrapper.savedBackground
        menu.elevation = wrapper.savedElevation
        popup.contentView = menu
        return menu
    }

    internal data class MenuPlacement(
        val openAbove: Boolean,
        val maxHeightPx: Int,
    )

    internal fun resolveMenuPlacement(
        context: Context,
        anchor: View,
        collapsedHeightPx: Int = 0,
        preferBelow: Boolean = true,
        popupTopY: Int? = null,
    ): MenuPlacement {
        val metrics = context.resources.displayMetrics
        val screenH = metrics.heightPixels
        val density = metrics.density
        val visibleFrame = android.graphics.Rect()
        anchor.rootView?.getWindowVisibleDisplayFrame(visibleFrame)
        val visibleTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
        val visibleBottom = if (visibleFrame.height() > 0) visibleFrame.bottom else screenH
        val visibleH = (visibleBottom - visibleTop).coerceAtLeast(1)
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        if (loc[1] <= 0 && anchor.height <= 0) {
            return MenuPlacement(
                openAbove = false,
                maxHeightPx = (screenH * 0.42f).toInt().coerceAtLeast((180 * density).toInt()),
            )
        }
        val bottomMargin = (12 * density).toInt()
        val topMargin = (20 * density).toInt()
        val topStart = popupTopY ?: (loc[1] + anchor.height)
        val belowSpace = (visibleBottom - topStart - bottomMargin).coerceAtLeast(0)
        val aboveSpace = (loc[1] - visibleTop - topMargin).coerceAtLeast(0)
        val isLandscape = metrics.widthPixels > metrics.heightPixels ||
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val minBelow = if (isLandscape) {
            maxOf(collapsedHeightPx + (48 * density).toInt(), (160 * density).toInt())
        } else {
            maxOf(collapsedHeightPx + (12 * density).toInt(), (108 * density).toInt())
        }
        if (preferBelow && belowSpace >= minBelow) {
            return MenuPlacement(openAbove = false, maxHeightPx = belowSpace)
        }
        if (aboveSpace > belowSpace) {
            val aboveCap = minOf(aboveSpace, (visibleH * 0.68f).toInt())
                .coerceAtLeast(minOf(aboveSpace, (120 * density).toInt()))
                .coerceAtLeast((88 * density).toInt())
            return MenuPlacement(openAbove = true, maxHeightPx = aboveCap)
        }
        val fallbackCap = minOf((visibleH * 0.48f).toInt(), maxOf(aboveSpace, belowSpace))
            .coerceAtLeast((88 * density).toInt())
        return MenuPlacement(openAbove = false, maxHeightPx = fallbackCap)
    }

    internal fun computeMaxMenuHeightPx(
        context: Context,
        anchor: View,
        preferBelow: Boolean = true,
        popupTopY: Int? = null,
    ): Int = resolveMenuPlacement(
        context = context,
        anchor = anchor,
        collapsedHeightPx = 0,
        preferBelow = preferBelow,
        popupTopY = popupTopY,
    ).maxHeightPx

    internal fun fixedMenuWidthPx(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return minOf((188 * metrics.density).toInt(),
            (metrics.widthPixels - 32 * metrics.density).toInt().coerceAtLeast(1)).coerceAtLeast(1)
    }

    private fun wrapMenuIfOverflowing(
        popup: PopupWindow,
        menu: LinearLayout,
        anchor: View,
        forceWrap: Boolean = false,
    ) {
        val context = menu.context
        val maxWidth = fixedMenuWidthPx(context)
        if (expandedMenus[menu] == true || menu.isLayoutRequested || menu.measuredHeight <= 0 || menu.measuredWidth != maxWidth) {
            menu.measure(
                View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
        }
        val placement = resolveMenuPlacement(
            context = context,
            anchor = anchor,
            collapsedHeightPx = menu.measuredHeight,
            preferBelow = true,
        )
        val maxHeight = placement.maxHeightPx
        val initialHeight = minOf(menu.measuredHeight, maxHeight).coerceAtLeast(1)
        val existingContainer = popup.contentView as? GlassMenuPopupContainer
        if (existingContainer != null && existingContainer.tag == MENU_SCROLL_TAG && existingContainer.menu === menu) {
            existingContainer.scrollView.maxHeightPx = maxHeight
            existingContainer.preferredAbove = placement.openAbove
            existingContainer.scrollView.isScrollbarFadingEnabled = menu.measuredHeight <= maxHeight
            popup.height = initialHeight
            return
        }
        val existingWrapper = menu.parent as? MaxHeightMenuScrollView
        if (existingWrapper != null && existingWrapper.tag == MENU_SCROLL_TAG) {
            existingWrapper.maxHeightPx = maxHeight
            existingWrapper.isScrollbarFadingEnabled = menu.measuredHeight <= maxHeight
            popup.height = initialHeight
            return
        }
        if (popup.isShowing) return
        if (!forceWrap && menu.measuredHeight <= maxHeight) return
        val originalPopupWidth = popup.width
        val originalPopupHeight = popup.height
        val container = GlassMenuPopupContainer(context, menu, maxHeight, anchor).apply {
            tag = MENU_SCROLL_TAG
            savedBackground = menu.background
            savedElevation = menu.elevation
            savedPopupBackground = popup.background
            savedAnimationStyle = popup.animationStyle
            savedPopupWidth = originalPopupWidth
            savedPopupHeight = originalPopupHeight
            preferredAbove = placement.openAbove
            scrollView.isScrollbarFadingEnabled = menu.measuredHeight <= maxHeight
        }
        menu.background = null
        menu.elevation = 0f
        (menu.parent as? ViewGroup)?.removeView(menu)
        container.scrollView.addView(
            menu,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.animationStyle = 0
        popup.contentView = container
        popup.width = maxWidth
        popup.height = initialHeight
    }

    private fun ensurePopupPlacementAfterShow(
        popup: PopupWindow,
        menu: LinearLayout,
        anchor: View,
    ) {
        if (!popup.isShowing) return
        val container = popup.contentView as? GlassMenuPopupContainer ?: return
        val context = menu.context
        val density = context.resources.displayMetrics.density
        val maxWidth = fixedMenuWidthPx(context)
        if (expandedMenus[menu] == true || menu.isLayoutRequested || menu.measuredHeight <= 0 || menu.measuredWidth != maxWidth) {
            menu.measure(
                View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
        }
        if (expandedMenus[menu] != true) {
            val placement = resolveMenuPlacement(
                context = context,
                anchor = anchor,
                collapsedHeightPx = menu.measuredHeight,
                preferBelow = true,
            )
            container.scrollView.maxHeightPx = placement.maxHeightPx
            container.preferredAbove = placement.openAbove
        }
        val targetH = minOf(menu.measuredHeight, container.scrollView.maxHeightPx).coerceAtLeast(1)
        val wlp = container.rootView?.layoutParams as? WindowManager.LayoutParams ?: return
        if (container.preferredAbove) {
            val anchorWinLoc = IntArray(2)
            val anchorScreenLoc = IntArray(2)
            anchor.getLocationInWindow(anchorWinLoc)
            anchor.getLocationOnScreen(anchorScreenLoc)
            val visibleFrame = android.graphics.Rect()
            anchor.rootView?.getWindowVisibleDisplayFrame(visibleFrame)
            val visibleTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
            val winToScreenY = anchorScreenLoc[1] - anchorWinLoc[1]
            val visibleTopInWin = (visibleTop - winToScreenY).coerceAtLeast(0)
            val gapPx = (6 * density).toInt()
            val topMargin = (20 * density).toInt()
            val desiredY = (anchorWinLoc[1] - targetH - gapPx).coerceAtLeast(visibleTopInWin + topMargin)
            if (wlp.y >= anchorWinLoc[1] - (targetH / 2) || popup.height != targetH) {
                popup.update(wlp.x, desiredY, -1, targetH)
                container.refreshBackdropPosition()
            }
        }
    }

    private fun glassRowRipple(density: Float): RippleDrawable = RippleDrawable(
        ColorStateList.valueOf(0x22FFFFFF),
        null,
        GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = 12f * density
        },
    )

    private fun buildPopupLayout(
        menu: LinearLayout,
        popup: PopupWindow,
        anchor: View,
        page: Any?,
        currentId: () -> Long?,
        openSettings: (Activity) -> Unit,
    ) {
        PLUGIN_TAGS.forEach { tag ->
            menu.findViewWithTag<View>(tag)?.let { menu.removeView(it) }
        }
        (0 until menu.childCount).map(menu::getChildAt).forEach { child ->
            child.visibility = View.VISIBLE
            child.alpha = 1f
        }
        NativeLyricsAuxiliaryControls.restoreMenu(menu)
        if (page != null) {
            NativeLyricsAuxiliaryControls.extendMenu(page, menu, popup, currentId)
        }

        // Read Apple's actual main-label size before detaching native rows for reordering.
        fun labels(view: View): List<TextView> = when (view) {
            is TextView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
            else -> emptyList()
        }
        val labelSizePx = labels(menu).filter { it.visibility != View.GONE }.maxOfOrNull { it.textSize }
        val context = menu.context
        val density = context.resources.displayMetrics.density
        val app = context.applicationContext
        val songId = currentId() ?: 0L
        val popupRef = WeakReference(popup)
        val anchorRef = WeakReference(anchor)
        fun applied() = CurrentLyricsSourceStatus.appliedSource(app, songId)
        fun toast(message: String) { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        fun valid(): Boolean {
            if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive) return false
            if (LyricsSourceMenuPolicy.canAct(songId, currentId())) return true
            toast("歌曲已切换或尚未加载，请重新打开菜单")
            popupRef.get()?.dismiss()
            return false
        }
        fun refresh(source: String) {
            val started = CurrentLyricsSourceStatus.refresh(songId)
            if (!started) CurrentLyricsSourceStatus.cancelSourceCycle(songId)
            toast(if (started) "正在匹配 · $source" else "请重新打开歌词页后生效")
            popupRef.get()?.dismiss()
        }

        val existingChildren = (0 until menu.childCount).map(menu::getChildAt)
        val hostMenuRows = existingChildren.filter { child ->
            child is TextView && child.tag != null && child.tag.javaClass == Any::class.java
        }
        val auxiliaryRows = existingChildren.filterNot { it in hostMenuRows }
        menu.removeAllViews()

        val replacementOn = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)
        val caption = when {
            !replacementOn -> if (LyricsSourceMenuPolicy.provider(applied()) == LyricsSourceMenuPolicy.AMPP)
                LyricsSourceMenuPolicy.caption(applied()) else "AM++"
            songId > 0 -> LyricsSourceMenuPolicy.caption(applied()).substringBefore('／')
            else -> "暂无歌曲"
        }
        val description = CurrentLyricsSourceStatus.description(app, songId)
        val detail = description.substringAfter("$caption · ", description.takeUnless { it == caption }.orEmpty())
        val sourceRow = NativeLyricsMenuRowLayout(
            context, caption, detail, autoSizeLabel = false, labelSizePx = labelSizePx, intrinsicWidth = false, drawTopDivider = false,
        ).apply {
            tag = ROW_TAG
            minimumWidth = (188 * density).toInt()
            isClickable = true
            isFocusable = true
            contentDescription = if (!replacementOn) "插件歌词源修改已关闭。跟随 AM++ 宿主歌词，右侧可打开插件设置"
            else "歌词源：${LyricsSourceMenuPolicy.caption(applied())}。$detail。单击切换来源，双击寻找当前源的其他匹配，长按打开详细歌词设置"
        }
        menus[menu] = WeakReference(sourceRow)
        sourceRow.setOnClickListener {
            if (!valid()) return@setOnClickListener
            if (!com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)) {
                toast("已关闭插件歌词源修改，请打开插件设置开启")
                return@setOnClickListener
            }
            val next = CurrentLyricsSourceStatus.beginSourceCycle(app, songId) ?: return@setOnClickListener
            refresh(next)
        }
        var longPressPoint: android.graphics.PointF? = null
        sourceRow.setOnLongClickListener {
            if (!valid()) return@setOnLongClickListener true
            com.tcrrry.lyrics.engine.ui.SettingsDialogMotion.from(sourceRow, longPressPoint, returnTo = anchorRef.get() ?: sourceRow) {
                popupRef.get()?.dismiss()
                findActivity(context)?.let(openSettings) ?: toast("暂时无法打开歌词设置")
            }
            true
        }
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (sourceRow.isAttachedToWindow && popupRef.get()?.isShowing == true) sourceRow.performClick()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!sourceRow.isAttachedToWindow || popupRef.get()?.isShowing != true || !valid()) return true
                if (!com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)) {
                    toast("已关闭插件歌词源修改，请打开插件设置开启")
                    return true
                }
                if (CurrentLyricsSourceStatus.excludeCurrentRecord(app, songId)) {
                    CurrentLyricsSourceStatus.cancelSourceCycle(songId)
                    refresh(LyricsSourceMenuPolicy.caption(applied()))
                } else toast("当前来源没有可切换的其他匹配")
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                longPressPoint = android.graphics.PointF(e.rawX, e.rawY)
                try { sourceRow.performLongClick() } finally { longPressPoint = null }
            }
        })
        val inRoom = com.tcrrry.lyrics.listentogether.ListenTogetherManager.isInRoom()
        run {
            val compactH = ((if (inRoom) 38 else 42) * density).toInt()
            val padH = (16 * density).toInt()
            val padV = ((if (inRoom) 5 else 6) * density).toInt()
            sourceRow.minimumHeight = compactH
            sourceRow.setPadding(padH, padV, padH, padV)
        }
        sourceRow.setOnTouchListener { _, event -> detector.onTouchEvent(event); true }
        sourceRow.background = glassRowRipple(density)
        menu.addView(sourceRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        appendListenChatRow(menu, context, popupRef, anchorRef, labelSizePx, ::toast)

        val emphasisRow = NativeLyricsMenuRowLayout(context, "突出：歌词", autoSizeLabel = false, labelSizePx = labelSizePx, intrinsicWidth = true).apply {
            tag = EMPHASIS_TAG
            minimumWidth = (188 * density).toInt()
            val padH = (16 * density).toInt()
            val padV = (6 * density).toInt()
            minimumHeight = (38 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = glassRowRipple(density)
            NativeLyricsEmphasisControl.bind(this, app, songId, ::valid) { primary ->
                toast(if (primary) "突出发音" else "突出歌词")
                popupRef.get()?.dismiss()
            }
        }
        val expandableRows = auxiliaryRows + listOf(emphasisRow) + hostMenuRows
        expandableRows.forEach { child ->
            child.visibility = View.GONE
        }
        expandedMenus[menu] = false

        val splitRow = buildSplitActionsRow(
            context = context,
            labelSizePx = labelSizePx,
            popupRef = popupRef,
            anchorRef = anchorRef,
            menu = menu,
            openSettings = openSettings,
            toast = ::toast,
        )
        menu.addView(splitRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        expandableRows.forEach { child ->
            menu.addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun buildSplitActionsRow(
        context: Context,
        labelSizePx: Float?,
        popupRef: WeakReference<PopupWindow>,
        anchorRef: WeakReference<View>,
        menu: LinearLayout,
        openSettings: (Activity) -> Unit,
        toast: (String) -> Unit,
    ): LinearLayout {
        val density = context.resources.displayMetrics.density
        val separatorPaint = Paint().apply {
            color = 0x33FFFFFF
            strokeWidth = maxOf(1f, density)
        }
        fun makeHalfLabel(textValue: String): TextView = TextView(context).apply {
            text = textValue
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setSingleLine(true)
            textSize = 14f
            labelSizePx?.let { setTextSize(TypedValue.COMPLEX_UNIT_PX, it) }
            setPadding((10 * density).toInt(), (7 * density).toInt(), (10 * density).toInt(), (7 * density).toInt())
            minimumHeight = (40 * density).toInt()
            background = glassRowRipple(density)
            isClickable = true
            isFocusable = true
        }
        val moreHalf = makeHalfLabel("更多")
        val settingsHalf = makeHalfLabel("插件设置")
        var expanded = false

        fun currentExpandableRows(): List<View> = (0 until menu.childCount)
            .map(menu::getChildAt)
            .filter { child ->
                child.tag != ROW_TAG &&
                    child.tag != SPLIT_ACTIONS_TAG &&
                    child.tag != CHAT_TAG &&
                    child.tag != CHAT_DIVIDER_TAG
            }

        fun isHiddenUnavailableAuxiliary(row: View): Boolean =
            (row.tag == NativeLyricsAuxiliaryControls.PRONUNCIATION ||
                row.tag == NativeLyricsAuxiliaryControls.TRANSLATION) && !row.isEnabled

        moreHalf.setOnClickListener {
            expanded = !expanded
            expandedMenus[menu] = expanded
            moreHalf.text = if (expanded) "收起" else "更多"
            currentExpandableRows().forEach { row ->
                if (expanded) {
                    if (isHiddenUnavailableAuxiliary(row)) {
                        row.animate().cancel()
                        row.visibility = View.GONE
                    } else {
                        val targetAlpha = if (row.isEnabled) 1f else 0.34f
                        row.visibility = View.VISIBLE
                        row.alpha = 0f
                        row.animate().alpha(targetAlpha).setDuration(150L).start()
                    }
                } else {
                    row.animate().cancel()
                    row.alpha = if (row.isEnabled) 1f else 0.34f
                    row.visibility = View.GONE
                }
            }
            val popup = popupRef.get()
            val anchor = anchorRef.get()
            if (popup != null && anchor != null) {
                resizePopupAfterToggle(popup, menu, anchor, expanded = expanded)
            }
        }
        settingsHalf.setOnClickListener {
            val anchor = anchorRef.get() ?: settingsHalf
            SettingsDialogMotion.from(settingsHalf, touch = null, returnTo = anchor) {
                popupRef.get()?.dismiss()
                findActivity(context)?.let(openSettings) ?: toast("暂时无法打开歌词设置")
            }
        }

        return object : LinearLayout(context) {
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                val stroke = separatorPaint.strokeWidth
                canvas.drawLine(0f, stroke / 2f, width.toFloat(), stroke / 2f, separatorPaint)
                val centerX = width / 2f
                canvas.drawLine(centerX, (8 * density), centerX, height - (8 * density), separatorPaint)
            }
        }.apply {
            tag = SPLIT_ACTIONS_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            setWillNotDraw(false)
            minimumWidth = (188 * density).toInt()
            addView(moreHalf, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(settingsHalf, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun resizePopupAfterToggle(
        popup: PopupWindow,
        menu: LinearLayout,
        anchor: View,
        expanded: Boolean = false,
    ) {
        val context = menu.context
        val density = context.resources.displayMetrics.density
        val maxWidth = fixedMenuWidthPx(context)
        val contentBefore = popup.contentView
        val oldLoc = IntArray(2)
        val anchorLoc = IntArray(2)
        val wasShowing = popup.isShowing && contentBefore != null
        val oldHeight = contentBefore?.height ?: 0
        if (wasShowing) {
            contentBefore.getLocationOnScreen(oldLoc)
            anchor.getLocationOnScreen(anchorLoc)
        }
        val wlp = contentBefore?.rootView?.layoutParams as? WindowManager.LayoutParams
        val currentX = wlp?.x ?: oldLoc[0]
        val currentY = wlp?.y ?: oldLoc[1]
        val containerBefore = contentBefore as? GlassMenuPopupContainer
        val anchoredBelow = if (containerBefore != null) {
            !containerBefore.preferredAbove && (!wasShowing || oldLoc[1] >= anchorLoc[1])
        } else {
            !wasShowing || oldLoc[1] >= anchorLoc[1]
        }
        val visibleFrame = android.graphics.Rect()
        anchor.rootView?.getWindowVisibleDisplayFrame(visibleFrame)
        val visibleTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
        val visibleBottom = if (visibleFrame.height() > 0) visibleFrame.bottom else context.resources.displayMetrics.heightPixels
        val visibleH = (visibleBottom - visibleTop).coerceAtLeast(1)
        val minTop = visibleTop + (20 * density).toInt()
        val bottomMargin = (12 * density).toInt()
        val oldBottomScreenY = if (wasShowing && oldHeight > 0) {
            oldLoc[1] + oldHeight
        } else {
            anchorLoc[1] - (6 * density).toInt()
        }
        val maxHeight = if (anchoredBelow && wasShowing) {
            (visibleBottom - oldLoc[1] - bottomMargin).coerceAtLeast((84 * density).toInt())
        } else if (anchoredBelow) {
            computeMaxMenuHeightPx(context = context, anchor = anchor, preferBelow = true)
        } else {
            val availAbove = (oldBottomScreenY - minTop).coerceAtLeast((120 * density).toInt())
            minOf(availAbove, (visibleH * 0.72f).toInt().coerceAtLeast((120 * density).toInt()))
        }
        menu.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val targetHeight = minOf(menu.measuredHeight, maxHeight).coerceAtLeast(1)
        val container = popup.contentView as? GlassMenuPopupContainer
        val scroll = container?.scrollView ?: menu.parent as? MaxHeightMenuScrollView
        if (scroll != null && (container?.tag == MENU_SCROLL_TAG || scroll.tag == MENU_SCROLL_TAG)) {
            scroll.maxHeightPx = maxHeight
            scroll.isScrollbarFadingEnabled = menu.measuredHeight <= maxHeight
            if (!expanded) scroll.scrollTo(0, 0)
            scroll.requestLayout()
            if (!popup.isShowing) {
                popup.height = targetHeight
            }
        } else {
            wrapMenuIfOverflowing(popup, menu, anchor)
        }
        if (!popup.isShowing) return
        container?.heightAnimator?.cancel()
        if (wasShowing && anchoredBelow) {
            if (container != null && oldHeight > 0 && oldHeight != targetHeight && ValueAnimator.areAnimatorsEnabled()) {
                container.heightAnimator = ValueAnimator.ofInt(oldHeight, targetHeight).apply {
                    duration = 210L
                    interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                    addUpdateListener { anim ->
                        if (popup.isShowing) {
                            popup.update(currentX, currentY, -1, anim.animatedValue as Int)
                            container.refreshBackdropPosition()
                        }
                    }
                    start()
                }
            } else {
                popup.update(currentX, currentY, -1, targetHeight)
                container?.refreshBackdropPosition()
            }
        } else if (wasShowing && oldHeight > 0) {
            fun frameUpdateY(h: Int): Int = currentY + ((oldBottomScreenY - h).coerceAtLeast(minTop) - oldLoc[1])
            if (container != null && oldHeight != targetHeight && ValueAnimator.areAnimatorsEnabled()) {
                container.heightAnimator = ValueAnimator.ofInt(oldHeight, targetHeight).apply {
                    duration = 210L
                    interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                    addUpdateListener { anim ->
                        if (popup.isShowing) {
                            val h = anim.animatedValue as Int
                            popup.update(currentX, frameUpdateY(h), -1, h)
                            container.refreshBackdropPosition()
                        }
                    }
                    start()
                }
            } else {
                popup.update(currentX, frameUpdateY(targetHeight), -1, targetHeight)
                container?.refreshBackdropPosition()
            }
        } else {
            popup.update(-1, targetHeight)
            container?.refreshBackdropPosition()
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun appendListenChatRow(
        menu: LinearLayout,
        context: Context,
        popupRef: WeakReference<PopupWindow>,
        anchorRef: WeakReference<View>,
        labelSizePx: Float?,
        toast: (String) -> Unit,
    ) {
        val listenManager = com.tcrrry.lyrics.listentogether.ListenTogetherManager
        if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive || !listenManager.isInRoom()) return
        val unread = listenManager.unreadChatCount()
        val paneOpen = com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isOpen()
        val caption = if (unread > 0) "聊天 · $unread" else "聊天"
        val detail = if (paneOpen) "单击发消息 · 长按切回歌词" else "单击回复 · 长按切换歌词区聊天"
        val chatRow = NativeLyricsMenuRowLayout(context, caption, detail, labelSizePx = labelSizePx).apply {
            tag = CHAT_TAG
            isClickable = true
            isFocusable = true
            val density = context.resources.displayMetrics.density
            val padH = (16 * density).toInt()
            val padV = (5 * density).toInt()
            minimumHeight = (38 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = glassRowRipple(density)
            contentDescription = "一起听聊天。$detail。单击快速发送消息，长按切换歌词区聊天记录"
        }
        var chatLongPressPoint: android.graphics.PointF? = null
        chatRow.setOnClickListener {
            popupRef.get()?.dismiss()
            val activity = findActivity(context)
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                com.tcrrry.lyrics.engine.ui.TcrrryLyricsSettingsUi.showListenTogetherDirectKeyboardInput(activity)
            } else {
                toast("暂时无法打开聊天输入")
            }
        }
        chatRow.setOnLongClickListener {
            val activity = findActivity(context)
            if (activity != null && !activity.isFinishing && !activity.isDestroyed &&
                com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.toggleInLyricsArea(activity)
            ) {
                popupRef.get()?.dismiss()
                return@setOnLongClickListener true
            }
            com.tcrrry.lyrics.engine.ui.SettingsDialogMotion.from(
                chatRow,
                chatLongPressPoint,
                returnTo = anchorRef.get() ?: chatRow,
            ) {
                popupRef.get()?.dismiss()
                if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                    com.tcrrry.lyrics.engine.ui.TcrrryLyricsSettingsUi.showListenTogetherChatDialog(activity)
                } else {
                    toast("暂时无法打开聊天记录")
                }
            }
            true
        }
        val chatDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (chatRow.isAttachedToWindow && popupRef.get()?.isShowing == true) {
                    chatRow.performClick()
                }
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                chatLongPressPoint = android.graphics.PointF(e.rawX, e.rawY)
                try { chatRow.performLongClick() } finally { chatLongPressPoint = null }
            }
        })
        chatRow.setOnTouchListener { _, event -> chatDetector.onTouchEvent(event); true }
        menu.addView(chatRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Keep AM++'s built-in lyrics menu entry at the bottom so plugin rows stay grouped under native toggles. */
    internal fun moveHostLyricsMenuToBottom(menu: LinearLayout) {
        val hostRows = (0 until menu.childCount)
            .map(menu::getChildAt)
            .filter { child ->
                child is TextView &&
                    child.tag != null &&
                    child.tag.javaClass == Any::class.java &&
                    child.tag !in PLUGIN_TAGS
            }
        for (hostRow in hostRows) {
            if (menu.indexOfChild(hostRow) != menu.childCount - 1) {
                val lp = hostRow.layoutParams
                menu.removeView(hostRow)
                menu.addView(hostRow, lp)
            }
        }
    }

    /**
     * Presents Tcrrry's native glass lyrics menu for AM++ 1.7.6's standalone Compose player,
     * anchored at the bottom-left (portrait) or top-right (tablet) Compose button coordinates.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun showStandalonePopup(
        activity: Activity,
        anchorWindowX: Int,
        anchorWindowY: Int,
        anchorWidth: Int,
        anchorHeight: Int,
        openAbove: Boolean,
        alignEnd: Boolean,
        songId: Long,
        currentId: () -> Long?,
        openSettings: (Activity) -> Unit,
        hasPronunciation: Boolean,
        pronunciationSelected: Boolean,
        onTogglePronunciation: (Boolean) -> Unit,
        hasTranslation: Boolean,
        translationSelected: Boolean,
        onToggleTranslation: (Boolean) -> Unit,
        onOpenHostLyricsMenu: (() -> Unit)?,
    ) {
        if (activity.isFinishing || activity.isDestroyed || !com.tcrrry.lyrics.plugin.PluginLifetime.alive) return
        val existing = activeStandalonePopup?.get()
        if (existing != null && existing.isShowing) {
            existing.dismiss()
            activeStandalonePopup = null
            return
        }
        val decor = activity.window?.decorView ?: return
        if (!decor.isAttachedToWindow) return

        val context: Context = activity
        val density = context.resources.displayMetrics.density
        val app = context.applicationContext
        val maxWidth = fixedMenuWidthPx(context)
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val popup = PopupWindow(context).apply {
            width = maxWidth
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            isFocusable = true
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            animationStyle = 0
        }
        val popupRef = WeakReference(popup)
        val anchorRef = WeakReference<View>(decor)
        fun applied() = CurrentLyricsSourceStatus.appliedSource(app, songId)
        fun toast(message: String) { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        fun valid(): Boolean {
            if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive) return false
            if (LyricsSourceMenuPolicy.canAct(songId, currentId())) return true
            toast("歌曲已切换或尚未加载，请重新打开菜单")
            popupRef.get()?.dismiss()
            return false
        }
        fun refresh(source: String) {
            val started = CurrentLyricsSourceStatus.refresh(songId)
            if (!started) CurrentLyricsSourceStatus.cancelSourceCycle(songId)
            toast(if (started) "正在匹配 · $source" else "请重新打开歌词页后生效")
            popupRef.get()?.dismiss()
        }

        val replacementOn = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)
        val caption = when {
            !replacementOn -> if (LyricsSourceMenuPolicy.provider(applied()) == LyricsSourceMenuPolicy.AMPP)
                LyricsSourceMenuPolicy.caption(applied()) else "AM++"
            songId > 0 -> LyricsSourceMenuPolicy.caption(applied()).substringBefore('／')
            else -> "暂无歌曲"
        }
        val description = CurrentLyricsSourceStatus.description(app, songId)
        val detail = description.substringAfter("$caption · ", description.takeUnless { it == caption }.orEmpty())
        val sourceRow = NativeLyricsMenuRowLayout(
            context, caption, detail, autoSizeLabel = false, labelSizePx = null, intrinsicWidth = false, drawTopDivider = false,
        ).apply {
            tag = ROW_TAG
            minimumWidth = maxWidth
            isClickable = true
            isFocusable = true
            contentDescription = if (!replacementOn) "插件歌词源修改已关闭。跟随 AM++ 宿主歌词，右侧可打开插件设置"
            else "歌词源：${LyricsSourceMenuPolicy.caption(applied())}。$detail。单击切换来源，双击寻找当前源的其他匹配，长按打开详细歌词设置"
        }
        menus[menu] = WeakReference(sourceRow)
        sourceRow.setOnClickListener {
            if (!valid()) return@setOnClickListener
            if (!com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)) {
                toast("已关闭插件歌词源修改，请打开插件设置开启")
                return@setOnClickListener
            }
            val next = CurrentLyricsSourceStatus.beginSourceCycle(app, songId) ?: return@setOnClickListener
            refresh(next)
        }
        var longPressPoint: android.graphics.PointF? = null
        sourceRow.setOnLongClickListener {
            if (!valid()) return@setOnLongClickListener true
            SettingsDialogMotion.from(sourceRow, longPressPoint, returnTo = sourceRow) {
                popupRef.get()?.dismiss()
                openSettings(activity)
            }
            true
        }
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapUp(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (sourceRow.isAttachedToWindow && popupRef.get()?.isShowing == true) sourceRow.performClick()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!sourceRow.isAttachedToWindow || popupRef.get()?.isShowing != true || !valid()) return true
                if (!com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)) {
                    toast("已关闭插件歌词源修改，请打开插件设置开启")
                    return true
                }
                if (CurrentLyricsSourceStatus.excludeCurrentRecord(app, songId)) {
                    CurrentLyricsSourceStatus.cancelSourceCycle(songId)
                    refresh(LyricsSourceMenuPolicy.caption(applied()))
                } else toast("当前来源没有可切换的其他匹配")
                return true
            }
            override fun onLongPress(e: MotionEvent) {
                longPressPoint = android.graphics.PointF(e.rawX, e.rawY)
                try { sourceRow.performLongClick() } finally { longPressPoint = null }
            }
        })
        val inRoom = com.tcrrry.lyrics.listentogether.ListenTogetherManager.isInRoom()
        sourceRow.minimumHeight = ((if (inRoom) 38 else 42) * density).toInt()
        sourceRow.setPadding((16 * density).toInt(), ((if (inRoom) 5 else 6) * density).toInt(), (16 * density).toInt(), ((if (inRoom) 5 else 6) * density).toInt())
        sourceRow.setOnTouchListener { _, event -> detector.onTouchEvent(event); true }
        sourceRow.background = glassRowRipple(density)
        menu.addView(sourceRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        appendListenChatRow(menu, context, popupRef, anchorRef, null, ::toast)

        val expandableRows = mutableListOf<View>()
        val padH = (16 * density).toInt()
        val padV = (6 * density).toInt()
        val rowMinH = (38 * density).toInt()

        fun buildAuxRow(tagValue: String, noun: String, available: Boolean, selected: Boolean, onToggle: (Boolean) -> Unit): View =
            NativeLyricsMenuRowLayout(context, "${if (selected) "隐藏" else "显示"}$noun", autoSizeLabel = false, labelSizePx = null, intrinsicWidth = true).apply {
                tag = tagValue
                minimumWidth = maxWidth
                minimumHeight = rowMinH
                setPadding(padH, padV, padH, padV)
                background = glassRowRipple(density)
                isEnabled = available
                setDimmed(!available)
                alpha = if (available) 1f else 0.34f
                isClickable = available
                isFocusable = available
                setOnClickListener {
                    if (!valid() || !available) return@setOnClickListener
                    onToggle(!selected)
                    popupRef.get()?.dismiss()
                }
            }

        expandableRows += buildAuxRow(
            NativeLyricsAuxiliaryControls.PRONUNCIATION,
            "发音",
            hasPronunciation,
            hasPronunciation && pronunciationSelected,
            onTogglePronunciation,
        )
        expandableRows += buildAuxRow(
            NativeLyricsAuxiliaryControls.TRANSLATION,
            "翻译",
            hasTranslation,
            hasTranslation && translationSelected,
            onToggleTranslation,
        )

        val emphasisRow = NativeLyricsMenuRowLayout(context, "突出：歌词", autoSizeLabel = false, labelSizePx = null, intrinsicWidth = true).apply {
            tag = EMPHASIS_TAG
            minimumWidth = maxWidth
            minimumHeight = rowMinH
            setPadding(padH, padV, padH, padV)
            background = glassRowRipple(density)
            NativeLyricsEmphasisControl.bind(this, app, songId, ::valid) { primary ->
                toast(if (primary) "突出发音" else "突出歌词")
                popupRef.get()?.dismiss()
            }
        }
        expandableRows += emphasisRow

        if (onOpenHostLyricsMenu != null) {
            val hostMenuRow = NativeLyricsMenuRowLayout(context, "AM++ 歌词菜单", autoSizeLabel = false, labelSizePx = null, intrinsicWidth = true).apply {
                minimumWidth = maxWidth
                minimumHeight = rowMinH
                setPadding(padH, padV, padH, padV)
                background = glassRowRipple(density)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popupRef.get()?.dismiss()
                    onOpenHostLyricsMenu()
                }
            }
            expandableRows += hostMenuRow
        }

        expandableRows.forEach { it.visibility = View.GONE }
        expandedMenus[menu] = false

        val splitRow = buildSplitActionsRow(
            context = context,
            labelSizePx = null,
            popupRef = popupRef,
            anchorRef = anchorRef,
            menu = menu,
            openSettings = openSettings,
            toast = ::toast,
        )
        menu.addView(splitRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        expandableRows.forEach { child ->
            menu.addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        menu.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val visibleFrame = android.graphics.Rect()
        decor.getWindowVisibleDisplayFrame(visibleFrame)
        val metrics = context.resources.displayMetrics
        val visibleTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
        val visibleBottom = if (visibleFrame.height() > 0) visibleFrame.bottom else metrics.heightPixels
        val visibleH = (visibleBottom - visibleTop).coerceAtLeast(1)
        val marginH = (12 * density).toInt()
        val gapPx = (8 * density).toInt()
        val maxHeight = if (openAbove) {
            minOf((anchorWindowY - visibleTop - (20 * density).toInt()).coerceAtLeast((120 * density).toInt()),
                (visibleH * 0.68f).toInt().coerceAtLeast((120 * density).toInt()))
        } else {
            (visibleBottom - (anchorWindowY + anchorHeight + gapPx) - (12 * density).toInt())
                .coerceAtLeast((120 * density).toInt())
        }
        val initialHeight = minOf(menu.measuredHeight, maxHeight).coerceAtLeast(1)
        val container = GlassMenuPopupContainer(context, menu, maxHeight, decor).apply {
            tag = MENU_SCROLL_TAG
            preferredAbove = openAbove
            scrollView.isScrollbarFadingEnabled = menu.measuredHeight <= maxHeight
        }
        container.scrollView.addView(
            menu,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        popup.contentView = container
        popup.width = maxWidth
        popup.height = initialHeight
        popup.setOnDismissListener {
            if (activeStandalonePopup?.get() === popup) activeStandalonePopup = null
            expandedMenus.remove(menu)
            menus.remove(menu)
        }

        val screenW = metrics.widthPixels
        val popupX = (if (alignEnd) anchorWindowX + anchorWidth - maxWidth else anchorWindowX)
            .coerceIn(marginH, (screenW - maxWidth - marginH).coerceAtLeast(marginH))
        val popupY = if (openAbove) {
            (anchorWindowY - initialHeight - gapPx).coerceAtLeast(visibleTop + (20 * density).toInt())
        } else {
            (anchorWindowY + anchorHeight + gapPx).coerceAtMost((visibleBottom - initialHeight - (12 * density).toInt()).coerceAtLeast(visibleTop))
        }
        activeStandalonePopup = WeakReference(popup)
        popup.showAtLocation(decor, Gravity.TOP or Gravity.START, popupX, popupY)
    }

    private fun findActivity(context: Context): Activity? {
        var current = context
        repeat(16) {
            if (current is Activity) return current
            val next = (current as? ContextWrapper)?.baseContext ?: return null
            if (next === current) return null
            current = next
        }
        return null
    }
}
