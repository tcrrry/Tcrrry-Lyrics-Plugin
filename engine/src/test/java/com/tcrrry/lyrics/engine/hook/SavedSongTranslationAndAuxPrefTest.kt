package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class SavedSongTranslationAndAuxPrefTest {
    @Before
    fun attachPlugin() {
        com.tcrrry.lyrics.plugin.TestPluginContext.attach()
    }

    @After
    fun closePlugin() {
        com.tcrrry.lyrics.plugin.TestPluginContext.current.close()
    }

    private fun context(): Context = Robolectric.buildActivity(Activity::class.java).setup().get().also {
        it.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", false).putBoolean("korean_enabled", false).commit()
        it.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit()
            .putString("mode", "off").commit()
    }

    @Test
    fun skippingSongDropsQueuedSearchAndReleasesWaiter() {
        val source = DesktopLyricsSource(context())
        val pool = DesktopLyricsSource::class.java.getDeclaredField("searchExecutor")
            .apply { isAccessible = true }.get(source) as java.util.concurrent.ThreadPoolExecutor
        val gate = java.util.concurrent.CountDownLatch(1)
        repeat(pool.corePoolSize) { pool.execute { gate.await() } }
        val lookup = java.util.concurrent.FutureTask<AutoLyricsCandidate?> {
            source.fetch(DesktopLyricsTrack("Song", "Artist", appleMusicId = 12L))
        }
        try {
            Thread(lookup).start()
            val end = System.nanoTime() + 2_000_000_000L
            while (pool.queue.isEmpty() && System.nanoTime() < end) Thread.sleep(5)
            source.onTrackChanged(12L)
            assertEquals(1, pool.queue.size)
            source.onTrackChanged(123L)
            assertTrue(pool.queue.isEmpty())
            assertNull(lookup.get(1, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            lookup.cancel(true)
            gate.countDown()
        }
    }

    @Test
    fun savedTranslationPersistsAndMatchesAcrossLineShifts() {
        val ctx = context()
        val record = SavedSongTranslation(
            songId = 4242L,
            title = "イエナイ",
            artist = "Soala",
            providerLabel = "Gemini",
            model = "gemini-3.1-flash-lite",
            updatedAtMs = 123456789L,
            entries = listOf(
                SavedLine(0, "君の声", "你的声音"),
                SavedLine(1, "夜の空", "夜空之下"),
            ),
        )
        assertTrue(SavedSongTranslationStore.save(ctx, record))
        val loaded = SavedSongTranslationStore.read(ctx, 4242L)
        assertNotNull(loaded)
        assertEquals("Gemini", loaded!!.providerLabel)
        assertEquals(2, loaded.entries.size)

        // Switched to another lyric version with an intro line at index 0.
        val shifted = SavedSongTranslationStore.matchLines(
            loaded,
            listOf("Intro", "君の  声", "夜 の 空"),
        )
        assertEquals("你的声音", shifted[1])
        assertEquals("夜空之下", shifted[2])

        assertTrue(SavedSongTranslationStore.delete(ctx, 4242L))
        assertNull(SavedSongTranslationStore.read(ctx, 4242L))
    }

    @Test
    fun overwriteTrackReplacementAndAuxiliarySourceOverridesWorkIndependently() {
        val ctx = context()
        val songId = 9001L
        val track = DesktopLyricsTrack("song", "artist", "album", 180000L, songId)
        val baseTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body>
                <div>
                  <p begin="1s" end="3s" itunes:key="L1">君の声</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val withOldAux = TtmlSubtitleTrack.attach(baseTtml, mapOf(0 to "旧译文"))!!
        val replaced = TtmlSubtitleTrack.attach(withOldAux, mapOf(0 to "新译文"), overwrite = true)!!
        assertEquals("新译文", TtmlSubtitleTrack.subtitleValues(replaced)[0])

        val qq = DirectLyricsRepository.Result(
            lyrics = "[00:01.000]君の声",
            translatedLyrics = "[00:01.000]QQ译文",
            romanizedLyrics = "[00:01.000]qq kimi no koe",
            source = "QQ音乐",
            score = 100,
        )
        val ne = DirectLyricsRepository.Result(
            lyrics = "[00:01.000]君の声",
            translatedLyrics = "[00:01.000]网易云译文",
            romanizedLyrics = "[00:01.000]ne kimi no koe",
            source = "网易云音乐",
            score = 100,
        )

        AuxiliarySourcePreference.setTranslationSource(ctx, songId, AuxiliarySourcePreference.QQ)
        AuxiliarySourcePreference.setPronunciationSource(ctx, songId, AuxiliarySourcePreference.NETEASE)

        val direct = Executor { it.run() }
        val enrichment = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { listOf(qq, ne) },
            worker = direct,
        )
        val out = enrichment.enrichWithTrack(
            songId,
            AutoLyricsCandidate("APPLE_NATIVE", baseTtml),
            track,
        )
        assertEquals("QQ译文", TtmlSubtitleTrack.subtitleValues(out.ttml)[0])
        assertEquals("ne kimi no koe", TtmlSubtitleTrack.subtitleValues(out.ttml, true)[0])
        val origins = TtmlAuxiliaryOrigins.read(out.ttml)!!
        assertEquals(setOf("QQ音乐"), origins.translation)
        assertEquals(setOf("网易云音乐"), origins.pronunciation)
    }

    @Test
    fun savedApiTranslationPreferenceOverridesPlatformAndWritesSnapshot() {
        val ctx = context()
        val songId = 9002L
        val track = DesktopLyricsTrack("song", "artist", "album", 180000L, songId)
        val baseTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body>
                <div>
                  <p begin="1s" end="3s" itunes:key="L1">君の声</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        SavedSongTranslationStore.save(
            ctx,
            SavedSongTranslation(
                songId = songId,
                title = "song",
                artist = "artist",
                providerLabel = "智谱 GLM",
                model = "glm-4.7-flash",
                updatedAtMs = 999L,
                entries = listOf(SavedLine(0, "君の声", "保存的AI译文")),
            ),
        )
        AuxiliarySourcePreference.setTranslationSource(ctx, songId, AuxiliarySourcePreference.API_SAVED)

        val qq = DirectLyricsRepository.Result(
            lyrics = "[00:01.000]君の声",
            translatedLyrics = "[00:01.000]QQ译文",
            source = "QQ音乐",
            score = 100,
        )
        val enrichment = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { listOf(qq) },
            worker = Executor { it.run() },
        )
        val out = enrichment.enrichWithTrack(songId, AutoLyricsCandidate("APPLE_NATIVE", baseTtml), track)
        assertEquals("保存的AI译文", TtmlSubtitleTrack.subtitleValues(out.ttml)[0])
        assertEquals(setOf("api"), TtmlAuxiliaryOrigins.read(out.ttml)!!.translation)

        val diag = AuxiliaryLoadDiagnostics.inspect(ctx, songId, out.ttml)
        val machineCard = diag.items.single { it.title.startsWith("机翻回退") }
        assertEquals(AuxCheckStatus.OK, machineCard.status)
        assertTrue(machineCard.detail.contains("智谱 GLM"))
    }

    @Test
    fun offlinePreferenceTranslatesEvenWhenGlobalModeOffAndPronunciationRespectsSelfVsOffline() {
        val ctx = context()
        val songId = 9003L
        val track = DesktopLyricsTrack("song", "artist", "album", 180000L, songId)
        val japaneseTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body>
                <div>
                  <p begin="1s" end="3s" itunes:key="L1">ただ風が吹く</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val withBuiltInPron = TtmlSubtitleTrack.attachPronunciation(japaneseTtml, mapOf(0 to "builtin yomi"))!!
        val withBuiltInBoth = TtmlSubtitleTrack.attach(withBuiltInPron, mapOf(0 to "自带译文"))!!
        val tagged = TtmlAuxiliaryOrigins(translation = setOf("native"), pronunciation = setOf("native")).attach(withBuiltInBoth)

        AuxiliarySourcePreference.setTranslationSource(ctx, songId, AuxiliarySourcePreference.OFFLINE)
        AuxiliarySourcePreference.setPronunciationSource(ctx, songId, AuxiliarySourcePreference.AMPP)
        assertEquals("译文：机翻 · 发音：AM++", AuxiliarySourcePreference.summary(ctx, songId))

        var platformCalls = 0
        val offlineEnrich = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { platformCalls++; emptyList() },
            worker = Executor { it.run() },
            translateRows = { _, emit ->
                emit(org.json.JSONObject().put("id", 0).put("text", "只是风在吹"))
            },
        )
        val outSelfPron = offlineEnrich.enrichWithTrack(songId, AutoLyricsCandidate("APPLE_NATIVE", tagged), track)
        assertEquals(0, platformCalls)
        assertEquals("只是风在吹", TtmlSubtitleTrack.subtitleValues(outSelfPron.ttml)[0])
        assertEquals("builtin yomi", TtmlSubtitleTrack.subtitleValues(outSelfPron.ttml, true)[0])
        assertEquals(setOf("offline"), TtmlAuxiliaryOrigins.read(outSelfPron.ttml)!!.translation)

        val songIdOfflinePron = 9004L
        AuxiliarySourcePreference.setPronunciationSource(ctx, songIdOfflinePron, AuxiliarySourcePreference.OFFLINE)
        ctx.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
        val offlinePronEnrich = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { emptyList() },
            worker = Executor { it.run() },
        )
        val outDictPron = offlinePronEnrich.enrichWithTrack(
            songIdOfflinePron,
            AutoLyricsCandidate("APPLE_NATIVE", tagged),
            track.copy(appleMusicId = songIdOfflinePron),
        )
        val pronText = TtmlSubtitleTrack.subtitleValues(outDictPron.ttml, true)[0].orEmpty()
        assertTrue("Expected offline dictionary reading, got: $pronText", pronText.contains("tada"))
        assertEquals(setOf("dictionary"), TtmlAuxiliaryOrigins.read(outDictPron.ttml)!!.pronunciation)
    }

    @Test
    fun autoTogglePreservesAndRestoresManualMemoryAndDetectsEffectiveOrigins() {
        val ctx = context()
        val songId = 9005L

        // Initially no manual choice -> toggling auto OFF falls back to effective or SELF
        assertNull(AuxiliarySourcePreference.translationSource(ctx, songId))
        assertNull(AuxiliarySourcePreference.lastManualTranslationSource(ctx, songId))
        assertEquals(
            AuxiliarySourcePreference.NETEASE,
            AuxiliarySourcePreference.setAutoTranslation(ctx, songId, auto = false, fallbackEffective = AuxiliarySourcePreference.NETEASE),
        )
        assertEquals(AuxiliarySourcePreference.NETEASE, AuxiliarySourcePreference.translationSource(ctx, songId))
        assertEquals(AuxiliarySourcePreference.NETEASE, AuxiliarySourcePreference.lastManualTranslationSource(ctx, songId))

        // Choosing QQ manually updates memory; toggling auto ON clears active override but keeps memory
        AuxiliarySourcePreference.setTranslationSource(ctx, songId, AuxiliarySourcePreference.QQ)
        assertNull(AuxiliarySourcePreference.setAutoTranslation(ctx, songId, auto = true))
        assertNull(AuxiliarySourcePreference.translationSource(ctx, songId))
        assertEquals(AuxiliarySourcePreference.QQ, AuxiliarySourcePreference.lastManualTranslationSource(ctx, songId))

        // Toggling auto OFF restores QQ from manual memory
        assertEquals(
            AuxiliarySourcePreference.QQ,
            AuxiliarySourcePreference.setAutoTranslation(ctx, songId, auto = false, fallbackEffective = AuxiliarySourcePreference.AMPP),
        )
        assertEquals(AuxiliarySourcePreference.QQ, AuxiliarySourcePreference.translationSource(ctx, songId))

        // Pronunciation memory behaves identically
        AuxiliarySourcePreference.setPronunciationSource(ctx, songId, AuxiliarySourcePreference.NETEASE)
        assertNull(AuxiliarySourcePreference.setAutoPronunciation(ctx, songId, auto = true))
        assertNull(AuxiliarySourcePreference.pronunciationSource(ctx, songId))
        assertEquals(AuxiliarySourcePreference.NETEASE, AuxiliarySourcePreference.lastManualPronunciationSource(ctx, songId))
        assertEquals(
            AuxiliarySourcePreference.NETEASE,
            AuxiliarySourcePreference.setAutoPronunciation(ctx, songId, auto = false),
        )
        assertEquals(AuxiliarySourcePreference.NETEASE, AuxiliarySourcePreference.pronunciationSource(ctx, songId))

        // Effective source detection from TTML origins
        val base = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body><div><p begin="1s" end="3s" itunes:key="L1">君の声</p></div></body>
            </tt>
        """.trimIndent()
        assertNull(AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, songId, base))
        assertNull(AuxiliarySourcePreference.resolveEffectivePronunciationSource(ctx, songId, base))

        val qqTransAmppPron = TtmlAuxiliaryOrigins(
            translation = setOf(AuxiliarySourcePreference.QQ),
            pronunciation = setOf("native"),
        ).attach(
            TtmlSubtitleTrack.attachPronunciation(
                TtmlSubtitleTrack.attach(base, mapOf(0 to "QQ译文"))!!,
                mapOf(0 to "kimi no koe"),
            )!!,
        )
        assertEquals(AuxiliarySourcePreference.QQ, AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, songId, qqTransAmppPron))
        assertEquals(AuxiliarySourcePreference.AMPP, AuxiliarySourcePreference.resolveEffectivePronunciationSource(ctx, songId, qqTransAmppPron))

        val apiTransDictPron = TtmlAuxiliaryOrigins(
            translation = setOf("api"),
            pronunciation = setOf("dictionary"),
        ).attach(
            TtmlSubtitleTrack.attachPronunciation(
                TtmlSubtitleTrack.attach(base, mapOf(0 to "API译文"))!!,
                mapOf(0 to "kimi no koe"),
            )!!,
        )
        assertEquals(AuxiliarySourcePreference.API_SAVED, AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, songId, apiTransDictPron))
        assertEquals(AuxiliarySourcePreference.OFFLINE, AuxiliarySourcePreference.resolveEffectivePronunciationSource(ctx, songId, apiTransDictPron))
    }

    @Test
    fun platformOverrideForceAlignAndHistoryMemoryWorkWithLoadedLineCounts() {
        val ctx = context()
        val songId = 9006L
        val track = DesktopLyricsTrack("song", "artist", "album", 180000L, songId)
        val baseTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body>
                <div>
                  <p begin="1s" end="3s" itunes:key="L1">君の声</p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        // Platform override persistence & history in-memory fallback when disk cache limit is 0 MB
        LyricsCacheStorage.setLimitMb(ctx, 0)
        try {
            val neShifted = DirectLyricsRepository.Result(
                lyrics = "[00:04.200]君の(Variant)",
                translatedLyrics = "[00:04.200]强制网易云译文",
                source = "网易云音乐",
                recordId = "ne-9006",
                score = 45, // below default 50 cutoff; explicit recordId + forceAlign rescues it
            )
            TcrrryLyricsHistory.remember(ctx, songId, neShifted)
            assertTrue(TcrrryLyricsHistory.entries(ctx, songId).any { it.recordId == "ne-9006" })

            val ov = AuxiliarySourcePreference.PlatformAuxOverride(
                recordId = "ne-9006",
                offsetMs = 3_200L,
                forceAlign = true,
            )
            AuxiliarySourcePreference.setPlatformOverride(ctx, songId, AuxiliarySourcePreference.NETEASE, ov)
            assertEquals(ov, AuxiliarySourcePreference.platformOverride(ctx, songId, AuxiliarySourcePreference.NETEASE))
            AuxiliarySourcePreference.setTranslationSource(ctx, songId, AuxiliarySourcePreference.NETEASE)

            val enrichment = FallbackLyricsTranslation(
                context = ctx,
                platformLookup = { listOf(neShifted) },
                worker = Executor { it.run() },
            )
            val out = enrichment.enrichWithTrack(songId, AutoLyricsCandidate("APPLE_NATIVE", baseTtml), track)
            assertEquals("强制网易云译文", TtmlSubtitleTrack.subtitleValues(out.ttml)[0])
            val loadedTrans = AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, songId, isPronunciation = false, ttmlOverride = out.ttml)
            assertEquals(1, loadedTrans[AuxiliarySourcePreference.NETEASE])

            // Mixed offline origin reports exact offline count
            val mixed = TtmlAuxiliaryOrigins(
                translation = setOf("offline"),
                pronunciation = setOf("native"),
            ).attach(
                TtmlSubtitleTrack.attachPronunciation(out.ttml, mapOf(0 to "kimi no koe"), overwrite = true)!!,
            )
            assertEquals(1, AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, songId, isPronunciation = false, ttmlOverride = mixed)[AuxiliarySourcePreference.OFFLINE])
            assertEquals(1, AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, songId, isPronunciation = true, ttmlOverride = mixed)[AuxiliarySourcePreference.AMPP])
        } finally {
            LyricsCacheStorage.setLimitMb(ctx, LyricsCacheStorage.DEFAULT_MB)
        }
    }

    @Test
    fun autoPriorityStrictlyPrefersSelfThenPlatformThenApiThenOfflineAndRespectsCrossSourceToggle() {
        val ctx = context()
        val songId = 9007L
        val track = DesktopLyricsTrack("song", "artist", "album", 180000L, songId)
        ctx.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", true).commit()
        ctx.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit()
            .putString("mode", "offline").commit()

        val rawTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word" xml:lang="ja">
              <body>
                <div>
                  <p begin="1s" end="3s" itunes:key="L1">ただ風が吹く</p>
                  <p begin="4s" end="6s" itunes:key="L2">君の声</p>
                  <p begin="7s" end="9s" itunes:key="L3">夜の空</p>
                  <p begin="10s" end="12s" itunes:key="L4">遠くまで</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        // Built-in covers line 0 only.
        val withSelfTrans = TtmlSubtitleTrack.attach(rawTtml, mapOf(0 to "自带译文0"))!!
        val withSelfBoth = TtmlSubtitleTrack.attachPronunciation(withSelfTrans, mapOf(0 to "builtin0"))!!
        val baseTagged = TtmlAuxiliaryOrigins(translation = setOf("native"), pronunciation = setOf("native")).attach(withSelfBoth)

        // QQ covers lines 0 & 1 (line 0 must lose to 自带; line 1 must beat API & offline; line 1 pron must beat dictionary!).
        val qq = DirectLyricsRepository.Result(
            source = "QQ音乐",
            score = 100,
            lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
            translatedLyrics = "[00:01.000]QQ不得覆盖0\n[00:04.000]QQ译文1",
            romanizedLyrics = "[00:01.000]qq0\n[00:04.000]qq kimi no koe",
        )
        // Saved API covers lines 0, 1, 2 (lines 0 & 1 must lose to 自带 & QQ; line 2 must beat offline!).
        SavedSongTranslationStore.save(
            ctx,
            SavedSongTranslation(
                songId = songId,
                title = "song",
                artist = "artist",
                providerLabel = "Gemini",
                model = "gemini",
                updatedAtMs = 555L,
                entries = listOf(
                    SavedLine(0, "ただ風が吹く", "API不得覆盖0"),
                    SavedLine(1, "君の声", "API不得覆盖1"),
                    SavedLine(2, "夜の空", "API译文2"),
                ),
            ),
        )

        var platformCalls = 0
        val enrichment = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { platformCalls++; listOf(qq) },
            worker = Executor { it.run() },
            translateRows = { payload, emit ->
                val arr = org.json.JSONArray(payload)
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val idx = item.getInt("id")
                    emit(org.json.JSONObject().put("id", idx).put("text", "机翻$idx"))
                }
            },
        )
        assertTrue(AuxiliarySourcePreference.autoCrossSourceSupplement(ctx))
        enrichment.enrichWithTrack(songId, AutoLyricsCandidate("APPLE_NATIVE", baseTagged), track)
        val actual = enrichment.enrichWithTrack(songId, AutoLyricsCandidate("APPLE_NATIVE", baseTagged), track)
        assertEquals(1, platformCalls)

        val transMap = TtmlSubtitleTrack.subtitleValues(actual.ttml, pronunciation = false)
        assertEquals("自带译文0", transMap[0])
        assertEquals("QQ译文1", transMap[1])
        assertEquals("API译文2", transMap[2])
        assertEquals("机翻3", transMap[3])

        val pronMap = TtmlSubtitleTrack.subtitleValues(actual.ttml, pronunciation = true)
        assertEquals("builtin0", pronMap[0])
        assertEquals("qq kimi no koe", pronMap[1])
        assertTrue("Expected offline dictionary fallback on line 2, got: ${pronMap[2]}", !pronMap[2].isNullOrBlank())

        // Effective resolution picks AM++ first when built-in origin exists, and QQ before API when no built-in
        assertEquals(AuxiliarySourcePreference.AMPP, AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, songId, actual.ttml))
        val qqPlusApiOnly = TtmlAuxiliaryOrigins(translation = setOf("QQ音乐", "api", "offline")).attach(actual.ttml)
        assertEquals(AuxiliarySourcePreference.QQ, AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, songId, qqPlusApiOnly))

        // Turning OFF 自动用其他源补齐 disables platform cross-source in Auto mode cleanly
        val songIdOff = 9008L
        AuxiliarySourcePreference.setAutoCrossSourceSupplement(ctx, false)
        var callsWhenDisabled = 0
        val offEnrich = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { callsWhenDisabled++; listOf(qq) },
            worker = Executor { it.run() },
            translateRows = { _, emit ->
                emit(org.json.JSONObject().put("id", 1).put("text", "关闭跨源机翻1"))
            },
        )
        val outDisabled = offEnrich.enrichWithTrack(
            songIdOff,
            AutoLyricsCandidate("APPLE_NATIVE", baseTagged),
            track.copy(appleMusicId = songIdOff),
        )
        assertEquals(0, callsWhenDisabled)
        assertEquals("自带译文0", TtmlSubtitleTrack.subtitleValues(outDisabled.ttml)[0])
        assertEquals("关闭跨源机翻1", TtmlSubtitleTrack.subtitleValues(outDisabled.ttml)[1])
        AuxiliarySourcePreference.setAutoCrossSourceSupplement(ctx, true)

        // 网易云音乐 without translation/pronunciation in DesktopLyricsSource uses cached QQ before offline in Auto mode
        val desktopSongId = 9009L
        val neteaseNoAux = DirectLyricsRepository.Result(
            source = "网易云音乐",
            recordId = "ne-9009",
            title = "song",
            artist = "artist",
            score = 95,
            lyrics = "[00:01.000]君の声\n[00:04.000]夜の空",
        )
        val qqHistory = DirectLyricsRepository.Result(
            source = "QQ音乐",
            recordId = "qq-9009",
            title = "song",
            artist = "artist",
            score = 95,
            lyrics = "[00:01.000]君の声\n[00:04.000]夜の空",
            translatedLyrics = "[00:01.000]QQ跨源译文0\n[00:04.000]QQ跨源译文1",
            romanizedLyrics = "[00:01.000]qq kimi\n[00:04.000]qq yoru",
        )
        TcrrryLyricsHistory.remember(ctx, desktopSongId, neteaseNoAux)
        TcrrryLyricsHistory.remember(ctx, desktopSongId, qqHistory)
        CurrentLyricsSourceStatus.selectSource(ctx, desktopSongId, "网易云音乐")
        val desktopOut = DesktopLyricsSource(ctx).fetch(
            DesktopLyricsTrack("song", "artist", "album", 180_000L, desktopSongId),
        )
        assertNotNull(desktopOut)
        assertEquals(
            mapOf(0 to "QQ跨源译文0", 1 to "QQ跨源译文1"),
            TtmlSubtitleTrack.subtitleValues(desktopOut!!.ttml, pronunciation = false),
        )
        assertEquals(
            mapOf(0 to "qq kimi", 1 to "qq yoru"),
            TtmlSubtitleTrack.subtitleValues(desktopOut.ttml, pronunciation = true),
        )
        assertEquals(AuxiliarySourcePreference.QQ, AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, desktopSongId, desktopOut.ttml))

        // 酷狗音乐 sits at the exact same platform tier as QQ/网易云: loses to 自带, beats API & 机翻
        val kgSongId = 9010L
        val kg = DirectLyricsRepository.Result(
            source = "酷狗音乐",
            recordId = "kg-9010",
            score = 100,
            lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
            translatedLyrics = "[00:01.000]酷狗不得覆盖0\n[00:04.000]酷狗译文1",
            romanizedLyrics = "[00:01.000]kg0\n[00:04.000]kg kimi no koe",
        )
        val kgEnrich = FallbackLyricsTranslation(
            context = ctx,
            platformLookup = { listOf(kg) },
            worker = Executor { it.run() },
            translateRows = { _, emit ->
                emit(org.json.JSONObject().put("id", 2).put("text", "酷狗测试机翻2"))
            },
        )
        val kgTrack = track.copy(appleMusicId = kgSongId)
        kgEnrich.enrichWithTrack(kgSongId, AutoLyricsCandidate("APPLE_NATIVE", baseTagged), kgTrack)
        val kgActual = kgEnrich.enrichWithTrack(kgSongId, AutoLyricsCandidate("APPLE_NATIVE", baseTagged), kgTrack)
        val kgTrans = TtmlSubtitleTrack.subtitleValues(kgActual.ttml, pronunciation = false)
        assertEquals("自带译文0", kgTrans[0])
        assertEquals("酷狗译文1", kgTrans[1])
        assertEquals("酷狗测试机翻2", kgTrans[2])
        assertEquals("kg kimi no koe", TtmlSubtitleTrack.subtitleValues(kgActual.ttml, true)[1])
        assertTrue(TtmlAuxiliaryOrigins.read(kgActual.ttml)!!.translation.contains(AuxiliarySourcePreference.KUGOU))
        assertTrue(TtmlAuxiliaryOrigins.read(kgActual.ttml)!!.pronunciation.contains(AuxiliarySourcePreference.KUGOU))
    }

    @Test
    fun thirdPartyPrimaryLyricsKeepTrueOriginAndNeverFabricatePhantomAmppLine() {
        val ctx = context()

        // 1. QQ primary lyrics with QQ's own translation -> resolves to QQ音乐 (NOT AM++), and AM++ has null count
        val qqSongId = 9011L
        val qqOwn = DirectLyricsRepository.Result(
            source = "QQ音乐",
            recordId = "qq-9011",
            title = "song",
            artist = "artist",
            score = 98,
            lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
            translatedLyrics = "[00:01.000]只是风在吹\n[00:04.000]你的声音",
        )
        TcrrryLyricsHistory.remember(ctx, qqSongId, qqOwn)
        CurrentLyricsSourceStatus.selectSource(ctx, qqSongId, "QQ音乐")
        val qqOut = DesktopLyricsSource(ctx).fetch(
            DesktopLyricsTrack("song", "artist", "album", 180_000L, qqSongId),
        )!!
        assertEquals(
            AuxiliarySourcePreference.QQ,
            AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, qqSongId, qqOut.ttml),
        )
        val qqCounts = AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, qqSongId, isPronunciation = false, ttmlOverride = qqOut.ttml)
        assertEquals(2, qqCounts[AuxiliarySourcePreference.QQ])
        assertNull(qqCounts[AuxiliarySourcePreference.AMPP])

        // 2. QQ primary lyrics with 0 own translation + machine translation -> resolves to OFFLINE, never phantom AM++ 1 句 or QQ 1 句
        val qqNoOwnId = 9012L
        ctx.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit()
            .putString("mode", "offline").commit()
        val qqNoOwn = DirectLyricsRepository.Result(
            source = "QQ音乐",
            recordId = "qq-9012",
            title = "song",
            artist = "artist",
            score = 98,
            lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
        )
        TcrrryLyricsHistory.remember(ctx, qqNoOwnId, qqNoOwn)
        CurrentLyricsSourceStatus.selectSource(ctx, qqNoOwnId, "QQ音乐")
        AuxiliarySourcePreference.setTranslationSource(ctx, qqNoOwnId, AuxiliarySourcePreference.OFFLINE)
        val offlineSupplemented = DirectLyricsRepository.Result(
            source = "QQ音乐",
            recordId = "qq-9012",
            title = "song",
            artist = "artist",
            score = 98,
            lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
            translatedLyrics = "[00:01.000]机翻一句\n[00:04.000]机翻二句",
            supplementalTranslationStarts = setOf(1_000L, 4_000L),
        )
        val qqNoOwnDoc = com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter.convert(offlineSupplemented)!!
        val qqNoOwnMixedOrigins = TtmlAuxiliaryOrigins(translation = setOf("offline"), pronunciation = emptySet()).attach(qqNoOwnDoc)
        AuxiliaryLoadDiagnostics.recordOriginLineCounts(qqNoOwnId, isPronunciation = false, mapOf(AuxiliarySourcePreference.OFFLINE to 2))
        assertEquals(
            AuxiliarySourcePreference.OFFLINE,
            AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, qqNoOwnId, qqNoOwnMixedOrigins),
        )
        val noPhantomCounts = AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, qqNoOwnId, isPronunciation = false, ttmlOverride = qqNoOwnMixedOrigins)
        assertEquals(2, noPhantomCounts[AuxiliarySourcePreference.OFFLINE])
        assertNull(noPhantomCounts[AuxiliarySourcePreference.AMPP])
        assertNull(noPhantomCounts[AuxiliarySourcePreference.QQ])
        // Even if multiple origin tags were present on a doc, loadedLineCounts must never manufacture coerceAtLeast(1)
        val twoTagOfflineOnly = TtmlAuxiliaryOrigins(translation = setOf("QQ音乐", "offline")).attach(qqNoOwnDoc)
        AuxiliaryLoadDiagnostics.recordMachineTranslation(qqNoOwnId, mode = "offline", added = 2)
        val noCoerceCounts = AuxiliaryLoadDiagnostics.loadedLineCounts(ctx, qqNoOwnId, isPronunciation = false, ttmlOverride = twoTagOfflineOnly)
        assertNull(noCoerceCounts[AuxiliarySourcePreference.QQ])
        assertNull(noCoerceCounts[AuxiliarySourcePreference.AMPP])

        // 3. QQ primary lyrics + manual AM++ selection -> aligns translation from CurrentLyricsSourceStatus.hostDocumentsProvider
        val qqAmppId = 9013L
        val prevHostDocs = CurrentLyricsSourceStatus.hostDocumentsProvider
        val amppHostTtml = """
            <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word" xml:lang="ja">
              <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations><translation type="subtitle" xml:lang="zh-Hans">
                  <text for="L1">AM++宿主译文0</text>
                  <text for="L2">AM++宿主译文1</text>
                </translation></translations>
              </iTunesMetadata></metadata></head>
              <body><div>
                <p begin="1s" end="3s" itunes:key="L1">ただ風が吹く</p>
                <p begin="4s" end="6s" itunes:key="L2">君の声</p>
              </div></body>
            </tt>
        """.trimIndent()
        CurrentLyricsSourceStatus.hostDocumentsProvider = { id ->
            if (id == qqAmppId) listOf(amppHostTtml) else emptyList()
        }
        try {
            val qqSource = DirectLyricsRepository.Result(
                source = "QQ音乐",
                recordId = "qq-9013",
                title = "song",
                artist = "artist",
                score = 98,
                lyrics = "[00:01.000]ただ風が吹く\n[00:04.000]君の声",
                translatedLyrics = "[00:01.000]QQ原译文0\n[00:04.000]QQ原译文1",
            )
            TcrrryLyricsHistory.remember(ctx, qqAmppId, qqSource)
            CurrentLyricsSourceStatus.selectSource(ctx, qqAmppId, "QQ音乐")
            AuxiliarySourcePreference.setTranslationSource(ctx, qqAmppId, AuxiliarySourcePreference.AMPP)
            val amppAlignedOut = DesktopLyricsSource(ctx).fetch(
                DesktopLyricsTrack("song", "artist", "album", 180_000L, qqAmppId),
            )!!
            assertEquals(
                mapOf(0 to "AM++宿主译文0", 1 to "AM++宿主译文1"),
                TtmlSubtitleTrack.subtitleValues(amppAlignedOut.ttml, pronunciation = false),
            )
            assertEquals(
                AuxiliarySourcePreference.AMPP,
                AuxiliarySourcePreference.resolveEffectiveTranslationSource(ctx, qqAmppId, amppAlignedOut.ttml),
            )
        } finally {
            CurrentLyricsSourceStatus.hostDocumentsProvider = prevHostDocs
        }

        // 4. Legacy "self" preference value safely resolves to null (Auto)
        val legacySongId = 9014L
        ctx.pluginPreferences("ampp-current-lyrics-source", Context.MODE_PRIVATE).edit()
            .putString("aux_trans_$legacySongId", "self")
            .putString("aux_pron_$legacySongId", "self")
            .commit()
        assertNull(AuxiliarySourcePreference.translationSource(ctx, legacySongId))
        assertNull(AuxiliarySourcePreference.pronunciationSource(ctx, legacySongId))
        assertFalse(AuxiliarySourcePreference.AMPP == "self")
    }
}
