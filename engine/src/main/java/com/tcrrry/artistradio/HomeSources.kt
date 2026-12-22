package com.tcrrry.artistradio

import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration

internal data class FanItem(val id: String, val album: Boolean)
internal data class ArtistShelf(
    val station: String = "",
    val fans: List<FanItem> = emptyList(),
    val displayName: String = "",
    val artistId: String = "",
) {
    val available get() = station.isNotEmpty() || fans.isNotEmpty()
    fun summary() = listOfNotNull(
        if (station.isNotEmpty()) "与类似艺人电台" else null,
        if (fans.isNotEmpty()) "粉丝喜爱 · ${fans.size} 项" else null,
    ).joinToString(" / ").ifEmpty { "AM 主页未加载这位歌手的推荐" }
}

private val bidiChars = Regex("[\u200e\u200f\u200b\u2066-\u2069]")
private val outerQuotes = Regex("""^[「『“"'《]+|[」』”"'》]+$""")
internal fun shelfKey(text: String): String =
    norm(text).replace(bidiChars, "").replace(outerQuotes, "").trim()

private val artistSuffix = Regex(
    """(?i)^(.+?)\s*(?:与类似艺人|和类似艺人|與類似藝人|與相似藝人|与相似艺人|\s*&\s*similar artists|\s+and\s+similar artists)(?:电台|電台|廣播電台|\s*radio)?$""",
)
private val fanSuffix = Regex(
    """^(.+?)\s*(?:的粉丝喜爱的内容|的粉絲喜愛的內容|的粉丝也听|的粉絲也聽|的粉丝也喜欢|的粉絲也喜歡|的乐迷喜爱的内容|的樂迷喜愛的內容)$""",
)
private val fanEnglish = Regex("""(?i)^fans of (.+?) (?:also like|also listen to|love|also love)$""")

private fun entries(raw: Any?): List<Any> = when (raw) {
    is Array<*> -> raw.filterNotNull()
    is List<*> -> raw.filterNotNull()
    else -> emptyList()
}

private fun relationshipEntities(row: Any, key: String): List<Any> {
    val links = call(row, "getRelationships") as? Map<*, *> ?: return emptyList()
    val relation = links[key] ?: return emptyList()
    return entries(call(relation, "getEntities"))
}

/**
 * In AM 1635 `ListenNowEpoxyController`, `contents` holds the actual shelf cards while
 * `primary-content` holds the header's seed entity (e.g. the seed Artist or Album).
 * Only fall back to `primary-content` when `contents` is absent so the seed item is never
 * mixed into real `contents` recommendations.
 */
private fun contentEntities(row: Any): List<Any> {
    val contents = relationshipEntities(row, "contents")
    if (contents.isNotEmpty()) return contents
    val primary = relationshipEntities(row, "primary-content")
    if (primary.isNotEmpty()) return primary
    return entries(call(row, "getEntities"))
}

/**
 * Resolves a numeric catalog ID from catalog entities (`Song`/`Album`) as well as
 * library-backed entities (`LibraryAlbum`/`LibrarySong`, whose `getId()` is `l.xxx`).
 */
internal fun catalogEntityId(item: Any): String {
    value(item, "getId").takeIf(::valid)?.let { return it }
    value(item, "catalogId").takeIf(::valid)?.let { return it }
    val attrs = call(item, "getAttributes")
    val playParams = attrs?.let { call(it, "getPlayParams") }
    if (playParams != null) {
        value(playParams, "getCatalogId").takeIf(::valid)?.let { return it }
        value(playParams, "getId").takeIf(::valid)?.let { return it }
    }
    val catalogRel = relationshipEntities(item, "catalog").firstOrNull()
    if (catalogRel != null) {
        value(catalogRel, "getId").takeIf(::valid)?.let { return it }
    }
    val meta = call(item, "getMeta")
    if (meta != null) {
        entries(call(meta, "getCatalogIds")).firstNotNullOfOrNull { it.toString().trim().takeIf(::valid) }?.let { return it }
    }
    return ""
}

private fun isArtistEntity(item: Any): Boolean {
    val type = value(item, "getType").lowercase()
    val kind = item.javaClass.simpleName
    return kind == "Artist" || kind == "LibraryArtist" || type == "artists" || type == "library-artists"
}

private fun primarySeedArtist(row: Any): Pair<String, String>? {
    val seed = relationshipEntities(row, "primary-content").firstOrNull(::isArtistEntity) ?: return null
    val id = catalogEntityId(seed)
    val name = value(seed, "getTitle").ifBlank { value(seed, "getName") }.trim()
    if (id.isEmpty() && name.isEmpty()) return null
    return id to name
}

private fun mergeShelf(old: ArtistShelf?, incoming: ArtistShelf): ArtistShelf {
    if (old == null) return incoming
    val mergedFans = if (incoming.fans.isNotEmpty()) incoming.fans else old.fans
    return ArtistShelf(
        station = incoming.station.ifEmpty { old.station },
        fans = mergedFans,
        displayName = incoming.displayName.ifBlank { old.displayName },
        artistId = incoming.artistId.ifBlank { old.artistId },
    )
}

internal fun mergeShelves(
    existing: Map<String, ArtistShelf>,
    incoming: Map<String, ArtistShelf>,
): Map<String, ArtistShelf> {
    if (incoming.isEmpty()) return existing
    if (existing.isEmpty()) return incoming
    val merged = LinkedHashMap<String, ArtistShelf>(existing)
    for ((key, shelf) in incoming) {
        merged[key] = mergeShelf(merged[key], shelf)
    }
    return merged
}

internal fun readShelves(rows: List<*>): Map<String, ArtistShelf> {
    val result = linkedMapOf<String, ArtistShelf>()
    for (row in rows.filterNotNull().take(160)) {
        val rawRowTitle = value(row, "getTitle").trim()
        val title = shelfKey(rawRowTitle)
        val rawFanArtist = (fanSuffix.matchEntire(rawRowTitle) ?: fanEnglish.matchEntire(rawRowTitle))
            ?.groupValues?.get(1)?.replace(bidiChars, "")?.replace(outerQuotes, "")?.trim().orEmpty()
        val artistKey = (fanSuffix.matchEntire(title) ?: fanEnglish.matchEntire(title))
            ?.groupValues?.get(1)?.let(::shelfKey).orEmpty()
        val seedArtist = primarySeedArtist(row)
        val seedArtistId = seedArtist?.first.orEmpty()
        val seedArtistName = seedArtist?.second.orEmpty()
        val effectiveKey = artistKey.ifEmpty { if (seedArtistName.isNotBlank() && rawFanArtist.isNotBlank()) shelfKey(seedArtistName) else "" }
        val fans = mutableListOf<FanItem>()
        for (item in contentEntities(row).take(80)) {
            val rawId = value(item, "getId")
            if (rawId.startsWith("ra.")) {
                val rawItemTitle = value(item, "getTitle").trim()
                val rawArtistName = artistSuffix.matchEntire(rawItemTitle.replace(bidiChars, ""))
                    ?.groupValues?.get(1)?.replace(outerQuotes, "")?.trim().orEmpty()
                val nameKey = artistSuffix.matchEntire(shelfKey(rawItemTitle))
                    ?.groupValues?.get(1)?.let(::shelfKey) ?: continue
                if (nameKey.isNotBlank()) {
                    val incoming = ArtistShelf(
                        station = rawId,
                        displayName = rawArtistName.ifBlank { nameKey },
                    )
                    result[nameKey] = mergeShelf(result[nameKey], incoming)
                }
            } else if (effectiveKey.isNotBlank()) {
                val catalogId = catalogEntityId(item)
                if (!valid(catalogId)) continue
                val type = value(item, "getType").lowercase()
                val kind = item.javaClass.simpleName
                when {
                    kind == "Song" || kind == "LibrarySong" || type == "songs" || type == "library-songs" ->
                        fans += FanItem(catalogId, false)
                    kind == "Album" || kind == "LibraryAlbum" || type == "albums" || type == "library-albums" ->
                        fans += FanItem(catalogId, true)
                }
            }
        }
        if (effectiveKey.isNotBlank() && fans.isNotEmpty()) {
            val shelf = ArtistShelf(
                fans = fans.distinct(),
                displayName = seedArtistName.ifBlank { rawFanArtist }.ifBlank { effectiveKey },
                artistId = seedArtistId,
            )
            result[effectiveKey] = mergeShelf(result[effectiveKey], shelf)
            val seedNameKey = shelfKey(seedArtistName)
            if (seedNameKey.isNotBlank() && seedNameKey != effectiveKey) {
                result[seedNameKey] = mergeShelf(result[seedNameKey], shelf)
            }
        }
    }
    return result
}

// Only retain matched names and catalog IDs for the current home feed in this account.
internal class HomeSources(private val app: ArtistRadio) {
    @Volatile private var shelves: Map<String, ArtistShelf> = emptyMap()
    @Volatile private var byArtistId: Map<String, String> = emptyMap()

    fun clear() {
        shelves = emptyMap()
        byArtistId = emptyMap()
    }

    internal fun applySnapshot(incoming: Map<String, ArtistShelf>) {
        if (incoming.isEmpty()) return
        val merged = mergeShelves(shelves, incoming)
        val idIndex = LinkedHashMap<String, String>()
        for ((k, v) in merged) {
            if (valid(v.artistId)) idIndex[v.artistId] = k
        }
        shelves = merged
        byArtistId = idIndex
    }

    fun find(name: String, artistId: String = ""): ArtistShelf {
        val key = shelfKey(name)
        val byName = if (key.isNotEmpty()) shelves[key] else null
        val byId = if (valid(artistId)) byArtistId[artistId]?.let { shelves[it] } else null
        return when {
            byName != null && byId != null && byName != byId -> mergeShelf(byName, byId)
            byName != null -> byName
            byId != null -> byId
            else -> ArtistShelf()
        }
    }

    fun status(): String =
        "首页已识别 ${shelves.values.count { it.station.isNotEmpty() }} 个类似艺人台 · " +
            "${shelves.values.count { it.fans.isNotEmpty() }} 组粉丝喜爱"

    fun diagnosticSummary(maxNames: Int = 8): String {
        val header = status()
        if (shelves.isEmpty()) return "$header\n（请先打开 Apple Music 主页并向下浏览加载推荐栏目）"
        val entries = shelves.entries.distinctBy { it.value.displayName.ifBlank { it.key }.lowercase() }.take(maxNames)
        val listed = entries.joinToString("、") { (k, v) ->
            val label = v.displayName.ifBlank { k }
            val tag = when {
                v.station.isNotEmpty() && v.fans.isNotEmpty() -> "电台+粉丝"
                v.station.isNotEmpty() -> "电台"
                else -> "粉丝 ${v.fans.size}"
            }
            "$label（$tag）"
        }
        val extra = (shelves.size - entries.size).coerceAtLeast(0)
        val tail = if (extra > 0) " 等共 ${shelves.size} 位" else ""
        return "$header\n已命中：$listed$tail"
    }

    fun attach(reg: MutableList<PluginRegistration>) {
        val type = app.host.hostClassLoader.loadClass("com.apple.android.music.listennow.ListenNowEpoxyController")
        val method = type.declaredMethods.single { it.name == "buildModels" && it.parameterTypes.firstOrNull() == List::class.java }
        reg += app.host.hooks.observe(method, object : PluginObserver {
            override fun after(c: PluginObservation) {
                if (app.stopped) return
                val rows = c.arguments?.firstOrNull() as? List<*> ?: return
                if (rows.isEmpty()) return
                val gen = app.accountGeneration
                runCatching {
                    val result = readShelves(rows)
                    if (result.isNotEmpty() && gen == app.accountGeneration && !app.stopped) {
                        applySnapshot(result)
                    }
                }
            }
        })
    }
}

internal fun Catalog.fanTracks(items: List<FanItem>): List<Track> {
    val songs = lookupTracks(items.filterNot { it.album }.map { it.id }).associateBy { it.id }
    // Chunk 4 albums per iTunes Lookup request so limit=200 never truncates tracks from later albums.
    val albums = items.filter { it.album }.map { it.id }.distinct().take(24).chunked(4).flatMap {
        runCatching { albumSongs(it) }.getOrDefault(emptyList())
    }.groupBy { it.albumId }
    // Round robin: one large album must not consume the entire shelf.
    val parts = items.map { if (it.album) albums[it.id].orEmpty() else listOfNotNull(songs[it.id]) }
    return (0 until (parts.maxOfOrNull { it.size } ?: 0)).flatMap { i -> parts.mapNotNull { it.getOrNull(i) } }
}
