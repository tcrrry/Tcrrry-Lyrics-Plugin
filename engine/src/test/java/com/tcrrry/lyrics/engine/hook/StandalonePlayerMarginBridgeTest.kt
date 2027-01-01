package com.tcrrry.lyrics.engine.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StandalonePlayerMarginBridgeTest {

    @Test
    fun adjustsPortraitInsetAndControlsWithinSafeBounds() {
        val normal = StandalonePlayerMarginBridge.computeAdjustedPortraitMargins(widthDp = 412f, requestedInsetDp = 24f)
        assertNotNull(normal)
        assertEquals(24f, normal!!.first, 0.001f)
        assertEquals(364f, normal.second, 0.001f)

        val clampedLow = StandalonePlayerMarginBridge.computeAdjustedPortraitMargins(widthDp = 412f, requestedInsetDp = 4f)
        assertNotNull(clampedLow)
        assertEquals(12f, clampedLow!!.first, 0.001f)
        assertEquals(388f, clampedLow.second, 0.001f)

        val clampedHigh = StandalonePlayerMarginBridge.computeAdjustedPortraitMargins(widthDp = 412f, requestedInsetDp = 80f)
        assertNotNull(clampedHigh)
        assertEquals(36f, clampedHigh!!.first, 0.001f)
        assertEquals(340f, clampedHigh.second, 0.001f)

        assertNull(StandalonePlayerMarginBridge.computeAdjustedPortraitMargins(widthDp = 150f, requestedInsetDp = 24f))
        assertNull(StandalonePlayerMarginBridge.computeAdjustedPortraitMargins(widthDp = Float.NaN, requestedInsetDp = 24f))
    }
}
