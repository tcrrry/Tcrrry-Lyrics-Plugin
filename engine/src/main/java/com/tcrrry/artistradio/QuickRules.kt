package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class Preference(
    val target: String,
    val label: String,
    val percent: Int,
    val until: Long,
    val station: String,
) {
    fun active(now: Long): Boolean = until == 0L || until > now
    fun json(): JSONArray = JSONArray(listOf(target, label, percent, until, station))
}

internal fun Track.albumKey(): String = when {
    valid(albumId) -> "b:$albumId"
    album.isNotBlank() -> "n:$aid:" + norm(album)
    else -> ""
}

internal class QuickSettings(j: JSONObject? = null, now: Long = System.currentTimeMillis()) {
    @Volatile var native: Boolean = j?.optBoolean("native") == true
    @Volatile var rules: List<Preference> = j?.optJSONArray("rules")?.let { arr ->
        List(arr.length()) { arr.optJSONArray(it) }.mapNotNull { a ->
            a ?: return@mapNotNull null
            Preference(
                target = a.optString(0),
                label = a.optString(1),
                percent = a.optInt(2, 100),
                until = a.optLong(3),
                station = a.optString(4),
            ).takeIf { it.target.isNotBlank() && it.percent in 0..500 && it.active(now) }
        }
    }.orEmpty()
    val pins: MutableList<String> = j?.optJSONArray("pins")?.strings()?.filter { it in shortcuts }?.take(4)
        ?.takeIf { it.size == 4 }?.toMutableList()
        ?: shortcuts.keys.take(4).toMutableList()
    var count: Int = j?.optInt("count", 10)?.takeIf { it in listOf(5,10,20,30) } ?: 10
    var days: Int = j?.optInt("days", 7)?.coerceIn(1, 365) ?: 7
    var position = j?.optInt("position", if (j.optBoolean("tail")) 1 else 0)?.coerceIn(0,2) ?: 0
    // Legacy 0 meant shuffled tracks, never silently migrate it to a station launch.
    var source = j?.optInt("source")?.takeIf { it in 1..3 } ?: 1
    var similarCount = j?.optInt("similarCount", 5)?.takeIf { it in extensionSizes } ?: 5
    var excludeSongArtist=j?.optBoolean("excludeSongArtist",false) ?: false
    var excludeSimilarArtist=j?.optBoolean("excludeSimilarArtist",true) ?: true
    var similarCleanVersions=j?.optBoolean("similarCleanVersions",true) ?: true
    var similarArtist = j?.optBoolean("similarArtist")==true
    var endless = j?.optBoolean("endless") == true
    var preferArtist = j?.optBoolean("preferArtist",true) ?: true
    var frequency = j?.optInt("frequency",150)?.takeIf { it in listOf(125,150,200,300,500) } ?: 150
    var liquidSettings = j?.optBoolean("liquidSettings",true) ?: true
    var stationOnly = j?.optBoolean("stationOnly") == true
    var reduceMode=j?.optBoolean("reduceMode")==true
    var negativeArtist=j?.optBoolean("negativeArtist")==true
    var reduction=j?.optInt("reduction")?.takeIf { it in listOf(10,25,50,75) } ?: 50
    var permanent = j?.optBoolean("permanent") == true

    fun json(now: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("native", native)
        .put("pins", JSONArray(pins))
        .put("count", count)
        .put("excludeSongArtist",excludeSongArtist).put("excludeSimilarArtist",excludeSimilarArtist).put("similarCleanVersions",similarCleanVersions)
        .put("similarCount",similarCount).put("similarArtist",similarArtist).put("position",position).put("tail",position==1).put("source",source).put("endless",endless)
        .put("preferArtist",preferArtist).put("frequency",frequency).put("liquidSettings",liquidSettings).put("stationOnly",stationOnly).put("permanent",permanent)
        .put("days", days).put("reduceMode",reduceMode).put("negativeArtist",negativeArtist).put("reduction",reduction)
        .put("rules", JSONArray(rules.filter { it.active(now) }.map { it.json() }))

    /**
     * Separates orthogonal rule slots per `(station, target)`:
     * 1. Long-term multiplier (`until == 0L && percent > 0`): replaces only prior long-term multiplier,
     *    never deletes active timed rest (`until > 0L`) and never accidentally lifts permanent block (`percent == 0 && until == 0L`).
     * 2. Timed rest (`until > 0L`): replaces only prior timed rest, preserving long-term multiplier so it
     *    automatically resumes once rest expires or is manually cleared.
     * 3. Permanent block (`until == 0L && percent == 0`): replaces prior block/timed rest in that scope.
     */
    fun set(p: Preference, now: Long = System.currentTimeMillis()) {
        val active = rules.filter { it.active(now) }
        val filtered = active.filterNot { existing ->
            if (existing.station != p.station || existing.target != p.target) return@filterNot false
            when {
                p.until > 0L -> existing.until > 0L
                p.percent == 0 -> existing.percent == 0
                else -> existing.until == 0L && existing.percent > 0
            }
        }
        rules = filtered + listOfNotNull(p.takeUnless { it.percent == 100 && it.until == 0L })
    }

    fun activeRules(now: Long = System.currentTimeMillis()): List<Preference> =
        rules.filter { it.active(now) }

    fun hasGlobalRule(target: String, now: Long = System.currentTimeMillis()): Boolean =
        rules.any { it.active(now) && it.station.isEmpty() && it.target == target }

    fun hasActiveRestriction(target: String, station: String, now: Long = System.currentTimeMillis()): Boolean =
        rules.any { it.active(now) && it.target == target && it.percent == 0 && (it.station.isEmpty() || it.station == station) }

    fun snapshot(station: String, now: Long = System.currentTimeMillis()): Map<String, Int> {
        val result = mutableMapOf<String, Int>()
        val relevant = rules.filter { it.active(now) && (it.station.isEmpty() || it.station == station) }
        // Apply multipliers first (global -> station), then hard/timed zero-restrictions always win.
        for (r in relevant.filter { it.percent > 0 }.sortedBy { it.station.isNotEmpty() }) {
            result[r.target] = r.percent
        }
        for (r in relevant.filter { it.percent == 0 }) {
            result[r.target] = 0
        }
        return result
    }

    /**
     * Mirrors artist rules across local-vs-resolved artist ID aliases (e.g. `"n:yoasobi"` <-> `"1490256993"`),
     * ensuring hard restrictions (`0`) always win over any multiplier on the opposite alias.
     */
    fun snapshotWithAliases(
        station: String,
        aliases: Map<String, String>,
        now: Long = System.currentTimeMillis(),
    ): Map<String, Int> {
        val base = snapshot(station, now)
        if (base.isEmpty() || aliases.isEmpty()) return base
        val merged = base.toMutableMap()
        for ((localId, resolvedId) in aliases) {
            if (localId == resolvedId) continue
            val lk = "a:$localId"
            val rk = "a:$resolvedId"
            val lv = merged[lk]
            val rv = merged[rk]
            when {
                lv == 0 || rv == 0 -> {
                    merged[lk] = 0
                    merged[rk] = 0
                }
                lv != null && rv == null -> merged[rk] = lv
                rv != null && lv == null -> merged[lk] = rv
            }
        }
        return merged
    }

    companion object {
        val shortcuts: LinkedHashMap<String, String> = linkedMapOf(
            "focus" to "只听歌手",
            "album" to "专辑其余",
            "top" to "热门歌曲",
            "rest" to "歌曲休息",
            "deep" to "未听作品",
            "like" to "歌曲多播",
            "less" to "歌曲少播",
            "mute" to "歌手休息",
            "add" to "加入电台",
            "mix" to "专辑乱序",
        )

        val shortcutIcons: Map<String, String> = mapOf(
            "focus" to "♪",
            "album" to "◎",
            "top" to "★",
            "rest" to "☾",
            "deep" to "✦",
            "like" to "♡",
            "less" to "↓",
            "mute" to "⊘",
            "add" to "＋",
            "mix" to "⇄",
        )
    }
}

internal fun formatQuickMult(percent: Int): String {
    val value = percent / 100.0
    val formatted = when {
        percent % 100 == 0 -> "${percent / 100}"
        percent % 10 == 0 -> String.format(Locale.US, "%.1f", value)
        else -> String.format(Locale.US, "%.2f", value)
    }
    return "${formatted}×"
}

internal fun Map<String, Int>.songFactor(t: Track): Double {
    val songPct = get("s:" + t.id) ?: 100
    if (keys.any { it.startsWith("f:") } && get(t.family())==0) return 0.0
    val albumPct = get(t.albumKey())
        ?: (if (t.album.isNotBlank()) get("n:" + t.aid + ":" + norm(t.album)) else null)
        ?: 100
    return songPct * albumPct / 10000.0
}

internal fun Map<String, Int>.permits(t: Track): Boolean =
    get("a:" + t.aid) != 0 && songFactor(t) > 0.0

internal fun shouldSilence(
    native: Boolean,
    live: Boolean,
    continuous: Boolean,
    station: String,
    manual: Boolean,
): Boolean = native && !live && !manual && (continuous || station.startsWith("ra.") || station.startsWith("st."))

// Related artists are explicit suggestions from co-occurring playlist credits, never automatic additions.
internal fun relatedArtists(
    seed: String,
    playlists: List<List<Track>>,
    banned: Set<String>,
): List<Pair<Artist, Int>> {
    val scores = mutableMapOf<String, Int>()
    val known = mutableMapOf<String, Artist>()
    for (tracks in playlists) {
        if (tracks.none { it.aid == seed }) continue
        for (t in tracks.distinctBy { it.aid }) {
            if (t.aid == seed || t.aid in banned || !valid(t.aid) || t.name.isBlank()) continue
            known[t.aid] = Artist(t.aid, t.name, t.art, example = t.id)
            scores[t.aid] = (scores[t.aid] ?: 0) + 1
        }
    }
    return scores.entries.sortedByDescending { it.value }.take(12).map { known.getValue(it.key) to it.value }
}

internal val extensionSizes = listOf(5, 10, 20, 30, 0)

internal fun extensionSeeds(id:String,shelf:ArtistShelf,artist:Boolean,cached:String?):List<String> = buildList {
    if(artist) {
        if(shelf.station.startsWith("ra.")) add(shelf.station)
        return@buildList
    }
    if(songSeed(id)) add(id)
    if(cached!=null && cached.startsWith("ra.")) add(cached)
}.distinct()

internal fun relatedCandidate(t:Track,seed:Track,aid:String,excludeArtist:Boolean):Boolean {
    if(!valid(t.id) || t.id==seed.id || t.key==seed.key || t.likeState<0) return false
    if(!excludeArtist) return true
    return valid(t.aid) && t.aid!=aid && t.aid!=seed.aid &&
        mainNames(t.name).none { it in mainNames(seed.name) }
}

internal fun quickBatch(
    rows: List<Track>,
    excluded: Set<String>,
    count: Int,
    rules: Map<String, Int>,
): List<Track> = rows.asSequence()
    .filter { valid(it.id) && it.id !in excluded && rules.permits(it) }
    .distinctBy { it.key }
    .take(count)
    .toList()

/**
 * Hydrates raw TopSongs entries with full iTunes lookup metadata (real `album`, `albumId`,
 * real collaborator `name`, `art`) while strictly preserving Apple Music's TopSongs chart order.
 */
internal fun hydrateTopTracks(ranked: List<Track>, lookedUp: List<Track>): List<Track> {
    if (ranked.isEmpty() || lookedUp.isEmpty()) return ranked
    val byId = lookedUp.associateBy { it.id }
    return ranked.map { raw ->
        val full = byId[raw.id] ?: return@map raw
        full.copy(
            title = full.title.ifBlank { raw.title },
            name = full.name.ifBlank { raw.name },
            aid = full.aid.ifBlank { raw.aid },
            art = full.art.ifBlank { raw.art },
        )
    }
}

internal fun topTracks(html: String, artist: Artist): List<Track> {
    val marker = "id=\"serialized-server-data\""
    if (!html.contains(marker)) return emptyList()
    val rawJson = html.substringAfter(marker).substringAfter('>').substringBefore("</script>").trim()
    if (rawJson.isEmpty()) return emptyList()
    val rootData = runCatching {
        if (rawJson.startsWith("[")) {
            JSONArray(rawJson)
        } else {
            JSONObject(rawJson).optJSONArray("data")
        }
    }.getOrNull() ?: return emptyList()
    val sections = rootData.optJSONObject(0)?.optJSONObject("data")?.optJSONArray("sections") ?: return emptyList()
    for (i in 0 until sections.length()) {
        val shelf = sections.optJSONObject(i) ?: continue
        val id = shelf.optString("id")
        if (!id.startsWith("artists_" + artist.id + "_") || !id.contains("TopSongs")) continue
        val items = shelf.optJSONArray("items") ?: continue
        val tracks = items.optJSONObject(0)?.optJSONArray("tracks") ?: items
        return List(tracks.length()) { tracks.optJSONObject(it) }.mapNotNull { obj ->
            obj ?: return@mapNotNull null
            val tid = obj.optString("id")
            val title = obj.optString("title")
            if (valid(tid) && title.isNotBlank()) Track(tid, title, artist.id, artist.name) else null
        }
    }
    return emptyList()
}
