package dev.kifranei.ampp.media

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Owns only module AndroidX objects. Never reads the host application's AndroidX owners. */
class PluginGlassHostView(
    context: Context,
    bleedDp: Int = 32,
    private val reusable: Boolean = false,
) : FrameLayout(context) {
    // Keep layout/hit bounds unchanged while giving Compose's RenderNode room for
    // the reference lens expansion and its shadow on every side.
    private val bleed = (bleedDp * resources.displayMetrics.density).roundToInt()
    private var owner = Owner()
    private var compositionScope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    private var disposed = false
    val compose = ComposeView(context).apply {
        clipChildren = false
        clipToPadding = false
        id = View.generateViewId()
        setViewCompositionStrategy(
            if (reusable) ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
            else ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool,
        )
    }

    /** Fade the expanded drawing bounds, including shadows, without clipping to the hit bounds. */
    var contentAlpha: Float
        get() = compose.alpha
        set(value) {
            compose.alpha = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        }

    init {
        clipChildren = false
        clipToPadding = false
        bindOwners()
        addView(compose, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun content(block: @Composable () -> Unit) {
        compose.setContent {
            val padding = with(LocalDensity.current) { bleed.toDp() }
            Box(Modifier.fillMaxSize().padding(padding)) { block() }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Measure the composition once at the final bleed size. FrameLayout's first pass at
        // the unpadded size followed by a second pass made pressed controls alternate constraints.
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        compose.measure(
            MeasureSpec.makeMeasureSpec(measuredWidth + bleed * 2, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(measuredHeight + bleed * 2, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        compose.layout(-bleed, -bleed, width + bleed, height + bleed)
    }

    private fun bindOwners() {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
    }

    override fun onAttachedToWindow() {
        if (disposed) {
            super.onAttachedToWindow()
            return
        }
        if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            owner = Owner()
            bindOwners()
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        // WindowRecomposer searches the host's content root, whose obfuscated AndroidX
        // owners cannot satisfy our module's types. Keep recomposition inside this island.
        if (recomposer == null) {
            val context = AndroidUiDispatcher.CurrentThread
            val ownRecomposer = Recomposer(context).also { recomposer = it }
            compositionScope = CoroutineScope(context + SupervisorJob()).also { scope ->
                scope.launch { ownRecomposer.runRecomposeAndApplyChanges() }
            }
            compose.setParentCompositionContext(ownRecomposer)
        }
        super.onAttachedToWindow()
    }

    fun foreground(active: Boolean) {
        if (!disposed && owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
            owner.registry.currentState = if (active) Lifecycle.State.RESUMED else Lifecycle.State.CREATED
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        compose.disposeComposition()
        recomposer?.cancel()
        compositionScope?.cancel()
        recomposer = null
        compositionScope = null
        if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
            owner.registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    override fun onDetachedFromWindow() {
        if (reusable && !disposed) {
            if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
                owner.registry.currentState = Lifecycle.State.CREATED
            }
        } else {
            compose.disposeComposition()
            recomposer?.cancel()
            compositionScope?.cancel()
            recomposer = null
            compositionScope = null
            if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
                owner.registry.currentState = Lifecycle.State.DESTROYED
            }
        }
        super.onDetachedFromWindow()
    }

    private class Owner : LifecycleOwner, SavedStateRegistryOwner {
        val registry = LifecycleRegistry(this)
        private val controller = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
        init {
            controller.performAttach()
            controller.performRestore(null)
            registry.currentState = Lifecycle.State.CREATED
        }
    }
}
