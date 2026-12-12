package dev.kifranei.ampp.media

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AutoTransitionUiTest {
    private val pkg = "com.apple.android.music"
    private val idGroup = 0x7f0a0100
    private val idRepeat = 0x7f0a0101
    private val idRepeatBadge = 0x7f0a0102
    private val idShuffleBadge = 0x7f0a0103
    private val idAutoplay = 0x7f0a0104
    private val idButtonOff = 0x7f0a0105

    private fun hostContext(): Context {
        val base = RuntimeEnvironment.getApplication()
        val fakeRes = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
            override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int {
                if (defType == "id" && defPackage == pkg) {
                    return when (name) {
                        "button_group_play_shuffle" -> idGroup
                        "button_repeat" -> idRepeat
                        "repeat_mode_indicator" -> idRepeatBadge
                        "shuffle_repeat_badge" -> idShuffleBadge
                        "button_autoplay" -> idAutoplay
                        "button_off" -> idButtonOff
                        else -> 0
                    }
                }
                return super.getIdentifier(name, defType, defPackage)
            }
        }
        return object : ContextWrapper(base) {
            override fun getResources(): Resources = fakeRes
        }
    }

    @Test fun findQueueModeRowSkipsAlbumTwoButtonBarAndSelectsQueueRowEvenOffscreen() {
        val ctx = hostContext()
        val decor = FrameLayout(ctx)

        // Simulate an earlier Album/Playlist Play+Shuffle 2-button bar sharing button_group_play_shuffle.
        val albumBar = LinearLayout(ctx).apply {
            id = idGroup
            orientation = LinearLayout.HORIZONTAL
            addView(FrameLayout(ctx))
            addView(FrameLayout(ctx))
        }
        decor.addView(albumBar)

        // Simulate the real Up-Next 3-button row (Shuffle, Repeat, Autoplay).
        val queueBar = LinearLayout(ctx).apply {
            id = idGroup
            orientation = LinearLayout.HORIZONTAL
            addView(FrameLayout(ctx).apply { id = idShuffleBadge })
            addView(FrameLayout(ctx).apply { id = idRepeat })
            addView(FrameLayout(ctx).apply { id = idAutoplay })
        }
        decor.addView(queueBar)

        val resolved = AutoTransitionUi.findQueueModeRow(decor, pkg, fromQueueFragment = false)
        assertNotNull(resolved)
        assertSame(queueBar, resolved!!.first)
        assertEquals(idAutoplay, resolved.second?.id)
    }

    @Test fun injectButtonAddsFourthPillRepairsZeroHeightAndSyncsVisibility() {
        val ctx = hostContext()
        AutoTransitionUi.showButton = true
        AutoTransitionUi.enabled = false

        val queueBar = LinearLayout(ctx).apply {
            id = idGroup
            orientation = LinearLayout.HORIZONTAL
            addView(FrameLayout(ctx), LinearLayout.LayoutParams(0, 120, 1f))
            addView(FrameLayout(ctx).apply { id = idRepeat }, LinearLayout.LayoutParams(0, 120, 1f))
            addView(FrameLayout(ctx).apply { id = idAutoplay }, LinearLayout.LayoutParams(0, 120, 1f))
        }
        // Lay out siblings with real height = 120px.
        queueBar.measure(
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        queueBar.layout(0, 0, 900, 120)

        assertTrue(AutoTransitionUi.injectButton(queueBar, pkg, fromQueueFragment = true))
        assertEquals(4, queueBar.childCount)
        val pill = queueBar.getChildAt(3) as? AutoMixPillView
        assertNotNull(pill)
        assertEquals(View.VISIBLE, pill!!.visibility)
        assertEquals(120, (pill.layoutParams as LinearLayout.LayoutParams).height)

        // Simulate a collapsed 0px height on the pill and re-run injectButton to verify self-healing.
        pill.layoutParams = (pill.layoutParams as LinearLayout.LayoutParams).apply { height = 0 }
        assertTrue(AutoTransitionUi.injectButton(queueBar, pkg, fromQueueFragment = true))
        assertEquals(4, queueBar.childCount)
        assertEquals(120, (pill.layoutParams as LinearLayout.LayoutParams).height)

        AutoTransitionUi.syncVisible(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, pill.visibility)

        AutoTransitionUi.syncVisible(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, pill.visibility)
    }

    @Test fun queueFragmentFallbackStillWorksWithoutResourceIdsWhenThreeNativeButtonsPresent() {
        val base = RuntimeEnvironment.getApplication()
        val onlyButtonOffPkg = "only.button.off"
        val offOnlyRes = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
            override fun getIdentifier(name: String?, defType: String?, defPackage: String?): Int {
                if (defType == "id" && defPackage == onlyButtonOffPkg && name == "button_off") return idButtonOff
                return super.getIdentifier(name, defType, defPackage)
            }
        }
        val offOnlyCtx = object : ContextWrapper(base) {
            override fun getResources(): Resources = offOnlyRes
        }
        val hostCardRow = LinearLayout(offOnlyCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            repeat(3) {
                addView(FrameLayout(offOnlyCtx).apply {
                    addView(View(offOnlyCtx).apply { id = idButtonOff })
                })
            }
        }
        assertNull(AutoTransitionUi.findQueueModeRow(hostCardRow, onlyButtonOffPkg, fromQueueFragment = false))
        val found = AutoTransitionUi.findQueueModeRow(hostCardRow, onlyButtonOffPkg, fromQueueFragment = true)
        assertNotNull(found)
        assertSame(hostCardRow, found!!.first)
    }

    @Test fun syncPillLayoutPreservesInterButtonSpacingAndVerticalAlignment() {
        val ctx = hostContext()
        AutoTransitionUi.showButton = true

        // Case A: marginStart spacing (first child has 0, later siblings have 36) + vertical margins/gravity.
        val rowMarginStart = LinearLayout(ctx).apply {
            id = idGroup
            orientation = LinearLayout.HORIZONTAL
            addView(FrameLayout(ctx), LinearLayout.LayoutParams(0, 120, 1f).apply {
                marginStart = 0; topMargin = 6; bottomMargin = 6; gravity = android.view.Gravity.CENTER_VERTICAL
            })
            addView(FrameLayout(ctx).apply { id = idRepeat }, LinearLayout.LayoutParams(0, 120, 1f).apply {
                marginStart = 36; topMargin = 6; bottomMargin = 6; gravity = android.view.Gravity.CENTER_VERTICAL
            })
            addView(FrameLayout(ctx).apply { id = idAutoplay }, LinearLayout.LayoutParams(0, 120, 1f).apply {
                marginStart = 36; topMargin = 6; bottomMargin = 6; gravity = android.view.Gravity.CENTER_VERTICAL
            })
        }
        rowMarginStart.measure(
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(132, View.MeasureSpec.EXACTLY),
        )
        rowMarginStart.layout(0, 0, 900, 132)
        assertTrue(AutoTransitionUi.injectButton(rowMarginStart, pkg, fromQueueFragment = true))
        val lpA = rowMarginStart.getChildAt(3).layoutParams as LinearLayout.LayoutParams
        assertEquals(36, lpA.marginStart)
        assertEquals(0, lpA.marginEnd)
        assertEquals(6, lpA.topMargin)
        assertEquals(6, lpA.bottomMargin)
        assertEquals(android.view.Gravity.CENTER_VERTICAL, lpA.gravity)

        // Case B: marginEnd spacing (Shuffle/Repeat have marginEnd=30, Autoplay has marginEnd=0, all marginStart=0).
        val rowMarginEnd = LinearLayout(ctx).apply {
            id = idGroup
            orientation = LinearLayout.HORIZONTAL
            addView(FrameLayout(ctx), LinearLayout.LayoutParams(0, 120, 1f).apply { marginEnd = 30 })
            addView(FrameLayout(ctx).apply { id = idRepeat }, LinearLayout.LayoutParams(0, 120, 1f).apply { marginEnd = 30 })
            addView(FrameLayout(ctx).apply { id = idAutoplay }, LinearLayout.LayoutParams(0, 120, 1f).apply { marginEnd = 0 })
        }
        rowMarginEnd.measure(
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
        )
        rowMarginEnd.layout(0, 0, 900, 120)
        assertTrue(AutoTransitionUi.injectButton(rowMarginEnd, pkg, fromQueueFragment = true))
        val lpB = rowMarginEnd.getChildAt(3).layoutParams as LinearLayout.LayoutParams
        assertEquals(30, lpB.marginStart)
        assertEquals(0, lpB.marginEnd)
    }

    @Test fun pillViewDrawsActiveAndInactiveStatesCleanly() {
        val ctx = hostContext()
        val pill = AutoMixPillView(ctx).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(96, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 180, 96)
        }
        val bitmap = android.graphics.Bitmap.createBitmap(180, 96, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        pill.active = false
        pill.draw(canvas)
        pill.active = true
        pill.draw(canvas)
        bitmap.recycle()
    }
}
