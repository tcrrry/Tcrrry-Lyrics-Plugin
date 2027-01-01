package com.tcrrry.lyrics.engine.hook

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class LyricsSourceMenuPolicyTest {
    @org.junit.Test fun stableHostSourcesStayDistinctFromPluginSearch() {
        for ((tag, name) in listOf("qq-music" to "QQ音乐", "netease-music" to "网易云音乐")) {
            org.junit.Assert.assertEquals("AM++ · " + name, LyricsSourceMenuPolicy.caption("ampp:" + tag))
            org.junit.Assert.assertEquals("AM++", LyricsSourceMenuPolicy.provider("ampp:" + tag))
            org.junit.Assert.assertEquals(name, LyricsSourceMenuPolicy.provider("desktop-lyrics:" + name))
        }
    }

    @Test fun disabledReplacementStillReportsTheActualHostCustomTtml() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val xml = "<tt><body><p begin=\"1s\" end=\"2s\">歌词</p></body></tt>"
        CurrentLyricsSourceStatus.recordHostApplied(context, HostLyricsDocument(42, xml, "manual", true))
        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.updateLyricsReplacementEnabled(context, false)
        val description = CurrentLyricsSourceStatus.description(context, 42)
        assertTrue(description.contains("AM++ · 自定义 TTML"))
        assertTrue(description.contains("跟随宿主"))
        assertTrue(CurrentLyricsSourceStatus.matchingInformation(context, 42).contains("由 AM++ 宿主选定并交付"))

        val inlinePronTtml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word" xml:lang="ja"><body><div><p begin="1s" end="2s" itunes:key="L1"><span begin="1s" end="2s">思い</span><span ttm:role="x-roman">omoi</span></p></div></body></tt>"""
        CurrentLyricsSourceStatus.recordHostApplied(context, HostLyricsDocument(43, inlinePronTtml, "manual", true))
        val customDesc = CurrentLyricsSourceStatus.description(context, 43)
        assertTrue("Expected 自带发音 in $customDesc", customDesc.contains("自带发音"))
        assertTrue(CurrentLyricsSourceStatus.canEmphasizePronunciation(context, 43))
    }
    @Test fun mergesLegacySourceOrderAtItsEarliestPositionAndMigratesSongSelection() {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        assertEquals(listOf("QQ音乐", LyricsSourceMenuPolicy.AMPP, "网易云音乐", "酷狗音乐"),
            policy.normalizeSourceOrder(listOf("QQ音乐", LyricsSourceMenuPolicy.AUTHOR, "网易云音乐", LyricsSourceMenuPolicy.NATIVE)))
        assertEquals(listOf("QQ音乐", "网易云音乐", LyricsSourceMenuPolicy.AMPP, "酷狗音乐"),
            policy.normalizeSourceOrder(listOf("QQ音乐", "LRCLIB", "网易云音乐")))
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        com.tcrrry.lyrics.plugin.PluginStorage.run {
            context.pluginPreferences("ampp-current-lyrics-source", 0).edit()
                .putString("selected_10", LyricsSourceMenuPolicy.AUTHOR).commit()
        }
        assertEquals(LyricsSourceMenuPolicy.AMPP, CurrentLyricsSourceStatus.selectedSource(context, 10))
        assertEquals(1, LyricsSourceMenuPolicy.sources.count { it == LyricsSourceMenuPolicy.AMPP })
        assertFalse(LyricsSourceMenuPolicy.sources.contains(LyricsSourceMenuPolicy.AUTHOR))
        assertFalse(LyricsSourceMenuPolicy.sources.contains(LyricsSourceMenuPolicy.NATIVE))
    }
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }
    @Test fun cyclesFromTheAppliedAutomaticProviderWhenThereIsNoExplicitSelection() {
        assertEquals("网易云音乐", LyricsSourceMenuPolicy.next("desktop-lyrics:QQ音乐", null))
        assertEquals("酷狗音乐", LyricsSourceMenuPolicy.next("desktop-lyrics:网易云音乐", null))
        assertEquals(LyricsSourceMenuPolicy.AMPP, LyricsSourceMenuPolicy.next("desktop-lyrics:酷狗音乐", null))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.next("APPLE_NATIVE", null))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.next("am-lyrics", null))
    }
    @Test fun aFailedSwitchCanAdvanceAgainWithoutClaimingTheFailedSourceWasApplied() {
        assertEquals("酷狗音乐", LyricsSourceMenuPolicy.next("desktop-lyrics:QQ音乐", "网易云音乐"))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.caption("desktop-lyrics:QQ音乐"))
    }
    @Test fun nativeAndManualLyricsStartWithTheFirstProvider() {
        for (source in listOf(null, "manual", "automatic-cache")) {
            assertEquals("QQ音乐", LyricsSourceMenuPolicy.next(source, null))
            assertNull(LyricsSourceMenuPolicy.provider(source))
        }
        assertEquals("手动歌词", LyricsSourceMenuPolicy.caption("manual"))
        assertEquals("缓存来源未记录", LyricsSourceMenuPolicy.caption("automatic-cache"))
    }
    @Test fun unrecognizedMetadataDoesNotBecomeAProviderSelection() {
        assertNull(LyricsSourceMenuPolicy.provider("desktop-lyrics:unexpected"))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.next("desktop-lyrics:unexpected", "unexpected"))
    }
    @Test fun menuGesturesCannotModifyTheNextSong() {
        assertFalse(LyricsSourceMenuPolicy.canAct(100L, 101L))
        assertTrue(LyricsSourceMenuPolicy.canAct(100L, 100L))
    }
    @Test fun missingSongNeverStartsAMatch() {
        assertFalse(LyricsSourceMenuPolicy.canAct(0L, 0L))
        assertFalse(LyricsSourceMenuPolicy.canAct(100L, null))
        assertFalse(LyricsSourceMenuPolicy.canAct(-1L, -1L))
    }
    @Test fun nativeAndAuthorSourcesHaveDifferentCaptionsAndNeverClaimAnUnknownSourceIsNative() {
        assertEquals("AM++ · 原生", LyricsSourceMenuPolicy.caption("APPLE_NATIVE"))
        assertEquals("AM++ · AM-Lyrics", LyricsSourceMenuPolicy.caption("am-lyrics"))
        assertEquals("AM++ · AM-Lyrics", LyricsSourceMenuPolicy.caption("ampp:am-lyrics"))
        assertEquals("来源尚未确认", LyricsSourceMenuPolicy.caption(null))
        assertEquals("AMLL TTML 库", LyricsSourceMenuPolicy.caption("amll-ttml-db"))
        val detail = TtmlAuxiliaryOrigins(setOf("author"), setOf("author")).detail()
        assertTrue(detail.contains("AM-Lyrics 译文"))
        assertTrue(detail.contains("AM-Lyrics 发音"))
        val amllDoc = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">t</text></translation></translations>
                <transliterations><transliteration><text for="L1">p</text></transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body><div><p begin="1s" end="2s" itunes:key="L1">詞</p></div></body>
            </tt>
        """.trimIndent()
        val amllOrigins = TtmlAuxiliaryOrigins.original("ampp:amll-ttml-db", amllDoc)
        assertEquals(setOf("ampp:amll-ttml-db"), amllOrigins.translation)
        assertEquals(setOf("ampp:amll-ttml-db"), amllOrigins.pronunciation)
        assertEquals("AM++ · AMLL TTML 库", TtmlAuxiliaryOrigins.amppOriginCaption("ampp:amll-ttml-db"))
        assertEquals("AM++ · Lunabeat", TtmlAuxiliaryOrigins.amppOriginCaption("ampp:lunabeat-ttml-hub"))
        assertEquals("AM++ · AM-Lyrics", TtmlAuxiliaryOrigins.amppOriginCaption("author"))
        assertEquals("AM++ · 原生", TtmlAuxiliaryOrigins.amppOriginCaption("native"))
    }

    @Test fun lrclibIsSelectableAndFallbackWithoutJoiningPrimaryFourTabs() {
        assertFalse(LyricsSourceMenuPolicy.sources.contains(LyricsSourceMenuPolicy.LRCLIB))
        assertTrue(LyricsSourceMenuPolicy.selectableSources.contains(LyricsSourceMenuPolicy.LRCLIB))
        assertTrue(LyricsSourceMenuPolicy.allThirdPartySources.contains(LyricsSourceMenuPolicy.LRCLIB))
        assertEquals(LyricsSourceMenuPolicy.LRCLIB, LyricsSourceMenuPolicy.provider("desktop-lyrics:LRCLIB"))
        assertEquals(LyricsSourceMenuPolicy.LRCLIB, LyricsSourceMenuPolicy.caption("desktop-lyrics:LRCLIB"))
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        CurrentLyricsSourceStatus.selectSource(context, 99L, LyricsSourceMenuPolicy.LRCLIB)
        assertEquals(LyricsSourceMenuPolicy.LRCLIB, CurrentLyricsSourceStatus.selectedSource(context, 99L))
        val order = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.normalizeSourceOrder(listOf("QQ音乐", "LRCLIB", "网易云音乐"))
        assertEquals(4, order.size)
        assertFalse(order.contains(LyricsSourceMenuPolicy.LRCLIB))
    }

    @Test fun lrcLibFallbackSurfacesWhenTimedSourcesAreScarce() {
        assertTrue(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = true, loadingSources = true, amHasTimed = true, thirdPartyTimedSources = 3))
        assertFalse(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = true, amHasTimed = false, thirdPartyTimedSources = 0))
        // Well-covered tracks (>= 2 timed sources) keep the 4-tab picker clean.
        assertFalse(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = false, amHasTimed = true, thirdPartyTimedSources = 1))
        assertFalse(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = false, amHasTimed = false, thirdPartyTimedSources = 2))
        // Scarce timed coverage (<= 1 timed source across AM++ and Chinese sources) reveals LRCLIB.
        assertTrue(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = false, amHasTimed = true, thirdPartyTimedSources = 0))
        assertTrue(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = false, amHasTimed = false, thirdPartyTimedSources = 1))
        assertTrue(LyricsSourceMenuPolicy.shouldShowLrcLibFallback(usingLrcLib = false, loadingSources = false, amHasTimed = false, thirdPartyTimedSources = 0))
    }
}
