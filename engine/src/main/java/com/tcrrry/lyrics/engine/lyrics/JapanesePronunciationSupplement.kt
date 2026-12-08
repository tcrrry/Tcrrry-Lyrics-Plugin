package com.tcrrry.lyrics.engine.lyrics

import com.tcrrry.lyrics.dictionary.Tokenizer
import com.tcrrry.lyrics.sources.DirectLyricsRepository
import java.util.Locale

/** Reading dictionary, not translation. Called only by the background lyrics fetch. */
internal object JapanesePronunciationSupplement {
    private class ReadingTokenizer : Tokenizer() {
        private val trie by lazy { com.atilika.kuromoji.trie.DoubleArrayTrie.newInstance(
            com.atilika.kuromoji.util.ResourceResolver { name -> com.tcrrry.lyrics.plugin.PluginLifetime.context.openAsset("kuromoji/$name") }) }
        private val alternativesCache = object : LinkedHashMap<String, List<String>>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 4096
        }
        fun alternatives(surface: String): List<String> {
            alternativesCache[surface]?.let { return it }
            val id = trie.lookup(surface)
            val resolved = if (id <= 0) emptyList() else {
                val dictionary = dictionaryMap[com.atilika.kuromoji.viterbi.ViterbiNode.Type.KNOWN]
                    as com.atilika.kuromoji.dict.TokenInfoDictionary
                dictionary.lookupWordIds(id).asSequence().mapNotNull { word ->
                    dictionary.getAllFeaturesArray(word).getOrNull(7)?.takeUnless { it == "*" }
                }.distinct().toList()
            }
            alternativesCache[surface] = resolved
            return resolved
        }
    }
    private val tokenizer by lazy { ReadingTokenizer() }
    internal data class ReadingUnit(val start: Int, val end: Int, val text: String)
    private data class AlignedKey(val original: String, val pronunciation: String, val spatialVariants: Boolean)
    private val alignedCache = object : LinkedHashMap<AlignedKey, List<ReadingUnit>?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AlignedKey, List<ReadingUnit>?>?) = size > 512
    }
    private val readings = object : LinkedHashMap<String, List<ReadingUnit>?>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ReadingUnit>?>?) = size > 128
    }
    private fun isKanaChar(c: Char): Boolean = c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA'
    private fun isHanChar(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN
    private fun hasKana(text: CharSequence): Boolean {
        for (i in 0 until text.length) if (isKanaChar(text[i])) return true
        return false
    }
    private fun hasHan(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
            i += Character.charCount(cp)
        }
        return false
    }
    private val compoundPrefixReadings = mapOf(
        '雨' to listOf("アマ"),
        '風' to listOf("カザ"),
        '酒' to listOf("サカ"),
        '船' to listOf("フナ"),
        '胸' to listOf("ムナ"),
        '木' to listOf("コ"),
        '火' to listOf("ホ"),
        '白' to listOf("シラ"),
        '金' to listOf("カナ"),
        '稲' to listOf("イナ"),
        '手' to listOf("タ"),
        '目' to listOf("マ"),
        '声' to listOf("コワ"),
        '天' to listOf("アマ"),
        '水' to listOf("ミナ"),
        '上' to listOf("ウワ"),
        '神' to listOf("カム", "カン"),
        '羽' to listOf("ハ"),
        '爪' to listOf("ツマ"),
        '小' to listOf("コ", "サ"),
        '真' to listOf("マ"),
    )
    private val compoundSuffixReadings = mapOf(
        '雨' to listOf("サメ"),
    )

    fun cacheMarker(enabled: Boolean, primary: Boolean = false) = "<!--japanese-pronunciation-r4 enabled=$enabled primary=$primary-->"

    fun cacheMatches(ttml: String, enabled: Boolean, primary: Boolean = false): Boolean =
        !ttml.take(2048).contains("<!--tcrrry-lyrics-v1 ") || ttml.take(2048).contains(cacheMarker(enabled, primary))

    internal fun isMergedOrBrokenReading(
        original: String,
        reading: String,
        adjacentReadings: List<String> = emptyList(),
    ): Boolean {
        if (!hasKana(original) || original.length > 500 || reading.length > 2000) return false
        val readingNorm = reading.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
        val adjNorms = adjacentReadings.map { it.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT) }
            .filter { it.length >= 6 }
        val hasAdjDuplicate = adjNorms.any { adj ->
            readingNorm.length - adj.length >= 4 && (readingNorm.endsWith(adj) || readingNorm.startsWith(adj))
        }
        if (readingNorm.length < 14 && !hasAdjDuplicate) return false
        if (JapaneseRubyAlignment.align(original, reading) != null) return false
        if (hasAdjDuplicate) return true
        val genNorm = reading(original)?.filter(Char::isLetterOrDigit)?.lowercase(Locale.ROOT) ?: return false
        return genNorm.length >= 4 &&
            readingNorm.length >= (genNorm.length * 1.55).toInt() &&
            readingNorm.length - genNorm.length >= 8
    }

    fun fill(result: DirectLyricsRepository.Result,
        estimated: List<DesktopLyricsTtmlConverter.TimedText> = emptyList(),
    ): DirectLyricsRepository.Result {
        val originals = if (estimated.isEmpty()) DesktopLyricsTtmlConverter.pronunciationLines(result)
            else estimated.map { it.start to it.text }
        val native = DesktopLyricsTtmlConverter.pronunciationEntries(result)
            .filter { estimated.isEmpty() || it.first in result.supplementalPronunciationStarts }
        val added = originals.mapNotNull { (start, text) ->
            if (!hasKana(text) || text.length > 500) return@mapNotNull null
            val existing = native.minByOrNull { kotlin.math.abs(it.first - start) }
                ?.takeIf { kotlin.math.abs(it.first - start) <= 1200 && it.second.isNotBlank() && !it.second.equals(text.trim(), true) }
            if (existing != null) {
                val existingIdx = native.indexOf(existing)
                val adjacentReadings = listOfNotNull(
                    native.getOrNull(existingIdx - 1)?.second,
                    native.getOrNull(existingIdx + 1)?.second,
                ).filter { it.isNotBlank() && it != existing.second }
                if (!isMergedOrBrokenReading(text, existing.second, adjacentReadings)) {
                    return@mapNotNull null
                }
            }
            reading(text)?.let { start to it }
        }
        if (added.isEmpty()) return result
        // A provider can send the original text as a dummy pronunciation. Remove
        // that matched entry so it cannot win a tie against our generated reading.
        val replaced = added.mapNotNull { (start, _) -> native.minByOrNull { kotlin.math.abs(it.first - start) }
            ?.takeIf { kotlin.math.abs(it.first - start) <= 1200 } }.toSet()
        return result.copy(
            romanizedLyrics = (native.filterNot { it in replaced } + added).sortedBy { it.first }.joinToString("\n") { (start, text) ->
                String.format(Locale.ROOT, "[%02d:%02d.%03d]%s", start / 60000, start / 1000 % 60, start % 1000, text)
            },
            supplementalPronunciationStarts = result.supplementalPronunciationStarts + added.map { it.first },
            supplementalPronunciationLanguages = result.supplementalPronunciationLanguages + added.associate { it.first to "ja" },
        )
    }

    private fun foldMacronChar(c: Char): Char = when (c) {
        'ā', 'â', 'à', 'á' -> 'a'
        'ī', 'î', 'ì', 'í' -> 'i'
        'ū', 'û', 'ù', 'ú' -> 'u'
        'ē', 'ê', 'è', 'é' -> 'e'
        'ō', 'ô', 'ò', 'ó' -> 'o'
        else -> c
    }

    /** Match the supplied reading against dictionary alternatives, never guess timestamp splits. */
    @Synchronized internal fun alignedUnits(original: String, pronunciation: String, spatialVariants: Boolean = false): List<ReadingUnit>? {
        if (original.length > 500 || pronunciation.length > 2000) return null
        val cacheKey = AlignedKey(original, pronunciation, spatialVariants)
        if (alignedCache.containsKey(cacheKey)) return alignedCache[cacheKey]
        fun normalize(value: String) = value.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
        fun foldNormalized(value: String) = value.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT).let { text ->
            if (!spatialVariants) text else text.map(::foldMacronChar).joinToString("")
        }
        val expected = foldNormalized(pronunciation)
        if (expected.isEmpty()) return null.also { alignedCache[cacheKey] = null }
        if (expected.length > original.length * 10 + 24) return null.also { alignedCache[cacheKey] = null }
        val positions = pronunciation.indices.filter { pronunciation[it].isLetterOrDigit() }
        val preferred = units(original).orEmpty().groupBy { it.start }
        val failed = HashSet<Pair<Int, Int>>()
        var budget = 4096
        var variants = false
        val digits = listOf(listOf("ゼロ", "レイ"), listOf("イチ"), listOf("ニ"), listOf("サン"),
            listOf("ヨン", "シ"), listOf("ゴ"), listOf("ロク"), listOf("ナナ", "シチ"), listOf("ハチ"), listOf("キュウ", "ク"))
        val candidatesByStart = arrayOfNulls<List<Pair<Int, String>>>(original.length)
        fun candidatesFor(start: Int): List<Pair<Int, String>> = candidatesByStart[start] ?: run {
            val candidates = linkedSetOf<Pair<Int, String>>()
            preferred[start].orEmpty().forEach { candidates += it.end to normalize(it.text) }
            if (spatialVariants) candidates.addAll(JapaneseNumericReading.candidates(original, start))
            for (end in start + 1..minOf(original.length, start + 24)) {
                val surface = original.substring(start, end)
                tokenizer.alternatives(surface).forEach { reading ->
                    candidates += end to normalize(KanaRomaji.convert(reading))
                    // Compound rendaku: e.g. 大 + 喧嘩 -> oo + genka.
                    // Only a dictionary-backed kanji suffix after another kanji;
                    // supplied platform letters still have to match completely.
                    if (start > 0 && isHanChar(original[start - 1]) && hasHan(surface)) {
                        val voiced=when(reading.firstOrNull()) {
                            'カ'->'ガ';'キ'->'ギ';'ク'->'グ';'ケ'->'ゲ';'コ'->'ゴ'
                            'サ'->'ザ';'シ'->'ジ';'ス'->'ズ';'セ'->'ゼ';'ソ'->'ゾ'
                            'タ'->'ダ';'チ'->'ヂ';'ツ'->'ヅ';'テ'->'デ';'ト'->'ド'
                            'ハ'->'バ';'ヒ'->'ビ';'フ'->'ブ';'ヘ'->'ベ';'ホ'->'ボ'
                            else->null
                        }
                        if(voiced!=null) candidates+=end to normalize(KanaRomaji.convert(voiced+reading.drop(1)))
                        if (spatialVariants) {
                            val halfVoiced = when (reading.firstOrNull()) {
                                'ハ' -> 'パ'; 'ヒ' -> 'ピ'; 'フ' -> 'プ'; 'ヘ' -> 'ペ'; 'ホ' -> 'ポ'
                                else -> null
                            }
                            if (halfVoiced != null) candidates += end to normalize(KanaRomaji.convert(halfVoiced + reading.drop(1)))
                        }
                    }
                }
                // Colloquial geminated compounds (片っ方): both sides must have
                // dictionary readings. Never infer an arbitrary kanji reading.
                val geminate = surface.indexOf('っ')
                if (spatialVariants && geminate > 0 && geminate < surface.lastIndex &&
                    surface.count { it == 'っ' } == 1 && hasHan(surface.substring(geminate + 1))) {
                    val prefixes = tokenizer.alternatives(surface.substring(0, geminate))
                    val suffixes = tokenizer.alternatives(surface.substring(geminate + 1))
                    for (prefix in prefixes) for (suffix in suffixes) {
                        val roman = normalize(KanaRomaji.convert(suffix))
                        if (roman.startsWith("h") || roman.startsWith("f"))
                            candidates += end to normalize(KanaRomaji.convert(prefix)) + "pp" + roman.drop(1)
                    }
                }
                // ASCII words/digits and kana can legitimately be absent from the dictionary.
                if (surface.all { it in 'A'..'Z' || it in 'a'..'z' || it.isDigit() }) candidates += end to normalize(surface)
                if (spatialVariants && surface.all {
                        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                            it in '\uFF21'..'\uFF3A' || it in '\uFF41'..'\uFF5A' || it in '\uFF10'..'\uFF19'
                    }) {
                    val ascii = surface.map { c ->
                        if (c in '\uFF21'..'\uFF3A' || c in '\uFF41'..'\uFF5A' || c in '\uFF10'..'\uFF19') (c.code - 0xFEE0).toChar() else c
                    }.joinToString("")
                    candidates += end to normalize(ascii)
                }
                if (surface.all { it in 'ぁ'..'ゖ' || it in 'ァ'..'ヺ' || it == 'ー' })
                    candidates += end to normalize(KanaRomaji.convert(surface))
            }
            when (original[start]) {
                'を' -> candidates += start + 1 to "wo"
                'ヲ' -> if (spatialVariants) candidates += start + 1 to "wo"
                'は' -> candidates += start + 1 to "wa"
                'へ' -> candidates += start + 1 to "e"
                'ん', 'ン' -> if (spatialVariants) {
                    candidates += start + 1 to "nn"
                    candidates += start + 1 to "m"
                }
                'づ', 'ヅ' -> if (spatialVariants) {
                    candidates += start + 1 to "du"
                    candidates += start + 1 to "dzu"
                }
                'ぢ', 'ヂ' -> if (spatialVariants) candidates += start + 1 to "di"
                in '0'..'9' -> digits[original[start] - '0'].forEach { candidates += start + 1 to normalize(KanaRomaji.convert(it)) }
            }
            if (spatialVariants) {
                if (start + 1 < original.length && isHanChar(original[start + 1])) {
                    compoundPrefixReadings[original[start]]?.forEach {
                        candidates += start + 1 to normalize(KanaRomaji.convert(it))
                    }
                }
                if (start > 0 && isHanChar(original[start - 1])) {
                    compoundSuffixReadings[original[start]]?.forEach {
                        candidates += start + 1 to normalize(KanaRomaji.convert(it))
                    }
                }
            }
            candidates.toList().also { candidatesByStart[start] = it }
        }
        fun solve(start: Int, offset: Int): List<ReadingUnit>? {
            if (--budget < 0) return null
            if (start == original.length) return emptyList<ReadingUnit>().takeIf { offset == expected.length }
            val state = start to offset
            if (state in failed) return null
            if (!original[start].isLetterOrDigit()) {
                solve(start + 1, offset)?.let { return it }
            }
            val candidates = candidatesFor(start)
            for ((end, reading) in candidates) {
                if (reading.isEmpty()) continue
                val surface = original.substring(start, end)
                val nextOffsets = if (variants && (hasKana(surface) || hasHan(surface)))
                    JapaneseReadingMatch.ends(reading, expected, offset)
                else if (expected.startsWith(reading, offset)) listOf(offset + reading.length) else emptyList()
                for (next in nextOffsets) {
                    val tail = solve(end, next) ?: continue
                    val textEnd = if (next == positions.size) pronunciation.length else positions[next]
                    val actual = pronunciation.substring(positions[offset], textEnd).trim()
                    return listOf(ReadingUnit(start, end, actual)) + tail
                }
            }
            if (variants && (original[start] == 'っ' || original[start] == 'ッ' || original[start] == 'ー')) {
                solve(start + 1, offset)?.let { return it }
            }
            failed += state
            return null
        }
        solve(0, 0)?.takeIf { it.isNotEmpty() }?.let { return it.also { alignedCache[cacheKey] = it } }
        if (!spatialVariants) return null.also { alignedCache[cacheKey] = null }
        // Timing conversion keeps its strict default. Only spatial ruby opts
        // into a second pass, after all existing exact readings have failed.
        variants = true
        failed.clear()
        budget = 8192
        return (solve(0, 0)?.takeIf { it.isNotEmpty() }).also { alignedCache[cacheKey] = it }
    }

    internal fun reading(text: String): String? = units(text)?.joinToString(" ") { it.text }

    @Synchronized internal fun characterReadings(text: String): List<String> =
        tokenizer.alternatives(text).map { KanaRomaji.convert(it) }.distinct()

    internal fun kanaToRomaji(text: String): String = KanaRomaji.convert(text)

    internal fun katakanaToHiragana(text: String): String = buildString(text.length) {
        for (c in text) {
            append(if (c in '\u30A1'..'\u30F6') (c.code - 0x60).toChar() else c)
        }
    }

    internal fun isKanjiChar(c: Char): Boolean =
        Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN || c == '々'

    @Synchronized internal fun characterHiraganaReadings(text: String): List<String> {
        val base = tokenizer.alternatives(text).map(::katakanaToHiragana).filter { it.isNotBlank() }.distinct()
        val result = LinkedHashSet<String>(base)
        for (reading in base) {
            val first = reading.firstOrNull() ?: continue
            val voiced = when (first) {
                'か' -> 'が'; 'き' -> 'ぎ'; 'く' -> 'ぐ'; 'け' -> 'げ'; 'こ' -> 'ご'
                'さ' -> 'ざ'; 'し' -> 'じ'; 'す' -> 'ず'; 'せ' -> 'ぜ'; 'そ' -> 'ぞ'
                'た' -> 'だ'; 'ち' -> 'ぢ'; 'つ' -> 'づ'; 'て' -> 'で'; 'と' -> 'ど'
                'は' -> 'ば'; 'ひ' -> 'び'; 'ふ' -> 'ぶ'; 'へ' -> 'べ'; 'ほ' -> 'ぼ'
                else -> null
            }
            if (voiced != null) result += voiced + reading.drop(1)
            val halfVoiced = when (first) {
                'は' -> 'ぱ'; 'ひ' -> 'ぴ'; 'ふ' -> 'ぷ'; 'へ' -> 'ぺ'; 'ほ' -> 'ぽ'
                else -> null
            }
            if (halfVoiced != null) result += halfVoiced + reading.drop(1)
            if (reading.length >= 2 && reading.last() in "くきつち") {
                result += reading.dropLast(1) + 'っ'
            }
        }
        return result.toList()
    }

    /** Extract Hiragana readings only for Kanji segments (excluding okurigana and pure-kana tokens). */
    @Synchronized internal fun kanjiKanaUnits(text: String): List<ReadingUnit>? {
        if (text.length > 500) return null
        val tokens = tokenizer.tokenize(text)
        val result = ArrayList<ReadingUnit>()
        for (token in tokens) {
            val surface = token.surface
            if (surface.none(::isKanjiChar)) continue
            val rawReading = token.reading?.takeUnless { it == "*" || it.isBlank() } ?: continue
            val fullHira = katakanaToHiragana(rawReading)
            if (fullHira.isBlank() || fullHira.any(::isKanjiChar)) continue

            data class Run(val start: Int, val end: Int, val kanji: Boolean)
            val runs = ArrayList<Run>()
            var pos = 0
            while (pos < surface.length) {
                val isK = isKanjiChar(surface[pos])
                val start = pos
                while (pos < surface.length && isKanjiChar(surface[pos]) == isK) pos++
                runs += Run(start, pos, isK)
            }
            val firstKanji = runs.indexOfFirst { it.kanji }
            val lastKanji = runs.indexOfLast { it.kanji }
            if (firstKanji < 0) continue

            var hiraStart = 0
            var hiraEnd = fullHira.length
            if (firstKanji > 0) {
                val prefix = katakanaToHiragana(surface.substring(0, runs[firstKanji].start))
                if (prefix.isNotEmpty() && fullHira.startsWith(prefix)) hiraStart = prefix.length
            }
            if (lastKanji < runs.lastIndex) {
                val suffix = katakanaToHiragana(surface.substring(runs[lastKanji].end))
                if (suffix.isNotEmpty() && hiraEnd - hiraStart > suffix.length &&
                    fullHira.substring(0, hiraEnd).endsWith(suffix)) {
                    hiraEnd -= suffix.length
                }
            }
            if (hiraStart >= hiraEnd) continue
            val trimmedHira = fullHira.substring(hiraStart, hiraEnd)
            val baseOffset = token.position

            if (firstKanji == lastKanji) {
                result += ReadingUnit(baseOffset + runs[firstKanji].start, baseOffset + runs[firstKanji].end, trimmedHira)
                continue
            }

            // Multiple Kanji runs separated by okurigana (e.g. 思い出す -> 思 / い / 出).
            val innerRuns = runs.subList(firstKanji, lastKanji + 1)
            val matched = ArrayList<ReadingUnit>()
            var cursor = 0
            var ok = true
            var index = 0
            while (index < innerRuns.size) {
                val run = innerRuns[index]
                if (!run.kanji) { index++; continue }
                val nextOkuri = innerRuns.getOrNull(index + 1)
                if (nextOkuri == null) {
                    val piece = trimmedHira.substring(cursor)
                    if (piece.isBlank()) { ok = false; break }
                    matched += ReadingUnit(baseOffset + run.start, baseOffset + run.end, piece)
                    cursor = trimmedHira.length
                    break
                }
                val anchor = katakanaToHiragana(surface.substring(nextOkuri.start, nextOkuri.end))
                val found = if (anchor.isEmpty()) -1 else trimmedHira.indexOf(anchor, cursor + 1)
                if (found <= cursor) { ok = false; break }
                val piece = trimmedHira.substring(cursor, found)
                if (piece.isBlank()) { ok = false; break }
                matched += ReadingUnit(baseOffset + run.start, baseOffset + run.end, piece)
                cursor = found + anchor.length
                index += 2
            }
            if (ok && matched.isNotEmpty()) {
                result += matched
            } else {
                result += ReadingUnit(baseOffset + runs[firstKanji].start, baseOffset + runs[lastKanji].end, trimmedHira)
            }
        }
        return result
    }

    @Synchronized internal fun units(text: String): List<ReadingUnit>? {
        if (text.length > 500) return null
        if (readings.containsKey(text)) return readings[text]
        val tokens = tokenizer.tokenize(text)
        val raw = tokens.map { token ->
            val surface = token.surface
            val value = token.reading?.takeUnless { it == "*" || it.isBlank() } ?: surface
            if (hasHan(value)) return null.also { readings[text] = null }
            when {
                token.partOfSpeechLevel1 == "助詞" && surface == "は" -> "ワ"
                token.partOfSpeechLevel1 == "助詞" && surface == "へ" -> "エ"
                token.partOfSpeechLevel1 == "助詞" && surface == "を" -> "オ"
                else -> value
            }
        }
        val parts = mutableListOf<ReadingUnit>()
        raw.forEachIndexed { index, value ->
            val roman = KanaRomaji.convert(value, raw.getOrNull(index + 1).orEmpty()).trim()
            if (roman.isNotBlank()) {
                val token = tokens[index]
                val part = ReadingUnit(token.position, token.position + token.surface.length, roman)
                if (index > 0 && raw[index - 1].endsWith("ッ") && parts.isNotEmpty()) {
                    val previous = parts.removeAt(parts.lastIndex)
                    parts.add(ReadingUnit(previous.start, part.end, previous.text + part.text))
                } else parts.add(part)
            }
        }
        val result = parts.takeIf { it.isNotEmpty() }
        readings[text] = result
        return result
    }

}

internal object KanaRomaji {
    private val syllables = buildMap<String, String> {
        val rows = listOf(
            "アイウエオ" to "a i u e o", "カキクケコ" to "ka ki ku ke ko",
            "ガギグゲゴ" to "ga gi gu ge go", "サシスセソ" to "sa shi su se so",
            "ザジズゼゾ" to "za ji zu ze zo", "タチツテト" to "ta chi tsu te to",
            "ダヂヅデド" to "da ji zu de do", "ナニヌネノ" to "na ni nu ne no",
            "ハヒフヘホ" to "ha hi fu he ho", "バビブベボ" to "ba bi bu be bo",
            "パピプペポ" to "pa pi pu pe po", "マミムメモ" to "ma mi mu me mo",
            "ヤユヨ" to "ya yu yo", "ラリルレロ" to "ra ri ru re ro", "ワヰヱヲンヴ" to "wa i e o n vu",
            "ァィゥェォャュョヮ" to "a i u e o ya yu yo wa",
        )
        rows.forEach { (characters, latin) -> characters.toList().zip(latin.split(' ')).forEach { (c, r) -> put(c.toString(), r) } }
        listOf("キ" to "ky", "ギ" to "gy", "シ" to "sh", "ジ" to "j", "チ" to "ch", "ヂ" to "j",
            "ニ" to "ny", "ヒ" to "hy", "ビ" to "by", "ピ" to "py", "ミ" to "my", "リ" to "ry").forEach { (c, r) ->
            listOf("ャ" to "a", "ュ" to "u", "ョ" to "o").forEach { (small, vowel) -> put(c + small, r + vowel) }
        }
        listOf("シェ" to "she", "ジェ" to "je", "チェ" to "che", "ティ" to "ti", "ディ" to "di",
            "トゥ" to "tu", "ドゥ" to "du", "ツァ" to "tsa", "ツィ" to "tsi", "ツェ" to "tse", "ツォ" to "tso",
            "ファ" to "fa", "フィ" to "fi", "フェ" to "fe", "フォ" to "fo", "フュ" to "fyu",
            "ウィ" to "wi", "ウェ" to "we", "ウォ" to "wo", "ヴァ" to "va", "ヴィ" to "vi", "ヴェ" to "ve", "ヴォ" to "vo").forEach { put(it.first, it.second) }
    }

    fun convert(input: String, following: String = ""): String {
        val text = input.map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("")
        return buildString {
            var index = 0
            while (index < text.length) {
                val c = text[index]
                if (c == 'ッ') {
                    val next = if (index + 1 < text.length) text.substring(index + 1, minOf(index + 3, text.length))
                        else following.take(2).map { if (it in 'ぁ'..'ゖ') (it.code + 0x60).toChar() else it }.joinToString("")
                    val nextRoma = syllables[next] ?: syllables[next.take(1)]
                    if (nextRoma != null && nextRoma.first() !in "aeioun") append(if (nextRoma.startsWith("ch")) 't' else nextRoma.first())
                    index++
                } else if (c == 'ー') {
                    lastOrNull()?.takeIf { it in "aeiou" }?.let { append(it) }
                    index++
                } else {
                    val pair = text.substring(index, minOf(index + 2, text.length))
                    val roma = syllables[pair]
                    if (roma != null) { append(roma); index += 2 }
                    else {
                        append(syllables[c.toString()] ?: c.toString())
                        if (c == 'ン' && index + 1 < text.length && (syllables[text[index + 1].toString()]?.first()?.let { it in "aeiouy" } == true)) append('\'')
                        index++
                    }
                }
            }
        }
    }
}
