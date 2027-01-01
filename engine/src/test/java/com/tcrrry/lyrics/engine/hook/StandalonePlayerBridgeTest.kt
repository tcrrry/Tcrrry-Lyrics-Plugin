package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.config.EmbeddedConfigurationSession
import com.tcrrry.lyrics.engine.config.HostPrivateEmbeddedStorage
import com.tcrrry.lyrics.engine.config.TargetConfigClient
import com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed
import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.glass.LiquidTranslationMenuKt
import dev.amenhancer.module.hook.AppleMusicLyricsMenuTarget
import dev.amenhancer.module.hook.LyricSelection
import dev.amenhancer.module.hook.PlaybackLyrics
import dev.amenhancer.module.hook.StandaloneLyricsReceiver
import dev.amenhancer.module.hook.StandalonePlayerSession
import dev.amenhancer.module.hook.TabletTranslationAction
import dev.amenhancer.module.hook.TabletTranslationMenu
import dev.amenhancer.player.LyricHost
import dev.amenhancer.player.PlayerLyricsMenuState
import dev.amenhancer.plugin.api.PluginCall
import dev.kifranei.ampp.media.StandaloneAudioOutputBridge
import io.github.zennmn.lyrickt.NativeLyricsView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Method

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class StandalonePlayerBridgeTest {
    private val sampleTtml = """
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
          <head>
            <metadata>
              <iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                <translations>
                  <translation type="subtitle" xml:lang="zh-Hans">
                    <text for="L1">你好世界</text>
                  </translation>
                </translations>
                <transliterations>
                  <transliteration xml:lang="ja-Latn">
                    <text for="L1"><span begin="0.000" end="1.000">konnichiwa</span></text>
                  </transliteration>
                </transliterations>
              </iTunesMetadata>
            </metadata>
          </head>
          <body>
            <div>
              <p begin="0.000" end="2.000" itunes:key="L1">
                <span begin="0.000" end="1.000">こんにちは</span>
              </p>
            </div>
          </body>
        </tt>
    """.trimIndent()

    private fun invokeHooked(plugin: TestPluginContext, method: Method, receiver: Any?, args: Array<Any?>, body: (Array<Any?>) -> Any?): Any? {
        val hook = plugin.callbacks.getValue(method)
        val call = PluginCall(method, receiver, args, null, null)
        hook.before(call)
        if (call.isOutcomeChanged) return call.result
        val out = body(call.arguments)
        val after = PluginCall(method, receiver, call.arguments, out, null)
        hook.after(after)
        return after.result
    }

    private fun newConfig(plugin: TestPluginContext): TargetConfigClient {
        val storage = HostPrivateEmbeddedStorage(plugin.application)
        return TargetConfigClient(EmbeddedConfigurationSession(storage))
    }

    @Test
    fun mountsPluginViewInLyricHostPausesHostAndRestoresOnRelease() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        val currentSong = CurrentSongIdentityCache()
        val config = newConfig(plugin)
        val bridge = StandaloneLyricsViewBridge(currentSong, config)
        try {
            assertTrue(bridge.install(plugin))
            val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
            val holder = FrameLayout(activity)
            val host = LyricHost(activity)
            holder.addView(host)

            val installMethod = host.javaClass.declaredMethods.first { it.name == "install" && it.parameterTypes.size == 5 }
            val prepared = NativeLyricsView.PreparedSong()
            val posProvider: () -> Long? = { 500L }
            invokeHooked(plugin, installMethod, host, arrayOf(prepared, "track-1", posProvider, true, true)) { args ->
                host.install(
                    args[0] as NativeLyricsView.PreparedSong?,
                    args[1],
                    @Suppress("UNCHECKED_CAST") (args[2] as () -> Long?),
                    args[3] as Boolean,
                    args[4] as Boolean,
                )
            }

            assertEquals(false, host.lastInstallActiveArg)
            assertEquals(View.INVISIBLE, host.visibility)
            assertEquals(2, holder.childCount)
            assertTrue(holder.getChildAt(1) is StandaloneLyricsViewBridge.StandalonePluginLyricsView)

            val setVis = View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
            val visCall = PluginCall(setVis, host, arrayOf(View.VISIBLE), null, null)
            plugin.callbacks.getValue(setVis).before(visCall)
            assertEquals(View.INVISIBLE, visCall.arguments[0])

            val syncMethod = NativeLyricsView::class.java.getMethod(
                "syncPlayback",
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            val syncCall = PluginCall(syncMethod, host, arrayOf<Any?>(1200L, true, false, true), null, null)
            plugin.callbacks.getValue(syncMethod).before(syncCall)
            assertTrue(syncCall.isOutcomeChanged)
            assertEquals(0, host.lastSyncCalls)

            val releaseMethod = host.javaClass.getMethod("release")
            invokeHooked(plugin, releaseMethod, host, emptyArray()) { host.release(); Unit }
            assertEquals(1, holder.childCount)
            assertEquals(View.VISIBLE, host.visibility)
        } finally {
            bridge.close()
            plugin.close()
        }
    }

    class Selected(val waitingForSource: Boolean)

    @Test fun acceptedHostSourceIsBoundToCurrentSongAndClearsOnlyAfterFinalRemoval() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        val song = CurrentSongIdentityCache()
        val bridge = StandaloneLyricsViewBridge(song, newConfig(plugin))
        try {
            assertTrue(bridge.install(plugin))
            assertTrue(bridge.supportsHostSelection)
            song.publish("item", CurrentSongDetails(42, "Test", "Artist"))
            val receiver = StandaloneLyricsReceiver(Robolectric.buildActivity(Activity::class.java).setup().get())
            val method = receiver.javaClass.declaredMethods.single { it.name == "accept" }
            val results = mutableListOf<HostLyricsDocument?>()
            bridge.hostSelection = { _, doc -> results.add(doc) }
            fun emit(id: Long, source: String?, xml: String?, waiting: Boolean = false) {
                invokeHooked(plugin, method, receiver, arrayOf(id, Selected(waiting), null, null, true)) {
                    receiver.documentId = id
                    receiver.source = source
                    receiver.xml = xml
                }
                shadowOf(Looper.getMainLooper()).idle()
            }
            receiver.documentId = 41L
            receiver.xml = sampleTtml
            receiver.source = "manual"
            invokeHooked(plugin, method, receiver, arrayOf(42L, Selected(false), null, null, true)) { Unit }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(results.isEmpty())
            emit(41, "manual", sampleTtml)
            emit(42, "manual", "invalid")
            assertTrue(results.isEmpty())
            emit(42, "am-native", sampleTtml)
            emit(42, "am-native", sampleTtml)
            assertEquals("ampp:am-native", results.single()?.provenance)
            emit(42, "manual", sampleTtml)
            val manual = requireNotNull(results.last())
            assertEquals(2, results.size)
            assertEquals("ampp:manual", manual.provenance)
            assertTrue(manual.pinned(null))
            assertTrue(manual.pinned("AM++"))
            assertFalse(manual.pinned("QQ音乐"))
            assertFalse(manual.wins(true, "QQ音乐", null, null, false, emptyList()))
            emit(42, null, null, true)
            assertEquals(2, results.size)
            emit(42, null, null)
            assertEquals(3, results.size)
            assertNull(results.last())
        } finally { bridge.close(); plugin.close() }
    }

    @Test
    fun rescuesMissingReceiverStateWithNonEmptyLineForSingAndRespectsWaitingGate() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        val currentSong = CurrentSongIdentityCache()
        val config = newConfig(plugin)
        val bridge = StandaloneLyricsViewBridge(currentSong, config)
        try {
            assertTrue(bridge.install(plugin))
            val songId = 987654321L
            currentSong.publish("item", CurrentSongDetails(songId, "Test", "Artist"))

            // Waiting gate holds native host XML while plugin cache/online lookup is pending.
            bridge.shouldHoldNativeWhileLoading = { true }
            bridge.beginLoading(songId)
            shadowOf(Looper.getMainLooper()).idle()

            val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
            val receiver = StandaloneLyricsReceiver(activity)
            receiver.documentId = songId
            receiver.xml = sampleTtml
            val acceptMethod = StandaloneLyricsReceiver::class.java.declaredMethods.first { it.name == "accept" }
            invokeHooked(plugin, acceptMethod, receiver, arrayOf(songId, null, null, null, true)) {
                receiver.accept(songId, null, null, null, true)
            }
            shadowOf(Looper.getMainLooper()).idle()
            // While waiting for plugin document, host XML is held (not displayed yet).
            assertNull(bridge.activeXmlFor(songId))

            // When plugin document arrives, it immediately renders and provides a non-empty stub song so Sing won't flicker.
            bridge.onDocumentReady(songId, sampleTtml)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(bridge.activeXmlFor(songId))

            val stateMethod = StandaloneLyricsReceiver::class.java.getDeclaredMethod("state", Long::class.javaPrimitiveType, android.os.Bundle::class.java)
            val state = invokeHooked(plugin, stateMethod, receiver, arrayOf(songId, null)) {
                receiver.state(songId, null)
            }
            assertTrue("Expected rescued Available state when plugin has ready TTML", state is PlaybackLyrics.Available)
            val avail = state as PlaybackLyrics.Available
            assertEquals("Word", avail.song.timing)
            assertTrue("Stub song must contain at least 1 LyricLine so Sing button stays stable", avail.song.lines.isNotEmpty())

            val lookup = bridge.activeLookup(songId)
            assertTrue(lookup.hasTranslation)
            assertTrue(lookup.hasPronunciation)

            bridge.setTranslationEnabled(false)
            bridge.setPronunciationEnabled(songId, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(bridge.isTranslationEnabled())
            assertTrue(bridge.isPronunciationEnabled())
            assertTrue(bridge.isAnnotationActiveForButton(songId))
            assertEquals(LyricSelection(false, true, null), receiver.selection)
            assertTrue(receiver.changedCount >= 1)
        } finally {
            bridge.close()
            plugin.close()
        }
    }

    @Test
    fun nativeLiquidMenuBridgePopulatesRowsMorphsMoreInPlaceAndSuppressesHostAction() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        val currentSong = CurrentSongIdentityCache()
        val config = newConfig(plugin)
        val lyricsBridge = StandaloneLyricsViewBridge(currentSong, config)
        var settingsOpened = 0
        val menuBridge = StandaloneLyricsMenuBridge(currentSong, lyricsBridge) { settingsOpened++ }
        try {
            assertTrue(lyricsBridge.install(plugin))
            assertTrue(menuBridge.install(plugin))
            val songId = 123456L
            currentSong.publish("item", CurrentSongDetails(songId, "Song", "Singer"))
            lyricsBridge.onDocumentReady(songId, sampleTtml)
            lyricsBridge.setTranslationEnabled(true)
            shadowOf(Looper.getMainLooper()).idle()

            val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
            val target = AppleMusicLyricsMenuTarget()
            val menuMethod = AppleMusicLyricsMenuTarget::class.java.declaredMethods.first { it.name == "standaloneGlassMenu" }

            // Compact mode produces Tcrrry's native rows: 歌词源 · xxx, 插件设置, 更多
            val compactMenu = invokeHooked(plugin, menuMethod, target, arrayOf(activity, songId, null, null)) {
                target.standaloneGlassMenu(activity, songId, null, null)
            } as TabletTranslationMenu
            assertTrue(compactMenu.translationActive)
            assertEquals(3, compactMenu.rows.size)
            assertTrue(compactMenu.rows[0].label.startsWith("歌词源"))
            assertEquals("插件设置", compactMenu.rows[1].label)
            assertEquals("更多", compactMenu.rows[2].label)

            // Hooked LiquidTranslationMenu wraps onSelect (arg 11).
            val liquidMethod = LiquidTranslationMenuKt::class.java.declaredMethods.first { it.name == "LiquidTranslationMenu" }
            val session = StandalonePlayerSession()
            val performMethod = StandalonePlayerSession::class.java.declaredMethods.first { it.name == "performLyricsMenuAction" }
            val menuState = PlayerLyricsMenuState().apply { expanded = true }

            var hostSelectInvocations = 0
            val originalOnSelect: (Int) -> Unit = { idx ->
                hostSelectInvocations++
                menuState.expanded = false
                invokeHooked(plugin, performMethod, session, arrayOf(songId, songId, TabletTranslationAction.LYRICS_MENU)) {
                    session.performLyricsMenuAction(songId, songId, TabletTranslationAction.LYRICS_MENU)
                }
            }
            val liquidArgs = arrayOf<Any?>(
                null, null, null, "歌词菜单", emptyList<Any>(), true, true, 1f, false, true,
                { Unit }, originalOnSelect,
            )
            val liquidCall = PluginCall(liquidMethod, null, liquidArgs, null, null)
            plugin.callbacks.getValue(liquidMethod).before(liquidCall)
            @Suppress("UNCHECKED_CAST")
            val wrappedOnSelect = liquidCall.arguments[11] as (Int) -> Unit

            // Tapping "更多" (index 2) keeps menu open (does NOT call originalOnSelect) and switches to expanded rows.
            wrappedOnSelect(2)
            assertEquals(0, hostSelectInvocations)
            assertTrue(menuState.expanded)

            val expandedMenu = invokeHooked(plugin, menuMethod, target, arrayOf(activity, songId, null, null)) {
                target.standaloneGlassMenu(activity, songId, null, null)
            } as TabletTranslationMenu
            assertTrue(expandedMenu.rows.size > compactMenu.rows.size)
            assertTrue(expandedMenu.rows.any { it.label.contains("发音") })
            assertTrue(expandedMenu.rows.any { it.label.contains("翻译") })
            assertTrue(expandedMenu.rows.any { it.label == "AM++ 歌词菜单" })
            // Bottom-anchored order on phone keeps core rows + "收起" stationary at the bottom.
            assertEquals("收起", expandedMenu.rows.last().label)
            assertEquals("插件设置", expandedMenu.rows[expandedMenu.rows.size - 2].label)
            assertTrue(expandedMenu.rows[expandedMenu.rows.size - 3].label.startsWith("歌词源"))

            // Resize layer adjustment stays OFF during close (menuExpanded=false) and initial open
            // (contentProgress < 0.92), and pins text to stationary menuBottom while open.
            assertNull(
                StandaloneLyricsMenuBridge.computeResizeLayerAdjustment(
                    menuExpanded = false, contentProgress = 0.98f, contentZoom = 1.0f,
                    lobeLeft = 10f, lobeRight = 250f,
                    menuLeft = 10f, menuTop = 260f, menuRight = 250f, menuBottom = 400f,
                    originX = 0f, originY = 0f, sizeW = 240f, sizeH = 140f, opensAbove = true,
                ),
            )
            assertNull(
                StandaloneLyricsMenuBridge.computeResizeLayerAdjustment(
                    menuExpanded = true, contentProgress = 0.5f, contentZoom = 1.2f,
                    lobeLeft = 10f, lobeRight = 250f,
                    menuLeft = 10f, menuTop = 260f, menuRight = 250f, menuBottom = 400f,
                    originX = 0f, originY = 0f, sizeW = 240f, sizeH = 140f, opensAbove = true,
                ),
            )
            val resizeAdj = StandaloneLyricsMenuBridge.computeResizeLayerAdjustment(
                menuExpanded = true, contentProgress = 1.0f, contentZoom = 1.0f,
                lobeLeft = 10f, lobeRight = 250f,
                menuLeft = 10f, menuTop = 260f, menuRight = 250f, menuBottom = 400f,
                originX = 0f, originY = 0f, sizeW = 240f, sizeH = 140f, opensAbove = true,
            )
            assertNotNull(resizeAdj)
            assertEquals(1.0f, resizeAdj!!.scale, 0.001f)
            assertEquals(260f, resizeAdj.translationY, 0.001f) // 400 - 0 - 140 stationary anchor

            // StandaloneActionSheetGuard tracks nested attach/extract frames properly.
            assertFalse(StandaloneActionSheetGuard.isActive())
            StandaloneActionSheetGuard.enter()
            StandaloneActionSheetGuard.enter()
            assertTrue(StandaloneActionSheetGuard.isActive())
            StandaloneActionSheetGuard.exit()
            assertTrue(StandaloneActionSheetGuard.isActive())
            StandaloneActionSheetGuard.exit()
            assertFalse(StandaloneActionSheetGuard.isActive())

            // Tapping "插件设置" runs AM++'s close animation (calls originalOnSelect) while suppressing AM++'s host action.
            val settingsIndex = expandedMenu.rows.indexOfFirst { it.label == "插件设置" }
            assertTrue(settingsIndex >= 0)
            wrappedOnSelect(settingsIndex)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, hostSelectInvocations)
            assertFalse(menuState.expanded)
            assertEquals(0, session.performedActions)
            assertEquals(1, settingsOpened)

            // setExpanded(false) alone must NOT shrink rows mid-close animation!
            val setExpanded = PlayerLyricsMenuState::class.java.getMethod("setExpanded", Boolean::class.javaPrimitiveType)
            invokeHooked(plugin, setExpanded, menuState, arrayOf(false)) { menuState.expanded = false; Unit }
            val stillClosingMenu = invokeHooked(plugin, menuMethod, target, arrayOf(activity, songId, null, null)) {
                target.standaloneGlassMenu(activity, songId, null, null)
            } as TabletTranslationMenu
            assertEquals("Row count must remain stable while close animation runs", expandedMenu.rows.size, stillClosingMenu.rows.size)

            // Only after onEnvelopeChanged(false) (animation landed back in circle) does it reset to compact mode.
            menuBridge.onEnvelopeFullyClosed()
            val reopenedMenu = invokeHooked(plugin, menuMethod, target, arrayOf(activity, songId, null, null)) {
                target.standaloneGlassMenu(activity, songId, null, null)
            } as TabletTranslationMenu
            assertEquals(3, reopenedMenu.rows.size)
            assertEquals("更多", reopenedMenu.rows.last().label)
        } finally {
            menuBridge.close()
            lyricsBridge.close()
            plugin.close()
        }
    }

    @Test
    fun audioOutputColorDecodeAndLongPressStandaloneStateWork() {
        val whiteCompose = (Color.WHITE.toLong() and 0xFFFFFFFFL) shl 32
        assertEquals(Color.WHITE, StandaloneAudioOutputBridge.composeColorToArgb(whiteCompose))
        val translucentWhite = (0x80FFFFFFL shl 32)
        assertEquals(0x80FFFFFF.toInt(), StandaloneAudioOutputBridge.composeColorToArgb(translucentWhite))
        assertEquals(Color.WHITE, StandaloneAudioOutputBridge.composeColorToArgb(0L))

        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        try {
            LongPressPlaybackSpeed.updateConfig(plugin.application) { copy(enabled = true, holdMode = true) }
            // Short tap does not suppress click.
            LongPressPlaybackSpeed.handleStandalonePressState(isFast = true, pressed = true)
            LongPressPlaybackSpeed.handleStandalonePressState(isFast = true, pressed = false)
            assertFalse(LongPressPlaybackSpeed.consumeStandaloneClickIfLongPressed(isFast = true))

            // Holding past 280ms triggers long-press and suppresses the subsequent release click.
            LongPressPlaybackSpeed.handleStandalonePressState(isFast = true, pressed = true)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))
            assertTrue(LongPressPlaybackSpeed.consumeStandaloneClickIfLongPressed(isFast = true))
            LongPressPlaybackSpeed.handleStandalonePressState(isFast = true, pressed = false)
        } finally {
            LongPressPlaybackSpeed.close()
            plugin.close()
        }
    }
}
