package com.tcrrry.lyrics.sing

import org.francasio.sing.audio.backend.InferenceBackend

/** Single worker owner. Only hybrid mode ever allocates a second spectrum. */
internal class SingHybrid {
    private var scratch = FloatArray(0)
    fun secondPass(backend: InferenceBackend, input: FloatArray, first: FloatArray, n:Int,
                   cancelled: () -> Boolean):Boolean {
        if (cancelled()) return false
        if (scratch.size < n) scratch = FloatArray(n)
        for (i in 0 until n) input[i] = -input[i]
        try {
            if (cancelled()) return false
            backend.run(input, scratch)
        } finally {
            for (i in 0 until n) input[i] = -input[i]
        }
        if (cancelled()) return false
        for (i in 0 until n) {
            val fused = first[i] * .5f - scratch[i] * .5f
            if (fused.isFinite()) first[i] = fused
        }
        return true
    }

    companion object {
        // One shared, bounded stereo mask. Keep ambience and upper harmonics.
        fun gentle(mix:FloatArray,voice:FloatArray,plane:Int,amount:Float) {
            val depth = .27f * amount.coerceIn(0f,1f)
            if (depth <= 0f) return
            for (i in 0 until plane) {
                var vocal = 0f
                var residual = 0f
                for (c in 0..3) {
                    val k = i+c*plane
                    val v = voice[k]
                    val rest = mix[k]-v
                    vocal += v*v
                    residual += rest*rest
                }
                val weight = residual / (residual + 8f*vocal + 1e-16f)
                if (!weight.isFinite()) continue
                val gain = 1f - depth * weight * weight
                for (c in 0..3) voice[i+c*plane] *= gain
            }
        }

        fun withinBudget(firstMs:Long,hopMs:Long) = firstMs >= 0 && firstMs*100 < hopMs*37
    }
}
