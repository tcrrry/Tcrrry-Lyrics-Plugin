package dev.kifranei.ampp.media

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.tcrrry.lyrics.engine.hook.PlayerActionOrder
import com.tcrrry.lyrics.engine.ui.TcrrryLyricsSettingsUi
import com.tcrrry.lyrics.plugin.PluginLifetime
import com.tcrrry.playlisttools.HardenedSleepTimer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * AM++ 1.7.6 [dev.amenhancer.player.PlayerMoreActionsSheet]-matched liquid-glass bottom sheet
 * host for standalone player secondary sheets (Sleep Timer and Custom Action Sort).
 */
internal object StandaloneMoreSheetUi {
    private const val SHEET_BG_SOLID = 0xF21C1C1E.toInt()
    private const val CARD_BG_GLASS = 0x8C2C2C2E.toInt()
    private const val CARD_BG_SOLID = 0xFF2C2C2E.toInt()
    private const val SEPARATOR_COLOR = 0x80545458.toInt()
    private const val ACCENT_BLUE = 0xFF0A84FF.toInt()
    private const val DESTRUCTIVE_RED = 0xFFFF453A.toInt()
    private const val CHEVRON_COLOR = 0x4DEBEBF5.toInt()
    private const val GRABBER_COLOR = 0x6BEBEBF5.toInt()
    private const val SECONDARY_TEXT = 0x99EBEBF5.toInt()
    private const val RIPPLE_COLOR = 0x26FFFFFF
    private const val SCRIM_MAX_ALPHA = 122 // ~0.48f matching PlayerMoreActionsSheet

    private val OPEN_INTERPOLATOR = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val CLOSE_INTERPOLATOR = DecelerateInterpolator(1.6f)

    fun showSleepTimerSheet(
        activity: Activity,
        recentCustomMinutes: Int,
        isActive: () -> Boolean,
        remainingMs: () -> Long,
        lastCustomMinutes: () -> Int,
        onSelectMinutes: (Int) -> Unit,
        onCancelTimer: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * density + 0.5f).toInt()

        val presets = listOf(15, 30, 45, 60, 90)
        val main = Handler(Looper.getMainLooper())
        var statusView: TextView? = null
        var ticker: Runnable? = null

        presentSheet(
            activity = activity,
            onDispose = {
                ticker?.let(main::removeCallbacks)
                ticker = null
            },
        ) { host ->
            val cardColor = if (host.glassActive) CARD_BG_GLASS else CARD_BG_SOLID

            // Header: centered title + right circular close button.
            val header = FrameLayout(activity).apply {
                setPadding(dp(20f), 0, dp(16f), 0)
            }
            val titleBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            titleBox.addView(TextView(activity).apply {
                text = "定时关闭"
                setTextColor(Color.WHITE)
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            if (isActive()) {
                val sub = TextView(activity).apply {
                    text = "当前剩余 ${HardenedSleepTimer.formatRemaining(remainingMs())}"
                    setTextColor(ACCENT_BLUE)
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                }
                statusView = sub
                titleBox.addView(sub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2f) })
            }
            header.addView(titleBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

            val closeBtn = TextView(activity).apply {
                text = "✕"
                setTextColor(0xCCEBEBF5.toInt())
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x28FFFFFF)
                }
                setOnClickListener { host.dismiss() }
            }
            header.addView(closeBtn, FrameLayout.LayoutParams(dp(30f), dp(30f), Gravity.END or Gravity.CENTER_VERTICAL))
            host.headerSlot.addView(header, LinearLayout.LayoutParams(-1, dp(54f)))

            // Live countdown ticker while timer is active.
            if (statusView != null) {
                val r = object : Runnable {
                    override fun run() {
                        if (!host.isShowing) return
                        if (isActive()) {
                            statusView?.text = "当前剩余 ${HardenedSleepTimer.formatRemaining(remainingMs())}"
                            main.postDelayed(this, 500L)
                        } else {
                            statusView?.visibility = View.GONE
                        }
                    }
                }
                ticker = r
                main.postDelayed(r, 500L)
            }

            // Grouped card of duration rows.
            val card = roundedCard(activity, cardColor, dp(26f).toFloat())
            var rowCount = 0
            fun addOptionRow(label: String, isCustom: Boolean = false, onClick: () -> Unit) {
                val showSep = rowCount > 0
                rowCount++
                card.addView(
                    buildSleepTimerRow(
                        context = activity,
                        label = label,
                        isCustom = isCustom,
                        showSeparator = showSep,
                        dp = ::dp,
                        onClick = onClick,
                    ),
                    LinearLayout.LayoutParams(-1, dp(52f)),
                )
            }

            if (recentCustomMinutes > 0 && recentCustomMinutes !in presets) {
                addOptionRow("最近自定义 · $recentCustomMinutes 分钟") {
                    host.dismiss {
                        onSelectMinutes(recentCustomMinutes)
                        Toast.makeText(activity, "睡眠定时已设为 $recentCustomMinutes 分钟", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            for (mins in presets) {
                addOptionRow("$mins 分钟") {
                    host.dismiss {
                        onSelectMinutes(mins)
                        Toast.makeText(activity, "睡眠定时已设为 $mins 分钟", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            addOptionRow("自定义时长", isCustom = true) {
                host.dismiss {
                    val initial = lastCustomMinutes()
                    val rem = remainingMs()
                    val fallback = {
                        TcrrryLyricsSettingsUi.showCustomSleepTimerDialog(activity, initial, rem) { mins ->
                            onSelectMinutes(mins)
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        GlassCustomSleepTimerDialog.show(
                            activity = activity,
                            initialMinutes = initial,
                            activeRemainingMs = rem,
                            onConfirm = { mins -> onSelectMinutes(mins) },
                            onFallback = fallback,
                        )
                    } else {
                        fallback()
                    }
                }
            }
            host.bodySlot.addView(card, LinearLayout.LayoutParams(-1, -2))

            if (isActive()) {
                val cancelCard = roundedCard(activity, cardColor, dp(26f).toFloat())
                val cancelRow = TextView(activity).apply {
                    text = "取消定时关闭"
                    setTextColor(DESTRUCTIVE_RED)
                    textSize = 17f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    background = rippleBackground(Color.TRANSPARENT)
                    setOnClickListener {
                        host.dismiss {
                            onCancelTimer()
                            Toast.makeText(activity, "已取消定时关闭", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                cancelCard.addView(cancelRow, LinearLayout.LayoutParams(-1, dp(52f)))
                host.bodySlot.addView(cancelCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
            }
        }
    }

    fun showActionOrderSheet(
        activity: Activity,
        entries: List<PlayerActionOrder.Entry>,
        initialDraft: List<PlayerActionOrder.Entry>,
        onCommit: (reset: Boolean, orderedKeys: List<String>) -> Boolean,
        onSaved: (() -> Unit)? = null,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * density + 0.5f).toInt()

        val draft = initialDraft.toMutableList()
        var reset = false
        var dirty = false
        var held: View? = null
        var pointerY = 0f
        var grabOffsetY = 0f
        var saveButton: TextView? = null

        var scrollViewRef: ScrollView? = null
        lateinit var scrollView: ScrollView
        lateinit var listContainer: LinearLayout

        fun updateSaveStyle() {
            val btn = saveButton ?: return
            if (dirty) {
                btn.setTextColor(Color.WHITE)
                btn.background = GradientDrawable().apply {
                    setColor(ACCENT_BLUE)
                    cornerRadius = dp(999f).toFloat()
                }
            } else {
                btn.setTextColor(ACCENT_BLUE)
                btn.background = GradientDrawable().apply {
                    setColor(0x240A84FF)
                    cornerRadius = dp(999f).toFloat()
                }
            }
        }

        fun refreshRowVisuals() {
            for (i in 0 until listContainer.childCount) {
                val child = listContainer.getChildAt(i) as? SortRowView ?: continue
                child.setIndexNumber(i + 1)
                child.setShowTopSeparator(i > 0)
            }
        }

        val autoScroll = object : Runnable {
            override fun run() {
                val row = held ?: return
                val rowH = row.height.coerceAtLeast(1)
                val edge = dp(44f)
                val velocity = when {
                    pointerY < edge -> -dp(7f)
                    pointerY > scrollView.height - edge -> dp(7f)
                    else -> 0
                }
                if (velocity != 0) scrollView.scrollBy(0, velocity)

                val y = pointerY + scrollView.scrollY - grabOffsetY
                val entry = row.tag as? PlayerActionOrder.Entry ?: return
                val from = draft.indexOf(entry)
                if (from < 0) return
                val to = ((y + rowH / 2f) / rowH).toInt().coerceIn(draft.indices)
                if (from != to) {
                    draft.add(to, draft.removeAt(from))
                    dirty = true
                    updateSaveStyle()
                    for (i in 0 until listContainer.childCount) {
                        val child = listContainer.getChildAt(i) as? SortRowView ?: continue
                        val targetSlot = draft.indexOf(child.tag as PlayerActionOrder.Entry)
                        child.setIndexNumber(targetSlot + 1)
                        if (child !== row) {
                            val targetTy = (targetSlot - i) * rowH.toFloat()
                            child.animate().cancel()
                            child.animate()
                                .translationY(targetTy)
                                .setDuration(140L)
                                .setInterpolator(DecelerateInterpolator())
                                .start()
                        }
                    }
                }
                val clampedY = y.coerceIn(0f, (listContainer.height - rowH).coerceAtLeast(0).toFloat())
                row.translationY = clampedY - row.top
                if (velocity != 0) scrollView.postOnAnimation(this)
            }
        }

        fun settleDraggedRow(draggedRow: SortRowView) {
            scrollView.removeCallbacks(autoScroll)
            held = null
            draggedRow.setDragging(false)
            // Reorder existing child views cleanly in-place without destroying/recreating views
            // inside touch dispatch — preserves exact scroll position and keeps subsequent drags 100% reliable.
            val savedScrollY = scrollView.scrollY
            val byEntry = HashMap<PlayerActionOrder.Entry, SortRowView>(listContainer.childCount)
            for (i in 0 until listContainer.childCount) {
                val child = listContainer.getChildAt(i) as? SortRowView ?: continue
                child.animate().cancel()
                child.translationY = 0f
                child.translationZ = 0f
                (child.tag as? PlayerActionOrder.Entry)?.let { byEntry[it] = child }
            }
            listContainer.post {
                val existing = draft.mapNotNull { byEntry[it] }
                if (existing.size == listContainer.childCount) {
                    listContainer.removeAllViews()
                    existing.forEach { child ->
                        child.translationY = 0f
                        child.translationZ = 0f
                        listContainer.addView(child, LinearLayout.LayoutParams(-1, dp(52f)))
                    }
                    refreshRowVisuals()
                    scrollView.scrollTo(0, savedScrollY)
                }
            }
        }

        fun populateRows() {
            listContainer.removeAllViews()
            draft.forEachIndexed { idx, entry ->
                val row = SortRowView(activity, entry, idx + 1, idx > 0, ::dp)
                row.gripView.setOnTouchListener { handle, event ->
                    val loc = IntArray(2)
                    scrollView.getLocationOnScreen(loc)
                    pointerY = event.rawY - loc[1]
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            if (held != null) return@setOnTouchListener false
                            held = row
                            grabOffsetY = pointerY + scrollView.scrollY - row.top
                            scrollView.requestDisallowInterceptTouchEvent(true)
                            handle.parent?.requestDisallowInterceptTouchEvent(true)
                            row.setDragging(true)
                            row.translationZ = dp(8f).toFloat()
                            handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (held !== row) return@setOnTouchListener false
                            scrollView.removeCallbacks(autoScroll)
                            autoScroll.run()
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (held !== row) return@setOnTouchListener false
                            scrollView.requestDisallowInterceptTouchEvent(false)
                            handle.parent?.requestDisallowInterceptTouchEvent(false)
                            // IMPORTANT: Never revert `draft` on ACTION_CANCEL — preserve every move the user made!
                            settleDraggedRow(row)
                            true
                        }
                        else -> false
                    }
                }
                listContainer.addView(row, LinearLayout.LayoutParams(-1, dp(52f)))
            }
        }

        presentSheet(
            activity = activity,
            onDispose = {
                scrollViewRef?.removeCallbacks(autoScroll)
                held = null
            },
        ) { host ->
            scrollView = host.scrollView
            scrollViewRef = host.scrollView
            val cardColor = if (host.glassActive) CARD_BG_GLASS else CARD_BG_SOLID

            // Header bar: Left "取消" | Center "自定义排序" | Right "保存"
            val header = FrameLayout(activity).apply {
                setPadding(dp(16f), 0, dp(16f), 0)
            }
            val cancelBtn = TextView(activity).apply {
                text = "取消"
                setTextColor(0xB3EBEBF5.toInt())
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                setOnClickListener { host.dismiss() }
            }
            header.addView(cancelBtn, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))

            val titleTv = TextView(activity).apply {
                text = "自定义排序"
                setTextColor(Color.WHITE)
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            header.addView(titleTv, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

            val saveBtn = TextView(activity).apply {
                text = "保存"
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                setOnClickListener {
                    if (!PluginLifetime.alive) return@setOnClickListener
                    (held as? SortRowView)?.let { settleDraggedRow(it) }
                    if (onCommit(reset, draft.map { it.key })) {
                        Toast.makeText(activity, "菜单排序已保存", Toast.LENGTH_SHORT).show()
                        host.dismiss { onSaved?.invoke() }
                    } else {
                        Toast.makeText(activity, "保存失败，请重试", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            saveButton = saveBtn
            updateSaveStyle()
            header.addView(saveBtn, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
            host.headerSlot.addView(header, LinearLayout.LayoutParams(-1, dp(54f)))

            // Subtle guide hint under header.
            val hint = TextView(activity).apply {
                text = "按住右侧 ≡ 拖动调整多项顺序，完成后点右上角保存"
                setTextColor(SECONDARY_TEXT)
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(16f), 0, dp(16f), dp(8f))
            }
            host.headerSlot.addView(hint, LinearLayout.LayoutParams(-1, -2))

            // Grouped card with draggable rows.
            val card = roundedCard(activity, cardColor, dp(26f).toFloat())
            listContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            populateRows()
            card.addView(listContainer, LinearLayout.LayoutParams(-1, -2))
            host.bodySlot.addView(card, LinearLayout.LayoutParams(-1, -2))

            // Footer card: "恢复默认顺序" (resets draft in-place; still requires tapping top-right "保存").
            val resetCard = roundedCard(activity, cardColor, dp(26f).toFloat())
            val resetRow = TextView(activity).apply {
                text = "恢复默认顺序"
                setTextColor(ACCENT_BLUE)
                textSize = 16.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                background = rippleBackground(Color.TRANSPARENT)
                setOnClickListener {
                    (held as? SortRowView)?.let { settleDraggedRow(it) }
                    draft.clear()
                    draft.addAll(entries)
                    reset = true
                    dirty = true
                    updateSaveStyle()
                    populateRows()
                    scrollView.smoothScrollTo(0, 0)
                    Toast.makeText(activity, "已预览默认顺序，请点击右上角保存", Toast.LENGTH_SHORT).show()
                }
            }
            resetCard.addView(resetRow, LinearLayout.LayoutParams(-1, dp(50f)))
            host.bodySlot.addView(resetCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f) })
        }
    }

    private class SheetHost(
        val dialog: Dialog,
        val glassActive: Boolean,
        val headerSlot: LinearLayout,
        val scrollView: ScrollView,
        val bodySlot: LinearLayout,
        private val dismissFn: ((() -> Unit)?) -> Unit,
    ) {
        val isShowing: Boolean get() = dialog.isShowing
        fun dismiss(after: (() -> Unit)? = null) = dismissFn(after)
    }

    private fun presentSheet(
        activity: Activity,
        onDispose: () -> Unit = {},
        build: (SheetHost) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Float) = (v * density + 0.5f).toInt()
        val main = Handler(Looper.getMainLooper())
        val decor = activity.window?.decorView
        val useGlass = Build.VERSION.SDK_INT >= 33 &&
            decor != null && decor.width > 0 && decor.height > 0 &&
            runCatching { MediaRuntime.glassContext(activity) }.isSuccess

        val scrim = ColorDrawable(Color.BLACK).apply { alpha = 0 }
        val topCornerPx = dp(38f).toFloat()
        val bottomCornerPx = dp(28f).toFloat()
        val sheetRadii = floatArrayOf(
            topCornerPx, topCornerPx,
            topCornerPx, topCornerPx,
            bottomCornerPx, bottomCornerPx,
            bottomCornerPx, bottomCornerPx,
        )

        val sheetFrame = FrameLayout(activity).apply {
            isClickable = true
            clipChildren = true
            clipToPadding = false
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, topCornerPx)
                }
            }
            clipToOutline = true
        }

        val sheetColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Top drag handle area (pull down to dismiss, matching AM++ PlayerMoreActionsSheet).
        val headerSlot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val grabberWrap = FrameLayout(activity)
        val grabber = View(activity).apply {
            background = GradientDrawable().apply {
                setColor(GRABBER_COLOR)
                cornerRadius = dp(99f).toFloat()
            }
        }
        grabberWrap.addView(grabber, FrameLayout.LayoutParams(dp(60f), dp(4f), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
            topMargin = dp(8f)
        })
        headerSlot.addView(grabberWrap, LinearLayout.LayoutParams(-1, dp(20f)))
        sheetColumn.addView(headerSlot, LinearLayout.LayoutParams(-1, -2))

        val bodySlot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(6f), dp(16f), dp(18f))
            clipChildren = false
            clipToPadding = false
        }
        val scrollView = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            clipChildren = false
            addView(bodySlot, FrameLayout.LayoutParams(-1, -2))
        }
        sheetColumn.addView(scrollView, LinearLayout.LayoutParams(-1, 0, 1f))

        var backdrop: DialogWindowBackdrop? = null
        var glassHost: PluginGlassHostView? = null
        if (useGlass) {
            runCatching {
                val moduleCtx = MediaRuntime.glassContext(activity)
                val glass = PluginGlassHostView(moduleCtx, bleedDp = 0)
                val bd = DialogWindowBackdrop(activity, glass, live = true)
                glass.content {
                    AmppMoreSheetGlassSurface(bd)
                }
                sheetFrame.addView(glass, FrameLayout.LayoutParams(-1, -1))
                glassHost = glass
                backdrop = bd
            }
        }
        val glassActive = glassHost != null && backdrop != null
        if (!glassActive) {
            sheetFrame.background = GradientDrawable().apply {
                setColor(SHEET_BG_SOLID)
                cornerRadii = sheetRadii
            }
        }
        sheetFrame.addView(sheetColumn, FrameLayout.LayoutParams(-1, -1))

        val root = FrameLayout(activity).apply {
            background = scrim
        }
        root.addView(sheetFrame, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        var closing = false
        var activeAnimator: ValueAnimator? = null
        var pendingAfterDismiss: (() -> Unit)? = null
        var disposed = false

        fun cleanupAll() {
            if (disposed) return
            disposed = true
            activeAnimator?.cancel()
            activeAnimator = null
            runCatching { backdrop?.close() }
            backdrop = null
            glassHost = null
            runCatching { onDispose() }
        }

        lateinit var dialog: Dialog
        fun animateDismiss(after: (() -> Unit)? = null) {
            if (after != null) pendingAfterDismiss = after
            if (closing || !dialog.isShowing) {
                if (!dialog.isShowing) {
                    val cb = pendingAfterDismiss
                    pendingAfterDismiss = null
                    cb?.invoke()
                }
                return
            }
            closing = true
            activeAnimator?.cancel()
            val startTy = sheetFrame.translationY
            val endTy = (sheetFrame.height.takeIf { it > 0 } ?: dp(480f)).toFloat() + dp(32f)
            val startScrim = scrim.alpha
            activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                interpolator = CLOSE_INTERPOLATOR
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    sheetFrame.translationY = startTy + (endTy - startTy) * f
                    scrim.alpha = (startScrim * (1f - f)).roundToInt().coerceIn(0, 255)
                    backdrop?.refreshPosition()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        runCatching { if (dialog.isShowing) dialog.dismiss() }
                        val cb = pendingAfterDismiss
                        pendingAfterDismiss = null
                        if (cb != null) main.post { cb() }
                    }
                })
                start()
            }
        }

        dialog = object : Dialog(activity) {
            override fun cancel() {
                animateDismiss()
            }
            override fun onBackPressed() {
                animateDismiss()
            }
        }
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { cleanupAll() }

        root.setOnClickListener { animateDismiss() }

        // Pull down on the top grabber/header to dismiss.
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        var dragStartY = 0f
        var draggingSheet = false
        grabberWrap.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartY = event.rawY
                    draggingSheet = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - dragStartY
                    if (!draggingSheet && dy > touchSlop) draggingSheet = true
                    if (draggingSheet) {
                        val offset = dy.coerceAtLeast(0f)
                        sheetFrame.translationY = offset
                        val frac = (1f - offset / (sheetFrame.height.coerceAtLeast(1) * 0.85f)).coerceIn(0f, 1f)
                        scrim.alpha = (SCRIM_MAX_ALPHA * frac).roundToInt()
                        backdrop?.refreshPosition()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (draggingSheet) {
                        draggingSheet = false
                        if (sheetFrame.translationY > dp(96f)) {
                            animateDismiss()
                        } else {
                            val fromY = sheetFrame.translationY
                            val fromA = scrim.alpha
                            ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 200L
                                interpolator = OPEN_INTERPOLATOR
                                addUpdateListener { anim ->
                                    val f = anim.animatedValue as Float
                                    sheetFrame.translationY = fromY * (1f - f)
                                    scrim.alpha = (fromA + (SCRIM_MAX_ALPHA - fromA) * f).roundToInt()
                                    backdrop?.refreshPosition()
                                }
                                start()
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        val host = SheetHost(dialog, glassActive, headerSlot, scrollView, bodySlot, ::animateDismiss)
        build(host)

        fun showNow() {
            if (activity.isFinishing || activity.isDestroyed || disposed) {
                cleanupAll()
                return
            }
            dialog.create()
            val window = dialog.window ?: run { cleanupAll(); return }
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setWindowAnimations(0)
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0f)
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            window.setContentView(root, ViewGroup.LayoutParams(-1, -1))
            window.setGravity(Gravity.FILL)
            window.setLayout(-1, -1)

            // Apply system bar insets + sheet max height (~82% of viewport) + animate slide-up on first preDraw.
            var revealed = false
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (root.width <= 0 || root.height <= 0) return true
                    val insets = if (Build.VERSION.SDK_INT >= 30) {
                        root.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    } else null
                    val topInset = insets?.top ?: 0
                    val bottomInset = insets?.bottom ?: 0
                    val sideMargin = dp(8f)
                    val bottomMargin = maxOf(dp(8f), bottomInset)
                    val maxSheetHeight = ((root.height - topInset - bottomMargin) * 0.84f).roundToInt().coerceAtLeast(dp(240f))

                    // Measure desired content height so short sheets (like Sleep Timer) hug content cleanly,
                    // while tall sheets (like Custom Sort with 14 rows) cap neatly at 84% height with smooth scrolling.
                    val widthSpec = View.MeasureSpec.makeMeasureSpec(root.width - sideMargin * 2, View.MeasureSpec.EXACTLY)
                    headerSlot.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    bodySlot.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    val desiredH = (headerSlot.measuredHeight + bodySlot.measuredHeight).coerceIn(dp(180f), maxSheetHeight)

                    val lp = sheetFrame.layoutParams as FrameLayout.LayoutParams
                    if (lp.leftMargin != sideMargin || lp.rightMargin != sideMargin ||
                        lp.bottomMargin != bottomMargin || lp.height != desiredH
                    ) {
                        lp.leftMargin = sideMargin
                        lp.rightMargin = sideMargin
                        lp.bottomMargin = bottomMargin
                        lp.height = desiredH
                        sheetFrame.layoutParams = lp
                    }

                    if (!revealed) {
                        revealed = true
                        root.viewTreeObserver.removeOnPreDrawListener(this)
                        sheetFrame.translationY = desiredH.toFloat() + dp(24f)
                        activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = 300L
                            interpolator = OPEN_INTERPOLATOR
                            addUpdateListener { anim ->
                                val f = anim.animatedValue as Float
                                sheetFrame.translationY = (desiredH.toFloat() + dp(24f)) * (1f - f)
                                scrim.alpha = (SCRIM_MAX_ALPHA * f).roundToInt()
                                backdrop?.refreshPosition()
                            }
                            start()
                        }
                    }
                    return true
                }
            })

            dialog.show()
        }

        val bd = backdrop
        if (bd != null) {
            bd.capture { ready ->
                if (!ready) {
                    runCatching { bd.close() }
                    backdrop = null
                    glassHost?.let { sheetFrame.removeView(it) }
                    glassHost = null
                    sheetFrame.background = GradientDrawable().apply {
                        setColor(SHEET_BG_SOLID)
                        cornerRadii = sheetRadii
                    }
                }
                showNow()
            }
        } else {
            showNow()
        }
    }

    private fun roundedCard(context: Context, fillColor: Int, radiusPx: Float): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(fillColor)
                cornerRadius = radiusPx
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            clipToOutline = true
        }

    private fun rippleBackground(baseColor: Int): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(RIPPLE_COLOR), ColorDrawable(baseColor), ColorDrawable(Color.WHITE))

    private fun buildSleepTimerRow(
        context: Context,
        label: String,
        isCustom: Boolean,
        showSeparator: Boolean,
        dp: (Float) -> Int,
        onClick: () -> Unit,
    ): View {
        return object : LinearLayout(context) {
            private val sepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = SEPARATOR_COLOR
                strokeWidth = dp(0.75f).coerceAtLeast(1).toFloat()
            }
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (showSeparator) {
                    val left = dp(55f).toFloat()
                    canvas.drawLine(left, 0.5f, width.toFloat(), 0.5f, sepPaint)
                }
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), 0, dp(20f), 0)
            background = rippleBackground(Color.TRANSPARENT)
            setOnClickListener { onClick() }

            addView(SleepIconView(context, isCustom), LinearLayout.LayoutParams(dp(23f), dp(23f)))
            addView(TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 17f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(12f)
                marginEnd = dp(12f)
            })
            addView(ChevronIconView(context), LinearLayout.LayoutParams(dp(8f), dp(13f)))
        }
    }

    private class SleepIconView(context: Context, private val isCustom: Boolean) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT_BLUE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            val u = minOf(width, height) / 24f
            val cx = width / 2f
            val cy = height / 2f
            strokePaint.strokeWidth = 1.8f * u
            if (!isCustom) {
                canvas.drawCircle(cx, cy, 8.8f * u, strokePaint)
                canvas.drawLine(cx, cy - 4.8f * u, cx, cy, strokePaint)
                canvas.drawLine(cx, cy, cx + 3.6f * u, cy + 2.2f * u, strokePaint)
            } else {
                // Clean iOS sliders glyph for custom duration.
                val ys = floatArrayOf(cy - 5.2f * u, cy, cy + 5.2f * u)
                val knobs = floatArrayOf(cx - 2.5f * u, cx + 3.2f * u, cx - 0.5f * u)
                val left = cx - 8.5f * u
                val right = cx + 8.5f * u
                for (i in 0..2) {
                    canvas.drawLine(left, ys[i], knobs[i] - 2.4f * u, ys[i], strokePaint)
                    canvas.drawLine(knobs[i] + 2.4f * u, ys[i], right, ys[i], strokePaint)
                    canvas.drawCircle(knobs[i], ys[i], 2.2f * u, strokePaint)
                }
            }
        }
    }

    private class ChevronIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CHEVRON_COLOR
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            paint.strokeWidth = 1.6f * d
            val pad = paint.strokeWidth
            path.rewind()
            path.moveTo(pad, pad)
            path.lineTo(width - pad, height / 2f)
            path.lineTo(pad, height - pad)
            canvas.drawPath(path, paint)
        }
    }

    private class GripIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x8CEBEBF5.toInt()
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            paint.strokeWidth = 1.8f * d
            val cx = width / 2f
            val cy = height / 2f
            val halfW = 9f * d
            val gap = 4.6f * d
            canvas.drawLine(cx - halfW, cy - gap, cx + halfW, cy - gap, paint)
            canvas.drawLine(cx - halfW, cy, cx + halfW, cy, paint)
            canvas.drawLine(cx - halfW, cy + gap, cx + halfW, cy + gap, paint)
        }
    }

    private class SortRowView(
        context: Context,
        entry: PlayerActionOrder.Entry,
        indexOneBased: Int,
        private var showTopSeparator: Boolean,
        private val dp: (Float) -> Int,
    ) : LinearLayout(context) {
        private val sepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SEPARATOR_COLOR
            strokeWidth = dp(0.75f).coerceAtLeast(1).toFloat()
        }
        private val dragHighlight = GradientDrawable().apply {
            setColor(0x3D0A84FF)
            cornerRadius = dp(14f).toFloat()
        }
        private val indexBadge: TextView
        val gripView: View

        init {
            tag = entry
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18f), 0, dp(4f), 0)

            indexBadge = TextView(context).apply {
                text = indexOneBased.toString()
                setTextColor(ACCENT_BLUE)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x220A84FF)
                }
            }
            addView(indexBadge, LayoutParams(dp(24f), dp(24f)))

            addView(TextView(context).apply {
                text = entry.title
                setTextColor(Color.WHITE)
                textSize = 16.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(0, -2, 1f).apply {
                marginStart = dp(12f)
                marginEnd = dp(8f)
            })

            gripView = GripIconView(context).apply {
                contentDescription = "拖动排序 ${entry.title}"
            }
            addView(gripView, LayoutParams(dp(60f), LayoutParams.MATCH_PARENT))
        }

        fun setIndexNumber(n: Int) {
            indexBadge.text = n.toString()
        }

        fun setShowTopSeparator(show: Boolean) {
            if (showTopSeparator != show) {
                showTopSeparator = show
                invalidate()
            }
        }

        fun setDragging(dragging: Boolean) {
            background = if (dragging) dragHighlight else null
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (showTopSeparator && background == null) {
                val left = dp(54f).toFloat()
                canvas.drawLine(left, 0.5f, width.toFloat(), 0.5f, sepPaint)
            }
        }
    }
}

@Composable
private fun AmppMoreSheetGlassSurface(backdrop: Backdrop) {
    val shape = RoundedCornerShape(topStart = 38.dp, topEnd = 38.dp, bottomStart = 28.dp, bottomEnd = 28.dp)
    Box(
        Modifier
            .fillMaxSize()
            .compatDrawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(24.dp.toPx())
                    lens(12.dp.toPx(), 18.dp.toPx())
                },
                onDrawSurface = {
                    drawRect(androidx.compose.ui.graphics.Color(0xFF1C1C1E).copy(alpha = 0.62f))
                },
                fallbackSurface = {
                    drawRect(androidx.compose.ui.graphics.Color(0xF21C1C1E))
                },
            )
            .clip(shape),
    )
}
