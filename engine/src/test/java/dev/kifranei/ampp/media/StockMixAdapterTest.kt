package dev.kifranei.ampp.media

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class StockMixAdapterTest {
    enum class Source { Smart, BeatMatched, FallbackCrossfade }
    data class Plan(val outgoingStartMs: Long=155000, val incomingStartMs: Long=1000,
        val durationMs: Long=20000, val incomingSpanMs: Long=18000,
        val outgoingEndRate: Float=1.03f, val incomingStartRate: Float=0.98f,
        val confidence: Double=0.9, val styleId: Int?=2, val styleName: String?="style",
        val gains: Any?=Any(), val filters: Any?=Any(), val start: Float=0f, val end: Float=1f,
        val effects: Any?=Any(), val dsp: Boolean=true, val filter: Boolean=true, val frame: Boolean=true,
        val a: Any?=Any(), val b: Any?=Any(), val outgoingSpanMs: Long=22000) {
        val incomingDelaySec get() = 0.0
    }
    data class Decision(val plan: Plan=Plan(), val styleId: Int=2, val name: String="style",
        val family: Any?=Any(), val relationship: Double=1.0, val bars: Int=4, val score: Double=.9,
        val source: Source=Source.BeatMatched, val inputSummary: String="", val outgoingEndMs: Long=175000,
        val incomingEndMs: Long=19000, val core: String="CORE27")
    class Track(val catalog: String="42", val durationMs: Long=180000, val apple: Any?=null,
        val genreTree: Any?=null, val observedAssetDurationMs: Long?=null) {
        fun input(a: Any?, b: Any?) = this
    }
    class Inputs(val catalogVeto: Boolean=false, val outgoing: Track=Track(), val incoming: Track=Track()) {
        fun plan(a: Any?, position: Long, logger: Any?) = Decision()
    }
    @Test fun adaptsStockDecisionWithoutRetimingEffectGraph() {
        com.tcrrry.lyrics.plugin.TestPluginContext.attach()
        val ctx = com.tcrrry.lyrics.plugin.TestPluginContext.current
        MediaRuntime.context = ctx
        try {
            val loader = object : ClassLoader(javaClass.classLoader) {
                override fun loadClass(name: String): Class<*> = when {
                    name.endsWith("AutoMixPlayback\$PlanningInputs") -> Inputs::class.java
                    name.endsWith("AutoMixPlayback\$Track") -> Track::class.java
                    else -> super.loadClass(name)
                }
            }
            val adapter = StockMixAdapter(loader, PluginScope())
            val old = Decision()
            assertNull(adapter.readPlan(Inputs(true),old,0))
            assertNull(adapter.readPlan(Inputs(),old.copy(core="CORE26"),0))
            assertNull(adapter.readPlan(Inputs(),old.copy(source=Source.FallbackCrossfade),0))
            val request = requireNotNull(adapter.readPlan(Inputs(),old,120000))
            val changed = adapter.apply(old,request,StockMixAdapter.Window(175.0,0.0,5.0,1.0,1.0)) as Decision
            assertEquals(5000L,changed.plan.durationMs)
            assertEquals(180000L,changed.outgoingEndMs)
            assertEquals(Source.Smart,changed.source)
            assertNull(changed.plan.effects)
            assertNotNull(old.plan.effects)
            assertEquals(20000L,old.plan.durationMs)
        } finally { ctx.close() }
    }
    @Test fun rejectsLateInvalidOrUnboundedTransitionWindows() {
        fun fits(start: Double, into: Double, duration: Double) =
            StockMixAdapter.fits(StockMixAdapter.Window(start,into,duration,1.0,1.0),180.0,120.0,165000)
        assertTrue(fits(170.0,2.0,10.0))
        assertFalse(fits(165.1,2.0,10.0))
        assertFalse(fits(171.0,2.0,10.0))
        assertFalse(fits(170.0,110.0,10.0))
        assertFalse(fits(170.0,Double.NaN,10.0))
        assertFalse(fits(170.0,0.0,0.0))
    }
}
