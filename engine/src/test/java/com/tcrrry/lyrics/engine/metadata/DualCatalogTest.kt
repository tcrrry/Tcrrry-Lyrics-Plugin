package com.tcrrry.lyrics.engine.metadata

import android.widget.TextView
import dev.amenhancer.plugin.api.*
import io.github.proify.lyricon.amprovider.xposed.*
import java.lang.reflect.Proxy
import java.lang.reflect.Method
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DualCatalogTest {
    @Test fun playerReportsFullLabelWidthToNativeMarqueeAndRestoresDefaults() {
        val v = TextView(RuntimeEnvironment.getApplication())
        v.layout(0, 0, 490, 75)
        v.ellipsize = android.text.TextUtils.TruncateAt.END
        v.marqueeRepeatLimit = 1
        v.isHorizontalFadingEdgeEnabled = false
        val scrolling = v.isHorizontallyScrollable
        val raw = "Rainbow"
        val label = "Rainbow · 彩虹".repeat(100)
        val marquee = MediaTitleTranslationHook.NativeMarquee(v)
        marquee.applyTo(v)
        val method = MediaTitleTranslationHook.Decoration(null, raw, label, true, marquee)
        val text = method.getTransformation(raw, v) as android.text.Spanned
        assertEquals(raw, text.toString())
        val span = text.getSpans(0, raw.length, MediaTitleTranslationHook.RegionSpan::class.java).single()
        assertTrue(span.getSize(v.paint, raw, 0, raw.length, null) > 490)
        assertTrue(v.isSelected && v.isHorizontalFadingEdgeEnabled && v.isHorizontallyScrollable)
        assertEquals(android.text.TextUtils.TruncateAt.MARQUEE, v.ellipsize)
        assertEquals(-1, v.marqueeRepeatLimit)
        marquee.restore(v)
        assertEquals(android.text.TextUtils.TruncateAt.END, v.ellipsize)
        assertEquals(1, v.marqueeRepeatLimit)
        assertFalse(v.isSelected || v.isHorizontalFadingEdgeEnabled)
        assertEquals(scrolling, v.isHorizontallyScrollable)
    }

    @Test fun independentChineseNameAndDeduplication() {
        assertEquals("浜野はるき · 滨野春希", RegionalNames.additions("Haruki Hamano", "浜野はるき", "滨野春希"))
        assertEquals("浜野はるき", RegionalNames.additions("Haruki Hamano", "浜野はるき", null))
        assertEquals("浜野はるき", RegionalNames.additions("滨野春希", "浜野はるき", "滨野春希"))
        assertEquals("滨野春希", RegionalNames.additions("浜野はるき", "滨野春希", "滨野春希"))
        assertEquals("彩虹", RegionalNames.additions("Rainbow", "rainbow", "彩虹"))
        assertEquals("", RegionalNames.additions("Rainbow", "rainbow", "レインボー"))
    }

    @Test fun titleOnlyAlbumCanShowTranslationWhenRegionsAgree() {
        val song = "Memories"
        assertEquals("", RegionalNames.additions(song, song, null))
        assertEquals("回忆", RegionalNames.additions(song, song, MediaMetadataTranslationPolicy.localTitle(song)))
        assertEquals("闭上双眼", MediaMetadataTranslationPolicy.localTitle("瞳をとじて"))
    }

    @Test fun optionalParenthesesKeepSpacing() {
        assertEquals(" (爱缪)", RegionalNames.suffix("爱缪", true))
        assertEquals("  爱缪", RegionalNames.suffix("爱缪", false))
        assertEquals("", RegionalNames.suffix("", false))
    }
    @Test fun profilePairsAndDuplicateSuppression() {
        val pair = DualCatalog.Credit("大陆歌名", "大陆歌手", "原歌名", "原歌手")
        assertEquals("原歌手", RegionalNames.companion(1, pair, false))
        assertEquals("原歌名", RegionalNames.companion(1, pair, true))
        for (profile in listOf(0, 2, 3, 4, 5, 6)) {
            assertEquals("大陆歌名", RegionalNames.companion(profile, pair, true))
            assertEquals("大陆歌手", RegionalNames.companion(profile, pair, false))
        }
        assertNull(RegionalNames.different("ＡＹＡＮＥ", "ayane"))
        assertNull(RegionalNames.different("Soala", "Soala"))
        assertEquals("浜野はるき", RegionalNames.different("Haruki Hamano", "浜野はるき"))
        assertEquals("爱缪", MediaMetadataTranslationPolicy.extractSubtitleSegment("爱缪", true)?.core)
        assertEquals("白雪姫", RegionalNames.different("白雪公主", "白雪姫"))
    }
    @Test fun rebindKeepsOriginalAndDoesNotDecorateUnrelatedText() {
        val v = TextView(RuntimeEnvironment.getApplication())
        v.text = "歌手"
        val original = v.transformationMethod
        val decoration = MediaTitleTranslationHook.Decoration(original, "歌手", "歌手 (Artist)")
        v.transformationMethod = decoration
        repeat(4) {
            v.text = "歌手"
            assertEquals("歌手", v.text.toString())
            val result = v.transformationMethod.getTransformation(v.text, v) as android.text.Spanned
            assertEquals(v.text.length, result.length)
            assertEquals("歌手 (Artist)", result.getSpans(0, result.length, MediaTitleTranslationHook.RegionSpan::class.java).single().label.toString())
        }
        v.text = "Another"
        assertEquals("Another", decoration.getTransformation(v.text, v).toString())
        v.transformationMethod = original
        assertEquals("Another", v.text.toString())
    }

    @Test fun customTextViewCanSliceRawWithEveryDisplayedLineOffset() {
        val v = TextView(RuntimeEnvironment.getApplication())
        val raw = "12345678901"
        val label = "12345678901 (1234567)"
        assertEquals(21, label.length)
        v.layout(0, 0, 90, 60)
        val method = MediaTitleTranslationHook.Decoration(null, raw, label)
        repeat(50) {
            val text = method.getTransformation(raw, v) as android.text.Spanned
            val layout = android.text.StaticLayout.Builder.obtain(text, 0, text.length, v.paint, 90).build()
            for (n in 0 until layout.lineCount) {
                raw.subSequence(layout.getLineStart(n), layout.getLineEnd(n))
            }
            assertEquals(11, text.length)
            assertEquals("A", method.getTransformation("A", v))
        }
        val bitmap = android.graphics.Bitmap.createBitmap(90, 60, android.graphics.Bitmap.Config.ARGB_8888)
        val span = MediaTitleTranslationHook.RegionSpan(v, label)
        assertTrue(span.getSize(v.paint, raw, 0, raw.length, null) <= 90)
        span.draw(android.graphics.Canvas(bitmap), raw, 0, raw.length, 0f, 0, 35, 60, v.paint)
    }

    @Test fun hostBindingBatchSwitchAndReuse() {
        val observed = mutableMapOf<String, Pair<Method, PluginObserver>>()
        val loader = PluginContext::class.java.classLoader
        val hooks = Proxy.newProxyInstance(loader, arrayOf(PluginHooks::class.java)) { _, _, args ->
            val method = args[0] as Method
            observed[method.name] = method to (args[1] as PluginObserver)
            PluginRegistration {}
        }
        val context = Proxy.newProxyInstance(loader, arrayOf(PluginContext::class.java)) { _, method, _ ->
            when (method.name) { "getHooks" -> hooks; "getHostVersionCode" -> 0L; else -> null }
        } as PluginContext
        val file = java.io.File(RuntimeEnvironment.getApplication().cacheDir, "rebind-" + System.nanoTime())
        val store = RegionalCreditStore(file)
        val catalog = DualCatalog(context, { true }, {}, store)
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val root = android.widget.LinearLayout(activity)
        val v = TextView(activity)
        root.addView(v)
        activity.setContentView(root)
        fun event(name: String, receiver: Any?, vararg args: Any?) {
            val (method, observer) = observed.getValue(name)
            observer.after(PluginObservation(method, receiver, args, null, null))
        }
        fun active(resolver: AppleInternalCatalogResolver) {
            event("ensureCurrentSong", AppleInAppMetadataResolutionCoordinator(resolver), "123",
                AppleInternalCatalogResolver.RequestPriority.VISIBLE)
        }
        try {
            catalog.install()
            for (selection in listOf(1, 6)) {
                val resolver = AppleInternalCatalogResolver(selection)
                active(resolver)
                event("registerPlaylistRowBinding", null, root, "123")
                repeat(2) { assertNull(catalog.get(v, false)) }
                shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                assertEquals(1, resolver.batches)
                assertEquals(if (selection == 1) 0 else 1, resolver.requested)
                val pair = catalog.get(v, false)!!
                assertEquals("title-123", pair.title)
                assertEquals(if (selection == 1) "原名-123" else "title-123", catalog.companionName(pair, true))
                assertEquals(if (selection == 1) "浜野はるき" else "artist-1", catalog.companionName(pair, false))
                if (selection == 1) {
                    event("registerPlaylistRowBinding", null, root, "125")
                    catalog.get(v, false)
                    shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    assertEquals("本地原名", catalog.get(v, false)?.originalTitle)
                    assertEquals(1, resolver.batches)
                }
                event("registerPlaylistRowBinding", null, root, "124")
                assertNull(catalog.get(v, false))
                event("clearPlaylistRowBinding", null, root)
                assertNull(catalog.get(v, false))
            }
            event("schedulePageMetadataResolution", null, root, (201..250).map { it.toString() }, "playlist")
            shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            event("registerPlaylistRowBinding", null, root, "205")
            assertTrue(catalog.ready(v))
            assertEquals("title-205", catalog.get(v, false)?.title)
            event("registerPlaylistRowBinding", null, root, "247")
            assertFalse(catalog.ready(v))
            val original = AppleInternalCatalogResolver(0)
            active(original)
            event("registerPlaylistRowBinding", null, root, "999")
            assertEquals("本地歌曲", catalog.get(v, false)?.title)
            event("rememberOriginalMetadata", null, "999", AppleInternalCatalogResolver.Alias("待定", "待定"), false)
            assertEquals("", catalog.get(v, false)?.originalTitle)
            event("rememberOriginalMetadata", null, "999", AppleInternalCatalogResolver.Alias("原曲", "浜野はるき"), true)
            assertEquals("浜野はるき", catalog.get(v, false)?.originalArtist)
        } finally { catalog.close() }
        assertTrue(store.awaitClosed())
        val restored = RegionalCreditStore(file)
        val second = DualCatalog(context, { true }, {}, restored)
        try {
            second.install()
            val until = System.nanoTime() + 5_000_000_000L
            while (second.cacheSize() == 0 && System.nanoTime() < until) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val native = AppleInternalCatalogResolver(6)
            active(native)
            event("registerPlaylistRowBinding", null, root, "123")
            assertTrue(second.ready(v))
            assertEquals("title-123", second.get(v, false)?.title)
            active(AppleInternalCatalogResolver(1))
            assertTrue(second.ready(v))
            assertEquals("原名-123", second.get(v, false)?.originalTitle)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(0, native.batches)
            val origin = AppleInternalCatalogResolver(0)
            active(origin)
            event("registerPlaylistRowBinding", null, root, "999")
            assertEquals("原曲", second.get(v, false)?.originalTitle)
            assertEquals("本地歌曲", second.get(v, false)?.title)
            assertEquals(0, origin.batches)
        } finally { second.close() }
        assertTrue(restored.awaitClosed())
    }

    @Test fun persistentCreditsSurviveCloseAndDoNotCrossModes() {
        val file = java.io.File(RuntimeEnvironment.getApplication().cacheDir, "dual-test-" + System.nanoTime())
        val key = "1-1-true:123"
        val pair = DualCatalog.Credit("大陆", "歌手", "原名", "原歌手")
        fun reopen(): RegionalCreditStore {
            val store = RegionalCreditStore(file)
            var ready = false
            store.load { ready = true }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!ready && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue(ready)
            return store
        }
        val first = RegionalCreditStore(file)
        first.put(key, pair, true)
        assertTrue(first.remember("123", MediaTextRole.SONG, "中文歌名", "netease"))
        assertTrue(first.remember("123", MediaTextRole.ARTIST, "中文歌手", "qq"))
        assertFalse(first.remember("123", MediaTextRole.SONG, "错误降级", "offline"))
        assertFalse(first.remember("123", MediaTextRole.ARTIST, "浜野はるき", "jp-artist"))
        first.put("1-6-false:123", DualCatalog.Credit("日本", "歌手甲"), false)
        first.put("1-6-false:456", DualCatalog.Credit("", ""), false)
        first.close()
        assertTrue(first.awaitClosed())
        val second = reopen()
        assertEquals(4, second.size())
        assertEquals("中文歌名", second.translation("123", MediaTextRole.SONG)?.text)
        assertEquals("中文歌手", second.translation("123", MediaTextRole.ARTIST)?.text)
        assertNull(second.translation("456", MediaTextRole.SONG))
        assertFalse(second.lyricPairs(123).any { it.first == "中文歌名" || it.second == "中文歌手" })
        assertTrue(second.lyricPairs(123).contains("原名" to "原歌手"))
        assertEquals(pair, second.get(key)?.value)
        assertEquals("日本", second.get("1-6-false:123")?.value?.title)
        assertNull(second.get("6-1-false:123"))
        second.put(key, DualCatalog.Credit("更新", ""), true)
        assertEquals("原歌手", second.get(key)?.value?.originalArtist)
        second.clear()
        second.close()
        assertTrue(second.awaitClosed())
        val last = reopen()
        assertEquals(0, last.size())
        last.close()
        assertTrue(last.awaitClosed())
    }

    @Test fun sameTitleOrArtistAloneCannotValidateARecycledRow() {
        val pair = DualCatalog.Credit("Track", "Artist", "Original", "Singer")
        assertNull(MediaTitleTranslationHook.pairedCredit(pair, "Track", "Other", true))
        assertNull(MediaTitleTranslationHook.pairedCredit(pair, "Singer", "Other", false))
        assertEquals(pair, MediaTitleTranslationHook.pairedCredit(pair, "Original", "Artist", true))
        assertEquals(pair, MediaTitleTranslationHook.pairedCredit(pair, "Singer", "Track", false))
    }

    @Test fun staleArtistIsRejectedEvenWhenTheCatalogIdWasReused() {
        val pair = DualCatalog.Credit("新曲", "几田莉拉", "Song", "幾田りら")
        assertNull(MediaTitleTranslationHook.matchingCredit(pair, "Uru", false))
        assertEquals(pair, MediaTitleTranslationHook.matchingCredit(pair, "幾田りら", false))
        assertNull(MediaTitleTranslationHook.matchingCredit(pair, "Other", true))
    }

    @Test fun bindsIdentityBeforeHostTextAndRendersAfterRowCompletion() {
        val observed = mutableMapOf<String, Pair<Method, PluginObserver>>()
        val loader = PluginContext::class.java.classLoader
        val host = object : ClassLoader(loader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                "af7" -> TestModel::class.java
                "ln3" -> PlaylistModel::class.java
                "hi3" -> AlbumModel::class.java
                "sf7" -> TestHolder::class.java
                "com.apple.android.music.mediaapi.models.MediaEntity" -> TestEntity::class.java
                else -> super.loadClass(name)
            }
        }
        val hooks = Proxy.newProxyInstance(loader, arrayOf(PluginHooks::class.java)) { _, _, args ->
            val method = args[0] as Method
            observed[method.name] = method to (args[1] as PluginObserver)
            PluginRegistration {}
        }
        val context = Proxy.newProxyInstance(loader, arrayOf(PluginContext::class.java)) { _, method, _ ->
            when (method.name) {
                "getHooks" -> hooks
                "getHostVersionCode" -> 1635L
                "getHostClassLoader" -> host
                else -> null
            }
        } as PluginContext
        val view = TextView(RuntimeEnvironment.getApplication())
        val holder = TestHolder(view)
        var id: String? = null
        val painted = mutableListOf<String>()
        val credits = mutableMapOf<String, String>()
        val early = EarlyRowBinding(context, { true }, { _, value -> id = value }, { painted.add("$id:" + view.text) },
            { songId, artist -> credits[songId] = artist })
        early.install()
        val (method, observer) = observed.getValue("t")
        repeat(100) { i ->
            val entity = TestEntity(i.toString())
            val row = if (i % 2 == 0) PlaylistModel(entity) else AlbumModel(entity)
            val call = PluginObservation(method, holder, arrayOf(row), null, null)
            observer.before(call)
            assertEquals(i.toString(), id)
            assertEquals(i, painted.size)
            view.text = "song$i"
            observer.after(call)
            assertEquals("$i:song$i", painted.last())
        }
        assertEquals(50, credits.size)
        assertEquals("MIREI", credits["1"])
        assertNull(credits["0"])
        early.close()
    }

    @Test fun lyricLookupRequiresIdBothNamesAndCompatibleVersion() {
        val previous = CatalogLyricNames.provider
        val versions = { s: String -> if (s.contains("Live")) setOf("live") else emptySet<String>() }
        try {
            CatalogLyricNames.provider = { id ->
                if (id == 15L) listOf("カサネアイ" to "Soala", "Kasaneai" to "Soala",
                    "Kasaneai Live" to "Soala") else emptyList()
            }
            assertEquals("カサネアイ" to "Soala", CatalogLyricNames.alternate(15, "Kasaneai", "Soala", versions))
            assertNull(CatalogLyricNames.alternate(16, "Kasaneai", "Soala", versions))
            assertNull(CatalogLyricNames.alternate(15, "Kasaneai", "Other", versions))
            assertNull(CatalogLyricNames.alternate(15, "Kasaneai Live", "Soala", versions))
            assertNull(CatalogLyricNames.alternate(15, "Manual", "Soala", versions))
        } finally { CatalogLyricNames.provider = previous }
    }
}
