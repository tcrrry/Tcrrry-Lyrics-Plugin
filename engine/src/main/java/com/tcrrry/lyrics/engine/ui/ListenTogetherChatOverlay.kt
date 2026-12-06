package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tcrrry.lyrics.engine.hook.NativeLyricsSourceMenu
import com.tcrrry.lyrics.engine.hook.PluginLyricKtBridge
import com.tcrrry.lyrics.listentogether.ListenTogetherManager
import com.tcrrry.lyrics.plugin.PluginLifetime
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Non-focusable compact Liquid Glass fallback bubble overlay anchored near the bottom-left
 * translation square (`translations_button`) when LyricKt is not actively displaying rolling
 * sub-lyrics (e.g., cover screen or instrumental tracks). Never steals window focus.
 */
internal object ListenTogetherChatOverlay {
    private const val OVERLAY_TAG = "tcrrry_listen_chat_overlay"
    private const val MAX_VISIBLE_BUBBLES = 2
    private const val AUTO_DISMISS_MS = 5_500L

    internal class CompactGlassBubbleLayout(
        context: Context,
        private val maxWidthPx: Int,
        private val maxHeightPx: Int,
    ) : FrameLayout(context) {
        private var contentView: View? = null
        private val backgroundViews = ArrayList<View>(2)

        fun setBubbleLayers(content: View, vararg backdrops: View?) {
            removeAllViews()
            backgroundViews.clear()
            for (bg in backdrops) {
                if (bg != null) {
                    backgroundViews += bg
                    addView(bg, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                }
            }
            contentView = content
            addView(content, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val content = contentView
            if (content == null) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val availW = if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                minOf(MeasureSpec.getSize(widthMeasureSpec), maxWidthPx)
            } else {
                maxWidthPx
            }.coerceAtLeast(1)
            val availH = if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeightPx)
            } else {
                maxHeightPx
            }.coerceAtLeast(1)
            content.measure(
                MeasureSpec.makeMeasureSpec(availW, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(availH, MeasureSpec.AT_MOST),
            )
            val w = content.measuredWidth.coerceAtLeast(1)
            val h = content.measuredHeight.coerceAtLeast(1)
            setMeasuredDimension(w, h)
            val exactW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val exactH = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            for (bg in backgroundViews) {
                bg.measure(exactW, exactH)
            }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val w = right - left
            val h = bottom - top
            for (bg in backgroundViews) {
                bg.layout(0, 0, w, h)
            }
            contentView?.layout(0, 0, w, h)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    private var attached = false
    private var activeContainer: WeakReference<LinearLayout>? = null
    private val bubbleTasks = LinkedHashMap<View, Runnable>()
    private val revealFallbackTasks = LinkedHashMap<View, Runnable>()

    private val chatListener = ListenTogetherManager.ChatListener { message ->
        if (!PluginLifetime.alive || message.fromSelf || ListenTogetherManager.chatDialogVisible) {
            return@ChatListener
        }
        main.post {
            if (!PluginLifetime.alive || ListenTogetherManager.chatDialogVisible) return@post
            // When LyricKt is actively showing rolling lyrics, incoming chat is already injected
            // directly underneath the active main lyric line as a sub-lyric.
            if (PluginLyricKtBridge.isDisplayingLyrics()) return@post
            showIncomingBubble(message)
        }
    }

    @Synchronized
    fun attach() {
        if (attached) return
        attached = true
        ListenTogetherManager.addChatListener(chatListener)
    }

    @Synchronized
    fun close() {
        attached = false
        ListenTogetherManager.removeChatListener(chatListener)
        if (Looper.myLooper() == main.looper) {
            clearOverlay()
        } else {
            main.post { clearOverlay() }
        }
    }

    fun clearOverlay() {
        bubbleTasks.values.forEach { main.removeCallbacks(it) }
        bubbleTasks.clear()
        revealFallbackTasks.values.forEach { main.removeCallbacks(it) }
        revealFallbackTasks.clear()
        activeContainer?.get()?.let { container ->
            (container.parent as? ViewGroup)?.removeView(container)
        }
        activeContainer = null
    }

    internal fun computePlacement(
        anchorX: Int,
        anchorY: Int,
        rootX: Int,
        rootY: Int,
        rootWidth: Int,
        rootHeight: Int,
        maxBubbleWidthPx: Int,
        sideMarginPx: Int,
        gapAboveAnchorPx: Int,
        minBottomPx: Int,
        minTopReservePx: Int,
    ): Pair<Int, Int> {
        val relativeLeft = anchorX - rootX
        val maxLeft = (rootWidth - maxBubbleWidthPx - sideMarginPx).coerceAtLeast(sideMarginPx)
        val startMargin = relativeLeft.coerceIn(sideMarginPx, maxLeft)
        val anchorTop = anchorY - rootY
        val desiredBottom = rootHeight - anchorTop + gapAboveAnchorPx
        val maxBottom = (rootHeight - minTopReservePx).coerceAtLeast(minBottomPx)
        val bottomMargin = desiredBottom.coerceIn(minBottomPx, maxBottom)
        return startMargin to bottomMargin
    }

    private fun showIncomingBubble(message: ListenTogetherManager.ChatMessage) {
        val anchor = NativeLyricsSourceMenu.activeAnchorView() ?: return
        val activity = findActivity(anchor.context) ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val contentRoot = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (contentRoot.width <= 0 || contentRoot.height <= 0) return

        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val maxBubbleWidth = minOf(dp(264), (contentRoot.width - dp(32)).coerceAtLeast(dp(160)))
        val maxBubbleHeight = dp(128)
        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        contentRoot.getLocationInWindow(rootLoc)
        val controlsHidden = anchor.visibility == View.INVISIBLE
        val minBottom = if (controlsHidden) dp(34) else dp(72)
        val (startMargin, bottomMargin) = computePlacement(
            anchorX = anchorLoc[0],
            anchorY = anchorLoc[1],
            rootX = rootLoc[0],
            rootY = rootLoc[1],
            rootWidth = contentRoot.width,
            rootHeight = contentRoot.height,
            maxBubbleWidthPx = maxBubbleWidth,
            sideMarginPx = dp(14),
            gapAboveAnchorPx = dp(10),
            minBottomPx = minBottom,
            minTopReservePx = dp(120),
        )

        val container = ensureContainer(contentRoot, activity, startMargin, bottomMargin)
        while (container.childCount >= MAX_VISIBLE_BUBBLES) {
            removeBubbleImmediate(container, container.getChildAt(0))
        }

        val built = buildBubbleView(activity, message, maxBubbleWidth, maxBubbleHeight, dp(18), dp(12), dp(8))
        val bubble = built.first
        val backdrop = built.second
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = if (container.childCount > 0) dp(8) else 0
        }
        if (backdrop != null) {
            bubble.visibility = View.INVISIBLE
        }
        container.addView(bubble, lp)

        bubble.setOnClickListener {
            dismissBubble(container, bubble, immediate = true)
            if (!activity.isFinishing && !activity.isDestroyed) {
                TcrrryLyricsSettingsUi.showListenTogetherQuickChatDialog(activity)
            }
        }
        bubble.setOnLongClickListener {
            dismissBubble(container, bubble, immediate = true)
            if (!activity.isFinishing && !activity.isDestroyed) {
                if (!ListenTogetherLyricsChatPane.toggleInLyricsArea(activity)) {
                    TcrrryLyricsSettingsUi.showListenTogetherChatDialog(activity)
                }
            }
            true
        }

        if (backdrop != null) {
            var revealed = false
            fun revealOnce() {
                if (revealed || !bubble.isAttachedToWindow) return
                revealed = true
                revealFallbackTasks.remove(bubble)?.let { main.removeCallbacks(it) }
                bubble.visibility = View.VISIBLE
                animateIn(bubble, dp(10).toFloat())
            }
            val fallback = Runnable { revealOnce() }
            revealFallbackTasks[bubble] = fallback
            main.postDelayed(fallback, 120L)
            backdrop.capture { revealOnce() }
        } else {
            animateIn(bubble, dp(10).toFloat())
        }
        val autoHide = Runnable { dismissBubble(container, bubble, immediate = false) }
        bubbleTasks[bubble] = autoHide
        main.postDelayed(autoHide, AUTO_DISMISS_MS)
    }

    private fun ensureContainer(
        contentRoot: ViewGroup,
        activity: Activity,
        startMargin: Int,
        bottomMargin: Int,
    ): LinearLayout {
        val existing = (contentRoot.findViewWithTag<View>(OVERLAY_TAG) as? LinearLayout)
            ?.takeIf { it.isAttachedToWindow }
        if (existing != null) {
            (existing.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.leftMargin = startMargin
                lp.bottomMargin = bottomMargin
                existing.layoutParams = lp
            }
            existing.bringToFront()
            activeContainer = WeakReference(existing)
            return existing
        }
        val created = LinearLayout(activity).apply {
            tag = OVERLAY_TAG
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.START
            clipChildren = false
            clipToPadding = false
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START,
        ).apply {
            leftMargin = startMargin
            this.bottomMargin = bottomMargin
        }
        contentRoot.addView(created, lp)
        created.bringToFront()
        activeContainer = WeakReference(created)
        return created
    }

    private fun buildBubbleView(
        activity: Activity,
        message: ListenTogetherManager.ChatMessage,
        maxWidthPx: Int,
        maxHeightPx: Int,
        cornerRadiusPx: Int,
        padHPx: Int,
        padVPx: Int,
    ): Pair<View, SettingsGlassBackdrop?> {
        val colors = SettingsUiTheme.colors(activity)
        val dark = colors.dark
        val radiusFloat = cornerRadiusPx.toFloat()

        val card = CompactGlassBubbleLayout(activity, maxWidthPx, maxHeightPx).apply {
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            clipToOutline = true
            elevation = activity.resources.displayMetrics.density * 6f
            background = GradientDrawable().apply {
                setColor(if (dark) Color.argb(196, 32, 32, 38) else Color.argb(226, 250, 250, 252))
                cornerRadius = radiusFloat
            }
        }

        val glass = runCatching {
            check(Build.VERSION.SDK_INT >= 31)
            val decor = activity.window?.decorView ?: error("No decorView")
            check(decor.width > 0 && decor.height > 0)
            val plate = SettingsFrostedView(activity)
            val backdrop = SettingsGlassBackdrop(activity, plate)
            plate.backdrop = backdrop
            plate to backdrop
        }.getOrNull()

        if (glass != null) {
            card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    glass.second.close()
                }
            })
        }

        val strokeView = View(activity).apply {
            isClickable = false
            isFocusable = false
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = radiusFloat
                setStroke(
                    maxOf(1, (activity.resources.displayMetrics.density).toInt()),
                    if (dark) 0x45FFFFFF else 0x70FFFFFF,
                )
            }
        }

        val roleTag = if (message.fromRole == "host") " · 房主" else ""
        val timeText = timeFormat.get()?.format(Date(message.atMs)).orEmpty()
        val metaColor = if (message.fromRole == "host") {
            if (dark) 0xFFFF5C77.toInt() else colors.primary
        } else {
            colors.secondary
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    text = "${message.senderName}$roleTag"
                    setTextColor(metaColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                TextView(activity).apply {
                    text = "  $timeText"
                    setTextColor(colors.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    maxLines = 1
                },
            )
        }

        val bodyText = TextView(activity).apply {
            text = message.text
            setTextColor(colors.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.15f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padHPx, padVPx, padHPx, padVPx)
            addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                bodyText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (activity.resources.displayMetrics.density * 2f).toInt() },
            )
        }

        card.setBubbleLayers(content, glass?.first, strokeView)
        return card to glass?.second
    }

    private fun animateIn(bubble: View, offsetY: Float) {
        bubble.alpha = 0f
        bubble.scaleX = 0.88f
        bubble.scaleY = 0.88f
        bubble.translationY = offsetY
        bubble.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                v.removeOnLayoutChangeListener(this)
                v.pivotX = 0f
                v.pivotY = (bottom - top).toFloat()
            }
        })
        bubble.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()
    }

    private fun dismissBubble(container: LinearLayout, bubble: View, immediate: Boolean) {
        bubbleTasks.remove(bubble)?.let { main.removeCallbacks(it) }
        bubble.animate().cancel()
        if (immediate) {
            removeBubbleImmediate(container, bubble)
            return
        }
        bubble.pivotX = 0f
        bubble.pivotY = bubble.height.toFloat()
        bubble.animate()
            .alpha(0f)
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { removeBubbleImmediate(container, bubble) }
            .start()
    }

    private fun removeBubbleImmediate(container: LinearLayout, bubble: View?) {
        if (bubble == null) return
        revealFallbackTasks.remove(bubble)?.let { main.removeCallbacks(it) }
        bubbleTasks.remove(bubble)?.let { main.removeCallbacks(it) }
        bubble.animate().cancel()
        container.removeView(bubble)
        if (container.childCount == 0) {
            (container.parent as? ViewGroup)?.removeView(container)
            if (activeContainer?.get() === container) {
                activeContainer = null
            }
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
