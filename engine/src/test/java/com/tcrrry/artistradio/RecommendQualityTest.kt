package com.tcrrry.artistradio

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecommendQualityTest {
    private val seed = Track("100001", "光", "200001", "MIREI", album = "Single")

    @Test
    fun versionFilterRejectsNonStandardUnlessSeedMatches() {
        val studio = Track("100002", "Starlight", "200002", "Soala", album = "Album")
        val live = Track("100003", "Starlight (Live at Budokan)", "200002", "Soala", album = "Live Tour")
        val remix = Track("100004", "Starlight (Club Remix)", "200002", "Soala", album = "Remixes")
        val inst = Track("100005", "Starlight (Instrumental)", "200002", "Soala", album = "Single")
        val offVocal = Track("100006", "Starlight (Off Vocal)", "200002", "Soala", album = "Single")

        assertTrue(acceptSimilarVersion(studio, seed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(live, seed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(remix, seed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(inst, seed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(offVocal, seed, cleanVersions = true))

        // Disabled filter allows all versions
        assertTrue(acceptSimilarVersion(live, seed, cleanVersions = false))
        assertTrue(acceptSimilarVersion(remix, seed, cleanVersions = false))
        assertTrue(acceptSimilarVersion(inst, seed, cleanVersions = false))

        // Seed itself being Live permits Live candidates while still rejecting Remix/Instrumental
        val liveSeed = seed.copy(title = "光 (Live Version)")
        assertTrue(acceptSimilarVersion(live, liveSeed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(remix, liveSeed, cleanVersions = true))
        assertFalse(acceptSimilarVersion(inst, liveSeed, cleanVersions = true))
    }

    @Test
    fun threeLayerDedupMatchesIdCanonicalAndWorkFamilyWithoutConflatingCovers() {
        val original = Track("110001", "Lemon", "300001", "Kenshi Yonezu", album = "Lemon - Single")
        val remaster = Track("110002", "Lemon (2024 Remastered)", "300001", "Kenshi Yonezu", album = "Greatest Hits")
        val acoustic = Track("110003", "Lemon (Acoustic Version)", "300001", "Kenshi Yonezu", album = "Sessions")
        val live = Track("110004", "Lemon - Live", "300001", "Kenshi Yonezu", album = "Tour")
        val differentArtistCover = Track("110005", "Lemon", "300099", "Another Singer", album = "Covers")
        val differentSong = Track("110006", "Flamingo", "300001", "Kenshi Yonezu", album = "Single")

        val dedup = SimilarDedupIndex()
        dedup.add(original)

        assertTrue(dedup.contains(original))
        assertTrue(dedup.contains(remaster))
        assertTrue(dedup.contains(acoustic))
        assertTrue(dedup.contains(live))
        // Different artist covering same title must NOT be conflated
        assertFalse(dedup.contains(differentArtistCover))
        assertFalse(dedup.contains(differentSong))
    }

    @Test
    fun localFeedbackSnapshotMergesLibraryDislikesAndCooldownTiers() {
        val now = 1_750_000_000_000L
        val dislikedLib = Track("120001", "Skip Me", "310001", "ArtistA", likeState = -1)
        val lovedOld = Track("120002", "Old Gem", "310002", "ArtistB", plays = 5, lastPlayed = now - 120L * 86_400_000L, likeState = 1)
        val recent2h = Track("120003", "Just Heard", "310003", "ArtistC", lastPlayed = now - 2L * 3_600_000L)
        val recent24h = Track("120004", "Yesterday", "310004", "ArtistD", lastPlayed = now - 24L * 3_600_000L)
        val recent4d = Track("120005", "Four Days", "310005", "ArtistE", lastPlayed = now - 4L * 86_400_000L)
        val recent14d = Track("120006", "Two Weeks", "310006", "ArtistF", lastPlayed = now - 14L * 86_400_000L)
        val fresh = Track("120007", "Brand New", "310007", "ArtistG")

        val fb = LocalFeedbackSnapshot.build(
            library = listOf(dislikedLib, lovedOld),
            heardLastTimes = mapOf(
                recent2h.id to recent2h.lastPlayed,
                recent24h.canonicalKey to recent24h.lastPlayed,
                recent4d.id to recent4d.lastPlayed,
                recent14d.id to recent14d.lastPlayed,
            ),
            heardCountsById = mapOf(lovedOld.id to 5L),
            heardCountsByKey = emptyMap(),
        )

        // Raw AM track arrives with likeState == 0 and a remapped store ID, yet matches disliked library song
        val rawRemappedDisliked = Track("999999", "Skip Me (Remastered)", "310001", "ArtistA", likeState = 0)
        assertTrue(fb.isDisliked(rawRemappedDisliked))
        assertFalse(fb.isDisliked(fresh))

        assertEquals(-3.5, fb.cooldownAdjustment(recent2h.copy(lastPlayed = 0L), now), 1e-6)
        assertEquals(-2.0, fb.cooldownAdjustment(recent24h.copy(id = "888888", lastPlayed = 0L), now), 1e-6)
        assertEquals(-1.0, fb.cooldownAdjustment(recent4d.copy(lastPlayed = 0L), now), 1e-6)
        assertEquals(-0.3, fb.cooldownAdjustment(recent14d.copy(lastPlayed = 0L), now), 1e-6)
        assertEquals(0.35, fb.cooldownAdjustment(lovedOld.copy(lastPlayed = 0L, plays = 0L, likeState = 0), now), 1e-6)
        assertEquals(0.0, fb.cooldownAdjustment(fresh, now), 1e-6)
        assertEquals(120, fb.lastPlayedDaysAgo(lovedOld.copy(lastPlayed = 0L), now))
        assertNull(fb.lastPlayedDaysAgo(fresh, now))
    }

    @Test
    fun conservativeArtistExclusionFollowsFiveStepOrder() {
        val seedIds = setOf("200001", "n:mirei")
        val seedNames = setOf("mirei", "當山みれい")
        val bannedIds = setOf("400001")
        val bannedNames = setOf("banned artist")

        // 1. Exact ID match -> rejected
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130001", "Other", "200001", "Different Alias"),
                seed, seedIds, seedNames, true, bannedIds, bannedNames,
            ).allowed,
        )
        // 2. Alias name match even without ID -> rejected
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130002", "Other", "", "當山みれい"),
                seed, seedIds, seedNames, true, bannedIds, bannedNames,
            ).allowed,
        )
        // 3. Co-credit & feat guest -> rejected
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130003", "Collab (feat. MIREI)", "200099", "Someone Else"),
                seed, seedIds, seedNames, true, bannedIds, bannedNames,
            ).allowed,
        )
        // 4. Global blacklist enforced even when excludeSeedArtist = false
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130004", "Track", "400001", "Whatever"),
                seed, seedIds, seedNames, false, bannedIds, bannedNames,
            ).allowed,
        )
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130005", "Track (feat. Banned Artist)", "400099", "Other"),
                seed, seedIds, seedNames, false, bannedIds, bannedNames,
            ).allowed,
        )
        // 5. Missing ID with blank name -> rejected when excluding seed artist
        assertFalse(
            checkConservativeArtistExclusion(
                Track("130006", "No Artist", "", ""),
                seed, seedIds, seedNames, true, bannedIds, bannedNames,
            ).allowed,
        )
        // Missing ID with distinct non-matching name -> conservatively flagged uncertain (demoted in ranking)
        val uncertain = checkConservativeArtistExclusion(
            Track("130007", "Track", "", "AYANE"),
            seed, seedIds, seedNames, true, bannedIds, bannedNames,
        )
        assertTrue(uncertain.allowed)
        assertTrue(uncertain.uncertainArtistId)

        // Confirmed other artist ID -> allowed & not uncertain
        val confirmed = checkConservativeArtistExclusion(
            Track("130008", "Track", "200002", "AYANE"),
            seed, seedIds, seedNames, true, bannedIds, bannedNames,
        )
        assertTrue(confirmed.allowed)
        assertFalse(confirmed.uncertainArtistId)
    }

    @Test
    fun rankAndSpaceSimilarBatchBalancesOrderCooldownBoostAndSoftSpacing() {
        val now = 1_750_000_000_000L
        val a1 = Track("140001", "A1", "500001", "ArtistA")
        val a2 = Track("140002", "A2", "500001", "ArtistA")
        val b1 = Track("140003", "B1", "500002", "ArtistB")
        val recentC = Track("140004", "C1", "500003", "ArtistC")
        val uncertainD = Track("140005", "D1", "", "ArtistD")

        val fb = LocalFeedbackSnapshot(lastPlayedMsById = mapOf(recentC.id to now - 3_600_000L))
        val cands = listOf(
            ScoredSimilarCandidate(a1, "similar_song_radio", "src", "seed", 1, 1),
            ScoredSimilarCandidate(a2, "similar_song_radio", "src", "seed", 1, 2),
            ScoredSimilarCandidate(b1, "similar_song_radio", "src", "seed", 1, 3),
            ScoredSimilarCandidate(recentC, "similar_song_radio", "src", "seed", 1, 1),
            ScoredSimilarCandidate(uncertainD, "similar_song_radio", "src", "seed", 1, 1, uncertainArtistId = true),
        )
        val out = rankAndSpaceSimilarBatch(
            candidates = cands,
            rules = mapOf("a:${b1.aid}" to 300), // 3x positive boost on ArtistB
            feedback = fb,
            recentArtistKeys = emptyList(),
            count = 5,
            nowMs = now,
        )
        assertEquals(5, out.size) // soft spacing never drops candidates
        // ArtistB boosted to #1, ArtistA #2 (spacing separates a1 and a2!), uncertainD demoted, recentC last
        assertEquals(b1.id, out[0].track.id)
        assertEquals(a1.id, out[1].track.id)
        assertEquals(recentC.id, out.last().track.id)
        // Confirmed a1/a2/b1 all outrank uncertainD and recentC
        val idxA1 = out.indexOfFirst { it.track.id == a1.id }
        val idxUncertain = out.indexOfFirst { it.track.id == uncertainD.id }
        assertTrue(idxA1 < idxUncertain)
    }

    @Test
    fun gen1PivotStrictlyPreventsGen3Drift() {
        val gen1A = ScoredSimilarCandidate(Track("150001", "G1A", "600001", "ArtistA"), "similar_song_radio", "s", "seed", generation = 1, originalRank = 1)
        val gen1B = ScoredSimilarCandidate(Track("150002", "G1B", "600002", "ArtistB"), "similar_song_radio", "s", "seed", generation = 1, originalRank = 2)
        val gen2C = ScoredSimilarCandidate(Track("150003", "G2C", "600003", "ArtistC"), "similar_song_pivot", "s", "seed", generation = 2, originalRank = 1)

        val pool = listOf(gen1A, gen1B, gen2C)
        assertEquals(gen1A, selectGen1Pivot(pool, seed, emptySet(), emptySet()))
        assertEquals(gen1B, selectGen1Pivot(pool, seed, setOf(gen1A.track.id), setOf(norm(gen1A.track.name))))
        // Once all Gen-1 pivots are exhausted, Gen-2 must NEVER be picked as a pivot (no Gen-3 drift!)
        assertNull(selectGen1Pivot(pool, seed, setOf(gen1A.track.id, gen1B.track.id), emptySet()))
    }

    @Test
    fun provenanceStoreRecordsMergesCrossSeedsAndTracksOutcomes() {
        val store = ProvenanceStore(maxEntries = 10)
        val t = Track("160001", "Moon", "700001", "AYANE")
        store.record(
            TrackProvenance(
                trackId = t.id,
                canonicalKey = t.canonicalKey,
                sourceKind = "similar_artist_station",
                sourceLabel = "MIREI 与类似艺人电台",
                originalSeed = "MIREI",
                generation = 1,
                originalRank = 2,
                independentSeeds = setOf("seed1"),
                lastPlayedDaysAgo = 95,
            ),
        )
        store.record(
            TrackProvenance(
                trackId = t.id,
                canonicalKey = t.canonicalKey,
                sourceKind = "similar_artist_station",
                sourceLabel = "MIREI 与类似艺人电台",
                originalSeed = "MIREI",
                generation = 1,
                originalRank = 2,
                independentSeeds = setOf("seed2"),
                lastPlayedDaysAgo = 95,
            ),
        )
        store.updateOutcome(t.id, t.canonicalKey, "started")
        store.updateOutcome(t.id, t.canonicalKey, "effective_listen")
        // Effective listen must not be downgraded to quick_skip
        store.updateOutcome(t.id, t.canonicalKey, "quick_skip")

        val p = store.lookup(t.id, t.canonicalKey)!!
        assertEquals(setOf("seed1", "seed2"), p.independentSeeds)
        assertEquals("effective_listen", p.outcome)
        assertTrue(p.detailLines().any { it.contains("MIREI 与类似艺人电台") })
        assertTrue(p.detailLines().any { it.contains("2 个独立种子") })
        assertTrue(p.detailLines().any { it.contains("95 天前") })
        assertTrue(store.outcomeSummary().contains("有效听完 1"))
    }

    @Test
    fun similarCleanVersionsPersistsInQuickSettings() {
        assertTrue(QuickSettings(JSONObject()).similarCleanVersions)
        val q = QuickSettings().apply { similarCleanVersions = false }
        val restored = QuickSettings(JSONObject(q.json().toString()))
        assertFalse(restored.similarCleanVersions)
    }
}
