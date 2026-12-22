package com.tcrrry.artistradio

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class WeightTier(val label: String) {
    LOW("低频减少"),
    NORMAL("默认等权"),
    HIGH("高频优先"),
}

internal fun formatWeightMult(weight: Int): String {
    val clamped = weight.coerceIn(25, 400)
    val value = clamped / 100.0
    val formatted = when {
        clamped % 100 == 0 -> "${clamped / 100}"
        clamped % 10 == 0 -> String.format(Locale.US, "%.1f", value)
        else -> String.format(Locale.US, "%.2f", value)
    }
    return "${formatted}×"
}

/**
 * Logarithmic slider mapping (`0..200` <-> `25..400` weight):
 * places `0.25× / 0.5× / 1× / 2× / 4×` at evenly spaced `0 / 50 / 100 / 150 / 200` detents
 * with `1×` dead-center while hitting every 5-unit step cleanly (including 1.5×, 2.5×, 3×, 3.5×).
 */
internal fun weightFromLogPos(pos: Int): Int {
    val p = pos.coerceIn(0, 200)
    val raw = 25.0 * 2.0.pow(p / 50.0)
    return ((raw / 5.0).roundToInt() * 5).coerceIn(25, 400)
}

internal fun logPosFromWeight(weight: Int): Int {
    val w = weight.coerceIn(25, 400)
    return (50.0 * (ln(w / 25.0) / ln(2.0))).roundToInt().coerceIn(0, 200)
}

internal fun weightTier(weight: Int): WeightTier = when {
    weight < 100 -> WeightTier.LOW
    weight > 100 -> WeightTier.HIGH
    else -> WeightTier.NORMAL
}

internal fun weightSharePercent(weight: Int, selectedCount: Int, otherSum: Int): Double {
    val count = selectedCount.coerceAtLeast(1)
    val total = (otherSum.coerceAtLeast(0) + weight.coerceAtLeast(1) * count).coerceAtLeast(1)
    return 100.0 * weight / total
}

/**
 * Animated capsule toggle pill matching `BinaryTogglePillDrawable` in Tcrrry-Lyrics-Plugin,
 * upgraded with spring-overshoot travel, liquid mid-travel capsule stretch, and smooth color crossfade.
 */
internal class AnimatedTogglePillView(context: Context, initialChecked: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val pillW = (44f * density).roundToInt()
    private val pillH = (26f * density).roundToInt()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density)
    }
    private val rect = RectF()
    private val thumbRect = RectF()
    private var animator: ValueAnimator? = null

    var progress: Float = if (initialChecked) 1f else 0f
        private set

    fun setChecked(checked: Boolean, animated: Boolean = true) {
        val target = if (checked) 1f else 0f
        animator?.cancel()
        if (!animated || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            progress = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 250L
            interpolator = RadioGlass.springOvershoot
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        setMeasuredDimension(pillW, pillH)
    }

    override fun onDraw(canvas: Canvas) {
        val colors = RadioTheme.colors(context)
        val p = progress.coerceIn(0f, 1f)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h * 0.5f

        val offTrack = if (colors.dark) 0x36FFFFFF else 0x26000000
        val onTrack = RadioTheme.withAlpha(colors.filledAccent, 0xEE)
        fillPaint.color = RadioTheme.blend(offTrack, onTrack, p)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        val offStroke = if (colors.dark) 0x4EFFFFFF else 0x24000000
        val onStroke = 0x5EFFFFFF
        strokePaint.color = RadioTheme.blend(offStroke, onStroke, p)
        val inset = strokePaint.strokeWidth * 0.5f
        rect.inset(inset, inset)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        val thumbDia = h - 6f * density
        val thumbR = thumbDia * 0.5f
        val stretch = sin(p * PI).toFloat().coerceAtLeast(0f) * thumbDia * 0.24f
        val drawW = thumbDia + stretch
        val minCenter = radius
        val maxCenter = w - radius
        val rawCenter = minCenter + (maxCenter - minCenter) * progress
        val clampedLeft = (rawCenter - drawW * 0.5f).coerceIn(3f * density, w - 3f * density - drawW)
        val top = 3f * density

        // Soft drop shadow
        fillPaint.color = 0x2E000000
        thumbRect.set(clampedLeft, top + 1.0f * density, clampedLeft + drawW, top + thumbDia + 1.0f * density)
        canvas.drawRoundRect(thumbRect, thumbR, thumbR, fillPaint)

        // Thumb body
        val offThumb = if (colors.dark) 0xFFEBEBF5.toInt() else Color.WHITE
        fillPaint.color = RadioTheme.blend(offThumb, Color.WHITE, p)
        thumbRect.set(clampedLeft, top, clampedLeft + drawW, top + thumbDia)
        canvas.drawRoundRect(thumbRect, thumbR, thumbR, fillPaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }
}

/**
 * Full-width glass toggle row matching `TcrrryLyricsSettingsUi.binaryChoice`,
 * with smooth animated switch pill, title tint transition, and press feedback.
 */
internal class AnimatedGlassSwitchRow(
    context: Context,
    title: String,
    subtitle: String = "",
    initialChecked: Boolean,
    private val onFrost: Boolean = false,
    private val onChanged: (Boolean) -> Unit,
) : LinearLayout(context) {
    private var checkedState = initialChecked
    private val titleView: TextView
    private val subtitleView: TextView?
    private val pill: AnimatedTogglePillView

    var isChecked: Boolean
        get() = checkedState
        set(value) = setChecked(value, animated = true)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = RadioTheme.dp(context, if (subtitle.isBlank()) 50 else 62)
        setPadding(
            RadioTheme.dp(context, 16),
            RadioTheme.dp(context, 12),
            RadioTheme.dp(context, 14),
            RadioTheme.dp(context, 12),
        )
        isClickable = true
        isFocusable = true
        if (onFrost) RadioGlass.attachLyricsPressScale(this) else RadioGlass.attachPressScale(this, 0.985f)

        val col = LinearLayout(context).apply { orientation = VERTICAL }
        val colors = RadioTheme.colors(context)
        titleView = TextView(context).apply {
            text = title
            RadioType.applyMedium(this, 15f, colors.text)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(titleView)
        subtitleView = if (subtitle.isNotBlank()) {
            TextView(context).apply {
                text = subtitle
                RadioType.applyBody(this, 12f, colors.secondary)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }.also {
                col.addView(it, LayoutParams(-1, -2).apply { topMargin = RadioTheme.dp(context, 2) })
            }
        } else null

        addView(col, LayoutParams(0, -2, 1f).apply { marginEnd = RadioTheme.dp(context, 12) })
        pill = AnimatedTogglePillView(context, initialChecked)
        addView(pill, LayoutParams(-2, -2))

        applyVisualState()
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setChecked(!checkedState, animated = true)
            onChanged(checkedState)
        }
    }

    fun setChecked(value: Boolean, animated: Boolean = true) {
        if (checkedState == value) return
        checkedState = value
        pill.setChecked(value, animated)
        applyVisualState()
    }

    fun updateSubtitle(text: String) {
        subtitleView?.text = text
    }

    private fun applyVisualState() {
        val colors = RadioTheme.colors(context)
        background = RadioGlass.button(context, colors, accent = checkedState, onFrost = onFrost, radiusDp = if (onFrost) 14f else 15f)
        titleView.setTextColor(if (checkedState) colors.primary else colors.text)
        subtitleView?.setTextColor(if (checkedState) RadioTheme.withAlpha(colors.primary, 0xCC) else colors.secondary)
        contentDescription = "${titleView.text}，${if (checkedState) "开启" else "关闭"}"
    }
}

/**
 * Pure native sliding capsule segmented control inspired by `SettingsSegmentedControl` & Liquid Bottom Tabs.
 * Features an animated spring-gliding capsule indicator, horizontal drag scrubbing, and zero layout tear-down.
 */
internal class AnimatedSegmentedControl(
    context: Context,
    private val choices: List<String>,
    initialSelected: Int = 0,
    private val accentIndicator: Boolean = true,
    private val compact: Boolean = false,
    private val onSelected: (Int) -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val labels = mutableListOf<TextView>()
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density)
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillRect = RectF()

    var selectedIndex: Int = initialSelected.coerceIn(choices.indices)
        private set
    private var visualIndex: Float = selectedIndex.toFloat()
    private var stretchFactor: Float = 0f
    private var slideAnimator: ValueAnimator? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    init {
        require(choices.size >= 2)
        setWillNotDraw(false)
        val colors = RadioTheme.colors(context)
        val pad = RadioTheme.dp(context, 4)
        setPadding(pad, pad, pad, pad)
        background = if (colors.dark) {
            RadioGlass.layer(context, intArrayOf(0xFF1E1E24.toInt(), 0xFF18181D.toInt()), if (compact) 14f else 18f, 0x2AFFFFFF)
        } else {
            RadioGlass.layer(context, intArrayOf(0xFFE9E9F0.toInt(), 0xFFE2E2EA.toInt()), if (compact) 14f else 18f, 0x16000000)
        }
        val labelHeight = RadioTheme.dp(context, if (compact) 34 else 38)
        val textSp = when {
            compact -> 12.5f
            choices.size >= 4 -> 13.5f
            else -> 14f
        }
        choices.forEachIndexed { idx, caption ->
            val tv = TextView(context).apply {
                text = caption
                RadioType.applyMedium(this, textSp, colors.secondary)
                gravity = Gravity.CENTER
                isSingleLine = true
                maxLines = 1
                minimumHeight = labelHeight
                setPadding(RadioTheme.dp(context, 4), RadioTheme.dp(context, 6), RadioTheme.dp(context, 4), RadioTheme.dp(context, 6))
                isClickable = true
                isFocusable = true
                setOnClickListener { select(idx, notify = true) }
            }
            labels += tv
            row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        updateLabelColors()
    }

    fun select(index: Int, notify: Boolean = true, animated: Boolean = true) {
        val target = index.coerceIn(choices.indices)
        val changed = target != selectedIndex
        selectedIndex = target
        animateTo(target.toFloat(), animated)
        if (changed) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (notify) onSelected(target)
        }
    }

    private fun animateTo(target: Float, animated: Boolean) {
        slideAnimator?.cancel()
        if (!animated || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            visualIndex = target
            stretchFactor = 0f
            updateLabelColors()
            invalidate()
            return
        }
        val start = visualIndex
        val distance = abs(target - start).coerceAtLeast(0.01f)
        slideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (220L + (distance * 35f).toLong()).coerceAtMost(320L)
            interpolator = RadioGlass.springOvershoot
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                visualIndex = start + (target - start) * f
                stretchFactor = sin(f.coerceIn(0f, 1f) * PI).toFloat() * minOf(0.14f, distance * 0.08f)
                updateLabelColors()
                invalidate()
            }
            start()
        }
    }

    private fun updateLabelColors() {
        val colors = RadioTheme.colors(context)
        val activeColor = if (accentIndicator) colors.onPrimary else colors.primary
        val idleColor = if (colors.dark) colors.secondary else colors.secondary
        labels.forEachIndexed { idx, tv ->
            val proximity = (1f - abs(visualIndex - idx)).coerceIn(0f, 1f)
            tv.setTextColor(RadioTheme.blend(idleColor, activeColor, proximity))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = choices.size
        val usableW = (width - paddingLeft - paddingRight).toFloat()
        val usableH = (height - paddingTop - paddingBottom).toFloat()
        if (usableW <= 0f || usableH <= 0f || count <= 0) return

        val colors = RadioTheme.colors(context)
        val cellW = usableW / count
        val extraW = cellW * stretchFactor
        val centerX = paddingLeft + (visualIndex + 0.5f) * cellW
        val halfW = (cellW + extraW) * 0.5f
        val left = (centerX - halfW).coerceIn(paddingLeft.toFloat(), width - paddingRight - cellW)
        val right = (left + cellW + extraW).coerceAtMost((width - paddingRight).toFloat())
        val top = paddingTop.toFloat()
        val bottom = top + usableH
        val radius = RadioTheme.dpF(context, if (compact) 11f else 14f)

        // Drop shadow under sliding pill
        pillPaint.shader = null
        pillPaint.color = if (colors.dark) 0x36000000 else 0x1A000000
        pillRect.set(left, top + 1.2f * density, right, bottom + 1.2f * density)
        canvas.drawRoundRect(pillRect, radius, radius, pillPaint)

        // Pill fill
        pillRect.set(left, top, right, bottom)
        if (accentIndicator) {
            pillPaint.shader = LinearGradient(
                0f,
                top,
                0f,
                bottom,
                if (colors.dark) 0xFFEA3057.toInt() else 0xFFE22A4F.toInt(),
                if (colors.dark) 0xFFC51B3F.toInt() else 0xFFC11B3D.toInt(),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(pillRect, radius, radius, pillPaint)
            pillPaint.shader = null

            sheenPaint.shader = LinearGradient(0f, top, 0f, top + usableH * 0.5f, 0x30FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(pillRect, radius, radius, sheenPaint)
            rimPaint.color = 0x48FFFFFF
        } else {
            pillPaint.color = if (colors.dark) 0x34FFFFFF else Color.WHITE
            canvas.drawRoundRect(pillRect, radius, radius, pillPaint)
            rimPaint.color = if (colors.dark) 0x40FFFFFF else 0x18000000
        }
        val inset = rimPaint.strokeWidth * 0.5f
        pillRect.inset(inset, inset)
        canvas.drawRoundRect(pillRect, radius, radius, rimPaint)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!dragging && dx > slop && dx > dy) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val cancel = MotionEvent.obtain(event)
                    try {
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                    } finally {
                        cancel.recycle()
                    }
                }
                if (dragging) {
                    slideAnimator?.cancel()
                    val usableW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
                    val cellW = usableW / choices.size
                    val raw = ((event.x - paddingLeft - cellW * 0.5f) / cellW).coerceIn(0f, (choices.size - 1).toFloat())
                    visualIndex = raw
                    stretchFactor = 0.08f
                    val nearest = raw.roundToInt().coerceIn(choices.indices)
                    if (nearest != selectedIndex) {
                        selectedIndex = nearest
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onSelected(nearest)
                    }
                    updateLabelColors()
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    animateTo(selectedIndex.toFloat(), animated = true)
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        slideAnimator?.cancel()
        slideAnimator = null
        super.onDetachedFromWindow()
    }
}

/**
 * Custom thick-capsule interactive slider matching & elevating `TcrrryLyricsSettingsUi.settingsSlider`.
 * - Track smoothly expands vertically while dragging (8dp -> 12dp)
 * - White capsule thumb scales up with subtle rim & shadow while held
 * - Detent markers along the track (e.g. 0.25x, 0.5x, 1x, 2x, 4x) with crisp haptic ticks
 * - Smooth animated glide when updated via preset buttons
 */
internal class AnimatedCapsuleSlider(
    context: Context,
    private val minValue: Int,
    private val maxValue: Int,
    initialValue: Int,
    private val detents: List<Int> = emptyList(),
    private val anchorValue: Int? = null,
    private val onValueChanged: (value: Int, fromUser: Boolean) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(1f, density)
    }
    private val rect = RectF()

    var value: Int = initialValue.coerceIn(minValue, maxValue)
        private set
    private var visualFraction: Float = fractionFor(value)
    private var activeAmount: Float = 0f
    private var dragging = false
    private var valueAnimator: ValueAnimator? = null
    private var activeAnimator: ValueAnimator? = null

    private fun fractionFor(v: Int): Float {
        val span = (maxValue - minValue).coerceAtLeast(1)
        return ((v.coerceIn(minValue, maxValue) - minValue).toFloat() / span).coerceIn(0f, 1f)
    }

    fun setValueAnimated(target: Int, animated: Boolean = true, notify: Boolean = false) {
        val clamped = target.coerceIn(minValue, maxValue)
        val changed = clamped != value
        value = clamped
        val targetFrac = fractionFor(clamped)
        valueAnimator?.cancel()
        if (!animated || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            visualFraction = targetFrac
            invalidate()
        } else {
            valueAnimator = ValueAnimator.ofFloat(visualFraction, targetFrac).apply {
                duration = 230L
                interpolator = RadioGlass.easeOut
                addUpdateListener {
                    visualFraction = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        if (notify && changed) onValueChanged(clamped, false)
    }

    private fun animateActive(active: Boolean) {
        activeAnimator?.cancel()
        val target = if (active) 1f else 0f
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            activeAmount = target
            invalidate()
            return
        }
        activeAnimator = ValueAnimator.ofFloat(activeAmount, target).apply {
            duration = if (active) 130L else 200L
            interpolator = if (active) RadioGlass.easeOut else RadioGlass.springOvershoot
            addUpdateListener {
                activeAmount = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val desiredH = RadioTheme.dp(context, 48)
        setMeasuredDimension(resolveSize(RadioTheme.dp(context, 240), wSpec), resolveSize(desiredH, hSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val colors = RadioTheme.colors(context)
        val padH = 16f * density
        val left = padH
        val right = (width - padH).coerceAtLeast(left + 1f)
        val trackW = right - left
        val cy = height * 0.5f

        val trackH = (8f + 4f * activeAmount) * density
        val trackR = trackH * 0.5f
        val thumbX = left + trackW * visualFraction.coerceIn(0f, 1f)

        // Track background
        trackPaint.color = if (colors.dark) 0x33FFFFFF else 0x20000000
        rect.set(left, cy - trackR, right, cy + trackR)
        canvas.drawRoundRect(rect, trackR, trackR, trackPaint)

        // Active gradient fill
        val fillRight = thumbX.coerceAtLeast(left + trackH)
        fillPaint.shader = LinearGradient(
            left,
            0f,
            right,
            0f,
            if (colors.dark) 0xFFFF7A93.toInt() else 0xFFE63056.toInt(),
            if (colors.dark) 0xFFD62447.toInt() else 0xFFC51B3F.toInt(),
            Shader.TileMode.CLAMP,
        )
        rect.set(left, cy - trackR, fillRight.coerceAtMost(right), cy + trackR)
        canvas.drawRoundRect(rect, trackR, trackR, fillPaint)
        fillPaint.shader = null

        // Detent ticks
        for (d in detents) {
            val f = fractionFor(d)
            val tx = left + trackW * f
            val isAnchor = d == anchorValue
            val dotR = (if (isAnchor) 2.3f else 1.5f) * density
            val passed = tx <= thumbX
            tickPaint.color = when {
                passed -> 0xB8FFFFFF.toInt()
                isAnchor && colors.dark -> 0x80FFFFFF.toInt()
                isAnchor -> 0x55000000
                colors.dark -> 0x45FFFFFF
                else -> 0x2E000000
            }
            canvas.drawCircle(tx, cy, dotR, tickPaint)
        }

        // Capsule thumb with lift shadow & expand animation
        val thumbW = (26f + 4f * activeAmount) * density
        val thumbH = (21f + 3f * activeAmount) * density
        val thumbR = thumbH * 0.5f
        val txLeft = (thumbX - thumbW * 0.5f).coerceIn(2f * density, width - 2f * density - thumbW)
        val tyTop = cy - thumbH * 0.5f

        thumbPaint.color = if (colors.dark) 0x48000000 else 0x28000000
        rect.set(txLeft, tyTop + (1.4f + activeAmount) * density, txLeft + thumbW, tyTop + thumbH + (1.4f + activeAmount) * density)
        canvas.drawRoundRect(rect, thumbR, thumbR, thumbPaint)

        thumbPaint.color = Color.WHITE
        rect.set(txLeft, tyTop, txLeft + thumbW, tyTop + thumbH)
        canvas.drawRoundRect(rect, thumbR, thumbR, thumbPaint)

        thumbStrokePaint.color = if (colors.dark) 0x33000000 else 0x26000000
        val inset = thumbStrokePaint.strokeWidth * 0.5f
        rect.inset(inset, inset)
        canvas.drawRoundRect(rect, thumbR, thumbR, thumbStrokePaint)
    }

    private fun updateFromX(x: Float) {
        val padH = 16f * density
        val trackW = (width - padH * 2f).coerceAtLeast(1f)
        val rawFrac = ((x - padH) / trackW).coerceIn(0f, 1f)
        val nextVal = (minValue + rawFrac * (maxValue - minValue)).roundToInt().coerceIn(minValue, maxValue)
        visualFraction = rawFrac
        if (nextVal != value) {
            val hitAnchor = anchorValue != null && nextVal == anchorValue
            val hitDetent = nextVal in detents
            value = nextVal
            if (hitAnchor) {
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            } else if (hitDetent || abs(maxValue - minValue) <= 20) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            onValueChanged(nextVal, true)
        }
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                valueAnimator?.cancel()
                dragging = true
                animateActive(true)
                updateFromX(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromX(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                animateActive(false)
                // Gently snap thumb onto the discrete value mark
                setValueAnimated(value, animated = true, notify = false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        valueAnimator?.cancel()
        activeAnimator?.cancel()
        super.onDetachedFromWindow()
    }
}

/**
 * Live proportion bar showing selected artist(s)'s share vs the rest of the radio station.
 */
internal class WeightShareBar(context: Context, initialFraction: Float = 0.25f) : View(context) {
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var visualFraction: Float = initialFraction.coerceIn(0f, 1f)
    private var tier: WeightTier = WeightTier.NORMAL
    private var animator: ValueAnimator? = null

    fun setShare(fraction: Float, nextTier: WeightTier, animated: Boolean = true) {
        val target = fraction.coerceIn(0f, 1f)
        tier = nextTier
        animator?.cancel()
        if (!animated || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            visualFraction = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(visualFraction, target).apply {
            duration = 200L
            interpolator = RadioGlass.easeOut
            addUpdateListener {
                visualFraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        setMeasuredDimension(resolveSize(RadioTheme.dp(context, 220), wSpec), RadioTheme.dp(context, 10))
    }

    override fun onDraw(canvas: Canvas) {
        val colors = RadioTheme.colors(context)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h * 0.5f

        bgPaint.color = if (colors.dark) 0x28FFFFFF else 0x18000000
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, bgPaint)

        val fillW = (w * visualFraction).coerceIn(if (visualFraction > 0f) h else 0f, w)
        if (fillW > 0f) {
            fgPaint.shader = when (tier) {
                WeightTier.LOW -> LinearGradient(0f, 0f, fillW, 0f, colors.coolAccent, RadioTheme.withAlpha(colors.coolAccent, 0xCC), Shader.TileMode.CLAMP)
                WeightTier.NORMAL -> LinearGradient(0f, 0f, fillW, 0f, RadioTheme.withAlpha(colors.primary, 0xCC), colors.filledAccent, Shader.TileMode.CLAMP)
                WeightTier.HIGH -> LinearGradient(0f, 0f, fillW, 0f, 0xFFFF7A93.toInt(), colors.filledAccent, Shader.TileMode.CLAMP)
            }
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, r, r, fgPaint)
            fgPaint.shader = null
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }
}

/** Compact inline weight share indicator bar used inside rows on the weight management list. */
internal class WeightMiniBar(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var fraction = 0f
    private var tier = WeightTier.NORMAL

    fun bind(nextFraction: Float, nextTier: WeightTier) {
        val f = nextFraction.coerceIn(0f, 1f)
        if (f != fraction || nextTier != tier) {
            fraction = f
            tier = nextTier
            invalidate()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        setMeasuredDimension(resolveSize(RadioTheme.dp(context, 120), wSpec), RadioTheme.dp(context, 4))
    }

    override fun onDraw(canvas: Canvas) {
        val colors = RadioTheme.colors(context)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h * 0.5f
        bgPaint.color = if (colors.dark) 0x22FFFFFF else 0x16000000
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, bgPaint)
        val fillW = (w * fraction).coerceIn(if (fraction > 0f) h else 0f, w)
        if (fillW > 0f) {
            fgPaint.color = when (tier) {
                WeightTier.LOW -> colors.coolAccent
                WeightTier.NORMAL -> RadioTheme.withAlpha(colors.primary, 0xCC)
                WeightTier.HIGH -> colors.filledAccent
            }
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, r, r, fgPaint)
        }
    }
}

/**
 * Compact check ring / filled accent check circle for artist selection rows (replaces unicode ○ / ✓).
 */
internal class CheckCircleView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.1f * density
        color = Color.WHITE
    }
    var checked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val sz = RadioTheme.dp(context, 24)
        setMeasuredDimension(sz, sz)
    }

    override fun onDraw(canvas: Canvas) {
        val colors = RadioTheme.colors(context)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = minOf(width, height) * 0.5f - 1.5f * density
        if (checked) {
            circlePaint.style = Paint.Style.FILL
            circlePaint.color = colors.filledAccent
            canvas.drawCircle(cx, cy, r, circlePaint)
            // Crisp vector checkmark
            canvas.drawLine(cx - r * 0.38f, cy + r * 0.02f, cx - r * 0.08f, cy + r * 0.34f, checkPaint)
            canvas.drawLine(cx - r * 0.08f, cy + r * 0.34f, cx + r * 0.42f, cy - r * 0.28f, checkPaint)
        } else {
            circlePaint.style = Paint.Style.STROKE
            circlePaint.strokeWidth = 1.6f * density
            circlePaint.color = if (colors.dark) 0x55FFFFFF else 0x38000000
            canvas.drawCircle(cx, cy, r - 0.5f * density, circlePaint)
        }
    }
}
