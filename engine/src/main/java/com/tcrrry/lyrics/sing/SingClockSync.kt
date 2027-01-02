/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Adapted for AM++ AudioEnhancer with badge-avoidance coordination (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import android.os.Handler
import android.os.Looper
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared thread-safe media clock offset holder used by SVAudioRendererV2.getPositionUs()
 * so lyrics stay synchronized while the Sing AI pipeline buffers or processes chunks.
 */
object SingClockSync {
    @Volatile var isBuffering: Boolean = false
    @Volatile var bufferingOffsetUs: Long = 0L
    @Volatile var latencyOffsetUs: Long = 0L
    private val resyncListeners = CopyOnWriteArrayList<Runnable>()
    private val resyncSeqCounter = AtomicLong(0L)

    @JvmStatic
    val resyncSeq: Long
        get() = resyncSeqCounter.get()

    @JvmStatic
    fun addResyncListener(listener: Runnable): AutoCloseable {
        resyncListeners.add(listener)
        return AutoCloseable { resyncListeners.remove(listener) }
    }

    @JvmStatic
    fun notifyClockResync() {
        resyncSeqCounter.incrementAndGet()
        for (listener in resyncListeners) {
            try {
                listener.run()
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun reset() {
        isBuffering = false
        bufferingOffsetUs = 0L
        latencyOffsetUs = 0L
    }

    @JvmStatic
    fun adjustPositionUs(rawPositionUs: Long): Long {
        if (rawPositionUs <= 0L) return rawPositionUs
        val offset = (if (isBuffering) bufferingOffsetUs else 0L) + latencyOffsetUs
        if (offset <= 0L) return rawPositionUs
        return (rawPositionUs - offset).coerceAtLeast(0L)
    }
}

/**
 * Transition kind mirroring upstream Sing for Android (`SingXposedEntry.kt`):
 * - [FADE_OUT]: Sing turned ON -> fade quality badge out (`alpha -> 0f`, 250ms) as native "Sing On" fades in.
 * - [HOLD_HIDDEN]: Sing turned OFF -> keep quality badge hidden for 3.5s while native "Sing Off" pill displays.
 * - [FADE_IN]: 3.5s post-disable hold elapsed -> smoothly fade quality badge back in (`alpha -> 1f`, 300ms).
 * - [RESTORE_IMMEDIATE]: Seek/skip during hold-off or module teardown -> cancel timer & restore immediately.
 */
enum class SingBadgeTransition {
    RESTORE_IMMEDIATE,
    FADE_OUT,
    HOLD_HIDDEN,
    FADE_IN,
}

/**
 * Shared live Sing UI avoidance state so both [PlayerBadgeBinder] (when extended badge / menu is ON)
 * and [SingPipelineHooks] (when extended badge / menu is OFF) yield the quality badge slot to
 * Apple Music's native "唱歌模式开 / 关" pill with upstream Sing's exact animations & timings.
 */
object SingBadgeState {
    const val FADE_OUT_DURATION_MS: Long = 250L
    const val DISABLE_COOLDOWN_MS: Long = 3500L
    const val FADE_IN_DURATION_MS: Long = 300L

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val activeBadgeBinders = AtomicInteger(0)
    private val managedViews = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val transitionSeqCounter = AtomicLong(0L)

    @Volatile
    var isSingEnabled: Boolean = false
        private set

    @Volatile
    var isSingBadgeAvoidanceActive: Boolean = false
        private set

    @Volatile
    var lastTransition: SingBadgeTransition = SingBadgeTransition.RESTORE_IMMEDIATE
        private set

    @Volatile
    var transitionSeq: Long = 0L
        private set

    private var pendingCooldownCancel: AutoCloseable? = null

    @Volatile
    private var customScheduler: ((Long, Runnable) -> AutoCloseable)? = null

    private val defaultMainHandler: Handler? by lazy {
        try {
            val looper = Looper.getMainLooper()
            if (looper != null) Handler(looper) else null
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    val hasActiveBadgeBinder: Boolean
        get() = activeBadgeBinders.get() > 0

    @JvmStatic
    fun registerBadgeBinder(): AutoCloseable {
        activeBadgeBinders.incrementAndGet()
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                activeBadgeBinders.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            }
        }
    }

    @JvmStatic
    fun markManagedView(view: Any?) {
        if (view != null) managedViews[view] = true
    }

    @JvmStatic
    fun unmarkManagedView(view: Any?) {
        if (view != null) managedViews.remove(view)
    }

    @JvmStatic
    fun isManagedView(view: Any?): Boolean = view != null && managedViews.containsKey(view)

    /**
     * Upstream Sing lifecycle transition:
     * - `enabled = true`: cancels any pending restore timer, suppresses quality badge with 250ms fade-out.
     * - `enabled = false`: keeps badge suppressed for 3.5s while Apple Music shows "Sing Off",
     *   then smoothly fades the badge back in over 300ms.
     */
    @JvmStatic
    fun onSingModeChanged(enabled: Boolean) {
        val shouldNotify: Boolean
        synchronized(lock) {
            cancelPendingCooldownLocked()
            if (enabled) {
                val changed = !isSingEnabled || !isSingBadgeAvoidanceActive || lastTransition != SingBadgeTransition.FADE_OUT
                isSingEnabled = true
                isSingBadgeAvoidanceActive = true
                lastTransition = SingBadgeTransition.FADE_OUT
                if (changed) {
                    transitionSeq = transitionSeqCounter.incrementAndGet()
                }
                shouldNotify = changed
            } else {
                val wasActive = isSingEnabled || isSingBadgeAvoidanceActive
                isSingEnabled = false
                if (wasActive) {
                    isSingBadgeAvoidanceActive = true
                    lastTransition = SingBadgeTransition.HOLD_HIDDEN
                    transitionSeq = transitionSeqCounter.incrementAndGet()
                    scheduleCooldownLocked()
                    shouldNotify = true
                } else {
                    shouldNotify = false
                }
            }
        }
        if (shouldNotify) {
            notifyListeners()
        }
    }

    /**
     * Mirrors upstream `SingXposedEntry.onPlaybackSeekOrSkip`:
     * If Sing is OFF and we are waiting in the 3.5s post-disable cooldown, seeking or skipping
     * immediately dismisses the hold-off and restores the quality badge right away.
     */
    @JvmStatic
    fun onPlaybackSeekOrSkip() {
        val shouldNotify: Boolean
        synchronized(lock) {
            if (isSingEnabled || !isSingBadgeAvoidanceActive) {
                shouldNotify = false
            } else {
                cancelPendingCooldownLocked()
                isSingBadgeAvoidanceActive = false
                lastTransition = SingBadgeTransition.RESTORE_IMMEDIATE
                transitionSeq = transitionSeqCounter.incrementAndGet()
                shouldNotify = true
            }
        }
        if (shouldNotify) {
            notifyListeners()
        }
    }

    /**
     * Immediate teardown / reset (e.g. plugin close): cancels any pending cooldown and restores right away.
     */
    @JvmStatic
    fun resetImmediate() {
        val shouldNotify: Boolean
        synchronized(lock) {
            cancelPendingCooldownLocked()
            val changed = isSingEnabled || isSingBadgeAvoidanceActive
            isSingEnabled = false
            isSingBadgeAvoidanceActive = false
            lastTransition = SingBadgeTransition.RESTORE_IMMEDIATE
            if (changed) {
                transitionSeq = transitionSeqCounter.incrementAndGet()
            }
            shouldNotify = changed
        }
        if (shouldNotify) {
            notifyListeners()
        }
    }

    /**
     * Direct boolean toggle kept for backwards compatibility & deterministic tests:
     * `true` triggers [FADE_OUT]; `false` performs [resetImmediate].
     */
    @JvmStatic
    fun setActive(active: Boolean) {
        if (active) {
            onSingModeChanged(true)
        } else {
            resetImmediate()
        }
    }

    @JvmStatic
    fun setTimerSchedulerForTests(scheduler: ((Long, Runnable) -> AutoCloseable)?) {
        synchronized(lock) {
            cancelPendingCooldownLocked()
            customScheduler = scheduler
        }
    }

    @JvmStatic
    fun addListener(listener: Runnable): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    private fun scheduleCooldownLocked() {
        val task = Runnable {
            val shouldNotify: Boolean
            synchronized(lock) {
                if (isSingEnabled || !isSingBadgeAvoidanceActive) {
                    shouldNotify = false
                } else {
                    pendingCooldownCancel = null
                    isSingBadgeAvoidanceActive = false
                    lastTransition = SingBadgeTransition.FADE_IN
                    transitionSeq = transitionSeqCounter.incrementAndGet()
                    shouldNotify = true
                }
            }
            if (shouldNotify) {
                notifyListeners()
            }
        }
        val scheduler = customScheduler
        if (scheduler != null) {
            pendingCooldownCancel = scheduler(DISABLE_COOLDOWN_MS, task)
            return
        }
        val handler = defaultMainHandler
        if (handler != null) {
            handler.postDelayed(task, DISABLE_COOLDOWN_MS)
            pendingCooldownCancel = AutoCloseable { handler.removeCallbacks(task) }
        } else {
            // Pure-JVM fallback with no custom scheduler: restore immediately so non-Android callers never wedge.
            isSingBadgeAvoidanceActive = false
            lastTransition = SingBadgeTransition.FADE_IN
            transitionSeq = transitionSeqCounter.incrementAndGet()
        }
    }

    private fun cancelPendingCooldownLocked() {
        try {
            pendingCooldownCancel?.close()
        } catch (_: Throwable) {}
        pendingCooldownCancel = null
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            try {
                listener.run()
            } catch (_: Throwable) {}
        }
    }
}
