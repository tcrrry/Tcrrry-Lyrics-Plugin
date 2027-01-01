package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class SettingsSegmentedControlAndroidTest {
    @Test fun hostMixAutomaticAndManualGlassChoices() {
        com.tcrrry.lyrics.plugin.TestPluginContext.attach()
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
            val coordinator = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
            coordinator.updateKifraneiConfig(activity) { copy(hostMix = hostMix.copy(enabled = true)) }
            TcrrryLyricsSettingsUi.showAutoTransitionSettings(activity)
            val root = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
            fun groups(v: View): List<SettingsSegmentedControl> = when (v) {
                is SettingsSegmentedControl -> listOf(v)
                is android.view.ViewGroup -> (0 until v.childCount).flatMap { groups(v.getChildAt(it)) }
                else -> emptyList()
            }
            val rows = groups(root)
            assertEquals(listOf("融合偏好","开始时机","混音条件"), rows.map { it.heading })
            assertTrue(rows.all { it.choices.size == 5 && it.selectedIndex == 2 && !it.inlineGlass && SettingsGlassMaterial.style(it) != null })
            rows[0].select(3)
            rows[1].select(4)
            rows[2].select(0)
            val options = coordinator.kifraneiConfig(activity).hostMix
            assertEquals(1, options.blend)
            assertEquals(2, options.timingBias)
            assertEquals(-2, options.strictness)
        } finally { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }
    }

    @Test fun mixOptionsRemainReadableAfterRevealAndSelection() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var index = -1
        val row = TcrrryLyricsSettingsUi.segmentedChoice(activity, "最长混音",
            listOf("4秒","6秒","8秒","10秒","15秒"), 3, nativeOnly = true) { index = it }
        row.visibility = View.GONE
        row.visibility = View.VISIBLE
        val group = (row as android.view.ViewGroup).getChildAt(1) as SettingsSegmentedControl
        assertFalse(group.inlineGlass)
        assertNull(SettingsGlassMaterial.style(group))
        assertTrue(group.labels[3].isSelected)
        group.labels[1].performClick()
        assertEquals(1,index)
        assertTrue(group.labels[1].isSelected)
        assertTrue(group.labels.all { android.graphics.Color.alpha(it.currentTextColor) > 0 })
    }

    @Test fun draggingCommitsTheReleasedChoiceOnceAndCancellationKeepsTheOldChoice() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val selected = mutableListOf<Int>()
        val group = SettingsSegmentedControl(activity, "匹配优先级", listOf("质量优先", "逐字优先"), 0) { selected += it }
        group.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(80, View.MeasureSpec.EXACTLY))
        group.layout(0, 0, 320, 80)
        fun touch(action: Int, x: Float) {
            val event = MotionEvent.obtain(0, 100, action, x, 40f, 0)
            try { group.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 70f)
        touch(MotionEvent.ACTION_MOVE, 250f)
        assertEquals(0, group.selectedIndex)
        touch(MotionEvent.ACTION_UP, 250f)
        assertEquals(1, group.selectedIndex)
        assertEquals(listOf(1), selected)
        assertTrue(group.labels[1].isSelected)
        touch(MotionEvent.ACTION_DOWN, 250f)
        touch(MotionEvent.ACTION_MOVE, 70f)
        touch(MotionEvent.ACTION_CANCEL, 70f)
        assertEquals(1, group.selectedIndex)
        assertEquals(listOf(1), selected)
        touch(MotionEvent.ACTION_DOWN, 250f)
        touch(MotionEvent.ACTION_MOVE, 70f)
        touch(MotionEvent.ACTION_UP, 70f)
        assertEquals(0, group.selectedIndex)
        assertEquals(listOf(1, 0), selected)
        group.labels[0].performClick()
        assertEquals(listOf(1, 0), selected)
    }
}
