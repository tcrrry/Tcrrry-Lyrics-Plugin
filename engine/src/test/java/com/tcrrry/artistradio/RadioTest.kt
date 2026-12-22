package com.tcrrry.artistradio

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RadioTest {
    private val ids = listOf("10110", "10111", "10112")
    private val g = Group().apply { manual.addAll(ids) }
    private fun pool(n: Int) = ids.associateWith { a -> List(n) { i -> Track(a + i, "Song$i", a, a) } }
    private val rng = Scheduler(Random(64))

    // --- Original 8 tests retained ---

    @Test fun equal() {
        val out = rng.next(g, pool(52), emptySet(), emptyList(), 120)
        ids.forEach { a -> assertEquals(40, out.count { it.aid == a }) }
        assertFalse(out.zipWithNext().any { it.first.aid == it.second.aid })
        assertEquals(120, out.map { it.id }.distinct().size)
    }

    @Test fun weights() {
        g.weights[ids.first()] = 400
        val out = rng.next(g, pool(35), emptySet(), emptyList(), 180)
        assertEquals(120, out.count { it.aid == ids.first() })
        assertEquals(180, out.size)
    }

    @Test fun paging() {
        val p = pool(30)
        val one = rng.next(g, p, emptySet(), emptyList(), 21)
        one.take(14).forEach { g.remember(it) }
        val two = rng.next(Group(g.json()), p, emptySet(), one.drop(14), 13)
        assertEquals(34, (one + two).distinctBy { it.key }.size)
    }

    @Test fun tinyPool() {
        val p = pool(1).filterKeys { it == ids.first() }
        assertEquals(51, rng.next(g, p, emptySet(), emptyList(), 51).size)
    }

    @Test fun synchronization() {
        val a = Follow("a", "full", true, mutableSetOf(), mutableSetOf())
        val b = Follow("b", "part", false, mutableSetOf("X", "Y"), mutableSetOf())
        g.manual.clear()
        g.links["a"] = a
        g.links["b"] = b
        a.sync(setOf("X", "Y"))
        b.sync(setOf("Y", "Z"))
        assertEquals(setOf("X", "Y"), g.members())
        a.sync(setOf("W"))
        b.sync(setOf("Y", "U"))
        assertEquals(setOf("W", "Y"), g.members())
        g.select("Y", false)
        g.blocked.add("W")
        assertTrue(Group(g.json()).active(emptySet()).isEmpty())
    }

    @Test fun metadata() {
        val a = Artist("22222", "A")
        val t = Track("11111", "Hello", "22222", "A")
        assertTrue(g.accept(t, a, emptySet(), emptySet()))
        for (s in listOf("Hello (Live)", "Hello (Remix)", "Hello - Instrumental")) {
            assertFalse(g.accept(t.copy(title = s), a, emptySet(), emptySet()))
        }
        assertFalse(g.accept(t.copy(name = "A & B"), a, emptySet(), setOf("b")))
        assertTrue(g.accept(t.copy(name = "A feat. B"), a, emptySet(), setOf("b")))
        assertEquals(listOf("king & prince"), mainNames("King & Prince"))
    }

    @Test fun freshness() {
        val p = pool(40)
        val known = p.values.flatten().filter { it.title.removePrefix("Song").toInt() % 2 == 0 }.map { it.id }.toSet()
        g.fresh = 100
        assertTrue(rng.next(g, p, known, emptyList(), 30).none { it.id in known })
        g.fresh = 0
        assertTrue(rng.next(g, p, known, emptyList(), 30).all { it.id in known })
    }

    @Test fun persistence() {
        g.weights[ids[0]] = 250
        g.name = "日语女声"
        g.blocked.add(ids[2])
        g.fresh = -1
        g.versions = 99
        g.preferPortraitCover = false
        val z = Group(JSONObject(g.json().toString()))
        assertEquals(g.id, z.id)
        assertEquals(250, z.wt(ids[0]))
        assertEquals(g.blocked, z.blocked)
        assertEquals(-1, z.fresh)
        assertEquals(99, z.versions)
        assertFalse(z.preferPortraitCover)
    }

    // --- New 0.2.0 optimization regression tests ---

    @Test fun mergeTrackPoolsPreservesLocalPlaysAndDateOverRemote() {
        val local = listOf(
            Track("100001", "Idol", "1490256993", "YOASOBI", "THE BOOK", "https://a/local.jpg", plays = 42L, date = 1_700_000_000_000L),
        )
        val remote = listOf(
            Track("100001", "Idol", "1490256993", "YOASOBI", "THE BOOK", "https://a/remote.jpg", plays = 0L, date = 0L),
            Track("100002", "Idol (2024 Remastered)", "1490256993", "YOASOBI", "THE BOOK", "https://a/r2.jpg", plays = 0L, date = 0L),
            Track("100003", "Unheard B-Side", "1490256993", "YOASOBI", "EP", "https://a/r3.jpg", plays = 0L, date = 0L),
        )
        val merged = mergeTrackPools(local, remote)
        val t1 = merged.first { it.id == "100001" }
        assertEquals(42L, t1.plays)
        assertEquals(1_700_000_000_000L, t1.date)
        val t2 = merged.first { it.id == "100002" }
        assertEquals("same normalized key must inherit local plays", 42L, t2.plays)
        val t3 = merged.first { it.id == "100003" }
        assertEquals(0L, t3.plays)

        // With fresh = 0 (familiar only), scheduler must prefer tracks with local plays > 0.
        val familiarGroup = Group().apply { manual += "1490256993"; fresh = 0 }
        val picks = Scheduler(Random(7)).next(familiarGroup, mapOf("1490256993" to merged), emptySet(), emptyList(), 1)
        assertEquals("100001", picks.single().id)
    }

    @Test fun extractPortraitUrlHandlesOfficialAppleArtistHtml() {
        val htmlAmc = """
            <html><head>
            <meta property="og:image" content="https://is1-ssl.mzstatic.com/image/thumb/AMCArtistImages211/v4/36/61/28/id/ami-identity_cropped.png/1200x630cw.png">
            </head></html>
        """.trimIndent()
        val u1 = extractPortraitUrlFromArtistHtml(htmlAmc)
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/AMCArtistImages211/v4/36/61/28/id/ami-identity_cropped.png/{w}x{h}cc.jpg",
            u1,
        )
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/AMCArtistImages211/v4/36/61/28/id/ami-identity_cropped.png/300x300cc.jpg",
            fixArt(u1!!, size = 300, portraitCrop = true),
        )

        val htmlLogo = """<meta property="og:image" content="https://music.apple.com/assets/meta/apple-music-logo.png">"""
        assertNull(extractPortraitUrlFromArtistHtml(htmlLogo))
    }

    @Test fun selectStationCoversPrefersRealArtistPortraitsWithAlbumFallback() {
        val p1 = Artist("1", "A1", art = "https://a/alb1.jpg", portrait = "https://is1-ssl.mzstatic.com/p1.jpg")
        val p2 = Artist("2", "A2", art = "https://a/alb2.jpg", portrait = "https://is1-ssl.mzstatic.com/p2.jpg")
        val p3 = Artist("3", "A3", art = "https://a/alb3.jpg", portrait = "")
        val people = mapOf("1" to p1, "2" to p2, "3" to p3)

        val portraitCovers = selectStationCovers(listOf("1", "2", "3"), people, emptyMap(), emptyMap(), preferPortraitCover = true)
        assertEquals(
            listOf("https://is1-ssl.mzstatic.com/p1.jpg", "https://is1-ssl.mzstatic.com/p2.jpg", "https://a/alb1.jpg", "https://a/alb2.jpg"),
            portraitCovers,
        )

        val albumCovers = selectStationCovers(listOf("1", "2", "3"), people, emptyMap(), emptyMap(), preferPortraitCover = false)
        assertEquals(
            listOf("https://a/alb1.jpg", "https://a/alb2.jpg", "https://a/alb3.jpg", "https://is1-ssl.mzstatic.com/p1.jpg"),
            albumCovers,
        )
    }

    @Test fun sortPlaylistsFollowsAmOrderAndSupportsRecentlyAddedDescending() {
        val playlists = listOf(
            Playlist("p1", "Beta", count = 10, art = "", addedMs = 1000L, modifiedMs = 3000L, amOrderIndex = 1),
            Playlist("p2", "Alpha", count = 50, art = "", addedMs = 5000L, modifiedMs = 2000L, amOrderIndex = 0),
            Playlist("p3", "Gamma", count = 20, art = "", addedMs = 2000L, modifiedMs = 9000L, amOrderIndex = 2),
        )
        assertEquals(listOf("p2", "p1", "p3"), sortPlaylists(playlists, PlaylistSortMode.FOLLOW_AM).map { it.id })
        assertEquals(listOf("p2", "p3", "p1"), sortPlaylists(playlists, PlaylistSortMode.RECENTLY_ADDED).map { it.id })
        assertEquals(listOf("p3", "p1", "p2"), sortPlaylists(playlists, PlaylistSortMode.RECENTLY_UPDATED).map { it.id })
        assertEquals(listOf("p2", "p3", "p1"), sortPlaylists(playlists, PlaylistSortMode.TRACK_COUNT).map { it.id })
        assertEquals(listOf("p2", "p1", "p3"), sortPlaylists(playlists, PlaylistSortMode.TITLE).map { it.id })
    }

    @Test fun sortArtistsListRespectsRecentlyAddedAndPinsBlockedWhenRequested() {
        val list = listOf(
            Artist("1", "Old", count = 30, plays = 100, added = 1000L),
            Artist("2", "Newest", count = 2, plays = 5, added = 9000L),
            Artist("3", "Middle", count = 10, plays = 20, added = 5000L),
        )
        assertEquals(listOf("2", "3", "1"), sortArtistsList(list, sortMode = 3).map { it.id })
        // On blocks page, checked item "1" stays pinned first, remaining still obey sortMode = 3 (recently added).
        assertEquals(
            listOf("1", "2", "3"),
            sortArtistsList(list, sortMode = 3, pinCheckedFirst = true, isCheckedFn = { it == "1" }).map { it.id },
        )
    }

    @Test fun bandNamesWithAmpersandStaySoloWhenCollabOff() {
        val noCollabGroup = Group().apply { versions = 71 xor (1 shl 1) } // turn off flag 1 (合作演唱)
        val band = Artist("55555", "Mumford & Sons")
        val track = Track("88888", "I Will Wait", "55555", "Mumford & Sons")
        assertTrue(noCollabGroup.accept(track, band, emptySet(), emptySet()))

        val customBand = Artist("66666", "Foo & Bar Custom Duo")
        val customTrack = Track("88889", "Solo Track", "66666", "Foo & Bar Custom Duo")
        assertTrue("exact owner match must stay solo even if unlisted", noCollabGroup.accept(customTrack, customBand, emptySet(), emptySet()))
    }

    @Test fun collectNewQueueIdsHandlesDelayedItemsAndMarksIncompletePending() {
        var elapsed = 0L
        var res: QueueIdCollection? = null
        collectNewQueueIds(
            expectedCount = 4,
            maxAttempts = 12,
            pollDelayMs = 60L,
            readNow = { if (elapsed < 360L) listOf(101L) else listOf(101L, 102L, 103L, 104L) },
            scheduleNext = { d, block -> elapsed += d; block() },
            done = { res = it },
        )
        val doneRes = checkNotNull(res)
        assertEquals(listOf(101L, 102L, 103L, 104L), doneRes.confirmedIds)
        assertFalse(doneRes.idsPending)

        var partialRes: QueueIdCollection? = null
        collectNewQueueIds(
            expectedCount = 4,
            maxAttempts = 5,
            pollDelayMs = 60L,
            readNow = { listOf(101L, 102L) },
            scheduleNext = { _, block -> block() },
            done = { partialRes = it },
        )
        val donePartial = checkNotNull(partialRes)
        assertEquals(listOf(101L, 102L), donePartial.confirmedIds)
        assertTrue(donePartial.idsPending)
    }

    @Test fun schedulerEditingDoesNotImmediatelyRepeatCurrentTrack() {
        val singleArtistGroup = Group().apply { manual += "10110" }
        val t1 = Track("101101", "Current Song", "10110", "A")
        val t2 = Track("101102", "Next Song", "10110", "A")
        val out = Scheduler(Random(1)).next(
            g = singleArtistGroup,
            pools = mapOf("10110" to listOf(t1, t2)),
            known = emptySet(),
            queued = emptyList(),
            n = 1,
            currentTrack = t1,
        )
        assertEquals("101102", out.single().id)
    }

    @Test fun artistJsonIsBackwardCompatibleWithSevenFieldsAndPersistsPortrait() {
        val oldArr = JSONArray(listOf("1490256993", "YOASOBI", "https://a/alb.jpg", 12, 88L, 1000L, "99999"))
        val readOld = Artist.read(oldArr)
        assertEquals("", readOld.portrait)
        assertEquals("https://a/alb.jpg", readOld.displayArt)

        val withPortrait = readOld.copy(portrait = "https://is1-ssl.mzstatic.com/p.jpg")
        val roundTrip = Artist.read(JSONArray(withPortrait.json().toString()))
        assertEquals("https://is1-ssl.mzstatic.com/p.jpg", roundTrip.portrait)
        assertEquals("https://is1-ssl.mzstatic.com/p.jpg", roundTrip.displayArt)
    }

    @Test fun storefrontCountryAndAccountScopeMapping() {
        assertEquals("jp", storefrontToCountry("143462-9,29"))
        assertEquals("us", storefrontToCountry("143441"))
        assertEquals("cn", storefrontToCountry("143465"))
        val s1 = computeAccountScope("143465", "tokA")
        val s2 = computeAccountScope("143462", "tokB")
        assertTrue(s1 != s2 && s1 != "default")
    }

    @Test fun parseEditorialPlaylistHtmlExtractsOfficialCoverAndTracks() {
        val sampleHtml = """
            <html><head>
            <meta property="og:image" content="https://is1-ssl.mzstatic.com/image/thumb/Features/v4/aa/bb/cc/og.png/1200x630SC.jpg">
            </head><body>
            <script id="serialized-server-data" type="application/json">
            [{
              "data": {
                "sections": [
                  {
                    "artwork": {"dictionary": {"url": "https://is1-ssl.mzstatic.com/image/thumb/Features/v4/11/22/33/cover.png/{w}x{h}bb.{f}"}},
                    "itemKind": "trackLockup",
                    "items": [
                      {
                        "title": "夜に駆ける",
                        "contentDescriptor": {"identifiers": {"storeAdamID": "1543554211"}},
                        "subtitleLinks": [{"title": "YOASOBI", "segue": {"destination": {"contentDescriptor": {"identifiers": {"storeAdamID": "1490256993"}}}}}],
                        "tertiaryLinks": [{"title": "THE BOOK"}],
                        "artwork": {"dictionary": {"url": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/t1.jpg/{w}x{h}bb.{f}"}}
                      },
                      {
                        "title": "Lemon",
                        "contentDescriptor": {"identifiers": {"storeAdamID": "1348573921"}},
                        "subtitleLinks": [{"title": "Kenshi Yonezu", "segue": {"destination": {"contentDescriptor": {"identifiers": {"storeAdamID": "530814268"}}}}}],
                        "tertiaryLinks": [{"title": "STRAY SHEEP"}],
                        "artwork": {"dictionary": {"url": "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/t2.jpg/{w}x{h}bb.{f}"}}
                      }
                    ]
                  }
                ]
              }
            }]
            </script>
            </body></html>
        """.trimIndent()
        val parsed = checkNotNull(parseEditorialPlaylistHtml(sampleHtml))
        assertEquals("https://is1-ssl.mzstatic.com/image/thumb/Features/v4/11/22/33/cover.png/{w}x{h}bb.{f}", parsed.coverUrl)
        assertEquals(2, parsed.tracks.size)
        assertEquals("1543554211", parsed.tracks[0].id)
        assertEquals("1490256993", parsed.tracks[0].aid)
        assertEquals("YOASOBI", parsed.tracks[0].name)
        assertEquals("THE BOOK", parsed.tracks[0].album)
        assertTrue(parsed.tracks[0].playlistOrder > parsed.tracks[1].playlistOrder)
    }

    @Test fun extractPlaylistGlobalIdAndEffectiveCoversFallback() {
        assertEquals("pl.f4d106fed2bd41149aaacabb233eb5eb", extractPlaylistGlobalId("", "https://music.apple.com/cn/playlist/hits/pl.f4d106fed2bd41149aaacabb233eb5eb"))
        assertEquals("pl.u-abc123", extractPlaylistGlobalId("pl.u-abc123"))

        val localPl = Playlist("1", "Jpop", 177, art = "", coverUrls = listOf("https://a/1.jpg", "https://a/2.jpg"))
        assertEquals(listOf("https://a/1.jpg", "https://a/2.jpg"), localPl.effectiveCovers)

        val officialPl = Playlist("2", "爱不释耳", 50, art = "https://a/official.jpg", coverUrls = listOf("https://a/1.jpg"))
        assertEquals(listOf("https://a/official.jpg"), officialPl.effectiveCovers)
    }

    @Test fun artistsFromPlaylistRanksByPlaylistRecentlyAddedTrackOrder() {
        // Track from Artist B was added to THIS playlist most recently (playlistOrder=100),
        // even though Artist A has a newer library date (9999999L) and more songs!
        val playlistTracks = listOf(
            Track("300001", "Newest In Playlist", "20002", "Artist B", date = 1000L, playlistOrder = 100L),
            Track("300002", "Older 1", "20001", "Artist A", date = 9_999_999L, playlistOrder = 50L),
            Track("300003", "Older 2", "20001", "Artist A", date = 9_999_999L, playlistOrder = 40L),
        )
        val extracted = artistsFromPlaylist(playlistTracks)
        val sortedByRecentlyAdded = sortArtistsList(extracted, sortMode = 3)
        assertEquals(listOf("20002", "20001"), sortedByRecentlyAdded.map { it.id })
    }

    @Test fun logarithmicWeightSliderMapsPresetsSymmetricallyWithCenterOneX() {
        assertEquals(25, weightFromLogPos(0))
        assertEquals(50, weightFromLogPos(50))
        assertEquals(100, weightFromLogPos(100))
        assertEquals(200, weightFromLogPos(150))
        assertEquals(400, weightFromLogPos(200))

        // Every common preset round-trips cleanly
        for (w in listOf(25, 50, 75, 100, 150, 200, 250, 300, 350, 400)) {
            assertEquals("round-trip failed for $w", w, weightFromLogPos(logPosFromWeight(w)))
        }
        // Monotonic non-decreasing across full 0..200 slider span
        var prev = 0
        for (pos in 0..200) {
            val cur = weightFromLogPos(pos)
            assertTrue("pos=$pos cur=$cur prev=$prev", cur >= prev)
            prev = cur
        }
    }

    @Test fun weightFormattingTierAndSharePercentMath() {
        assertEquals("0.25×", formatWeightMult(25))
        assertEquals("0.5×", formatWeightMult(50))
        assertEquals("1×", formatWeightMult(100))
        assertEquals("1.5×", formatWeightMult(150))
        assertEquals("2×", formatWeightMult(200))
        assertEquals("4×", formatWeightMult(400))

        assertEquals(WeightTier.LOW, weightTier(50))
        assertEquals(WeightTier.NORMAL, weightTier(100))
        assertEquals(WeightTier.HIGH, weightTier(200))

        assertEquals(50.0, weightSharePercent(200, selectedCount = 1, otherSum = 200), 0.01)
        assertEquals(25.0, weightSharePercent(100, selectedCount = 2, otherSum = 200), 0.01)
    }

    @Test fun frostedBackdropWashCalibratesReadableContrastInDarkAndLight() {
        fun contrastWithText(bgColor: Int, dark: Boolean, alpha: Float): Float {
            val textColor = if (dark) RadioColors.Dark.text else RadioColors.Light.text
            val fgLum = RadioFrostedPalette.relativeLuminance(
                (textColor shr 16) and 0xFF,
                (textColor shr 8) and 0xFF,
                textColor and 0xFF,
            )
            val (r, g, b) = RadioFrostedPalette.compositeRgb(
                (bgColor shr 16) and 0xFF,
                (bgColor shr 8) and 0xFF,
                bgColor and 0xFF,
                if (dark) 24 else 250,
                if (dark) 24 else 250,
                if (dark) 28 else 252,
                alpha,
            )
            val bgLum = RadioFrostedPalette.relativeLuminance(r, g, b)
            return (maxOf(bgLum, fgLum) + 0.05f) / (minOf(bgLum, fgLum) + 0.05f)
        }

        // Pure white samples under dark mode boost wash alpha to meet WCAG >= 4.5:1 contrast
        val brightSamples = IntArray(36) { 0xFFFFFFFF.toInt() }
        val darkWashAlpha = RadioFrostedPalette.computeWashAlpha(brightSamples, dark = true)
        assertTrue("Expected elevated wash alpha on bright background: $darkWashAlpha", darkWashAlpha > 0.50f)
        assertTrue("Expected >= 4.5 contrast in dark mode", contrastWithText(0xFFFFFFFF.toInt(), true, darkWashAlpha) >= 4.5f)

        // Pure black samples under light mode meet WCAG >= 4.5:1 contrast with light wash
        val darkSamples = IntArray(36) { 0xFF000000.toInt() }
        val lightWashAlpha = RadioFrostedPalette.computeWashAlpha(darkSamples, dark = false)
        assertTrue("Expected light wash alpha >= 0.58: $lightWashAlpha", lightWashAlpha >= 0.58f)
        assertTrue("Expected >= 4.5 contrast in light mode", contrastWithText(0xFF000000.toInt(), false, lightWashAlpha) >= 4.5f)

        // Matching dark background in dark mode stays translucent
        val matchingDarkAlpha = RadioFrostedPalette.computeWashAlpha(darkSamples, dark = true)
        assertEquals(0.42f, matchingDarkAlpha, 0.001f)
    }

    @Test fun emptyQueueInsertionModeFallsBackToImmediatePlay() {
        assertEquals(5, resolveEffectiveInsertionMode(requestedHow = 5, hasCurrentItem = false))
        assertEquals(5, resolveEffectiveInsertionMode(requestedHow = 3, hasCurrentItem = false))
        assertEquals(5, resolveEffectiveInsertionMode(requestedHow = 2, hasCurrentItem = false))
        assertEquals(3, resolveEffectiveInsertionMode(requestedHow = 3, hasCurrentItem = true))
        assertEquals(2, resolveEffectiveInsertionMode(requestedHow = 2, hasCurrentItem = true))
    }

    @Test fun coldStartServiceRetrySucceedsCancelsAndTimesOutCleanly() {
        // Succeeds on 3rd attempt
        var tries = 0
        var ready = false
        var timedOut = false
        retryAsyncUntilReady(
            maxAttempts = 5,
            delayMs = 100L,
            isActive = { true },
            attemptOnce = { onNotReady ->
                tries++
                if (tries >= 3) ready = true else onNotReady()
            },
            scheduleNext = { _, block -> block() },
            onTimeout = { timedOut = true },
        )
        assertEquals(3, tries)
        assertTrue(ready)
        assertFalse(timedOut)

        // Stops immediately if cancelled mid-retry
        var cancelTries = 0
        var active = true
        var cancelTimedOut = false
        retryAsyncUntilReady(
            maxAttempts = 5,
            delayMs = 100L,
            isActive = { active },
            attemptOnce = { onNotReady ->
                cancelTries++
                if (cancelTries == 2) active = false
                onNotReady()
            },
            scheduleNext = { _, block -> block() },
            onTimeout = { cancelTimedOut = true },
        )
        assertEquals(2, cancelTries)
        assertFalse(cancelTimedOut)

        // Calls onTimeout after maxAttempts
        var timeoutTries = 0
        var hitTimeout = false
        retryAsyncUntilReady(
            maxAttempts = 4,
            delayMs = 100L,
            isActive = { true },
            attemptOnce = { onNotReady -> timeoutTries++; onNotReady() },
            scheduleNext = { _, block -> block() },
            onTimeout = { hitTimeout = true },
        )
        assertEquals(4, timeoutTries)
        assertTrue(hitTimeout)
    }

    @Test fun listeningTrackerRecordsGenuinePlayAndRejectsSkipsPausesAndScrubs() {
        val commits = mutableListOf<Pair<String, String>>()
        val tracker = ListeningTracker { tid, key, _, _ -> commits += tid to key }

        // 1. 2-second fast skip must NOT commit
        var now = 1_000_000L
        tracker.onSample(PlaybackSample(1L, "100001", "Fast Skip", "Artist A", 0L, 200_000L, playing = true, nowMs = now))
        now += 2_000L
        tracker.onSample(PlaybackSample(1L, "100001", "Fast Skip", "Artist A", 2_000L, 200_000L, playing = true, nowMs = now))
        // Switch track
        now += 1_000L
        tracker.onSample(PlaybackSample(2L, "100002", "Paused Track", "Artist A", 0L, 200_000L, playing = true, nowMs = now))
        assertEquals(0, commits.size)

        // 2. 10s listen + 120s pause + skip must NOT commit
        repeat(4) { step ->
            now += 2_500L
            tracker.onSample(PlaybackSample(2L, "100002", "Paused Track", "Artist A", (step + 1) * 2_500L, 200_000L, playing = true, nowMs = now))
        }
        now += 1_000L
        tracker.onSample(PlaybackSample(2L, "100002", "Paused Track", "Artist A", 10_000L, 200_000L, playing = false, nowMs = now))
        now += 120_000L
        tracker.onSample(PlaybackSample(2L, "100002", "Paused Track", "Artist A", 10_000L, 200_000L, playing = false, nowMs = now))
        assertEquals(0, commits.size)

        // 3. Scrub jump from 0:02 to 2:30 in 1 second must NOT commit
        now += 1_000L
        tracker.onSample(PlaybackSample(3L, "100003", "Scrubbed", "Artist B", 2_000L, 200_000L, playing = true, nowMs = now))
        now += 1_000L
        tracker.onSample(PlaybackSample(3L, "100003", "Scrubbed", "Artist B", 150_000L, 200_000L, playing = true, nowMs = now))
        assertEquals(0, commits.size)

        // 4. Genuine 30s playback commits ONCE, and repeat-one loop commits a 2nd time
        now += 1_000L
        tracker.onSample(PlaybackSample(4L, "100004", "Real Song (2023 Remaster)", "YOASOBI", 0L, 240_000L, playing = true, nowMs = now))
        repeat(15) { step ->
            now += 2_500L
            tracker.onSample(PlaybackSample(4L, "100004", "Real Song (2023 Remaster)", "YOASOBI", (step + 1) * 2_500L, 240_000L, playing = true, nowMs = now))
        }
        assertEquals(1, commits.size)
        assertEquals("100004", commits[0].first)
        assertEquals("yoasobi|real song", commits[0].second)

        // Loop back to 0:01 and listen 30s again -> 2nd commit
        now += 2_500L
        tracker.onSample(PlaybackSample(4L, "100004", "Real Song (2023 Remaster)", "YOASOBI", 1_000L, 240_000L, playing = true, nowMs = now))
        repeat(13) { step ->
            now += 2_500L
            tracker.onSample(PlaybackSample(4L, "100004", "Real Song (2023 Remaster)", "YOASOBI", 1_000L + (step + 1) * 2_500L, 240_000L, playing = true, nowMs = now))
        }
        assertEquals(2, commits.size)

        // 5. Short 30s track commits at 40% (12s)
        now += 1_000L
        tracker.onSample(PlaybackSample(5L, "100005", "Interlude", "Artist C", 0L, 30_000L, playing = true, nowMs = now))
        repeat(5) { step ->
            now += 2_500L
            tracker.onSample(PlaybackSample(5L, "100005", "Interlude", "Artist C", (step + 1) * 2_500L, 30_000L, playing = true, nowMs = now))
        }
        assertEquals(3, commits.size)
        assertEquals("100005", commits[2].first)

        // 6. Live radio never commits
        now += 1_000L
        tracker.onSample(PlaybackSample(6L, "100006", "Apple Music 1", "Live", 0L, 0L, playing = true, isLive = true, nowMs = now))
        repeat(15) {
            now += 2_500L
            tracker.onSample(PlaybackSample(6L, "100006", "Apple Music 1", "Live", 0L, 0L, playing = true, isLive = true, nowMs = now))
        }
        assertEquals(3, commits.size)
    }

    @Test fun heardStoreRoundTripsAndRecognizesCrossEditionSongs() {
        val store = HeardStore()
        store.record("1543554211", heardTrackKey("YOASOBI", "夜に駆ける (2023 Remaster)"), 1_700_000_000_000L)
        store.record("1543554211", heardTrackKey("YOASOBI", "夜に駆ける"), 1_700_000_060_000L)

        val reloaded = HeardStore()
        reloaded.loadFromJsonString(store.toJsonString())

        // Different catalog ID for single edition still matches via normalized key
        val singleKey = heardTrackKey("YOASOBI", "夜に駆ける")
        assertTrue(reloaded.isHeard("9999999999", singleKey))
        assertEquals(2L, reloaded.playCount("9999999999", singleKey))
    }

    @Test fun freshnessModesStrictlySeparateUnheardLibraryAndChosenPlaylist() {
        val tFavorite = Track("100001", "Star Song", "11111", "Artist A", plays = 40L, likeState = 1, inLibrary = true)
        val tPlayedDateOnly = Track("100002", "DatePlayed Song", "11111", "Artist A", plays = 0L, lastPlayed = 1_700_000_000_000L, inLibrary = true)
        val tInLibZeroPlays = Track("100003", "Lib Unplayed", "11111", "Artist A", plays = 0L, inLibrary = true)
        val tOutsideLib = Track("100004", "Catalog Gem", "11111", "Artist A", plays = 0L, inLibrary = false)
        val pools = mapOf("11111" to listOf(tFavorite, tPlayedDateOnly, tInLibZeroPlays, tOutsideLib))

        val ctx = FamiliarityContext(
            libraryIds = setOf("100001", "100002", "100003"),
            playlistIds = setOf("100003"),
            localRecorderSize = 5,
        )

        // 1. UNHEARD mode: plays>0 or lastPlayed>0 or liked -> familiar; 0-play lib + catalog -> unfamiliar
        val gUnheard = Group().apply {
            select("11111", true)
            freshMode = FreshMode.UNHEARD
            fresh = 0
        }
        val statsUnheard = computePoolFamiliarityStats(gUnheard, pools, ctx)
        assertEquals(2, statsUnheard.familiarCount)
        assertEquals(2, statsUnheard.unfamiliarCount)

        // 0% fresh picks ONLY familiar; 100% fresh picks ONLY unfamiliar
        val pickFamiliar = Scheduler(Random(7)).next(gUnheard, pools, emptySet(), emptyList(), 2, familiarity = ctx)
        assertTrue(pickFamiliar.all { it.id in setOf("100001", "100002") })
        gUnheard.fresh = 100
        val pickUnheard = Scheduler(Random(7)).next(gUnheard, pools, emptySet(), emptyList(), 2, familiarity = ctx)
        assertTrue(pickUnheard.all { it.id in setOf("100003", "100004") })

        // 2. OUTSIDE_LIBRARY mode: all 3 library tracks familiar (even 0-play), only catalog track unfamiliar
        val gLib = Group().apply {
            select("11111", true)
            freshMode = FreshMode.OUTSIDE_LIBRARY
            fresh = 100
        }
        val statsLib = computePoolFamiliarityStats(gLib, pools, ctx)
        assertEquals(3, statsLib.familiarCount)
        assertEquals(1, statsLib.unfamiliarCount)
        val pickOutLib = Scheduler(Random(7)).next(gLib, pools, emptySet(), emptyList(), 1, familiarity = ctx)
        assertEquals("100004", pickOutLib.first().id)

        // 3. OUTSIDE_PLAYLIST mode: ONLY track in chosen reference playlist ("100003") is familiar!
        val gPl = Group().apply {
            select("11111", true)
            freshMode = FreshMode.OUTSIDE_PLAYLIST
            freshPlaylistId = "pl_jpop"
            freshPlaylistTitle = "Jpop"
            fresh = 0
        }
        val statsPl = computePoolFamiliarityStats(gPl, pools, ctx)
        assertEquals(1, statsPl.familiarCount)
        assertEquals(3, statsPl.unfamiliarCount)
        val pickInPl = Scheduler(Random(7)).next(gPl, pools, emptySet(), emptyList(), 1, familiarity = ctx)
        assertEquals("100003", pickInPl.first().id)

        // Verify Group JSON round-trips freshMode + reference playlist cleanly
        val roundTrip = Group(JSONObject(gPl.json().toString()))
        assertEquals(FreshMode.OUTSIDE_PLAYLIST, roundTrip.freshMode)
        assertEquals("pl_jpop", roundTrip.freshPlaylistId)
        assertEquals("Jpop", roundTrip.freshPlaylistTitle)

        // Verify high-play starred favorite clearly beats 1-play track in weighted sampling
        var starWins = 0
        val rng = Random(42)
        val twoFamiliar = mapOf("11111" to listOf(tFavorite, tPlayedDateOnly))
        val gFav = Group().apply { select("11111", true); freshMode = FreshMode.UNHEARD; fresh = 0 }
        repeat(200) {
            val first = Scheduler(rng).next(gFav, twoFamiliar, emptySet(), emptyList(), 1, familiarity = ctx).first()
            if (first.id == tFavorite.id) starWins++
        }
        assertTrue("Expected high-play starred track to dominate familiar picks, got $starWins/200", starWins > 140)
    }

    @Test fun playlistPickDefaultsToNonBindingAndUnlinkSupportsKeepOrDropArtists() {
        val g = Group()
        // Picking 6 artists from a playlist with followPlaylist=false must NOT bind the playlist
        val picked = setOf("10001", "10002", "10003", "10004", "10005", "10006")
        g.applyPlaylistPick("pl_1", "Jpop", picked, emptySet(), followPlaylist = false)
        assertTrue(g.links.isEmpty())
        assertEquals(picked, g.members())

        // Explicitly following a playlist creates a link, and unlinking with keepArtists=true preserves all artists
        val gBound = Group()
        gBound.applyPlaylistPick("pl_1", "Jpop", picked, emptySet(), followPlaylist = true)
        assertEquals(1, gBound.links.size)
        gBound.unlinkPlaylist("pl_1", keepArtists = true)
        assertTrue(gBound.links.isEmpty())
        assertEquals(picked, gBound.members())

        // Unlinking with keepArtists=false removes artists exclusive to that playlist
        val gDrop = Group()
        gDrop.select("99999", true)
        gDrop.applyPlaylistPick("pl_1", "Jpop", picked, emptySet(), followPlaylist = true)
        gDrop.unlinkPlaylist("pl_1", keepArtists = false)
        assertTrue(gDrop.links.isEmpty())
        assertEquals(setOf("99999"), gDrop.members())
    }

    @Test fun strictZeroPercentNeverLeaksUnfamiliarEvenAcrossMultipleFullCycles() {
        // Exact user scenario: 6 artists, Jpop reference playlist:
        // 5 artists have 10 familiar + 40 unfamiliar tracks each (50 familiar, 200 unfamiliar),
        // 1 artist has 0 familiar + 40 unfamiliar tracks (40 unfamiliar).
        val artistIds = (1..6).map { "2000$it" }
        val familiarIds = mutableSetOf<String>()
        val pools = artistIds.associateWith { aid ->
            val hasFamiliar = aid != "20006"
            val fam = if (hasFamiliar) {
                (1..10).map { i ->
                    val tid = "${aid}0$i"
                    familiarIds += tid
                    Track(tid, "Fam_$aid-$i", aid, "Artist_$aid")
                }
            } else {
                emptyList()
            }
            val unfam = (1..40).map { i ->
                Track("${aid}9$i", "Unfam_$aid-$i", aid, "Artist_$aid")
            }
            fam + unfam
        }
        val ctx = FamiliarityContext(playlistIds = familiarIds)
        val group = Group().apply {
            manual += artistIds
            freshMode = FreshMode.OUTSIDE_PLAYLIST
            freshPlaylistId = "pl_jpop"
            freshPlaylistTitle = "Jpop"
            fresh = 0
        }

        // Draw 200 tracks (4 full cycles of the 50 familiar tracks!)
        val sched = Scheduler(Random(123))
        val drawn = sched.next(group, pools, emptySet(), emptyList(), 200, familiarity = ctx)
        assertEquals(200, drawn.size)
        assertTrue("0% familiar leaked unfamiliar tracks!", drawn.all { it.id in familiarIds })
        assertTrue("Artist with 0 familiar tracks must not leak!", drawn.none { it.aid == "20006" })
        // First 50 tracks must exhaust all 50 familiar tracks cleanly before repeating
        assertEquals(50, drawn.take(50).map { it.id }.distinct().size)
    }

    @Test fun strictHundredPercentNeverLeaksFamiliarEvenAcrossMultipleFullCycles() {
        val artistIds = listOf("30001", "30002", "30003")
        val familiarIds = mutableSetOf<String>()
        val pools = artistIds.associateWith { aid ->
            val fam = (1..30).map { i ->
                val tid = "${aid}1$i"
                familiarIds += tid
                Track(tid, "Fam_$aid-$i", aid, "Artist_$aid")
            }
            val unfam = if (aid == "30003") {
                emptyList() // 0 unfamiliar for artist 3
            } else {
                (1..8).map { i -> Track("${aid}2$i", "Unfam_$aid-$i", aid, "Artist_$aid") }
            }
            fam + unfam
        }
        val ctx = FamiliarityContext(playlistIds = familiarIds)
        val group = Group().apply {
            manual += artistIds
            freshMode = FreshMode.OUTSIDE_PLAYLIST
            freshPlaylistId = "pl_ref"
            fresh = 100
        }

        // Only 16 unfamiliar tracks total; draw 100 tracks (>6 full cycles)
        val drawn = Scheduler(Random(456)).next(group, pools, emptySet(), emptyList(), 100, familiarity = ctx)
        assertEquals(100, drawn.size)
        assertTrue("100% exploration leaked familiar tracks!", drawn.none { it.id in familiarIds })
        assertTrue("Artist with 0 unfamiliar tracks must not leak!", drawn.none { it.aid == "30003" })
        assertEquals(16, drawn.take(16).map { it.id }.distinct().size)
    }

    @Test fun mixedFreshnessKeepsBalancedRatioWhenUnfamiliarPoolIsMuchLarger() {
        val artistIds = listOf("40001", "40002", "40003")
        val familiarIds = mutableSetOf<String>()
        val pools = artistIds.associateWith { aid ->
            val fam = (1..5).map { i ->
                val tid = "${aid}0$i"
                familiarIds += tid
                Track(tid, "Fam_$aid-$i", aid, "Artist_$aid")
            }
            val unfam = (1..50).map { i -> Track("${aid}9$i", "Unfam_$aid-$i", aid, "Artist_$aid") }
            fam + unfam
        }
        val ctx = FamiliarityContext(playlistIds = familiarIds)
        val group = Group().apply {
            manual += artistIds
            freshMode = FreshMode.OUTSIDE_PLAYLIST
            freshPlaylistId = "pl_ref"
            fresh = 50
        }
        val drawn = Scheduler(Random(789)).next(group, pools, emptySet(), emptyList(), 200, familiarity = ctx)
        val famCount = drawn.count { it.id in familiarIds }
        assertTrue("Expected balanced ~50% familiar share (got $famCount/200)", famCount in 70..130)
    }

    @Test fun catalogCacheSupportsConfigurableTtlDeepFlagInspectionAndSelectiveClear() {
        val tempDir = java.nio.file.Files.createTempDirectory("artistradio-cache-test").toFile()
        try {
            val catalog = Catalog(tempDir).apply { country = "cn"; cacheTtlDays = 7 }
            val t0 = 1_700_000_000_000L
            val dayMs = 86_400_000L
            val t1 = Track("500001", "Song One", "10001", "Artist A")
            val t2 = Track("500002", "Song Two", "10001", "Artist A")

            // 1. Legacy JSONArray file remains readable with deep=false
            val legacyFile = java.io.File(tempDir, "cn-10002.json")
            legacyFile.writeText(JSONArray(listOf(t1.json())).toString())
            legacyFile.setLastModified(t0)
            val legacyEntry = checkNotNull(catalog.cachedEntry("10002", nowMs = t0 + 2 * dayMs))
            assertFalse(legacyEntry.deep)
            assertEquals(1, legacyEntry.tracks.size)

            // 2. New format persists deep=true + updatedAt and respects custom TTL days
            catalog.save("10001", listOf(t1, t2), deep = true, nowMs = t0)
            val freshEntry = checkNotNull(catalog.cachedEntry("10001", nowMs = t0 + 2 * dayMs))
            assertTrue(freshEntry.deep)
            assertEquals(2, freshEntry.tracks.size)

            catalog.cacheTtlDays = 1
            assertNull("1-day TTL must expire 2-day-old cache", catalog.cachedEntry("10001", nowMs = t0 + 2 * dayMs))

            catalog.cacheTtlDays = 0 // permanent
            assertEquals(2, catalog.cached("10001", nowMs = t0 + 365 * dayMs).size)

            // 3. Inspection counts all 3 cache buckets accurately
            val portraitDir = java.io.File(tempDir, "portraits").apply { mkdirs() }
            java.io.File(portraitDir, "cn-10001.txt").writeText("https://is1-ssl.mzstatic.com/p.jpg")
            val playlistDir = java.io.File(tempDir, "playlists").apply { mkdirs() }
            java.io.File(playlistDir, "cn-pl.demo.json").writeText("""{"cover":"","tracks":[]}""")

            val stats = catalog.inspectCache()
            assertEquals(2, stats.artistFiles)
            assertEquals(1, stats.deepArtistFiles)
            assertEquals(3, stats.totalCatalogTracks)
            assertEquals(1, stats.portraitFiles)
            assertEquals(1, stats.playlistFiles)
            assertEquals(4, stats.totalFiles)
            assertTrue(stats.totalBytes > 0L)

            // 4. Selective clear removes only targeted bucket
            assertEquals(1, catalog.clearPortraitCache())
            assertEquals(0, catalog.inspectCache().portraitFiles)
            assertEquals(2, catalog.inspectCache().artistFiles)

            assertEquals(1, catalog.clearPlaylistCache())
            assertEquals(0, catalog.inspectCache().playlistFiles)

            assertEquals(2, catalog.clearArtistCatalogCache())
            assertEquals(0, catalog.inspectCache().totalFiles)

            // 5. Formatting helpers
            assertEquals("永久", formatCacheTtl(0))
            assertEquals("7 天", formatCacheTtl(7))
            assertEquals("512 B", formatByteSize(512L))
            assertEquals("2.0 KB", formatByteSize(2048L))
            assertEquals("刚刚", formatCacheAge(t0, nowMs = t0 + 10_000L))
            assertEquals("3 天前", formatCacheAge(t0, nowMs = t0 + 3 * dayMs))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
