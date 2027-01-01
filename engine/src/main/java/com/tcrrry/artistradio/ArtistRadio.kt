package com.tcrrry.artistradio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.amenhancer.plugin.api.AmppPlugin
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginRegistration
import dev.amenhancer.plugin.api.PluginSettingsSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class ArtistRadio : AmppPlugin() {
    internal val main = Handler(Looper.getMainLooper())
    internal val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ArtistFM-Lib").apply { isDaemon = true } }
    internal val net = Executors.newFixedThreadPool(3) { r -> Thread(r, "ArtistFM-Net").apply { isDaemon = true } }
    internal val portraitNet = Executors.newFixedThreadPool(2) { r -> Thread(r, "ArtistFM-Portrait").apply { isDaemon = true } }
    internal val playlistNet = Executors.newFixedThreadPool(2) { r -> Thread(r, "ArtistFM-Playlist").apply { isDaemon = true } }
    internal val similarNet = Executors.newSingleThreadExecutor { r -> Thread(r, "ArtistFM-Similar").apply { isDaemon = true } }
    internal val exploreNet = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ArtistFM-AmExplore").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    internal val io = Executors.newSingleThreadExecutor { r -> Thread(r, "ArtistFM-IO").apply { isDaemon = true } }

    internal lateinit var host: PluginContext
    internal lateinit var catalog: Catalog
    internal lateinit var library: Library
    internal lateinit var player: Player
    internal val art = ArtManager()

    private var home: Home? = null
    private val hooks = mutableListOf<PluginRegistration>()
    internal var refresh: (() -> Unit)? = null
    internal var onPortraitUpdated: (() -> Unit)? = null
    internal var onPlaylistUpdated: (() -> Unit)? = null
    internal var onHeardUpdated: (() -> Unit)? = null
    internal var onCatalogUpdated: (() -> Unit)? = null
    internal var onQuickUpdated: (() -> Unit)? = null

    internal val groups = mutableListOf<Group>()
    internal val people = linkedMapOf<String, Artist>()
    @Volatile internal var quick = QuickSettings()
    internal val global = linkedSetOf<String>()
    @Volatile private var globalBlockSnapshotIds: Set<String> = emptySet()
    @Volatile private var globalBlockSnapshotNames: Set<String> = emptySet()
    internal val songs = ConcurrentHashMap<String, List<Track>>()
    internal val remote = ConcurrentHashMap<String, List<Track>>()
    internal var playlists = listOf<Playlist>()
    internal var amPlaylistSortLabel = "默认"
    internal var lib = listOf<Track>()
    internal val lists = linkedMapOf<String, List<Track>>()
    internal val played = linkedMapOf<String, Long>()
    internal val heardStore = HeardStore()
    internal val amExploreStore = AmExploreStore()
    @Volatile internal var lastAmExploreMeta: Map<String, AmExploreMeta> = emptyMap()
    internal var grid = false
    internal var sort = 0
    internal var playlistSort = PlaylistSortMode.FOLLOW_AM
    internal var cacheTtlDays = 7
    internal var loading = false
    internal var status = "等待读取资料库"
    @Volatile internal var stopped = false
    internal val selection = Executors.newSingleThreadExecutor { r -> Thread(r, "ArtistFM-Selection").apply { isDaemon = true } }
    private val diskReader = Executors.newSingleThreadExecutor { r -> Thread(r, "ArtistFM-Disk").apply { isDaemon = true } }
    internal var accountScope = "default"
    @Volatile internal var accountGeneration = 0L

    internal val resolved = ConcurrentHashMap<String, String>()
    private val fetching = ConcurrentHashMap.newKeySet<String>()
    private val deepPending = ConcurrentHashMap.newKeySet<String>()
    private val expanded = ConcurrentHashMap.newKeySet<String>()
    private val deepCached = ConcurrentHashMap.newKeySet<String>()
    private val catalogUpdatedAt = ConcurrentHashMap<String, Long>()
    private val portraitFetching = ConcurrentHashMap.newKeySet<String>()
    private val portraitTried = ConcurrentHashMap.newKeySet<String>()
    private val playlistHydrating = ConcurrentHashMap.newKeySet<String>()
    private val playlistHydrated = ConcurrentHashMap.newKeySet<String>()
    private var portraitSaveScheduled = false
    private var portraitNotifyScheduled = false
    private var playlistNotifyScheduled = false
    private var catalogNotifyScheduled = false
    private var heardSaveScheduled = false
    @Volatile private var heardDirty = false

    private fun stateFileFor(scope: String): File =
        if (scope == "default") File(host.dataDirectory, "stations.json")
        else File(host.dataDirectory, "stations_$scope.json")

    private fun heardFileFor(scope: String): File =
        if (scope == "default") File(host.dataDirectory, "heard.json")
        else File(host.dataDirectory, "heard_$scope.json")

    private fun amExploreFileFor(scope: String): File =
        if (scope == "default") File(host.cacheDirectory, "am_explore.json")
        else File(host.cacheDirectory, "am_explore_$scope.json")

    internal fun saveAmExploreCache() {
        val file = amExploreFileFor(accountScope)
        io.execute { amExploreStore.saveIfDirty(file) }
    }

    override fun onLoad(context: PluginContext) {
        require(
            context.hostVersionCode == 1635L &&
                context.hostPackageName in setOf("com.apple.android.music", "com.tcrrry.ampplyrics.coexist"),
        )
        host = context
        catalog = Catalog(File(context.cacheDirectory, "artists"))
        library = Library(context.hostClassLoader)
        player = Player(this)
        loadStateFromDisk(stateFileFor(accountScope))
        worker.execute { RadioGlassResources.prewarm(context.application) }
        context.onClose { main.post { onStop() } }
    }

    private fun loadStateFromDisk(file: File) {
        quick = QuickSettings()
        groups.clear()
        people.clear()
        global.clear()
        played.clear()
        heardStore.clear()
        heardStore.loadFromFile(heardFileFor(accountScope))
        amExploreStore.clear()
        amExploreStore.loadFromFile(amExploreFileFor(accountScope))
        lastAmExploreMeta = emptyMap()
        if (!file.exists()) return
        runCatching {
            val j = JSONObject(file.readText())
            quick = QuickSettings(j.optJSONObject("quick"))
            j.optJSONArray("groups")?.let { a -> repeat(a.length()) { groups += Group(a.getJSONObject(it)) } }
            j.optJSONArray("people")?.let { b -> repeat(b.length()) { register(Artist.read(b.getJSONArray(it))) } }
            global += j.ids("global")
            grid = j.optBoolean("grid", false)
            sort = j.optInt("sort", 0).coerceIn(0, 3)
            playlistSort = PlaylistSortMode.fromCode(j.optInt("plSort", PlaylistSortMode.FOLLOW_AM.code))
            cacheTtlDays = j.optInt("cacheDays", 7).coerceIn(0, 365)
            catalog.cacheTtlDays = cacheTtlDays
            j.optJSONObject("heard")?.let { h -> h.keys().forEach { played[it] = h.optLong(it) } }
            if (played.isNotEmpty()) heardStore.importLegacyMap(played)
        }.onFailure {
            runCatching {
                val backup = File(file.parentFile, file.name + ".corrupt.${System.currentTimeMillis()}")
                file.renameTo(backup)
            }
        }
        refreshGlobalBlockSnapshot()
    }

    internal fun refreshGlobalBlockSnapshot() {
        val ids = HashSet<String>(global.size * 2)
        val names = HashSet<String>(global.size)
        for (id in global) {
            ids += id
            resolved[id]?.let { ids += it }
            people[id]?.name?.let(::norm)?.takeIf { it.isNotEmpty() }?.let { names += it }
        }
        globalBlockSnapshotIds = ids
        globalBlockSnapshotNames = names
    }

    internal fun isGloballyBlockedTrack(t: Track): Boolean {
        val ids = globalBlockSnapshotIds
        val names = globalBlockSnapshotNames
        if (ids.isEmpty() && names.isEmpty()) return false
        if (t.aid.isNotEmpty() && t.aid in ids) return true
        val n = norm(t.name)
        if (n.isNotEmpty() && n in names) return true
        return mainNames(t.name).any { it in names }
    }

    internal fun blockedSnapshot(g: Group?): Pair<Set<String>, Set<String>> {
        val raw = if (g == null) global.toSet() else global + g.blocked
        val ids = raw + raw.mapNotNull { resolved[it] }
        val names = raw.mapNotNull { people[it]?.name?.let(::norm)?.takeIf(String::isNotEmpty) }.toSet()
        return ids to names
    }

    internal fun buildPreferencesSnapshot(stationId: String): Map<String, Int> =
        quick.snapshotWithAliases(stationId, resolved)

    internal fun buildLocalFeedbackSnapshot(): LocalFeedbackSnapshot =
        LocalFeedbackSnapshot.build(
            library = lib,
            heardLastTimes = heardStore.lastTimes(),
            heardCountsById = heardStore.countsById(),
            heardCountsByKey = heardStore.countsByKey(),
            legacyPlayed = played,
        )

    internal fun seedArtistExclusionAliases(
        artist: Artist,
        resolvedAid: String,
        seed: Track,
    ): Pair<Set<String>, Set<String>> {
        val ids = linkedSetOf<String>()
        val names = linkedSetOf<String>()
        fun addId(raw: String) {
            if (raw.isNotBlank()) ids += raw
        }
        fun addName(raw: String) {
            val n = norm(raw)
            if (n.isNotEmpty()) names += n
            mainNames(raw).forEach { if (it.isNotEmpty()) names += it }
        }
        addId(artist.id)
        addId(resolvedAid)
        addId(seed.aid)
        addName(artist.name)
        addName(seed.name)
        for ((localId, mappedId) in resolved) {
            if (localId in ids || mappedId in ids) {
                addId(localId)
                addId(mappedId)
            }
        }
        for (id in ids.toList()) {
            people[id]?.name?.let(::addName)
        }
        return ids to names
    }

    internal fun recordEffectiveListen(trackId: String, key: String, nowMs: Long = System.currentTimeMillis()) {
        if (stopped) return
        val entry = heardStore.record(trackId, key, nowMs) ?: return
        if (entry.id.isNotEmpty()) {
            played[entry.id] = nowMs
            while (played.size > 4000) played.remove(played.keys.first())
        }
        heardDirty = true
        scheduleHeardSave()
        main.post {
            if (!stopped) onHeardUpdated?.invoke()
        }
    }

    private fun scheduleHeardSave() {
        if (heardSaveScheduled || stopped) return
        heardSaveScheduled = true
        main.postDelayed({
            heardSaveScheduled = false
            if (stopped || !heardDirty) return@postDelayed
            heardDirty = false
            val target = heardFileFor(accountScope)
            io.execute { heardStore.saveToFile(target) }
        }, 1_200L)
    }

    internal fun buildFamiliarityContext(g: Group): FamiliarityContext {
        val libIds = HashSet<String>(lib.size)
        val libKeys = HashSet<String>(lib.size)
        for (t in lib) {
            libIds += t.id
            if (t.canonicalKey.isNotEmpty()) libKeys += t.canonicalKey
        }
        val plIds = HashSet<String>()
        val plKeys = HashSet<String>()
        val refPid = g.freshPlaylistId.takeIf { it.isNotBlank() }
        val targetPids = if (refPid != null) listOf(refPid) else g.links.keys.toList()
        for (pid in targetPids) {
            for (t in lists[pid].orEmpty()) {
                plIds += t.id
                if (t.canonicalKey.isNotEmpty()) plKeys += t.canonicalKey
            }
        }
        return FamiliarityContext(
            libraryIds = libIds,
            libraryKeys = libKeys,
            playlistIds = plIds,
            playlistKeys = plKeys,
            heardIds = heardStore.allIds(),
            heardKeys = heardStore.allKeys(),
            heardCountsById = heardStore.countsById(),
            heardCountsByKey = heardStore.countsByKey(),
            localRecorderSize = heardStore.size(),
            lastTimes = if(g.discovery==3) heardStore.lastTimes() else emptyMap(),
            preferences = buildPreferencesSnapshot(g.id),
        )
    }

    /** Fast disk-only preload of previously cached catalog tracks for all active artists in a group. */
    internal fun preloadCachedCatalogs(g: Group, onLoaded: (() -> Unit)? = null) {
        if (stopped) return
        val missing = g.active(global).mapNotNull { id ->
            if (remote.containsKey(id) && catalogUpdatedAt.containsKey(id)) null else people[id]
        }
        if (missing.isEmpty()) {
            onLoaded?.let { main.post { if (!stopped) it() } }
            return
        }
        val expectedGen = accountGeneration
        diskReader.execute {
            var loadedAny = false
            for (a in missing) {
                if (stopped || accountGeneration != expectedGen) return@execute
                val cid = resolved[a.id] ?: if (valid(a.id)) a.id else continue
                val entry = runCatching { catalog.cachedEntry(cid) }.getOrNull()
                if (entry != null && entry.tracks.isNotEmpty()) {
                    remote.putIfAbsent(a.id, entry.tracks)
                    catalogUpdatedAt[a.id] = entry.updatedAt
                    if (entry.deep) {
                        deepCached += a.id
                        expanded += a.id
                    }
                    loadedAny = true
                }
            }
            if (onLoaded != null || loadedAny) {
                main.post { if (!stopped && accountGeneration == expectedGen) onLoaded?.invoke() }
            }
        }
    }

    internal fun updateCacheTtlDays(days: Int) {
        cacheTtlDays = days.coerceIn(0, 365)
        catalog.cacheTtlDays = cacheTtlDays
        save()
        scheduleCatalogUiRefresh()
    }

    internal fun groupCatalogSyncState(g: Group): GroupCatalogSyncState {
        val active = g.active(global)
        var cachedCount = 0
        var deepCount = 0
        var syncingCount = 0
        val trackIds = HashSet<String>()
        var oldest = Long.MAX_VALUE
        for (id in active) {
            val r = remote[id]
            if (!r.isNullOrEmpty()) {
                cachedCount++
                for (t in r) trackIds += t.id
            }
            if (id in deepCached) deepCount++
            if (id in fetching) syncingCount++
            val ts = catalogUpdatedAt[id] ?: 0L
            if (ts > 0L && ts < oldest) oldest = ts
        }
        return GroupCatalogSyncState(
            totalArtists = active.size,
            cachedArtists = cachedCount,
            deepArtists = deepCount,
            syncingArtists = syncingCount,
            remoteTrackCount = trackIds.size,
            oldestUpdatedAt = if (oldest == Long.MAX_VALUE) 0L else oldest,
        )
    }

    internal fun syncGroupCatalog(g: Group, forceRefresh: Boolean = false) {
        val active = g.active(global).mapNotNull { people[it] }
        if (active.isEmpty()) {
            toast("请先选择歌手")
            return
        }
        val targets = if (forceRefresh) active else active.filter { it.id !in deepCached }
        if (targets.isEmpty()) {
            toast("当前电台的 ${active.size} 位歌手已完成深度曲库同步")
            scheduleCatalogUiRefresh()
            return
        }
        toast(if (forceRefresh) "正在强制刷新 ${targets.size} 位歌手全部曲库…" else "正在深度同步 ${targets.size} 位歌手全部专辑…")
        for (a in targets) {
            expand(a, deep = true, forceRefresh = forceRefresh)
        }
        scheduleCatalogUiRefresh()
    }

    internal fun inspectCacheAsync(onReady: (CacheStats) -> Unit) {
        if (stopped) return
        io.execute {
            val stats = runCatching { catalog.inspectCache() }.getOrDefault(CacheStats())
            main.post { if (!stopped) onReady(stats) }
        }
    }

    internal fun clearCache(scope: CacheClearScope, onDone: (Int) -> Unit) {
        if (stopped) return
        io.execute {
            val removed = runCatching {
                when (scope) {
                    CacheClearScope.CATALOG_ONLY -> catalog.clearArtistCatalogCache() + amExploreStore.deleteFile(amExploreFileFor(accountScope))
                    CacheClearScope.PORTRAITS_ONLY -> catalog.clearPortraitCache()
                    CacheClearScope.PLAYLISTS_ONLY -> catalog.clearPlaylistCache()
                    CacheClearScope.ALL -> catalog.clearAllCache() + amExploreStore.deleteFile(amExploreFileFor(accountScope))
                }
            }.getOrDefault(0)
            main.post {
                if (stopped) return@post
                if (scope == CacheClearScope.CATALOG_ONLY || scope == CacheClearScope.ALL) {
                    remote.clear()
                    expanded.clear()
                    deepCached.clear()
                    deepPending.clear()
                    catalogUpdatedAt.clear()
                }
                if (scope == CacheClearScope.PORTRAITS_ONLY || scope == CacheClearScope.ALL) {
                    portraitTried.clear()
                    art.clearMemory()
                    val keys = people.keys.toList()
                    for (k in keys) {
                        people[k]?.let { cur ->
                            if (cur.portrait.isNotEmpty()) people[k] = cur.copy(portrait = "")
                        }
                    }
                    save()
                }
                if (scope == CacheClearScope.PLAYLISTS_ONLY || scope == CacheClearScope.ALL) {
                    val editorialIds = playlists.filter { it.globalId.startsWith("pl.") }.map { it.id }.toSet()
                    playlistHydrated.removeAll(editorialIds)
                    for (pid in editorialIds) lists.remove(pid)
                }
                scheduleCatalogUiRefresh()
                refresh?.invoke()
                onDone(removed)
            }
        }
    }

    internal fun libraryStatusLine(): String {
        val base = if (loading) "正在同步资料库…" else status
        val rec = heardStore.size()
        return if (rec > 0) "$base · 本机记录 $rec 首" else base
    }

    internal fun updateAccountContext(storefront: String, userToken: String) {
        val nextCountry = storefrontToCountry(storefront)
        catalog.country = nextCountry
        val nextScope = computeAccountScope(storefront, userToken)
        if (nextScope == accountScope) return
        save()
        if (heardDirty) {
            heardDirty = false
            heardStore.saveToFile(heardFileFor(accountScope))
        }
        amExploreStore.saveIfDirty(amExploreFileFor(accountScope))
        accountScope = nextScope
        accountGeneration++
        player.radioProbe.clear()
        player.homeSources.clear()
        player.clearDiagnostics()
        player.stop()
        songs.clear()
        remote.clear()
        lists.clear()
        playlists = emptyList()
        lib = emptyList()
        resolved.clear()
        expanded.clear()
        deepCached.clear()
        deepPending.clear()
        catalogUpdatedAt.clear()
        portraitTried.clear()
        playlistHydrated.clear()
        playlistHydrating.clear()
        loadStateFromDisk(stateFileFor(accountScope))
        refresh?.invoke()
    }

    internal fun save() {
        if (stopped) return
        refreshGlobalBlockSnapshot()
        val used = groups.flatMap { it.members() + it.blocked + it.removed + it.weights.keys }.toSet() + global
        val j = JSONObject()
            .put("groups", JSONArray(groups.map { it.json() }))
            .put("people", JSONArray(used.mapNotNull { people[it]?.json() }))
            .put("global", JSONArray(global))
            .put("quick", quick.json())
            .put("heard", JSONObject(played.toMap() as Map<*, *>))
            .put("grid", grid)
            .put("sort", sort)
            .put("plSort", playlistSort.code)
            .put("cacheDays", cacheTtlDays)
        val targetFile = stateFileFor(accountScope)
        val payload = j.toString()
        io.execute {
            runCatching {
                targetFile.parentFile?.mkdirs()
                val tmp = File(targetFile.parentFile, targetFile.name + ".tmp")
                tmp.writeText(payload)
                check(tmp.renameTo(targetFile))
            }.onFailure { toast("组合保存失败，请检查存储空间") }
        }
    }

    internal fun toast(s: String) {
        main.post { if (!stopped) Toast.makeText(host.application, s, Toast.LENGTH_SHORT).show() }
    }

    internal fun register(a: Artist) {
        val old = people[a.id]
        people[a.id] = if (old == null) {
            a
        } else {
            a.copy(
                art = a.art.ifBlank { old.art },
                portrait = a.portrait.ifBlank { old.portrait },
                count = maxOf(a.count, old.count),
                plays = maxOf(a.plays, old.plays),
                added = maxOf(a.added, old.added),
                example = a.example.ifBlank { old.example },
            )
        }
    }

    /**
     * Finds an existing registered Artist matching numeric ID, resolved alias, or normalized name
     * so SongMenu actions never split a single artist into duplicate `"n:..."` vs numeric ID records.
     */
    internal fun findArtistByIdOrName(candidateId: String, rawName: String): Artist? {
        if (candidateId.isNotEmpty()) {
            people[candidateId]?.let { return it }
            resolved[candidateId]?.let { mapped -> people[mapped]?.let { return it } }
        }
        val n = norm(rawName)
        if (n.isNotEmpty()) {
            people["n:$n"]?.let { return it }
            people.values.firstOrNull { norm(it.name) == n && (!valid(candidateId) || !valid(it.id)) }?.let { return it }
        }
        return null
    }

    internal fun merge(ts: List<Track>) {
        artists(ts).forEach(::register)
        ts.groupBy { it.aid }.forEach { (id, part) ->
            songs[id] = mergeTrackPools(part, songs[id].orEmpty())
        }
    }

    private fun mergeLocalArtists(localArtists: List<Artist>) {
        if (localArtists.isEmpty()) return
        val byNormName = people.values.groupBy { norm(it.name) }
        for (la in localArtists) {
            if (people.containsKey(la.id)) {
                register(la)
            } else {
                val matches = byNormName[norm(la.name)].orEmpty()
                if (matches.isNotEmpty()) {
                    for (m in matches) {
                        register(
                            m.copy(
                                portrait = la.portrait.ifBlank { m.portrait },
                                added = maxOf(m.added, la.added),
                                plays = maxOf(m.plays, la.plays),
                            ),
                        )
                        if (!valid(m.id) && valid(la.id)) resolved[m.id] = la.id
                    }
                } else {
                    register(la)
                }
            }
        }
    }

    internal fun sync(after: (() -> Unit)? = null) {
        if (loading) return
        loading = true
        val expectedGen = accountGeneration
        val linked = (groups.flatMap { it.links.keys } + groups.mapNotNull { it.freshPlaylistId.takeIf(String::isNotBlank) }).distinct()
        worker.execute {
            val data = runCatching {
                val t = library.songs()
                val (p, sortLabel) = library.playlistsWithSort()
                val la = library.localArtists()
                Triple(t, p to sortLabel, la)
            }
            val linkedRows = linked.associateWith { pid -> runCatching { library.tracks(pid) }.getOrNull() }
            main.post {
                if (stopped || accountGeneration != expectedGen) {
                    loading = false
                    return@post
                }
                loading = false
                data.onSuccess { (t, pPair, la) ->
                    val (p, sortLabel) = pPair
                    lib = t
                    playlists = p
                    amPlaylistSortLabel = sortLabel
                    merge(t)
                    mergeLocalArtists(la)
                    val portraitCount = people.values.count { it.portrait.startsWith("https://") }
                    status = "${t.size} 首歌曲 · ${p.size} 张歌单" + if (portraitCount > 0) " · $portraitCount 位头像" else ""
                    linkedRows.forEach { (pid, rows) -> if (!rows.isNullOrEmpty()) applyList(pid, rows) }
                    save()
                    groups.take(6).forEach(::ensurePortraitsForGroup)
                    playlists.take(10).forEach(::ensurePlaylistHydrated)
                }.onFailure {
                    status = "读取失败 · " + it.javaClass.simpleName + " " + it.message.orEmpty().take(46)
                }
                refresh?.invoke()
                after?.invoke()
            }
        }
    }

    internal fun applyList(pid: String, rows: List<Track>, coverUrl: String = "") {
        lists[pid] = rows
        merge(rows)
        val songCovers = rows.map { it.art }.filter { it.startsWith("https://") }.distinct().take(4)
        playlists = playlists.map { pl ->
            if (pl.id != pid) pl
            else pl.copy(
                count = maxOf(pl.count, rows.size),
                art = pl.art.ifBlank { coverUrl },
                coverUrls = if (pl.coverUrls.isNotEmpty()) pl.coverUrls else songCovers,
            )
        }
        val ids = rows.map { it.aid }.toSet()
        for (g in groups) g.links[pid]?.sync(ids)
    }

    internal fun isPlaylistHydrating(pid: String): Boolean = pid in playlistHydrating

    internal fun ensurePlaylistHydrated(p: Playlist) {
        if (stopped) return
        val latest = playlists.find { it.id == p.id } ?: p
        val needsLocalCover = latest.count > 0 && latest.effectiveCovers.isEmpty() && lists[latest.id].isNullOrEmpty()
        val needsEditorial = (latest.count == 0 || latest.effectiveCovers.isEmpty()) &&
            latest.globalId.startsWith("pl.") &&
            lists[latest.id].isNullOrEmpty()
        if (!needsLocalCover && !needsEditorial) return
        if (latest.id in playlistHydrated || !playlistHydrating.add(latest.id)) return
        val expectedGen = accountGeneration

        if (needsLocalCover) {
            worker.execute {
                val localRows = runCatching { library.tracks(latest.id) }.getOrDefault(emptyList())
                main.post {
                    if (stopped || accountGeneration != expectedGen) {
                        playlistHydrating.remove(latest.id)
                        return@post
                    }
                    if (localRows.isNotEmpty()) {
                        applyList(latest.id, localRows)
                        playlistHydrated += latest.id
                        playlistHydrating.remove(latest.id)
                        schedulePlaylistUiRefresh()
                    } else if (latest.globalId.startsWith("pl.")) {
                        fetchEditorialAsync(latest, expectedGen)
                    } else {
                        playlistHydrated += latest.id
                        playlistHydrating.remove(latest.id)
                    }
                }
            }
        } else {
            fetchEditorialAsync(latest, expectedGen)
        }
    }

    private fun fetchEditorialAsync(p: Playlist, expectedGen: Long) {
        playlistNet.execute {
            try {
                val ed = catalog.fetchEditorialPlaylist(p.globalId)
                main.post {
                    if (stopped || accountGeneration != expectedGen) return@post
                    if (ed != null) {
                        if (ed.tracks.isNotEmpty()) {
                            applyList(p.id, ed.tracks, coverUrl = ed.coverUrl)
                        } else if (ed.coverUrl.isNotBlank()) {
                            playlists = playlists.map { if (it.id == p.id) it.copy(art = it.art.ifBlank { ed.coverUrl }) else it }
                        }
                        playlistHydrated += p.id
                        schedulePlaylistUiRefresh()
                    }
                }
            } finally {
                playlistHydrating.remove(p.id)
                main.post { if (!stopped && accountGeneration == expectedGen) schedulePlaylistUiRefresh() }
            }
        }
    }

    internal fun loadPlaylistTracks(p: Playlist, onDone: (Result<List<Track>>) -> Unit) {
        val cached = lists[p.id]
        if (!cached.isNullOrEmpty()) {
            onDone(Result.success(cached))
            return
        }
        val expectedGen = accountGeneration
        worker.execute {
            val local = runCatching { library.tracks(p.id) }.getOrDefault(emptyList())
            if (local.isNotEmpty()) {
                main.post {
                    if (stopped || accountGeneration != expectedGen) return@post
                    applyList(p.id, local)
                    playlistHydrated += p.id
                    onDone(Result.success(local))
                }
                return@execute
            }
            if (p.globalId.startsWith("pl.")) {
                playlistNet.execute {
                    val res = runCatching {
                        val ed = catalog.fetchEditorialPlaylist(p.globalId) ?: error("歌单内容暂不可用")
                        ed
                    }
                    main.post {
                        if (stopped || accountGeneration != expectedGen) return@post
                        res.onSuccess { ed ->
                            if (ed.tracks.isNotEmpty()) applyList(p.id, ed.tracks, coverUrl = ed.coverUrl)
                            playlistHydrated += p.id
                            schedulePlaylistUiRefresh()
                            onDone(Result.success(ed.tracks))
                        }.onFailure {
                            onDone(Result.failure(it))
                        }
                    }
                }
            } else {
                main.post {
                    if (!stopped && accountGeneration == expectedGen) onDone(Result.success(emptyList()))
                }
            }
        }
    }

    private fun schedulePlaylistUiRefresh() {
        if (playlistNotifyScheduled) return
        playlistNotifyScheduled = true
        main.postDelayed({
            playlistNotifyScheduled = false
            if (!stopped) onPlaylistUpdated?.invoke()
        }, 160L)
    }

    internal fun ensurePortraitsForGroup(g: Group) {
        if (!g.preferPortraitCover) return
        val top = g.active(global).sortedByDescending { g.wt(it) }.take(4)
        for (id in top) {
            people[id]?.let(::ensurePortrait)
        }
    }

    /**
     * Lazily fetches official Apple Music artist portrait (cached on disk for 14 days)
     * whenever an artist lacks a real portrait URL.
     */
    internal fun ensurePortrait(a: Artist) {
        if (stopped) return
        val cur = people[a.id] ?: a
        if (cur.portrait.startsWith("https://")) return
        val key = cur.id
        if (key in portraitTried || !portraitFetching.add(key)) return
        val expectedGen = accountGeneration
        portraitNet.execute {
            try {
                val resolvedId = resolved[key] ?: catalog.resolve(cur)
                if (resolvedId != null) {
                    resolved[key] = resolvedId
                    val portraitUrl = catalog.fetchArtistPortrait(resolvedId)
                    if (!portraitUrl.isNullOrBlank()) {
                        main.post {
                            if (stopped || accountGeneration != expectedGen) return@post
                            register(cur.copy(portrait = portraitUrl))
                            if (resolvedId != key && people.containsKey(resolvedId)) {
                                people[resolvedId]?.let { existing -> register(existing.copy(portrait = portraitUrl)) }
                            }
                            schedulePortraitUiRefresh()
                            schedulePortraitSave()
                        }
                    }
                }
                portraitTried += key
            } catch (_: Exception) {
                // Transient error: do not poison portraitTried so it can retry later.
            } finally {
                portraitFetching.remove(key)
            }
        }
    }

    private fun schedulePortraitUiRefresh() {
        if (portraitNotifyScheduled) return
        portraitNotifyScheduled = true
        main.postDelayed({
            portraitNotifyScheduled = false
            if (!stopped) onPortraitUpdated?.invoke()
        }, 180L)
    }

    private fun schedulePortraitSave() {
        if (portraitSaveScheduled) return
        portraitSaveScheduled = true
        main.postDelayed({
            portraitSaveScheduled = false
            if (!stopped) save()
        }, 1800L)
    }

    private fun scheduleCatalogUiRefresh() {
        if (catalogNotifyScheduled || stopped) return
        catalogNotifyScheduled = true
        main.postDelayed({
            catalogNotifyScheduled = false
            if (!stopped) onCatalogUpdated?.invoke()
        }, 200L)
    }

    /**
     * Expands an artist's catalog tracks (with configurable TTL disk cache).
     * Fixes the `warm()` race: if `deep = true` arrives while `deep = false` is in flight,
     * queues `deepPending` so album expansion runs right after the fast fetch finishes.
     * Supports `forceRefresh = true` to bypass valid cache and pull fresh releases immediately.
     */
    internal fun expand(
        a: Artist,
        deep: Boolean = false,
        forceRefresh: Boolean = false,
        done: ((Boolean) -> Unit)? = null,
    ) {
        val key = a.id
        if (deep) deepPending += key
        if (!fetching.add(key)) {
            done?.invoke(false)
            return
        }
        if (forceRefresh) {
            expanded.remove(key)
            deepCached.remove(key)
            catalogUpdatedAt.remove(key)
        }
        scheduleCatalogUiRefresh()
        val expectedGen = accountGeneration
        net.execute {
            var ok = false
            try {
                val id = resolved[key] ?: catalog.resolve(a) ?: return@execute
                resolved[key] = id
                var rows: List<Track> = emptyList()
                var diskEntry: CachedCatalog? = null
                if (forceRefresh) {
                    catalog.deleteArtistCache(id)
                } else {
                    diskEntry = catalog.cachedEntry(id)
                    if (diskEntry != null) {
                        rows = diskEntry.tracks
                        catalogUpdatedAt[key] = diskEntry.updatedAt
                        if (diskEntry.deep) {
                            deepCached += key
                            expanded += key
                        }
                    } else {
                        rows = remote[key].orEmpty()
                    }
                }
                fun publish(persistDisk: Boolean, isDeep: Boolean) {
                    val copy = rows.distinctBy { it.id }
                    if (accountGeneration != expectedGen) return
                    remote[key] = copy
                    if (persistDisk && copy.isNotEmpty()) {
                        val now = System.currentTimeMillis()
                        catalogUpdatedAt[key] = now
                        catalog.save(id, copy, deep = isDeep, nowMs = now)
                    }
                    if (isDeep) deepCached += key
                    main.post {
                        if (!stopped && accountGeneration == expectedGen) {
                            if (copy.isNotEmpty()) register(a.copy(art = copy.first().art))
                            scheduleCatalogUiRefresh()
                        }
                    }
                }
                val fetchedInitial = rows.isEmpty()
                if (fetchedInitial) {
                    rows = catalog.songs(id)
                }
                publish(persistDisk = fetchedInitial || forceRefresh, isDeep = diskEntry?.deep == true && !forceRefresh)
                ensurePortrait(a)
                val shouldDeep = (deep || deepPending.remove(key)) && (forceRefresh || key !in deepCached) && expanded.add(key)
                if (shouldDeep) {
                    val albums = catalog.albums(id).shuffled()
                    var completedAll = true
                    for (chunk in albums.chunked(6)) {
                        if (stopped || accountGeneration != expectedGen || Thread.currentThread().isInterrupted) {
                            completedAll = false
                            break
                        }
                        Thread.sleep(1200)
                        rows = (rows + catalog.albumSongs(chunk)).distinctBy { it.id }
                        publish(persistDisk = true, isDeep = false)
                    }
                    if (completedAll && !stopped && accountGeneration == expectedGen) {
                        publish(persistDisk = true, isDeep = true)
                    } else {
                        expanded.remove(key)
                    }
                }
                ok = true
            } catch (_: Exception) {
                expanded.remove(key)
            } finally {
                deepPending.remove(key)
                fetching.remove(key)
                main.post {
                    if (!stopped) {
                        scheduleCatalogUiRefresh()
                        done?.invoke(ok)
                    }
                }
            }
        }
    }

    // Capture the UI-owned membership and immutable track lists before background filtering.
    internal fun poolTask(g: Group, startup: Boolean = false): () -> StationPool {
        val banned = global + g.blocked
        val names = banned.mapNotNull { people[it]?.name?.let(::norm) }.toSet()
        val ids = banned + banned.mapNotNull { resolved[it] }
        val rows = g.active(global).mapNotNull { key ->
            val artist = people[key] ?: return@mapNotNull null
            val owner = artist.copy(id = resolved[key] ?: key)
            key to Triple(owner, songs[key].orEmpty(), remote[key].orEmpty())
        }
        val prefs = if (g.explorePct > 0) buildPreferencesSnapshot(g.id) else emptyMap()
        val shared = if (g.explorePct > 0) lists.values.toList() else emptyList()
        val libraryRows = lib
        val useAmExplore = g.explorePct > 0 && g.amExplore
        val amEntries = if (useAmExplore) amExploreStore.entriesFor(g.id) else emptyList()
        val amFeedback = if (useAmExplore && amEntries.isNotEmpty()) buildLocalFeedbackSnapshot() else null
        val memberIds = if (useAmExplore) {
            val rawMembers = g.members()
            rawMembers + rawMembers.mapNotNull { resolved[it] } + rows.flatMap { listOf(it.first, it.second.first.id) }
        } else emptySet()
        val memberNames = if (useAmExplore) {
            rows.flatMap { (_, triple) ->
                val n = triple.first.name
                listOf(norm(n)) + mainNames(n)
            }.filter { it.isNotEmpty() }.toSet()
        } else emptySet()
        return {
            val base = filterStationRows(g, rows, ids, names, startup)
            if (g.explorePct == 0) {
                lastAmExploreMeta = emptyMap()
                StationPool(base)
            } else {
                val extra = extensionPool(
                    g,
                    rows.flatMap { listOf(it.first, it.second.first.id) }.toSet(),
                    base,
                    shared,
                    libraryRows,
                    ids,
                    names,
                    prefs,
                )
                val expandedLocal = StationPool(
                    extra.tracks.mapValues { (key, local) ->
                        val id = key.removePrefix(EXTRA)
                        val owner = Artist(id, local.first().name)
                        val genres = local.map { norm(it.genre) }.filter { it.isNotBlank() }.toSet()
                        val disliked = songs[id].orEmpty().filter { it.likeState < 0 }.map { it.id }.toSet()
                        val more = remote[id].orEmpty().filter {
                            it.aid == id && it.id !in disliked && it.likeState >= 0 && norm(it.genre) in genres &&
                                mainNames(it.name).none { name -> name in names } && g.accept(it, owner, ids, names)
                        }
                        mergeTrackPools(local, more)
                    },
                    extra.relevance,
                )
                val finalExtra = if (useAmExplore && amEntries.isNotEmpty() && amFeedback != null) {
                    val overlay = buildAmExploreOverlay(
                        g = g,
                        entries = amEntries,
                        memberArtistIds = memberIds,
                        memberArtistNames = memberNames,
                        blockedIds = ids,
                        blockedNames = names,
                        prefs = prefs,
                        feedback = amFeedback,
                    )
                    lastAmExploreMeta = overlay.metaByTrackId
                    mergeExplorePools(expandedLocal, overlay.pool,g.has(6))
                } else {
                    lastAmExploreMeta = emptyMap()
                    expandedLocal
                }
                StationPool(base + finalExtra.tracks, finalExtra.relevance)
            }
        }
    }

    internal fun pools(g: Group): Map<String, List<Track>> = poolTask(g).invoke().tracks

    internal var songMenu: SongMenu? = null

    internal fun currentHostActivity(): android.app.Activity? = home?.currentActivity()

    internal fun openCurrentQuickSheet(activity: android.app.Activity, anchor: android.view.View?): Boolean {
        if (stopped || activity.isFinishing || activity.isDestroyed) return false
        val menu = songMenu ?: SongMenu(this)
        menu.openCurrent(activity, anchor)
        return true
    }

    override fun onStart() {
        player.attach(hooks)
        runCatching { observeProfiles(hooks) }.onFailure { host.log("Artist profile view unavailable",it) }
        home = Home(host.application, this).also { it.attach() }
        songMenu = runCatching { SongMenu(this).also { it.attach(hooks) } }.getOrNull()
    }

    override fun onStop() {
        if (stopped) return
        songMenu = null
        save()
        if (heardDirty) {
            heardDirty = false
            heardStore.saveToFile(heardFileFor(accountScope))
        }
        amExploreStore.saveIfDirty(amExploreFileFor(accountScope))
        stopped = true
        player.close()
        home?.close()
        art.close()
        hooks.forEach { runCatching { it.close() } }
        hooks.clear()
        refresh = null
        onPortraitUpdated = null
        onPlaylistUpdated = null
        onHeardUpdated = null
        onCatalogUpdated = null
        onQuickUpdated = null
        selection.shutdownNow()
        diskReader.shutdownNow()
        worker.shutdownNow()
        net.shutdownNow()
        portraitNet.shutdownNow()
        playlistNet.shutdownNow()
        similarNet.shutdownNow()
        exploreNet.shutdownNow()
        io.shutdown()
    }

    override fun createSettings(context: Context): PluginSettingsSession {
        val ui = Panel(context, this)
        return object : PluginSettingsSession {
            override fun getView() = ui.root
            override fun close() {
                ui.close()
            }
        }
    }
}
