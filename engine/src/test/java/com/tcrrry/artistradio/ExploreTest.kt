package com.tcrrry.artistradio

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ExploreTest {
    private val t=Track("10001","Test","20001","Ay","EP", albumId="30001",number=1,disc=1,genre="J-Pop")
    private val later=t.copy(id="10002",title="Next",number=2)
    private val extra=t.copy(aid="20002",name="Peer",id="10003",albumId="30002")
    private val group=Group().apply { select(t.aid,true) }

    @Test fun defaultsAndRoundTrip() {
        assertEquals(0,group.explorePct)
        assertEquals(0,group.albumMode)
        group.albumMode=2; group.explorePct=10; group.discovery=3; group.remember(t)
        val copy=Group(group.json())
        assertEquals(2,copy.albumMode)
        assertEquals(10,copy.explorePct)
        assertEquals(3,copy.discovery)
        assertEquals(listOf("30001"),copy.recentAlbums)
        assertEquals(t,Track.read(t.json()))
    }
    @Test fun variantFamiliesAreArtistSpecific() {
        val rules=mapOf(t.family() to 0)
        assertFalse(rules.permits(t.copy(title="Test (Live at Home)")))
        assertFalse(rules.permits(t.copy(title="Test (Club Remix)")))
        assertFalse(rules.permits(t.copy(title="Test - Instrumental")))
        assertTrue(rules.permits(extra))
        assertTrue(rules.permits(later))
        assertTrue(mapOf("s:"+t.id to 0).permits(t.copy(id="10005")))
    }
    @Test fun quotaSurvivesRefills() {
        val engine=Scheduler(Random(10))
        val songs=(1..40).map { extra.copy(id=(40000+it).toString(),title="Extra $it") }
        val rows=mapOf(t.aid to listOf(t,later), EXTRA+extra.aid to songs)
        for(pct in listOf(0,5,10,20,30)) {
            group.explorePct=pct
            val result=listOf(7,13,11,19,50).flatMap { engine.next(group,rows,emptySet(),emptyList(),it) }
            assertEquals(pct,result.count { it.aid==extra.aid })
        }
    }
    @Test fun noExtensionWithoutEligibleSeed() {
        group.explorePct=30
        val rows=mapOf(t.aid to listOf(t),EXTRA+extra.aid to listOf(extra))
        val ctx=FamiliarityContext(preferences=mapOf("a:"+t.aid to 0))
        assertTrue(Scheduler().next(group,rows,emptySet(),emptyList(),20,familiarity=ctx).isEmpty())
    }
    @Test fun extensionRespectsGenreAndExclusions() {
        group.explorePct=10
        val list=listOf(t,extra,extra.copy(aid="20003",name="Third",genre="Country"))
        fun candidates()=extensionPool(group,setOf(t.aid),mapOf(t.aid to listOf(t)),listOf(list),list,emptySet(),emptySet()).tracks
        assertEquals(setOf(EXTRA+extra.aid),candidates().keys)
        group.removed.add(extra.aid)
        assertTrue(candidates().isEmpty())
    }
    @Test fun albumBoundariesAndOrder() {
        group.albumMode=1
        val disc2=t.copy(id="10004",disc=2,title="Last")
        val more=later.copy(albumId="30003",id="10005",title="Other")
        val collections=mapOf(t.albumId to listOf(disc2,later,t),more.albumId to listOf(more))
        val engine=Scheduler(Random(3))
        fun next(c:Track?,q:List<Track>)=engine.next(group,mapOf(t.aid to listOf(t,more)), emptySet(),q,1,c,
            albumLookup={ collections.getValue(it) })
        group.recentAlbums.add(more.albumId)
        assertEquals(listOf(t,later,disc2),next(null,emptyList()))
        assertEquals(listOf(more),next(t,listOf(later,disc2)))
    }
    @Test fun albumNeverReintroducesForbiddenTracks() {
        group.albumMode=1; group.fresh=100
        val ctx=FamiliarityContext(heardIds=setOf(later.id),preferences=mapOf("s:"+extra.id to 0))
        val chosen=Scheduler().next(group,mapOf(t.aid to listOf(t)),emptySet(),emptyList(),20,familiarity=ctx,
            albumLookup={ listOf(t,later,extra.copy(albumId=t.albumId,aid=t.aid)) })
        assertEquals(listOf(t),chosen)
    }
    @Test fun discoveryUsesRealDates() {
        val ctx=FamiliarityContext(lastTimes=mapOf(t.id to 1000L),forgottenBefore=2000L,recentCutoff="2026-04-01")
        assertEquals(1.0,ctx.discoveryBoost(later,3),0.0)
        assertTrue(ctx.discoveryBoost(t,3)>1)
        assertEquals(1.0,ctx.discoveryBoost(t,2),0.0)
        assertTrue(ctx.discoveryBoost(t.copy(release="2026-06-01"),2)>1)
        assertTrue(ctx.discoveryBoost(t.copy(title="Test (feat. B)"),4)>1)
    }
}
