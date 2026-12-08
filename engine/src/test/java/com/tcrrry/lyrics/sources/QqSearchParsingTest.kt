package com.tcrrry.lyrics.sources

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class QqSearchParsingTest {
    @Before
    fun attachPlugin() {
        com.tcrrry.lyrics.plugin.TestPluginContext.attach()
    }

    @After
    fun closePlugin() {
        com.tcrrry.lyrics.plugin.TestPluginContext.current.close()
    }

    @Test
    fun parseQqNewPlatformListExtractsCanonicalFieldsAndGrpEntries() {
        val rawList = JSONArray(
            """
            [
              {
                "f": "213086592|Lemon (lemon)|49236|米津玄師|3913732|レモン|0|256|3|1|0|10242289|4097035|0|0|0|29297784|5798812|6174748|0|000akynZ2Rbro5|000LExWa0hMj4m|002OR8wD3Lo3E5|0|4009",
                "fsong": "Lemon",
                "fsinger": "米津玄師",
                "fsinger2": "",
                "albumName_hilight": "<span class=\"c_tx_highlight\">レモン</span>",
                "grp": [
                  {
                    "f": "547037581|イエナイ (イエナイ)|8906817|Soala|58979499|Best Album &amp; Tale|0|178|0|1|1|0|0|0|0|0|0|0|0|0|0028AAya3ECtEc|002IDEyL17XfVZ|002J6gGH2EtQDg|0|4009",
                    "fsong": "イエナイ",
                    "fsinger": "Soala",
                    "fsinger2": "Guest"
                  }
                ]
              },
              {
                "f": "@@12345"
              },
              {
                "f": "0|Invalid|1|Nobody|1|Album|0|100|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0"
              }
            ]
            """.trimIndent(),
        )

        val parsed = DirectLyricsRepository().parseQqNewPlatformList(rawList)
        assertEquals(2, parsed.length())

        val lemon = parsed.getJSONObject(0)
        assertEquals(213086592L, lemon.getLong("songid"))
        assertEquals("000akynZ2Rbro5", lemon.getString("songmid"))
        assertEquals("Lemon", lemon.getString("songname"))
        assertEquals(256L, lemon.getLong("interval"))
        assertEquals(3913732L, lemon.getLong("albumid"))
        assertEquals("002OR8wD3Lo3E5", lemon.getString("albummid"))
        assertEquals("レモン", lemon.getString("albumname"))
        assertEquals("米津玄師", lemon.getJSONArray("singer").getJSONObject(0).getString("name"))

        val soala = parsed.getJSONObject(1)
        assertEquals(547037581L, soala.getLong("songid"))
        assertEquals("0028AAya3ECtEc", soala.getString("songmid"))
        assertEquals("Best Album & Tale", soala.getString("albumname"))
        val soalaSingers = soala.getJSONArray("singer")
        assertEquals(2, soalaSingers.length())
        assertEquals("Soala", soalaSingers.getJSONObject(0).getString("name"))
        assertEquals("Guest", soalaSingers.getJSONObject(1).getString("name"))
    }

    @Test
    fun parseQqSmartboxListExtractsCanonicalFields() {
        val rawList = JSONArray(
            """
            [
              {
                "docid": "213086592",
                "id": "213086592",
                "mid": "000akynZ2Rbro5",
                "name": "Lemon &amp; Remix",
                "singer": "米津玄師 / Collaborator"
              },
              {
                "id": "999",
                "mid": "0",
                "name": "Broken"
              }
            ]
            """.trimIndent(),
        )

        val parsed = DirectLyricsRepository().parseQqSmartboxList(rawList)
        assertEquals(1, parsed.length())
        val item = parsed.getJSONObject(0)
        assertEquals(213086592L, item.getLong("songid"))
        assertEquals("000akynZ2Rbro5", item.getString("songmid"))
        assertEquals("Lemon & Remix", item.getString("songname"))
        assertEquals(2, item.getJSONArray("singer").length())
        assertEquals("米津玄師", item.getJSONArray("singer").getJSONObject(0).getString("name"))
        assertEquals("Collaborator", item.getJSONArray("singer").getJSONObject(1).getString("name"))
    }

    @Test
    fun netEaseYrcHelpersPreferWordTranslatedAndDeriveLineLyricsFromYrc() {
        val repo = DirectLyricsRepository()
        val withYrc = JSONObject()
            .put("lrc", JSONObject().put("lyric", "{\"t\":0,\"c\":[{\"tx\":\"作词\"}]}"))
            .put("yrc", JSONObject().put("lyric", "[1000,2000](1000,500,0)夢(1500,500,0)な(2000,500,0)らば"))
            .put("tlyric", JSONObject().put("lyric", "[00:01.000]普通译文"))
            .put("ytlrc", JSONObject().put("lyric", "[00:01.000]逐字配套译文"))

        val word = repo.netEaseWordLyrics(withYrc)
        assertEquals("[1000,2000](1000,500,0)夢(1500,500,0)な(2000,500,0)らば", word)
        assertEquals("逐字配套译文", repo.netEaseTranslatedLyrics(withYrc).substringAfter(']'))
        assertEquals("[00:01.000]夢ならば", repo.netEaseLineLyrics(withYrc, word))

        val lineOnly = JSONObject()
            .put("lrc", JSONObject().put("lyric", "[00:01.000]夢ならば"))
            .put("tlyric", JSONObject().put("lyric", "[00:01.000]普通译文"))
            .put("ytlrc", JSONObject().put("lyric", "[00:01.000]逐字配套译文"))
        assertEquals("", repo.netEaseWordLyrics(lineOnly))
        assertEquals("[00:01.000]普通译文", repo.netEaseTranslatedLyrics(lineOnly))
        assertEquals("[00:01.000]夢ならば", repo.netEaseLineLyrics(lineOnly))
    }
}
