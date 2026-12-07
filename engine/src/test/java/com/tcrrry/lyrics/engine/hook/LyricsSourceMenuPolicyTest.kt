package com.tcrrry.lyrics.engine.hook

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class LyricsSourceMenuPolicyTest {
    @Test fun disabledReplacementStillReportsTheActualHostCustomTtml() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val xml = "<tt><body><p begin=\"1s\" end=\"2s\">歌词</p></body></tt>"
        CurrentLyricsSourceStatus.recordHostApplied(context, HostLyricsDocument(42, xml, "manual", true))
        com.tcrrry.lyrics.engine.lyrics.LyricsPreference.updateLyricsReplacementEnabled(context, false)
        val description = CurrentLyricsSourceStatus.description(context, 42)
        assertTrue(description.contains("AM++ · 自定义 TTML"))
        assertTrue(description.contains("跟随宿主"))
        assertTrue(CurrentLyricsSourceStatus.matchingInformation(context, 42).contains("由 AM++ 宿主选定并交付"))
    }
    @Test fun mergesLegacySourceOrderAtItsEarliestPositionAndMigratesSongSelection() {
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        assertEquals(listOf("QQ音乐", LyricsSourceMenuPolicy.AMPP, "网易云音乐", "LRCLIB"),
            policy.normalizeSourceOrder(listOf("QQ音乐", LyricsSourceMenuPolicy.AUTHOR, "网易云音乐", LyricsSourceMenuPolicy.NATIVE)))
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
        assertEquals("LRCLIB", LyricsSourceMenuPolicy.next("desktop-lyrics:网易云音乐", null))
        assertEquals(LyricsSourceMenuPolicy.AMPP, LyricsSourceMenuPolicy.next("desktop-lyrics:LRCLIB", null))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.next("APPLE_NATIVE", null))
        assertEquals("QQ音乐", LyricsSourceMenuPolicy.next("am-lyrics", null))
    }
    @Test fun aFailedSwitchCanAdvanceAgainWithoutClaimingTheFailedSourceWasApplied() {
        assertEquals("LRCLIB", LyricsSourceMenuPolicy.next("desktop-lyrics:QQ音乐", "网易云音乐"))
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
        assertEquals("AM++ · 整理库", LyricsSourceMenuPolicy.caption("am-lyrics"))
        assertEquals("来源尚未确认", LyricsSourceMenuPolicy.caption(null))
        assertEquals("AMLL TTML 库", LyricsSourceMenuPolicy.caption("amll-ttml-db"))
    }
}
