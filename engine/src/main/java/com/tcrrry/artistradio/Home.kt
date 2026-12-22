package com.tcrrry.artistradio

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference

/** Anchored to the Listen Now title only. Never mutates AM's RecyclerView or adapter. */
internal class Home(
    private val app: Application,
    private val plugin: ArtistRadio,
) : Application.ActivityLifecycleCallbacks {
    private var activeActivity: WeakReference<Activity>? = null
    private var root: View? = null
    private var observer: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var chip: View? = null
    private var parent: FrameLayout? = null
    private var scroll: ViewTreeObserver.OnScrollChangedListener? = null
    private var dialog: Dialog? = null
    private var closed = false

    fun currentActivity(): Activity? = activeActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    fun attach() {
        app.registerActivityLifecycleCallbacks(this)
        val main = Handler(app.mainLooper)
        for (delay in listOf(0L, 600L, 1800L, 4000L)) {
            main.postDelayed({
                if (!closed && root == null) {
                    runCatching {
                        fun find(view: View, depth: Int): Activity? {
                            var ctx = view.context
                            for (i in 0..8) {
                                if (ctx is Activity && ctx.javaClass.name == "com.apple.android.music.common.MainActivity") return ctx
                                ctx = (ctx as? ContextWrapper)?.baseContext ?: break
                            }
                            if (depth > 0 && view is ViewGroup) {
                                for (i in 0 until view.childCount) {
                                    find(view.getChildAt(i), depth - 1)?.let { return it }
                                }
                            }
                            return null
                        }
                        for (window in WindowInspector.getGlobalWindowViews()) {
                            val a = find(window, 8) ?: continue
                            if (!a.isFinishing && !a.isDestroyed && a.window.decorView === window) {
                                onActivityResumed(a)
                                break
                            }
                        }
                    }
                }
            }, delay)
        }
    }

    override fun onActivityResumed(a: Activity) {
        if (closed) return
        activeActivity = WeakReference(a)
        if (a.javaClass.name != "com.apple.android.music.common.MainActivity") return
        detach()
        activeActivity = WeakReference(a)
        val decor = a.window.decorView
        val titleId = a.resources.getIdentifier("header_page_c_top_main_title", "id", a.packageName)
        val hostId = a.resources.getIdentifier("listen_now_container", "id", a.packageName)
        if (titleId == 0 || hostId == 0) return
        root = decor
        val dp = a.resources.displayMetrics.density
        val pos = IntArray(2)
        val origin = IntArray(2)
        fun locate() {
            val frame = decor.findViewById<View>(hostId) as? FrameLayout
            if (frame !== parent) {
                chip?.let { parent?.removeView(it) }
                chip = null
                parent = frame
            }
            val title = frame?.findViewById<View>(titleId)
            if (frame == null || title == null || !title.isShown || title.width < 220 * dp) {
                chip?.visibility = View.INVISIBLE
                return
            }
            frame.getLocationInWindow(origin)
            title.getLocationInWindow(pos)
            val h = (38 * dp).toInt()
            val w = (106 * dp).toInt()
            val y = pos[1] - origin[1] + (title.height - h) / 2
            val topInset = frame.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
            if (y < topInset || y > 130 * dp) {
                chip?.visibility = View.INVISIBLE
                return
            }
            val btn = chip ?: TextView(a).apply {
                val colors = RadioTheme.colors(a)
                text = "▶  高级电台"
                RadioType.applyMedium(this, 13f, colors.primary)
                gravity = Gravity.CENTER
                contentDescription = "打开高级电台"
                background = RadioGlass.button(a, colors, accent = true, onFrost = true, radiusDp = 22f)
                RadioGlass.attachPressScale(this, 0.94f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (a.isFinishing || a.isDestroyed || dialog?.isShowing == true) return@setOnClickListener
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    runCatching {
                        dialog = RadioDialogs.presentRadioSheet(a, plugin) {
                            dialog = null
                        }
                    }.onFailure {
                        Toast.makeText(a, "请从「更多工具 → 高级电台」打开", Toast.LENGTH_SHORT).show()
                    }
                }
                frame.addView(this, FrameLayout.LayoutParams(w, h))
                chip = this
            }
            btn.x = pos[0] - origin[0] + title.width - w - 8 * dp
            btn.y = y.toFloat()
            btn.visibility = View.VISIBLE
        }
        val listener = ViewTreeObserver.OnGlobalLayoutListener { runCatching { locate() } }
        observer = listener
        decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
        scroll = ViewTreeObserver.OnScrollChangedListener { runCatching { locate() } }
            .also { decor.viewTreeObserver.addOnScrollChangedListener(it) }
        decor.post { if (root === decor) runCatching { locate() } }
    }

    private fun detach() {
        root?.viewTreeObserver?.takeIf { it.isAlive }?.let { tree ->
            observer?.let(tree::removeOnGlobalLayoutListener)
            scroll?.let(tree::removeOnScrollChangedListener)
        }
        dialog?.dismiss()
        dialog = null
        chip?.let { parent?.removeView(it) }
        root = null
        parent = null
        chip = null
        observer = null
        scroll = null
    }

    fun close() {
        closed = true
        app.unregisterActivityLifecycleCallbacks(this)
        activeActivity = null
        Handler(app.mainLooper).post { detach() }
    }

    override fun onActivityDestroyed(a: Activity) {
        if (activeActivity?.get() === a) activeActivity = null
        if (a.window.decorView === root) detach()
    }

    override fun onActivityStarted(a: Activity) = Unit
    override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
    override fun onActivityPaused(a: Activity) = Unit
    override fun onActivityStopped(a: Activity) = Unit
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
}
