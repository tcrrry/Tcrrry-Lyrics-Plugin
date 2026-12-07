package com.tcrrry.lyrics.lyrickt

import android.util.DisplayMetrics
import android.util.TypedValue

/**
 * Optional host dimensions for [NativeLyricsView]. Null values use the built-in layout
 * for the current lyric type. Font sizes are in sp. Spacing and physical left/right
 * insets are in dp. Set annotation sizes for both voices, or override the backing voice.
 */
public data class LyricTypography(
    val mainTextSizeSp: Float? = null,
    val backgroundTextSizeSp: Float? = null,
    val translationTextSizeSp: Float? = null,
    val pronunciationTextSizeSp: Float? = null,
    val lineSpacingDp: Float? = null,
    val leftContentInsetDp: Float? = null,
    val rightContentInsetDp: Float? = null,
    val backgroundTranslationTextSizeSp: Float? = null,
    val backgroundPronunciationTextSizeSp: Float? = null,
    val textScale: Float = 1f,
    val textSizeOffsetSp: Float = 0f,
    val lineSpacingOffsetDp: Float = 0f,
) {
    init {
        require(textScale.isFinite() && textScale > 0f)
        require(textSizeOffsetSp.isFinite() && lineSpacingOffsetDp.isFinite())
        require(listOfNotNull(mainTextSizeSp, backgroundTextSizeSp, translationTextSizeSp,
            pronunciationTextSizeSp, backgroundTranslationTextSizeSp, backgroundPronunciationTextSizeSp)
            .all { it.isFinite() && it > 0f }) { "Lyric text sizes must be finite and positive" }
        require(listOfNotNull(lineSpacingDp, leftContentInsetDp, rightContentInsetDp)
            .all { it.isFinite() && it >= 0f }) { "Lyric spacing and insets must be finite and nonnegative" }
    }

    internal fun scaleFor(baseMainSp: Float): Float =
        textScale * ((baseMainSp + textSizeOffsetSp) / baseMainSp).coerceAtLeast(.5f)
}

internal fun LyricTypography.timedMainTextPx(metrics: DisplayMetrics): Float {
    val mainSize = (mainTextSizeSp ?: LyricMotion.karaokeMainSp).coerceAtLeast(1f)
    return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, mainSize, metrics) * scaleFor(mainSize)
}
