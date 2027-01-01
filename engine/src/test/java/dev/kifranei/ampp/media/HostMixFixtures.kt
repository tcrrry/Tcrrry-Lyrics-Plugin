package dev.amenhancer.module.automix

class AutoMixAnalysis(val beats: List<Double> = emptyList(), val bars: List<Double> = emptyList(),
    val beginningBpm: Double? = null, val endingBpm: Double? = null, val mainBpm: Double? = 120.0)
data class AutoMixPlan(val outgoingStart: Double, val incomingStart: Double, val duration: Double,
    val outgoingEndRate: Double, val incomingStartRate: Double)
object AutoMixPlanner {
    fun smartPlan(a: Double,b: Double,x: AutoMixAnalysis,y: AutoMixAnalysis,allow: Boolean): AutoMixPlan? = null
}
