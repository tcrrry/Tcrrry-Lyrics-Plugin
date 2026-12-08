package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import com.tcrrry.lyrics.sources.DirectLyricsRepository
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AuxiliaryLoadDiagnosticsTest {
    @org.junit.Before fun attachPlugin() {
        com.tcrrry.lyrics.plugin.TestPluginContext.attach()
        AuxiliaryLoadDiagnostics.clearAll()
    }

    @org.junit.After fun closePlugin() {
        CurrentLyricsSourceStatus.activeDocumentProvider = null
        CurrentLyricsSourceStatus.installAuxiliaryReloadHandler { false }
        AuxiliaryLoadDiagnostics.clearAll()
        com.tcrrry.lyrics.plugin.TestPluginContext.current.close()
    }

    private fun context(): Context = Robolectric.buildActivity(Activity::class.java).setup().get().also {
        it.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true).putBoolean("korean_enabled", true).putBoolean("primary", false).commit()
        it.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit().putString("mode", "off").commit()
    }

    private val inlineJapaneseCustomTtml = """
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xml:lang="ja" itunes:timing="Word">
          <head><metadata><ttm:agent xml:id="v1" type="person"/></metadata></head>
          <body dur="00:00:10.000"><div>
            <p begin="00:00:01.000" end="00:00:03.000" ttm:agent="v1" itunes:key="L1">
              <span begin="00:00:01.000" end="00:00:02.000">止められない</span><span begin="00:00:02.000" end="00:00:03.000">この思い</span>
              <span ttm:role="x-roman" xml:lang="ja-Latn">tomerarenai kono omoi</span>
            </p>
          </div></body>
        </tt>
    """.trimIndent()

    @Test fun inlineAmllCustomTtmlShowsBuiltInPronunciationAndReportsMissingTranslationReasons() {
        val context = context()
        val songId = 9001L
        val normalized = TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(inlineJapaneseCustomTtml)
        assertEquals("ja", TtmlOriginalLanguage.read(normalized))
        assertEquals(setOf("custom"), TtmlAuxiliaryOrigins.original("ampp:manual", normalized).pronunciation)
        assertTrue(TtmlAuxiliaryOrigins.original("ampp:manual", normalized).translation.isEmpty())

        CurrentLyricsSourceStatus.recordHostApplied(context, HostLyricsDocument(songId, inlineJapaneseCustomTtml, "manual", true))
        val description = CurrentLyricsSourceStatus.description(context, songId)
        assertTrue("Expected 自带发音 in $description", description.contains("自带发音"))
        assertTrue(CurrentLyricsSourceStatus.canEmphasizePronunciation(context, songId))

        CurrentLyricsSourceStatus.activeDocumentProvider = { if (it == songId) inlineJapaneseCustomTtml else null }
        val track = DesktopLyricsTrack("イエナイ", "Soala", "", 178_000L, songId)
        val enrichment = FallbackLyricsTranslation(
            context = context,
            platformLookup = { listOf(DirectLyricsRepository.Result(lyrics = "[00:01.000]別の歌詞", source = "QQ音乐", score = 40)) },
            worker = Executor { it.run() },
        )
        enrichment.enrichWithTrack(songId, AutoLyricsCandidate("ampp:manual", inlineJapaneseCustomTtml), track)
        val snapshot = AuxiliaryLoadDiagnostics.inspect(context, songId)
        assertTrue(snapshot.hasDocument)
        assertEquals(1, snapshot.totalLines)
        assertEquals(1, snapshot.needsTranslationLines)
        assertEquals(0, snapshot.translatedLines)
        assertEquals(1, snapshot.pronunciationLines)
        assertEquals(AuxCheckStatus.FAILED, snapshot.items.first { it.title == "译文装载" }.status)
        assertEquals(AuxCheckStatus.OK, snapshot.items.first { it.title == "发音装载" }.status)
        assertTrue(snapshot.failureReasons.any { it.contains("QQ音乐") || it.contains("未能找到") || it.contains("评分") })
        assertTrue(snapshot.failureReasons.any { it.contains("关闭") })
        assertTrue(snapshot.reloadFeedbackMessage().contains("译文装载失败"))
    }

    @Test fun reloadCallbackReceivesSuccessWhenPlatformAndMachineFillCustomTtml() {
        val context = context()
        context.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit().putString("mode", "offline").commit()
        val songId = 9002L
        val track = DesktopLyricsTrack("イエナイ", "Soala", "", 178_000L, songId)
        var activeDoc = inlineJapaneseCustomTtml
        CurrentLyricsSourceStatus.activeDocumentProvider = { if (it == songId) activeDoc else null }
        val enrichment = FallbackLyricsTranslation(
            context = context,
            platformLookup = { emptyList() },
            worker = Executor { it.run() },
            translateRows = { _, emit ->
                emit(org.json.JSONObject().put("id", 0).put("text", "无法抑制的这份思念"))
            },
        )
        CurrentLyricsSourceStatus.installAuxiliaryReloadHandler { id ->
            if (id != songId) return@installAuxiliaryReloadHandler false
            AuxiliaryLoadDiagnostics.markStarted(id)
            activeDoc = enrichment.enrichWithTrack(id, AutoLyricsCandidate("ampp:manual", inlineJapaneseCustomTtml), track).ttml
            true
        }
        var callbackResult: AuxReloadResult? = null
        val started = CurrentLyricsSourceStatus.reloadAuxiliaries(songId, context) { callbackResult = it }
        assertTrue(started)
        val result = requireNotNull(callbackResult)
        assertTrue(result.success)
        assertTrue(result.message.contains("装载完成"))
        assertEquals(1, result.snapshot?.translatedLines)
        assertEquals(1, result.snapshot?.pronunciationLines)
    }

    @Test fun reloadReportsClearFailureWhenNoSongOrPageActive() {
        val context = context()
        var callbackResult: AuxReloadResult? = null
        val started = CurrentLyricsSourceStatus.reloadAuxiliaries(9003L, context) { callbackResult = it }
        assertFalse(started)
        val result = requireNotNull(callbackResult)
        assertFalse(result.started)
        assertFalse(result.success)
        assertTrue(result.message.contains("歌词页"))
    }
}
