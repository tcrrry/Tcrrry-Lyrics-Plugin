package com.tcrrry.artistradio

import android.content.ComponentName
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

internal data class QueueIdCollection(
    val confirmedIds: List<Long>,
    val idsPending: Boolean,
)

/**
 * When the user chooses "Play Next" (3) or "Play Last" (2) while Apple Music's queue is empty,
 * fall back cleanly to immediate playback (5) instead of rejecting the request.
 */
internal fun resolveEffectiveInsertionMode(requestedHow: Int, hasCurrentItem: Boolean): Int =
    if (requestedHow == 5 || !hasCurrentItem) 5 else requestedHow

/**
 * Pure JVM-testable asynchronous retry loop used while cold-booting `MediaPlaybackService`
 * via `MediaBrowser` before submitting a station queue.
 */
internal fun retryAsyncUntilReady(
    maxAttempts: Int,
    delayMs: Long,
    isActive: () -> Boolean,
    attemptOnce: (onNotReady: () -> Unit) -> Unit,
    scheduleNext: (Long, () -> Unit) -> Unit,
    onTimeout: () -> Unit,
    attempt: Int = 0,
) {
    if (!isActive()) return
    attemptOnce {
        if (!isActive()) return@attemptOnce
        if (attempt + 1 >= maxAttempts) {
            onTimeout()
        } else {
            scheduleNext(delayMs) {
                retryAsyncUntilReady(maxAttempts, delayMs, isActive, attemptOnce, scheduleNext, onTimeout, attempt + 1)
            }
        }
    }
}

/**
 * Pure JVM-testable before/after set-difference queue ID collector.
 * Never adopts pre-existing queue IDs or unrelated external tracks by songId alone.
 */
internal fun collectNewQueueIds(
    expectedCount: Int,
    maxAttempts: Int = 12,
    pollDelayMs: Long = 60L,
    readNow: () -> List<Long>,
    scheduleNext: (Long, () -> Unit) -> Unit,
    done: (QueueIdCollection) -> Unit,
    attempt: Int = 0,
) {
    val found = readNow().filter { it >= 0L }.distinct()
    if (expectedCount <= 0 || found.size >= expectedCount || attempt >= maxAttempts) {
        done(QueueIdCollection(found, idsPending = found.size < expectedCount))
        return
    }
    scheduleNext(pollDelayMs) {
        collectNewQueueIds(expectedCount, maxAttempts, pollDelayMs, readNow, scheduleNext, done, attempt + 1)
    }
}

internal fun radioContext(ctrl:Any):Any? {
    for (key in listOf("playerContext","mediaPlayerContext")) {
        val ctx=runCatching { ctrl.javaClass.getDeclaredField(key).apply { isAccessible=true }.get(ctrl) }.getOrNull()
        if(ctx!=null) return ctx
    }
    return call(ctrl,"getPlayerContext") ?: call(ctrl,"getMediaPlayerContext")
}

internal enum class ChainAction { WAIT, REFILL, END }

internal data class ChainPlan(
    val action: ChainAction,
    val remaining: Int,
    val insertHow: Int,
) {
    val appendToTail: Boolean get() = insertHow == 2
}

/**
 * Legacy zero-buffer decision helper preserved for existing tests.
 */
internal fun chainAction(s: Player.Snap, batch: Map<Long, Track>): ChainAction {
    if (s.index < 0) return ChainAction.WAIT
    if (s.items.drop(s.index + 1).any { it.q in batch }) return ChainAction.WAIT
    return if (s.now.q in batch) ChainAction.REFILL else ChainAction.END
}

/**
 * Buffer-aware infinite loop queue planner using AM 1635's bytecode-verified queue modes:
 * - `how = 10` (`ADD_TO_QUEUE`): inserts at `queueSectionWindow.endIndex + 1` (or `currentIndex + 1`
 *   when empty), appending chronologically right after our loop tracks and BEFORE any original
 *   playlist, album, Artist Radio, or AM AutoPlay tracks.
 * - `how = 2` (`PLAY_LAST`): used only when the user explicitly started an infinite artist loop at queue tail.
 * - Ownership is checked by `playbackQueueId` (`it.q in batch`) so AM store-ID remapping on playback
 *   never breaks loop recognition.
 */
internal fun chainPlan(
    s: Player.Snap,
    batch: Map<Long, Track>,
    minBuffer: Int = 10,
    tailMode: Boolean = false,
): ChainPlan {
    val defaultHow = if (tailMode) 2 else 10
    if (s.index < 0) return ChainPlan(ChainAction.WAIT, 0, defaultHow)
    val upcoming = s.items.drop(s.index + 1)
    val ownedAhead = upcoming.count { it.q in batch }
    // AM 1635 bytecode-verified (`LocalPlaybackQueueManager.canAddItems(10)` = `!queueSectionWindow.isEmpty()`):
    // When `ownedAhead == 0` (e.g. user jumped to the last loop track), AM's QueueSectionWindow is empty
    // and silently drops `how=10`. Use `how=3` (`PLAY_NEXT`) to insert at `currentIndex + 1` and re-arm the window.
    val how = if (tailMode) 2 else if (ownedAhead == 0) 3 else 10
    val playingOurs = s.now.q in batch
    if (!playingOurs) {
        return if (ownedAhead > 0) ChainPlan(ChainAction.WAIT, ownedAhead, how)
        else ChainPlan(ChainAction.END, 0, how)
    }
    val action = if (ownedAhead <= minBuffer) ChainAction.REFILL else ChainAction.WAIT
    return ChainPlan(action, ownedAhead, how)
}

/**
 * Builds a live queue snapshot anchored at `now` + `getQueueItems()` (`getUpcomingItems()`).
 * AM 1635's `getAllQueueItems()` hard-caps at the first `maxUpcomingItemsCount` (100) items from
 * index 0, so once playback history crosses 100 items `getAllQueueItems()` omits `currentItem`.
 */
internal fun buildQueueSnapshot(now: Player.Item, upcoming: List<Player.Item>): Player.Snap {
    if (now.q < 0L) return Player.Snap(now, upcoming, -1)
    val tail = upcoming.filter { it.q != now.q }
    return Player.Snap(now, listOf(now) + tail, 0)
}

/**
 * Guards `how=10` (`ADD_TO_QUEUE`) against AM 1635's `LocalPlaybackQueueManager.canAddItems(10)`
 * gate (`!queueSectionWindow.isEmpty()`), falling back cleanly to `how=3` (`PLAY_NEXT`).
 */
internal fun resolveLiveInsertionHow(requestedHow: Int, canAddToQueueSection: Boolean): Int =
    if (requestedHow == 10 && !canAddToQueueSection) 3 else requestedHow

/**
 * For endless Similar Song/Artist loops, proactively top up the visible AM queue from ~10
 * to ~18-20 tracks once RAM prefetch has >= 8 ready songs, even while still on the seed track.
 */
internal fun shouldProactivelyTopUpSimilarQueue(endless: Boolean, plan: ChainPlan, readySize: Int): Boolean =
    endless && plan.action == ChainAction.WAIT && plan.remaining in 1..13 && readySize >= 8

/**
 * If AM recreated a queue item with a new `playbackQueueId` for a track already tracked in `batch`,
 * re-adopt `now.q` so the loop does not falsely treat it as leaving the loop queue.
 */
internal fun reAdoptLoopCurrent(now: Player.Item, batch: MutableMap<Long, Track>): Boolean {
    if (now.q < 0L || now.q in batch || batch.isEmpty()) return false
    val matched = batch.values.firstOrNull { t ->
        (now.id.isNotEmpty() && now.id == t.id) ||
            (now.altIds.isNotEmpty() && t.id in now.altIds) ||
            (now.key.isNotEmpty() && now.key == t.key)
    } ?: return false
    batch[now.q] = matched
    return true
}

/**
 * Matches newly inserted AM queue items (`q !in beforeIds`) back to `selected` tracks cleanly:
 * 1. Exact store ID match across all reported IDs (`subscriptionStoreId`, `playbackStoreId`, `reportingAdamId`).
 * 2. Normalized `(title, artist)` key match when AM remaps catalog/library store IDs.
 * 3. Bounded positional fallback (only on final check) for brand-new unhydrated queue slots so
 *    jumping to the last track never loses loop ownership.
 */
internal fun matchInsertedQueueItems(
    items: List<Player.Item>,
    beforeIds: Set<Long>,
    selected: List<Track>,
    fallbackUnmatched: Boolean = false,
): Map<Long, Track> {
    if (selected.isEmpty()) return emptyMap()
    val candidates = items.filter { it.q >= 0L && it.q !in beforeIds }
    if (candidates.isEmpty()) return emptyMap()
    val matched = LinkedHashMap<Long, Track>()
    val remainingTracks = selected.toMutableList()
    val remainingItems = mutableListOf<Player.Item>()

    for (cand in candidates) {
        val idx = remainingTracks.indexOfFirst { t ->
            (cand.id.isNotEmpty() && cand.id == t.id) || (cand.altIds.isNotEmpty() && t.id in cand.altIds)
        }
        if (idx >= 0) {
            matched[cand.q] = remainingTracks.removeAt(idx)
        } else {
            remainingItems += cand
        }
    }
    if (remainingTracks.isNotEmpty() && remainingItems.isNotEmpty()) {
        val stillUnmatched = mutableListOf<Player.Item>()
        for (cand in remainingItems) {
            val idx = if (cand.key.isNotEmpty()) remainingTracks.indexOfFirst { it.key == cand.key } else -1
            if (idx >= 0) {
                matched[cand.q] = remainingTracks.removeAt(idx)
            } else {
                stillUnmatched += cand
            }
        }
        if (fallbackUnmatched && remainingTracks.isNotEmpty() && stillUnmatched.isNotEmpty()) {
            for (cand in stillUnmatched) {
                if (remainingTracks.isEmpty()) break
                if (cand.continuous) continue
                matched[cand.q] = remainingTracks.removeAt(0)
            }
        }
    }
    return matched
}

internal fun selectNextSimilarPivot(
    verifiedPool: List<Track>,
    seed: Track,
    usedPivotIds: Set<String>,
    usedPivotArtists: Set<String>,
): Track? {
    val eligible = verifiedPool.filter {
        songSeed(it.id) && it.id != seed.id && it.id !in usedPivotIds
    }
    if (eligible.isEmpty()) return null
    return eligible.firstOrNull { norm(it.name) !in usedPivotArtists } ?: eligible.first()
}

internal fun shouldStopRadioRounds(
    byArtist: Boolean,
    acceptedCount: Int,
    targetCount: Int,
    consecutiveDryRaw: Int,
    consecutiveZeroAccepted: Int,
    calls: Int,
    maxCalls: Int,
): Boolean {
    if (acceptedCount >= targetCount) return true
    if (calls >= maxCalls) return true
    if (consecutiveDryRaw >= 2) return true
    val maxZeroAccepted = if (byArtist) 4 else 3
    return consecutiveZeroAccepted >= maxZeroAccepted
}

internal fun recycleVerifiedPool(
    verified: List<Track>,
    excludedIds: Set<String>,
    recentKeys: Set<String>,
    count: Int,
    rules: Map<String, Int>,
): List<Track> {
    if (verified.isEmpty() || count <= 0) return emptyList()
    val eligible = verified.filter { valid(it.id) && it.id !in excludedIds && rules.permits(it) }
    if (eligible.isEmpty()) return emptyList()
    val fresh = eligible.filter { it.key !in recentKeys }.shuffled()
    val rest = eligible.filter { it.key in recentKeys }.shuffled()
    return (fresh + rest).distinctBy { it.key }.take(count)
}

internal fun isArtistRadioSessionAlive(
    s: Player.Snap,
    owned: Set<Long>,
    inserted: Map<Long, Track>,
    hosts: Set<Long>,
    pendingActive: Boolean,
): Boolean {
    if (s.index < 0) return pendingActive
    return s.now.q in owned || s.now.q in inserted || s.now.q in hosts || pendingActive
}

internal fun loopRows(rows: List<Track>, seen: MutableSet<String>, mode: Int): List<Track> {
    val next = rows.filter { it.key !in seen }
    if (next.isNotEmpty() || mode == 2) return next
    seen.clear()
    return if (mode == 0) rows.shuffled() else rows
}

internal class Player(val app: ArtistRadio) {
    private val loader get() = app.host.hostClassLoader
    private val serviceName = "com.apple.android.music.player.MediaPlaybackService"
    private val pkg = "com.apple.android.music.playback."
    private val serviceType by lazy { loader.loadClass(serviceName) }
    private val localControllerType by lazy { loader.loadClass(pkg + "controller.LocalMediaPlayerController") }
    private val api by lazy { loader.loadClass(pkg + "controller.MediaPlayerController") }
    private val provider by lazy { loader.loadClass(pkg + "queue.PlaybackQueueItemProvider") }
    @Volatile private var service = WeakReference<Any>(null)
    @Volatile private var browser: MediaBrowser? = null
    @Volatile private var browserConnecting = false
    @Volatile private var mediaController: MediaController? = null
    @Volatile private var lastObservedPlaying = false
    private var passiveSampleScheduled = false
    private val trackerLock = Any()
    private var lastOutcomeTrackId: String = ""
    private var lastOutcomeKey: String = ""
    private val listeningTracker = ListeningTracker { tid, key, _, nowMs ->
        app.recordEffectiveListen(tid, key, nowMs)
        provenance.updateOutcome(tid, key, "effective_listen")
    }
    val provenance = ProvenanceStore()
    fun provenanceFor(t: Track): TrackProvenance? = provenance.lookup(t.id, t.canonicalKey)
    private val main = app.main
    @Volatile private var epoch = 0
    private var scheduler = Scheduler()
    var group: Group? = null
        private set
    var current: Track? = null
        private set

    private var lastQuick = emptyMap<Long, Track>()
    private var quickPending = emptyMap<String, Track>()
    private var quickBefore = emptySet<Long>()
    private val inserted = mutableMapOf<Long, Track>()
    @Volatile private var observed = -1L
    @Volatile private var skipCount = 0

    // Native playback has no supported pre-filter. Only skip confirmed suggestions, once per item.
    private fun nativeFilter(ctrl: Any, q: Any?, media: Any?, id: Long, tid: String, title: String, artist: String, live: Boolean) {
        val config = app.quick
        if (id < 0 || id == observed || app.stopped) return
        // Applying a new rule must never cut off the track already playing.
        observed = id
        if (!config.native) {
            skipCount = 0
            return
        }
        // Never skip items managed by our own Artist Radio session.
        if (group != null && (id in owned || id in inserted)) {
            skipCount = 0
            return
        }
        if (!shouldSilence(
                native = true,
                live = live,
                continuous = call(media, "isFromContinuousPlayback") == true,
                station = value(media, "getRadioStationId"),
                manual = call(q, "isInQueueSection") != false,
            )
        ) {
            skipCount = 0
            return
        }
        val artistId = sequenceOf("getArtistId", "getArtistSubscriptionStoreId")
            .map { value(media, it) }.firstOrNull(::valid).orEmpty()
        val albumTitle = value(media, "getAlbumTitle").ifBlank { value(media, "getCollectionName") }
        val albumId = value(media, "getAlbumSubscriptionStoreId").takeIf(::valid).orEmpty()
        val t = Track(tid, title, artistId, artist, albumTitle, albumId = albumId)
        val globalPermitted = config.snapshot("").permits(t) && !app.isGloballyBlockedTrack(t)
        if (globalPermitted) {
            skipCount = 0
            return
        }
        if (skipCount >= 3) {
            skipCount = 0
            return
        }
        if (config === app.quick && config.native && item(api.getMethod("getCurrentItem").invoke(ctrl)).q == id) {
            skipCount++
            api.getMethod("skipToNextItem").invoke(ctrl)
        }
    }

    fun playbackTrack(done:(Track?)->Unit) {
        val gen=app.accountGeneration
        owner({ ctrl ->
            val media=call(api.getMethod("getCurrentItem").invoke(ctrl),"getItem")
            val id=sequenceOf("getSubscriptionStoreId","getPlaybackStoreId","getReportingAdamId")
                .map { value(media,it) }.firstOrNull(::valid).orEmpty()
            val name=value(media,"getArtistName")
            val aid=value(media,"getArtistSubscriptionStoreId").takeIf(::valid) ?: "n:"+norm(name)
            val t=Track(id,value(media,"getTitle"),aid,name,value(media,"getAlbumTitle"),
                value(media,"getArtworkUrl"),albumId=value(media,"getAlbumSubscriptionStoreId").takeIf(::valid).orEmpty())
            main.post { if (!app.stopped && gen==app.accountGeneration) done(t.takeIf { valid(id) && name.isNotBlank() }) }
        },{ done(null) })
    }

    fun withQueue(action: (Long) -> Unit) {
        val ver = epoch
        owner({ ctrl ->
            val currentId = item(api.getMethod("getCurrentItem").invoke(ctrl)).q
            check(currentId >= 0)
            main.post { if (!app.stopped && epoch == ver) action(currentId) }
        }, { app.toast("请先播放一首歌，再加入待播") })
    }

    private sealed class Loop {
        abstract val label: String
        var refilling: Boolean = false
        var retryAfterMs: Long = 0L
        var consecutiveFailures: Int = 0
        var consecutiveEndTicks: Int = 0
        var refillCount: Int = 0
        val batch: MutableMap<Long, Track> = linkedMapOf()
        val pendingTracks: MutableMap<String, Track> = linkedMapOf()
        var pendingBeforeIds: Set<Long> = emptySet()
        var pendingUntilMs: Long = 0L

        class ArtistLoop(
            val rows: List<Track>,
            val mode: Int,
            val tailMode: Boolean = false,
            val seen: MutableSet<String> = mutableSetOf(),
        ) : Loop() {
            override val label: String get() = "结束连听"
        }

        class SimilarLoop(
            val seed: Track,
            val artist: Artist,
            val resolvedAid: String,
            val byArtist: Boolean,
            val exclude: Boolean,
            val cleanVersions: Boolean,
            val seedIds: Set<String>,
            val seedNames: Set<String>,
            val shelf: ArtistShelf,
            var remainingTarget: Int, // -1 = ∞ endless; >0 = remaining count to stream for 20/30
            val seedQueue: ArrayDeque<DetachedCursor>,
            var activeCursor: DetachedCursor?,
            val dedup: SimilarDedupIndex = SimilarDedupIndex(),
            val usedPivotIds: MutableSet<String> = mutableSetOf(),
            val usedPivotArtists: MutableSet<String> = mutableSetOf(),
            val acceptedPool: MutableList<ScoredSimilarCandidate> = mutableListOf(),
            val recentRecycledKeys: ArrayDeque<String> = ArrayDeque(),
            val recentArtistKeys: ArrayDeque<String> = ArrayDeque(),
            var profileOffset: Int = 0,
            var fanPoolLoaded: Boolean = false,
            var fanPool: List<Track> = emptyList(),
            var fanOffset: Int = 0,
            var stationRestarts: Int = 0,
            var pivotsSinceOriginalRefresh: Int = 0,
            val readyLock: Any = Any(),
            val readyQueue: ArrayDeque<ScoredSimilarCandidate> = ArrayDeque(),
            val prefetching: AtomicBoolean = AtomicBoolean(false),
            @Volatile var urgentRefill: Boolean = false,
            @Volatile var prefetchExhausted: Boolean = false,
            @Volatile var lastPrefetchError: String = "",
        ) : Loop() {
            val endless: Boolean get() = remainingTarget < 0
            override val label: String get() = if (endless) "结束相似延伸" else "撤销插播"
            fun readySize(): Int = synchronized(readyLock) { readyQueue.size }
            fun drainReady(maxCount: Int): List<ScoredSimilarCandidate> = synchronized(readyLock) {
                val out = mutableListOf<ScoredSimilarCandidate>()
                while (out.size < maxCount && readyQueue.isNotEmpty()) {
                    out += readyQueue.removeFirst()
                }
                out
            }
            fun pushReady(items: List<ScoredSimilarCandidate>) = synchronized(readyLock) {
                val existing = readyQueue.mapTo(mutableSetOf()) { it.track.canonicalKey.ifEmpty { it.track.key } }
                for (c in items) {
                    val ck = c.track.canonicalKey.ifEmpty { c.track.key }
                    if (existing.add(ck)) readyQueue.addLast(c)
                }
            }
            fun rememberArtist(t: Track) {
                val ak = t.aid.takeIf(::valid) ?: mainNames(t.name).firstOrNull() ?: norm(t.name)
                if (ak.isNotEmpty()) {
                    recentArtistKeys.addLast(ak)
                    while (recentArtistKeys.size > 12) recentArtistKeys.removeFirst()
                }
            }
        }
    }

    private data class ExtendPullResult(
        val candidates: List<ScoredSimilarCandidate>,
        val stationRaw: Int,
        val fanRaw: Int,
        val filteredSameArtist: Int,
        val filteredDup: Int,
        val filteredVersion: Int,
        val filteredBlocked: Int,
        val recycled: Int,
        val lastError: String,
        val hadNetworkError: Boolean,
    ) {
        val tracks: List<Track> get() = candidates.map { it.track }
    }

    private var loop: Loop? = null
    val looping get() = loop != null
    val loopStopLabel: String get() = loop?.label ?: "撤销插播"
    val activeLoopStatus: String
        get() = when (val st = loop) {
            is Loop.SimilarLoop -> {
                val name = if (st.byArtist) "相似歌手" else "相似歌曲"
                val kind = if (st.endless) "无限运行中" else "后台补足中（剩 ${st.remainingTarget} 首）"
                val fetchTag = if (st.prefetching.get()) " · 预取中" else ""
                "$name · $kind（缓冲池 ${st.readySize()} 首 · 已补 ${st.refillCount} 次 · 队列追踪 ${st.batch.size} 首$fetchTag）"
            }
            is Loop.ArtistLoop -> "连听歌手 · 无限运行中（已补 ${st.refillCount} 次 · 队列追踪 ${st.batch.size} 首）"
            null -> ""
        }
    @Volatile var lastExtendSummary: String = ""
        private set

    fun clearDiagnostics() {
        lastExtendSummary = ""
        provenance.clear()
    }

    private fun stopLoop(reason: String = "") {
        val old = loop
        loop = null
        main.removeCallbacks(loopTick)
        if (old != null && reason.isNotBlank()) {
            app.host.log("ArtistRadio loop stopped: $reason (refills=${old.refillCount}, batch=${old.batch.size})", null)
        }
    }

    private fun scheduleLoopTick(delayMs: Long = 1100L) {
        main.removeCallbacks(loopTick)
        if (loop != null && !app.stopped) {
            main.postDelayed(loopTick, delayMs)
        }
    }

    private fun scheduleLoopRetry(state: Loop, failMessage: String) {
        state.refilling = false
        state.consecutiveFailures++
        if (state.consecutiveFailures >= 5) {
            if (loop === state) {
                stopLoop(failMessage)
                app.refresh?.invoke()
                app.toast(failMessage)
            }
            return
        }
        state.retryAfterMs = android.os.SystemClock.elapsedRealtime() + 2000L * state.consecutiveFailures
        scheduleLoopTick(1100L)
    }

    private fun kickSimilarPrefetch(
        state: Loop.SimilarLoop,
        context: Any,
        excludedSnapshot: Set<String>,
        gen: Long,
        ver: Int,
    ) {
        if (app.stopped || loop !== state || gen != app.accountGeneration || ver != epoch) return
        val desiredBuffer = if (state.endless) 24 else state.remainingTarget.coerceIn(0, 24)
        if (desiredBuffer <= 0 || state.readySize() >= desiredBuffer) return
        if (!state.prefetching.compareAndSet(false, true)) return
        val rules = app.buildPreferencesSnapshot(group?.id.orEmpty())
        val (blocked, names) = app.blockedSnapshot(group)
        val feedback = app.buildLocalFeedbackSnapshot()
        app.similarNet.execute {
            try {
                var chunks = 0
                while (chunks < 3 && !app.stopped && loop === state && gen == app.accountGeneration && ver == epoch) {
                    val targetTotal = if (state.endless) 24 else state.remainingTarget.coerceIn(0, 24)
                    val need = targetTotal - state.readySize()
                    if (need <= 0) break
                    val chunkTarget = need.coerceIn(6, 10)
                    val alreadyReadyIds = synchronized(state.readyLock) { state.readyQueue.map { it.track.id }.toSet() }
                    val pulled = runCatching {
                        pullSimilarTracks(
                            session = state,
                            context = context,
                            excluded = excludedSnapshot + alreadyReadyIds,
                            target = chunkTarget,
                            rules = rules,
                            blocked = blocked,
                            names = names,
                            feedback = feedback,
                            gen = gen,
                            ver = ver,
                            isRefill = true,
                        )
                    }.getOrNull()
                    if (pulled == null) {
                        state.lastPrefetchError = "AM 相似推荐读取失败"
                        break
                    }
                    if (pulled.candidates.isNotEmpty()) {
                        state.pushReady(pulled.candidates)
                        state.prefetchExhausted = false
                        state.lastPrefetchError = ""
                        val modeTitle = if (state.byArtist) "相似歌手 · 后台预取" else "相似歌曲 · 后台预取"
                        lastExtendSummary = formatExtendDiagnostic(modeTitle, pulled, confirmed = -1)
                        app.host.log(
                            "ArtistRadio prefetch chunk: artist=${state.byArtist}, +${pulled.candidates.size}, " +
                                "ready=${state.readySize()}, raw=${pulled.stationRaw}+${pulled.fanRaw}, recycled=${pulled.recycled}",
                            null,
                        )
                        if (state.urgentRefill || !state.endless || (state.endless && state.batch.size < 18 && state.readySize() >= 8)) {
                            main.post { if (loop === state) scheduleLoopTick(60L) }
                        }
                    } else {
                        if (pulled.hadNetworkError) {
                            state.lastPrefetchError = pulled.lastError.ifBlank { "AM 推荐超时" }
                        } else {
                            state.prefetchExhausted = true
                        }
                        break
                    }
                    chunks++
                }
            } finally {
                state.prefetching.set(false)
                main.post {
                    if (loop === state && !app.stopped) {
                        app.refresh?.invoke()
                        if (state.urgentRefill || !state.endless || (state.endless && state.batch.size < 18 && state.readySize() >= 8)) {
                            scheduleLoopTick(80L)
                        }
                    }
                }
            }
        }
    }

    private val loopTick = object : Runnable {
        override fun run() {
            val state = loop ?: return
            if (app.stopped) return
            scheduleLoopTick(1100L)
            if (updating.get() || preparing || refillBusy || state.refilling) return
            if (android.os.SystemClock.elapsedRealtime() < state.retryAfterMs) return
            val ver = epoch
            val gen = app.accountGeneration
            owner({ ctrl ->
                val s = snapshot(ctrl)
                val ctx = if (state is Loop.SimilarLoop) radioContext(ctrl) else null
                main.post {
                    if (loop !== state || app.stopped || ver != epoch || gen != app.accountGeneration) return@post
                    if (updating.get() || state.refilling) return@post
                    val nowElapsed = android.os.SystemClock.elapsedRealtime()
                    if (state.pendingTracks.isNotEmpty() && nowElapsed > state.pendingUntilMs) {
                        state.pendingTracks.clear()
                        state.pendingBeforeIds = emptySet()
                    }
                    if (s.index >= 0 && s.items.isNotEmpty()) {
                        if (state.pendingTracks.isNotEmpty()) {
                            val adopted = matchInsertedQueueItems(
                                items = s.items,
                                beforeIds = state.pendingBeforeIds + state.batch.keys,
                                selected = state.pendingTracks.values.toList(),
                                fallbackUnmatched = false,
                            )
                            if (adopted.isNotEmpty()) {
                                state.batch.putAll(adopted)
                                if (group != null) inserted.putAll(adopted)
                                adopted.values.forEach { state.pendingTracks.remove(it.id) }
                                if (state.pendingTracks.isEmpty()) state.pendingBeforeIds = emptySet()
                            }
                        }
                        reAdoptLoopCurrent(s.now, state.batch)
                        val aliveIds = s.items.mapTo(mutableSetOf()) { it.q }
                        state.batch.keys.retainAll(aliveIds)
                        lastQuick = state.batch.toMap()
                    }
                    val tailMode = (state as? Loop.ArtistLoop)?.tailMode == true
                    val minBuf = if (state is Loop.SimilarLoop) 10 else 8
                    val plan = chainPlan(s, state.batch, minBuffer = minBuf, tailMode = tailMode)
                    if (plan.action == ChainAction.END) {
                        if (state.pendingTracks.isNotEmpty()) return@post
                        state.consecutiveEndTicks++
                        if (state.consecutiveEndTicks < 2) {
                            app.host.log("ArtistRadio loop end debounce #1 (now=${s.now.q}, idx=${s.index}, items=${s.items.size}, batch=${state.batch.size})", null)
                            return@post
                        }
                        stopLoop("user left loop queue (now=${s.now.q}, idx=${s.index}, items=${s.items.size})")
                        lastQuick = emptyMap()
                        app.refresh?.invoke()
                        return@post
                    }
                    state.consecutiveEndTicks = 0

                    // Keep SimilarLoop's RAM prefetch buffer topped up proactively while user listens.
                    if (state is Loop.SimilarLoop && ctx != null) {
                        val lowWater = if (state.endless) 14 else 1
                        if (state.readySize() < lowWater && !state.prefetching.get() && !state.prefetchExhausted) {
                            val excluded = if (s.index >= 0) s.items.drop(s.index).map { it.id }.toSet() else emptySet()
                            kickSimilarPrefetch(state, ctx, excluded, gen, ver)
                        }
                    }

                    // Finite 20/30 streaming completion: append ready chunks behind initial 10 even while
                    // still on the seed track (ChainAction.WAIT with ownedAhead > 0).
                    if (state is Loop.SimilarLoop && !state.endless) {
                        if (state.remainingTarget <= 0) {
                            val finishedBatch = state.batch.toMap()
                            stopLoop("finite stream completed")
                            lastQuick = finishedBatch
                            app.refresh?.invoke()
                            return@post
                        }
                        val chunk = state.drainReady(state.remainingTarget.coerceAtMost(10))
                        if (chunk.isNotEmpty()) {
                            state.refilling = true
                            state.urgentRefill = false
                            val feedbackNow = app.buildLocalFeedbackSnapshot()
                            recordSimilarProvenance(chunk, feedbackNow)
                            insertBatch(
                                rows = chunk.map { it.track },
                                count = chunk.size,
                                insertHow = 10,
                                gen = gen,
                                expected = ver,
                                anchorId = s.now.q,
                                immediate = false,
                                continuation = state,
                                silent = true,
                                strictAnchor = false,
                            ) { confirmed ->
                                state.remainingTarget = (state.remainingTarget - confirmed).coerceAtLeast(0)
                                if (state.remainingTarget <= 0 && loop === state) {
                                    val finishedBatch = state.batch.toMap()
                                    stopLoop("finite stream reached target")
                                    lastQuick = finishedBatch
                                    app.refresh?.invoke()
                                }
                            }
                            return@post
                        }
                        if (!state.prefetching.get() && state.prefetchExhausted) {
                            val finishedBatch = state.batch.toMap()
                            stopLoop("finite stream exhausted")
                            lastQuick = finishedBatch
                            app.refresh?.invoke()
                        }
                        return@post
                    }

                    val proactiveTopUp = state is Loop.SimilarLoop &&
                        shouldProactivelyTopUpSimilarQueue(state.endless, plan, state.readySize())
                    if (plan.action == ChainAction.WAIT && !proactiveTopUp) return@post
                    if (refillBusy || preparing) return@post
                    when (state) {
                        is Loop.ArtistLoop -> {
                            state.refilling = true
                            val rows = loopRows(state.rows, state.seen, state.mode)
                            if (rows.isEmpty()) {
                                stopLoop("artist loop unheard exhausted")
                                lastQuick = emptyMap()
                                app.refresh?.invoke()
                                app.toast("未听作品已全部播完，连听已结束")
                            } else {
                                insertBatch(
                                    rows = rows,
                                    count = 12,
                                    insertHow = plan.insertHow,
                                    gen = gen,
                                    expected = ver,
                                    anchorId = s.now.q,
                                    immediate = false,
                                    continuation = state,
                                    silent = true,
                                    strictAnchor = false,
                                )
                            }
                        }
                        is Loop.SimilarLoop -> {
                            val drainCount = if (proactiveTopUp) 10 else 12
                            val ready = state.drainReady(drainCount)
                            if (ready.isNotEmpty()) {
                                state.refilling = true
                                state.urgentRefill = false
                                val modeTitle = if (state.byArtist) "相似歌手 · 无限续补" else "相似歌曲 · 无限续补"
                                val feedbackNow = app.buildLocalFeedbackSnapshot()
                                recordSimilarProvenance(ready, feedbackNow)
                                app.host.log(
                                    "ArtistRadio instant refill from buffer: proactive=$proactiveTopUp, count=${ready.size}, how=${plan.insertHow}, remaining=${plan.remaining}",
                                    null,
                                )
                                insertBatch(
                                    rows = ready.map { it.track },
                                    count = ready.size,
                                    insertHow = plan.insertHow,
                                    gen = gen,
                                    expected = ver,
                                    anchorId = s.now.q,
                                    immediate = false,
                                    continuation = state,
                                    silent = true,
                                    strictAnchor = false,
                                ) { confirmed ->
                                    if (confirmed > 0) state.refillCount++
                                    lastExtendSummary = "$modeTitle\n从缓冲池秒补 ${ready.size} 首 · 确认入队 $confirmed 首（剩余缓冲 ${state.readySize()} 首）"
                                    if (loop === state && ctx != null && state.readySize() < 14) {
                                        val excl = if (s.index >= 0) s.items.drop(s.index).map { it.id }.toSet() else emptySet()
                                        kickSimilarPrefetch(state, ctx, excl, gen, ver)
                                    }
                                }
                                return@post
                            }
                            if (ctx == null) {
                                scheduleLoopRetry(state, "电台上下文不可用，已停止相似延伸")
                                return@post
                            }
                            if (state.prefetching.get()) {
                                // Prefetch is already in flight on similarNet; wait cleanly for its immediate wakeup.
                                state.urgentRefill = true
                                return@post
                            }
                            // Buffer empty and no prefetch active: kick immediate fetch & mark urgent.
                            state.prefetchExhausted = false
                            state.urgentRefill = true
                            val excluded = if (s.index >= 0) s.items.drop(s.index).map { it.id }.toSet() else emptySet()
                            kickSimilarPrefetch(state, ctx, excluded, gen, ver)
                        }
                    }
                }
            }, {
                main.post {
                    if (loop === state && !app.stopped) {
                        scheduleLoopRetry(state, "无法连接播放服务，已停止自动续播")
                    }
                }
            })
        }
    }

    fun quickInsert(
        rows: List<Track>,
        count: Int,
        tail: Boolean,
        gen: Long,
        expected: Int,
        anchorId: Long,
        immediate: Boolean = false,
        repeatMode: Int = -1,
    ) {
        insertBatch(
            rows = rows,
            count = count,
            insertHow = if (tail) 2 else 3,
            gen = gen,
            expected = expected,
            anchorId = anchorId,
            immediate = immediate,
            continuation = if (repeatMode >= 0) Loop.ArtistLoop(rows, repeatMode, tailMode = tail) else null,
            silent = false,
            strictAnchor = false,
        )
    }

    private fun insertBatch(
        rows: List<Track>,
        count: Int,
        insertHow: Int,
        gen: Long,
        expected: Int,
        anchorId: Long,
        immediate: Boolean = false,
        continuation: Loop? = null,
        silent: Boolean = false,
        strictAnchor: Boolean = false,
        onCommitted: ((Int) -> Unit)? = null,
    ) {
        if (app.stopped || gen != app.accountGeneration || epoch != expected) {
            if (continuation != null && loop === continuation) continuation.refilling = false
            if (!silent) app.toast("播放环境已变化，请重试")
            return
        }
        if (preparing || refillBusy || !updating.compareAndSet(false, true)) {
            if (continuation != null && loop === continuation) {
                scheduleLoopRetry(continuation, "队列长时间繁忙，已停止自动续播")
            } else if (!silent) {
                app.toast("队列正在更新，请稍后重试")
            }
            return
        }
        val g = group
        val rules = app.buildPreferencesSnapshot(g?.id.orEmpty())
        val (bannedIds, bannedNames) = app.blockedSnapshot(g)
        val liveFeedback = app.buildLocalFeedbackSnapshot()
        val fail = {
            if (epoch == expected) {
                updating.set(false)
                app.host.log("ArtistRadio insertBatch fail: how=$insertHow, silent=$silent, loop=${continuation != null}", null)
                if (continuation != null && loop === continuation) {
                    scheduleLoopRetry(continuation, "自动续播失败，请重试")
                } else if (!silent) {
                    app.toast("当前曲目已变更或无法插入，请重试")
                }
            }
        }
        owner({ ctrl ->
            if (app.stopped || epoch != expected || gen != app.accountGeneration) {
                main.post {
                    if (epoch == expected) {
                        updating.set(false)
                        if (continuation != null && loop === continuation) continuation.refilling = false
                    }
                }
                return@owner
            }
            val s = snapshot(ctrl)
            if (s.index < 0 || (strictAnchor && s.now.q != anchorId)) {
                main.post { fail() }
                return@owner
            }
            // For an already-active infinite loop refill, re-verify live queue state right before writing
            // so a user track switch during an async fetch never writes stale recommendations back.
            var effectiveHow = insertHow
            if (continuation != null && loop === continuation && continuation.batch.isNotEmpty()) {
                val tailMode = (continuation as? Loop.ArtistLoop)?.tailMode == true
                val liveMinBuf = if (continuation is Loop.SimilarLoop) 10 else 8
                val liveBatchView = LinkedHashMap(continuation.batch)
                reAdoptLoopCurrent(s.now, liveBatchView)
                val livePlan = chainPlan(s, liveBatchView, minBuffer = liveMinBuf, tailMode = tailMode)
                if (livePlan.action == ChainAction.END && continuation.pendingTracks.isEmpty()) {
                    main.post {
                        if (epoch == expected) {
                            updating.set(false)
                            if (loop === continuation) {
                                stopLoop("queue switched before insertBatch write (now=${s.now.q}, idx=${s.index}, items=${s.items.size})")
                                lastQuick = emptyMap()
                                app.refresh?.invoke()
                            }
                        }
                    }
                    return@owner
                }
                effectiveHow = livePlan.insertHow
            }
            val guardedHow = resolveLiveInsertionHow(effectiveHow, canAddToQueueSection(ctrl))
            if (guardedHow != effectiveHow) {
                app.host.log("ArtistRadio insertBatch: queueSection empty, fallback how $effectiveHow -> $guardedHow", null)
                effectiveHow = guardedHow
            }
            val before = s.items.map { it.q }.toSet()
            val allowedRows = rows.filter { t ->
                !liveFeedback.isDisliked(t) &&
                    t.aid !in bannedIds &&
                    norm(t.name) !in bannedNames &&
                    mainNames(t.name).none { it in bannedNames }
            }
            val liveQueuedIds = s.items.drop(s.index).flatMap { it.altIds + it.id }.filter { it.isNotEmpty() }.toSet()
            val selected = quickBatch(allowedRows, liveQueuedIds, count, rules)
            if (selected.isEmpty()) {
                main.post {
                    if (epoch == expected) {
                        updating.set(false)
                        if (continuation != null && loop === continuation) {
                            if (continuation is Loop.SimilarLoop) {
                                continuation.refilling = false
                                continuation.urgentRefill = true
                                scheduleLoopTick(200L)
                            } else {
                                scheduleLoopRetry(continuation, "没有可继续加入的新曲目，已停止自动续播")
                            }
                        } else if (!silent) {
                            app.toast("没有可加入的新曲目，已排除待播和屏蔽歌曲")
                        }
                    }
                }
                return@owner
            }
            val h = ownerHandler() ?: error("service")
            check(epoch == expected && !app.stopped)
            write(ctrl, selected, effectiveHow)
            val tracks = selected.associateBy { it.id }
            var found = emptyMap<Long, Track>()
            collectNewQueueIds(selected.size, maxAttempts = 28, readNow = {
                if (epoch == expected) found = runCatching {
                    matchInsertedQueueItems(snapshot(ctrl).items, before, selected, fallbackUnmatched = false)
                }.getOrDefault(found)
                found.keys.toList()
            }, scheduleNext = { ms, block -> h.postDelayed(block, ms) }, done = {
                if (epoch == expected && found.size < selected.size) {
                    found = runCatching {
                        matchInsertedQueueItems(snapshot(ctrl).items, before, selected, fallbackUnmatched = true)
                    }.getOrDefault(found)
                }
                val liveCtx = if (continuation is Loop.SimilarLoop) radioContext(ctrl) else null
                val postExcluded = runCatching {
                    val liveSnap = snapshot(ctrl)
                    if (liveSnap.index >= 0) liveSnap.items.drop(liveSnap.index).map { it.id }.toSet() else emptySet()
                }.getOrDefault(emptySet())
                main.post {
                    if (epoch != expected) return@post
                    updating.set(false)
                    onCommitted?.invoke(found.size)
                    val matchedSongIds = found.values.map { it.id }.toSet()
                    val unconfirmed = selected.filter { it.id !in matchedSongIds }
                    if (continuation != null) {
                        continuation.refilling = false
                        if (found.isNotEmpty()) {
                            continuation.consecutiveFailures = 0
                            continuation.retryAfterMs = 0L
                            if (continuation is Loop.ArtistLoop) {
                                continuation.seen.addAll(selected.map { it.key })
                                if (loop === continuation) continuation.refillCount++
                            }
                            continuation.batch.putAll(found)
                            if (unconfirmed.isNotEmpty()) {
                                unconfirmed.forEach { continuation.pendingTracks[it.id] = it }
                                continuation.pendingBeforeIds = before
                                continuation.pendingUntilMs = android.os.SystemClock.elapsedRealtime() + 15_000L
                            }
                            lastQuick = continuation.batch.toMap()
                            val keepActive = continuation !is Loop.SimilarLoop || continuation.endless || continuation.remainingTarget > 0
                            if (keepActive) {
                                loop = continuation
                                scheduleLoopTick(1000L)
                                if (continuation is Loop.SimilarLoop && liveCtx != null) {
                                    kickSimilarPrefetch(continuation, liveCtx, postExcluded, gen, expected)
                                }
                            }
                            app.refresh?.invoke()
                        } else if (loop === continuation) {
                            app.host.log("ArtistRadio insertBatch unconfirmed: how=$effectiveHow, selected=${selected.size}, before=${before.size}", null)
                            scheduleLoopRetry(continuation, "AM 未确认新加入的待播曲目，已停止自动续播")
                        }
                    } else {
                        lastQuick = found.toMap()
                    }
                    if (immediate && effectiveHow == 3 && found.isNotEmpty()) owner({ live ->
                        val now = snapshot(live)
                        val next = now.items.getOrNull(now.index + 1)
                        if (!app.stopped && epoch == expected && now.now == s.now && next != null && next.q in found) {
                            api.getMethod("skipToNextItem").invoke(live)
                        }
                    })
                    if (g != null) {
                        inserted.putAll(found)
                        quickBefore = before
                        val remaining = tracks - matchedSongIds
                        quickPending = (quickPending - matchedSongIds) + remaining
                    }
                    if (!silent) {
                        val posLabel = when (effectiveHow) {
                            2 -> "队尾"
                            10 -> "待播队列末尾"
                            else -> "接下来播放"
                        }
                        val suffix = when {
                            continuation is Loop.SimilarLoop && continuation.endless && found.isNotEmpty() -> " · 已开启无限续播"
                            continuation is Loop.SimilarLoop && !continuation.endless && continuation.remainingTarget > 0 && found.isNotEmpty() ->
                                " · 后台继续补足至 ${found.size + continuation.remainingTarget} 首"
                            continuation is Loop.ArtistLoop && found.isNotEmpty() -> " · 已开启自动续播"
                            else -> ""
                        }
                        app.toast(
                            if (found.size == selected.size) "已加入 ${found.size} 首 · $posLabel$suffix"
                            else "已请求 ${selected.size} 首，确认 ${found.size} 首$suffix",
                        )
                    }
                }
            })
        }, fail)
    }

    val session get() = epoch
    val canUndo get() = lastQuick.isNotEmpty() || loop != null
    fun undoQuick() {
        val activeLoop = loop
        val endedLabel = when (activeLoop) {
            is Loop.SimilarLoop -> "相似延伸"
            is Loop.ArtistLoop -> "连听"
            null -> ""
        }
        val ids = LinkedHashMap<Long, Track>().apply {
            putAll(lastQuick)
            activeLoop?.let { putAll(it.batch) }
        }
        stopLoop("undoQuick")
        app.refresh?.invoke()
        val ver = epoch
        if (ids.isEmpty()) {
            if (endedLabel.isNotEmpty()) app.toast("已结束$endedLabel")
            return
        }
        if (preparing || refillBusy || !updating.compareAndSet(false, true)) return app.toast("请稍后重试")
        owner({ ctrl ->
            val remove = api.getMethod("removeQueueItemWithId", java.lang.Long.TYPE)
            val s = snapshot(ctrl)
            check(s.index >= 0)
            val future = s.items.drop(s.index + 1).filter { it.q in ids }
            if (future.isEmpty()) {
                main.post {
                    if (ver == epoch) {
                        lastQuick = emptyMap()
                        updating.set(false)
                        app.toast(if (endedLabel.isNotEmpty()) "已结束$endedLabel" else "没有可移除的未播插播歌曲")
                    }
                }
                return@owner
            }
            val removedIds = mutableSetOf<Long>()
            for (i in future.asReversed()) {
                if (epoch != ver || app.stopped || item(api.getMethod("getCurrentItem").invoke(ctrl)) != s.now) break
                remove.invoke(ctrl, i.q)
                removedIds += i.q
            }
            main.post {
                if (ver == epoch) {
                    inserted.keys.removeAll(removedIds)
                    lastQuick = emptyMap()
                    updating.set(false)
                    app.toast(
                        if (endedLabel.isNotEmpty()) "已结束$endedLabel，移除 ${removedIds.size} 首待播"
                        else "已移除本次插入的 ${removedIds.size} 首未播歌曲",
                    )
                }
            }
        }, { if (ver == epoch) { updating.set(false); app.toast("撤销失败，请查看待播") } })
    }

    private val offered = mutableMapOf<String, Track>()
    private val owned = mutableSetOf<Long>()
    private val hosts = mutableSetOf<Long>()
    private var pendingExpectedSongIds = setOf<String>()
    private var pendingBeforeIds = setOf<Long>()
    private var pendingCount = 0
    private var pendingUntilMs = 0L
    private var stationMissingTicks = 0
    private var last = -1L
    private var acquiring = false
    private var editing = false
    @Volatile private var restore = false
    @Volatile private var restoreSeq = 0L
    @Volatile private var autoWrite = false
    private val updating = AtomicBoolean()
    private val extendedIds=mutableSetOf<String>()
    private fun warmRelated(g:Group,tracks:List<Track>) {
        if(g.explorePct==0 || g!==group || extendedIds.size>=8) return
        val members=g.members()
        val selected=members+members.mapNotNull { app.resolved[it] }
        val t=tracks.firstOrNull { it.aid !in selected && valid(it.aid) &&
            it.aid !in extendedIds && app.remote[it.aid].isNullOrEmpty() } ?: return
        extendedIds+=t.aid
        app.expand(Artist(t.aid,t.name,t.art,example=t.id),deep=false)
    }
    private val warmedIds = mutableSetOf<String>()

    data class Item(
        val q: Long,
        val id: String,
        val continuous: Boolean = false,
        val altIds: Set<String> = emptySet(),
        val key: String = "",
    )
    data class Snap(val now: Item, val items: List<Item>, val index: Int)

    private val passiveTick = object : Runnable {
        override fun run() {
            if (app.stopped) return
            sampleGlobalPlayback()
            if (lastObservedPlaying) {
                main.postDelayed(this, 2_500L)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (app.stopped) return
            if (state?.state == PlaybackState.STATE_PLAYING) {
                lastObservedPlaying = true
            }
            schedulePassiveSample(0L)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            if (app.stopped) return
            schedulePassiveSample(120L)
        }
    }

    private fun schedulePassiveSample(delayMs: Long) {
        if (app.stopped) return
        if (delayMs > 0L && passiveSampleScheduled) return
        passiveSampleScheduled = true
        main.postDelayed({
            passiveSampleScheduled = false
            if (app.stopped) return@postDelayed
            sampleGlobalPlayback()
            if (lastObservedPlaying) {
                main.removeCallbacks(passiveTick)
                main.postDelayed(passiveTick, 2_500L)
            }
        }, delayMs)
    }

    /**
     * Global passive effective-listening sampler: observes ANY song played anywhere in Apple Music
     * (albums, playlists, search, native stations, or Artist Radio) and commits only after genuine
     * continuous listening (>= 30s or >= 40% for short tracks).
     */
    private fun sampleGlobalPlayback() {
        if (app.stopped) return
        owner({ ctrl ->
            val s = findRunningService()
            val facade = s?.let { fieldOrNull(it, "L") }
            val queueItem = runCatching { api.getMethod("getCurrentItem").invoke(ctrl) }.getOrNull()
            val mediaItem = queueItem?.let { call(it, "getItem") }
            val qid = value(queueItem, "getPlaybackQueueId").toLongOrNull() ?: -1L
            val tid = sequenceOf("getSubscriptionStoreId", "getPlaybackStoreId", "getId", "getReportingAdamId")
                .map { value(mediaItem, it) }.firstOrNull(::valid)
                ?: value(mediaItem, "getPersistentId").takeIf { it.isNotEmpty() && it != "0" }?.let { "l:$it" }.orEmpty()
            var title = value(mediaItem, "getTitle")
            var artist = value(mediaItem, "getArtistName").ifBlank { value(mediaItem, "getSubTitle") }
            val isLive = (call(mediaItem, "isLiveRadio") == true) || (call(mediaItem, "isRadioEpisode") == true)
            var posMs = (runCatching { api.getMethod("getCurrentPosition").invoke(ctrl) as? Number }.getOrNull()?.toLong() ?: 0L).coerceAtLeast(0L)
            var durMs = (runCatching { api.getMethod("getDuration").invoke(ctrl) as? Number }.getOrNull()?.toLong()
                ?: value(mediaItem, "getDuration").toLongOrNull()
                ?: 0L).coerceAtLeast(0L)
            val buffering = runCatching { api.getMethod("isBuffering").invoke(ctrl) == true }.getOrDefault(false)
            val facadePlaying = facade?.let { call(it, "isPlaying") == true }
            val mcState = mediaController?.playbackState
            val sessionPlaying = mcState?.state == PlaybackState.STATE_PLAYING
            val playing = facadePlaying ?: sessionPlaying

            if (title.isEmpty() || artist.isEmpty()) {
                val md = mediaController?.metadata
                if (title.isEmpty()) title = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
                if (artist.isEmpty()) artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
                if (durMs == 0L) durMs = (md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
                if (posMs == 0L && mcState != null) posMs = mcState.position.coerceAtLeast(0L)
            }

            val nowMs = System.currentTimeMillis()
            val sample = PlaybackSample(
                queueId = qid,
                trackId = tid,
                title = title,
                artist = artist,
                positionMs = posMs,
                durationMs = durMs,
                playing = playing,
                buffering = buffering,
                isLive = isLive,
                nowMs = nowMs,
            )
            synchronized(trackerLock) {
                val trackKey = heardTrackKey(artist, title)
                val changed = (tid.isNotEmpty() && lastOutcomeTrackId.isNotEmpty() && tid != lastOutcomeTrackId) ||
                    (trackKey.isNotEmpty() && lastOutcomeKey.isNotEmpty() && trackKey != lastOutcomeKey)
                if (changed) {
                    val prevAccMs = listeningTracker.currentAccumulatedMs()
                    if (!listeningTracker.isCurrentCommitted() && prevAccMs in 1L..14_999L) {
                        provenance.updateOutcome(lastOutcomeTrackId, lastOutcomeKey, "quick_skip")
                    }
                    lastOutcomeTrackId = tid
                    lastOutcomeKey = trackKey
                    if (playing && !isLive) {
                        provenance.updateOutcome(tid, trackKey, "started")
                    }
                } else if (lastOutcomeTrackId.isEmpty() && lastOutcomeKey.isEmpty() && (tid.isNotEmpty() || trackKey.isNotEmpty())) {
                    lastOutcomeTrackId = tid
                    lastOutcomeKey = trackKey
                    if (playing && !isLive) {
                        provenance.updateOutcome(tid, trackKey, "started")
                    }
                }
                listeningTracker.onSample(sample)
            }
            if (playing && !buffering && valid(tid)) runCatching { nativeFilter(ctrl,queueItem,mediaItem,qid,tid,title,artist,isLive) }
            val active = playing && !isLive
            lastObservedPlaying = active
            if (active) {
                main.post {
                    if (!app.stopped && lastObservedPlaying) {
                        main.removeCallbacks(passiveTick)
                        main.postDelayed(passiveTick, 2_500L)
                    }
                }
            }
        }, fail = {
            // Fallback: if service isn't reachable yet, sample from MediaController directly if connected.
            val mc = mediaController ?: return@owner
            val md = mc.metadata ?: return@owner
            val st = mc.playbackState ?: return@owner
            val title = md.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
            val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
            val mediaId = md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty().trim()
            val tid = if (valid(mediaId)) mediaId else ""
            val playing = st.state == PlaybackState.STATE_PLAYING
            val buffering = st.state == PlaybackState.STATE_BUFFERING
            val durMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
            val posMs = st.position.coerceAtLeast(0L)
            synchronized(trackerLock) {
                listeningTracker.onSample(
                    PlaybackSample(
                        queueId = -1L,
                        trackId = tid,
                        title = title,
                        artist = artist,
                        positionMs = posMs,
                        durationMs = durMs,
                        playing = playing,
                        buffering = buffering,
                        isLive = false,
                        nowMs = System.currentTimeMillis(),
                    ),
                )
            }
            lastObservedPlaying = playing
            if (playing) {
                main.removeCallbacks(passiveTick)
                main.postDelayed(passiveTick, 2_500L)
            }
        })
    }

    val radioProbe = RadioProbe(app)
    val homeSources=HomeSources(app)

    fun startNativeArtist(id:String,name:String,accepted:()->Unit) {
        if(!valid(id) || preparing || updating.get() || refillBusy) return app.toast("播放器忙，请稍后再试")
        val ver=epoch
        val station="ra.a-"+id
        val fail={ app.toast("AM 未接受歌手电台，请在偏好中测试上游") }
        ownerReadyForLaunch(ver,{ ctrl ->
            val builder=loader.loadClass(pkg+"queue.RadioPlaybackQueueItemProvider\$Builder")
            val b=builder.getDeclaredConstructor().apply { isAccessible=true }.newInstance()
            builder.getMethod("containerType",Integer.TYPE).invoke(b,3)
            builder.getMethod("stationId",String::class.java).invoke(b,station)
            builder.getMethod("title",String::class.java).invoke(b,name)
            val p=builder.getMethod("build").invoke(b)
            check(provider.isInstance(p) && value(p,"getStationId")==station)
            if(ver!=epoch || app.stopped) return@ownerReadyForLaunch
            api.getMethod("prepare",provider,Integer.TYPE,java.lang.Boolean.TYPE).invoke(ctrl,p,5,true)
            main.post {
                if(ver==epoch && !app.stopped) {
                    stop()
                    accepted()
                    app.toast("已请求 AM 播放 "+name+" 电台")
                }
            }
        },fail)
    }

    private fun recordSimilarProvenance(candidates: List<ScoredSimilarCandidate>, feedback: LocalFeedbackSnapshot) {
        val nowMs = System.currentTimeMillis()
        for (c in candidates) {
            provenance.record(
                TrackProvenance(
                    trackId = c.track.id,
                    canonicalKey = c.track.canonicalKey,
                    sourceKind = c.sourceKind,
                    sourceLabel = c.sourceLabel,
                    originalSeed = c.originalSeed,
                    generation = c.generation,
                    originalRank = c.originalRank,
                    independentSeeds = c.independentSeeds,
                    recommendedAtMs = nowMs,
                    lastPlayedDaysAgo = feedback.lastPlayedDaysAgo(c.track, nowMs),
                    recycled = c.recycled,
                    outcome = "queued",
                ),
            )
        }
    }

    private fun formatExtendDiagnostic(modeTitle: String, res: ExtendPullResult, confirmed: Int): String = buildString {
        append(modeTitle)
        val sources = listOfNotNull(
            if (res.stationRaw > 0) "电台返回 ${res.stationRaw}" else null,
            if (res.fanRaw > 0) "粉丝喜爱 ${res.fanRaw}" else null,
            if (res.recycled > 0) "池内轮播 ${res.recycled}" else null,
        ).joinToString(" · ")
        if (sources.isNotEmpty()) append("\n$sources")
        val filtered = listOfNotNull(
            if (res.filteredSameArtist > 0) "排除原歌手 ${res.filteredSameArtist}" else null,
            if (res.filteredVersion > 0) "版本过滤 ${res.filteredVersion}" else null,
            if (res.filteredDup > 0) "三层去重/在队 ${res.filteredDup}" else null,
            if (res.filteredBlocked > 0) "屏蔽/踩过 ${res.filteredBlocked}" else null,
        ).joinToString(" · ")
        if (filtered.isNotEmpty()) append("\n筛除：$filtered")
        when {
            confirmed >= 0 -> append("\n筛后 ${res.tracks.size} 首 · 确认入队 $confirmed 首")
            res.tracks.isNotEmpty() -> append("\n筛后 ${res.tracks.size} 首 · 正在入队")
            res.lastError.isNotBlank() -> append("\n结果：${res.lastError}")
        }
    }

    private fun pullSimilarTracks(
        session: Loop.SimilarLoop,
        context: Any,
        excluded: Set<String>,
        target: Int,
        rules: Map<String, Int>,
        blocked: Set<String>,
        names: Set<String>,
        feedback: LocalFeedbackSnapshot,
        gen: Long,
        ver: Int,
        isRefill: Boolean,
    ): ExtendPullResult {
        fun active() = !app.stopped && gen == app.accountGeneration && ver == epoch
        val nowMs = System.currentTimeMillis()
        // Gather slightly above target so ranking + cooldown + soft artist spacing has breathing room.
        val gatherGoal = (target + 4).coerceAtMost(target * 2)
        val batchCandidates = linkedMapOf<String, ScoredSimilarCandidate>()
        val batchDedup = SimilarDedupIndex().apply { add(session.seed) }
        var stationRaw = 0
        var fanRaw = 0
        var filteredSameArtist = 0
        var filteredDup = 0
        var filteredVersion = 0
        var filteredBlocked = 0
        var recycled = 0
        var calls = 0
        var lastError = ""
        var hadNetworkError = false
        val started = android.os.SystemClock.elapsedRealtime()
        val maxCalls = if (isRefill) 10 else 12
        val timeBudgetMs = if (isRefill) 16_000L else 13_000L
        val originalSeedDesc = if (session.byArtist) session.artist.name else "${session.seed.title} · ${session.artist.name}"

        fun accept(
            t: Track,
            sourceKind: String,
            sourceLabel: String,
            generation: Int,
            originalRank: Int,
            seedTag: String,
            allowSeen: Boolean = false,
            isRecycled: Boolean = false,
        ): Boolean {
            if (!valid(t.id)) return false
            if (t.id in excluded || batchDedup.contains(t, deduplicateWorkFamily = true)) {
                filteredDup++
                return false
            }
            if (!allowSeen && session.dedup.contains(t, deduplicateWorkFamily = true)) {
                // If an already-accepted track is recommended again by a different independent seed, record cross-seed evidence.
                val existing = session.acceptedPool.firstOrNull { it.track.id == t.id || it.track.canonicalKey == t.canonicalKey }
                if (existing != null && seedTag !in existing.independentSeeds) {
                    val idx = session.acceptedPool.indexOf(existing)
                    if (idx >= 0) {
                        session.acceptedPool[idx] = existing.copy(independentSeeds = existing.independentSeeds + seedTag)
                    }
                }
                filteredDup++
                return false
            }
            if (feedback.isDisliked(t) || !rules.permits(t)) {
                filteredBlocked++
                return false
            }
            val artistCheck = checkConservativeArtistExclusion(
                candidate = t,
                seed = session.seed,
                seedArtistIds = session.seedIds,
                seedArtistNames = session.seedNames,
                excludeSeedArtist = session.exclude,
                bannedIds = blocked,
                bannedNames = names,
            )
            if (!artistCheck.allowed) {
                val isBlocked = (t.aid.isNotEmpty() && t.aid in blocked) ||
                    norm(t.name) in names ||
                    mainNames(t.name).any { it in names }
                if (isBlocked) filteredBlocked++ else filteredSameArtist++
                return false
            }
            if (!acceptSimilarVersion(t, session.seed, session.cleanVersions)) {
                filteredVersion++
                return false
            }
            val scored = ScoredSimilarCandidate(
                track = t,
                sourceKind = sourceKind,
                sourceLabel = sourceLabel,
                originalSeed = originalSeedDesc,
                generation = generation,
                originalRank = originalRank,
                independentSeeds = setOf(seedTag),
                uncertainArtistId = artistCheck.uncertainArtistId,
                recycled = isRecycled,
            )
            val key = t.canonicalKey.ifEmpty { t.key }
            batchCandidates[key] = scored
            batchDedup.add(t)
            if (!allowSeen) {
                session.dedup.add(t)
                if (session.acceptedPool.none { it.track.canonicalKey == t.canonicalKey || it.track.id == t.id }) {
                    session.acceptedPool += scored
                }
            }
            return true
        }

        fun runCursorLoop(
            startCursor: DetachedCursor,
            sourceKind: String,
            sourceLabel: String,
            generation: Int,
            seedTag: String,
        ): DetachedCursor {
            var cur = startCursor
            var dryRaw = 0
            var zeroAccepted = 0
            var rankOffset = 0
            while (active() && !shouldStopRadioRounds(
                    byArtist = session.byArtist,
                    acceptedCount = batchCandidates.size,
                    targetCount = gatherGoal,
                    consecutiveDryRaw = dryRaw,
                    consecutiveZeroAccepted = zeroAccepted,
                    calls = calls,
                    maxCalls = maxCalls,
                ) && android.os.SystemClock.elapsedRealtime() - started < timeBudgetMs
            ) {
                val wanted = (gatherGoal - batchCandidates.size + 2).coerceIn(3, 10)
                calls++
                val result = runCatching { radioProbe.candidates(context, cur, gen, wanted) }
                val batch = result.getOrNull()
                if (batch == null) {
                    val msg = result.exceptionOrNull()?.message.orEmpty()
                    hadNetworkError = true
                    lastError = if (msg.startsWith("超时")) "AM 超时或未返回候选" else "AM 推荐请求失败"
                    break
                }
                cur = batch.nextCursor
                stationRaw += batch.tracks.size
                val before = batchCandidates.size
                val freshRaw = batch.tracks.filter {
                    it.id != session.seed.id && it.id !in excluded && !session.dedup.contains(it, deduplicateWorkFamily = false)
                }
                if (freshRaw.isEmpty()) {
                    filteredDup += batch.tracks.size
                    dryRaw++
                    zeroAccepted++
                    continue
                }
                dryRaw = 0
                val missing = freshRaw.filter {
                    (session.exclude && !valid(it.aid)) ||
                        (!valid(it.albumId) && rules.keys.any { key -> key.startsWith("b:") })
                }
                val full = if (missing.isEmpty()) emptyMap() else runCatching {
                    app.catalog.lookupTracks(missing.map { it.id }).associateBy { it.id }
                }.getOrDefault(emptyMap())
                for (raw in freshRaw) {
                    rankOffset++
                    val t = full[raw.id] ?: raw
                    accept(
                        t = t,
                        sourceKind = sourceKind,
                        sourceLabel = sourceLabel,
                        generation = generation,
                        originalRank = rankOffset,
                        seedTag = seedTag,
                    )
                    if (batchCandidates.size >= gatherGoal) break
                }
                if (batchCandidates.size == before) zeroAccepted++ else zeroAccepted = 0
            }
            return cur
        }

        val primarySourceKind = if (session.byArtist) "similar_artist_station" else "similar_song_radio"
        val primarySourceLabel = if (session.byArtist) "${session.artist.name} 与类似艺人电台" else "「${session.seed.title}」单曲电台"
        val primarySeedTag = if (session.byArtist) "station:${session.shelf.station}" else "song:${session.seed.id}"

        // 1. Continue existing active radio cursor first, then any queued primary seed cursors (Gen 1).
        session.activeCursor?.let { activeCur ->
            if (activeCur.validTarget && batchCandidates.size < gatherGoal && active()) {
                val activeGen = if (!session.byArtist && session.usedPivotIds.isNotEmpty()) 2 else 1
                val activeKind = if (activeGen == 2) "similar_song_pivot" else primarySourceKind
                val activeLabel = if (activeGen == 2) "第 2 代延伸（锚定「${session.seed.title}」）" else primarySourceLabel
                session.activeCursor = runCursorLoop(activeCur, activeKind, activeLabel, activeGen, primarySeedTag)
            }
        }
        while (batchCandidates.size < gatherGoal && session.seedQueue.isNotEmpty() && active() &&
            calls < maxCalls && android.os.SystemClock.elapsedRealtime() - started < timeBudgetMs
        ) {
            val nextSeed = session.seedQueue.removeFirst()
            if (nextSeed.validTarget) {
                session.activeCursor = runCursorLoop(nextSeed, primarySourceKind, primarySourceLabel, 1, primarySeedTag)
            }
        }

        // 2. For similar-artist: if `<Artist> & Similar Artists` ran dry on reasonType=3,
        // try fresh cold-start shuffles of the EXACT SAME verified station (up to 3 times).
        while (session.byArtist && batchCandidates.size < gatherGoal && session.stationRestarts < 3 &&
            session.shelf.station.startsWith("ra.") && calls < maxCalls &&
            active() && android.os.SystemClock.elapsedRealtime() - started < timeBudgetMs
        ) {
            session.stationRestarts++
            val beforeRestart = batchCandidates.size
            session.activeCursor = runCursorLoop(
                DetachedCursor(stationId = session.shelf.station, reasonType = 1),
                primarySourceKind,
                primarySourceLabel,
                1,
                "$primarySeedTag:r${session.stationRestarts}",
            )
            if (batchCandidates.size == beforeRestart) break
        }

        // 3. For similar-song: strictly cap hop drift at Gen 2 (ONLY Gen-1 direct recommendations may act
        // as pivots), and periodically re-anchor back to the original song seed every 2 pivots.
        while (!session.byArtist && batchCandidates.size < gatherGoal && calls < maxCalls &&
            active() && android.os.SystemClock.elapsedRealtime() - started < timeBudgetMs
        ) {
            if (session.pivotsSinceOriginalRefresh >= 2 && songSeed(session.seed.id)) {
                session.pivotsSinceOriginalRefresh = 0
                val beforeOrig = batchCandidates.size
                session.activeCursor = runCursorLoop(
                    DetachedCursor(stationId = session.seed.id, reasonType = 1),
                    primarySourceKind,
                    primarySourceLabel,
                    1,
                    "$primarySeedTag:reanchor",
                )
                if (batchCandidates.size >= gatherGoal) break
                if (batchCandidates.size > beforeOrig) continue
            }
            val pivot = selectGen1Pivot(
                pool = session.acceptedPool,
                seed = session.seed,
                usedPivotIds = session.usedPivotIds,
                usedPivotArtists = session.usedPivotArtists,
            ) ?: break
            session.usedPivotIds += pivot.track.id
            norm(pivot.track.name).takeIf { it.isNotEmpty() }?.let { session.usedPivotArtists += it }
            session.pivotsSinceOriginalRefresh++
            session.activeCursor = runCursorLoop(
                DetachedCursor(stationId = pivot.track.id, reasonType = 1),
                "similar_song_pivot",
                "二跳延伸（经由「${pivot.track.title}」）",
                2,
                "pivot:${pivot.track.id}",
            )
        }

        // 4. For similar-artist: pull verified AM Home `<Artist> 的粉丝喜爱的内容` shelf tracks (Gen 1).
        if (session.byArtist && batchCandidates.size < gatherGoal && session.shelf.fans.isNotEmpty() && active()) {
            if (!session.fanPoolLoaded) {
                session.fanPoolLoaded = true
                session.fanPool = runCatching { app.catalog.fanTracks(session.shelf.fans) }.getOrDefault(emptyList())
                if (session.fanPool.isEmpty() && stationRaw == 0) {
                    lastError = "无法从当前地区曲库读取粉丝喜爱曲目"
                }
            }
            val fanLabel = "${session.artist.name} 的粉丝喜爱的内容"
            while (batchCandidates.size < gatherGoal && session.fanOffset < session.fanPool.size) {
                val rank = session.fanOffset + 1
                val cand = session.fanPool[session.fanOffset++]
                fanRaw++
                accept(
                    t = cand,
                    sourceKind = "similar_artist_fans",
                    sourceLabel = fanLabel,
                    generation = 1,
                    originalRank = rank,
                    seedTag = "fans:${session.artist.name}",
                )
            }
        }

        // Supplement only with verified artists from the same artist page.
        if(session.byArtist && batchCandidates.size<target && active()) {
            val peers=app.amExploreStore.profileSimilarFor(session.resolvedAid)
            val end=minOf(session.profileOffset+2,peers.size)
            while(session.profileOffset<end && batchCandidates.size<target && active() &&
                android.os.SystemClock.elapsedRealtime()-started<timeBudgetMs) {
                val peer=peers[session.profileOffset++]
                val list=runCatching { app.catalog.popular(peer) }.getOrDefault(emptyList())
                for((index,t) in list.withIndex()) {
                    if(t.aid!=peer.id) continue
                    fanRaw++
                    accept(t=t,sourceKind="similar_artist_profile",sourceLabel=session.artist.name+" · AM 艺人页相似艺人",
                        generation=1,originalRank=index+1,seedTag="profile:"+peer.id)
                    if(batchCandidates.size>=gatherGoal) break
                }
            }
        }

        // 5. For infinite mode only: if all fresh Gen-1 + Gen-2 candidates are exhausted,
        // smoothly top up remaining slots from already-accepted session tracks (with controlled recency).
        if (isRefill && session.endless && batchCandidates.size < target && session.acceptedPool.isNotEmpty() && active()) {
            val recycledRows = recycleVerifiedPool(
                verified = session.acceptedPool.map { it.track },
                excludedIds = excluded + session.seed.id + batchCandidates.values.map { it.track.id },
                recentKeys = session.recentRecycledKeys.toSet(),
                count = target - batchCandidates.size,
                rules = rules,
            )
            val byId = session.acceptedPool.associateBy { it.track.id }
            for (t in recycledRows) {
                val orig = byId[t.id]
                if (accept(
                        t = t,
                        sourceKind = orig?.sourceKind ?: primarySourceKind,
                        sourceLabel = orig?.sourceLabel ?: primarySourceLabel,
                        generation = orig?.generation ?: 1,
                        originalRank = orig?.originalRank ?: 1,
                        seedTag = "recycle",
                        allowSeen = true,
                        isRecycled = true,
                    )
                ) {
                    recycled++
                    session.recentRecycledKeys.addLast(t.key)
                    val maxRecent = (session.acceptedPool.size / 2).coerceIn(1, 14)
                    while (session.recentRecycledKeys.size > maxRecent) session.recentRecycledKeys.removeFirst()
                }
            }
        }

        // 6. Apply rank-preserving scoring: AM baseline + Gen-1 anchor + positive quick preference lift
        //    + soft recency cooldown + conservative missing-ID demotion + soft artist spacing.
        val ranked = rankAndSpaceSimilarBatch(
            candidates = batchCandidates.values.toList(),
            rules = rules,
            feedback = feedback,
            recentArtistKeys = session.recentArtistKeys.toList(),
            count = target,
            nowMs = nowMs,
        )
        ranked.forEach { session.rememberArtist(it.track) }

        return ExtendPullResult(
            candidates = ranked,
            stationRaw = stationRaw,
            fanRaw = fanRaw,
            filteredSameArtist = filteredSameArtist,
            filteredDup = filteredDup,
            filteredVersion = filteredVersion,
            filteredBlocked = filteredBlocked,
            recycled = recycled,
            lastError = lastError,
            hadNetworkError = hadNetworkError,
        )
    }

    private val extending = AtomicBoolean()
    fun extendNative(seed: Track, artist: Artist, byArtist: Boolean, count: Int) {
        if (count !in extensionSizes) return
        val endless = count == 0
        // Fast first-batch streaming: for ∞ or 20/30, deliver the first 10 tracks quickly,
        // then smoothly stream the rest in the background via how=10 without blocking the user.
        val initialTarget = if (endless || count > 10) 10 else count
        val alias = app.resolved[artist.id]
        val initialAid = alias ?: artist.id.takeIf(::valid).orEmpty()
        val shelf = homeSources.find(artist.name, initialAid)
        val exclude = if (byArtist) app.quick.excludeSimilarArtist else app.quick.excludeSongArtist
        val cleanVersions = app.quick.similarCleanVersions
        if (byArtist && !shelf.available && valid(initialAid) && app.amExploreStore.profileSimilarFor(initialAid).isEmpty()) return app.toast("暂无相关推荐，可先打开该歌手的 AM 艺人页")
        val cached = radioProbe.song?.takeIf { it.id == seed.id }?.station
        if (!byArtist && !songSeed(seed.id) && cached == null) return app.toast("当前歌曲没有可用的目录 ID")
        if (looping) return app.toast("请先$loopStopLabel")
        if (!extending.compareAndSet(false, true)) return app.toast("正在读取 AM 推荐")
        val gen = app.accountGeneration
        val ver = epoch
        val rules = app.buildPreferencesSnapshot(group?.id.orEmpty())
        val (blocked, names) = app.blockedSnapshot(group)
        val feedback = app.buildLocalFeedbackSnapshot()
        fun active() = !app.stopped && gen == app.accountGeneration && ver == epoch
        app.toast(if (endless) "正在读取 AM 推荐 · 无限续播" else "正在读取 AM 推荐 · 最多 $count 首")
        owner({ ctrl ->
            val context = radioContext(ctrl)
            val snap = snapshot(ctrl)
            if (context == null || snap.index < 0) {
                extending.set(false)
                app.toast(if (context == null) "未取得电台上下文" else "请先播放歌曲")
                return@owner
            }
            val excluded = snap.items.drop(snap.index).flatMap { it.altIds + it.id }.filter { it.isNotEmpty() }.toSet()
            app.similarNet.execute {
                val modeTitle = (if (byArtist) "相似歌手" else "相似歌曲") + " · " + (if (endless) "无限" else "$count 首")
                val outcome = runCatching {
                    val aid = initialAid.ifBlank { runCatching { app.catalog.lookupTrack(seed.id)?.aid }.getOrNull().orEmpty() }
                    val finalShelf = if (byArtist && aid.isNotBlank() && aid != initialAid) {
                        homeSources.find(artist.name, aid).takeIf { it.available } ?: shelf
                    } else shelf
                    val (seedIds, seedNames) = app.seedArtistExclusionAliases(artist, aid, seed)
                    val seeds = extensionSeeds(seed.id, finalShelf, byArtist, cached)
                    val seedQueue = ArrayDeque(seeds.map { DetachedCursor(stationId = it, reasonType = 1) })
                    val session = Loop.SimilarLoop(
                        seed = seed,
                        artist = artist,
                        resolvedAid = aid,
                        byArtist = byArtist,
                        exclude = exclude,
                        cleanVersions = cleanVersions,
                        seedIds = seedIds,
                        seedNames = seedNames,
                        shelf = finalShelf,
                        remainingTarget = if (endless) -1 else count,
                        seedQueue = seedQueue,
                        activeCursor = seedQueue.removeFirstOrNull(),
                    ).apply {
                        dedup.add(seed)
                        rememberArtist(seed)
                    }
                    val pulled = pullSimilarTracks(
                        session = session,
                        context = context,
                        excluded = excluded,
                        target = initialTarget,
                        rules = rules,
                        blocked = blocked,
                        names = names,
                        feedback = feedback,
                        gen = gen,
                        ver = ver,
                        isRefill = false,
                    )
                    session to pulled
                }
                main.post {
                    extending.set(false)
                    if (!active()) return@post
                    val pair = outcome.getOrNull()
                    if (pair == null) {
                        lastExtendSummary = "$modeTitle\n结果：读取失败"
                        app.toast("AM 推荐读取失败")
                        return@post
                    }
                    val (session, pulled) = pair
                    val totalRaw = pulled.stationRaw + pulled.fanRaw
                    if (pulled.tracks.isEmpty()) {
                        val reason = when {
                            totalRaw == 0 -> pulled.lastError.ifBlank { "未取得 AM 电台来源" }
                            pulled.lastError.isNotBlank() -> "已筛除 $totalRaw 首，后续请求失败"
                            exclude -> "AM 返回 $totalRaw 首，排除本人、版本、重复和屏蔽后没有可用歌曲"
                            else -> "AM 返回 $totalRaw 首，筛选后没有可用歌曲"
                        }
                        lastExtendSummary = formatExtendDiagnostic(modeTitle, pulled.copy(lastError = reason), confirmed = 0)
                        app.toast(reason)
                    } else if (looping) {
                        app.toast("请先$loopStopLabel")
                    } else {
                        if (!endless) {
                            session.remainingTarget = (count - pulled.tracks.size).coerceAtLeast(0)
                        }
                        val needContinuation = endless || session.remainingTarget > 0
                        recordSimilarProvenance(pulled.candidates, feedback)
                        lastExtendSummary = formatExtendDiagnostic(modeTitle, pulled, confirmed = -1)
                        insertBatch(
                            rows = pulled.tracks,
                            count = initialTarget,
                            insertHow = 3,
                            gen = gen,
                            expected = ver,
                            anchorId = snap.now.q,
                            immediate = false,
                            continuation = if (needContinuation) session else null,
                            silent = false,
                            strictAnchor = false,
                        ) { confirmed ->
                            if (!endless) {
                                session.remainingTarget = (count - confirmed).coerceAtLeast(0)
                            }
                            lastExtendSummary = formatExtendDiagnostic(modeTitle, pulled, confirmed)
                            app.host.log(
                                "ArtistRadio extendNative initial: mode=$modeTitle, pulled=${pulled.tracks.size}, " +
                                    "confirmed=$confirmed, remaining=${session.remainingTarget}",
                                null,
                            )
                        }
                    }
                }
            }
        }, { extending.set(false); app.toast("无法读取当前队列") })
    }

    fun probeStation(station:String, display:String) {
        val generation = app.accountGeneration
        val failed = { radioProbe.finish("读取播放器控制器失败",generation) }
        owner({ ctrl ->
            val context = radioContext(ctrl)
            if(context==null) {
                radioProbe.finish("已连接播放器，但未取得电台上下文",generation)
                return@owner
            }
            val before = runCatching { snapshot(ctrl) }.getOrNull()
            app.playlistNet.execute {
                val result = radioProbe.fetch(context,station,generation)
                if (!app.stopped && generation==app.accountGeneration) owner({ currentCtrl ->
                    val after=runCatching { snapshot(currentCtrl) }.getOrNull()
                    val state=if(before!=null && before==after && before.index>=0) "当前曲目与队列未变" else "队列有变化或无法比较"
                    radioProbe.finish("$display · $state\n$result",generation)
                },{ radioProbe.finish("$display · 无法复核队列\n$result",generation) })
            }
        },failed)
    }

    fun attach(reg: MutableList<PluginRegistration>) {
        runCatching { homeSources.attach(reg) }.onFailure { app.host.log("Home recommendations unavailable",it) }
        runCatching { radioProbe.attach(reg) }.onFailure { app.host.log("Radio observation unavailable",it) }
        val type = serviceType
        for (m in type.declaredMethods.filter { it.name == "onCreate" || it.name == "handleMessage" }) {
            reg += app.host.hooks.observe(m, object : PluginObserver {
                override fun after(c: PluginObservation) {
                    if (service.get() !== c.receiver) {
                        service = WeakReference(c.receiver)
                        probeAccountContext(c.receiver)
                    }
                    schedulePassiveSample(400L)
                }
            })
        }
        runCatching {
            val onDestroy = type.getDeclaredMethod("onDestroy")
            reg += app.host.hooks.observe(onDestroy, object : PluginObserver {
                override fun after(c: PluginObservation) {
                    if (service.get() === c.receiver) {
                        service = WeakReference(null)
                    }
                }
            })
        }
        runCatching {
            val m = localControllerType.getDeclaredMethod("setContinuousPlaybackState", java.lang.Boolean.TYPE)
            reg += app.host.hooks.observe(m, object : PluginObserver {
                override fun before(c: PluginObservation) {
                    if (!autoWrite) {
                        restoreSeq++
                        restore = false
                    }
                }
            })
        }
        // Grab already-running service (hot-enable case) and attach MediaBrowser for cold-start & global passive recording.
        findRunningService()?.let {
            probeAccountContext(it)
            schedulePassiveSample(200L)
        }
        main.post { if (!app.stopped) wakeService() }
    }

    private fun findRunningService(): Any? {
        service.get()?.let { return it }
        return runCatching {
            val thread = Class.forName("android.app.ActivityThread")
            val current = thread.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }.invoke(null) ?: return null
            val services = thread.getDeclaredField("mServices").apply { isAccessible = true }.get(current) as? Map<*, *> ?: return null
            services.values.firstOrNull { serviceType.isInstance(it) }?.also { found ->
                service = WeakReference(found)
            }
        }.getOrNull()
    }

    /**
     * Connects an Android `MediaBrowser` to Apple Music's `MediaPlaybackService` so tapping
     * a station immediately after cold-launching Apple Music boots the playback service cleanly
     * without requiring the user to manually play a song first.
     */
    private fun wakeService() {
        if (app.stopped) return
        val existing = browser
        if (existing != null && (existing.isConnected || browserConnecting)) return
        disconnectBrowser()
        browserConnecting = true
        runCatching {
            val connection = MediaBrowser(
                app.host.application,
                ComponentName(app.host.hostPackageName, serviceName),
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() {
                        browserConnecting = false
                        findRunningService()?.let(::probeAccountContext)
                        runCatching {
                            val token = browser?.takeIf { it.isConnected }?.sessionToken ?: return@runCatching
                            mediaController?.unregisterCallback(mediaCallback)
                            val mc = MediaController(app.host.application, token)
                            mc.registerCallback(mediaCallback, main)
                            mediaController = mc
                        }
                        schedulePassiveSample(150L)
                    }

                    override fun onConnectionSuspended() {
                        browserConnecting = false
                    }

                    override fun onConnectionFailed() {
                        browserConnecting = false
                        browser = null
                    }
                },
                null,
            )
            browser = connection
            connection.connect()
        }.onFailure {
            browserConnecting = false
            browser = null
        }
    }

    private fun disconnectBrowser() {
        browserConnecting = false
        lastObservedPlaying = false
        main.removeCallbacks(passiveTick)
        synchronized(trackerLock) { listeningTracker.resetSession() }
        val mc = mediaController
        mediaController = null
        if (mc != null) {
            runCatching { mc.unregisterCallback(mediaCallback) }
        }
        val active = browser
        browser = null
        if (active != null) {
            runCatching { active.disconnect() }
        }
    }

    private fun probeAccountContext(svc: Any?) {
        if (svc == null) return
        owner({ ctrl ->
            val ctx = runCatching { call(ctrl, "getMediaPlayerContext") }.getOrNull()
                ?: runCatching { fieldOrNull(ctrl, "mediaPlayerContext") }.getOrNull()
            if (ctx != null) {
                val sf = value(ctx, "getStoreFront")
                val tok = value(ctx, "getMusicUserToken")
                if (sf.isNotEmpty() || tok.isNotEmpty()) {
                    main.post { app.updateAccountContext(sf, tok) }
                }
            }
        })
    }

    private fun field(o: Any, k: String): Any = o.javaClass.getDeclaredField(k).apply { isAccessible = true }.get(o)!!
    private fun fieldOrNull(o: Any, k: String): Any? =
        runCatching { o.javaClass.getDeclaredField(k).apply { isAccessible = true }.get(o) }.getOrNull()

    private fun owner(task: (Any) -> Unit, fail: () -> Unit = {}) {
        val s = findRunningService() ?: return fail()
        val h = runCatching { field(s, "x") as Handler }.getOrNull() ?: return fail()
        if (!h.post {
                runCatching {
                    val manager = fieldOrNull(s, "M") ?: fieldOrNull(s, "Q") ?: fieldOrNull(s, "P") ?: error("No manager")
                    val ctrl = field(manager, "h")
                    require(localControllerType.isInstance(ctrl))
                    task(ctrl)
                }.onFailure { main.post { fail() } }
            }
        ) {
            fail()
        }
    }

    /**
     * Resolves `LocalMediaPlayerController` on the service's owner thread, waking
     * `MediaPlaybackService` via `MediaBrowser` and retrying briefly on cold start.
     */
    private fun ownerReadyForLaunch(ver: Int, task: (Any) -> Unit, fail: () -> Unit) {
        wakeService()
        retryAsyncUntilReady(
            maxAttempts = 24,
            delayMs = 150L,
            isActive = { !app.stopped && epoch == ver },
            attemptOnce = { onNotReady ->
                val s = findRunningService()
                val h = s?.let { runCatching { field(it, "x") as Handler }.getOrNull() }
                if (s == null || h == null) {
                    wakeService()
                    onNotReady()
                    return@retryAsyncUntilReady
                }
                val posted = h.post {
                    if (app.stopped || epoch != ver) return@post
                    val ctrl = runCatching {
                        val manager = fieldOrNull(s, "M") ?: fieldOrNull(s, "Q") ?: fieldOrNull(s, "P") ?: return@runCatching null
                        val c = fieldOrNull(manager, "h") ?: return@runCatching null
                        if (localControllerType.isInstance(c)) c else null
                    }.getOrNull()
                    if (ctrl == null) {
                        main.post { onNotReady() }
                        return@post
                    }
                    runCatching { task(ctrl) }.onFailure { main.post { fail() } }
                }
                if (!posted) {
                    onNotReady()
                }
            },
            scheduleNext = { delay, next -> main.postDelayed(next, delay) },
            onTimeout = fail,
        )
    }

    private fun ownerHandler(): Handler? {
        val s = findRunningService() ?: return null
        return runCatching { field(s, "x") as Handler }.getOrNull()
    }

    private fun item(o: Any?): Item {
        val media = call(o, "getItem")
        // AM 1635 bytecode-verified: ONLY `isFromContinuousPlayback()` marks AM AutoPlay;
        // normal playlist/album/Artist Radio items have `isInQueueSection == false` and are NOT AutoPlay.
        val continuous = call(media, "isFromContinuousPlayback") == true
        val ids = media?.let { m ->
            listOf(
                value(m, "getSubscriptionStoreId"),
                value(m, "getPlaybackStoreId"),
                value(m, "getReportingAdamId"),
            ).filter(::valid).distinct()
        }.orEmpty()
        val title = media?.let { value(it, "getTitle") }.orEmpty()
        val artist = media?.let { value(it, "getArtistName").ifBlank { value(it, "getSubTitle") } }.orEmpty()
        val key = if (title.isNotBlank() && artist.isNotBlank()) cleanTrackTitle(title) + "|" + norm(artist) else ""
        return Item(
            q = value(o, "getPlaybackQueueId").toLongOrNull() ?: -1L,
            id = ids.firstOrNull().orEmpty(),
            continuous = continuous,
            altIds = ids.toSet(),
            key = key,
        )
    }

    private fun canAddToQueueSection(ctrl: Any): Boolean =
        runCatching { api.getMethod("canAddToQueueSection").invoke(ctrl) == true }.getOrDefault(false)

    private fun snapshot(ctrl: Any): Snap {
        val now = item(api.getMethod("getCurrentItem").invoke(ctrl))
        // AM 1635 bytecode-verified: `getQueueItems()` delegates to `LocalPlaybackQueueManager.getUpcomingItems()`,
        // which starts strictly at `currentIndex + 1` (up to 100 upcoming items) and never drops `currentItem`
        // even after 100+ tracks in playback history (unlike `getAllQueueItems()` which caps at indices 0..99).
        val upcomingRaw = runCatching { api.getMethod("getQueueItems").invoke(ctrl) as? List<*> }.getOrNull()
        if (upcomingRaw != null) {
            return buildQueueSnapshot(now, upcomingRaw.map(::item))
        }
        val items = (api.getMethod("getAllQueueItems").invoke(ctrl) as? List<*>).orEmpty().map(::item)
        val index = if (now.q < 0L) -1 else items.indexOfFirst { it.q == now.q }
        return if (now.q >= 0L && index < 0) Snap(now, listOf(now), 0) else Snap(now, items, index)
    }

    private fun auto(ctrl: Any, on: Boolean) {
        autoWrite = true
        try {
            api.getMethod("setContinuousPlaybackState", java.lang.Boolean.TYPE).invoke(ctrl, on)
        } finally {
            autoWrite = false
        }
    }

    private fun write(ctrl: Any, ts: List<Track>, how: Int) {
        val b = loader.loadClass(pkg + "queue.StorePlaybackQueueItemProvider\$Builder")
        val obj = b.getConstructor(Array<String>::class.java).newInstance(ts.map { it.id }.toTypedArray() as Any)
        b.getMethod("startItemIndex", Integer.TYPE).invoke(obj, 0)
        val p = b.getMethod("build").invoke(obj)
        if (how == 5) {
            val state = runCatching { api.getMethod("getContinuousPlaybackState").invoke(ctrl) as? Int }.getOrNull()
            val on = runCatching {
                loader.loadClass(pkg + "model.ContinuousPlaybackState").getField("ON").getInt(null)
            }.getOrDefault(2)
            if (state == on) {
                auto(ctrl, false)
                restore = true
            }
            api.getMethod("prepare", provider, Integer.TYPE, java.lang.Boolean.TYPE).invoke(ctrl, p, 5, true)
        } else {
            api.getMethod("addQueueItems", provider, Integer.TYPE).invoke(ctrl, p, how)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (group == null || app.stopped) return
            main.removeCallbacks(this)
            main.postDelayed(this, 2100)
            if (preparing || refillBusy || updating.get()) return
            val ver = epoch
            owner({ ctrl ->
                val s = snapshot(ctrl)
                main.post { if (ver == epoch && !updating.get()) checkQueue(s) }
            })
        }
    }

    private fun stopStationOnly() {
        preparing = false
        refillBusy = false
        group = null
        inserted.clear()
        quickPending = emptyMap()
        current = null
        pendingCount = 0
        pendingUntilMs = 0L
        pendingExpectedSongIds = emptySet()
        pendingBeforeIds = emptySet()
        stationMissingTicks = 0
        main.removeCallbacks(tick)
        acquiring = false
        editing = false
    }

    fun stop() {
        stopLoop("stop()")
        epoch++
        stopStationOnly()
        lastQuick = emptyMap()
        updating.set(false)
        val expectedSeq = restoreSeq
        if (restore) {
            owner({ ctrl ->
                if (restore && restoreSeq == expectedSeq) {
                    restore = false
                    auto(ctrl, true)
                }
            })
        }
    }

    fun close() {
        stop()
        main.post { disconnectBrowser() }
    }

    private var preparing = false
    private var refillBusy = false
    private val retryAt = mutableMapOf<String, Long>()

    private fun selectionPool(g:Group) = if(g.albumMode==0) app.selection else app.playlistNet

    // Snapshot all mutable UI state before dispatching any album lookup.
    private fun albumLookup(g:Group):((String)->List<Track>)? {
        if(g.albumMode==0) return null
        val (banned,names)=app.blockedSnapshot(g)
        val gen=app.accountGeneration
        return { id ->
            if(gen!=app.accountGeneration || app.stopped) emptyList()
            else app.catalog.orderedAlbum(id).filter { g.accept(it,Artist(it.aid,it.name),banned,names) }
        }
    }

    fun launch(g: Group, how: Int = 5) {
        if (g.active(app.global).isEmpty()) return app.toast("请先选择未屏蔽的歌手")
        stopLoop("launchArtistRadio")
        val ver = ++epoch
        val gen = app.accountGeneration
        val start = android.os.SystemClock.elapsedRealtime()
        val engine = Scheduler()
        var sent = false
        var selecting = false
        var referenceRequested = false
        var expandedFirst = false
        preparing = true
        refillBusy = false
        updating.set(false)
        editing = false
        acquiring = false
        extendedIds.clear()
        warmedIds.clear()
        retryAt.clear()
        fun validLaunch() = ver == epoch && !app.stopped && !sent && gen == app.accountGeneration
        fun failStart(reason: String) {
            if (!validLaunch()) return
            preparing = false
            sent = true
            app.toast(reason)
        }
        fun attempt() {
            if (!validLaunch() || selecting) return
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val ref = g.freshPlaylistId.takeIf { g.fresh >= 0 && g.freshMode == FreshMode.OUTSIDE_PLAYLIST && it.isNotBlank() }
            if (ref != null && app.lists[ref].isNullOrEmpty()) {
                val pl = app.playlists.find { it.id == ref }
                if (!referenceRequested && pl != null) {
                    referenceRequested = true
                    app.loadPlaylistTracks(pl) { if (validLaunch()) attempt() }
                }
                if (elapsed >= 13000) failStart("参考歌单为空或读取失败，请更换参考歌单")
                return
            }
            if (app.loading && app.lib.isEmpty() && g.fresh >= 0 && g.freshMode == FreshMode.OUTSIDE_LIBRARY && elapsed < 13000) return
            val copy = Group(g.json())
            val task = app.poolTask(copy, startup = true)
            val ctx = app.buildFamiliarityContext(copy)
            selecting = true
            val lookup=albumLookup(copy)
            selectionPool(copy).execute {
                if (epoch != ver || app.stopped) return@execute
                val result = runCatching {
                    val pools = task()
                    val cap = if (how == 5) 21 else 20
                    val count = pools.tracks.values.sumOf { it.size }.coerceAtMost(cap)
                    engine.next(copy, pools.tracks, ctx.heardIds, emptyList(), count, familiarity = ctx, albumLookup=lookup, relevance=pools.relevance)
                }
                main.post {
                    selecting = false
                    if (!validLaunch()) return@post
                    val ts = result.getOrNull()
                    if (ts == null) {
                        failStart("选曲失败，请刷新曲库后重试")
                    } else if (ts.isNotEmpty()) {
                        sent = true
                        preparing = false
                        scheduler = engine
                        submit(g, ts, how, null)
                    } else if (elapsed >= 13000) {
                        failStart("没有符合条件的歌曲，请调整新鲜度或刷新曲库")
                    } else {
                        if (!expandedFirst) {
                            expandedFirst = true
                            g.active(app.global).shuffled().sortedByDescending { g.wt(it) }
                                .take(8).mapNotNull { app.people[it] }.forEach { a ->
                                    app.expand(a) { if (it && validLaunch()) attempt() }
                                }
                        }
                        // retryMissing polls for newly published local and remote tracks.
                    }
                }
            }
        }
        // Wait briefly for cached disk catalogs before the very first selection so 50%/100% stations
        // immediately use already-cached exploration tracks instead of launching with local-only tracks.
        var preloaded = false
        app.preloadCachedCatalogs(g) {
            preloaded = true
            if (validLaunch()) attempt()
        }
        main.postDelayed({ if (!preloaded && validLaunch()) attempt() }, 180L)
        fun retryMissing() {
            if (!validLaunch()) return
            attempt()
            val delay = if (android.os.SystemClock.elapsedRealtime() - start < 2000L) 250L else 900L
            if (validLaunch()) main.postDelayed({ retryMissing() }, delay)
        }
        main.postDelayed({ retryMissing() }, 350L)
        main.postDelayed({ if (validLaunch()) app.toast("正在准备「${g.name}」") }, 800L)
        main.postDelayed({ failStart("未找到可播曲目，请检查参考歌单、网络或新鲜度") }, if(g.albumMode==0) 14500L else 30000L)
    }

    private fun submit(g: Group, ts: List<Track>, how: Int, old: Snap?, replaceFuture: Boolean = false) {
        if (ts.isEmpty() || !updating.compareAndSet(false, true)) return
        val ver = epoch
        val oldOwned = owned.toSet()
        val fail = {
            if (epoch == ver) {
                updating.set(false)
                if (old == null) {
                    stop()
                    app.toast("播放服务启动超时或队列已变化，请重试")
                } else {
                    main.removeCallbacks(tick)
                    main.postDelayed(tick, 600L)
                }
            }
        }
        fun runOnController(ctrl: Any) {
            if (ver == epoch) {
                val before = snapshot(ctrl)
                if (old != null && replaceFuture) {
                    if (before.index < 0 || before.now != old.now) {
                        main.post {
                            if (epoch == ver) {
                                updating.set(false)
                                main.removeCallbacks(tick)
                                main.postDelayed(tick, 350L)
                            }
                        }
                        return
                    }
                }
                if (old != null && !replaceFuture) {
                    val pendingActive = pendingCount > 0 && android.os.SystemClock.elapsedRealtime() <= pendingUntilMs
                    if (!isArtistRadioSessionAlive(before, owned, inserted, hosts, pendingActive)) {
                        main.post {
                            if (epoch == ver) {
                                updating.set(false)
                                stop()
                            }
                        }
                        return
                    }
                    val liveOursAhead = before.items.drop(before.index + 1).count { it.q in owned }
                    if (liveOursAhead >= 10) {
                        main.post { if (epoch == ver) updating.set(false) }
                        return
                    }
                }
                val liveQueuedSongIds = if (old != null && !replaceFuture && before.index >= 0) {
                    before.items.drop(before.index).map { it.id }.toSet()
                } else emptySet()
                val toWrite = if (liveQueuedSongIds.isEmpty()) ts else ts.filter { it.id !in liveQueuedSongIds }
                if (toWrite.isEmpty()) {
                    main.post { if (epoch == ver) updating.set(false) }
                    return
                }
                val effectiveHow = resolveEffectiveInsertionMode(how, hasCurrentItem = before.index >= 0)
                if (ver == epoch) {
                    val beforeIds = before.items.map { it.q }.filter { it >= 0L }.toSet()
                    val targetSongIds = toWrite.map { it.id }.toSet()
                    write(ctrl, toWrite, effectiveHow)

                    val removedOldIds = mutableSetOf<Long>()
                    if (replaceFuture && ver == epoch) {
                        val remove = api.getMethod("removeQueueItemWithId", java.lang.Long.TYPE)
                        for (i in before.items.drop(before.index + 1).asReversed()) {
                            if (i.q in oldOwned && epoch == ver && item(api.getMethod("getCurrentItem").invoke(ctrl)) == before.now) {
                                remove.invoke(ctrl, i.q)
                                removedOldIds += i.q
                            }
                        }
                    }

                    val h = ownerHandler()
                    val finishCommit: (QueueIdCollection) -> Unit = { collected ->
                        main.post {
                            if (epoch != ver) return@post
                            if (old == null) {
                                inserted.clear()
                                quickPending = emptyMap()
                                lastQuick = emptyMap()
                                hosts.clear()
                                owned.clear()
                                offered.clear()
                                current = null
                                last = -1L
                                if (effectiveHow != 5) hosts += beforeIds
                                group = g
                                app.toast("已送入 AM · ${toWrite.size} 首")
                            } else {
                                owned.removeAll(removedOldIds)
                            }
                            if (replaceFuture) editing = false
                            offered.putAll(toWrite.associateBy { it.id })
                            val members = g.members()
                            val memberIds = members + members.mapNotNull { app.resolved[it] }
                            val fb = app.buildLocalFeedbackSnapshot()
                            val amMeta = app.lastAmExploreMeta
                            val nowProvMs = System.currentTimeMillis()
                            toWrite.forEachIndexed { idx, t ->
                                val isExplore = t.aid !in memberIds
                                val am = if (isExplore) amMeta[t.id] else null
                                provenance.record(
                                    TrackProvenance(
                                        trackId = t.id,
                                        canonicalKey = t.canonicalKey,
                                        sourceKind = am?.sourceKind ?: if (isExplore) "artist_radio_explore" else "artist_radio",
                                        sourceLabel = when {
                                            am != null -> "自建电台「${g.name}」AM 探索 · ${am.sourceLabel}"
                                            isExplore -> "自建电台「${g.name}」本地关联探索"
                                            else -> "自建电台「${g.name}」已选歌手"
                                        },
                                        originalSeed = am?.seedArtistName?.ifBlank { g.name } ?: g.name,
                                        generation = if (am != null) 1 else 0,
                                        originalRank = am?.originalRank ?: (idx + 1),
                                        independentSeeds = am?.independentSeeds.orEmpty(),
                                        recommendedAtMs = nowProvMs,
                                        lastPlayedDaysAgo = fb.lastPlayedDaysAgo(t, nowProvMs),
                                        outcome = "queued",
                                    ),
                                )
                            }
                            owned += collected.confirmedIds
                            stationMissingTicks = 0
                            pendingBeforeIds = beforeIds + hosts
                            pendingExpectedSongIds = if (collected.idsPending) targetSongIds else emptySet()
                            pendingCount = if (collected.idsPending) (toWrite.size - collected.confirmedIds.size).coerceAtLeast(0) else 0
                            pendingUntilMs = if (pendingCount > 0) android.os.SystemClock.elapsedRealtime() + 12_000L else 0L
                            app.host.log(
                                "ArtistRadio submit: initial=${old == null}, how=$effectiveHow, confirmed=${collected.confirmedIds.size}/${toWrite.size}, pending=$pendingCount",
                                null,
                            )
                            main.removeCallbacks(tick)
                            main.postDelayed(tick, 950)
                            updating.set(false)
                            if (old == null) warm(g)
                            warmRelated(g, toWrite)
                            if (g.amExplore && g.explorePct > 0) {
                                val fullQueuedIds = buildSet {
                                    if (before.index >= 0) {
                                        for (it in before.items.drop(before.index)) {
                                            if (it.id.isNotEmpty()) add(it.id)
                                        }
                                    }
                                    for (t in toWrite) add(t.id)
                                }
                                warmAmExplore(g, fullQueuedIds)
                            }
                        }
                    }
                    if (h != null) {
                        var matched = emptyMap<Long, Track>()
                        collectNewQueueIds(
                            expectedCount = toWrite.size,
                            maxAttempts = 16,
                            pollDelayMs = 60L,
                            readNow = {
                                if (ver != epoch) emptyList()
                                else {
                                    matched = runCatching {
                                        matchInsertedQueueItems(snapshot(ctrl).items, beforeIds, toWrite, fallbackUnmatched = false)
                                    }.getOrDefault(matched)
                                    matched.keys.toList()
                                }
                            },
                            scheduleNext = { delayMs, block -> h.postDelayed(block, delayMs) },
                            done = { col ->
                                val finalIds = if (ver == epoch && col.confirmedIds.size < toWrite.size) {
                                    runCatching {
                                        matchInsertedQueueItems(snapshot(ctrl).items, beforeIds, toWrite, fallbackUnmatched = true).keys.toList()
                                    }.getOrDefault(col.confirmedIds)
                                } else col.confirmedIds
                                finishCommit(QueueIdCollection(finalIds, idsPending = finalIds.size < toWrite.size))
                            },
                        )
                    } else {
                        val nowFound = matchInsertedQueueItems(snapshot(ctrl).items, beforeIds, toWrite, fallbackUnmatched = true).keys.toList()
                        finishCommit(QueueIdCollection(nowFound, nowFound.size < toWrite.size))
                    }
                }
            }
        }
        if (old == null) {
            ownerReadyForLaunch(ver, ::runOnController, fail)
        } else {
            owner(::runOnController, fail)
        }
    }

    private val amExploreBusy = AtomicBoolean(false)
    @Volatile private var amExploreBackoffUntilMs = 0L
    @Volatile private var amExploreFailures = 0

    /**
     * Low-priority, strictly opt-in background AM exploration warmer for Artist Radio:
     * - Runs ONLY after initial tracks are confirmed in AM (`!amExplore` or `explorePct == 0` -> zero calls).
     * - Executes on dedicated `MIN_PRIORITY` `exploreNet`, never contending with active `similarNet` clicks.
     * - Uses 4-bucket rotated seeds & 5-tier representative tracks; Gen-1 direct recommendations ONLY (no multi-hop).
     * - Immediately cancels on station switch, stop, or account switch; stops when usable candidates reach the station target.
     */
    private var lastWarmStation=""
    private var nextWarmCheck=0L
    private fun warmAmExplore(g: Group,queueIds:Set<String>) {
        if (app.stopped || !g.amExplore || g.explorePct <= 0 || group !== g) return
        val goal=exploreTarget(g.explorePct)
        if(lastWarmStation!=g.id) {
            lastWarmStation=g.id
            nextWarmCheck=0L
            amExploreBackoffUntilMs=0L
            amExploreFailures=0
        }
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (nowElapsed < amExploreBackoffUntilMs || nowElapsed<nextWarmCheck) return
        if (!amExploreBusy.compareAndSet(false, true)) return
        nextWarmCheck=nowElapsed+30000L
        val (banned,bannedNames)=app.blockedSnapshot(g)
        val preferences=app.buildPreferencesSnapshot(g.id)
        val familiarity=app.buildFamiliarityContext(g)

        val ver = epoch
        val gen = app.accountGeneration
        val stationId = g.id
        val copy = Group(g.json())
        val activeIds = copy.active(app.global).toList()
        if (activeIds.isEmpty()) {
            amExploreBusy.set(false)
            return
        }
        val feedback = app.buildLocalFeedbackSnapshot()
        val peopleSnap = activeIds.mapNotNull { id -> app.people[id]?.let { id to it } }.toMap()
        val resolvedSnap = app.resolved.toMap()
        val rawPools=activeIds.associateWith { app.songs[it].orEmpty() to app.remote[it].orEmpty() }
        val memberIds=copy.members()+copy.members().mapNotNull { resolvedSnap[it] }
        val memberNames=peopleSnap.values.flatMap { listOf(norm(it.name))+mainNames(it.name) }.toSet()
        fun available():Int {
            val overlay=buildAmExploreOverlay(copy,app.amExploreStore.entriesFor(stationId),memberIds,
                memberNames,banned,bannedNames,preferences,feedback)
            return availableCount(overlay.pool,copy,familiarity,queueIds)
        }
        val lastSeeded = app.amExploreStore.lastSeededSnapshot()

        owner({ ctrl ->
            val ctx = radioContext(ctrl)
            if (ctx == null || app.stopped || epoch != ver || gen != app.accountGeneration || group?.id != stationId) {
                amExploreBusy.set(false)
                return@owner
            }
            app.exploreNet.execute {
                var addedTotal = 0
                try {
                    fun stillActive(): Boolean =
                        !app.stopped &&
                            epoch == ver &&
                            gen == app.accountGeneration &&
                            group?.id == stationId &&
                            copy.amExplore &&
                            copy.explorePct > 0

                    val startCount=available()
                    if(startCount>=goal || !stillActive()) return@execute
                    val artistTracks=rawPools.mapValues { (_,pair) -> mergeTrackPools(pair.first,pair.second) }
                    val seeds = selectExploreSeedArtists(
                        g = copy,
                        activeIds = activeIds,
                        feedback = feedback,
                        artistTracks = artistTracks,
                        lastSeededAt = lastSeeded,
                        maxSeeds = 2,
                    )
                    for (seedId in seeds) {
                        if (!stillActive() || available() >= goal) break
                        val artist = peopleSnap[seedId] ?: continue
                        val resolvedAid = resolvedSnap[seedId] ?: artist.id.takeIf(::valid).orEmpty()
                        val shelf = homeSources.find(artist.name, resolvedAid)
                        val seedEntries = mutableListOf<AmExploreEntry>()
                        val nowMs = System.currentTimeMillis()

                        fun enrich(raw: List<Track>): List<Track> {
                            val missing = raw.filter { !valid(it.aid) }
                            val full = if (missing.isEmpty()) emptyMap() else runCatching {
                                app.catalog.lookupTracks(missing.map { it.id }).associateBy { it.id }
                            }.getOrDefault(emptyMap())
                            return raw.map { full[it.id] ?: it }
                        }

                        // Source 1: Verified AM Home `<Artist> & Similar Artists` station (Gen 1, 1 call max)
                        if (shelf.station.startsWith("ra.") && stillActive()) {
                            val res = runCatching {
                                radioProbe.candidates(ctx, DetachedCursor(stationId = shelf.station, reasonType = 1), gen, 8)
                            }
                            val tracks = res.getOrNull()?.tracks.orEmpty()
                            if (tracks.isNotEmpty() && stillActive()) {
                                val enriched = enrich(tracks)
                                enriched.forEachIndexed { idx, t ->
                                    seedEntries += AmExploreEntry(
                                        track = t,
                                        sourceKind = "am_explore_station",
                                        sourceLabel = "${artist.name} 与类似艺人电台",
                                        seedArtistId = resolvedAid.ifBlank { seedId },
                                        seedArtistName = artist.name,
                                        originalRank = idx + 1,
                                        fetchedAtMs = nowMs,
                                        expiresAtMs = nowMs + AmExploreTtl.STATION_MS,
                                    )
                                }
                            }
                        } else if (shelf.fans.isNotEmpty() && stillActive()) {
                            // Source 2: Verified AM Home `<Artist> 的粉丝喜爱的内容` (capped to 6 shelf items)
                            val fanTracks = runCatching {
                                app.catalog.fanTracks(shelf.fans.take(6))
                            }.getOrDefault(emptyList())
                            fanTracks.take(18).forEachIndexed { idx, t ->
                                seedEntries += AmExploreEntry(
                                    track = t,
                                    sourceKind = "am_explore_fans",
                                    sourceLabel = "${artist.name} 的粉丝喜爱的内容",
                                    seedArtistId = resolvedAid.ifBlank { seedId },
                                    seedArtistName = artist.name,
                                    originalRank = idx + 1,
                                    fetchedAtMs = nowMs,
                                    expiresAtMs = nowMs + AmExploreTtl.FANS_MS,
                                )
                            }
                        }

                        // Source 3: 5-tier representative song native radio (Gen 1, 1 call max)
                        val rep = selectRepresentativeTrack(
                            candidates = artistTracks[seedId].orEmpty(),
                            g = copy,
                            feedback = feedback,
                            usedSeedTrackIds = app.amExploreStore.usedTrackSeedsFor(seedId),
                        )
                        if (rep != null && stillActive() && available() < goal) {
                            val res = runCatching {
                                radioProbe.candidates(ctx, DetachedCursor(stationId = rep.id, reasonType = 1), gen, 8)
                            }
                            val tracks = res.getOrNull()?.tracks.orEmpty()
                            if (tracks.isNotEmpty() && stillActive()) {
                                val enriched = enrich(tracks)
                                enriched.forEachIndexed { idx, t ->
                                    seedEntries += AmExploreEntry(
                                        track = t,
                                        sourceKind = "am_explore_song_radio",
                                        sourceLabel = "「${rep.title}」单曲电台",
                                        seedArtistId = resolvedAid.ifBlank { seedId },
                                        seedArtistName = artist.name,
                                        originalRank = idx + 1,
                                        fetchedAtMs = nowMs,
                                        expiresAtMs = nowMs + AmExploreTtl.SONG_RADIO_MS,
                                    )
                                }
                            }
                        }

                        if (!stillActive()) break
                        val related=app.amExploreStore.profileSimilarFor(resolvedAid)
                            .filterNot { it.id in memberIds || it.id in banned || preferences["a:"+it.id]==0 }
                        if(related.isNotEmpty() && available()<goal && stillActive()) {
                            val peer=related.random()
                            val tracks=runCatching { app.catalog.popular(peer) }.getOrDefault(emptyList())
                            tracks.filter { it.aid==peer.id }.take(4).forEachIndexed { rank,t ->
                                seedEntries+=AmExploreEntry(t,"am_explore_profile",artist.name+" · AM 相似艺人",
                                    resolvedAid,artist.name,rank+1,nowMs,nowMs+AmExploreTtl.FANS_MS)
                            }
                        }
                        if(!stillActive()) break
                        app.amExploreStore.markArtistSeeded(seedId, rep?.id.orEmpty(), nowMs)
                        if (seedEntries.isNotEmpty()) {
                            app.amExploreStore.addEntries(stationId, seedEntries, nowMs)
                            addedTotal += seedEntries.size
                        }
                    }

                    if (stillActive()) {
                        if(addedTotal>0) app.saveAmExploreCache()
                        if (available() > startCount) {
                            amExploreFailures = 0
                            amExploreBackoffUntilMs = 0L
                            app.host.log(
                                "ArtistRadio amExplore warm: seeds=${seeds.size}, +$addedTotal, fresh=${app.amExploreStore.freshCountFor(stationId)}",
                                null,
                            )
                        } else {
                            amExploreFailures = (amExploreFailures + 1).coerceAtMost(5)
                            val delayMs = (30_000L shl (amExploreFailures - 1)).coerceAtMost(600_000L)
                            amExploreBackoffUntilMs = android.os.SystemClock.elapsedRealtime() + delayMs
                        }
                    }
                } finally {
                    amExploreBusy.set(false)
                }
            }
        }, { amExploreBusy.set(false) })
    }

    private fun warm(g: Group) {
        if (acquiring || group !== g) return
        val at = android.os.SystemClock.elapsedRealtime()
        val nextId = g.active(app.global).firstOrNull { it !in warmedIds && (retryAt[it] ?: 0L) <= at } ?: return
        val a = app.people[nextId] ?: run { warmedIds += nextId; return }
        acquiring = true
        val ver = epoch
        app.expand(a, deep = true) { ok ->
            if (ver == epoch) {
                acquiring = false
                if (ok) warmedIds += nextId
                else retryAt[nextId] = android.os.SystemClock.elapsedRealtime() + 60000L
            }
        }
    }

    fun update(g: Group) {
        if (group?.id == g.id) {
            group = g
            changed(g)
        }
    }

    fun changed(g: Group) {
        if (group !== g) return
        epoch++
        preparing = false
        refillBusy = false
        acquiring = false
        updating.set(false)
        editing = true
        scheduler = Scheduler()
        main.removeCallbacks(tick)
        main.post(tick)
    }

    private fun checkQueue(s: Snap) {
        val g = group ?: return
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (pendingCount > 0 && pendingUntilMs > 0L && nowElapsed > pendingUntilMs) {
            pendingCount = 0
            pendingUntilMs = 0L
            pendingExpectedSongIds = emptySet()
        }
        if (s.index < 0) {
            if (pendingCount <= 0) {
                stationMissingTicks++
                if (stationMissingTicks >= 2) {
                    app.host.log("ArtistRadio checkQueue: current item absent x$stationMissingTicks, stopping station (looping=$looping)", null)
                    if (looping) stopStationOnly() else stop()
                }
            }
            return
        }
        stationMissingTicks = 0
        // Bounded late materialization: ONLY collect remaining expected count from items absent before submit.
        if (pendingCount > 0 && pendingExpectedSongIds.isNotEmpty()) {
            val late = s.items.filter {
                it.q >= 0L &&
                    it.q !in owned &&
                    it.q !in pendingBeforeIds &&
                    it.q !in hosts &&
                    (it.id in pendingExpectedSongIds || it.altIds.any { aid -> aid in pendingExpectedSongIds })
            }
            for (item in late.take(pendingCount)) {
                owned += item.q
                pendingCount = (pendingCount - 1).coerceAtLeast(0)
            }
            if (pendingCount == 0) {
                pendingUntilMs = 0L
                pendingExpectedSongIds = emptySet()
            }
        }
        if (quickPending.isNotEmpty()) {
            for (i in s.items) if (i.q >= 0 && i.q !in quickBefore && i.q !in owned) {
                val t = quickPending[i.id] ?: i.altIds.firstNotNullOfOrNull { quickPending[it] } ?: continue
                inserted[i.q] = t
                quickPending = quickPending - t.id
            }
        }
        inserted.keys.retainAll(s.items.map { it.q }.toSet())
        val inActiveLoop = loop?.batch?.containsKey(s.now.q) == true
        if (s.now.q !in owned && s.now.q !in inserted && !inActiveLoop) {
            if (s.now.q in hosts) {
                current = null
                return
            }
            // Never kill an active quick infinite loop if Artist Radio itself ended.
            if (pendingCount <= 0) {
                app.host.log("ArtistRadio checkQueue: user left station (now=${s.now.q}, owned=${owned.size}, looping=$looping)", null)
                if (looping) stopStationOnly() else stop()
            }
            return
        }
        // Never abort tail refill if AM remapped an owned track's store ID; only gate history tracking.
        val track = inserted[s.now.q] ?: loop?.batch?.get(s.now.q) ?: offered[s.now.id]
        if (!acquiring && g.active(app.global).any { it !in warmedIds }) warm(g)
        if (g.amExplore && g.explorePct > 0 && android.os.SystemClock.elapsedRealtime()>=nextWarmCheck)
            warmAmExplore(g,s.items.drop(s.index).flatMap { it.altIds+it.id }.toSet())
        if (last != s.now.q) {
            last = s.now.q
            if (track != null) {
                current = track
                // Record anti-repeat spacing for this station only; true "heard" recording is
                // handled strictly by ListeningTracker after >=30s / >=40% genuine listening.
                g.remember(track)
                app.save()
            }
        }
        // Pause Artist Radio's background tail refill while an infinite quick loop is actively playing in front
        // so both refills never contend for `updating`; Artist Radio immediately resumes once the loop ends.
        if (!editing && looping && (s.now.q in inserted || inActiveLoop)) return
        val tail = s.items.drop(s.index + 1)
        val ours = tail.filter { it.q in owned }
        if (!editing && ours.size >= 10) return
        val ver = epoch
        val edit = editing
        if (edit && tail.any { it.q in inserted }) {
            // Preserve the user's quick-inserted batch in front; remove newly forbidden radio items
            // (covering both quick rules AND classic station/global blacklists), then clear `editing`
            // so normal tail refill never freezes while inserted tracks remain in the queue.
            val rules = app.buildPreferencesSnapshot(g.id)
            val (bannedIds, bannedNames) = app.blockedSnapshot(g)
            val blocked = ours.filter { i ->
                val t = offered[i.id] ?: return@filter false
                !rules.permits(t) ||
                    t.aid in bannedIds ||
                    norm(t.name) in bannedNames ||
                    mainNames(t.name).any { it in bannedNames }
            }
            editing = false
            if (blocked.isNotEmpty() && updating.compareAndSet(false, true)) {
                owner({ ctrl ->
                    val remove = api.getMethod("removeQueueItemWithId", java.lang.Long.TYPE)
                    val removed = mutableSetOf<Long>()
                    for (i in blocked.asReversed()) {
                        if (ver != epoch || item(api.getMethod("getCurrentItem").invoke(ctrl)) != s.now) break
                        remove.invoke(ctrl, i.q)
                        removed += i.q
                    }
                    main.post {
                        if (ver == epoch) {
                            owned.removeAll(removed)
                            updating.set(false)
                            main.removeCallbacks(tick)
                            main.postDelayed(tick, 350L)
                        }
                    }
                }, { if (ver == epoch) updating.set(false) })
                return
            }
            if (ours.size >= 10) return
        }
        val replaceMode = editing
        val queued = if (replaceMode) emptyList() else tail.mapNotNull { inserted[it.q] ?: if (it.q in owned) offered[it.id] else null }
        val copy = Group(g.json())
        val task = app.poolTask(copy)
        val ctx = app.buildFamiliarityContext(copy)
        val engine = scheduler
        val playing = current
        refillBusy = true
        val lookup=albumLookup(copy)
        selectionPool(copy).execute {
            val ts = runCatching {
                val pool = task()
                engine.next(
                    copy,
                    pool.tracks,
                    ctx.heardIds,
                    queued,
                    (20 - queued.size).coerceAtLeast(1),
                    currentTrack = playing,
                    familiarity = ctx, albumLookup=lookup, relevance=pool.relevance,
                )
            }.getOrDefault(emptyList())
            main.post {
                if (epoch != ver || group !== g || app.stopped) return@post
                refillBusy = false
                if (ts.isEmpty()) {
                    if (replaceMode) {
                        val (bannedIds, bannedNames) = app.blockedSnapshot(g)
                        val muted = ours.filter { i ->
                            val t = offered[i.id] ?: return@filter false
                            !ctx.preferences.permits(t) ||
                                t.aid in bannedIds ||
                                norm(t.name) in bannedNames ||
                                mainNames(t.name).any { it in bannedNames }
                        }
                        if (muted.isEmpty()) app.toast("没有符合新条件的歌曲，已保留原队列")
                        else if (updating.compareAndSet(false, true)) owner({ ctrl ->
                            val remove = api.getMethod("removeQueueItemWithId", java.lang.Long.TYPE)
                            val removed = mutableSetOf<Long>()
                            for (i in muted.asReversed()) {
                                if (ver != epoch || item(api.getMethod("getCurrentItem").invoke(ctrl)) != s.now) break
                                remove.invoke(ctrl, i.q)
                                removed += i.q
                            }
                            main.post {
                                if (ver == epoch) {
                                    owned.removeAll(removed)
                                    updating.set(false)
                                }
                            }
                        }, { if (ver == epoch) updating.set(false) })
                    }
                    editing = false
                } else submit(g, ts, if (replaceMode) 3 else 2, s, replaceMode)
            }
        }
    }

    fun skip() {
        val qid = last
        owner({ ctrl ->
            if (item(api.getMethod("getCurrentItem").invoke(ctrl)).q == qid) {
                api.getMethod("skipToNextItem").invoke(ctrl)
            }
        })
    }
}
