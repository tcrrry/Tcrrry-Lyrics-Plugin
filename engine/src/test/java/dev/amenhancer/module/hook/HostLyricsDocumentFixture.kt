package dev.amenhancer.module.hook

/** Mirrors the audited 1.7.2 method signatures, including its direct-only document. */
class OpaqueTtmlParser {
    data class Document(val ttml: String)
    var xml: String? = null
    fun unwrap(value: Any): Any = value
    fun documentOf(value: Any): String? = xml
}
class AppleMusicLyricsComponentTarget {
    class Session(private val nativeList: android.view.View) {
        fun sampleAndDraw() = Unit
    }
    var direct = false
    fun offerDirect(fragment: Any, appleMusicId: Long, document: OpaqueTtmlParser.Document?, fallback: () -> Unit): Boolean = true
    fun onInstalled(fragment: Any, appleMusicId: Long?, ttml: String?) = Unit
    fun hasDirect(fragment: Any, appleMusicId: Long): Boolean = direct
}
data class FixturePlaybackSnapshot(val activeSource: String?, val preferredSource: String)
class FixturePlaybackRuntime {
    var source: String? = "manual"
    var preferred = "automatic"
    fun snapshot(id: Long) = FixturePlaybackSnapshot(source, preferred)
}
object LyricsPlaybackRuntimeRegistry {
    val runtime = FixturePlaybackRuntime()
    fun controls() = runtime
}
