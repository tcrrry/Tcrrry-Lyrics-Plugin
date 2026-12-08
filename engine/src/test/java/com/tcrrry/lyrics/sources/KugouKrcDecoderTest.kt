package com.tcrrry.lyrics.sources

import com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack
import com.tcrrry.lyrics.engine.hook.TtmlTimingMode
import com.tcrrry.lyrics.engine.hook.TtmlTimingPolicy
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class KugouKrcDecoderTest {
    private val xorKey = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71,
        81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105,
    )

    private fun encodeKrc(plainKrc: String): String {
        val raw = plainKrc.toByteArray(Charsets.UTF_8)
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val deflated = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            deflated.write(buf, 0, count)
        }
        deflater.end()
        val compressed = deflated.toByteArray()
        val payload = ByteArray(4 + compressed.size)
        payload[0] = 'k'.code.toByte()
        payload[1] = 'r'.code.toByte()
        payload[2] = 'c'.code.toByte()
        payload[3] = '1'.code.toByte()
        for (i in compressed.indices) {
            payload[4 + i] = (compressed[i].toInt() xor (xorKey[i % xorKey.size].toInt() and 0xFF)).toByte()
        }
        return Base64.getEncoder().encodeToString(payload)
    }

    @Test
    fun decodesXorZlibKrcAndAlignsWordTransAndPronunciationTracks() {
        val langJson = JSONObject().put(
            "content",
            JSONArray()
                .put(
                    JSONObject().put("type", 1).put("lyricContent", JSONArray()
                        .put(JSONArray().put("以下歌词翻译由文曲大模型提供"))
                        .put(JSONArray().put("宛如沉溺般"))
                        .put(JSONArray().put("TME享有本翻译作品的著作权"))),
                )
                .put(
                    JSONObject().put("type", 0).put("lyricContent", JSONArray()
                        .put(JSONArray().put("zuo ").put("ci "))
                        .put(JSONArray().put("shi zu ").put("mu ").put("yo ").put("u ").put("ni "))
                        .put(JSONArray().put("ho ").put("shi "))),
                ),
        )
        val langB64 = Base64.getEncoder().encodeToString(langJson.toString().toByteArray(Charsets.UTF_8))
        val rawKrc = """
            [id:$00000000]
            [ar:YOASOBI]
            [ti:夜に駆ける]
            [language:$langB64]
            [500,500]<0,250,0>作词<250,250,0>YOASOBI
            [1671,1767]<0,469,0>沈<469,365,0>む<834,355,0>よ<1189,264,0>う<1453,0,0>に
            [4000,1200]<0,600,0>ほ<600,600,0>し
        """.trimIndent()

        val encoded = encodeKrc(rawKrc)
        val parsed = KugouKrcDecoder.decodeAndParse(encoded)

        assertTrue(parsed.lineLyrics.contains("[00:01.671]沈むように"))
        assertTrue(parsed.wordLyrics.contains("[1671,1767](1671,469)沈(2140,365)む(2505,355)よ(2860,264)う(3124,1)に"))
        assertTrue(parsed.translatedLyrics.contains("[00:01.671]宛如沉溺般"))
        assertFalse(parsed.translatedLyrics.contains("以下歌词翻译由"))
        assertFalse(parsed.translatedLyrics.contains("TME享有"))
        assertTrue(parsed.romanizedLyrics.contains("[00:01.671]shi zu mu yo u ni"))
        assertTrue(parsed.romanizedWordLyrics.contains("[1671,1767](1671,469)shi zu (2140,365)mu (2505,355)yo (2860,264)u (3124,1)ni "))

        val result = DirectLyricsRepository.Result(
            source = "酷狗音乐",
            lyrics = parsed.lineLyrics,
            translatedLyrics = parsed.translatedLyrics,
            wordLyrics = parsed.wordLyrics,
            romanizedLyrics = parsed.romanizedLyrics,
            romanizedWordLyrics = parsed.romanizedWordLyrics,
            score = 100,
        )
        val ttml = requireNotNull(DesktopLyricsTtmlConverter.convert(result))
        assertEquals(TtmlTimingMode.WORD, TtmlTimingPolicy.modeOf(ttml))
        assertEquals("宛如沉溺般", TtmlSubtitleTrack.subtitleValues(ttml)[1])
        assertEquals("shi zu mu yo u ni", TtmlSubtitleTrack.subtitleValues(ttml, true)[1])
        assertTrue(ttml.contains("に"))
    }
}
