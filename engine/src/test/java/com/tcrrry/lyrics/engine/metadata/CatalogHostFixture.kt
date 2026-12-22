@file:Suppress("UNUSED_PARAMETER")
package io.github.proify.lyricon.amprovider.xposed

import android.view.View

// Test-only subset of the signatures verified against host-applemusic 7.1.0-1635.
class MediaMetadataCache {
    class Metadata(val id: String, val title: String?, artist: String?, genre: String?,
        a: String?, b: String?, c: String?, known: Boolean, duration: Long, queue: Long)
}
class AppleInternalCatalogResolver(private val contentUiLanguageSelection: Int) {
    enum class LocalizedEntityType { SONG }
    enum class RequestPriority { VISIBLE }
    data class LocalizedLookup(val mediaId: String, val lookupIds: Collection<String>, val entityType: LocalizedEntityType)
    data class Alias(val title: String, val artist: String)
    data class OriginalResolution(val alias: Alias?)
    fun resolveOriginalMetadata(item: MediaMetadataCache.Metadata, priority: RequestPriority,
        done: (OriginalResolution) -> Unit) {
        done(OriginalResolution(Alias("原名-" + item.id, "浜野はるき")))
    }
    var batches = 0
    var requested = 0
    fun cachedLocalizedMetadata(selection: Int, type: LocalizedEntityType, id: String): Alias? =
        if (id == "999") Alias("本地歌曲", "本地歌手") else null
    fun resolveManyForContentUiLanguage(lookups: Collection<LocalizedLookup>, selection: Int,
        priority: RequestPriority, callback: (String, Alias?) -> Unit) {
        batches++
        requested = selection
        lookups.forEach { callback(it.mediaId, Alias("title-" + it.mediaId, "artist-" + selection)) }
    }
}
class AppleInAppMetadataResolutionCoordinator(private val catalogResolver: AppleInternalCatalogResolver) {
    fun effectiveAlias(id: String) = Unit
}
class TestAttributes(val artistName: String)
class TestEntity(val id: String, val attributes: TestAttributes = TestAttributes("MIREI"))
open class TestModel
class PlaylistModel(val entity: TestEntity) : TestModel()
class AlbumModel(val entity: TestEntity) : TestModel()
class TestHolder(val root: View) {
    fun t(row: TestModel, old: TestModel?, payload: List<Any>, position: Int) = Unit
}
class TestLibrary {
    fun entityMediaId(entity: Any) = (entity as TestEntity).id
}
class AppleCollectionSurfaceHooks {
    private val librarySurfaceHooks = TestLibrary()
    private val dataBindingHooks = AppleDataBindingMetadataHooks()
    fun registerSongEntities(controller: Any, songs: Collection<Any>, playlist: Boolean) = Unit
    fun schedulePageMetadataResolution(controller: Any, ids: Collection<String>, page: String) = Unit
    fun registerPlaylistRowBinding(root: View, id: String, a: Any?, b: Any?, c: String?, d: String?, e: Any?) = Unit
    fun clearPlaylistRowBinding(root: View) = Unit
}
class AppleDataBindingMetadataHooks {
    fun itemViewFromHolder(holder: Any) = (holder as TestHolder).root
    fun register(id: String, binding: Any, mode: Any) = Unit
    fun root(binding: Any) = binding as? View
    fun clearMediaId(binding: Any) = Unit
}

class AppleMetadataOverrideStore {
    fun rememberOriginalMetadata(id: String, alias: AppleInternalCatalogResolver.Alias, confirmed: Boolean) = Unit
}
