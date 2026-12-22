package com.tcrrry.artistradio

import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.util.concurrent.atomic.AtomicReference

internal data class RadioBatch(
    val tracks: List<Track>,
    val nextCursor: DetachedCursor,
)

// Opt-in diagnostic only. Observe builder -> provider identity, never bind by timestamps.
internal class RadioProbe(private val app: ArtistRadio) {
    data class Seed(val id: String, val title: String, val station: String)
    private val inputs = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Any>())
    private val sources = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Pair<String, String>>())
    @Volatile var song: Seed? = null
        private set
    var status = "只读候选，不加入待播"
        private set
    private var busy = false

    fun clear() {
        inputs.clear()
        sources.clear()
        song = null
        busy = false
        status = "只读候选，不加入待播"
    }

    fun attach(reg: MutableList<PluginRegistration>) {
        val root = "com.apple.android.music.playback.queue."
        val loader = app.host.hostClassLoader
        val builder = loader.loadClass("${root}RadioPlaybackQueueItemProvider\$Builder")
        val field = builder.getDeclaredField("sourceItem").apply { isAccessible = true }
        val type = loader.loadClass("${root}BaseRadioPlaybackQueueItemProvider")
        val setter = builder.getDeclaredMethod("sourceItem", loader.loadClass("com.apple.android.music.model.CollectionItemView"))
        reg += app.host.hooks.observe(setter, object : PluginObserver {
            override fun after(c: PluginObservation) {
                val key = c.receiver ?: return
                inputs[key] = c.arguments?.firstOrNull() ?: return
            }
        })
        reg += app.host.hooks.hook(builder.getDeclaredMethod("build"), false, object : PluginHook {
            override fun after(call: PluginCall) {
                runCatching {
                    val provider = call.result ?: return
                    val item = inputs.remove(call.receiver) ?: field.get(call.receiver) ?: return
                    if (!item.javaClass.simpleName.contains("Song", true) &&
                        !(value(item, "getArtistName").isNotBlank() && valid(value(item, "getPlaybackStoreId")))
                    ) return
                    val id = sequenceOf("getSubscriptionStoreId", "getPlaybackStoreId", "getReportingAdamId", "getId")
                        .map { value(item, it) }.firstOrNull(::valid) ?: return
                    val title = value(item, "getTitle")
                    song = null
                    sources[provider] = id to title
                    recordStation(id, title, value(provider, "getStationId"))
                }
            }
        })
        reg += app.host.hooks.observe(type.getDeclaredMethod("onItemsFetched", List::class.java), object : PluginObserver {
            override fun after(c: PluginObservation) {
                runCatching {
                    val (id, title) = sources[c.receiver] ?: return
                    val item = (c.arguments?.firstOrNull() as? List<*>)?.firstOrNull() ?: return
                    val track = call(item, "getItem") ?: item
                    recordStation(id, title, value(c.receiver, "getStationId").ifBlank { value(track, "getRadioStationId") })
                }
            }
        })
    }

    private fun recordStation(id: String, title: String, sid: String) {
        if (sid.startsWith("ra.") && listOf("ra.a-", "ra.u-", "ra.q-", "ra.cp-").none { sid.startsWith(it) }) {
            song = Seed(id, title.ifBlank { id }, sid)
        }
    }

    fun start(fromSong: Boolean) {
        if (busy) return app.toast("正在读取")

        busy = true
        status = "读取中…"
        app.refresh?.invoke()
        val gen = app.accountGeneration
        app.player.playbackTrack { t ->
            if (t == null) finish("未读到当前曲目，请先播放在线歌曲", gen)
            else if (fromSong) {
                if (songSeed(t.id)) app.player.probeStation(t.id, "单曲 ${t.title}")
                else finish("当前歌曲 ID 不适用于此版本", gen)
            } else if (valid(t.aid)) app.player.probeStation("ra.a-${t.aid}", "歌手 ${t.name}")
            else app.playlistNet.execute {
                val artist = runCatching { app.catalog.lookupTrack(t.id) }.getOrNull()
                app.main.post {
                    if (!app.stopped && gen == app.accountGeneration) {
                        if (artist == null || !valid(artist.aid)) finish("未读到歌手 ID", gen)
                        else app.player.probeStation("ra.a-${artist.aid}", "歌手 ${artist.name}")
                    }
                }
            }
        }
    }

    fun finish(message: String, gen: Long) {
        app.main.post {
            if (!app.stopped && gen == app.accountGeneration) {
                status = message
                busy = false
                app.refresh?.invoke()
                app.toast(message.substringBefore('\n'))
            }
        }
    }

    fun candidates(context: Any, cursor: DetachedCursor, gen: Long, limit: Int = 3): RadioBatch {
        if (app.stopped || gen != app.accountGeneration) return RadioBatch(emptyList(), cursor)
        val found = AtomicReference<List<Track>>(emptyList())
        val returnedId = AtomicReference("")
        val returnedHash = AtomicReference("")
        val error = AtomicReference("")
        Detached(app.host.hostClassLoader).request(
            context = context,
            cursor = cursor,
            receive = { rows ->
                val tracks = rows.mapNotNull { row ->
                    val t = call(row, "getItem") ?: row
                    val id = sequenceOf("getSubscriptionStoreId", "getPlaybackStoreId", "getReportingAdamId")
                        .map { value(t, it) }.firstOrNull(::valid) ?: return@mapNotNull null
                    val title = value(t, "getTitle")
                    val artist = value(t, "getArtistName")
                    if (title.isBlank() || artist.isBlank()) return@mapNotNull null
                    Track(
                        id,
                        title,
                        value(t, "getArtistSubscriptionStoreId"),
                        artist,
                        value(t, "getAlbumTitle"),
                        albumId = value(t, "getAlbumSubscriptionStoreId"),
                        genre = value(t, "getGenreName"),
                    )
                }
                found.set(tracks.distinctBy { it.id })
            },
            report = { if (it.startsWith("请求错误") || it == "超时") error.set(it) },
            stationChanged = { id -> if (id.startsWith("ra.")) returnedId.set(id) },
            hashChanged = { hash -> if (hash.isNotBlank()) returnedHash.set(hash) },
            limit = limit,
        )
        val nextCursor = nextDetachedCursor(cursor, returnedId.get(), returnedHash.get())
        val err = error.get()
        if (found.get().isEmpty() && err.isNotEmpty()) error(if (err == "超时") "超时或无候选" else err)
        return RadioBatch(found.get(), nextCursor)
    }

    fun candidates(context: Any, station: String, gen: Long, limit: Int = 3): Pair<List<Track>, String> {
        val batch = candidates(context, DetachedCursor(stationId = station, reasonType = 1), gen, limit)
        return batch.tracks to batch.nextCursor.stationId
    }

    fun fetch(context: Any, station: String, gen: Long): String = runCatching {
        val first = candidates(context, DetachedCursor(stationId = station, reasonType = 1), gen, 5)
        if (first.tracks.isEmpty()) return@runCatching "无候选（AM 返回空批次）"
        val second = runCatching { candidates(context, first.nextCursor, gen, 5) }.getOrNull()
        val combined = (first.tracks + second?.tracks.orEmpty()).distinctBy { it.id }
        val pageInfo = if (second != null && second.tracks.isNotEmpty()) {
            val fresh2 = second.tracks.count { t -> first.tracks.none { it.id == t.id } }
            "首批 ${first.tracks.size} 首 · 续页 +$fresh2 首（共 ${combined.size} 首）"
        } else {
            "返回 ${first.tracks.size} 首"
        }
        "$pageInfo\n" + combined.take(6).joinToString("\n") { "${it.title} · ${it.name}" }
    }.getOrElse {
        it.message?.takeIf { m -> m.startsWith("请求错误") || m == "超时或无候选" }
            ?: "请求失败 · ${(it.cause ?: it).javaClass.simpleName}"
    }
}
