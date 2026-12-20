package com.tcrrry.lyrics.sources

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class LrcLibClientTest {
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }

    @Test
    fun parsesSyncedAndPlainRecordsWhileSkippingInstrumentals() {
        val repo = DirectLyricsRepository()
        val instrumental = JSONObject()
            .put("id", 10L)
            .put("trackName", "Dreamy")
            .put("artistName", "Artist")
            .put("instrumental", true)
            .put("syncedLyrics", "[00:05.00]should ignore")
        assertNull(repo.parseLrcLibRecord(instrumental, "Dreamy", "Artist"))

        val synced = JSONObject()
            .put("id", 42L)
            .put("trackName", "Midnight City")
            .put("artistName", "M83")
            .put("albumName", "Hurry Up, We're Dreaming")
            .put("duration", 243.0)
            .put("syncedLyrics", "[00:12.00]Waiting in a car\n[00:16.50]Waiting for a ride")
            .put("plainLyrics", "Waiting in a car\nWaiting for a ride")

        val plainOnly = JSONObject()
            .put("id", 43L)
            .put("trackName", "Midnight City")
            .put("artistName", "M83")
            .put("duration", 243.0)
            .put("syncedLyrics", JSONObject.NULL)
            .put("plainLyrics", "Waiting in a car\nWaiting for a ride")

        val parsed = repo.parseLrcLibArray(
            JSONArray().put(plainOnly).put(synced).put(instrumental),
            track = "Midnight City",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            expectedDurationMs = 243_000L,
        )
        assertEquals(2, parsed.size)
        val first = parsed.first { it.recordId == "lrclib-42" }
        assertEquals("LRCLIB", first.source)
        assertTrue(first.lyrics.startsWith("[00:12.00]"))
        assertTrue(first.score >= 95)

        val second = parsed.first { it.recordId == "lrclib-43" }
        assertNotNull(second)
        assertEquals("Waiting in a car\nWaiting for a ride", second.lyrics)
    }

    @Test
    fun matchesSwappedRomanizedArtistOrderAndRejectsFalseFallbackCollisions() {
        val repo = DirectLyricsRepository()
        assertTrue(repo.artistTokensMatch("Haruki Hamano", "Hamano Haruki"))
        assertTrue(repo.artistTokensMatch("Haruki Hamano", "Hamano Haruki / feat. X"))
        assertEquals(false, repo.artistTokensMatch("Haruki Hamano", "Cuco"))

        val swappedScore = repo.matchScoreForTest("Giji Koi", "Haruki Hamano", "Giji Koi", "Hamano Haruki")
        assertTrue("Expected high score for swapped romanized artist order, got $swappedScore", swappedScore >= 95)

        // Two Latin artists with identical track title ("Forevermore" by Haruki Hamano vs Cuco) must NOT match.
        val latinArtistCollision = repo.rankedSearchFallbackScoreForTest(
            searchTrack = "Forevermore",
            artist = "Haruki Hamano",
            candidateTrack = "Forevermore",
            candidateArtist = "Cuco",
            expectedDurationMs = 200_000L,
            candidateDurationMs = 201_000L,
            resultIndex = 0,
        )
        assertEquals(0, latinArtistCollision)

        // Remix / version mismatch or >4s duration delta ("Woman" 171s vs "真夏の女神 [Remix]" 176s) must NOT match even with same artist.
        val remixMismatch = repo.rankedSearchFallbackScoreForTest(
            searchTrack = "Woman",
            artist = "浜野はるき",
            candidateTrack = "真夏の女神 [Remix]",
            candidateArtist = "浜野はるき",
            expectedDurationMs = 171_000L,
            candidateDurationMs = 176_000L,
            resultIndex = 0,
        )
        assertEquals(0, remixMismatch)

        // Genuine cross-script artist with exact title ("Giji Koi" / Haruki Hamano vs "Giji Koi" / 浜野はるき).
        val crossScriptArtist = repo.rankedSearchFallbackScoreForTest(
            searchTrack = "Giji Koi",
            artist = "Haruki Hamano",
            candidateTrack = "Giji Koi",
            candidateArtist = "浜野はるき",
            expectedDurationMs = 215_000L,
            candidateDurationMs = 215_300L,
            resultIndex = 0,
        )
        assertTrue("Expected cross-script artist match to pass, got $crossScriptArtist", crossScriptArtist >= 78)

        // Genuine cross-script title with matching artist and close duration ("You Were Worst" vs "最低な君" by 浜野はるき).
        val crossScriptTitle = repo.rankedSearchFallbackScoreForTest(
            searchTrack = "You Were Worst",
            artist = "浜野はるき",
            candidateTrack = "最低な君",
            candidateArtist = "浜野はるき",
            expectedDurationMs = 197_000L,
            candidateDurationMs = 197_200L,
            resultIndex = 0,
        )
        assertTrue("Expected cross-script localized title match to pass, got $crossScriptTitle", crossScriptTitle >= 78)

        assertTrue(DirectLyricsRepository.hasTimedLyricsText("[00:12.34]hello"))
        assertEquals(false, DirectLyricsRepository.hasTimedLyricsText("plain line 1\nplain line 2"))

        val wrongSongTimed = DirectLyricsRepository.Result(
            lyrics = "[00:10.495]どこかの雑誌で見たの",
            source = "网易云音乐",
            recordId = "1",
            title = "ギジコイ",
            artist = "浜野はるき",
            score = 30,
        )
        val highScoreUntimed = DirectLyricsRepository.Result(
            lyrics = "絶対! よそ見しないでよね!",
            source = "网易云音乐",
            recordId = "2",
            title = "絶対約束",
            artist = "浜野はるき",
            score = 100,
        )
        val highScoreTimed = DirectLyricsRepository.Result(
            lyrics = "[00:00.750]最低なね、君のことを",
            source = "网易云音乐",
            recordId = "3",
            title = "最低な君",
            artist = "浜野はるき",
            score = 92,
        )
        assertEquals(false, DirectLyricsRepository.isConfidentTimedCandidate(wrongSongTimed))
        assertEquals(false, DirectLyricsRepository.isConfidentTimedCandidate(highScoreUntimed))
        assertTrue(DirectLyricsRepository.isConfidentTimedCandidate(highScoreTimed))
    }
}
