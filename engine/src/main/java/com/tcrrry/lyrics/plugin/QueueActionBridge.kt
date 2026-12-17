package com.tcrrry.lyrics.plugin

import android.os.Handler
import android.os.Looper
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Reflection bridge to Apple Music's playback service and queue manager for
 * Play Next / Play Last / Replace & Play / Radio queue inspection & skipping.
 */
internal object QueueActionBridge {
    private const val SERVICE = "com.apple.android.music.player.MediaPlaybackService"
    private const val PREFIX = "com.apple.android.music.playback."
    private const val INSERTION_AT_END = 2
    private const val INSERTION_AFTER_CURRENT = 3
    private const val INSERTION_CLEAR_AND_REPLACE = 5
    private const val INSERTION_KEEP_AND_REPLACE = 6

    data class QueueItemInfo(
        val queueId: Long,
        val catalogId: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
    )

    data class QueueSnapshot(
        val currentIndex: Int,
        val currentQueueId: Long,
        val isRadioOrAutoPlay: Boolean,
        val items: List<QueueItemInfo>,
    )

    private class HostApi(context: PluginContext) {
        val loader: ClassLoader = context.hostClassLoader
        val serviceType: Class<*> = loader.loadClass(SERVICE)
        val localController: Class<*> = loader.loadClass("${PREFIX}controller.LocalMediaPlayerController")
        val ctrl: Class<*> = loader.loadClass("${PREFIX}controller.MediaPlayerController")
        val queueItemClass: Class<*> = loader.loadClass("${PREFIX}model.PlayerQueueItem")
        val mediaItemClass: Class<*> = loader.loadClass("${PREFIX}model.PlayerMediaItem")
        val providerClass: Class<*> = loader.loadClass("${PREFIX}queue.PlaybackQueueItemProvider")
        val providerBuilderClass: Class<*> = loader.loadClass("${PREFIX}queue.StorePlaybackQueueItemProvider\$Builder")
        val radioProviderClass: Class<*> = loader.loadClass("${PREFIX}queue.RadioPlaybackQueueItemProvider")
        val autoplayProviderClass: Class<*> = loader.loadClass("${PREFIX}queue.AutoPlayPlaybackQueueItemProvider")

        val ownerHandler: Field = serviceType.getDeclaredField("x").apply { isAccessible = true }
        val managerField: Field = serviceType.getDeclaredField(
            when (context.hostVersionCode) {
                1635L -> "M"
                1629L, 1631L -> "P"
                else -> "Q"
            },
        ).apply { isAccessible = true }
        val controllerField: Field = managerField.type.getDeclaredField("h").apply { isAccessible = true }

        val getItem: Method = queueItemClass.getMethod("getItem")
        val getQueueId: Method = queueItemClass.getMethod("getPlaybackQueueId")
        val allItems: Method = ctrl.getMethod("getAllQueueItems")
        val currentItem: Method = ctrl.getMethod("getCurrentItem")
        val currentPosition: Method = ctrl.getMethod("getCurrentPosition")
        val currentQueueProvider: Method? = runCatching { ctrl.getMethod("getCurrentQueueProvider") }.getOrNull()
        val skipToItem: Method = ctrl.getMethod("skipToQueueItemWithId", Long::class.javaPrimitiveType)
        val getCatalogId: Method = mediaItemClass.getMethod("getSubscriptionStoreId")
        val getTitle: Method = mediaItemClass.getMethod("getTitle")
        val getArtistName: Method? = runCatching { mediaItemClass.getMethod("getArtistName") }.getOrNull()
        val getDuration: Method? = runCatching { mediaItemClass.getMethod("getDuration") }.getOrNull()
        val prepareWithType: Method = ctrl.getMethod(
            "prepare",
            providerClass,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val addQueueItems: Method = ctrl.getMethod("addQueueItems", providerClass, Int::class.javaPrimitiveType)
        val builderCtor: Constructor<*> = providerBuilderClass.getConstructor(Array<String>::class.java)
        val startItemIndex: Method = providerBuilderClass.getMethod("startItemIndex", Int::class.javaPrimitiveType)
        val buildProvider: Method = providerBuilderClass.getMethod("build")
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val hooks = ArrayList<PluginRegistration>()
    @Volatile private var api: HostApi? = null
    @Volatile private var runtimeContext: PluginContext? = null
    @Volatile private var service: Any? = null

    fun attach(context: PluginContext) {
        synchronized(lock) {
            closeInternal()
            runtimeContext = context
            runCatching {
                val hostApi = HostApi(context)
                api = hostApi
                observeService(context, hostApi, hostApi.serviceType.getDeclaredMethod("onCreate"), destroying = false)
                observeService(
                    context,
                    hostApi,
                    hostApi.serviceType.getDeclaredMethod("handleMessage", android.os.Message::class.java),
                    destroying = false,
                )
                observeService(context, hostApi, hostApi.serviceType.getDeclaredMethod("onDestroy"), destroying = true)
                findRunningService(hostApi)
            }.onFailure { error ->
                context.log("QueueActionBridge attach unavailable", error)
                closeInternal()
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closeInternal()
        }
    }

    private fun closeInternal() {
        hooks.forEach { runCatching { it.close() } }
        hooks.clear()
        api = null
        runtimeContext = null
        service = null
    }

    private fun observeService(context: PluginContext, hostApi: HostApi, method: Method, destroying: Boolean) {
        hooks += context.hooks.observe(method, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (call.throwable != null || api !== hostApi) return
                if (destroying) {
                    if (service === call.receiver) service = null
                } else {
                    service = call.receiver
                }
            }
        })
    }

    private fun resolveService(hostApi: HostApi): Any? {
        service?.let { return it }
        return findRunningService(hostApi)
    }

    private fun findRunningService(hostApi: HostApi): Any? {
        return runCatching {
            val thread = Class.forName("android.app.ActivityThread")
            val current = thread.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }
            val servicesField = thread.getDeclaredField("mServices").apply { isAccessible = true }
            val services = servicesField.get(current.invoke(null)) as? Map<*, *> ?: return null
            services.values.firstOrNull { hostApi.serviceType.isInstance(it) }?.also { service = it }
        }.getOrNull()
    }

    fun isSupported(): Boolean = api != null

    fun enqueuePlayNext(catalogIds: List<String>, callback: (Boolean, String) -> Unit = { _, _ -> }) {
        enqueue(catalogIds, INSERTION_AFTER_CURRENT, replace = false, startIndex = 0, callback = callback)
    }

    fun enqueuePlayLast(catalogIds: List<String>, callback: (Boolean, String) -> Unit = { _, _ -> }) {
        enqueue(catalogIds, INSERTION_AT_END, replace = false, startIndex = 0, callback = callback)
    }

    fun replaceAndPlay(catalogIds: List<String>, startIndex: Int = 0, callback: (Boolean, String) -> Unit = { _, _ -> }) {
        enqueue(catalogIds, INSERTION_CLEAR_AND_REPLACE, replace = true, startIndex = startIndex, callback = callback)
    }

    private fun enqueue(
        catalogIds: List<String>,
        insertionType: Int,
        replace: Boolean,
        startIndex: Int,
        callback: (Boolean, String) -> Unit,
    ) {
        val valid = catalogIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (valid.isEmpty()) {
            main.post { callback(false, "未识别到可播放的 Apple Music 曲目 ID") }
            return
        }
        val hostApi = api
        val ctx = runtimeContext
        if (hostApi == null || ctx == null) {
            main.post { callback(false, "当前版本暂不支持队列操作") }
            return
        }
        val active = resolveService(hostApi)
        if (active == null) {
            main.post { callback(false, "Apple Music 播放服务暂未启动，请先播放一首歌") }
            return
        }
        val handler = runCatching { hostApi.ownerHandler.get(active) as? Handler }.getOrNull()
        if (handler == null) {
            main.post { callback(false, "Apple Music 播放服务暂未就绪") }
            return
        }
        val posted = handler.post {
            var ok = false
            var message = ""
            try {
                val player = hostApi.controllerField.get(hostApi.managerField.get(active))
                if (!hostApi.localController.isInstance(player)) {
                    message = "等待本机 Apple Music 播放器就绪"
                } else {
                    val builder = hostApi.builderCtor.newInstance(valid.toTypedArray())
                    val clampedStart = startIndex.coerceIn(0, valid.lastIndex)
                    hostApi.startItemIndex.invoke(builder, clampedStart)
                    val providerObj = hostApi.buildProvider.invoke(builder)
                    val hasCurrent = hostApi.currentItem.invoke(player) != null
                    if (replace) {
                        hostApi.prepareWithType.invoke(player, providerObj, INSERTION_CLEAR_AND_REPLACE, true)
                    } else if (hasCurrent) {
                        hostApi.addQueueItems.invoke(player, providerObj, insertionType)
                    } else {
                        hostApi.prepareWithType.invoke(player, providerObj, INSERTION_KEEP_AND_REPLACE, true)
                    }
                    ok = true
                }
            } catch (error: Throwable) {
                ctx.log("QueueActionBridge enqueue failed", error)
                message = error.message?.takeIf { it.isNotBlank() } ?: "队列操作失败"
            }
            main.post { callback(ok, message) }
        }
        if (!posted) {
            main.post { callback(false, "Apple Music 播放服务已停止") }
        }
    }

    fun readCurrentPositionMs(): Long? {
        val hostApi = api ?: return null
        val active = resolveService(hostApi) ?: return null
        return runCatching {
            val player = hostApi.controllerField.get(hostApi.managerField.get(active)) ?: return null
            if (!hostApi.localController.isInstance(player)) return null
            (hostApi.currentPosition.invoke(player) as? Number)?.toLong()
        }.getOrNull()
    }

    fun readCurrentQueue(): QueueSnapshot? {
        val hostApi = api ?: return null
        val active = resolveService(hostApi) ?: return null
        return runCatching {
            val player = hostApi.controllerField.get(hostApi.managerField.get(active)) ?: return null
            if (!hostApi.localController.isInstance(player)) return null
            val currentObj = hostApi.currentItem.invoke(player)
            val currentQid = if (currentObj != null) {
                (hostApi.getQueueId.invoke(currentObj) as? Number)?.toLong() ?: -1L
            } else -1L
            val providerObj = hostApi.currentQueueProvider?.let { runCatching { it.invoke(player) }.getOrNull() }
            val isDynamicRadio = providerObj != null && (
                hostApi.radioProviderClass.isInstance(providerObj) ||
                    hostApi.autoplayProviderClass.isInstance(providerObj)
                )
            val rawList = hostApi.allItems.invoke(player) as? List<*> ?: emptyList<Any>()
            val items = ArrayList<QueueItemInfo>(rawList.size)
            var currentIndex = -1
            rawList.forEachIndexed { idx, entry ->
                if (entry == null) return@forEachIndexed
                val qid = (hostApi.getQueueId.invoke(entry) as? Number)?.toLong() ?: -1L
                if (qid == currentQid && currentIndex < 0) currentIndex = items.size
                val media = hostApi.getItem.invoke(entry) ?: return@forEachIndexed
                val cid = (hostApi.getCatalogId.invoke(media) as? String).orEmpty().trim()
                val title = (hostApi.getTitle.invoke(media) as? String).orEmpty().trim()
                val artist = hostApi.getArtistName?.let { runCatching { it.invoke(media) as? String }.getOrNull() }.orEmpty().trim()
                val dur = hostApi.getDuration?.let { runCatching { (it.invoke(media) as? Number)?.toLong() }.getOrNull() } ?: 0L
                items += QueueItemInfo(qid, cid, title, artist, dur)
            }
            QueueSnapshot(currentIndex, currentQid, isDynamicRadio, items)
        }.getOrNull()
    }

    fun skipToQueueItem(queueId: Long): Boolean {
        if (queueId < 0L) return false
        val hostApi = api ?: return false
        val active = resolveService(hostApi) ?: return false
        val handler = runCatching { hostApi.ownerHandler.get(active) as? Handler }.getOrNull() ?: return false
        return handler.post {
            runCatching {
                val player = hostApi.controllerField.get(hostApi.managerField.get(active))
                if (hostApi.localController.isInstance(player)) {
                    hostApi.skipToItem.invoke(player, queueId)
                }
            }.onFailure { runtimeContext?.log("QueueActionBridge skipToQueueItem failed", it) }
        }
    }
}
