package com.tcrrry.lyrics.engine.metadata

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class MetadataRoutingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun ordinaryMissFallsThroughAndAppleUpgradesWithoutWrongSinger() {
        val started = CountDownLatch(1)
        val qq = CountDownLatch(1)
        val apple = CountDownLatch(1)
        val cache = MediaMetadataTranslationCache(File(temp.root, "hits.json"))
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(), cache, transport = { url ->
            when {
                "163.com" in url -> """{"code":200,"result":{"songs":[]}}"""
                "qq.com" in url -> { started.await(3, TimeUnit.SECONDS); """{"data":{"song":{"list":[
                    {"songname":"Test Song (错误歌手)","singer":[{"name":"Other"}]},
                    {"songname":"Test Song (平台译名)","singer":[{"name":"Singer (歌手甲)"}]}]}}}""" }
                "/search" in url -> { started.countDown(); """{"results":[{"trackName":"Test Song","artistName":"Singer","trackId":12}]}""" }
                else -> {
                    qq.await(3, TimeUnit.SECONDS)
                    """{"results":[{"trackId":12,"trackName":"首选译名","artistName":"歌手甲"}]}"""
                }
            }
        })
        try {
            translator.resolveAsync(MediaTextRole.SONG, "Test Song", "Singer", false) {
                if (it == "平台译名") qq.countDown()
                if (it == "首选译名") apple.countDown()
            }
            assertTrue(apple.await(5, TimeUnit.SECONDS))
            assertEquals(0L, qq.count)
            assertEquals("首选译名", translator.cachedHit(MediaTextRole.SONG, "Test Song", "Singer"))
            assertEquals("歌手甲", translator.cachedHit(MediaTextRole.ARTIST, "Singer"))
        } finally { translator.close() }
    }

    @Test fun japanLookupUsesMatchedId() {
        val found = CountDownLatch(1)
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(),
            MediaMetadataTranslationCache(File(temp.root, "jp.json")), transport = { url ->
                when {
                    "/search?" in url -> """{"results":[{"trackId":32,"trackName":"FirstLoveSong","artistName":"Singer"}]}"""
                    "id=32&country=jp" in url -> """{"results":[{"trackId":32,"trackName":"ファーストラヴ"}]}"""
                    else -> "{}"
                }
            })
        try {
            translator.cache.putHit(MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.SONG, "FirstLoveSong", "Singer"), "旧机翻", "offline")
            translator.resolveAsync(MediaTextRole.SONG, "FirstLoveSong", "Singer") { if (it == "初恋") found.countDown() }
            assertTrue(found.await(5, TimeUnit.SECONDS))
        } finally { translator.close() }
    }

    @Test fun japaneseCreditRequiresSameArtistAndYieldsToChinese() {
        val found = CountDownLatch(1)
        val cache = MediaMetadataTranslationCache(File(temp.root, "credits.json"))
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(), cache, transport = { url ->
            when {
                "/search?" in url -> """{"results":[{"artistId":42,"artistName":"Lilas Ikuta"}]}"""
                "country=jp" in url -> """{"results":[
                    {"artistId":42,"artistName":"Lilas Ikuta"},
                    {"artistId":41,"artistName":"他人"},
                    {"artistId":42,"artistName":"milet, Aimer & 幾田りら"},
                    {"artistId":42,"artistName":"幾田りら"}]}"""
                else -> "{}"
            }
        }, onArtistCached = { _, name -> if (name == "幾田りら") found.countDown() })
        try {
            translator.resolveAsync(MediaTextRole.ARTIST, "Lilas Ikuta") {}
            assertTrue(found.await(5, TimeUnit.SECONDS))
            val key = MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, "Lilas Ikuta")
            assertEquals("幾田りら", cache.getHit(key))
            cache.putHit(key, "中文译名", "netease")
            cache.putHit(key, "幾田りら", "jp-artist")
            assertEquals("中文译名", cache.getHit(key))
            assertNull(MediaMetadataTranslationPolicy.cleanTranslationCandidate(
                "hakane", "要是放下才能获得幸福我不要也罢", MediaTextRole.ARTIST))
        } finally { translator.close() }
    }

    @Test fun resolvesHomonymsBySongEvenWhenSongIsCached() {
        val found = CountDownLatch(1)
        val cache = MediaMetadataTranslationCache(File(temp.root, "same-name.json"))
        cache.putHit(MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.SONG, "Answer", "Lilas Ikuta"), "答案", "am")
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(), cache, transport = { url ->
            when {
                "entity=musicArtist" in url -> """{"results":[{"artistId":10,"artistName":"Lilas Ikuta"},{"artistId":20,"artistName":"Lilas Ikuta"}]}"""
                "/search?" in url -> """{"results":[{"artistId":10,"trackName":"Other"},{"artistId":20,"trackName":"Answer"}]}"""
                "id=20&country=jp" in url -> """{"results":[{"artistId":20,"artistName":"幾田りら"}]}"""
                else -> "{}"
            }
        }, onArtistCached = { _, name -> if (name == "幾田りら") found.countDown() })
        try {
            translator.resolveAsync(MediaTextRole.ARTIST, "Lilas Ikuta", "Answer") {}
            assertTrue(found.await(5, TimeUnit.SECONDS))
            assertEquals("浜野はるき", MediaMetadataTranslationPolicy.verifiedCredit("Haruki Hamano", "最低な君"))
            assertNull(MediaMetadataTranslationPolicy.verifiedCredit("Other", "最低な君"))
        } finally { translator.close() }
    }

    @Test fun distinctNamesRetryOnMissWhileQqDoesNotBlockNetease() {
        val qqStarted = CountDownLatch(2)
        val release = CountDownLatch(1)
        val success = CountDownLatch(1)
        val cache = MediaMetadataTranslationCache(File(temp.root, "cross.json"))
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(), cache, transport = { url ->
            if ("qq.com" in url) {
                qqStarted.countDown()
                release.await(6, TimeUnit.SECONDS)
                "{}"
            } else """{"code":200,"result":{"songs":[{"name":"Regional","ar":[{"name":"Singer"}],"tns":["中文名称"]}]}}"""
        })
        try {
            repeat(5) { translator.resolveAsync(MediaTextRole.SONG, "Miss$it", "Singer", false, catalogKnown = true) {} }
            assertTrue(qqStarted.await(3, TimeUnit.SECONDS))
            translator.resolveAsync(MediaTextRole.SONG, "Unknown", "Other", false,
                alternate = "Regional" to "Singer", catalogKnown = true) {
                if (it == "中文名称") success.countDown()
            }
            assertTrue(success.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); translator.close() }
    }

    @Test fun warmWithoutViewStoresBothChineseFieldsAndReusesThem() {
        val file = File(temp.root, "shared.sqlite")
        val store = RegionalCreditStore(file)
        val previous = File(temp.root, "previous.json")
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val translator = MediaMetadataTranslator(RuntimeEnvironment.getApplication(),
            MediaMetadataTranslationCache(previous, shared = store), transport = {
                calls.incrementAndGet()
                """{"code":200,"result":{"artists":[{"name":"Singer","trans":"歌手甲"}],
                    "songs":[{"name":"Title","ar":[{"name":"Singer"}],"tns":["译文"]}]}}"""
            })
        var enabled = false
        val warm = RegionalTranslations(store, translator, { enabled }, { false }, {})
        val pair = DualCatalog.Credit("Title", "Singer", "曲名テスト", "歌手テスト")
        val loop = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            warm.prepare("889", pair)
            assertEquals(0, calls.get())
            enabled = true
            warm.prepare("889", pair)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline &&
                (store.translation("889", MediaTextRole.SONG) == null || store.translation("889", MediaTextRole.ARTIST) == null)) {
                loop.idle()
                Thread.sleep(10)
            }
            assertEquals("译文", store.translation("889", MediaTextRole.SONG)?.text)
            assertEquals("歌手甲", store.translation("889", MediaTextRole.ARTIST)?.text)
            val before = calls.get()
            warm.prepare("889", pair)
            assertEquals(before, calls.get())
        } finally {
            warm.close()
            translator.close()
            store.close()
            assertTrue(store.awaitClosed())
        }
        assertFalse(previous.exists())
        val second = RegionalCreditStore(file)
        var loaded = false
        second.load { loaded = true }
        try {
            val until = System.nanoTime() + 5_000_000_000L
            while (!loaded && System.nanoTime() < until) { loop.idle(); Thread.sleep(10) }
            assertEquals("译文", second.translation("889", MediaTextRole.SONG)?.text)
            assertEquals("歌手甲", second.translation("889", MediaTextRole.ARTIST)?.text)
        } finally { second.close(); assertTrue(second.awaitClosed()) }
    }
}
