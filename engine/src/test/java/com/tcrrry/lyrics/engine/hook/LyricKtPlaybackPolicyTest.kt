package com.tcrrry.lyrics.engine.hook

import org.junit.Assert.*
import org.junit.Test

class LyricKtPlaybackPolicyTest {
    @Test fun repeatAndExternalSeekResetTheTimeline() {
        assertTrue(LyricKtPlaybackPolicy.jumped(200_000, 20, 100, true, true))
        assertTrue(LyricKtPlaybackPolicy.jumped(10_000, 70_000, 100, true, true))
        assertTrue(LyricKtPlaybackPolicy.jumped(10_000, 70_000, 100, false, false))
        assertFalse(LyricKtPlaybackPolicy.jumped(10_000, 10_101, 100, true, true))
    }
    @Test fun longSamplingGapAndPauseDoNotInventASeek() {
        assertFalse(LyricKtPlaybackPolicy.jumped(10_000, 70_000, 60_000, true, true))
        assertFalse(LyricKtPlaybackPolicy.jumped(10_000, 10_000, 60_000, false, false))
        assertFalse(LyricKtPlaybackPolicy.jumped(-1, 90_000, 100, false, true))
    }
    @Test fun staleEventAtOriginDoesNotConfirmTheNextTap() {
        assertFalse(LyricKtPlaybackPolicy.seekLanded(80_000, 10_000, 10_000, 100, true, true))
        assertTrue(LyricKtPlaybackPolicy.seekLanded(80_000, 10_000, 80_050, 100, true, true))
        assertFalse(LyricKtPlaybackPolicy.seekLanded(80_000, 79_950, 79_950, 100, false, false))
        assertTrue(LyricKtPlaybackPolicy.seekLanded(10_000, 10_000, 10_000, 100, false, false))
    }
}
