/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer integration (2026-12-09).
 */
package org.francasio.sing.audio

/** VR's model context is unchanged; this overlap only blends independently synthesized PCM. */
object VrChunking {
    const val WINDOW_FRAMES = 512
    const val CONTEXT_FRAMES = 128
    const val FRAME_HOP = 512
    const val CROSSFADE_SAMPLES = 4096

    @JvmStatic
    fun validSamples(windowFrames: Int = WINDOW_FRAMES): Int {
        require(windowFrames > CONTEXT_FRAMES * 2 + 1)
        // The native inverse produces (ROI - 1) hops; its last hop is zero padding.
        return (windowFrames - CONTEXT_FRAMES * 2 - 1) * FRAME_HOP
    }

    @JvmStatic
    fun hopSamples(windowFrames: Int = WINDOW_FRAMES): Int =
        (validSamples(windowFrames) - CROSSFADE_SAMPLES).also { require(it > 0) }

    @JvmStatic
    fun crossfadeWeight(position: Int, length: Int): Float {
        if (length <= 0 || position >= length) return 1f
        if (position <= 0) return 0f
        val x = position.toDouble() / length
        // Quintic smootherstep: zero first/second derivatives at both ends.
        return (x * x * x * (x * (x * 6 - 15) + 10)).toFloat()
    }
}
