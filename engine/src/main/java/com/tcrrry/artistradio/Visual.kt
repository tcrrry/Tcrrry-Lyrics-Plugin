package com.tcrrry.artistradio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.widget.ImageView
import java.net.URL
import java.util.concurrent.Executors

/**
 * Instance-scoped artwork & 2x2 collage loader so `onStop()` cleanly shuts down threads
 * and releases cached bitmaps across AM++ plugin reloads.
 * Uses face-centered square cropping (`cc`) for artist portraits and cancels stale recycled views.
 */
internal class ArtManager {
    private val tasks = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "ArtistFM-Art").apply { isDaemon = true }
    }
    private val cache = object : LruCache<String, Bitmap>(14 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile private var closed = false

    fun clearMemory() {
        cache.evictAll()
    }

    fun close() {
        closed = true
        tasks.shutdownNow()
        cache.evictAll()
    }

    fun load(
        v: ImageView,
        urls: List<String>,
        round: Boolean,
        portraitCrop: Boolean = true,
        theme: ((Int) -> Unit)? = null,
    ) {
        val list = urls.filter { it.startsWith("https://") }.distinct().take(4)
        val key = (if (portraitCrop) "p:" else "a:") + list.joinToString("|")
        val sameKey = v.tag == key
        v.tag = key
        v.scaleType = ImageView.ScaleType.CENTER_CROP
        v.clipToOutline = true
        v.background = GradientDrawable().apply {
            setColor(0xff352432.toInt())
            val d = v.resources.displayMetrics.density
            cornerRadius = (if (round) 90 else 13) * d
            setStroke(d.toInt().coerceAtLeast(1), 0x26FFFFFF)
        }
        if (list.isEmpty()) {
            v.imageAlpha = 255
            v.setImageResource(android.R.drawable.ic_media_play)
            return
        }
        fun show(b: Bitmap, fade: Boolean) {
            if (v.tag == key && !closed) {
                v.setImageBitmap(b)
                if (fade && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    v.imageAlpha = 50
                    android.animation.ObjectAnimator.ofInt(v, "imageAlpha", 50, 255).apply {
                        duration = 170L
                        interpolator = RadioGlass.easeOut
                        start()
                    }
                } else {
                    v.imageAlpha = 255
                }
                theme?.invoke(b.getPixel(b.width / 3, b.height / 3))
            }
        }
        cache.get(key)?.let {
            show(it, fade = false)
            return
        }
        // Prevent recycled GridView rows from flashing the previous artist's image while loading.
        if (!sameKey) {
            v.imageAlpha = 255
            v.setImageDrawable(null)
        }
        if (closed) return
        val size = if (list.size == 1) 300 else 220
        tasks.execute {
            if (closed) return@execute
            val images = list.mapNotNull { raw ->
                val itemKey = "$size:$portraitCrop:$raw"
                cache.get(itemKey) ?: runCatching {
                    val fixed = fixArt(raw, size = size, portraitCrop = portraitCrop)
                    val url = URL(fixed)
                    require(url.host.endsWith(".mzstatic.com") || url.host.endsWith(".apple.com"))
                    val con = url.openConnection().apply {
                        connectTimeout = 3500
                        readTimeout = 4500
                    }
                    val bytes = con.getInputStream().use { it.readBytes() }
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    options.inJustDecodeBounds = false
                    var sample = 1
                    while (options.outWidth / sample > 480) sample *= 2
                    options.inSampleSize = sample
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.also { cache.put(itemKey, it) }
                }.getOrNull()
            }
            if (images.isEmpty() || closed) return@execute
            val b = if (images.size == 1) {
                images[0]
            } else {
                Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    for (i in 0..3) {
                        val x = (i % 2) * 180
                        val y = (i / 2) * 180
                        val src = images[i % images.size]
                        // Center-crop square slice so non-square portraits never stretch.
                        val side = minOf(src.width, src.height)
                        val sx = (src.width - side) / 2
                        val sy = ((src.height - side) / 4).coerceAtLeast(0) // slightly top-biased for portraits
                        canvas.drawBitmap(src, Rect(sx, sy, sx + side, sy + side), Rect(x, y, x + 180, y + 180), paint)
                    }
                }
            }
            cache.put(key, b)
            v.post { show(b, fade = true) }
        }
    }
}

/**
 * Pure cover-URL selector:
 * - When `preferPortraitCover` is true (default), prioritizes real Apple Music artist portraits
 *   across the top active artists (by weight), falling back to album art only for missing portraits.
 * - When `preferPortraitCover` is false, prioritizes representative album covers.
 */
internal fun selectStationCovers(
    activeIdsByWeight: List<String>,
    people: Map<String, Artist>,
    localSongs: Map<String, List<Track>>,
    remoteSongs: Map<String, List<Track>>,
    preferPortraitCover: Boolean,
): List<String> {
    val top = activeIdsByWeight.take(20)
    if (preferPortraitCover) {
        val portraits = top.mapNotNull { id ->
            people[id]?.portrait?.takeIf { it.startsWith("https://") }
        }.distinct()
        if (portraits.size >= 4) return portraits.take(4)
        val fallbackArt = top.mapNotNull { id ->
            people[id]?.art?.takeIf { it.startsWith("https://") }
                ?: localSongs[id]?.firstOrNull { it.art.startsWith("https://") }?.art
                ?: remoteSongs[id]?.firstOrNull { it.art.startsWith("https://") }?.art
        }.distinct()
        return (portraits + fallbackArt).distinct().take(4)
    }
    val rows = top.map { id ->
        (
            listOfNotNull(people[id]?.art) +
                localSongs[id].orEmpty().map { it.art } +
                remoteSongs[id].orEmpty().map { it.art } +
                listOfNotNull(people[id]?.portrait)
        ).filter { it.startsWith("https://") }.distinct()
    }
    return (rows.mapNotNull { it.firstOrNull() } + rows.flatten()).distinct().take(4)
}

internal fun ArtistRadio.covers(g: Group): List<String> {
    val ids = g.active(global).sortedByDescending { g.wt(it) }
    return selectStationCovers(ids, people, songs, remote, g.preferPortraitCover)
}
