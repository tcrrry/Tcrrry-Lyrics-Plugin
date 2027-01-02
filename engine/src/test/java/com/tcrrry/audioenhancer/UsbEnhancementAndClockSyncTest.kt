package com.tcrrry.audioenhancer

import android.media.AudioTrack
import com.tcrrry.audioenhancer.host.UsbExoHostHooks
import com.tcrrry.audioenhancer.usb.model.SmartUsbReducer
import com.tcrrry.lyrics.sing.SingClockSync
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UsbEnhancementAndClockSyncTest {
    @get:Rule val temp = TemporaryFolder()

    private fun facts(
        enabled: Boolean = true,
        playing: Boolean = false,
        paused: Boolean = false,
        external: Boolean = false,
        focusLoss: Boolean = false,
        canPause: Boolean = false,
        ownsPause: Boolean = false,
        safeResume: Boolean = false,
        busyMs: Long = 0L,
        pausedMs: Long = 0L,
        quietMs: Long = 0L,
    ) = SmartUsbReducer.Facts(
        enabled, playing, paused, external, focusLoss, canPause, ownsPause, safeResume,
        busyMs, pausedMs, quietMs,
    )

    @Test fun smartUsbDoesNotPauseOnBriefUnfocusedAppLaunchTrack() {
        // Opening a silent app that spawns a short unfocused media/game track (< 1200ms) must NOT pause AM.
        assertEquals(
            SmartUsbReducer.Action.WAIT,
            SmartUsbReducer.decide(facts(playing = true, external = true, canPause = true, busyMs = 300L)),
        )
        assertEquals(
            SmartUsbReducer.Action.WAIT,
            SmartUsbReducer.decide(facts(playing = true, external = true, canPause = true, busyMs = 900L)),
        )
        assertEquals(
            SmartUsbReducer.Action.PAUSE,
            SmartUsbReducer.decide(facts(playing = true, external = true, canPause = true, busyMs = 1200L)),
        )
    }

    @Test fun smartUsbYieldsImmediatelyOnAudioFocusLossAndResumesAfterQuiet() {
        assertEquals(
            SmartUsbReducer.Action.PAUSE,
            SmartUsbReducer.decide(facts(playing = true, focusLoss = true, canPause = true, busyMs = 0L)),
        )
        assertEquals(
            SmartUsbReducer.Action.RELEASE,
            SmartUsbReducer.decide(facts(paused = true, focusLoss = true, ownsPause = true, pausedMs = 10L)),
        )
        assertEquals(
            SmartUsbReducer.Action.RESUME,
            SmartUsbReducer.decide(facts(ownsPause = true, safeResume = true, quietMs = 2000L)),
        )
    }

    @Test fun singClockSyncNotifiesAndUnregistersListeners() {
        val hits = AtomicInteger(0)
        val seqBefore = SingClockSync.resyncSeq
        val handle = SingClockSync.addResyncListener { hits.incrementAndGet() }
        SingClockSync.notifyClockResync()
        assertEquals(1, hits.get())
        assertTrue(SingClockSync.resyncSeq > seqBefore)
        handle.close()
        SingClockSync.notifyClockResync()
        assertEquals(1, hits.get())
    }

    @Test fun externalUsbConflictGuardDetectsEnabledStandaloneAudioEnhancer() {
        val pluginsRoot = temp.newFolder("plugins")
        val dataRoot = File(pluginsRoot, "data").apply { mkdirs() }
        val ourData = File(dataRoot, "com.tcrrry.lyrics").apply { mkdirs() }
        val aeData = File(dataRoot, ExternalUsbConflictGuard.AUDIO_ENHANCER_PLUGIN_ID).apply { mkdirs() }
        File(pluginsRoot, "installed.json").writeText(
            """{"com.excent.audioenhancer":{"enabled":true,"deleted":false}}""",
        )
        File(aeData, "modules-v2").writeText("USB=true\nSING=false\n")
        assertTrue(ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ourData))

        File(aeData, "modules-v2").writeText("USB=false\nSING=true\n")
        assertFalse(ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ourData))
    }

    @Test fun enhancedAudioQualityFormattingMatchesAppleSpec() {
        assertEquals("192 kHz", StandaloneAudioQualityDialogBridge.formatKhz(192000))
        assertEquals("44.1 kHz", StandaloneAudioQualityDialogBridge.formatKhz(44100))
        assertEquals("192 kHz / 24-bit", StandaloneAudioQualityDialogBridge.formatRateAndDepth(192000, 24, 192000, usbLive = true))
        assertEquals(
            "192 kHz / 24-bit (系统输出 48 kHz)",
            StandaloneAudioQualityDialogBridge.formatRateAndDepth(192000, 24, 48000, usbLive = false),
        )
        assertEquals(
            "立体声 (2 ch) · 3200 kbps",
            StandaloneAudioQualityDialogBridge.formatChannelAndBitrate("HiResLossless", 2, 3_200_000, isZh = true),
        )
        assertEquals(
            "EPZ TP55 · USB 独占 · 人声分离中",
            StandaloneAudioQualityDialogBridge.buildOutputRouteLine("USB 音频", singActive = true, usbLive = true, usbDeviceName = "EPZ TP55", isZh = true),
        )
    }

    private class FakeAudioSink {
        @JvmField var audioTrack: AudioTrack? = null
        var flushCalls = 0
        fun flush() {
            flushCalls++
            audioTrack = null
        }
    }

    @Test fun liveSwitchHookFlushesDefersAndPassesThroughCleanly() {
        val sink = FakeAudioSink()
        val trackField = FakeAudioSink::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
        val flushMethod = FakeAudioSink::class.java.getDeclaredMethod("flush").apply { isAccessible = true }
        val proceeded = AtomicBoolean(false)

        val r1 = UsbExoHostHooks.handleHostBufferLiveSwitch(
            sink,
            trackField,
            flushMethod,
            { _, _ -> UsbExoHostHooks.LiveSwitchDirective.FLUSH_AND_DEFER },
            { proceeded.set(true); true },
        )
        assertEquals(false, r1)
        assertEquals(1, sink.flushCalls)
        assertFalse(proceeded.get())

        val r2 = UsbExoHostHooks.handleHostBufferLiveSwitch(
            sink,
            trackField,
            flushMethod,
            { _, _ -> UsbExoHostHooks.LiveSwitchDirective.DEFER },
            { proceeded.set(true); true },
        )
        assertEquals(false, r2)
        assertEquals(1, sink.flushCalls)
        assertFalse(proceeded.get())

        val r3 = UsbExoHostHooks.handleHostBufferLiveSwitch(
            sink,
            trackField,
            flushMethod,
            { _, _ -> UsbExoHostHooks.LiveSwitchDirective.PASS_THROUGH },
            { proceeded.set(true); true },
        )
        assertEquals(true, r3)
        assertTrue(proceeded.get())
    }

    @Test fun usbBufferWatermarksAbsorbAppSwitchGcWithoutExceedingNativeRing() {
        assertTrue(NeriPolicy.RING_ALLOC_MS in 2400..3000)
        assertTrue(NeriPolicy.DEFAULT_FOREGROUND_QUEUE_MS in 450..700)
        assertTrue(NeriPolicy.backgroundQueueMs() in 1800..NeriPolicy.RING_ALLOC_MS)
        assertTrue(NeriPolicy.backgroundQueueMs() > NeriPolicy.DEFAULT_FOREGROUND_QUEUE_MS)
    }

    @Test fun externalSingAndUsbConflictGuardsYieldIndependentlyPerFeature() {
        val pluginsRoot = temp.newFolder("plugins-dual")
        val dataRoot = File(pluginsRoot, "data").apply { mkdirs() }
        val ourData = File(dataRoot, "com.tcrrry.lyrics").apply { mkdirs() }
        val aeData = File(dataRoot, ExternalUsbConflictGuard.AUDIO_ENHANCER_PLUGIN_ID).apply { mkdirs() }
        File(pluginsRoot, "installed.json").writeText(
            """{"com.excent.audioenhancer":{"enabled":true,"deleted":false}}""",
        )
        val modFile = File(aeData, "modules-v2")
        modFile.writeText("version=2\nUSB=true\nSING=false\n")
        assertTrue(ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ourData))
        assertFalse(com.tcrrry.lyrics.sing.ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourData))

        modFile.writeText("version=2\nUSB=false\nSING=true\n")
        assertFalse(ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ourData))
        assertTrue(com.tcrrry.lyrics.sing.ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourData))

        modFile.writeText("version=2\nUSB=true\nSING=true\n")
        assertTrue(ExternalUsbConflictGuard.isAudioEnhancerUsbEnabled(ourData))
        assertTrue(com.tcrrry.lyrics.sing.ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourData))
    }

    @Test fun amppLineOrUntimedHostDoesNotWinOverThirdPartyWordTimedLyrics() {
        val order = listOf("AM++", "QQ音乐", "网易云音乐", "酷狗音乐")
        val wordQq = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word"><body><div><p begin="00:01.000" end="00:03.000"><span begin="00:01.000" end="00:02.000">Hello</span></p></div></body></tt>"""
        val lineAm = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Line"><body><div><p begin="00:01.000" end="00:03.000">Hello</p></div></body></tt>"""
        val untimedAm = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="None"><body><div><p>Hello</p></div></body></tt>"""

        val hostLine = com.tcrrry.lyrics.engine.hook.HostLyricsDocument(1L, lineAm, "am-native", explicit = false, standalone = true)
        val hostUntimed = com.tcrrry.lyrics.engine.hook.HostLyricsDocument(2L, untimedAm, "am-native", explicit = false, standalone = true)

        assertFalse(hostLine.wins(enabled = true, selected = null, candidate = "desktop-lyrics:QQ音乐", candidateTtml = wordQq, qualityFirst = false, order = order))
        assertFalse(hostUntimed.wins(enabled = true, selected = null, candidate = "desktop-lyrics:QQ音乐", candidateTtml = wordQq, qualityFirst = true, order = order))
        assertFalse(hostUntimed.wins(enabled = true, selected = null, candidate = "desktop-lyrics:QQ音乐", candidateTtml = wordQq, qualityFirst = false, order = order))
    }

    @Test fun virtualSessionHandoffAccountsForDiscardedRingFramesSoLyricsDoNotLag() {
        // First yield (e.g. switch to Douyin): 100_000 frames accepted by old USB ring,
        // 60_000 played by DAC (40_000 unplayed frames discarded when paused stream released).
        // DefaultAudioSink will resume writing at frame 100_001, so new streamBaseFrames must be 100_000.
        val baseAfterFirstYield = UsbExclusiveOutput.VirtualSession.computeHandoffBaseFrames(
            0L, 60_000L, 60_000L, 100_000L, 0L,
        )
        assertEquals(100_000L, baseAfterFirstYield)

        // Second yield on the same VirtualSession: another 48_000 accepted, 20_000 played, 2_000 unprimed.
        val baseAfterSecondYield = UsbExclusiveOutput.VirtualSession.computeHandoffBaseFrames(
            baseAfterFirstYield, 120_000L, 20_000L, 48_000L, 2_000L,
        )
        assertEquals(150_000L, baseAfterSecondYield)
    }
}
