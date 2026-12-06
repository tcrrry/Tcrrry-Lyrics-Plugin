package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.tcrrry.lyrics.listentogether.ListenTogetherManager
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * Renders Listen Together chat history directly inside Apple Music's rolling lyrics viewport
 * (preserving [NativeLyricsView] attached without touching focus/scroll state), styled with
 * Apple Music's large translucent lyrics typography over the live album-art background gradient.
 */
internal object ListenTogetherLyricsChatPane {
    private const val PANE_TAG = "tcrrry_listen_lyrics_chat_pane"

    internal class LyricsHost(
        val parent: FrameLayout,
        val nativeList: View,
        val lyricKtView: View,
    )

    private class PaneState(
        val host: LyricsHost,
        val pane: View,
        val prevLyricVisibility: Int,
        val prevNativeVisibility: Int,
        val listener: Runnable,
    )

    private val main = Handler(Looper.getMainLooper())
    private val hosts = Collections.synchronizedMap(WeakHashMap<FrameLayout, LyricsHost>())
    private val activePanes = Collections.synchronizedMap(WeakHashMap<FrameLayout, PaneState>())
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    fun registerHost(parent: FrameLayout, nativeList: View, lyricKtView: View) {
        hosts[parent] = LyricsHost(parent, nativeList, lyricKtView)
    }

    fun unregisterHost(parent: FrameLayout) {
        hideInParent(parent, animate = false)
        hosts.remove(parent)
    }

    fun isActiveIn(parent: FrameLayout?): Boolean {
        if (parent == null) return false
        val state = activePanes[parent] ?: return false
        return state.pane.isAttachedToWindow
    }

    fun isPaneView(view: View): Boolean = view.tag == PANE_TAG

    fun isOpen(): Boolean {
        val snapshot = synchronized(activePanes) { activePanes.values.toList() }
        return snapshot.any { it.pane.isAttachedToWindow }
    }

    fun dispatchTouch(parent: FrameLayout?, event: MotionEvent): Boolean {
        if (parent == null) return false
        val state = activePanes[parent] ?: return false
        if (!state.pane.isAttachedToWindow || !state.pane.isShown) return false
        return state.pane.dispatchTouchEvent(event)
    }

    fun showInLyricsArea(activity: Activity): Boolean {
        val host = findHostForActivity(activity) ?: return false
        if (isActiveIn(host.parent)) {
            ListenTogetherManager.markChatRead()
            return true
        }
        mountInHost(host)
        return true
    }

    fun toggleInLyricsArea(activity: Activity): Boolean {
        val host = findHostForActivity(activity) ?: return false
        return if (isActiveIn(host.parent)) {
            hideInParent(host.parent, animate = true)
            true
        } else {
            mountInHost(host)
            true
        }
    }

    fun close() {
        val closeWork = Runnable {
            val parents = synchronized(activePanes) { activePanes.keys.toList() }
            parents.forEach { hideInParent(it, animate = false) }
        }
        if (Looper.myLooper() == main.looper) closeWork.run() else main.post(closeWork)
    }

    private fun findHostForActivity(activity: Activity): LyricsHost? {
        val snapshot = synchronized(hosts) { hosts.values.toList() }
        return snapshot.asReversed().firstOrNull { host ->
            host.parent.isAttachedToWindow &&
                host.parent.width > 0 &&
                host.parent.height > 0 &&
                findActivity(host.parent.context) === activity
        } ?: snapshot.asReversed().firstOrNull { host ->
            host.parent.isAttachedToWindow && host.parent.isShown
        }
    }

    private fun mountInHost(host: LyricsHost) {
        val parent = host.parent
        hideInParent(parent, animate = false)
        ListenTogetherChatOverlay.clearOverlay()

        val context = parent.context
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val prevLyricVis = host.lyricKtView.visibility
        val prevNativeVis = host.nativeList.visibility
        val sidePad = host.nativeList.paddingLeft.takeIf { it > dp(8) } ?: dp(24)
        val topPad = maxOf(dp(20), host.nativeList.paddingTop.coerceAtMost(dp(48)))
        fun computeBottomSafePad(): Int = maxOf(dp(240), (parent.height * 0.36f).toInt())

        val root = LinearLayout(context).apply {
            tag = PANE_TAG
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(sidePad, topPad, sidePad, 0)
            clipChildren = true
            clipToPadding = false
            isClickable = true
            alpha = 0f
        }

        val titleView = TextView(context).apply {
            text = "房间聊天"
            setTextColor(0xEBFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val subtitleView = TextView(context).apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val composePill = TextView(context).apply {
            text = "发消息"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = GradientDrawable().apply {
                setColor(0xFFFA2D48.toInt())
                cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                findActivity(context)?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { act ->
                    TcrrryLyricsSettingsUi.showListenTogetherDirectKeyboardInput(act)
                }
            }
        }
        val roomSettingsPill = TextView(context).apply {
            text = "房间设置"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = GradientDrawable().apply {
                setColor(0x2EFFFFFF)
                cornerRadius = dp(18).toFloat()
                setStroke(maxOf(1, dp(1)), 0x4CFFFFFF)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                findActivity(context)?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { act ->
                    TcrrryLyricsSettingsUi.showListenTogetherDialog(act)
                }
            }
        }
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleView)
                    addView(subtitleView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(composePill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(roomSettingsPill)
        }
        root.addView(headerRow, LinearLayout.LayoutParams(-1, -2))

        val listBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(8), 0, computeBottomSafePad())
        }
        val scroll = object : ScrollView(context) {
            override fun draw(canvas: android.graphics.Canvas) {
                val saved = canvas.save()
                canvas.clipRect(0, 0, width, height)
                try {
                    super.draw(canvas)
                } finally {
                    canvas.restoreToCount(saved)
                }
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    getParent()?.requestDisallowInterceptTouchEvent(true)
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    getParent()?.requestDisallowInterceptTouchEvent(true)
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            clipToPadding = true
            clipChildren = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(28))
            isFillViewport = true
            addView(listBox, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                val safe = computeBottomSafePad()
                if (listBox.paddingBottom != safe) {
                    listBox.setPadding(0, dp(8), 0, safe)
                }
            }
        }

        var renderedKey = ""
        fun renderMessages() {
            if (!ListenTogetherManager.isInRoom()) {
                hideInParent(parent, animate = true)
                return
            }
            val snap = ListenTogetherManager.snapshot()
            subtitleView.text = "房间 ${snap.code.orEmpty()} · ${snap.onlineCount}人在线"
            val messages = ListenTogetherManager.chatMessages()
            val key = messages.joinToString("|") { "${it.id}:${it.senderName}:${it.text}" }
            if (key == renderedKey && listBox.childCount > 0) return
            renderedKey = key
            listBox.removeAllViews()
            if (messages.isEmpty()) {
                listBox.addView(
                    TextView(context).apply {
                        text = "还没有聊天记录\n发送消息会以副歌词出现在当前主歌词下方"
                        setTextColor(0x99FFFFFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setLineSpacing(0f, 1.28f)
                        setPadding(0, dp(32), 0, dp(32))
                    },
                )
            } else {
                messages.forEachIndexed { idx, msg ->
                    val roleTag = if (msg.fromRole == "host") " · 房主" else ""
                    val timeText = timeFormat.get()?.format(Date(msg.atMs)).orEmpty()
                    val headerColor = when {
                        msg.fromRole == "host" -> 0xFFFF5C77.toInt()
                        msg.fromSelf -> 0xFFFF8BA1.toInt()
                        else -> 0xB3FFFFFF.toInt()
                    }
                    val item = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        if (msg.fromSelf) {
                            setPadding(dp(12), dp(2), 0, dp(2))
                            background = GradientDrawable().apply {
                                setColor(0x16FA2D48)
                                cornerRadius = dp(12).toFloat()
                            }
                        }
                        addView(
                            TextView(context).apply {
                                text = "${msg.senderName}$roleTag · $timeText"
                                setTextColor(headerColor)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            },
                        )
                        addView(
                            TextView(context).apply {
                                text = msg.text
                                setTextColor(if (idx == messages.lastIndex || msg.fromSelf) Color.WHITE else 0xE6FFFFFF.toInt())
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                                setLineSpacing(0f, 1.18f)
                            },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) },
                        )
                    }
                    listBox.addView(
                        item,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            topMargin = if (idx == 0) 0 else dp(16)
                        },
                    )
                }
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        val listener = Runnable {
            ListenTogetherManager.markChatRead()
            renderMessages()
        }
        val state = PaneState(host, root, prevLyricVis, prevNativeVis, listener)
        activePanes[parent] = state
        ListenTogetherManager.chatDialogVisible = true
        ListenTogetherManager.markChatRead()
        ListenTogetherManager.addListener(listener)

        parent.addView(root, FrameLayout.LayoutParams(-1, -1))
        root.bringToFront()
        renderMessages()

        // Cross-fade lyrics views out cleanly (kept attached in INVISIBLE state).
        host.lyricKtView.animate().cancel()
        host.lyricKtView.animate()
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (isActiveIn(parent)) host.lyricKtView.visibility = View.INVISIBLE
            }
            .start()
        if (host.nativeList.visibility == View.VISIBLE) {
            host.nativeList.visibility = View.INVISIBLE
        }
        root.animate()
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        val parentRef = WeakReference(parent)
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                val ownerParent = parentRef.get() ?: return
                if (activePanes[ownerParent] === state) {
                    cleanupPaneState(ownerParent, state, restoreViews = true)
                }
            }
        })
    }

    private fun hideInParent(parent: FrameLayout, animate: Boolean) {
        val state = activePanes[parent] ?: return
        cleanupPaneState(parent, state, restoreViews = true, animateOut = animate)
    }

    private fun cleanupPaneState(
        parent: FrameLayout,
        state: PaneState,
        restoreViews: Boolean,
        animateOut: Boolean = false,
    ) {
        activePanes.remove(parent)
        ListenTogetherManager.removeListener(state.listener)
        if (!isOpen()) {
            ListenTogetherManager.chatDialogVisible = false
        }
        val pane = state.pane
        pane.animate().cancel()
        if (restoreViews) {
            val host = state.host
            host.lyricKtView.animate().cancel()
            host.lyricKtView.visibility = state.prevLyricVisibility
            host.lyricKtView.alpha = 0f
            host.lyricKtView.animate()
                .alpha(1f)
                .setDuration(if (animateOut) 200L else 0L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            host.nativeList.visibility = state.prevNativeVisibility
        }
        if (animateOut && pane.isAttachedToWindow) {
            pane.animate()
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { parent.removeView(pane) }
                .start()
        } else {
            parent.removeView(pane)
        }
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
