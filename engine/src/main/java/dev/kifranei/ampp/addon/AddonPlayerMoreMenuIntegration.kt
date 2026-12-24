package dev.kifranei.ampp.addon

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.WindowInsets
import android.view.MotionEvent
import kotlin.math.roundToInt
import dev.kifranei.ampp.media.ContentDownloadsIntegration
import dev.kifranei.ampp.media.GlassPopupMotion
import dev.kifranei.ampp.media.IosPlayerMoreMenuView
import dev.kifranei.ampp.media.MenuSurfaceCleanup
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.NativePlayerMoreMenu
import dev.kifranei.ampp.media.PlayerMenuBounds
import dev.kifranei.ampp.media.PlayerMenuInsets
import dev.kifranei.ampp.media.PlayerMenuLayout
import dev.kifranei.ampp.media.PluginGlassHostView
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginProfiles
import dev.kifranei.ampp.media.PluginScope
import dev.kifranei.ampp.media.TargetBuild
import dev.kifranei.ampp.media.TargetCapabilityInstall
import android.widget.FrameLayout
import java.util.IdentityHashMap

/** Present the player's and playlist's native commands in a floating iOS glass menu. */
internal class AddonPlayerMoreMenuIntegration(
    private val build: TargetBuild,
    private val downloadsProvider: () -> ContentDownloadsIntegration? = { null },
    private val mode: Mode = Mode.BOTH,
) {
    private object TouchAnchor {
        @Volatile var y: Int = -1
    }

    @Volatile private var activeScope: PluginScope? = null

    fun close() {
        activeScope?.close()
        activeScope = null
    }

    enum class Mode { BOTH, PLAYER_ONLY, PLAYLIST_ONLY }
    private data class OwnerEntry(val dialog: Dialog, val isPlaylist: Boolean)

    fun install(): TargetCapabilityInstall {
        if (Build.VERSION.SDK_INT < 33) return TargetCapabilityInstall.Unsupported("完整玻璃折射需要 Android 13+")
        val names = PluginProfiles.find(build.packageName, build.versionName, build.versionCode)
            ?.document?.optJSONObject("playerMoreMenu")
            ?: return TargetCapabilityInstall.Unsupported("No verified player-menu contract for ${build.displayName}")
        val create = PluginProfiles.method("more-dialog-create")
        val destroy = PluginProfiles.method("more-dialog-destroy")
        val controller = PluginProfiles.field("more-dialog-controller")
        val playerMethod = PluginProfiles.method("player-action-sheet-method")
        val player = playerMethod.declaringClass
        val dialogType = PluginProfiles.type(names.getString("dialogClass"))
        val scope = PluginScope()
        activeScope = scope
        val owners = IdentityHashMap<Any, OwnerEntry>()
        val pendingActionSheets = IdentityHashMap<Dialog, Any>()
        val surfaces = IdentityHashMap<Dialog, Surface>()
        val bypass = ThreadLocal<Dialog?>()
        val dismissBypass = ThreadLocal<Dialog?>()
        fun nativeShow(dialog: Dialog) {
            bypass.set(dialog)
            try { dialog.show() } finally { bypass.remove() }
        }
        try {
            @Suppress("DEPRECATION")
            runCatching {
                val dispatch = Activity::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                check(MediaRuntime.observeMethod(dispatch, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val event = param.args.getOrNull(0) as? MotionEvent ?: return
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                            TouchAnchor.y = event.rawY.roundToInt()
                        }
                    }
                }, scope))
            }
            check(MediaRuntime.observeMethod(create, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val owner = param.thisObject ?: return
                    val dialog = param.result as? Dialog ?: return
                    if (!dialogType.isInstance(dialog)) return
                    if (mode != Mode.PLAYLIST_ONLY && player.isInstance(controller.get(owner))) {
                        owners[owner] = OwnerEntry(dialog, isPlaylist = false)
                    } else if (mode != Mode.PLAYER_ONLY) {
                        // 1631 uses several ActionSheetDialogFragment subclasses (song, album,
                        // playlist). An exact class-name test left those sheets as native white
                        // dialogs; every dialog created through onCreateDialog is an action sheet.
                        pendingActionSheets[dialog] = owner
                    }
                }
            }, scope))
            check(MediaRuntime.hookMethod(Dialog::class.java.getDeclaredMethod("show"), object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val dialog = param.thisObject as? Dialog ?: return
                    if (bypass.get() === dialog || dialog.isShowing) return
                    var entryMatch = owners.entries.firstOrNull { it.value.dialog === dialog }
                    if (entryMatch == null) {
                        val pendingOwner = pendingActionSheets.remove(dialog) ?: return
                        // The per-item contract filter silently rejected both the song and the
                        // album action sheets on 7.1.0-beta/1631 because its three obfuscated
                        // field contracts were renamed. The native rows are read straight from
                        // the dialog's list view, so the extra class test is not needed to render.
                        owners[pendingOwner] = OwnerEntry(dialog, isPlaylist = true)
                        entryMatch = owners.entries.firstOrNull { it.value.dialog === dialog } ?: return
                    }
                    surfaces[dialog]?.let { param.result = null; return }
                    val activity = activity(dialog.context) ?: return
                    if (activity.isFinishing || activity.isDestroyed) return
                    val listId = activity.resources.getIdentifier(names.getString("listId"), "id", build.packageName)
                    val coordinatorId = activity.resources.getIdentifier(names.getString("coordinatorId"), "id", build.packageName)
                    val list = dialog.findViewById<ViewGroup>(listId) ?: return
                    val container = list.parent as? ViewGroup ?: return
                    if (container.id != coordinatorId) return
                    if (dialog.window == null) return
                    val owner = entryMatch.key
                    val isPlaylist = entryMatch.value.isPlaylist
                    val surface = runCatching { Surface(activity, dialog, owner, list, container, isPlaylist, downloadsProvider) }
                        .onFailure { MediaRuntime.log("player_more_glass: preparation failed", it) }.getOrNull() ?: return
                    surfaces[dialog] = surface
                    try {
                        surface.capture { ready ->
                            if (surface.closed || !scope.isActive || owners[owner]?.dialog !== dialog || activity.isDestroyed || activity.isFinishing) {
                                surface.close(); surfaces.remove(dialog); return@capture
                            }
                            if (!ready) {
                                surface.close(); surfaces.remove(dialog)
                                nativeShow(dialog)
                                return@capture
                            }
                            runCatching {
                                surface.mount()
                                nativeShow(dialog)
                                                }.onFailure {
                                surface.close(); surfaces.remove(dialog)
                                MediaRuntime.log("player_more_glass: native fallback", it)
                                nativeShow(dialog)
                            }
                        }
                        param.result = null
                    } catch (error: Throwable) {
                        surface.close(); surfaces.remove(dialog)
                        MediaRuntime.log("player_more_glass: capture failed", error)
                    }
                }
            }, scope))
            check(MediaRuntime.hookMethod(Dialog::class.java.getDeclaredMethod("dismiss"), object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val dialog = param.thisObject as? Dialog ?: return
                    if (dismissBypass.get() === dialog) return
                    val surface = surfaces[dialog] ?: return
                    if (!surface.canAnimateDismiss()) return
                    param.result = null
                    surface.animateDismiss {
                        dismissBypass.set(dialog)
                        try {
                            if (dialog.isShowing) dialog.dismiss()
                        } finally {
                            dismissBypass.remove()
                        }
                    }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val dialog = param.thisObject as? Dialog ?: return
                    if (surfaces[dialog]?.isDismissing == true && dialog.isShowing) return
                    surfaces.remove(dialog)?.close()
                    pendingActionSheets.remove(dialog)
                }
            }, scope))
            check(MediaRuntime.observeMethod(destroy, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val owner = param.thisObject ?: return
                    pendingActionSheets.entries.removeAll { it.value === owner }
                    val entry = owners.remove(owner) ?: return
                    surfaces.remove(entry.dialog)?.close()
                }
            }, scope))
            scope.onClose {
                surfaces.values.toList().forEach(Surface::close)
                surfaces.clear(); owners.clear(); pendingActionSheets.clear(); bypass.remove(); dismissBypass.remove()
            }
            scope.activate()
            return TargetCapabilityInstall.Active("Player & playlist commands in floating iOS glass menu installed")
        } catch (error: Throwable) { scope.close(); throw error }
    }

    @android.annotation.TargetApi(33)
    private class Surface(
        private val activity: Activity,
        private val dialog: Dialog,
        owner: Any,
        list: ViewGroup,
        private val container: ViewGroup,
        private val isPlaylist: Boolean,
        downloadsProvider: () -> ContentDownloadsIntegration?,
    ) : AutoCloseable {
        val closed: Boolean get() = cleanup.closed
        // Freeze the touch that opened this menu so later scrolling cannot move it.
        private val openAnchorY = TouchAnchor.y
        private val main = Handler(Looper.getMainLooper())
        private val window = checkNotNull(dialog.window)
        private val attributes = WindowManager.LayoutParams().apply { copyFrom(window.attributes) }
        private val windowBackground = window.decorView.background
        private val visibility = container.visibility
        private val content = checkNotNull(window.decorView.findViewById<ViewGroup>(android.R.id.content))
        // Apple Music's player chrome is dark even when the system reports light theme.
        // Keep white ink and dark separators for this menu regardless of system uiMode.
        private val dark = true
        private val native = NativePlayerMoreMenu(activity, owner, list, isPlaylist, false, downloadsProvider) { dialog.dismiss() }
        // The add-on menu intentionally omits the playlist/song context header
        // ("安静 / 周杰伦") so the glass panel starts directly with the action shortcuts.
        private val headerInfo: Pair<String, String?>? = null
        private val scrim = ColorDrawable(Color.BLACK).apply { alpha = 0 }
        private val root = FrameLayout(activity).apply {
            background = scrim
            setOnClickListener { dialog.cancel() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val card = FrameLayout(activity).apply {
            isClickable = true
            elevation = 18f * resources.displayMetrics.density
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = 28f * resources.displayMetrics.density }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 28f * view.resources.displayMetrics.density)
                    outline.alpha = .35f
                }
            }
            clipToOutline = true
        }
        private val motion = GlassPopupMotion.Controller(GlassPopupMotion.Style.TOP_RIGHT_MENU, card, scrim, 31)
        private val hidden = FrameLayout(activity).apply { visibility = View.INVISIBLE }
        private val glass = PluginGlassHostView(MediaRuntime.glassContext(activity), 0).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = false; isFocusable = false
        }
        private val backdrop = AddonDialogWindowBackdrop(activity, glass, live = true)
        private val menu = IosPlayerMoreMenuView(activity, dark, isPlaylist) { entry, view ->
            if (!closed && !motion.isDismissing && entry.enabled) runCatching { entry.perform(view) }
                .onFailure { MediaRuntime.log("player_more_glass: native command failed", it) }
        }
        private var tree: ViewTreeObserver? = null
        private var mounted = false
        private var contentHeight = 0
        private var measuredMenuWidth = 0
        private var measuredSignature: List<List<Any?>> = emptyList()
        private val position = IntArray(2)
        private val windowPosition = IntArray(2)
        private val preDraw = ViewTreeObserver.OnPreDrawListener { layout(); true }
        private val update = object : Runnable {
            override fun run() {
                if (closed || !root.isAttachedToWindow) return
                runCatching {
                    menu.update(native.entries(), headerInfo?.first, headerInfo?.second)
                    compactMenuSpacing(menu)
                    tintDestructiveRows(menu)
                }
                    .onFailure { MediaRuntime.log("player_more_glass: native menu refresh failed", it) }
                root.postDelayed(this, 500L)
            }
        }
        private val attached = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                tree = root.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
                root.post(update)
            }
            override fun onViewDetachedFromWindow(view: View) { cleanup.close(insideWindowDetach = true) }
        }
        private val cleanup: MenuSurfaceCleanup = MenuSurfaceCleanup(
            // Use the main Handler: View.post can remain queued on a detached view.
            defer = { action -> main.post { action() } },
            stop = {
                motion.cancel()
                root.removeCallbacks(update)
                root.removeOnAttachStateChangeListener(attached)
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw); tree = null
                backdrop.close()
            },
            restore = {
                container.visibility = visibility
                if (mounted) (root.parent as? ViewGroup)?.removeView(root)
                window.setBackgroundDrawable(windowBackground)
                window.attributes = attributes
            },
        )
        val isDismissing: Boolean get() = motion.isDismissing
        fun canAnimateDismiss(): Boolean =
            mounted && !closed && card.isAttachedToWindow && !activity.isFinishing &&
                !activity.isDestroyed && ValueAnimator.areAnimatorsEnabled()
        fun animateDismiss(onComplete: () -> Unit) {
            root.isClickable = false
            card.isClickable = false
            motion.conceal(onComplete)
        }
        init {
            if (!isPlaylist) native.prepareNavigation(hidden)
            menu.update(native.entries(), headerInfo?.first, headerInfo?.second)
            compactMenuSpacing(menu)
            tintDestructiveRows(menu)
            glass.content { AddonGlassPlayerMoreMenu(backdrop, dark) }
            card.addView(glass, FrameLayout.LayoutParams(-1, -1))
            card.addView(menu, FrameLayout.LayoutParams(-1, -1))
            root.addView(hidden, FrameLayout.LayoutParams(0, 0))
            root.addView(card, FrameLayout.LayoutParams(1, 1))
        }
        fun capture(ready: (Boolean) -> Unit) = backdrop.capture(ready)
        fun mount() {
            check(!closed)
            motion.prepareHidden()
            root.addOnAttachStateChangeListener(attached)
            content.addView(root, ViewGroup.LayoutParams(-1, -1))
            mounted = true
            container.visibility = View.INVISIBLE
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setWindowAnimations(0)
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0f)
            window.setLayout(-1, -1)
            window.setGravity(android.view.Gravity.FILL)
        }
        private fun layout() {
            if (closed || !mounted || motion.isDismissing || root.width <= 0 || root.height <= 0) return
            root.getLocationOnScreen(position)
            val decor = root.rootView
            decor.getLocationOnScreen(windowPosition)
            val insets = root.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val safe = PlayerMenuLayout.localInsets(
                PlayerMenuBounds(position[0], position[1], root.width, root.height),
                PlayerMenuBounds(windowPosition[0], windowPosition[1], decor.width, decor.height),
                PlayerMenuInsets(insets?.left ?: 0, insets?.top ?: 0, insets?.right ?: 0, insets?.bottom ?: 0),
            )
            fun bounds(contentHeight: Int) = PlayerMenuLayout.bounds(root.width, root.height,
                root.resources.displayMetrics.density, safe.top, safe.bottom, contentHeight, safe.left, safe.right)
            val width = bounds(1).width
            val changed = measuredMenuWidth != width || measuredSignature != menu.signature
            if (changed) {
                menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                contentHeight = menu.measuredHeight
                measuredMenuWidth = width; measuredSignature = menu.signature
                menu.forceLayout(); card.forceLayout()
            }
            var target = bounds(contentHeight)
            val anchorY = openAnchorY
            if (anchorY >= 0) {
                val density = root.resources.displayMetrics.density
                val gap = (10f * density).roundToInt()
                val anchorLocalY = anchorY - position[1]
                // The album page's top-right ellipsis is already correct with the original
                // TOP_RIGHT_MENU placement. Only row-level song ellipses should follow the touch.
                if (anchorLocalY <= safe.top + (72f * density).roundToInt()) {
                    val paramsForTop = card.layoutParams as FrameLayout.LayoutParams
                    if (paramsForTop.width != target.width || paramsForTop.height != target.height ||
                        paramsForTop.leftMargin != target.left || paramsForTop.topMargin != target.top) {
                        paramsForTop.width = target.width; paramsForTop.height = target.height
                        paramsForTop.leftMargin = target.left; paramsForTop.topMargin = target.top
                        card.layoutParams = paramsForTop
                    }
                    card.layout(target.left, target.top, target.left + target.width, target.top + target.height)
                    backdrop.refreshPosition()
                    motion.revealIfNeeded(target.width, target.height)
                    return
                }
                val maxTop = (root.height - safe.bottom - target.height).coerceAtLeast(safe.top)
                val belowFits = anchorLocalY + gap + target.height <= root.height - safe.bottom
                val desiredTop = if (belowFits) anchorLocalY + gap else anchorLocalY - gap - target.height
                val adjustedTop = desiredTop.coerceIn(safe.top, maxTop)
                // Keep the horizontal edge used by the original menu; only vertical placement
                // follows the tapped ellipsis and flips upward when there is no room below.
                if (adjustedTop != target.top) target = target.copy(top = adjustedTop)
            }
            val params = card.layoutParams as FrameLayout.LayoutParams
            if (params.width != target.width || params.height != target.height || params.leftMargin != target.left || params.topMargin != target.top) {
                params.width = target.width; params.height = target.height
                params.leftMargin = target.left; params.topMargin = target.top
                card.layoutParams = params
            }
            if (changed || card.measuredWidth != target.width || card.measuredHeight != target.height) {
                card.measure(View.MeasureSpec.makeMeasureSpec(target.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(target.height, View.MeasureSpec.EXACTLY))
            }
            card.layout(target.left, target.top, target.left + target.width, target.top + target.height)
            backdrop.refreshPosition()
            motion.revealIfNeeded(target.width, target.height)
        }
        override fun close() = cleanup.close()
    }

    private fun activity(context: Context): Activity? {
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


/**
 * The host IosPlayerMoreMenuView is spaced for a full-height sheet and overflows the floating
 * panel, forcing a scroll for just the last row. Tighten its padding, shortcut height, row
 * heights and divider margins after each build so every command fits without scrolling.
 */
private fun compactMenuSpacing(menu: View) {
    val density = menu.resources.displayMetrics.density
    fun dp(value: Int) = (value * density).roundToInt()
    val scroll = menu as? android.widget.ScrollView ?: return
    val content = scroll.getChildAt(0) as? android.widget.LinearLayout ?: return
    content.setPadding(dp(8), dp(5), dp(8), dp(5))
    for (i in 0 until content.childCount) {
        val section = content.getChildAt(i)
        if (section is android.widget.LinearLayout && section.orientation == android.widget.LinearLayout.HORIZONTAL) {
            val first = section.getChildAt(0)
            if (first is android.widget.ImageView) {
                section.setPadding(dp(12), dp(7), dp(12), dp(7))
                val text = section.getChildAt(1) as? android.widget.LinearLayout
                val hasSubtitle = (text?.childCount ?: 0) > 1
                section.minimumHeight = dp(if (hasSubtitle) 50 else 38)
                if (text != null && text.childCount > 1) {
                    val subtitle = text.getChildAt(1)
                    (subtitle.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let { lp ->
                        if (lp.topMargin != dp(1)) { lp.topMargin = dp(1); subtitle.layoutParams = lp }
                    }
                }
            } else if (first is android.widget.LinearLayout) {
                for (c in 0 until section.childCount) {
                    val column = section.getChildAt(c) as? android.widget.LinearLayout ?: continue
                    val lp = column.layoutParams
                    if (lp != null && lp.height != dp(60)) { lp.height = dp(60); column.layoutParams = lp }
                    column.minimumHeight = dp(60)
                    val label = column.getChildAt(1) as? android.widget.TextView ?: continue
                    val tlp = label.layoutParams as? android.widget.LinearLayout.LayoutParams ?: continue
                    if (tlp.topMargin != dp(3)) { tlp.topMargin = dp(3); label.layoutParams = tlp }
                }
            }
        } else if (section !is android.widget.TextView) {
            val lp = section.layoutParams as? android.widget.LinearLayout.LayoutParams ?: continue
            if (lp.topMargin != dp(3) || lp.bottomMargin != dp(3)) {
                lp.topMargin = dp(3); lp.bottomMargin = dp(3); section.layoutParams = lp
            }
        }
    }
}

/**
 * The host IosPlayerMoreMenuView paints every row with the same ink. Apple's destructive
 * commands (删除 / 移除 / Delete / Remove) should read in red, so restyle those rows after
 * the official view has been populated. Runs after every update because the official view
 * rebuilds its rows when the native entry signature changes.
 */
private fun tintDestructiveRows(root: View) {
    val destructive = android.graphics.Color.rgb(255, 69, 58)
    fun walk(view: View) {
        if (view is android.widget.TextView) {
            val text = view.text?.toString().orEmpty()
            val lower = text.lowercase()
            val isDestructive = text.contains("删除") || text.contains("移除") ||
                lower.contains("delete") || lower.contains("remove")
            if (isDestructive) {
                view.setTextColor(destructive)
                val row = view.parent as? ViewGroup ?: return
                for (i in 0 until row.childCount) {
                    val child = row.getChildAt(i)
                    if (child is android.widget.ImageView) {
                        child.imageTintList = android.content.res.ColorStateList.valueOf(destructive)
                        break
                    }
                }
            }
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
    }
    walk(root)
}
