package com.tcrrry.lyrics.plugin

import android.view.MotionEvent
import android.os.Looper
import android.os.SystemClock
import dev.amenhancer.module.hook.*
import dev.amenhancer.player.*
import dev.amenhancer.plugin.api.PluginCall
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.hook.*
import com.tcrrry.lyrics.engine.lyrics.source.AutoLyricsSourceResolver
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class StandaloneContinuityTest {
    @Test fun artistTapAndQueueReplacement() {
        TestPluginContext.attach()
        val ctx = TestPluginContext.current
        try {
            val warmed = mutableListOf<Long>()
            val current = CurrentSongIdentityCache()
            current.publish(Any(), CurrentSongDetails(1))
            val runtime = AutoLyricsRuntime(AutoLyricsSourceResolver(emptyList()), DisabledAutoLyricsCache,
                java.util.concurrent.Executor { it.run() }, preload = { warmed.add(it) })
            PlayerContinuity.install(ctx, current, runtime)
            fun fire(name: String, before: Boolean, result: Any?, vararg args: Any?): Any? {
                val (target, hook) = ctx.callbacks.entries.single { it.key.name == name }
                val call = PluginCall(target, null, args, result, null)
                if (before) hook.before(call) else hook.after(call)
                return call.result
            }
            var clicks = 0
            val rows = listOf(PlaybackTitleAction(Destination.Artist) { clicks++ })
            fun tap(y: Float): Any? {
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val now = SystemClock.uptimeMillis()
                    val e = MotionEvent.obtain(now, now, action, 50f, y, 0)
                    fire("dispatchTouchEvent", true, null, e)
                    e.recycle()
                }
                fire(PlayerTitleMenuAnchor::class.java.name, true, null, Bounds(100f,200f,0f,100f), null)
                return fire("openTitleNavigation", false, rows, 1L)
            }
            assertSame(rows, tap(120f))
            assertEquals(emptyList<Any>(), tap(180f))
            assertEquals(1, clicks)
            for (id in listOf("2","3","3")) {
                val queue = PlaybackQueue(PlaybackTrack(id))
                fire("withAliases", false, queue, queue, PlaybackTrack("1"), emptyMap<String,String>())
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            assertEquals(listOf(3L), warmed)
        } finally { ctx.close() }
    }
}
