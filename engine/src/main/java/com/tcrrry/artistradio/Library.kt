package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Date
import java.util.Locale

internal fun call(o: Any?, method: String): Any? =
    runCatching { o?.javaClass?.getMethod(method)?.apply { isAccessible = true }?.invoke(o) }.getOrNull()

internal fun value(o: Any?, name: String): String =
    call(o, name)?.toString()?.takeUnless { it == "null" }.orEmpty().trim()

internal fun readDateMs(o: Any?, vararg methods: String): Long {
    for (m in methods) {
        val raw = call(o, m) ?: continue
        when (raw) {
            is Date -> if (raw.time > 0L) return raw.time
            is Number -> {
                val v = raw.toLong()
                if (v > 0L) return if (v < 10_000_000_000L) v * 1000L else v
            }
        }
    }
    return 0L
}

private val STOREFRONT_ID_TO_COUNTRY = mapOf(
    "143465" to "cn",
    "143462" to "jp",
    "143441" to "us",
    "143463" to "hk",
    "143470" to "tw",
    "143444" to "gb",
    "143464" to "sg",
    "143466" to "kr",
    "143460" to "au",
    "143455" to "ca",
    "143443" to "de",
    "143442" to "fr",
)

internal fun storefrontToCountry(rawStorefront: String?): String {
    val s = rawStorefront?.trim().orEmpty()
    if (s.isNotEmpty()) {
        val numeric = s.substringBefore('-').substringBefore(',')
        STOREFRONT_ID_TO_COUNTRY[numeric]?.let { return it }
        if (s.length == 2 && s.all { it.isLetter() }) return s.lowercase(Locale.ROOT)
    }
    val loc = Locale.getDefault().country.lowercase(Locale.ROOT)
    return if (loc.length == 2 && loc.all { it in 'a'..'z' }) loc else "cn"
}

internal fun computeAccountScope(storefront: String, rawUserToken: String): String {
    val cleanSf = storefront.trim()
    val cleanTok = rawUserToken.trim()
    if (cleanSf.isEmpty() && cleanTok.isEmpty()) return "default"
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$cleanSf|$cleanTok".toByteArray(Charsets.UTF_8))
    return digest.take(6).joinToString("") { "%02x".format(it) }
}

private val ART_SIZE_SUFFIX_REGEX = Regex("""/\d+x\d+(?:[a-zA-Z0-9._-]+)?\.(?:jpg|jpeg|png|webp)(?:\?[^"'\s]*)?$""", RegexOption.IGNORE_CASE)
private val AMC_PORTRAIT_REGEX = Regex("""https://is\d-ssl\.mzstatic\.com/image/thumb/(?:AMCArtistImages|Features)[^"'<>\s]+/\d+x\d+[^"'<>\s]*""")
private val OG_IMAGE_REGEX_1 = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val OG_IMAGE_REGEX_2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE)
private val SERIALIZED_DATA_REGEX = Regex("""<script[^>]+id=["']serialized-server-data["'][^>]*>(.*?)</script>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val PLAYLIST_GLOBAL_ID_REGEX = Regex("""pl\.[A-Za-z0-9._-]+""")

internal fun extractPlaylistGlobalId(vararg rawValues: String): String {
    for (v in rawValues) {
        val m = PLAYLIST_GLOBAL_ID_REGEX.find(v)
        if (m != null) return m.value
    }
    return ""
}

internal data class EditorialPlaylistData(
    val coverUrl: String,
    val tracks: List<Track>,
)

/**
 * Pure JVM-testable parser for Apple Music public/editorial playlist pages (`serialized-server-data`).
 * Extracts official playlist cover art + complete track list (trackId, artistId, title, artist, album, cover).
 */
internal fun parseEditorialPlaylistHtml(html: String): EditorialPlaylistData? {
    if (html.isBlank()) return null
    val ogCover = OG_IMAGE_REGEX_1.find(html)?.groupValues?.getOrNull(1)
        ?: OG_IMAGE_REGEX_2.find(html)?.groupValues?.getOrNull(1)
        ?: ""
    val rawJson = SERIALIZED_DATA_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
    return runCatching {
        val trimmed = rawJson.trim()
        val root: Any = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
        var headerCover = ""
        val tracks = mutableListOf<Track>()

        fun extractArtworkUrl(obj: JSONObject?): String {
            if (obj == null) return ""
            val dict = obj.optJSONObject("dictionary") ?: obj
            return dict.optString("url").takeIf { it.startsWith("https://") }.orEmpty()
        }

        fun walk(node: Any?) {
            when (node) {
                is JSONArray -> {
                    for (i in 0 until node.length()) walk(node.opt(i))
                }
                is JSONObject -> {
                    if (headerCover.isEmpty() && node.has("artwork")) {
                        val u = extractArtworkUrl(node.optJSONObject("artwork"))
                        if (u.startsWith("https://") && (u.contains("Features") || u.contains("Playlist") || u.contains("Music"))) {
                            headerCover = u
                        }
                    }
                    if (node.optString("itemKind") == "trackLockup") {
                        val items = node.optJSONArray("items")
                        if (items != null) {
                            val total = items.length()
                            for (i in 0 until total) {
                                val item = items.optJSONObject(i) ?: continue
                                val title = item.optString("title").trim()
                                val tid = item.optJSONObject("contentDescriptor")
                                    ?.optJSONObject("identifiers")
                                    ?.optString("storeAdamID")
                                    ?.trim()
                                    .orEmpty()
                                if (title.isEmpty() || !valid(tid)) continue

                                val subLinks = item.optJSONArray("subtitleLinks")
                                val artistNames = mutableListOf<String>()
                                var primaryAid = ""
                                if (subLinks != null) {
                                    for (s in 0 until subLinks.length()) {
                                        val link = subLinks.optJSONObject(s) ?: continue
                                        val an = link.optString("title").trim()
                                        if (an.isNotEmpty()) artistNames += an
                                        if (primaryAid.isEmpty()) {
                                            val candidate = link.optJSONObject("segue")
                                                ?.optJSONObject("destination")
                                                ?.optJSONObject("contentDescriptor")
                                                ?.optJSONObject("identifiers")
                                                ?.optString("storeAdamID")
                                                ?.trim()
                                                .orEmpty()
                                            if (valid(candidate)) primaryAid = candidate
                                        }
                                    }
                                }
                                val artistName = artistNames.joinToString(" & ").ifBlank { item.optString("artistName").trim() }
                                if (artistName.isEmpty()) continue
                                val aid = primaryAid.ifBlank { "n:" + norm(artistName) }
                                val album = item.optJSONArray("tertiaryLinks")?.optJSONObject(0)?.optString("title")?.trim().orEmpty()
                                val artUrl = extractArtworkUrl(item.optJSONObject("artwork"))
                                tracks += Track(
                                    id = tid,
                                    title = title,
                                    aid = aid,
                                    name = artistName,
                                    album = album,
                                    art = artUrl,
                                    playlistOrder = (total - i).toLong(),
                                )
                            }
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        walk(node.opt(keys.next()))
                    }
                }
            }
        }
        walk(root)
        val cover = headerCover.ifBlank {
            ogCover.takeIf { it.startsWith("https://") && it.contains("mzstatic.com") }.orEmpty()
        }
        if (cover.isEmpty() && tracks.isEmpty()) null else EditorialPlaylistData(cover, tracks.distinctBy { it.id })
    }.getOrNull()
}

/**
 * Pure JVM-testable extractor that parses official Apple Music artist portrait URLs
 * (`AMCArtistImages*`, `Features*`, or `og:image` on `mzstatic.com`) from an Apple Music
 * artist page HTML head and rewrites the dimension suffix to a face-centered square template.
 */
internal fun extractPortraitUrlFromArtistHtml(html: String): String? {
    if (html.isBlank()) return null
    val raw = AMC_PORTRAIT_REGEX.find(html)?.value
        ?: OG_IMAGE_REGEX_1.find(html)?.groupValues?.getOrNull(1)
        ?: OG_IMAGE_REGEX_2.find(html)?.groupValues?.getOrNull(1)
        ?: return null
    if (!raw.startsWith("https://") || !raw.contains("mzstatic.com")) return null
    // Exclude generic Apple Music fallback logos that aren't real artist photos.
    if (raw.contains("apple-music-logo", ignoreCase = true) || raw.contains("/assets/")) return null
    return if (ART_SIZE_SUFFIX_REGEX.containsMatchIn(raw)) {
        raw.replace(ART_SIZE_SUFFIX_REGEX, "/{w}x{h}cc.jpg")
    } else {
        raw
    }
}

internal fun fixArt(url: String, size: Int = 240, portraitCrop: Boolean = false): String {
    val crop = if (portraitCrop) "cc" else "bb"
    val withTemplate = url
        .replace("{w}", size.toString())
        .replace("{h}", size.toString())
        .replace("{f}", "jpg")
        .replace("{c}", crop)
    return if (ART_SIZE_SUFFIX_REGEX.containsMatchIn(withTemplate)) {
        withTemplate.replace(ART_SIZE_SUFFIX_REGEX, "/${size}x${size}${crop}.jpg")
    } else {
        withTemplate
    }
}

internal class Library(val loader: ClassLoader) {
    private fun cls(path: String) = loader.loadClass(path)
    private val facade by lazy { cls("com.apple.android.music.mediaapi.repository.MediaLibraryFacadeHolder") }
    private val api by lazy { cls("com.apple.android.medialibrary.library.MediaLibrary") }
    private val info by lazy { cls("p1a") }
    private val params by lazy { cls("p8d") }
    private val block by lazy { cls("wjj").getMethod("c") }
    private val from by lazy { info.getMethod("a", cls("com.apple.android.music.model.CollectionItemView")) }
    private val likeStateConstants: Pair<Int, Int> by lazy {
        runCatching {
            val ls = cls("com.apple.android.music.model.LikeState")
            ls.getField("LIKED").getInt(null) to ls.getField("DISLIKED").getInt(null)
        }.getOrDefault(1 to 2)
    }

    private val db: Any
        get() {
            val ref = facade.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
            val store = facade.getMethod("mlInstance").invoke(call(ref, "getInstance"))
            check(store != null && api.getMethod("isReady").invoke(store) == true) { "请先打开 AM 资料库，稍后重试" }
            return store
        }

    private enum class QueryKind { SONGS, PLAYLISTS, ARTISTS }

    private fun each(
        kind: QueryKind = QueryKind.SONGS,
        source: Any? = null,
        sortDescriptor: Any? = null,
        action: (Any) -> Unit,
    ) {
        val builderClass = when (kind) {
            QueryKind.PLAYLISTS -> "vcg\$a"
            QueryKind.ARTISTS -> "pa1\$a"
            QueryKind.SONGS -> "d2a\$a"
        }
        val builder = cls(builderClass).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        if (kind == QueryKind.SONGS) {
            val media = cls("p8d\$c")
            builder.javaClass.getMethod("c", media).invoke(builder, media.getField("MediaTypeSong").get(null))
        }
        val param = call(builder, "a") ?: error("查询参数未就绪")
        if (sortDescriptor != null) {
            runCatching {
                params.getMethod("f", cls("k6k")).invoke(param, sortDescriptor)
            }
        }
        val query = when {
            source != null -> api.getMethod("V", info, params).invoke(db, source, param)
            kind == QueryKind.PLAYLISTS -> api.getMethod("u", params).invoke(db, param)
            kind == QueryKind.ARTISTS -> api.getMethod("n", params).invoke(db, param)
            else -> api.getMethod("l", params).invoke(db, param)
        }
        val results = block.invoke(query) ?: error("空查询结果")
        try {
            val count = results.javaClass.getMethod("getItemCount").apply { isAccessible = true }.invoke(results) as Int
            val at = results.javaClass.getMethod("getItemAtIndex", Integer.TYPE).apply { isAccessible = true }
            for (i in 0 until count) at.invoke(results, i)?.let(action)
        } finally {
            call(results, "release")
        }
    }

    private fun art(o: Any): String {
        val imgUrl = value(o, "getImageUrl").takeIf { it.startsWith("https://") }
        if (!imgUrl.isNullOrBlank()) return imgUrl
        val imgArr = call(o, "getImageUrls") as? Array<*>
        val firstFromArr = imgArr?.firstOrNull { it?.toString()?.startsWith("https://") == true }?.toString()
        if (!firstFromArr.isNullOrBlank()) return firstFromArr
        val all = call(o, "getAllArtworkTokens") as? Map<*, *>
        val firstFromMap = all?.values?.firstOrNull { it?.toString()?.startsWith("https://") == true }?.toString()
        if (!firstFromMap.isNullOrBlank()) return firstFromMap
        return value(o, "getArtworkToken").takeIf { it.startsWith("https://") }.orEmpty()
    }

    private fun extractArtistPortrait(o: Any): String {
        val hero = value(o, "getHeroArtworkUrl").takeIf { it.startsWith("https://") }
        if (!hero.isNullOrBlank()) return hero
        val all = call(o, "getAllArtworkTokens") as? Map<*, *>
        if (!all.isNullOrEmpty()) {
            val preferred = all.entries.firstOrNull { (k, v) ->
                k?.toString()?.contains("PORTRAIT", ignoreCase = true) == true &&
                    v?.toString()?.startsWith("https://") == true
            }?.value?.toString()
            if (!preferred.isNullOrBlank()) return preferred
            val fallback = all.values.firstOrNull { it?.toString()?.startsWith("https://") == true }?.toString()
            if (!fallback.isNullOrBlank()) return fallback
        }
        return art(o)
    }

    private fun readTrack(o: Any, fromLibrary: Boolean = false): Track? {
        val name = value(o, "getArtistName").ifEmpty { value(o, "getSubTitle") }
        val title = value(o, "getTitle")
        if (name.isBlank() || title.isBlank()) return null
        val artistId = sequenceOf("getArtistId", "getArtistSubscriptionStoreId")
            .map { value(o, it) }.firstOrNull(::valid) ?: ("n:" + norm(name))
        val id = sequenceOf("getSubscriptionStoreId", "getReportingAdamId", "getAssetAdamId", "getId")
            .map { value(o, it) }.firstOrNull(::valid) ?: ("l:" + value(o, "getPersistentId"))
        val dateAddedMs = readDateMs(o, "getDateAdded", "getDateDownloaded")
        val lastPlayedMs = readDateMs(o, "getDatePlayed", "getLastDatePlayed")
        val rawLike = value(o, "getLikeState").toIntOrNull()
        val (likedVal, dislikedVal) = likeStateConstants
        val normalizedLike = when (rawLike) {
            likedVal -> 1
            dislikedVal -> -1
            else -> 0
        }
        val inLib = fromLibrary || (call(o, "isInLibrary") == true)
        return Track(
            id = id,
            title = title,
            aid = artistId,
            name = name,
            album = value(o, "getCollectionName").ifBlank { value(o,"getAlbumTitle") },
            albumId = value(o,"getAlbumSubscriptionStoreId").takeIf(::valid).orEmpty(),
            disc = value(o,"getAlbumDiscNumber").toIntOrNull() ?: 0,
            number = value(o,"getAlbumTrackNumber").toIntOrNull() ?: 0,
            genre = value(o,"getGenreName"),
            art = art(o),
            plays = value(o, "getPlayCount").toLongOrNull() ?: 0L,
            date = if (dateAddedMs > 0L) dateAddedMs else lastPlayedMs,
            lastPlayed = lastPlayedMs,
            likeState = normalizedLike,
            inLibrary = inLib,
        )
    }

    fun songs(): List<Track> = buildList { each(QueryKind.SONGS) { readTrack(it, fromLibrary = true)?.let(::add) } }

    /**
     * Queries AM 1635 local Artist table (`MediaLibrary.n(pa1$a().a())`) to retrieve
     * offline artist portraits, latest item date added, and aggregate play counts.
     */
    fun localArtists(): List<Artist> = runCatching {
        buildList {
            each(QueryKind.ARTISTS) { o ->
                val name = value(o, "getArtistName").ifBlank { value(o, "getTitle") }
                if (name.isBlank()) return@each
                val id = sequenceOf("getArtistId", "getArtistSubscriptionStoreId", "getSubscriptionStoreId", "getId")
                    .map { value(o, it) }.firstOrNull(::valid) ?: ("n:" + norm(name))
                val portrait = extractArtistPortrait(o)
                val added = readDateMs(o, "getLatestItemDateAdded", "getDateAdded", "getLatestItemDatePlayed")
                val plays = value(o, "getItemPlayCount").toLongOrNull()
                    ?: value(o, "getPlayCount").toLongOrNull() ?: 0L
                add(Artist(id = id, name = name, plays = plays, added = added, portrait = portrait))
            }
        }
    }.getOrDefault(emptyList())

    private fun readExternalPlaylistSortDescriptor(): Pair<Any?, String> = runCatching {
        val helper = cls("com.apple.android.music.library.model.LibraryQueryHelper")
        val sections = cls("com.apple.android.music.library.model.LibrarySections")
        val playlistsSection = sections.getField("PLAYLISTS").get(null)
        val desc = helper.getDeclaredMethod("getLibrarySectionSortDescriptor", sections).apply { isAccessible = true }
            .invoke(null, playlistsSection)
        val label = describeSortDescriptor(desc)
        desc to label
    }.getOrDefault(null to "默认")

    private fun describeSortDescriptor(desc: Any?): String {
        if (desc == null) return "默认"
        val raw = runCatching {
            val parts = mutableListOf(desc.toString())
            for (f in desc.javaClass.declaredFields) {
                f.isAccessible = true
                parts += f.get(desc)?.toString().orEmpty()
            }
            parts.joinToString(" ")
        }.getOrDefault("")
        return when {
            raw.contains("BY_DATE_ADDED") || raw.contains("BY_RECENTLY_ADDED") -> "最近添加"
            raw.contains("BY_DATE_MODIFIED") -> "最近更新"
            raw.contains("BY_DATE_PLAYED") -> "最近播放"
            raw.contains("BY_TITLE") -> "标题"
            raw.contains("BY_PLAYLIST_TYPE") || raw.contains("BY_FOLDERS_FIRST") -> "类型"
            else -> "默认"
        }
    }

    /**
     * Queries AM 1635 Playlists using the user's ACTUAL external Apple Music Playlists sort
     * descriptor (`LibraryQueryHelper.getLibrarySectionSortDescriptor(PLAYLISTS)`), while also
     * extracting real `dateAdded`/`dateCreated`/`lastModifiedDate`/`lastDatePlayed` timestamps.
     */
    fun playlistsWithSort(): Pair<List<Playlist>, String> {
        val (sortDesc, sortLabel) = readExternalPlaylistSortDescriptor()
        var idx = 0
        val list = buildList {
            each(QueryKind.PLAYLISTS, sortDescriptor = sortDesc) { o ->
                val id = value(o, "getPersistentId")
                if (id.isNotEmpty() && id != "0" && call(o, "isFolder") != true) {
                    val added = readDateMs(o, "getDateAdded", "getDateCreated", "getLastModifiedDate")
                    val modified = readDateMs(o, "getLastModifiedDate", "getDateAdded", "getDateCreated")
                    val played = readDateMs(o, "getLastDatePlayed", "getDatePlayed")
                    val gid = extractPlaylistGlobalId(
                        value(o, "getGlobalId"),
                        value(o, "getCloudLibraryUniversalId"),
                        value(o, "getLibraryPlaylistId"),
                        value(o, "getId"),
                        value(o, "getUrl"),
                        value(o, "getShortUrl"),
                    )
                    val trackCount = maxOf(
                        value(o, "getTrackCount").toIntOrNull() ?: 0,
                        value(o, "getLibraryTrackCount").toIntOrNull() ?: 0,
                        value(o, "getItemCount").toIntOrNull() ?: 0,
                    )
                    add(
                        Playlist(
                            id = id,
                            title = value(o, "getTitle"),
                            count = trackCount,
                            art = art(o),
                            addedMs = added,
                            modifiedMs = modified,
                            playedMs = played,
                            amOrderIndex = idx++,
                            globalId = gid,
                        ),
                    )
                }
            }
        }
        return list to sortLabel
    }

    private fun buildDateAddedDescDescriptor(): Any? = runCatching {
        val k6k = cls("k6k")
        val sortTypeCls = cls("k6k\$a")
        val orderCls = cls("k6k\$b")
        val byDateAdded = runCatching { sortTypeCls.getField("BY_DATE_ADDED").get(null) }.getOrNull()
            ?: sortTypeCls.getField("BY_RECENTLY_ADDED").get(null)
        val desc = orderCls.getField("DESCENDING_ORDER").get(null)
        k6k.getDeclaredConstructor(sortTypeCls, orderCls).apply { isAccessible = true }.newInstance(byDateAdded, desc)
    }.getOrNull()

    /**
     * Loads playlist tracks and stamps `playlistOrder` so「最近添加」inside a playlist strictly
     * ranks artists by when their songs were most recently added to THIS playlist:
     * 1. Queries AM native `MediaLibrary.V(playlist, BY_DATE_ADDED DESC)` first (index 0 = newest added!).
     * 2. Falls back to default playlist order if unsupported, using playlist position (end = newest).
     */
    fun tracks(pid: String): List<Track> {
        var p: Any? = null
        try {
            each(QueryKind.PLAYLISTS) { o ->
                if (p == null && value(o, "getPersistentId") == pid) p = from.invoke(null, o)
            }
            val key = p ?: return emptyList()
            val descSort = buildDateAddedDescDescriptor()
            if (descSort != null) {
                val sortedRows = runCatching {
                    buildList { each(QueryKind.SONGS, source = key, sortDescriptor = descSort) { readTrack(it)?.let(::add) } }
                }.getOrDefault(emptyList())
                if (sortedRows.isNotEmpty()) {
                    val total = sortedRows.size
                    return sortedRows.mapIndexed { i, t ->
                        // Native BY_DATE_ADDED DESC guarantees index 0 is the most recently added song in this playlist!
                        t.copy(playlistOrder = (total - i).toLong())
                    }
                }
            }
            val rawRows = buildList {
                var posIdx = 0
                each(QueryKind.SONGS, source = key) { o ->
                    val t = readTrack(o) ?: return@each
                    val pos = value(o, "getPositionInPlaylist").toIntOrNull()?.takeIf { it >= 0 } ?: posIdx
                    posIdx++
                    add(t.copy(playlistOrder = (pos + 1).toLong()))
                }
            }
            return rawRows
        } finally {
            call(p, "d")
        }
    }
}

internal data class CachedCatalog(
    val tracks: List<Track>,
    val deep: Boolean,
    val updatedAt: Long,
)

internal data class CacheStats(
    val artistFiles: Int = 0,
    val deepArtistFiles: Int = 0,
    val totalCatalogTracks: Int = 0,
    val artistBytes: Long = 0L,
    val portraitFiles: Int = 0,
    val portraitBytes: Long = 0L,
    val playlistFiles: Int = 0,
    val playlistBytes: Long = 0L,
    val oldestArtistUpdatedAt: Long = 0L,
    val newestArtistUpdatedAt: Long = 0L,
) {
    val totalBytes: Long get() = artistBytes + portraitBytes + playlistBytes
    val totalFiles: Int get() = artistFiles + portraitFiles + playlistFiles
}

internal data class GroupCatalogSyncState(
    val totalArtists: Int,
    val cachedArtists: Int,
    val deepArtists: Int,
    val syncingArtists: Int,
    val remoteTrackCount: Int,
    val oldestUpdatedAt: Long,
)

internal enum class CacheClearScope {
    CATALOG_ONLY,
    PORTRAITS_ONLY,
    PLAYLISTS_ONLY,
    ALL,
}

internal fun formatCacheTtl(days: Int): String = if (days <= 0) "永久" else "$days 天"

internal fun formatByteSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
    }
}

internal fun formatCacheAge(updatedAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (updatedAtMs <= 0L) return "尚未缓存"
    val diff = (nowMs - updatedAtMs).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "刚刚"
        diff < 3_600_000L -> "${diff / 60_000L} 分钟前"
        diff < 86_400_000L -> "${diff / 3_600_000L} 小时前"
        else -> "${diff / 86_400_000L} 天前"
    }
}

internal class Catalog(val dir: File) {
    @Volatile var country: String = storefrontToCountry(null)
    /** Catalog cache validity in days. `0` means never expire automatically. */
    @Volatile var cacheTtlDays: Int = 7
    private val portraitDir get() = File(dir, "portraits")
    private val playlistDir get() = File(dir, "playlists")
    private val popularDir get() = File(dir, "popular")

    fun fetchEditorialPlaylist(globalId: String): EditorialPlaylistData? {
        if (!globalId.startsWith("pl.")) return null
        val safeName = globalId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cacheFile = File(playlistDir, "$country-$safeName.json")
        if (cacheFile.exists() && System.currentTimeMillis() - cacheFile.lastModified() < 6L * 3_600_000L) {
            runCatching {
                val j = JSONObject(cacheFile.readText())
                val cov = j.optString("cover")
                val arr = j.optJSONArray("tracks") ?: JSONArray()
                val ts = List(arr.length()) { Track.read(arr.getJSONArray(it)) }
                if (cov.isNotEmpty() || ts.isNotEmpty()) return EditorialPlaylistData(cov, ts)
            }
        }
        val parsed = runCatching {
            val url = URL("https://music.apple.com/$country/playlist/$globalId")
            val con = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 9000
                instanceFollowRedirects = true
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
                )
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            }
            try {
                if (con.responseCode !in 200..299) return@runCatching null
                val html = con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseEditorialPlaylistHtml(html)
            } finally {
                con.disconnect()
            }
        }.getOrNull() ?: return null
        runCatching {
            playlistDir.mkdirs()
            val j = JSONObject()
                .put("cover", parsed.coverUrl)
                .put("tracks", JSONArray(parsed.tracks.map { it.json() }))
            cacheFile.writeText(j.toString())
        }
        return parsed
    }

    private fun get(path: String): List<JSONObject> {
        val c = URL("https://itunes.apple.com/$path&country=$country").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 3800
            c.readTimeout = 7200
            val a = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).getJSONArray("results")
            List(a.length()) { a.getJSONObject(it) }
        } finally {
            c.disconnect()
        }
    }

    fun search(q: String): List<Artist> =
        get("search?term=" + URLEncoder.encode(q, "UTF-8") + "&media=music&entity=musicArtist&limit=30").mapNotNull {
            val id = it.optString("artistId")
            if (valid(id)) Artist(id, it.optString("artistName")) else null
        }

    fun resolve(a: Artist): String? {
        if (valid(a.id)) return a.id
        if (valid(a.example)) {
            val song = runCatching { get("lookup?id=" + a.example).firstOrNull() }.getOrNull()
            val id = song?.optString("artistId").orEmpty()
            if (valid(id)) return id
        }
        return runCatching { search(a.name).filter { norm(it.name) == norm(a.name) }.singleOrNull()?.id }.getOrNull()
    }

    /**
     * Fetches the official Apple Music artist portrait URL (`AMCArtistImages*` / `Features*`)
     * from `https://music.apple.com/<country>/artist/<artistId>` with 14-day disk caching
     * (24h negative cache on misses so offline/unknown artists never hammer the network).
     */
    fun fetchArtistPortrait(artistId: String): String? {
        if (!valid(artistId)) return null
        val cacheFile = File(portraitDir, "$country-$artistId.txt")
        if (cacheFile.exists()) {
            val age = System.currentTimeMillis() - cacheFile.lastModified()
            val cached = runCatching { cacheFile.readText().trim() }.getOrNull()
            if (cached != null) {
                val portraitTtl = if (cacheTtlDays <= 0) Long.MAX_VALUE else maxOf(14L, cacheTtlDays.toLong()) * 86_400_000L
                if (cached == "NONE" && age < 86_400_000L) return null
                if (cached.startsWith("https://") && age < portraitTtl) return cached
            }
        }
        val fetched = runCatching {
            val url = URL("https://music.apple.com/$country/artist/$artistId")
            val con = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 6500
                instanceFollowRedirects = true
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
                )
            }
            try {
                if (con.responseCode !in 200..299) return@runCatching null
                val buf = ByteArray(180 * 1024)
                var total = 0
                con.inputStream.use { input ->
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                }
                val html = String(buf, 0, total, Charsets.UTF_8)
                extractPortraitUrlFromArtistHtml(html)
            } finally {
                con.disconnect()
            }
        }.getOrNull()
        runCatching {
            portraitDir.mkdirs()
            cacheFile.writeText(fetched ?: "NONE")
        }
        return fetched
    }

    private fun parse(rows: List<JSONObject>): List<Track> = rows.mapNotNull {
        val id = it.optString("trackId")
        val aid = it.optString("artistId")
        if (!valid(id) || !valid(aid) || it.optString("kind") != "song") {
            null
        } else {
            Track(
                id = id,
                title = it.optString("trackName"),
                aid = aid,
                name = it.optString("artistName"),
                album = it.optString("collectionName"),
                albumId = it.optString("collectionId"),
                release = it.optString("releaseDate").take(10),
                disc = it.optInt("discNumber"), number = it.optInt("trackNumber"),
                genre = it.optString("primaryGenreName"),
                art = it.optString("artworkUrl100"),
            )
        }
    }.distinctBy { it.id }

    fun lookupTrack(id: String): Track? = parse(get("lookup?id=$id")).firstOrNull { it.id == id }

    fun lookupTracks(ids: List<String>): List<Track> {
        val clean = ids.filter(::valid).distinct()
        if (clean.isEmpty()) return emptyList()
        return clean.chunked(50).flatMap { batch ->
            runCatching { parse(get("lookup?id=" + batch.joinToString(","))) }.getOrDefault(emptyList())
        }.distinctBy { it.id }
    }

    private val albumCache = InFlightAlbumCache()

    private fun fetchAlbumRaw(region: String, id: String): AlbumFetchOutcome {
        var webFailed = false
        val web = try {
            val c = URL("https://music.apple.com/$region/album/$id").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 3500
                c.readTimeout = 6000
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                c.inputStream.bufferedReader().use { reader ->
                    val html = buildString {
                        val buf = CharArray(8192)
                        var marker = -1
                        while (length < 6000000) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            append(buf, 0, n)
                            if (marker < 0) marker = indexOf("serialized-server-data")
                            if (marker >= 0 && indexOf("</script>", marker) >= 0) break
                        }
                    }
                    albumPage(id, html)
                }
            } finally {
                c.disconnect()
            }
        } catch (_: Throwable) {
            webFailed = true
            null
        }
        if (web != null && web.first.isNotEmpty()) return AlbumFetchOutcome.Success(web.first, web.second)
        return try {
            val raw = get("lookup?id=$id&entity=song&limit=200").filter { it.optString("collectionId") == id }
            val tracks = parse(raw).sortedWith(compareBy({ it.disc }, { it.number }))
            val dur = raw.filter { it.optString("kind") == "song" }.sumOf { it.optLong("trackTimeMillis") }
            if (tracks.isNotEmpty()) AlbumFetchOutcome.Success(tracks, dur)
            else if (webFailed) AlbumFetchOutcome.Failed
            else AlbumFetchOutcome.Empty
        } catch (_: Throwable) {
            AlbumFetchOutcome.Failed
        }
    }

    private fun albumData(id: String): Pair<List<Track>, Long> {
        require(valid(id))
        val region = country
        return albumCache.getAlbum(region, id) { fetchAlbumRaw(region, id) }
    }

    fun albumRemainder(seed: Track): List<Track> {
        val region = country
        val known = seed.albumId
        val current = if (valid(known)) runCatching { albumData(known) }.getOrNull() else null
        if (current != null && current.first.any { it.id == seed.id }) return eligibleAlbumTracks(seed, current.first, current.second)
        val id = albumCache.resolveSongAlbumId(region, seed.id) {
            runCatching { lookupTrack(seed.id)?.albumId.orEmpty() }.getOrNull()
        }?.takeIf { valid(it) && it != known } ?: return emptyList()
        val data = albumData(id)
        return eligibleAlbumTracks(seed, data.first, data.second)
    }

    fun orderedAlbum(id: String) = albumData(id).first

    fun cachedPopular(artistId: String, nowMs: Long = System.currentTimeMillis()): List<Track> {
        if (!valid(artistId)) return emptyList()
        val f = File(popularDir, "$country-$artistId.json")
        if (!f.exists()) return emptyList()
        return runCatching {
            val obj = JSONObject(f.readText())
            val updatedAt = obj.optLong("updatedAt", f.lastModified()).takeIf { it > 0L } ?: f.lastModified()
            val ttlDays = cacheTtlDays
            if (ttlDays > 0 && nowMs - updatedAt > ttlDays.toLong() * 86_400_000L) return@runCatching emptyList()
            val arr = obj.optJSONArray("tracks") ?: return@runCatching emptyList()
            List(arr.length()) { Track.read(arr.getJSONArray(it)) }
        }.getOrDefault(emptyList())
    }

    fun savePopular(artistId: String, tracks: List<Track>, nowMs: Long = System.currentTimeMillis()) {
        if (!valid(artistId) || tracks.isEmpty()) return
        runCatching {
            popularDir.mkdirs()
            val payload = JSONObject()
                .put("updatedAt", nowMs)
                .put("tracks", JSONArray(tracks.map { it.json() }))
                .toString()
            val dest = File(popularDir, "$country-$artistId.json")
            val tmp = File(popularDir, "$country-$artistId.json.tmp")
            tmp.writeText(payload)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                dest.writeText(payload)
                tmp.delete()
            }
        }
    }

    fun popular(artist: Artist, nowMs: Long = System.currentTimeMillis()): List<Track> {
        require(valid(artist.id))
        val cachedList = cachedPopular(artist.id, nowMs)
        if (cachedList.isNotEmpty()) return cachedList
        val c = URL("https://music.apple.com/$country/artist/" + artist.id).openConnection() as HttpURLConnection
        val ranked = try {
            c.connectTimeout = 4500
            c.readTimeout = 8000
            c.instanceFollowRedirects = true
            c.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36",
            )
            if (c.responseCode !in 200..299) return emptyList()
            val marker = "id=\"serialized-server-data\""
            val html = c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                var markerPos = -1
                buildString {
                    while (length < 3_500_000) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        append(buf, 0, n)
                        if (markerPos < 0) {
                            markerPos = indexOf(marker)
                        }
                        if (markerPos >= 0 && indexOf("</script>", markerPos) > markerPos) {
                            break
                        }
                    }
                }
            }
            topTracks(html, artist)
        } finally {
            c.disconnect()
        }
        if (ranked.isEmpty()) return emptyList()
        val hydrated = hydrateTopTracks(ranked, runCatching { lookupTracks(ranked.map { it.id }) }.getOrDefault(emptyList()))
        savePopular(artist.id, hydrated, nowMs)
        return hydrated
    }

    fun songs(id: String): List<Track> = parse(get("lookup?id=$id&entity=song&limit=200"))
    fun albums(id: String): List<String> = get("lookup?id=$id&entity=album&limit=200").map { it.optString("collectionId") }.filter(::valid).distinct()
    fun albumSongs(ids: List<String>): List<Track> = parse(get("lookup?id=" + ids.joinToString(",") + "&entity=song&limit=200"))

    fun cachedEntry(id: String, nowMs: Long = System.currentTimeMillis()): CachedCatalog? {
        val f = File(dir, "$country-$id.json")
        if (!f.exists()) return null
        return runCatching {
            val raw = f.readText().trim()
            if (raw.isEmpty()) return@runCatching null
            val deep: Boolean
            val updatedAt: Long
            val arr: JSONArray
            if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                deep = obj.optBoolean("deep", false)
                updatedAt = obj.optLong("updatedAt", f.lastModified()).takeIf { it > 0L } ?: f.lastModified()
                arr = obj.optJSONArray("tracks") ?: JSONArray()
            } else {
                deep = false
                updatedAt = f.lastModified()
                arr = JSONArray(raw)
            }
            val ttlDays = cacheTtlDays
            if (ttlDays > 0 && nowMs - updatedAt > ttlDays.toLong() * 86_400_000L) {
                return@runCatching null
            }
            val tracks = List(arr.length()) { Track.read(arr.getJSONArray(it)) }
            if (tracks.isEmpty()) null else CachedCatalog(tracks = tracks, deep = deep, updatedAt = updatedAt)
        }.getOrNull()
    }

    fun cached(id: String, nowMs: Long = System.currentTimeMillis()): List<Track> =
        cachedEntry(id, nowMs)?.tracks.orEmpty()

    fun save(id: String, t: List<Track>, deep: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        if (t.isEmpty()) return
        runCatching {
            dir.mkdirs()
            val payload = JSONObject()
                .put("deep", deep)
                .put("updatedAt", nowMs)
                .put("tracks", JSONArray(t.map { it.json() }))
                .toString()
            val dest = File(dir, "$country-$id.json")
            val tmp = File(dir, "$country-$id.json.tmp")
            tmp.writeText(payload)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                dest.writeText(payload)
                tmp.delete()
            }
        }
    }

    fun deleteArtistCache(id: String): Boolean =
        runCatching { File(dir, "$country-$id.json").delete() }.getOrDefault(false)

    fun inspectCache(): CacheStats {
        var artistFiles = 0
        var deepArtistFiles = 0
        var totalCatalogTracks = 0
        var artistBytes = 0L
        var oldest = Long.MAX_VALUE
        var newest = 0L

        dir.listFiles()?.forEach { f ->
            if (!f.isFile || !f.name.endsWith(".json")) return@forEach
            artistFiles++
            artistBytes += f.length()
            runCatching {
                val raw = f.readText().trim()
                val updatedAt: Long
                val count: Int
                val deep: Boolean
                if (raw.startsWith("{")) {
                    val obj = JSONObject(raw)
                    deep = obj.optBoolean("deep", false)
                    updatedAt = obj.optLong("updatedAt", f.lastModified()).takeIf { it > 0L } ?: f.lastModified()
                    count = obj.optJSONArray("tracks")?.length() ?: 0
                } else {
                    deep = false
                    updatedAt = f.lastModified()
                    count = JSONArray(raw).length()
                }
                if (deep) deepArtistFiles++
                totalCatalogTracks += count
                if (updatedAt > 0L) {
                    if (updatedAt < oldest) oldest = updatedAt
                    if (updatedAt > newest) newest = updatedAt
                }
            }
        }

        popularDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".json")) {
                artistBytes += f.length()
            }
        }

        var portraitFiles = 0
        var portraitBytes = 0L
        portraitDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                portraitFiles++
                portraitBytes += f.length()
            }
        }

        var playlistFiles = 0
        var playlistBytes = 0L
        playlistDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                playlistFiles++
                playlistBytes += f.length()
            }
        }

        return CacheStats(
            artistFiles = artistFiles,
            deepArtistFiles = deepArtistFiles,
            totalCatalogTracks = totalCatalogTracks,
            artistBytes = artistBytes,
            portraitFiles = portraitFiles,
            portraitBytes = portraitBytes,
            playlistFiles = playlistFiles,
            playlistBytes = playlistBytes,
            oldestArtistUpdatedAt = if (oldest == Long.MAX_VALUE) 0L else oldest,
            newestArtistUpdatedAt = newest,
        )
    }

    private fun deleteFilesIn(folder: File, predicate: (File) -> Boolean = { it.isFile }): Int {
        var removed = 0
        folder.listFiles()?.forEach { f ->
            if (f.isFile && predicate(f) && runCatching { f.delete() }.getOrDefault(false)) {
                removed++
            }
        }
        return removed
    }

    fun clearArtistCatalogCache(): Int {
        albumCache.clear()
        return deleteFilesIn(dir) { it.name.endsWith(".json") || it.name.endsWith(".tmp") } +
            deleteFilesIn(popularDir) { it.name.endsWith(".json") || it.name.endsWith(".tmp") }
    }
    fun clearPortraitCache(): Int = deleteFilesIn(portraitDir)
    fun clearPlaylistCache(): Int = deleteFilesIn(playlistDir)
    fun clearAllCache(): Int = clearArtistCatalogCache() + clearPortraitCache() + clearPlaylistCache()
}

internal sealed class AlbumFetchOutcome {
    data class Success(val tracks: List<Track>, val durationMs: Long) : AlbumFetchOutcome()
    object Empty : AlbumFetchOutcome()
    object Failed : AlbumFetchOutcome()
}

/**
 * Region-scoped in-memory album cache with concurrent in-flight request coalescing and short failure backoff:
 * - Keys by `"$region-$albumId"` and `"$region-song-$songId"` so IDs never bleed across storefronts.
 * - Multiple threads opening the same album concurrently wait on ONE in-flight fetch.
 * - Distinguishes `Success` (LRU max 24), `Empty` (5 min), and `Failed` (20 s backoff, auto-recovers).
 */
internal class InFlightAlbumCache(
    private val maxEntries: Int = 24,
    private val emptyTtlMs: Long = 5L * 60_000L,
    private val failureBackoffMs: Long = 20_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Pair<List<Track>, Long>>()
    private val emptyUntil = HashMap<String, Long>()
    private val failedUntil = HashMap<String, Long>()
    private val inFlight = HashMap<String, java.util.concurrent.CompletableFuture<Pair<List<Track>, Long>>>()

    private val songAlbumCache = LinkedHashMap<String, String>()
    private val songFailedUntil = HashMap<String, Long>()
    private val songInFlight = HashMap<String, java.util.concurrent.CompletableFuture<String?>>()

    fun getAlbum(region: String, albumId: String, fetch: () -> AlbumFetchOutcome): Pair<List<Track>, Long> {
        val key = "$region-$albumId"
        val now = clock()
        var owner = false
        val future: java.util.concurrent.CompletableFuture<Pair<List<Track>, Long>> = synchronized(lock) {
            entries[key]?.let { return it }
            val emptyExp = emptyUntil[key]
            if (emptyExp != null && now < emptyExp) return emptyList<Track>() to 0L
            val failExp = failedUntil[key]
            if (failExp != null && now < failExp) return emptyList<Track>() to 0L
            inFlight[key]?.let { return@synchronized it }
            owner = true
            java.util.concurrent.CompletableFuture<Pair<List<Track>, Long>>().also { inFlight[key] = it }
        }
        if (!owner) return runCatching { future.get() }.getOrDefault(emptyList<Track>() to 0L)
        val outcome = runCatching { fetch() }.getOrDefault(AlbumFetchOutcome.Failed)
        val result = when (outcome) {
            is AlbumFetchOutcome.Success -> outcome.tracks to outcome.durationMs
            AlbumFetchOutcome.Empty, AlbumFetchOutcome.Failed -> emptyList<Track>() to 0L
        }
        synchronized(lock) {
            inFlight.remove(key)
            val doneAt = clock()
            when (outcome) {
                is AlbumFetchOutcome.Success -> {
                    emptyUntil.remove(key)
                    failedUntil.remove(key)
                    entries[key] = result
                    while (entries.size > maxEntries) entries.remove(entries.keys.first())
                }
                AlbumFetchOutcome.Empty -> {
                    failedUntil.remove(key)
                    emptyUntil[key] = doneAt + emptyTtlMs
                }
                AlbumFetchOutcome.Failed -> {
                    failedUntil[key] = doneAt + failureBackoffMs
                }
            }
        }
        future.complete(result)
        return result
    }

    fun resolveSongAlbumId(region: String, songId: String, lookup: () -> String?): String? {
        val key = "$region-song-$songId"
        val now = clock()
        var owner = false
        val future: java.util.concurrent.CompletableFuture<String?> = synchronized(lock) {
            songAlbumCache[key]?.let { return it.ifEmpty { null } }
            val failExp = songFailedUntil[key]
            if (failExp != null && now < failExp) return null
            songInFlight[key]?.let { return@synchronized it }
            owner = true
            java.util.concurrent.CompletableFuture<String?>().also { songInFlight[key] = it }
        }
        if (!owner) return runCatching { future.get() }.getOrNull()
        val resolved = runCatching { lookup() }.getOrNull()
        synchronized(lock) {
            songInFlight.remove(key)
            val doneAt = clock()
            if (resolved == null) {
                songFailedUntil[key] = doneAt + failureBackoffMs
            } else {
                songFailedUntil.remove(key)
                songAlbumCache[key] = resolved
                while (songAlbumCache.size > maxEntries * 2) songAlbumCache.remove(songAlbumCache.keys.first())
            }
        }
        future.complete(resolved)
        return resolved?.ifEmpty { null }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        emptyUntil.clear()
        failedUntil.clear()
        songAlbumCache.clear()
        songFailedUntil.clear()
    }
}

internal fun albumPage(id:String,html:String):Pair<List<Track>,Long> {
    val empty=emptyList<Track>() to 0L
    val marker="id=\"serialized-server-data\""
    if(!html.contains(marker)) return empty
    val data=JSONObject(html.substringAfter(marker).substringAfter('>').substringBefore("</script>"))
        .getJSONArray("data").getJSONObject(0).getJSONObject("data").getJSONArray("sections")
    val sections=List(data.length()){data.getJSONObject(it)}
    val header=sections.firstOrNull { it.optString("id")=="album-detail-header-section - $id" }
        ?.optJSONArray("items")?.optJSONObject(0) ?: return empty
    fun JSONObject.adam()=optJSONObject("identifiers")?.optString("storeAdamID").orEmpty()
    if(header.optJSONObject("contentDescriptor")?.adam()!=id) return empty
    val album=header.optString("title")
    val tracks=mutableListOf<Track>()
    var duration=0L
    for(section in sections.filter { it.optString("id")=="track-list - $id" }) {
        val items=section.getJSONArray("items")
        repeat(items.length()) { index ->
            val row=items.getJSONObject(index)
            val desc=row.optJSONObject("contentDescriptor") ?: return@repeat
            if(desc.optString("kind")!="song" || row.optBoolean("isDisabled") || !valid(desc.adam())) return@repeat
            val links=row.optJSONArray("subtitleLinks")?.takeIf { it.length()>0 } ?: header.optJSONArray("subtitleLinks") ?: return@repeat
            val artists=List(links.length()) { links.getJSONObject(it) }.mapNotNull { link ->
                val dest=link.optJSONObject("segue")?.optJSONObject("destination")?.optJSONObject("contentDescriptor")
                if(dest?.optString("kind")=="artist" && valid(dest.adam())) dest.adam() to link.optString("title") else null
            }
            val lead=artists.firstOrNull() ?: return@repeat
            duration+=row.optLong("duration")
            tracks+=Track(desc.adam(),row.optString("title"),lead.first,artists.joinToString(" & "){it.second},
                album=album,albumId=id,disc=row.optInt("discNumber",1),number=row.optInt("trackNumber",index+1))
        }
    }
    return tracks.distinctBy { it.id }.sortedWith(compareBy({it.disc},{it.number})) to duration
}
