package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class SettingsGlassControlsAndroidTest {
    private val backdrop = object : com.kyant.backdrop.Backdrop {
        override val isCoordinatesDependent = false
        override fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBackdrop(
            density: androidx.compose.ui.unit.Density,
            coordinates: androidx.compose.ui.layout.LayoutCoordinates?,
            layerBlock: (androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit)?) = Unit
    }
    private fun activity() = Robolectric.buildActivity(Activity::class.java).setup().get()
    private fun layout(root: View, width: Int = 320, height: Int = 600) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, width, height)
    }

    @Test fun geometryTracksNativeScrollingAndClipsOnlyTheScrollableRegion() {
        val context = activity()
        val panel = FrameLayout(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        SettingsGlassMaterial.mark(body, SettingsGlassKind.Card)
        val scroll = ScrollView(context).apply { addView(body) }
        panel.addView(scroll, FrameLayout.LayoutParams(-1, 300))
        val button = TextView(context).apply { text = "Glass action" }
        SettingsGlassMaterial.mark(button, SettingsGlassKind.Button)
        body.addView(View(context), LinearLayout.LayoutParams(-1, 240))
        body.addView(button, LinearLayout.LayoutParams(-1, 80))
        body.addView(View(context), LinearLayout.LayoutParams(-1, 600))
        val footer = TextView(context).apply { text = "Close" }
        SettingsGlassMaterial.mark(footer, SettingsGlassKind.Button)
        panel.addView(footer, FrameLayout.LayoutParams(-1, 60).apply { topMargin = 300 })
        layout(panel)
        val first = settingsGlassBounds(panel, body)
        assertFalse(first.any { it.view === body })
        val action = first.single { it.view === button }
        assertEquals(240, action.top)
        assertEquals(300, action.clipBottom)
        panel.scaleX = .2f; panel.translationY = 77f
        scroll.scrollTo(0, 180)
        val after = settingsGlassBounds(panel, body)
        assertEquals(60, after.single { it.view === button }.top)
        assertEquals(300, after.single { it.view === footer }.top)
        assertEquals(600, after.single { it.view === footer }.clipBottom)
    }

    @Test fun materialsRemoveOpaqueFillsOnlyWhileEnabledAndRestoreThemOnClose() {
        val context = activity()
        val panel = FrameLayout(context)
        val body = LinearLayout(context)
        panel.addView(body)
        val original = ColorDrawable(android.graphics.Color.RED)
        val button = TextView(context).apply { text = "Native command"; background = original; isClickable = true }
        SettingsGlassMaterial.mark(button, SettingsGlassKind.Button)
        body.addView(button, LinearLayout.LayoutParams(250, 60))
        layout(panel)
        val originalTextColor = button.currentTextColor
        val host = SettingsGlassHostView(context)
        val controls = SettingsGlassControls(panel, body, host, backdrop,
            SettingsColors.Light)
        assertSame(original, button.background)
        controls.enable()
        assertNotSame(original, button.background)
        assertTrue(button.background is android.graphics.drawable.RippleDrawable)
        assertNotNull(button.stateListAnimator)
        assertEquals(originalTextColor, button.currentTextColor)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, host.importantForAccessibility)
        var commands = 0
        button.setOnClickListener { commands++ }
        button.performClick()
        assertEquals(1, commands)
        body.removeView(button)
        panel.viewTreeObserver.dispatchOnGlobalLayout()
        assertSame(original, button.background)
        body.addView(button, LinearLayout.LayoutParams(250, 60))
        layout(panel)
        panel.viewTreeObserver.dispatchOnGlobalLayout()
        assertNotSame(original, button.background)
        controls.close()
        assertSame(original, button.background)
    }

    @Test fun onlySelectionStripsConsumeHorizontalDragAndOrdinaryButtonsKeepTheirNativeInput() {
        val context = activity()
        val panel = FrameLayout(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(body)
        val group = SettingsSegmentedControl(context, "Priority", listOf("Quality", "Words"), 0) {}
        body.addView(group, LinearLayout.LayoutParams(250, 80))
        body.addView(android.widget.SeekBar(context), LinearLayout.LayoutParams(250, 80))
        val ordinary = TextView(context).apply { text = "Action"; isClickable = true }
        SettingsGlassMaterial.mark(ordinary, SettingsGlassKind.Button)
        body.addView(ordinary, LinearLayout.LayoutParams(250, 80))
        layout(panel)
        val controls = SettingsGlassControls(panel, body, SettingsGlassHostView(context),
            backdrop, SettingsColors.Light)
        controls.enable()
        fun event(action: Int, x: Float, y: Float): Boolean {
            val e = MotionEvent.obtain(0, 0, action, x, y, 0)
            return try { controls.touch(e) } finally { e.recycle() }
        }
        assertFalse(event(MotionEvent.ACTION_DOWN, 100f, 40f))
        assertTrue(event(MotionEvent.ACTION_MOVE, 170f, 42f))
        assertTrue(event(MotionEvent.ACTION_UP, 170f, 42f))
        assertFalse(event(MotionEvent.ACTION_CANCEL, 170f, 42f))
        assertFalse(event(MotionEvent.ACTION_DOWN, 100f, 40f))
        assertFalse(event(MotionEvent.ACTION_MOVE, 102f, 110f))
        assertFalse(event(MotionEvent.ACTION_UP, 102f, 110f))
        assertFalse(event(MotionEvent.ACTION_DOWN, 100f, 120f))
        assertFalse(event(MotionEvent.ACTION_MOVE, 170f, 122f))
        assertFalse(event(MotionEvent.ACTION_UP, 170f, 122f))
        assertFalse(event(MotionEvent.ACTION_DOWN, 100f, 200f))
        assertFalse(event(MotionEvent.ACTION_MOVE, 170f, 202f))
        assertFalse(event(MotionEvent.ACTION_UP, 170f, 202f))
        assertTrue(group.glassActive)
        assertTrue(group.labels.all { it.currentTextColor == android.graphics.Color.TRANSPARENT })
        controls.close()
        assertFalse(group.glassActive)
        assertTrue(group.labels.none { it.currentTextColor == android.graphics.Color.TRANSPARENT })
    }

    @Test fun nativePagesNeedNoComposeHostAndKeepFallbackSelectionLabelsVisible() {
        val context = activity()
        val panel = FrameLayout(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(body)
        val group = SettingsSegmentedControl(context, "Priority", listOf("Quality", "Words"), 0) {}
        val button = TextView(context).apply { text = "Close"; isClickable = true }
        SettingsGlassMaterial.mark(button, SettingsGlassKind.Button)
        body.addView(group, LinearLayout.LayoutParams(250, 80))
        body.addView(button, LinearLayout.LayoutParams(250, 60))
        layout(panel)
        val controls = SettingsGlassControls(panel, body, null, backdrop, SettingsColors.Light)
        controls.enable()
        assertNull(controls.host)
        assertFalse(group.glassActive)
        assertTrue(group.labels.none { it.currentTextColor == android.graphics.Color.TRANSPARENT })
        assertTrue(button.background is android.graphics.drawable.RippleDrawable)
        controls.close()
    }

    @Test fun scrollingSegmentsKeepTheirNativeTextAndBackgroundTogetherDuringScrolling() {
        val context=activity()
        val panel=FrameLayout(context)
        val body=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
        val scroll=ScrollView(context).apply { addView(body) }
        panel.addView(scroll,FrameLayout.LayoutParams(-1,200))
        body.addView(View(context),LinearLayout.LayoutParams(-1,80))
        val group=SettingsSegmentedControl(context,"Translation",listOf("Off","Offline","API"),0) {}
        body.addView(group,LinearLayout.LayoutParams(-1,80))
        body.addView(View(context),LinearLayout.LayoutParams(-1,800))
        layout(panel)
        val controls=SettingsGlassControls(panel,body,SettingsGlassHostView(context),backdrop,SettingsColors.Light)
        controls.enable()
        assertFalse(group.glassActive)
        assertNotNull(group.background)
        val background=group.background
        val before=IntArray(2); SettingsDialogMotion.layoutPositionOnScreen(group,before)
        scroll.scrollTo(0,100)
        android.view.ViewTreeObserver::class.java.getDeclaredMethod("dispatchOnScrollChanged").apply { isAccessible=true }
            .invoke(panel.viewTreeObserver)
        val after=IntArray(2); SettingsDialogMotion.layoutPositionOnScreen(group,after)
        assertEquals(before[1]-100,after[1])
        assertFalse(group.glassActive)
        assertTrue(group.labels.none { it.currentTextColor==android.graphics.Color.TRANSPARENT })
        assertNotNull(group.background)
        assertSame(background,group.background)
        controls.close()
    }

    @Test fun inlineLiquidHostMovesAndClipsWithItsOwnScrollingControl() {
        val context = activity()
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(body) }
        val group = SettingsSegmentedControl(context, "Translation", listOf("Off", "Offline", "API"), 1) {}
            .apply { inlineGlass = true }
        body.addView(View(context), LinearLayout.LayoutParams(-1, 80))
        body.addView(group, LinearLayout.LayoutParams(-1, 80))
        body.addView(View(context), LinearLayout.LayoutParams(-1, 800))
        layout(scroll, 320, 240)
        group.attachInlineGlass(backdrop, SettingsColors.Light, context)
        val host = (0 until group.childCount).map { group.getChildAt(it) }.filterIsInstance<SettingsGlassHostView>().single()
        // Geometry test only: host Compose resources are supplied by AM++, not this compiler APK.
        host.compose.visibility = View.GONE
        layout(scroll, 320, 240)
        assertSame(group, host.parent)
        assertEquals(group.width, host.width)
        assertEquals(group.height, host.height)
        assertTrue(group.glassActive)
        val before = IntArray(2); SettingsDialogMotion.layoutPositionOnScreen(host, before)
        scroll.scrollTo(0, 100)
        val after = IntArray(2); SettingsDialogMotion.layoutPositionOnScreen(host, after)
        assertEquals(before[1] - 100, after[1])
        assertEquals(group.height, host.height)
        group.select(2)
        assertEquals(2, group.selectedIndex)
        group.releaseInlineGlass()
        assertNull(host.parent)
        assertFalse(group.glassActive)
        assertTrue(group.labels.none { it.currentTextColor == android.graphics.Color.TRANSPARENT })
    }

    @Test fun wrapContentSegmentedControlWithInlineBleedDoesNotExpandToScrollHeight() {
        val context = activity()
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(body) }
        val group = SettingsSegmentedControl(context, "Mode", listOf("局域网", "服务器"), 0) {}
            .apply { inlineGlass = true }
        body.addView(group, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        layout(scroll, 1000, 2400)
        val expectedCompactHeight = group.measuredHeight
        assertTrue(expectedCompactHeight in 1..200)

        group.attachInlineGlass(backdrop, SettingsColors.Light, context)
        val host = (0 until group.childCount).map { group.getChildAt(it) }.filterIsInstance<SettingsGlassHostView>().single()
        // Geometry test only: host Compose resources are supplied by AM++, not this compiler APK.
        host.compose.visibility = View.GONE

        group.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
        )
        assertEquals(expectedCompactHeight, group.measuredHeight)
        assertTrue(group.measuredHeight in 1..400)

        host.measure(
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
        )
        assertEquals(0, host.measuredHeight)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        assertEquals(600, host.measuredWidth)
        assertEquals(120, host.measuredHeight)
    }
}
