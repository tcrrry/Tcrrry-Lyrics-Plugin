package com.tcrrry.artistradio

import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Only the media context is shared. No live player or queue listener is registered. */
internal fun songSeed(id: String) = valid(id) && (id.toIntOrNull() ?: 0) > 0

/**
 * Tracks Apple Music `/getTracks` radio pagination state across detached calls:
 * - Round 1 uses `reasonType = 1` (cold start, `match` for numeric song seed or `radio-station-id` for `ra.*`)
 * - Round 2+ uses `reasonType = 3` (continuation) carrying the server-returned `radio-station-id` and/or `station-hash`.
 */
internal data class DetachedCursor(
    val stationId: String = "",
    val stationHash: String = "",
    val reasonType: Int = 1,
) {
    val isMatch: Boolean get() = reasonType == 1 && songSeed(stationId)
    val effectiveStationId: String? get() = stationId.takeIf { it.isNotBlank() }
    val effectiveStationHash: String? get() = stationHash.takeIf { it.isNotBlank() }
    val validTarget: Boolean get() = isMatch || stationId.startsWith("ra.") || stationHash.isNotBlank()
}

internal fun nextDetachedCursor(
    current: DetachedCursor,
    returnedStationId: String,
    returnedStationHash: String,
): DetachedCursor {
    val nextId = when {
        returnedStationId.startsWith("ra.") -> returnedStationId
        current.stationId.startsWith("ra.") -> current.stationId
        else -> ""
    }
    val nextHash = returnedStationHash.ifBlank { current.stationHash }
    return when {
        nextId.isNotEmpty() -> DetachedCursor(stationId = nextId, stationHash = nextHash, reasonType = 3)
        nextHash.isNotEmpty() -> DetachedCursor(stationId = "", stationHash = nextHash, reasonType = 3)
        // Numeric songSeed with neither ra.* stationId nor stationHash must remain reasonType=1 (match).
        else -> current
    }
}

internal class Detached(private val loader: ClassLoader) {
    private fun type(path: String) = loader.loadClass("com.apple.android.music.$path")
    private fun proxy(t: Class<*>, action: (String, Array<out Any?>?) -> Any?) =
        Proxy.newProxyInstance(loader, arrayOf(t)) { obj, m, args ->
            when (m.name) {
                "equals" -> obj === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(obj)
                "toString" -> "Detached${t.simpleName}"
                else -> action(m.name, args)
            }
        }

    fun request(
        context: Any,
        station: String,
        receive: (List<*>) -> Unit,
        report: (String) -> Unit,
        stationChanged: (String) -> Unit = {},
        limit: Int = 3,
    ) = request(
        context = context,
        cursor = DetachedCursor(stationId = station, reasonType = 1),
        receive = receive,
        report = report,
        stationChanged = stationChanged,
        hashChanged = {},
        limit = limit,
    )

    fun request(
        context: Any,
        cursor: DetachedCursor,
        receive: (List<*>) -> Unit,
        report: (String) -> Unit,
        stationChanged: (String) -> Unit = {},
        hashChanged: (String) -> Unit = {},
        limit: Int = 3,
    ) {
        require(cursor.validTarget)
        val match = cursor.isMatch
        val targetCount = limit.coerceIn(3, 10)
        val root = "playback.queue."
        val radio = root + "radio."
        val contract = radio + "source.RadioQueueSource"
        val listener = type("$contract\$Listener")
        val config = type("$contract\$ConfigInformationProvider")
        val qm = proxy(type(root + "PlaybackQueueManager")) { k, _ ->
            when (k) {
                "getCurrentIndex" -> -1
                "getItemAtIndex", "getFeatureNameAtIndex" -> null
                else -> error("Unsupported queue read $k")
            }
        }
        val done = CountDownLatch(1)
        val cancel = proxy(type(root + "PlaybackQueueItemProvider\$CancellationContext")) { k, _ ->
            check(k == "isCanceled")
            done.count == 0L || Thread.currentThread().isInterrupted
        }
        val info = proxy(config) { k, _ ->
            when (k) {
                "getMediaPlayerContext" -> context
                "playbackQueueManager" -> qm
                "getStationId" -> cursor.effectiveStationId
                "getContainerId" -> if (match) null else cursor.effectiveStationId
                "getStartItemIndex", "getRemovedTracksCount" -> 0
                "getCurrentIndex" -> -1
                "shouldFetchMoreTracks" -> done.count > 0L
                "getCursor" -> null
                "getStationHash" -> cursor.effectiveStationHash
                "getDeviceForwarded" -> null
                "getInitialReasonType" -> 1
                "getReasonType" -> cursor.reasonType
                // FetchTracksTask reads getMinTracksToMaintain for reasonType=1 and getNumTracksToFetch for reasonType=3.
                "getMinTracksToMaintain", "getNumTracksToFetch", "getRequestMaxQueueSize" -> targetCount
                "getMaxRetryCount" -> 1
                "isMatch" -> match
                "isContinuePlayback", "hasStreamItem", "isLiveRadio" -> false
                "getCancellationContext" -> cancel
                else -> error("Unknown config $k")
            }
        }
        val listenerObj = proxy(listener) { k, args ->
            when (k) {
                "onItemsFetched" -> (args?.firstOrNull() as? List<*>)?.takeIf { it.isNotEmpty() }?.let {
                    receive(it)
                    done.countDown()
                }
                "onSourceError", "notifyMusickitError" -> {
                    report("请求错误 ${args?.firstOrNull()?.javaClass?.simpleName}")
                    done.countDown()
                }
                "onStationIdChanged" -> (args?.firstOrNull() as? String)?.takeIf { it.isNotBlank() }?.let(stationChanged)
                "onStationHashChanged" -> (args?.firstOrNull() as? String)?.takeIf { it.isNotBlank() }?.let(hashChanged)
            }
            null
        }
        val model = type("model.RadioStation")
        val parserId = cursor.effectiveStationId ?: cursor.effectiveStationHash.orEmpty()
        val parser = type(radio + "parser.RadioPlaybackResponseParser")
            .getDeclaredConstructor(model, String::class.java)
            .apply { isAccessible = true }
            .newInstance(model.getDeclaredConstructor().apply { isAccessible = true }.newInstance(), parserId)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val sourceType = type("${contract}Impl")
            val source = sourceType.getDeclaredConstructor(
                config,
                type(radio + "parser.ResponseParser"),
                java.util.concurrent.ExecutorService::class.java,
            ).apply { isAccessible = true }.newInstance(info, parser, exec)
            sourceType.getMethod("addListener", listener).invoke(source, listenerObj)
            try {
                sourceType.getMethod("fetchItemsIfNeeded").invoke(source)
                // Sentinel task on the single-threaded executor releases immediately if FetchTracksTask returns 0 tracks.
                exec.submit { done.countDown() }
                if (!done.await(12, TimeUnit.SECONDS)) {
                    report("超时")
                }
            } finally {
                done.countDown()
                runCatching { sourceType.getMethod("removeListener", listener).invoke(source, listenerObj) }
            }
        } finally {
            exec.shutdownNow()
        }
    }
}
