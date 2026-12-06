package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.widget.SeekBar
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import com.tcrrry.lyrics.plugin.TestPluginContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LyricContrastControlsTest {
    @Test fun sliderLoadsSavedValueAndSavesOnReleaseWithoutChangingOtherPreferences() {
        TestPluginContext.attach()
        try {
            Robolectric.buildActivity(Activity::class.java).setup().use { host ->
                val activity = host.get()
                LyricsPreference.updateRubyPronunciation(activity, true)
                assertEquals(94, LyricsPreference.highlightBrightness(activity))
                assertEquals(10, LyricsPreference.baseBrightness(activity))
                assertEquals(25, LyricsPreference.auxiliaryBrightness(activity))
                val controls = TcrrryLyricsSettingsUi.lyricContrastControls(activity)
                val sliders = (0 until controls.childCount).map { controls.getChildAt(it) }.filterIsInstance<SeekBar>()
                assertEquals(3, sliders.size)
                assertTrue(sliders.all { it.progress == 50 })
                val levels = mapOf("已唱正文" to 63, "待唱正文" to 22, "发音与译文" to 40)
                for ((name, progress) in levels) {
                    val slider = sliders.single { it.contentDescription == name }
                    slider.progress = progress
                    SeekBar::class.java.getDeclaredMethod("onStopTrackingTouch").apply { isAccessible = true }.invoke(slider)
                }
                val reopened = TcrrryLyricsSettingsUi.lyricContrastControls(activity)
                for (bar in (0 until reopened.childCount).map { reopened.getChildAt(it) }.filterIsInstance<SeekBar>())
                    assertEquals(levels.getValue(bar.contentDescription.toString()), bar.progress)
                assertEquals(96, LyricsPreference.highlightBrightness(activity))
                assertEquals(4, LyricsPreference.baseBrightness(activity))
                assertEquals(20, LyricsPreference.auxiliaryBrightness(activity))
                assertTrue(LyricsPreference.rubyPronunciation(activity))
                assertFalse(LyricsPreference.kanjiKanaBelowMain(activity))
                LyricsPreference.resetTextBrightness(activity)
                assertEquals(94, LyricsPreference.highlightBrightness(activity))
                assertEquals(10, LyricsPreference.baseBrightness(activity))
                assertEquals(25, LyricsPreference.auxiliaryBrightness(activity))
                assertFalse(LyricsPreference.kanjiKanaBelowMain(activity))
            }
        } finally { TestPluginContext.current.close() }
    }
    @Test fun legacyContrastAndSeparateAnnotationValuesMigrateWithoutDeletingSavedKeys() {
        TestPluginContext.attach()
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            LyricsPreference.updateLyricContrast(activity, 100)
            LyricsPreference.updatePronunciationBrightness(activity, 20)
            LyricsPreference.updateTranslationBrightness(activity, 40)
            assertEquals(10, LyricsPreference.baseBrightness(activity))
            assertEquals(30, LyricsPreference.auxiliaryBrightness(activity))
            LyricsPreference.updateBaseBrightness(activity, 22)
            LyricsPreference.updateAuxiliaryBrightness(activity, 50)
            LyricsPreference.updateLyricContrast(activity, 0)
            assertEquals(22, LyricsPreference.baseBrightness(activity))
            assertEquals(50, LyricsPreference.auxiliaryBrightness(activity))
            assertEquals(20, LyricsPreference.pronunciationBrightness(activity))
            assertEquals(40, LyricsPreference.translationBrightness(activity))
            LyricsPreference.updateHighlightBrightness(activity, 200)
            assertEquals(100, LyricsPreference.highlightBrightness(activity))
            LyricsPreference.updateBaseBrightness(activity, -10)
            assertEquals(0, LyricsPreference.baseBrightness(activity))
        } finally { TestPluginContext.current.close() }
    }

}
