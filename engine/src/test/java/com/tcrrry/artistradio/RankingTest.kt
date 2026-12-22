package com.tcrrry.artistradio

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class RankingTest {
    private val a = Track("10001","Seed","20001","A",genre="J-Pop")
    private val b = a.copy(id="10002",aid="20002",name="B")
    private val c = a.copy(id="10003",aid="20003",name="C")
    private val g = Group().apply { select(a.aid,true); explorePct=20 }
    private fun songs(t:Track)=(1..50).map { t.copy(id=t.id+it,title=t.name+" "+it) }
    private val base = mapOf(a.aid to songs(a))
    private fun pool(lists:List<List<Track>>,lib:List<Track>) =
        extensionPool(g,setOf(a.aid),base,lists,lib,emptySet(),emptySet())
    private fun play(p:StationPool,n:Int=100)=Scheduler(Random(71)).next(g,base+p.tracks,
        emptySet(),emptyList(),n,relevance=p.relevance)

    @Test fun strongPeerReceivesMoreSlots() {
        val p=pool(List(8){listOf(a,b)},songs(b)+songs(c))
        val results=play(p)
        println("sample 100 "+results.groupingBy { it.name }.eachCount())
        assertEquals(80,results.count { it.name=="A" })
        assertTrue(results.count { it.name=="B" }>results.count { it.name=="C" })
        assertTrue(results.zipWithNext().none { (x,y)->x.name!="A" && y.name!="A" })
        val positions=results.mapIndexedNotNull { i,t->if(t.name!="A") i else null }
        assertTrue(positions.zipWithNext { x,y-> y-x }.distinct().size>1)
    }
    @Test fun sparsePoolYieldsToSeed() {
        val result=play(pool(emptyList(),listOf(c)),30)
        val slots=result.mapIndexedNotNull { i,t -> if(t.aid==c.aid)i+1 else null }
        println("sample sparse "+slots)
        assertEquals(1,slots.size)
        assertEquals(29,result.count{it.aid==a.aid})
    }
    @Test fun missingAndMismatchedGenresAndDislikes() {
        for (x in listOf(b.copy(genre=""), b.copy(genre="Mandopop"), b.copy(likeState=-1))) {
            assertTrue(pool(listOf(listOf(a,x)),listOf(x)).tracks.isEmpty())
        }
    }
    @Test fun playlistCannotUndoLocalDislikeOrBlockedCoLead() {
        assertTrue(pool(listOf(listOf(a,b)),listOf(b.copy(likeState=-1))).tracks.isEmpty())
        val duet=b.copy(name="B & C")
        val p=extensionPool(g,setOf(a.aid),base,listOf(listOf(a,duet)),emptyList(),emptySet(),setOf("c"))
        assertTrue(p.tracks.isEmpty())
    }
    @Test fun noDuplicatePlaylistVotes() {
        val once=pool(listOf(listOf(a,b)),listOf(c))
        val many=pool(listOf(listOf(a)+songs(b)),songs(c))
        assertEquals(once.relevance,many.relevance)
    }
    @Test fun cooldownSurvivesRefillAndRestart() {
        val p=pool(emptyList(),listOf(b))
        val tracks=play(p,10)
        assertEquals(1,tracks.count { it.aid==b.aid })
        val refill=Scheduler(Random(3)).next(g,base+p.tracks,emptySet(),tracks,15,relevance=p.relevance)
        assertTrue(refill.none { it.aid==b.aid })
        g.remember(b)
        assertTrue(play(p,20).none { it.aid==b.aid })
    }
    @Test fun noGenreOnlyPopFallback() {
        val popular=a.copy(genre="Pop")
        val peer=b.copy(genre="Pop")
        val p=extensionPool(g,setOf(a.aid),mapOf(a.aid to listOf(popular)),emptyList(),listOf(peer),emptySet(),emptySet())
        assertTrue(p.tracks.isEmpty())
    }
}
