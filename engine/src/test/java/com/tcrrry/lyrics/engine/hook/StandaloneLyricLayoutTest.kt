package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.engine.hook.StandaloneLyricLayout.Band
import com.tcrrry.lyrics.lyrickt.LyricLineSlot.*
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class StandaloneLyricLayoutTest {
    @Test fun moveLineReadingAboveAndTranslationBelow() {
        val rows = listOf(Band(MAIN, 0f, 48f), Band(TRANSLATION, 52f, 76f), Band(PRONUNCIATION, 76f, 96f))
        assertArrayEquals(floatArrayOf(24f,20f,-76f),
            StandaloneLyricLayout.offsets(rows,listOf(PRONUNCIATION,MAIN,KANA,TRANSLATION)), .01f)
        assertArrayEquals(FloatArray(3),
            StandaloneLyricLayout.offsets(rows,listOf(MAIN,TRANSLATION,KANA,PRONUNCIATION)), .01f)
    }

    @Test fun wrappedReadingsStayWithEachWordRow() {
        val rows = listOf(Band(MAIN,0f,40f), Band(PRONUNCIATION,40f,60f),
            Band(MAIN,64f,104f), Band(PRONUNCIATION,104f,124f))
        assertArrayEquals(floatArrayOf(20f,-40f,20f,-40f),
            StandaloneLyricLayout.offsets(rows,listOf(PRONUNCIATION,MAIN,KANA,TRANSLATION)), .01f)
    }

    @Test fun kanaCanMoveBelowWithoutChangingHeight() {
        val rows = listOf(Band(KANA,0f,16f), Band(MAIN,16f,56f), Band(PRONUNCIATION,56f,76f))
        assertArrayEquals(floatArrayOf(60f,4f,-56f),
            StandaloneLyricLayout.offsets(rows,listOf(PRONUNCIATION,MAIN,KANA,TRANSLATION)), .01f)
    }
}
