package dev.amenhancer.player

// Reproduce the 1.7.6 tool layer captures only, with no host UI or player code.
class PlayerSingGesture(val send: (Float) -> Unit)
enum class MotionStatus { EXPANDED, DRAGGING, SETTLING, COLLAPSED, HIDDEN }
class MotionSheet(val status: MotionStatus)
class MotionPage(val overlay: String?)
class MotionVocal
class MotionPlayer(val page: MotionPage, val currentQueueId: Long?, val isVideo: Boolean,
                   val vocalAttenuation: MotionVocal?)
class `StandalonePlayerRootKt$StandalonePlayerRoot$19`(
    val `$toolsVisible`: Boolean,
    val `$menuState`: Any?,
    val `$moreOpen`: Boolean,
    val `$state`: MotionPlayer,
    val `$actions`: Any?,
    val `$locale`: Any?,
    val `$hostResourceContext`: Any?,
    val `$chrome`: Any?,
    val `$dismissMore$delegate`: Any?,
    val `$titleOpen`: Boolean,
    val `$bars`: Any?,
    val `$cutout`: Any?,
    val `$tablet`: Boolean,
    val `$sing`: PlayerSingGesture?,
    val `$vocal`: MotionVocal?,
    val `$toolsGlass`: Boolean,
    val `$expanded`: Boolean,
    val `$focused`: Boolean,
    val `$sheet`: MotionSheet,
    val `$translationMenu`: Any?,
    val `$layout`: Any?,
    val `$queueId`: Long?,
    val `$ui`: Any?,
    val `$singVisible$delegate`: Any?,
    val `$menuVisible$delegate`: Any?,
    val `$page$delegate`: Any?,
    val `$titleAnchor$delegate`: Any?,
    val `$dismissTitle$delegate`: Any?
)
