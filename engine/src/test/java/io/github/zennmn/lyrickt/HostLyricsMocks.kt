package io.github.zennmn.lyrickt

import android.content.Context
import android.widget.FrameLayout

data class LyricTypography(
    val mainTextSizeSp: Float? = null,
    val backgroundTextSizeSp: Float? = null,
    val translationTextSizeSp: Float? = null,
    val pronunciationTextSizeSp: Float? = null,
    val lineSpacingDp: Float? = null,
    val leftContentInsetDp: Float? = null,
    val rightContentInsetDp: Float? = null,
    val backgroundTranslationTextSizeSp: Float? = null,
    val backgroundPronunciationTextSizeSp: Float? = null,
    val textSizeOffsetSp: Float = 0f,
    val lineSpacingOffsetDp: Float = 0f,
)

class LyricVoice

class LyricLine(
    val startMs: Long = 0L,
    val endMs: Long = 1000L,
    val primary: LyricVoice = LyricVoice(),
    val background: LyricVoice = LyricVoice(),
    val rightAligned: Boolean? = null,
    val instrumental: Boolean = false,
    val translationStartMs: Long? = null,
    val translationEndMs: Long? = null,
    val agent: String? = null,
    val key: String? = null,
)

data class LyricSong(
    val timing: String = "None",
    val duration: Long = 0L,
    val lines: List<Any> = emptyList(),
    val credits: List<String> = emptyList(),
    val audioOffsets: Map<String, Long> = emptyMap(),
    val translationAutomatic: Boolean = false,
    val pronunciationAutomatic: Boolean = false,
    val language: String = "",
    val agents: Map<String, Any> = emptyMap(),
)

open class NativeLyricsView(context: Context) : FrameLayout(context) {
    class PreparedSong

    var lyricOffsetMs: Long = 0L
    var onSeek: ((Long) -> Unit)? = null
    var onLyricLongPress: ((Long) -> Boolean)? = null
    var pausedState: Boolean = false
    var lastSyncCalls: Int = 0
    var lastConfirmCalls: Int = 0
    var appliedFontWeight: Int = 0
    var lightweight: Boolean = false

    fun setViewport(focusCenterPx: Float?, typography: LyricTypography, topInsetPx: Int?) = Unit
    fun setFontWeight(value: Int) { appliedFontWeight = value }
    fun setLightweightMode(enabled: Boolean) { lightweight = enabled }
    fun setDistanceBlur(enabled: Boolean, offsetPx: Int) = Unit
    fun refreshTypeface() = Unit
    fun showAnnotations(translation: Boolean, pronunciation: Boolean) = Unit
    fun setMotionPaused(paused: Boolean) { pausedState = paused }
    fun syncPlayback(positionMs: Long, playing: Boolean, discontinuity: Boolean = false, allowBackwardCorrection: Boolean = true) {
        lastSyncCalls++
    }
    fun confirmSeek(positionMs: Long, playing: Boolean, requestedPositionMs: Long? = null) {
        lastConfirmCalls++
    }
}
