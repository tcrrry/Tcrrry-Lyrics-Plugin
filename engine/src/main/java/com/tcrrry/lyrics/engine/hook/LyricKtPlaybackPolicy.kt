package com.tcrrry.lyrics.engine.hook

import kotlin.math.abs

/** Controller positions, never Apple's lyric-animation compensation clock. */
internal object LyricKtPlaybackPolicy {
    fun jumped(previous: Long, position: Long, elapsed: Long, wasPlaying: Boolean, playing: Boolean): Boolean =
        previous >= 0 && (position < previous - 1_500 ||
            position > previous + (if (wasPlaying && playing) elapsed.coerceAtLeast(0) else 0L) + 1_500)

    fun seekLanded(target: Long, origin: Long, position: Long, elapsed: Long, event: Boolean, playing: Boolean): Boolean {
        if (abs(position - target) <= 350) return event || abs(position - origin) > 350 || target == origin
        return event && playing && position - target in 0L..(elapsed + 350)
    }
}
