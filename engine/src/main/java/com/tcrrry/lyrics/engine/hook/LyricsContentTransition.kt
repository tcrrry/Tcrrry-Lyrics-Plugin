package com.tcrrry.lyrics.engine.hook

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.sqrt

/** A bounded snapshot covers replacement, reveal, and departure, without moving the page. */
internal class LyricsContentTransition {
    private class Swap(
        view: View,
        parent: ViewGroup,
        val image: ImageView?,
        val bitmap: Bitmap?,
        val alpha: Float,
        val outgoingAlpha: Float,
        val unblurIncoming: Boolean,
    ) {
        val view = WeakReference(view)
        val parent = WeakReference(parent)
        var beforeDraw: ViewTreeObserver.OnPreDrawListener? = null
        var animator: ValueAnimator? = null
        var detach: View.OnAttachStateChangeListener? = null
        var timeout: Runnable? = null
    }

    private class OutgoingDissolve(
        parent: ViewGroup,
        val image: ImageView,
        val bitmap: Bitmap,
        val startAlpha: Float,
    ) {
        val parent = WeakReference(parent)
        var animator: ValueAnimator? = null
        var detach: View.OnAttachStateChangeListener? = null
        var timeout: Runnable? = null
    }

    private val active = WeakHashMap<View, Swap>()
    private val dissolves = WeakHashMap<ViewGroup, OutgoingDissolve>()

    fun run(view: View, valid: () -> Boolean, replace: () -> Unit) {
        cancel(view)
        val parent = view.parent as? ViewGroup
        if (parent == null || !view.isAttachedToWindow || !view.isShown ||
            view.width <= 0 || view.height <= 0 || view.alpha <= 0f || !ValueAnimator.areAnimatorsEnabled() || !valid()
        ) {
            replace()
            return
        }
        cancelDissolve(parent)
        val snapshot = captureSnapshot(view)
        if (snapshot == null) {
            replace()
            return
        }
        val targetAlpha = view.alpha
        val image = overlayImage(view, parent, snapshot, targetAlpha)
        val swap = Swap(view, parent, image, snapshot, targetAlpha, targetAlpha, unblurIncoming = false)
        active[view] = swap
        try {
            parent.overlay.add(image)
            view.alpha = 0f
            replace()
        } catch (error: Throwable) {
            cancel(view)
            throw error
        }
        startPreDrawSwap(view, swap, DURATION_MS, valid)
    }

    fun reveal(view: View, outgoing: View? = null, valid: () -> Boolean) {
        cancel(view)
        val parent = view.parent as? ViewGroup ?: return
        cancelDissolve(parent)
        val targetAlpha = if (view.alpha > 0f) view.alpha else 1f
        if (!view.isAttachedToWindow || !view.isShown || !ValueAnimator.areAnimatorsEnabled() || !valid()) {
            view.alpha = targetAlpha
            if (Build.VERSION.SDK_INT >= 31) view.setRenderEffect(null)
            return
        }
        val canCaptureOutgoing = outgoing != null && outgoing.isAttachedToWindow && outgoing.isShown &&
            outgoing.width > 0 && outgoing.height > 0 && outgoing.alpha > 0f
        val snapshot = if (canCaptureOutgoing) captureSnapshot(outgoing) else null
        val outgoingAlpha = if (snapshot != null && outgoing != null) outgoing.alpha else 0f
        val image = if (snapshot != null && outgoing != null) {
            overlayImage(outgoing, parent, snapshot, outgoingAlpha).also { parent.overlay.add(it) }
        } else {
            null
        }
        val swap = Swap(view, parent, image, snapshot, targetAlpha, outgoingAlpha, unblurIncoming = (image == null))
        active[view] = swap
        view.alpha = 0f
        startPreDrawSwap(view, swap, REVEAL_DURATION_MS, valid)
    }

    fun dissolveOut(view: View) {
        cancel(view)
        val parent = view.parent as? ViewGroup ?: return
        if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0 ||
            view.alpha <= 0f || !ValueAnimator.areAnimatorsEnabled()
        ) {
            return
        }
        cancelDissolve(parent)
        val snapshot = captureSnapshot(view) ?: return
        val startAlpha = view.alpha
        val image = overlayImage(view, parent, snapshot, startAlpha)
        val dissolve = OutgoingDissolve(parent, image, snapshot, startAlpha)
        dissolves[parent] = dissolve
        parent.overlay.add(image)
        dissolve.detach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                cancelDissolve(parent)
            }
        }.also(parent::addOnAttachStateChangeListener)
        dissolve.animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DISSOLVE_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { frame ->
                if (dissolves[parent] !== dissolve) return@addUpdateListener
                val progress = frame.animatedValue as Float
                image.alpha = dissolve.startAlpha * (1f - progress)
                if (Build.VERSION.SDK_INT >= 31 && progress > 0f) {
                    val radius = progress * 6f * parent.resources.displayMetrics.density
                    if (radius > 0.1f) {
                        image.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
                    }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (dissolves[parent] === dissolve) cancelDissolve(parent)
                }
            })
            start()
        }
        dissolve.timeout = Runnable {
            if (dissolves[parent] === dissolve) cancelDissolve(parent)
        }.also { parent.postDelayed(it, 500L) }
    }

    private fun startPreDrawSwap(view: View, swap: Swap, durationMs: Long, valid: () -> Boolean) {
        swap.beforeDraw = ViewTreeObserver.OnPreDrawListener {
            swap.beforeDraw?.let { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(it) }
            swap.beforeDraw = null
            if (active[view] === swap && valid()) {
                val density = view.resources.displayMetrics.density
                swap.animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = durationMs
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { frame ->
                        if (!valid()) {
                            cancel(view)
                            return@addUpdateListener
                        }
                        val progress = frame.animatedValue as Float
                        view.alpha = swap.alpha * progress
                        val overlayImage = swap.image
                        if (overlayImage != null) {
                            overlayImage.alpha = swap.outgoingAlpha * (1f - progress)
                            if (Build.VERSION.SDK_INT >= 31 && progress > 0f) {
                                val radius = progress * 6f * density
                                if (radius > 0.1f) {
                                    overlayImage.setRenderEffect(
                                        RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                                    )
                                }
                            }
                        } else if (swap.unblurIncoming && Build.VERSION.SDK_INT >= 31) {
                            val radius = (1f - progress) * 4f * density
                            view.setRenderEffect(
                                if (radius > 0.1f) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP) else null,
                            )
                        }
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (active[view] === swap) cancel(view)
                        }
                    })
                    start()
                }
            } else {
                cancel(view)
            }
            true
        }.also(view.viewTreeObserver::addOnPreDrawListener)
        swap.detach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                cancel(v)
            }
        }.also(view::addOnAttachStateChangeListener)
        swap.timeout = Runnable { if (active[view] === swap) cancel(view) }.also { view.postDelayed(it, 700L) }
        view.postInvalidateOnAnimation()
    }

    private fun captureSnapshot(target: View): Bitmap? = runCatching {
        val scale = minOf(1f, sqrt(MAX_PIXELS.toDouble() / (target.width.toDouble() * target.height)).toFloat())
        val bitmap = Bitmap.createBitmap(
            (target.width * scale).toInt().coerceAtLeast(1),
            (target.height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        try {
            target.draw(Canvas(bitmap).apply { scale(scale, scale) })
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
        bitmap
    }.getOrNull()

    private fun overlayImage(target: View, parent: ViewGroup, bitmap: Bitmap, initialAlpha: Float): ImageView =
        ImageView(target.context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val x = (target.left + target.translationX - parent.scrollX).toInt()
            val y = (target.top + target.translationY - parent.scrollY).toInt()
            layout(x, y, x + target.width, y + target.height)
            alpha = initialAlpha
        }

    fun cancel(view: View) {
        val swap = active.remove(view) ?: return
        swap.beforeDraw?.let { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(it) }
        swap.detach?.let(view::removeOnAttachStateChangeListener)
        swap.timeout?.let(view::removeCallbacks)
        swap.animator?.cancel()
        view.alpha = swap.alpha
        if (Build.VERSION.SDK_INT >= 31 && swap.unblurIncoming) view.setRenderEffect(null)
        swap.image?.let {
            swap.parent.get()?.overlay?.remove(it)
            it.setImageDrawable(null)
        }
        swap.bitmap?.recycle()
    }

    private fun cancelDissolve(parent: ViewGroup) {
        val dissolve = dissolves.remove(parent) ?: return
        dissolve.detach?.let(parent::removeOnAttachStateChangeListener)
        dissolve.timeout?.let(parent::removeCallbacks)
        dissolve.animator?.cancel()
        dissolve.parent.get()?.overlay?.remove(dissolve.image)
        dissolve.image.setImageDrawable(null)
        dissolve.bitmap.recycle()
    }

    fun close() {
        active.keys.toList().forEach(::cancel)
        dissolves.keys.toList().forEach(::cancelDissolve)
    }

    internal fun activeTransitionCount(): Int = active.size
    internal fun activeDissolveCount(): Int = dissolves.size

    companion object {
        const val DURATION_MS = 240L
        const val REVEAL_DURATION_MS = 260L
        const val DISSOLVE_DURATION_MS = 200L
        const val MAX_PIXELS = 524288
    }
}
