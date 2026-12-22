package com.tcrrry.artistradio
import org.junit.Test
import org.junit.Assert.*

class Preview10Test {
    private val t=Track("11111","Hello","22222","Artist","Record - EP",albumId="33333",number=1)
    private val b=t.copy(id="11112",title="World",number=2)
    @Test fun albumEligibility() {
        assertEquals(listOf(b),eligibleAlbumTracks(t,listOf(t,b),0))
        assertTrue(eligibleAlbumTracks(t,listOf(t.copy(album="Hello - Single"),b),0).isEmpty())
        assertTrue(eligibleAlbumTracks(t,listOf(t,b.copy(title="Hello (Live)")),0).isEmpty())
        assertTrue(eligibleAlbumTracks(t,listOf(b),0).isEmpty())
        val disc=b.copy(id="11114",disc=2,number=1)
        assertEquals(listOf(b,disc),eligibleAlbumTracks(t,listOf(disc,t,b),0))
    }
    @Test fun mergedSources() {
        val local=StationPool(mapOf("related:22222" to listOf(b,t.copy(id="11113",title="Hello (Live)"))))
        val am=StationPool(mapOf("related:22222" to listOf(t)))
        assertEquals(listOf(t,b),mergeExplorePools(local,am).tracks.values.flatten())
        assertEquals(3,mergeExplorePools(local,am,false).tracks.values.flatten().size)
    }
    @Test fun countAfterFilters() {
        val g=Group()
        val p=StationPool(mapOf("related:22222" to listOf(t,b)))
        val ctx=FamiliarityContext(heardIds=setOf(t.id))
        assertEquals(2,availableCount(p,g,ctx,emptySet()))
        g.fresh=100
        assertEquals(1,availableCount(p,g,ctx,emptySet()))
        assertEquals(0,availableCount(p,g,ctx,setOf(b.id)))
        g.remember(b)
        assertEquals(0,availableCount(p,g,ctx,emptySet()))
        assertTrue(exploreTarget(80)>exploreTarget(10))
    }
    class Entity(val id:String,val title:String,val views:Map<String,Link> = emptyMap(),val type:String="artists")
    class Link(val entities:Array<Entity>)
    @Test fun officialProfile() {
        val view=Link(arrayOf(Entity("22222","self"),Entity("55555","peer"),Entity("55555","peer")))
        val data=profileArtists(Entity("22222","A",mapOf("similar-artists" to view)))!!
        assertEquals(listOf("55555"),data.second.map { it.id })
        assertNull(profileArtists(Entity("22222","A",mapOf("other" to view))))
        val cache=AmExploreStore()
        cache.recordProfileSimilar(data.first,data.second,1000)
        val copied=AmExploreStore()
        copied.loadFromJsonString(cache.toJsonString(1001),1002)
        assertEquals(data.second,copied.profileSimilarFor(data.first,1003))
        assertTrue(copied.profileSimilarFor(data.first,1001+AmExploreTtl.PROFILE_SIMILAR_MS).isEmpty())
    }
    @Test fun negativeActionMemory() {
        val old=QuickSettings()
        assertFalse(old.reduceMode)
        old.days=30
        old.frequency=200
        old.reduction=25
        old.reduceMode=true
        old.negativeArtist=true
        val saved=QuickSettings(old.json())
        assertTrue(saved.reduceMode && saved.negativeArtist)
        assertEquals(25,saved.reduction)
        saved.reduceMode=false
        val again=QuickSettings(saved.json())
        assertFalse(again.reduceMode)
        assertEquals(30,again.days)
        assertEquals(200,again.frequency)
        assertEquals(25,again.reduction)
    }
}
