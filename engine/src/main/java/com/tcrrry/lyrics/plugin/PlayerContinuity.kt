package com.tcrrry.lyrics.plugin

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.tcrrry.lyrics.engine.hook.AutoLyricsRuntime
import com.tcrrry.lyrics.engine.hook.CurrentSongIdentityCache
import com.tcrrry.lyrics.sources.LyricsTraffic
import dev.amenhancer.plugin.api.*
import java.lang.reflect.Executable

internal object PlayerContinuity {
    var tapUp = 0L
        private set
    @Volatile var queueSong: Long? = null
        private set
    @Volatile var upcoming: Long? = null
        private set

    fun install(context: PluginContext, songs: CurrentSongIdentityCache, runtime: AutoLyricsRuntime) {
        val loader = context.javaClass.classLoader ?: return
        val main = Handler(Looper.getMainLooper())
        val prefix = "dev.amenhancer.module.hook."
        fun optional(name: String, block: () -> Unit) {
            runCatching(block).onFailure {
                LyricsTraffic.unsupported.incrementAndGet()
                context.log("播放器适配失败 $name", it)
            }
        }
        fun watch(target: Executable, before: Boolean = false, body: (PluginCall) -> Unit) {
            val reg = context.hooks.hook(target, false, object : PluginHook {
                override fun before(call: PluginCall) { if (before) runCatching { body(call) } }
                override fun after(call: PluginCall) { if (!before && call.throwable == null) runCatching { body(call) } }
            })
            context.onClose(reg::close)
        }
        var x = 0f
        var y = 0f
        var down = false
        var artistTap = 0L
        optional("短按") {
            watch(Activity::class.java.getMethod("dispatchTouchEvent", MotionEvent::class.java), true) { call ->
                val e = call.arguments[0] as MotionEvent
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        x = e.x; y = e.y; down = true; tapUp = 0; artistTap = 0
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> down = false
                    MotionEvent.ACTION_UP -> {
                        val slop = ViewConfiguration.get(context.application).scaledTouchSlop.toFloat()
                        val dx = x-e.x
                        val dy = y-e.y
                        if (down && dx*dx+dy*dy <= slop*slop) tapUp = SystemClock.uptimeMillis()
                        down = false
                    }
                }
            }
        }
        optional("歌手") {
            val anchor = loader.loadClass("dev.amenhancer.player.PlayerTitleMenuAnchor").declaredConstructors.single { it.parameterCount == 2 }
            val rect = anchor.parameterTypes[0]
            val top = rect.getMethod("getTop")
            val bottom = rect.getMethod("getBottom")
            val left = rect.getMethod("getLeft")
            val right = rect.getMethod("getRight")
            watch(anchor, true) { call ->
                val bounds = call.arguments[0]
                val mid = ((top.invoke(bounds) as Float) + (bottom.invoke(bounds) as Float)) / 2f
                artistTap = if (x in (left.invoke(bounds) as Float)..(right.invoke(bounds) as Float) &&
                    y in mid..(bottom.invoke(bounds) as Float)) tapUp else 0L
            }
            val owner = loader.loadClass(prefix + "StandalonePlayback\$Session")
            val action = loader.loadClass(prefix + "PlaybackTitleAction")
            val dest = action.getMethod("getDestination")
            val select = action.getMethod("getSelect")
            watch(owner.getDeclaredMethod("openTitleNavigation", Long::class.javaPrimitiveType)) { call ->
                val stamp = artistTap
                artistTap = 0
                if (stamp == 0L || SystemClock.uptimeMillis()-stamp !in 0..350L) return@watch
                val rows = call.result as? List<*> ?: return@watch
                val row = rows.singleOrNull { (dest.invoke(it) as? Enum<*>)?.name == "Artist" } ?: return@watch
                val go = select.invoke(row)
                select.returnType.getMethod("invoke").invoke(go)
                call.returnResult(emptyList<Any>())
                LyricsTraffic.artist.incrementAndGet()
            }
        }
        optional("歌手 ID") {
            val route = loader.loadClass(prefix + "StandaloneTitleNavigation")
            val menu = route.declaredMethods.single { it.name == "menu" && it.parameterCount == 6 }
            watch(menu, true) { call ->
                if (((call.arguments[3] as? String)?.toLongOrNull() ?: 0L) > 0L) return@watch
                val item = call.arguments[1] ?: return@watch
                val artistId = item.javaClass.getMethod("getArtistId").invoke(item)?.toString()
                if ((artistId?.toLongOrNull() ?: 0L) > 0L) call.arguments[3] = artistId
            }
        }
        optional("下一首") {
            val queue = loader.loadClass(prefix+"PlaybackQueue")
            val next = queue.getMethod("getNext")
            val id = loader.loadClass(prefix+"PlaybackTrack").getMethod("getCatalogId")
            fun read(track: Any?) = track?.let { (id.invoke(it) as? String)?.toLongOrNull()?.takeIf { n -> n > 0 } }
            val aliases = loader.loadClass(prefix+"StandalonePlaybackKt").declaredMethods.single { it.name == "withAliases" && it.parameterCount == 3 }
            watch(aliases) { call ->
                val current = read(call.arguments[1])
                val following = read(next.invoke(call.result))?.takeUnless { it == current }
                if (queueSong == current && upcoming == following) return@watch
                queueSong = current
                upcoming = following
                main.removeCallbacksAndMessages(null)
                if (current != null && following != null) main.postDelayed({
                    fun valid() = queueSong == current && upcoming == following && songs.current()?.details?.appleMusicId == current
                    if (valid()) runCatching { runtime.executor.execute { if (valid()) runtime.preload(following) } }
                }, 450L)
            }
        }
        context.onClose {
            queueSong = null; upcoming = null; tapUp = 0
            main.removeCallbacksAndMessages(null)
        }
    }
}
