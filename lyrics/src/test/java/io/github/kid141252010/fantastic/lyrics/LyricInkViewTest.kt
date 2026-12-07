package com.tcrrry.lyrics.lyrickt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.TypedValue
import android.view.View.MeasureSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricInkViewTest {
    private val line = LyricLine(
        1000L, 3000L,
        LyricVoice(tokens = listOf(
            LyricToken(1000L, 2000L, "MMMM", spaceAfter = true),
            LyricToken(2200L, 3000L, "MMMM"),
        )),
    )

    @Test
    fun canvasDrawsTheAmllRestingAndActiveLevelsAndHoldsThroughTheWordGap() {
        val row = row().apply { reduceMotion = true }
        val now = SystemClock.uptimeMillis()
        row.setLinePresentation(emphasized = false, snap = true, now)
        assertEquals(51, row.frame(0L).peakOpacity())
        row.setLinePresentation(emphasized = true, snap = true, now)
        assertEquals(51, row.frame(0L).peakOpacity())

        val atHandoff = row.frame(2000L)
        assertEquals(255, atHandoff.peakOpacity())
        assertTrue(atHandoff.sameAs(row.frame(2199L)))

        val freshlyBound = row().apply { reduceMotion = true }
        freshlyBound.setLinePresentation(emphasized = true, snap = true, now)
        assertTrue(row.frame(2600L).sameAs(freshlyBound.frame(2600L)))
    }

    @Test
    fun lateTailDoesNotRelightARowAlreadyFadingOut() {
        val row = row()
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        row.frame(2600L)
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(350))
        val before = row.frame(2600L).peakOpacity()
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis(), mainTail = true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(75))
        val after = row.frame(2600L).peakOpacity()
        assertTrue("retiring alpha rose from $before to $after", after <= before)
    }

    @Test
    fun emphasizedCanvasGlyphsKeepTheirFrameWhenTheMediaPositionPauses() {
        val sustained = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "MMMM"))))
        val row = row(sustained)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val activeFrame = row.frame(3_400L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(750))
        assertTrue(activeFrame.sameAs(row.frame(3_400L)))

        row.reduceMotion = true
        assertFalse(activeFrame.sameAs(row.frame(3_400L)))
    }

    @Test
    fun outgoingEmphasisDoesNotJumpToTheNewSeekPosition() {
        val note = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "MMMM"))))
        val row = row(note)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        row.frame(2_500L)
        row.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(70))

        val originalTimeline = row.frame(2_570L)
        assertTrue(originalTimeline.sameAs(row.frame(7_200L)))
        assertTrue(originalTimeline.sameAs(row.frame(650L)))
    }

    @Test
    fun ordinaryLiftMovesInkAcrossSubpixelFrames() {
        val shortWord = LyricLine(1_000L, 1_250L,
            LyricVoice(tokens = listOf(LyricToken(1_000L, 1_250L, "HHHH"))))
        val row = row(shortWord)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val samples = (0..20).map { row.frame(1_300L + it * 16L).verticalInkCenter() }
        val changes = samples.zipWithNext { from, to -> from - to }
        assertTrue("only integer steps in $changes", changes.count { it > .005 } >= 12)
        assertTrue("visible discontinuity in $changes", changes.all { abs(it) < .25 })

        // At a higher refresh rate the same motion still covers the same distance.
        val highRefresh = (0..40).map { row.frame(1_300L + it * 8L).verticalInkCenter() }
        val highRefreshChanges = highRefresh.zipWithNext { from, to -> from - to }
        assertEquals(samples.last(), highRefresh.last(), .001)
        assertTrue("high-refresh discontinuity in $highRefreshChanges", highRefreshChanges.all { abs(it) < .12 })
    }

    @Test
    fun emphasizedGlyphKeepsShrinkingBetweenFramesAfterTheSweepHasSettled() {
        val note = LyricLine(1_000L, 5_000L, LyricVoice(tokens = listOf(LyricToken(1_000L, 5_000L, "口"))))
        val row = row(note)
        row.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val spread = (0..20).map { row.frame(5_000L + it * 16L).horizontalInkSpread() }
        val deltas = spread.zipWithNext { from, to -> from - to }
        assertTrue("emphasis barely contracted in $deltas", spread.first() - spread.last() > .025)
        assertTrue("emphasis contracted in jumps in $deltas", deltas.count { abs(it) > .001 } >= 12)
        assertTrue("visible discontinuity in $deltas", deltas.all { abs(it) < .15 })
    }

    @Test
    fun stationaryDimAndMovingBrightInkAddDuringTheLineCrossfade() {
        val row = row()
        val now = SystemClock.uptimeMillis()
        row.setLinePresentation(emphasized = false, snap = true, now)
        row.setLinePresentation(emphasized = true, snap = false, now)
        ShadowSystemClock.advanceBy(Duration.ofMillis(150))
        val expected = LyricSweepPalette(AmllWordMotion.lineEaseOut(.5f), backing = false).bright
        assertTrue(abs(expected - row.frame(3_600L).peakOpacity()) <= 2)
    }

    @Test
    fun ordinarySweepAndItsPendingEntranceDrawWithoutPerWordLayers() {
        val words = List(12) { index ->
            val start = 1_000L + index * 200L
            LyricToken(start, start + 150L, "Hi", spaceAfter = true)
        }
        val view = row(LyricLine(1_000L, 3_400L, LyricVoice(tokens = words)))
        val now = SystemClock.uptimeMillis()
        view.setLinePresentation(emphasized = false, snap = true, now)
        view.setLinePresentation(emphasized = true, snap = false, now)
        ShadowSystemClock.advanceBy(Duration.ofMillis(60))
        view.position = 975L
        val pendingEntrance = view.countDrawLayers()
        assertEquals("offscreen layers before any glyph is moving", 0, pendingEntrance.layers)
        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val sweepPeaks = (0..15).map { step ->
            view.position = 1_000L + step * 10L
            val activeSweep = view.countDrawLayers()
            assertEquals("offscreen layers for flowing ordinary ink", 0, activeSweep.layers)
            activeSweep.bitmap.peakOpacity()
        }
        assertTrue("the moving mask lost its intermediate brightness: $sweepPeaks",
            sweepPeaks.any { it in 110..254 })
    }

    @Test
    fun harmonySlideDrawsWithoutRequestingAnotherLayout() {
        val view = row(line.copy(background = LyricVoice("harmony")))
        val now = SystemClock.uptimeMillis()
        view.setLinePresentation(emphasized = true, snap = false, now)
        view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        ShadowSystemClock.advanceBy(Duration.ofMillis(50))
        view.frame(1_100L)
        assertFalse(view.isLayoutRequested)
    }

    @Test
    fun leadingHarmonyChangesRowHeightDuringItsSlide() {
        val view = row(line.copy(background = LyricVoice("harmony")), backgroundAbove = true)
        fun remeasure(): Int {
            view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            return view.measuredHeight
        }

        val collapsed = view.measuredHeight
        val fontPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, LyricMotion.karaokeMainSp, view.resources.displayMetrics)
        assertEquals(.3f * fontPx, (collapsed - row().measuredHeight).toFloat(), 1f)
        view.setLinePresentation(emphasized = true, snap = false, SystemClock.uptimeMillis())
        remeasure()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        view.frame(1_100L)
        assertTrue(view.isLayoutRequested)
        val opening = remeasure()

        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        val expanded = remeasure()
        assertTrue(opening > collapsed && opening < expanded)

        view.setLinePresentation(emphasized = false, snap = false, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        view.frame(1_200L)
        assertTrue(view.isLayoutRequested)
        val closing = remeasure()
        assertTrue(closing > collapsed && closing < expanded)
    }

    @Test
    fun harmonySlideFollowsItsExistingVelocityUntilTheQueuedStagger() {
        val row = row(line.copy(background = LyricVoice("harmony")))
        fun reveal(at: Long): Float = row.javaClass
            .getDeclaredMethod("currentBackingReveal", java.lang.Long.TYPE)
            .apply { isAccessible = true }
            .invoke(row, at) as Float

        row.setLinePresentation(emphasized = true, snap = false, now = 0L)
        val moving = reveal(100L)
        row.setLinePresentation(emphasized = false, snap = false, now = 100L, deferBackingSlide = true)
        row.setLinePresentation(emphasized = false, snap = false, now = 110L, animationDelayMs = 80L)
        assertTrue(reveal(150L) > moving)
        val atHandoff = reveal(190L)
        assertTrue(abs(reveal(191L) - atHandoff) < .02f)
        assertTrue(reveal(500L) < atHandoff)
    }

    @Test fun pronunciationIsAboveBodyAndDrawnAtTheSameBrightnessAcrossWordPlayback() {
        val model = LyricLine(1000, 3000, LyricVoice(tokens = listOf(
            LyricToken(1000, 2000, "MMMM", pronunciation = "PPP"),
            LyricToken(2000, 3000, "MMMM", pronunciation = "QQQ"))))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        val blocks = LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val readings = blocks.filterNotNull().filter { field(it, "pronunciation") == true }
        val body = blocks.filterNotNull().filter { field(it, "pronunciation") == false }
        assertEquals(2, readings.size)
        val bodyTop = body.minOf { field(it, "y") as Float }.toInt()
        assertTrue(readings.all { (field(it, "y") as Float) < bodyTop })
        view.pronunciationOpacity = .35f
        val before = view.frame(0)
        val after = view.frame(2500)
        // The upper annotation region is static while the body's sweep advances.
        assertTrue(Bitmap.createBitmap(before, 0, 0, before.width, bodyTop).sameAs(
            Bitmap.createBitmap(after, 0, 0, after.width, bodyTop)))
        assertFalse(before.sameAs(after))
        assertEquals(89, Bitmap.createBitmap(before, 0, 0, before.width, bodyTop).peakOpacity())
        view.pronunciationOpacity = .65f
        val brighter = view.frame(2500)
        assertEquals(166, Bitmap.createBitmap(brighter, 0, 0, brighter.width, bodyTop).peakOpacity())
    }

    @Test fun highlightBrightnessChangesActualSungPixelsWithoutChangingUnsungPixels() {
        val view = row().apply { reduceMotion = true; restingOpacity = .18f; highlightOpacity = .94f }
        view.setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        assertEquals(46, view.frame(0).peakOpacity())
        assertEquals(240, view.frame(3200).peakOpacity())
        view.highlightOpacity = .6f
        assertEquals(46, view.frame(0).peakOpacity())
        assertEquals(153, view.frame(3200).peakOpacity())
        view.restingOpacity = 0f; view.highlightOpacity = 0f
        assertEquals(0, view.frame(3200).peakOpacity())
    }

    @Test fun staticLyricsUseHighlightBrightnessAndZeroHighlightSuppressesGlow() {
        val staticView = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            restingOpacity = .18f
            highlightOpacity = .94f
            bind(
                LyricLine(0L, 0L, LyricVoice(text = "plain static lyric")),
                timing = "None", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = false, fontWeight = 0,
            )
            measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
        }
        assertEquals(240, staticView.frame(0).peakOpacity())
        val zeroHighlight = LyricSweepPalette(1f, backing = false, solid = false, restingOpacity = .18f, highlightOpacity = 0f)
        assertEquals(0, zeroHighlight.glowBright)
        assertEquals(0, zeroHighlight.glowDark)
    }

    @Test fun kanjiKanaBelowMainKeepsRomajiAboveAndPlacesHiraganaBelowOnlyKanji() {
        val model = LyricLine(1000, 4000, LyricVoice(
            translation = "仰望夜空",
            tokens = listOf(
                LyricToken(1000, 2000, "夜空", pronunciation = "yozora", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら"))),
                LyricToken(2000, 2500, "を", pronunciation = "o"),
                LyricToken(2500, 4000, "見上げる", pronunciation = "miageru", kanaRuby = listOf(LyricKanaRuby(0, 2, "みあ"))),
            ),
        ))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
        val body = blocks.filter { field(it, "pronunciation") == false && field(it, "translation") == false }
        val translations = blocks.filter { field(it, "translation") == true }
        val annotations = blocks.filter { field(it, "pronunciation") == true }
        val romaji = annotations.filter { field(it, "text").toString() in setOf("yozora", "o", "miageru") }
        val hiragana = annotations.filter { field(it, "text").toString() in setOf("よぞら", "みあ") }
        assertEquals(3, romaji.size)
        assertEquals(2, hiragana.size)
        assertEquals(5, annotations.size) // No extra kana block for pure-kana token "を"
        val bodyTop = body.minOf { field(it, "y") as Float }
        val bodyBottomY = body.maxOf { field(it, "y") as Float }
        val translationY = translations.single().let { field(it, "y") as Float }
        assertTrue("romaji should stay above main text", romaji.all { (field(it, "y") as Float) < bodyTop })
        assertTrue("hiragana should sit below main text", hiragana.all { (field(it, "y") as Float) > bodyBottomY })
        assertTrue("translation should stay below hiragana", hiragana.all { (field(it, "y") as Float) < translationY })
        val romajiSize = (field(romaji.first(), "paint") as android.text.TextPaint).textSize
        val kanaSize = (field(hiragana.first(), "paint") as android.text.TextPaint).textSize
        assertTrue("below-main kana font should be more compact than romaji", kanaSize < romajiSize)
    }

    @Test fun kanjiKanaBelowMainLinksBrightnessToPronunciationOpacity() {
        val model = LyricLine(1000, 4000, LyricVoice(
            tokens = listOf(LyricToken(1000, 4000, "夜空", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら")))),
        ))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            pronunciationOpacity = .35f
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(600, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
        val body = blocks.filter { field(it, "pronunciation") == false && field(it, "translation") == false }
        val hiragana = blocks.filter { field(it, "pronunciation") == true }
        assertEquals(1, hiragana.size)
        val bodyBottom = body.maxOf {
            (field(it, "y") as Float) + (field(it, "layout") as android.text.StaticLayout).height
        }.toInt()
        val kanaTop = hiragana.minOf { field(it, "y") as Float }.toInt()
        assertTrue("hiragana ($kanaTop) should sit below body bottom ($bodyBottom)", kanaTop >= bodyBottom)
        assertTrue(kanaTop < view.height)
        val low = view.frame(0)
        assertEquals(89, Bitmap.createBitmap(low, 0, kanaTop, low.width, low.height - kanaTop).peakOpacity())
        view.pronunciationOpacity = .65f
        val high = view.frame(2500)
        assertEquals(166, Bitmap.createBitmap(high, 0, kanaTop, high.width, high.height - kanaTop).peakOpacity())
    }

    @Test fun customLayoutOrderPlacesHiraganaAboveMainAndRomajiBelow() {
        val model = LyricLine(1000, 4000, LyricVoice(
            translation = "仰望夜空",
            tokens = listOf(
                LyricToken(1000, 2000, "夜空", pronunciation = "yozora", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら"))),
                LyricToken(2000, 4000, "見上げる", pronunciation = "miageru", kanaRuby = listOf(LyricKanaRuby(0, 2, "みあ"))),
            ),
        ))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            lineLayoutOrder = listOf(
                LyricLineSlot.KANA,
                LyricLineSlot.MAIN,
                LyricLineSlot.PRONUNCIATION,
                LyricLineSlot.TRANSLATION,
            )
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
        val bodyTop = blocks.filter { field(it, "pronunciation") == false && field(it, "translation") == false }
            .minOf { field(it, "y") as Float }
        val bodyBottom = blocks.filter { field(it, "pronunciation") == false && field(it, "translation") == false }
            .maxOf { (field(it, "y") as Float) + (field(it, "layout") as android.text.StaticLayout).height }
        val annotations = blocks.filter { field(it, "pronunciation") == true }
        val kana = annotations.filter { field(it, "text").toString() in setOf("よぞら", "みあ") }
        val romaji = annotations.filter { field(it, "text").toString() in setOf("yozora", "miageru") }
        val translationY = blocks.single { field(it, "translation") == true }.let { field(it, "y") as Float }
        assertTrue(kana.isNotEmpty() && romaji.isNotEmpty())
        assertTrue("hiragana should sit above main text", kana.all { (field(it, "y") as Float) < bodyTop })
        assertTrue("romaji should sit below main text", romaji.all { (field(it, "y") as Float) >= bodyBottom })
        assertTrue("translation should sit below romaji", romaji.all { (field(it, "y") as Float) < translationY })
    }

    @Test fun customLayoutOrderPlacesTranslationAndKanaAboveMain() {
        val model = LyricLine(1000, 4000, LyricVoice(
            translation = "仰望夜空",
            tokens = listOf(
                LyricToken(1000, 4000, "夜空", pronunciation = "yozora", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら"))),
            ),
        ))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            lineLayoutOrder = listOf(
                LyricLineSlot.TRANSLATION,
                LyricLineSlot.PRONUNCIATION,
                LyricLineSlot.KANA,
                LyricLineSlot.MAIN,
            )
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
        val transY = blocks.single { field(it, "translation") == true }.let { field(it, "y") as Float }
        val romajiY = blocks.single { field(it, "pronunciation") == true && field(it, "text").toString() == "yozora" }
            .let { field(it, "y") as Float }
        val kanaY = blocks.single { field(it, "pronunciation") == true && field(it, "text").toString() == "よぞら" }
            .let { field(it, "y") as Float }
        val bodyY = blocks.single { field(it, "pronunciation") == false && field(it, "translation") == false }
            .let { field(it, "y") as Float }
        assertTrue(transY < romajiY && romajiY < kanaY && kanaY < bodyY)
    }

    @Test fun customLayoutOrderAllowsTranslationBetweenMainAndPronunciation() {
        val model = LyricLine(1000, 4000, LyricVoice(
            translation = "仰望夜空",
            tokens = listOf(
                LyricToken(1000, 4000, "夜空", pronunciation = "yozora", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら"))),
            ),
        ))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            lineLayoutOrder = listOf(
                LyricLineSlot.MAIN,
                LyricLineSlot.TRANSLATION,
                LyricLineSlot.PRONUNCIATION,
                LyricLineSlot.KANA,
            )
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = true, pronunciation = true, fontWeight = 0)
            reduceMotion = true
            measure(MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        fun field(block: Any, name: String) = block.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(block)
        val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
        val bodyBottom = blocks.single { field(it, "pronunciation") == false && field(it, "translation") == false }
            .let { (field(it, "y") as Float) + (field(it, "layout") as android.text.StaticLayout).height }
        val transY = blocks.single { field(it, "translation") == true }.let { field(it, "y") as Float }
        val pronY = blocks.single { field(it, "pronunciation") == true && field(it, "text").toString() == "yozora" }
            .let { field(it, "y") as Float }
        assertTrue(bodyBottom <= transY && transY < pronY)
    }

    @Test fun allTwentyFourLayoutPermutationsMeasureAndDrawCleanly() {
        fun <T> permutations(items: List<T>): List<List<T>> = if (items.size <= 1) listOf(items) else {
            items.flatMapIndexed { index, item ->
                val rest = items.filterIndexed { i, _ -> i != index }
                permutations(rest).map { listOf(item) + it }
            }
        }
        val model = LyricLine(1000, 4000, LyricVoice(
            translation = "仰望夜空",
            tokens = listOf(
                LyricToken(1000, 2000, "夜空", pronunciation = "yozora", kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら"))),
                LyricToken(2000, 4000, "見上げる", pronunciation = "miageru", kanaRuby = listOf(LyricKanaRuby(0, 2, "みあ"))),
            ),
        ))
        val allOrders = permutations(LyricLineSlot.entries)
        assertEquals(24, allOrders.size)
        for (order in allOrders) {
            val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
                kanjiKanaBelowMain = true
                lineLayoutOrder = order
                bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                    translation = true, pronunciation = true, fontWeight = 0)
                reduceMotion = true
                measure(MeasureSpec.makeMeasureSpec(640, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                layout(0, 0, measuredWidth, measuredHeight)
                setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
            }
            assertTrue("Expected positive height for order $order", view.measuredHeight > 0)
            val blocks = (LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }.get(view) as List<*>).filterNotNull()
            assertTrue(blocks.isNotEmpty())
            blocks.forEach { block ->
                val y = block.javaClass.getDeclaredField("y").apply { isAccessible = true }.getFloat(block)
                assertTrue("Expected finite non-negative y for $order, got $y", y.isFinite() && y >= 0f)
            }
            val bmp = view.frame(2000)
            assertTrue(bmp.height > 0)
        }
    }

    @Test fun changingTextScaleRemeasuresAnAlreadyBoundRow() {
        val view = row()
        val original = view.measuredHeight
        fun measureAt(scale: Float): Int {
            view.setTypography(LyricTypography(textScale = scale))
            view.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            return view.measuredHeight
        }
        assertTrue(measureAt(1.5f) > original)
        assertTrue(measureAt(.7f) < original)
        assertEquals(original, measureAt(1f))
    }

    @Test fun lineTimedPronunciationSwitchesBetweenWholeLineAndSpatialLayout() {
        val model = LyricLine(1000, 4000, LyricVoice(text = "君は東京",
            pronunciation = "kimi wa toukyou", tokens = listOf(
                LyricToken(0, 0, "君", pronunciation = "kimi"),
                LyricToken(0, 0, "は", pronunciation = "wa"),
                LyricToken(0, 0, "東京", pronunciation = "toukyou"))))
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            bind(model, timing = "Line", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = true, fontWeight = 0, backgroundAbove = false)
        }
        fun render(): Bitmap {
            view.measure(MeasureSpec.makeMeasureSpec(500, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            return view.frame(2000)
        }
        val whole = render()
        view.spatialPronunciation = true
        val paired = render()
        assertFalse(whole.sameAs(paired))
        view.spatialPronunciation = false
        assertTrue(whole.sameAs(render()))
    }

    @Test
    fun fullLineGlowBackgroundVoiceLightsAllTextImmediatelyWithoutWordSweep() {
        val chatLine = LyricLine(
            begin = 1_000L,
            end = 4_000L,
            main = LyricVoice(
                text = "Main lyric",
                tokens = listOf(LyricToken(1_000L, 4_000L, "Main lyric")),
            ),
            background = LyricVoice(
                text = "TapTcrrry：好听",
                tokens = emptyList(),
                begin = 1_000L,
                end = 4_000L,
                fullLineGlow = true,
            ),
        )
        val view = row(chatLine)
        view.setLinePresentation(
            emphasized = true,
            snap = true,
            now = SystemClock.uptimeMillis(),
            backgroundExpanded = true,
        )
        view.measure(
            MeasureSpec.makeMeasureSpec(500, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        assertTrue(view.drawingOutsetPx > 0)

        val atStart = view.frame(1_010L)
        val midLine = view.frame(2_500L)
        assertTrue(atStart.peakOpacity() >= 200)
        assertEquals(atStart.peakOpacity(), midLine.peakOpacity())
        val expandedHeight = view.measuredHeight

        // Advancing to subsequent lines keeps the injected chat sub-lyric visible in the song.
        view.setLinePresentation(
            emphasized = false,
            snap = true,
            now = SystemClock.uptimeMillis(),
            backgroundExpanded = false,
        )
        view.measure(
            MeasureSpec.makeMeasureSpec(500, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        assertEquals(expandedHeight, view.measuredHeight)
        val inactiveFrame = view.frame(6_000L)
        assertTrue(inactiveFrame.peakOpacity() in 45..200)

        // With an active fresh highlight deadline, an upcoming lookahead line glows brightly right away.
        val now = SystemClock.uptimeMillis()
        val freshLine = chatLine.copy(
            background = chatLine.background.copy(freshHighlightUntilUptimeMs = now + 3_200L),
        )
        val freshView = row(freshLine)
        freshView.setLinePresentation(
            emphasized = false,
            snap = true,
            now = now,
            backgroundExpanded = false,
        )
        freshView.measure(
            MeasureSpec.makeMeasureSpec(500, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        freshView.layout(0, 0, freshView.measuredWidth, freshView.measuredHeight)
        assertTrue(freshView.frame(500L).peakOpacity() >= 220)

        ShadowSystemClock.advanceBy(Duration.ofMillis(3_400L))
        assertTrue(freshView.frame(500L).peakOpacity() in 45..200)
    }

    @Test
    fun freshlyInjectedFullLineGlowChatPlaysEntranceAnimationEvenOnSnapFrame() {
        val now = SystemClock.uptimeMillis()
        val mainOnly = LyricLine(
            1_000L, 4_000L,
            LyricVoice(tokens = listOf(LyricToken(1_000L, 4_000L, "Hello"))),
        )
        val freshChat = mainOnly.copy(
            background = LyricVoice(
                text = "Alice: hi",
                begin = 1_000L,
                end = 4_000L,
                fullLineGlow = true,
                freshHighlightUntilUptimeMs = now + 3_200L,
                entranceAtUptimeMs = now,
            ),
        )
        val staleChat = mainOnly.copy(
            background = freshChat.background.copy(entranceAtUptimeMs = now - 5_000L),
        )

        val measuredRow = row(freshChat)
        fun measureHeight(): Int {
            measuredRow.requestLayout()
            measuredRow.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            return measuredRow.measuredHeight
        }
        val initialHeight = measureHeight()
        val animatingRow = row(freshChat)
        animatingRow.setLinePresentation(emphasized = true, snap = true, now = SystemClock.uptimeMillis())
        val drawingHeight = row(staleChat).measuredHeight
        animatingRow.layout(0, 0, animatingRow.measuredWidth, drawingHeight)
        val initialFrame = animatingRow.frame(2_000L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(70))
        val middleHeight = measureHeight()
        val midFrame = animatingRow.frame(2_000L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(350))
        val settledHeight = measureHeight()
        assertTrue("Chat row height should grow across frames: $initialHeight, $middleHeight, $settledHeight",
            initialHeight < middleHeight && middleHeight < settledHeight)
        val settledFrame = animatingRow.frame(2_000L)
        assertFalse("Fresh chat sub-lyric should animate in instead of snapping at t=0", initialFrame.sameAs(settledFrame))

        // Verify chat entrance moves strictly vertically top-to-bottom without left-to-right horizontal scaling.
        fun lowerHalfBounds(bmp: Bitmap): Triple<Int, Int, Int>? {
            var minX = Int.MAX_VALUE
            var maxX = -1
            var minY = Int.MAX_VALUE
            val startY = bmp.height / 2
            for (y in startY until bmp.height) {
                for (x in 0 until bmp.width) {
                    val alpha = (bmp.getPixel(x, y) ushr 24) and 0xFF
                    if (alpha > 80) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                    }
                }
            }
            return if (maxX >= minX) Triple(minX, maxX, minY) else null
        }
        val midBounds = lowerHalfBounds(midFrame)
        val settledBounds = lowerHalfBounds(settledFrame)
        assertNotNull(midBounds)
        assertNotNull(settledBounds)
        assertTrue(
            "Expected top-to-bottom vertical reveal (midY=${midBounds!!.third}, settledY=${settledBounds!!.third})",
            midBounds.third < settledBounds.third,
        )
        val midCenter = (midBounds.first + midBounds.second)
        val settledCenter = (settledBounds.first + settledBounds.second)
        assertTrue(
            "Expected invariant horizontal center (mid=$midBounds, settled=$settledBounds)",
            kotlin.math.abs(midCenter - settledCenter) <= 4,
        )

        val staleRow = row(staleChat)
        staleRow.setLinePresentation(emphasized = true, snap = true, now = SystemClock.uptimeMillis())
        val staleInitial = staleRow.frame(2_000L)
        ShadowSystemClock.advanceBy(Duration.ofMillis(350))
        val staleLater = staleRow.frame(2_000L)
        assertTrue("Stale chat sub-lyric should stay stably visible without re-animating", staleInitial.sameAs(staleLater))
    }

    private fun row(model: LyricLine = line, backgroundAbove: Boolean = false) =
        LyricInkView(RuntimeEnvironment.getApplication()).apply {
            bind(model, timing = "Word", credits = "", attribution = "", interlude = false,
                translation = false, pronunciation = false, fontWeight = 0, backgroundAbove = backgroundAbove)
            measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            layout(0, 0, measuredWidth, measuredHeight)
        }

    private fun LyricInkView.frame(time: Long): Bitmap {
        position = time
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
    }

    private fun LyricInkView.countDrawLayers(): LayerCounter =
        LayerCounter(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)).also(::draw)

    private class LayerCounter(val bitmap: Bitmap) : Canvas(bitmap) {
        var layers = 0
            private set

        override fun saveLayer(left: Float, top: Float, right: Float, bottom: Float, paint: Paint?): Int {
            layers++
            return super.saveLayer(left, top, right, bottom, paint)
        }

        override fun saveLayerAlpha(left: Float, top: Float, right: Float, bottom: Float, alpha: Int): Int {
            layers++
            return super.saveLayerAlpha(left, top, right, bottom, alpha)
        }
    }

    private fun Bitmap.peakOpacity(): Int {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        return pixels.maxOf(Color::alpha)
    }

    private fun Bitmap.verticalInkCenter(): Double {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        var totalAlpha = 0
        var weightedY = 0.0
        for (index in pixels.indices) {
            val alpha = Color.alpha(pixels[index])
            totalAlpha += alpha
            weightedY += (index / width) * alpha
        }
        check(totalAlpha > 0)
        return weightedY / totalAlpha
    }

    private fun Bitmap.horizontalInkSpread(): Double {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        var totalAlpha = 0
        var sum = 0.0
        var squares = 0.0
        for (index in pixels.indices) {
            val alpha = Color.alpha(pixels[index])
            val x = (index % width).toDouble()
            totalAlpha += alpha
            sum += x * alpha
            squares += x * x * alpha
        }
        check(totalAlpha > 0)
        val center = sum / totalAlpha
        return sqrt(squares / totalAlpha - center * center)
    }

    @Test
    fun autospacePreservesExactGapBehaviorAcrossPureMixedWaveAndEmoji() {
        val empty = LyricTextAutospace.apply("")
        assertEquals("", empty.text)
        assertEquals("", empty.layoutText())

        val single = LyricTextAutospace.apply("愛")
        assertEquals("愛", single.text)

        val pureJa = LyricTextAutospace.apply("夜空を見上げる")
        assertEquals("夜空を見上げる", pureJa.text)
        assertFalse(pureJa.hasGapBefore(2))

        val pureLatin = LyricTextAutospace.apply("Hello world 123")
        assertEquals("Hello world 123", pureLatin.text)

        val fullwidthLatin = LyricTextAutospace.apply("ＡＢあ")
        assertEquals("ＡＢあ", fullwidthLatin.text)

        val mixed = LyricTextAutospace.apply("愛してるLove")
        assertEquals("愛してる\u3000Love", mixed.text)
        assertTrue(mixed.hasGapBefore(4))
        assertEquals(5, mixed.displayOffset(4))
        assertEquals(4, mixed.displayEndOffset(4))

        val wave = LyricTextAutospace.apply("100~200〜")
        assertEquals("100\u3000~\u3000200\u3000〜", wave.text)

        val emoji = LyricTextAutospace.apply("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67あ")
        assertEquals("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67あ", emoji.text)
    }

    @Test
    fun wordTimedRubyAndKanaCellsSweepWithoutBuildingUnusedPronunciationBands() {
        val rubyModel = LyricLine(
            1_000L,
            4_000L,
            LyricVoice(
                translation = "抬头仰望夜空",
                tokens = listOf(
                    LyricToken(
                        1_000L,
                        2_500L,
                        "夜空",
                        pronunciation = "yozora",
                        ruby = listOf(
                            LyricRuby("よ", 1_000L, 1_750L),
                            LyricRuby("ぞら", 1_750L, 2_500L),
                        ),
                        kanaRuby = listOf(LyricKanaRuby(0, 2, "よぞら")),
                    ),
                    LyricToken(
                        2_500L,
                        4_000L,
                        "を見上げる",
                        pronunciation = "wo miageru",
                        kanaRuby = listOf(LyricKanaRuby(1, 3, "みあ")),
                    ),
                ),
            ),
        )
        val view = LyricInkView(RuntimeEnvironment.getApplication()).apply {
            kanjiKanaBelowMain = true
            lineLayoutOrder = listOf(
                LyricLineSlot.KANA,
                LyricLineSlot.PRONUNCIATION,
                LyricLineSlot.MAIN,
                LyricLineSlot.TRANSLATION,
            )
            bind(
                rubyModel,
                timing = "Word",
                credits = "",
                attribution = "",
                interlude = false,
                translation = true,
                pronunciation = true,
                fontWeight = 0,
            )
            reduceMotion = true
            measure(
                MeasureSpec.makeMeasureSpec(720, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            layout(0, 0, measuredWidth, measuredHeight)
            setLinePresentation(emphasized = true, snap = true, SystemClock.uptimeMillis())
        }
        val bmp = view.frame(2_000L)
        assertTrue(bmp.peakOpacity() > 150)

        @Suppress("UNCHECKED_CAST")
        val blocks = LyricInkView::class.java.getDeclaredField("blocks").apply { isAccessible = true }
            .get(view) as List<Any>
        val pronField = blocks.first().javaClass.getDeclaredField("pronunciation").apply { isAccessible = true }
        val bandsField = blocks.first().javaClass.getDeclaredField("bands").apply { isAccessible = true }
        val pronBlocks = blocks.filter { pronField.getBoolean(it) }
        val mainBlocks = blocks.filter { !pronField.getBoolean(it) && (bandsField.get(it) as List<*>).isNotEmpty() }
        assertTrue("Expected non-empty pronunciation/kana/ruby blocks", pronBlocks.isNotEmpty())
        assertTrue("Expected timed main blocks to keep glyph bands", mainBlocks.isNotEmpty())
        assertTrue(
            "Pronunciation/kana/ruby blocks should skip unused buildTimedCell bands",
            pronBlocks.all { (bandsField.get(it) as List<*>).isEmpty() },
        )
    }
}
