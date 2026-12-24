package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.apple.android.music.player.fragment.PlayerLyricsViewFragment
import com.apple.android.music.player.viewmodel.PlayerLyricsViewModel
import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.plugin.api.PluginCall
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class NativeLyricsAuxiliaryControlsTest {
    @Test fun clockReadsSelectionWithoutLookingUpDocuments() {
        val page = PlayerLyricsViewFragment()
        var lookups = 0
        NativeLyricsAuxiliaryControls.pageDocument = { lookups++; ttml() }
        try {
            repeat(10) {
                val state = requireNotNull(NativeLyricsAuxiliaryControls.selectionState(page))
                state.selected(true)
                state.selected(false)
            }
            assertEquals(0, lookups)
        } finally { NativeLyricsAuxiliaryControls.pageDocument = null }
    }

    @Test fun finalHostDocumentSuppliesAuxiliaryTracksWhenNativePointerHasNoLyrics() {
        val page = PlayerLyricsViewFragment()
        NativeLyricsAuxiliaryControls.pageDocument = { if (it === page) ttml() else null }
        try {
            val state = requireNotNull(NativeLyricsAuxiliaryControls.state(page, nativeMenu = true))
            assertTrue(state.available(true))
            assertTrue(state.available(false))
            page.o1.choose(true, false)
            assertFalse(state.selected(true))
        } finally { NativeLyricsAuxiliaryControls.pageDocument = null }
    }
    @org.junit.Before fun attach() {
        TestPluginContext.attach(); ja.i0.pronunciationWrites = 0; ja.i0.translationWrites = 0
    }
    @org.junit.After fun close() { NativeLyricsSourceMenu.cleanupPluginRows(); TestPluginContext.current.close(); ja.i0.model = null }
    private fun ttml(pron: String = "boku", trans: String = "我") =
        "<tt><head><metadata><transliterations><transliteration><text for=\"a\">$pron</text></transliteration></transliterations><translations><translation><text for=\"a\">$trans</text></translation></translations></metadata></head><body><div><p itunes:key=\"a\">僕</p></div></body></tt>"
    @Test fun actualTtmlAuxiliariesEnableAvailabilityAndReplaySelectedValuesWithoutChangingPreferences() {
        val model = PlayerLyricsViewModel()
        var pronShown = false; var transShown = false
        model.pronunciation.observer = java.util.function.Consumer { pronShown = it }
        model.translation.observer = java.util.function.Consumer { transShown = it }
        val state = NativeLyricsAuxiliaryControls.State(model, NativeSubtitleLookup(ttml()))
        state.synchronize()
        assertTrue(state.available(true)); assertTrue(state.available(false))
        assertTrue(pronShown); assertTrue(transShown)
        assertEquals(0, ja.i0.pronunciationWrites); assertEquals(0, ja.i0.translationWrites)
    }
    @Test fun explicitHideSurvivesAuxiliaryAvailabilityRepair() {
        val model = PlayerLyricsViewModel(); model.choose(true, false); model.choose(false, false)
        val state = NativeLyricsAuxiliaryControls.State(model, NativeSubtitleLookup(ttml()))
        state.synchronize()
        assertTrue(state.available(true)); assertTrue(state.available(false))
        assertFalse(state.selected(true)); assertFalse(state.selected(false))
    }
    @Test fun emptyAndWhitespaceTracksNeverInventAvailableSubtitles() {
        val model = PlayerLyricsViewModel()
        val state = NativeLyricsAuxiliaryControls.State(model, NativeSubtitleLookup(ttml("&#x20;", "&nbsp;")))
        state.synchronize()
        assertFalse(state.available(true)); assertFalse(state.available(false))
        assertEquals(0, model.pronunciation.events); assertEquals(0, model.translation.events)
    }
    @Test fun nativeRecognizedTrackRemainsAvailableWhenRawLookupDoesNotDescribeIt() {
        val model = PlayerLyricsViewModel(); model.pronunciationAvailable.setValue(true)
        val state = NativeLyricsAuxiliaryControls.State(model, NativeSubtitleLookup(ttml("", "")))
        state.synchronize()
        assertTrue(state.available(true)); assertFalse(state.available(false))
    }
    @Test fun f2AfterHookRepairsNativeAvailabilityOnAnOriginalUnmarkedDocument() {
        val page = PlayerLyricsViewFragment()
        NativeLyricsPronunciationSubtitle.remember(page.h1, ttml())
        assertTrue(NativeLyricsPronunciationSubtitle.isManagedLine(page.h1))
        NativeLyricsAuxiliaryControls.install(javaClass.classLoader!!)
        val method = page.javaClass.getDeclaredMethod("F2", page.h1.javaClass)
        val hook = requireNotNull(TestPluginContext.current.callbacks[method])
        val call = PluginCall(method, page, arrayOf(page.h1), null, null)
        hook.before(call); page.F2(page.h1); hook.after(call)
        assertEquals(true, page.o1.translationAvailable.getValue())
        assertEquals(true, page.o1.pronunciationAvailable.getValue())
    }
    @Test fun adapterCreationPredicatesUseActualTrackAndSelectionBeforeF2Replay() {
        val page = PlayerLyricsViewFragment()
        val pointer = com.apple.android.music.ttml.javanative.model.SongInfo.SongInfoPtr()
        NativeLyricsPronunciationSubtitle.remember(pointer, ttml())
        NativeLyricsAuxiliaryControls.install(javaClass.classLoader!!)
        fun selected(name: String): Boolean {
            val method = page.javaClass.getDeclaredMethod(name, pointer.javaClass)
            val callback = requireNotNull(TestPluginContext.current.callbacks[method])
            val call = PluginCall(method, page, arrayOf(pointer), false, null)
            callback.before(call); callback.after(call)
            return call.result == true
        }
        assertTrue(selected("t2")); assertTrue(selected("u2"))
        page.o1.choose(false, false)
        assertFalse(selected("u2")); assertTrue(selected("t2"))
        NativeLyricsPronunciationSubtitle.remember(pointer, ttml("", ""))
        assertFalse(selected("t2")); assertFalse(selected("u2"))
    }
    @Test fun clearedSongNeverReplaysAvailabilityFromPreviousDocument() {
        val page = PlayerLyricsViewFragment()
        NativeLyricsPronunciationSubtitle.remember(page.h1, ttml())
        NativeLyricsAuxiliaryControls.install(javaClass.classLoader!!)
        for (name in listOf("F2", "t2", "u2")) {
            val method = page.javaClass.getDeclaredMethod(name, page.h1.javaClass)
            val callback = requireNotNull(TestPluginContext.current.callbacks[method])
            val call = PluginCall(method, page, arrayOf(null), false, null)
            callback.before(call); callback.after(call)
            assertEquals(false, call.result)
        }
        assertEquals(false, page.o1.pronunciationAvailable.getValue())
        assertEquals(false, page.o1.translationAvailable.getValue())
        assertEquals(0, page.o1.pronunciation.events)
        assertEquals(0, page.o1.translation.events)
    }
    @Test fun firstPopupGetsAllFourRowsWithoutEarlierAnchorRegistrationAndAllOverloadsAreCovered() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val resources = object : Resources(activity.assets, activity.resources.displayMetrics, activity.resources.configuration) {
            override fun getIdentifier(name: String?, type: String?, pkg: String?): Int = when (name) {
                "translations_button" -> 100
                "translations_popup_menu" -> 101
                else -> 0
            }
        }
        val context = object : ContextWrapper(activity) { override fun getResources() = resources }
        val menu = LinearLayout(context).apply { id = 101; orientation = LinearLayout.VERTICAL }
        repeat(2) { menu.addView(TextView(context).apply { text = if (it == 0) "显示发音" else "显示翻译" }) }
        val popup = PopupWindow(menu)
        val button = View(context).apply { id = 100 }
        var openedSettingsCount = 0
        NativeLyricsSourceMenu.installPopupHooks({ 123L }, { openedSettingsCount++ })
        val methods = TestPluginContext.current.callbacks.keys.filter { it.name == "showAsDropDown" }
        assertEquals(setOf(1, 3, 4), methods.map { it.parameterCount }.toSet())
        for (method in methods) {
            val args: Array<Any?> = when (method.parameterCount) {
                1 -> arrayOf(button)
                3 -> arrayOf(button, 0, 0)
                else -> arrayOf(button, 0, 0, 0)
            }
            val hook = requireNotNull(TestPluginContext.current.callbacks[method])
            val call = PluginCall(method, popup, args, null, null)
            hook.before(call)
            if (method.parameterCount == 1) {
                val first = menu.getChildAt(0)
                val nested = methods.single { it.parameterCount == 4 }
                val inner = requireNotNull(TestPluginContext.current.callbacks[nested])
                val delegated = PluginCall(nested, popup, arrayOf(button, 0, 0, 0), null, null)
                inner.before(delegated)
                inner.after(delegated)
                org.junit.Assert.assertSame(first, menu.getChildAt(0))
            }
            val lateHostRow = TextView(context).apply {
                text = "歌词菜单"
                tag = Any()
            }
            menu.addView(lateHostRow)
            hook.after(call)
            assertEquals(6, menu.childCount)
            assertEquals(View.VISIBLE, menu.getChildAt(0).visibility)
            assertEquals(View.VISIBLE, menu.getChildAt(1).visibility)
            for (hiddenIndex in 2..5) {
                assertEquals(View.GONE, menu.getChildAt(hiddenIndex).visibility)
            }
            val splitRow = menu.getChildAt(1) as LinearLayout
            val moreButton = splitRow.getChildAt(0) as TextView
            val settingsButton = splitRow.getChildAt(1) as TextView
            assertEquals("更多", moreButton.text.toString())
            assertEquals("插件设置", settingsButton.text.toString())
            moreButton.performClick()
            assertEquals("收起", moreButton.text.toString())
            for (shownIndex in 2..5) {
                assertEquals(View.VISIBLE, menu.getChildAt(shownIndex).visibility)
            }
            assertSame(lateHostRow, menu.getChildAt(5))
            moreButton.performClick()
            assertEquals("更多", moreButton.text.toString())
            for (hiddenIndex in 2..5) {
                assertEquals(View.GONE, menu.getChildAt(hiddenIndex).visibility)
            }
            settingsButton.performClick()
            menu.removeView(lateHostRow)
        }
        assertEquals(methods.size, openedSettingsCount)
    }
    @Test fun ownedControlsToggleNativePersistedSelectionAndKeepPopupWidthAndCleanup() {
        val app = RuntimeEnvironment.getApplication(); val page = PlayerLyricsViewFragment()
        ja.i0.model = page.o1
        NativeLyricsPronunciationSubtitle.remember(page.h1, ttml())
        val menu = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
        val originals = List(2) { TextView(app).apply { text = "native$it" }.also(menu::addView) }
        repeat(2) { menu.addView(NativeLyricsMenuRowLayout(app, "source$it")) }
        val popup = PopupWindow(menu)
        NativeLyricsAuxiliaryControls.synchronize(page)
        repeat(3) { NativeLyricsAuxiliaryControls.extendMenu(page, menu, popup, { 123L }) }
        assertEquals(4, menu.childCount)
        menu.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertTrue("replacing native rows must not collapse intrinsic popup width", menu.measuredWidth > 0)
        menu.getChildAt(0).performClick()
        assertEquals(1, ja.i0.pronunciationWrites)
        assertEquals(false, page.o1.pronunciation.getValue())
        menu.getChildAt(1).performClick()
        assertEquals(1, ja.i0.translationWrites)
        assertEquals(false, page.o1.translation.getValue())
        NativeLyricsAuxiliaryControls.restoreMenu(menu)
        assertEquals(4, menu.childCount)
        originals.forEachIndexed { index, view -> assertSame(view, menu.getChildAt(index)) }
    }
    @Test fun nativeOnlyPopupStillSavesExplicitHideWithoutInventingAvailableTracks() {
        val app=RuntimeEnvironment.getApplication();val page=PlayerLyricsViewFragment()
        ja.i0.model=page.o1
        page.o1.pronunciationAvailable.setValue(true)
        val menu=LinearLayout(app)
        repeat(2) { menu.addView(TextView(app)) }
        NativeLyricsAuxiliaryControls.extendMenu(page,menu,PopupWindow(menu),{123L})
        assertTrue(menu.getChildAt(0).isEnabled)
        assertEquals(View.VISIBLE, menu.getChildAt(0).visibility)
        assertFalse(menu.getChildAt(1).isEnabled)
        assertEquals(View.GONE, menu.getChildAt(1).visibility)
        assertEquals(0.34f, menu.getChildAt(1).alpha, 0.01f)
        menu.getChildAt(0).performClick()
        assertFalse(page.o1.pronunciation.getValue() as Boolean)
        assertEquals(false,NativeLyricsEmphasisVisibility.saved(app))
        NativeLyricsAuxiliaryControls.restoreMenu(menu)
    }

    @Test fun glassPopupHidesUnavailableAuxiliariesOnExpandAndKeepsDimmedDisabledEmphasis() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val resources = object : Resources(activity.assets, activity.resources.displayMetrics, activity.resources.configuration) {
            override fun getIdentifier(name: String?, type: String?, pkg: String?): Int = when (name) {
                "translations_button" -> 100
                "translations_popup_menu" -> 101
                else -> 0
            }
        }
        val context = object : ContextWrapper(activity) { override fun getResources() = resources }
        val page = PlayerLyricsViewFragment()
        ja.i0.model = page.o1
        page.o1.pronunciationAvailable.setValue(true)
        val menu = LinearLayout(context).apply { id = 101; orientation = LinearLayout.VERTICAL }
        repeat(2) { menu.addView(TextView(context).apply { text = if (it == 0) "显示发音" else "显示翻译" }) }
        val popup = PopupWindow(menu)
        val button = View(context).apply { id = 100 }
        NativeLyricsSourceMenu.registerAnchor(button)
        NativeLyricsSourceMenu.registerPage(button, page)
        NativeLyricsSourceMenu.installPopupHooks({ 123L }, {})
        val method = TestPluginContext.current.callbacks.keys.first { it.name == "showAsDropDown" && it.parameterCount == 1 }
        val hook = requireNotNull(TestPluginContext.current.callbacks[method])
        val call = PluginCall(method, popup, arrayOf(button), null, null)
        hook.before(call); hook.after(call)

        val splitRow = menu.getChildAt(1) as LinearLayout
        val moreBtn = splitRow.getChildAt(0) as TextView
        moreBtn.performClick()

        val pronRow = menu.findViewWithTag<View>(NativeLyricsAuxiliaryControls.PRONUNCIATION)
        val transRow = menu.findViewWithTag<View>(NativeLyricsAuxiliaryControls.TRANSLATION)
        val emphasisRow = menu.findViewWithTag<View>("tcrrry_lyrics_emphasis_row")
        assertEquals(View.VISIBLE, pronRow.visibility)
        assertEquals(View.GONE, transRow.visibility)
        assertFalse(transRow.isEnabled)
        assertEquals(View.VISIBLE, emphasisRow.visibility)
        assertFalse(emphasisRow.isEnabled)
        assertTrue("Disabled emphasis row should stay dimmed", emphasisRow.alpha < 0.5f)
    }
    @Test fun mutableAddressWrapperResetDoesNotLoseRememberedSubtitlesOrDocumentFallback() {
        class AddressPtr(var address: Long) {
            override fun hashCode(): Int = (address xor (address ushr 32)).toInt()
            override fun equals(other: Any?): Boolean = other is AddressPtr && other.address == address
        }
        val ptr = AddressPtr(0x1234L)
        NativeLyricsPronunciationSubtitle.rememberForSong(777L, ptr, ttml())
        assertTrue(NativeLyricsPronunciationSubtitle.isManaged(ptr))
        ptr.address = 0L
        assertTrue(NativeLyricsPronunciationSubtitle.isManaged(ptr))
        assertNotNull(NativeLyricsPronunciationSubtitle.subtitleLookup(ptr))

        val cloneSameAddress = AddressPtr(0x1234L)
        val ptrBeforeZero = AddressPtr(0x5555L)
        NativeLyricsPronunciationSubtitle.rememberForSong(778L, ptrBeforeZero, ttml())
        assertTrue(NativeLyricsPronunciationSubtitle.isManaged(AddressPtr(0x5555L)))
        NativeLyricsPronunciationSubtitle.clearCachedSong(778L)

        NativeLyricsAuxiliaryControls.documentFallback = { p -> if (p === pageFallbackToken()) ttml() else null }
        try {
            val page = PlayerLyricsViewFragment()
            val fresh = AddressPtr(0x9999L)
            val origToken = pageFallbackToken
            pageFallbackToken = fresh
            val resolved = NativeLyricsAuxiliaryControls.state(page, pointerOverride = fresh)
            pageFallbackToken = origToken
            assertNotNull(resolved)
            assertTrue(resolved!!.available(true))
            assertTrue(resolved.available(false))
        } finally {
            NativeLyricsAuxiliaryControls.documentFallback = null
        }
    }

    @Test fun host1629ResolvesUpdatedAuxiliaryPredicatesSetterAndAdapterField() {
        assertEquals("h7c", NativeLyricsAuxiliaryControls.setterClassName(host1629 = true))
        assertEquals("j0", NativeLyricsAuxiliaryControls.adapterFieldName(host1629 = true))
        assertEquals(listOf("r2" to true, "s2" to false), NativeLyricsAuxiliaryControls.predicateMethodNames(host1629 = true))
        assertEquals("G2", NativeLyricsAuxiliaryControls.availabilityEvaluatorName(host1629 = true))

        assertEquals("ja.i0", NativeLyricsAuxiliaryControls.setterClassName(host1629 = false))
        assertEquals("p0", NativeLyricsAuxiliaryControls.adapterFieldName(host1629 = false))
        assertEquals(listOf("t2" to true, "u2" to false), NativeLyricsAuxiliaryControls.predicateMethodNames(host1629 = false))
        assertEquals("F2", NativeLyricsAuxiliaryControls.availabilityEvaluatorName(host1629 = false))
    }

    @Test fun maxMenuHeightCapsStrictlyToBelowSpaceWhenSufficientBelowRoomExists() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val metrics = activity.resources.displayMetrics
        val density = metrics.density
        val root = android.widget.FrameLayout(activity)
        val anchor = object : View(activity) {
            override fun getLocationOnScreen(outLocation: IntArray) {
                outLocation[0] = (16 * density).toInt()
                outLocation[1] = (metrics.heightPixels * 0.65f).toInt()
            }
        }
        anchor.layout(0, 0, (40 * density).toInt(), (40 * density).toInt())
        root.addView(anchor)
        activity.setContentView(root)

        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val expectedMax = (metrics.heightPixels - loc[1] - anchor.height - (12 * density).toInt()).coerceAtLeast(0)
        val computed = NativeLyricsSourceMenu.computeMaxMenuHeightPx(activity, anchor, preferBelow = true)
        assertTrue("Expected downward cap <= $expectedMax, got $computed", computed <= expectedMax)
        assertEquals(expectedMax, computed)
    }

    @Test fun popupPlacesListenChatDirectlyAsRowTwoBeforeSplitMoreSettingsRow() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val resources = object : Resources(activity.assets, activity.resources.displayMetrics, activity.resources.configuration) {
            override fun getIdentifier(name: String?, type: String?, pkg: String?): Int = when (name) {
                "translations_button" -> 100
                "translations_popup_menu" -> 101
                else -> 0
            }
        }
        val context = object : ContextWrapper(activity) { override fun getResources() = resources }
        com.tcrrry.lyrics.listentogether.ListenTogetherManager.attach(TestPluginContext.current, playbackSupported = false)
        try {
            com.tcrrry.lyrics.listentogether.ListenTogetherManager.processServerMessageForTest(
                org.json.JSONObject()
                    .put("type", "welcome")
                    .put("role", "guest")
                    .put("selfId", "m2")
                    .put("code", "123456")
                    .put("token", "t1234567890123456789012345678901234567890123")
                    .put("epoch", 0)
                    .put("shared", false)
                    .put("online", 2)
                    .put("hostOnline", true),
            )
            val menu = LinearLayout(context).apply { id = 101; orientation = LinearLayout.VERTICAL }
            repeat(2) { menu.addView(TextView(context).apply { text = if (it == 0) "显示发音" else "显示翻译" }) }
            val popup = PopupWindow(menu)
            val button = View(context).apply { id = 100 }
            NativeLyricsSourceMenu.installPopupHooks({ 123L }, {})
            val method = TestPluginContext.current.callbacks.keys.first { it.name == "showAsDropDown" && it.parameterCount == 1 }
            val hook = requireNotNull(TestPluginContext.current.callbacks[method])
            val call = PluginCall(method, popup, arrayOf(button), null, null)
            hook.before(call); hook.after(call)

            assertEquals(6, menu.childCount)
            assertEquals("tcrrry_native_lyrics_source_row", menu.getChildAt(0).tag)
            assertEquals("tcrrry_listen_chat_row", menu.getChildAt(1).tag)
            assertEquals("tcrrry_lyrics_split_actions_row", menu.getChildAt(2).tag)
            assertEquals(View.VISIBLE, menu.getChildAt(0).visibility)
            assertEquals(View.VISIBLE, menu.getChildAt(1).visibility)
            assertEquals(View.VISIBLE, menu.getChildAt(2).visibility)
            for (hiddenIndex in 3..5) {
                assertEquals(View.GONE, menu.getChildAt(hiddenIndex).visibility)
            }
            val splitRow = menu.getChildAt(2) as LinearLayout
            val moreBtn = splitRow.getChildAt(0) as TextView
            moreBtn.performClick()
            assertEquals("收起", moreBtn.text.toString())
            assertEquals(View.VISIBLE, menu.getChildAt(1).visibility)
            for (shownIndex in 3..5) {
                assertEquals(View.VISIBLE, menu.getChildAt(shownIndex).visibility)
            }
        } finally {
            com.tcrrry.lyrics.listentogether.ListenTogetherManager.close()
        }
    }

    @Test fun popupWrapsMenuInRoundedGlassContainerAndRestoresOnDismiss() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val resources = object : Resources(activity.assets, activity.resources.displayMetrics, activity.resources.configuration) {
            override fun getIdentifier(name: String?, type: String?, pkg: String?): Int = when (name) {
                "translations_button" -> 100
                "translations_popup_menu" -> 101
                else -> 0
            }
        }
        val context = object : ContextWrapper(activity) { override fun getResources() = resources }
        val menu = LinearLayout(context).apply { id = 101; orientation = LinearLayout.VERTICAL }
        repeat(2) { menu.addView(TextView(context).apply { text = if (it == 0) "显示发音" else "显示翻译" }) }
        val originalPopupBg = android.graphics.drawable.ColorDrawable(android.graphics.Color.DKGRAY)
        val popup = PopupWindow(menu).apply {
            setBackgroundDrawable(originalPopupBg)
            animationStyle = 42
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val originalPopupWidth = popup.width
        val button = View(context).apply { id = 100 }
        NativeLyricsSourceMenu.installPopupHooks({ 123L }, {})
        val method = TestPluginContext.current.callbacks.keys.first { it.name == "showAsDropDown" && it.parameterCount == 1 }
        val showHook = requireNotNull(TestPluginContext.current.callbacks[method])
        val showCall = PluginCall(method, popup, arrayOf(button), null, null)
        showHook.before(showCall); showHook.after(showCall)

        val container = popup.contentView as? NativeLyricsSourceMenu.GlassMenuPopupContainer
        assertNotNull("Expected GlassMenuPopupContainer wrapping menu", container)
        assertEquals(NativeLyricsSourceMenu.fixedMenuWidthPx(context), popup.width)
        assertTrue(container!!.card.clipToOutline)
        assertTrue("Expected explicit measured pixel popup height, got ${popup.height}", popup.height > 0)
        assertEquals(0, popup.animationStyle)
        assertEquals(android.graphics.Color.TRANSPARENT, (popup.background as? android.graphics.drawable.ColorDrawable)?.color)

        val dismissMethod = PopupWindow::class.java.getDeclaredMethod("dismiss")
        val dismissHook = requireNotNull(TestPluginContext.current.callbacks[dismissMethod])
        val dismissCall = PluginCall(dismissMethod, popup, emptyArray(), null, null)
        dismissHook.before(dismissCall); dismissHook.after(dismissCall)

        assertSame(menu, popup.contentView)
        assertSame(originalPopupBg, popup.background)
        assertEquals(42, popup.animationStyle)
        assertEquals(originalPopupWidth, popup.width)
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, popup.height)
    }

    @Test fun resolveMenuPlacementOpensAboveInLandscapeWhenAnchorNearBottom() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val metrics = DisplayMetrics().apply {
            setTo(activity.resources.displayMetrics)
            widthPixels = 2560
            heightPixels = 1351
            density = 2f
        }
        val config = Configuration(activity.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
        }
        val landscapeResources = object : Resources(activity.assets, metrics, config) {
            override fun getDisplayMetrics(): DisplayMetrics = metrics
            override fun getConfiguration(): Configuration = config
        }
        val landscapeCtx = object : ContextWrapper(activity) {
            override fun getResources(): Resources = landscapeResources
        }
        val anchor = object : View(landscapeCtx) {
            override fun getLocationOnScreen(outLocation: IntArray) {
                outLocation[0] = 360
                outLocation[1] = 1200
            }

            override fun getWindowVisibleDisplayFrame(outRect: Rect) {
                outRect.set(0, 0, 2560, 1351)
            }
        }
        anchor.layout(0, 0, 80, 80)

        val placement = NativeLyricsSourceMenu.resolveMenuPlacement(
            context = landscapeCtx,
            anchor = anchor,
            collapsedHeightPx = 180,
        )
        assertTrue("Expected bottom-edge landscape anchor to open above", placement.openAbove)
        assertTrue("Expected comfortable above height >= 400px, got ${placement.maxHeightPx}", placement.maxHeightPx >= 400)
        assertTrue("Expected max height capped within aboveSpace <= 1160px, got ${placement.maxHeightPx}", placement.maxHeightPx <= 1160)
    }

    @Test fun resolveMenuPlacementStaysBelowInPortraitWhenSpaceComfortable() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val anchor = object : View(activity) {
            override fun getLocationOnScreen(outLocation: IntArray) {
                outLocation[0] = 16
                outLocation[1] = 260
            }
        }
        anchor.layout(0, 0, 40, 40)

        val placement = NativeLyricsSourceMenu.resolveMenuPlacement(
            context = activity,
            anchor = anchor,
            collapsedHeightPx = 92,
        )
        assertFalse("Expected portrait anchor with comfortable below room to stay below", placement.openAbove)
        assertEquals(158, placement.maxHeightPx)
    }

    @Test fun stateReusesCachedLookupForIdenticalPageDocumentAndInvalidatesOnChange() {
        val page = PlayerLyricsViewFragment()
        var activeDoc = ttml(pron = "yozora", trans = "夜空")
        NativeLyricsAuxiliaryControls.pageDocument = { if (it === page) activeDoc else null }
        try {
            val first = requireNotNull(NativeLyricsAuxiliaryControls.state(page, nativeMenu = true))
            val second = requireNotNull(NativeLyricsAuxiliaryControls.state(page, nativeMenu = true))
            assertSame(first.lookup, second.lookup)

            activeDoc = ttml(pron = "hoshizora", trans = "星空")
            val updated = requireNotNull(NativeLyricsAuxiliaryControls.state(page, nativeMenu = true))
            assertNotSame(first.lookup, updated.lookup)
            assertEquals("星空", updated.lookup.forOriginal("僕")?.translation)
        } finally {
            NativeLyricsAuxiliaryControls.pageDocument = null
        }
    }
}
private var pageFallbackToken: Any? = null
private fun pageFallbackToken(): Any? = pageFallbackToken
