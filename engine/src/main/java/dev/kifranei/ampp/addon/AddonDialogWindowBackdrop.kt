package dev.kifranei.ampp.addon

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import com.kyant.backdrop.Backdrop
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginGlassHostView
import dev.kifranei.ampp.media.WindowBackdropGeometry
import dev.kifranei.ampp.media.WindowBackdropPosition

/** Sample the actual activity window at the consumer's screen position across windows. */
class AddonDialogWindowBackdrop(
    private val activity: Activity,
    private val consumer: View,
    private val live: Boolean = false,
) : Backdrop, AutoCloseable {
    private val source = activity.window.decorView
    private val main = Handler(Looper.getMainLooper())
    // The host decor view can still report 0x0 while a Dialog is being attached (seen on
    // Apple Music 1631); fall back to display metrics so backdrop setup never aborts the menu.
    private val metrics = android.util.DisplayMetrics().also {
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay.getMetrics(it)
    }
    private val sourceWidth = source.width.takeIf { it > 0 } ?: metrics.widthPixels
    private val sourceHeight = source.height.takeIf { it > 0 } ?: metrics.heightPixels
    // Blur does not need a full-resolution background. Two buffers keep PixelCopy
    // from writing into the bitmap currently presented by Compose.
    private val scale = if (live) minOf(1f, 720f / maxOf(sourceWidth, sourceHeight)) else 1f
    private val bitmaps = Array(if (live) 2 else 1) {
        Bitmap.createBitmap((sourceWidth * scale).toInt().coerceAtLeast(1),
            (sourceHeight * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    }
    private var front = -1
    private var image by mutableStateOf<ImageBitmap?>(null)
    private var closed = false
    private var copying = false
    private var frames = 0
    private var failures = 0
    private var captureRetries = 0
    private val sourcePosition = IntArray(2)
    private val targetPosition = IntArray(2)
    private val position = WindowBackdropPosition()
    private val frame = Runnable {
        if (!closed && consumer.isAttachedToWindow && source.isAttachedToWindow &&
            !activity.isFinishing && !activity.isDestroyed) {
            requestCopy { success ->
                schedule()
            }
        }
    }
    private val attached = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { schedule() }
        override fun onViewDetachedFromWindow(view: View) { close() }
    }
    override val isCoordinatesDependent = true

    init { if (live) consumer.addOnAttachStateChangeListener(attached) }

    fun capture(ready: (Boolean) -> Unit) {
        check(!closed && !copying)
        captureRetries = 0
        requestCopy(retryWindow = true) { success ->
            if (!success) close()
            ready(success)
            schedule()
        }
    }

    /** Called after the native sheet has moved, before its window draws. */
    fun refreshPosition() {
        if (closed || !live || !consumer.isAttachedToWindow) return
        position.update(screenOrigin())
    }

    private fun screenOrigin(): Pair<Float, Float> {
        source.getLocationOnScreen(sourcePosition)
        // CoordinatorLayout can move the material and reveal/dismiss animators scale it;
        // sample unscaled layout coordinates so the glass refraction stays locked.
        val composeRoot = (consumer as? PluginGlassHostView)?.compose ?: consumer
        layoutPositionOnScreen(composeRoot, targetPosition)
        return WindowBackdropGeometry.origin(sourcePosition[0], sourcePosition[1],
            targetPosition[0], targetPosition[1], 0f, 0f)
    }

    private fun schedule() {
        if (!live || closed || copying || !consumer.isAttachedToWindow) return
        main.removeCallbacks(frame)
        main.postDelayed(frame, 100L)
    }

    private fun requestCopy(retryWindow: Boolean = false, ready: (Boolean) -> Unit) {
        if (closed || copying) return
        copying = true
        val next = if (live && front == 0) 1 else 0
        val bitmap = bitmaps[next]
        try {
            PixelCopy.request(activity.window, bitmap, { result ->
                copying = false
                if (closed) { recycle(); return@request }
                val success = result == PixelCopy.SUCCESS
                if (success) {
                    front = next
                    image = bitmap.asImageBitmap()
                    frames++
                    failures = 0
                }
                ready(success)
            }, main)
        } catch (error: Throwable) {
            copying = false
            // Right after the host Activity resumes its decor surface can be a few frames
            // behind Dialog.show(); retry briefly instead of dropping to the native sheet.
            if (retryWindow && !closed && frames == 0 && captureRetries < 25 &&
                error is IllegalArgumentException && !activity.isFinishing && !activity.isDestroyed) {
                captureRetries++
                main.postDelayed({ if (!closed) requestCopy(retryWindow = true, ready = ready) }, 80L)
                return
            }
            if (!live || frames == 0) { close(); throw error }
            ready(false)
        }
    }

    override fun DrawScope.drawBackdrop(density: Density, coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?) {
        val captured = image ?: return
        if (closed || coordinates == null || !coordinates.isAttached) return
        // Reading observed position dirties only the draw layer as the sheet moves;
        // neither image capture nor recomposition is required for each drag frame.
        val origin = if (live) position.origin else screenOrigin()
        val local = coordinates.localToRoot(Offset.Zero)
        withTransform({
            translate(-origin.first - local.x, -origin.second - local.y)
            scale(sourceWidth.toFloat() / captured.width, sourceHeight.toFloat() / captured.height, Offset.Zero)
        }) { drawImage(captured) }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(frame)
        if (live) consumer.removeOnAttachStateChangeListener(attached)
        image = null
        if (!copying) recycle()
    }

    private fun recycle() { bitmaps.forEach { if (!it.isRecycled) it.recycle() } }

    companion object {
        /** Return view screen coordinates ignoring render-time scale/translation transforms. */
        internal fun layoutPositionOnScreen(view: View, result: IntArray) {
            var node = view
            var x = 0
            var y = 0
            while (true) {
                val parent = node.parent as? View ?: break
                x += node.left - parent.scrollX
                y += node.top - parent.scrollY
                node = parent
            }
            node.getLocationOnScreen(result)
            result[0] += x
            result[1] += y
        }
    }
}
