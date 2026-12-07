package dev.kifranei.ampp.media

import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable

/** Scale the existing monochrome symbol without changing its original silhouette. */
internal class OutputAssetDrawable(private val bitmap: Bitmap, density: Float) : Drawable() {
    private val size = (24 * density).toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var tint: ColorStateList? = null
    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun draw(canvas: Canvas) {
        val scale = minOf(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val left = bounds.exactCenterX() - width / 2
        val top = bounds.exactCenterY() - height / 2
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
        invalidateSelf()
    }
    override fun setTintList(tint: ColorStateList?) {
        this.tint = tint
        onStateChange(state)
    }
    override fun isStateful() = tint?.isStateful == true
    override fun onStateChange(state: IntArray): Boolean {
        val color = tint?.getColorForState(state, tint!!.defaultColor) ?: Color.WHITE
        paint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
        invalidateSelf()
        return true
    }
    @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
