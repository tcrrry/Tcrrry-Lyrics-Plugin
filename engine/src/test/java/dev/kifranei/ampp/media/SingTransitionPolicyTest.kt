package dev.kifranei.ampp.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SingTransitionPolicyTest {
    @Test
    fun separationRunningSkipsAudioTransitionButKeepsCover() {
        // 1.4.9.10: Sing separating on the current track -> no smart
        // audio crossfade/seek, cover dissolve only.
        assertFalse(SingTransitionPolicy.audioTransitionAllowed(runtimeEnabled = true, separationActive = true))
        assertTrue(SingTransitionPolicy.coverTransitionAllowed(runtimeEnabled = true, animate = true))
    }

    @Test
    fun separationOffAllowsAudioTransition() {
        assertTrue(SingTransitionPolicy.audioTransitionAllowed(runtimeEnabled = true, separationActive = false))
    }

    @Test
    fun micOnMidCrossfadeFinalizesRendererVolumes() {
        // 1.5.1.18: suppression beginning mid-fade must finalize
        // incoming=1/outgoing=0, else next track stays quiet.
        assertTrue(
            SingTransitionPolicy.shouldFinalizeVolumesOnSuppress(
                wasSuppressed = false, suppressedNow = true, crossfadeInProgress = true,
            )
        )
        // No fade in flight: nothing to finalize.
        assertFalse(
            SingTransitionPolicy.shouldFinalizeVolumesOnSuppress(
                wasSuppressed = false, suppressedNow = true, crossfadeInProgress = false,
            )
        )
        // Already suppressed / turning off: no repeat finalize.
        assertFalse(
            SingTransitionPolicy.shouldFinalizeVolumesOnSuppress(
                wasSuppressed = true, suppressedNow = true, crossfadeInProgress = true,
            )
        )
        assertFalse(
            SingTransitionPolicy.shouldFinalizeVolumesOnSuppress(
                wasSuppressed = true, suppressedNow = false, crossfadeInProgress = true,
            )
        )
    }

    @Test
    fun userDisabledTransitionStaysOff() {
        assertFalse(SingTransitionPolicy.audioTransitionAllowed(runtimeEnabled = false, separationActive = false))
        assertFalse(SingTransitionPolicy.audioTransitionAllowed(runtimeEnabled = false, separationActive = true))
        assertFalse(SingTransitionPolicy.coverTransitionAllowed(runtimeEnabled = false, animate = true))
        assertFalse(SingTransitionPolicy.coverTransitionAllowed(runtimeEnabled = true, animate = false))
    }

    @Test
    fun prepareShortPlanDoesNotShrinkGateWindow() {
        // 1.5.1.20 field log 17:54:37: actual fade planned 7s,
        // prepare recomputed 2s -> timeout was 5s and the gate
        // cleared mid-fade; a mic tap at +5.26s leaked through.
        assertEquals(
            10_000L,
            SingTransitionPolicy.effectiveTransitionTimeoutMs(
                preparePlanSec = 2, actualPlannedSec = 7, actualStarted = true,
            ),
        )
        // No actual fade yet: prepare plan alone.
        assertEquals(
            5_000L,
            SingTransitionPolicy.effectiveTransitionTimeoutMs(
                preparePlanSec = 2, actualPlannedSec = 7, actualStarted = false,
            ),
        )
        // Longer prepare plan wins; bounds hold.
        assertEquals(
            13_000L,
            SingTransitionPolicy.effectiveTransitionTimeoutMs(
                preparePlanSec = 10, actualPlannedSec = 7, actualStarted = true,
            ),
        )
        assertEquals(
            15_000L,
            SingTransitionPolicy.effectiveTransitionTimeoutMs(
                preparePlanSec = 12, actualPlannedSec = 12, actualStarted = true,
            ),
        )
        // Timeout finalize before planned end defers; at/after
        // planned+grace it proceeds. No planned fade: no defer.
        assertTrue(SingTransitionPolicy.shouldDeferTransitionFinalize(5_006L, 7))
        assertTrue(SingTransitionPolicy.shouldDeferTransitionFinalize(7_499L, 7))
        assertFalse(SingTransitionPolicy.shouldDeferTransitionFinalize(7_500L, 7))
        assertFalse(SingTransitionPolicy.shouldDeferTransitionFinalize(5_006L, 0))
    }
}
