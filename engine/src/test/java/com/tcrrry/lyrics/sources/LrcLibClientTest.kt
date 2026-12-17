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
}
