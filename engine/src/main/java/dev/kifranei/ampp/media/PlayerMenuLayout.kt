package dev.kifranei.ampp.media

internal data class PlayerMenuAction(val key: String, val index: Int)
internal data class PlayerMenuGroups(val shortcuts: List<PlayerMenuAction?>, val sections: List<List<PlayerMenuAction>>)
internal data class PlayerMenuBounds(val left: Int, val top: Int, val width: Int, val height: Int)
internal data class PlayerMenuInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal data class PlayerMenuAnchor(
    val screenX: Int,
    val screenY: Int,
    val anchorLeft: Int = screenX,
    val anchorTop: Int = screenY,
    val anchorRight: Int = screenX,
    val anchorBottom: Int = screenY,
)
internal data class PlacedPlayerMenu(val bounds: PlayerMenuBounds, val openAbove: Boolean)

/** Arrange only actions supplied by AM; an unavailable shortcut never invents a command. */
internal object PlayerMenuLayout {
    fun groups(actions: List<PlayerMenuAction>, isPlaylist: Boolean = false): PlayerMenuGroups {
        fun first(vararg keys: String) = keys.firstNotNullOfOrNull { key -> actions.firstOrNull { it.key == key } }
        val download = first("DOWNLOAD", "REMOVE_DOWNLOAD", "ADD_TO_LIBRARY")
        val favorite = first("FAVORITE_ITEM", "UNDO_FAVORITE_ITEM", "LOVE", "PLAY_MORE_LIKE_THIS")
        val share = first("SHARE_SONG", "SHARE_VIDEO", "SHARE_STATION", "SHARE_PLAYLIST") ?: actions.firstOrNull {
            it.key.startsWith("SHARE_") && it.key != "SHARE_LYRICS"
        }
        val candidateQuick = listOf(download, favorite, share)
        val useShortcuts = !isPlaylist || candidateQuick.count { it != null } >= 2
        val quick = if (useShortcuts) candidateQuick else emptyList()
        val remaining = if (useShortcuts) actions.filter { it !in quick } else actions
        fun group(key: String) = when {
            key in setOf(
                "CREATE_STATION",
                "PLAY_NEXT", "tcrrry_play_next_menu_row",
                "ADD_TO_QUEUE", "tcrrry_play_last_menu_row", "tcrrry_listen_queue_menu_row",
            ) -> 1
            key in setOf("SORT_PLAYLIST", "EDIT_PLAYLIST") ||
                key.startsWith("PIN_") || key.startsWith("UNPIN_") || key.startsWith("ADD_TO_") -> 0
            key in setOf(
                "OPEN_ALBUM", "OPEN_ARTIST", "SHOW_ARTIST", "VIEW_SONG_CREDITS",
                "SLEEP_TIMER", "SHARE_LYRICS", "LOAD_AND_SHARE_LYRICS", "tcrrry_export_playlist_menu_row",
            ) -> 2
            key in setOf(
                "SUGGEST_LESS", "UNDO_SUGGEST_LESS", "DISLIKE", "PLAY_LESS_LIKE_THIS",
                "REMOVE", "REMOVE_FROM_PLAYLIST", "DELETE_FROM_LIBRARY", "REMOVE_DOWNLOAD",
            ) -> 4
            else -> 3
        }
        fun moveRowAfter(list: MutableList<PlayerMenuAction>, targetKey: String, anchorKeys: List<String>) {
            val idx = list.indexOfFirst { it.key == targetKey }
            if (idx < 0) return
            val item = list.removeAt(idx)
            val anchorIdx = anchorKeys.firstNotNullOfOrNull { anchor ->
                list.indexOfFirst { it.key == anchor }.takeIf { it >= 0 }
            }
            if (anchorIdx != null) list.add(anchorIdx + 1, item) else list.add(item)
        }
        fun orderSection(section: Int, items: List<PlayerMenuAction>): List<PlayerMenuAction> {
            if (section == 1) {
                val reordered = items.toMutableList()
                moveRowAfter(reordered, "tcrrry_play_next_menu_row", listOf("PLAY_NEXT", "ADD_TO_QUEUE"))
                moveRowAfter(reordered, "tcrrry_play_last_menu_row", listOf("tcrrry_play_next_menu_row", "PLAY_NEXT", "ADD_TO_QUEUE"))
                return reordered
            }
            if (section != 2) return items
            val sleepIdx = items.indexOfFirst { it.key == "SLEEP_TIMER" }
            val lyricsIdx = items.indexOfFirst { it.key == "SHARE_LYRICS" || it.key == "LOAD_AND_SHARE_LYRICS" }
            if (sleepIdx < 0 || lyricsIdx < 0 || sleepIdx < lyricsIdx) return items
            val reordered = items.toMutableList()
            val sleepItem = reordered.removeAt(sleepIdx)
            reordered.add(lyricsIdx, sleepItem)
            return reordered
        }
        return PlayerMenuGroups(
            quick,
            (0..4).map { section -> orderSection(section, remaining.filter { group(it.key) == section }) }
                .filter { it.isNotEmpty() },
        )
    }

    /** Intersect window system bars with the dialog content, including offset windows. */
    fun localInsets(root: PlayerMenuBounds, window: PlayerMenuBounds, insets: PlayerMenuInsets): PlayerMenuInsets =
        PlayerMenuInsets(
            (window.left + insets.left - root.left).coerceIn(0, root.width.coerceAtLeast(0)),
            (window.top + insets.top - root.top).coerceIn(0, root.height.coerceAtLeast(0)),
            (root.left + root.width - (window.left + window.width - insets.right)).coerceIn(0, root.width.coerceAtLeast(0)),
            (root.top + root.height - (window.top + window.height - insets.bottom)).coerceIn(0, root.height.coerceAtLeast(0)),
        )

    /** Keep the original upper-right card position independent of native player animations. */
    fun bounds(width: Int, height: Int, density: Float, topInset: Int, bottomInset: Int,
        contentHeight: Int, leftInset: Int = 0, rightInset: Int = 0): PlayerMenuBounds {
        val viewportWidth = width.coerceAtLeast(1)
        val viewportHeight = height.coerceAtLeast(1)
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        fun dp(value: Int) = (value * scale).toInt()
        val safeLeft = leftInset.coerceIn(0, viewportWidth - 1)
        val safeRight = rightInset.coerceIn(0, viewportWidth - safeLeft - 1)
        val safeTop = topInset.coerceIn(0, viewportHeight - 1)
        val safeBottom = bottomInset.coerceIn(0, viewportHeight - safeTop - 1)
        val safeWidth = viewportWidth - safeLeft - safeRight
        val safeHeight = viewportHeight - safeTop - safeBottom
        val margin = dp(24).coerceAtMost(safeWidth / 8)
        val menuWidth = minOf(dp(340), (safeWidth * .68f).toInt()).coerceAtLeast(1)
            .coerceAtMost((safeWidth - margin * 2).coerceAtLeast(1))
        val minimumTop = safeTop + dp(12).coerceAtMost(safeHeight / 8)
        val maximumBottom = viewportHeight - safeBottom - dp(24).coerceAtMost(safeHeight / 8)
        val maxHeight = minOf(dp(620), (viewportHeight * .60f).toInt(), maximumBottom - minimumTop)
        val menuHeight = contentHeight.coerceIn(1, maxHeight.coerceAtLeast(1))
        return PlayerMenuBounds(viewportWidth - safeRight - margin - menuWidth, minimumTop, menuWidth, menuHeight)
    }

    /** Anchor the floating menu near the tapped three-dot button and flip upward near the bottom edge. */
    fun boundsNearAnchor(
        rootScreen: PlayerMenuBounds,
        width: Int,
        height: Int,
        density: Float,
        safe: PlayerMenuInsets,
        contentHeight: Int,
        anchor: PlayerMenuAnchor,
    ): PlacedPlayerMenu {
        val viewportWidth = width.coerceAtLeast(1)
        val viewportHeight = height.coerceAtLeast(1)
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        fun dp(value: Int) = (value * scale).toInt()
        val safeLeft = safe.left.coerceIn(0, viewportWidth - 1)
        val safeRight = safe.right.coerceIn(0, viewportWidth - safeLeft - 1)
        val safeTop = safe.top.coerceIn(0, viewportHeight - 1)
        val safeBottom = safe.bottom.coerceIn(0, viewportHeight - safeTop - 1)
        val safeWidth = viewportWidth - safeLeft - safeRight
        val safeHeight = viewportHeight - safeTop - safeBottom
        val margin = dp(16).coerceAtMost(safeWidth / 8)
        val menuWidth = minOf(dp(340), (safeWidth * .68f).toInt()).coerceAtLeast(1)
            .coerceAtMost((safeWidth - margin * 2).coerceAtLeast(1))
        val minimumTop = safeTop + dp(12).coerceAtMost(safeHeight / 8)
        val maximumBottom = viewportHeight - safeBottom - dp(16).coerceAtMost(safeHeight / 8)
        val maxHeight = minOf(dp(620), (viewportHeight * .65f).toInt(), (maximumBottom - minimumTop).coerceAtLeast(1))

        val localRight = anchor.anchorRight - rootScreen.left
        val localTop = anchor.anchorTop - rootScreen.top
        val localBottom = anchor.anchorBottom - rootScreen.top
        val minLeft = safeLeft + margin
        val maxLeft = (viewportWidth - safeRight - margin - menuWidth).coerceAtLeast(minLeft)
        val left = (localRight + dp(12) - menuWidth).coerceIn(minLeft, maxLeft)

        val gap = dp(8)
        val spaceBelow = (maximumBottom - (localBottom + gap)).coerceAtLeast(0)
        val spaceAbove = ((localTop - gap) - minimumTop).coerceAtLeast(0)
        val openBelow = spaceBelow >= contentHeight || (spaceBelow >= spaceAbove && spaceBelow >= dp(180))
        return if (openBelow) {
            val menuHeight = contentHeight.coerceIn(1, minOf(maxHeight, spaceBelow.coerceAtLeast(1)))
            val top = (localBottom + gap).coerceIn(minimumTop, (maximumBottom - menuHeight).coerceAtLeast(minimumTop))
            PlacedPlayerMenu(PlayerMenuBounds(left, top, menuWidth, menuHeight), openAbove = false)
        } else {
            val menuHeight = contentHeight.coerceIn(1, minOf(maxHeight, spaceAbove.coerceAtLeast(1)))
            val top = (localTop - gap - menuHeight).coerceAtLeast(minimumTop)
            PlacedPlayerMenu(PlayerMenuBounds(left, top, menuWidth, menuHeight), openAbove = true)
        }
    }
}
