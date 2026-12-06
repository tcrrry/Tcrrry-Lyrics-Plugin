package dev.kifranei.ampp.media

import android.app.Dialog
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal class AudioQualityGlassFeature {

    internal class DismissHandle(
        val isDismissing: () -> Boolean,
        val animate: (() -> Unit) -> Unit,
    )

    companion object {
        private val dismissHandlers = WeakHashMap<Dialog, DismissHandle>()

        internal fun registerDismissHandler(dialog: Dialog, handle: DismissHandle) {
            synchronized(dismissHandlers) { dismissHandlers[dialog] = handle }
        }

        internal fun unregisterDismissHandler(dialog: Dialog) {
            synchronized(dismissHandlers) { dismissHandlers.remove(dialog) }
        }

        internal fun dismissHandler(dialog: Dialog): DismissHandle? =
            synchronized(dismissHandlers) { dismissHandlers[dialog] }
    }

    fun install(target: AudioQualityDialogTarget): TargetCapabilityInstall {
        if (Build.VERSION.SDK_INT < 33) return TargetCapabilityInstall.Unsupported("完整玻璃折射需要 Android 13+")
        return target.install(::present)
    }

    private fun present(surface: AudioQualityDialogSurface): Boolean {
        val activity = surface.activity
        val dialog = surface.dialog
        val window = dialog.window ?: return false
        if (activity.isFinishing || activity.isDestroyed || dialog.isShowing) return false
        val moduleContext = MediaRuntime.glassContext(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val width = minOf(dp(360), activity.window.decorView.width - dp(32))
        val height = minOf(dp(if (surface.source.isBlank()) 285 else 355), activity.window.decorView.height - dp(96))
        if (width <= 0 || height <= 0) return false
        val frame = FrameLayout(moduleContext).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            clipChildren = false
            clipToPadding = false
        }
        val glass = PluginGlassHostView(moduleContext, bleedDp = 0).apply {
            // Match the Compose RoundedCornerShape(32.dp) so host highlight/shadow cannot square the corners.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = 32f * density
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            clipToOutline = true
        }
        frame.addView(glass, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val motion = GlassPopupMotion.Controller(
            GlassPopupMotion.Style.CENTER_CARD,
            glass,
            scrim = null,
            scrimMaxAlpha = 0,
        )
        // Same live PixelCopy path as the more menu so animated player chrome keeps sampling.
        val backdrop = DialogWindowBackdrop(activity, glass, live = true)
        var tree: ViewTreeObserver? = null
        val preDraw = ViewTreeObserver.OnPreDrawListener {
            backdrop.refreshPosition()
            if (!motion.isDismissing && glass.width > 0 && glass.height > 0) {
                motion.revealIfNeeded(glass.width, glass.height)
            }
            true
        }
        glass.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                tree = view.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
            }
            override fun onViewDetachedFromWindow(view: View) {
                motion.cancel()
                unregisterDismissHandler(dialog)
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
                tree = null
                backdrop.close()
            }
        })
        val nativeContent = window.decorView.findViewById<ViewGroup>(android.R.id.content)
        val nativeChildren = (0 until nativeContent.childCount).map(nativeContent::getChildAt)
        val attributes = android.view.WindowManager.LayoutParams().apply { copyFrom(window.attributes) }
        val background = window.decorView.background
        val settingsLabel = surface.settingsLabel.toString()
        glass.content { GlassAudioQualityCard(backdrop, surface.badge, surface.title.toString(), surface.encoding.toString(),
            surface.source.toString(), settingsLabel, surface.doneLabel.toString(), surface.openSettings, surface.done) }
        fun restore() {
            motion.cancel()
            unregisterDismissHandler(dialog)
            nativeContent.removeAllViews()
            nativeChildren.forEach { child -> (child.parent as? ViewGroup)?.removeView(child); nativeContent.addView(child) }
            window.setBackgroundDrawable(background)
            window.attributes = attributes
            backdrop.close()
            if (!activity.isFinishing && !activity.isDestroyed && !dialog.isShowing) surface.show()
        }
        try {
            backdrop.capture { ready ->
                if (activity.isFinishing || activity.isDestroyed) { backdrop.close(); return@capture }
                if (!ready) { restore(); return@capture }
                runCatching {
                    motion.prepareHidden()
                    registerDismissHandler(
                        dialog,
                        DismissHandle(
                            isDismissing = { motion.isDismissing },
                            animate = { onEnd -> motion.conceal(onEnd) },
                        ),
                    )
                    window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    window.setContentView(frame)
                    window.setLayout(width, height)
                    window.setDimAmount(.18f)
                    window.setWindowAnimations(0)
                    surface.show()
                    MediaRuntime.log("audio_quality_glass: first window shown with glass content")
                }.onFailure { restore(); MediaRuntime.log("audio quality glass popup failed", it) }
            }
        } catch (error: Throwable) { restore(); throw error }
        return true
    }
}
