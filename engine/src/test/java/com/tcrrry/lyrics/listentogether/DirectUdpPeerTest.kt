package com.tcrrry.lyrics.listentogether

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DirectUdpPeerTest {

    @Test fun directRoomCodeV3RoundTripsCompactlyAndRejectsInvalidPayloads() {
        val code = DirectRoomCode(
            session = "0123456789abcdef0123456789abcdef",
            kind = "offer",
            version = 3,
            secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
            candidates = listOf("203.0.113.5:51234", "192.168.1.20:51234"),
            nat = "cone",
        )
        val encoded = code.encode()
        assertTrue(encoded.startsWith("tcrrry-p2p-v3:"))
        assertTrue("v3 code should stay compact, was ${encoded.length}", encoded.length < 240)
        assertEquals(code, DirectRoomCode.parse("复制发给朋友 $encoded"))
        assertNull(ListenTogetherManager.parseInvite(encoded))

        val invalidPort = code.copy(candidates = listOf("203.0.113.5:0"))
        assertNull(DirectRoomCode.parse(invalidPort.encode()))
        val invalidIp = code.copy(candidates = listOf("999.0.113.5:5000"))
        assertNull(DirectRoomCode.parse(invalidIp.encode()))
        val invalidNat = code.copy(nat = "bad")
        assertNull(DirectRoomCode.parse(invalidNat.encode()))
    }

    @Test fun nativeUdpPeerHandshakesWithDelayedAnswerDeliversChunkedMessagesAndRejectsForgedPackets() {
        val session = "fedcba9876543210fedcba9876543210"
        val immediateDispatch: (Runnable) -> Unit = { it.run() }

        val hostEvents = CopyOnWriteArrayList<Pair<String, String>>()
        val hostOfferLatch = CountDownLatch(1)
        val hostOpenLatch = CountDownLatch(1)
        val hostMessages = CopyOnWriteArrayList<String>()
        val hostMsgLatch = CountDownLatch(2)

        val guestEvents = CopyOnWriteArrayList<Pair<String, String>>()
        val guestAnswerLatch = CountDownLatch(1)
        val guestOpenLatch = CountDownLatch(1)
        val guestMessages = CopyOnWriteArrayList<String>()
        val guestMsgLatch = CountDownLatch(1)
        val guestClosedLatch = CountDownLatch(1)

        val host = DirectUdpPeer(
            context = null,
            session = session,
            initialOffer = null,
            onEvent = { type, value ->
                hostEvents += type to value
                if (type == "description") hostOfferLatch.countDown()
                if (type == "open") hostOpenLatch.countDown()
                if (type == "message") {
                    hostMessages += value
                    hostMsgLatch.countDown()
                }
            },
            stunServers = emptyList(),
            allowLoopbackCandidate = true,
            eventDispatcher = immediateDispatch,
            ipv6Only = false,
        )

        var guest: DirectUdpPeer? = null
        try {
            assertTrue("Host should emit offer quickly", hostOfferLatch.await(5, TimeUnit.SECONDS))
            val offerRaw = hostEvents.first { it.first == "description" }.second
            val offer = requireNotNull(DirectRoomCode.parse(offerRaw))
            assertTrue(offer.isUdpV3())

            guest = DirectUdpPeer(
                context = null,
                session = session,
                initialOffer = offer,
                onEvent = { type, value ->
                    guestEvents += type to value
                    if (type == "description") guestAnswerLatch.countDown()
                    if (type == "open") guestOpenLatch.countDown()
                    if (type == "message") {
                        guestMessages += value
                        guestMsgLatch.countDown()
                    }
                    if (type == "closed") guestClosedLatch.countDown()
                },
                stunServers = emptyList(),
                allowLoopbackCandidate = true,
                eventDispatcher = immediateDispatch,
                ipv6Only = false,
            )

            assertTrue("Guest should emit answer quickly", guestAnswerLatch.await(5, TimeUnit.SECONDS))
            val answerRaw = guestEvents.first { it.first == "description" }.second
            val answer = requireNotNull(DirectRoomCode.parse(answerRaw))
            assertEquals("answer", answer.kind)

            // Wait longer than 1.5s while Guest is already punching Host to verify there is no premature cutoff.
            Thread.sleep(1_600L)
            assertFalse(guestEvents.any { it.first == "failed" })

            host.acceptAnswer(answer.v3PayloadJson())

            assertTrue("Host should reach open", hostOpenLatch.await(6, TimeUnit.SECONDS))
            assertTrue("Guest should reach open", guestOpenLatch.await(6, TimeUnit.SECONDS))
            assertTrue(host.isReady())
            assertTrue(guest.isReady())

            // Inject a forged random UDP packet into Host's UDP port to ensure AES-GCM rejects it silently.
            val hostEndpoint = offer.candidates.first()
            val port = hostEndpoint.substringAfterLast(':').toInt()
            DatagramSocket().use { attacker ->
                val junk = "TP2P\u0001\u0003\u0001\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000forged-payload-data".toByteArray()
                attacker.send(DatagramPacket(junk, junk.size, InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)))
            }

            // Send ordered small + multi-chunk 24KB message from Guest to Host, and large reply back.
            val smallMsg = """{"type":"chat","text":"hello udp"}"""
            val largeQueueMsg = """{"type":"queue","songs":["${"1234567890,".repeat(2100)}"]}"""
            assertTrue(largeQueueMsg.toByteArray().size > 20_000)

            guest.send(smallMsg)
            guest.send(largeQueueMsg)
            assertTrue("Host should receive both ordered messages", hostMsgLatch.await(8, TimeUnit.SECONDS))
            assertEquals(listOf(smallMsg, largeQueueMsg), hostMessages.toList())

            val hostReply = """{"type":"state","payload":"${"x".repeat(5_000)}"}"""
            host.send(hostReply)
            assertTrue("Guest should receive chunked reply", guestMsgLatch.await(8, TimeUnit.SECONDS))
            assertEquals(listOf(hostReply), guestMessages.toList())

            host.close()
            assertTrue("Guest should receive clean closed signal", guestClosedLatch.await(5, TimeUnit.SECONDS))
            assertFalse(host.isReady())
            assertNotNull(guestEvents.firstOrNull { it.first == "gathered" })
            val hostDiag = host.diagnosticSummary()
            assertTrue("Expected rxDrop>=1 for forged packet: $hostDiag", !hostDiag.contains("rxDrop=0"))
            assertTrue("Expected txPunch>0: $hostDiag", !hostDiag.contains("txPunch=0"))
            assertTrue("Expected rxAuth>0: $hostDiag", !hostDiag.contains("rxAuth=0"))
            assertTrue("Expected sendErr=0: $hostDiag", hostDiag.contains("sendErr=0"))
        } finally {
            host.close()
            guest?.close()
        }
    }

    @Test fun natClassificationHandlesConeSymmetricSplitEgressAndFakeIpFallback() {
        val epA1 = InetSocketAddress(InetAddress.getByName("203.0.113.10"), 40001)
        val epA1Dup = InetSocketAddress(InetAddress.getByName("203.0.113.10"), 40001)
        val epA2 = InetSocketAddress(InetAddress.getByName("203.0.113.10"), 40002)
        val epB1 = InetSocketAddress(InetAddress.getByName("198.51.100.20"), 41000)

        assertEquals("cone", DirectUdpPeer.classifyNat(listOf(epA1, epA1Dup)))
        assertEquals("sym", DirectUdpPeer.classifyNat(listOf(epA1, epA2)))
        assertEquals("unk", DirectUdpPeer.classifyNat(listOf(epA1, epB1)))
        assertEquals("unk", DirectUdpPeer.classifyNat(listOf(epA1)))
        assertEquals("lan", DirectUdpPeer.classifyNat(emptyList()))

        val fakeIp = InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 1, 106)) as java.net.Inet4Address
        val realIp = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 5)) as java.net.Inet4Address
        assertTrue(LanBypassNetwork.isFakeIpV4(fakeIp))
        assertFalse(LanBypassNetwork.isFakeIpV4(realIp))
        assertNull(LanBypassNetwork.selectIpv4From(arrayOf(fakeIp), allowFakeIp = false))
        assertEquals(fakeIp, LanBypassNetwork.selectIpv4From(arrayOf(fakeIp), allowFakeIp = true))
        assertEquals(realIp, LanBypassNetwork.selectIpv4From(arrayOf(fakeIp, realIp), allowFakeIp = true))
    }

    @Test fun ipv6DedicatedPeerValidatesBracketsEmitsNoIpv6AndHandshakesLoopback() {
        val codeV6 = DirectRoomCode(
            session = "0123456789abcdef0123456789abcdef",
            kind = "offer",
            version = 3,
            secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
            candidates = listOf("[2408:8459::1]:51234"),
            nat = "v6",
        )
        assertTrue(DirectRoomCode.isValidIpv6Endpoint("[2408:8459::1]:51234"))
        assertFalse(DirectRoomCode.isValidIpv6Endpoint("2408:8459::1:51234"))
        assertFalse(DirectRoomCode.isValidIpv6Endpoint("[2408:8459::1]:0"))
        assertEquals(codeV6, DirectRoomCode.parse(codeV6.encode()))

        val globalA = InetAddress.getByName("2408:8459::1") as java.net.Inet6Address
        val globalB = InetAddress.getByName("2606:4700::1111") as java.net.Inet6Address
        val linkLocal = InetAddress.getByName("fe80::1") as java.net.Inet6Address
        val uniqueLocal = InetAddress.getByName("fc00::1") as java.net.Inet6Address
        val loopback = InetAddress.getByName("::1") as java.net.Inet6Address
        assertTrue(LanBypassNetwork.isGlobalUnicastIpv6(globalA))
        assertTrue(LanBypassNetwork.isGlobalUnicastIpv6(globalB))
        assertFalse(LanBypassNetwork.isGlobalUnicastIpv6(linkLocal))
        assertFalse(LanBypassNetwork.isGlobalUnicastIpv6(uniqueLocal))
        assertFalse(LanBypassNetwork.isGlobalUnicastIpv6(loopback))

        val immediateDispatch: (Runnable) -> Unit = { it.run() }
        val noIpv6Latch = CountDownLatch(1)
        val noIpv6Peer = DirectUdpPeer(
            context = null,
            session = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            initialOffer = null,
            onEvent = { type, _ -> if (type == "no-ipv6") noIpv6Latch.countDown() },
            stunServers = emptyList(),
            allowLoopbackCandidate = false,
            eventDispatcher = immediateDispatch,
            ipv6Only = true,
            localIpv6Provider = { emptyList() },
        )
        try {
            assertTrue("Expected no-ipv6 when no global IPv6 is present", noIpv6Latch.await(4, TimeUnit.SECONDS))
        } finally {
            noIpv6Peer.close()
        }

        // Verify IPv6 [::1] loopback handshake if JVM supports IPv6 UDP sockets.
        val v6Supported = runCatching {
            DatagramSocket(InetSocketAddress(InetAddress.getByName("::1"), 0)).use { true }
        }.getOrDefault(false)
        if (!v6Supported) return

        val session = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val hostOfferLatch = CountDownLatch(1)
        val hostOpenLatch = CountDownLatch(1)
        val hostMessages = CopyOnWriteArrayList<String>()
        val hostMsgLatch = CountDownLatch(1)
        val hostEvents = CopyOnWriteArrayList<Pair<String, String>>()
        val guestAnswerLatch = CountDownLatch(1)
        val guestOpenLatch = CountDownLatch(1)
        val guestEvents = CopyOnWriteArrayList<Pair<String, String>>()

        val host = DirectUdpPeer(
            context = null,
            session = session,
            initialOffer = null,
            onEvent = { type, value ->
                hostEvents += type to value
                if (type == "description") hostOfferLatch.countDown()
                if (type == "open") hostOpenLatch.countDown()
                if (type == "message") {
                    hostMessages += value
                    hostMsgLatch.countDown()
                }
            },
            stunServers = emptyList(),
            allowLoopbackCandidate = true,
            eventDispatcher = immediateDispatch,
            ipv6Only = true,
            localIpv6Provider = { emptyList() },
        )
        var guest: DirectUdpPeer? = null
        try {
            assertTrue(hostOfferLatch.await(5, TimeUnit.SECONDS))
            val offer = requireNotNull(DirectRoomCode.parse(hostEvents.first { it.first == "description" }.second))
            assertEquals("v6", offer.nat)
            assertTrue(offer.candidates.all { it.startsWith("[") })

            guest = DirectUdpPeer(
                context = null,
                session = session,
                initialOffer = offer,
                onEvent = { type, value ->
                    guestEvents += type to value
                    if (type == "description") guestAnswerLatch.countDown()
                    if (type == "open") guestOpenLatch.countDown()
                },
                stunServers = emptyList(),
                allowLoopbackCandidate = true,
                eventDispatcher = immediateDispatch,
                ipv6Only = true,
                localIpv6Provider = { emptyList() },
            )
            assertTrue(guestAnswerLatch.await(5, TimeUnit.SECONDS))
            val answer = requireNotNull(DirectRoomCode.parse(guestEvents.first { it.first == "description" }.second))
            host.acceptAnswer(answer.v3PayloadJson())

            assertTrue(hostOpenLatch.await(6, TimeUnit.SECONDS))
            assertTrue(guestOpenLatch.await(6, TimeUnit.SECONDS))
            guest.send("""{"type":"chat","text":"hello ipv6"}""")
            assertTrue(hostMsgLatch.await(6, TimeUnit.SECONDS))
            assertEquals(listOf("""{"type":"chat","text":"hello ipv6"}"""), hostMessages.toList())
        } finally {
            host.close()
            guest?.close()
        }
    }
}
