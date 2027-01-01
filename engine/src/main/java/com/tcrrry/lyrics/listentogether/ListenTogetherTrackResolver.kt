package com.tcrrry.lyrics.listentogether

import com.tcrrry.lyrics.sources.LyricsTraffic
import com.tcrrry.playlisttools.LibraryPlaylistReader
import com.tcrrry.playlisttools.PlaylistModels
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Resolves single songs, albums, and playlists from Apple Music UI objects or pasted URLs
 * into ordered Apple Music catalog song IDs suitable for Listen Together queue sharing.
 */
internal object ListenTogetherTrackResolver {
    const val MAX_SHARED_TRACKS = 200
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private val URL_IN_TEXT_PATTERN =
        Regex("https://music\\.apple\\.com/[A-Za-z0-9._~:/?#@!$&'*+,;=%-]+", RegexOption.IGNORE_CASE)
    private val PLAYLIST_ID_PATTERN = Regex("\\bpl\\.[A-Za-z0-9-]+\\b", RegexOption.IGNORE_CASE)
    private val PLAY_PARAMS_SONG_PATTERN =
        Regex("\"playParams\"\\s*:\\s*\\{[^}]*\"id\"\\s*:\\s*\"([0-9]{4,20})\"[^}]*\"kind\"\\s*:\\s*\"song\"", RegexOption.IGNORE_CASE)
    private val PLAY_PARAMS_SONG_ALT_PATTERN =
        Regex("\"playParams\"\\s*:\\s*\\{[^}]*\"kind\"\\s*:\\s*\"song\"[^}]*\"id\"\\s*:\\s*\"([0-9]{4,20})\"", RegexOption.IGNORE_CASE)
    private val SONG_ENTITY_ID_PATTERN =
        Regex("\"id\"\\s*:\\s*\"([0-9]{5,20})\"\\s*,\\s*\"type\"\\s*:\\s*\"songs\"")
    private val OG_TITLE_PATTERN =
        Regex("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val HTML_TITLE_PATTERN =
        Regex("<title>([^<]+)</title>", RegexOption.IGNORE_CASE)

    data class ResolvedQueuePayload(
        val kind: String,
        val title: String,
        val songs: List<String>,
        val skippedCount: Int = 0,
    )

    sealed class ParsedLink {
        data class Song(val id: String) : ParsedLink()
        data class Album(val id: String, val storefront: String) : ParsedLink()
        data class Playlist(val id: String, val storefront: String) : ParsedLink()
    }

    fun parseLink(raw: String): ParsedLink? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (RoomState.isSong(trimmed)) return ParsedLink.Song(trimmed)

        val candidateUrl = if (trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            URL_IN_TEXT_PATTERN.find(trimmed)?.value
        }

        if (candidateUrl != null) {
            try {
                val link = URI.create(candidateUrl)
                if ("https".equals(link.scheme, ignoreCase = true) &&
                    "music.apple.com".equals(link.host, ignoreCase = true)
                ) {
                    val query = link.rawQuery
                    if (query != null) {
                        for (parameter in query.split("&")) {
                            if (parameter.startsWith("i=")) {
                                val songId = parameter.substring(2)
                                if (RoomState.isSong(songId)) return ParsedLink.Song(songId)
                            }
                        }
                    }
                    val path = link.path?.trimEnd('/') ?: return null
                    val segments = path.split('/').filter { it.isNotEmpty() }
                    val storefront = segments.firstOrNull()?.takeIf { it.length == 2 && it.all(Char::isLetter) }?.lowercase() ?: "us"
                    val songIdx = segments.indexOf("song")
                    if (songIdx >= 0) {
                        val tail = segments.getOrNull(songIdx + 2) ?: segments.lastOrNull()
                        if (RoomState.isSong(tail)) return ParsedLink.Song(tail!!)
                    }
                    val albumIdx = segments.indexOf("album")
                    if (albumIdx >= 0) {
                        val tail = segments.lastOrNull()
                        if (RoomState.isSong(tail)) return ParsedLink.Album(tail!!, storefront)
                    }
                    val plIdx = segments.indexOf("playlist")
                    if (plIdx >= 0) {
                        val tail = segments.lastOrNull()
                        if (!tail.isNullOrBlank() && tail.startsWith("pl.", ignoreCase = true)) {
                            return ParsedLink.Playlist(tail, storefront)
                        }
                    }
                }
            } catch (_: IllegalArgumentException) {
            }
        }

        PLAYLIST_ID_PATTERN.find(trimmed)?.value?.let { plId ->
            return ParsedLink.Playlist(plId, "cn")
        }
        return null
    }

    fun resolveLink(raw: String, reader: LibraryPlaylistReader?): ResolvedQueuePayload? {
        val parsed = parseLink(raw) ?: return null
        return when (parsed) {
            is ParsedLink.Song -> ResolvedQueuePayload("song", parsed.id, listOf(parsed.id), 0)
            is ParsedLink.Album -> lookupOnlineAlbum(parsed.id, parsed.storefront)
            is ParsedLink.Playlist -> {
                val local = runCatching {
                    reader?.readPlaylistForExport(0L, "", parsed.id, "")
                }.getOrNull()
                if (local != null && local.tracks.isNotEmpty()) {
                    fromTracks("playlist", local.summary.title, local.tracks)
                } else {
                    lookupOnlinePlaylist(parsed.id, parsed.storefront)
                }
            }
        }
    }

    fun resolveActionSheetTarget(target: Any, reader: LibraryPlaylistReader?): ResolvedQueuePayload? {
        val className = target.javaClass.name
        val title = callString(target, "getTitle").trim()

        if (className == "com.apple.android.music.model.PlaylistCollectionItem") {
            val pid = callLong(target, "getPersistentId", 0L)
            val cloudId = callString(target, "getCloudId").ifEmpty { callString(target, "getLibraryPlaylistId") }
            val globalId = callString(target, "getGlobalId")
            val local = runCatching {
                reader?.readPlaylistForExport(pid, cloudId, globalId, title)
            }.getOrNull()
            if (local != null && local.tracks.isNotEmpty()) {
                return fromTracks("playlist", local.summary.title.ifBlank { title }, local.tracks)
            }
            val url = callString(target, "getUrl").ifEmpty { callString(target, "getShortUrl") }
            val parsed = parseLink(url) as? ParsedLink.Playlist
                ?: globalId.takeIf { it.startsWith("pl.", ignoreCase = true) }?.let { ParsedLink.Playlist(it, "cn") }
                ?: return null
            return lookupOnlinePlaylist(parsed.id, parsed.storefront, fallbackTitle = title)
        }

        if (className == "com.apple.android.music.model.AlbumCollectionItem") {
            val localTracks = runCatching { reader?.readAlbumTracksFromItem(target) }.getOrNull().orEmpty()
            if (localTracks.isNotEmpty()) {
                return fromTracks("album", title.ifBlank { localTracks.first().album }, localTracks)
            }
            val url = callString(target, "getUrl").ifEmpty { callString(target, "getShortUrl") }
            val parsed = parseLink(url) as? ParsedLink.Album
            val albumId = parsed?.id ?: listOf(
                callString(target, "getId"),
                callString(target, "getCloudId"),
                callLong(target, "getAssetAdamId", 0L).takeIf { it > 0L }?.toString().orEmpty(),
            ).firstOrNull { RoomState.isSong(it) } ?: return null
            return lookupOnlineAlbum(albumId, parsed?.storefront ?: "cn", fallbackTitle = title)
        }

        val candidates = listOf(
            callString(target, "getSubscriptionStoreId"),
            callLong(target, "getAssetAdamId", 0L).takeIf { it > 0L }?.toString().orEmpty(),
            callString(target, "getId"),
            callString(target, "getUrl"),
            callString(target, "getShortUrl"),
        )
        val songId = candidates.firstNotNullOfOrNull { (parseLink(it) as? ParsedLink.Song)?.id } ?: return null
        val displayTitle = title.ifBlank { callString(target, "getNowPlayingTitle") }.ifBlank { songId }
        return ResolvedQueuePayload("song", displayTitle, listOf(songId), 0)
    }

    fun fromTracks(kind: String, rawTitle: String, tracks: List<PlaylistModels.PlaylistTrack>): ResolvedQueuePayload? {
        val ids = LinkedHashSet<String>()
        var skipped = 0
        for (track in tracks) {
            val candidate = track.appleMusicId.takeIf { RoomState.isSong(it) }
                ?: (parseLink(track.url) as? ParsedLink.Song)?.id
            if (candidate != null) {
                if (ids.size < MAX_SHARED_TRACKS) ids += candidate else skipped++
            } else {
                skipped++
            }
        }
        if (ids.isEmpty()) return null
        val label = rawTitle.trim().ifBlank { if (kind == "album") "未知专辑" else "未命名歌单" }
        return ResolvedQueuePayload(kind, label.take(120), ids.toList(), skipped)
    }

    fun extractSongsFromItunesLookupJson(jsonText: String, fallbackTitle: String = ""): ResolvedQueuePayload? {
        val root = try {
            JSONObject(jsonText)
        } catch (_: Exception) {
            return null
        }
        val results = root.optJSONArray("results") ?: return null
        var collectionName = fallbackTitle
        val tracks = ArrayList<Triple<Int, Int, String>>()
        var skipped = 0
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val wrapper = item.optString("wrapperType")
            if (wrapper == "collection") {
                val name = item.optString("collectionName").trim()
                if (name.isNotEmpty()) collectionName = name
                continue
            }
            if (wrapper == "track" || item.optString("kind") == "song") {
                val id = item.optLong("trackId", 0L)
                if (id > 0L) {
                    val disc = item.optInt("discNumber", 1)
                    val track = item.optInt("trackNumber", i + 1)
                    tracks += Triple(disc, track, id.toString())
                } else {
                    skipped++
                }
            }
        }
        if (tracks.isEmpty()) return null
        val ordered = tracks.sortedWith(compareBy<Triple<Int, Int, String>>({ it.first }, { it.second }))
            .map { it.third }
            .distinct()
        val limited = ordered.take(MAX_SHARED_TRACKS)
        skipped += (ordered.size - limited.size).coerceAtLeast(0)
        return ResolvedQueuePayload("album", collectionName.ifBlank { "未知专辑" }.take(120), limited, skipped)
    }

    fun extractSongsFromAppleMusicHtml(html: String, fallbackTitle: String = ""): ResolvedQueuePayload? {
        val playParamMatches = (PLAY_PARAMS_SONG_PATTERN.findAll(html) + PLAY_PARAMS_SONG_ALT_PATTERN.findAll(html))
            .sortedBy { it.range.first }
            .toList()
        val chosenMatches = if (playParamMatches.isNotEmpty()) {
            playParamMatches
        } else {
            SONG_ENTITY_ID_PATTERN.findAll(html).toList()
        }
        val ids = LinkedHashSet<String>()
        for (match in chosenMatches) {
            val id = match.groupValues.getOrNull(1)
            if (id != null && RoomState.isSong(id)) {
                ids.add(id)
                if (ids.size >= MAX_SHARED_TRACKS) break
            }
        }
        if (ids.isEmpty()) return null
        val ogTitle = OG_TITLE_PATTERN.find(html)?.groupValues?.getOrNull(1)?.trim()
        val htmlTitle = HTML_TITLE_PATTERN.find(html)?.groupValues?.getOrNull(1)?.trim()
        val cleaned = cleanWebTitle(ogTitle ?: htmlTitle ?: fallbackTitle).ifBlank { "Apple Music 歌单" }
        return ResolvedQueuePayload("playlist", cleaned.take(120), ids.toList(), 0)
    }

    private fun cleanWebTitle(raw: String): String = raw
        .replace(Regex("\\s*-\\s*Apple\\s*Music.*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s*-\\s*Playlist.*$", RegexOption.IGNORE_CASE), "")
        .replace("&amp;", "&")
        .replace("&#39;", "'")
        .replace("&quot;", "\"")
        .trim()

    private fun lookupOnlineAlbum(albumId: String, storefront: String, fallbackTitle: String = ""): ResolvedQueuePayload? {
        val urls = listOf(
            "https://itunes.apple.com/lookup?id=$albumId&entity=song&limit=200&country=$storefront",
            "https://itunes.apple.com/lookup?id=$albumId&entity=song&limit=200",
        )
        for (endpoint in urls) {
            val body = httpGet(endpoint) ?: continue
            val parsed = extractSongsFromItunesLookupJson(body, fallbackTitle)
            if (parsed != null) return parsed
        }
        return null
    }

    private fun lookupOnlinePlaylist(playlistId: String, storefront: String, fallbackTitle: String = ""): ResolvedQueuePayload? {
        val body = httpGet("https://music.apple.com/$storefront/playlist/$playlistId") ?: return null
        return extractSongsFromAppleMusicHtml(body, fallbackTitle)
    }

    private fun httpGet(rawUrl: String): String? = runCatching {
        LyricsTraffic.begin(LyricsTraffic.Source.OTHER)
        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        }
        try {
            if (conn.responseCode in 200..299) {
                LyricsTraffic.count(conn.inputStream, LyricsTraffic.Source.OTHER).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun callString(target: Any, methodName: String): String =
        (runCatching { target.javaClass.getMethod(methodName).invoke(target) }.getOrNull() as? String).orEmpty()

    private fun callLong(target: Any, methodName: String, fallback: Long): Long =
        (runCatching { target.javaClass.getMethod(methodName).invoke(target) }.getOrNull() as? Number)?.toLong() ?: fallback
}
