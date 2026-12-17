package dev.kifranei.ampp.media

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.animation.PathInterpolator

internal object GlassPopupMotion {
    enum class Style {
        TOP_RIGHT_MENU,
        TOP_LEFT_MENU,
        BOTTOM_LEFT_MENU,
        BOTTOM_RIGHT_MENU,
        CENTER_CARD,
    }

    fun pivotFor(style: Style, width: Int, height: Int, density: Float): Pair<Float, Float> {
        val safeW = width.coerceAtLeast(1).toFloat()
        val safeH = height.coerceAtLeast(1).toFloat()
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return when (style) {
            Style.TOP_RIGHT_MENU -> {
                val px = (safeW - 20f * scale).coerceIn(safeW * 0.5f, safeW)
                val py = (12f * scale).coerceAtMost(safeH * 0.5f)
                px to py
            }
            Style.TOP_LEFT_MENU -> {
                val px = (20f * scale).coerceIn(0f, safeW * 0.5f)
                val py = (12f * scale).coerceAtMost(safeH * 0.5f)
                px to py
            }
            Style.BOTTOM_LEFT_MENU -> {
                val px = (20f * scale).coerceIn(0f, safeW * 0.5f)
                val py = (safeH - 12f * scale).coerceIn(safeH * 0.5f, safeH)
                px to py
            }
            Style.BOTTOM_RIGHT_MENU -> {
                val px = (safeW - 20f * scale).coerceIn(safeW * 0.5f, safeW)
                val py = (safeH - 12f * scale).coerceIn(safeH * 0.5f, safeH)
                px to py
            }
            Style.CENTER_CARD -> (safeW * 0.5f) to (safeH * 0.5f)
        }
    }

    class Controller(
        var style: Style,
        private val target: View,
        private val scrim: ColorDrawable? = null,
        private val scrimMaxAlpha: Int = 0,
    ) {
        private var revealStarted = false
        private var dismissing = false
        private var cancelled = false
        private var activeAnimator: AnimatorSet? = null

        val isDismissing: Boolean get() = dismissing

        fun prepareHidden() {
            target.alpha = 0f
            scrim?.alpha = 0
        }

        fun revealIfNeeded(width: Int, height: Int) {
            if (revealStarted || dismissing || cancelled || width <= 1 || height <= 1) return
            revealStarted = true
            if (!ValueAnimator.areAnimatorsEnabled()) {
                target.alpha = 1f
                target.scaleX = 1f
                target.scaleY = 1f
                target.translationY = 0f
                scrim?.alpha = scrimMaxAlpha
                return
            }
            val density = target.resources.displayMetrics.density
            val (px, py) = pivotFor(style, width, height, density)
            target.pivotX = px
            target.pivotY = py

            val animators = ArrayList<Animator>(5)
            when (style) {
                Style.TOP_RIGHT_MENU,
                Style.TOP_LEFT_MENU,
                Style.BOTTOM_LEFT_MENU,
                Style.BOTTOM_RIGHT_MENU -> {
                    target.scaleX = 0.26f
                    target.scaleY = 0.20f
                    val startOffsetY = if (style == Style.BOTTOM_LEFT_MENU || style == Style.BOTTOM_RIGHT_MENU) {
                        8f * density
                    } else -8f * density
                    target.translationY = startOffsetY
                    target.alpha = 0f
                    val spring = if (style == Style.TOP_RIGHT_MENU) {
                        PathInterpolator(0.18f, 0.89f, 0.28f, 1.035f)
                    } else {
                        PathInterpolator(0.18f, 0.89f, 0.28f, 1.0f)
                    }
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_X, 0.26f, 1f).apply {
                        duration = 270L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_Y, 0.20f, 1f).apply {
                        duration = 270L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, target.translationY, 0f).apply {
                        duration = 270L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.ALPHA, 0f, 1f).apply {
                        duration = 115L
                        interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
                    }
                    if (scrim != null && scrimMaxAlpha > 0) {
                        animators += ValueAnimator.ofInt(0, scrimMaxAlpha).apply {
                            duration = 220L
                            interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
                            addUpdateListener { scrim.alpha = it.animatedValue as Int }
                        }
                    }
                }
                Style.CENTER_CARD -> {
                    target.scaleX = 0.88f
                    target.scaleY = 0.88f
                    target.translationY = 10f * density
                    target.alpha = 0f
                    val spring = PathInterpolator(0.18f, 0.88f, 0.26f, 1.025f)
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_X, 0.88f, 1f).apply {
                        duration = 250L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_Y, 0.88f, 1f).apply {
                        duration = 250L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, target.translationY, 0f).apply {
                        duration = 250L
                        interpolator = spring
                    }
                    animators += ObjectAnimator.ofFloat(target, View.ALPHA, 0f, 1f).apply {
                        duration = 130L
                        interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
                    }
                    if (scrim != null && scrimMaxAlpha > 0) {
                        animators += ValueAnimator.ofInt(0, scrimMaxAlpha).apply {
                            duration = 210L
                            interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
                            addUpdateListener { scrim.alpha = it.animatedValue as Int }
                        }
                    }
                }
            }
            activeAnimator?.cancel()
            activeAnimator = AnimatorSet().apply {
                playTogether(animators)
                start()
            }
        }

        fun conceal(onComplete: () -> Unit) {
            if (dismissing) return
            dismissing = true
            activeAnimator?.cancel()
            activeAnimator = null
            if (cancelled || !target.isAttachedToWindow || target.alpha <= 0f || !ValueAnimator.areAnimatorsEnabled()) {
                target.alpha = 0f
                scrim?.alpha = 0
                onComplete()
                return
            }
            val density = target.resources.displayMetrics.density
            if (target.width > 0 && target.height > 0) {
                val (px, py) = pivotFor(style, target.width, target.height, density)
                target.pivotX = px
                target.pivotY = py
            }
            val animators = ArrayList<Animator>(5)
            when (style) {
                Style.TOP_RIGHT_MENU,
                Style.TOP_LEFT_MENU,
                Style.BOTTOM_LEFT_MENU,
                Style.BOTTOM_RIGHT_MENU -> {
                    val ease = PathInterpolator(0.32f, 0f, 0.2f, 1f)
                    val endOffsetY = if (style == Style.BOTTOM_LEFT_MENU || style == Style.BOTTOM_RIGHT_MENU) {
                        6f * density
                    } else -6f * density
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_X, target.scaleX, 0.22f).apply {
                        duration = 190L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_Y, target.scaleY, 0.16f).apply {
                        duration = 190L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, target.translationY, endOffsetY).apply {
                        duration = 190L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.ALPHA, target.alpha, 0f).apply {
                        duration = 155L
                        interpolator = PathInterpolator(0.32f, 0f, 0.67f, 1f)
                    }
                    if (scrim != null && scrim.alpha > 0) {
                        animators += ValueAnimator.ofInt(scrim.alpha, 0).apply {
                            duration = 170L
                            interpolator = ease
                            addUpdateListener { scrim.alpha = it.animatedValue as Int }
                        }
                    }
                }
                Style.CENTER_CARD -> {
                    val ease = PathInterpolator(0.32f, 0f, 0.2f, 1f)
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_X, target.scaleX, 0.90f).apply {
                        duration = 180L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.SCALE_Y, target.scaleY, 0.90f).apply {
                        duration = 180L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, target.translationY, 6f * density).apply {
                        duration = 180L
                        interpolator = ease
                    }
                    animators += ObjectAnimator.ofFloat(target, View.ALPHA, target.alpha, 0f).apply {
                        duration = 150L
                        interpolator = PathInterpolator(0.32f, 0f, 0.67f, 1f)
                    }
                    if (scrim != null && scrim.alpha > 0) {
                        animators += ValueAnimator.ofInt(scrim.alpha, 0).apply {
                            duration = 165L
                            interpolator = ease
                            addUpdateListener { scrim.alpha = it.animatedValue as Int }
                        }
                    }
                }
            }
            var completed = false
            activeAnimator = AnimatorSet().apply {
                playTogether(animators)
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        activeAnimator = null
                        if (!completed && !cancelled) {
                            completed = true
                            target.alpha = 0f
                            scrim?.alpha = 0
                            onComplete()
                        }
                    }
                })
                start()
            }
        }

        fun cancel() {
            cancelled = true
            activeAnimator?.cancel()
            activeAnimator = null
        }
    }
}
