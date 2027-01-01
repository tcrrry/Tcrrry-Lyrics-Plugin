package io.github.zennmn.lyrickt

import android.text.StaticLayout
import android.text.TextPaint

class LyricInkView(context: android.content.Context) : android.view.View(context) {
    class Style(val pronunciationAsPrimary: Boolean = false)
    val typography = Style()
    class Block(val y: Float, val pronunciation: Boolean, val backing: Boolean = false) {
        val translation = false
        val attribution = false
        val writerCredit = false
        val pivotY = y + 8f
        val layout = StaticLayout.Builder.obtain("A", 0, 1, TextPaint().apply { textSize = 12f }, 120).build()
    }
    val blocks = arrayListOf(Block(0f, false), Block(80f, true), Block(180f, false, true), Block(260f, true, true))
    var invalidations = 0
    fun invalidateLayout() { invalidations++ }
    fun build(width: Int) {}
}
