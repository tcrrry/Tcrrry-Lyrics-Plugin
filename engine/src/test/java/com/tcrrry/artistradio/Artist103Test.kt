package com.tcrrry.artistradio
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class Artist103Test {
    private val artist = Artist("10001","MIREI")
    private val tracks = (1..30).map { Track((20000+it).toString(),"Song $it",artist.id,artist.name) }
    private val pool = mapOf(artist.id to tracks)
    private val g=Group().apply { manual.add(artist.id) }
    private val s=Scheduler(Random(42))
    private fun draw(n:Int,ctx:FamiliarityContext)=s.next(g,pool,emptySet(),emptyList(),n,familiarity=ctx)
    @Test fun noUnheardAt100(){
        g.fresh=100
        assertTrue(draw(20,FamiliarityContext(heardIds=tracks.map{it.id}.toSet())).isEmpty())
    }
    @Test fun noKnownAtZero(){
        g.fresh=0
        assertTrue(draw(20,FamiliarityContext()).isEmpty())
    }
    @Test fun missingReferenceShouldNotSubstituteLibrary(){
        g.freshMode=FreshMode.OUTSIDE_PLAYLIST
        g.freshPlaylistId="reference"
        g.fresh=0
        assertTrue(draw(10,FamiliarityContext(libraryIds=tracks.map{it.id}.toSet())).isEmpty())
    }
    @Test fun differentIdSameDisplayName(){
        assertFalse(g.accept(tracks.first().copy(aid="99999"),artist,emptySet(),emptySet()))
    }
    @Test fun tinyFamiliarPool(){
        g.fresh=50
        val out=draw(20,FamiliarityContext(heardIds=setOf(tracks.first().id)))
        println("One familiar song in first 20: "+out.count{it.id==tracks.first().id})
        assertTrue(out.count{it.id==tracks.first().id}<=2)
    }
    @Test fun rollover(){
        g.fresh=-1
        val prev=draw(21,FamiliarityContext())
        prev.take(12).forEach{g.remember(it)}
        val next=s.next(g,pool,emptySet(),prev.drop(12),11)
        assertEquals(30,(prev+next).take(30).distinctBy{it.id}.size)
    }
    @Test fun largeStationColdStartAndRollover(){
        val rows=(10001..10120).map { i ->
            val a=Artist(i.toString(),"Artist $i")
            val all=(1..100).map{j-> Track((i*1000+j).toString(),"Track $j",a.id,a.name)}
            a.id to Triple(a,all.take(10),all)
        }
        val start=System.nanoTime()
        val small=filterStationRows(g,rows,emptySet(),emptySet(),true)
        val first=s.next(g,small,emptySet(),emptyList(),21)
        val elapsed=System.nanoTime()-start
        assertEquals(32,small.size)
        assertEquals(21,first.distinctBy{it.id}.size)
        val full=filterStationRows(g,rows,emptySet(),emptySet(),false)
        assertEquals(120,full.size)
        var queue=first
        repeat(12) {
            queue.take(12).forEach{g.remember(it)}
            val left=queue.drop(12)
            queue=left+s.next(g,full,emptySet(),left,21-left.size)
            assertEquals(21,queue.distinctBy{it.id}.size)
        }
        println("120 artists / 12000 tracks, first selection ms="+elapsed/1000000)
    }
}
