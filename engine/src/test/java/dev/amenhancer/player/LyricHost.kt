package dev.amenhancer.player

import android.content.Context
import io.github.zennmn.lyrickt.NativeLyricsView

class LyricHost(context: Context) : NativeLyricsView(context) {
    var touch: ((Boolean) -> Unit)? = null
    var swipe: ((Boolean) -> Unit)? = null
    var installed: PreparedSong? = null
    var installedPlaybackId: Any? = null
    var playbackActive: Boolean = true
    var acceptsInput: Boolean = false
    var lastInstallActiveArg: Boolean? = null

    fun install(
        prepared: PreparedSong?,
        playbackId: Any?,
        positionMs: () -> Long?,
        playing: Boolean,
        active: Boolean = true,
    ): Boolean {
        installed = prepared
        installedPlaybackId = playbackId
        playbackActive = active
        lastInstallActiveArg = active
        return true
    }

    fun updateInput(enabled: Boolean, playbackId: Any?) {
        acceptsInput = enabled && playbackId != null && installed != null && installedPlaybackId == playbackId
    }

    fun release() {
        acceptsInput = false
        installed = null
        installedPlaybackId = null
    }
}

class PlayerLyricsMenuState {
    var container: Any? = null
    var expanded: Boolean = false
    var positionPacked: Long = 0L
    var containerSizePacked: Long = 0L

    @JvmName("getPosition-_m7T9-E")
    fun getPosition(): Long? = positionPacked

    @JvmName("getContainerSize-bOM6tXw")
    fun getContainerSize(): Long? = containerSizePacked
}
