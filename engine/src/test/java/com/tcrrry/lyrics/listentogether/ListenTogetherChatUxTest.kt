package com.tcrrry.lyrics.listentogether

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tcrrry.lyrics.engine.hook.ListenTogetherSubLyricInjector
import com.tcrrry.lyrics.engine.hook.NativeLyricsSourceMenu
import com.tcrrry.lyrics.engine.ui.ListenTogetherChatOverlay
import com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane
import com.tcrrry.lyrics.lyrickt.LyricLine
import com.tcrrry.lyrics.lyrickt.LyricSong
import com.tcrrry.lyrics.lyrickt.LyricToken
import com.tcrrry.lyrics.lyrickt.LyricVoice
import com.tcrrry.lyrics.plugin.TestPluginContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ListenTogetherChatUxTest {
    @Before
    fun setup() {
        TestPluginContext.attach()
        ListenTogetherManager.attach(TestPluginContext.current, playbackSupported = false)
    }

    @After
    fun teardown() {
        ListenTogetherLyricsChatPane.close()
        ListenTogetherManager.close()
        TestPluginContext.current.close()
    }

    @Test
    fun subLyricInjectorPlacesChatBelowActiveMainLineAndPreservesBackingVocals() {
        val song = LyricSong(
            timing = "Word",
            duration = 20_000L,
            lines = listOf(
                LyricLine(
                    begin = 1_000L,
                    end = 5_000L,
                    main = LyricVoice(
                        text = "First line",
                        tokens = listOf(LyricToken(1_000L, 5_000L, "First line")),
                    ),
                ),
                LyricLine(
                    begin = 5_500L,
                    end = 10_000L,
                    main = LyricVoice(
                        text = "Second line",
                        tokens = listOf(LyricToken(5_500L, 10_000L, "Second line")),
                    ),
                    background = LyricVoice(
                        text = "(yeah)",
                        tokens = listOf(LyricToken(6_000L, 9_000L, "(yeah)")),
                        begin = 6_000L,
                        end = 9_000L,
                    ),
                ),
            ),
        )

        // Stays on line 0 when >= 3s remains; looks ahead to line 1 once < 3s remains.
        assertEquals(0, ListenTogetherSubLyricInjector.pickTargetLineIndex(song, 1_500L))
        assertEquals(1, ListenTogetherSubLyricInjector.pickTargetLineIndex(song, 2_200L))
        assertEquals(1, ListenTogetherSubLyricInjector.pickTargetLineIndex(song, 4_200L))

        val injected = ListenTogetherSubLyricInjector.inject(
            song,
            listOf(
                ListenTogetherSubLyricInjector.SubLyricChat(1L, 0, "Alice：hello", 2_000L, arrivedAtUptimeMs = 10_000L),
                ListenTogetherSubLyricInjector.SubLyricChat(2L, 1, "Bob：hi", 6_500L, arrivedAtUptimeMs = 12_000L),
            ),
        )

        val line0Bg = injected.lines[0].background
        assertEquals("Alice：hello", line0Bg.text)
        assertTrue(line0Bg.fullLineGlow)
        assertTrue(line0Bg.tokens.isEmpty())
        assertTrue((line0Bg.begin ?: 0L) >= injected.lines[0].begin)
        assertTrue((line0Bg.end ?: 0L) >= injected.lines[0].end)
        assertEquals(13_200L, line0Bg.freshHighlightUntilUptimeMs)
        assertEquals(10_000L, line0Bg.entranceAtUptimeMs)

        val line1Bg = injected.lines[1].background
        assertEquals("(yeah) · Bob：hi", line1Bg.text)
        assertTrue(line1Bg.fullLineGlow)
        assertTrue(line1Bg.tokens.isEmpty())
        assertTrue((line1Bg.begin ?: 0L) >= injected.lines[1].begin)
        assertTrue((line1Bg.end ?: 0L) >= injected.lines[1].end)
        assertEquals(15_200L, line1Bg.freshHighlightUntilUptimeMs)
        assertEquals(12_000L, line1Bg.entranceAtUptimeMs)

        // Rapid-fire lines look ahead up to 2 lines (never duplicating, never crossing large gaps).
        val rapidSong = LyricSong(
            timing = "Word",
            duration = 30_000L,
            lines = listOf(
                LyricLine(1_000L, 2_200L, LyricVoice("L0")),
                LyricLine(2_300L, 3_400L, LyricVoice("L1")),
                LyricLine(3_500L, 6_000L, LyricVoice("L2")),
                LyricLine(16_000L, 20_000L, LyricVoice("AfterGap")),
            ),
        )
        assertEquals(2, ListenTogetherSubLyricInjector.pickTargetLineIndex(rapidSong, 1_500L))
        // Line 2 ends at 6000 (< 3s left at 4500), but Line 3 starts after 10s gap -> stay on line 2.
        assertEquals(2, ListenTogetherSubLyricInjector.pickTargetLineIndex(rapidSong, 4_500L))
    }

    @Test
    fun compactGlassBubbleLayoutHugsContentInsteadOfFillingScreenHeight() {
        val ctx = TestPluginContext.current.application
        val bubble = ListenTogetherChatOverlay.CompactGlassBubbleLayout(ctx, maxWidthPx = 420, maxHeightPx = 220)
        val content = TextView(ctx).apply {
            text = "hi"
            setPadding(24, 16, 24, 16)
        }
        val frostedPlaceholder = View(ctx)
        val strokePlaceholder = View(ctx)
        bubble.setBubbleLayers(content, frostedPlaceholder, strokePlaceholder)

        bubble.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.AT_MOST),
        )
        assertTrue(bubble.measuredWidth in 1..420)
        assertTrue(bubble.measuredHeight in 1..220)
        assertEquals(bubble.measuredWidth, frostedPlaceholder.measuredWidth)
        assertEquals(bubble.measuredHeight, frostedPlaceholder.measuredHeight)
    }

    @Test
    fun lyricsChatPaneReplacesLyricsInPlaceWithoutDetachingAndRestoresCleanly() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val parent = FrameLayout(activity)
        val nativeList = View(activity).apply { visibility = View.GONE }
        val lyricKtView = View(activity).apply { visibility = View.VISIBLE }
        parent.addView(nativeList, FrameLayout.LayoutParams(400, 800))
        parent.addView(lyricKtView, FrameLayout.LayoutParams(400, 800))
        activity.setContentView(parent)

        parent.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, 400, 800)

        ListenTogetherManager.processServerMessageForTest(
            JSONObject()
                .put("type", "welcome")
                .put("role", "guest")
                .put("selfId", "m2")
                .put("code", "123456")
                .put("token", "t1234567890123456789012345678901234567890123")
                .put("epoch", 0)
                .put("shared", false)
                .put("online", 2)
                .put("hostOnline", true),
        )

        ListenTogetherLyricsChatPane.registerHost(parent, nativeList, lyricKtView)
        assertTrue(ListenTogetherLyricsChatPane.toggleInLyricsArea(activity))
        assertTrue(ListenTogetherLyricsChatPane.isActiveIn(parent))
        assertTrue(ListenTogetherManager.chatDialogVisible)
        assertEquals(parent, lyricKtView.parent)

        parent.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, 400, 800)

        fun collectViews(root: View, out: MutableList<View>) {
            out += root
            if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) collectViews(root.getChildAt(i), out)
            }
        }
        val children = mutableListOf<View>()
        collectViews(parent, children)
        assertFalse(children.any { it is android.widget.EditText })
        val texts = children.filterIsInstance<TextView>().mapNotNull { it.text?.toString() }
        assertTrue(texts.contains("发消息"))
        assertTrue(texts.contains("房间设置"))

        val down = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 120f, 360f, 0)
        try {
            assertTrue(ListenTogetherLyricsChatPane.dispatchTouch(parent, down))
        } finally {
            down.recycle()
        }

        assertTrue(ListenTogetherLyricsChatPane.toggleInLyricsArea(activity))
        assertFalse(ListenTogetherLyricsChatPane.isActiveIn(parent))
        assertFalse(ListenTogetherManager.chatDialogVisible)
        assertEquals(View.VISIBLE, lyricKtView.visibility)
        assertEquals(View.GONE, nativeList.visibility)
    }

    @Test
    fun maxHeightMenuScrollViewCapsOverflowingMenuHeight() {
        val ctx = TestPluginContext.current.application
        val scroller = NativeLyricsSourceMenu.MaxHeightMenuScrollView(ctx, maxHeightPx = 300)
        val menu = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            repeat(10) {
                addView(View(ctx), LinearLayout.LayoutParams(320, 80))
            }
        }
        scroller.addView(menu)
        scroller.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
        )
        assertEquals(300, scroller.measuredHeight)
    }
}
