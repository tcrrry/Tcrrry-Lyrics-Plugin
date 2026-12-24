package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.config.TargetConfigClient
import com.tcrrry.lyrics.lyrickt.NativeLyricsView
import com.tcrrry.lyrics.plugin.PluginLifetime
import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import org.json.JSONObject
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
class PluginLyricKtBridgeTest {
    @Test fun finalHostTtmlMountsWithoutNativePointerAndSurvivesPluginPublication() = fixture { bridge, song, fragment ->
        val custom = xml.replace("hello", "host custom")
        fragment.pointer = null
        bridge.documentOverride = { id, incoming -> if (id == 1L) custom else incoming }
        bridge.onDocumentReady(1, custom)
        await { bridge.ownsDisplay(fragment) }
        bridge.onInstalled(fragment, 1, null, null)
        bridge.onDocumentReady(1, xml)
        shadowOf(Looper.getMainLooper()).idle()
        val latest = bridge.javaClass.getDeclaredField("latestReadyDocument").apply { isAccessible = true }.get(bridge)
        val saved = latest.javaClass.getDeclaredField("xml").apply { isAccessible = true }.get(latest)
        assertEquals(custom, saved)
        assertTrue(bridge.ownsDisplay(fragment))
        song.publish(Any(), CurrentSongDetails(2))
        bridge.onDocumentReady(1, custom)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(bridge.ownsDisplay(fragment))
    }
    class Player { var position = 500L; fun positionMs() = position; fun playing() = false
        fun ready() = false; fun seek(target: Long) { position = target }; fun play() {}
        fun seekTo(index: Int, target: Long) { position = target } }
    class Adapter { @JvmField var translation = true; @JvmField var pronunciation = true }
    class Listener {
        var scrollCalls = 0
        var lastState = -1
        fun state(view: Native, value: Int) { lastState = value }
        fun scroll(view: Native, dx: Int, dy: Int) { scrollCalls++ }
    }
    class Native(context: Context) : FrameLayout(context) {
        @JvmField val listeners = arrayListOf(Listener())
        fun add(listener: Listener) { listeners.add(listener) }
        fun remove(listener: Listener) { listeners.remove(listener) }
    }
    class Binding(context: Context) {
        @JvmField val parent = FrameLayout(context)
        @JvmField val native = Native(context).also { parent.addView(it, FrameLayout.LayoutParams(-1, -1)) }
    }
    class Fragment(context: Context) {
        @JvmField val binding = Binding(context)
        @JvmField var pointer: Any? = Any()
        @JvmField val adapter = Adapter()
        val player = Player()
        fun create(): View = binding.parent; fun resume() {}; fun destroy() {}; fun root(): View = binding.parent
        fun browser() = player
    }
    class Flags { fun has(events: IntArray) = true }
    class Event { @JvmField val flags = Flags() }
    class Callback(@JvmField val fragment: Fragment) { fun events(player: Player, event: Event) {} }

    private fun methods(vararg roles: Pair<String, Method>) = JSONObject().apply {
        roles.forEach { (role, method) -> put(role, JSONObject().put("owner", method.declaringClass.name)
            .put("name", method.name).put("parameters", org.json.JSONArray(method.parameterTypes.map { it.name }))
            .put("returns", method.returnType.name).put("static", false)) }
    }
    private fun fields(vararg roles: Triple<String, Class<*>, String>) = JSONObject().apply {
        roles.forEach { (role, type, name) -> val field = type.getDeclaredField(name)
            put(role, JSONObject().put("owner", type.name).put("name", name).put("type", field.type.name)) }
    }
    private fun method(type: Class<*>, name: String) = type.declaredMethods.single { it.name == name }
    private fun contract(): JSONObject {
        val f = Fragment::class.java; val b = Binding::class.java; val p = Player::class.java
        val n = Native::class.java; val a = Adapter::class.java; val c = Callback::class.java
        return JSONObject().put("fragmentLyricsRuntime", JSONObject()
            .put("methods", methods("createView" to method(f,"create"), "resume" to method(f,"resume"),
                "destroyView" to method(f,"destroy"), "getView" to method(f,"root")))
            .put("fields", fields(Triple("binding",f,"binding"), Triple("recycler",b,"native"),
                Triple("gradients",b,"parent"), Triple("installedPointer",f,"pointer"))))
            .put("lyricsComponent", JSONObject().put("methods", methods(
                "mediaBrowser" to method(f,"browser"), "mediaPosition" to method(p,"positionMs"),
                "isPlaying" to method(p,"playing"), "playWhenReady" to method(p,"ready"),
                "seek" to method(p,"seek"), "play" to method(p,"play"),
                "playerEvents" to method(c,"events"), "hasPlayerEvent" to method(Flags::class.java,"has"),
                "addChromeScrollListener" to method(n,"add"), "removeChromeScrollListener" to method(n,"remove"),
                "chromeScrollState" to method(Listener::class.java,"state"),
                "chromeScrolled" to method(Listener::class.java,"scroll")))
                .put("fields",fields(Triple("listenerFragment",c,"fragment"), Triple("playerEventFlags",Event::class.java,"flags"),
                    Triple("chromeScrollListeners",n,"listeners"), Triple("nativeAdapter",f,"adapter"),
                    Triple("translationSelected",a,"translation"), Triple("pronunciationSelected",a,"pronunciation"))))
    }
    private val xml = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:00.000" end="00:02.000">hello</p></div></body></tt>"""

    @Test fun installedDocumentRecoversAMissedViewLifecycle() = fixture { bridge, song, fragment ->
        val destroy = method(Fragment::class.java, "destroy")
        val call = PluginCall(destroy, fragment, emptyArray(), null, null)
        TestPluginContext.current.callbacks.getValue(destroy).before(call)
        assertEquals(1, fragment.binding.parent.childCount)
        deliver(bridge, fragment)
        await { fragment.binding.native.visibility == View.GONE }
        assertTrue(bridge.ownsDisplay(fragment))
    }

    @Test fun currentInstalledDocumentMountsAndBackgroundStopRestoresNativeAndListeners() = fixture { bridge, song, fragment ->
        deliver(bridge, fragment)
        await { fragment.binding.native.visibility == View.GONE }
        assertEquals(2, fragment.binding.parent.childCount)
        assertEquals(0, fragment.binding.native.listeners.size)
        assertTrue(fragment.binding.parent.getChildAt(1) is NativeLyricsView)
        Thread { bridge.close() }.apply { start(); join() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(1, fragment.binding.parent.childCount)
        assertEquals(1, fragment.binding.native.listeners.size)
        assertTrue(TestPluginContext.current.callbacks.isEmpty())
    }

    @Test fun stalePointerAndStaleSongNeverHideTheNativeList() = fixture { bridge, song, fragment ->
        bridge.onInstalled(fragment, 1, Any(), xml)
        repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals(1, fragment.binding.parent.childCount)
        deliver(bridge, fragment)
        song.publish(Any(), CurrentSongDetails(2))
        repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(1, fragment.binding.parent.childCount)
    }

    @Test fun parseFailureRestoresNativeAfterAWorkingDocument() = fixture { bridge, song, fragment ->
        deliver(bridge, fragment)
        await { fragment.binding.native.visibility == View.GONE }
        bridge.onInstalled(fragment, 1, fragment.pointer, "<tt><body>malformed")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1300))
        await { fragment.binding.native.visibility == View.VISIBLE }
        assertEquals(1, fragment.binding.parent.childCount)
        assertEquals(1, fragment.binding.native.listeners.size)
    }

    @Test fun firstMountAndHiddenPageReceiveSavedAppearanceWithoutAClockSample() = fixture { bridge, song, fragment ->
        val prefs = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        prefs.updateAuxiliaryBrightness(fragment.binding.parent.context, 25)
        deliver(bridge, fragment)
        await { fragment.binding.native.visibility == View.GONE }
        val view = fragment.binding.parent.getChildAt(1) as NativeLyricsView
        fun field(name: String) = NativeLyricsView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(view)
        assertEquals(.25f, field("pronunciationOpacity") as Float, .001f)
        fragment.binding.parent.visibility = View.INVISIBLE
        prefs.updateAuxiliaryBrightness(fragment.binding.parent.context, 0)
        prefs.updateBaseBrightness(fragment.binding.parent.context, 0)
        prefs.updateHighlightBrightness(fragment.binding.parent.context, 0)
        prefs.updateKanjiKanaBelowMain(fragment.binding.parent.context, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, field("pronunciationOpacity") as Float, .001f)
        assertEquals(0f, field("translationOpacity") as Float, .001f)
        assertEquals(0f, field("restingOpacity") as Float, .001f)
        assertEquals(0f, field("highlightOpacity") as Float, .001f)
        assertEquals(true, field("kanjiKanaBelowMain"))
    }

    @Test fun progressBarSeekIntoGapWorksPausedWithoutAnyLyricOrPlayerEvent() = fixture { bridge, song, fragment ->
        val gapXml = xml.replace("</div>", "<p begin=\"00:20.000\" end=\"00:22.000\">later</p></div>")
        bridge.onInstalled(fragment, 1, fragment.pointer, gapXml)
        await { fragment.binding.native.visibility == View.GONE }
        val view = fragment.binding.parent.getChildAt(1) as NativeLyricsView
        fun field(name: String) = NativeLyricsView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(view)
        for ((name, arguments) in listOf("seek" to arrayOf<Any?>(10_000L), "seekTo" to arrayOf<Any?>(0, 12_000L))) {
            val method = method(Player::class.java, name)
            val callback = TestPluginContext.current.callbacks.getValue(method)
            val call = PluginCall(method, fragment.player, arguments, null, null)
            callback.before(call)
            // Preview is established before the controller reports a new time.
            assertEquals(arguments.last(), field("seekPreview"))
            method.invoke(fragment.player, *arguments)
            callback.after(call)
            await { field("seekPreview") == null }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            assertEquals(arguments.last(), field("position"))
            assertEquals(false, field("browsing"))
        }
    }

    @Test fun nativeInstallBeforeMetadataIsReplayedOnlyAfterBothIdentitiesAgree() = fixture { bridge, song, fragment ->
        song.publish(Any(), CurrentSongDetails(2))
        deliver(bridge, fragment)
        assertFalse(bridge.ownsDisplay(fragment))
        song.publish(Any(), CurrentSongDetails(1))
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
    }

    @Test fun seekDeadlineReleasesPreviewEvenWhenPageDoesNotRenderOrReceiveAnEvent() = fixture { bridge, song, fragment ->
        deliver(bridge, fragment)
        await { bridge.ownsDisplay(fragment) }
        val view = fragment.binding.parent.getChildAt(1) as NativeLyricsView
        val method = method(Player::class.java, "seek")
        val callback = TestPluginContext.current.callbacks.getValue(method)
        callback.before(PluginCall(method, fragment.player, arrayOf(1500L), null, null))
        fragment.binding.parent.visibility = View.INVISIBLE
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2700))
        assertNull(NativeLyricsView::class.java.getDeclaredField("seekPreview").apply { isAccessible = true }.get(view))
        fragment.binding.parent.visibility = View.VISIBLE
        val after = PluginCall(method, fragment.player, arrayOf(1500L), null, IllegalStateException("player refused"))
        callback.after(after)
        assertTrue(bridge.ownsDisplay(fragment))
    }

    @Test fun programmaticScrollDoesNotRelayChromeEventsAndFirstMountAppliesAnnotationsImmediately() = fixture { bridge, song, fragment ->
        val listener = fragment.binding.native.listeners.single()
        fragment.adapter.translation = false
        fragment.adapter.pronunciation = true
        val annotatedXml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div><p begin="00:00.000" end="00:02.000">hello<span ttm:role="x-roman">he lo</span></p></div></body></tt>"""
        bridge.onInstalled(fragment, 1, fragment.pointer, annotatedXml)
        await { bridge.ownsDisplay(fragment) }
        val view = fragment.binding.parent.getChildAt(1) as NativeLyricsView
        assertEquals(true, NativeLyricsView::class.java.getDeclaredField("pronunciation").apply { isAccessible = true }.get(view))
        assertEquals(false, NativeLyricsView::class.java.getDeclaredField("translation").apply { isAccessible = true }.get(view))
        val listenersField = androidx.recyclerview.widget.RecyclerView::class.java.getDeclaredField("mScrollListeners").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val relay = (listenersField.get(view) as List<androidx.recyclerview.widget.RecyclerView.OnScrollListener>).last()
        relay.onScrolled(view, 0, 40)
        assertEquals(0, listener.scrollCalls)
        relay.onScrollStateChanged(view, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING)
        relay.onScrolled(view, 0, 40)
        assertEquals(1, listener.scrollCalls)
        relay.onScrollStateChanged(view, androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE)
        assertEquals(androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE, listener.lastState)
    }

    @Test fun sameSongReplacementAndAnnotationTogglePreserveDisplayAndFocusState() = fixture { bridge, _, fragment ->
        deliver(bridge, fragment)
        await { bridge.ownsDisplay(fragment) }
        val view = fragment.binding.parent.getChildAt(1) as NativeLyricsView
        fragment.binding.parent.layout(0, 0, 500, 1000)
        view.layout(0, 0, 500, 1000)

        // Annotation toggle
        fragment.adapter.pronunciation = false
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(450))
        assertEquals(false, NativeLyricsView::class.java.getDeclaredField("pronunciation").apply { isAccessible = true }.get(view))
        assertEquals(1f, view.alpha, .001f)

        // Same-song replacement (e.g. emphasis / lyrics source switch)
        val updatedXml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div><p begin="00:00.000" end="00:02.000">world<span ttm:role="x-roman">wa ru do</span></p></div></body></tt>"""
        bridge.onInstalled(fragment, 1, fragment.pointer, updatedXml)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1400))
        await { bridge.ownsDisplay(fragment) }
        val browsingField = NativeLyricsView::class.java.getDeclaredField("browsing").apply { isAccessible = true }
        assertEquals(false, browsingField.get(view))
        assertEquals(1f, view.alpha, .001f)
    }

    @Test fun nativeVisibilityAttemptWhileOwningDisplayIsSuppressedAndRestoredOnClose() = fixture { bridge, _, fragment ->
        deliver(bridge, fragment)
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(0f, fragment.binding.native.alpha, .001f)

        val setVisibility = View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
        val callback = TestPluginContext.current.callbacks.getValue(setVisibility)
        val call = PluginCall(setVisibility, fragment.binding.native, arrayOf<Any?>(View.VISIBLE), null, null)
        callback.before(call)
        assertEquals(View.GONE, call.arguments[0])

        bridge.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(1f, fragment.binding.native.alpha, .001f)
    }

    @Test fun competingHostModuleSiblingsBeforeAndAfterMountAreSuppressedWithoutRemovingAndRestoredOnClose() = fixture { bridge, _, fragment ->
        val existingSibling = View(fragment.binding.parent.context).apply {
            visibility = View.VISIBLE
            alpha = 1f
        }
        fragment.binding.parent.addView(existingSibling, FrameLayout.LayoutParams(-1, -1))
        val chatPane = View(fragment.binding.parent.context).apply {
            tag = "tcrrry_listen_lyrics_chat_pane"
            visibility = View.VISIBLE
            alpha = 1f
        }
        fragment.binding.parent.addView(chatPane, FrameLayout.LayoutParams(-1, -1))

        deliver(bridge, fragment)
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(0f, fragment.binding.native.alpha, .001f)
        assertEquals(View.GONE, existingSibling.visibility)
        assertEquals(0f, existingSibling.alpha, .001f)
        assertEquals(View.VISIBLE, chatPane.visibility)
        assertEquals(1f, chatPane.alpha, .001f)

        val lateSibling = View(fragment.binding.parent.context).apply {
            visibility = View.VISIBLE
            alpha = 0.85f
        }
        val params = FrameLayout.LayoutParams(-1, -1)
        fragment.binding.parent.addView(lateSibling, params)
        val addView = android.view.ViewGroup::class.java.getDeclaredMethod(
            "addView", View::class.java, Int::class.javaPrimitiveType, android.view.ViewGroup.LayoutParams::class.java
        )
        val addCall = PluginCall(addView, fragment.binding.parent, arrayOf<Any?>(lateSibling, -1, params), null, null)
        val addCallback = TestPluginContext.current.callbacks.getValue(addView)
        addCallback.before(addCall)
        addCallback.after(addCall)
        assertEquals(View.GONE, lateSibling.visibility)
        assertEquals(0f, lateSibling.alpha, .001f)
        assertSame(fragment.binding.parent, lateSibling.parent)

        val setVisibility = View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
        val visCallback = TestPluginContext.current.callbacks.getValue(setVisibility)
        listOf(fragment.binding.native, existingSibling, lateSibling).forEach { target ->
            val call = PluginCall(setVisibility, target, arrayOf<Any?>(View.VISIBLE), null, null)
            visCallback.before(call)
            assertEquals(View.GONE, call.arguments[0])
        }
        val paneVisCall = PluginCall(setVisibility, chatPane, arrayOf<Any?>(View.VISIBLE), null, null)
        visCallback.before(paneVisCall)
        assertEquals(View.VISIBLE, paneVisCall.arguments[0])

        val setAlpha = View::class.java.getDeclaredMethod("setAlpha", Float::class.javaPrimitiveType)
        val alphaCallback = TestPluginContext.current.callbacks.getValue(setAlpha)
        listOf(fragment.binding.native to 1f, existingSibling to 1f, lateSibling to 0.75f).forEach { (target, requested) ->
            val call = PluginCall(setAlpha, target, arrayOf<Any?>(requested), null, null)
            alphaCallback.before(call)
            assertEquals(0f, call.arguments[0] as Float, .001f)
        }
        val paneAlphaCall = PluginCall(setAlpha, chatPane, arrayOf<Any?>(1f), null, null)
        alphaCallback.before(paneAlphaCall)
        assertEquals(1f, paneAlphaCall.arguments[0] as Float, .001f)

        bridge.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(1f, fragment.binding.native.alpha, .001f)
        assertEquals(View.VISIBLE, existingSibling.visibility)
        assertEquals(1f, existingSibling.alpha, .001f)
        assertEquals(View.VISIBLE, lateSibling.visibility)
        assertEquals(0.75f, lateSibling.alpha, .001f)
    }

    @Test fun foreignHostModuleViewStaysSuppressedAcrossSongSwitchAndLoadingWhileDirectDocumentMountsWithoutInstall() = fixture { bridge, song, fragment ->
        val foreignHostModuleView = View(fragment.binding.parent.context).apply {
            visibility = View.VISIBLE
            alpha = 1f
        }
        fragment.binding.parent.addView(foreignHostModuleView, FrameLayout.LayoutParams(-1, -1))

        deliver(bridge, fragment)
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, foreignHostModuleView.visibility)
        assertEquals(0f, foreignHostModuleView.alpha, .001f)

        // Switching to song 2 while beginLoading(2) is active keeps BOTH foreign view and native suppressed.
        bridge.shouldHoldNativeWhileLoading = { it == 2L }
        song.publish(Any(), CurrentSongDetails(2))
        bridge.beginLoading(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(bridge.ownsDisplay(fragment))
        assertEquals(View.GONE, foreignHostModuleView.visibility)
        assertEquals(0f, foreignHostModuleView.alpha, .001f)
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(0f, fragment.binding.native.alpha, .001f)

        // Exhausting lookup releases native fallback, while foreign AM++ view remains suppressed.
        bridge.shouldHoldNativeWhileLoading = { false }
        bridge.onLookupExhausted(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(1f, fragment.binding.native.alpha, .001f)
        assertEquals(View.GONE, foreignHostModuleView.visibility)
        assertEquals(0f, foreignHostModuleView.alpha, .001f)

        // Direct onDocumentReady mounts OUR view immediately even if installedPointer belongs to something else (or is null).
        fragment.pointer = null
        val song2Xml = xml.replace("hello", "direct song 2")
        bridge.onDocumentReady(2, song2Xml)
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)

        bridge.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, foreignHostModuleView.visibility)
        assertEquals(1f, foreignHostModuleView.alpha, .001f)
    }

    @Test fun backgroundResumeReconcilesStaleCurrentSongBeforeMountingOldLyrics() = fixture { bridge, song, fragment ->
        val foreignHostModuleView = View(fragment.binding.parent.context).apply {
            visibility = View.VISIBLE
            alpha = 1f
        }
        fragment.binding.parent.addView(foreignHostModuleView, FrameLayout.LayoutParams(-1, -1))
        val song1Xml = xml.replace("hello", "old song one")
        val song2Xml = xml.replace("hello", "new song two")
        bridge.shouldHoldNativeWhileLoading = { true }
        bridge.onDocumentReady(1, song1Xml)
        await { bridge.ownsDisplay(fragment) }

        // Destroy view as happens in background; song changes to 2 while currentSong stays stale at 1.
        val destroy = method(Fragment::class.java, "destroy")
        TestPluginContext.current.callbacks.getValue(destroy).before(PluginCall(destroy, fragment, emptyArray(), null, null))
        var liveSongId = 2L
        bridge.fragmentSongId = { liveSongId }
        bridge.reconcileSong = {
            if (song.current()?.details?.appleMusicId != liveSongId) {
                song.publish(Any(), CurrentSongDetails(liveSongId))
            }
            song.current()?.details?.appleMusicId
        }

        // Re-create view returning from background: must reconcile to 2 and NEVER mount song 1.
        val create = method(Fragment::class.java, "create")
        val createCall = PluginCall(create, fragment, emptyArray(), fragment.create(), null)
        val createHook = TestPluginContext.current.callbacks.getValue(create)
        createHook.before(createCall)
        createHook.after(createCall)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2L, song.current()?.details?.appleMusicId)
        assertFalse(bridge.ownsDisplay(fragment))
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)

        // When song 2 is installed, it mounts immediately without waiting for timeout.
        bridge.onInstalled(fragment, 2, fragment.pointer, song2Xml)
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)
    }

    @Test fun releasedWaitingGateOverridesHoldNativePredicateUntilDocumentReady() = fixture { bridge, song, fragment ->
        val foreignHostModuleView = View(fragment.binding.parent.context).apply {
            visibility = View.VISIBLE
            alpha = 1f
        }
        fragment.binding.parent.addView(foreignHostModuleView, FrameLayout.LayoutParams(-1, -1))
        bridge.shouldHoldNativeWhileLoading = { true }
        song.publish(Any(), CurrentSongDetails(2))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)

        // Lookup exhausted releases native fallback while keeping foreign host view suppressed.
        bridge.onLookupExhausted(2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)

        // Late ready document takes over display and suppresses both again.
        bridge.onDocumentReady(2, xml.replace("hello", "late ready two"))
        await { bridge.ownsDisplay(fragment) }
        assertEquals(View.GONE, fragment.binding.native.visibility)
        assertEquals(View.GONE, foreignHostModuleView.visibility)
    }

    @Test fun onInstalledReconcilesStaleCurrentSongImmediatelyWithoutDeferring() = fixture { bridge, song, fragment ->
        var liveSongId = 2L
        bridge.fragmentSongId = { liveSongId }
        bridge.reconcileSong = {
            if (song.current()?.details?.appleMusicId != liveSongId) {
                song.publish(Any(), CurrentSongDetails(liveSongId))
            }
            song.current()?.details?.appleMusicId
        }
        bridge.onInstalled(fragment, 2, fragment.pointer, xml.replace("hello", "song two"))
        await { bridge.ownsDisplay(fragment) }
        assertEquals(2L, song.current()?.details?.appleMusicId)
    }

    private fun deliver(bridge: PluginLyricKtBridge, fragment: Fragment) = bridge.onInstalled(fragment, 1, fragment.pointer, xml)
    private fun await(condition: () -> Boolean) {
        repeat(400) { shadowOf(Looper.getMainLooper()).idle(); if (condition()) return; Thread.sleep(5) }
        fail("Bridge did not reach the expected display state")
    }
    @Test fun host1635KeepsListenerAndCoalescesTransientLyrics() = fixture(true) { bridge, _, fragment ->
        fun guarded(native: View): Boolean {
            val session = dev.amenhancer.module.hook.AppleMusicLyricsComponentTarget.Session(native)
            val draw = session.javaClass.getDeclaredMethod("sampleAndDraw")
            val callback = TestPluginContext.current.callbacks.getValue(draw)
            val call = PluginCall(draw, session, emptyArray(), null, null)
            callback.before(call)
            callback.after(call)
            return call.isOutcomeChanged
        }
        assertFalse(guarded(fragment.binding.native))
        val original = fragment.binding.native.listeners.single()
        bridge.onDocumentReady(1, xml)
        await { bridge.ownsDisplay(fragment) }
        assertTrue(guarded(fragment.binding.native))
        assertFalse(guarded(View(fragment.binding.native.context)))
        val job = bridge.javaClass.getDeclaredField("warmJob").apply { isAccessible = true }
        val initial = job.get(bridge)
        assertNotNull(initial)
        assertSame(original, fragment.binding.native.listeners.single())
        val alternate = xml.replace("hello", "alternate")
        bridge.onDocumentReady(1, alternate)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(900))
        bridge.onDocumentReady(1, xml)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1400))
        assertSame(initial, job.get(bridge))
        bridge.onDocumentReady(1, alternate)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1400))
        assertNotSame(initial, job.get(bridge))
        bridge.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(original, fragment.binding.native.listeners.single())
    }

    private fun fixture(host1635: Boolean = false, test: (PluginLyricKtBridge, CurrentSongIdentityCache, Fragment) -> Unit) {
        TestPluginContext.attach()
        val runtime = TestPluginContext.current
        val names = contract().toString()
        val wrapper = object : PluginContext by runtime {
            override fun getHostVersionCode() = if (host1635) 1635L else 1626L
            override fun getHostVersionName() = if (host1635) "7.1.0" else "7.0.3"
            override fun openAsset(path: String) = if (path.startsWith("lyrickt/")) names.byteInputStream() else runtime.openAsset(path)
        }
        PluginLifetime::class.java.getDeclaredField("context").apply { isAccessible = true }.set(null, wrapper)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val fragment = Fragment(activity)
        activity.setContentView(fragment.binding.parent)
        val song = CurrentSongIdentityCache().apply { publish(Any(), CurrentSongDetails(1)) }
        val bridge = PluginLyricKtBridge(song, TargetConfigClient(activity.getPreferences(0)))
        try {
            assertTrue(bridge.install())
            val create = method(Fragment::class.java, "create")
            val call = PluginCall(create, fragment, emptyArray(), fragment.create(), null)
            runtime.callbacks.getValue(create).before(call)
            runtime.callbacks.getValue(create).after(call)
            test(bridge, song, fragment)
        } finally { bridge.close(); shadowOf(Looper.getMainLooper()).idle(); controller.close(); runtime.close() }
    }
}
