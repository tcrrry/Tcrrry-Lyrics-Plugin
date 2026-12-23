package com.tcrrry.artistradio

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

/**
 * Song-menu quick action floating glass bubble built 1:1 to `Tcrrry-Lyrics-Plugin` specifications:
 * - Centered floating 24dp frosted glass bubble (`standardWidth = min(screenW - 48dp, 520dp)`, max height 86%)
 * - Transparent 28dp GPU RenderEffect blurred backdrop + WCAG 4.5:1 translucent wash (`0.32..0.72` / `0.52..0.72`)
 *   + top 36% specular sheen + 1dp luminous border (`0x52FFFFFF` / `0x90FFFFFF`) + airy `0x33000000` scrim
 * - Click-origin bloom reveal (`0.08 -> 1.0`, `340ms`) & `RadioContainerMorph` shrink-back conceal (`340ms`)
 * - Exact `SettingsGlassControls` materials (`18dp` cards, `14dp` glass buttons, `48dp` actions, `46dp` chips,
 *   `60dp` menu rows with `23sp ›`, `50dp` binary toggle, `10dp` paired actions, `0.985f` press scale)
 * - Real AM++ host Liquid Glass segmented controls (`HostLiquidBottomTabs` / `HostLiquidBottomTab`, `bleedDp = 32`)
 *   on Android 13+, with clean native frosted fallback on older hosts.
 */
internal class QuickSheet(
    val app: ArtistRadio,
    private val activity: Activity,
    @Suppress("UNUSED_PARAMETER") private val anchorView: View,
    val a: Artist,
    private var song: Track,
    val stations: () -> Unit,
) {
    private val ctx: Context = activity
    private val colors: RadioColors = RadioTheme.colors(ctx)
    private val dark: Boolean get() = colors.dark
    private val prefs: QuickSettings = app.quick
    private val gen: Long = app.accountGeneration
    private val g: Group? = app.player.group
    private val openDialogs = mutableListOf<Dialog>()

    private var dialog: Dialog? = null
    private var joining=false
    private var page="home"
    private var relatedArtist=prefs.similarArtist
    private var relatedCount=prefs.similarCount
    private var source=prefs.source
    private var quantity=if(prefs.endless) 0 else prefs.count
    private var artistTarget=false
    private var amount=prefs.frequency
    private var reduce=prefs.reduceMode
    private var reduction=prefs.reduction
    private val reductions=listOf(75,50,25,10)
    private var albumRows=emptyList<Track>()
    private var albumSlot:LinearLayout?=null
    private var duration=if(prefs.permanent) 0 else prefs.days
    private val sources=listOf("热门","未听","歌手电台")
    private val counts=listOf(5,10,20,30,0)
    private val durations=listOf(1,3,7,30,90,0)
    private val factors=listOf(125,150,200,300,500)
    private var undoRules: List<Preference>? = null

    private var liquidBackdrop: RadioLiquidBackdrop? = null
    private var nativeBackdrop: RadioFrostedBackdrop? = null
    private var glassHostContext: Context? = null
    private var backdropCaptured: Boolean = false

    private lateinit var frame: FrameLayout
    private lateinit var headerSlot: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout

    private var artworkView: ImageView? = null
    private var headerSubtitleTv: TextView? = null
    private fun dp(n: Int): Int = RadioTheme.dp(ctx, n)
    private fun dpF(n: Float): Float = RadioTheme.dpF(ctx, n)
    private fun validSheet(): Boolean = gen == app.accountGeneration && !app.stopped && prefs === app.quick
    private fun currentWindow(): Window? = dialog?.window ?: activity.window

    private fun trackDialog(d: Dialog) {
        openDialogs.removeAll { !it.isShowing }
        openDialogs += d
    }

    private fun box(horizontal: Boolean = false): LinearLayout = LinearLayout(ctx).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun LinearLayout.put(v: View, w: Int = -1, h: Int = -2, weight: Float = 0f, gap: Int = 0) {
        addView(v, LinearLayout.LayoutParams(w, h, weight).apply { bottomMargin = dp(gap) })
    }

    private fun label(
        s: String,
        size: Float = 14f,
        col: Int = colors.text,
        weight: Int = 400,
        numeric: Boolean = false,
    ): TextView = TextView(ctx).apply {
        text = s
        if (numeric) {
            RadioType.applyNumeric(this, size, col, weight)
        } else {
            when {
                weight >= 700 -> RadioType.applyTitle(this, size, col, strong = true)
                weight >= 600 -> RadioType.applyTitle(this, size, col, strong = false)
                weight >= 500 -> RadioType.applyMedium(this, size, col)
                else -> RadioType.applyBody(this, size, col)
            }
        }
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun TextView.short() {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    /** Exact `TcrrryLyricsSettingsUi.card` on transparent frosted glass (`18dp` radius). */
    private fun glassCard(paddingV: Int = 14, paddingH: Int = 16): LinearLayout = box().apply {
        background = RadioGlass.card(ctx, colors, radiusDp = 18f, onFrost = true)
        setPadding(dp(paddingH), dp(paddingV), dp(paddingH), dp(paddingV))
    }

    /** Exact `TcrrryLyricsSettingsUi.action` (`48dp`) & `chip` (`46dp`) glass button on frost (`14dp` radius). */
    private fun glassBtn(
        s: String,
        filled: Boolean = false,
        accent: Boolean = false,
        destructive: Boolean = false,
        chip: Boolean = false,
        numeric: Boolean = false,
        onClick: (View) -> Unit,
    ): TextView = label(
        s = s,
        size = if (chip) 13f else 13.5f,
        col = when {
            filled -> colors.onPrimary
            destructive -> colors.destructive
            accent -> colors.primary
            else -> colors.text
        },
        weight = if (filled || accent) 600 else 500,
        numeric = numeric,
    ).apply {
        gravity = Gravity.CENTER
        short()
        minimumHeight = dp(if (chip) 46 else 48)
        setPadding(
            dp(if (chip) 8 else 12),
            dp(8),
            dp(if (chip) 8 else 12),
            dp(8),
        )
        background = RadioGlass.button(
            ctx,
            colors,
            filled = filled,
            accent = accent,
            destructive = destructive,
            onFrost = true,
            radiusDp = 14f,
        )
        RadioGlass.attachLyricsPressScale(this)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (validSheet()) onClick(it) else dismiss()
        }
    }

    /** Exact `TcrrryLyricsSettingsUi.pairedActions` (`5dp + 5dp = 10dp` gap). */
    private fun pairedActions(first: View, second: View, firstWeight: Float = 1f, secondWeight: Float = 1f): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
            addView(first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, firstWeight).apply {
                marginEnd = dp(5)
            })
            addView(second, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, secondWeight).apply {
                marginStart = dp(5)
            })
        }

    /** Exact `TcrrryLyricsSettingsUi.menuRow` (`60-64dp`, `16dp` pad, `15.5sp` title, `12sp` summary, `23sp ›`). */
    private fun menuRow(
        title: String,
        subtitle: String = "",
        endBadge: String = "›",
        accent: Boolean = false,
        onClick: (View) -> Unit,
    ): LinearLayout {
        val row = box(true).apply {
            background = RadioGlass.button(ctx, colors, accent = accent, onFrost = true, radiusDp = 14f)
            RadioGlass.attachLyricsPressScale(this)
            setPadding(dp(16), dp(10), dp(14), dp(10))
            minimumHeight = dp(if (subtitle.isEmpty()) 54 else 62)
            isClickable = true
            isFocusable = true
        }
        val col = box()
        col.put(label(title, 15.5f, if (accent) colors.primary else colors.text, weight = 500).apply { short() })
        if (subtitle.isNotEmpty()) {
            col.addView(
                label(subtitle, 12f, colors.secondary).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) },
            )
        }
        row.put(col, 0, -2, 1f)
        if (endBadge.isNotEmpty()) {
            val isChevron = endBadge == "›"
            if (isChevron) {
                row.put(
                    label("›", 23f, colors.muted, weight = 400).apply { gravity = Gravity.CENTER },
                    dp(26),
                    dp(40),
                )
            } else {
                row.put(
                    label(endBadge, 12f, colors.primary, weight = 600, numeric = true).apply {
                        gravity = Gravity.CENTER
                        background = RadioGlass.badge(ctx, colors, accent = true)
                        setPadding(dp(9), dp(3), dp(9), dp(3))
                    },
                    -2,
                )
            }
        }
        row.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (validSheet()) onClick(it) else dismiss()
        }
        return row
    }

    private fun updateChipRowSelection(row: LinearLayout, selectedIdx: Int, numeric: Boolean = false) {
        for (idx in 0 until row.childCount) {
            val tv = row.getChildAt(idx) as? TextView ?: continue
            val accent = idx == selectedIdx
            val col = if (accent) colors.primary else colors.text
            val weight = if (accent) 600 else 500
            if (numeric) {
                RadioType.applyNumeric(tv, 13f, col, weight)
            } else if (accent) {
                RadioType.applyTitle(tv, 13f, col, strong = false)
            } else {
                RadioType.applyMedium(tv, 13f, col)
            }
            tv.background = RadioGlass.button(ctx, colors, accent = accent, onFrost = true, radiusDp = 14f)
        }
    }

    /** Exact `TcrrryLyricsSettingsUi.chip` strip for one-shot action picks (e.g. `5/10/20/30/∞`, multipliers, rest days). */
    private fun chipRow(
        items: List<String>,
        selectedIdx: Int = -1,
        numeric: Boolean = false,
        onSelect: (Int) -> Unit,
    ): LinearLayout {
        val row = box(true)
        items.forEachIndexed { idx, caption ->
            val btn = glassBtn(
                caption,
                accent = idx == selectedIdx,
                chip = true,
                numeric = numeric,
            ) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onSelect(idx)
            }
            row.addView(
                btn,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx > 0) marginStart = dp(7)
                },
            )
        }
        return row
    }

    /**
     * Real AM++ Liquid Glass segmented control (`RadioLiquidSegmentedControl` -> `HostLiquidBottomTabs`),
     * automatically falling back to `AnimatedSegmentedControl` if Compose / Backdrop is unavailable.
     */
    private fun liquidSegmented(
        heading: String,
        choices: List<String>,
        selected: Int,
        onSelect: (Int) -> Unit,
    ): View {
        val control = runCatching {
            RadioLiquidSegmentedControl(ctx, heading, choices, selected) { idx ->
                if (validSheet()) onSelect(idx) else dismiss()
            }
        }.getOrElse {
            AnimatedSegmentedControl(
                context = ctx,
                choices = choices,
                initialSelected = selected,
                accentIndicator = true,
                compact = false,
            ) { idx ->
                if (validSheet()) onSelect(idx) else dismiss()
            }
        }
        return control
    }

    private fun attachActiveLiquidControls() {
        val backdrop = liquidBackdrop ?: return
        if (!backdropCaptured) return
        val hostCtx = glassHostContext ?: runCatching {
            RadioGlassResources.createGlassContext(ctx, dark = colors.dark)
        }.getOrNull()?.also { glassHostContext = it } ?: return
        runCatching { attachRadioLiquidControls(frame, backdrop, colors, hostCtx) }
    }

    private fun dismiss() {
        dialog?.dismiss()
    }

    fun open() {
        val origin = RadioDialogMotion.origin()
        val returnTarget = RadioDialogMotion.returnTarget()
        val dm = ctx.resources.displayMetrics
        val density = dm.density
        val heightFraction = 0.86f

        headerSlot = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }
        body = box().apply {
            gravity = Gravity.TOP
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(18), dp(12), dp(18), dp(18))
        }
        scroll = object : ScrollView(ctx) {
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
            setFadingEdgeLength(dp(18))
            clipChildren = false
            clipToPadding = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }

        val hostWin = activity.window
        val canCaptureHost = hostWin != null && hostWin.decorView.width > 0 && hostWin.decorView.height > 0
        val plateView: View = if (canCaptureHost && Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val v = RadioLiquidFrostedView(ctx, 24f)
                val b = RadioLiquidBackdrop(hostWin, colors.dark, v)
                v.backdrop = b
                liquidBackdrop = b
                v
            }.getOrElse {
                buildNativePlate(hostWin)
            }
        } else {
            buildNativePlate(hostWin)
        }

        frame = object : FrameLayout(ctx) {
            override fun onMeasure(wSpec: Int, hSpec: Int) {
                val w = MeasureSpec.getSize(wSpec)
                val maxH = minOf(
                    (resources.displayMetrics.heightPixels * heightFraction).toInt(),
                    if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(hSpec),
                )
                headerSlot.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST),
                )
                val headerH = headerSlot.measuredHeight
                scroll.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec((maxH - headerH).coerceAtLeast(0), MeasureSpec.AT_MOST),
                )
                val totalH = (headerH + scroll.measuredHeight).coerceAtMost(maxH)
                setMeasuredDimension(w, totalH)
                plateView.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(totalH, MeasureSpec.EXACTLY),
                )
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val w = r - l
                val h = b - t
                plateView.layout(0, 0, w, h)
                val headerH = headerSlot.measuredHeight
                headerSlot.layout(0, 0, w, headerH)
                scroll.layout(0, headerH, w, h)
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
            addView(plateView, FrameLayout.LayoutParams(-1, -1))
            addView(headerSlot, FrameLayout.LayoutParams(-1, -2))
            addView(scroll, FrameLayout.LayoutParams(-1, -2))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    runCatching { releaseRadioLiquidControls(this@apply) }
                    liquidBackdrop?.close()
                    liquidBackdrop = null
                    nativeBackdrop?.close()
                    nativeBackdrop = null
                }
            })
        }

        // Exact Tcrrry-Lyrics-Plugin scrim & centered floating bubble width (`mainPage = true`)
        val scrim = View(ctx).apply {
            setBackgroundColor(0x33000000)
            alpha = 0f
        }
        val standardWidth = minOf(dm.widthPixels - dp(48), dp(520))
        val overlay = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            addView(scrim, FrameLayout.LayoutParams(-1, -1))
            addView(frame, FrameLayout.LayoutParams(standardWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }

        var stopReveal: (() -> Unit)? = null
        val themeRes = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
        val d = object : Dialog(ctx, themeRes) {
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
                    activity.window?.decorView?.systemUiVisibility?.let {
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
                if (completing || !isShowing || activity.isFinishing || activity.isDestroyed) {
                    runCatching { releaseRadioLiquidControls(frame) }
                    liquidBackdrop?.close()
                    nativeBackdrop?.close()
                    super.dismiss()
                    return
                }
                if (!closing) {
                    closing = true
                    stopReveal?.invoke()
                    overlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    RadioDialogMotion.conceal(frame, scrim, returnTarget?.bounds(), background = plateView) {
                        completing = true
                        runCatching { releaseRadioLiquidControls(frame) }
                        liquidBackdrop?.close()
                        nativeBackdrop?.close()
                        if (isShowing) super.dismiss()
                    }
                }
            }
        }

        dialog = d
        d.setCancelable(true)
        d.setOnKeyListener { _, code, e ->
            if (code == KeyEvent.KEYCODE_BACK && page != "home") {
                if (e.action == KeyEvent.ACTION_UP) {
                    render("home", backAnim = true)
                }
                true
            } else false
        }
        d.setOnDismissListener {
            if(joining && validSheet() && !activity.isDestroyed && !activity.isFinishing) stations()
            openDialogs.toList().forEach { runCatching { if (it.isShowing) it.dismiss() } }
            openDialogs.clear()
        }
        d.setOnShowListener {
            scrim.setOnClickListener { d.dismiss() }
            stopReveal = RadioDialogMotion.reveal(frame, scrim, origin, background = plateView) { ready ->
                val lb = liquidBackdrop
                val nb = nativeBackdrop
                when {
                    lb != null -> lb.capture { ok ->
                        backdropCaptured = ok
                        if (ok) attachActiveLiquidControls()
                        ready()
                    }
                    nb != null -> nb.capture { ok ->
                        backdropCaptured = ok
                        ready()
                    }
                    else -> ready()
                }
            }
        }

        render("home", animate = false)
        d.show()
        val seed=song
        app.playlistNet.execute {
            val rows=runCatching { app.catalog.albumRemainder(seed) }.getOrDefault(emptyList())
            app.main.post {
                if(validSheet() && d.isShowing && rows.isNotEmpty()) {
                    albumRows=rows
                    if(page=="home") showAlbum()
                }
            }
        }

    }

    private fun buildNativePlate(hostWin: Window?): RadioFrostedView {
        val v = RadioFrostedView(ctx, 24f)
        if (hostWin != null && hostWin.decorView.width > 0 && hostWin.decorView.height > 0) {
            nativeBackdrop = runCatching { RadioFrostedBackdrop(hostWin, colors.dark, v) }.getOrNull()
            v.backdrop = nativeBackdrop
        }
        return v
    }

    private fun buildCloseButton(): TextView = label("✕", 14f, colors.secondary, weight = 600).apply {
        gravity = Gravity.CENTER
        contentDescription = "关闭"
        background = RadioGlass.button(ctx, colors, onFrost = true, radiusDp = 17f)
        RadioGlass.attachLyricsPressScale(this)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            dismiss()
        }
    }

    private fun rebuildHeader(subTitle: String? = null, backTarget: String = "home") {
        headerSlot.removeAllViews()
        val container = box().apply {
            setPadding(dp(18), dp(16), dp(18), 0)
        }
        if (subTitle == null) {
            val row = box(true)
            val artwork = ImageView(ctx).apply {
                elevation = dpF(2f)
            }
            artworkView = artwork
            row.put(artwork, dp(48), dp(48))
            val coverUrls = listOf(song.art, a.displayArt).filter { it.startsWith("https://") }.take(1)
            app.art.load(artwork, coverUrls, round = false, portraitCrop = false)

            val info = box().apply { setPadding(dp(12), 0, dp(8), 0) }
            info.put(label(song.title.ifBlank { "高级电台" }, 17.5f, colors.text, weight = 600).apply { short() }, gap = 2)
            val subText = listOf(a.name, song.album).filter { it.isNotBlank() }.joinToString(" · ")
            val subTv = label(subText.ifBlank { "高级电台" }, 12.5f, colors.secondary).apply { short() }
            headerSubtitleTv = subTv
            info.put(subTv)
            if (g != null) {
                val stationChip = label("♫ ${g.name}", 11f, colors.primary, weight = 600).apply {
                    short()
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    background = RadioGlass.badge(ctx, colors, accent = true)
                }
                info.addView(stationChip, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            }
            row.put(info, 0, -2, 1f)
            row.put(buildCloseButton(), dp(34), dp(34))
            container.put(row, gap = 12)
        } else {
            artworkView = null
            headerSubtitleTv = null
            val bar = box(true)
            val backBtn = label("‹ 返回", 14f, colors.primary, weight = 600).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(34)
                setPadding(dp(10), dp(5), dp(12), dp(5))
                background = RadioGlass.button(ctx, colors, onFrost = true, radiusDp = 17f)
                RadioGlass.attachLyricsPressScale(this)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    render(backTarget, backAnim = true)
                }
            }
            bar.put(backBtn, -2)
            bar.put(
                label(subTitle, 17f, colors.text, weight = 600).apply {
                    gravity = Gravity.CENTER
                    short()
                    setPadding(dp(6), 0, dp(6), 0)
                },
                0,
                -2,
                1f,
            )
            bar.put(buildCloseButton(), dp(34), dp(34))
            container.put(bar, gap = 12)
        }

        // Hairline translucent divider beneath header
        val divider = View(ctx).apply {
            setBackgroundColor(if (dark) 0x22FFFFFF else 0x16000000)
        }
        container.addView(divider, LinearLayout.LayoutParams(-1, 1))
        headerSlot.addView(container, FrameLayout.LayoutParams(-1, -2))
    }

    private fun render(dest: String = "home", animate: Boolean = true, backAnim: Boolean = false) {
        runCatching { releaseRadioLiquidControls(body) }
        page = dest
        body.removeAllViews()
        scroll.scrollTo(0, 0)

        when(page) {
            "similar" -> {
                rebuildHeader("相似延伸")
                similarOptions()
            }
            "album" -> {
                rebuildHeader("播放专辑")
                val card=glassCard()
                card.put(label(albumRows.firstOrNull()?.album.orEmpty(),15f,colors.text),gap=10)
                listOf("按原曲序","随机播放","只听未听").forEachIndexed { i,title ->
                    card.put(menuRow(title) { playAlbum(i) },gap=6)
                }
                body.put(card)
            }
            "why" -> {
                rebuildHeader("为什么推荐")
                whyRecommended()
            }
            "listen" -> { rebuildHeader("连听歌手"); listenOptions() }
            "boost","rest" -> { rebuildHeader(if(page=="boost") "增加推荐" else "推荐偏好"); preferenceOptions() }
            else -> { rebuildHeader(null); home() }
        }
        if (backdropCaptured) {
            attachActiveLiquidControls()
        }

        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            val shift = dpF(if (backAnim) -14f else 14f)
            body.animate().cancel()
            body.translationX = shift
            body.animate()
                .translationX(0f)
                .setDuration(190L)
                .setInterpolator(RadioGlass.easeOut)
                .start()
        } else {
            body.translationX = 0f
        }
    }

    private fun split(title:String, summary:String, action:()->Unit, details:()->Unit):View {
        val row=box(true)
        val main=menuRow(title,summary,endBadge="") { action() }
        row.put(main,0,-2,1f)
        val arrow=label("›",24f,colors.primary,weight=500).apply {
            gravity=Gravity.CENTER
            contentDescription=title+"详情"
            background=RadioGlass.button(ctx,colors,onFrost=true,radiusDp=14f)
            RadioGlass.attachLyricsPressScale(this)
            setOnClickListener { if(validSheet()) details() }
        }
        row.addView(arrow,LinearLayout.LayoutParams(dp(48),dp(62)).apply { marginStart=dp(5) })
        return row
    }

    private fun timeText(days:Int)=if(days==0) "永久" else "$days 天"
    private fun countText(count:Int)=if(count==0) "无限" else "$count 首"

    private fun showAlbum() {
        val slot=albumSlot ?: return
        if(albumRows.isEmpty()) return
        slot.removeAllViews()
        slot.put(split("播放专辑","其余 "+albumRows.size+" 首",{ playAlbum(0) },{render("album")}),gap=6)
    }

    private fun playAlbum(mode:Int) {
        if(app.player.looping) return app.toast("请先结束连听")
        val tracks=when(mode) {
            1 -> albumRows.shuffled()
            2 -> {
                val history=app.buildFamiliarityContext(g ?: Group())
                albumRows.filterNot { history.isHeard(it) }
            }
            else -> albumRows
        }
        if(tracks.isEmpty()) return app.toast("没有未听曲目")
        val session=app.player.session
        dismiss()
        app.player.withQueue { anchor ->
            if(validSheet()) app.player.quickInsert(tracks,tracks.size,false,gen,session,anchor)
        }
    }

    private fun home() {
        val play=glassCard(9,9)
        val count=if(prefs.endless) 0 else prefs.count
        play.put(split("连听歌手",if(prefs.source==3) "AM 歌手电台" else sources[prefs.source-1]+" · "+countText(count),{
            listen(prefs.source,count)
        },{
            source=prefs.source
            quantity=count
            render("listen")
        }),gap=6)
        play.put(split("相似延伸",(if(prefs.similarArtist)"歌手" else "歌曲")+" · "+countText(prefs.similarCount),{
            extend(prefs.similarArtist,prefs.similarCount)
        },{
            relatedArtist=prefs.similarArtist
            relatedCount=prefs.similarCount
            render("similar")
        }),gap=6)
        albumSlot=box().also { play.put(it) }
        showAlbum()
        play.put(menuRow("加入电台") { joining=true; dismiss() })
        body.put(play,gap=12)

        val adjust=glassCard(9,9)
        adjust.put(split("增加推荐",(if(prefs.preferArtist)"歌手" else "歌曲")+" · "+formatQuickMult(prefs.frequency),{
            applyRule(prefs.preferArtist,prefs.frequency,0)
        },{
            artistTarget=prefs.preferArtist
            amount=prefs.frequency
            render("boost")
        }),gap=6)
        val days=if(prefs.permanent) 0 else prefs.days
        val negativeTitle=if(prefs.reduceMode)"减少推荐" else if(days==0)"永久屏蔽" else "暂停推荐"
        val negativeHint=(if(prefs.negativeArtist)"歌手" else "歌曲")+" · "+
            if(prefs.reduceMode) formatQuickMult(prefs.reduction) else timeText(days)
        adjust.put(split(negativeTitle,negativeHint,{
            applyRule(prefs.negativeArtist,if(prefs.reduceMode)prefs.reduction else 0,if(prefs.reduceMode)0 else days)
        },{
            artistTarget=prefs.negativeArtist
            reduce=prefs.reduceMode
            reduction=prefs.reduction
            duration=days
            render("rest")
        }))
        body.put(adjust,gap=10)
        app.player.provenanceFor(song)?.let { prov ->
            body.put(menuRow("为什么推荐", prov.summaryTitle()) { render("why") }, gap = 6)
        }
        if(app.player.canUndo) body.put(menuRow(app.player.loopStopLabel,endBadge="↶") {
            app.player.undoQuick()
            dismiss()
        },gap=6)
        undoRules?.let { old ->
            body.put(menuRow("撤销偏好",endBadge="↶") {
                prefs.rules=old
                undoRules=null
                changed()
                render()
            })
        }
    }

    private fun whyRecommended() {
        val prov = app.player.provenanceFor(song)
        val card = glassCard()
        if (prov == null) {
            card.put(label("这首歌并非由本插件本次推荐入队。", 13.5f, colors.secondary))
        } else {
            card.put(label(song.title.ifBlank { "当前曲目" }, 16f, colors.text, weight = 600).apply { short() }, gap = 3)
            card.put(label(a.name, 12.5f, colors.secondary).apply { short() }, gap = 12)
            val lines = prov.detailLines()
            lines.forEachIndexed { idx, line ->
                card.put(
                    label(line, 13.5f, if (idx == 0) colors.primary else colors.text, weight = if (idx == 0) 600 else 400),
                    gap = if (idx == lines.lastIndex) 0 else 8,
                )
            }
        }
        body.put(card)
    }

    private fun similarOptions() {
        val choices = glassCard()
        val resolvedId = app.resolved[a.id] ?: a.id
        val shelf = app.player.homeSources.find(a.name, resolvedId)
        val summaryTv = label("", 12f, colors.secondary)
        val excludeSwitch = AnimatedGlassSwitchRow(
            ctx,
            "排除原歌手",
            initialChecked = if (relatedArtist) prefs.excludeSimilarArtist else prefs.excludeSongArtist,
            onFrost = true,
        ) { checked ->
            if (validSheet()) {
                if (relatedArtist) prefs.excludeSimilarArtist = checked else prefs.excludeSongArtist = checked
                app.save()
            }
        }
        val cleanVersionSwitch = AnimatedGlassSwitchRow(
            ctx,
            "过滤伴奏 / Live / 混音",
            initialChecked = prefs.similarCleanVersions,
            onFrost = true,
        ) { checked ->
            if (validSheet()) {
                prefs.similarCleanVersions = checked
                app.save()
            }
        }
        val endlessHintTv = label("", 12f, colors.secondary)
        val startBtn = glassBtn("", filled = true) { extend(relatedArtist, relatedCount) }
        lateinit var qtyRow: LinearLayout

        fun syncSimilarUi(animateSwitch: Boolean = false) {
            val profileCount=app.amExploreStore.profileSimilarFor(resolvedId).size
            summaryTv.text = when {
                !relatedArtist -> "按 AM 单曲电台顺序插播"
                profileCount==0 -> shelf.summary()
                else -> (if(shelf.available) shelf.summary()+" · " else "")+"艺人页 $profileCount 位"
            }
            excludeSwitch.setChecked(
                if (relatedArtist) prefs.excludeSimilarArtist else prefs.excludeSongArtist,
                animated = animateSwitch,
            )
            updateChipRowSelection(qtyRow, extensionSizes.indexOf(relatedCount), numeric = true)
            endlessHintTv.text = if (relatedArtist) {
                "自动续播相似歌手，可随时结束，继续原队列"
            } else {
                "自动续播相似歌曲，可随时结束，继续原队列"
            }
            endlessHintTv.visibility = if (relatedCount == 0) View.VISIBLE else View.GONE
            startBtn.text = if (relatedCount == 0) "开始无限延伸" else "从下一首开始"
        }

        choices.put(
            liquidSegmented("模式", listOf("相似歌曲", "相似歌手"), if (relatedArtist) 1 else 0) { idx ->
                relatedArtist = idx == 1
                syncSimilarUi(animateSwitch = true)
            },
            gap = 12,
        )
        choices.put(summaryTv, gap = 10)
        choices.put(excludeSwitch, gap = 8)
        choices.put(cleanVersionSwitch, gap = 14)
        choices.put(label("数量", 13f, colors.secondary), gap = 8)
        qtyRow = chipRow(
            extensionSizes.map { if (it == 0) "∞" else it.toString() },
            extensionSizes.indexOf(relatedCount),
            numeric = true,
        ) { idx ->
            relatedCount = extensionSizes[idx]
            syncSimilarUi()
        }
        choices.put(qtyRow, gap = 10)
        choices.put(endlessHintTv, gap = 10)
        choices.put(startBtn)
        syncSimilarUi()
        body.put(choices)
    }

    private fun extend(artist:Boolean,count:Int) {
        if(app.player.looping) return app.toast("请先${app.player.loopStopLabel}")
        prefs.similarArtist=artist
        prefs.similarCount=count
        app.save()
        dismiss()
        app.player.extendNative(song,a,artist,count)
    }

    private fun listenOptions() {
        val card=glassCard()
        card.put(label(a.name,15f,colors.text,weight=600).apply { short() },gap=12)

        val nativeBox = box().apply {
            put(label("由 Apple Music 接管播放，可能包含其他歌手。", 13f, colors.secondary), gap = 12)
            put(glassBtn("启动歌手电台", filled = true) { listen(3, 0) })
        }
        val endlessHintTv = label("", 12f, colors.secondary)
        lateinit var qtyRow: LinearLayout
        val customBox = box().apply {
            put(label("数量", 13f, colors.secondary), gap = 8)
            qtyRow = chipRow(counts.map { if (it == 0) "∞" else it.toString() }, counts.indexOf(quantity), true) {
                quantity = counts[it]
                updateChipRowSelection(qtyRow, it, numeric = true)
                endlessHintTv.text = if (source == 2) "未听作品播完后返回原队列" else "可随时结束，继续原队列"
                endlessHintTv.visibility = if (quantity == 0) View.VISIBLE else View.GONE
            }
            put(qtyRow, gap = 10)
            put(endlessHintTv, gap = 10)
            put(glassBtn("开始连听", filled = true) { listen(source, quantity) })
        }

        fun syncListenUi() {
            nativeBox.visibility = if (source == 3) View.VISIBLE else View.GONE
            customBox.visibility = if (source != 3) View.VISIBLE else View.GONE
            endlessHintTv.text = if (source == 2) "未听作品播完后返回原队列" else "可随时结束，继续原队列"
            endlessHintTv.visibility = if (quantity == 0) View.VISIBLE else View.GONE
        }

        card.put(
            liquidSegmented("来源", sources, (source - 1).coerceIn(0, sources.lastIndex)) { idx ->
                source = idx + 1
                syncListenUi()
            },
            gap = 14,
        )
        card.put(nativeBox)
        card.put(customBox)
        syncListenUi()
        body.put(card)
    }

    private fun preferenceOptions() {
        val more=page=="boost"
        val card=glassCard()
        card.put(liquidSegmented("对象",listOf("歌曲","歌手"),if(artistTarget)1 else 0) {
            artistTarget=it==1
        },gap=14)
        if(!more) card.put(liquidSegmented("推荐偏好",listOf("减少推荐","暂停推荐"),if(reduce)0 else 1) {
            reduce=it==0
            render("rest",false)
        },gap=12)
        val options=if(more) factors else if(reduce) reductions else durations
        fun selection()=if(more) amount else if(reduce) reduction else duration
        val chunks = options.chunked(3)
        val rows = mutableListOf<LinearLayout>()
        fun syncChips() {
            val selected = selection()
            chunks.forEachIndexed { rIdx, chunk ->
                updateChipRowSelection(rows[rIdx], chunk.indexOf(selected), numeric = true)
            }
        }
        chunks.forEach { chunk ->
            val row = chipRow(
                chunk.map { if(more || reduce)formatQuickMult(it) else timeText(it) },
                chunk.indexOf(selection()),
                true,
            ) {
                if(more) amount=chunk[it] else if(reduce) reduction=chunk[it] else duration=chunk[it]
                syncChips()
            }
            rows += row
            card.put(row, gap = 8)
        }
        card.put(glassBtn("确定",filled=true) {
            applyRule(artistTarget,if(more || reduce)selection() else 0,if(more || reduce)0 else duration)
        })
        body.put(card)
    }

    private fun changed() {
        app.save()
        app.onQuickUpdated?.invoke()
        app.player.group?.let { if(!prefs.stationOnly || it===g) app.player.changed(it) }
    }

    private fun applyRule(artist:Boolean,percent:Int,days:Int) {
        if(prefs.stationOnly && (g==null || app.player.group!==g)) return app.toast("请先播放歌手电台")
        val target=if(artist) "a:"+a.id else "s:"+song.id
        val name=if(artist)a.name else song.title
        fun commit() {
            if(!validSheet()) return
            undoRules=prefs.rules
            if(percent<100) {
                prefs.reduceMode=percent>0
                prefs.negativeArtist=artist
                if(percent>0) prefs.reduction=percent
            }
            if(percent==0) {
                prefs.permanent=days==0
                if(days>0) prefs.days=days
            } else if(percent>100) {
                prefs.preferArtist=artist
                prefs.frequency=percent
            }
            val scopeStation = if(prefs.stationOnly)g?.id.orEmpty() else ""
            val nowMs = System.currentTimeMillis()
            prefs.set(Preference(target,name,percent,if(days==0)0L else nowMs+days*86400000L,scopeStation), nowMs)
            changed()
            val blockedNow = percent > 0 && prefs.hasActiveRestriction(target, scopeStation, nowMs)
            app.toast(
                when {
                    percent == 0 -> "$name · ${timeText(days)}"
                    blockedNow -> "$name · 已记为 ${formatQuickMult(percent)}（休息/屏蔽解除后生效）"
                    else -> "$name · ${formatQuickMult(percent)}"
                },
            )
            render()
        }
        if(percent==0 && days==0) RadioDialogs.showConfirmBubble(
            context=ctx,title="永久屏蔽？",message=name,confirmLabel="屏蔽",destructive=true,
            backdropWindow=currentWindow(),track=::trackDialog
        ) { commit() } else commit()
    }

    private fun listen(mode:Int,count:Int) {
        if(app.player.looping) return app.toast("请先${app.player.loopStopLabel}")
        if(mode==3) {
            RadioDialogs.showConfirmBubble(
                context=ctx,title="播放 "+a.name+" 电台？",
                message="立即切歌并替换待播队列。由 Apple Music 选歌，不受连听数量和比例限制。",
                confirmLabel="播放电台",destructive=false,backdropWindow=currentWindow(),track=::trackDialog
            ) {
                if(validSheet()) {
                    val ver=app.player.session
                    dismiss()
                    app.playlistNet.execute {
                        val id=runCatching { app.resolved[a.id] ?: app.catalog.resolve(a.copy(example=song.id)) }.getOrNull()
                        app.main.post {
                            if(!validSheet() || app.player.session!=ver) return@post
                            if(id==null || !valid(id)) app.toast("未找到歌手 ID")
                            else app.player.startNativeArtist(id,a.name) {
                                prefs.source=3
                                app.save()
                            }
                        }
                    }
                }
            }
            return
        }
        prefs.source=mode
        prefs.endless=count==0
        if(count>0) prefs.count=count
        app.save()
        val session=app.player.session
        val position=prefs.position
        val history=if(mode==2)app.buildFamiliarityContext(g?:Group()) else null
        val library=app.songs[a.id].orEmpty()
        val cached=app.remote[a.id].orEmpty()
        val station=g?.let { Group(it.json()) }
        val (blocked,names)=app.blockedSnapshot(station)
        dismiss()
        app.player.withQueue { anchor ->
            if(!validSheet() || session!=app.player.session) return@withQueue
            app.playlistNet.execute {
                val result=runCatching {
                    val id=app.resolved[a.id] ?: app.catalog.resolve(a) ?: error("artist")
                    val artist=a.copy(id=id)
                    val rows=if(mode==1) app.catalog.popular(artist) else {
                        val remote=cached.ifEmpty { app.catalog.cached(id) }.ifEmpty { runCatching { app.catalog.songs(id) }.getOrDefault(emptyList()) }
                        mergeTrackPools(library,remote).shuffled()
                    }
                    rows.filter {
                        it.id!=song.id && it.key!=song.key && (it.aid==id || it.aid==a.id || norm(a.name) in mainNames(it.name)) &&
                            (station==null || station.accept(it,artist,blocked,names)) && history?.isHeard(it)!=true
                    }
                }
                app.main.post {
                    if(!validSheet() || session!=app.player.session) return@post
                    val rows=result.getOrNull()
                    if(rows.isNullOrEmpty()) app.toast(if(mode==1)"没有可用排行" else "没有其他符合条件的歌")
                    else app.player.quickInsert(rows,if(count==0)10 else count,position==1,gen,session,anchor,
                        immediate=position==2,repeatMode=if(count==0)mode else -1)
                }
            }
        }
    }
}
