package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class CrossSourceAuxiliaryTest {
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }
    private val primary = "<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body><div><p begin=\"1s\" end=\"3s\" itunes:key=\"L1\">君の声</p></div></body></tt>"
    private val source = DirectLyricsRepository.Result(lyrics = "[00:01.000]君の声", translatedLyrics = "[00:01.000]你的声音",
        romanizedLyrics = "[00:01.000]kimi no koe", source = "QQ音乐")
    @Test fun sourceChangesAndRestartsPreserveAlignedAuxiliaryAndPreviousDocument() {
        val directory = java.nio.file.Files.createTempDirectory("lyric-history").toFile()
        try {
            val cache = FileAutoLyricsCache(directory)
            val translated = AutoLyricsCachePolicy.stampSource(CrossSourceAuxiliary.enrich(primary, source), "desktop-lyrics:网易云音乐")
            assertTrue(cache.write(777, translated))
            val newBody = primary.replace("L1", "native1")
            val native = AutoLyricsCachePolicy.stampSource(newBody, "APPLE_NATIVE")
            assertTrue(cache.write(777, native))
            val restarted = FileAutoLyricsCache(directory)
            val restored = restarted.enrichFromHistory(777, native)
            assertEquals("你的声音", TtmlSubtitleTrack.subtitleValues(restored)[0])
            assertEquals("kimi no koe", TtmlSubtitleTrack.subtitleValues(restored, true)[0])
            assertEquals(native.substringAfter("<body>"), restored.substringAfter("<body>"))
            assertEquals("APPLE_NATIVE", AutoLyricsCachePolicy.readSource(restored))
            assertEquals(translated, java.io.File(directory, "history_777_previous.ttml").readText())
            assertEquals(native.replace("君の声", "別の声"),
                restarted.enrichFromHistory(777, native.replace("君の声", "別の声")))
            assertTrue(restarted.delete(777))
            assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("history_777_") })
        } finally { directory.deleteRecursively() }
    }

    @Test fun nativeWordRowsWithoutParagraphStartStillReceiveOfflineReadings() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        val raw="""<tt xmlns:itunes="urn" itunes:timing="Word"><body><div><p itunes:key="L1"><span begin="1s" end="2s">君の声</span></p></div></body></tt>"""
        val filled=CrossSourceAuxiliary.dictionary(context,777,raw)
        assertEquals("kimi no koe",TtmlSubtitleTrack.subtitleValues(filled,true)[0])
        assertEquals(raw.substringAfter("<body>"),filled.substringAfter("<body>"))
    }
    @Test fun untimedRowsDoNotShiftDictionaryReadingsAndXmlEntitiesAreDecoded() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        val raw="""<tt xmlns:itunes="urn"><body><div><p itunes:key="intro">♪</p><p begin="1s" end="3s" itunes:key="L1">&#x541B;の声</p></div></body></tt>"""
        val filled=CrossSourceAuxiliary.dictionary(context,777,raw)
        assertEquals(mapOf(1 to "kimi no koe"),TtmlSubtitleTrack.subtitleValues(filled,true))
        assertEquals(raw.substringAfter("<body>"),filled.substringAfter("<body>"))
    }
    @Test fun exactLineGetsAuxiliaryButKeepsNativeBodyAndTiming() {
        val merged = CrossSourceAuxiliary.enrich(primary, source)
        assertTrue(merged.contains("你的声音")); assertTrue(merged.contains("kimi no koe"))
        assertTrue(merged.contains(primary.substringAfter("<body>")))
        assertTrue(merged.contains("itunes:timing=\"Line\""))
    }
    @Test fun wrongTextOrTimeNeverMerges() {
        assertEquals(primary, CrossSourceAuxiliary.enrich(primary, source.copy(lyrics = "[00:01.000]他の声")))
        assertEquals(primary, CrossSourceAuxiliary.enrich(primary, source.copy(lyrics = "[00:10.000]君の声")))
    }
    @Test fun repeatedRefrainIsAmbiguousAndExistingTrackWins() {
        val repeated = primary.replace("</div>", "<p begin=\"1.5s\" end=\"5s\">君の声</p></div>")
        assertEquals(repeated, CrossSourceAuxiliary.enrich(repeated, source))
        val originalSubtitle = requireNotNull(TtmlSubtitleTrack.attach(primary, mapOf(0 to "已有翻译")))
        val merged = CrossSourceAuxiliary.enrich(originalSubtitle, source)
        assertTrue(merged.contains("已有翻译")); assertFalse(merged.contains("你的声音"))
    }
    @Test fun separatedChorusesReceiveTheirOwnTranslationWithoutReplacingNativeWords() {
        val native = primary.replace("itunes:timing=\"Line\"", "itunes:timing=\"Word\"")
            .replace(">君の声</p>", "><span begin=\"1s\" end=\"2s\">君の</span><span begin=\"2s\" end=\"3s\">声</span></p>")
            .replace("</div>", "<p begin=\"20s\" end=\"22s\" itunes:key=\"L2\">君の声</p></div>")
        val merged = CrossSourceAuxiliary.enrich(native, source.copy(
            lyrics = "[00:01.000]君の声\n[00:20.000]君の声",
            translatedLyrics = "[00:01.000]你的声音\n[00:20.000]再次听见你的声音"))
        assertEquals(mapOf(0 to "你的声音", 1 to "再次听见你的声音"), TtmlSubtitleTrack.subtitleValues(merged))
        assertTrue(merged.contains(native.substringAfter("<body>")))
        assertTrue(TtmlTimingPolicy.isWord(merged))
    }
    @Test fun crossingLineOrderIsRejected() {
        val native = primary.replace("君の声", "星の光").replace("</div>", "<p begin=\"2s\" end=\"3s\">君の声</p></div>")
        val reversed = source.copy(lyrics = "[00:01.000]君の声\n[00:02.000]星の光",
            translatedLyrics = "[00:01.000]你的声音\n[00:02.000]星星的光", romanizedLyrics = "")
        assertEquals(native, CrossSourceAuxiliary.enrich(native, reversed))
    }
    @Test fun partialAuxiliaryTrackFillsOnlyItsMissingRows() {
        val two = primary.replace("</div>", "<p begin=\"4s\" end=\"6s\" itunes:key=\"L2\">星の光</p></div>")
        val existing = requireNotNull(TtmlSubtitleTrack.attach(two, mapOf(0 to "原生译文")))
        val filled = requireNotNull(TtmlSubtitleTrack.attach(existing, mapOf(0 to "不得替换", 1 to "星星的光")))
        assertTrue(filled.contains("原生译文")); assertTrue(filled.contains("星星的光")); assertFalse(filled.contains("不得替换"))
        assertEquals(mapOf(0 to "原生译文", 1 to "星星的光"), TtmlSubtitleTrack.subtitleValues(filled))
        val reading = requireNotNull(TtmlSubtitleTrack.attachPronunciation(filled, mapOf(0 to "kimi no koe")))
        val complete = requireNotNull(TtmlSubtitleTrack.attachPronunciation(reading, mapOf(0 to "wrong", 1 to "hoshi no hikari")))
        assertTrue(complete.contains("kimi no koe")); assertTrue(complete.contains("hoshi no hikari")); assertFalse(complete.contains("wrong"))
        assertTrue(complete.contains(two.substringAfter("<body>")))
    }
    @Test fun selfClosingEmptySubtitleIsFilledWithoutDuplicateKey() {
        val two = primary.replace("</div>", "<p begin=\"4s\" end=\"6s\" itunes:key=\"L2\">星の光</p></div>")
        val existing = requireNotNull(TtmlSubtitleTrack.attach(two, mapOf(0 to "原生译文")))
            .replace("<text for=\"L2\"> </text>", "<text for=\"L2\"/>")
        val filled = requireNotNull(TtmlSubtitleTrack.attach(existing, mapOf(1 to "星星的光")))
        assertEquals(1, Regex("<text for=\"L2\"").findAll(filled).count())
        assertEquals("星星的光", TtmlSubtitleTrack.subtitleValues(filled)[1])
    }
    @Test fun offlineCantoneseDoesNotReplaceExistingPlatformPronunciationOrTimedBody() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        com.tcrrry.lyrics.plugin.PluginStorage.run {
            context.pluginPreferences("japanese_pronunciation",0).edit().putBoolean("cantonese_777",true).commit()
        }
        val native="<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body><div><p begin=\"1s\" end=\"3s\" itunes:key=\"L1\"><span begin=\"1s\" end=\"2s\">你</span><span begin=\"2s\" end=\"3s\">好</span></p></div></body></tt>"
        val existing=requireNotNull(TtmlSubtitleTrack.attachPronunciation(native,mapOf(0 to "nei5 hou2")))
        val filled=CrossSourceAuxiliary.dictionary(context,777,existing)
        assertEquals(mapOf(0 to "nei5 hou2"),TtmlSubtitleTrack.subtitleValues(filled,true))
        assertEquals(existing.substringAfter("<body>"),filled.substringAfter("<body>"))
    }

    @Test fun completeCantoneseTrackSurvivesDictionaryEnrichmentAndNativeLookup() {
        val fixture=System.getProperty("cantoneseFixture")
        org.junit.Assume.assumeNotNull(fixture)
        val entries=org.json.JSONArray(java.io.File(fixture!!).readText())
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        com.tcrrry.lyrics.plugin.PluginStorage.run {
            context.pluginPreferences("japanese_pronunciation",0).edit().putBoolean("cantonese_777",true).commit()
        }
        fun stamp(ms:Long)=java.lang.String.format(java.util.Locale.US,"%d:%02d.%03d",ms/60000,ms/1000%60,ms%1000)
        val traditional=android.icu.text.Transliterator.getInstance("Simplified-Traditional")
        val text=(0 until entries.length()).map { traditional.transliterate(entries.getJSONObject(it).getString("text")) }
        val primary=buildString {
            append("<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body><div>")
            text.forEachIndexed { i,value ->
                val row=entries.getJSONObject(i);val start=row.getLong("start")
                append("<p begin=\"${stamp(start)}\" end=\"${stamp(start+row.getLong("duration"))}\" itunes:key=\"L$i\">$value</p>")
            }
            append("</div></body></tt>")
        }
        val filled=CrossSourceAuxiliary.dictionary(context,777,primary)
        val values=TtmlSubtitleTrack.subtitleValues(filled,true)
        val expected=text.indices.filter { text[it].any { c -> c in '\u4e00'..'\u9fff' } }
        assertEquals("pronunciation row coverage",expected.size,expected.count { !values[it].isNullOrBlank() })
        val lookup=NativeSubtitleLookup(filled)
        val displayed=text.map(com.tcrrry.lyrics.engine.lyrics.ChineseTextKey::of)
        assertEquals("native row lookup coverage after simplified display",expected.size,expected.count { !lookup.forOriginal(displayed[it])?.pronunciation.isNullOrBlank() })
        assertEquals(primary.substringAfter("<body>"),filled.substringAfter("<body>"))
        fun lrc(i:Int,value:String):String {
            val start=entries.getJSONObject(i).getLong("start")
            return java.lang.String.format(java.util.Locale.US,"[%02d:%02d.%03d]%s",start/60000,start/1000%60,start%1000,value)
        }
        val qq=DirectLyricsRepository.Result(source="QQ音乐",
            lyrics=displayed.mapIndexed { i,value -> lrc(i,value) }.joinToString("\n"),
            romanizedLyrics=displayed.indices.map { i -> lrc(i,entries.getJSONObject(i).optString("reading")) }.joinToString("\n"))
        val qqTrack=CrossSourceAuxiliary.enrich(primary,qq)
        val qqLookup=NativeSubtitleLookup(qqTrack)
        val qqRows=displayed.indices.filter { i -> entries.getJSONObject(i).optString("reading").matches(Regex("[A-Za-z ]+")) }
        assertEquals(40,qqRows.size)
        assertEquals("full QQ track native lookup coverage",40,qqRows.count { !qqLookup.forOriginal(displayed[it])?.pronunciation.isNullOrBlank() })
        assertEquals("full QQ track character alignment coverage",40,qqRows.count {
            com.tcrrry.lyrics.engine.lyrics.JapaneseRubyAlignment.align(displayed[it],qqLookup.forOriginal(displayed[it])!!.pronunciation!!)!=null
        })
    }

    @Test fun qqCantoneseMergesAcrossHanVariantsAndAlignsWithoutOfflineOptIn() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        com.tcrrry.lyrics.plugin.PluginStorage.run {
            context.pluginPreferences("japanese_pronunciation",0).edit().putBoolean("cantonese_777",false).commit()
        }
        val originals=listOf("難離難捨想抱緊些","茫茫人生好像荒野","常情如此不可推卸","任世間再冷酷想起這單車")
        val displayed=listOf("难离难舍想抱紧些","茫茫人生好像荒野","常情如此不可推卸","任世间再冷酷想起这单车")
        val readings=listOf("naan lei naan se soeng pou gan se","mong mong yan sang hou zoeng fong ye","soeng cing yu ci ba ho tui se","yam sai gaan zoi laang huk soeng hei ze daan ce")
        val primary="<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body><div>"+originals.mapIndexed { i,text ->
            "<p begin=\"${i*5+1}s\" end=\"${i*5+4}s\" itunes:key=\"L$i\">$text</p>"
        }.joinToString("")+"</div></body></tt>"
        val source=DirectLyricsRepository.Result(source="QQ音乐",
            lyrics=displayed.mapIndexed { i,text -> "[00:${(i*5+1).toString().padStart(2,'0')}]$text" }.joinToString("\n"),
            romanizedLyrics=readings.mapIndexed { i,text -> "[00:${(i*5+1).toString().padStart(2,'0')}]$text" }.joinToString("\n"))
        val merged=CrossSourceAuxiliary.enrich(primary,source)
        assertEquals(4,TtmlSubtitleTrack.subtitleValues(merged,true).values.count { it.isNotBlank() })
        val lookup=NativeSubtitleLookup(merged)
        displayed.forEachIndexed { i,text ->
            assertEquals(readings[i],lookup.forOriginal(text)!!.pronunciation)
            assertEquals(text.length,com.tcrrry.lyrics.engine.lyrics.JapaneseRubyAlignment.align(text,readings[i])!!.units.size)
        }
        assertEquals(primary.substringAfter("<body>"),merged.substringAfter("<body>"))
    }

    @Test fun mixedEnglishCantoneseSourceRegistersReadingEvenWhenPrimaryIsAppleNative() {
        val original="Where did you go 數數多久不碰到"
        val reading="Where did you go sou sou do gau ba pung dou"
        val primary="<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body><div><p begin=\"1s\" end=\"4s\" itunes:key=\"L1\">$original</p><p begin=\"5s\" end=\"8s\" itunes:key=\"L2\">Whoa whoa</p></div></body></tt>"
        val source=DirectLyricsRepository.Result(source="QQ音乐",lyrics="[00:01]$original\n[00:05]Whoa whoa",
            romanizedLyrics="[00:01]$reading\n[00:05]Whoa whoa")
        val merged=CrossSourceAuxiliary.enrich(primary,source)
        assertEquals(primary.substringAfter("<body>"),merged.substringAfter("<body>"))
        val tracks=NativeSubtitleLookup(merged)
        val units=requireNotNull(com.tcrrry.lyrics.engine.lyrics.JapaneseRubyAlignment.align(original,tracks.forOriginal(original)!!.pronunciation!!))
        assertTrue(units.perCharacter);assertEquals(11,units.units.size)
        // Cache replay retains provider provenance even without a platform primary marker.
        val cached=TtmlAuxiliaryOrigins(pronunciation=setOf("QQ音乐")).attach(merged)
        val pointer=Any();NativeLyricsPronunciationSubtitle.remember(pointer,cached)
        assertTrue(NativeLyricsPronunciationSubtitle.isManaged(pointer))
        assertEquals(reading,NativeLyricsPronunciationSubtitle.lineSubtitles(pointer,original)!!.pronunciation)
    }

    @Test fun explicitJapaneseKanjiDocumentNeverUsesCantoneseProviderColumns() {
        val japanese="<tt xml:lang=\"ja\" xmlns:itunes=\"urn\"><body><div><p begin=\"1s\" end=\"3s\" itunes:key=\"L1\">桜</p></div></body></tt>"
        val platform=DirectLyricsRepository.Result(source="QQ音乐",lyrics="[00:01]桜",romanizedLyrics="[00:01]sakura")
        val merged=CrossSourceAuxiliary.enrich(japanese,platform)
        val pointer=Any()
        NativeLyricsPronunciationSubtitle.remember(pointer,TtmlAuxiliaryOrigins(pronunciation=setOf("QQ音乐")).attach(merged))
        val aligned=requireNotNull(com.tcrrry.lyrics.engine.lyrics.JapaneseRubyAlignment.align("桜","sakura"))
        assertFalse(aligned.perCharacter)
    }

    @Test fun autoOffsetAndForceAlignRescueShiftedAndVariantPlatformTracks() {
        val primaryDoc = buildString {
            append("<tt xmlns:itunes=\"urn\" itunes:timing=\"Line\"><body><div>")
            val rows = listOf(1000L to "First line here", 4000L to "Second line here", 7000L to "Third line here", 10000L to "Fourth line here", 13000L to "Fifth line here")
            rows.forEachIndexed { idx, (ms, text) ->
                append("<p begin=\"${ms}ms\" end=\"${ms + 2000}ms\" itunes:key=\"L$idx\">$text</p>")
            }
            append("</div></body></tt>")
        }
        val shiftedResult = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = "[00:03.200]First line here\n[00:06.200]Second line here\n[00:09.200]Third line here\n[00:12.200]Fourth line here\n[00:15.200]Fifth line here",
            translatedLyrics = "[00:03.200]第一句\n[00:06.200]第二句\n[00:09.200]第三句\n[00:12.200]第四句\n[00:15.200]第五句",
        )
        val analysis = CrossSourceAuxiliary.analyzeAlignment(primaryDoc, shiftedResult)
        assertEquals(0, analysis.directMatched)
        assertEquals(2200L, analysis.autoShiftMs)
        assertEquals(5, analysis.shiftedMatched)

        val autoMerged = CrossSourceAuxiliary.enrich(primaryDoc, shiftedResult)
        assertEquals(mapOf(0 to "第一句", 1 to "第二句", 2 to "第三句", 3 to "第四句", 4 to "第五句"), TtmlSubtitleTrack.subtitleValues(autoMerged))

        // Variant wording + non-uniform jitter requires forceAlign=true.
        val variantResult = DirectLyricsRepository.Result(
            source = "QQ音乐",
            lyrics = "[00:03.900]First line (Intro)\n[00:07.100]Second line!\n[00:10.500]3rd line\n[00:13.200]Fourth line here\n[00:16.400]Fifth line extra",
            translatedLyrics = "[00:03.900]强制一\n[00:07.100]强制二\n[00:10.500]强制三\n[00:13.200]强制四\n[00:16.400]强制五",
        )
        assertEquals(primaryDoc, CrossSourceAuxiliary.enrich(primaryDoc, variantResult))
        val forced = CrossSourceAuxiliary.enrich(primaryDoc, variantResult, manualOffsetMs = 3000L, forceAlign = true)
        assertEquals(5, TtmlSubtitleTrack.subtitleValues(forced).size)
        assertEquals("强制一", TtmlSubtitleTrack.subtitleValues(forced)[0])
        assertEquals("强制五", TtmlSubtitleTrack.subtitleValues(forced)[4])
    }

    @Test fun autoFineTuningHandlesCaseBackgroundVocalsAndProgressiveDrift() {
        val primaryLines = listOf(
            "I Love You",
            "Walking down the street!",
            "君の声 <span ttm:role=\"x-bg\"><span begin=\"7.5s\" end=\"8.5s\">(ooh)</span></span>",
            "Hold me tight now",
            "星空の下で",
            "Never gonna let you go",
            "夜が明けるまで",
            "Dreaming in the rain",
            "風が吹くまま",
            "Stay With Me Tonight",
            "Silent whispers call",
            "君と見た夢",
            "Racing through the dark",
            "声を聞かせて",
            "Running to the light",
            "涙を拭いて",
            "Always by your side",
            "明日へ向かう",
            "One more last goodbye",
            "ありがとういつも",
        )
        val platformLines = listOf(
            "i love you",
            "Walking down the street",
            "君の声",
            "Hold me tight now?",
            "星空の下で",
            "Never gonna let you go!",
            "夜が明けるまで",
            "dreaming in the rain",
            "風が吹くまま",
            "stay with me tonight",
            "Silent whispers call...",
            "君とみた夢", // hiragana vs kanji small gap 1-to-1 rescue
            "Racing through the dark",
            "声を聞かせて",
            "running to the light",
            "涙を拭いて!",
            "Always by your side (Chorus)",
            "明日へ向かう",
            "one more last goodbye",
            "ありがとう いつも",
        )
        val primaryDoc = buildString {
            append("<tt xmlns:itunes=\"urn\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" itunes:timing=\"Word\"><body><div>")
            primaryLines.forEachIndexed { idx, html ->
                val startMs = (idx + 1) * 3_000L
                append("<p begin=\"${startMs}ms\" end=\"${startMs + 2_200L}ms\" itunes:key=\"L$idx\">$html</p>")
            }
            append("</div></body></tt>")
        }
        fun fmt(ms: Long) = String.format(java.util.Locale.US, "[%02d:%02d.%03d]", ms / 60_000, ms / 1000 % 60, ms % 1000)
        // Progressive section drift: +0.8s in lines 0..6, +1.8s in lines 7..13, +2.7s in lines 14..19
        val shiftedLyrics = StringBuilder()
        val shiftedTrans = StringBuilder()
        val shiftedPron = StringBuilder()
        platformLines.forEachIndexed { idx, text ->
            val drift = when {
                idx < 7 -> 800L
                idx < 14 -> 1_800L
                else -> 2_700L
            }
            val stamp = fmt((idx + 1) * 3_000L + drift)
            shiftedLyrics.append(stamp).append(text).append('\n')
            shiftedTrans.append(stamp).append("译文${idx + 1}").append('\n')
            shiftedPron.append(stamp).append("yomi${idx + 1}").append('\n')
        }
        val platformSource = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = shiftedLyrics.toString().trim(),
            translatedLyrics = shiftedTrans.toString().trim(),
            romanizedLyrics = shiftedPron.toString().trim(),
        )

        val enriched = CrossSourceAuxiliary.enrich(primaryDoc, platformSource)
        val gotTrans = TtmlSubtitleTrack.subtitleValues(enriched)
        val gotPron = TtmlSubtitleTrack.subtitleValues(enriched, true)
        val japaneseIndices = setOf(2, 4, 6, 8, 11, 13, 15, 17, 19)
        assertEquals("Expected all 20 drifted/mixed-case lines aligned, got keys=${gotTrans.keys}", 20, gotTrans.size)
        assertEquals(japaneseIndices.size, gotPron.size)
        for (i in 0 until 20) {
            assertEquals("译文${i + 1}", gotTrans[i])
            if (i in japaneseIndices) {
                assertEquals("yomi${i + 1}", gotPron[i])
            }
        }
    }

    @Test fun mergedPlatformLineAndMergedPronunciationNeverOverwriteSplitHostLines() {
        val primaryDoc = buildString {
            append("<tt xmlns:itunes=\"urn\" itunes:timing=\"Word\"><body><div>")
            append("<p begin=\"58000ms\" end=\"60000ms\" itunes:key=\"L1\">君の声</p>")
            append("<p begin=\"63140ms\" end=\"65200ms\" itunes:key=\"L2\">言葉は blah blah blah</p>")
            append("<p begin=\"65380ms\" end=\"68000ms\" itunes:key=\"L3\">器用なのは 口先だけ？</p>")
            append("<p begin=\"70000ms\" end=\"72000ms\" itunes:key=\"L4\">明日へ向かう</p>")
            append("</div></body></tt>")
        }
        val mergedNetEase = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = "[00:58.000]君の声\n[01:02.750]言葉はblah blah blah 器用なのは口先だけ？\n[01:10.000]明日へ向かう",
            translatedLyrics = "[00:58.000]你的声音\n[01:02.750]嘴上喋喋不休 只会耍嘴皮子吗\n[01:10.000]走向明天",
            romanizedLyrics = "[00:58.000]kimi no koe\n[01:02.750]ko to ba wa blah blah blah ki yo u na no wa ku chi sa ki da ke?\n[01:10.000]asu e mukau",
        )
        val mergedEnriched = CrossSourceAuxiliary.enrich(primaryDoc, mergedNetEase)
        val gotTrans = TtmlSubtitleTrack.subtitleValues(mergedEnriched, false)
        val gotPron = TtmlSubtitleTrack.subtitleValues(mergedEnriched, true)
        assertEquals("你的声音", gotTrans[0])
        assertEquals("走向明天", gotTrans[3])
        assertNull(gotTrans[1])
        assertNull(gotTrans[2])
        assertNull(gotPron[1])
        assertNull(gotPron[2])

        val brokenLine1PronSource = DirectLyricsRepository.Result(
            source = "QQ音乐",
            lyrics = "[00:58.000]君の声\n[01:03.140]言葉は blah blah blah\n[01:05.380]器用なのは 口先だけ？\n[01:10.000]明日へ向かう",
            romanizedLyrics = "[00:58.000]kimi no koe\n[01:03.140]ko to ba wa blah blah blah ki yo u na no wa ku chi sa ki da ke?\n[01:05.380]ki yo u na no wa ku chi sa ki da ke?\n[01:10.000]asu e mukau",
        )
        val pronFiltered = CrossSourceAuxiliary.enrich(primaryDoc, brokenLine1PronSource)
        val gotFilteredPron = TtmlSubtitleTrack.subtitleValues(pronFiltered, true)
        assertEquals("kimi no koe", gotFilteredPron[0])
        assertNull(gotFilteredPron[1])
        assertEquals("ki yo u na no wa ku chi sa ki da ke?", gotFilteredPron[2])
        assertEquals("asu e mukau", gotFilteredPron[3])
    }

    @Test fun historyEntriesReuseInMemoryCacheAndReloadAfterClearMemory() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val songId = 998877L
        TcrrryLyricsHistory.clearMemory(context, songId)
        val first = DirectLyricsRepository.Result(
            source = "QQ音乐",
            recordId = "rec-1",
            title = "サヨナラ",
            artist = "當山みれい",
            lyrics = "[00:01.000]さよなら",
            translatedLyrics = "[00:01.000]再见",
        )
        TcrrryLyricsHistory.remember(context, songId, first)
        val fromMem = TcrrryLyricsHistory.entries(context, songId)
        assertEquals(1, fromMem.size)
        assertEquals("rec-1", fromMem.single().recordId)

        TcrrryLyricsHistory.clearMemory(context, songId)
        val reloaded = TcrrryLyricsHistory.entries(context, songId)
        assertEquals(1, reloaded.size)
        assertEquals("サヨナラ", reloaded.single().title)
        assertEquals("[00:01.000]再见", reloaded.single().translatedLyrics)
    }

}
