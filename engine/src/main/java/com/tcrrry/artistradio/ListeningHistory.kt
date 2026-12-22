package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class HeardEntry(
    val id: String,
    val key: String,
    val count: Int = 1,
    val lastMs: Long = 0L,
) {
    fun json(): JSONArray = JSONArray()
        .put(id)
        .put(key)
        .put(count)
        .put(lastMs)

    companion object {
        fun read(a: JSONArray): HeardEntry? {
            val id = a.optString(0).trim()
            val key = a.optString(1).trim()
            if (id.isEmpty() && key.isEmpty()) return null
            return HeardEntry(
                id = id,
                key = key,
                count = a.optInt(2, 1).coerceAtLeast(1),
                lastMs = a.optLong(3, 0L),
            )
        }
    }
}

/**
 * Computes canonical artist+title key for cross-edition track recognition
 * (e.g., Single vs Album vs Deluxe release of the same song).
 */
internal fun heardTrackKey(artist: String, title: String): String {
    val cleanTitle = cleanTrackTitle(title)
    val mainArtist = mainNames(artist).firstOrNull() ?: norm(artist)
    if (cleanTitle.isEmpty()) return ""
    return if (mainArtist.isEmpty()) cleanTitle else "$mainArtist|$cleanTitle"
}

/**
 * Effective listening threshold in milliseconds:
 * - Standard tracks (>= 75s): 30,000 ms of real playback
 * - Short tracks (< 75s): 40% of track duration, minimum 8,000 ms
 * - Unknown duration: 30,000 ms
 */
internal fun effectiveListenThresholdMs(durationMs: Long): Long =
    if (durationMs > 0L) minOf(30_000L, (durationMs * 0.40).toLong()).coerceAtLeast(8_000L)
    else 30_000L

internal data class PlaybackSample(
    val queueId: Long,
    val trackId: String,
    val title: String,
    val artist: String,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val buffering: Boolean = false,
    val isLive: Boolean = false,
    val nowMs: Long,
)

/**
 * Pure, deterministic effective-listening accumulator.
 * Observes ANY playback in Apple Music (albums, playlists, search, native radio, or Artist Radio)
 * and commits a play ONLY after genuine continuous listening time meets the threshold.
 * Immune to fast skips (<30s), long pauses, buffering stalls, and progress-bar scrubbing.
 */
internal class ListeningTracker(
    private val onEffectiveListen: (trackId: String, key: String, listenedMs: Long, nowMs: Long) -> Unit,
) {
    private var sessionQueueId: Long = Long.MIN_VALUE
    private var sessionTrackId: String = ""
    private var sessionKey: String = ""
    private var sessionDurationMs: Long = 0L
    private var accumulatedMs: Long = 0L
    private var committed: Boolean = false

    private var lastSampleNowMs: Long = 0L
    private var lastSamplePosMs: Long = 0L
    private var lastSampleActive: Boolean = false

    fun currentAccumulatedMs(): Long = accumulatedMs
    fun isCurrentCommitted(): Boolean = committed

    fun onSample(sample: PlaybackSample) {
        if (sample.isLive) {
            resetSession()
            return
        }
        val key = heardTrackKey(sample.artist, sample.title)
        val tid = sample.trackId.trim()
        if (tid.isEmpty() && key.isEmpty()) {
            resetSession()
            return
        }

        val sameTrack = isSameTrack(sample.queueId, tid, key)
        val isActive = sample.playing && !sample.buffering
        val threshold = effectiveListenThresholdMs(
            if (sample.durationMs > 0L) sample.durationMs else sessionDurationMs,
        )

        if (!sameTrack) {
            startNewSession(sample, tid, key, isActive)
            return
        }

        // Repeat-one / manual restart detection: after committing, jumping back near 0:00 starts a new play.
        if (committed && lastSamplePosMs >= threshold && sample.positionMs in 0L..7_999L && sample.positionMs + 10_000L < lastSamplePosMs) {
            startNewSession(sample, tid, key, isActive)
            return
        }

        if (sample.durationMs > 0L) sessionDurationMs = sample.durationMs
        if (sessionTrackId.isEmpty() && tid.isNotEmpty()) sessionTrackId = tid
        if (sessionKey.isEmpty() && key.isNotEmpty()) sessionKey = key

        if (isActive && lastSampleActive && lastSampleNowMs > 0L && sample.nowMs > lastSampleNowMs) {
            val wallDelta = (sample.nowMs - lastSampleNowMs).coerceAtMost(300_000L)
            val posDelta = sample.positionMs - lastSamplePosMs
            // Count real playback time only; ignore forward scrubs (huge jump in position vs wall clock)
            // and ignore backward seeks or frozen audio positions.
            val effectiveDelta = when {
                posDelta < 0L -> 0L
                posDelta == 0L && sample.positionMs > 0L -> 0L
                posDelta > (wallDelta * 2.2).toLong() + 3_000L -> 0L // scrubbed forward
                posDelta > 0L -> minOf(wallDelta, posDelta)
                else -> wallDelta.coerceAtMost(8_000L) // position stuck at 0 on stream without position reporting
            }
            if (effectiveDelta > 0L) {
                accumulatedMs += effectiveDelta
            }
        }

        lastSampleNowMs = sample.nowMs
        lastSamplePosMs = sample.positionMs.coerceAtLeast(0L)
        lastSampleActive = isActive

        val activeThreshold = effectiveListenThresholdMs(sessionDurationMs)
        if (!committed && accumulatedMs >= activeThreshold) {
            committed = true
            onEffectiveListen(sessionTrackId, sessionKey, accumulatedMs, sample.nowMs)
        }
    }

    fun resetSession() {
        sessionQueueId = Long.MIN_VALUE
        sessionTrackId = ""
        sessionKey = ""
        sessionDurationMs = 0L
        accumulatedMs = 0L
        committed = false
        lastSampleNowMs = 0L
        lastSamplePosMs = 0L
        lastSampleActive = false
    }

    private fun isSameTrack(queueId: Long, tid: String, key: String): Boolean {
        if (sessionTrackId.isEmpty() && sessionKey.isEmpty()) return false
        if (queueId >= 0L && sessionQueueId >= 0L && queueId != sessionQueueId) return false
        if (tid.isNotEmpty() && sessionTrackId.isNotEmpty()) return tid == sessionTrackId
        if (key.isNotEmpty() && sessionKey.isNotEmpty()) return key == sessionKey
        return false
    }

    private fun startNewSession(sample: PlaybackSample, tid: String, key: String, isActive: Boolean) {
        sessionQueueId = sample.queueId
        sessionTrackId = tid
        sessionKey = key
        sessionDurationMs = sample.durationMs.coerceAtLeast(0L)
        accumulatedMs = 0L
        committed = false
        lastSampleNowMs = sample.nowMs
        lastSamplePosMs = sample.positionMs.coerceAtLeast(0L)
        lastSampleActive = isActive
    }
}

/**
 * Local persistent effective-listening store (up to 15,000 tracks, atomic JSON save).
 * Indexes both `trackId` and normalized `artist|title` keys for cross-edition lookup.
 */
internal class HeardStore(private val maxEntries: Int = 15_000) {
    private val byId = linkedMapOf<String, HeardEntry>()
    private val byKey = linkedMapOf<String, HeardEntry>()

    @Synchronized
    fun clear() {
        byId.clear()
        byKey.clear()
    }

    @Synchronized
    fun size(): Int = maxOf(byId.size, byKey.size)

    @Synchronized
    fun lastTimes():Map<String,Long> = byId.mapValues { it.value.lastMs } + byKey.mapValues { it.value.lastMs }

    @Synchronized
    fun allIds(): Set<String> = byId.keys.toSet()

    @Synchronized
    fun allKeys(): Set<String> = byKey.keys.toSet()

    @Synchronized
    fun countsById(): Map<String, Long> = byId.mapValues { it.value.count.toLong() }

    @Synchronized
    fun countsByKey(): Map<String, Long> = byKey.mapValues { it.value.count.toLong() }

    @Synchronized
    fun record(trackId: String, key: String, nowMs: Long): HeardEntry? {
        val tid = trackId.trim()
        val k = key.trim()
        if (tid.isEmpty() && k.isEmpty()) return null
        val prev = (if (tid.isNotEmpty()) byId[tid] else null) ?: (if (k.isNotEmpty()) byKey[k] else null)
        val mergedId = tid.ifEmpty { prev?.id.orEmpty() }
        val mergedKey = k.ifEmpty { prev?.key.orEmpty() }
        val next = HeardEntry(
            id = mergedId,
            key = mergedKey,
            count = (prev?.count ?: 0) + 1,
            lastMs = maxOf(prev?.lastMs ?: 0L, nowMs),
        )
        putInternal(next)
        trimIfNeeded()
        return next
    }

    @Synchronized
    fun importLegacyMap(legacy: Map<String, Long>) {
        for ((id, ts) in legacy) {
            val tid = id.trim()
            if (tid.isEmpty() || tid in byId) continue
            putInternal(HeardEntry(id = tid, key = "", count = 1, lastMs = ts))
        }
        trimIfNeeded()
    }

    @Synchronized
    fun isHeard(trackId: String, key: String): Boolean =
        (trackId.isNotEmpty() && trackId in byId) || (key.isNotEmpty() && key in byKey)

    @Synchronized
    fun playCount(trackId: String, key: String): Long {
        val c1 = if (trackId.isNotEmpty()) byId[trackId]?.count ?: 0 else 0
        val c2 = if (key.isNotEmpty()) byKey[key]?.count ?: 0 else 0
        return maxOf(c1, c2).toLong()
    }

    @Synchronized
    fun toJsonString(): String {
        val entries = LinkedHashSet<HeardEntry>(byId.size + byKey.size)
        entries.addAll(byId.values)
        entries.addAll(byKey.values)
        val arr = JSONArray()
        entries.forEach { arr.put(it.json()) }
        return JSONObject()
            .put("version", 1)
            .put("entries", arr)
            .toString()
    }

    @Synchronized
    fun loadFromJsonString(raw: String) {
        clear()
        val root = JSONObject(raw)
        val arr = root.optJSONArray("entries") ?: return
        repeat(arr.length()) { i ->
            val item = arr.optJSONArray(i)?.let(HeardEntry::read) ?: return@repeat
            putInternal(item)
        }
        trimIfNeeded()
    }

    fun loadFromFile(file: File) {
        if (!file.isFile) return
        runCatching { loadFromJsonString(file.readText()) }
    }

    fun saveToFile(file: File) {
        val payload = toJsonString()
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }

    private fun putInternal(entry: HeardEntry) {
        if (entry.id.isNotEmpty()) {
            byId.remove(entry.id)
            byId[entry.id] = entry
        }
        if (entry.key.isNotEmpty()) {
            byKey.remove(entry.key)
            byKey[entry.key] = entry
        }
    }

    private fun trimIfNeeded() {
        while (byId.size > maxEntries) {
            val oldest = byId.entries.firstOrNull()?.value ?: break
            byId.remove(oldest.id)
            if (oldest.key.isNotEmpty() && byKey[oldest.key]?.id == oldest.id) {
                byKey.remove(oldest.key)
            }
        }
        while (byKey.size > maxEntries) {
            val oldestKey = byKey.keys.firstOrNull() ?: break
            byKey.remove(oldestKey)
        }
    }
}
