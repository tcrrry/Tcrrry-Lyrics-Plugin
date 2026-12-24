package dev.kifranei.ampp.media

import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Halcyon's "媒体通知歌词" (settings key bluetooth lyric): write the current lyric into the
 * media session title (and secondary into artist) so Bluetooth / car / system media centers,
 * the host media notification and the HyperOS "超级岛" show lyrics.
 *
 * Long lines are rendered as a rolling window (left out, right in): a fixed-width window
 * advances one character at a time, so text that a notification would truncate can still be
 * read in full. Short lines are written as-is to avoid needless metadata churn.
 *
 * The window position is derived from the elapsed time since the line started, scaled so the
 * whole line has been scrolled by the time the lyric line ends — i.e. it tracks the progress
 * bar — while a per-character dwell is clamped so short lines do not flicker past.
 *
 * Adapted from Halcyon's MediaNotificationLyricPatchPolicy throttling + SessionPresentationPlayer
 * overlay. Here we re-publish a patched [MediaMetadata] on the live [MediaSession] Apple Music
 * already owns — fail-open, never throw into AM.
 */
internal class MediaNotificationLyricBridge : LiveLyricSink {
    companion object {
        const val MIN_PATCH_INTERVAL_MS = 750L
        private const val PATCH_MARKER = "ampp_media_notification_lyric"
        /**
         * Display width (CJK counts 2, latin 1) above which a line has to scroll. Character
         * counts are useless for Chinese: 13 hanzi are only 13 chars but twice the pixels.
         */
        private const val MARQUEE_MIN_WIDTH = 20
        /** Display width visible at once in the notification title / HyperOS island. */
        private const val MARQUEE_WINDOW_WIDTH = 20
        /** Frame cadence of the self-running scroll clock. */
        private const val MARQUEE_FRAME_MS = 120L
        /** Gap appended so the window can wrap from the end back to the start. */
        private const val MARQUEE_GAP = "      "
        /** Dwell bounds for one character, so the scroll follows the line but stays readable. */
        private const val MARQUEE_MIN_STEP_MS = 100L
        private const val MARQUEE_MAX_STEP_MS = 260L
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var enabled = false
    @Volatile private var session: MediaSession? = null
    @Volatile private var baseMetadata: MediaMetadata? = null
    private var lastPayload: Pair<String?, String?>? = null
    private var lastPatchElapsedMs = Long.MIN_VALUE
    private var applyingPatch = false
    private var pending: Runnable? = null

    // ---- rolling-window state (left out, right in) ----
    private var marqueeSource: String? = null
    private var marqueeSecondary: String? = null
    private var marqueeLoop: String? = null
    private var marqueeStepMs = MARQUEE_MAX_STEP_MS
    private var marqueeBaseElapsedMs = 0L
    private var lastTraceMs = 0L
    private var marqueeLastOffset = -1
    private var marqueeRunnable: Runnable? = null

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (!value) {
            stopMarquee()
            restore()
        } else {
            lastPayload = null
        }
    }

    fun attachSession(owner: MediaSession?, metadata: MediaMetadata?) {
        if (owner == null) return
        if (applyingPatch) return
        // Ignore our own re-entrant metadata writes (custom key stamped in applyPatch).
        if (metadata?.getString("ampp.lyric.marker") == "1") return
        session = owner
        if (metadata != null) baseMetadata = metadata
        if (enabled) lastPayload = null
    }

    override fun onLyric(song: LiveLyricSongMeta?, line: LiveLyricLine?, positionMs: Long, playing: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTraceMs >= 1000L) {
            lastTraceMs = now
            MediaRuntime.log(
                "sink probe: enabled=$enabled playing=$playing line=${line != null} " +
                    "session=${session != null} base=${baseMetadata != null} text=[${line?.text?.take(18)}]"
            )
        }
        if (!enabled) return
        if (!playing || line == null || line.text.isBlank()) {
            stopMarquee()
            restore()
            return
        }
        if (displayWidth(line.text) > MARQUEE_MIN_WIDTH) {
            pending?.let(main::removeCallbacks)
            pending = null
            startMarquee(line.text, line.secondary, line.beginMs, line.endMs, positionMs)
        } else {
            stopMarquee()
            patch(line.text, line.secondary)
        }
    }

    /**
     * Rough terminal width of a string: full-width (CJK, kana, hangul, full-width forms) counts
     * 2 columns, everything else 1. Chinese lyric lines are short in chars but wide in pixels,
     * which is why a plain character count never triggered the scroll for them.
     */
    private fun displayWidth(text: String): Int {
        var width = 0
        var i = 0
        while (i < text.length) {
            val code = text.codePointAt(i)
            width += if (isFullWidth(code)) 2 else 1
            i += Character.charCount(code)
        }
        return width
    }

    private fun isFullWidth(code: Int): Boolean =
        code in 0x1100..0x115F ||   // hangul jamo
            code in 0x2E80..0x303E ||   // CJK radicals, punctuation
            code in 0x3041..0x33FF ||   // kana, CJK compatibility
            code in 0x3400..0x4DBF ||   // CJK ext A
            code in 0x4E00..0x9FFF ||   // CJK unified
            code in 0xA000..0xA4CF ||   // yi
            code in 0xAC00..0xD7A3 ||   // hangul syllables
            code in 0xF900..0xFAFF ||   // CJK compatibility ideographs
            code in 0xFE30..0xFE4F ||   // CJK compatibility forms
            code in 0xFF00..0xFF60 ||   // full-width forms
            code in 0xFFE0..0xFFE6 ||
            code in 0x20000..0x3FFFD   // CJK ext B+

    /**
     * Advance a fixed-width window across a long line. The window start increases, so
     * characters leave on the left and new ones enter on the right ("left out, right in").
     *
     * The offset is computed from the time elapsed since the line began, not from a frame
     * counter, so a late/coalesced frame never desynchronises the scroll from the progress bar.
     */
    private fun startMarquee(text: String, secondary: String?, beginMs: Long, endMs: Long, positionMs: Long) {
        if (marqueeSource == text && marqueeRunnable != null) {
            marqueeSecondary = secondary
            return
        }
        stopMarquee()
        marqueeSource = text
        marqueeSecondary = secondary
        marqueeLoop = text + MARQUEE_GAP
        // Remember the original payload so restore() puts the song title back on pause/line end.
        lastPayload = text to secondary
        marqueeStepMs = stepForLine(marqueeLoop!!.length, beginMs, endMs)
        // Anchor to where playback actually is inside this line; a fresh position sample is
        // reported whenever the host switches lines, so this stays in sync with seeks.
        val span = (endMs - beginMs).coerceAtLeast(1L)
        val inLine = (positionMs - beginMs).coerceIn(0L, span)
        marqueeBaseElapsedMs = SystemClock.elapsedRealtime() - inLine
        marqueeLastOffset = -1
        val loop = marqueeLoop ?: return
        val len = loop.length
        val task = object : Runnable {
            override fun run() {
                if (!enabled || marqueeSource != text) return
                val elapsed = SystemClock.elapsedRealtime() - marqueeBaseElapsedMs
                val offset = (elapsed / marqueeStepMs).toInt()
                if (offset != marqueeLastOffset) {
                    marqueeLastOffset = offset
                    forceWrite(windowAt(loop, offset % len))
                }
                main.postDelayed(this, MARQUEE_FRAME_MS)
            }
        }
        marqueeRunnable = task
        main.post(task)
    }

    /**
     * The slice of [loop] starting at [start] that fits in the visible width. Width-aware so a
     * window of Chinese text shows roughly as many characters as the notification really fits.
     */
    private fun windowAt(loop: String, start: Int): String {
        val len = loop.length
        val out = StringBuilder(MARQUEE_WINDOW_WIDTH)
        var width = 0
        var i = 0
        while (i < len) {
            val codePoint = loop.codePointAt((start + i) % len)
            val next = width + if (isFullWidth(codePoint)) 2 else 1
            if (next > MARQUEE_WINDOW_WIDTH && out.isNotEmpty()) break
            out.appendCodePoint(codePoint)
            width = next
            i += Character.charCount(codePoint)
        }
        return out.toString()
    }

    /**
     * Per-character dwell so the full line has been scrolled when the lyric line ends, clamped
     * into a readable range (long lines scroll at the floor, short ones at the ceiling).
     */
    private fun stepForLine(len: Int, beginMs: Long, endMs: Long): Long {
        val distance = len.coerceAtLeast(1)
        val span = (endMs - beginMs).coerceAtLeast(1L)
        return (span / distance).coerceIn(MARQUEE_MIN_STEP_MS, MARQUEE_MAX_STEP_MS)
    }

    private fun stopMarquee() {
        marqueeRunnable?.let(main::removeCallbacks)
        marqueeRunnable = null
        marqueeSource = null
        marqueeSecondary = null
        marqueeLoop = null
        marqueeLastOffset = -1
    }

    /** Write a single rolling-window frame, bypassing the normal-line throttle. */
    private fun forceWrite(title: String) {
        val owner = session ?: return
        val base = baseMetadata ?: return
        try {
            val builder = MediaMetadata.Builder(base)
            builder.putString(MediaMetadata.METADATA_KEY_TITLE, title)
            val secondary = marqueeSecondary
            if (!secondary.isNullOrBlank()) {
                builder.putString(MediaMetadata.METADATA_KEY_ARTIST, secondary)
            }
            builder.putString("ampp.lyric.marker", "1")
            val patched = builder.build()
            applyingPatch = true
            owner.setMetadata(patched)
            lastPatchElapsedMs = SystemClock.elapsedRealtime()
        } catch (error: Throwable) {
            MediaRuntime.log("media notification lyric marquee failed", error)
        } finally {
            applyingPatch = false
        }
    }

    private fun patch(text: String, secondary: String?) {
        val payload = text to secondary
        if (payload == lastPayload) return
        val now = SystemClock.elapsedRealtime()
        val wait = if (lastPatchElapsedMs == Long.MIN_VALUE) 0L
        else (MIN_PATCH_INTERVAL_MS - (now - lastPatchElapsedMs)).coerceAtLeast(0L)
        pending?.let(main::removeCallbacks)
        if (wait > 0L) {
            val task = Runnable {
                pending = null
                applyPatch(text, secondary)
            }
            pending = task
            main.postDelayed(task, wait)
            return
        }
        applyPatch(text, secondary)
    }

    private fun applyPatch(text: String, secondary: String?) {
        val owner = session ?: return
        val base = baseMetadata ?: return
        val payload = text to secondary
        if (payload == lastPayload) return
        try {
            val builder = MediaMetadata.Builder(base)
            builder.putString(MediaMetadata.METADATA_KEY_TITLE, text)
            if (!secondary.isNullOrBlank()) {
                builder.putString(MediaMetadata.METADATA_KEY_ARTIST, secondary)
            }
            // Marker so attachSession ignores the echo.
            builder.putString("ampp.lyric.marker", "1")
            val patched = builder.build()
            applyingPatch = true
            owner.setMetadata(patched)
            lastPayload = payload
            lastPatchElapsedMs = SystemClock.elapsedRealtime()
        } catch (error: Throwable) {
            MediaRuntime.log("media notification lyric patch failed", error)
        } finally {
            applyingPatch = false
        }
    }

    fun restore() {
        pending?.let(main::removeCallbacks)
        pending = null
        stopMarquee()
        if (lastPayload == null) return
        lastPayload = null
        val owner = session ?: return
        val base = baseMetadata ?: return
        try {
            applyingPatch = true
            owner.setMetadata(base)
        } catch (error: Throwable) {
            MediaRuntime.log("media notification lyric restore failed", error)
        } finally {
            applyingPatch = false
        }
    }

    fun destroy() {
        pending?.let(main::removeCallbacks)
        stopMarquee()
        restore()
        session = null
        baseMetadata = null
    }
}
