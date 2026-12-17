package com.tcrrry.playlisttools

import dev.kifranei.ampp.media.PlayerMenuAction
import dev.kifranei.ampp.media.PlayerMenuLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistActionSheetDedupeTest {

    private enum class FakeHostCommand {
        DOWNLOAD,
        PLAY_NEXT,
        ADD_TO_QUEUE,
        PLAY_LAST,
        SHARE_SONG,
    }

    @Test
    fun hasNativeCommandDetectsPlayNextAndQueueActions() {
        val listWithPlayNext = listOf(FakeHostCommand.DOWNLOAD, FakeHostCommand.PLAY_NEXT, FakeHostCommand.SHARE_SONG)
        assertTrue(PlaylistActionSheetMenu.hasNativeCommand(listWithPlayNext, "PLAY_NEXT"))
        assertFalse(PlaylistActionSheetMenu.hasNativeCommand(listWithPlayNext, "ADD_TO_QUEUE", "PLAY_LAST"))

        val listWithAddToQueue = listOf(FakeHostCommand.ADD_TO_QUEUE)
        assertTrue(PlaylistActionSheetMenu.hasNativeCommand(listWithAddToQueue, "ADD_TO_QUEUE", "PLAY_LAST"))
        assertFalse(PlaylistActionSheetMenu.hasNativeCommand(listWithAddToQueue, "PLAY_NEXT"))

        assertFalse(PlaylistActionSheetMenu.hasNativeCommand(null, "PLAY_NEXT"))
        assertFalse(PlaylistActionSheetMenu.hasNativeCommand(emptyList<Any>(), "PLAY_NEXT"))
    }

    @Test
    fun playerMenuPlacesAddToQueueAfterNativePlayNextWhenDuplicateOmitted() {
        val actions = listOf(
            PlayerMenuAction("CREATE_STATION", 0),
            PlayerMenuAction("PLAY_NEXT", 1),
            PlayerMenuAction("OPEN_ALBUM", 2),
            PlayerMenuAction("tcrrry_play_last_menu_row", 3),
        )
        val groups = PlayerMenuLayout.groups(actions, isPlaylist = false)
        val queueSection = groups.sections.first { sec -> sec.any { it.key == "PLAY_NEXT" } }
        assertEquals(
            listOf("CREATE_STATION", "PLAY_NEXT", "tcrrry_play_last_menu_row"),
            queueSection.map { it.key },
        )
    }
}
