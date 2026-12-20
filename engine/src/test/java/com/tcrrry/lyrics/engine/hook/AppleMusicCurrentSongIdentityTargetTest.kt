package com.tcrrry.lyrics.engine.hook

import android.os.SystemClock
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.plugin.TestPluginContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Field
import java.lang.reflect.Method

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AppleMusicCurrentSongIdentityTargetTest {
    @Before fun attach() { TestPluginContext.attach() }
    @After fun close() { TestPluginContext.current.close() }

    class FakeMetadata(val id: String, val title: String)
    class FakeItem(val itemId: String, val itemTitle: String) {
        fun getId(): String = itemId
        fun getTitle(): String = itemTitle
        fun getArtistName(): String = "Artist"
    }
    class FakeBrowser(private var currentMeta: FakeMetadata?) {
        fun updateMetadata(meta: FakeMetadata?) { currentMeta = meta }
        fun currentMetadata(): FakeMetadata? = currentMeta
    }
    class FakeHub {
        fun publish(meta: FakeMetadata?) {}
        fun onMediaMetadataChanged(meta: FakeMetadata?) {}
    }
    class FakeConverter {
        companion object {
            @JvmStatic fun convert(meta: FakeMetadata): FakeItem = FakeItem(meta.id, meta.title)
        }
    }
    class FakeFragment(val browser: FakeBrowser) {
        @JvmField var currentItem: FakeItem? = null
        var added = true
        var resumed = true
        fun getMediaBrowser(): FakeBrowser = browser
        fun isAdded(): Boolean = added
        fun isResumed(): Boolean = resumed
        fun isRemoving(): Boolean = false
        fun isDetached(): Boolean = false
        fun install(ptr: Any?) {}
    }

    private fun resolver(): TargetSymbolResolver = object : TargetSymbolResolver {
        override fun <T : Any> resolve(symbol: TargetSymbolKey<T>): TargetResolution<T> {
            val value: Any? = when (symbol.id) {
                AppleMusicSymbols.LyricsInstallMethod.id -> FakeFragment::class.java.getDeclaredMethod("install", Any::class.java)
                AppleMusicSymbols.PlayerMetadataPublishMethod.id -> FakeHub::class.java.getDeclaredMethod("publish", FakeMetadata::class.java)
                AppleMusicSymbols.MetadataToPlaybackItemMethod.id -> FakeConverter::class.java.getDeclaredMethod("convert", FakeMetadata::class.java)
                AppleMusicSymbols.LyricsCurrentItemField.id -> FakeFragment::class.java.getDeclaredField("currentItem")
                else -> return TargetResolution.Missing(symbol.id, "unused")
            }
            @Suppress("UNCHECKED_CAST")
            return TargetResolution.Found(symbol.id, value as T, SymbolMatch.VERSION_PROFILE, "test")
        }
    }

    @Test
    fun liveBrowserMetadataReconcilesStaleCurrentSongImmediately() {
        val cache = CurrentSongIdentityCache()
        val target = AppleMusicCurrentSongIdentityTarget(resolver(), cache)
        val installed = target.install()
        assertEquals(TargetCapabilityInstall.Active::class.java, installed::class.java)

        val browser = FakeBrowser(FakeMetadata("1", "Old"))
        val fragment = FakeFragment(browser)
        val hub = FakeHub()
        val publishMethod: Method = FakeHub::class.java.getDeclaredMethod("publish", FakeMetadata::class.java)
        val publishCall = dev.amenhancer.plugin.api.PluginCall(publishMethod, hub, arrayOf(FakeMetadata("1", "Old")), null, null)
        val publishHook = TestPluginContext.current.callbacks.getValue(publishMethod)
        publishHook.before(publishCall)
        publishHook.after(publishCall)
        assertEquals(1L, cache.current()?.details?.appleMusicId)

        // Background advance: hub publish never fired, MediaBrowser now reports song 2.
        browser.updateMetadata(FakeMetadata("2", "Drive"))
        assertEquals(2L, target.reconcile(fragment))
        assertEquals(2L, cache.current()?.details?.appleMusicId)
        assertEquals("Drive", cache.current()?.details?.title)
    }

    @Test
    fun fallbackToFragmentItemReconcilesUnseenSongOnlyAfterStaleQuietPeriod() {
        val cache = CurrentSongIdentityCache()
        val target = AppleMusicCurrentSongIdentityTarget(resolver(), cache)
        target.install()

        val browser = FakeBrowser(null)
        val fragment = FakeFragment(browser)
        cache.publish(FakeItem("1", "Old"), CurrentSongDetails(1, "Old", "Artist"))
        val lastPublishField: Field = AppleMusicCurrentSongIdentityTarget::class.java
            .getDeclaredField("lastPublishUptimeMs").apply { isAccessible = true }
        lastPublishField.setLong(target, SystemClock.uptimeMillis())

        // Fresh publish (< 1.5s): fragment fallback must NOT clobber song 1.
        fragment.currentItem = FakeItem("2", "Drive")
        assertEquals(1L, target.reconcile(fragment))
        assertEquals(1L, cache.current()?.details?.appleMusicId)

        // After quiet period (>= 1.5s) on resumed fragment, unseen song 2 reconciles.
        lastPublishField.setLong(target, SystemClock.uptimeMillis() - 5_000L)
        assertEquals(2L, target.reconcile(fragment))
        assertEquals(2L, cache.current()?.details?.appleMusicId)

        // Recently seen song 1 requires >= 10s quiet period before overwriting song 2.
        fragment.currentItem = FakeItem("1", "Old")
        lastPublishField.setLong(target, SystemClock.uptimeMillis() - 5_000L)
        assertEquals(2L, target.reconcile(fragment))
        lastPublishField.setLong(target, SystemClock.uptimeMillis() - 12_000L)
        assertEquals(1L, target.reconcile(fragment))
    }
}
