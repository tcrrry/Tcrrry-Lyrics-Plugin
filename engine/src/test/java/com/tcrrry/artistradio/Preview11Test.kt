package com.tcrrry.artistradio

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Preview11Test {

    // --- P0-1: Bidirectional preference ranking & 0x exclusion in similar extensions ---

    @Test
    fun similarPreferenceAdjustmentIsStrictlyMonotonicAndExcludesZero() {
        val t = Track("10001", "Song", "90001", "Artist")
        assertEquals(Double.NEGATIVE_INFINITY, similarPreferenceAdjustment(t, mapOf("a:90001" to 0)), 0.0)
        assertEquals(Double.NEGATIVE_INFINITY, similarPreferenceAdjustment(t, mapOf("s:10001" to 0)), 0.0)

        val factors = listOf(10, 25, 50, 75, 100, 150, 300, 500)
        val scores = factors.map { pct -> similarPreferenceAdjustment(t, mapOf("a:90001" to pct)) }
        for (i in 0 until scores.lastIndex) {
            assertTrue(
                "Expected ${factors[i]}% (${scores[i]}) < ${factors[i + 1]}% (${scores[i + 1]})",
                scores[i] < scores[i + 1],
            )
        }
        assertTrue("0.1x must be negative", scores[0] < 0.0)
        assertEquals("1.0x must be neutral", 0.0, scores[4], 1e-9)
        assertTrue("5.0x must be positive", scores.last() > 0.0)
    }

    @Test
    fun rankAndSpaceSimilarBatchOrdersReductionsBelowNeutralAndExcludesZeroAcrossAllPaths() {
        val factors = listOf(0, 10, 25, 50, 75, 100, 150, 300, 500)
        val rules = mutableMapOf<String, Int>()
        val candidates = factors.mapIndexed { idx, pct ->
            val tid = (20000 + idx).toString()
            val aid = (80000 + idx).toString()
            rules["a:$aid"] = pct
            ScoredSimilarCandidate(
                track = Track(tid, "Track $pct", aid, "Artist $pct"),
                sourceKind = "similar_song_radio",
                sourceLabel = "test",
                originalSeed = "seed",
                generation = 1,
                originalRank = 1,
                recycled = idx % 2 == 0,
            )
        }
        // Test with equal non-recycled flags first for exact monotonicity
        val fresh = candidates.map { it.copy(recycled = false) }
        val ranked = rankAndSpaceSimilarBatch(
            candidates = fresh,
            rules = rules,
            feedback = LocalFeedbackSnapshot(),
            recentArtistKeys = emptyList(),
            count = fresh.size,
            nowMs = 1_000_000L,
        )
        assertEquals("0% must be completely excluded", 8, ranked.size)
        assertEquals(
            listOf("Artist 500", "Artist 300", "Artist 150", "Artist 100", "Artist 75", "Artist 50", "Artist 25", "Artist 10"),
            ranked.map { it.track.name },
        )

        // Also verify recycled candidates respect 0% exclusion and negative preference
        val recycled = candidates.map { it.copy(recycled = true) }
        val rankedRecycled = rankAndSpaceSimilarBatch(
            candidates = recycled,
            rules = rules,
            feedback = LocalFeedbackSnapshot(),
            recentArtistKeys = emptyList(),
            count = recycled.size,
            nowMs = 1_000_000L,
        )
        assertEquals(8, rankedRecycled.size)
        assertTrue(rankedRecycled.none { it.track.name == "Artist 0" })
        assertEquals("Artist 500", rankedRecycled.first().track.name)
        assertEquals("Artist 10", rankedRecycled.last().track.name)

        // Song + artist preference stacking
        val stackedTrack = Track("30001", "Stacked", "90100", "Solo")
        val artistOnly = similarPreferenceAdjustment(stackedTrack, mapOf("a:90100" to 50))
        val bothReduced = similarPreferenceAdjustment(stackedTrack, mapOf("a:90100" to 50, "s:30001" to 50))
        assertTrue(bothReduced < artistOnly)
    }

    // --- P0-2: Timed rest vs long-term multiplier vs permanent block orthogonal slots ---

    @Test
    fun timedRestAndLongTermMultiplierDoNotOverwriteEachOther() {
        val dayMs = 86_400_000L
        val t0 = 1_700_000_000_000L
        val qs = QuickSettings(null, now = t0)

        // Step 1: Give MIREI 3x long-term
        qs.set(Preference("a:100", "MIREI", 300, 0L, ""), now = t0)
        assertEquals(300, qs.snapshot("", now = t0)["a:100"])

        // Step 2: Rest MIREI for 7 days
        qs.set(Preference("a:100", "MIREI", 0, t0 + 7 * dayMs, ""), now = t0 + 1000L)
        assertEquals(0, qs.snapshot("", now = t0 + 1 * dayMs)["a:100"])
        assertEquals(2, qs.activeRules(t0 + 1 * dayMs).size)

        // Step 3: On day 3, change long-term preference to 0.5x — rest MUST stay active until day 7!
        qs.set(Preference("a:100", "MIREI", 50, 0L, ""), now = t0 + 3 * dayMs)
        assertEquals(0, qs.snapshot("", now = t0 + 3 * dayMs)["a:100"])
        assertEquals(0, qs.snapshot("", now = t0 + 6 * dayMs)["a:100"])
        assertTrue(qs.hasActiveRestriction("a:100", "", now = t0 + 3 * dayMs))

        // Step 4: After day 7 expires, automatically restores to 0.5x (50%)!
        assertEquals(50, qs.snapshot("", now = t0 + 7 * dayMs + 1L)["a:100"])

        // Step 5: Manually removing ONLY the timed rest on day 4 immediately restores 0.5x
        val restOnly = qs.activeRules(t0 + 4 * dayMs).single { it.until > 0L }
        qs.rules = qs.rules - restOnly
        assertEquals(50, qs.snapshot("", now = t0 + 4 * dayMs)["a:100"])

        // Step 6: Changing rest duration (7d -> 30d) updates timed slot while keeping long-term 0.5x
        qs.set(Preference("a:100", "MIREI", 0, t0 + 30 * dayMs, ""), now = t0 + 4 * dayMs)
        assertEquals(0, qs.snapshot("", now = t0 + 10 * dayMs)["a:100"])
        assertEquals(50, qs.snapshot("", now = t0 + 31 * dayMs)["a:100"])

        // Step 7: JSON persistence & reload preserves both orthogonal rules
        val reloaded = QuickSettings(JSONObject(qs.json(now = t0 + 5 * dayMs).toString()), now = t0 + 5 * dayMs)
        assertEquals(0, reloaded.snapshot("", now = t0 + 5 * dayMs)["a:100"])
        assertEquals(50, reloaded.snapshot("", now = t0 + 31 * dayMs)["a:100"])
    }

    @Test
    fun permanentBlockCannotBeLiftedByOrdinaryMultiplierAndGlobalBlockWinsWithAliases() {
        val t0 = 1_700_000_000_000L
        val qs = QuickSettings(null, now = t0)
        // Permanent block on global scope
        qs.set(Preference("a:200", "Blocked", 0, 0L, ""), now = t0)
        assertEquals(0, qs.snapshot("", now = t0)["a:200"])

        // Setting ordinary 0.5x or 3x must NOT remove permanent block
        qs.set(Preference("a:200", "Blocked", 50, 0L, ""), now = t0 + 1000L)
        assertEquals(0, qs.snapshot("", now = t0 + 1000L)["a:200"])
        qs.set(Preference("a:200", "Blocked", 300, 0L, "station1"), now = t0 + 2000L)
        assertEquals(0, qs.snapshot("station1", now = t0 + 2000L)["a:200"])

        // Alias mapping preserves hard 0 across local/catalog IDs
        val aliased = qs.snapshotWithAliases("station1", mapOf("n:blocked" to "200"), now = t0 + 2000L)
        assertEquals(0, aliased["a:n:blocked"])
        assertEquals(0, aliased["a:200"])

        // Explicit removal of permanent block restores the stored long-term multiplier cleanly
        val perm = qs.rules.single { it.target == "a:200" && it.percent == 0 && it.until == 0L }
        qs.rules = qs.rules - perm
        assertEquals(50, qs.snapshot("", now = t0 + 3000L)["a:200"])
        assertEquals(300, qs.snapshot("station1", now = t0 + 3000L)["a:200"])
    }

    // --- P1-1: Concurrent album request coalescing, backoff, region isolation & clear ---

    @Test
    fun inFlightAlbumCacheCoalescesConcurrentFetchesBackoffsAndIsolatesRegions() {
        var fakeNow = 10_000L
        val cache = InFlightAlbumCache(
            maxEntries = 24,
            emptyTtlMs = 300_000L,
            failureBackoffMs = 20_000L,
            clock = { fakeNow },
        )
        val fetchCount = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val trackCn = Track("111", "CN Track", "900", "A", album = "Alb", albumId = "500")
            val futures = (1..3).map {
                pool.submit<Pair<List<Track>, Long>> {
                    cache.getAlbum("cn", "500") {
                        fetchCount.incrementAndGet()
                        entered.countDown()
                        release.await(3, TimeUnit.SECONDS)
                        AlbumFetchOutcome.Success(listOf(trackCn), 180_000L)
                    }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            Thread.sleep(50)
            release.countDown()
            val results = futures.map { it.get(3, TimeUnit.SECONDS) }
            assertEquals("3 concurrent callers must share 1 fetch", 1, fetchCount.get())
            assertTrue(results.all { it.first == listOf(trackCn) })

            // Same album ID in a different region ("jp") must NOT reuse "cn" entry
            val trackJp = Track("222", "JP Track", "900", "A", album = "Alb JP", albumId = "500")
            val jpRes = cache.getAlbum("jp", "500") {
                fetchCount.incrementAndGet()
                AlbumFetchOutcome.Success(listOf(trackJp), 180_000L)
            }
            assertEquals(2, fetchCount.get())
            assertEquals(listOf(trackJp), jpRes.first)

            // Failure backoff prevents hot-looping, then recovers cleanly after backoff expires
            val failCalls = AtomicInteger(0)
            val fail1 = cache.getAlbum("cn", "999") {
                failCalls.incrementAndGet()
                AlbumFetchOutcome.Failed
            }
            assertTrue(fail1.first.isEmpty())
            val fail2 = cache.getAlbum("cn", "999") {
                failCalls.incrementAndGet()
                AlbumFetchOutcome.Success(listOf(trackCn), 100L)
            }
            assertTrue(fail2.first.isEmpty())
            assertEquals("Must honor failure backoff", 1, failCalls.get())

            fakeNow += 25_000L
            val recovered = cache.getAlbum("cn", "999") {
                failCalls.incrementAndGet()
                AlbumFetchOutcome.Success(listOf(trackCn), 100L)
            }
            assertEquals(2, failCalls.get())
            assertEquals(listOf(trackCn), recovered.first)

            // Clear resets memory cache
            cache.clear()
            cache.getAlbum("cn", "500") {
                fetchCount.incrementAndGet()
                AlbumFetchOutcome.Success(listOf(trackCn), 180_000L)
            }
            assertEquals(3, fetchCount.get())
        } finally {
            pool.shutdownNow()
        }
    }

    // --- P1-2: Profile similar-artists renewal near expiry ---

    @Test
    fun profileSimilarRenewsWhenNearExpiryEvenIfListIsIdentical() {
        val store = AmExploreStore()
        val t0 = 1_700_000_000_000L
        val peers = listOf(Artist("50001", "Peer A"), Artist("50002", "Peer B"))
        store.recordProfileSimilar("10001", peers, nowMs = t0)

        // Same list 1 hour later (> 24h left) -> no redundant renewal
        assertFalse(store.shouldRenewProfileSimilar("10001", peers, nowMs = t0 + 3_600_000L))
        // Different list 1 hour later -> renew immediately
        assertTrue(store.shouldRenewProfileSimilar("10001", listOf(Artist("50003", "Peer C")), nowMs = t0 + 3_600_000L))
        // Same list with 12h left (< 24h renew window) -> renew cleanly
        val nearExpiry = t0 + AmExploreTtl.PROFILE_SIMILAR_MS - 12L * 3_600_000L
        assertTrue(store.shouldRenewProfileSimilar("10001", peers, nowMs = nearExpiry))
    }

    // --- P1-3: Long-session 120-track playback & refill stability simulation ---

    @Test
    fun longSession120TrackQueueRemainsAnchoredAndSwitchesInsertModeOnFinalTrack() {
        val tracks = (1..120).map { i -> Track((50_000 + i).toString(), "Song $i", "70001", "Artist") }
        // Simulate playback at track #115 with 5 upcoming tracks (past AM's 100-item getAllQueueItems cap)
        val nowItem = Player.Item(1150L, tracks[114].id)
        val upcoming = (115 until 120).map { i -> Player.Item((i + 1) * 10L, tracks[i].id) }
        val snap = buildQueueSnapshot(nowItem, upcoming)
        assertEquals(0, snap.index)
        assertEquals(6, snap.items.size)

        val owned = (114 until 120).associate { i -> (i + 1) * 10L to tracks[i] }.toMutableMap()
        val midPlan = chainPlan(snap, owned, minBuffer = 10)
        assertEquals(ChainPlan(ChainAction.REFILL, remaining = 5, insertHow = 10), midPlan)
        assertEquals(10, resolveLiveInsertionHow(midPlan.insertHow, canAddToQueueSection = true))
        assertEquals(3, resolveLiveInsertionHow(midPlan.insertHow, canAddToQueueSection = false))

        // Reach final track #120 (0 upcoming) -> switches to how=3 (PLAY_NEXT) cleanly
        val lastSnap = buildQueueSnapshot(Player.Item(1200L, tracks[119].id), emptyList())
        val lastPlan = chainPlan(lastSnap, owned, minBuffer = 10)
        assertEquals(ChainPlan(ChainAction.REFILL, remaining = 0, insertHow = 3), lastPlan)

        // Remapped queue ID on track #120 re-adopted without falsely ending the loop
        val remappedSnap = buildQueueSnapshot(Player.Item(9999L, tracks[119].id), emptyList())
        assertTrue(reAdoptLoopCurrent(remappedSnap.now, owned))
        assertEquals(ChainAction.REFILL, chainPlan(remappedSnap, owned, minBuffer = 10).action)
    }

    // --- 1.5.3: Liquid glass settings toggle persistence & AM++ pull-up/collapse policy ---

    @Test
    fun quickSettingsPersistsLiquidSettingsDefaultTrue() {
        val fresh = QuickSettings(null)
        assertTrue("liquidSettings should default to true", fresh.liquidSettings)

        fresh.liquidSettings = false
        val reloaded = QuickSettings(JSONObject(fresh.json().toString()))
        assertFalse("liquidSettings=false must persist across reload", reloaded.liquidSettings)

        reloaded.liquidSettings = true
        val restored = QuickSettings(JSONObject(reloaded.json().toString()))
        assertTrue("liquidSettings=true must persist across reload", restored.liquidSettings)
    }

    @Test
    fun radioSheetPullPolicyMatchesAmPullUpAndCollapsePhysics() {
        val density = 3f
        val sheetH = 2100f

        // Downward drag is 1:1 clamped to sheet height
        assertEquals(0f, RadioSheetPullPolicy.applyDragOffset(0f, sheetH, density), 1e-4f)
        assertEquals(420f, RadioSheetPullPolicy.applyDragOffset(420f, sheetH, density), 1e-4f)
        assertEquals(sheetH, RadioSheetPullPolicy.applyDragOffset(sheetH + 300f, sheetH, density), 1e-4f)

        // Upward over-pull applies smooth rubber-band resistance capped below 18dp
        val maxOverpullPx = RadioSheetPullPolicy.MAX_OVERPULL_DP * density
        val gentleOverpull = RadioSheetPullPolicy.applyDragOffset(-30f, sheetH, density)
        val heavyOverpull = RadioSheetPullPolicy.applyDragOffset(-600f, sheetH, density)
        assertTrue("Gentle over-pull must be negative and damped", gentleOverpull < 0f && gentleOverpull > -30f)
        assertTrue("Heavy over-pull must stay above -maxOverpullPx", heavyOverpull < gentleOverpull && heavyOverpull > -maxOverpullPx)

        // Dismiss thresholds: fast downward fling, moderate flick past 12%, or drag past min(28% H, 180dp)
        assertFalse("Zero offset never dismisses", RadioSheetPullPolicy.shouldDismiss(0f, 3000f, sheetH, density))
        assertTrue("Fast downward fling dismisses", RadioSheetPullPolicy.shouldDismiss(60f, 950f * density, sheetH, density))
        assertTrue(
            "Moderate flick past 12% height dismisses",
            RadioSheetPullPolicy.shouldDismiss(sheetH * 0.14f, 560f * density, sheetH, density),
        )
        assertFalse(
            "Strong upward flick cancels dismiss even past distance threshold",
            RadioSheetPullPolicy.shouldDismiss(200f * density, -800f * density, sheetH, density),
        )
        assertTrue(
            "Resting release past 180dp threshold dismisses",
            RadioSheetPullPolicy.shouldDismiss(190f * density, 0f, sheetH, density),
        )
        assertFalse(
            "Small drag with low speed snaps back",
            RadioSheetPullPolicy.shouldDismiss(80f * density, 100f * density, sheetH, density),
        )

        // Velocity-matched settle duration bounds & progress mapping
        val fastClose = RadioSheetPullPolicy.settleDurationMs(900f, 8000f, dismissing = true)
        val slowClose = RadioSheetPullPolicy.settleDurationMs(900f, 100f, dismissing = true)
        assertTrue("Fast close ($fastClose) should be clamped in [145, 290]", fastClose in 145L..290L)
        assertTrue("Slow close ($slowClose) should be slower than fast close", slowClose > fastClose && slowClose in 145L..290L)
        val snapBack = RadioSheetPullPolicy.settleDurationMs(220f, 120f, dismissing = false)
        assertTrue("Snap-back ($snapBack) should be clamped in [210, 300]", snapBack in 210L..300L)

        assertEquals(1f, RadioSheetPullPolicy.sheetProgress(0f, sheetH), 1e-4f)
        assertEquals(1f, RadioSheetPullPolicy.sheetProgress(-25f, sheetH), 1e-4f)
        assertEquals(0.5f, RadioSheetPullPolicy.sheetProgress(sheetH * 0.5f, sheetH), 1e-4f)
        assertEquals(0f, RadioSheetPullPolicy.sheetProgress(sheetH, sheetH), 1e-4f)
    }
}
