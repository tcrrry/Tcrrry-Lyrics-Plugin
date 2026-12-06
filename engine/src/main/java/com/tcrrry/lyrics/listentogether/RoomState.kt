package com.tcrrry.lyrics.listentogether

import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** Immutable room playback state snapshot parsed from protocol v1/v2 WebSocket messages. */
internal class RoomState(json: JSONObject) {
    val revision: Long = json.optLong("rev")
    val epoch: Long = json.optLong("epoch")
    val seekRevision: Long = json.optLong("seekRev")
    val controlled: Boolean = json.optString("origin") == "control"
    val command: String = json.optString("command")
    val seekRequestId: String = json.optString("seekRequestId")
    val preciseControl: Boolean
    val song: String? = if (json.isNull("song")) null else json.optString("song")
    val title: String = json.optString("title")
    val position: Long = json.optLong("position")
    val duration: Long = json.optLong("duration")
    val at: Long = json.optLong("at")
    val playing: Boolean = json.optBoolean("playing")
    val rate: Double = json.optDouble("rate", 1.0)

    init {
        preciseControl = controlled && command in PRECISE_COMMANDS
        if (revision <= 0L || (song != null && !isSong(song)) ||
            position < 0L || duration < 0L ||
            position > MAX_POSITION_MS || duration > MAX_POSITION_MS ||
            at <= 0L || !rate.isFinite() || rate < 0.25 || rate > 4.0
        ) {
            throw IllegalArgumentException("Invalid room state")
        }
    }

    fun positionAt(nowMs: Long): Long = project(position, duration, at, nowMs, playing, rate)

    companion object {
        private const val MAX_POSITION_MS = 86_400_000L
        private val PRECISE_COMMANDS = setOf("seek", "skip", "song")
        private val SONG_ID_REGEX = Regex("[0-9]{1,20}")

        fun isSeekRequestId(value: String): Boolean = SEEK_REQUEST_ID.matches(value)

        private val SEEK_REQUEST_ID = Regex("[0-9a-f]{32}")

        fun isSong(value: String?): Boolean = value != null && SONG_ID_REGEX.matches(value)

        fun project(
            position: Long,
            duration: Long,
            at: Long,
            now: Long,
            playing: Boolean,
            rate: Double,
        ): Long {
            val advanced = position + if (playing) (max(0L, now - at) * rate).roundToLong() else 0L
            return if (duration > 0L) min(duration, advanced) else advanced
        }
    }
}
