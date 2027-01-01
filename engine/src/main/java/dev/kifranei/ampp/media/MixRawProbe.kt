package dev.kifranei.ampp.media

import dev.kifranei.ampp.media.HostMixPolicy.Feature

/** Only observes the raw result of the host's own lookup during its analysis callback. */
internal class MixRawProbe {
    private class Slot(val item:Any, var raw:Any?=null)
    private val current = ThreadLocal<Slot>()
    fun install(scope:PluginScope) {
        val cls = MediaRuntime.context.hostClassLoader.loadClass("com.apple.android.music.playback.player.PlayerAudioFadeControl")
        val read = cls.declaredMethods.single { it.name=="getAudioAnalysis" && it.parameterCount==1 &&
            it.parameterTypes[0].simpleName=="PlayerMediaItem" }
        MediaRuntime.observeMethod(read,object: PluginMethodHook(){
            override fun afterHookedMethod(param:MethodHookParam) {
                val slot = current.get() ?: return
                if (slot.item === param.args[0]) slot.raw=param.result
            }
        },scope)
    }
    fun begin(item:Any) = current.set(Slot(item))
    fun finish():Feature? {
        val slot = current.get()
        current.remove()
        val raw = slot?.raw ?: return null
        fun main(name:String):Any? = runCatching {
            val obj = raw.javaClass.getMethod(name).invoke(raw)
            field(obj,"main")
        }.getOrNull()
        fun number(name:String) = (main(name) as? Number)?.toDouble()?.takeIf { it in 0.0..1.0 }
        val key = main("getKey")
        val tonic = field(key,"tonic") as? String
        val mode = field(key,"mode") as? String
        return Feature(if (tonic!=null && mode!=null) "$tonic $mode" else null,
            number("getEnergy"),number("getDanceability"))
    }
    private fun field(obj:Any?,name:String):Any? {
        var cls:Class<*> = obj?.javaClass ?: return null
        while (cls != Any::class.java) {
            val f = runCatching { cls.getDeclaredField(name) }.getOrNull()
            if (f!=null) return runCatching { f.isAccessible=true; f.get(obj) }.getOrNull()
            cls=cls.superclass ?: break
        }
        return null
    }
}
