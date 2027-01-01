package dev.amenhancer.module.hook
class AutoMixPlayback(@JvmField var enabled: Boolean) {
    fun onWork(engine: Any) = Unit
    fun setEnabled(value: Boolean) { enabled = value }
    class Track(val catalog:String, val duration:Double, val item:Any)
    fun analysis(control:Any,track:Track):dev.amenhancer.module.automix.AutoMixAnalysis? = null
    class Token(val pluginWindow:Any)
    class Mix(val plan: Any) { val decision=Token(plan) }
    class Player(val mix: Mix)
    fun event(player: Player, id: Any, state: String, detail: String, fields: String) = Unit
}
