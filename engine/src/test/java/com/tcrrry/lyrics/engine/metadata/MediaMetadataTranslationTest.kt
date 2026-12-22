package com.tcrrry.lyrics.engine.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MediaMetadataTranslationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun eligibilityFiltersOutChineseUiChromeAndNumbersWhileAcceptingForeignMediaNames() {
        assertTrue(MediaMetadataTranslationPolicy.isEligibleForTranslation("Cruel Summer", MediaTextRole.SONG))
        assertTrue(MediaMetadataTranslationPolicy.isEligibleForTranslation("Taylor Swift", MediaTextRole.ARTIST))
        assertTrue(MediaMetadataTranslationPolicy.isEligibleForTranslation("最低な君", MediaTextRole.SONG))
        assertTrue(MediaMetadataTranslationPolicy.isEligibleForTranslation("아이유", MediaTextRole.ARTIST))
        assertTrue(MediaMetadataTranslationPolicy.isEligibleForTranslation("Haruki Hamano", MediaTextRole.ARTIST))

        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("晴天", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("晴天 (Live)", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("周杰伦", MediaTextRole.ARTIST))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("絶対約束", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("Cruel Summer (残酷夏天)", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("3:36", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("2025年", MediaTextRole.ARTIST))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("12 首歌曲", MediaTextRole.ARTIST))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("随机播放", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("Up Next", MediaTextRole.SONG))
        assertFalse(MediaMetadataTranslationPolicy.isEligibleForTranslation("Lossless", MediaTextRole.ARTIST))
    }

    @Test
    fun parsesCompoundSearchSubtitlesAndPreservesPrefixesAndYears() {
        val songRow = MediaMetadataTranslationPolicy.extractSubtitleSegment("歌曲 · Taylor Swift")
        assertNotNull(songRow)
        assertEquals("歌曲 · ", songRow!!.prefix)
        assertEquals("Taylor Swift", songRow.core)
        assertEquals("", songRow.suffix)
        assertEquals(
            "歌曲 · Taylor Swift (泰勒·斯威夫特)",
            MediaMetadataTranslationPolicy.formatPlainDisplay("歌曲 · Taylor Swift", "泰勒·斯威夫特", songRow),
        )

        val albumRow = MediaMetadataTranslationPolicy.extractSubtitleSegment("专辑 · Haruki Hamano · 2025")
        assertNotNull(albumRow)
        assertEquals("专辑 · ", albumRow!!.prefix)
        assertEquals("Haruki Hamano", albumRow.core)
        assertEquals(" · 2025", albumRow.suffix)

        assertNull(MediaMetadataTranslationPolicy.extractSubtitleSegment("艺人"))
        assertNull(MediaMetadataTranslationPolicy.extractSubtitleSegment("单曲 · 2024"))
        assertTrue(MediaMetadataTranslationPolicy.isArtistRowSubtitle("艺人"))
        assertTrue(MediaMetadataTranslationPolicy.isArtistRowSubtitle("Artist"))
        assertEquals("Taylor Swift", MediaMetadataTranslationPolicy.extractArtistContext("歌曲 · Taylor Swift"))
        assertEquals("周杰伦", MediaMetadataTranslationPolicy.extractArtistContext("歌曲 · 周杰伦"))
    }

    @Test
    fun cleansCandidatesAndFiltersSoundtrackNotesAndSelfEchoes() {
        assertEquals(
            "伪装者",
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("Pretender", "伪装者", MediaTextRole.SONG),
        )
        assertEquals(
            "泰勒·斯威夫特",
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("Taylor Swift", "泰勒·斯威夫特", MediaTextRole.ARTIST),
        )
        assertEquals(
            "夜中舞者",
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("NIGHT DANCER", "夜中舞者 ", MediaTextRole.SONG),
        )
        // Soundtrack note should be rejected for SONG so offline MT or better title can be used
        assertNull(
            MediaMetadataTranslationPolicy.cleanTranslationCandidate(
                "Lemon",
                "日剧《非自然死亡》主题曲",
                MediaTextRole.SONG,
            ),
        )
        // Japanese Kana / Korean Hangul MUST NEVER be accepted as a Chinese translation
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("Rainbow", "願い〜あの頃のキミへ〜", MediaTextRole.SONG))
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("イエナイ", "行ってきますなんて言えない", MediaTextRole.SONG))
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("Mahiru", "茉ひる", MediaTextRole.ARTIST))
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("IU", "아이유", MediaTextRole.ARTIST))

        // Version wrappers echoing the original title must be rejected
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("inside you", "inside you(Live at 武道馆)", MediaTextRole.SONG))
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("Anniversary", "Anniversary(中文版)", MediaTextRole.SONG))

        // MLKit trailing period stripping, Kanji-prefix pivot recovery, & apostrophe spacing helper
        assertEquals(
            "梦想悲伤的男孩",
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("Dreamin'sad Boy", "梦想悲伤的男孩 .", MediaTextRole.SONG, fromOfflineMt = true),
        )
        assertEquals(
            "中洲孤独之夜",
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("中洲ロンリーナイト", "Nakasu 孤独之夜", MediaTextRole.SONG, fromOfflineMt = true),
        )
        assertNull(
            MediaMetadataTranslationPolicy.cleanTranslationCandidate("イエナイ", "Ienai 无法说出口", MediaTextRole.SONG, fromOfflineMt = true),
        )
        assertEquals("Dreamin' sad Boy", MediaMetadataTranslationPolicy.prepareForOfflineMt("Dreamin'sad Boy"))

        // Strict matching prevents cross-artist / cross-song pollution
        assertFalse(MediaMetadataTranslationPolicy.artistNamesMatch("MIREI", "末吉秀太"))
        assertFalse(MediaMetadataTranslationPolicy.artistNamesMatch("FUKI", "Taran塔兰"))
        assertFalse(MediaMetadataTranslationPolicy.songTitlesMatch("Rainbow", "願い〜あの頃のキミへ〜"))
        assertFalse(MediaMetadataTranslationPolicy.songTitlesMatch("あなたをやめられない", "光"))

        // Must contain Hanzi and must not echo back raw text
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("imase", "imase", MediaTextRole.ARTIST))
        assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate("米津玄师", "米津玄师", MediaTextRole.ARTIST))
        assertEquals("ja", MediaMetadataTranslationPolicy.detectOfflineSourceLanguage("ギジコイ"))
        assertEquals("ko", MediaMetadataTranslationPolicy.detectOfflineSourceLanguage("좋은 날"))
        assertEquals("en", MediaMetadataTranslationPolicy.detectOfflineSourceLanguage("Cruel Summer"))
        assertTrue(MediaMetadataTranslationPolicy.artistNamesMatch("Haruki Hamano", "Hamano Haruki"))
    }

    @Test
    fun cachePersistsHitsAndExpiresMisses() {
        var now = 1_000_000L
        val file = File(tempFolder.newFolder("title-cache"), "cache.json")
        val cache = MediaMetadataTranslationCache(file, clockMs = { now })
        val key = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, "Taylor Swift")
        val missKey = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, "Unknown Indie")

        cache.putHit(key, "泰勒·斯威夫特", "netease")
        cache.putMiss(missKey)
        cache.flushNow()
        cache.close()

        val reloaded = MediaMetadataTranslationCache(file, clockMs = { now })
        assertEquals("泰勒·斯威夫特", reloaded.getHit(key))
        // Misses are memory-only and never persisted across restarts
        assertNull(reloaded.get(missKey))
        assertEquals(1, reloaded.hitCount())

        // Positive hits remain permanently across days; in-memory misses expire after 5 minutes
        reloaded.putMiss(missKey)
        assertNotNull(reloaded.get(missKey))
        now += 10L * 60L * 1000L
        assertEquals("泰勒·斯威夫特", reloaded.getHit(key))
        assertNull(reloaded.get(missKey))
        reloaded.close()
    }

    @Test fun localFallbacksOnlyMatchWholeNames() {
        assertEquals("谢谢", MediaMetadataTranslationPolicy.localTitle("Arigatou"))
        assertEquals("初恋", MediaMetadataTranslationPolicy.localTitle("ファーストラヴ"))
        assertNull(MediaMetadataTranslationPolicy.localTitle("Inside You and Me"))
        assertTrue(MediaMetadataTranslationPolicy.artistReading("Soala")!!.startsWith("音译"))
        assertNull(MediaMetadataTranslationPolicy.artistReading("Soala Band"))
    }

    @Test fun lateResultsCannotDowngradeCatalogHit() {
        val cache = MediaMetadataTranslationCache(File(tempFolder.root, "rank.json"))
        try {
            cache.putHit("k", "普通机翻", "offline")
            cache.putHit("k", "日语机翻", "jp-mt")
            assertEquals("日语机翻", cache.getHit("k"))
            cache.putHit("k", "平台译名", "netease")
            cache.putHit("k", "首选译名", "am")
            cache.putHit("k", "过期结果", "qq")
            cache.putMiss("k")
            assertEquals("首选译名", cache.getHit("k"))
        } finally { cache.close() }
    }
}
