package com.tcrrry.artistradio

import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration

private val singleTag=Regex("""(?i)(?:^|\s[-–—]\s*|[（(\[])\s*(single|单曲|單曲|シングル)\s*[)）\]]?$""")
private val epTag=Regex("""(?i)(?:^|\s[-–—]\s*|[（(\[])\s*EP\s*[)）\]]?$""")

internal fun eligibleAlbumTracks(seed:Track, tracks:List<Track>, durationMs:Long):List<Track> {
    val current=tracks.firstOrNull { it.id==seed.id } ?: return emptyList()
    val name=current.album.trim()
    if(name.isEmpty() || singleTag.containsMatchIn(name)) return emptyList()
    val rows=tracks.filter { valid(it.id) && it.albumId==current.albumId }.distinctBy { it.id }
    if(!epTag.containsMatchIn(name) && rows.size<4 && durationMs<=30*60000L) return emptyList()
    if(rows.map(::workFamilyKey).distinct().size<2) return emptyList()
    return rows.filter { it.id!=seed.id }.sortedWith(compareBy({it.disc},{it.number}))
}

internal fun profileArtists(entity:Any):Pair<String,List<Artist>>? {
    if(value(entity,"getType")!="artists" && entity.javaClass.simpleName!="Artist") return null
    val id=value(entity,"getId").takeIf(::valid) ?: return null
    val views=call(entity,"getViews") as? Map<*,*> ?: return null
    val data=call(views["similar-artists"],"getEntities") as? Array<*> ?: return null
    val artists=data.mapNotNull { row ->
        val aid=value(row,"getId")
        val name=value(row,"getTitle")
        if(valid(aid) && aid!=id && name.isNotBlank()) Artist(aid,name) else null
    }.distinctBy { it.id }
    return if(artists.isEmpty()) null else id to artists
}

internal fun ArtistRadio.observeProfiles(reg:MutableList<PluginRegistration>) {
    val cls=host.hostClassLoader.loadClass("com.apple.android.music.profiles.BaseProfileEpoxyController")
    val method=cls.declaredMethods.single { it.name=="buildModels" &&
        it.parameterTypes.firstOrNull()?.name=="com.apple.android.music.mediaapi.models.MediaEntity" }
    reg+=host.hooks.observe(method,object:PluginObserver {
        override fun after(c:PluginObservation) {
            if(stopped) return
            val gen=accountGeneration
            val entity=c.arguments?.firstOrNull() ?: return
            val pair=runCatching { profileArtists(entity) }.getOrNull() ?: return
            main.post {
                if(!stopped && gen==accountGeneration && amExploreStore.shouldRenewProfileSimilar(pair.first,pair.second)) {
                    amExploreStore.recordProfileSimilar(pair.first,pair.second)
                    saveAmExploreCache()
                }
            }
        }
    })
    amExploreStore.profileHookAttached=true
}

internal fun exploreTarget(percent:Int) = if(percent<=0) 0 else 12+percent.coerceAtMost(80)/2

internal fun availableCount(pool:StationPool,g:Group,ctx:FamiliarityContext,queued:Set<String>):Int {
    val recent=g.recent.takeLast(30).toSet()
    val seen=SimilarDedupIndex()
    var count=0
    for(t in pool.tracks.values.flatten()) {
        if(t.id in queued || g.key(t) in recent || seen.contains(t,g.has(6))) continue
        if(g.albumMode!=0 && (!valid(t.albumId) || t.albumId in g.recentAlbums.takeLast(10))) continue
        if(g.fresh==100 && !ctx.isUnfamiliar(t,g) || g.fresh==0 && ctx.isUnfamiliar(t,g)) continue
        seen.add(t)
        count++
    }
    return count
}
