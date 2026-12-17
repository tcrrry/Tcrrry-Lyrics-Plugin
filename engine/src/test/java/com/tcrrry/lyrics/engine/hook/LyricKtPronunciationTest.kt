package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.lyrickt.LyricKanaRuby
import com.tcrrry.lyrics.lyrickt.LyricLine
import com.tcrrry.lyrics.lyrickt.LyricSong
import com.tcrrry.lyrics.lyrickt.LyricToken
import com.tcrrry.lyrics.lyrickt.LyricVoice
import com.tcrrry.lyrics.plugin.TestPluginContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LyricKtPronunciationTest {
    @Test fun lineTimedReadingGetsSpatialTokensWithoutWordTimes() {
        TestPluginContext.attach()
        try {
            val voice = LyricVoice(text = "君は東京へ行く", pronunciation = "kimi wa toukyou e iku")
            val result = LyricKtPronunciation.spatialVoice(voice)
            assertEquals(voice.text, result.tokens.joinToString("") { it.text })
            assertTrue(result.tokens.any { it.pronunciation.isNotBlank() })
            assertTrue(result.tokens.all { !it.isTimed })
            assertEquals(voice.pronunciation, result.pronunciation)
        } finally { TestPluginContext.current.close() }
    }
    @Test fun wholeLineReadingIsRecoveredUsingBaselineDictionaryWithoutChangingTimes() {
        TestPluginContext.attach()
        try {
            val words = listOf("君", "は", "東京", "へ", "行く")
            val voice = LyricVoice(text = words.joinToString(""), pronunciation = "kimi wa toukyou e iku",
                tokens = words.mapIndexed { i, word -> LyricToken(1000L + i * 500, 1500L + i * 500, word) })
            val result = LyricKtPronunciation.alignVoice(voice)
            assertEquals("", result.pronunciation)
            assertEquals(listOf("kimi", "wa", "toukyou", "e", "iku"),
                result.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(voice.tokens.map { Triple(it.text, it.begin, it.end) },
                result.tokens.map { Triple(it.text, it.begin, it.end) })
        } finally { TestPluginContext.current.close() }
    }
    @Test fun unverifiedAndAlreadyPairedReadingsArePreserved() {
        val unknown = LyricVoice(tokens = listOf(LyricToken(1000, 2000, "hello")), pronunciation = "unrelated")
        assertSame(unknown, LyricKtPronunciation.alignVoice(unknown))
        val paired = unknown.copy(tokens = listOf(unknown.tokens[0].copy(pronunciation = "hello")))
        assertSame(paired, LyricKtPronunciation.alignVoice(paired))
    }

    @Test fun japaneseKanjiOnlyHiraganaLeavesKanaEmptyAndSkipsChineseSongs() {
        TestPluginContext.attach()
        try {
            val jaSong = LyricSong(
                timing = "Word",
                lines = listOf(
                    LyricLine(
                        1000L, 4000L,
                        LyricVoice(
                            text = "君は東京へ行く",
                            pronunciation = "kimi wa toukyou e iku",
                            tokens = listOf("君", "は", "東京", "へ", "行く").mapIndexed { i, w ->
                                LyricToken(1000L + i * 500, 1500L + i * 500, w)
                            },
                        ),
                    ),
                    LyricLine(
                        4500L, 8000L,
                        LyricVoice(
                            text = "夜空を見上げる",
                            tokens = listOf("夜空", "を", "見上げる").mapIndexed { i, w ->
                                LyricToken(4500L + i * 500, 5000L + i * 500, w)
                            },
                        ),
                    ),
                ),
            )
            val aligned = LyricKtPronunciation.align(jaSong)
            val line1 = aligned.lines[0].main.tokens
            assertEquals(listOf("kimi", "wa", "toukyou", "e", "iku"), line1.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf(LyricKanaRuby(0, 1, "きみ")), line1[0].kanaRuby)
            assertTrue(line1[1].kanaRuby.isEmpty())
            assertEquals(listOf(LyricKanaRuby(0, 2, "とうきょう")), line1[2].kanaRuby)
            assertTrue(line1[3].kanaRuby.isEmpty())
            assertEquals(listOf(LyricKanaRuby(0, 1, "い")), line1[4].kanaRuby)

            val line2 = aligned.lines[1].main.tokens
            assertEquals(listOf(LyricKanaRuby(0, 2, "よぞら")), line2[0].kanaRuby)
            assertTrue(line2[1].kanaRuby.isEmpty())
            assertEquals(listOf(LyricKanaRuby(0, 2, "みあ")), line2[2].kanaRuby)

            val splitTokens = LyricKtPronunciation.annotateKanjiKana(
                LyricVoice(tokens = listOf(LyricToken(1000, 1500, "東"), LyricToken(1500, 2000, "京"))),
            )
            assertEquals(listOf(LyricKanaRuby(0, 1, "とう")), splitTokens.tokens[0].kanaRuby)
            assertEquals(listOf(LyricKanaRuby(0, 1, "きょう")), splitTokens.tokens[1].kanaRuby)

            val zhSong = LyricSong(
                timing = "Word",
                lines = listOf(
                    LyricLine(
                        1000L, 3000L,
                        LyricVoice(
                            text = "夜空中最亮的星",
                            tokens = listOf(LyricToken(1000L, 3000L, "夜空中最亮的星")),
                        ),
                    ),
                ),
            )
            val zhAligned = LyricKtPronunciation.align(zhSong)
            assertTrue(zhAligned.lines[0].main.tokens.all { it.kanaRuby.isEmpty() })
        } finally { TestPluginContext.current.close() }
    }

    @Test fun byYourSideMireiLinesRecoverPerWordAlignmentAcrossSplitTokens() {
        TestPluginContext.attach()
        try {
            fun tok(vararg words: String) = words.mapIndexed { i, w ->
                LyricToken(1000L + i * 250L, 1250L + i * 250L, w)
            }
            val song = LyricSong(
                timing = "Word",
                lines = listOf(
                    LyricLine(1000L, 3000L, LyricVoice(
                        text = "どうせこの世界は",
                        pronunciation = "do u se ko no se kai wa",
                        tokens = tok("ど", "う", "せ", "こ", "の", "世", "界", "は"),
                    )),
                    LyricLine(3500L, 5500L, LyricVoice(
                        text = "僕が思うよりも",
                        pronunciation = "boku ga omo u yo li mo",
                        tokens = tok("僕", "が", "思", "う", "よ", "り", "も"),
                    )),
                    LyricLine(6000L, 8000L, LyricVoice(
                        text = "残酷で",
                        pronunciation = "zan koku de",
                        tokens = tok("残", "酷", "で"),
                    )),
                    LyricLine(8500L, 11000L, LyricVoice(
                        text = "いつからか期待すること",
                        pronunciation = "yi cu ka la ka ki tai su lu ko to",
                        tokens = tok("いつ", "から", "か", "期待", "する", "こと"),
                    )),
                    LyricLine(11500L, 14500L, LyricVoice(
                        text = "怖がるようになった",
                        pronunciation = "kowa ga lu yo u ni na ta",
                        tokens = tok("怖", "が", "る", "よ", "う", "に", "な", "っ", "た"),
                    )),
                ),
            )
            val aligned = LyricKtPronunciation.align(song)
            for ((index, line) in aligned.lines.withIndex()) {
                assertEquals("line $index whole-line fallback should be cleared", "", line.main.pronunciation)
                val nonEmptyTokens = line.main.tokens.count { it.pronunciation.isNotBlank() }
                assertTrue("line $index should have per-token readings", nonEmptyTokens >= line.main.tokens.size - 1)
            }
            assertEquals(listOf("do", "u", "se", "ko", "no", "se", "kai", "wa"),
                aligned.lines[0].main.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf("boku", "ga", "omo", "u", "yo", "li", "mo"),
                aligned.lines[1].main.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf("zan", "koku", "de"),
                aligned.lines[2].main.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf("yicu", "kala", "ka", "kitai", "sulu", "koto"),
                aligned.lines[3].main.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf("kowa", "ga", "lu", "yo", "u", "ni", "na", "", "ta"),
                aligned.lines[4].main.tokens.map { it.pronunciation.replace(" ", "") })
            assertEquals(listOf(LyricKanaRuby(0, 1, "こわ")), aligned.lines[4].main.tokens[0].kanaRuby)
        } finally { TestPluginContext.current.close() }
    }

    @Test fun stageTwoResilientAlignerRecoversGikunWhileRejectingUnrelatedLines() {
        TestPluginContext.attach()
        try {
            val gikunVoice = LyricVoice(
                text = "宇宙を駆ける",
                pronunciation = "so ra o ka ke lu",
                tokens = listOf("宇宙", "を", "駆", "け", "る").mapIndexed { i, w ->
                    LyricToken(1000L + i * 300L, 1300L + i * 300L, w)
                },
            )
            val alignedGikun = LyricKtPronunciation.alignVoice(gikunVoice, allowResilientFallback = true)
            assertEquals("", alignedGikun.pronunciation)
            assertEquals(listOf("sora", "o", "ka", "ke", "lu"),
                alignedGikun.tokens.map { it.pronunciation.replace(" ", "") })

            val unrelated = LyricVoice(
                text = "夜空を見上げる",
                pronunciation = "abc def ghi jkl",
                tokens = listOf("夜空", "を", "見", "上", "げ", "る").mapIndexed { i, w ->
                    LyricToken(1000L + i * 300L, 1300L + i * 300L, w)
                },
            )
            assertSame(unrelated, LyricKtPronunciation.alignVoice(unrelated, allowResilientFallback = true))
        } finally { TestPluginContext.current.close() }
    }

    @Test fun primaryPronunciationPairsOriginalCharactersDirectlyAboveRomajiUnits() {
        TestPluginContext.attach()
        try {
            val syllables = listOf(
                "wasu" to false, "re" to false, "ra" to false, "re" to false, "ta" to false, "ra" to true,
                "so" to false, "n" to false, "na" to true,
                "tsugou" to false, "yo" to false, "ku" to false, "na" to false, "i" to false,
            )
            var t = 1000L
            val timedTokens = syllables.map { (text, spaceAfter) ->
                val tok = LyricToken(t, t + 200L, text, spaceAfter = spaceAfter)
                t += 200L
                tok
            }
            val originalText = "忘れられたら そんな都合良くない"
            val wordVoice = LyricVoice(
                text = "wasureraretara sonna tsugouyokunai",
                pronunciation = originalText,
                tokens = timedTokens,
            )
            val wordAligned = LyricKtPronunciation.align(
                LyricSong(timing = "Word", lines = listOf(LyricLine(1000L, t, wordVoice))),
            ).lines[0].main
            assertEquals("", wordAligned.pronunciation)
            assertEquals(
                listOf("忘", "れ", "ら", "れ", "た", "ら", "そ", "ん", "な", "都合", "良", "く", "な", "い"),
                wordAligned.tokens.map { it.pronunciation },
            )
            assertEquals(
                timedTokens.map { Triple(it.text, it.begin, it.end) },
                wordAligned.tokens.map { Triple(it.text, it.begin, it.end) },
            )

            val lineVoice = LyricVoice(
                text = "wasureraretara sonna tsugouyokunai",
                pronunciation = originalText,
            )
            val lineAligned = LyricKtPronunciation.align(
                LyricSong(timing = "Line", lines = listOf(LyricLine(1000L, t, lineVoice))),
            ).lines[0].main
            assertTrue(lineAligned.tokens.all { !it.isTimed })
            assertEquals(
                listOf("忘", "れ", "ら", "れ", "た", "ら", "そ", "ん", "な", "都合", "良", "く", "な", "い"),
                lineAligned.tokens.map { it.pronunciation },
            )
            assertEquals(
                "wasureraretara sonna tsugouyokunai",
                lineAligned.tokens.joinToString("") { it.text + if (it.spaceAfter) " " else "" },
            )
        } finally { TestPluginContext.current.close() }
    }

    @Test fun mergedThirdPartyPronunciationFallsBackPerLineToAlignedOfflinePronunciation() {
        TestPluginContext.attach()
        try {
            val mergedBrokenPron = "ko to ba wa blah blah blah ki yo u na no wa ku chi sa ki da ke?"
            val validLine2Pron = "ki yo u na no wa ku chi sa ki da ke?"
            val wordSong = LyricSong(
                timing = "Word",
                language = "ja",
                lines = listOf(
                    LyricLine(
                        63_140L, 65_200L,
                        LyricVoice(
                            text = "言葉は blah blah blah",
                            pronunciation = mergedBrokenPron,
                            tokens = listOf(
                                LyricToken(63_140L, 63_800L, "言葉"),
                                LyricToken(63_800L, 64_100L, "は", spaceAfter = true),
                                LyricToken(64_100L, 64_400L, "blah", spaceAfter = true),
                                LyricToken(64_400L, 64_700L, "blah", spaceAfter = true),
                                LyricToken(64_700L, 65_200L, "blah"),
                            ),
                        ),
                    ),
                    LyricLine(
                        65_380L, 68_000L,
                        LyricVoice(
                            text = "器用なのは口先だけ",
                            pronunciation = validLine2Pron.removeSuffix("?"),
                            tokens = listOf(
                                LyricToken(65_380L, 66_000L, "器用"),
                                LyricToken(66_000L, 66_500L, "なのは"),
                                LyricToken(66_500L, 67_200L, "口先"),
                                LyricToken(67_200L, 68_000L, "だけ"),
                            ),
                        ),
                    ),
                ),
            )
            val wordAligned = LyricKtPronunciation.align(wordSong)
            val line1 = wordAligned.lines[0].main
            assertEquals("", line1.pronunciation)
            assertEquals(listOf("kotoba", "wa", "blah", "blah", "blah"), line1.tokens.map { it.pronunciation })
            assertEquals("", wordAligned.lines[1].main.pronunciation)
            assertTrue(wordAligned.lines[1].main.tokens.all { it.pronunciation.isNotBlank() })

            val lineSong = LyricSong(
                timing = "Line",
                language = "ja",
                lines = listOf(
                    LyricLine(
                        63_140L, 65_200L,
                        LyricVoice(
                            text = "言葉は blah blah blah",
                            pronunciation = mergedBrokenPron,
                        ),
                    ),
                ),
            )
            val lineAligned = LyricKtPronunciation.align(lineSong)
            val spatialTokens = lineAligned.lines[0].main.tokens
            assertTrue(spatialTokens.any { it.pronunciation == "kotoba" })
            assertTrue(spatialTokens.none { it.pronunciation.contains("ki yo u") })
        } finally { TestPluginContext.current.close() }
    }

    @Test fun mandarinPronunciationFromAmllOrTtmlIsClearedBeforeRendering() {
        TestPluginContext.attach()
        try {
            val mandarinAmll = """
                <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xml:lang="zh-Hans" itunes:timing="Word">
                  <body><div>
                    <p begin="1.000" end="3.000" itunes:key="L1">
                      <span begin="1.000" end="2.000">我</span><span begin="2.000" end="2.500">爱</span><span begin="2.500" end="3.000">你</span>
                      <span ttm:role="x-roman">wo ai ni</span>
                    </p>
                    <p begin="3.500" end="5.000" itunes:key="L2">
                      <span begin="3.500" end="4.200">天</span><span begin="4.200" end="5.000">空</span>
                      <span ttm:role="x-roman">tiān kōng</span>
                    </p>
                  </div></body>
                </tt>
            """.trimIndent()
            val parsedMandarin = kotlinx.coroutines.runBlocking {
                com.tcrrry.lyrics.lyrickt.TtmlLyricsParser.parse(mandarinAmll, "zh-Hans")
            }
            val alignedMandarin = LyricKtPronunciation.align(parsedMandarin)
            assertTrue(alignedMandarin.lines.all {
                it.main.pronunciation.isEmpty() && it.main.tokens.all { tok -> tok.pronunciation.isEmpty() && tok.ruby.isEmpty() }
            })

            val cantoneseAmll = """
                <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xml:lang="zh-Hant" itunes:timing="Word">
                  <body><div>
                    <p begin="1.000" end="3.000" itunes:key="L1">
                      <span begin="1.000" end="1.800">加</span><span begin="1.800" end="2.400">上</span><span begin="2.400" end="3.000">不死</span>
                      <span ttm:role="x-roman">gaa soeng bat sei</span>
                    </p>
                  </div></body>
                </tt>
            """.trimIndent()
            val parsedCantonese = kotlinx.coroutines.runBlocking {
                com.tcrrry.lyrics.lyrickt.TtmlLyricsParser.parse(cantoneseAmll, "zh-Hans")
            }
            val alignedCantonese = LyricKtPronunciation.align(parsedCantonese)
            assertTrue(alignedCantonese.lines[0].main.let {
                it.pronunciation.isNotBlank() || it.tokens.any { tok -> tok.pronunciation.isNotBlank() }
            })
        } finally { TestPluginContext.current.close() }
    }
}
