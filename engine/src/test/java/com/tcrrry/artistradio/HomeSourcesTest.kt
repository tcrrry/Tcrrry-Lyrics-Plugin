package com.tcrrry.artistradio

import org.junit.Assert.*
import org.junit.Test

class HomeSourcesTest {
    class Tile(val id:String,val title:String,val type:String)
    class Shelf(val title:String,val entities:Array<Tile>)

    class Online(val title:String,val relationships:Map<String,Shelf>)
    @Test fun onlineRelationships() {
        val station=Tile("ra.p-12345","Koi no Koe 与类似艺人","stations")
        val link=Shelf("",arrayOf(station))
        val shelves=readShelves(listOf(Online("专属电台推荐",mapOf("contents" to link)),
            Online("MIREI的粉丝喜爱的内容",mapOf("primary-content" to Shelf("",arrayOf(Tile("11111","光","songs")))))))
        assertEquals("ra.p-12345",shelves.getValue("koi no koe").station)
        assertEquals(listOf(FanItem("11111",false)),shelves.getValue("mirei").fans)
    }
    @Test fun matchOnlyDedicatedShelf() {
        val rows=listOf(
            Shelf("专属电台推荐",arrayOf(Tile("ra.a-12345","MIREI","stations"),Tile("ra.p-56789","MIREI与类似艺人","stations"))),
            Shelf("MIREI的粉丝喜爱的内容",arrayOf(Tile("87654","3% - Single","albums"),Tile("99999","One","songs"))),
            Shelf("AYANE的粉丝喜爱的内容",arrayOf(Tile("33333","Stay...","albums"))))
        val map=readShelves(rows)
        assertEquals("ra.p-56789",map.getValue("mirei").station)
        assertEquals(listOf(FanItem("87654",true),FanItem("99999",false)),map.getValue("mirei").fans)
        assertEquals(listOf(FanItem("33333",true)),map.getValue("ayane").fans)
        assertTrue(extensionSeeds("12345",ArtistShelf(),true,"ra.other").isEmpty())
        assertEquals(listOf("ra.p-56789"),extensionSeeds("12345",map.getValue("mirei"),true,"ra.other"))
    }

    @Test fun independentExclusion() {
        val q=QuickSettings()
        assertTrue(q.excludeSimilarArtist)
        assertFalse(q.excludeSongArtist)
        q.excludeSimilarArtist=false
        q.excludeSongArtist=true
        val saved=QuickSettings(q.json())
        assertTrue(saved.excludeSongArtist)
        assertFalse(saved.excludeSimilarArtist)
        val t=Track("11111","光","22222","MIREI")
        val other=t.copy(id="11112",title="Giai")
        assertTrue(relatedCandidate(other,t,t.aid,false))
        assertFalse(relatedCandidate(other,t,t.aid,true))
        assertFalse(relatedCandidate(other.copy(name="MIREI & A",aid="33333"),t,t.aid,true))
    }

    class PlayParamsStub(val catalogId: String, val id: String = "")
    class AttrsStub(val playParams: PlayParamsStub)
    class LibraryAlbum(val id: String, val type: String, private val catId: String) {
        fun catalogId(): String = catId
    }
    class LibrarySong(val id: String, val type: String, val attributes: AttrsStub)
    class RelCatalogSong(val id: String, val type: String, val relationships: Map<String, Shelf>)
    class SeedArtist(val id: String, val title: String, val type: String = "artists")
    class MixedOnline(val title: String, val relationships: Map<String, Any>)
    class ArtistShelfRel(val entities: Array<Any>)

    @Test fun contentsSeparatedFromPrimaryContentAndLibraryIdsResolved() {
        val libAlbum = LibraryAlbum("l.alb1", "library-albums", "1600001")
        val libSong = LibrarySong("l.sng1", "library-songs", AttrsStub(PlayParamsStub("1600002", "l.sng1")))
        val relSong = RelCatalogSong("l.sng2", "library-songs", mapOf("catalog" to Shelf("", arrayOf(Tile("1600003", "Track", "songs")))))
        val seedAlbumShouldNotLeak = Tile("999999", "Seed Album", "albums")
        val seedArtist = SeedArtist("1440857781", "ヨルシカ")

        val row = MixedOnline(
            "「ヨルシカ」的粉丝喜爱的内容",
            mapOf(
                "primary-content" to ArtistShelfRel(arrayOf(seedArtist, seedAlbumShouldNotLeak)),
                "contents" to ArtistShelfRel(arrayOf(libAlbum, libSong, relSong)),
            ),
        )
        val shelves = readShelves(listOf(row))
        val shelf = shelves.getValue("ヨルシカ")
        assertEquals("1440857781", shelf.artistId)
        assertEquals(
            listOf(FanItem("1600001", true), FanItem("1600002", false), FanItem("1600003", false)),
            shelf.fans,
        )
        // primary-content album must NOT be mixed into contents recommendations
        assertFalse(shelf.fans.any { it.id == "999999" })
    }

    @Test fun mergeShelvesPreservesEarlierRowsAndSupportsLocalizedAliases() {
        val first = readShelves(listOf(
            Shelf("专属电台推荐", arrayOf(Tile("ra.p-88888", "YOASOBI & Similar Artists", "stations"))),
        ))
        val second = readShelves(listOf(
            MixedOnline(
                "「YOASOBI」的粉丝喜爱的内容",
                mapOf(
                    "primary-content" to ArtistShelfRel(arrayOf(SeedArtist("1490256993", "YOASOBI"))),
                    "contents" to ArtistShelfRel(arrayOf(Tile("555555", "Album", "albums"))),
                ),
            ),
        ))
        val merged = mergeShelves(first, second)
        // Empty partial snapshot must not wipe existing shelves
        assertEquals(merged, mergeShelves(merged, emptyMap()))
        val s = merged.getValue("yoasobi")
        assertEquals("ra.p-88888", s.station)
        assertEquals("1490256993", s.artistId)
        assertEquals(listOf(FanItem("555555", true)), s.fans)
    }

    @Test fun shelfKeyNormalizesQuotesAndBidiChars() {
        assertEquals("aimyon", shelfKey("\u2068「Aimyon」\u2069"))
        assertEquals("mirei", shelfKey("『MIREI』"))
        val rows = listOf(
            Shelf("专属电台推荐", arrayOf(Tile("ra.p-77777", "\u2068「米津玄师」\u2069与类似艺人电台", "stations"))),
            Shelf("Fans of Kenshi Yonezu Also Like", arrayOf(Tile("444444", "Album", "albums"))),
        )
        val map = readShelves(rows)
        assertEquals("ra.p-77777", map.getValue("米津玄师").station)
        assertEquals(listOf(FanItem("444444", true)), map.getValue("kenshi yonezu").fans)
    }
}
