package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

private val whitespace = Regex("\\s+")
internal fun norm(v: String): String = v.trim().lowercase(Locale.ROOT).replace(whitespace, " ")
internal fun valid(v: String): Boolean = v.length in 5..18 && v.all { it in '0'..'9' }
internal fun JSONArray.strings(): MutableSet<String> = List(length()) { optString(it) }.toMutableSet()
internal fun JSONObject.ids(k: String): MutableSet<String> = optJSONArray(k)?.strings() ?: linkedSetOf()

private val REMASTER_TAG_REGEX = Regex(
    """\s*[\[(（-]\s*(?:\d{4}\s*)?(?:remaster(?:ed)?|version remaster|single version|album version|radio edit|deluxe).*""",
    RegexOption.IGNORE_CASE,
)

internal fun cleanTrackTitle(title: String): String =
    norm(title).replace(REMASTER_TAG_REGEX, "").trim()

internal data class Artist(
    val id: String,
    val name: String,
    val art: String = "",
    val count: Int = 0,
    val plays: Long = 0,
    val added: Long = 0,
    val example: String = "",
    val portrait: String = "",
) {
    /** Always prefers real Apple Music artist portrait over fallback album cover. */
    val displayArt: String get() = portrait.ifBlank { art }

    fun json(): JSONArray = JSONArray(listOf(id, name, art, count, plays, added, example, portrait))

    companion object {
        fun read(j: JSONArray): Artist = Artist(
            id = j.getString(0),
            name = j.getString(1),
            art = j.optString(2),
            count = j.optInt(3),
            plays = j.optLong(4),
            added = j.optLong(5),
            example = j.optString(6),
            portrait = j.optString(7),
        )
    }
}

internal data class Track(
    val id: String,
    val title: String,
    val aid: String,
    val name: String,
    val album: String = "",
    val art: String = "",
    val plays: Long = 0,
    val date: Long = 0,
    val playlistOrder: Long = 0L,
    val lastPlayed: Long = 0L,
    val likeState: Int = 0,
    val inLibrary: Boolean = false,
    val albumId: String = "",
    val release: String = "",
    val disc: Int = 0,
    val number: Int = 0,
    val genre: String = "",
) {
    fun json(): JSONArray = JSONArray(
        listOf(id, title, aid, name, album, art, plays, date, playlistOrder, lastPlayed, likeState, if (inLibrary) 1 else 0, albumId, release, disc, number, genre),
    )

    val key: String by lazy { cleanTrackTitle(title) + "|" + norm(name) }
    val canonicalKey: String by lazy { heardTrackKey(name, title) }

    companion object {
        fun read(a: JSONArray): Track = Track(
            id = a.getString(0),
            title = a.getString(1),
            aid = a.getString(2),
            name = a.getString(3),
            album = a.optString(4),
            art = a.optString(5),
            plays = a.optLong(6),
            date = a.optLong(7),
            playlistOrder = a.optLong(8, 0L),
            lastPlayed = a.optLong(9, 0L),
            likeState = a.optInt(10, 0),
            inLibrary = a.optInt(11, 0) == 1,
            albumId = a.optString(12),
            release = a.optString(13), disc = a.optInt(14), number = a.optInt(15), genre = a.optString(16),
        )
    }
}

internal data class Playlist(
    val id: String,
    val title: String,
    val count: Int,
    val art: String,
    val addedMs: Long = 0L,
    val modifiedMs: Long = 0L,
    val playedMs: Long = 0L,
    val amOrderIndex: Int = 0,
    val globalId: String = "",
    val coverUrls: List<String> = emptyList(),
) {
    val effectiveCovers: List<String>
        get() = when {
            art.startsWith("https://") -> listOf(art)
            coverUrls.isNotEmpty() -> coverUrls.filter { it.startsWith("https://") }.distinct().take(4)
            else -> emptyList()
        }
}

internal enum class PlaylistSortMode(val code: Int, val label: String) {
    FOLLOW_AM(0, "跟随 AM"),
    RECENTLY_ADDED(1, "最近添加"),
    RECENTLY_UPDATED(2, "最近更新"),
    TRACK_COUNT(3, "曲目数量"),
    TITLE(4, "名称 A–Z");

    companion object {
        fun fromCode(code: Int): PlaylistSortMode = entries.firstOrNull { it.code == code } ?: FOLLOW_AM
    }
}

internal fun sortPlaylists(
    playlists: List<Playlist>,
    mode: PlaylistSortMode,
    query: String = "",
    trackCountOverride: (String, Int) -> Int = { _, c -> c },
): List<Playlist> {
    val q = query.trim()
    val filtered = if (q.isEmpty()) playlists else playlists.filter { it.title.contains(q, ignoreCase = true) }
    val coll = Collator.getInstance(Locale.CHINA)
    return when (mode) {
        PlaylistSortMode.FOLLOW_AM -> filtered.sortedBy { it.amOrderIndex }
        PlaylistSortMode.RECENTLY_ADDED -> filtered.sortedWith(
            compareByDescending<Playlist> { it.addedMs.takeIf { ts -> ts > 0L } ?: it.modifiedMs }
                .thenBy { it.amOrderIndex },
        )
        PlaylistSortMode.RECENTLY_UPDATED -> filtered.sortedWith(
            compareByDescending<Playlist> { it.modifiedMs.takeIf { ts -> ts > 0L } ?: it.addedMs }
                .thenBy { it.amOrderIndex },
        )
        PlaylistSortMode.TRACK_COUNT -> filtered.sortedWith(
            compareByDescending<Playlist> { trackCountOverride(it.id, it.count) }
                .thenBy { it.amOrderIndex },
        )
        PlaylistSortMode.TITLE -> filtered.sortedWith { a, b -> coll.compare(a.title, b.title) }
    }
}

internal fun sortArtistsList(
    raw: List<Artist>,
    sortMode: Int,
    query: String = "",
    weightMode: Boolean = false,
    weightSort: Int = 0,
    weightFn: (String) -> Int = { 100 },
    pinCheckedFirst: Boolean = false,
    isCheckedFn: (String) -> Boolean = { false },
): List<Artist> {
    val q = query.trim()
    val filtered = if (q.isEmpty()) raw else raw.filter { it.name.contains(q, ignoreCase = true) }
    val coll = Collator.getInstance(Locale.CHINA)
    val baseComparator = when {
        weightMode -> when (weightSort) {
            1 -> compareByDescending<Artist> { weightFn(it.id) }.thenComparator { a, b -> coll.compare(a.name, b.name) }
            2 -> Comparator { a, b -> coll.compare(a.name, b.name) }
            else -> return filtered // preserve explicit add order
        }
        else -> when (sortMode) {
            0 -> compareByDescending<Artist> { it.count }.thenByDescending { it.plays }
            1 -> compareByDescending<Artist> { it.plays }.thenByDescending { it.count }
            2 -> Comparator { a, b -> coll.compare(a.name, b.name) }
            3 -> compareByDescending<Artist> { it.added }.thenByDescending { it.count }
            else -> compareByDescending<Artist> { it.count }
        }
    }
    return if (pinCheckedFirst) {
        filtered.sortedWith(compareByDescending<Artist> { isCheckedFn(it.id) }.then(baseComparator))
    } else {
        filtered.sortedWith(baseComparator)
    }
}

/**
 * Merges local library tracks and remote catalog tracks WITHOUT letting remote `plays = 0L`
 * overwrite genuine local play counts or local `dateAdded` timestamps!
 */
internal fun mergeTrackPools(local: List<Track>, remote: List<Track>): List<Track> {
    if (local.isEmpty()) return remote.distinctBy { it.id }
    if (remote.isEmpty()) return local.distinctBy { it.id }
    fun mergeLike(a: Int, b: Int): Int = when {
        a != 0 -> a
        else -> b
    }
    val mergedById = linkedMapOf<String, Track>()
    val localByKey = mutableMapOf<String, Track>()
    for (t in local) {
        val prev = mergedById[t.id]
        val kept = if (prev == null) t else prev.copy(
            plays = max(prev.plays, t.plays),
            date = max(prev.date, t.date),
            lastPlayed = max(prev.lastPlayed, t.lastPlayed),
            likeState = mergeLike(prev.likeState, t.likeState),
            inLibrary = prev.inLibrary || t.inLibrary,
            art = prev.art.ifBlank { t.art },
            album = prev.album.ifBlank { t.album },
        )
        mergedById[t.id] = kept
        val k = kept.canonicalKey.ifEmpty { kept.key }
        val prevKey = localByKey[k]
        if (prevKey == null || kept.plays > prevKey.plays || kept.lastPlayed > prevKey.lastPlayed || (kept.inLibrary && !prevKey.inLibrary)) {
            localByKey[k] = kept
        }
    }
    for (r in remote) {
        val existing = mergedById[r.id]
        if (existing != null) {
            mergedById[r.id] = existing.copy(
                plays = max(existing.plays, r.plays),
                date = max(existing.date, r.date),
                lastPlayed = max(existing.lastPlayed, r.lastPlayed),
                likeState = mergeLike(existing.likeState, r.likeState),
                inLibrary = existing.inLibrary || r.inLibrary,
                art = existing.art.ifBlank { r.art },
                album = existing.album.ifBlank { r.album },
                albumId = existing.albumId.ifBlank { r.albumId },
                release = existing.release.ifBlank { r.release }, genre = existing.genre.ifBlank { r.genre },
                disc = max(existing.disc,r.disc), number = max(existing.number,r.number),
            )
        } else {
            val rk = r.canonicalKey.ifEmpty { r.key }
            val sameKeyLocal = localByKey[rk]
            mergedById[r.id] = if (sameKeyLocal != null) {
                r.copy(
                    plays = max(r.plays, sameKeyLocal.plays),
                    date = max(r.date, sameKeyLocal.date),
                    lastPlayed = max(r.lastPlayed, sameKeyLocal.lastPlayed),
                    likeState = mergeLike(sameKeyLocal.likeState, r.likeState),
                    inLibrary = r.inLibrary || sameKeyLocal.inLibrary,
                )
            } else {
                r
            }
        }
    }
    return mergedById.values.toList()
}

internal fun artists(ts: List<Track>): List<Artist> = ts.groupBy { it.aid }.map { (id, rows) ->
    val t = rows.first()
    val validExample = rows.firstOrNull { valid(it.id) }?.id ?: t.id
    Artist(
        id = id,
        name = t.name,
        art = rows.firstOrNull { it.art.startsWith("https") }?.art.orEmpty(),
        count = rows.distinctBy { it.id }.size,
        plays = rows.sumOf { it.plays },
        added = rows.maxOf { it.date },
        example = validExample,
    )
}.sortedByDescending { it.count }

/**
 * Extracts artists from a SINGLE playlist, computing `added` strictly from when tracks
 * were most recently added to THIS playlist (`playlistOrder` from AM native BY_DATE_ADDED DESC
 * or playlist position, falling back to track `date` only when `playlistOrder == 0L`).
 */
internal fun artistsFromPlaylist(ts: List<Track>): List<Artist> = ts.groupBy { it.aid }.map { (id, rows) ->
    val t = rows.first()
    val validExample = rows.firstOrNull { valid(it.id) }?.id ?: t.id
    val playlistRecency = rows.maxOf { if (it.playlistOrder > 0L) it.playlistOrder else it.date }
    Artist(
        id = id,
        name = t.name,
        art = rows.firstOrNull { it.art.startsWith("https") }?.art.orEmpty(),
        count = rows.distinctBy { it.id }.size,
        plays = rows.sumOf { it.plays },
        added = playlistRecency,
        example = validExample,
    )
}.sortedByDescending { it.count }

internal data class Follow(
    val id: String,
    val title: String,
    var all: Boolean,
    var allow: MutableSet<String>,
    var last: MutableSet<String>,
) {
    fun sync(now: Set<String>) {
        last = now.filterTo(linkedSetOf()) { all || it in allow }
    }

    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("all", all)
        .put("allow", JSONArray(allow))
        .put("last", JSONArray(last))
}

internal enum class FreshMode(val code: Int, val label: String) {
    UNHEARD(0, "未听过"),
    OUTSIDE_LIBRARY(1, "资料库外"),
    OUTSIDE_PLAYLIST(2, "指定歌单外");

    companion object {
        fun fromCode(code: Int): FreshMode = entries.firstOrNull { it.code == code } ?: UNHEARD
    }
}

internal val flags = listOf("正式专辑、EP 和单曲", "合作演唱", "客串演唱", "现场版 Live", "重混 Remix", "伴奏与纯音乐", "合并重复发行")

internal class Group(j: JSONObject = JSONObject()) {
    val id: String = j.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }
    var name: String = j.optString("name")
    val manual: MutableSet<String> = j.ids("manual")
    val removed: MutableSet<String> = j.ids("removed")
    val blocked: MutableSet<String> = j.ids("blocked")
    val links: MutableMap<String, Follow> = linkedMapOf()
    val weights: MutableMap<String, Int> = linkedMapOf()
    val order: MutableSet<String> = j.ids("order")
    var fresh: Int = j.optInt("fresh", 50)
    var freshMode: FreshMode = FreshMode.fromCode(j.optInt("freshMode", FreshMode.UNHEARD.code))
    var freshPlaylistId: String = j.optString("freshPid", "")
    var freshPlaylistTitle: String = j.optString("freshPtitle", "")
    var albumMode = j.optInt("albumMode",0).coerceIn(0,2)
    var explorePct = j.optInt("explorePct",0).coerceIn(0,80)
    var amExplore: Boolean = j.optBoolean("amExplore", false)
    var discovery = j.optInt("discovery",0).coerceIn(0,4)
    val recentAlbums = j.optJSONArray("recentAlbums")?.strings()?.toMutableList() ?: mutableListOf()
    var versions: Int = j.optInt("versions", 71)
    var preferPortraitCover: Boolean = j.optBoolean("portraitCover", true)
    val recent: MutableList<String> = (
        j.optJSONArray("recent")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()
    ).toMutableList()

    init {
        j.optJSONObject("w")?.let { w -> w.keys().forEach { weights[it] = w.getInt(it) } }
        j.optJSONArray("links")?.let { a ->
            repeat(a.length()) {
                val t = a.getJSONObject(it)
                val f = Follow(t.getString("id"), t.getString("title"), t.optBoolean("all"), t.ids("allow"), t.ids("last"))
                links[f.id] = f
            }
        }
    }

    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("manual", JSONArray(manual))
        .put("removed", JSONArray(removed))
        .put("blocked", JSONArray(blocked))
        .put("links", JSONArray(links.values.map { it.json() }))
        .put("w", JSONObject(weights as Map<*, *>))
        .put("fresh", fresh)
        .put("freshMode", freshMode.code)
        .put("freshPid", freshPlaylistId)
        .put("freshPtitle", freshPlaylistTitle)
        .put("albumMode",albumMode).put("explorePct",explorePct).put("amExplore",amExplore).put("discovery",discovery)
        .put("recentAlbums",JSONArray(recentAlbums))
        .put("versions", versions)
        .put("portraitCover", preferPortraitCover)
        .put("recent", JSONArray(recent))
        .put("order", JSONArray(order))

    fun members(): Set<String> = (manual + links.values.flatMap { it.last }) - removed
    fun active(global: Set<String>): Set<String> = members() - blocked - global

    fun select(a: String, on: Boolean) {
        if (on) {
            manual += a
            removed -= a
            order += a
        } else {
            manual -= a
            removed += a
            order -= a
        }
    }

    /**
     * Unlinks a synced playlist. When `keepArtists` is true, preserves its currently selected
     * artists as normal manual members so unlinking never drops the user's chosen singers.
     */
    fun unlinkPlaylist(pid: String, keepArtists: Boolean) {
        val link = links.remove(pid) ?: return
        val ids = link.last - removed
        if (keepArtists) {
            for (id in ids) {
                manual += id
                order += id
            }
        } else {
            val coveredByOtherLinks = links.values.flatMap { it.last }.toSet()
            for (id in ids) {
                if (id !in coveredByOtherLinks) {
                    manual -= id
                    order -= id
                }
            }
        }
    }

    /**
     * Applies artists picked from a playlist:
     * - When `followPlaylist` is false (default), imports picked artists cleanly as manual members
     *   without creating a hidden playlist link, and removes any previously linked artists from this
     *   playlist that the user unchecked.
     * - When `followPlaylist` is true, explicitly links the playlist to auto-sync future changes.
     */
    fun applyPlaylistPick(
        pid: String,
        title: String,
        pickedIds: Set<String>,
        previousIds: Set<String>,
        followPlaylist: Boolean,
    ) {
        if (followPlaylist) {
            links[pid] = Follow(pid, title, true, linkedSetOf(), pickedIds.toMutableSet())
            removed.removeAll(pickedIds)
            order.addAll(pickedIds)
        } else {
            links.remove(pid)
            for (id in pickedIds) {
                select(id, true)
            }
            for (id in previousIds - pickedIds) {
                select(id, false)
            }
        }
    }

    fun has(i: Int): Boolean = versions and (1 shl i) != 0
    fun wt(id: String): Int = weights[id] ?: 100
    fun key(t: Track): String = if (has(6)) t.key else t.id
    fun remember(t: Track) {
        if (albumMode!=0 && valid(t.albumId)) {
            recentAlbums.remove(t.albumId)
            recentAlbums.add(t.albumId)
            while (recentAlbums.size>60) recentAlbums.removeAt(0)
        }
        val k = key(t)
        recent.remove(k)
        recent.add(k)
        while (recent.size > 800) recent.removeAt(0)
    }
}

internal val liveRegex = Regex("""(?i)(?:\blive (?:at|in|from|version|ver)|[（(\[]live\b|\blive$|现场版|現場版|演唱会版|ライブ版)""")
internal val remixRegex = Regex("""(?i)(\bremix\b|混音版|重混版|club mix)""")
internal val instRegex = Regex("""(?i)(instrumental|karaoke|off vocal|伴奏|纯音乐|純音樂|カラオケ)""")
internal val featRegex = Regex("""(?i)\s*[\[(（]?\s*(?:\bfeat\.?|\bft\.?|\bfeaturing)\s+""")
private val jointRegex = Regex("""\s+(?:&|×|x|and)\s+|[,，、]""")
private val PROTECTED_BAND_NAMES = setOf(
    "king & prince",
    "simon & garfunkel",
    "mumford & sons",
    "above & beyond",
    "of monsters and men",
    "hall & oates",
    "chage & aska",
    "earth, wind & fire",
    "florence + the machine",
    "belle and sebastian",
    "tegan and sara",
    "brooks & dunn",
    "daryl hall & john oates",
)

internal fun mainNames(name: String, knownSoloArtist: String = ""): List<String> {
    val head = norm(name).split(featRegex, limit = 2)[0]
    val known = norm(knownSoloArtist)
    if (head.isEmpty()) return emptyList()
    if (head in PROTECTED_BAND_NAMES || (known.isNotEmpty() && head == known)) {
        return listOf(head)
    }
    return head.split(jointRegex).map(::norm).filter { it.isNotEmpty() }
}

internal fun Group.accept(t: Track, owner: Artist, banned: Set<String>, names: Set<String>): Boolean {
    if (!valid(t.id) || t.aid in banned || owner.id in banned) return false
    val main = mainNames(t.name, owner.name)
    if (main.any { it in names } || norm(t.name) in names) return false
    val guest = (t.name + " " + t.title).split(featRegex, limit = 2).getOrNull(1)?.trimEnd(')', ']', '）').orEmpty()
    val own = norm(owner.name)
    val primary = t.aid == owner.id || ((!valid(t.aid) || !valid(owner.id) || main.size > 1) && own in main)
    if (!primary && (!has(2) || own !in mainNames(guest))) return false
    if (primary && main.size > 1 && !has(1)) return false
    val label = t.title + " " + t.album
    val l = liveRegex.containsMatchIn(t.title) || liveRegex.containsMatchIn(t.album)
    val r = remixRegex.containsMatchIn(label)
    val i = instRegex.containsMatchIn(label)
    return (!l || has(3)) && (!r || has(4)) && (!i || has(5)) && (has(0) || l || r || i)
}

internal data class FamiliarityContext(
    val libraryIds: Set<String> = emptySet(),
    val libraryKeys: Set<String> = emptySet(),
    val playlistIds: Set<String> = emptySet(),
    val playlistKeys: Set<String> = emptySet(),
    val heardIds: Set<String> = emptySet(),
    val heardKeys: Set<String> = emptySet(),
    val heardCountsById: Map<String, Long> = emptyMap(),
    val heardCountsByKey: Map<String, Long> = emptyMap(),
    val localRecorderSize: Int = 0,
    val lastTimes: Map<String,Long> = emptyMap(),
    val recentCutoff: String = java.time.LocalDate.now().minusDays(180).toString(),
    val forgottenBefore: Long = System.currentTimeMillis()-90L*86400000L,
    val preferences: Map<String,Int> = emptyMap(),
) {
    fun isInLibrary(t: Track): Boolean =
        t.inLibrary || t.id in libraryIds || (t.canonicalKey.isNotEmpty() && t.canonicalKey in libraryKeys)

    fun isInLinkedPlaylist(t: Track): Boolean =
        t.id in playlistIds || (t.canonicalKey.isNotEmpty() && t.canonicalKey in playlistKeys)

    fun hasLinkedPlaylistScope(): Boolean = playlistIds.isNotEmpty() || playlistKeys.isNotEmpty()

    fun effectivePlays(t: Track): Long {
        val localCount = max(
            heardCountsById[t.id] ?: 0L,
            if (t.canonicalKey.isNotEmpty()) heardCountsByKey[t.canonicalKey] ?: 0L else 0L,
        )
        val base = max(t.plays, localCount)
        if (base > 0L) return base
        val signaled = t.lastPlayed > 0L ||
            t.likeState > 0 ||
            t.id in heardIds ||
            (t.canonicalKey.isNotEmpty() && t.canonicalKey in heardKeys)
        return if (signaled) 1L else 0L
    }

    fun isHeard(t: Track): Boolean = effectivePlays(t) > 0L

    fun isUnfamiliar(t: Track, g: Group): Boolean = when (g.freshMode) {
        FreshMode.UNHEARD -> !isHeard(t)
        FreshMode.OUTSIDE_LIBRARY -> !isInLibrary(t)
        FreshMode.OUTSIDE_PLAYLIST -> if (hasLinkedPlaylistScope()) !isInLinkedPlaylist(t) else !isInLibrary(t)
    }

    fun familiarityWeight(t: Track): Double {
        val plays = effectivePlays(t)
        val base = 1.0 + ln(1.0 + plays.toDouble()) * 1.45
        val likeBoost = when {
            t.likeState > 0 -> 1.85
            t.likeState < 0 -> 0.12
            else -> 1.0
        }
        val libBoost = if (isInLibrary(t)) 1.15 else 1.0
        return (base * likeBoost * libBoost).coerceAtLeast(0.05)
    }

    fun explorationWeight(t: Track, mode: FreshMode): Double {
        val likePenalty = if (t.likeState < 0) 0.10 else 1.0
        val outOfLibBoost = if (mode == FreshMode.UNHEARD && !isInLibrary(t)) 1.40 else 1.0
        return (likePenalty * outOfLibBoost).coerceAtLeast(0.05)
    }
}

internal data class PoolFamiliarityStats(
    val familiarCount: Int,
    val unfamiliarCount: Int,
    val hasLinkedPlaylistScope: Boolean,
    val localRecorderSize: Int,
)

internal fun computePoolFamiliarityStats(
    g: Group,
    pools: Map<String, List<Track>>,
    ctx: FamiliarityContext,
): PoolFamiliarityStats {
    val all = pools.values.flatten().distinctBy(g::key)
    var unfamiliar = 0
    for (t in all) {
        if (ctx.isUnfamiliar(t, g)) unfamiliar++
    }
    return PoolFamiliarityStats(
        familiarCount = (all.size - unfamiliar).coerceAtLeast(0),
        unfamiliarCount = unfamiliar,
        hasLinkedPlaylistScope = ctx.hasLinkedPlaylistScope(),
        localRecorderSize = ctx.localRecorderSize,
    )
}

// Smooth weighted round-robin with adaptive per-artist recency window and true familiarity weighting.
internal class Scheduler(val random: Random = Random.Default) {
    private val quota = ExplorationQuota(random)
    private val debt = mutableMapOf<String, Long>()
    private var prev = ""

    private fun pickWeighted(pool: List<Track>, weightOf: (Track) -> Double): Track {
        if (pool.size == 1) return pool[0]
        var sum = 0.0
        val weights = DoubleArray(pool.size)
        for (i in pool.indices) {
            val w = weightOf(pool[i]).coerceAtLeast(0.01)
            weights[i] = w
            sum += w
        }
        if (sum <= 0.0 || !sum.isFinite()) return pool.random(random)
        var r = random.nextDouble() * sum
        for (i in pool.indices) {
            r -= weights[i]
            if (r <= 0.0) return pool[i]
        }
        return pool.last()
    }

    fun next(
        g: Group,
        pools: Map<String, List<Track>>,
        known: Set<String>,
        queued: List<Track>,
        n: Int,
        currentTrack: Track? = null,
        familiarity: FamiliarityContext? = null,
        albumLookup: ((String)->List<Track>)? = null,
        relevance: Map<String, Double> = emptyMap(),
    ): List<Track> {
        val ctx = familiarity ?: FamiliarityContext(heardIds = known)
        val result = mutableListOf<Track>()
        val history = buildList {
            addAll(g.recent)
            if (currentTrack != null) add(g.key(currentTrack))
            addAll(queued.map(g::key))
        }.toMutableList()
        if (g.fresh >= 0 && g.freshMode == FreshMode.OUTSIDE_PLAYLIST && g.freshPlaylistId.isNotBlank() && !ctx.hasLinkedPlaylistScope()) return result
        val prefs = ctx.preferences
        fun weight(key:String):Int {
            val id=key.removePrefix(EXTRA)
            return (g.wt(id) * (prefs["a:"+id] ?: 100) / 100.0 * (relevance[key] ?: 1.0)).toInt().coerceAtLeast(1)
        }
        fun boost(t:Track)=prefs.songFactor(t)*ctx.discoveryBoost(t,g.discovery)
        val rawUnique = pools.filterKeys { prefs["a:"+it] != 0 }.mapValues { (_, ts) ->
            val allowed=if (prefs.isEmpty()) ts else ts.filter { prefs.permits(it) }
            if(g.albumMode==0) allowed.distinctBy(g::key) else allowed.distinctBy { it.id }
        }.filterValues { it.isNotEmpty() }
        // Strict boundary locking:
        // - fresh == 0 ("只听熟悉"): lock active artists & pools strictly to familiar tracks
        //   whenever at least one familiar track exists across the station, so finishing the
        //   familiar pool loops the least-recently-played familiar tracks and NEVER leaks into
        //   unfamiliar tracks.
        // - fresh == 100 ("纯探索"): symmetric strict lock on unfamiliar tracks only.
        val unique = when (g.fresh) {
            0 -> {
                val strictFamiliar = rawUnique
                    .mapValues { (_, ts) -> ts.filter { !ctx.isUnfamiliar(it, g) } }
                    .filterValues { it.isNotEmpty() }
                strictFamiliar
            }
            100 -> {
                val strictUnfamiliar = rawUnique
                    .mapValues { (_, ts) -> ts.filter { ctx.isUnfamiliar(it, g) } }
                    .filterValues { it.isNotEmpty() }
                strictUnfamiliar
            }
            else -> rawUnique
        }
        val regular=unique.keys.filterNot { it.startsWith(EXTRA) }
        val extra=unique.keys.filter { it.startsWith(EXTRA) }
        if (regular.isEmpty() || n<=0) return result
        if (g.albumMode!=0 && albumLookup!=null) return albumBatch(g,unique,ctx,currentTrack,queued,random,
            quota.choose(g.explorePct,extra.isNotEmpty()),albumLookup,relevance)
        val regularTotal = regular.sumOf { weight(it).toLong() }
        if (regularTotal <= 0) return result
        val available = unique.values.flatten().distinctBy(g::key).size
        val window = min(800, max(0, available - 1))
        val last = mutableMapOf<String, Int>()
        history.forEachIndexed { i, k -> last[k] = i }
        // Keep a recording out of a short mixed queue when this artist has alternatives.
        val recentWindow = unique.mapValues { (_, songs) -> min(20, songs.size - 1) }
        repeat(n) {
            // Never fill an exploration slot with a recent repeat just to meet the target.
            val eligibleExtra = if (quota.choose(g.explorePct,extra.isNotEmpty())) {
                extra.mapNotNull { key ->
                    val options = unique.getValue(key).filter {
                        history.size - (last[g.key(it)] ?: -10000) > 30
                    }
                    if (options.isEmpty()) null else {
                        val unplayed = options.filterNot { g.key(it) in last }
                        key to unplayed.ifEmpty { options }
                    }
                }.toMap()
            } else emptyMap()
            val bucket = if (eligibleExtra.isEmpty()) regular else eligibleExtra.keys
            val total = if (eligibleExtra.isEmpty()) regularTotal else bucket.sumOf { weight(it).toLong() }
            for (id in bucket) debt[id] = (debt[id] ?: 0L) + weight(id)
            val candidates = bucket.shuffled(random).sortedByDescending { debt.getValue(it) }
            val most = candidates.first()
            val id = if (most == prev && candidates.size > 1 && weight(most) * 2 <= total) candidates[1] else most
            val tracks = eligibleExtra[id] ?: unique.getValue(id)
            val choice = if (g.fresh < 0) {
                val gap = min(window, max(1, ((tracks.size - 1) * total / weight(id)).toInt()))
                val eligible = tracks.filter { history.size - (last[g.key(it)] ?: -10000) > gap }
                if (eligible.isEmpty()) tracks.minBy { last[g.key(it)] ?: -10000 } else if (prefs.isEmpty() && g.discovery==0) eligible.random(random) else pickWeighted(eligible) { boost(it) }
            } else {
                val (allUnfamiliar, allFamiliar) = tracks.partition { ctx.isUnfamiliar(it, g) }
                val wantUnfamiliar = when (g.fresh) {
                    0 -> false
                    100 -> true
                    else -> random.nextInt(100) < g.fresh
                }
                val subPool = if (wantUnfamiliar) {
                    allUnfamiliar.ifEmpty { allFamiliar }
                } else {
                    allFamiliar.ifEmpty { allUnfamiliar }
                }
                val otherPool = if (wantUnfamiliar) allFamiliar else allUnfamiliar
                val subGap = max(recentWindow.getValue(id), min(window, max(1, ((subPool.size - 1) * total / weight(id)).toInt())))
                val eligibleSub = subPool.filter { history.size - (last[g.key(it)] ?: -10000) > subGap }
                if (eligibleSub.isNotEmpty()) {
                    if (wantUnfamiliar && allUnfamiliar.isNotEmpty()) {
                        pickWeighted(eligibleSub) { ctx.explorationWeight(it, g.freshMode) * boost(it) }
                    } else {
                        pickWeighted(eligibleSub) { ctx.familiarityWeight(it) * boost(it) }
                    }
                } else {
                    // For strict 0% / 100%, `unique` already locked out the opposite bucket so `otherPool`
                    // is empty and we cleanly replay the least-recently-played track inside `subPool`.
                    // For mixed 1..99%, avoid spamming a tiny 1-2 song bucket inside the same short queue
                    // when fresh non-recent tracks exist in the opposite bucket.
                    val otherGap = if (otherPool.isNotEmpty()) {
                        max(recentWindow.getValue(id), min(window, max(1, ((otherPool.size - 1) * total / weight(id)).toInt())))
                    } else {
                        0
                    }
                    val eligibleOther = otherPool.filter { history.size - (last[g.key(it)] ?: -10000) > otherGap }
                    if (eligibleOther.isNotEmpty()) {
                        if (wantUnfamiliar) {
                            pickWeighted(eligibleOther) { ctx.familiarityWeight(it) * boost(it) }
                        } else {
                            pickWeighted(eligibleOther) { ctx.explorationWeight(it, g.freshMode) * boost(it) }
                        }
                    } else {
                        tracks.minBy { last[g.key(it)] ?: -10000 }
                    }
                }
            }
            result += choice
            last[g.key(choice)] = history.size
            history += g.key(choice)
            debt[id] = debt.getValue(id) - total
            prev = id
        }
        return result
    }
}

internal fun filterStationRows(
    g: Group,
    rows: List<Pair<String, Triple<Artist, List<Track>, List<Track>>>>,
    ids: Set<String>,
    names: Set<String>,
    startup: Boolean,
): Map<String,List<Track>> = buildMap {
    // On a large station sample a different first set for every launch.
    // Full membership is restored for subsequent fills. For strict modes
    // inspect every artist so a rare matching track cannot be missed.
    val shortList = startup && g.fresh != 0 && g.fresh != 100 && rows.size > 32
    for ((key, data) in if (shortList) rows.shuffled() else rows) {
        if (shortList && size >= 32) break
        val (owner, local, online) = data
        val ok = mergeTrackPools(local, online).filter { g.accept(it, owner, ids, names) }
        if (ok.isNotEmpty()) put(key, ok)
    }
}
