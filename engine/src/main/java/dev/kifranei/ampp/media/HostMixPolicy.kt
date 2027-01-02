package dev.kifranei.ampp.media

import kotlin.math.abs

internal data class HostMixOptions(
    val enabled: Boolean = false,
    val smart: Boolean = true,
    val blend: Int = 0,
    val manual: Boolean = false,
    val timingBias: Int = 0,
    val strictness: Int = 0,
    val seconds: Int = 10,
    val lead: Int = 15,
    val intro: Int = 3,
    val sensitivity: Int = 65,
    val tempo: Int = 3,
    val vocals: Boolean = true,
    val cache: Boolean = true,
)

internal object HostMixPolicy {
    internal const val MIN_HOST_PLAN_LENGTH = 0.6
    internal const val MAX_HOST_PLAN_LENGTH = 60.0
    internal const val MIN_HOST_TEMPO_RATE = 0.80
    internal const val MAX_HOST_TEMPO_RATE = 1.25

    data class Plan(val out: Double, val into: Double, val length: Double, val a: Double, val b: Double)
    data class Grid(val beats: List<Double>, val bars: List<Double>, val bpm: Double?,
                    val db: List<Double> = emptyList(), val step: Double = 0.0, val cachedDb: Double? = null)
    data class Feature(val key: String?, val energy: Double?, val dance: Double?)
    data class Voice(val first: Double, val last: Double)

    private fun fit(a: Grid, b: Grid, x: Feature?, y: Feature?): Double {
        var total = 0.0
        var weights = 0.0
        fun add(weight: Double, value: Double) {
            if (value.isFinite()) { total += weight * value.coerceIn(0.0, 1.0); weights += weight }
        }
        if (a.bpm != null && b.bpm != null && a.bpm > 0 && b.bpm > 0) {
            val r = a.bpm / b.bpm
            add(.3, 1 - minOf(abs(r - 1), abs(r * 2 - 1), abs(r / 2 - 1)) / .25)
        }
        if (!x?.key.isNullOrBlank() && !y?.key.isNullOrBlank())
            add(.4, TransitionPlanner.camelotCompatibilityScore(x?.key, y?.key).toDouble())
        if (x?.energy != null && y?.energy != null) add(.2, 1 - abs(x.energy - y.energy))
        if (x?.dance != null && y?.dance != null) add(.1, 1 - abs(x.dance - y.dance))
        return if (weights > 0) total / weights else 1.0
    }

    // Sorted host grids. Visit only the two neighbours, never rescore the full Cartesian product.
    private fun snap(g: Grid, target: Double, low: Double, high: Double): Double {
        var best = target
        var cost = .65
        fun consider(points: List<Double>, penalty: Double) {
            val i = points.binarySearch(target).let { if (it < 0) -it - 1 else it }
            for (j in i-1..i) {
                val t = points.getOrNull(j) ?: continue
                val score = abs(t - target) + penalty
                if (t in low..high && score < cost) { best = t; cost = score }
            }
        }
        consider(g.bars, 0.0)
        consider(g.beats, .15)
        return best
    }

    // Only trim a contiguous near-silent edge. Keep a margin before the first audible sample.
    private fun quietEdge(g: Grid, duration: Double, tail: Boolean): Double {
        if (g.step !in .45.. .55 || g.db.size < 8 || abs(g.db.lastIndex * g.step - duration) > .25) return 0.0
        for (i in 0..minOf(18, g.db.lastIndex)) {
            val db = g.db[if (tail) g.db.lastIndex - i else i]
            if (!db.isFinite() || db !in -200.0..20.0) return 0.0
            if (db > -65.0) return if (i < 3) 0.0 else minOf(6.0, (i - 1) * g.step - .1)
        }
        return 0.0
    }

    private fun natural(o: HostMixOptions, p: Plan, end: Double, next: Double, a: Grid, b: Grid,
                        score: Double, left: Voice?, right: Voice?): Plan {
        val last = left?.last?.takeIf { o.vocals && it in 0.1..end }
        val first = right?.first?.takeIf { o.vocals && it in 0.0..next }
        val tail = minOf(quietEdge(a,end,true), end - (last ?: 0.0), end * .25)
        val intro = minOf(quietEdge(b,next,false), first ?: next, next * .25)
        val bpmA = a.bpm ?: 0.0
        val bpmB = b.bpm ?: 0.0
        val ratio = bpmA / bpmB
        val gap = minOf(abs(ratio-1),abs(ratio/2-1),abs(ratio*2-1))
        val tolerance = .08 - .025 * o.strictness.coerceIn(-2,2)
        val fit = if (bpmA in 30.0..350.0 && bpmB in 30.0..350.0)
            (1 - gap / tolerance).coerceIn(0.0,1.0) * score else 0.0
        val phrase = (p.length / 8).coerceIn(1.25,2.5)
        val target = (phrase - .5 * o.timingBias.coerceIn(-2,2)).coerceAtLeast(.65)
        var overlap = .65 + (target - .65) * fit
        if (last != null) overlap = minOf(overlap, maxOf(.65,end - tail - last))
        if (first != null) overlap = minOf(overlap, maxOf(.65,first - intro))
        val finish = end - maxOf(.1,tail)
        val cap = minOf(overlap,finish - p.out, next - intro - .3)
        if (cap < .65) return p.copy(out=end-.75, into=0.0, length=.65, a=1.0,b=1.0)
        val start = finish - cap
        val out = if (fit > .3) snap(a,start,start,minOf(start + .22,finish - .65)) else start
        return Plan(out,intro,finish - out,1.0,1.0)
    }

    fun tune(o: HostMixOptions, p: Plan, end: Double, next: Double, a: Grid, b: Grid,
             x: Feature? = null, y: Feature? = null, left: Voice? = null, right: Voice? = null): Plan {
        if (!o.enabled || !end.isFinite() || !next.isFinite() || minOf(end, next) < 4 ||
            p.length !in MIN_HOST_PLAN_LENGTH..MAX_HOST_PLAN_LENGTH ||
            p.out !in 0.0..end || p.into !in 0.0..next ||
            p.a !in MIN_HOST_TEMPO_RATE..MAX_HOST_TEMPO_RATE ||
            p.b !in MIN_HOST_TEMPO_RATE..MAX_HOST_TEMPO_RATE) return p
        val score = fit(a,b,if (o.cache) x else null,if (o.cache) y else null)
        if (!o.manual) return natural(o,p,end,next,a,b,score,left,right)
        if (p.length < 3.0) return p
        val sensitivity = o.sensitivity.coerceIn(0,100) / 100.0
        val confidence = sensitivity * (.35 + .65 * score)
        val match = confidence >= .45 && maxOf(abs(p.a-1),abs(p.b-1)) <= o.tempo.coerceIn(0,5) / 100.0 + 1e-8
        val ra = if (match) p.a else 1.0
        val rb = if (match) p.b else 1.0
        val lead = minOf(end, o.lead.coerceIn(5,30).toDouble())
        val limit = minOf(p.length, o.seconds.coerceIn(3,20).toDouble(), lead - .6)
        var len = 3 + (limit - 3) * confidence
        var intro = minOf(p.into, o.intro.coerceIn(0,12).toDouble(), next * .25)
        if (o.vocals) {
            val floor = 3.0 + (sensitivity - .65).coerceAtLeast(0.0) * 16
            if (left != null && left.last in 0.1..end) len = minOf(len, maxOf(floor, end - left.last - .3))
            if (right != null && right.first in 0.0..next) {
                intro = minOf(intro, maxOf(0.0, right.first - len))
                len = minOf(len, maxOf(floor, right.first - intro))
            }
        }
        val into = if (intro == p.into) intro else snap(b, intro, 0.0, intro)
        val budgetA = maxOf(1.0, (1 + ra) / 2)
        val budgetB = maxOf(1.0, (1 + rb) / 2)
        len = minOf(len, (next - into - .3) / budgetB, (end - p.out - .1) / budgetA)
        if (len < 3.0) return p
        val low = maxOf(end - lead, p.out)
        val high = end - len * budgetA - .05
        if (high < low) return p
        val target = maxOf(low, high - .45)
        val out = snap(a, target, low, high)
        return Plan(out, into, len, ra, rb)
    }
    data class Decision(val plan: Plan, val reason: String) {
        val kind get() = when {
            plan.length < 1 -> "短接"
            plan.length < 3 -> "轻融"
            plan.length < 8 -> "衔接"
            else -> "长混"
        }
        val badge get() = "$kind · ${kotlin.math.round(plan.length * 10) / 10}秒"
    }

    // Bounded edge sampling only; never ask the decoder for audio.
    internal fun edgeDb(g: Grid, time: Double, direction: Int): Double? {
        if (g.step !in .45..0.55 || g.db.size < 8) return null
        val anchor = (time / g.step).toInt()
        var sum = 0.0
        for (i in 1..4) {
            val db = g.db.getOrNull(anchor + i * direction) ?: return null
            if (db !in -90.0..10.0) return null
            sum += db
        }
        return sum / 4
    }

    fun decide(o: HostMixOptions, p: Plan, end: Double, next: Double, a: Grid, b: Grid,
               x: Feature? = null, y: Feature? = null, left: Voice? = null, right: Voice? = null): Decision {
        if (!o.enabled || !end.isFinite() || !next.isFinite() || minOf(end,next) < 4 ||
            p.length !in MIN_HOST_PLAN_LENGTH..MAX_HOST_PLAN_LENGTH ||
            p.out !in 0.0..end || p.into !in 0.0..next ||
            p.a !in MIN_HOST_TEMPO_RATE..MAX_HOST_TEMPO_RATE ||
            p.b !in MIN_HOST_TEMPO_RATE..MAX_HOST_TEMPO_RATE) return Decision(p,"保留原版计划")
        if (o.manual) {
            val t = tune(o,p,end,next,a,b,x,y,left,right)
            val limited = o.vocals && ((left != null && left.last in 0.1..end && end-left.last <= t.length+.31) ||
                (right != null && right.first in 0.0..next && right.first-t.into <= t.length+.31))
            return Decision(t,if (limited) "手动 · 人声保护" else "手动 · 按时长和契合度调整")
        }
        if (!o.smart && o.timingBias == -2 && o.strictness == -2) return Decision(p,"更早和宽松，沿用 AM++ 原版")
        val neutral = if (o.smart) o.copy(timingBias=0,strictness=0) else o
        val short = tune(neutral,p,end,next,a,b,x,y,left,right)
        val finish = short.out + short.length
        val first = right?.first?.takeIf { o.vocals && it in 0.0..next }
        val last = left?.last?.takeIf { o.vocals && it in 0.1..end }
        val room = minOf(finish - (last ?: 0.0), (first ?: next) - short.into)
        val bpmA = a.bpm ?: 0.0
        val bpmB = b.bpm ?: 0.0
        val ratio = bpmA / bpmB
        val gap = if (bpmA in 30.0..350.0 && bpmB in 30.0..350.0)
            minOf(abs(ratio-1),abs(ratio/2-1),abs(ratio*2-1)) else 1.0
        val score = fit(a,b,x.takeIf { o.cache },y.takeIf { o.cache })
        val dbA = edgeDb(a,finish,-1) ?: a.cachedDb
        val dbB = edgeDb(b,short.into,1) ?: b.cachedDb
        val delta = if (dbA != null && dbB != null) abs(dbA-dbB) else null
        val knownTempo = bpmA in 30.0..350.0 && bpmB in 30.0..350.0
        val both = last != null && first != null
        val bias = if (o.smart) o.blend.coerceIn(-2,2) else -o.timingBias.coerceIn(-2,2)
        val strict = if (o.smart) -bias else o.strictness.coerceIn(-2,2)
        val clash = both && room < 1.0 && first!! - short.into < 1.0 && finish - last!! < 1.0
        val hardMismatch = (knownTempo && gap > .20) || (delta != null && delta > 25) ||
            (score < .25 && knownTempo && gap > .1)
        if (o.smart && bias == 2 && !hardMismatch && !clash)
            return Decision(p,"沉浸 · 沿用 AM++ 节拍、切入点和变速")
        val tempoFit = if (!knownTempo) .7 else (1 - gap / (.18 - .04 * strict)).coerceIn(0.0,1.0)
        val levels = if (delta == null) .70 else (1 - delta / 28).coerceIn(0.0,1.0)
        val quality = (.45 * tempoFit + .35 * score + .20 * levels - .075 * strict).coerceIn(.0,1.0)
        val evidence = both && knownTempo && gap <= .035 && delta != null && delta < 9
        val target = if (o.smart) when (bias) {
            -2 -> .65 + quality * .85
            -1 -> 1.0 + quality * 2.2
            0 -> if (evidence) minOf(12.0,p.length * .55) * quality else 1.8 + 3.2 * quality
            1 -> 4.0 + quality * minOf(12.0,p.length * .55)
            else -> 8.0 + quality * 8
        } else when (bias) {
            -2 -> .65 + .25 * quality
            -1 -> 1.0 + .8 * quality
            0 -> 1.5 + 2.5 * quality
            1 -> 4.0 + 7.5 * quality
            else -> p.length * (.45 + .55 * quality)
        }
        // Zero lyric headroom is often an estimated final timestamp. Strong modes
        // tolerate some overlap, but two simultaneous voices still limit the mix.
        val allowance = when (bias) { -2 -> .65; -1 -> 1.0; 0 -> 1.8; 1 -> 6.0; else -> 10.0 }
        val voiceCap = if (room < 1 && bias <= 0) .75 else if (clash) minOf(allowance,3.5) else maxOf(room,allowance)
        val safety = when {
            hardMismatch -> when (bias) { 2 -> 5.0; 1 -> 3.0; else -> 1.25 }
            !o.smart && strict > 0 && quality < .52 -> if (strict == 2) 1.0 else 2.5
            else -> 32.0
        }
        val len = minOf(target,voiceCap,safety,p.length,finish-p.out,next-short.into-.3)
        if (len < .65) return Decision(short,"按可用时长短接")
        val start = finish - len
        val out = if (len < 1.5) start else snap(a,start,start,minOf(start+.25,finish-.65))
        val reason = when {
            len == safety -> "节奏或响度差距较大"
            len == voiceCap -> "根据歌词限制人声重叠"
            !o.smart -> "按时机和混音条件调整"
            bias == 1 -> "稍强 · 优先延长融合"
            bias < 0 -> "轻量衔接，保留首尾"
            delta == null -> "缺少响度，参考原版与节拍"
            else -> "按节奏和首尾响度调整"
        }
        return Decision(Plan(out,short.into,finish-out,1.0,1.0),reason)
    }
}
