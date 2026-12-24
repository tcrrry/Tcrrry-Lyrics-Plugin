package dev.kifranei.ampp.addon

import dev.kifranei.ampp.media.MediaNotificationLyricSource
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginScope
import java.util.concurrent.ConcurrentHashMap

/**
 * Release3 registered `MediaNotificationLyricSource` from inside AppleMusicCustomLyricsTarget.
 * 1.4.8's official DEX does not contain that registration, so mirror it by observing the
 * replacement sessions' readyReplacementFor() results (the native lyric pointers already
 * prepared from third-party lyric sources).
 */
internal class AddonMediaNotificationSourceHook(private val loader: ClassLoader) {
    private val scope = PluginScope()
    private val pointers = ConcurrentHashMap<Long, Any>()

    fun install() {
        try {
            MediaNotificationLyricSource.register { id -> pointers[id] }
            val targets = listOf(
                "com.tcrrry.lyrics.engine.hook.CustomLyricsReplacementSession",
                "com.tcrrry.lyrics.engine.hook.AutoLyricsReplacementSession",
            )
            targets.forEach { name ->
                val method = loader.loadClass(name)
                    .getDeclaredMethod("readyReplacementFor", java.lang.Long.TYPE)
                check(MediaRuntime.observeMethod(method, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val id = param.args.getOrNull(0) as? Long ?: return
                        val result = param.result
                        if (result == null) pointers.remove(id) else pointers[id] = result
                        if (pointers.size > 16) {
                            pointers.keys.toList().dropLast(8).forEach(pointers::remove)
                        }
                    }
                }, scope))
            }
            scope.activate()
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
    }

    fun close() {
        scope.close()
        pointers.clear()
    }
}
