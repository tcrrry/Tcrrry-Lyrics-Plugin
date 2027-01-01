package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.metadata.MediaMetadataTranslationPolicy
import com.tcrrry.lyrics.engine.metadata.MediaTextRole
import com.tcrrry.lyrics.sources.LyricsTraffic
import org.junit.Assert.*
import org.junit.Test

class IdentityAndLyricsTrafficTest {
    @Test fun refreshedHandlesDoNotRestartTheSameTrack() {
        val cache = CurrentSongIdentityCache()
        val events = mutableListOf<Long?>()
        val sub = cache.addListener { events.add(it?.details?.appleMusicId) }
        val song = CurrentSongDetails(101, "Title", "Artist")
        val newItem = Any()
        cache.publish(Any(), song)
        cache.publish(newItem, song.copy())
        assertSame(newItem, cache.current()?.item)
        assertFalse(cache.bootstrap(Any(), song.copy(appleMusicId = 102)))
        cache.publish(Any(), song.copy(appleMusicId = 102))
        cache.publish(Any(), song)
        cache.publish(null, null)
        assertEquals(listOf(101L, 102L, 101L, null), events)
        sub.close()
    }

    @Test fun sameTitleDifferentArtist() {
        fun key(artist: String) = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.SONG, "Hello", artist)
        assertNotEquals(key("Artist A"), key("Artist B"))
        assertNotEquals(key("Artist A"), key(""))
    }

    @Test fun mixedReadsCountConsumedBytesOnce() {
        val source = LyricsTraffic.Source.NAMES
        val start = source.rx.get()
        val input = LyricsTraffic.count(ByteArray(256).inputStream(), source)
        input.use {
            it.read()
            it.read(ByteArray(8))
            it.read(ByteArray(6), 2, 3)
        }
        input.close()
        assertEquals(12L, source.rx.get()-start)
    }
}
