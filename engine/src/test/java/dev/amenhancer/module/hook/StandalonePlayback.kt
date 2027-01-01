package dev.amenhancer.module.hook
enum class Destination { Artist, Album }
class PlaybackTitleAction(val destination: Destination, val select: () -> Unit)
class StandalonePlayback {
    class Session {
        fun openTitleNavigation(queueId: Long) = emptyList<PlaybackTitleAction>()
    }
}
class PlaybackTrack(val catalogId: String)
class PlaybackQueue(val next: PlaybackTrack?)
fun PlaybackQueue.withAliases(current: PlaybackTrack, aliases: Map<String,String>) = this
