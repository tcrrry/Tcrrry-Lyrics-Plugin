package dev.kifranei.ampp.media

import dev.kifranei.ampp.media.HostMixPolicy.Grid
import dev.kifranei.ampp.media.HostMixPolicy.Plan
import dev.kifranei.ampp.media.HostMixPolicy.Voice
import org.junit.Assert.*
import org.junit.Test

class HostMixPolicyTest {
    private val o = HostMixOptions(enabled = true, manual = true)
    private val p = Plan(150.0,6.8,19.4,1.04,1/1.04)
    private val g = Grid((0..360).map { it * .5 }, emptyList(),120.0)
    private fun tune(opts: HostMixOptions) = HostMixPolicy.tune(opts,p,180.0,200.0,g,g)
    @Test fun automaticFollowsHostPhraseAndOffsets() {
        val auto = HostMixOptions(enabled=true)
        val normal = tune(auto)
        assertTrue(tune(auto.copy(timingBias=-1)).out < normal.out)
        assertTrue(tune(auto.copy(timingBias=1)).out > normal.out)
        assertEquals(normal,tune(auto.copy(seconds=4,lead=6,intro=0,tempo=5,sensitivity=20)))
        assertTrue(HostMixPolicy.tune(auto,p.copy(length=12.0),180.0,200.0,g,g).length < normal.length)
        fun length(s: Int) = HostMixPolicy.tune(auto.copy(strictness=s),p,180.0,200.0,g,g.copy(bpm=116.0)).length
        assertTrue((-2..2).map { length(it) }.zipWithNext().all { it.first >= it.second })
        assertTrue(length(-2) > length(2))
        assertTrue((-2..2).map { tune(auto.copy(timingBias=it)).out }.zipWithNext().all { it.first < it.second })
    }
    @Test fun trimOnlyConfirmedSilentEdges() {
        val auto = HostMixOptions(enabled=true)
        fun curve(n:Int, db:Double) = g.copy(step=.5,db=List(n) { if (it < 5 || it >= n-5) db else -18.0 })
        fun mix(db:Double) = HostMixPolicy.tune(auto,p,180.0,200.0,curve(361,db),curve(401,db))
        val quiet = mix(-85.0)
        assertEquals(1.9,quiet.into,1e-6)
        assertEquals(178.1,quiet.out+quiet.length,1e-6)
        assertEquals(tune(auto),mix(-48.0))
        assertEquals(0.0,tune(auto).into,0.0)
        assertEquals(tune(auto),mix(Double.NaN))
        val mismatch = HostMixPolicy.tune(auto,p,180.0,200.0,g,g.copy(bpm=88.0))
        assertEquals(.65,mismatch.length,1e-6)
        val voice = HostMixPolicy.tune(auto,p,180.0,200.0,g,g,right=Voice(0.0,188.0))
        assertEquals(.65,voice.length,1e-6)
    }
    @Test fun optOutKeepsOriginal() { assertSame(p,tune(HostMixOptions())) }
    @Test fun defaultProtectsEnds() {
        val t = tune(o)
        assertTrue(t.out >= 165 && t.into <= 3 && t.length in 7.5..7.6)
        assertEquals(1.0,t.a,0.0)
        assertEquals(1.0,t.b,0.0)
    }
    @Test fun manualSensitivityHasFiveStepsEvenAtPerfectMatch() {
        val levels = listOf(20,40,65,80,100).map { tune(o.copy(sensitivity=it)).length }
        assertTrue(levels.zipWithNext().all { it.second > it.first + .9 })
        assertEquals(10.0,levels.last(),1e-6)
    }
    @Test fun tempoAndIntro() {
        val t = tune(o.copy(tempo=5,intro=0))
        assertEquals(0.0,t.into,0.0)
        assertEquals(p.a,t.a,0.0)
    }
    @Test fun voiceAndSensitivity() {
        val t = HostMixPolicy.tune(o,p,180.0,200.0,g,g,left=Voice(2.0,176.0),right=Voice(1.0,170.0))
        assertEquals(3.0,t.length,0.0)
        assertEquals(0.0,t.into,0.0)
        val slow = g.copy(bpm=95.0)
        assertTrue(HostMixPolicy.tune(o,p,180.0,200.0,g,slow).length < tune(o).length)
        assertTrue(tune(o.copy(sensitivity=20)).length < tune(o).length)
    }
    @Test fun combinationsRespectHostMediaBounds() {
        for (lead in listOf(6,10,15,20,30)) for (seconds in listOf(4,6,8,10,15))
            for (rate in listOf(.96,1.0,1.04)) {
                val t = HostMixPolicy.tune(o.copy(lead=lead,seconds=seconds,tempo=5),p.copy(a=rate,b=1/rate),180.0,200.0,g,g)
                assertTrue(t.out >= 180 - lead && t.length <= seconds)
                assertTrue(t.out + t.length * maxOf(1.0,(t.a+1)/2) <= 180.0)
            }
    }

    private val smart = HostMixOptions(enabled=true)
    private val edge = g.copy(bars=listOf(1.0,2.0),db=List(401){-17.0},step=.5)
    @Test fun autoLimitsMissingEvidenceAndRespectsVocals() {
        val weak = HostMixPolicy.decide(smart,p,180.0,200.0,g,g)
        assertTrue(weak.plan.length in 3.5..5.0)
        val medium = HostMixPolicy.decide(smart,p,180.0,200.0,edge,edge)
        assertTrue(medium.plan.length in 4.5..5.0)
        val vocals = HostMixPolicy.decide(smart,p,180.0,200.0,edge,edge,right=Voice(0.0,190.0))
        assertTrue(vocals.plan.length < 1.0)
        assertTrue(vocals.reason.contains("人声"))
    }
    @Test fun automaticScalesWhenBothVocalWindowsAreKnown() {
        fun choose(bias:Int) = HostMixPolicy.decide(smart.copy(blend=bias),p,180.0,200.0,
            edge,edge,left=Voice(0.0,150.0),right=Voice(25.0,180.0)).plan
        assertTrue(choose(0).length in 8.0..16.0)
        assertTrue((-2..2).map { choose(it).length }.zipWithNext().all { it.first < it.second })
        val original = Plan(161.9,0.0,18.0,1.0,1.0)
        assertSame(original,HostMixPolicy.decide(smart.copy(blend=2),original,180.0,200.0,edge,edge,
            left=Voice(0.0,150.0),right=Voice(25.0,180.0)).plan)
    }
    @Test fun preferenceExtremesCanPassThroughOrStayShort() {
        val loose = smart.copy(smart=false,timingBias=-2,strictness=-2)
        assertSame(p,HostMixPolicy.decide(loose,p,180.0,200.0,g,g).plan)
        assertTrue(HostMixPolicy.decide(loose.copy(timingBias=2),p,180.0,200.0,g,g).plan.length < 2)
    }

    @Test fun fiveDistinctLevelsWithNoLyricsOrLoudness() {
        val auto = (-2..2).map { HostMixPolicy.decide(smart.copy(blend=it),p,180.0,200.0,g,g).plan.length }
        val timed = (2 downTo -2).map { HostMixPolicy.decide(smart.copy(smart=false,timingBias=it),p,180.0,200.0,g,g).plan.length }
        for (levels in listOf(auto,timed)) {
            assertTrue(levels.toString(),levels.zipWithNext().all { it.first < it.second })
            assertTrue(levels.last() - levels.first() > 15)
        }
        assertSame(p,HostMixPolicy.decide(smart.copy(blend=2),p,180.0,200.0,g,g).plan)
    }

    @Test fun immersionGuardsClashesButDoesNotRequireAllMetadata() {
        val high = smart.copy(blend=2)
        assertTrue(HostMixPolicy.decide(high,p,180.0,200.0,g,g.copy(bpm=85.0)).plan.length <= 5.01)
        assertTrue(HostMixPolicy.decide(high,p,180.0,200.0,g,g,left=Voice(1.0,180.0),right=Voice(0.0,180.0)).plan.length <= 3.51)
        assertSame(p,HostMixPolicy.decide(high,p,180.0,200.0,g,g,left=Voice(1.0,180.0)).plan)
    }
    @Test fun pairedFeaturesAffectScoreOnlyWhenEnabled() {
        val x = HostMixPolicy.Feature("C",.0,.0)
        val y = HostMixPolicy.Feature("F#",1.0,1.0)
        val base = HostMixPolicy.decide(smart,p,180.0,200.0,g,g)
        assertEquals(base,HostMixPolicy.decide(smart.copy(cache=false),p,180.0,200.0,g,g,x,y))
        assertEquals(base,HostMixPolicy.decide(smart,p,180.0,200.0,g,g,x,null))
        assertTrue(HostMixPolicy.decide(smart,p,180.0,200.0,g,g,x,y).plan.length < base.plan.length)
    }
    @Test fun boundedHistoryMergesEventsAndSurvivesReopen() = kotlinx.coroutines.runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mix-test").toFile()
        val file = java.io.File(dir,"history.txt")
        val history = HostMixHistory { file }
        val d = HostMixPolicy.Decision(p,"test")
        repeat(101) { history.update(HostMixHistory.Entry(d,"plan-$it"),"计划",0) }
        val e = HostMixHistory.Entry(d,"final")
        history.update(e,"计划",0)
        history.update(e,"开始",1000)
        history.update(e,"完成",4300)
        history.awaitClose()
        val reopened = HostMixHistory { file }
        reopened.awaitClose()
        assertEquals(100,file.readLines().size)
        assertEquals(history.snapshot,reopened.snapshot)
        assertTrue(history.snapshot.contains("完成 · 经过3.3秒 · final"))
        assertFalse(history.snapshot.contains("plan-0"))
        file.delete()
        dir.delete()
        Unit
    }

    @Test fun core27WideTempoAndLongPlansAreTunedInsteadOfBounced() {
        val stretched = Plan(150.0, 2.0, 22.0, 1.12, 0.89)
        val tunedAuto = HostMixPolicy.decide(smart.copy(blend = 0), stretched, 180.0, 200.0, edge, edge)
        assertNotEquals("保留原版计划", tunedAuto.reason)
        assertTrue("Expected shortened plan, got ${tunedAuto.plan.length}", tunedAuto.plan.length < 10.0)

        val tunedManual = HostMixPolicy.decide(o.copy(seconds = 8, tempo = 3), stretched, 180.0, 200.0, edge, edge)
        assertNotEquals("保留原版计划", tunedManual.reason)
        assertTrue(tunedManual.plan.length <= 8.01)
        assertEquals(1.0, tunedManual.plan.a, 0.0)
        assertEquals(1.0, tunedManual.plan.b, 0.0)

        val long42 = Plan(135.0, 10.0, 42.1, 1.0, 1.0)
        val shortened = HostMixPolicy.decide(smart.copy(blend = -1), long42, 180.0, 200.0, edge, edge)
        assertNotEquals("保留原版计划", shortened.reason)
        assertTrue(shortened.plan.length < 5.0)
    }

    @Test fun dualDeckGuardYieldsOnlyForSingleEndpointModesAndHistoryKeepsAbortReason() = kotlinx.coroutines.runBlocking {
        assertFalse(AutoMixDualDeckGuard.shouldBlockDualDeck(usbExclusiveBlocked = false, singActive = false))
        assertEquals(AutoMixDualDeckGuard.YieldReason.USB_EXCLUSIVE,
            AutoMixDualDeckGuard.currentYieldReason(usbExclusiveBlocked = true, singActive = false))
        assertEquals(AutoMixDualDeckGuard.YieldReason.SING_SEPARATION,
            AutoMixDualDeckGuard.currentYieldReason(usbExclusiveBlocked = false, singActive = true))
        assertEquals("USB独占避让",
            HostMixTuner.describeEventDetail("sequential", AutoMixDualDeckGuard.YieldReason.USB_EXCLUSIVE))
        assertEquals("音频时钟停滞",
            HostMixTuner.describeEventDetail("clockStalled", AutoMixDualDeckGuard.YieldReason.NONE))

        val dir = java.nio.file.Files.createTempDirectory("mix-abort-test").toFile()
        val file = java.io.File(dir, "history.txt")
        val history = HostMixHistory { file }
        val d = HostMixPolicy.Decision(p, "test")
        val dup1 = HostMixHistory.Entry(d, "same-plan")
        val dup2 = HostMixHistory.Entry(d, "same-plan")
        history.update(dup1, "计划", 0)
        history.update(dup2, "计划", 10)
        history.update(dup2, "开始", 1000)
        history.update(dup2, "中断(音频时钟停滞)", 1930)
        history.awaitClose()
        val lines = file.readLines()
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("中断(音频时钟停滞) · 经过0.93秒 · same-plan"))
        file.delete()
        dir.delete()
        Unit
    }
}
