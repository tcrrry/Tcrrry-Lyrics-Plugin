package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.random.Random

/**
 * Independent short TTLs for AM recommendation cache (intentionally decoupled from
 * regular artist catalog `cacheTtlDays`, which may be 30d or permanent).
 */
internal object AmExploreTtl {
    const val STATION_MS: Long = 6L * 3_600_000L
    const val SONG_RADIO_MS: Long = 6L * 3_600_000L
    const val FANS_MS: Long = 18L * 3_600_000L
    const val PROFILE_SIMILAR_MS: Long = 5L * 86_400_000L
}

internal fun crossSeedMultiplier(independentSeedCount: Int): Double = when {
    independentSeedCount >= 4 -> 2.0
    independentSeedCount == 3 -> 1.7
    independentSeedCount == 2 -> 1.4
    else -> 1.0
}

/**
 * 4-bucket seed artist rotation (prevents top-weight artists from monopolizing large stations):
 * - 40% user-boosted artists (`wt > 100`)
 * - 25% engaged artists (loved tracks or higher local/library listening)
 * - 25% stalest artists (longest since last used as an exploration seed)
 * - 10% random exploration from remaining active artists
 */
internal fun selectExploreSeedArtists(
    g: Group,
    activeIds: List<String>,
    feedback: LocalFeedbackSnapshot,
    artistTracks: Map<String, List<Track>>,
    lastSeededAt: Map<String, Long>,
    maxSeeds: Int = 3,
    rng: Random = Random.Default,
): List<String> {
    if (activeIds.isEmpty() || maxSeeds <= 0) return emptyList()
    val pool = activeIds.distinct()
    if (pool.size <= maxSeeds) return pool.sortedBy { lastSeededAt[it] ?: 0L }

    val boosted = pool.filter { g.wt(it) > 100 }
        .sortedWith(compareBy<String> { lastSeededAt[it] ?: 0L }.thenByDescending { g.wt(it) })
        .toMutableList()

    val engagementScore = pool.associateWith { id ->
        val tracks = artistTracks[id].orEmpty()
        var score = 0.0
        for (t in tracks) {
            if (feedback.isLoved(t)) score += 4.0
            val c = feedback.playCount(t)
            if (c > 0L) score += kotlin.math.ln(1.0 + c.toDouble())
        }
        score
    }
    val engaged = pool.filter { (engagementScore[it] ?: 0.0) > 0.0 }
        .sortedWith(compareBy<String> { lastSeededAt[it] ?: 0L }.thenByDescending { engagementScore[it] ?: 0.0 })
        .toMutableList()

    val stalest = pool.sortedBy { lastSeededAt[it] ?: 0L }.toMutableList()
    val randomPool = pool.shuffled(rng).toMutableList()

    val picked = LinkedHashSet<String>(maxSeeds)
    fun popFrom(list: MutableList<String>): String? {
        while (list.isNotEmpty()) {
            val cand = list.removeAt(0)
            if (cand !in picked) return cand
        }
        return null
    }

    while (picked.size < maxSeeds) {
        val roll = rng.nextInt(100)
        val chosen = when {
            roll < 40 -> popFrom(boosted) ?: popFrom(stalest) ?: popFrom(randomPool)
            roll < 65 -> popFrom(engaged) ?: popFrom(stalest) ?: popFrom(randomPool)
            roll < 90 -> popFrom(stalest) ?: popFrom(randomPool)
            else -> popFrom(randomPool) ?: popFrom(stalest)
        } ?: break
        picked += chosen
    }
    return picked.toList()
}

/**
 * Picks 1 representative song for a seed artist following strict quality & preference priority:
 * 1. User-loved track (`likeState > 0`)
 * 2. Frequently replayed track (`playCount >= 3`)
 * 3. Recently listened track
 * 4. Standard solo studio track
 * 5. Fallback valid catalog song ID (`songSeed`)
 *
 * Avoids Live / Remix / Instrumental tracks as seeds whenever the station disables those versions.
 */
internal fun selectRepresentativeTrack(
    candidates: List<Track>,
    g: Group,
    feedback: LocalFeedbackSnapshot,
    usedSeedTrackIds: Set<String> = emptySet(),
): Track? {
    val validSongs = candidates.filter { songSeed(it.id) && !feedback.isDisliked(it) }
    if (validSongs.isEmpty()) return null

    fun cleanSeedVersion(t: Track): Boolean {
        val label = t.title + " " + t.album
        val live = liveRegex.containsMatchIn(t.title) || liveRegex.containsMatchIn(t.album)
        val remix = remixRegex.containsMatchIn(label)
        val inst = instRegex.containsMatchIn(label)
        return (!live || g.has(3)) && (!remix || g.has(4)) && (!inst || g.has(5))
    }

    val cleanPool = validSongs.filter(::cleanSeedVersion).ifEmpty { validSongs }
    val freshPool = cleanPool.filter { it.id !in usedSeedTrackIds }.ifEmpty { cleanPool }

    // 1. Loved tracks (highest play count / recency first)
    freshPool.filter { feedback.isLoved(it) }
        .maxByOrNull { feedback.playCount(it) * 1000L + (feedback.lastPlayedMs(it) / 86_400_000L) }
        ?.let { return it }

    // 2. Frequently replayed tracks (>= 3 plays)
    freshPool.filter { feedback.playCount(it) >= 3L }
        .maxByOrNull { feedback.playCount(it) }
        ?.let { return it }

    // 3. Recently listened tracks
    freshPool.filter { feedback.lastPlayedMs(it) > 0L }
        .maxByOrNull { feedback.lastPlayedMs(it) }
        ?.let { return it }

    // 4. Clean solo studio track (non-duet preferred)
    freshPool.firstOrNull { !it.duet() && it.version() == "常规" }?.let { return it }

    // 5. Fallback
    return freshPool.firstOrNull()
}

/**
 * Single cached AM recommendation candidate (contains ONLY public track metadata + provenance;
 * never stores account auth tokens or private listening history).
 */
internal data class AmExploreEntry(
    val track: Track,
    val sourceKind: String,      // "am_explore_station" | "am_explore_fans" | "am_explore_song_radio" | "am_explore_profile"
    val sourceLabel: String,     // e.g. "MIREI 与类似艺人电台"
    val seedArtistId: String,
    val seedArtistName: String,
    val originalRank: Int,
    val fetchedAtMs: Long,
    val expiresAtMs: Long,
) {
    fun expired(nowMs: Long): Boolean = nowMs > expiresAtMs

    fun json(): JSONObject = JSONObject()
        .put("t", track.json())
        .put("sk", sourceKind)
        .put("sl", sourceLabel)
        .put("sid", seedArtistId)
        .put("sn", seedArtistName)
        .put("r", originalRank)
        .put("at", fetchedAtMs)
        .put("exp", expiresAtMs)

    companion object {
        fun read(j: JSONObject): AmExploreEntry? {
            val tArr = j.optJSONArray("t") ?: return null
            val track = runCatching { Track.read(tArr) }.getOrNull() ?: return null
            if (!valid(track.id) || track.title.isBlank() || track.name.isBlank()) return null
            val exp = j.optLong("exp", 0L)
            if (exp <= 0L) return null
            return AmExploreEntry(
                track = track,
                sourceKind = j.optString("sk", "am_explore_station"),
                sourceLabel = j.optString("sl", "AM 推荐"),
                seedArtistId = j.optString("sid", ""),
                seedArtistName = j.optString("sn", ""),
                originalRank = j.optInt("r", 1).coerceAtLeast(1),
                fetchedAtMs = j.optLong("at", 0L),
                expiresAtMs = exp,
            )
        }
    }
}

internal data class AmExploreMeta(
    val sourceKind: String,
    val sourceLabel: String,
    val seedArtistName: String,
    val independentSeeds: Set<String>,
    val originalRank: Int,
)

internal data class AmExploreOverlay(
    val pool: StationPool,
    val metaByTrackId: Map<String, AmExploreMeta>,
)

/**
 * Pure, live-filtered projection of cached AM exploration entries into a station's `EXTRA` pool:
 * - Strictly excludes all selected station members (by ID and normalized/co-credit name) so
 *   station members NEVER consume exploration quota.
 * - Re-applies live global/station blocks, quick rules, library dislikes, and station version flags.
 * - Deduplicates across 3 layers (ID + canonicalKey + workFamilyKey) while merging independent seeds.
 * - Applies Codex's diminishing cross-seed multiplier (`1.0 / 1.4 / 1.7 / 2.0`) per artist.
 */
internal fun buildAmExploreOverlay(
    g: Group,
    entries: List<AmExploreEntry>,
    memberArtistIds: Set<String>,
    memberArtistNames: Set<String>,
    blockedIds: Set<String>,
    blockedNames: Set<String>,
    prefs: Map<String, Int>,
    feedback: LocalFeedbackSnapshot,
    nowMs: Long = System.currentTimeMillis(),
): AmExploreOverlay {
    if (!g.amExplore || g.explorePct <= 0 || entries.isEmpty()) {
        return AmExploreOverlay(StationPool(emptyMap()), emptyMap())
    }
    val excludedIds = memberArtistIds + blockedIds + g.removed + g.blocked + g.members()
    val excludedNames = memberArtistNames + blockedNames
    val dedup = SimilarDedupIndex()
    val tracksByArtist = linkedMapOf<String, MutableList<Track>>()
    val artistSeeds = linkedMapOf<String, MutableSet<String>>()
    val artistSourceWeight = linkedMapOf<String, Double>()
    val metaById = linkedMapOf<String, AmExploreMeta>()
    val keyToId = HashMap<String, String>()

    for (entry in entries) {
        if (entry.expired(nowMs)) continue
        val t = entry.track
        if (!valid(t.id) || !valid(t.aid)) continue

        // Strict quota boundary: selected station members NEVER enter EXTRA exploration pool
        val artistFull = norm(t.name)
        val credits = mainNames(t.name)
        if (t.aid in excludedIds || artistFull in excludedNames || credits.any { it in excludedNames }) {
            continue
        }

        // Live re-filter against current blocks, quick rules, library dislikes, and station version flags
        val guestRaw = (t.name + " " + t.title).split(featRegex, limit = 2).getOrNull(1)
            ?.trimEnd(')', ']', '）')?.trim().orEmpty()
        if (guestRaw.isNotEmpty() && mainNames(guestRaw).any { it in blockedNames }) continue
        if (feedback.isDisliked(t) || !prefs.permits(t)) continue
        if (!g.accept(t, Artist(t.aid, t.name), blockedIds, blockedNames)) continue

        val seedTag = entry.seedArtistId.ifBlank { entry.seedArtistName }
        val ck = t.canonicalKey.ifEmpty { t.key }
        if (dedup.contains(t, deduplicateWorkFamily = g.has(6))) {
            // Merge cross-seed evidence into already-accepted track/artist without duplicating the track
            val existingId = keyToId[ck] ?: t.id
            metaById[existingId]?.let { prev ->
                if (seedTag.isNotEmpty() && seedTag !in prev.independentSeeds) {
                    metaById[existingId] = prev.copy(independentSeeds = prev.independentSeeds + seedTag)
                }
            }
            if (seedTag.isNotEmpty()) {
                artistSeeds.getOrPut(t.aid) { linkedSetOf() }.add(seedTag)
            }
            continue
        }

        dedup.add(t)
        keyToId[ck] = t.id
        tracksByArtist.getOrPut(t.aid) { mutableListOf() }.add(t)
        if (seedTag.isNotEmpty()) {
            artistSeeds.getOrPut(t.aid) { linkedSetOf() }.add(seedTag)
        }
        val srcWeight = when (entry.sourceKind) {
            "am_explore_station", "am_explore_profile" -> 1.25
            "am_explore_song_radio" -> 1.15
            else -> 1.05
        }
        artistSourceWeight[t.aid] = maxOf(artistSourceWeight[t.aid] ?: 1.0, srcWeight)
        metaById[t.id] = AmExploreMeta(
            sourceKind = entry.sourceKind,
            sourceLabel = entry.sourceLabel,
            seedArtistName = entry.seedArtistName,
            independentSeeds = if (seedTag.isNotEmpty()) setOf(seedTag) else emptySet(),
            originalRank = entry.originalRank,
        )
    }

    if (tracksByArtist.isEmpty()) {
        return AmExploreOverlay(StationPool(emptyMap()), emptyMap())
    }

    val scoredArtists = tracksByArtist.keys.map { aid ->
        val seedCount = (artistSeeds[aid]?.size ?: 1).coerceAtLeast(1)
        val relevance = crossSeedMultiplier(seedCount) * (artistSourceWeight[aid] ?: 1.0)
        aid to relevance
    }.sortedByDescending { it.second }.take(32)

    val outTracks = linkedMapOf<String, List<Track>>()
    val outRelevance = linkedMapOf<String, Double>()
    for ((aid, rel) in scoredArtists) {
        val key = EXTRA + aid
        outTracks[key] = tracksByArtist.getValue(aid)
        outRelevance[key] = rel
    }
    return AmExploreOverlay(StationPool(outTracks, outRelevance), metaById)
}

/**
 * Merges AM exploration overlay with existing local `extensionPool` (giving AM-discovered artists
 * and tracks priority while preserving local fallback cleanly when AM candidates are sparse).
 */
internal fun mergeExplorePools(local: StationPool, am: StationPool, mergeVersions:Boolean=true): StationPool {
    if (am.tracks.isEmpty()) return local
    if (local.tracks.isEmpty()) return am
    val mergedTracks = LinkedHashMap<String, List<Track>>(local.tracks.size + am.tracks.size)
    val mergedRel = LinkedHashMap<String, Double>(local.relevance.size + am.relevance.size)
    for ((k, v) in am.tracks) {
        mergedTracks[k] = v
        mergedRel[k] = am.relevance[k] ?: 1.2
    }
    for ((k, v) in local.tracks) {
        val prev = mergedTracks[k]
        if (prev == null) {
            mergedTracks[k] = v
            mergedRel[k] = local.relevance[k] ?: 1.0
        } else {
            mergedTracks[k] = mergeTrackPools(prev, v)
            mergedRel[k] = maxOf(mergedRel[k] ?: 1.0, local.relevance[k] ?: 1.0)
        }
    }
    val seen=SimilarDedupIndex()
    val cleaned=mergedTracks.mapValues { (_,rows) -> rows.filter {
        if(seen.contains(it,mergeVersions)) false else { seen.add(it); true }
    } }.filterValues { it.isNotEmpty() }
    return StationPool(cleaned, mergedRel.filterKeys { it in cleaned })
}

/**
 * Account-isolated, short-TTL recommendation store for Artist Radio AM Exploration Pool.
 * Also stores passively observed official `similar-artists` IDs (5-day TTL) and per-artist
 * last-seeded timestamps for fair seed rotation.
 */
internal class AmExploreStore(private val maxEntriesPerStation: Int = 180) {
    private val byStation = linkedMapOf<String, MutableList<AmExploreEntry>>()
    private val lastSeededAt = linkedMapOf<String, Long>()
    private val usedSeedTrackIds = linkedMapOf<String, MutableSet<String>>()
    private val profileSimilarArtists = linkedMapOf<String, Pair<List<Artist>, Long>>()
    @Volatile private var dirty = false

    @Synchronized
    fun clear() {
        byStation.clear()
        lastSeededAt.clear()
        usedSeedTrackIds.clear()
        profileSimilarArtists.clear()
        dirty = false
    }

    @Synchronized
    fun entriesFor(stationId: String, nowMs: Long = System.currentTimeMillis()): List<AmExploreEntry> {
        val list = byStation[stationId] ?: return emptyList()
        val live = list.filterNot { it.expired(nowMs) }
        if (live.size != list.size) {
            if (live.isEmpty()) byStation.remove(stationId) else byStation[stationId] = live.toMutableList()
            dirty = true
        }
        return live
    }

    @Synchronized
    fun freshCountFor(stationId: String, nowMs: Long = System.currentTimeMillis()): Int =
        entriesFor(stationId, nowMs).distinctBy { it.track.canonicalKey }.size

    @Synchronized
    fun addEntries(stationId: String, incoming: List<AmExploreEntry>, nowMs: Long = System.currentTimeMillis()) {
        if (incoming.isEmpty()) return
        val existing = byStation.getOrPut(stationId) { mutableListOf() }
        existing.removeAll { it.expired(nowMs) }
        val seenKey = existing.mapTo(HashSet()) { "${it.track.id}|${it.seedArtistId}|${it.sourceKind}" }
        for (e in incoming) {
            if (e.expired(nowMs)) continue
            val k = "${e.track.id}|${e.seedArtistId}|${e.sourceKind}"
            if (seenKey.add(k)) existing += e
        }
        if (existing.size > maxEntriesPerStation) {
            existing.sortByDescending { it.fetchedAtMs }
            while (existing.size > maxEntriesPerStation) existing.removeAt(existing.lastIndex)
        }
        dirty = true
    }

    @Synchronized
    fun lastSeededSnapshot(): Map<String, Long> = lastSeededAt.toMap()

    @Synchronized
    fun markArtistSeeded(artistId: String, seedTrackId: String = "", nowMs: Long = System.currentTimeMillis()) {
        if (artistId.isNotEmpty()) lastSeededAt[artistId] = nowMs
        if (artistId.isNotEmpty() && seedTrackId.isNotEmpty()) {
            val set = usedSeedTrackIds.getOrPut(artistId) { linkedSetOf() }
            set += seedTrackId
            while (set.size > 12) set.remove(set.first())
        }
        dirty = true
    }

    @Synchronized
    fun usedTrackSeedsFor(artistId: String): Set<String> = usedSeedTrackIds[artistId]?.toSet().orEmpty()

    @Volatile var profileHookAttached: Boolean = false
    @Volatile var lastProfileStatus: String = ""

    @Synchronized
    fun shouldRenewProfileSimilar(
        seedArtistId: String,
        incoming: List<Artist>,
        nowMs: Long = System.currentTimeMillis(),
        renewWindowMs: Long = 24L * 3600_000L,
    ): Boolean {
        if (!valid(seedArtistId) || incoming.isEmpty()) return false
        val pair = profileSimilarArtists[seedArtistId] ?: return true
        val normalized = incoming.distinctBy { it.id }.take(16)
        if (pair.first != normalized) return true
        return pair.second - nowMs <= renewWindowMs
    }

    @Synchronized
    fun recordProfileSimilar(seedArtistId: String, similar: List<Artist>, nowMs: Long = System.currentTimeMillis()) {
        if (!valid(seedArtistId) || similar.isEmpty()) return
        dirty=true
        val normalized = similar.distinctBy { it.id }.take(16)
        profileSimilarArtists[seedArtistId] = normalized to (nowMs + AmExploreTtl.PROFILE_SIMILAR_MS)
        lastProfileStatus = "已采集种子 $seedArtistId（${normalized.size} 位相似艺人）"
        while (profileSimilarArtists.size > 80) {
            val first = profileSimilarArtists.keys.firstOrNull() ?: break
            profileSimilarArtists.remove(first)
        }
    }

    @Synchronized
    fun profileSimilarFor(seedArtistId: String, nowMs: Long = System.currentTimeMillis()): List<Artist> {
        val pair = profileSimilarArtists[seedArtistId] ?: return emptyList()
        if (nowMs > pair.second) {
            profileSimilarArtists.remove(seedArtistId)
            return emptyList()
        }
        return pair.first
    }

    @Synchronized
    fun statusSummary(nowMs: Long = System.currentTimeMillis()): String {
        val total = byStation.keys.toList().sumOf { entriesFor(it, nowMs).distinctBy { e -> e.track.id }.size }
        val profileCount = profileSimilarArtists.count { nowMs <= it.value.second }
        if (total == 0 && profileCount == 0) return ""
        return buildList {
            if (total > 0) add("AM 探索缓存 $total 首（${byStation.size} 个电台）")
            if (profileCount > 0) add("艺人页相似艺人 $profileCount 组")
        }.joinToString(" · ")
    }

    @Synchronized
    fun toJsonString(nowMs: Long = System.currentTimeMillis()): String {
        val stationsObj = JSONObject()
        for ((sid, list) in byStation) {
            val live = list.filterNot { it.expired(nowMs) }
            if (live.isEmpty()) continue
            val arr = JSONArray()
            live.forEach { arr.put(it.json()) }
            stationsObj.put(sid, arr)
        }
        val profiles=JSONObject()
        profileSimilarArtists.forEach { (id,pair) ->
            if(pair.second>nowMs) profiles.put(id,JSONObject().put("expires",pair.second)
                .put("artists",JSONArray(pair.first.map { it.json() })))
        }
        val seededObj = JSONObject()
        for ((aid, ts) in lastSeededAt) seededObj.put(aid, ts)
        return JSONObject()
            .put("version", 1)
            .put("profiles",profiles)
            .put("stations", stationsObj)
            .put("seeded", seededObj)
            .toString()
    }

    @Synchronized
    fun loadFromJsonString(raw: String, nowMs: Long = System.currentTimeMillis()) {
        clear()
        val root = JSONObject(raw)
        root.optJSONObject("profiles")?.let { profiles ->
            profiles.keys().forEach { id ->
                val row=profiles.getJSONObject(id)
                val until=row.optLong("expires")
                if(valid(id) && until>nowMs) {
                    val arr=row.getJSONArray("artists")
                    profileSimilarArtists[id]=List(arr.length()) { Artist.read(arr.getJSONArray(it)) } to until
                }
            }
        }
        val stationsObj = root.optJSONObject("stations")
        if (stationsObj != null) {
            val keys = stationsObj.keys()
            while (keys.hasNext()) {
                val sid = keys.next()
                val arr = stationsObj.optJSONArray(sid) ?: continue
                val live = mutableListOf<AmExploreEntry>()
                repeat(arr.length()) { i ->
                    val entry = arr.optJSONObject(i)?.let(AmExploreEntry::read) ?: return@repeat
                    if (!entry.expired(nowMs)) live += entry
                }
                if (live.isNotEmpty()) byStation[sid] = live
            }
        }
        val seededObj = root.optJSONObject("seeded")
        if (seededObj != null) {
            val keys = seededObj.keys()
            while (keys.hasNext()) {
                val aid = keys.next()
                val ts = seededObj.optLong(aid, 0L)
                if (ts > 0L) lastSeededAt[aid] = ts
            }
        }
        dirty = false
    }

    fun loadFromFile(file: File, nowMs: Long = System.currentTimeMillis()) {
        if (!file.isFile) return
        runCatching { loadFromJsonString(file.readText(), nowMs) }
    }

    fun saveIfDirty(file: File, nowMs: Long = System.currentTimeMillis()) {
        if (!dirty) return
        val payload = toJsonString(nowMs)
        dirty = false
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }

    fun deleteFile(file: File): Int {
        clear()
        return if (file.isFile && file.delete()) 1 else 0
    }
}
