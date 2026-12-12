package dev.kifranei.ampp.media

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * AutoMix UI 按钮注入（iOS 风格）。
 *
 * 在播放队列（Up Next）页面顶部按钮行，洗牌/重复/自动播放按钮旁边注入 AutoMix 胶囊按钮。
 * 样式对照 iOS：胶囊形圆角背景 + ∞ 图标（无文字），选中时白底黑字高亮。
 *
 * 关键：优先精确定位包含 `button_repeat` 的队列控制行，避免误匹配歌单/专辑页上的
 * 双按钮 `button_group_play_shuffle`，也不依赖屏幕 Y 坐标（折叠或动画中同样有效）。
 */
internal object AutoTransitionUi {
    private const val TAG_MARKER = "ampp_automix_button"
    private val main = Handler(Looper.getMainLooper())
    private val pillRefs = java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<AutoMixPillView>>()
    private val pendingInjects = java.util.WeakHashMap<View, Runnable>()
    private val rowWatchers = java.util.WeakHashMap<View, QueueRowWatcher>()
    private val containerLayoutListeners = java.util.WeakHashMap<ViewGroup, View.OnLayoutChangeListener>()
    @Volatile private var lastContainerMissLogMs = 0L
    @Volatile var enabled = false
    @Volatile var showButton = true
    @Volatile private var lastPackageName = "com.apple.android.music"
    var onToggle: ((Boolean) -> Unit)? = null

    private class QueueRowWatcher(
        private val root: View,
        private val packageName: String,
    ) : ViewTreeObserver.OnGlobalLayoutListener, View.OnAttachStateChangeListener {
        private var cachedPill = java.lang.ref.WeakReference<AutoMixPillView>(null)
        private var listeningLayout = false

        fun updatePill(pill: AutoMixPillView?) {
            cachedPill = java.lang.ref.WeakReference(pill)
        }

        fun attach() {
            root.addOnAttachStateChangeListener(this)
            if (root.isAttachedToWindow) ensureGlobalLayout()
        }

        fun detach() {
            root.removeOnAttachStateChangeListener(this)
            removeGlobalLayout()
            cachedPill.clear()
        }

        private fun ensureGlobalLayout() {
            if (!listeningLayout && root.viewTreeObserver.isAlive) {
                root.viewTreeObserver.addOnGlobalLayoutListener(this)
                listeningLayout = true
            }
        }

        private fun removeGlobalLayout() {
            if (listeningLayout) {
                if (root.viewTreeObserver.isAlive) {
                    root.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
                listeningLayout = false
            }
        }

        override fun onViewAttachedToWindow(v: View) {
            ensureGlobalLayout()
            scheduleInject(root, packageName, fromQueueFragment = true)
        }

        override fun onViewDetachedFromWindow(v: View) {
            removeGlobalLayout()
        }

        override fun onGlobalLayout() {
            val pill = cachedPill.get()
            val expectedVisibility = if (showButton) View.VISIBLE else View.GONE
            val parent = pill?.parent as? ViewGroup
            if (pill != null && pill.isAttachedToWindow && parent != null && parent.isAttachedToWindow &&
                pill.visibility == expectedVisibility && (!showButton || (pill.width > 0 && pill.height > 0))
            ) {
                return
            }
            scheduleInjectIfIdle(root, packageName, fromQueueFragment = true)
        }
    }

    fun syncEnabled(newState: Boolean) {
        enabled = newState
        main.post {
            pillRefs.removeAll { it.get() == null }
            for (ref in pillRefs) {
                ref.get()?.active = newState
            }
        }
    }

    fun syncVisible(visible: Boolean) {
        showButton = visible
        main.post {
            pillRefs.removeAll { it.get() == null }
            for (ref in pillRefs) {
                ref.get()?.let { pill ->
                    pill.visibility = if (visible) View.VISIBLE else View.GONE
                    (pill.parent as? LinearLayout)?.let { container -> syncPillLayout(container, pill, null) }
                }
            }
            if (visible) {
                injectIntoActiveWindows(lastPackageName)
            }
        }
    }

    fun install(scope: PluginScope, context: Context, packageName: String): Boolean {
        lastPackageName = packageName
        scope.onClose {
            main.post {
                for (runnable in pendingInjects.values) main.removeCallbacks(runnable)
                pendingInjects.clear()
                for (watcher in rowWatchers.values) watcher.detach()
                rowWatchers.clear()
                for ((container, listener) in containerLayoutListeners) {
                    container.removeOnLayoutChangeListener(listener)
                }
                containerLayoutListeners.clear()
            }
        }
        return try {
            val fragmentCls = Class.forName("com.apple.android.music.player.fragment.NewPlayerQueueViewFragment", false, context.classLoader)
            val onViewCreated = fragmentCls.getMethod("onViewCreated", View::class.java, Bundle::class.java)
            MediaRuntime.observeMethod(onViewCreated, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val view = param.args[0] as? View ?: return
                    watchQueueRoot(view, packageName)
                    scheduleInject(view, packageName, fromQueueFragment = true)
                }
            }, scope)
            for (lifecycleName in listOf("onStart", "onResume")) {
                runCatching {
                    val m = fragmentCls.getMethod(lifecycleName)
                    MediaRuntime.observeMethod(m, object : PluginMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            val frag = param.thisObject ?: return
                            val view = runCatching { frag.javaClass.getMethod("getView").invoke(frag) as? View }.getOrNull() ?: return
                            watchQueueRoot(view, packageName)
                            scheduleInject(view, packageName, fromQueueFragment = true)
                        }
                    }, scope)
                }
            }
            runCatching {
                val onHidden = fragmentCls.getMethod("onHiddenChanged", Boolean::class.javaPrimitiveType)
                MediaRuntime.observeMethod(onHidden, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || param.args.getOrNull(0) == true) return
                        val frag = param.thisObject ?: return
                        val view = runCatching { frag.javaClass.getMethod("getView").invoke(frag) as? View }.getOrNull() ?: return
                        watchQueueRoot(view, packageName)
                        scheduleInject(view, packageName, fromQueueFragment = true)
                    }
                }, scope)
            }
            runCatching {
                @Suppress("DEPRECATION")
                val setVisibleHint = fragmentCls.getMethod("setUserVisibleHint", Boolean::class.javaPrimitiveType)
                MediaRuntime.observeMethod(setVisibleHint, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || param.args.getOrNull(0) != true) return
                        val frag = param.thisObject ?: return
                        val view = runCatching { frag.javaClass.getMethod("getView").invoke(frag) as? View }.getOrNull() ?: return
                        watchQueueRoot(view, packageName)
                        scheduleInject(view, packageName, fromQueueFragment = true)
                    }
                }, scope)
            }
            main.post { injectIntoActiveWindows(packageName) }
            runCatching {
                val playerCls = Class.forName("com.apple.android.music.player.fragment.PlayerMainFragment", false, context.classLoader)
                val create = playerCls.getMethod("onCreateView", android.view.LayoutInflater::class.java, ViewGroup::class.java, Bundle::class.java)
                MediaRuntime.observeMethod(create, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val root = param.result as? View ?: return
                        main.post { injectPlayerButton(root, packageName) }
                    }
                }, scope)
            }
            true
        } catch (e: Throwable) {
            FileLogger.log("UI install failed: ${e}")
            false
        }
    }

    private fun watchQueueRoot(root: View, packageName: String) {
        if (rowWatchers.containsKey(root)) return
        val watcher = QueueRowWatcher(root, packageName)
        rowWatchers[root] = watcher
        watcher.attach()
    }

    private fun injectIntoActiveWindows(packageName: String) {
        runCatching {
            val wmgCls = Class.forName("android.view.WindowManagerGlobal")
            val wmg = wmgCls.getMethod("getInstance").invoke(null) ?: return
            val field = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }
            val views = (field.get(wmg) as? List<*>)?.toList().orEmpty()
            for (v in views) {
                val root = v as? View ?: continue
                injectButton(root, packageName, fromQueueFragment = false)
            }
        }
    }

    private fun scheduleInjectIfIdle(root: View, packageName: String, fromQueueFragment: Boolean) {
        if (pendingInjects.containsKey(root)) return
        val task = Runnable {
            pendingInjects.remove(root)
            injectButton(root, packageName, fromQueueFragment)
        }
        pendingInjects[root] = task
        main.postDelayed(task, 80L)
    }

    /** Queue pages often exist before the 3-button row is laid out; retry until it is ready. */
    private fun scheduleInject(root: View, packageName: String, fromQueueFragment: Boolean = true, attempt: Int = 0) {
        pendingInjects.remove(root)?.let { main.removeCallbacks(it) }
        val task = Runnable {
            pendingInjects.remove(root)
            if (!injectButton(root, packageName, fromQueueFragment) && attempt < 20) {
                scheduleInject(root, packageName, fromQueueFragment, attempt + 1)
            }
        }
        pendingInjects[root] = task
        main.postDelayed(task, if (attempt == 0) 0L else 120L)
    }

    private fun nonMarkerChildren(group: ViewGroup): List<View> =
        (0 until group.childCount).map { group.getChildAt(it) }.filter { it.tag != TAG_MARKER }

    private fun anchorFromRow(group: ViewGroup): View? {
        val children = nonMarkerChildren(group)
        return children.lastOrNull { it.visibility == View.VISIBLE } ?: children.lastOrNull()
    }

    private fun containsAnyId(view: View, ids: IntArray): Boolean {
        val id = view.id
        if (id != View.NO_ID) {
            for (target in ids) {
                if (target != 0 && id == target) return true
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsAnyId(view.getChildAt(i), ids)) return true
            }
        }
        return false
    }

    private fun collectById(root: View, targetId: Int, out: MutableList<View>) {
        if (targetId == 0) return
        if (root.id == targetId) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectById(root.getChildAt(i), targetId, out)
            }
        }
    }

    /**
     * Resolves the real queue-mode LinearLayout row (`shuffle / repeat / autoplay`),
     * explicitly skipping the 2-button album/playlist `button_group_play_shuffle` row.
     */
    internal fun findQueueModeRow(
        root: View,
        packageName: String,
        fromQueueFragment: Boolean,
    ): Pair<ViewGroup, View?>? {
        val res = root.context.resources
        val groupId = res.getIdentifier("button_group_play_shuffle", "id", packageName)
        val repeatBtnId = res.getIdentifier("button_repeat", "id", packageName)
        val repeatId = res.getIdentifier("repeat_mode_indicator", "id", packageName)
        val shuffleBadgeId = res.getIdentifier("shuffle_repeat_badge", "id", packageName)
        val autoplayId = res.getIdentifier("button_autoplay", "id", packageName)

        fun isValidQueueLinearRow(view: View?): LinearLayout? {
            val row = view as? LinearLayout ?: return null
            if (row.orientation != LinearLayout.HORIZONTAL) return null
            return if (nonMarkerChildren(row).size >= 2) row else null
        }

        // Priority 1: Parent LinearLayout of `button_repeat` (unique to queue screen, never in album header).
        if (repeatBtnId != 0) {
            val repeatCandidates = ArrayList<View>(2)
            collectById(root, repeatBtnId, repeatCandidates)
            val preferred = repeatCandidates
                .mapNotNull { btn -> isValidQueueLinearRow(btn.parent as? View) }
                .sortedByDescending { row -> (if (row.isAttachedToWindow) 2 else 0) + (if (row.isShown) 1 else 0) }
                .firstOrNull()
            if (preferred != null) return preferred to anchorFromRow(preferred)
        }

        // Priority 2: Any `button_group_play_shuffle` that looks like the 3-button queue row.
        if (groupId != 0) {
            val queueIndicators = intArrayOf(repeatBtnId, repeatId, shuffleBadgeId, autoplayId)
            val groups = ArrayList<View>(4)
            collectById(root, groupId, groups)
            val preferred = groups
                .mapNotNull { isValidQueueLinearRow(it) }
                .filter { row ->
                    nonMarkerChildren(row).size >= 3 || containsAnyId(row, queueIndicators)
                }
                .sortedByDescending { row -> (if (row.isAttachedToWindow) 2 else 0) + (if (row.isShown) 1 else 0) }
                .firstOrNull()
            if (preferred != null) return preferred to anchorFromRow(preferred)
        }

        // Priority 3: Generic MaterialCardView/button_off scan restricted to the Queue Fragment subtree.
        if (fromQueueFragment) {
            val fallbackRow = findNativeButtonRow(root, packageName)
            if (fallbackRow is LinearLayout) {
                return fallbackRow to anchorFromRow(fallbackRow)
            }
        }
        return null
    }

    internal fun injectButton(root: View, packageName: String, fromQueueFragment: Boolean = false): Boolean {
        val resolved = findQueueModeRow(root, packageName, fromQueueFragment)
        if (resolved == null) {
            if (fromQueueFragment) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastContainerMissLogMs > 15_000L) {
                    lastContainerMissLogMs = now
                    FileLogger.log("UI container not found/invalid in queue root (${root.javaClass.simpleName})")
                }
            }
            return false
        }
        val (container, anchor) = resolved
        if (container !is LinearLayout) return false

        val existingInRow = (0 until container.childCount)
            .map { container.getChildAt(it) }
            .firstOrNull { it.tag == TAG_MARKER }
        if (existingInRow is AutoMixPillView) {
            existingInRow.active = enabled
            existingInRow.visibility = if (showButton) View.VISIBLE else View.GONE
            if (pillRefs.none { it.get() === existingInRow }) {
                pillRefs.removeAll { it.get() == null }
                pillRefs.add(java.lang.ref.WeakReference(existingInRow))
            }
            syncPillLayout(container, existingInRow, anchor)
            attachContainerLayoutListener(container, existingInRow)
            rowWatchers[root]?.updatePill(existingInRow)
            return true
        }
        existingInRow?.let { container.removeView(it) }

        if (fromQueueFragment) {
            // Remove any misplaced marker in this fragment before inserting into the real queue row.
            val stray = root.findViewWithTag<View>(TAG_MARKER)
            if (stray != null && stray.parent !== container) {
                (stray.parent as? ViewGroup)?.removeView(stray)
            }
        }

        val context = container.context
        // 开启态用高对比白底黑标，关闭态用柔和半透玻璃底白标，避免与宿主状态采样反色
        val activeBg = Color.argb(235, 255, 255, 255)
        val inactiveBg = Color.argb(42, 255, 255, 255)
        val activeIcon = Color.rgb(20, 20, 20)
        val inactiveIcon = Color.argb(235, 255, 255, 255)
        FileLogger.log("UI pill colors activeBg=$activeBg inactiveBg=$inactiveBg activeIcon=$activeIcon inactiveIcon=$inactiveIcon show=$showButton enabled=$enabled")
        val pill = AutoMixPillView(context).apply {
            tag = TAG_MARKER
            setNativeColors(activeBg, inactiveBg)
            setNativeIcons(activeIcon, inactiveIcon)
            active = enabled
            visibility = if (showButton) View.VISIBLE else View.GONE
            minimumHeight = 0
            setOnClickListener {
                enabled = !enabled
                syncEnabled(enabled)
                onToggle?.invoke(enabled)
            }
        }
        pillRefs.removeAll { it.get() == null }
        pillRefs.add(java.lang.ref.WeakReference(pill))
        syncPillLayout(container, pill, anchor)
        attachContainerLayoutListener(container, pill)

        // 插入到洗牌/重复/自动播放按钮后面
        val index = if (anchor != null) container.indexOfChild(anchor) else -1
        if (index >= 0) container.addView(pill, index + 1) else container.addView(pill)
        container.post { syncPillLayout(container, pill, anchor) }
        rowWatchers[root]?.updatePill(pill)
        FileLogger.log("UI button injected into ${container.javaClass.simpleName} after ${anchor?.javaClass?.simpleName}")
        return true
    }

    private fun attachContainerLayoutListener(container: ViewGroup, pill: AutoMixPillView) {
        if (containerLayoutListeners.containsKey(container)) return
        val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val linear = v as? LinearLayout ?: return@OnLayoutChangeListener
            if (pill.parent !== linear) return@OnLayoutChangeListener
            syncPillLayout(linear, pill, anchorFromRow(linear))
        }
        containerLayoutListeners[container] = listener
        container.addOnLayoutChangeListener(listener)
    }

    private fun syncPillLayout(container: LinearLayout, pill: AutoMixPillView, fallbackAnchor: View?) {
        val density = container.resources.displayMetrics.density
        val defaultMarginStart = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 12f, container.resources.displayMetrics
        ).toInt()
        val visibleSiblings = nonMarkerChildren(container).filter { it.visibility == View.VISIBLE }
        val lastSibling = visibleSiblings.lastOrNull() ?: fallbackAnchor
        val refSibling = visibleSiblings.lastOrNull { it.height > 0 }
            ?: visibleSiblings.lastOrNull { it.measuredHeight > 0 }
            ?: lastSibling
        val lastLp = lastSibling?.layoutParams as? LinearLayout.LayoutParams
        val refLp = refSibling?.layoutParams as? LinearLayout.LayoutParams
        val measuredGap = if (visibleSiblings.size >= 2) {
            val first = visibleSiblings[0]
            val second = visibleSiblings[1]
            (second.left - first.right).takeIf { it > 0 }
        } else null
        val marginGap = visibleSiblings
            .mapNotNull { it.layoutParams as? LinearLayout.LayoutParams }
            .maxOfOrNull { maxOf(it.marginStart, it.marginEnd) }
            ?.takeIf { it > 0 }
        val targetHeight = refSibling?.height?.takeIf { it > 0 }
            ?: refSibling?.measuredHeight?.takeIf { it > 0 }
            ?: refLp?.height?.takeIf { it > 0 }
            ?: (40f * density).toInt()
        val targetStart = lastLp?.marginStart?.takeIf { it > 0 } ?: measuredGap ?: marginGap ?: defaultMarginStart
        val targetEnd = lastLp?.marginEnd ?: 0
        val targetTop = lastLp?.topMargin ?: 0
        val targetBottom = lastLp?.bottomMargin ?: 0
        val targetGravity = lastLp?.gravity ?: android.view.Gravity.CENTER_VERTICAL

        val current = pill.layoutParams as? LinearLayout.LayoutParams
        if (current != null &&
            current.width == 0 &&
            current.weight == 1f &&
            current.height == targetHeight &&
            current.marginStart == targetStart &&
            current.marginEnd == targetEnd &&
            current.topMargin == targetTop &&
            current.bottomMargin == targetBottom &&
            current.gravity == targetGravity
        ) {
            return
        }
        val next = (current ?: LinearLayout.LayoutParams(0, targetHeight, 1f)).apply {
            width = 0
            weight = 1f
            height = targetHeight
            marginStart = targetStart
            marginEnd = targetEnd
            topMargin = targetTop
            bottomMargin = targetBottom
            gravity = targetGravity
        }
        pill.layoutParams = next
    }

    private fun injectPlayerButton(root: View, packageName: String) {
        return
        if (root.findViewWithTag<View>(PLAYER_TAG) != null) return
        val context = root.context
        val dp = { v: Int -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt() }
        val containerId = context.resources.getIdentifier("player_container", "id", packageName)
        val parent = (if (containerId != 0) root.findViewById<ViewGroup>(containerId) else null)
            ?: (root as? ViewGroup) ?: return
        val button = AutoMixIconView(context).apply {
            tag = PLAYER_TAG
            active = enabled
            setOnClickListener {
                enabled = !enabled
                active = enabled
                    onToggle?.invoke(enabled)
            }
        }
        parent.addView(button, ViewGroup.LayoutParams(dp(42), dp(42)))
        button.post {
            button.x = (parent.width - dp(58)).toFloat()
            button.y = dp(14).toFloat()
        }
        FileLogger.log("UI player button injected into ${parent.javaClass.simpleName}")
    }

    private const val PLAYER_TAG = "ampp_automix_player_button"

    /** 找包含 3 个 MaterialCardView 按钮的原生按钮行。 */
    private fun findNativeButtonRow(root: View, packageName: String): ViewGroup? {
        if (root is ViewGroup) {
            if (root is LinearLayout && root.orientation == LinearLayout.HORIZONTAL && nonMarkerChildren(root).size >= 3) {
                var cards = 0
                val buttonOffId = root.context.resources.getIdentifier("button_off", "id", packageName)
                for (child in nonMarkerChildren(root)) {
                    if (child.javaClass.name.contains("MaterialCardView") ||
                        (buttonOffId != 0 && child.findViewById<View>(buttonOffId) != null)
                    ) cards++
                }
                if (cards >= 3) return root
            }
            for (i in 0 until root.childCount) {
                findNativeButtonRow(root.getChildAt(i), packageName)?.let { return it }
            }
        }
        return null
    }

    /** 找页面上部、包含 ≥2 个 ImageView 的横向按钮行 */
    private fun findTopButtonBar(root: View, maxY: Int): ViewGroup? {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                if (child is LinearLayout && child.orientation == LinearLayout.HORIZONTAL) {
                    var imgCount = 0
                    for (j in 0 until child.childCount) {
                        if (child.getChildAt(j) is android.widget.ImageView) imgCount++
                    }
                    if (imgCount >= 3) {
                        val loc = IntArray(2)
                        child.getLocationOnScreen(loc)
                        if (loc[1] < maxY) return child
                    }
                }
                val found = findTopButtonBar(child, maxY)
                if (found != null) return found
            }
        }
        return null
    }

    private fun updatePill(pill: TextView) {
        val bg = pill.background as? GradientDrawable
        bg?.setColor(if (enabled) Color.WHITE else Color.parseColor("#1EFFFFFF"))
        pill.setTextColor(if (enabled) Color.BLACK else Color.WHITE)
        pill.invalidate()
    }

}

/** 与洗牌/循环/自动播放同排的胶囊按钮，按宿主 vibrancy 材质绘制双环 AutoMix 图标。 */
internal class AutoMixPillView(context: Context) : View(context) {
    private val pillPath = Path()
    private val pillRect = RectF()
    private val offBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(24, 255, 255, 255)
        if (Build.VERSION.SDK_INT >= 29) blendMode = BlendMode.PLUS
    }
    private val activeLayerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        alpha = 128
        if (Build.VERSION.SDK_INT >= 29) blendMode = BlendMode.PLUS
    }
    private val activeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val knockoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    private val offIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    var active: Boolean = false
        set(value) { field = value; invalidate() }
    private var activeColor = Color.parseColor("#74FFFFFF")
    private var inactiveColor = Color.parseColor("#15FFFFFF")
    private var nativeIcon = Color.BLACK
    private var activeIconColor = Color.BLACK
    private var inactiveIconColor = Color.WHITE
    private var activeDrawable: android.graphics.drawable.Drawable? = null
    private var inactiveDrawable: android.graphics.drawable.Drawable? = null

    fun setNativeColors(activeBg: Int, inactiveBg: Int) {
        activeColor = activeBg; inactiveColor = inactiveBg; invalidate()
    }

    fun setNativeIcons(activeColor: Int, inactiveColor: Int) {
        activeIconColor = activeColor; inactiveIconColor = inactiveColor; invalidate()
    }

    fun setNativeIcon(color: Int) { nativeIcon = color; invalidate() }
    fun setNativeBackgrounds(active: android.graphics.drawable.Drawable?, inactive: android.graphics.drawable.Drawable?) {
        activeDrawable = active; inactiveDrawable = inactive; invalidate()
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        super.dispatchSetPressed(pressed)
        alpha = if (pressed) 0.72f else 1f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val defaultW = (48f * density).toInt()
        val defaultH = (40f * density).toInt()
        val w = resolveSize(defaultW, widthMeasureSpec)
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            resolveSize(defaultH, heightMeasureSpec)
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        pillRect.set(0f, 0f, w, h)
        pillPath.reset()
        pillPath.addRoundRect(pillRect, h / 2f, h / 2f, Path.Direction.CW)

        val r = h * 0.20f
        val cy = h / 2f
        val cx = w / 2f
        val c1 = cx - r * 0.55f
        val c2 = cx + r * 0.55f
        val leftStroke = r * 0.22f
        val donutR = r * 0.69f
        val donutStroke = r * 0.62f

        if (active) {
            val saved = canvas.saveLayer(0f, 0f, w, h, activeLayerPaint)
            canvas.drawPath(pillPath, activeFillPaint)
            // 左圆：细描边镂空；右圆：粗甜甜圈镂空，直接透出宿主背景
            knockoutPaint.alpha = 155
            knockoutPaint.strokeWidth = leftStroke
            canvas.drawCircle(c1, cy, r, knockoutPaint)
            knockoutPaint.alpha = 255
            knockoutPaint.strokeWidth = donutStroke
            canvas.drawCircle(c2, cy, donutR, knockoutPaint)
            canvas.restoreToCount(saved)
        } else {
            canvas.drawPath(pillPath, offBgPaint)
            offIconPaint.color = Color.argb(155, 255, 255, 255)
            offIconPaint.strokeWidth = leftStroke
            canvas.drawCircle(c1, cy, r, offIconPaint)
            offIconPaint.color = Color.argb(242, 255, 255, 255)
            offIconPaint.strokeWidth = donutStroke
            canvas.drawCircle(c2, cy, donutR, offIconPaint)
        }
    }
}

/** 原生按钮里的双环 AutoMix 图标。 */
internal class AutoMixIconDrawable(context: Context) : android.graphics.drawable.Drawable() {
    private val density = context.resources.displayMetrics.density
    override fun getIntrinsicWidth(): Int = (30 * density).toInt()
    override fun getIntrinsicHeight(): Int = (18 * density).toInt()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * context.resources.displayMetrics.density
    }
    private val lensFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    var active: Boolean = false
        set(value) { field = value; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val h = b.height().toFloat(); val w = b.width().toFloat()
        val r = h * 0.20f; val cy = b.exactCenterY().toFloat(); val cx = b.exactCenterX().toFloat()
        val c1 = cx - r * 0.70f; val c2 = cx + r * 0.70f
        val a = (c2 - c1) / 2f
        val hh = kotlin.math.sqrt((r * r - a * a).coerceAtLeast(0f))
        val angle = Math.toDegrees(kotlin.math.atan2(hh, a).toDouble()).toFloat()
        val color = if (active) Color.BLACK else Color.WHITE
        val lens = android.graphics.Path()
        lens.arcTo(RectF(c1 - r, cy - r, c1 + r, cy + r), -angle, 2 * angle, true)
        lens.arcTo(RectF(c2 - r, cy - r, c2 + r, cy + r), 180f - angle, 2 * angle, true)
        lens.close()
        lensFill.color = color; canvas.drawPath(lens, lensFill)
        stroke.color = color
        canvas.drawCircle(c1, cy, r, stroke); canvas.drawCircle(c2, cy, r, stroke)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** iOS AutoMix 双环图标，玻璃圆底，激活时白底黑环。 */
internal class AutoMixIconView(context: Context) : View(context) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * context.resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    var active: Boolean = false
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = width * 0.18f
        val cy = height / 2f
        val left = width * 0.30f
        val right = width * 0.70f
        fill.color = if (active) Color.WHITE else Color.parseColor("#1EFFFFFF")
        canvas.drawCircle(width / 2f, cy, width / 2f, fill)
        stroke.color = if (active) Color.BLACK else Color.WHITE
        canvas.drawCircle(left, cy, r, stroke)
        canvas.drawCircle(right, cy, r, stroke)
    }
}



