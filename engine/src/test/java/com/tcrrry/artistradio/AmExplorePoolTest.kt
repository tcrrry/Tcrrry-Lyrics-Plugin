package com.tcrrry.artistradio

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class AmExplorePoolTest {
    @Test
    fun groupAmExploreDefaultsFalseAndPersists() {
        assertFalse(Group().amExplore)
        assertFalse(Group(JSONObject()).amExplore)
        val g = Group().apply { explorePct = 20; amExplore = true }
        val restored = Group(JSONObject(g.json().toString()))
        assertTrue(restored.amExplore)
        assertEquals(20, restored.explorePct)
    }

    @Test
    fun seedRotationPreventsTopWeightMonopoly() {
        val g = Group()
        val ids = (1..20).map { "9000$it" }
        ids.forEach { g.select(it, true) }
        // First 3 artists boosted to 300%
        g.weights["90001"] = 300
        g.weights["90002"] = 300
        g.weights["90003"] = 300

        val lastSeeded = mutableMapOf<String, Long>()
        val seen = linkedSetOf<String>()
        val rng = Random(42)
        // Over 10 cycles of 3 seeds each, rotation must reach well beyond the top-3 boosted artists
        repeat(10) { round ->
            val picked = selectExploreSeedArtists(
                g = g,
                activeIds = ids,
                feedback = LocalFeedbackSnapshot(),
                artistTracks = emptyMap(),
                lastSeededAt = lastSeeded,
                maxSeeds = 3,
                rng = rng,
            )
            assertEquals(3, picked.size)
            assertEquals(3, picked.distinct().size)
            picked.forEach {
                seen += it
                lastSeeded[it] = (round + 1) * 1000L
            }
        }
        assertTrue("Expected rotation across many artists, got only ${seen.size}", seen.size >= 12)
    }

    @Test
    fun representativeTrackRespectsPreferencePriorityAndVersionHygiene() {
        val g = Group() // default versions=71 excludes Live(bit3=8), Remix(bit4=16), Inst(bit5=32)
        val lovedLive = Track("100001", "Hit (Live at Dome)", "200001", "MIREI", likeState = 1)
        val lovedStudio = Track("100002", "Ballad", "200001", "MIREI", likeState = 1)
        val highPlayStudio = Track("100003", "Popular", "200001", "MIREI", plays = 20)
        val dislikedStudio = Track("100004", "Bad", "200001", "MIREI", likeState = -1, plays = 50)
        val remixTrack = Track("100005", "Song (Club Remix)", "200001", "MIREI", likeState = 1)

        val fb = LocalFeedbackSnapshot.build(
            library = listOf(lovedLive, lovedStudio, highPlayStudio, dislikedStudio, remixTrack),
            heardLastTimes = emptyMap(),
            heardCountsById = mapOf(highPlayStudio.id to 20L),
            heardCountsByKey = emptyMap(),
        )
        // Picks clean studio loved song over Live/Remix/Disliked
        val pick1 = selectRepresentativeTrack(listOf(lovedLive, dislikedStudio, remixTrack, highPlayStudio, lovedStudio), g, fb)
        assertEquals(lovedStudio.id, pick1?.id)

        // When lovedStudio was already used as a seed, rotates to next highest priority clean track (highPlayStudio)
        val pick2 = selectRepresentativeTrack(
            listOf(lovedLive, dislikedStudio, remixTrack, highPlayStudio, lovedStudio),
            g,
            fb,
            usedSeedTrackIds = setOf(lovedStudio.id),
        )
        assertEquals(highPlayStudio.id, pick2?.id)
    }

    @Test
    fun overlayStrictlyExcludesStationMembersExpiredBlockedDislikedAndAppliesCrossSeedDiminishing() {
        val now = 1_750_000_000_000L
        val g = Group().apply {
            explorePct = 20
            amExplore = true
            select("200001", true) // MIREI
            select("200002", true) // AYANE
        }

        // AYANE is ALREADY a selected station member -> must NEVER enter EXTRA exploration pool!
        val memberTrack = Track("300001", "Member Song", "200002", "AYANE")
        // Soala recommended by 3 independent seeds -> 1.7x diminishing bonus (not 3.0x linear!)
        val soalaTrack = Track("300002", "Starlight", "200003", "Soala")
        val soalaSameSeedDup = Track("300003", "Another Soala", "200003", "Soala")
        // Expired entry -> excluded
        val expiredTrack = Track("300004", "Old Rec", "200004", "ExpiredArtist")
        // Disliked track in library -> excluded even when cached entry has likeState=0
        val dislikedTrack = Track("300005", "Skip Song", "200005", "OtherArtist")
        // Live track -> excluded because g disables Live by default
        val liveTrack = Track("300006", "Show (Live Version)", "200006", "LiveArtist")
        // Blocked artist -> excluded live on read even if cached earlier
        val blockedTrack = Track("300007", "Nope", "200007", "BlockedArtist")

        val entries = listOf(
            AmExploreEntry(memberTrack, "am_explore_station", "MIREI 与类似艺人电台", "200001", "MIREI", 1, now - 1000L, now + 3600_000L),
            AmExploreEntry(soalaTrack, "am_explore_station", "MIREI 与类似艺人电台", "200001", "MIREI", 1, now - 1000L, now + 3600_000L),
            AmExploreEntry(soalaTrack.copy(id = "300099"), "am_explore_song_radio", "AYANE 单曲台", "200002", "AYANE", 2, now - 1000L, now + 3600_000L),
            AmExploreEntry(soalaSameSeedDup, "am_explore_station", "CHIHIRO 台", "200010", "CHIHIRO", 1, now - 1000L, now + 3600_000L),
            AmExploreEntry(expiredTrack, "am_explore_station", "Old", "200001", "MIREI", 1, now - 999_999L, now - 1L),
            AmExploreEntry(dislikedTrack, "am_explore_station", "MIREI 台", "200001", "MIREI", 1, now - 1000L, now + 3600_000L),
            AmExploreEntry(liveTrack, "am_explore_station", "MIREI 台", "200001", "MIREI", 1, now - 1000L, now + 3600_000L),
            AmExploreEntry(blockedTrack, "am_explore_station", "MIREI 台", "200001", "MIREI", 1, now - 1000L, now + 3600_000L),
        )

        val fb = LocalFeedbackSnapshot(dislikedIds = setOf(dislikedTrack.id))
        val overlay = buildAmExploreOverlay(
            g = g,
            entries = entries,
            memberArtistIds = setOf("200001", "200002"),
            memberArtistNames = setOf("mirei", "ayane"),
            blockedIds = setOf("200007"),
            blockedNames = setOf("blockedartist"),
            prefs = emptyMap(),
            feedback = fb,
            nowMs = now,
        )

        // Only Soala survives all strict checks!
        assertEquals(setOf(EXTRA + "200003"), overlay.pool.tracks.keys)
        assertEquals(listOf(soalaTrack.id, soalaSameSeedDup.id), overlay.pool.tracks.getValue(EXTRA + "200003").map { it.id })
        // 3 independent seeds -> 1.7 * 1.25 = 2.125
        assertEquals(1.7 * 1.25, overlay.pool.relevance.getValue(EXTRA + "200003"), 1e-6)
        assertEquals(2, overlay.metaByTrackId.getValue(soalaTrack.id).independentSeeds.size)

        // Turning off g.amExplore immediately returns empty overlay
        val offOverlay = buildAmExploreOverlay(
            g = Group(g.json()).apply { amExplore = false },
            entries = entries,
            memberArtistIds = setOf("200001", "200002"),
            memberArtistNames = setOf("mirei", "ayane"),
            blockedIds = emptySet(),
            blockedNames = emptySet(),
            prefs = emptyMap(),
            feedback = fb,
            nowMs = now,
        )
        assertTrue(offOverlay.pool.tracks.isEmpty())
    }

    @Test
    fun amExploreStorePersistsRoundTripAndPrunesExpiredEntries() {
        val now = 1_750_000_000_000L
        val store = AmExploreStore()
        val fresh = AmExploreEntry(
            Track("400001", "Fresh Song", "500001", "NewArtist"),
            "am_explore_station",
            "MIREI 与类似艺人电台",
            "200001",
            "MIREI",
            1,
            now,
            now + AmExploreTtl.STATION_MS,
        )
        val stale = fresh.copy(
            track = Track("400002", "Stale Song", "500002", "OldArtist"),
            expiresAtMs = now - 10_000L,
        )
        store.addEntries("st-1", listOf(fresh, stale), now)
        store.markArtistSeeded("200001", "11111", now)

        val json = store.toJsonString(now)
        val reloaded = AmExploreStore()
        reloaded.loadFromJsonString(json, now)
        assertEquals(1, reloaded.entriesFor("st-1", now).size)
        assertEquals("400001", reloaded.entriesFor("st-1", now).first().track.id)
        assertEquals(now, reloaded.lastSeededSnapshot()["200001"])

        // After TTL elapses, entries automatically expire
        assertTrue(reloaded.entriesFor("st-1", now + AmExploreTtl.STATION_MS + 1L).isEmpty())
    }

    @Test
    fun crossSeedMultiplierIsDiminishingAndCapped() {
        assertEquals(1.0, crossSeedMultiplier(1), 1e-6)
        assertEquals(1.4, crossSeedMultiplier(2), 1e-6)
        assertEquals(1.7, crossSeedMultiplier(3), 1e-6)
        assertEquals(2.0, crossSeedMultiplier(4), 1e-6)
        assertEquals(2.0, crossSeedMultiplier(10), 1e-6)
    }
}
