package com.tcrrry.lyrics.engine.hook
import org.junit.Assert.*
import org.junit.Test
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class NativeLyricsPreferencePolicyTest {
    @Test fun unknownPreparedTimingCannotTriggerNativeRefresh() {
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(
            true, null, "<tt><body><p>君</p></body></tt>", false,
            "desktop-lyrics:网易云音乐", null, false, listOf(LyricsSourceMenuPolicy.NATIVE, "网易云音乐")))
    }
    @Test fun automaticRefreshCannotDowngradeAReusableResult() {
        val line = "<tt><body><p>君</p></body></tt>"
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        val order = listOf("网易云音乐", LyricsSourceMenuPolicy.NATIVE, "QQ音乐")
        assertTrue(NativeLyricsPreferencePolicy.retainsExisting(false, "desktop-lyrics:QQ音乐", word, "APPLE_NATIVE", line, order))
        assertTrue(NativeLyricsPreferencePolicy.retainsExisting(true, "desktop-lyrics:网易云音乐", line, "APPLE_NATIVE", word, order))
        assertTrue(NativeLyricsPreferencePolicy.retainsExisting(true, "APPLE_NATIVE", line, null, null, order))
        assertFalse(NativeLyricsPreferencePolicy.retainsExisting(false, "desktop-lyrics:网易云音乐", line, "desktop-lyrics:QQ音乐", word, order))
    }

    @Test fun customLyricsNeverInheritAutomaticNativePriorityOrDisplacePlatformLineResults() {
        val line = "<tt><body><p>用户随意导入</p></body></tt>"
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        assertFalse(NativeLyricsPreferencePolicy.preferNative(true, null, word, true))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(false, null, word, true))
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(null, line, line, true))
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(null, line, null, true))
        assertTrue(NativeLyricsPreferencePolicy.preferNative(true, null, word, false))
        assertTrue(NativeLyricsPreferencePolicy.preferNative(false, LyricsSourceMenuPolicy.NATIVE, line, true))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(true, "QQ音乐", word, true))
    }
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }
    @Test fun legacyNativeAndAuthorSelectionsBothBecomeExplicitAmpp() {
        assertTrue(NativeLyricsPreferencePolicy.preferNative(false, LyricsSourceMenuPolicy.NATIVE))
        assertTrue(NativeLyricsPreferencePolicy.preferNative(true, null))
        assertTrue(NativeLyricsPreferencePolicy.preferNative(true, LyricsSourceMenuPolicy.AUTHOR))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(true, "QQ音乐"))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(false, null))
    }
    @Test fun lateNativeLineDoesNotDiscardReadyWordCacheOrRestartPendingLookup() {
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(false, null, TtmlTimingMode.WORD, false))
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(false, null, null, true))
        assertTrue(NativeLyricsPreferencePolicy.refreshForNativeDocument(false, null, TtmlTimingMode.NON_WORD, false))
        assertTrue(NativeLyricsPreferencePolicy.refreshForNativeDocument(true, null, TtmlTimingMode.WORD, false))
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(false, "QQ音乐", null, false))
    }
    @Test fun emptyTimedSpansAndMetadataAreNotNativeLyrics() {
        assertFalse(NativeLyricsPreferencePolicy.hasContent("<tt><head>title</head><body><p><span begin=\"1s\" end=\"2s\"> </span></p></body></tt>"))
        assertTrue(NativeLyricsPreferencePolicy.hasContent("<tt><body><p><span begin=\"1s\">君</span></p></body></tt>"))
    }
    @Test fun wordPreferenceUsesNativeTimedWordsButNotLineLyricsOrAnEmptyWordDeclaration() {
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        assertTrue(NativeLyricsPreferencePolicy.preferNative(false, null, word))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(false, null, word.replace("Word", "Line")))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(false, null, """<tt itunes:timing="Word"><body><p>君</p></body></tt>"""))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(false, "QQ音乐", word))
        assertTrue(NativeLyricsPreferencePolicy.preferNative(false, LyricsSourceMenuPolicy.AUTHOR, word))
    }
    @Test fun headOnlyAndBlankWordSpansDoNotClaimNativeWordPriority() {
        assertFalse(TtmlTimingPolicy.hasTimedWords("""<tt itunes:timing="Word"><head><p><span begin="1s" end="2s">title</span></p></head><body><p>君</p></body></tt>"""))
        assertFalse(TtmlTimingPolicy.hasTimedWords("""<tt itunes:timing="Word"><body><p><span begin="1s" end="2s"> </span></p></body></tt>"""))
    }
    @Test fun automaticLineFallbackPrefersNativeToAnyLineSourceOrNoResult() {
        val line = "<tt><body><p>君</p></body></tt>"
        assertTrue(NativeLyricsPreferencePolicy.useNativeLineFallback(null, line, line))
        assertTrue(NativeLyricsPreferencePolicy.useNativeLineFallback(null, line, null))
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(null, line, word))
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(null, "<tt><body/></tt>", line))
    }
    @Test fun nativeFallbackNeverOverridesExplicitlySelectedPlatformOrAuthor() {
        val line = "<tt><body><p>君</p></body></tt>"
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback("QQ音乐", line, null))
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(LyricsSourceMenuPolicy.AUTHOR, line, line))
    }

    @Test fun customSourceOrderControlsNativePriorityInQualityAndWordModes() {
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        val line = "<tt><body><p>君</p></body></tt>"
        val neteaseFirstOrder = listOf("网易云音乐", LyricsSourceMenuPolicy.NATIVE, LyricsSourceMenuPolicy.AUTHOR, "QQ音乐", "LRCLIB")
        val nativeFirstOrder = listOf(LyricsSourceMenuPolicy.NATIVE, "网易云音乐", LyricsSourceMenuPolicy.AUTHOR, "QQ音乐", "LRCLIB")

        assertFalse(NativeLyricsPreferencePolicy.preferNativeBeforeSearch(true, null, word, false, neteaseFirstOrder))
        assertTrue(NativeLyricsPreferencePolicy.preferNativeBeforeSearch(true, null, word, false, nativeFirstOrder))
        assertTrue(NativeLyricsPreferencePolicy.preferNativeBeforeSearch(false, null, word, false, nativeFirstOrder))
        assertFalse(NativeLyricsPreferencePolicy.preferNativeBeforeSearch(false, null, line, false, nativeFirstOrder))

        // Quality mode: higher ranked NetEase beats native; higher ranked QQ beats native? Wait: in neteaseFirstOrder, native is rank 1 and QQ is rank 3!
        assertFalse(NativeLyricsPreferencePolicy.nativeBeatsCandidate(true, null, word, "desktop-lyrics:网易云音乐", line, false, neteaseFirstOrder))
        assertTrue(NativeLyricsPreferencePolicy.nativeBeatsCandidate(true, null, word, "desktop-lyrics:QQ音乐", word, false, neteaseFirstOrder))

        // Word mode: native word beats NetEase line even if NetEase is ordered first; NetEase word beats native word.
        assertTrue(NativeLyricsPreferencePolicy.nativeBeatsCandidate(false, null, word, "desktop-lyrics:网易云音乐", line, false, neteaseFirstOrder))
        assertFalse(NativeLyricsPreferencePolicy.nativeBeatsCandidate(false, null, word, "desktop-lyrics:网易云音乐", word, false, neteaseFirstOrder))

        // Already prepared/cached enriched APPLE_NATIVE never triggers a cache-deleting refreshCurrent.
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(
            true, null, line, false, "APPLE_NATIVE", TtmlTimingMode.NON_WORD, false, nativeFirstOrder))
        // Higher-ranked cached NetEase in quality mode is not displaced by late native arrival.
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(
            true, null, word, false, "desktop-lyrics:网易云音乐", TtmlTimingMode.WORD, false, neteaseFirstOrder))
    }

    @Test fun explicitlyUntimedStaticNativeNeverBeatsSyncedThirdPartyLyrics() {
        val untimedNative = """<tt itunes:timing="None"><body><p>静</p></body></tt>"""
        val syncedThirdParty = """<tt itunes:timing="Line"><body><p begin="1s" end="3s">动</p></body></tt>"""
        val nativeFirstOrder = listOf(LyricsSourceMenuPolicy.NATIVE, "网易云音乐", LyricsSourceMenuPolicy.AUTHOR, "QQ音乐", "LRCLIB")

        assertTrue(TtmlTimingPolicy.isExplicitlyUntimed(untimedNative))
        assertFalse(TtmlTimingPolicy.isExplicitlyUntimed(syncedThirdParty))
        assertFalse(NativeLyricsPreferencePolicy.preferNative(true, null, untimedNative, false))
        assertFalse(NativeLyricsPreferencePolicy.preferNativeBeforeSearch(true, null, untimedNative, false, nativeFirstOrder))
        assertFalse(NativeLyricsPreferencePolicy.nativeBeatsCandidate(
            true, null, untimedNative, "desktop-lyrics:QQ音乐", syncedThirdParty, false, nativeFirstOrder))
        assertFalse(NativeLyricsPreferencePolicy.useNativeLineFallback(null, untimedNative, syncedThirdParty, false))
        assertFalse(NativeLyricsPreferencePolicy.refreshForNativeDocument(
            true, null, untimedNative, false, "desktop-lyrics:QQ音乐", TtmlTimingMode.NON_WORD, false, nativeFirstOrder))
    }

    @Test fun explicitAmppSelectionAllowsNativeToBeatCandidate() {
        val line = "<tt><body><p>君</p></body></tt>"
        val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="2s">君</span></p></body></tt>"""
        val order = listOf("网易云音乐", "QQ音乐", LyricsSourceMenuPolicy.AMPP)
        assertTrue(NativeLyricsPreferencePolicy.nativeBeatsCandidate(
            true, LyricsSourceMenuPolicy.AMPP, line, "desktop-lyrics:网易云音乐", word, false, order))
        assertTrue(NativeLyricsPreferencePolicy.nativeBeatsCandidate(
            false, LyricsSourceMenuPolicy.NATIVE, line, "desktop-lyrics:QQ音乐", word, false, order))
    }

}
