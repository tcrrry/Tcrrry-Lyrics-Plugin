package dev.kifranei.ampp.media

import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.module.automix.*
import dev.amenhancer.plugin.api.PluginCall
import org.junit.Assert.*
import org.junit.Test
import dev.amenhancer.module.hook.AutoMixPlayback
import dev.amenhancer.plugin.api.PluginObservation

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class HostMixHookTest {
    @Test fun smartOnlyAndCleanup() {
        TestPluginContext.attach()
        val ctx = TestPluginContext.current
        MediaRuntime.context = ctx
        try {
            HostMixTuner.options = HostMixOptions(enabled=true,cache=false)
            HostMixTuner.install(java.io.File("unused"))
            assertTrue(HostMixTuner.installed)
            val method = ctx.callbacks.keys.single { it.name == "smartPlan" }
            fun run(old: AutoMixPlan?): PluginCall {
                val call = PluginCall(method,AutoMixPlanner,arrayOf<Any?>(180.0,240.0,AutoMixAnalysis(),AutoMixAnalysis(),true),old,null)
                ctx.callbacks.getValue(method).after(call)
                return call
            }
            assertFalse(run(null).isOutcomeChanged)
            val old = AutoMixPlan(150.0,6.0,18.0,1.0,1.0)
            val updated = run(old).result as AutoMixPlan
            assertTrue(updated.outgoingStart >= 165 && updated.duration <= 10 && updated.incomingStart <= 3)
            assertTrue(HostMixTuner.applied)
            val event = ctx.observers.keys.single { it.name == "event" }
            fun emit(plan: Any) {
                val player = AutoMixPlayback.Player(AutoMixPlayback.Mix(plan))
                ctx.observers.getValue(event).before(PluginObservation(event,AutoMixPlayback(true),
                    arrayOf<Any?>(player,Any(),"start","smart",""),null,null))
            }
            emit(updated.copy())
            assertTrue(HostMixTuner.summary().startsWith("计划"))
            emit(updated)
            assertTrue(HostMixTuner.summary().startsWith("已触发"))
            val activePair = Any()
            val player2 = AutoMixPlayback.Player(AutoMixPlayback.Mix(updated))
            ctx.observers.getValue(event).before(PluginObservation(event,AutoMixPlayback(true),
                arrayOf<Any?>(player2,activePair,"start","smart",""),null,null))
            assertTrue(HostMixTuner.summary().startsWith("已触发"))
            ctx.observers.getValue(event).before(PluginObservation(event,AutoMixPlayback(true),
                arrayOf<Any?>(player2,activePair,"abort","clockStalled",""),null,null))
            assertTrue(HostMixTuner.summary(), HostMixTuner.summary().startsWith("已中断(音频时钟停滞)"))
            HostMixTuner.options = HostMixOptions()
            assertFalse(run(old).isOutcomeChanged)
        } finally { ctx.close() }
        assertFalse(HostMixTuner.installed)
    }

    @Test fun rememberOnlyCompletedHostPlan() {
        TestPluginContext.attach()
        val ctx = TestPluginContext.current
        MediaRuntime.context = ctx
        try {
            HostMixTuner.options=HostMixOptions(enabled=true)
            HostMixTuner.install(java.io.File(ctx.dataDirectory,"legacy.json"))
            val until = System.nanoTime()+5_000_000_000L
            while (HostMixTuner.stats().contains("正在读取") && System.nanoTime()<until) Thread.sleep(10)
            val host=AutoMixPlayback(true)
            val analysis=ctx.observers.keys.single { it.name=="analysis" }
            val event=ctx.observers.keys.single { it.name=="event" }
            val smart=ctx.callbacks.keys.single { it.name=="smartPlan" }
            fun song(id:String):AutoMixAnalysis {
                val result=AutoMixAnalysis()
                val obs=PluginObservation(analysis,host,arrayOf<Any?>(Any(),AutoMixPlayback.Track(id,180.0,Any())),result,null)
                ctx.observers.getValue(analysis).before(obs)
                ctx.observers.getValue(analysis).after(obs)
                return result
            }
            fun transition(state:String) {
                val call=PluginCall(smart,AutoMixPlanner,arrayOf<Any?>(180.0,180.0,song("101"),song("102"),true),
                    AutoMixPlan(150.0,6.0,18.0,1.0,1.0),null)
                ctx.callbacks.getValue(smart).after(call)
                val player=AutoMixPlayback.Player(AutoMixPlayback.Mix(call.result!!))
                val id=Any()
                for (step in listOf("start",state)) ctx.observers.getValue(event).before(
                    PluginObservation(event,host,arrayOf<Any?>(player,id,step,"smart",""),null,null))
            }
            transition("abort")
            assertTrue(HostMixTuner.stats(),HostMixTuner.stats().contains("已完成配对 0 组"))
            transition("complete")
            assertTrue(HostMixTuner.stats(),HostMixTuner.stats().contains("已完成配对 1 组"))
            transition("complete")
            assertTrue(HostMixTuner.stats(),HostMixTuner.stats().contains("1/3"))
            assertTrue(HostMixTuner.stats().contains("4/6"))
            HostMixTuner.options=HostMixTuner.options.copy(blend=2)
            transition("complete")
            assertTrue(HostMixTuner.stats(),HostMixTuner.stats().contains("1/4"))
        } finally { ctx.close() }
    }
}
