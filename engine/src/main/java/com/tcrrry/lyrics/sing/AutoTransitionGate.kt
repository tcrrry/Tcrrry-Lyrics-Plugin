package com.tcrrry.lyrics.sing

/**
 * 1.5.1.19: shared "smart audio transition in flight" state.
 *
 * Written by the media side (AutoTransitionIntegration mirrors its
 * crossfadeInProgress flag here on every change) and read by the Sing
 * side (SingController) to refuse *enabling* vocal separation while a
 * transition is running. Field log 2026-12-23 17:33 (.18): enabling
 * separation mid-crossfade suppressed/disarmed the host fade cycle, so
 * the incoming track played from its start under the previous track's
 * UI and restarted at the old track's end; enabling at the very tail
 * left the next track silent in a popped=0 underrun loop. The user
 * asked for a hard block instead of deferral: during a transition the
 * enable tap is rejected with feedback, and tapping again after the
 * transition ends enables normally.
 *
 * Lives in the Sing package because the media package already depends
 * on Sing (SingCoordinator); the reverse import would cycle.
 *
 * Separation that was already on when the transition started is not
 * affected: the existing suppression logic keeps the audio transition
 * skipped (cover dissolve only), so the gate never becomes active in
 * that case.
 */
internal object AutoTransitionGate {
    /** User-facing reason shown when an enable tap is blocked. */
    const val BLOCKED_MESSAGE = "处于过渡阶段无法开启人声分离"

    /**
     * Upper bound for one transition. Planned fades are <=12 s and the
     * integration force-finalizes at planned+3 s (<=15 s, 1.5.1.20:
     * timeout covers the actual fade even when prepare recomputes a
     * shorter plan); if the flag somehow never clears, the gate
     * expires instead of blocking separation forever.
     */
    const val MAX_ACTIVE_MS = 18_000L

    @Volatile private var active = false
    @Volatile private var startedMs = 0L

    /**
     * Registered by the media side (AutoTransitionProgressBar) to
     * flash the "智能混音" pill when an enable tap is blocked, so the
     * user sees *why* the mic did not light. Returns true when a pill
     * view was found and the flash was scheduled.
     */
    @Volatile private var enableBlockedListener: (() -> Boolean)? = null

    fun setEnableBlockedListener(listener: (() -> Boolean)?) {
        enableBlockedListener = listener
    }

    /** Clear only if [listener] is still the registered one. */
    fun clearEnableBlockedListener(listener: () -> Boolean) {
        if (enableBlockedListener === listener) enableBlockedListener = null
    }

    /** Flash the smart-mix pill; false when no listener/view exists. */
    fun notifyEnableBlocked(): Boolean =
        runCatching { enableBlockedListener?.invoke() == true }.getOrDefault(false)

    /**
     * Mirror of AutoTransitionIntegration.crossfadeInProgress. Only a
     * false->true edge (re)starts the expiry clock; repeated true
     * writes from later fade phases must not extend the window.
     */
    fun setTransitionActive(value: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (value && !active) {
            startedMs = nowMs
        } else if (!value) {
            startedMs = 0L
        }
        active = value
    }

    fun isTransitionActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!active) return false
        val started = startedMs
        if (started == 0L) return true
        val ageMs = nowMs - started
        return ageMs in 0L..MAX_ACTIVE_MS
    }

    /**
     * Pure: block only a fresh enable during a transition. Disabling
     * is always allowed, and re-asserting an already-active (or
     * drain-exiting / pending) separation is not a fresh enable: it
     * entered the transition already suppressing it.
     */
    fun shouldBlockSeparationEnable(
        enable: Boolean,
        alreadyActive: Boolean,
        transitionActive: Boolean,
    ): Boolean = enable && !alreadyActive && transitionActive
}
