package com.tcrrry.lyrics.listentogether

import com.tcrrry.lyrics.plugin.TestPluginContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ListenTogetherManagerTest {
    @Before
    fun attach() {
        TestPluginContext.attach()
        ListenTogetherManager.attach(TestPluginContext.current, playbackSupported = false)
    }

    @After
    fun cleanup() {
        ListenTogetherManager.close()
        TestPluginContext.current.close()
    }

    @Test fun endpointDefaultsEmptyAndPersistsValidWssUrlsWithoutRewritingPaths() {
        assertEquals("", ListenTogetherManager.savedEndpoint())
        assertEquals("需 Apple Music 7.0.3（1626）、7.1.0-beta（1629、1631）或 7.1.0（1635）", ListenTogetherManager.menuSummary())

        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.INVALID,
            ListenTogetherManager.saveEndpoint("ws://example.com/group/ws"),
        )
        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.INVALID,
            ListenTogetherManager.saveEndpoint("wss://example.com/"),
        )
        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.INVALID,
            ListenTogetherManager.saveEndpoint("wss://example.com/group/ws?token=1"),
        )

        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.SAVED,
            ListenTogetherManager.saveEndpoint("  wss://room.example.org/ws "),
        )
        assertEquals("wss://room.example.org/ws", ListenTogetherManager.savedEndpoint())

        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.SAVED,
            ListenTogetherManager.saveEndpoint("wss://room.example.org/group/ws"),
        )
        assertEquals("wss://room.example.org/group/ws", ListenTogetherManager.savedEndpoint())

        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.CLEARED,
            ListenTogetherManager.saveEndpoint("   "),
        )
        assertEquals("", ListenTogetherManager.savedEndpoint())
    }

    @Test fun localMixIsSuspendedOnlyWhileFollowingAndRestoredOnExit() {
        fun welcome(role: String) = ListenTogetherManager.processServerMessageForTest(
            org.json.JSONObject()
                .put("type", "welcome")
                .put("token", "test-token")
                .put("code", "123456")
                .put("role", role),
        )

        assertEquals(false, ListenTogetherManager.shouldSuspendLocalMix())
        welcome("host")
        assertEquals(false, ListenTogetherManager.shouldSuspendLocalMix())
        ListenTogetherManager.leave(notify = false)

        welcome("guest")
        assertEquals(true, ListenTogetherManager.shouldSuspendLocalMix())
        ListenTogetherManager.setSyncPlaybackEnabled(false)
        assertEquals(false, ListenTogetherManager.shouldSuspendLocalMix())
        ListenTogetherManager.setSyncPlaybackEnabled(true)
        assertEquals(true, ListenTogetherManager.shouldSuspendLocalMix())
        ListenTogetherManager.leave(notify = false)
        assertEquals(false, ListenTogetherManager.shouldSuspendLocalMix())

        welcome("guest")
        ListenTogetherManager.close()
        assertEquals(false, ListenTogetherManager.shouldSuspendLocalMix())
    }

    @Test fun readCatalogIdParsesIdsUrlsAndShareText() {
        assertEquals("1440857781", ListenTogetherManager.readCatalogId("1440857781"))
        assertEquals(
            "1440857781",
            ListenTogetherManager.readCatalogId("https://music.apple.com/cn/album/me/1440857780?i=1440857781&l=zh"),
        )
        assertEquals(
            "1732459901",
            ListenTogetherManager.readCatalogId("https://music.apple.com/us/song/by-your-side/1732459901/"),
        )
        assertEquals(
            "1601234567",
            ListenTogetherManager.readCatalogId(
                "分享单曲给你 https://music.apple.com/cn/album/test/998877?i=1601234567（来自 Apple Music）",
            ),
        )
        assertNull(ListenTogetherManager.readCatalogId("https://example.com/song/12345"))
        assertNull(ListenTogetherManager.readCatalogId("not a song id"))
    }

    @Test fun unsupportedHostDoesNotJoinAndReportsReason() {
        ListenTogetherManager.join("wss://room.example.org/group/ws", "", host = true)
        val snap = ListenTogetherManager.snapshot()
        assertTrue(!snap.supported)
        assertTrue(!snap.inRoom)
        assertTrue(snap.notice.contains("暂不支持"))
    }

    @Test fun privateLanWsEndpointsAllowedWhilePublicWsRejected() {
        assertEquals(
            "ws://192.168.1.25:8768/group/ws",
            ListenTogetherManager.parseEndpoint("ws://192.168.1.25:8768/group/ws").toString(),
        )
        assertEquals(
            "ws://10.0.0.8:8768/group/ws",
            ListenTogetherManager.parseEndpoint("ws://10.0.0.8:8768/group/ws").toString(),
        )
        assertEquals(
            "ws://172.16.4.2:8768/group/ws",
            ListenTogetherManager.parseEndpoint("ws://172.16.4.2:8768/group/ws").toString(),
        )

        var publicRejected = false
        try {
            ListenTogetherManager.parseEndpoint("ws://room.example.org/group/ws")
        } catch (_: IllegalArgumentException) {
            publicRejected = true
        }
        assertTrue(publicRejected)

        var publicIpRejected = false
        try {
            ListenTogetherManager.parseEndpoint("ws://8.8.8.8:8768/group/ws")
        } catch (_: IllegalArgumentException) {
            publicIpRejected = true
        }
        assertTrue(publicIpRejected)

        var invalidRangeRejected = false
        try {
            ListenTogetherManager.parseEndpoint("ws://172.32.0.1:8768/group/ws")
        } catch (_: IllegalArgumentException) {
            invalidRangeRejected = true
        }
        assertTrue(invalidRangeRejected)
    }

    @Test fun inviteLinkParserExtractsEndpointAndCodeFromShareText() {
        val publicInvite = ListenTogetherManager.parseInvite(
            "一起来听歌：tcrrry-listen://wss://room.example.org/group/ws#123456（复制整段，点「粘贴口令直连」）",
        )
        assertEquals("wss://room.example.org/group/ws", publicInvite?.endpoint?.toString())
        assertEquals("123456", publicInvite?.code)

        val lanInvite = ListenTogetherManager.parseInvite(
            "tcrrry-listen://ws://192.168.31.88:8768/group/ws#004219",
        )
        assertEquals("ws://192.168.31.88:8768/group/ws", lanInvite?.endpoint?.toString())
        assertEquals("004219", lanInvite?.code)

        assertNull(ListenTogetherManager.parseInvite("tcrrry-listen://ws://public.example.org/group/ws#123456"))
        assertNull(ListenTogetherManager.parseInvite("tcrrry-listen://wss://room.example.org/group/ws#12345"))
        assertNull(ListenTogetherManager.parseInvite("123456"))
    }

    @Test fun queuePreferencesPersistAndTrackResolverHandlesSongsAlbumsPlaylists() {
        assertTrue(ListenTogetherManager.autoAddIncomingQueue())
        assertEquals("tail", ListenTogetherManager.menuQueueMode())
        assertTrue(ListenTogetherManager.isSyncPlaybackEnabled())
        assertTrue(ListenTogetherManager.shouldEnqueueLocallyOnSend())

        ListenTogetherManager.setAutoAddIncomingQueue(false)
        ListenTogetherManager.setMenuQueueMode("next")
        ListenTogetherManager.setSyncPlaybackEnabled(false)
        val snap = ListenTogetherManager.snapshot()
        assertEquals(false, snap.autoAddIncomingQueue)
        assertEquals("next", snap.menuQueueMode)
        assertEquals(false, snap.syncPlaybackEnabled)
        assertEquals(false, ListenTogetherManager.shouldEnqueueLocallyOnSend())

        val songFromAlbumUrl = ListenTogetherTrackResolver.parseLink(
            "听听这首歌：https://music.apple.com/cn/album/midnights/1650841512?i=1650841514 一起听",
        )
        assertEquals(ListenTogetherTrackResolver.ParsedLink.Song("1650841514"), songFromAlbumUrl)

        val albumFromUrl = ListenTogetherTrackResolver.parseLink(
            "https://music.apple.com/us/album/folklore/1528112358",
        )
        assertEquals(ListenTogetherTrackResolver.ParsedLink.Album("1528112358", "us"), albumFromUrl)

        val playlistFromUrl = ListenTogetherTrackResolver.parseLink(
            "https://music.apple.com/cn/playlist/favorites/pl.u-8aAVZ6qhVmX345",
        )
        assertEquals(ListenTogetherTrackResolver.ParsedLink.Playlist("pl.u-8aAVZ6qhVmX345", "cn"), playlistFromUrl)

        val playlistFromBareId = ListenTogetherTrackResolver.parseLink("pl.u-ABC123xyz")
        assertEquals(ListenTogetherTrackResolver.ParsedLink.Playlist("pl.u-ABC123xyz", "cn"), playlistFromBareId)

        val albumJson = """
            {"resultCount":3,"results":[
              {"wrapperType":"collection","collectionName":"My Album"},
              {"wrapperType":"track","kind":"song","trackId":2002,"discNumber":1,"trackNumber":2},
              {"wrapperType":"track","kind":"song","trackId":1001,"discNumber":1,"trackNumber":1}
            ]}
        """.trimIndent()
        val albumPayload = ListenTogetherTrackResolver.extractSongsFromItunesLookupJson(albumJson)
        assertEquals("album", albumPayload?.kind)
        assertEquals("My Album", albumPayload?.title)
        assertEquals(listOf("1001", "2002"), albumPayload?.songs)

        val playlistHtml = """
            <html><head><meta property="og:title" content="Drive Mix - Apple Music"></head>
            <body>{"playParams":{"id":"3001","kind":"song"}} {"playParams":{"kind":"song","id":"3002"}}</body></html>
        """.trimIndent()
        val playlistPayload = ListenTogetherTrackResolver.extractSongsFromAppleMusicHtml(playlistHtml)
        assertEquals("playlist", playlistPayload?.kind)
        assertEquals("Drive Mix", playlistPayload?.title)
        assertEquals(listOf("3001", "3002"), playlistPayload?.songs)
    }

    @Test fun preferredModeDefaultsToRelayOrSavedServerAndPersistsSelection() {
        assertEquals("relay", ListenTogetherManager.preferredMode())
        assertEquals(
            ListenTogetherManager.EndpointSaveStatus.SAVED,
            ListenTogetherManager.saveEndpoint("wss://room.example.org/group/ws"),
        )
        assertEquals("server", ListenTogetherManager.preferredMode())
        ListenTogetherManager.setPreferredMode("lan")
        assertEquals("lan", ListenTogetherManager.preferredMode())
        ListenTogetherManager.setPreferredMode("relay")
        assertEquals("relay", ListenTogetherManager.preferredMode())
        ListenTogetherManager.setPreferredMode("server")
        assertEquals("server", ListenTogetherManager.preferredMode())
        ListenTogetherManager.setPreferredMode("p2p")
        assertEquals("p2p", ListenTogetherManager.preferredMode())
        assertEquals("wss://room.example.org/group/ws", ListenTogetherManager.savedEndpoint())

        assertEquals(ListenTogetherManager.ParsedRelayInvite(0, "482916"), ListenTogetherManager.parseRelayInvite("482916"))
        assertEquals(ListenTogetherManager.ParsedRelayInvite(1, "482916"), ListenTogetherManager.parseRelayInvite("2-482916"))
        assertEquals(
            ListenTogetherManager.ParsedRelayInvite(2, "482916"),
            ListenTogetherManager.parseRelayInvite("一起来听歌：tcrrry-relay://2#482916（复制整段）"),
        )
        assertNull(ListenTogetherManager.parseRelayInvite("0-482916"))
        assertNull(ListenTogetherManager.parseRelayInvite("tcrrry-relay://99#482916"))
        assertNull(ListenTogetherManager.parseRelayInvite("12345"))
    }

    @Test fun directPairingCodeRoundTripsWithoutBeingTreatedAsAWebSocketInvite() {
        val sdp = "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        val code = DirectRoomCode("0123456789abcdef0123456789abcdef", "offer", sdp)
        assertEquals(code, DirectRoomCode.parse("邀请 " + code.encode()))
        assertEquals(code.copy(kind = "answer"), DirectRoomCode.parse(code.copy(kind = "answer").encode()))
        assertNull(DirectRoomCode.parse(code.copy(kind = "other").encode()))
        assertNull(DirectRoomCode.parse(code.copy(sdp = "v=0").encode()))
        assertNull(ListenTogetherManager.parseInvite(code.encode()))
    }

    @Test fun compressedDirectCodesRemainSmallerAndAcceptLegacyCodes() {
        val sdp = buildString {
            append("v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n")
            repeat(8) { i -> append("a=candidate:$i 1 udp 2122260223 192.0.2.1 52123 typ host\r\n") }
        }
        val code = DirectRoomCode("0123456789abcdef0123456789abcdef", "offer", sdp)
        val legacyPayload = org.json.JSONObject()
            .put("session", code.session).put("type", code.kind).put("sdp", code.sdp)
            .toString().toByteArray(Charsets.UTF_8)
        val legacy = "tcrrry-p2p-v1:" + android.util.Base64.encodeToString(
            legacyPayload, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )
        assertTrue(code.encode().length < legacy.length)
        assertEquals(code, DirectRoomCode.parse(legacy))
        assertEquals(code, DirectRoomCode.parse(code.encode()))
        assertNull(DirectRoomCode.parse("123456"))
        assertNull(DirectRoomCode.parse(code.copy(sdp = "v=0\r\nm=application " + "x".repeat(50_000)).encode()))
    }

    @Test fun profileHelperSanitizesAccountNamesAndPersistsCustomNickname() {
        ListenTogetherProfileHelper.resetCacheForTest()
        assertEquals("DJ", ListenTogetherProfileHelper.sanitizeNickname("  DJ \n "))
        assertEquals("", ListenTogetherProfileHelper.sanitizeNickname("null"))
        assertEquals("Alice", ListenTogetherProfileHelper.composeAccountDisplayName("Alice", "A", "B"))
        assertEquals("Alice Smith", ListenTogetherProfileHelper.composeAccountDisplayName("user@icloud.com", "Alice", "Smith"))
        assertEquals("张伟", ListenTogetherProfileHelper.composeAccountDisplayName("null", "伟", "张"))
        assertEquals("", ListenTogetherProfileHelper.composeAccountDisplayName("only@email.com", "a@b.com", "null"))

        ListenTogetherManager.setCustomNickname("  MyRoomNick  ")
        assertEquals("MyRoomNick", ListenTogetherManager.customNickname())
        assertEquals("MyRoomNick", ListenTogetherManager.effectiveNickname())

        ListenTogetherManager.setCustomNickname(" ")
        assertEquals("", ListenTogetherManager.customNickname())
    }

    @Test fun managerChatHistoryUnreadTrackingAndOverlayPlacementWork() {
        val observedPeerChats = mutableListOf<ListenTogetherManager.ChatMessage>()
        val chatListener = ListenTogetherManager.ChatListener { observedPeerChats += it }
        ListenTogetherManager.addChatListener(chatListener)
        try {
            val welcome = org.json.JSONObject()
                .put("type", "welcome")
                .put("role", "guest")
                .put("selfId", "m2")
                .put("code", "123456")
                .put("token", "t1234567890123456789012345678901234567890123")
                .put("epoch", 0)
                .put("shared", false)
                .put("online", 2)
                .put("hostOnline", true)
                .put(
                    "chatHistory",
                    org.json.JSONArray().put(
                        org.json.JSONObject()
                            .put("type", "chat")
                            .put("id", 1L)
                            .put("senderId", "m1")
                            .put("fromRole", "host")
                            .put("name", "HostNick")
                            .put("text", "Old history line")
                            .put("at", 1000L),
                    ),
                )
            ListenTogetherManager.processServerMessageForTest(welcome)
            assertTrue(ListenTogetherManager.isInRoom())
            assertEquals(1, ListenTogetherManager.chatMessages().size)
            assertEquals(0, ListenTogetherManager.unreadChatCount())
            assertEquals(0, observedPeerChats.size)

            // Incoming peer message increments unread & notifies overlay ChatListener.
            val peerChat = org.json.JSONObject()
                .put("type", "chat")
                .put("id", 2L)
                .put("senderId", "m1")
                .put("fromRole", "host")
                .put("name", "HostNick")
                .put("text", "New song next!")
                .put("at", 2000L)
            ListenTogetherManager.processServerMessageForTest(peerChat)
            // Duplicate id is ignored cleanly.
            ListenTogetherManager.processServerMessageForTest(peerChat)
            assertEquals(2, ListenTogetherManager.chatMessages().size)
            assertEquals(1, ListenTogetherManager.unreadChatCount())
            assertEquals(1, observedPeerChats.size)

            // Self echo injects into sub-lyrics via chatListeners, but does NOT increment unread.
            ListenTogetherManager.processServerMessageForTest(
                org.json.JSONObject()
                    .put("type", "chat")
                    .put("id", 3L)
                    .put("senderId", "m2")
                    .put("fromRole", "guest")
                    .put("name", "Me")
                    .put("text", "Sounds good")
                    .put("at", 3000L),
            )
            assertEquals(3, ListenTogetherManager.chatMessages().size)
            assertEquals(1, ListenTogetherManager.unreadChatCount())
            assertEquals(1, observedPeerChats.count { !it.fromSelf })
            assertEquals(2, observedPeerChats.size)
            assertTrue(ListenTogetherManager.chatMessages().last().fromSelf)

            // While dialog is visible, incoming peer messages keep unread at 0.
            ListenTogetherManager.markChatRead()
            assertEquals(0, ListenTogetherManager.unreadChatCount())
            ListenTogetherManager.chatDialogVisible = true
            ListenTogetherManager.processServerMessageForTest(
                org.json.JSONObject()
                    .put("type", "chat")
                    .put("id", 4L)
                    .put("senderId", "m1")
                    .put("fromRole", "host")
                    .put("name", "HostNick")
                    .put("text", "Hidden badge")
                    .put("at", 4000L),
            )
            assertEquals(0, ListenTogetherManager.unreadChatCount())

            // Leaving room clears chat messages and unread state.
            ListenTogetherManager.processServerMessageForTest(
                org.json.JSONObject().put("type", "ended").put("message", "房间已结束"),
            )
            assertEquals(0, ListenTogetherManager.chatMessages().size)
            assertEquals(0, ListenTogetherManager.unreadChatCount())
            assertTrue(!ListenTogetherManager.isInRoom())
        } finally {
            ListenTogetherManager.removeChatListener(chatListener)
            ListenTogetherManager.chatDialogVisible = false
        }

        val (startMargin, bottomMargin) = com.tcrrry.lyrics.engine.ui.ListenTogetherChatOverlay.computePlacement(
            anchorX = 24,
            anchorY = 1800,
            rootX = 0,
            rootY = 0,
            rootWidth = 1080,
            rootHeight = 2400,
            maxBubbleWidthPx = 600,
            sideMarginPx = 24,
            gapAboveAnchorPx = 20,
            minBottomPx = 100,
            minTopReservePx = 200,
        )
        assertEquals(24, startMargin)
        assertEquals(620, bottomMargin)

        val ctx = TestPluginContext.current.application
        val bleedView = com.tcrrry.lyrics.engine.ui.SettingsGlassHostView(ctx, bleedDp = 18)
        bleedView.compose.visibility = android.view.View.GONE
        assertTrue(!bleedView.clipChildren)
        assertTrue(!bleedView.compose.clipChildren)
        assertTrue(bleedView.bleedPx > 0)
        bleedView.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(100, android.view.View.MeasureSpec.EXACTLY),
        )
        bleedView.layout(0, 0, 300, 100)
        assertEquals(300, bleedView.measuredWidth)
        assertEquals(100, bleedView.measuredHeight)
    }

    @Test fun hostAppliedAcceptsSongControlWithoutBufferingPositionLoop() {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(10))
        val now = android.os.SystemClock.elapsedRealtime()
        val songTarget = RoomState(
            org.json.JSONObject()
                .put("type", "state")
                .put("rev", 5)
                .put("epoch", 2)
                .put("seekRev", 1)
                .put("origin", "control")
                .put("command", "song")
                .put("song", "1732459901")
                .put("title", "1732459901")
                .put("position", 0L)
                .put("duration", 0L)
                .put("playing", true)
                .put("at", now - 3_500L),
        )
        assertEquals("song", songTarget.command)
        val bufferedSample = ListenTogetherPlaybackHost.Sample(
            song = "1732459901",
            title = "Song Title",
            position = 0L,
            duration = 210_000L,
            playing = true,
            ready = true,
            rate = 1.0,
            seekSerial = 0L,
        )
        assertTrue(ListenTogetherManager.isControlAppliedForTest(bufferedSample, songTarget, clockOffsetMs = 0L))

        val seekTarget = RoomState(
            org.json.JSONObject()
                .put("type", "state")
                .put("rev", 6)
                .put("epoch", 3)
                .put("seekRev", 2)
                .put("origin", "control")
                .put("command", "seek")
                .put("song", "1732459901")
                .put("title", "Song Title")
                .put("position", 45_000L)
                .put("duration", 210_000L)
                .put("playing", true)
                .put("at", bufferedSample.elapsed),
        )
        assertEquals("seek", seekTarget.command)
        assertTrue(!ListenTogetherManager.isControlAppliedForTest(bufferedSample, seekTarget, clockOffsetMs = 0L))
    }
}
