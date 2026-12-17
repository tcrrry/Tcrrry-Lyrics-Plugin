package dev.kifranei.ampp.media

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], qualifiers = "zh-rCN")
class IosPlayerMoreMenuViewTest {
    @Test fun omitsUnavailableDownloadShortcutSlotInsteadOfBlankDisabledButton() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = IosPlayerMoreMenuView(activity, dark = false) { _, _ -> }
        val entries = listOf(
            NativePlayerMenuEntry(
                action = PlayerMenuAction("FAVORITE_ITEM", 0),
                title = "喜爱",
                subtitle = null,
                icon = ColorDrawable(Color.BLACK),
                enabled = true,
                checked = false,
                perform = {},
            ),
            NativePlayerMenuEntry(
                action = PlayerMenuAction("SHARE_SONG", 1),
                title = "分享",
                subtitle = null,
                icon = ColorDrawable(Color.BLACK),
                enabled = true,
                checked = false,
                perform = {},
            ),
            NativePlayerMenuEntry(
                action = PlayerMenuAction("ADD_TO_PLAYLIST", 2),
                title = "添加到播放列表…",
                subtitle = null,
                icon = ColorDrawable(Color.BLACK),
                enabled = true,
                checked = false,
                perform = {},
            ),
        )
        menu.update(entries)

        val content = menu.getChildAt(0) as LinearLayout
        val shortcutBar = content.getChildAt(0) as LinearLayout
        assertEquals(2, shortcutBar.childCount)

        val labels = mutableListOf<String>()
        for (i in 0 until shortcutBar.childCount) {
            val col = shortcutBar.getChildAt(i) as ViewGroup
            val iv = col.getChildAt(0) as ImageView
            val tv = col.getChildAt(1) as TextView
            assertNotNull("Shortcut icon must not be null", iv.drawable)
            assertEquals(View.VISIBLE, col.visibility)
            labels += tv.text.toString()
        }
        assertEquals(listOf("喜爱", "分享"), labels)
        assertFalse(labels.contains("下载"))
    }

    @Test fun groupsListenTogetherQueueActionIntoQueueSection() {
        val grouped = PlayerMenuLayout.groups(
            listOf(
                PlayerMenuAction("ADD_TO_PLAYLIST", 0),
                PlayerMenuAction("PLAY_NEXT", 1),
                PlayerMenuAction("ADD_TO_QUEUE", 2),
                PlayerMenuAction("tcrrry_listen_queue_menu_row", 3),
                PlayerMenuAction("OPEN_ALBUM", 4),
            ),
            isPlaylist = false,
        )
        val queueSection = grouped.sections.first { section ->
            section.any { it.key == "PLAY_NEXT" }
        }
        assertTrue(queueSection.any { it.key == "ADD_TO_QUEUE" })
        assertTrue(queueSection.any { it.key == "tcrrry_listen_queue_menu_row" })
    }

    @Test fun placesSleepTimerDirectlyBeforeShareLyricsInPlayerMenu() {
        val grouped = PlayerMenuLayout.groups(
            listOf(
                PlayerMenuAction("OPEN_ALBUM", 0),
                PlayerMenuAction("SHARE_LYRICS", 1),
                PlayerMenuAction("VIEW_SONG_CREDITS", 2),
                PlayerMenuAction("SLEEP_TIMER", 3),
                PlayerMenuAction("REMOVE_FROM_PLAYLIST", 4),
            ),
            isPlaylist = false,
        )
        val infoSection = grouped.sections.first { section ->
            section.any { it.key == "SHARE_LYRICS" }
        }
        val sleepIndex = infoSection.indexOfFirst { it.key == "SLEEP_TIMER" }
        val lyricsIndex = infoSection.indexOfFirst { it.key == "SHARE_LYRICS" }
        assertTrue(sleepIndex >= 0 && lyricsIndex >= 0)
        assertEquals(lyricsIndex - 1, sleepIndex)
        assertTrue(grouped.sections.last().any { it.key == "REMOVE_FROM_PLAYLIST" })
    }

    @Test fun anchorsNearThreeDotsAndFlipsUpwardNearBottomEdge() {
        val rootScreen = PlayerMenuBounds(0, 0, 1080, 2400)
        val safe = PlayerMenuInsets(0, 80, 0, 80)

        val topAnchor = PlayerMenuAnchor(screenX = 980, screenY = 300, anchorLeft = 950, anchorTop = 270, anchorRight = 1010, anchorBottom = 330)
        val topPlaced = PlayerMenuLayout.boundsNearAnchor(rootScreen, 1080, 2400, 3f, safe, contentHeight = 700, anchor = topAnchor)
        assertFalse(topPlaced.openAbove)
        assertTrue(topPlaced.bounds.top >= 330)
        assertTrue(topPlaced.bounds.left + topPlaced.bounds.width <= 1080)

        val bottomAnchor = PlayerMenuAnchor(screenX = 980, screenY = 2220, anchorLeft = 950, anchorTop = 2190, anchorRight = 1010, anchorBottom = 2250)
        val bottomPlaced = PlayerMenuLayout.boundsNearAnchor(rootScreen, 1080, 2400, 3f, safe, contentHeight = 700, anchor = bottomAnchor)
        assertTrue(bottomPlaced.openAbove)
        assertTrue(bottomPlaced.bounds.top + bottomPlaced.bounds.height <= 2190)
    }

    @Test fun placesPluginPlayNextAndPlayLastRightAfterNativeAnchors() {
        val grouped = PlayerMenuLayout.groups(
            listOf(
                PlayerMenuAction("CREATE_STATION", 0),
                PlayerMenuAction("PLAY_NEXT", 1),
                PlayerMenuAction("ADD_TO_QUEUE", 2),
                PlayerMenuAction("tcrrry_play_next_menu_row", 3),
                PlayerMenuAction("tcrrry_play_last_menu_row", 4),
            ),
            isPlaylist = true,
        )
        val queueSection = grouped.sections.first()
        val keys = queueSection.map { it.key }
        assertEquals(keys.indexOf("PLAY_NEXT") + 1, keys.indexOf("tcrrry_play_next_menu_row"))
        assertEquals(keys.indexOf("tcrrry_play_next_menu_row") + 1, keys.indexOf("tcrrry_play_last_menu_row"))
    }
}
