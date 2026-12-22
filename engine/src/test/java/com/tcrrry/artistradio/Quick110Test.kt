package com.tcrrry.artistradio

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class Quick110Test {
    private val a=Track("11111","A","90000","artist")
    private val b=a.copy(id="11112",title="B")
    @Test fun finiteNativeExtension() {
        assertEquals(listOf("ra.test"),extensionSeeds(a.id,ArtistShelf(station="ra.test"),true,null))
        assertEquals(listOf("11111"),extensionSeeds(a.id,ArtistShelf(),false,null))
        for(n in extensionSizes) {
            val prefs=QuickSettings().apply { similarCount=n; similarArtist=true }
            val copy=QuickSettings(prefs.json())
            assertEquals(n,copy.similarCount)
            assertTrue(copy.similarArtist)
            val rows=(1..40).map { a.copy(id=(30000+it).toString(),title="track $it") }
            assertEquals(rows.take(n),quickBatch(rows,emptySet(),n,emptyMap()))
        }
        assertEquals(5,QuickSettings(JSONObject().put("similarCount",999)).similarCount)
        assertTrue(relatedCandidate(b,a,a.aid,false))
        assertFalse(relatedCandidate(b,a,a.aid,true))
    }
    @Test fun stationSwapAndSeeds() {
        assertEquals(4,ActionSheetSlotPolicy.createIndex(4,55))
        assertEquals(5,ActionSheetSlotPolicy.createIndex(4,4))
        assertEquals(-1,ActionSheetSlotPolicy.createIndex(-1,4))
        assertTrue(songSeed("1742057775"))
        assertFalse(songSeed("ra.a-12345"))
        assertFalse(songSeed("3000000000"))
        assertFalse(relatedCandidate(a,a,a.aid,false))
        assertFalse(relatedCandidate(b,a,a.aid,true))
        assertTrue(relatedCandidate(b.copy(aid="77777",name="Other"),a,a.aid,true))
    }
    @Test fun nativePlaybackMigration() {
        val fixture=object { @JvmField val playerContext=Any() }
        assertSame(fixture.playerContext,radioContext(fixture))
        assertNull(radioContext(Any()))
        assertEquals(1,QuickSettings(JSONObject().put("source",0)).source)
        assertEquals(3,QuickSettings(QuickSettings().apply { source=3 }.json()).source)
    }
    @Test fun legacyPrefsAndPosition() {
        assertEquals(0,QuickSettings().position)
        assertEquals(1,QuickSettings(JSONObject().put("tail",true)).position)
        val q=QuickSettings().apply {
            position=2; stationOnly=true; preferArtist=false; frequency=500
            source=1; endless=true; count=30; days=90; permanent=true
            set(Preference("s:11111","A",500,0L,""))
        }
        val saved=QuickSettings(JSONObject(q.json().toString()))
        assertTrue(saved.stationOnly && saved.permanent && saved.endless && !saved.preferArtist)
        assertEquals(listOf(2,500,1,30,90),listOf(saved.position,saved.frequency,saved.source,saved.count,saved.days))
        assertEquals(500,saved.snapshot("")["s:11111"])
    }
    @Test fun highRatiosPersistAndDoNotForceRepeats() {
        for (pct in listOf(40,50,60,70,80)) {
            val group=Group(Group().apply { explorePct=pct }.json())
            assertEquals(pct,group.explorePct)
            val extra=(1..100).map { a.copy(id="11200"+it,aid="90001",name="peer",title="track "+it) }
            val map=mapOf(a.aid to listOf(a,b),EXTRA+"90001" to extra)
            val out=Scheduler(Random(7)).next(group,map,emptySet(),emptyList(),100)
            assertEquals(pct,out.count{it.aid!=a.aid})
            assertEquals(pct,out.filter{it.aid!=a.aid}.distinctBy{it.id}.size)
        }
    }
    @Test fun loopPreservesExternalQueueIdentity() {
        val owned=mapOf(2L to a,3L to b)
        val items=listOf(Player.Item(1L,"22222"),Player.Item(2L,a.id),Player.Item(3L,b.id),Player.Item(4L,b.id))
        fun at(i:Int)=chainAction(Player.Snap(items[i],items,i),owned)
        assertEquals(ChainAction.WAIT,at(0))
        assertEquals(ChainAction.WAIT,at(1))
        assertEquals(ChainAction.REFILL,at(2))
        assertEquals(ChainAction.END,at(3))
    }
    @Test fun loopExhaustion() {
        val list=listOf(a,b)
        assertEquals(listOf(b),loopRows(list,mutableSetOf(a.key),1))
        assertTrue(loopRows(list,mutableSetOf(a.key,b.key),2).isEmpty())
        assertEquals(list,loopRows(list,mutableSetOf(a.key,b.key),1))
    }

    @Test fun similarCountDefaultAndInfinitePersistence() {
        // Missing similarCount in legacy JSON must still default to 5, never 0 (∞)
        assertEquals(5, QuickSettings(JSONObject()).similarCount)
        assertTrue(0 in extensionSizes)
        val endlessPrefs = QuickSettings().apply { similarCount = 0; similarArtist = true }
        val restored = QuickSettings(JSONObject(endlessPrefs.json().toString()))
        assertEquals(0, restored.similarCount)
        assertTrue(restored.similarArtist)
    }

    @Test fun detachedCursorPaginationRules() {
        val seedCur = DetachedCursor(stationId = "1742057775", reasonType = 1)
        assertTrue(seedCur.isMatch)
        assertTrue(seedCur.validTarget)

        // Song seed returning ra.* + hash advances to reasonType=3
        val c1 = nextDetachedCursor(seedCur, "ra.r-12345", "hashA")
        assertEquals(DetachedCursor("ra.r-12345", "hashA", 3), c1)
        assertFalse(c1.isMatch)

        // Song seed returning ONLY stationHash advances to reasonType=3 with blank stationId (never numeric seed)
        val c2 = nextDetachedCursor(seedCur, "", "hashOnly")
        assertEquals(DetachedCursor("", "hashOnly", 3), c2)
        assertNull(c2.effectiveStationId)
        assertEquals("hashOnly", c2.effectiveStationHash)
        assertTrue(c2.validTarget)

        // Song seed returning neither stays reasonType=1 (match)
        assertEquals(seedCur, nextDetachedCursor(seedCur, "", ""))

        // Dedicated ra.p-* station retains ra.p-* and updates hash on continuation
        val raStart = DetachedCursor(stationId = "ra.p-56789", reasonType = 1)
        assertFalse(raStart.isMatch)
        val raNext = nextDetachedCursor(raStart, "", "hashB")
        assertEquals(DetachedCursor("ra.p-56789", "hashB", 3), raNext)
    }

    @Test fun chainPlanUsesAddToQueueEarlyRefillAndSurvivesIdRemap() {
        val c = a.copy(id = "11113", title = "C")
        val d = a.copy(id = "11114", title = "D")
        val e = a.copy(id = "11115", title = "E")
        val owned = mapOf(2L to a, 3L to b, 4L to c, 5L to d, 6L to e)

        // Even with non-continuous original playlist / Artist Radio tracks sitting behind,
        // how=10 (AM 1635 ADD_TO_QUEUE) refills early at <= minBuffer right after our queue section.
        val items = listOf(
            Player.Item(1L, "99999"),
            Player.Item(2L, a.id),
            Player.Item(3L, "remapped-id-on-play"), // AM remapped storeId, but q=3L is still owned!
            Player.Item(4L, c.id),
            Player.Item(5L, d.id),
            Player.Item(6L, e.id),
            Player.Item(8L, "77777", continuous = false),
        )
        // Playing pre-existing track 1 ahead of loop -> WAIT
        assertEquals(ChainAction.WAIT, chainPlan(Player.Snap(items[0], items, 0), owned, minBuffer = 3).action)
        // Playing item 2 (4 loop tracks ahead: 3,4,5,6) -> WAIT
        assertEquals(ChainAction.WAIT, chainPlan(Player.Snap(items[1], items, 1), owned, minBuffer = 3).action)
        // Playing item 3 with remapped storeId (3 loop tracks ahead) -> REFILL via how=10!
        assertEquals(ChainPlan(ChainAction.REFILL, remaining = 3, insertHow = 10), chainPlan(Player.Snap(items[2], items, 2), owned, minBuffer = 3))
        // Jumping directly to the very last loop track (item 6, 0 ahead) -> REFILL via how=3 (PLAY_NEXT)
        // because AM 1635's QueueSectionWindow is empty on the last track and rejects how=10!
        assertEquals(ChainPlan(ChainAction.REFILL, remaining = 0, insertHow = 3), chainPlan(Player.Snap(items[5], items, 5), owned, minBuffer = 3))
        // Explicit tailMode=true uses how=2 (PLAY_LAST)
        assertEquals(ChainPlan(ChainAction.REFILL, remaining = 0, insertHow = 2), chainPlan(Player.Snap(items[5], items, 5), owned, minBuffer = 3, tailMode = true))
        // Playing track 8 behind loop -> END
        assertEquals(ChainAction.END, chainPlan(Player.Snap(items[6], items, 6), owned, minBuffer = 3).action)
    }

    @Test fun queueSnapshotAnchorsCurrentEvenWithEmptyUpcomingAndDeepHistory() {
        // Reproduces real-device screenshot: song playing (q=1001L) with "队列中无音乐" (0 upcoming)
        val playingAlone = buildQueueSnapshot(Player.Item(1001L, "1742057775"), emptyList())
        assertEquals(0, playingAlone.index)
        assertEquals(1, playingAlone.items.size)
        assertEquals(1001L, playingAlone.now.q)

        // With upcoming tracks (even if currentIndex >= 100 in AM's history), index is still 0 and all upcoming are visible
        val upcoming = listOf(Player.Item(1001L, "dup-now"), Player.Item(1002L, "222"), Player.Item(1003L, "333"))
        val snap = buildQueueSnapshot(Player.Item(1001L, "111"), upcoming)
        assertEquals(0, snap.index)
        assertEquals(listOf(1001L, 1002L, 1003L), snap.items.map { it.q })

        // Nothing playing (q=-1L) still yields index = -1
        val stopped = buildQueueSnapshot(Player.Item(-1L, ""), upcoming)
        assertEquals(-1, stopped.index)
    }

    @Test fun liveInsertionGuardProactiveTopUpAndReAdopt() {
        // Live AM QueueSectionWindow empty guard: how=10 falls back to how=3, other modes unchanged
        assertEquals(10, resolveLiveInsertionHow(10, canAddToQueueSection = true))
        assertEquals(3, resolveLiveInsertionHow(10, canAddToQueueSection = false))
        assertEquals(2, resolveLiveInsertionHow(2, canAddToQueueSection = false))
        assertEquals(3, resolveLiveInsertionHow(3, canAddToQueueSection = false))

        // Proactive top-up for endless SimilarLoop while still on seed track (10 queued, >= 8 in RAM)
        assertTrue(shouldProactivelyTopUpSimilarQueue(endless = true, plan = ChainPlan(ChainAction.WAIT, 10, 10), readySize = 10))
        assertFalse(shouldProactivelyTopUpSimilarQueue(endless = true, plan = ChainPlan(ChainAction.WAIT, 18, 10), readySize = 10))
        assertFalse(shouldProactivelyTopUpSimilarQueue(endless = true, plan = ChainPlan(ChainAction.WAIT, 10, 10), readySize = 5))
        assertFalse(shouldProactivelyTopUpSimilarQueue(endless = false, plan = ChainPlan(ChainAction.WAIT, 10, 10), readySize = 10))

        // Re-adopting a track whose playbackQueueId changed preserves loop ownership
        val batch = linkedMapOf(50L to a)
        assertTrue(reAdoptLoopCurrent(Player.Item(99L, "remapped", altIds = setOf("remapped", a.id)), batch))
        assertEquals(a, batch[99L])
        assertFalse(reAdoptLoopCurrent(Player.Item(100L, "unrelated"), batch))
    }

    @Test fun matchInsertedQueueItemsHandlesAltIdsKeyAndFallback() {
        val t1 = Track("10001", "Song One", "9001", "Alpha")
        val t2 = Track("10002", "Song Two", "9002", "Beta")
        val t3 = Track("10003", "Song Three", "9003", "Gamma")
        val before = setOf(1L, 2L)
        val queue = listOf(
            Player.Item(1L, "99999"),
            Player.Item(2L, "88888"),
            // t1 matched via altIds (subscriptionStoreId remapped, playbackStoreId = 10001)
            Player.Item(10L, "77777", altIds = setOf("77777", "10001")),
            // t2 matched via normalized title|artist key when AM replaced ID completely
            Player.Item(11L, "66666", key = t2.key),
            // t3 still unhydrated (no ID/title yet) on AM
            Player.Item(12L, ""),
            // AM AutoPlay item must NOT be adopted by positional fallback
            Player.Item(13L, "55555", continuous = true),
        )
        val strict = matchInsertedQueueItems(queue, before, listOf(t1, t2, t3), fallbackUnmatched = false)
        assertEquals(mapOf(10L to t1, 11L to t2), strict)

        val withFallback = matchInsertedQueueItems(queue, before, listOf(t1, t2, t3), fallbackUnmatched = true)
        assertEquals(mapOf(10L to t1, 11L to t2, 12L to t3), withFallback)
        assertFalse(13L in withFallback)
    }

    @Test fun selectNextSimilarPivotPrefersDistinctArtistsAndSkipsUsed() {
        val seed = Track("10000", "Seed", "9000", "Artist0")
        val p1 = Track("10001", "S1", "9001", "ArtistA")
        val p2 = Track("10002", "S2", "9001", "ArtistA")
        val p3 = Track("10003", "S3", "9002", "ArtistB")
        val pool = listOf(p1, p2, p3)

        // First pivot picks p1
        assertEquals(p1, selectNextSimilarPivot(pool, seed, emptySet(), emptySet()))
        // Second pivot prefers distinct ArtistB (p3) over another ArtistA track (p2)
        assertEquals(p3, selectNextSimilarPivot(pool, seed, setOf(p1.id), setOf(norm(p1.name))))
        // Third pivot falls back to remaining unused song (p2)
        assertEquals(p2, selectNextSimilarPivot(pool, seed, setOf(p1.id, p3.id), setOf(norm(p1.name), norm(p3.name))))
        // Once all used -> null
        assertNull(selectNextSimilarPivot(pool, seed, setOf(p1.id, p2.id, p3.id), emptySet()))
    }

    @Test fun shouldStopRadioRoundsAllowsSameArtistOpeningForSimilarArtist() {
        // Similar Artist must NOT stop after 1..3 rounds where all tracks were filtered as seed artist
        assertFalse(shouldStopRadioRounds(byArtist = true, acceptedCount = 0, targetCount = 10, consecutiveDryRaw = 0, consecutiveZeroAccepted = 1, calls = 1, maxCalls = 18))
        assertFalse(shouldStopRadioRounds(byArtist = true, acceptedCount = 0, targetCount = 10, consecutiveDryRaw = 0, consecutiveZeroAccepted = 3, calls = 3, maxCalls = 18))
        assertTrue(shouldStopRadioRounds(byArtist = true, acceptedCount = 0, targetCount = 10, consecutiveDryRaw = 0, consecutiveZeroAccepted = 4, calls = 4, maxCalls = 18))
        // 2 consecutive dry raw rounds stop cleanly
        assertTrue(shouldStopRadioRounds(byArtist = true, acceptedCount = 2, targetCount = 10, consecutiveDryRaw = 2, consecutiveZeroAccepted = 2, calls = 3, maxCalls = 18))
        // Reaching target stops cleanly
        assertTrue(shouldStopRadioRounds(byArtist = false, acceptedCount = 10, targetCount = 10, consecutiveDryRaw = 0, consecutiveZeroAccepted = 0, calls = 2, maxCalls = 18))
    }

    @Test fun recycleVerifiedPoolRespectsRulesAndRecency() {
        val pool = (1..6).map { Track("5000$it", "Song $it", "6000$it", "Artist $it") }
        val rules = mapOf("s:50002" to 0) // blocked
        val out = recycleVerifiedPool(
            verified = pool,
            excludedIds = setOf("50001"),
            recentKeys = setOf(pool[2].key, pool[3].key),
            count = 3,
            rules = rules,
        )
        assertEquals(3, out.size)
        assertTrue(out.none { it.id == "50001" || it.id == "50002" })
        // Non-recent tracks (50005, 50006) are prioritized ahead of recent ones
        assertTrue(out.take(2).map { it.id }.toSet() == setOf("50005", "50006"))
    }

    @Test fun artistRadioSessionAliveChecksOwnedInsertedHostsAndPending() {
        val items = listOf(Player.Item(10L, "111"), Player.Item(20L, "222"))
        assertTrue(isArtistRadioSessionAlive(Player.Snap(items[0], items, 0), owned = setOf(10L), inserted = emptyMap(), hosts = emptySet(), pendingActive = false))
        assertTrue(isArtistRadioSessionAlive(Player.Snap(items[0], items, 0), owned = emptySet(), inserted = mapOf(10L to a), hosts = emptySet(), pendingActive = false))
        assertTrue(isArtistRadioSessionAlive(Player.Snap(items[0], items, 0), owned = emptySet(), inserted = emptyMap(), hosts = setOf(10L), pendingActive = false))
        assertTrue(isArtistRadioSessionAlive(Player.Snap(items[0], items, 0), owned = emptySet(), inserted = emptyMap(), hosts = emptySet(), pendingActive = true))
        assertFalse(isArtistRadioSessionAlive(Player.Snap(items[0], items, 0), owned = setOf(99L), inserted = emptyMap(), hosts = emptySet(), pendingActive = false))
    }
}
