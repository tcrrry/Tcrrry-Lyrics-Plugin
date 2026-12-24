package dev.kifranei.ampp.media

/**
 * Bridge for lyric documents the plugin resolved itself (desktop-lyrics / QQ and the other
 * third-party sources) when Apple Music has no native lyric for the track.
 *
 * The engine side registers a provider that hands back the native pointer it prepared; the
 * media-notification sink parses that pointer exactly like a native document, so third-party
 * lyrics reach the Bluetooth / car / notification / HyperOS "超级岛" surface too.
 *
 * Kept as a plain object on purpose: both sides live in the same plugin classloader, and the
 * sink must stay completely inert when nothing is registered.
 */
internal object MediaNotificationLyricSource {
    @Volatile private var provider: ((Long) -> Any?)? = null

    fun register(value: ((Long) -> Any?)?) {
        provider = value
    }

    /** Native lyric pointer prepared from a third-party source, or null when there is none. */
    fun pointerFor(appleMusicId: Long): Any? =
        runCatching { provider?.invoke(appleMusicId) }.getOrNull()
}
