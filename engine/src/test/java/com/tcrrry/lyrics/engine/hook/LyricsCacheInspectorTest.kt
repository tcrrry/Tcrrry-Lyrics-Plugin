package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.metadata.amprovider.xposed.MediaMetadataCache
import com.tcrrry.lyrics.plugin.TestPluginContext
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LyricsCacheInspectorTest {
    @Before
    fun attachPlugin() {
        TestPluginContext.attach()
    }

    @After
    fun closePlugin() {
        TestPluginContext.current.close()
    }

    @Test
    fun cachePolicySupportsLongHeaderCommentsPastOld2KBWindow() {
        val policy = AutoLyricsCachePolicy(true, false, "sample-options")
        val sourceStamped = AutoLyricsCachePolicy.stampSource("<tt/>", "desktop-lyrics:QQ音乐")
        val padded = "<!--" + "x".repeat(3200) + "-->" + sourceStamped
        val stamped = AutoLyricsCachePolicy.stampEnrichmentComplete(policy.stamp(padded), true)

        assertTrue(stamped.indexOf("tcrrry-cache-policy-v1") < 8192)
        assertTrue(policy.matches(stamped))
        assertEquals("desktop-lyrics:QQ音乐", AutoLyricsCachePolicy.readSource(stamped))
        assertFalse(AutoLyricsCachePolicy.isEnrichmentIncomplete(stamped))
    }

    @Test
    fun listFilterPreviewAndDeleteManageCacheAndSidecarsCleanly() {
        val context = RuntimeEnvironment.getApplication()
        LyricsCacheStorage.clear(context)

        val dir = LyricsCacheStorage.automaticDirectory(context).apply { mkdirs() }
        val wordTtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!--tcrrry-cache-source:desktop-lyrics:QQ音乐-->
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" itunes:timing="Word">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">梦见那场光</text></translation></translations>
                <transliterations><transliteration xml:lang="ja-Latn"><text for="L1">yume o mita</text></transliteration></transliterations>
              </iTunesMetadata></metadata></head>
              <body dur="03:00.000"><div begin="00:00.000" end="00:10.000">
                <p begin="00:01.000" end="00:05.000" itunes:key="L1"><span begin="00:01.000" end="00:03.000">夢を</span><span begin="00:03.000" end="00:05.000">見た</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val lineTtml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!--tcrrry-cache-source:am-lyrics-->
            <tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:02.000" end="00:06.000">晴天の空</p></div></body></tt>
        """.trimIndent()

        val idWord = 1538283053L
        val idLine = 1718364709L
        File(dir, "lyric_$idWord.ttml").writeText(wordTtml)
        File(dir, "history_${idWord}_previous.ttml").writeText(wordTtml)
        File(dir, "lyric_$idLine.ttml").writeText(lineTtml)

        val historyDir = File(dir.parentFile, "tcrrry-lyrics-history").apply { mkdirs() }
        File(historyDir, "$idWord.json").writeText(
            """[{"source":"QQ音乐","recordId":"001","title":"Answer","artist":"MIREI","lyrics":"[00:01.000]夢を見た"}]"""
        )

        val entries = LyricsCacheInspector.listEntries(context)
        assertEquals(2, entries.size)
        val answerEntry = entries.single { it.appleMusicId == idWord }
        assertEquals("Answer", answerEntry.title)
        assertEquals("MIREI", answerEntry.artist)
        assertEquals("QQ音乐", answerEntry.source)
        assertTrue(answerEntry.isWordTimed)
        assertTrue(answerEntry.hasTranslation)
        assertTrue(answerEntry.hasPronunciation)

        assertEquals(1, LyricsCacheInspector.filterEntries(entries, "MIREI 逐字").size)
        assertEquals(1, LyricsCacheInspector.filterEntries(entries, "译文").size)
        assertEquals(1, LyricsCacheInspector.filterEntries(entries, "AM++").size)
        assertEquals(0, LyricsCacheInspector.filterEntries(entries, "不存在的歌").size)

        val preview = LyricsCacheInspector.readPreview(context, idWord)
        assertTrue(preview.contains("夢を 見た") || preview.contains("夢を見た"))
        assertTrue(preview.contains("梦见那场光"))
        assertTrue(preview.contains("yume o mita"))

        LyricsCacheInspector.deleteEntry(context, idWord)
        assertFalse(File(dir, "lyric_$idWord.ttml").exists())
        assertFalse(File(dir, "history_${idWord}_previous.ttml").exists())
        assertFalse(File(historyDir, "$idWord.json").exists())
        assertTrue(File(dir, "lyric_$idLine.ttml").exists())
        assertEquals(1, LyricsCacheInspector.listEntries(context).size)
    }

    @Test
    fun progressiveScanUsesIndexCacheDecodesEntitiesAndPreservesHistoryTimestamps() {
        val context = RuntimeEnvironment.getApplication()
        LyricsCacheStorage.clear(context)
        LyricsCacheInspector.clearIndexCache()

        val dir = LyricsCacheStorage.automaticDirectory(context).apply { mkdirs() }
        val historyDir = File(dir.parentFile, "tcrrry-lyrics-history").apply { mkdirs() }
        val ids = (1..30).map { 2_000_000L + it }
        for ((idx, id) in ids.withIndex()) {
            val ttml = """
                <?xml version="1.0" encoding="utf-8"?>
                <!--tcrrry-cache-source:desktop-lyrics:网易云音乐-->
                <tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
                  <body><div>
                    <p begin="00:01.000" end="00:04.000"><span>Rock &amp; Roll #$idx</span></p>
                    <p begin="00:04.000" end="00:06.000"><span>Second line</span></p>
                  </div></body>
                </tt>
            """.trimIndent()
            val lyricFile = File(dir, "lyric_$id.ttml").apply {
                writeText(ttml)
                setLastModified(1_700_000_000_000L + idx * 1_000L)
            }
            assertTrue(lyricFile.isFile)
        }
        val firstHistory = File(historyDir, "${ids.first()}.json").apply {
            writeText("""[{"source":"网易云音乐","recordId":"r1","title":"Song & Roll","artist":"Band","lyrics":"[00:01.000]Rock"}]""")
            setLastModified(1_600_000_000_000L)
        }
        val originalHistoryMtime = firstHistory.lastModified()

        val callbacks = mutableListOf<Triple<Int, Int, Boolean>>()
        val firstPass = LyricsCacheInspector.listEntriesProgressive(context) { batch, scanned, total, done ->
            callbacks.add(Triple(batch.size, total, done))
            assertEquals(scanned, batch.size)
        }
        assertEquals(30, firstPass.size)
        assertTrue(callbacks.size >= 2)
        assertEquals(Triple(24, 30, false), callbacks.first())
        assertEquals(Triple(30, 30, true), callbacks.last())
        assertEquals("Song & Roll", firstPass.last().title)
        assertEquals("Rock & Roll #0", firstPass.last().previewLine)
        assertEquals(2, firstPass.last().lineCount)
        assertEquals(originalHistoryMtime, firstHistory.lastModified())

        // Second pass reuses fingerprinted entries cleanly; updating a file invalidates only that entry.
        val secondPass = LyricsCacheInspector.listEntries(context)
        assertEquals(firstPass, secondPass)

        File(dir, "lyric_${ids.last()}.ttml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <!--tcrrry-cache-source:desktop-lyrics:QQ音乐-->
            <tt xmlns="http://www.w3.org/ns/ttml" itunes:timing="Line">
              <head><translations><translation><text for="L1">新译文</text></translation></translations></head>
              <body><div><p begin="00:01.000" end="00:03.000">Updated Line</p></div></body>
            </tt>
            """.trimIndent()
        )
        val afterEdit = LyricsCacheInspector.listEntries(context).single { it.appleMusicId == ids.last() }
        assertEquals("QQ音乐", afterEdit.source)
        assertFalse(afterEdit.isWordTimed)
        assertTrue(afterEdit.hasTranslation)
        assertEquals("Updated Line", afterEdit.previewLine)
    }
}
