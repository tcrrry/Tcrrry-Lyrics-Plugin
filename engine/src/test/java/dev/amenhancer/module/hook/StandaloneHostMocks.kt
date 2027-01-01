package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.os.Bundle
import io.github.zennmn.lyrickt.LyricSong

enum class TabletTranslationAction { PRONUNCIATION, TRANSLATION, LYRICS_MENU }

data class TabletTranslationMenu(
    val songId: Long?,
    val translationActive: Boolean,
    val rows: List<Row>,
    val buttonIconRes: Int,
    val buttonLabel: String,
) {
    data class Row(val action: TabletTranslationAction, val label: String, val iconRes: Int)
}

data class LyricSelection(val translation: Boolean, val pronunciation: Boolean, val layout: Enum<*>?)

sealed interface PlaybackLyrics {
    data object Pending : PlaybackLyrics
    data object Missing : PlaybackLyrics
    data class Available(
        val song: LyricSong,
        val offsetMs: Long,
        val translation: Boolean,
        val pronunciation: Boolean,
        val pronunciationAsPrimary: Boolean,
    ) : PlaybackLyrics
}

class StandaloneLyricsReceiver(val activity: Activity) {
    var documentId: Long? = null
    var source: String? = null
    var xml: String? = null
    var song: LyricSong? = null
    var selection: LyricSelection? = LyricSelection(translation = true, pronunciation = false, layout = null)
    var changedCount: Int = 0
    val changed: () -> Unit = { changedCount++ }

    fun snapshot(player: Any?, current: Any?, queueId: Long, extras: Bundle?): PlaybackLyrics =
        PlaybackLyrics.Pending

    fun accept(id: Long, selection: Any?, direct: Any?, original: Any?, observed: Boolean) = Unit
    fun state(id: Long, extras: Bundle?): PlaybackLyrics =
        song?.let { PlaybackLyrics.Available(it, 0L, this.selection?.translation == true, this.selection?.pronunciation == true, false) }
            ?: PlaybackLyrics.Missing
    fun close() = Unit
}

class AppleMusicLyricsMenuTarget {
    var openedCount: Int = 0
    var nextResult: TabletTranslationMenu? = null
    private val endIconName: String = "ic_lyrics_menu"

    fun standaloneGlassMenu(
        context: Context,
        songId: Long,
        annotations: Any?,
        selection: LyricSelection?,
    ): TabletTranslationMenu? = nextResult

    fun openStandalone(activity: Activity) {
        openedCount++
    }

    private fun resourceId(context: Context, type: String, name: String): Int = 0x7f080001
}

class StandalonePlayerSession {
    var performedActions: Int = 0

    fun performLyricsMenuAction(trackId: Long, songId: Long?, action: TabletTranslationAction) {
        performedActions++
    }
}
