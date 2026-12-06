package com.tcrrry.lyrics.listentogether

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowTimingTest {
    @Test fun toleratesFiveSecondsAndIgnoresMomentarySpikes() {
        val timing = FollowTiming()
        assertFalse(timing.shouldSeek(5_001L, false, 500L))
        assertFalse(timing.shouldSeek(5_000L, false, 3_300L))
        assertFalse(timing.shouldSeek(-6_200L, false, 4_000L))
        assertFalse(timing.shouldSeek(-6_200L, false, 6_999L))
        assertTrue(timing.shouldSeek(-6_200L, false, 7_000L))
        assertFalse(timing.shouldSeek(6_000L, false, 7_600L))
        assertFalse(timing.shouldSeek(6_000L, false, 10_600L))
        assertTrue(timing.shouldSeek(6_000L, false, 15_000L))
    }

    @Test fun explicitSeekWinsImmediatelyAndDisconnectClearsDriftHistory() {
        val timing = FollowTiming()
        assertTrue(timing.shouldSeek(600L, true, 1_000L))
        assertTrue(timing.shouldSeek(700L, true, 1_400L))
        assertFalse(timing.shouldSeek(9_000L, false, 2_000L))
        timing.resetDrift()
        assertFalse(timing.shouldSeek(9_000L, false, 10_000L))
        assertTrue(timing.shouldSeek(9_000L, false, 13_000L))
    }

    @Test fun briefDropDoesNotPauseFollowPlayback() {
        assertFalse(FollowTiming.pauseForOffline(-1L, 20_000L))
        assertFalse(FollowTiming.pauseForOffline(200L, 12_199L))
        assertTrue(FollowTiming.pauseForOffline(200L, 12_200L))
    }
}
