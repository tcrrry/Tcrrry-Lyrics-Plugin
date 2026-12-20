package dev.kifranei.ampp.media

import kotlin.math.roundToInt

internal data class AudioOutputLabelPlacement(val left: Int, val top: Int, val width: Int, val height: Int)

internal object AudioOutputLabelGeometry {
    /**
     * Anchors the device caption directly below the 24dp route icon's visual center
     * (independent of host button touch-target height or bottom padding differences
     * between Lyrics and Queue fragments).
     */
    fun place(
        buttonLeft: Int,
        buttonTop: Int,
        buttonWidth: Int,
        buttonHeight: Int,
        paddingLeft: Int,
        paddingTop: Int,
        paddingRight: Int,
        paddingBottom: Int,
        parentWidth: Int,
        parentHeight: Int,
        measuredLabelHeight: Int,
        density: Float,
    ): AudioOutputLabelPlacement {
        fun dp(value: Int) = (value * density).roundToInt()
        val labelWidth = minOf(dp(144), parentWidth).coerceAtLeast(1)
        val contentLeft = buttonLeft + paddingLeft
        val contentWidth = (buttonWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        val contentTop = buttonTop + paddingTop
        val contentHeight = (buttonHeight - paddingTop - paddingBottom).coerceAtLeast(0)
        val iconCenterX = contentLeft + contentWidth / 2
        val iconCenterY = contentTop + contentHeight / 2
        val iconVisualHalfHeight = dp(12) // IosDeviceOutputDrawable intrinsicHeight = 24dp
        val gapBelowIcon = dp(2)
        val bottomClearance = dp(4)
        val maxTop = (parentHeight - measuredLabelHeight - bottomClearance).coerceAtLeast(0)
        val left = (iconCenterX - labelWidth / 2).coerceIn(0, (parentWidth - labelWidth).coerceAtLeast(0))
        val top = (iconCenterY + iconVisualHalfHeight + gapBelowIcon).coerceIn(0, maxTop)
        return AudioOutputLabelPlacement(left, top, labelWidth, measuredLabelHeight.coerceAtLeast(1))
    }
}
