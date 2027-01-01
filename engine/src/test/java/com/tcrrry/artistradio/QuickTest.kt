package com.tcrrry.artistradio

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuickTest {
    private val first=Track("11001","First","10001","Name","EP",albumId="99001")
    private val second=first.copy(id="11002",title="Second")
    private val other=first.copy(id="11003",aid="10002",albumId="99002",title="Third")
    private fun pref(k:String,p:Int,until:Long=0,station:String="")=Preference(k,k,p,until,station)

    @Test fun persistenceAndExpiry() {
        val q=QuickSettings()
        q.pins.reverse()
        q.native=true
        q.count=20
        q.set(pref("a:10001",150))
        q.set(pref("a:10001",0,Long.MAX_VALUE))
        val copy=QuickSettings(JSONObject(q.json().toString()))
        assertTrue(copy.native)
        assertEquals(20,copy.count)
        assertEquals(q.pins,copy.pins)
        assertEquals(0,copy.snapshot("")["a:10001"])
        assertEquals(150,copy.snapshot("",Long.MAX_VALUE)["a:10001"])
    }
    @Test fun overridesAndSafety() {
        val q=QuickSettings()
        q.set(pref("s:11001",50))
        q.set(pref("s:11001",200,station="g"))
        assertEquals(50,q.snapshot("")["s:11001"])
        assertEquals(200,q.snapshot("g")["s:11001"])
        q.set(pref("s:11001",0))
        assertFalse(q.snapshot("g").permits(first))
        assertTrue(q.snapshot("g").permits(second))
    }
    @Test fun scopedAlbumAndHomonyms() {
        assertEquals(first,Track.read(first.json()))
        assertEquals(listOf(other),quickBatch(listOf(first,other,second),emptySet(),10,mapOf("b:99001" to 0)))
        assertEquals(listOf(other),quickBatch(listOf(first,other,second),emptySet(),10,mapOf("a:10001" to 0)))
    }
    @Test fun stableOrderAndNoDuplicates() {
        assertEquals(listOf(second,other),quickBatch(listOf(first,second,second.copy(id="11004"),other),
            setOf(first.id),10,emptyMap()))
        assertEquals(listOf(second),quickBatch(listOf(first,second,other),setOf(first.id),1,emptyMap()))
    }
    @Test fun neverFilterManualOrLive() {
        assertFalse(shouldSilence(true,false,false,"",false))
        assertFalse(shouldSilence(false,false,true,"ra.u-1",false))
        assertFalse(shouldSilence(true,true,true,"ra.u-1",false))
        assertFalse(shouldSilence(true,false,false,"ra.u-1",true))
        assertTrue(shouldSilence(true,false,false,"ra.q-1",false))
        assertTrue(shouldSilence(true,false,true,"",false))
    }
    @Test fun schedulerAppliesRestrictions() {
        val g=Group()
        val pools=mapOf(first.aid to listOf(first,second),other.aid to listOf(other))
        fun sample(rules:Map<String,Int>)=Scheduler(Random(2)).next(g,pools,emptySet(),emptyList(),120,
            familiarity=FamiliarityContext(preferences=rules))
        assertEquals(90,sample(mapOf("a:10001" to 300)).count { it.aid==first.aid })
        assertTrue(sample(mapOf("a:10001" to 0,"s:11003" to 0)).isEmpty())
        assertTrue(sample(mapOf("b:99002" to 0,"s:11001" to 0)).all { it==second })
    }
    @Test fun playlistsCountOnce() {
        val lists=listOf(listOf(first,other,other),listOf(second,other),listOf(other))
        assertEquals(2,relatedArtists(first.aid,lists,emptySet()).single().second)
        assertTrue(relatedArtists(first.aid,lists,setOf(other.aid)).isEmpty())
    }
    @Test fun topSongsOnlyFromExpectedArtist() {
        val html="""<script id="serialized-server-data">{"data":[{"data":{"sections":[{"id":"artists_10001_default.marker.TopSongs","items":[{"tracks":[{"id":"11002","title":"Second"},{"id":"11001","title":"First"}]}]}]}}]}</script>"""
        assertEquals(listOf("11002","11001"),topTracks(html,Artist(first.aid,"Name")).map { it.id })
        assertTrue(topTracks(html,Artist(other.aid,"Name")).isEmpty())
        assertTrue(topTracks("",Artist(first.aid,"Name")).isEmpty())

        // Also supports JSONArray wrapper around serialized-server-data
        val arrayHtml="""<script id="serialized-server-data">[{"data":{"sections":[{"id":"artists_10001_default.marker.TopSongs","items":[{"tracks":[{"id":"11002","title":"Second"}]}]}]}}]</script>"""
        assertEquals(listOf("11002"),topTracks(arrayHtml,Artist(first.aid,"Name")).map { it.id })
    }

    @Test fun hydrateTopTracksPreservesRankAndEnablesAlbumAndCollabFiltering() {
        val ranked = listOf(
            Track("11002", "Hit #1", "10001", "YOASOBI"),
            Track("11001", "Hit #2", "10001", "YOASOBI"),
            Track("11009", "Unfound #3", "10001", "YOASOBI"),
        )
        val lookedUp = listOf(
            Track("11001", "Hit #2", "10001", "YOASOBI & BlockedGuest", "Collab Album", "https://a/2.jpg", albumId = "88002"),
            Track("11002", "Hit #1", "10001", "YOASOBI", "Banned Album", "https://a/1.jpg", albumId = "88001"),
        )
        val hydrated = hydrateTopTracks(ranked, lookedUp)
        // Strict chart order preserved
        assertEquals(listOf("11002", "11001", "11009"), hydrated.map { it.id })
        assertEquals("88001", hydrated[0].albumId)
        assertEquals("YOASOBI & BlockedGuest", hydrated[1].name)
        assertEquals("Unfound #3", hydrated[2].title)

        // Album block now catches Hit #1 after hydration!
        val rules = mapOf("b:88001" to 0)
        assertEquals(listOf("11001", "11009"), quickBatch(hydrated, emptySet(), 10, rules).map { it.id })
    }

    @Test fun aliasMirroringAndGlobalRuleVisibility() {
        val q = QuickSettings()
        q.set(pref("a:1490256993", 200))
        val aliases = mapOf("n:yoasobi" to "1490256993")
        val snap = q.snapshotWithAliases("", aliases)
        assertEquals(200, snap["a:n:yoasobi"])
        assertEquals(200, snap["a:1490256993"])

        // Hard block on local alias overrides multiplier on numeric alias
        q.set(pref("a:n:yoasobi", 0, until = Long.MAX_VALUE))
        val blockedSnap = q.snapshotWithAliases("", aliases)
        assertEquals(0, blockedSnap["a:n:yoasobi"])
        assertEquals(0, blockedSnap["a:1490256993"])

        assertTrue(q.hasGlobalRule("a:1490256993"))
        assertFalse(q.hasGlobalRule("a:999999"))
    }

    @Test fun popularCacheRespectsTtlAndClearsWithCatalog() {
        val tempDir = java.nio.file.Files.createTempDirectory("artistradio-popular-test").toFile()
        try {
            val catalog = Catalog(tempDir).apply { country = "cn"; cacheTtlDays = 7 }
            val t0 = 1_700_000_000_000L
            val dayMs = 86_400_000L
            catalog.savePopular("10001", listOf(first, second), nowMs = t0)
            assertEquals(listOf("11001", "11002"), catalog.cachedPopular("10001", nowMs = t0 + 2 * dayMs).map { it.id })

            catalog.cacheTtlDays = 1
            assertTrue(catalog.cachedPopular("10001", nowMs = t0 + 2 * dayMs).isEmpty())

            catalog.cacheTtlDays = 0
            assertEquals(2, catalog.cachedPopular("10001", nowMs = t0 + 365 * dayMs).size)

            assertTrue(catalog.inspectCache().artistBytes > 0L)
            assertTrue(catalog.clearArtistCatalogCache() >= 1)
            assertTrue(catalog.cachedPopular("10001", nowMs = t0).isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun actionSheetSlotPolicyCoexistsWithForeignPluginInBothLoadOrders() {
        // Simulate AM 1635 `gh` adapter with nativeCount = offset + commandsSize
        // and another plugin (e.g. Tcrrry-Lyrics-Plugin PlaylistActionSheetMenu) adding L rows.
        for (offset in listOf(0, 1)) {
            for (commandsSize in listOf(4, 8)) {
                val nativeCount = offset + commandsSize
                for (foreignExtra in 0..3) {
                    // Simulate BOTH hook load orders: foreignFirst and artistRadioFirst
                    for (artistRadioFirst in listOf(false, true)) {
                        var readingOwnTotal = false
                        var inForeignProbe = false

                        fun getItemCount(): Int {
                            var count = nativeCount
                            fun applyForeign() {
                                if (!inForeignProbe) count += foreignExtra
                            }
                            fun applyOurs() {
                                if (ActionSheetSlotPolicy.shouldAddRowToCount(true, readingOwnTotal, inForeignProbe)) {
                                    count += 1
                                }
                            }
                            if (artistRadioFirst) {
                                applyOurs()
                                applyForeign()
                            } else {
                                applyForeign()
                                applyOurs()
                            }
                            return count
                        }

                        fun getItemAtIndex(idx: Int): String {
                            // 1) Foreign plugin calls readNativeItemCount() from inside getItemAtIndex
                            val foreignClaimed = run {
                                inForeignProbe = true
                                val seenNative = try {
                                    getItemCount()
                                } finally {
                                    inForeignProbe = false
                                }
                                if (idx in seenNative until (seenNative + foreignExtra)) "foreign:${idx - seenNative}" else null
                            }
                            if (foreignClaimed != null) return foreignClaimed

                            // 2) ArtistRadio checks its own total count and claims the final slot
                            if (idx >= commandsSize) {
                                readingOwnTotal = true
                                val total = try {
                                    getItemCount()
                                } finally {
                                    readingOwnTotal = false
                                }
                                if (ActionSheetSlotPolicy.isOurRowIndex(idx, commandsSize, total)) {
                                    return SongMenu.QUICK_ROW_ID
                                }
                            }
                            return "native:$idx"
                        }

                        val totalVisible = getItemCount()
                        assertEquals(nativeCount + foreignExtra + 1, totalVisible)
                        val rendered = (0 until totalVisible).map(::getItemAtIndex)
                        assertEquals((0 until nativeCount).map { "native:$it" }, rendered.subList(0, nativeCount))
                        assertEquals((0 until foreignExtra).map { "foreign:$it" }, rendered.subList(nativeCount, nativeCount + foreignExtra))
                        assertEquals(SongMenu.QUICK_ROW_ID, rendered.last())
                    }
                }
            }
        }
        // Ineligible targets (playlists / albums / videos) never add a row
        assertFalse(ActionSheetSlotPolicy.shouldAddRowToCount(isEligibleTarget = false, readingOwnTotal = false, insideForeignItemProbe = false))
        assertFalse(ActionSheetSlotPolicy.shouldAddRowToCount(isEligibleTarget = false, readingOwnTotal = true, insideForeignItemProbe = false))
    }

    @Test fun liquidPaletteCalibratesLyricsSpecTranslucentWashContrast() {
        fun contrastWithText(bgColor: Int, dark: Boolean, alpha: Float): Float {
            val textColor = if (dark) RadioColors.Dark.text else RadioColors.Light.text
            val fgLum = RadioFrostedPalette.relativeLuminance(
                (textColor shr 16) and 0xFF,
                (textColor shr 8) and 0xFF,
                textColor and 0xFF,
            )
            val (r, g, b) = RadioFrostedPalette.compositeRgb(
                (bgColor shr 16) and 0xFF,
                (bgColor shr 8) and 0xFF,
                bgColor and 0xFF,
                if (dark) 28 else 250,
                if (dark) 28 else 250,
                if (dark) 32 else 250,
                alpha,
            )
            val bgLum = RadioFrostedPalette.relativeLuminance(r, g, b)
            return (maxOf(bgLum, fgLum) + 0.05f) / (minOf(bgLum, fgLum) + 0.05f)
        }

        val darkSamples = IntArray(36) { 0xFF000000.toInt() }
        val brightSamples = IntArray(36) { 0xFFFFFFFF.toInt() }

        // Matching dark background stays airy & translucent (exact Lyrics spec: 0.32)
        assertEquals(0.32f, RadioLiquidPalette.computeWashAlpha(darkSamples, dark = true), 0.001f)
        // Bright background under dark mode boosts wash within 0.32..0.72 to meet WCAG 4.5:1
        val darkOnBright = RadioLiquidPalette.computeWashAlpha(brightSamples, dark = true)
        assertTrue("Expected translucent cap <= 0.72, got $darkOnBright", darkOnBright in 0.50f..0.72f)
        assertTrue("Expected WCAG >= 4.5 contrast", contrastWithText(0xFFFFFFFF.toInt(), true, darkOnBright) >= 4.5f)

        // Matching bright background in light mode stays airy (exact Lyrics spec: 0.52)
        assertEquals(0.52f, RadioLiquidPalette.computeWashAlpha(brightSamples, dark = false), 0.001f)
        // Dark background in light mode boosts wash within 0.52..0.72 to meet WCAG 4.5:1
        val lightOnDark = RadioLiquidPalette.computeWashAlpha(darkSamples, dark = false)
        assertTrue("Expected light wash in 0.52..0.72, got $lightOnDark", lightOnDark in 0.52f..0.72f)
        assertTrue("Expected WCAG >= 4.5 contrast", contrastWithText(0xFF000000.toInt(), false, lightOnDark) >= 4.5f)
    }

    @Test fun hostLiquidControlsAbiSignaturesAndModuleNamesMatchAmppSpec() {
        assertEquals(28, RadioHostLiquidControls.tabs176.size)
        assertEquals(28, RadioHostLiquidControls.tabs172.size)
        assertEquals(27, RadioHostLiquidControls.tabs171.size)
        assertEquals(24, RadioHostLiquidControls.tabs1024.size)
        assertEquals(23, RadioHostLiquidControls.tabs1017.size)
        assertEquals(17, RadioHostLiquidControls.tabsLegacy.size)
        assertEquals(9, RadioHostLiquidControls.tab172.size)
        assertEquals(8, RadioHostLiquidControls.tab1017.size)
        assertEquals(7, RadioHostLiquidControls.tabLegacy.size)

        // Ensure all 6 tabs ABIs & 3 tab ABIs are registered in priority order
        assertEquals(6, RadioHostLiquidControls.tabsSignatures.size)
        assertEquals("LiquidBottomTabs-gSoOK5k", RadioHostLiquidControls.tabsSignatures.first().first)
        assertEquals(3, RadioHostLiquidControls.tabSignatures.size)
        assertEquals(listOf("dev.amenhancer.module", "dev.amenhancer.module.debug"), RadioGlassResources.moduleNames("com.apple.android.music"))
        assertEquals(listOf("dev.amenhancer.module.coexist"), RadioGlassResources.moduleNames("com.tcrrry.ampplyrics.coexist"))
    }
}
