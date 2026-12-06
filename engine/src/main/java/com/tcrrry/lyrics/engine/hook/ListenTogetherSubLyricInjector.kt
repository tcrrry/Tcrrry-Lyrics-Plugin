package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.lyrickt.LyricSong
import com.tcrrry.lyrics.lyrickt.LyricVoice

/**
 * Injects live Listen Together chat messages into the active [LyricSong] line's
 * [LyricVoice] background slot so incoming chat appears directly beneath the
 * currently singing main lyric line in Apple Music's native sub-lyric format.
 */
internal object ListenTogetherSubLyricInjector {
    private const val MAX_CHATS_PER_LINE = 2
    private const val MAX_SINGLE_CHAT_CHARS = 56
    private const val MIN_VISIBLE_WINDOW_MS = 3_000L
    private const val MAX_LOOKAHEAD_LINES = 2
    private const val MAX_LOOKAHEAD_GAP_MS = 6_500L
    private const val FRESH_GLOW_DURATION_MS = 3_200L
    private const val MIN_CHAT_DURATION_MS = 350L

    data class SubLyricChat(
        val chatId: Long,
        val lineIndex: Int,
        val text: String,
        val receivedPosMs: Long,
        val arrivedAtUptimeMs: Long = 0L,
    )

    fun formatChatLine(senderName: String, rawText: String): String {
        val cleanName = senderName.replace(Regex("\\s+"), " ").trim().ifEmpty { "成员" }
        val cleanText = rawText.replace(Regex("\\s+"), " ").trim()
        return "$cleanName：$cleanText".take(MAX_SINGLE_CHAT_CHARS)
    }

    fun pickTargetLineIndex(song: LyricSong, positionMs: Long): Int {
        val lines = song.lines
        if (lines.isEmpty()) return -1
        val pos = positionMs.coerceAtLeast(0L)

        // 1. Prefer the line currently covering positionMs, looking ahead up to 2 lines when the
        //    current line is about to scroll past (< 3s left) so chat stays visible cleanly.
        for (i in lines.indices) {
            val line = lines[i]
            if (pos >= line.begin && pos < line.end) {
                if (line.end - pos >= MIN_VISIBLE_WINDOW_MS) {
                    return i
                }
                var bestIndex = i
                val maxIndex = minOf(i + MAX_LOOKAHEAD_LINES, lines.lastIndex)
                for (j in (i + 1)..maxIndex) {
                    val candidate = lines[j]
                    if (candidate.begin - pos > MAX_LOOKAHEAD_GAP_MS) break
                    bestIndex = j
                    if (candidate.end - pos >= MIN_VISIBLE_WINDOW_MS) {
                        return j
                    }
                }
                return bestIndex
            }
        }

        // 2. Otherwise pick the latest line already reached, or the first line if pre-intro.
        var lastPassed = -1
        for (i in lines.indices) {
            if (lines[i].begin <= pos) lastPassed = i else break
        }
        return if (lastPassed >= 0) lastPassed else 0
    }

    fun inject(base: LyricSong, entries: List<SubLyricChat>): LyricSong {
        if (base.lines.isEmpty() || entries.isEmpty()) return base
        val byLine = entries.groupBy { it.lineIndex }
        var changed = false
        val updated = base.lines.mapIndexed { index, line ->
            val chats = byLine[index]?.takeLast(MAX_CHATS_PER_LINE)
            if (chats.isNullOrEmpty()) {
                line
            } else {
                changed = true
                val joined = chats.joinToString(" · ") { it.text }
                val mainBegin = line.main.tokens
                    .firstOrNull { it.isTimed && it.text.isNotBlank() }
                    ?.begin
                    ?: line.main.begin
                    ?: line.begin
                val latestPos = chats.maxOf { it.receivedPosMs }
                val latestArrival = chats.maxOf { it.arrivedAtUptimeMs }
                val freshUntil = if (latestArrival > 0L) latestArrival + FRESH_GLOW_DURATION_MS else 0L
                // Align to mainBegin so LyricTimeline always keeps backgroundAbove = false
                // and the full-line glow lights up immediately beneath the main line without sweep.
                val chatBegin = maxOf(line.begin, mainBegin)
                val chatEnd = maxOf(line.end, latestPos + MIN_CHAT_DURATION_MS, chatBegin + MIN_CHAT_DURATION_MS)
                val origBg = line.background
                val hasOrigBg = origBg.text.isNotBlank() || origBg.tokens.isNotEmpty()
                val nextBg = if (!hasOrigBg) {
                    LyricVoice(
                        text = joined,
                        tokens = emptyList(),
                        begin = chatBegin,
                        end = chatEnd,
                        fullLineGlow = true,
                        freshHighlightUntilUptimeMs = freshUntil,
                        entranceAtUptimeMs = latestArrival,
                    )
                } else {
                    val baseText = origBg.text.ifBlank {
                        origBg.tokens.joinToString("") { token ->
                            if (token.spaceAfter) "${token.text} " else token.text
                        }.trim()
                    }
                    val appendedText = " · $joined"
                    origBg.copy(
                        text = "$baseText$appendedText",
                        tokens = emptyList(),
                        begin = maxOf(mainBegin, origBg.begin ?: mainBegin),
                        end = maxOf(origBg.end ?: chatEnd, chatEnd),
                        fullLineGlow = true,
                        freshHighlightUntilUptimeMs = freshUntil,
                        entranceAtUptimeMs = latestArrival,
                    )
                }
                line.copy(
                    end = maxOf(line.end, chatEnd),
                    background = nextBg,
                )
            }
        }
        return if (changed) base.copy(lines = updated) else base
    }
}
