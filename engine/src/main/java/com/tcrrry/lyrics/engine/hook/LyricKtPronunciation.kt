package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement
import com.tcrrry.lyrics.engine.lyrics.JapaneseReadingMatch
import com.tcrrry.lyrics.engine.lyrics.JapaneseRubyAlignment
import com.tcrrry.lyrics.lyrickt.LyricKanaRuby
import com.tcrrry.lyrics.lyrickt.LyricSong
import com.tcrrry.lyrics.lyrickt.LyricToken
import com.tcrrry.lyrics.lyrickt.LyricVoice
import java.util.Locale

/** Recover the baseline's dictionary-backed spatial pairing without inventing word times. */
internal object LyricKtPronunciation {
    private val kanaRegex = Regex("[ぁ-ゖァ-ヺ]")
    private val hangulRegex = Regex("[가-힣]")
    private val cjkScriptRegex = Regex("[ぁ-ゖァ-ヺ\\p{IsHan}가-힣]")
    private val latinLetterRegex = Regex("[A-Za-z]")

    private fun isReversedPrimaryVoice(source: String, pronunciation: String): Boolean =
        pronunciation.isNotBlank() &&
            cjkScriptRegex.containsMatchIn(pronunciation) &&
            latinLetterRegex.containsMatchIn(source) &&
            !cjkScriptRegex.containsMatchIn(source)

    private fun offlineReadingFor(source: String, isJapanese: Boolean): String? = runCatching {
        when {
            hangulRegex.containsMatchIn(source) ->
                com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.koreanReading(source)
            isJapanese && (kanaRegex.containsMatchIn(source) || Regex("[\\p{IsHan}]").containsMatchIn(source)) ->
                JapanesePronunciationSupplement.reading(source)
            kanaRegex.containsMatchIn(source) ->
                JapanesePronunciationSupplement.reading(source)
            else -> null
        }
    }.getOrNull()?.takeIf(String::isNotBlank)

    private fun voiceSourceText(voice: LyricVoice): String =
        voice.tokens.joinToString("") { it.text + if (it.spaceAfter) " " else "" }
            .ifBlank { voice.text }

    private fun voiceFullPronunciation(voice: LyricVoice): String =
        voice.pronunciation.ifBlank {
            voice.tokens.mapNotNull { tok ->
                tok.pronunciation.ifBlank {
                    tok.ruby.joinToString("") { it.text }
                }.trim().takeIf(String::isNotEmpty)
            }.joinToString(" ")
        }

    internal fun sanitizePronunciation(song: LyricSong): LyricSong {
        val hasHangul = song.lines.any { line ->
            hangulRegex.containsMatchIn(voiceSourceText(line.main)) ||
                hangulRegex.containsMatchIn(voiceSourceText(line.background))
        }
        val effectiveLang = song.language.takeUnless { it.equals("ko", ignoreCase = true) && !hasHangul }
        val pairs = ArrayList<Pair<String, String?>>(song.lines.size * 2)
        for (line in song.lines) {
            for (voice in listOf(line.main, line.background)) {
                val src = voiceSourceText(voice)
                if (src.isNotBlank()) {
                    pairs += src to voiceFullPronunciation(voice).takeIf(String::isNotBlank)
                }
            }
        }
        val scope = com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.classifySong(
            pairs,
            rootLanguage = effectiveLang,
            transliterationLanguage = null,
        )
        fun cleanVoice(voice: LyricVoice): LyricVoice {
            val src = voiceSourceText(voice)
            val pron = voiceFullPronunciation(voice)
            if (src.isBlank() || pron.isBlank() || isReversedPrimaryVoice(src, pron)) return voice
            if (com.tcrrry.lyrics.engine.lyrics.PronunciationSubtitlePolicy.usable(src, pron, scope) != null) {
                return voice
            }
            return voice.copy(
                pronunciation = "",
                tokens = voice.tokens.map {
                    if (it.pronunciation.isEmpty() && it.ruby.isEmpty() && it.kanaRuby.isEmpty()) it
                    else it.copy(pronunciation = "", ruby = emptyList(), kanaRuby = emptyList())
                },
            )
        }
        return song.copy(lines = song.lines.map { line ->
            line.copy(main = cleanVoice(line.main), background = cleanVoice(line.background))
        })
    }

    fun align(song: LyricSong): LyricSong {
        val sanitized = sanitizePronunciation(song)
        val japanese = isJapaneseSong(sanitized)
        return sanitized.copy(lines = sanitized.lines.map { line ->
            val mainVoice = if (song.timing != "Word") {
                spatialVoice(line.main, isJapanese = japanese, allowOfflineFallback = true)
            } else {
                line.main
            }
            val main = alignVoice(
                mainVoice,
                allowResilientFallback = japanese,
                isJapanese = japanese,
                allowOfflineFallback = true,
            ).let { if (japanese) annotateKanjiKanaSafe(it) else it }
            val bgVoice = if (song.timing != "Word") {
                spatialVoice(line.background, isJapanese = japanese, allowOfflineFallback = true)
            } else {
                line.background
            }
            val bg = alignVoice(
                bgVoice,
                allowResilientFallback = japanese,
                isJapanese = japanese,
                allowOfflineFallback = true,
            ).let { if (japanese) annotateKanjiKanaSafe(it) else it }
            line.copy(main = main, background = bg)
        })
    }

    internal fun spatialVoice(
        voice: LyricVoice,
        isJapanese: Boolean = false,
        allowOfflineFallback: Boolean = false,
    ): LyricVoice {
        if (voice.pronunciation.isBlank() || voice.tokens.any { it.isTimed || it.pronunciation.isNotBlank() || it.ruby.isNotEmpty() }) return voice
        val source = voice.tokens.joinToString("") { it.text + if (it.spaceAfter) " " else "" }.ifEmpty { voice.text }
        if (isReversedPrimaryVoice(source, voice.pronunciation)) {
            return spatialReversedPrimaryVoice(voice, source)
        }
        val aligned = JapaneseRubyAlignment.align(source, voice.pronunciation)
        if (aligned == null) {
            if (allowOfflineFallback) {
                val offline = offlineReadingFor(source, isJapanese)
                if (offline != null && !offline.equals(voice.pronunciation, ignoreCase = true)) {
                    val fallback = spatialVoice(voice.copy(pronunciation = offline), isJapanese = isJapanese, allowOfflineFallback = false)
                    if (fallback.tokens.any { it.pronunciation.isNotBlank() }) return fallback
                }
            }
            return voice
        }
        val tokens = ArrayList<LyricToken>()
        var cursor = 0
        for (unit in aligned.units) {
            if (unit.start < cursor || unit.end > source.length) return voice
            if (unit.start > cursor) tokens += LyricToken(0, 0, source.substring(cursor, unit.start))
            tokens += LyricToken(0, 0, source.substring(unit.start, unit.end), pronunciation = unit.reading)
            cursor = unit.end
        }
        if (cursor < source.length) tokens += LyricToken(0, 0, source.substring(cursor))
        return voice.copy(tokens = tokens)
    }

    private fun spatialReversedPrimaryVoice(voice: LyricVoice, source: String): LyricVoice {
        val original = voice.pronunciation
        val aligned = JapaneseRubyAlignment.align(original, source) ?: return voice
        val positions = source.indices.filter { source[it].isLetterOrDigit() }
        val ranges = ArrayList<IntRange>(aligned.units.size)
        var posOffset = 0
        for (unit in aligned.units) {
            val len = foldMacronAndNorm(unit.reading).length
            if (len == 0 || posOffset + len > positions.size) return voice
            ranges += positions[posOffset]..positions[posOffset + len - 1]
            posOffset += len
        }
        if (posOffset != positions.size) return voice
        val tokens = ArrayList<LyricToken>(aligned.units.size + 2)
        if (ranges.isNotEmpty() && ranges.first().first > 0) {
            tokens += LyricToken(0L, 0L, source.substring(0, ranges.first().first))
        }
        for (i in aligned.units.indices) {
            val unit = aligned.units[i]
            val range = ranges[i]
            val slice = source.substring(range.first, range.last + 1)
            val trailingEnd = if (i == aligned.units.lastIndex) source.length else ranges[i + 1].first
            val trailing = source.substring(range.last + 1, trailingEnd)
            val origSlice = original.substring(unit.start, unit.end)
            if (trailing == " ") {
                tokens += LyricToken(0L, 0L, slice, spaceAfter = true, pronunciation = origSlice)
            } else {
                tokens += LyricToken(0L, 0L, slice, spaceAfter = false, pronunciation = origSlice)
                if (trailing.isNotEmpty()) {
                    tokens += LyricToken(0L, 0L, trailing)
                }
            }
        }
        return if (tokens.any { it.pronunciation.isNotBlank() }) voice.copy(tokens = tokens) else voice
    }

    internal fun isJapaneseSong(song: LyricSong): Boolean {
        if (song.language.startsWith("ja", ignoreCase = true)) return true
        var kanaCount = 0
        var hangulCount = 0
        for (line in song.lines) {
            for (voice in listOf(line.main, line.background)) {
                val text = voice.text.ifEmpty { voice.tokens.joinToString("") { it.text } }
                kanaCount += kanaRegex.findAll(text).count()
                hangulCount += hangulRegex.findAll(text).count()
            }
        }
        return kanaCount > 0 && kanaCount >= hangulCount
    }

    private fun annotateKanjiKanaSafe(voice: LyricVoice): LyricVoice =
        runCatching { annotateKanjiKana(voice) }.getOrDefault(voice)

    internal fun annotateKanjiKana(voice: LyricVoice): LyricVoice {
        if (voice.tokens.any { it.ruby.isNotEmpty() || it.kanaRuby.isNotEmpty() }) return voice
        if (voice.tokens.isEmpty()) {
            val plain = voice.text
            if (plain.isBlank()) return voice
            val units = JapanesePronunciationSupplement.kanjiKanaUnits(plain).orEmpty()
            if (units.isEmpty()) return voice
            val tokens = ArrayList<LyricToken>()
            var cursor = 0
            for (unit in units) {
                if (unit.start > cursor) {
                    tokens += LyricToken(0L, 0L, plain.substring(cursor, unit.start))
                }
                val surface = plain.substring(unit.start, unit.end)
                tokens += LyricToken(0L, 0L, surface, kanaRuby = listOf(LyricKanaRuby(0, surface.length, unit.text)))
                cursor = unit.end
            }
            if (cursor < plain.length) tokens += LyricToken(0L, 0L, plain.substring(cursor))
            return voice.copy(tokens = tokens)
        }

        val source = voice.tokens.joinToString("") { it.text + if (it.spaceAfter) " " else "" }
        val units = JapanesePronunciationSupplement.kanjiKanaUnits(source).orEmpty()
        if (units.isEmpty()) return voice

        val starts = IntArray(voice.tokens.size)
        var offset = 0
        voice.tokens.forEachIndexed { index, token ->
            starts[index] = offset
            offset += token.text.length + if (token.spaceAfter) 1 else 0
        }
        val perToken = Array(voice.tokens.size) { ArrayList<LyricKanaRuby>() }

        for (unit in units) {
            val single = voice.tokens.indices.singleOrNull {
                unit.start >= starts[it] && unit.end <= starts[it] + voice.tokens[it].text.length
            }
            if (single != null) {
                perToken[single] += LyricKanaRuby(unit.start - starts[single], unit.end - starts[single], unit.text)
                continue
            }
            // Unit spans multiple tokens (e.g. ["東", "京"]). Split across covered Kanji positions.
            val coveredPositions = ArrayList<Pair<Int, Int>>() // tokenIndex to localCharOffset
            for (i in voice.tokens.indices) {
                val tokStart = starts[i]
                val tokEnd = tokStart + voice.tokens[i].text.length
                val overlapStart = maxOf(unit.start, tokStart)
                val overlapEnd = minOf(unit.end, tokEnd)
                if (overlapStart < overlapEnd) {
                    for (absPos in overlapStart until overlapEnd) {
                        if (JapanesePronunciationSupplement.isKanjiChar(source[absPos])) {
                            coveredPositions += i to (absPos - tokStart)
                        }
                    }
                }
            }
            if (coveredPositions.isEmpty()) continue
            val charPieces = splitKanjiUnitAcrossChars(
                coveredPositions.map { (tokIdx, local) -> voice.tokens[tokIdx].text[local] },
                unit.text,
            ) ?: distributeMoras(unit.text, coveredPositions.size)
            var idx = 0
            while (idx < coveredPositions.size) {
                val tokIdx = coveredPositions[idx].first
                val localStart = coveredPositions[idx].second
                var localEnd = localStart + 1
                val buf = StringBuilder(charPieces[idx])
                var next = idx + 1
                while (next < coveredPositions.size && coveredPositions[next].first == tokIdx &&
                    coveredPositions[next].second == localEnd) {
                    buf.append(charPieces[next])
                    localEnd++
                    next++
                }
                if (buf.isNotEmpty()) perToken[tokIdx] += LyricKanaRuby(localStart, localEnd, buf.toString())
                idx = next
            }
        }

        if (perToken.all { it.isEmpty() }) return voice
        return voice.copy(tokens = voice.tokens.mapIndexed { index, token ->
            if (perToken[index].isEmpty()) token else token.copy(kanaRuby = perToken[index])
        })
    }

    private fun splitKanjiUnitAcrossChars(kanjiChars: List<Char>, hiragana: String): List<String>? {
        if (kanjiChars.size !in 2..6) return null
        val solutions = linkedSetOf<List<String>>()
        var budget = 128
        fun solve(index: Int, offset: Int, parts: List<String>) {
            if (--budget < 0 || solutions.size > 1) return
            if (index == kanjiChars.size) {
                if (offset == hiragana.length) solutions += parts
                return
            }
            for (cand in JapanesePronunciationSupplement.characterHiraganaReadings(kanjiChars[index].toString())) {
                if (cand.isNotEmpty() && hiragana.startsWith(cand, offset)) {
                    solve(index + 1, offset + cand.length, parts + cand)
                }
            }
        }
        solve(0, 0, emptyList())
        return solutions.singleOrNull()?.takeIf { budget >= 0 }
    }

    private fun distributeMoras(hiragana: String, count: Int): List<String> {
        val moras = ArrayList<String>()
        var i = 0
        while (i < hiragana.length) {
            val start = i
            i++
            while (i < hiragana.length && hiragana[i] in "ゃゅょぁぃぅぇぉっーャュョァィゥェォッ") i++
            moras += hiragana.substring(start, i)
        }
        if (moras.isEmpty()) return List(count) { if (it == 0) hiragana else "" }
        val result = Array(count) { StringBuilder() }
        for (m in moras.indices) {
            val bucket = (m * count / moras.size).coerceIn(0, count - 1)
            result[bucket].append(moras[m])
        }
        return result.map { it.toString() }
    }

    private data class ReadingAtom(
        val start: Int,
        val end: Int,
        val norm: String,
        val chunkStart: Boolean,
        val isGeminate: Boolean = false,
    )

    private data class DpStep(
        val prevT: Int,
        val prevA: Int,
        val matched: Boolean,
        val tokenCount: Int,
    )

    private val whitespaceRegex = Regex("\\s+")

    internal fun alignVoice(
        voice: LyricVoice,
        allowResilientFallback: Boolean = kanaRegex.containsMatchIn(voice.tokens.joinToString("") { it.text }),
        isJapanese: Boolean = false,
        allowOfflineFallback: Boolean = false,
    ): LyricVoice {
        if (voice.pronunciation.isBlank() || voice.tokens.isEmpty() ||
            voice.tokens.any { it.pronunciation.isNotBlank() || it.ruby.isNotEmpty() }) return voice
        val source = voice.tokens.joinToString("") { it.text + if (it.spaceAfter) " " else "" }
        if (isReversedPrimaryVoice(source, voice.pronunciation)) {
            return alignReversedPrimaryVoice(voice, source)
        }
        val aligned = JapaneseRubyAlignment.align(source, voice.pronunciation)
        if (aligned != null) {
            val starts = IntArray(voice.tokens.size)
            var offset = 0
            voice.tokens.forEachIndexed { index, token ->
                starts[index] = offset
                offset += token.text.length + if (token.spaceAfter) 1 else 0
            }
            val readings = Array(voice.tokens.size) { mutableListOf<String>() }
            for (unit in aligned.units) {
                val single = voice.tokens.indices.singleOrNull {
                    unit.start >= starts[it] && unit.end <= starts[it] + voice.tokens[it].text.length
                }
                if (single != null) {
                    readings[single] += unit.reading
                    continue
                }
                val covered = voice.tokens.indices.filter { index ->
                    val tokenStart = starts[index]
                    val tokenEnd = tokenStart + voice.tokens[index].text.length
                    maxOf(unit.start, tokenStart) < minOf(unit.end, tokenEnd)
                }
                if (covered.isEmpty()) continue
                val active = covered.filter { !isPunctuationOrGeminate(voice.tokens[it].text) }
                if (active.isEmpty()) {
                    readings[covered.first()] += unit.reading
                } else if (active.size == 1) {
                    readings[active[0]] += unit.reading
                } else {
                    val split = splitRomajiAcrossTokens(active.map { voice.tokens[it].text }, unit.reading)
                    active.forEachIndexed { idx, tokenIndex ->
                        val piece = split.getOrNull(idx).orEmpty()
                        if (piece.isNotEmpty()) readings[tokenIndex] += piece
                    }
                }
            }
            val anyAssigned = readings.any { it.isNotEmpty() }
            if (anyAssigned) {
                return voice.copy(pronunciation = "", tokens = voice.tokens.mapIndexed { index, token ->
                    token.copy(pronunciation = readings[index].joinToString(" "))
                })
            }
        }
        if (allowResilientFallback) {
            resilientAlignVoice(voice)?.let { return it }
        }
        if (allowOfflineFallback) {
            val offline = offlineReadingFor(source, isJapanese)
            if (offline != null && !offline.equals(voice.pronunciation, ignoreCase = true)) {
                val fallback = alignVoice(
                    voice.copy(pronunciation = offline),
                    allowResilientFallback = false,
                    isJapanese = isJapanese,
                    allowOfflineFallback = false,
                )
                if (fallback.pronunciation.isEmpty() && fallback.tokens.any { it.pronunciation.isNotBlank() }) {
                    return fallback
                }
            }
        }
        return voice
    }

    private fun alignReversedPrimaryVoice(voice: LyricVoice, source: String): LyricVoice {
        val original = voice.pronunciation
        val aligned = JapaneseRubyAlignment.align(original, source) ?: return voice
        if (aligned.units.isEmpty()) return voice
        val tokStarts = IntArray(voice.tokens.size)
        val tokEnds = IntArray(voice.tokens.size)
        var tCursor = 0
        voice.tokens.forEachIndexed { idx, token ->
            tokStarts[idx] = tCursor
            tCursor += foldMacronAndNorm(token.text).length
            tokEnds[idx] = tCursor
        }
        val unitStarts = IntArray(aligned.units.size)
        val unitEnds = IntArray(aligned.units.size)
        var uCursor = 0
        aligned.units.forEachIndexed { idx, unit ->
            unitStarts[idx] = uCursor
            uCursor += foldMacronAndNorm(unit.reading).length
            unitEnds[idx] = uCursor
        }
        if (tCursor <= 0 || tCursor != uCursor) return voice

        val positions = source.indices.filter { source[it].isLetterOrDigit() }
        val unitHasSpaceBefore = BooleanArray(aligned.units.size)
        if (positions.size == uCursor) {
            for (u in 1 until aligned.units.size) {
                val prevLastPos = if (unitEnds[u - 1] > 0) positions[unitEnds[u - 1] - 1] else -1
                val curFirstPos = if (unitStarts[u] < positions.size) positions[unitStarts[u]] else -1
                if (prevLastPos >= 0 && curFirstPos > prevLastPos) {
                    unitHasSpaceBefore[u] = source.substring(prevLastPos + 1, curFirstPos).any(Char::isWhitespace)
                }
            }
        }

        val perToken = Array(voice.tokens.size) { StringBuilder() }
        for (u in aligned.units.indices) {
            val unit = aligned.units[u]
            val origSlice = original.substring(unit.start, unit.end)
            if (origSlice.isEmpty()) continue
            val covered = voice.tokens.indices.filter {
                maxOf(tokStarts[it], unitStarts[u]) < minOf(tokEnds[it], unitEnds[u])
            }
            if (covered.isEmpty()) continue
            if (covered.size == 1) {
                val idx = covered[0]
                if (perToken[idx].isNotEmpty() && unitHasSpaceBefore[u]) perToken[idx].append(' ')
                perToken[idx].append(origSlice)
            } else if (origSlice.length == covered.size) {
                covered.forEachIndexed { k, idx ->
                    if (k == 0 && perToken[idx].isNotEmpty() && unitHasSpaceBefore[u]) perToken[idx].append(' ')
                    perToken[idx].append(origSlice[k])
                }
            } else {
                val bestIdx = covered.maxByOrNull {
                    minOf(tokEnds[it], unitEnds[u]) - maxOf(tokStarts[it], unitStarts[u])
                } ?: covered.first()
                if (perToken[bestIdx].isNotEmpty() && unitHasSpaceBefore[u]) perToken[bestIdx].append(' ')
                perToken[bestIdx].append(origSlice)
            }
        }
        return if (perToken.any { it.isNotEmpty() }) {
            voice.copy(
                pronunciation = "",
                tokens = voice.tokens.mapIndexed { idx, token ->
                    token.copy(pronunciation = perToken[idx].toString())
                },
            )
        } else {
            voice
        }
    }

    private fun foldMacronChar(c: Char): Char = when (c) {
        'ā', 'â', 'à', 'á' -> 'a'
        'ī', 'î', 'ì', 'í' -> 'i'
        'ū', 'û', 'ù', 'ú' -> 'u'
        'ē', 'ê', 'è', 'é' -> 'e'
        'ō', 'ô', 'ò', 'ó' -> 'o'
        else -> c
    }

    private fun foldMacronAndNorm(text: String): String = text.filter(Char::isLetterOrDigit)
        .lowercase(Locale.ROOT)
        .map(::foldMacronChar)
        .joinToString("")

    private fun isPunctuationOrGeminate(text: String): Boolean =
        text.all { !it.isLetterOrDigit() || it == 'っ' || it == 'ッ' || it == 'ー' }

    private fun tokenRomanCandidates(surface: String): List<String> {
        if (surface.isEmpty()) return emptyList()
        val out = linkedSetOf<String>()
        if (surface.all {
                it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                    it in '\uFF21'..'\uFF3A' || it in '\uFF41'..'\uFF5A' || it in '\uFF10'..'\uFF19'
            }) {
            val ascii = surface.map { c ->
                if (c in '\uFF21'..'\uFF3A' || c in '\uFF41'..'\uFF5A' || c in '\uFF10'..'\uFF19') {
                    (c.code - 0xFEE0).toChar()
                } else {
                    c
                }
            }.joinToString("")
            foldMacronAndNorm(ascii).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        JapanesePronunciationSupplement.characterReadings(surface).forEach { reading ->
            foldMacronAndNorm(reading).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        if (surface.length == 1 && JapanesePronunciationSupplement.isKanjiChar(surface[0])) {
            JapanesePronunciationSupplement.characterHiraganaReadings(surface).forEach { hira ->
                foldMacronAndNorm(JapanesePronunciationSupplement.kanaToRomaji(hira))
                    .takeIf { it.isNotEmpty() }?.let { out += it }
            }
        } else if (surface.length in 2..3 && surface.all { JapanesePronunciationSupplement.isKanjiChar(it) } && out.size < 4) {
            var combos = listOf("")
            for (ch in surface) {
                val nextParts = JapanesePronunciationSupplement.characterHiraganaReadings(ch.toString())
                    .map { foldMacronAndNorm(JapanesePronunciationSupplement.kanaToRomaji(it)) }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(4)
                if (nextParts.isEmpty()) {
                    combos = emptyList()
                    break
                }
                combos = combos.flatMap { prefix -> nextParts.map { prefix + it } }.take(12)
            }
            out.addAll(combos)
        }
        if (surface.all { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヺ' || it == 'ー' }) {
            foldMacronAndNorm(JapanesePronunciationSupplement.kanaToRomaji(surface))
                .takeIf { it.isNotEmpty() }?.let { out += it }
            if (surface.length >= 2 && (surface.endsWith('っ') || surface.endsWith('ッ'))) {
                val base = foldMacronAndNorm(JapanesePronunciationSupplement.kanaToRomaji(surface.dropLast(1)))
                if (base.isNotEmpty()) {
                    out += base
                    for (c in "tkspc") out += base + c
                }
            }
        }
        when (surface) {
            "を", "ヲ" -> { out += "wo"; out += "o" }
            "は" -> { out += "wa"; out += "ha" }
            "へ" -> { out += "e"; out += "he" }
            "ん", "ン" -> { out += "n"; out += "nn"; out += "m" }
            "づ", "ヅ" -> { out += "zu"; out += "du"; out += "dzu" }
            "ぢ", "ヂ" -> { out += "ji"; out += "di" }
        }
        return out.toList()
    }

    private fun splitRomajiAcrossTokens(tokenTexts: List<String>, readingText: String): List<String> {
        val count = tokenTexts.size
        if (count == 0) return emptyList()
        if (count == 1) return listOf(readingText.trim())

        val expected = foldMacronAndNorm(readingText)
        val positions = readingText.indices.filter { readingText[it].isLetterOrDigit() }
        if (expected.isNotEmpty() && positions.size == expected.length) {
            val candLists = tokenTexts.map(::tokenRomanCandidates)
            val failed = HashSet<Pair<Int, Int>>()
            var budget = 512
            fun solveDict(tokenIdx: Int, offset: Int): List<String>? {
                if (--budget < 0) return null
                if (tokenIdx == count) return if (offset == expected.length) emptyList() else null
                if (offset >= expected.length) return null
                val state = tokenIdx to offset
                if (state in failed) return null
                for (cand in candLists[tokenIdx]) {
                    for (next in JapaneseReadingMatch.ends(cand, expected, offset)) {
                        val tail = solveDict(tokenIdx + 1, next) ?: continue
                        val textEnd = if (next == positions.size) readingText.length else positions[next]
                        val actual = readingText.substring(positions[offset], textEnd).trim()
                        return listOf(actual) + tail
                    }
                }
                failed += state
                return null
            }
            solveDict(0, 0)?.let { return it }
        }

        val words = readingText.trim().split(whitespaceRegex).filter { it.isNotEmpty() }
        if (words.size == count) return words
        if (words.size > count) {
            return List(count) { idx ->
                val s = idx * words.size / count
                val e = (idx + 1) * words.size / count
                words.subList(s, e).joinToString(" ")
            }
        }

        val atoms = segmentPronunciationToAtoms(readingText)
        if (atoms.size >= count) {
            return List(count) { idx ->
                val s = idx * atoms.size / count
                val e = (idx + 1) * atoms.size / count
                readingText.substring(atoms[s].start, atoms[e - 1].end).trim()
            }
        }
        if (atoms.isNotEmpty()) {
            return List(count) { idx ->
                if (idx < atoms.size) readingText.substring(atoms[idx].start, atoms[idx].end).trim() else ""
            }
        }
        return List(count) { if (it == 0) readingText.trim() else "" }
    }

    private fun segmentPronunciationToAtoms(text: String): List<ReadingAtom> {
        val atoms = ArrayList<ReadingAtom>()
        var idx = 0
        val vowels = "aeiouāīūēōâîûêôàìùèòáíúéó"
        val clusters = listOf(
            "sh", "ch", "ts", "ky", "gy", "ny", "hy", "by", "py", "my",
            "ry", "sy", "ty", "jy", "zy", "dy", "dz", "th", "ph", "wh", "qu"
        )
        while (idx < text.length) {
            while (idx < text.length && text[idx].isWhitespace()) idx++
            if (idx >= text.length) break
            var chunkEnd = idx
            while (chunkEnd < text.length && !text[chunkEnd].isWhitespace()) chunkEnd++
            var firstInChunk = true
            var pos = idx
            while (pos < chunkEnd) {
                if (!text[pos].isLetterOrDigit()) {
                    pos++
                    continue
                }
                val start = pos
                val c0 = foldMacronChar(text[pos].lowercaseChar())
                val c1 = if (pos + 1 < chunkEnd) foldMacronChar(text[pos + 1].lowercaseChar()) else '\u0000'
                if (c0 == c1 && c0 in 'a'..'z' && c0 !in "aeioun" &&
                    pos + 2 < chunkEnd && text[pos + 2].isLetter()
                ) {
                    atoms += ReadingAtom(start, start + 1, c0.toString(), firstInChunk, isGeminate = true)
                    firstInChunk = false
                    pos += 1
                    continue
                }
                if (c0.isDigit()) {
                    while (pos < chunkEnd && text[pos].isDigit()) pos++
                    atoms += ReadingAtom(start, pos, text.substring(start, pos), firstInChunk)
                    firstInChunk = false
                    continue
                }
                if (c0 in vowels) {
                    pos++
                    atoms += ReadingAtom(start, pos, foldMacronAndNorm(text.substring(start, pos)), firstInChunk)
                    firstInChunk = false
                    continue
                }
                val two = if (pos + 1 < chunkEnd) "$c0$c1" else ""
                val onsetLen = if (two in clusters && pos + 2 < chunkEnd &&
                    foldMacronChar(text[pos + 2].lowercaseChar()) in vowels
                ) 2 else if (pos + 1 < chunkEnd && foldMacronChar(text[pos + 1].lowercaseChar()) in vowels) 1 else 0
                if (onsetLen > 0) {
                    pos += onsetLen + 1
                } else {
                    pos++
                }
                val norm = foldMacronAndNorm(text.substring(start, pos))
                if (norm.isNotEmpty()) {
                    atoms += ReadingAtom(start, pos, norm, firstInChunk)
                    firstInChunk = false
                }
            }
            idx = chunkEnd
        }
        return atoms
    }

    private fun resilientAlignVoice(voice: LyricVoice): LyricVoice? {
        val activeIndices = voice.tokens.indices.filter { !isPunctuationOrGeminate(voice.tokens[it].text) }
        val tokenCount = activeIndices.size
        if (tokenCount < 2 || tokenCount > 80) return null

        val rawPron = voice.pronunciation
        val atoms = segmentPronunciationToAtoms(rawPron)
        val atomCount = atoms.size
        if (atomCount == 0 || atomCount > 160) return null

        val concatBuilder = StringBuilder()
        val atomStartInConcat = IntArray(atomCount + 1)
        val totalLen = atoms.sumOf { it.norm.length }
        val endOffToAtom = IntArray(totalLen + 1) { -1 }
        endOffToAtom[0] = 0
        atoms.forEachIndexed { idx, atom ->
            atomStartInConcat[idx] = concatBuilder.length
            concatBuilder.append(atom.norm)
            endOffToAtom[concatBuilder.length] = idx + 1
        }
        atomStartInConcat[atomCount] = concatBuilder.length
        val concat = concatBuilder.toString()

        val spanCandidates = HashMap<Pair<Int, Int>, List<String>>()
        for (t in 0 until tokenCount) {
            for (tLen in 1..minOf(3, tokenCount - t)) {
                val combined = (0 until tLen).joinToString("") { voice.tokens[activeIndices[t + it]].text }
                val cands = tokenRomanCandidates(combined)
                if (cands.isNotEmpty()) spanCandidates[t to tLen] = cands
            }
        }

        val minScore = Int.MIN_VALUE / 4
        val best = Array(tokenCount + 1) { IntArray(atomCount + 1) { minScore } }
        val prev = Array(tokenCount + 1) { Array<DpStep?>(atomCount + 1) { null } }
        best[0][0] = 0

        fun relax(nextT: Int, nextA: Int, score: Int, step: DpStep) {
            if (score > best[nextT][nextA]) {
                best[nextT][nextA] = score
                prev[nextT][nextA] = step
            }
        }

        for (t in 0 until tokenCount) {
            for (a in 0..atomCount) {
                val baseScore = best[t][a]
                if (baseScore <= minScore / 2) continue

                if (a < atomCount) {
                    val tryStarts = if (atoms[a].isGeminate && a + 1 < atomCount) listOf(a, a + 1) else listOf(a)
                    for (tLen in 1..minOf(3, tokenCount - t)) {
                        val cands = spanCandidates[t to tLen].orEmpty()
                        for (cand in cands) {
                            for (matchStart in tryStarts) {
                                for (endOff in JapaneseReadingMatch.ends(cand, concat, atomStartInConcat[matchStart])) {
                                    val a2 = if (endOff in endOffToAtom.indices) endOffToAtom[endOff] else -1
                                    if (a2 > matchStart) {
                                        val chunkBonus = if (a == 0 || atoms[a].chunkStart) 5 else 0
                                        val bonus = 100 * tLen + 10 * (a2 - a) + chunkBonus
                                        relax(t + tLen, a2, baseScore + bonus, DpStep(t, a, true, tLen))
                                    }
                                }
                            }
                        }
                    }
                    for (aLen in 1..minOf(4, atomCount - a)) {
                        val penalty = -45 - 15 * aLen
                        relax(t + 1, a + aLen, baseScore + penalty, DpStep(t, a, false, 1))
                    }
                }
                relax(t + 1, a, baseScore - 90, DpStep(t, a, false, 1))
            }
        }

        if (best[tokenCount][atomCount] <= minScore / 2) return null

        val steps = ArrayList<Pair<Pair<Int, Int>, Pair<Int, Int>>>()
        var curT = tokenCount
        var curA = atomCount
        var anchoredTokens = 0
        var unmatchedAtoms = 0
        while (curT > 0 || curA > 0) {
            val step = prev[curT][curA] ?: return null
            if (step.matched) anchoredTokens += step.tokenCount
            else unmatchedAtoms += (curA - step.prevA)
            steps += (step.prevT to curT) to (step.prevA to curA)
            curT = step.prevT
            curA = step.prevA
        }

        val minRequiredAnchors = maxOf(2, (tokenCount * 55 + 99) / 100)
        if (anchoredTokens < minRequiredAnchors) return null
        if (unmatchedAtoms > maxOf(4, atomCount / 3)) return null

        val assigned = Array(voice.tokens.size) { "" }
        for ((tRange, aRange) in steps.asReversed()) {
            val (tStart, tEnd) = tRange
            val (aStart, aEnd) = aRange
            if (aStart >= aEnd) continue
            val slice = rawPron.substring(atoms[aStart].start, atoms[aEnd - 1].end).trim()
            if (slice.isEmpty()) continue
            val groupTokens = (tStart until tEnd).map { voice.tokens[activeIndices[it]].text }
            val pieces = splitRomajiAcrossTokens(groupTokens, slice)
            for (offset in 0 until (tEnd - tStart)) {
                assigned[activeIndices[tStart + offset]] = pieces.getOrNull(offset).orEmpty()
            }
        }

        if (assigned.all { it.isBlank() }) return null
        return voice.copy(
            pronunciation = "",
            tokens = voice.tokens.mapIndexed { idx, tok -> tok.copy(pronunciation = assigned[idx]) },
        )
    }
}
