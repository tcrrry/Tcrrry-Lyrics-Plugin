package dev.amenhancer.module.hook
class AutoMixPlayback(@JvmField var enabled: Boolean) {
    fun onWork(engine: Any) = Unit
    fun setEnabled(value: Boolean) { enabled = value }
}
