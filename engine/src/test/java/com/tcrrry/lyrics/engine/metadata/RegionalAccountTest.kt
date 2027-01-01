package com.tcrrry.lyrics.engine.metadata

import org.junit.Assert.*
import org.junit.Test

class RegionalAccountTest {
    @Test fun mainlandRequestsOriginalAndKeepsMainlandFirst() {
        assertEquals(0, RegionalNames.alternate(1))
        assertEquals(1, RegionalNames.alternate(0))
        assertEquals(1, RegionalNames.alternate(6))
        val cn = DualCatalog.Credit("星空", "歌手甲")
        val original = DualCatalog.Credit("Stars", "Artist A")
        val pair = RegionalNames.reversePair(cn, original)
        assertEquals("Stars", RegionalNames.companion(1, pair, true))
        assertEquals("Artist A", RegionalNames.companion(1, pair, false))
        assertEquals("星空", RegionalNames.companion(0, pair, true))
        assertEquals(original, RegionalNames.verifiedOrigin(cn, pair))
        assertNull(RegionalNames.verifiedOrigin(cn.copy(artist = "歌手乙"), pair))
        assertNull(RegionalNames.verifiedOrigin(cn.copy(title = "星光"), pair))
    }
    @Test fun originalMustBePresentAndOnlyDistinctFieldsAreShown() {
        val cn = DualCatalog.Credit("Stars", "歌手甲")
        assertNull(RegionalNames.reversePair(cn, null))
        assertNull(RegionalNames.reversePair(null, cn))
        val pair = RegionalNames.reversePair(cn, DualCatalog.Credit("Stars", "Artist A"))
        assertEquals("", RegionalNames.additions(cn.title, RegionalNames.companion(1, pair, true), null))
        assertEquals("Artist A", RegionalNames.additions(cn.artist, RegionalNames.companion(1, pair, false), null))
    }

    @Test fun separateOfficialCreditFromTranslation() {
        val pair = RegionalNames.accountPair(DualCatalog.Credit("星空", "歌手甲"), DualCatalog.Credit("Stars", "Artist A"))
        assertEquals("星空", RegionalNames.companion(0, pair, true))
        assertEquals("歌手甲", RegionalNames.companion(0, pair, false))
        assertEquals("Stars", RegionalNames.companion(1, pair, true))
        assertEquals("星空 · 群星", RegionalNames.additions("Stars", pair?.title, "群星"))
        assertEquals("星空", RegionalNames.additions("Stars", pair?.title, "星空"))
    }
    @Test fun noInventedAlternate() {
        val source = DualCatalog.Credit("Stars","Artist A")
        assertNull(RegionalNames.accountPair(source, null))
        assertNull(RegionalNames.accountPair(source, source))
        assertNull(RegionalNames.accountPair(source.copy(artist=""), source))
        assertNotNull(RegionalNames.accountPair(source.copy(artist="歌手甲"), source))
    }
}
