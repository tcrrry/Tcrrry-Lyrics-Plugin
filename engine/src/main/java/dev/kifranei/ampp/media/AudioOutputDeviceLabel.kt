package dev.kifranei.ampp.media

import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The caption sits under the route icon; taps still use the system picker. */
internal class AudioOutputDeviceLabel(private val button: View, playerRootId: Int,
    private val updateIcon: (OutputDeviceIcon) -> Unit, private val updatePresentation: () -> Unit,
    private val onDetached: () -> Unit) : AutoCloseable {
    companion object {
        private val nextInstanceId = AtomicLong(0L)
        private val activeByParent = WeakHashMap<ViewGroup, LinkedHashSet<AudioOutputDeviceLabel>>()
    }

    private val instanceId = nextInstanceId.incrementAndGet()
    // Cover controls can be clipped by native artwork/layout containers. Use the shared
    // player root and follow the source button's position and ancestor opacity instead.
    private val parent = generateSequence(button.parent as? View) { it.parent as? View }
        .filterIsInstance<ViewGroup>().firstOrNull { it.id == playerRootId } ?: (button.parent as ViewGroup)
    private val audio = button.context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val originalDescription = button.contentDescription
    private var closed = false
    private var callbackRegistered = false
    private var name: String? = null
    private var activeForSync = false
    private var lastCenterX = 0
    private var lastAlpha = 0f
    val description get() = name?.let { "投放 · 音频输出 · $it" } ?: "投放 · 音频输出"
    private val label = TextView(button.context).apply {
        textSize = 11f
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        setTextColor(ColorStateList.valueOf(Color.argb(185, 255, 255, 255)))
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setLineSpacing(0f, 0.96f)
        includeFontPadding = false
        visibility = View.INVISIBLE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { button.performClick() }
    }
    private val parentPosition = IntArray(2)
    private val buttonPosition = IntArray(2)
    private fun id(name: String) = button.resources.getIdentifier(name, "id", button.context.packageName)
    private val preDraw = ViewTreeObserver.OnPreDrawListener { updatePresentation(); layout(); true }
    private val tree = parent.viewTreeObserver
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { scheduleRefresh() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { scheduleRefresh() }
    }
    private val routeRefresh = Runnable { refresh() }
    private val output = SystemAudioOutput(button.context, audio, ::scheduleRefresh)
    private fun scheduleRefresh() {
        if (closed) return
        main.removeCallbacks(routeRefresh)
        main.post(routeRefresh)
        // OEM picker notifications can arrive before the audio policy update finishes.
        main.postDelayed(routeRefresh, 150)
        main.postDelayed(routeRefresh, 500)
    }
    private val attached = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) { close(); onDetached() }
    }
    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            if (parent.isShown) refresh()
            main.postDelayed(this, 1000)
        }
    }
    init {
        try {
            parent.addView(label, ViewGroup.LayoutParams(1, 1))
            activeByParent.getOrPut(parent) { LinkedHashSet() }.add(this)
            tree.addOnPreDrawListener(preDraw)
            button.addOnAttachStateChangeListener(attached)
            audio.registerAudioDeviceCallback(callback, main); callbackRegistered = true
            refresh(); main.postDelayed(poll, 1000)
        } catch (error: Throwable) { close(); throw error }
    }
    private fun refresh() {
        if (closed) return
        updatePresentation()
        val state = output.current()
        val current = state.name
        if (current != name) {
            name = current; label.text = current.orEmpty()
            if (current == null) {
                activeForSync = false
                lastAlpha = 0f
                label.visibility = View.INVISIBLE
            }
        }
        updateIcon(state.icon)
        button.contentDescription = description
    }
    private fun layout() {
        if (closed) return
        if (name == null || !button.isShown || button.width <= 0 || button.height <= 0 || parent.width <= 0 || parent.height <= 0) {
            activeForSync = false
            lastAlpha = 0f
            label.visibility = View.INVISIBLE
            return
        }
        val density = button.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        parent.getLocationInWindow(parentPosition)
        button.getLocationInWindow(buttonPosition)
        val buttonLeft = buttonPosition[0] - parentPosition[0]
        val buttonTop = buttonPosition[1] - parentPosition[1]
        val labelWidth = minOf(dp(144), parent.width).coerceAtLeast(1)
        val singleLineHeight = maxOf(dp(14), ceil(label.paint.fontSpacing.toDouble()).toInt())
        val maxHeight = maxOf(dp(30), ceil(label.paint.fontSpacing * 2.1).toInt())
        label.gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
        label.measure(
            View.MeasureSpec.makeMeasureSpec(labelWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        val height = label.measuredHeight.coerceIn(singleLineHeight, maxHeight)
        val placement = AudioOutputLabelGeometry.place(
            buttonLeft = buttonLeft,
            buttonTop = buttonTop,
            buttonWidth = button.width,
            buttonHeight = button.height,
            paddingLeft = button.paddingLeft,
            paddingTop = button.paddingTop,
            paddingRight = button.paddingRight,
            paddingBottom = button.paddingBottom,
            parentWidth = parent.width,
            parentHeight = parent.height,
            measuredLabelHeight = height,
            density = density,
        )
        val (left, top, width, finalHeight) = placement
        val params = label.layoutParams
        if (params.width != width || params.height != finalHeight) {
            params.width = width
            params.height = finalHeight
            label.layoutParams = params
        }
        label.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(finalHeight, View.MeasureSpec.EXACTLY),
        )
        label.layout(left, top, left + width, top + finalHeight)

        var ancestor: View? = button
        var alpha = 1f
        while (ancestor != null && ancestor !== parent) { alpha *= ancestor.alpha; ancestor = ancestor.parent as? View }
        activeForSync = alpha > 0.01f
        lastCenterX = left + width / 2
        lastAlpha = alpha
        if (!activeForSync) {
            label.visibility = View.INVISIBLE
            return
        }

        // Apple Music renders separate route buttons in Lyrics and Queue fragments inside the same player root.
        // Deduplicate overlapping captions on the same X slot so crossfading never shows a double-ghost or jumps.
        val siblings = activeByParent[parent]?.filter { sibling ->
            !sibling.closed && sibling.activeForSync && sibling.name != null &&
                abs(sibling.lastCenterX - lastCenterX) <= dp(48)
        }.orEmpty()
        if (siblings.size <= 1) {
            label.alpha = alpha
            label.visibility = View.VISIBLE
            return
        }
        val winner = siblings.maxWithOrNull(compareBy<AudioOutputDeviceLabel>({ it.lastAlpha }, { it.instanceId })) ?: this
        val combinedAlpha = siblings.sumOf { it.lastAlpha.toDouble() }.toFloat().coerceIn(0f, 1f)
        for (sibling in siblings) {
            if (sibling === winner) {
                sibling.label.alpha = combinedAlpha
                sibling.label.visibility = View.VISIBLE
            } else {
                sibling.label.visibility = View.INVISIBLE
            }
        }
    }
    override fun close() {
        if (closed) return
        closed = true; activeForSync = false; lastAlpha = 0f
        activeByParent[parent]?.let { set ->
            set.remove(this)
            if (set.isEmpty()) activeByParent.remove(parent)
        }
        main.removeCallbacks(poll); main.removeCallbacks(routeRefresh)
        output.close()
        button.removeOnAttachStateChangeListener(attached)
        if (tree.isAlive) tree.removeOnPreDrawListener(preDraw)
        if (callbackRegistered) runCatching { audio.unregisterAudioDeviceCallback(callback) }
        button.contentDescription = originalDescription
        // Never mutate the parent during Android's recursive detach dispatch.
        main.post { (label.parent as? ViewGroup)?.removeView(label) }
    }
}
