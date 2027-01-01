package dev.kifranei.ampp.media

import java.lang.ref.WeakReference
import kotlin.math.roundToLong

/** Stock 1.7.6 runs PlanningInputs.plan on its planning worker. Never touch audio buffers. */
internal class StockMixAdapter(loader: ClassLoader, scope: PluginScope) {
    private val owner = "dev.amenhancer.module.hook.AutoMixPlayback"
    private val inputs = loader.loadClass(owner + "\$PlanningInputs")
    val method = inputs.declaredMethods.single { it.name == "plan" && it.parameterCount == 3 }
    private val decision = method.returnType
    private val copyDecision = decision.declaredMethods.single { it.name == "copy" && it.parameterCount == 12 }
    private val copyPlan = copyDecision.parameterTypes[0].declaredMethods.single { it.name == "copy" && it.parameterCount == 20 }
    private val smart = copyDecision.parameterTypes[7].getField("Smart").get(null)
    private val veto = inputs.getMethod("getCatalogVeto")
    private val ids = ArrayDeque<Pair<WeakReference<Any>, String>>()
    private val fields = java.util.concurrent.ConcurrentHashMap<Pair<Class<*>, String>, java.lang.reflect.Field>()
    private fun Any.read(name: String): Any? = fields.getOrPut(javaClass to name) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }
    }.get(this)
    private fun Any.number(name: String) = (read(name) as? Number)?.toDouble()
    init {
        val track = loader.loadClass(owner + "\$Track")
        val input = track.declaredMethods.single { it.name == "input" && it.parameterCount == 2 }
        check(MediaRuntime.observeMethod(input, object: PluginMethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!HostMixTuner.options.enabled) return
                val obj = param.result ?: return
                val id = param.thisObject?.read("catalog") as? String ?: return
                synchronized(ids) {
                    if (ids.size >= 16) ids.removeFirst()
                    ids.addLast(WeakReference(obj) to id)
                }
            }
        }, scope))
        // Core 27 adds audio analysis through CupertinoTrack.copy before planning.
        input.returnType.declaredMethods.singleOrNull {
            it.name == "copy" && it.returnType == input.returnType && it.parameterCount == 8
        }?.let { copy ->
            MediaRuntime.observeMethod(copy, object: PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!HostMixTuner.options.enabled) return
                    val original = param.thisObject ?: return
                    val obj = param.result ?: return
                    synchronized(ids) {
                        val id = ids.lastOrNull { it.first.get() === original }?.second ?: return
                        if (ids.size >= 16) ids.removeFirst()
                        ids.addLast(WeakReference(obj) to id)
                    }
                }
            }, scope)
        }
    }
    private class Seconds(val times: LongArray): AbstractList<Double>(), RandomAccess {
        override val size get() = times.size
        override fun get(index: Int) = times[index] / 1000.0
    }
    class Window(val outgoingStart: Double, val incomingStart: Double, val duration: Double,
        val outgoingEndRate: Double, val incomingStartRate: Double)
    inner class Side(track: Any, val contextKey: String) {
        val catalog = synchronized(ids) { ids.lastOrNull { it.first.get() === track }?.second }
        val duration = (track.number("observedAssetDurationMs") ?: requireNotNull(track.number("durationMs"))) / 1000
        private val data = track.read("apple")
        val beats = (data?.read("beatsMs") as? LongArray)?.let(::Seconds).orEmpty()
        val bars = (data?.read("barsMs") as? LongArray)?.let(::Seconds).orEmpty()
        val beginningBpm = data?.number("bpmBeginning")
        val endingBpm = data?.number("bpmEnding")
        val mainBpm = data?.number("bpm")
        @Suppress("UNCHECKED_CAST")
        val loudness = (data?.read("loudnessCurve") as? List<Double>).orEmpty()
        val loudnessStep = if (loudness.size > 1) duration / (loudness.size - 1) else 0.0
        val key = data?.read("key") as? String
        val energy = data?.number("energy")
        val dance = data?.number("danceability")
        private val vocals = data?.read("vocalActivity") as? List<*>
        val first = vocals?.firstOrNull()?.number("startMs")?.div(1000)
        val last = vocals?.lastOrNull()?.number("endMs")?.div(1000)
        val genre = track.read("genreTree")?.read("mainId")
    }
    class Request(val a: Side, val b: Side, val window: Window, val position: Long)
    fun readPlan(input: Any, result: Any, position: Long): Request? {
        if (veto.invoke(input) == true || result.read("core").toString() != "CORE27" ||
            result.read("source").toString().startsWith("Fallback")) return null
        val p = requireNotNull(result.read("plan"))
        val key = listOf("core","styleId","source").joinToString("/") { result.read(it).toString() } +
            "/"+p.javaClass.getMethod("getIncomingDelaySec").invoke(p)+"/"+p.read("outgoingSpanMs")+"/"+p.read("incomingSpanMs")
        val a = Side(requireNotNull(input.read("outgoing")), key)
        val b = Side(requireNotNull(input.read("incoming")), key)
        val window = Window(p.number("outgoingStartMs")!!/1000,p.number("incomingStartMs")!!/1000,
            p.number("durationMs")!!/1000,p.number("outgoingEndRate")!!,p.number("incomingStartRate")!!)
        return Request(a,b,window,position)
    }
    fun apply(base: Any, request: Request, w: Window): Any? {
        if (!fits(w,request.a.duration,request.b.duration,request.position)) return null
        val p = requireNotNull(base.read("plan"))
        val start = (w.outgoingStart*1000).roundToLong()
        val into = (w.incomingStart*1000).roundToLong()
        val length = (w.duration*1000).roundToLong()
        // Absolute DSP envelopes belong to the original window only.
        val label = "Tcrrry equal power"
        val short = copyPlan.invoke(p,start,into,length,0L,1f,1f,p.read("confidence"),1,label,
            null,null,0f,1f,null,false,false,false,null,null,0L)
        return copyDecision.invoke(base,short,1,label,null,1.0,0,base.read("score"),smart,
            base.read("inputSummary"),start+length,into+length,base.read("core"))
    }
    companion object {
        fun fits(w: Window, end: Double, next: Double, position: Long) =
            w.duration in .60..32.0 && w.outgoingStart in 0.0..end && w.incomingStart in 0.0..next &&
            w.outgoingStart*1000 >= position+300 && w.outgoingStart+w.duration <= end+.001 &&
            w.incomingStart+w.duration <= next-.20
    }
}
