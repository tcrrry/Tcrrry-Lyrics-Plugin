package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Provider metadata observed for Tiger on 2026-09-30; no network in this test. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class MireiDurationMatchingTest {
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }
    private fun score(title: String, candidate: String, duration: Long, expected: Long, artist: String = "MIREI", candidateArtist: String = "當山みれい"): Int {
        val repository = DirectLyricsRepository()
        val method = DirectLyricsRepository::class.java.getDeclaredMethod("rankedSearchFallbackScore",
            String::class.java, String::class.java, String::class.java, String::class.java,
            java.lang.Long.TYPE, java.lang.Long.TYPE, Integer.TYPE).apply { isAccessible = true }
        return method.invoke(repository, title, artist, candidate, candidateArtist, expected, duration, 0) as Int
    }
    private fun platformScore(
        track: String,
        artist: String,
        candidateTrack: String,
        candidateArtist: String,
        expectedDurationMs: Long,
        candidateDurationMs: Long,
    ): Int {
        val repository = DirectLyricsRepository()
        val method = DirectLyricsRepository::class.java.getDeclaredMethod(
            "platformMatchScore",
            String::class.java, String::class.java, String::class.java, String::class.java,
            java.lang.Long.TYPE, java.lang.Long.TYPE,
        ).apply { isAccessible = true }
        return method.invoke(
            repository, track, artist, candidateTrack, candidateArtist, expectedDurationMs, candidateDurationMs,
        ) as Int
    }
    @Test fun answerEnglishArtistMatchesObservedQqFirstHitWhenPlaybackDurationIsKnown() {
        // QQ's live first result on 2026-10-05: Answer / 幾田りら, 246 seconds.
        assertTrue(score("Answer", "Answer", 246000, 246000, "Lilas Ikuta", "幾田りら") >= 50)
        assertEquals(0, score("Answer", "Answer", 246000, 0, "Lilas Ikuta", "幾田りら"))
        assertEquals(0, score("Answer", "Answer", 246000, 199000, "Lilas Ikuta", "幾田りら"))
    }
    @Test fun tigerLocalizedArtistRequiresThePlaybackDurationWePreviouslyFailedToRead() {
        assertEquals(0, score("Tiger", "Tiger", 236704, 0))
        assertTrue(score("Tiger", "Tiger", 236704, 236000) >= 50)
        assertEquals(0, score("Tiger", "Tiger", 236704, 100000))
    }
    @Test fun japaneseTitleLocalizedArtistCanUseDurationWithoutAcceptingAnotherTitle() {
        assertTrue(score("君のとなり", "君のとなり", 329000, 329000) >= 50)
        assertEquals(0, score("君のとなり", "別の歌", 329000, 329000))
    }
    @Test fun platformScoreMatchesMireiToLocalizedStageNameWhenTitleAndDurationAgree() {
        assertTrue(platformScore("あなたをやめられない", "MIREI", "あなたをやめられない", "當山みれい", 245_000L, 245_000L) >= 95)
        assertEquals(0, platformScore("あなたをやめられない", "MIREI", "あなたをやめられない", "泡芙云", 245_000L, 245_000L))
        assertEquals(0, platformScore("あなたをやめられない", "MIREI", "あなたをやめられない", "當山みれい", 0L, 245_000L))
    }
    @Test fun firstJsonMatchSelectsMireiLocalizedQqHitWithoutRankFallback() {
        val repository = DirectLyricsRepository()
        val qqSongs = JSONArray()
            .put(JSONObject()
                .put("songmid", "qq_mirei")
                .put("songname", "あなたをやめられない")
                .put("albumname", "あなたをやめられない")
                .put("interval", 245L)
                .put("singer", JSONArray().put(JSONObject().put("name", "當山みれい"))))
            .put(JSONObject()
                .put("songmid", "qq_cover")
                .put("songname", "あなたをやめられない")
                .put("albumname", "泡芙云翻唱集")
                .put("interval", 245L)
                .put("singer", JSONArray().put(JSONObject().put("name", "泡芙云"))))
        val method = DirectLyricsRepository::class.java.getDeclaredMethod(
            "firstJsonMatch",
            JSONArray::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            java.lang.Boolean.TYPE,
            java.lang.Long.TYPE,
            Function1::class.java,
            String::class.java,
            Function1::class.java,
            Function1::class.java,
            Function1::class.java,
        ).apply { isAccessible = true }
        val durationFn: (JSONObject) -> Long = { it.optLong("interval", 0L) * 1000L }
        val albumFn: (JSONObject) -> String = { it.optString("albumname") }
        val usableFn: (JSONObject) -> Boolean = { true }
        val fieldsFn: (JSONObject) -> Triple<String, String, JSONObject> = { item ->
            val singer = item.optJSONArray("singer")?.optJSONObject(0)?.optString("name").orEmpty()
            Triple(item.optString("songname"), singer, item)
        }
        val match = method.invoke(
            repository,
            qqSongs,
            "あなたをやめられない",
            "あなたをやめられない",
            "MIREI",
            false,
            245_000L,
            durationFn,
            "あなたをやめられない - Single",
            albumFn,
            usableFn,
            fieldsFn,
        )
        assertNotNull(match)
        val matchClass = match!!.javaClass
        val matchedItem = matchClass.getMethod("getValue").apply { isAccessible = true }.invoke(match) as JSONObject
        val matchedScore = matchClass.getMethod("getScore").apply { isAccessible = true }.invoke(match) as Int
        assertEquals("qq_mirei", matchedItem.optString("songmid"))
        assertTrue("Expected score >= 95 but was $matchedScore", matchedScore >= 95)
    }
}
