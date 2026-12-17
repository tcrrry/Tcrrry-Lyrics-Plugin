package com.tcrrry.lyrics.engine.lyrics

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class PronunciationSubtitlePolicyTest {
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }

    @Test fun redundantLatinPronunciationsAreRejected() {
        assertNull(PronunciationSubtitlePolicy.usable("Still remember when we met", "Still remember when we met"))
        assertNull(PronunciationSubtitlePolicy.usable("Still remember when we met", "still remember, when we met!"))
        assertNull(PronunciationSubtitlePolicy.usable("I'm gonna miss you", "Im gonna miss you"))
        assertNull(PronunciationSubtitlePolicy.usable("Café", "Cafe"))
        assertNull(PronunciationSubtitlePolicy.usable("We barely knew", "We barely new"))
    }

    @Test fun nonLatinAndMixedLinePronunciationsRemainIntact() {
        assertEquals("gaa soeng bat sei dik", PronunciationSubtitlePolicy.usable("加上 不死的", "gaa soeng bat sei dik"))
        assertEquals("kimi no koe", PronunciationSubtitlePolicy.usable("君の声", "kimi no koe"))
        assertEquals("se sang ui mo seo ri", PronunciationSubtitlePolicy.usable("세상의 모서리", "se sang ui mo seo ri"))
        assertEquals("privet mir", PronunciationSubtitlePolicy.usable("Привет мир", "privet mir"))
        assertEquals(
            "Where did you go sou sou do gau ba pung dou",
            PronunciationSubtitlePolicy.usable("Where did you go 數數多久不碰到", "Where did you go sou sou do gau ba pung dou"),
        )
        assertEquals("君よ", PronunciationSubtitlePolicy.usable("kimi yo", "君よ"))
    }

    @Test fun pureEnglishSongDoesNotEnableTransliterationsDespitePunctuationDifferences() {
        val result = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = "[00:01.000]Still remember when we met\n[00:05.000]I'm gonna stay",
            romanizedLyrics = "[00:01.000]still remember, when we met\n[00:05.000]Im gonna stay",
        )
        val ttml = requireNotNull(DesktopLyricsTtmlConverter.convert(result))
        assertFalse(ttml.contains("<transliterations>"))
        assertFalse(ttml.contains("xml:lang=\"ko\""))
        assertFalse(requireNotNull(DesktopLyricsPresentation.fromTtml(ttml)).pronunciation)
    }

    @Test fun mixedCantoneseAndEnglishSongKeepsCantoneseReadingsAndBlanksEnglishLines() {
        val result = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = "[00:01.000]加上 不死的\n[00:05.000]Still remember when we met",
            romanizedLyrics = "[00:01.000]gaa soeng bat sei dik\n[00:05.000]still remember when we met",
        )
        val ttml = requireNotNull(DesktopLyricsTtmlConverter.convert(result))
        assertTrue(ttml.contains("<transliterations>"))
        assertTrue(ttml.contains("<text for=\"L1\">gaa soeng bat sei dik</text>"))
        assertTrue(ttml.contains("<text for=\"L2\"> </text>"))
        assertTrue(requireNotNull(DesktopLyricsPresentation.fromTtml(ttml)).pronunciation)
    }

    @Test fun mandarinPinyinAndZhuyinVariantsAreCompletelyRejected() {
        assertNull(PronunciationSubtitlePolicy.usable("我爱你", "wǒ ài nǐ"))
        assertNull(PronunciationSubtitlePolicy.usable("我爱你", "wo ai ni"))
        assertNull(PronunciationSubtitlePolicy.usable("我爱你", "wo3 ai4 ni3"))
        assertNull(PronunciationSubtitlePolicy.usable("天青色等烟雨", "tiānqīngsè děng yānyǔ"))
        assertNull(PronunciationSubtitlePolicy.usable("还是觉得你最好", "hai shi jue de ni zui hao"))
        assertNull(PronunciationSubtitlePolicy.usable("Baby 我爱你", "Baby wo ai ni"))
        assertNull(PronunciationSubtitlePolicy.usable("我爱你", "ㄨㄛˇ ㄞˋ ㄋㄧˇ"))
        assertNull(PronunciationSubtitlePolicy.usable("花儿朵朵开", "huar duo duo kai"))
    }

    @Test fun mandarinSongStripsEvenOneCharLinesWhileKeepingForeignLinesAndCantoneseSongs() {
        val mandarinResult = DirectLyricsRepository.Result(
            source = "网易云音乐",
            lyrics = "[00:01.000]我看见你的微笑\n[00:04.000]啦\n[00:07.000]さよなら",
            romanizedLyrics = "[00:01.000]wo kan jian ni de wei xiao\n[00:04.000]la\n[00:07.000]sa yo na ra",
        )
        val mandarinTtml = requireNotNull(DesktopLyricsTtmlConverter.convert(mandarinResult))
        assertFalse(mandarinTtml.contains("wo kan jian"))
        assertFalse(mandarinTtml.contains(">la<"))
        assertTrue(mandarinTtml.contains("<text for=\"L3\">sa yo na ra</text>"))

        val pureMandarin = DirectLyricsRepository.Result(
            source = "QQ音乐",
            lyrics = "[00:01.000]天青色等烟雨\n[00:04.000]而我在等你\n[00:07.000]啦",
            romanizedLyrics = "[00:01.000]tiānqīngsè děng yānyǔ\n[00:04.000]ér wǒ zài děng nǐ\n[00:07.000]la",
        )
        val pureMandarinTtml = requireNotNull(DesktopLyricsTtmlConverter.convert(pureMandarin))
        assertFalse(pureMandarinTtml.contains("<transliterations>"))
        assertFalse(requireNotNull(DesktopLyricsPresentation.fromTtml(pureMandarinTtml)).pronunciation)
        assertFalse(PronunciationSubtitlePolicy.hasUsablePronunciation(pureMandarin.lyrics, pureMandarin.romanizedLyrics))

        val cantoneseResult = DirectLyricsRepository.Result(
            source = "QQ音乐",
            lyrics = "[00:01.000]还是觉得你最好\n[00:04.000]不要不要假设我知道\n[00:07.000]妈妈",
            romanizedLyrics = "[00:01.000]waan si gok dak nei zeoi hou\n[00:04.000]ba yiu ba yiu ga ci o zi dou\n[00:07.000]ma ma",
        )
        val cantoneseTtml = requireNotNull(DesktopLyricsTtmlConverter.convert(cantoneseResult))
        assertTrue(cantoneseTtml.contains("<transliterations>"))
        assertTrue(cantoneseTtml.contains("<text for=\"L1\">waan si gok dak nei zeoi hou</text>"))
        assertTrue(cantoneseTtml.contains("<text for=\"L2\">ba yiu ba yiu ga ci o zi dou</text>"))
        assertTrue(cantoneseTtml.contains("<text for=\"L3\">ma ma</text>"))
        assertTrue(PronunciationSubtitlePolicy.hasUsablePronunciation(cantoneseResult.lyrics, cantoneseResult.romanizedLyrics))
    }

    @Test fun japaneseKanjiOnlyLinesRemainProtected() {
        val pairs = listOf(
            "君の声" to "kimi no koe",
            "桜" to "sakura",
        )
        val scope = PronunciationSubtitlePolicy.classifySong(pairs)
        assertEquals(PronunciationSubtitlePolicy.SongPronunciationScope.JAPANESE, scope)
        assertEquals("sakura", PronunciationSubtitlePolicy.usable("桜", "sakura", scope))
    }
}
