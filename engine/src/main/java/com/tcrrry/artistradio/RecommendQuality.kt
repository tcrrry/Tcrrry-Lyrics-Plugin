package com.tcrrry.artistradio

import kotlin.math.ln

private val extraVersionSuffix = Regex(
    """(?i)\s*(?:[-–—]\s*|[\[(（])(?:live\b|remix\b|instrumental\b|acoustic\b|off vocal|karaoke|tv\s*size|short\s*ver\.?|anime\s*ver\.?|radio\s*edit|extended\s*mix|club\s*mix|现场版|現場版|演唱会版|伴奏|纯音乐|純音樂|混音版|重混版|不插电|ライブ版|カラオケ|[^\])）]*(?:\bremix\b|\blive\b|\bver\.?\b|\bversion\b))[\])）]?.*$""",
)

/**
 * Computes a conservative work-family dedup key `(mainArtist|baseTitle)` so different releases
 * or version variants of the SAME artist's song (e.g. Original vs Live vs Acoustic vs Remastered)
 * are deduplicated without conflating different artists' covers or unrelated tracks.
 */
internal fun workFamilyKey(t: Track): String {
    val baseTitle = cleanTrackTitle(t.title).replace(extraVersionSuffix, "").trim()
    val mainArtist = mainNames(t.name).firstOrNull() ?: norm(t.name)
    if (baseTitle.isEmpty()) return t.canonicalKey.ifEmpty { t.key }
    return if (mainArtist.isEmpty()) baseTitle else "$mainArtist|$baseTitle"
}

/**
 * Three-layer track deduplication index:
 * 1. Exact catalog ID (`track.id`)
 * 2. Canonical recording key (`heardTrackKey`: single vs album vs deluxe vs remaster)
 * 3. Work-family key (`workFamilyKey`: same main artist + same base title across Live/Acoustic/Remix/Instrumental)
 */
internal class SimilarDedupIndex {
    private val ids = HashSet<String>()
    private val canonicalKeys = HashSet<String>()
    private val workFamilies = HashSet<String>()

    fun contains(t: Track, deduplicateWorkFamily: Boolean = true): Boolean {
        if (t.id.isNotEmpty() && t.id in ids) return true
        val ck = t.canonicalKey
        if (ck.isNotEmpty() && ck in canonicalKeys) return true
        if (deduplicateWorkFamily) {
            val wf = workFamilyKey(t)
            if (wf.isNotEmpty() && wf in workFamilies) return true
        }
        return false
    }

    fun add(t: Track) {
        if (t.id.isNotEmpty()) ids += t.id
        val ck = t.canonicalKey
        if (ck.isNotEmpty()) canonicalKeys += ck
        val wf = workFamilyKey(t)
        if (wf.isNotEmpty()) workFamilies += wf
    }

    fun addRawId(id: String) {
        if (id.isNotEmpty()) ids += id
    }

    fun addRawKey(key: String) {
        if (key.isNotEmpty()) canonicalKeys += key
    }
}

/**
 * Filters out Live / Remix / Instrumental variants during Similar Song / Similar Artist extension
 * when `cleanVersions` is enabled, while respecting the user's explicit seed choice
 * (e.g., starting similar extension from a Live track still permits Live candidates).
 */
internal fun acceptSimilarVersion(candidate: Track, seed: Track, cleanVersions: Boolean): Boolean {
    if (!cleanVersions) return true
    val candLabel = candidate.title + " " + candidate.album
    val seedLabel = seed.title + " " + seed.album
    val candLive = liveRegex.containsMatchIn(candidate.title) || liveRegex.containsMatchIn(candidate.album)
    val seedLive = liveRegex.containsMatchIn(seed.title) || liveRegex.containsMatchIn(seed.album)
    if (candLive && !seedLive) return false

    val candRemix = remixRegex.containsMatchIn(candLabel)
    val seedRemix = remixRegex.containsMatchIn(seedLabel)
    if (candRemix && !seedRemix) return false

    val candInst = instRegex.containsMatchIn(candLabel)
    val seedInst = instRegex.containsMatchIn(seedLabel)
    if (candInst && !seedInst) return false

    return true
}

/**
 * Immutable local feedback snapshot combining Apple Music Library ratings (`likeState`),
 * library play counts/timestamps, and local `HeardStore` effective-listening records.
 * Fixes the gap where raw AM `/getTracks` and iTunes Lookup tracks arrive with `likeState == 0`.
 */
internal data class LocalFeedbackSnapshot(
    val dislikedIds: Set<String> = emptySet(),
    val dislikedKeys: Set<String> = emptySet(),
    val dislikedFamilies: Set<String> = emptySet(),
    val lovedIds: Set<String> = emptySet(),
    val lovedKeys: Set<String> = emptySet(),
    val lastPlayedMsById: Map<String, Long> = emptyMap(),
    val lastPlayedMsByKey: Map<String, Long> = emptyMap(),
    val playCountById: Map<String, Long> = emptyMap(),
    val playCountByKey: Map<String, Long> = emptyMap(),
) {
    fun isDisliked(t: Track): Boolean {
        if (t.likeState < 0) return true
        if (t.id.isNotEmpty() && t.id in dislikedIds) return true
        val ck = t.canonicalKey
        if (ck.isNotEmpty() && ck in dislikedKeys) return true
        val wf = workFamilyKey(t)
        return wf.isNotEmpty() && wf in dislikedFamilies
    }

    fun isLoved(t: Track): Boolean {
        if (t.likeState > 0) return true
        if (t.id.isNotEmpty() && t.id in lovedIds) return true
        val ck = t.canonicalKey
        return ck.isNotEmpty() && ck in lovedKeys
    }

    fun lastPlayedMs(t: Track): Long {
        val byId = if (t.id.isNotEmpty()) lastPlayedMsById[t.id] ?: 0L else 0L
        val byKey = t.canonicalKey.takeIf { it.isNotEmpty() }?.let { lastPlayedMsByKey[it] } ?: 0L
        return maxOf(t.lastPlayed, byId, byKey)
    }

    fun playCount(t: Track): Long {
        val byId = if (t.id.isNotEmpty()) playCountById[t.id] ?: 0L else 0L
        val byKey = t.canonicalKey.takeIf { it.isNotEmpty() }?.let { playCountByKey[it] } ?: 0L
        return maxOf(t.plays, byId, byKey)
    }

    fun lastPlayedDaysAgo(t: Track, nowMs: Long): Int? {
        val ts = lastPlayedMs(t)
        if (ts <= 0L || ts > nowMs + 60_000L) return null
        return ((nowMs - ts).coerceAtLeast(0L) / 86_400_000L).toInt()
    }

    /**
     * Soft recency cooldown (never permanently excludes tracks just for being heard before):
     * - < 6h: heavy cooldown (-3.5)
     * - 6h..48h: medium cooldown (-2.0)
     * - 48h..7d: mild cooldown (-1.0)
     * - 7d..30d: light cooldown (-0.3)
     * - > 90d with >=3 plays or loved: gentle rediscovery lift (+0.35)
     */
    fun cooldownAdjustment(t: Track, nowMs: Long): Double {
        val ts = lastPlayedMs(t)
        if (ts <= 0L) return if (isLoved(t)) 0.2 else 0.0
        val ageMs = (nowMs - ts).coerceAtLeast(0L)
        return when {
            ageMs < 6L * 3_600_000L -> -3.5
            ageMs < 48L * 3_600_000L -> -2.0
            ageMs < 7L * 86_400_000L -> -1.0
            ageMs < 30L * 86_400_000L -> -0.3
            ageMs > 90L * 86_400_000L && (playCount(t) >= 3L || isLoved(t)) -> 0.35
            else -> if (isLoved(t)) 0.15 else 0.0
        }
    }

    companion object {
        fun build(
            library: List<Track>,
            heardLastTimes: Map<String, Long>,
            heardCountsById: Map<String, Long>,
            heardCountsByKey: Map<String, Long>,
            legacyPlayed: Map<String, Long> = emptyMap(),
        ): LocalFeedbackSnapshot {
            val dislikedIds = HashSet<String>()
            val dislikedKeys = HashSet<String>()
            val dislikedFamilies = HashSet<String>()
            val lovedIds = HashSet<String>()
            val lovedKeys = HashSet<String>()
            val lastById = HashMap<String, Long>(legacyPlayed.size + library.size)
            val lastByKey = HashMap<String, Long>()
            val countById = HashMap<String, Long>(heardCountsById)
            val countByKey = HashMap<String, Long>(heardCountsByKey)

            for ((id, ts) in legacyPlayed) {
                if (id.isNotEmpty() && ts > 0L) {
                    lastById[id] = maxOf(lastById[id] ?: 0L, ts)
                }
            }
            for ((k, ts) in heardLastTimes) {
                if (k.isEmpty() || ts <= 0L) continue
                if ('|' in k) {
                    lastByKey[k] = maxOf(lastByKey[k] ?: 0L, ts)
                } else {
                    lastById[k] = maxOf(lastById[k] ?: 0L, ts)
                }
            }
            for (t in library) {
                val ck = t.canonicalKey
                if (t.likeState < 0) {
                    if (t.id.isNotEmpty()) dislikedIds += t.id
                    if (ck.isNotEmpty()) dislikedKeys += ck
                    val wf = workFamilyKey(t)
                    if (wf.isNotEmpty()) dislikedFamilies += wf
                } else if (t.likeState > 0) {
                    if (t.id.isNotEmpty()) lovedIds += t.id
                    if (ck.isNotEmpty()) lovedKeys += ck
                }
                if (t.lastPlayed > 0L) {
                    if (t.id.isNotEmpty()) lastById[t.id] = maxOf(lastById[t.id] ?: 0L, t.lastPlayed)
                    if (ck.isNotEmpty()) lastByKey[ck] = maxOf(lastByKey[ck] ?: 0L, t.lastPlayed)
                }
                if (t.plays > 0L) {
                    if (t.id.isNotEmpty()) countById[t.id] = maxOf(countById[t.id] ?: 0L, t.plays)
                    if (ck.isNotEmpty()) countByKey[ck] = maxOf(countByKey[ck] ?: 0L, t.plays)
                }
            }
            return LocalFeedbackSnapshot(
                dislikedIds = dislikedIds,
                dislikedKeys = dislikedKeys,
                dislikedFamilies = dislikedFamilies,
                lovedIds = lovedIds,
                lovedKeys = lovedKeys,
                lastPlayedMsById = lastById,
                lastPlayedMsByKey = lastByKey,
                playCountById = countById,
                playCountByKey = countByKey,
            )
        }
    }
}

internal data class ConservativeMatchResult(
    val allowed: Boolean,
    val uncertainArtistId: Boolean = false,
)

private fun guestArtistNames(t: Track): List<String> {
    val guestRaw = (t.name + " " + t.title).split(featRegex, limit = 2).getOrNull(1)
        ?.trimEnd(')', ']', '）')?.trim().orEmpty()
    return if (guestRaw.isEmpty()) emptyList() else mainNames(guestRaw)
}

/**
 * Conservative artist-exclusion and blacklist check following a strict 5-step order:
 * 1. Exact Apple catalog artist ID match
 * 2. Confirmed alias IDs & alias names
 * 3. Normalized full artist credit
 * 4. Co-credit (`mainNames`) & `feat.` guest credits
 * 5. Missing artist ID (`!valid(t.aid)`): never pass blank names; demote uncertain candidates rather
 *    than letting unverified IDs outrank confirmed other-artist matches.
 */
internal fun checkConservativeArtistExclusion(
    candidate: Track,
    seed: Track,
    seedArtistIds: Set<String>,
    seedArtistNames: Set<String>,
    excludeSeedArtist: Boolean,
    bannedIds: Set<String>,
    bannedNames: Set<String>,
): ConservativeMatchResult {
    if (!valid(candidate.id) || candidate.id == seed.id || candidate.key == seed.key) {
        return ConservativeMatchResult(false)
    }
    val candFull = norm(candidate.name)
    val candCredits = (mainNames(candidate.name) + guestArtistNames(candidate)).toSet()

    // Hard global/station blacklist check first (always enforced regardless of excludeSeedArtist)
    if (candidate.aid.isNotEmpty() && candidate.aid in bannedIds) return ConservativeMatchResult(false)
    if (candFull.isNotEmpty() && candFull in bannedNames) return ConservativeMatchResult(false)
    if (candCredits.any { it in bannedNames }) return ConservativeMatchResult(false)

    if (!excludeSeedArtist) {
        return ConservativeMatchResult(true, uncertainArtistId = !valid(candidate.aid))
    }

    // Strict seed-artist exclusion
    if (candFull.isEmpty()) return ConservativeMatchResult(false)
    if (candidate.aid.isNotEmpty() && candidate.aid in seedArtistIds) return ConservativeMatchResult(false)
    if (candFull in seedArtistNames) return ConservativeMatchResult(false)
    if (candCredits.any { it in seedArtistNames }) return ConservativeMatchResult(false)

    return if (valid(candidate.aid)) {
        ConservativeMatchResult(true, uncertainArtistId = false)
    } else {
        // Missing catalog artist ID after lookup: conservatively flag as uncertain so confirmed-ID
        // tracks always rank ahead of it.
        ConservativeMatchResult(true, uncertainArtistId = true)
    }
}

internal data class ScoredSimilarCandidate(
    val track: Track,
    val sourceKind: String,
    val sourceLabel: String,
    val originalSeed: String,
    val generation: Int,
    val originalRank: Int,
    val independentSeeds: Set<String> = emptySet(),
    val uncertainArtistId: Boolean = false,
    val recycled: Boolean = false,
)

/**
 * Selects the next pivot seed for Similar Song continuation while strictly capping drift:
 * ONLY Gen-1 tracks (direct recommendations from the original song) may act as pivots,
 * so recommendations never recursively drift beyond Gen 2.
 */
internal fun selectGen1Pivot(
    pool: List<ScoredSimilarCandidate>,
    seed: Track,
    usedPivotIds: Set<String>,
    usedPivotArtists: Set<String>,
): ScoredSimilarCandidate? {
    val eligible = pool.filter { c ->
        c.generation == 1 &&
            songSeed(c.track.id) &&
            c.track.id != seed.id &&
            c.track.id !in usedPivotIds
    }
    if (eligible.isEmpty()) return null
    return eligible.firstOrNull { norm(it.track.name) !in usedPivotArtists } ?: eligible.first()
}

private fun artistIdentityKey(t: Track): String =
    t.aid.takeIf(::valid) ?: mainNames(t.name).firstOrNull() ?: norm(t.name)

/**
 * Bounded bidirectional preference adjustment for Similar Song / Similar Artist ranking:
 * - Hard blocks (`0%` artist, song, album, or work-family) return `-Infinity` and are strictly excluded.
 * - Reductions (`< 100%`) apply a bounded negative log penalty (`[-1.20, 0.0)`), monotonic for `0.1× < 0.25× < 0.5× < 0.75× < 1×`.
 * - Boosts (`> 100%`) apply a bounded positive log lift (`(0.0, +0.70]`), monotonic for `1× < 1.5× < 3× < 5×`.
 * - Combines artist and song/album multipliers multiplicatively without touching Artist Radio's `Scheduler`
 *   or user-ordered album / Top Songs lists.
 */
internal fun similarPreferenceAdjustment(t: Track, rules: Map<String, Int>): Double {
    if (!rules.permits(t)) return Double.NEGATIVE_INFINITY
    val artistFactor = ((rules["a:" + t.aid] ?: 100) / 100.0).coerceAtLeast(0.05)
    val songFactor = rules.songFactor(t).coerceAtLeast(0.05)
    val combined = (artistFactor * songFactor).coerceIn(0.05, 10.0)
    if (combined == 1.0) return 0.0
    return if (combined > 1.0) {
        (ln(combined) * 0.40).coerceIn(0.0, 0.70)
    } else {
        (ln(combined) * 0.45).coerceIn(-1.20, 0.0)
    }
}

private fun softArtistSpacingPenalty(artistKey: String, recentArtistKeys: List<String>): Double {
    if (artistKey.isEmpty() || recentArtistKeys.isEmpty()) return 0.0
    for (offset in 0 until minOf(5, recentArtistKeys.size)) {
        if (recentArtistKeys[recentArtistKeys.size - 1 - offset] == artistKey) {
            return when (offset) {
                0 -> -3.0 // immediately previous track
                1, 2 -> -1.5 // 1..2 tracks ago
                else -> -0.6 // 3..4 tracks ago
            }
        }
    }
    return 0.0
}

/**
 * Ranks and spaces a batch of AM upstream recommendations while preserving Apple's core relevance
 * order as the baseline:
 * - Baseline: smooth rank decay from AM original order
 * - Generation anchor: Gen 1 preferred over Gen 2
 * - Multi-seed diminishing bonus (capped)
 * - Gentle positive quick-preference lift (`rules` > 100%)
 * - Soft recency cooldown (`LocalFeedbackSnapshot`)
 * - Conservative demotion for uncertain missing artist IDs
 * - Soft artist spacing (never hard-drops candidates when few artists exist)
 */
internal fun rankAndSpaceSimilarBatch(
    candidates: List<ScoredSimilarCandidate>,
    rules: Map<String, Int>,
    feedback: LocalFeedbackSnapshot,
    recentArtistKeys: List<String>,
    count: Int,
    nowMs: Long = System.currentTimeMillis(),
): List<ScoredSimilarCandidate> {
    if (candidates.isEmpty() || count <= 0) return emptyList()
    // Hard-block exclusion always runs BEFORE scoring (covers first batch, refills, cached, and recycled candidates).
    val pool = candidates.filter { rules.permits(it.track) }.toMutableList()
    if (pool.isEmpty()) return emptyList()
    val baseScores = HashMap<String, Double>(pool.size)
    for (c in pool) {
        val rankBase = 1.0 / (1.0 + 0.12 * (c.originalRank - 1).coerceAtLeast(0))
        val genBonus = if (c.generation <= 1) 0.35 else 0.0
        val seedCount = c.independentSeeds.size.coerceAtLeast(1)
        val crossBonus = when {
            seedCount >= 4 -> 0.50
            seedCount == 3 -> 0.40
            seedCount == 2 -> 0.25
            else -> 0.0
        }
        val prefAdj = similarPreferenceAdjustment(c.track, rules)
        val cooldown = feedback.cooldownAdjustment(c.track, nowMs)
        val uncertainPenalty = if (c.uncertainArtistId) -1.4 else 0.0
        val recyclePenalty = if (c.recycled) -0.8 else 0.0
        baseScores[c.track.id] = rankBase + genBonus + crossBonus + prefAdj + cooldown + uncertainPenalty + recyclePenalty
    }

    val history = recentArtistKeys.toMutableList()
    val out = ArrayList<ScoredSimilarCandidate>(minOf(count, pool.size))
    while (out.size < count && pool.isNotEmpty()) {
        var bestIdx = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in pool.indices) {
            val c = pool[i]
            val score = (baseScores[c.track.id] ?: 0.0) + softArtistSpacingPenalty(artistIdentityKey(c.track), history)
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        val picked = pool.removeAt(bestIdx)
        out += picked
        val ak = artistIdentityKey(picked.track)
        if (ak.isNotEmpty()) {
            history += ak
            if (history.size > 12) history.removeAt(0)
        }
    }
    return out
}

/**
 * Internal provenance record explaining why a track was queued, enabling transparent
 * "为什么推荐" inspection and outcome tracking (queued -> started -> effective_listen / quick_skip).
 */
internal data class TrackProvenance(
    val trackId: String,
    val canonicalKey: String,
    val sourceKind: String,
    val sourceLabel: String,
    val originalSeed: String,
    val generation: Int,
    val originalRank: Int,
    val independentSeeds: Set<String> = emptySet(),
    val recommendedAtMs: Long = System.currentTimeMillis(),
    val lastPlayedDaysAgo: Int? = null,
    val recycled: Boolean = false,
    val outcome: String = "queued",
) {
    fun summaryTitle(): String = buildString {
        append(sourceLabel)
        if (generation >= 2) append(" · 第 $generation 代延伸")
        if (recycled) append(" · 池内轮播")
    }

    fun detailLines(): List<String> = buildList {
        add("推荐来源：$sourceLabel")
        if (originalSeed.isNotBlank()) add("原始种子：$originalSeed")
        if (generation > 0) {
            val genDesc = if (generation == 1) "第 1 代（直接来自原种子推荐）" else "第 $generation 代（经由第 1 代推荐延伸）"
            add("推荐代数：$genDesc")
        }
        if (originalRank > 0) add("AM 原始顺位：第 $originalRank 位")
        if (independentSeeds.size >= 2) add("多源命中：${independentSeeds.size} 个独立种子共同指向")
        val heardLine = when (val d = lastPlayedDaysAgo) {
            null -> "本地收听记录：未听过"
            0 -> "本地收听记录：今天听过（已触发冷却降权）"
            else -> "本地收听记录：约 $d 天前听过"
        }
        add(heardLine)
        if (recycled) add("续播状态：本轮新鲜候选耗尽后，从已筛选会话池内轮播")
    }
}

/**
 * Bounded per-account in-memory provenance registry (zero tokens, zero private export).
 */
internal class ProvenanceStore(private val maxEntries: Int = 400) {
    private val byId = LinkedHashMap<String, TrackProvenance>(64, 0.75f, true)
    private val byKey = LinkedHashMap<String, TrackProvenance>(64, 0.75f, true)

    @Synchronized
    fun clear() {
        byId.clear()
        byKey.clear()
    }

    @Synchronized
    fun record(p: TrackProvenance) {
        if (p.trackId.isNotEmpty()) {
            val prev = byId[p.trackId]
            val merged = if (prev != null && prev.sourceKind == p.sourceKind) {
                p.copy(independentSeeds = prev.independentSeeds + p.independentSeeds)
            } else p
            byId[p.trackId] = merged
            if (p.canonicalKey.isNotEmpty()) byKey[p.canonicalKey] = merged
        } else if (p.canonicalKey.isNotEmpty()) {
            byKey[p.canonicalKey] = p
        }
        trim()
    }

    @Synchronized
    fun lookup(trackId: String, canonicalKey: String): TrackProvenance? =
        (if (trackId.isNotEmpty()) byId[trackId] else null)
            ?: (if (canonicalKey.isNotEmpty()) byKey[canonicalKey] else null)

    @Synchronized
    fun updateOutcome(trackId: String, canonicalKey: String, outcome: String) {
        val current = lookup(trackId, canonicalKey) ?: return
        // Do not downgrade an effective listen back to started/quick_skip.
        if (current.outcome == "effective_listen" && outcome != "effective_listen") return
        val updated = current.copy(outcome = outcome)
        if (updated.trackId.isNotEmpty()) byId[updated.trackId] = updated
        if (updated.canonicalKey.isNotEmpty()) byKey[updated.canonicalKey] = updated
    }

    @Synchronized
    fun outcomeSummary(): String {
        if (byId.isEmpty()) return ""
        val all = byId.values
        val started = all.count { it.outcome == "started" || it.outcome == "effective_listen" || it.outcome == "quick_skip" }
        val effective = all.count { it.outcome == "effective_listen" }
        val quickSkip = all.count { it.outcome == "quick_skip" }
        return "已记录 ${all.size} 首推荐 · 起播 $started · 有效听完 $effective · 15秒内快切 $quickSkip"
    }

    private fun trim() {
        while (byId.size > maxEntries) {
            val oldest = byId.entries.firstOrNull()?.key ?: break
            byId.remove(oldest)
        }
        while (byKey.size > maxEntries) {
            val oldest = byKey.entries.firstOrNull()?.key ?: break
            byKey.remove(oldest)
        }
    }
}
