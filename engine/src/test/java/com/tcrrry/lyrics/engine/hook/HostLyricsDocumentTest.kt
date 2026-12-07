package com.tcrrry.lyrics.engine.hook

import org.junit.Assert.*
import org.junit.Test

class HostLyricsDocumentTest {
    private val line = """<tt itunes:timing="Line"><body><p begin="1s" end="3s">词</p></body></tt>"""
    private val word = """<tt itunes:timing="Word"><body><p><span begin="1s" end="3s">词</span></p></body></tt>"""
    private val order = listOf("网易云音乐", LyricsSourceMenuPolicy.AMPP, "QQ音乐", "LRCLIB")
    private fun wins(explicit: Boolean, enabled: Boolean = true, selected: String? = null,
        candidate: String? = "desktop-lyrics:网易云音乐", xml: String? = word, quality: Boolean = true,
        hostXml: String = line) = HostLyricsDocument(1, hostXml, "manual", explicit)
        .wins(enabled, selected, candidate, xml, quality, order)

    @Test fun hostManualAndExplicitChoicesOverrideAutomaticMatchingAndPluginSelection() {
        assertTrue(wins(true))
        assertTrue(wins(true, selected = "QQ音乐"))
    }
    @Test fun disablingReplacementAlwaysFollowsTheHost() {
        assertTrue(wins(false, enabled = false, selected = "QQ音乐"))
    }
    @Test fun automaticHostObeysOrderAndWordPreference() {
        assertFalse(wins(false))
        assertTrue(wins(false, candidate = "desktop-lyrics:QQ音乐", xml = line))
        assertFalse(wins(false, candidate = "desktop-lyrics:QQ音乐", xml = word, quality = false))
        assertTrue(wins(false, xml = line, quality = false, hostXml = word))
    }
    @Test fun explicitPluginSelectionAndHostFinalDocumentAreRespected() {
        assertFalse(wins(false, selected = "QQ音乐"))
        assertTrue(wins(false, selected = LyricsSourceMenuPolicy.AMPP))
        assertTrue(wins(false, candidate = "APPLE_NATIVE"))
        assertTrue(wins(false, xml = null))
    }
}
