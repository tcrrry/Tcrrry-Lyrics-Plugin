package dev.kifranei.ampp.media

import dev.kifranei.ampp.media.HostMixPolicy.Grid
import dev.kifranei.ampp.media.HostMixPolicy.Feature
import dev.kifranei.ampp.media.HostMixPolicy.Voice
import dev.kifranei.ampp.media.HostMixPolicy.Plan
import dev.kifranei.ampp.media.HostMixPolicy.Decision
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35])
class MixMemoryTest {
    private val grid=Grid(emptyList(),emptyList(),128.0,List(361){-18.0},.5)
    private val empty=Grid(emptyList(),emptyList(),null)
    private val d=Decision(Plan(177.0,0.0,2.9,1.0,1.0),"轻融")
    @Test fun coldWarmReverseSettingsAndRestart() = runBlocking {
        val db=Files.createTempDirectory("mix-memory").resolve("test.db").toFile()
        val m=MixMemory(db){emptyMap()}
        m.awaitReady()
        val info=Feature("C major",.9,.8)
        val a=m.learn("123",180.0,grid,grid,info,null)!!
        val b=m.learn("456",180.0,grid,grid,null,null)!!
        val r=m.lookup("123","456",a,b,"auto")
        assertEquals(0,r.hits)
        assertNull(r.prior)
        assertTrue(m.stats().contains("0/2"))
        assertNull(m.lookup("123","456",a,b,"auto").prior)
        m.completed(r.ticket!!,d)
        m.lyrics("123",Voice(1.0,150.0))
        m.close().join()
        val w=MixMemory(db){emptyMap()}
        w.awaitReady()
        val x=w.learn("123",180.0,empty,empty,null,null)!!
        val y=w.learn("456",180.0,grid,grid,null,null)!!
        assertEquals(info,x.song.info)
        assertEquals(128.0,x.song.start!!,.0001)
        assertEquals(-18.0,x.song.tail!!,.0001)
        assertEquals(150.0,x.song.voice!!.last,.001)
        val warm=w.lookup("123","456",x,y,"auto")
        assertEquals(2,warm.hits)
        assertEquals(d,warm.prior)
        assertTrue(w.stats().contains("1/3"))
        assertNull(w.lookup("456","123",y,x,"auto").prior)
        assertNull(w.lookup("123","456",x,y,"manual").prior)
        assertNull(w.lookup(null,"456",null,y,"auto").ticket)
        w.clear()
        w.completed(warm.ticket!!,d)
        w.close().join()
        val clean=MixMemory(db){emptyMap()}
        clean.awaitReady()
        assertTrue(clean.stats(),clean.stats().contains("已完成配对 0 组"))
        assertFalse(clean.learn("123",180.0,grid,grid,null,null)!!.hit)
        clean.close().join()
    }
    @Test fun legacyAndDifferentRecording()=runBlocking {
        val file=Files.createTempDirectory("mix-legacy").resolve("test.db").toFile()
        val old=Feature("A minor",.5,null)
        val m=MixMemory(file){ mapOf("789" to old) }
        m.awaitReady()
        val a=m.learn("789",180.0,grid,grid,null,null)!!
        assertTrue(a.hit)
        assertEquals(old,a.song.info)
        val other=m.learn("789",270.0,empty,empty,null,null)!!
        assertFalse(other.hit)
        assertNull(other.song.info)
        m.close().join()
    }
}
