package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.plugin.TestPluginContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PlayerActionOrderTest {
    @Test fun restoreHiddenActionsAndKeepOriginalClickTargets() {
        val entries = listOf("album", "favorite", "timer", "radio").map { PlayerActionOrder.Entry(it, it) }
        val saved = PlayerActionOrder.merge("", listOf("timer", "favorite", "album", "radio"))
        assertEquals(listOf(2, 1, 0, 3), PlayerActionOrder.indices(entries, saved))
        val changed = PlayerActionOrder.merge(saved, listOf("radio", "timer", "album"))
        assertEquals(listOf(3, 1, 2, 0), PlayerActionOrder.indices(entries, changed))
        assertEquals(listOf(0, 1, 2, 3), PlayerActionOrder.indices(entries, ""))
    }

    @Test fun saveOrderPersistsImmediatelyAndSurvivesCacheReset() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        try {
            PlayerActionOrder.clearCacheForTest()
            val entries = listOf("album#0", "host.FAVORITE#0", "timer#0", "radio#0")
                .map { PlayerActionOrder.Entry(it, it) }
            val desired = listOf("radio#0", "timer#0", "album#0", "host.FAVORITE#0")
            assertTrue(PlayerActionOrder.saveOrder(plugin.application, reset = false, visibleKeys = desired))
            assertEquals(listOf(3, 2, 0, 1), PlayerActionOrder.indices(entries, PlayerActionOrder.readSavedOrder(plugin.application)))

            // Re-read from disk after clearing in-memory cache.
            PlayerActionOrder.clearCacheForTest()
            assertEquals(listOf(3, 2, 0, 1), PlayerActionOrder.indices(entries, PlayerActionOrder.readSavedOrder(plugin.application)))

            // Reset restores default order cleanly.
            assertTrue(PlayerActionOrder.saveOrder(plugin.application, reset = true, visibleKeys = entries.map { it.key }))
            assertEquals(listOf(0, 1, 2, 3), PlayerActionOrder.indices(entries, PlayerActionOrder.readSavedOrder(plugin.application)))
        } finally {
            PlayerActionOrder.clearCacheForTest()
            plugin.close()
        }
    }

    @Test fun fourExtraSeparatorsMoveOnlyTheTopEdgeByEightPixels() {
        val width = 714L shl 32
        val small = StandaloneLyricsMenuBridge.includeDividers(width + 408, 3f, 3)
        val large = StandaloneLyricsMenuBridge.includeDividers(width + 936, 3f, 7)
        assertEquals(4L * (132L + 2L), large - small)
        assertEquals(714L, large ushr 32)
    }
}
