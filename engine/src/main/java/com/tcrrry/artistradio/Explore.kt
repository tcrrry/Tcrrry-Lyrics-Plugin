package com.tcrrry.artistradio

import kotlin.random.Random

internal val discoveryNames=listOf("常规轮换","深挖冷门","近期发行","久违作品","合作曲")
internal val albumModes=listOf("按单曲轮换","整张按序连播","整张随机连播")
internal const val EXTRA="related:"
private val suffix=Regex("""(?i)\s*(?:[-–—]\s*|[\[(（])(?:live\b|remix\b|instrumental\b|acoustic\b|off vocal|karaoke|现场版|伴奏|混音版|不插电|ライブ版|[^\])）]*\bremix\b).*""")
internal fun Track.family() = "f:"+aid+":"+cleanTrackTitle(title).replace(suffix,"").trim()
internal fun Track.version():String = when {
    instRegex.containsMatchIn(title) -> "伴奏"
    liveRegex.containsMatchIn(title+" "+album) || liveRegex.containsMatchIn(title) -> "现场"
    remixRegex.containsMatchIn(title+" "+album) -> "混音"
    title.contains("acoustic",true) || title.contains("不插电") -> "不插电"
    else -> "常规"
}
internal fun Track.duet()=mainNames(name).size>1 || featRegex.containsMatchIn(title+" "+name)
internal fun FamiliarityContext.lastTime(t:Track)=maxOf(t.lastPlayed,lastTimes[t.id]?:0L,lastTimes[t.canonicalKey]?:0L)
internal fun FamiliarityContext.discoveryBoost(t:Track,mode:Int):Double = when(mode) {
    1 -> if (!isHeard(t)) 4.0 else 1.0/(1.0+effectivePlays(t).coerceAtMost(10))
    2 -> if(t.release.isNotEmpty() && t.release>=recentCutoff) 6.0 else 1.0
    3 -> if(lastTime(t) in 1..forgottenBefore) 6.0 else 1.0
    4 -> if(t.duet()) 5.0 else 1.0
    else -> 1.0
}

internal data class StationPool(
    val tracks: Map<String, List<Track>>,
    val relevance: Map<String, Double> = emptyMap(),
)

// Give each artist one vote, so a huge discography cannot determine the whole genre profile.
internal fun extensionPool(
    g: Group, seeds: Set<String>, base: Map<String, List<Track>>, lists: List<List<Track>>,
    library: List<Track>, blocked: Set<String>, names: Set<String>, prefs: Map<String,Int> = emptyMap(),
): StationPool {
    if (g.explorePct == 0 || base.isEmpty()) return StationPool(emptyMap())
    val genres = base.values.mapNotNull { songs ->
        songs.map { norm(it.genre) }.filter(String::isNotBlank).groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key
    }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3).map { it.key }.toSet()
    val excluded = seeds + blocked + g.removed + g.members() + g.blocked
    val disliked = library.asSequence().filter { it.likeState < 0 }.map { it.id }.toHashSet()
    val rows = mutableMapOf<String, MutableList<Track>>()
    val shared = mutableMapOf<String, Double>()
    val partners = base.values.asSequence().flatten().filter { it.duet() }.flatMap {
        mainNames(it.name) + featRegex.find(it.title)?.let { match ->
            mainNames(it.title.substring(match.range.last+1).trimEnd(')',']','）'))
        }.orEmpty()
    }.toSet()
    val collaborators = mutableSetOf<String>()
    fun collect(t: Track): Boolean {
        if (t.aid in excluded || !valid(t.aid) || !valid(t.id) || t.name.isBlank()) return false
        if (genres.isNotEmpty() && norm(t.genre) !in genres) return false
        if (t.likeState < 0 || t.id in disliked || !prefs.permits(t)) return false
        if (mainNames(t.name).any { it in names } || !g.accept(t, Artist(t.aid,t.name),blocked,names)) return false
        rows.getOrPut(t.aid) { mutableListOf() }.add(t)
        if (norm(t.name) in partners) collaborators.add(t.aid)
        return true
    }
    for (list in lists) {
        val ids = list.map { it.aid }.toSet()
        val overlap = ids.count { it in seeds }
        if (overlap == 0) continue
        val seen = mutableSetOf<String>()
        for (t in list) if (collect(t) && seen.add(t.aid)) {
            shared[t.aid] = (shared[t.aid] ?: 0.0) + overlap.toDouble()/ids.size
        }
    }
    for (t in library) {
        if (t.aid in shared || norm(t.name) in partners || norm(t.genre) in genres) collect(t)
    }
    val scores = mutableMapOf<String,Double>()
    for ((id,songs) in rows) {
        val overlap = shared[id] ?: 0.0
        val partner = id in collaborators
        // One vague or missing genre and a single broad playlist are not evidence of a match.
        if (genres.isEmpty() && !partner && overlap < 1.0) continue
        if (!partner && overlap == 0.0 && songs.none { norm(it.genre) !in setOf("pop","music","流行","音乐","anime","动画") }) continue
        val common = if (overlap > 0) 0.5 + kotlin.math.sqrt(overlap.coerceAtMost(4.0)) else 0.0
        scores[EXTRA+id] = 0.5 + common + (if (partner) 1.5 else 0.0)
    }
    val best = scores.entries.sortedByDescending { it.value }.take(24)
    return StationPool(best.associate { (key,_) ->
        key to rows.getValue(key.removePrefix(EXTRA)).distinctBy { it.id }
    }, best.associate { it.key to it.value })
}

internal class ExplorationQuota(private val random: Random) {
    private var credit = 0
    private var threshold = 100
    fun choose(percent: Int, available: Boolean): Boolean {
        if (!available || percent <= 0) return false
        credit += percent
        if (credit < threshold) return false
        credit -= 100
        // Advance a slot by at most 35 points; preserve the requested long-run share.
        threshold = random.nextInt(65, 101)
        return true
    }
}

// A batch ends at the album boundary even when that exceeds the normal 20-song refill size.
internal fun albumBatch(g:Group,filtered:Map<String,List<Track>>,ctx:FamiliarityContext,
                        current:Track?,queued:List<Track>,random:Random,explore:Boolean,
                        resolve:(String)->List<Track>, relevance:Map<String,Double>):List<Track> {
    val avoid=(queued+listOfNotNull(current)).map { it.albumId }.toSet()
    val queuedKeys=queued.map(g::key).toSet()
    val recent=g.recentAlbums.withIndex().associate { it.value to it.index }
    val pools=filtered.mapValues { (_,songs)-> songs.filter { valid(it.albumId) }.groupBy { it.albumId } }
        .filterValues { it.isNotEmpty() }
    fun tryKind(extra:Boolean):List<Track> {
        val candidates=pools.filterKeys { it.startsWith(EXTRA)==extra }.flatMap { (key,albums)->
            val aid=key.removePrefix(EXTRA)
            albums.map { (id,songs)->
                val w=(relevance[key] ?: 1.0)*g.wt(aid)*(ctx.preferences["a:"+aid]?:100)/100.0*
                    songs.map { ctx.discoveryBoost(it,g.discovery)*ctx.preferences.songFactor(it) }.average()/albums.size
                Triple(id,songs,-kotlin.math.ln(random.nextDouble().coerceAtLeast(1e-9))/w.coerceAtLeast(0.01))
            }
        }.sortedWith(compareBy({ it.first in avoid },{ recent[it.first]?:-1 },{ it.third })).distinctBy { it.first }
        for ((id,songs) in candidates.filterNot { (it.first in avoid && queued.isNotEmpty()) || (extra && (it.first in avoid || it.first in g.recentAlbums.takeLast(10))) }.take(3)) {
            val full=resolve(id)
            val ids=songs.map { it.aid }.toSet()
            val tracks=full.filter { t ->
                t.albumId==id && t.aid in ids && valid(t.id) && ctx.preferences.permits(t) &&
                    g.key(t) !in queuedKeys && when(g.fresh) {
                        0 -> !ctx.isUnfamiliar(t,g)
                        100 -> ctx.isUnfamiliar(t,g)
                        else -> true
                    }
            }.distinctBy(g::key).sortedWith(compareBy({it.disc},{it.number}))
            if (tracks.isNotEmpty()) return if(g.albumMode==2) tracks.shuffled(random) else tracks
        }
        return emptyList()
    }
    return if(explore) tryKind(true).ifEmpty { tryKind(false) } else tryKind(false)
}
