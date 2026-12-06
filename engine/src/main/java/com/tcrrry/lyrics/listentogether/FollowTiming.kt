package com.tcrrry.lyrics.listentogether

import kotlin.math.abs

/**
 * Drift and disconnect grace timing for synchronized follow playback.
 * Tolerates up to 5s of drift; requires 3s sustained drift and an 8s cooldown between routine seeks.
 */
internal class FollowTiming {
    private var excessiveSince: Long = -1L
    private var lastCorrection: Long = -CORRECTION_COOLDOWN_MS

    fun shouldSeek(differenceMs: Long, explicit: Boolean, nowMs: Long): Boolean {
        if (explicit) {
            excessiveSince = -1L
            lastCorrection = nowMs
            return true
        }
        if (abs(differenceMs) <= DRIFT_TOLERANCE_MS) {
            resetDrift()
            return false
        }
        if (excessiveSince < 0L) excessiveSince = nowMs
        if (nowMs - excessiveSince < DRIFT_CONFIRM_MS ||
            nowMs - lastCorrection < CORRECTION_COOLDOWN_MS
        ) {
            return false
        }
        excessiveSince = -1L
        lastCorrection = nowMs
        return true
    }

    fun resetDrift() {
        excessiveSince = -1L
    }

    companion object {
        const val OFFLINE_GRACE_MS: Long = 12_000L
        const val DRIFT_TOLERANCE_MS: Long = 5_000L
        private const val DRIFT_CONFIRM_MS: Long = 3_000L
        private const val CORRECTION_COOLDOWN_MS: Long = 8_000L

        fun pauseForOffline(missingSinceMs: Long, nowMs: Long): Boolean =
            missingSinceMs >= 0L && nowMs - missingSinceMs >= OFFLINE_GRACE_MS
    }
}
