package dev.kifranei.ampp.media

import org.json.JSONObject
import java.lang.reflect.Method

/**
 * Fallback contracts for the release3 media-notification delivery when the host's official
 * 1.4.8 profile omits the `lyricon` and `lyrics-install-method` entries.
 *
 * Values are identical to the tested release3 `applemusic-1629.json` / `applemusic-1631.json`.
 */
internal object AddonLyriconContract {
    fun lyricon(build: TargetBuild): JSONObject? {
        if (build.versionCode !in setOf(1629L, 1631L)) return null
        return JSONObject()
            .put("viewModelClass", "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel")
            .put("buildMethod", "buildTimeRangeToLyricsMap")
            .put("installedPointerField", "b1")
            .put("loadMethod", "loadLyrics")
            .put("itemClass", "com.apple.android.music.model.PlaybackItem")
            .put("localeUtilClass", "com.apple.android.music.playback.util.LocaleUtil")
            .put("observerClass", "fxe")
    }

    fun installMethod(loader: ClassLoader): Method {
        val pointer = loader.loadClass("com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr")
        return loader.loadClass("com.apple.android.music.player.fragment.PlayerLyricsViewFragment")
            .getDeclaredMethod("u2", pointer)
            .apply { isAccessible = true }
    }
}
