package com.tcrrry.lyrics.engine.hook
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences

import com.tcrrry.lyrics.sources.DirectLyricsRepository
import com.tcrrry.lyrics.engine.lyrics.DesktopLyricsTtmlConverter
import java.text.Normalizer

/** Exact text, global offset compensation, and anchor-bounded fine-tuning; never replace the primary word-timed body. */
internal object CrossSourceAuxiliary {
    private data class Row(
        val start: Long,
        val text: String,
        val loose: String,
        val core: String,
        val key: String,
        val raw: String,
        val index: Int,
    )
    private val paragraphs = Regex("(?is)<p\\b([^>]*)>(.*?)</p\\s*>")
    private val tags = Regex("<[^>]+>")
    private val bgSpanStart = Regex("(?is)<span\\b[^>]*\\bttm:role\\s*=\\s*[\"']x-bg[\"'][^>]*>")
    private val spanToken = Regex("(?is)</?span\\b[^>]*>")
    private val parens = Regex("[(（\\[【][^()（）\\[\\]【】]{1,40}[)）\\]】]")
    private val speakerPrefix = Regex("(?i)^(?:[男女合AB]|chorus|verse|rap|vocal|bg)\\s*[:：]\\s*")
    private val beginAttr = Regex("\\bbegin\\s*=\\s*[\"']([^\"']+)")
    private val itunesKeyAttr = Regex("\\bitunes:key\\s*=\\s*[\"']([^\"']+)")
    private val textForPattern = Regex("(?is)<text for=[\"']([^\"']+)[\"']>(.*?)</text>")
    private val translationTrackPattern = Regex("(?is)<translation\\b[^>]*>(.*?)</translation>")
    private val transliterationTrackPattern = Regex("(?is)<transliteration\\b[^>]*>(.*?)</transliteration>")

    private fun stripBgSpans(html: String): String {
        if (!html.contains("x-bg", ignoreCase = true)) return html
        var current = html
        while (true) {
            val start = bgSpanStart.find(current) ?: return current
            var depth = 1
            var closeEnd = -1
            for (token in spanToken.findAll(current, start.range.last + 1)) {
                if (token.value.startsWith("</")) depth-- else depth++
                if (depth == 0) {
                    closeEnd = token.range.last + 1
                    break
                }
            }
            if (closeEnd < 0) return current
            current = current.substring(0, start.range.first) + " " + current.substring(closeEnd)
        }
    }

    private fun normalized(text: String) = com.tcrrry.lyrics.engine.lyrics.ChineseTextKey.of(
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT)
            .filterNot(Char::isWhitespace),
    )

    private fun time(text: String): Long? = runCatching {
        if (text.endsWith("ms")) return@runCatching text.dropLast(2).toDouble().toLong()
        if (text.endsWith("s")) return@runCatching (text.dropLast(1).toDouble() * 1000).toLong()
        (text.split(':').fold(0.0) { value, part -> value * 60 + part.toDouble() } * 1000).toLong()
    }.getOrNull()

    private fun rows(ttml: String) = paragraphs.findAll(ttml).mapIndexedNotNull { index, match ->
        val begin = beginAttr.find(match.groupValues[1])?.groupValues?.get(1)
        // Native Word TTML can carry timings only on its child spans.
        val start = begin?.let(::time) ?: NativeLyricsTimedWords.parse(match.groupValues[2])?.words?.firstOrNull()?.first
            ?: return@mapIndexedNotNull null
        val key = itunesKeyAttr.find(match.groupValues[1])?.groupValues?.get(1).orEmpty()
        val bodyHtml = match.groupValues[2]
        val fullText = LyricsAuxiliaryText.plain(tags.replace(bodyHtml, ""))
        val mainHtml = stripBgSpans(bodyHtml)
        val mainText = if (mainHtml === bodyHtml) fullText else LyricsAuxiliaryText.plain(tags.replace(mainHtml, ""))
        val norm = normalized(fullText)
        val loose = looseNormalized(fullText)
        val core = coreNormalized(mainText).ifBlank { coreNormalized(fullText) }.ifBlank { loose }
        Row(start, norm, loose, core, key, fullText, index)
    }.toList()
    private fun track(ttml: String, name: String): Map<String, String> {
        val pattern = when (name) {
            "translation" -> translationTrackPattern
            "transliteration" -> transliterationTrackPattern
            else -> Regex("(?is)<$name\\b[^>]*>(.*?)</$name>")
        }
        val block = pattern.find(ttml)?.groupValues?.get(1) ?: return emptyMap()
        return textForPattern.findAll(block).associate {
            it.groupValues[1] to it.groupValues[2].replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        }
    }
    fun dictionary(context: android.content.Context, id: Long, primary: String): String {
        val original = rows(primary)
        if (original.isEmpty()) return primary
        val lyrics = original.joinToString("\n") {
            val time = java.lang.String.format(java.util.Locale.US, "[%02d:%02d.%03d]", it.start / 60000, it.start / 1000 % 60, it.start % 1000)
            time + it.raw
        }
        val existing=track(primary,"transliteration")
        val nativeReadings=original.mapNotNull { row -> existing[row.key]?.takeIf(String::isNotBlank)?.let { reading ->
            java.lang.String.format(java.util.Locale.US,"[%02d:%02d.%03d]%s",row.start/60000,row.start/1000%60,row.start%1000,reading)
        } }.joinToString("\n")
        var source = DirectLyricsRepository.Result(lyrics = lyrics,romanizedLyrics=nativeReadings)
        source = com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.fill(context, id, source)
        if (context.pluginPreferences("japanese_pronunciation", android.content.Context.MODE_PRIVATE).getBoolean("enabled", true))
            source = com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.fill(source)
        // Read back the generated LRC directly. A TTML round-trip can drop empty
        // rows or re-group timestamps, which must not shift the native row keys.
        val readings = DesktopLyricsTtmlConverter.pronunciationEntries(source).groupBy { it.first }
        val values = original.mapNotNull { row ->
            readings[row.start]?.map { it.second }?.distinct()?.singleOrNull()?.let { row.index to it }
        }.toMap()
        return TtmlSubtitleTrack.attachPronunciation(primary, values) ?: primary
    }

    fun enrichFromTtml(primary: String, previous: String): String {
        val target = rows(primary)
        val old = rows(previous)
        val translated = TtmlSubtitleTrack.subtitleValues(previous)
        val readings = TtmlSubtitleTrack.subtitleValues(previous, true)
        val pairs = target.mapNotNull { row ->
            val other = old.singleOrNull { it.text == row.text && row.text.isNotBlank() &&
                kotlin.math.abs(it.start - row.start) <= 1200L } ?: return@mapNotNull null
            if (target.count { it.text == other.text && kotlin.math.abs(it.start - other.start) <= 1200L } != 1)
                return@mapNotNull null
            row.index to other.index
        }
        val ordered = pairs.filter { (a, b) -> pairs.none { (c, d) -> (c < a && d > b) || (c > a && d < b) } }
        var result = TtmlSubtitleTrack.attach(primary, ordered.mapNotNull { (a, b) -> translated[b]?.let { a to it } }.toMap()) ?: primary
        result = TtmlSubtitleTrack.attachPronunciation(result, ordered.mapNotNull { (a, b) -> readings[b]?.let { a to it } }.toMap()) ?: result
        if (result != primary) {
            val current = TtmlAuxiliaryOrigins.read(primary) ?: TtmlAuxiliaryOrigins.original(AutoLyricsCachePolicy.readSource(primary).orEmpty(), primary)
            val old = TtmlAuxiliaryOrigins.read(previous) ?: TtmlAuxiliaryOrigins.original(AutoLyricsCachePolicy.readSource(previous).orEmpty(), previous)
            val addedTranslation = TtmlSubtitleTrack.subtitleValues(result).keys - TtmlSubtitleTrack.subtitleValues(primary).keys
            val addedReading = TtmlSubtitleTrack.subtitleValues(result, true).keys - TtmlSubtitleTrack.subtitleValues(primary, true).keys
            result = current.copy(
                translation = current.translation + if (addedTranslation.isNotEmpty()) old.translation else emptySet(),
                pronunciation = current.pronunciation + if (addedReading.isNotEmpty()) old.pronunciation else emptySet()
            ).attach(result)
        }
        return result
    }

    internal data class AlignmentAnalysis(
        val totalPrimaryLines: Int,
        val directMatched: Int,
        val autoShiftMs: Long,
        val shiftedMatched: Int,
        val forceMatched: Int,
        val translationLinesAvailable: Int,
        val pronunciationLinesAvailable: Int,
        val medianDeltaMs: Long?,
    )

    private val punctuation = Regex("[\\p{P}\\p{S}]")
    private fun looseNormalized(text: String) = normalized(text).replace(punctuation, "")
    private fun coreNormalized(text: String): String {
        val noSpeaker = speakerPrefix.replace(text.trim(), "")
        val stripped = parens.replace(noSpeaker, " ").trim()
        val looseStripped = looseNormalized(stripped)
        return if (looseStripped.isNotBlank()) looseStripped else looseNormalized(noSpeaker)
    }

    private fun charDiceSimilarity(first: String, second: String): Double {
        if (first.isBlank() || second.isBlank()) return 0.0
        if (first == second) return 1.0
        val counts = mutableMapOf<Char, Int>()
        first.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        var overlap = 0
        second.forEach { ch ->
            val prev = counts[ch] ?: 0
            if (prev > 0) {
                overlap++
                counts[ch] = prev - 1
            }
        }
        return (2.0 * overlap) / (first.length + second.length).toDouble()
    }

    private fun compatibleScript(first: String, second: String): Boolean {
        fun scriptBucket(text: String): Int = when {
            text.any { it in '\u3040'..'\u30ff' || it in '\u4e00'..'\u9fff' } -> 1
            text.any { it in '\uac00'..'\ud7af' } -> 2
            text.any { it in 'a'..'z' } -> 3
            else -> 0
        }
        val b1 = scriptBucket(first)
        val b2 = scriptBucket(second)
        return b1 != 0 && b1 == b2
    }

    private fun bigramSimilarity(first: String, second: String): Double {
        if (first.isBlank() || second.isBlank()) return 0.0
        if (first == second) return 1.0
        if (first.length < 2 || second.length < 2) {
            return if (first in second || second in first) 0.5 else 0.0
        }
        val left = (0 until first.length - 1).mapTo(mutableSetOf()) { first.substring(it, it + 2) }
        val right = (0 until second.length - 1).mapTo(mutableSetOf()) { second.substring(it, it + 2) }
        val overlap = left.count { it in right }
        return (2.0 * overlap) / (left.size + right.size).toDouble()
    }

    private fun estimateGlobalOffsetMs(targetRows: List<Row>, otherRows: List<Row>): Pair<Long, Int>? {
        val required = maxOf(3, minOf(targetRows.size, otherRows.size) / 5)
        if (targetRows.size < 3 || otherRows.size < 3) return null
        val targetByKey = targetRows.indices.groupBy { targetRows[it].core }.filterKeys { it.length >= 2 }
        val otherByKey = otherRows.indices.groupBy { otherRows[it].core }.filterKeys { it.length >= 2 }
        val deltas = mutableListOf<Long>()
        targetByKey.forEach { (key, tIdx) ->
            val oIdx = otherByKey[key] ?: return@forEach
            if (tIdx.size == 1 && oIdx.size == 1) {
                val delta = otherRows[oIdx[0]].start - targetRows[tIdx[0]].start
                if (kotlin.math.abs(delta) <= 15_000L) deltas += delta
            }
        }
        if (deltas.size < 3) {
            targetRows.forEach { tRow ->
                val tKey = tRow.core
                if (tKey.length < 2) return@forEach
                val nearby = otherRows.filter { it.core == tKey && kotlin.math.abs(it.start - tRow.start) <= 15_000L }
                if (nearby.size == 1) deltas += (nearby[0].start - tRow.start)
            }
        }
        if (deltas.size < required) return null
        val sorted = deltas.sorted()
        var bestCluster = emptyList<Long>()
        var bestCenterDist = Long.MAX_VALUE
        for (center in sorted) {
            val cluster = sorted.filter { kotlin.math.abs(it - center) <= 1_200L }
            val centerDist = kotlin.math.abs(center)
            if (cluster.size > bestCluster.size ||
                (cluster.size == bestCluster.size && centerDist < bestCenterDist)
            ) {
                bestCluster = cluster
                bestCenterDist = centerDist
            }
        }
        val median = bestCluster.getOrNull(bestCluster.size / 2) ?: return null
        val consistent = bestCluster.size
        return if (consistent >= required) median to consistent else null
    }

    private fun computeIndexMatches(
        targetRows: List<Row>,
        otherRows: List<Row>,
        shiftMs: Long,
        allowLoose: Boolean,
        autoRefine: Boolean,
        forceAlign: Boolean,
    ): List<Pair<Int, Int>> {
        fun nearbyStrict(left: Row, right: Row) = left.text.isNotBlank() && left.text == right.text &&
            kotlin.math.abs((right.start - shiftMs) - left.start) <= 1200L

        val strictPairs = targetRows.mapIndexedNotNull { index, row ->
            val other = otherRows.indices.singleOrNull { nearbyStrict(row, otherRows[it]) } ?: return@mapIndexedNotNull null
            if (targetRows.count { nearbyStrict(it, otherRows[other]) } != 1) return@mapIndexedNotNull null
            index to other
        }
        val ordered = strictPairs.filter { (a, b) ->
            strictPairs.none { (c, d) -> (c < a && d > b) || (c > a && d < b) }
        }.toMutableList()

        fun conflicts(a: Int, b: Int): Boolean =
            ordered.any { (p, q) -> p == a || q == b || (p < a && q > b) || (p > a && q < b) }

        fun isMergedAdjacentPair(tIdx: Int, oIdx: Int, singleSim: Double): Boolean {
            val tKey = targetRows[tIdx].core
            val oKey = otherRows[oIdx].core
            if (oKey.length > tKey.length) {
                for (adjT in listOf(tIdx - 1, tIdx + 1)) {
                    if (adjT !in targetRows.indices) continue
                    val adjKey = targetRows[adjT].core
                    if (adjKey.length < 2) continue
                    val combined = if (adjT < tIdx) adjKey + tKey else tKey + adjKey
                    val combinedSim = maxOf(bigramSimilarity(combined, oKey), charDiceSimilarity(combined, oKey))
                    if (combinedSim > singleSim + 0.08) return true
                    if (tKey in oKey) {
                        val rem = oKey.replaceFirst(tKey, "")
                        if (rem.length >= 2 && (adjKey in rem || rem in adjKey || bigramSimilarity(rem, adjKey) >= 0.55)) {
                            return true
                        }
                    }
                }
            } else if (tKey.length > oKey.length) {
                for (adjO in listOf(oIdx - 1, oIdx + 1)) {
                    if (adjO !in otherRows.indices) continue
                    val adjKey = otherRows[adjO].core
                    if (adjKey.length < 2) continue
                    val combined = if (adjO < oIdx) adjKey + oKey else oKey + adjKey
                    val combinedSim = maxOf(bigramSimilarity(tKey, combined), charDiceSimilarity(tKey, combined))
                    if (combinedSim > singleSim + 0.08) return true
                    if (oKey in tKey) {
                        val rem = tKey.replaceFirst(oKey, "")
                        if (rem.length >= 2 && (adjKey in rem || rem in adjKey || bigramSimilarity(rem, adjKey) >= 0.55)) {
                            return true
                        }
                    }
                }
            }
            return false
        }

        if (allowLoose) {
            val usedT = ordered.mapTo(mutableSetOf()) { it.first }
            val usedO = ordered.mapTo(mutableSetOf()) { it.second }
            fun looseKeyMatch(tIdx: Int, oIdx: Int): Boolean {
                val tl = targetRows[tIdx].loose
                val tc = targetRows[tIdx].core
                val ol = otherRows[oIdx].loose
                val oc = otherRows[oIdx].core
                return (tl.isNotBlank() && tl == ol) || (tc.isNotBlank() && tc == oc)
            }
            fun nearbyLoose(tIdx: Int, oIdx: Int): Boolean =
                looseKeyMatch(tIdx, oIdx) &&
                    kotlin.math.abs((otherRows[oIdx].start - shiftMs) - targetRows[tIdx].start) <= 1200L
            val loosePairs = targetRows.indices.filter { it !in usedT }.mapNotNull { tIdx ->
                val oIdx = otherRows.indices.filter { it !in usedO }.singleOrNull { nearbyLoose(tIdx, it) }
                    ?: return@mapNotNull null
                if (targetRows.indices.filter { it !in usedT }.count { nearbyLoose(it, oIdx) } != 1) return@mapNotNull null
                tIdx to oIdx
            }
            loosePairs.filter { (a, b) ->
                !conflicts(a, b) && loosePairs.none { (c, d) -> (c < a && d > b) || (c > a && d < b) }
            }.forEach { ordered += it }
            ordered.sortBy { it.first }
        }

        fun allowedOtherRange(tIdx: Int): IntRange {
            val lo = ordered.lastOrNull { it.first < tIdx }?.second?.plus(1) ?: 0
            val hi = ordered.firstOrNull { it.first > tIdx }?.second?.minus(1) ?: otherRows.lastIndex
            return lo..hi
        }

        // Pass 2.5: automatic local micro-offset fine-tuning bounded by confirmed anchors.
        if (autoRefine && ordered.size >= 2 && targetRows.isNotEmpty() && otherRows.isNotEmpty()) {
            fun localShiftFor(tIdx: Int): Long {
                val prev = ordered.lastOrNull { it.first < tIdx }
                val next = ordered.firstOrNull { it.first > tIdx }
                return when {
                    prev != null && next != null -> {
                        val prevDrift = otherRows[prev.second].start - targetRows[prev.first].start
                        val nextDrift = otherRows[next.second].start - targetRows[next.first].start
                        val span = (targetRows[next.first].start - targetRows[prev.first].start).coerceAtLeast(1L)
                        val frac = ((targetRows[tIdx].start - targetRows[prev.first].start).toDouble() / span.toDouble()).coerceIn(0.0, 1.0)
                        prevDrift + ((nextDrift - prevDrift) * frac).toLong()
                    }
                    prev != null -> otherRows[prev.second].start - targetRows[prev.first].start
                    next != null -> otherRows[next.second].start - targetRows[next.first].start
                    else -> shiftMs
                }
            }

            for (passIteration in 0 until 2) {
                var progressed = false
                // 2.5a: anchor-interpolated exact core/loose matches within ±3.5s of local drift
                val usedT = ordered.mapTo(mutableSetOf()) { it.first }
                for (tIdx in targetRows.indices) {
                    if (tIdx in usedT) continue
                    val tc = targetRows[tIdx].core
                    val tl = targetRows[tIdx].loose
                    if (tc.isBlank() && tl.isBlank()) continue
                    val range = allowedOtherRange(tIdx)
                    if (range.isEmpty()) continue
                    val localShift = localShiftFor(tIdx)
                    val matchingO = range.filter { oIdx ->
                        !conflicts(tIdx, oIdx) &&
                            ((tc.isNotBlank() && tc == otherRows[oIdx].core) || (tl.isNotBlank() && tl == otherRows[oIdx].loose)) &&
                            kotlin.math.abs((otherRows[oIdx].start - localShift) - targetRows[tIdx].start) <= 3_500L
                    }
                    if (matchingO.isEmpty()) continue
                    val prevT = ordered.lastOrNull { it.first < tIdx }?.first ?: -1
                    val nextT = ordered.firstOrNull { it.first > tIdx }?.first ?: targetRows.size
                    val matchingTargetsInGap = ((prevT + 1) until nextT).filter { candT ->
                        candT !in usedT &&
                            ((tc.isNotBlank() && tc == targetRows[candT].core) || (tl.isNotBlank() && tl == targetRows[candT].loose))
                    }
                    val pickedO = when {
                        matchingO.size == 1 && matchingTargetsInGap.size == 1 -> matchingO.single()
                        matchingO.size == matchingTargetsInGap.size -> {
                            val ordIdx = matchingTargetsInGap.indexOf(tIdx)
                            matchingO.getOrNull(ordIdx)
                        }
                        else -> null
                    }
                    if (pickedO != null && !conflicts(tIdx, pickedO)) {
                        ordered += (tIdx to pickedO)
                        ordered.sortBy { it.first }
                        usedT += tIdx
                        progressed = true
                    }
                }

                // 2.5b: high-confidence fuzzy match inside monotonic gap within ±2.5s of local drift
                for (tIdx in targetRows.indices) {
                    if (ordered.any { it.first == tIdx }) continue
                    val tKey = targetRows[tIdx].core
                    if (tKey.length < 2) continue
                    val range = allowedOtherRange(tIdx)
                    if (range.isEmpty()) continue
                    val localShift = localShiftFor(tIdx)
                    var bestO = -1
                    var bestScore = -1.0
                    var secondScore = -1.0
                    for (oIdx in range) {
                        if (conflicts(tIdx, oIdx)) continue
                        val oKey = otherRows[oIdx].core
                        if (oKey.length < 2) continue
                        val delta = kotlin.math.abs((otherRows[oIdx].start - localShift) - targetRows[tIdx].start)
                        if (delta > 2_500L) continue
                        val sim = maxOf(bigramSimilarity(tKey, oKey), charDiceSimilarity(tKey, oKey))
                        if (isMergedAdjacentPair(tIdx, oIdx, sim)) continue
                        val lenRatio = minOf(tKey.length, oKey.length).toDouble() / maxOf(tKey.length, oKey.length).toDouble()
                        val contains = minOf(tKey.length, oKey.length) >= 4 && lenRatio >= 0.72 && (tKey in oKey || oKey in tKey)
                        if (sim < 0.62 && !contains) continue
                        val score = (if (contains) maxOf(sim, 0.78) else sim) * 100.0 - (delta / 150.0)
                        if (score > bestScore) {
                            secondScore = bestScore
                            bestScore = score
                            bestO = oIdx
                        } else if (score > secondScore) {
                            secondScore = score
                        }
                    }
                    if (bestO >= 0 && (secondScore < 0.0 || bestScore - secondScore >= 6.0)) {
                        ordered += (tIdx to bestO)
                        ordered.sortBy { it.first }
                        progressed = true
                    }
                }

                // 2.5c: exact 1-to-1 small gap (1..3 lines) with matching script & tight local time
                val anchors = ordered.toList()
                for (i in 0 until anchors.lastIndex) {
                    val left = anchors[i]
                    val right = anchors[i + 1]
                    val tGap = right.first - left.first - 1
                    val oGap = right.second - left.second - 1
                    if (tGap in 1..3 && tGap == oGap) {
                        val canBridge = (1..tGap).all { step ->
                            val ti = left.first + step
                            val oi = left.second + step
                            val tc = targetRows[ti].core
                            val oc = otherRows[oi].core
                            val localShift = localShiftFor(ti)
                            tc.isNotBlank() && oc.isNotBlank() &&
                                compatibleScript(tc, oc) &&
                                !isMergedAdjacentPair(ti, oi, maxOf(bigramSimilarity(tc, oc), charDiceSimilarity(tc, oc))) &&
                                minOf(tc.length, oc.length) * 3 >= maxOf(tc.length, oc.length) &&
                                kotlin.math.abs((otherRows[oi].start - localShift) - targetRows[ti].start) <= 2_000L &&
                                !conflicts(ti, oi)
                        }
                        if (canBridge) {
                            for (step in 1..tGap) {
                                ordered += ((left.first + step) to (left.second + step))
                            }
                            ordered.sortBy { it.first }
                            progressed = true
                        }
                    }
                }
                if (!progressed) break
            }
        }

        if (forceAlign && targetRows.isNotEmpty() && otherRows.isNotEmpty()) {
            val targetLoose = targetRows.map { it.core }
            val otherLoose = otherRows.map { it.core }

            // Subpass 3a: fuzzy text match within ±4s around shiftMs
            for (tIdx in targetRows.indices) {
                if (ordered.any { it.first == tIdx }) continue
                val tKey = targetLoose[tIdx]
                if (tKey.isBlank()) continue
                val range = allowedOtherRange(tIdx)
                if (range.isEmpty()) continue
                var bestO = -1
                var bestScore = -1.0
                for (oIdx in range) {
                    val delta = kotlin.math.abs((otherRows[oIdx].start - shiftMs) - targetRows[tIdx].start)
                    if (delta > 4_000L) continue
                    val oKey = otherLoose[oIdx]
                    if (oKey.isBlank()) continue
                    val sim = bigramSimilarity(tKey, oKey)
                    val mergeCheckSim = maxOf(sim, charDiceSimilarity(tKey, oKey))
                    if (isMergedAdjacentPair(tIdx, oIdx, mergeCheckSim)) continue
                    val contains = minOf(tKey.length, oKey.length) >= 4 && (tKey in oKey || oKey in tKey)
                    if (sim < 0.50 && !contains) continue
                    val score = (if (contains) maxOf(sim, 0.72) else sim) * 100.0 - (delta / 200.0)
                    if (score > bestScore && !conflicts(tIdx, oIdx)) {
                        bestScore = score
                        bestO = oIdx
                    }
                }
                if (bestO >= 0) {
                    ordered += (tIdx to bestO)
                    ordered.sortBy { it.first }
                }
            }

            // Subpass 3b: nearest monotonic neighbor within ±6s around shiftMs
            for (tIdx in targetRows.indices) {
                if (ordered.any { it.first == tIdx }) continue
                if (targetLoose[tIdx].isBlank()) continue
                val range = allowedOtherRange(tIdx)
                if (range.isEmpty()) continue
                val bestO = range.filter { !conflicts(tIdx, it) }
                    .minByOrNull { kotlin.math.abs((otherRows[it].start - shiftMs) - targetRows[tIdx].start) }
                    ?.takeIf { kotlin.math.abs((otherRows[it].start - shiftMs) - targetRows[tIdx].start) <= 6_000L }
                if (bestO != null) {
                    ordered += (tIdx to bestO)
                    ordered.sortBy { it.first }
                }
            }

            // Subpass 3c: proportional 1-to-1 line alignment when timestamps differ vastly but line counts agree
            if (ordered.size < targetRows.size / 3 &&
                kotlin.math.abs(targetRows.size - otherRows.size) <= maxOf(2, targetRows.size / 5)
            ) {
                for (tIdx in targetRows.indices) {
                    if (ordered.any { it.first == tIdx } || targetLoose[tIdx].isBlank()) continue
                    val range = allowedOtherRange(tIdx)
                    if (range.isEmpty()) continue
                    val proportional = ((tIdx.toLong() * otherRows.size) / targetRows.size).toInt().coerceIn(range.first, range.last)
                    val pick = range.filter { !conflicts(tIdx, it) }
                        .minByOrNull { kotlin.math.abs(it - proportional) }
                    if (pick != null) {
                        ordered += (tIdx to pick)
                        ordered.sortBy { it.first }
                    }
                }
            }
        }

        return ordered
    }

    private fun computeMatches(
        targetRows: List<Row>,
        otherRows: List<Row>,
        shiftMs: Long,
        allowLoose: Boolean,
        autoRefine: Boolean,
        forceAlign: Boolean,
    ): Map<Int, String> = computeIndexMatches(
        targetRows = targetRows,
        otherRows = otherRows,
        shiftMs = shiftMs,
        allowLoose = allowLoose,
        autoRefine = autoRefine,
        forceAlign = forceAlign,
    ).associate { (index, other) -> index to otherRows[other].key }

    fun enrichFromTtmlSource(
        primary: String,
        sourceTtml: String,
        includeTranslation: Boolean = true,
        includePronunciation: Boolean = true,
        overwriteTranslation: Boolean = false,
        overwritePronunciation: Boolean = false,
        replaceTranslationIndices: Set<Int> = emptySet(),
        replacePronunciationIndices: Set<Int> = emptySet(),
        manualOffsetMs: Long = 0L,
        forceAlign: Boolean = false,
    ): String {
        val normalizedSource = TtmlSubtitleTrack.cleanRedundantPronunciation(
            TtmlAuxiliaryOrigins.normalizeForAuxiliaryPipeline(sourceTtml),
        )
        val targetRows = rows(primary)
        val otherRows = rows(normalizedSource)
        if (targetRows.isEmpty() || otherRows.isEmpty()) return primary
        val otherTrans = if (includeTranslation) TtmlSubtitleTrack.subtitleValues(normalizedSource, pronunciation = false) else emptyMap()
        val otherPron = if (includePronunciation) TtmlSubtitleTrack.subtitleValues(normalizedSource, pronunciation = true) else emptyMap()
        if (otherTrans.isEmpty() && otherPron.isEmpty()) return primary
        val effectiveShiftMs: Long = if (manualOffsetMs != 0L) {
            manualOffsetMs
        } else {
            val zeroMatches = computeIndexMatches(targetRows, otherRows, shiftMs = 0L, allowLoose = true, autoRefine = true, forceAlign = false)
            val estimated = estimateGlobalOffsetMs(targetRows, otherRows)
            if (estimated != null && kotlin.math.abs(estimated.first) in 200L..15_000L) {
                val shiftedCount = computeIndexMatches(
                    targetRows,
                    otherRows,
                    shiftMs = estimated.first,
                    allowLoose = true,
                    autoRefine = true,
                    forceAlign = false,
                ).size
                if (shiftedCount > zeroMatches.size && shiftedCount >= 3) estimated.first else 0L
            } else 0L
        }
        val matched = computeIndexMatches(
            targetRows = targetRows,
            otherRows = otherRows,
            shiftMs = effectiveShiftMs,
            allowLoose = true,
            autoRefine = true,
            forceAlign = forceAlign,
        )
        var result = if (includeTranslation && otherTrans.isNotEmpty()) {
            TtmlSubtitleTrack.attach(
                primary,
                matched.mapNotNull { (tIdx, oIdx) ->
                    otherTrans[otherRows[oIdx].index]?.let { targetRows[tIdx].index to it }
                }.toMap(),
                overwrite = overwriteTranslation,
                replaceIndices = replaceTranslationIndices,
            ) ?: primary
        } else primary
        if (includePronunciation && otherPron.isNotEmpty()) {
            result = TtmlSubtitleTrack.attachPronunciation(
                result,
                matched.mapNotNull { (tIdx, oIdx) ->
                    otherPron[otherRows[oIdx].index]?.let { targetRows[tIdx].index to it }
                }.toMap(),
                overwrite = overwritePronunciation,
                replaceIndices = replacePronunciationIndices,
            ) ?: result
        }
        return result
    }

    fun analyzeAlignment(
        primary: String,
        source: DirectLyricsRepository.Result,
        manualOffsetMs: Long = 0L,
        forceAlign: Boolean = false,
    ): AlignmentAnalysis {
        val targetRows = rows(primary)
        val supplement = DesktopLyricsTtmlConverter.convert(source) ?: return AlignmentAnalysis(
            totalPrimaryLines = targetRows.size,
            directMatched = 0,
            autoShiftMs = 0L,
            shiftedMatched = 0,
            forceMatched = 0,
            translationLinesAvailable = 0,
            pronunciationLinesAvailable = 0,
            medianDeltaMs = null,
        )
        val otherRows = rows(supplement)
        val transAvail = track(supplement, "translation").values.count { it.isNotBlank() }
        val pronAvail = track(supplement, "transliteration").values.count { it.isNotBlank() }
        val directMatched = computeMatches(targetRows, otherRows, shiftMs = 0L, allowLoose = true, autoRefine = true, forceAlign = false).size
        val estimated = estimateGlobalOffsetMs(targetRows, otherRows)
        val autoShiftMs = estimated?.first ?: 0L
        val activeShift = if (manualOffsetMs != 0L) manualOffsetMs else autoShiftMs
        val shiftedMatched = if (activeShift != 0L) {
            computeMatches(targetRows, otherRows, shiftMs = activeShift, allowLoose = true, autoRefine = true, forceAlign = false).size
        } else directMatched
        val forceMatched = computeMatches(targetRows, otherRows, shiftMs = activeShift, allowLoose = true, autoRefine = true, forceAlign = true).size
        return AlignmentAnalysis(
            totalPrimaryLines = targetRows.size,
            directMatched = directMatched,
            autoShiftMs = autoShiftMs,
            shiftedMatched = shiftedMatched,
            forceMatched = forceMatched,
            translationLinesAvailable = transAvail,
            pronunciationLinesAvailable = pronAvail,
            medianDeltaMs = estimated?.first,
        )
    }

    fun enrich(
        primary: String,
        source: DirectLyricsRepository.Result,
        includeTranslation: Boolean = true,
        includePronunciation: Boolean = true,
        overwriteTranslation: Boolean = false,
        overwritePronunciation: Boolean = false,
        manualOffsetMs: Long = 0L,
        forceAlign: Boolean = false,
        replaceTranslationIndices: Set<Int> = emptySet(),
        replacePronunciationIndices: Set<Int> = emptySet(),
    ): String {
        val supplement = DesktopLyricsTtmlConverter.convert(source) ?: return primary
        val targetRows = rows(primary); val otherRows = rows(supplement)
        val translations = if (includeTranslation) track(supplement, "translation") else emptyMap()
        val pronunciation = if (includePronunciation) track(supplement, "transliteration") else emptyMap()
        val effectiveShiftMs: Long = if (manualOffsetMs != 0L) {
            manualOffsetMs
        } else {
            val zeroMatches = computeMatches(targetRows, otherRows, shiftMs = 0L, allowLoose = true, autoRefine = true, forceAlign = false)
            val estimated = estimateGlobalOffsetMs(targetRows, otherRows)
            if (estimated != null && kotlin.math.abs(estimated.first) in 200L..15_000L) {
                val shiftedCount = computeMatches(
                    targetRows,
                    otherRows,
                    shiftMs = estimated.first,
                    allowLoose = true,
                    autoRefine = true,
                    forceAlign = false,
                ).size
                if (shiftedCount > zeroMatches.size && shiftedCount >= 3) estimated.first else 0L
            } else 0L
        }
        val matched = computeMatches(
            targetRows,
            otherRows,
            shiftMs = effectiveShiftMs,
            allowLoose = true,
            autoRefine = true,
            forceAlign = forceAlign,
        )
        // A Chinese platform pronunciation track already identifies one syllable per Han glyph.
        // Do not require enabling the offline dictionary to annotate that existing provider track.
        val japaneseRoot=TtmlOriginalLanguage.read(primary)?.startsWith("ja",true)==true
        if(includePronunciation && !japaneseRoot && source.source in AuxiliarySourcePreference.PLATFORM_SOURCES &&
            otherRows.any { Regex("[\\p{IsHan}]").containsMatchIn(it.raw) } &&
            otherRows.none { Regex("[ぁ-ゖァ-ヺ가-힣]").containsMatchIn(it.raw) }) {
            com.tcrrry.lyrics.engine.lyrics.LanguagePronunciationSupplement.rememberChineseProviderRows(
                targetRows.map { it.start to it.raw },
                matched.mapNotNull { (index,key) -> pronunciation[key]?.takeIf(String::isNotBlank)?.let {
                    targetRows[index].start to LyricsAuxiliaryText.plain(it)
                } })
        }
        var result = if (includeTranslation) {
            TtmlSubtitleTrack.attach(
                primary,
                matched.mapNotNull { (index, key) -> translations[key]?.let { targetRows[index].index to it } }.toMap(),
                overwrite = overwriteTranslation,
                replaceIndices = replaceTranslationIndices,
            ) ?: primary
        } else primary
        if (includePronunciation) {
            val allOtherPron = otherRows.map { pronunciation[it.key]?.let(LyricsAuxiliaryText::plain).orEmpty() }
            val otherRowIdxByKey = otherRows.mapIndexed { idx, row -> row.key to idx }.toMap()
            val matchedPronMap = matched.mapNotNull { (index, key) ->
                val rawReading = pronunciation[key] ?: return@mapNotNull null
                val plainReading = LyricsAuxiliaryText.plain(rawReading)
                val matchedNeighborReadings = listOfNotNull(
                    matched[index - 1]?.let { pronunciation[it]?.let(LyricsAuxiliaryText::plain) },
                    matched[index + 1]?.let { pronunciation[it]?.let(LyricsAuxiliaryText::plain) },
                )
                val otherNeighborReadings = otherRowIdxByKey[key]?.let { oIdx ->
                    listOfNotNull(
                        allOtherPron.getOrNull(oIdx - 1),
                        allOtherPron.getOrNull(oIdx + 1),
                    )
                }.orEmpty()
                val adjReadings = (matchedNeighborReadings + otherNeighborReadings).filter {
                    it.isNotBlank() && it != plainReading
                }
                if (com.tcrrry.lyrics.engine.lyrics.JapanesePronunciationSupplement.isMergedOrBrokenReading(
                        targetRows[index].raw,
                        plainReading,
                        adjReadings,
                    )
                ) {
                    return@mapNotNull null
                }
                targetRows[index].index to rawReading
            }.toMap()
            result = TtmlSubtitleTrack.attachPronunciation(
                result,
                matchedPronMap,
                overwrite = overwritePronunciation,
                replaceIndices = replacePronunciationIndices,
            ) ?: result
        }
        return result
    }
}
