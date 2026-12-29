package com.tcrrry.lyrics.engine.hook

import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import com.tcrrry.lyrics.engine.ModuleConstants
import com.tcrrry.lyrics.engine.config.TargetConfigClient
import com.tcrrry.lyrics.lyrickt.LyricTypography
import com.tcrrry.lyrics.lyrickt.NativeLyricsView
import com.tcrrry.lyrics.lyrickt.TtmlLyricsParser
import com.tcrrry.lyrics.plugin.PluginLifetime
import dev.amenhancer.plugin.api.AmppPlugin
import kotlinx.coroutines.*
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/** Plugin-owned renderer; all Apple hooks remain SDK registrations. */
internal class PluginLyricKtBridge(
    private val currentSong: CurrentSongIdentityCache,
    private val config: TargetConfigClient,
) : AutoCloseable {
    private data class Document(val id: Long, val xml: String)
    private data class Sample(val player: Any, val position: Long, val playing: Boolean)
    private data class Seek(val target: Long, val origin: Long, val at: Long)
    private data class SavedChildState(var visibility: Int, var alpha: Float)
    private data class Offer(val document: Document, val pointer: WeakReference<Any>, val at: Long, var waiting: String? = null)
    private val main = Handler(Looper.getMainLooper())
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // One shared in-flight parse for the current track. Never retain a View or a native pointer.
    private data class ParseKey(val doc: Document, val simplified: Boolean, val locale: String)
    private var keepHostListener = false
    private var warmKey: ParseKey? = null
    private var warmJob: Deferred<com.tcrrry.lyrics.lyrickt.LyricSong>? = null

    private fun clearWarm() {
        warmJob?.cancel()
        warmJob = null
        warmKey = null
    }

    private fun parsedDocument(doc: Document): Deferred<com.tcrrry.lyrics.lyrickt.LyricSong> {
        val key = ParseKey(doc, com.tcrrry.lyrics.engine.lyrics.LyricsPreference.simplifiedChinese(
            PluginLifetime.context.application), Locale.getDefault().toLanguageTag())
        if (key == warmKey) warmJob?.takeUnless { it.isCancelled }?.let { return it }
        clearWarm()
        warmKey = key
        return worker.async {
            ensureActive()
            val clean = TtmlSubtitleTrack.cleanRedundantPronunciation(doc.xml)
            ensureActive()
            val xml = ChineseLyricsDisplay.render(clean, key.simplified)
            ensureActive()
            val parsed = TtmlLyricsParser.parse(xml, key.locale)
            ensureActive()
            LyricKtPronunciation.align(parsed)
        }.also { warmJob = it }
    }

    private val registration = HookRegistrationScope()
    private val sessions = WeakHashMap<Any, Session>()
    private val documents = WeakHashMap<Any, Document>()
    private val offers = WeakHashMap<Any, Offer>()
    private val replay = WeakHashMap<View, Session>()
    private val replayingTouch = ThreadLocal<Boolean>()
    private val suppressedNative = WeakHashMap<View, Session>()
    private val sessionsByParent = WeakHashMap<FrameLayout, Session>()
    private lateinit var lifecycle: FragmentProfileMembers
    private lateinit var playback: FragmentProfileMembers
    private lateinit var hostTypography: HostLyricTypography
    private val typefaceTheme = HostLyricTypefaceTheme()
    private var hostStyle = HostLyricStyle()
    private var nextHostStyleRead = 0L
    private var hostStyleJob: Job? = null
    private var closed = false
    @Volatile internal var shouldHoldNativeWhileLoading: ((Long) -> Boolean)? = null
    @Volatile internal var documentOverride: ((Long, String) -> String)? = null
    @Volatile internal var reconcileSong: ((Any) -> Long?)? = null
    @Volatile internal var fragmentSongId: ((Any) -> Long?)? = null
    private var latestReadyDocument: Document? = null
    private var waitingSongId: Long? = null
    private var releasedWaitingSongId: Long? = null
    private val releaseWaitingTimeout = Runnable {
        val expired = waitingSongId
        if (expired != null && !closed) {
            ModernXposedRuntime.log("LyricKt waiting gate expired song=$expired")
            onLookupExhausted(expired)
        }
    }

    fun install(): Boolean = runCatching {
        val runtime = PluginLifetime.context
        val profile = when (runtime.hostVersionCode to runtime.hostVersionName) {
            1626L to "7.0.3" -> "7.0.3-1626.json"
            1635L to "7.1.0" -> "7.1.0-1635.json"
            1631L to "7.1.0-beta" -> "7.1.0-beta-1631.json"
            1629L to "7.1.0-beta" -> "7.1.0-beta-1629.json"
            else -> return false
        }
        val names = runtime.openAsset("lyrickt/$profile").bufferedReader().use { JSONObject(it.readText()) }
        fun members(section: String) = FragmentProfileMembers(runtime.hostClassLoader, names.getJSONObject(section),
            section, FragmentMemberRequirements())
        lifecycle = members("fragmentLyricsRuntime")
        playback = members("lyricsComponent")
        hostTypography = HostLyricTypography(AmppPlugin::class.java.classLoader)
        // Same public seek contracts used by 1.4.3 recovery, independent of lyric line callbacks.
        val seekNames = setOf("seekTo", playback.method("seek").name)
        val seekMethods = playback.method("mediaBrowser").returnType.methods.filter {
            it.name in seekNames && (it.parameterTypes.contentEquals(arrayOf(java.lang.Long.TYPE)) ||
                it.parameterTypes.contentEquals(arrayOf(java.lang.Integer.TYPE, java.lang.Long.TYPE)))
        }.distinct()
        check(seekMethods.isNotEmpty()) { "Public player seek methods unavailable" }
        seekMethods.forEach { method ->
            hook(method, before = { call ->
                val target = (call.args.lastOrNull() as? Number)?.toLong() ?: return@hook
                if (target >= 0) sessions.values.toList().forEach { it.observeExternalSeek(call.thisObject, target) }
            }, after = { call -> sessions.values.toList().forEach { it.externalSeekCompleted(call.thisObject, call.throwable) } }, includeFailure = true)
        }
        val appearance = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.observeAppearance(runtime.application) {
            onMain { if (!closed) sessions.values.toList().forEach { it.applyPreferences(animate = true) } }
        }
        registration.onClose(appearance::close)
        hook(lifecycle.method("createView"), after = { call ->
            val fragment = call.thisObject ?: return@hook
            val root = call.result as? View ?: return@hook
            attach(fragment, root)
        })
        hook(lifecycle.method("resume"), after = { call ->
            val fragment = call.thisObject ?: return@hook
            runCatching { reconcileSong?.invoke(fragment) }
            val root = lifecycle.method("getView").invoke(fragment) as? View ?: return@hook
            if (sessions[fragment] == null) attach(fragment, root)
            sessions[fragment]?.resume()
        })
        hook(lifecycle.method("destroyView"), before = { call -> sessions.remove(call.thisObject)?.close() })
        hook(playback.method("playerEvents"), after = { call ->
            val callback = call.thisObject ?: return@hook
            val fragment = playback.field("listenerFragment").get(callback) ?: return@hook
            val flags = playback.field("playerEventFlags").get(call.args.getOrNull(1)) ?: return@hook
            val jump = playback.method("hasPlayerEvent").invoke(flags, intArrayOf(11)) == true
            sessions[fragment]?.clockChanged(jump)
        })
        // The host can replay gestures into its hidden RecyclerView; both occupy the same slot.
        hook(ViewGroup::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java), before = { call ->
            if (replayingTouch.get() == true) return@hook
            val session = replay[call.thisObject as? View] ?: return@hook
            val event = call.args[0] as MotionEvent
            replayingTouch.set(true)
            try {
                if (com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isActiveIn(session.parent)) {
                    call.result = com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.dispatchTouch(session.parent, event)
                    return@hook
                }
                call.result = session.view.dispatchTouchEvent(event)
            } finally {
                replayingTouch.remove()
            }
        })
        hook(View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType), before = { call ->
            if (suppressedNative.isEmpty() && sessionsByParent.isEmpty()) return@hook
            val target = call.thisObject as? View ?: return@hook
            val session = suppressedNative[target] ?: (target.parent as? FrameLayout)?.let(sessionsByParent::get) ?: return@hook
            val requested = call.args.firstOrNull() as? Int ?: return@hook
            if (session.shouldSuppressNow(target) && requested != View.GONE) {
                session.recordSuppressedVisibility(target, requested)
                call.args[0] = View.GONE
            }
        })
        hook(View::class.java.getDeclaredMethod("setAlpha", Float::class.javaPrimitiveType), before = { call ->
            if (suppressedNative.isEmpty() && sessionsByParent.isEmpty()) return@hook
            val target = call.thisObject as? View ?: return@hook
            val session = suppressedNative[target] ?: (target.parent as? FrameLayout)?.let(sessionsByParent::get) ?: return@hook
            val requested = call.args.firstOrNull() as? Float ?: return@hook
            if (session.shouldSuppressNow(target) && requested > 0f) {
                session.recordSuppressedAlpha(target, requested)
                call.args[0] = 0f
            }
        })
        hook(ViewGroup::class.java.getDeclaredMethod("addView", View::class.java, Int::class.javaPrimitiveType, ViewGroup.LayoutParams::class.java), after = { call ->
            if (sessionsByParent.isEmpty()) return@hook
            val parent = call.thisObject as? FrameLayout ?: return@hook
            val session = sessionsByParent[parent] ?: return@hook
            val child = call.args.firstOrNull() as? View ?: return@hook
            if (session.shouldSuppressNow(child)) {
                session.suppressChild(child)
            }
        })
        // The host renderer also ticks after its view is hidden. Only pause its draw
        // on this exact list while our mounted view owns it. Never block native teardown.
        keepHostListener = runtime.hostVersionCode == 1635L
        if (keepHostListener) runCatching {
            val type = Class.forName("dev.amenhancer.module.hook.AppleMusicLyricsComponentTarget\$Session",
                false, runtime.javaClass.classLoader)
            val list = type.getDeclaredField("nativeList").apply { isAccessible = true }
            val draw = type.getDeclaredMethod("sampleAndDraw")
            check(draw.returnType == Void.TYPE && View::class.java.isAssignableFrom(list.type))
            hook(draw, before = { call ->
                val target = list.get(call.thisObject) as? View
                if (target != null && replay[target]?.displaying == true) call.result = null
            })
            ModernXposedRuntime.log("LyricKt host draw guard registered")
        }.onFailure { ModernXposedRuntime.log("LyricKt host draw guard unavailable; keeping native listener", it) }
        val subscription = currentSong.addListener { published -> onMain {
            val id = published?.details?.appleMusicId
            if (id != releasedWaitingSongId) releasedWaitingSongId = null
            if (warmKey?.doc?.id != id) clearWarm()
            if (latestReadyDocument?.id != id) latestReadyDocument = null
            if (id != null && id > 0L) {
                if (waitingSongId != id) {
                    if (shouldHoldNativeWhileLoading?.invoke(id) == true) {
                        armWaitingGate(id)
                    } else {
                        clearWaitingGate(unlessSongId = id)
                    }
                }
            } else {
                clearWaitingGate(unlessSongId = null)
            }
            documents.entries.removeAll { it.value.id != id }
            sessions.values.toList().forEach { session ->
                if (session.document?.id != id) {
                    session.reset(animateOut = true, keepNativeSuppressed = isWaitingForSong(id))
                }
            }
            val direct = latestReadyDocument?.takeIf { it.id == id }
            if (direct != null) {
                sessions.entries.toList().forEach { (fragment, session) ->
                    documents[fragment] = direct
                    session.submit(direct)
                }
            }
            offers.entries.toList().filter { it.value.document.id == id }.forEach { (fragment, offer) -> acceptOffer(fragment, offer) }
        } }
        registration.onClose(subscription::close)
        val chatListener = com.tcrrry.lyrics.listentogether.ListenTogetherManager.ChatListener { message ->
            onMain {
                if (!closed) {
                    sessions.values.toList().forEach { it.injectChatMessage(message) }
                }
            }
        }
        com.tcrrry.lyrics.listentogether.ListenTogetherManager.addChatListener(chatListener)
        registration.onClose { com.tcrrry.lyrics.listentogether.ListenTogetherManager.removeChatListener(chatListener) }
        activeBridges += this
        registration.onClose { activeBridges.remove(this) }
        registration.onClose {
            worker.cancel()
            onMain {
                clearWaitingGate(unlessSongId = null)
                latestReadyDocument = null
                clearWarm()
                sessions.values.toList().forEach(Session::close)
                sessions.clear(); documents.clear(); offers.clear(); replay.clear(); suppressedNative.clear(); sessionsByParent.clear()
            }
        }
        registration.activate()
        runtime.onClose(::close)
        ModernXposedRuntime.log("LyricKt preview installed: plugin-owned parser/view, Apple ${runtime.hostVersionCode}")
        true
    }.getOrElse {
        close()
        ModernXposedRuntime.log("LyricKt contracts unavailable; retained legacy rendering", it)
        false
    }

    private fun hook(method: java.lang.reflect.Method,
                     before: ((ModernMethodHook.MethodHookParam) -> Unit)? = null,
                     after: ((ModernMethodHook.MethodHookParam) -> Unit)? = null,
                     includeFailure: Boolean = false) {
        check(ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!closed && Looper.myLooper() === main.looper) runCatching { before?.invoke(param) }
                    .onFailure { ModernXposedRuntime.log("LyricKt before hook failed open", it) }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!closed && (param.throwable == null || includeFailure) && Looper.myLooper() === main.looper)
                    runCatching { after?.invoke(param) }.onFailure { ModernXposedRuntime.log("LyricKt after hook failed open", it) }
            }
        }, registration))
    }

    private fun armWaitingGate(id: Long) {
        if (id <= 0L) return
        if (releasedWaitingSongId == id) releasedWaitingSongId = null
        waitingSongId = id
        main.removeCallbacks(releaseWaitingTimeout)
        main.postDelayed(releaseWaitingTimeout, WAITING_TIMEOUT_MS)
    }

    private fun clearWaitingGate(unlessSongId: Long? = null) {
        if (unlessSongId == null || waitingSongId != unlessSongId) {
            waitingSongId = null
            main.removeCallbacks(releaseWaitingTimeout)
        }
    }

    private fun isWaitingForSong(id: Long?): Boolean =
        id != null && id > 0L && id != releasedWaitingSongId &&
            (waitingSongId == id || shouldHoldNativeWhileLoading?.invoke(id) == true)

    fun beginLoading(id: Long) = onMain {
        if (closed || id <= 0L || currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (latestReadyDocument?.id == id) return@onMain
        armWaitingGate(id)
        sessions.values.toList().forEach { session ->
            if (!session.displaying && session.document?.id != id) {
                session.suppressAllCompeting(includeNative = true)
            }
        }
    }

    fun onLookupExhausted(id: Long) = onMain {
        if (closed || id <= 0L) return@onMain
        if (waitingSongId == id) {
            clearWaitingGate()
        }
        if (currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (latestReadyDocument?.id == id) return@onMain
        releasedWaitingSongId = id
        sessions.values.toList().forEach { session ->
            if (!session.displaying && session.document?.id != id) {
                session.releaseNativeOnly()
            }
        }
    }

    /** Direct delivery from the plugin replacement pipeline (bypasses LiveData hijacks). */
    fun onDocumentReady(id: Long, xml: String) = onMain {
        if (closed || id <= 0L || xml.isBlank()) return@onMain
        if (currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (!com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy.isAcceptable(xml)) return@onMain
        if (waitingSongId == id) clearWaitingGate()
        if (releasedWaitingSongId == id) releasedWaitingSongId = null
        val resolved = documentOverride?.invoke(id, xml) ?: xml
        val doc = Document(id, resolved)
        if (latestReadyDocument == doc && sessions.isNotEmpty() &&
            sessions.entries.all { (fragment, session) -> documents[fragment] == doc && session.document == doc }
        ) {
            return@onMain
        }
        val firstForSong = latestReadyDocument?.id != id
        latestReadyDocument = doc
        if (firstForSong && sessions.isEmpty()) parsedDocument(doc)
        ModernXposedRuntime.log("LyricKt direct document ready song=$id sessions=${sessions.size}")
        sessions.entries.toList().forEach { (fragment, session) ->
            offers.remove(fragment)
            documents[fragment] = doc
            session.submit(doc)
        }
    }

    /** Only called after the exact current native pointer was actually installed. */
    fun onInstalled(fragment: Any, id: Long, pointer: Any?, xml: String?) = onMain {
        if (closed || id <= 0) return@onMain
        if (pointer == null || xml.isNullOrBlank()) {
            val current = currentSong.current()?.details?.appleMusicId
            if (current == id && lifecycle.field("installedPointer").get(fragment) === pointer) {
                // While plugin lyrics are already loaded or still loading for this song,
                // host-side pointer clears must not wipe our LyricKt display or release native.
                if (latestReadyDocument?.id == id || documents[fragment]?.id == id || isWaitingForSong(id)) {
                    return@onMain
                }
                offers.remove(fragment); documents.remove(fragment); sessions[fragment]?.reset()
            }
            return@onMain
        }
        if (!com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy.isAcceptable(xml)) {
            if (currentSong.current()?.details?.appleMusicId == id && lifecycle.field("installedPointer").get(fragment) === pointer) {
                if (latestReadyDocument?.id == id && documents[fragment] == latestReadyDocument) {
                    return@onMain
                }
                offers.remove(fragment); documents.remove(fragment); sessions[fragment]?.reset(forceReleaseNative = true)
            }
            return@onMain
        }
        if (currentSong.current()?.details?.appleMusicId != id) {
            runCatching { reconcileSong?.invoke(fragment) }
        }
        val offer = Offer(Document(id, documentOverride?.invoke(id, xml) ?: xml), WeakReference(pointer), SystemClock.uptimeMillis())
        offers[fragment] = offer
        acceptOffer(fragment, offer)
    }

    private fun acceptOffer(fragment: Any, offer: Offer) {
        if (closed || offers[fragment] !== offer) return
        val pointer = offer.pointer.get()
        if (pointer != null && currentSong.current()?.details?.appleMusicId != offer.document.id) {
            runCatching { reconcileSong?.invoke(fragment) }
        }
        val current = currentSong.current()?.details?.appleMusicId
        val reason = when {
            pointer == null -> "pointer released"
            current != offer.document.id -> "waiting current song identity"
            lifecycle.field("installedPointer").get(fragment) !== pointer -> "waiting native installation acknowledgement"
            else -> null
        }
        if (reason == null) {
            offers.remove(fragment)
            if (waitingSongId == offer.document.id) clearWaitingGate()
            if (releasedWaitingSongId == offer.document.id) releasedWaitingSongId = null
            documents[fragment] = offer.document
            ModernXposedRuntime.log("LyricKt document accepted song=${offer.document.id} session=${sessions[fragment] != null}")
            if (sessions[fragment] == null) {
                val root = lifecycle.method("getView").invoke(fragment) as? View
                if (root != null) attach(fragment, root)
            } else sessions[fragment]?.submit(offer.document)
        } else if (pointer == null || SystemClock.uptimeMillis() - offer.at >= 8_000L) {
            offers.remove(fragment)
            ModernXposedRuntime.log("LyricKt document not accepted; native retained: $reason song=${offer.document.id}")
        } else {
            if (offer.waiting != reason) {
                offer.waiting = reason
                ModernXposedRuntime.log("LyricKt document deferred: $reason song=${offer.document.id}")
            }
            main.postDelayed({ acceptOffer(fragment, offer) }, 200L)
        }
    }

    fun ownsDisplay(fragment: Any): Boolean = sessions[fragment]?.displaying == true

    private fun attach(fragment: Any, root: View) {
        runCatching { reconcileSong?.invoke(fragment) }
        sessions.remove(fragment)?.close()
        runCatching {
            val binding = lifecycle.field("binding").get(fragment) ?: return
            val native = lifecycle.field("recycler").get(binding) as View
            val parent = lifecycle.field("gradients").get(binding) as FrameLayout
            check(native.parent === parent)
            for (index in parent.childCount - 1 downTo 0) {
                if (parent.getChildAt(index) is NativeLyricsView) parent.removeViewAt(index)
            }
            val currentId = currentSong.current()?.details?.appleMusicId
            val fragId = runCatching { fragmentSongId?.invoke(fragment) }.getOrNull()
            val readyDirect = latestReadyDocument?.takeIf {
                it.id == currentId && (fragId == null || fragId == currentId)
            }
            if (documents[fragment]?.id != currentId || (fragId != null && documents[fragment]?.id != fragId)) {
                documents.remove(fragment)
            }
            if (documents[fragment] == null && readyDirect != null) {
                documents[fragment] = readyDirect
            }
            Session(fragment, root, native, parent).also { session ->
                sessions[fragment] = session
                documents[fragment]?.let(session::submit)
                session.start()
            }
        }.onFailure { ModernXposedRuntime.log("LyricKt mount unavailable; retained native list", it) }
    }

    private fun refreshHostStyle() {
        if (!hostTypography.available) return
        val now = SystemClock.uptimeMillis()
        if (now < nextHostStyleRead || hostStyleJob?.isActive == true) return
        nextHostStyleRead = now + 750L
        hostStyleJob = worker.launch {
            val next = hostTypography.read()
            withContext(Dispatchers.Main) {
                if (closed || next == hostStyle) return@withContext
                val fontChanged = next.typeface !== hostStyle.typeface
                typefaceTheme.base = next.typeface
                hostStyle = next
                sessions.values.toList().forEach { it.applyHostStyle(fontChanged) }
            }
        }
    }

    private inner class Session(fragment: Any, private val root: View, private val native: View,
                                val parent: FrameLayout) : AutoCloseable {
        private val fragmentRef = WeakReference(fragment)
        val view = NativeLyricsView(root.context, theme = typefaceTheme, applyViewportFade = false).apply {
            isNestedScrollingEnabled = false
        }
        private val contentTransition = LyricsContentTransition()
        var document: Document? = null
            private set
        private var revision = 0L
        private var parse: Job? = null
        private var prepared: NativeLyricsView.PreparedSong? = null
        private var baseSong: com.tcrrry.lyrics.lyrickt.LyricSong? = null
        private val subLyricChats = ArrayList<ListenTogetherSubLyricInjector.SubLyricChat>()
        private var owns = false
        val displaying get() = owns && !disposed
        private var disposed = false
        private val suppressedChildren = WeakHashMap<View, SavedChildState>()
        private var lastTranslation: Boolean? = null
        private var lastPronunciation: Boolean? = null
        private var lastSpatialPronunciation: Boolean? = null
        private var lastKanjiKanaBelowMain: Boolean? = null
        private var lastLineLayoutOrder: List<com.tcrrry.lyrics.lyrickt.LyricLineSlot>? = null
        private var lastFutureBlurEnabled: Boolean? = null
        private var lastBlurRadiusOffsetPx: Int? = null
        private var lastBrightnessKey: Triple<Int, Int, Int>? = null
        private var previous = -1L
        private var sampledAt = 0L
        private var wasPlaying = false
        private var lastPlayer: Any? = null
        private var discontinuity = false
        private var pendingSeek: Seek? = null
        private var issuingOwnSeek = false
        private var queuedSeek: Long? = null
        private var chromeListener: Any? = null
        private var userScrolling = false
        // 1.5.1.8: host controls_tap_target covers the lower ~57% of the
        // lyrics page (guideline 42.5%) and expands there when controls
        // auto-hide; it is clickable to tap-to-show controls, so swipes
        // starting in the lower half never reach the lyrics view (upper
        // half scrolls, lower half does not — also on the old build).
        // Forward swipe gestures to the lyrics view, keep plain taps as
        // host clicks so controls still come back on tap.
        private var tapTarget: View? = null
        private var tapDownX = 0f
        private var tapDownY = 0f
        private var tapForwarding = false
        private val tapTargetTouch = View.OnTouchListener { source, event ->
            if (!owns || disposed || !view.isShown) return@OnTouchListener false
            val slop = android.view.ViewConfiguration.get(source.context).scaledTouchSlop
            fun forward(ev: MotionEvent): Boolean {
                val copy = MotionEvent.obtain(ev)
                val sl = IntArray(2); source.getLocationInWindow(sl)
                val vl = IntArray(2); view.getLocationInWindow(vl)
                copy.offsetLocation((sl[0] - vl[0]).toFloat(), (sl[1] - vl[1]).toFloat())
                val handled = runCatching { view.dispatchTouchEvent(copy) }.getOrDefault(false)
                copy.recycle(); return handled
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapDownX = event.x; tapDownY = event.y; tapForwarding = false
                    // Host drag-to-dismiss parent intercepts lower-half
                    // swipes before MOVE reaches this listener (1.5.1.8
                    // log: installed, never forwarded).
                    source.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tapForwarding &&
                        (kotlin.math.abs(event.x - tapDownX) > slop ||
                            kotlin.math.abs(event.y - tapDownY) > slop)
                    ) {
                        tapForwarding = true
                        val down = MotionEvent.obtain(
                            event.downTime, event.eventTime,
                            MotionEvent.ACTION_DOWN, event.x, event.y, event.metaState
                        )
                        forward(down); down.recycle()
                        ModernXposedRuntime.log("LyricKt tap-target swipe forwarded to lyrics")
                    }
                    if (tapForwarding) forward(event)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (tapForwarding) {
                        forward(event); tapForwarding = false
                    } else {
                        // Plain tap: host behaviour (show controls).
                        source.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (tapForwarding) { forward(event); tapForwarding = false }
                    true
                }
                else -> true
            }
        }

        private fun installTapTargetForwarding() {
            if (tapTarget != null) return
            val id = root.resources.getIdentifier(
                "controls_tap_target", "id", ModuleConstants.TARGET_PACKAGE
            )
            val target = if (id != 0) root.findViewById<View>(id) else null
            if (target == null) {
                ModernXposedRuntime.log("LyricKt controls_tap_target not found; lower-half swipe unchanged")
                return
            }
            tapTarget = target
            target.setOnTouchListener(tapTargetTouch)
            ModernXposedRuntime.log(
                "LyricKt tap-target forwarding installed size=${target.width}x${target.height}"
            )
        }

        private fun removeTapTargetForwarding() {
            tapTarget?.setOnTouchListener(null)
            tapTarget = null; tapForwarding = false
        }

        // 1.5.1.9: tap-target forwarding alone was invalid on device:
        // installed (1440x987) but no swipe ever forwarded. The blocking
        // area is the whole lower controls panel (mic row down, ~50%),
        // larger than controls_tap_target, and the host drag-to-dismiss
        // parent intercepts downward swipes. Own transparent overlay in
        // the decor root, shown ONLY while controls are auto-hidden
        // (translations button effective alpha ~0 after being shown):
        // swipes forward to the lyrics view, plain tap shows controls.
        // While controls are visible it is GONE, so buttons/seekbar and
        // mic/translation overlays are untouched.
        private var swipeOverlay: View? = null
        private var chromeWasShown = false
        private var swipeDownX = 0f
        private var swipeDownY = 0f
        private var swipeForwarding = false
        private val swipeOverlayTouch = View.OnTouchListener { source, event ->
            if (!owns || disposed || !view.isShown) {
                source.visibility = View.GONE
                return@OnTouchListener false
            }
            val slop = android.view.ViewConfiguration.get(source.context).scaledTouchSlop
            fun forward(ev: MotionEvent): Boolean {
                val copy = MotionEvent.obtain(ev)
                val sl = IntArray(2); source.getLocationInWindow(sl)
                val vl = IntArray(2); view.getLocationInWindow(vl)
                copy.offsetLocation((sl[0] - vl[0]).toFloat(), (sl[1] - vl[1]).toFloat())
                val handled = runCatching { view.dispatchTouchEvent(copy) }.getOrDefault(false)
                copy.recycle(); return handled
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeDownX = event.x; swipeDownY = event.y; swipeForwarding = false
                    source.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!swipeForwarding &&
                        (kotlin.math.abs(event.x - swipeDownX) > slop ||
                            kotlin.math.abs(event.y - swipeDownY) > slop)
                    ) {
                        swipeForwarding = true
                        val down = MotionEvent.obtain(
                            event.downTime, event.eventTime,
                            MotionEvent.ACTION_DOWN, event.x, event.y, event.metaState
                        )
                        forward(down); down.recycle()
                        ModernXposedRuntime.log("LyricKt lower-overlay swipe forwarded to lyrics")
                    }
                    if (swipeForwarding) forward(event)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (swipeForwarding) {
                        forward(event); swipeForwarding = false
                    } else {
                        source.visibility = View.GONE
                        val clicked = tapTarget?.performClick() ?: false
                        ModernXposedRuntime.log("LyricKt lower-overlay tap show-controls clicked=$clicked")
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (swipeForwarding) { forward(event); swipeForwarding = false }
                    true
                }
                else -> true
            }
        }

        private fun effectiveAlpha(v: View): Float {
            var alpha = v.alpha
            var parent = v.parent
            while (parent is View && parent !== v.rootView) {
                alpha *= parent.alpha
                parent = parent.parent
            }
            return alpha
        }

        private fun findHostView(name: String): View? {
            val id = root.resources.getIdentifier(name, "id", ModuleConstants.TARGET_PACKAGE)
            return if (id != 0) root.rootView?.findViewById(id) else null
        }

        private fun updateSwipeOverlay() {
            if (!owns || disposed || !root.isShown || !view.isShown) {
                swipeOverlay?.visibility = View.GONE
                return
            }
            val trans = findHostView("translations_button")
            val transAlpha = trans?.let { effectiveAlpha(it) } ?: 1f
            if (transAlpha >= 0.99f) chromeWasShown = true
            val controlsHidden = chromeWasShown && transAlpha <= 0.05f
            val decor = root.rootView as? android.view.ViewGroup ?: return
            var overlay = swipeOverlay
            if (overlay == null || overlay.parent !== decor) {
                overlay?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                overlay = View(root.context)
                overlay.isClickable = false
                overlay.setOnTouchListener(swipeOverlayTouch)
                overlay.visibility = View.GONE
                decor.addView(overlay, android.view.ViewGroup.LayoutParams(1, 1))
                swipeOverlay = overlay
                ModernXposedRuntime.log("LyricKt lower-overlay installed in decor")
            }
            if (!controlsHidden) {
                if (overlay.visibility != View.GONE) overlay.visibility = View.GONE
                return
            }
            // Cover from the controls panel top (mic row) to the bottom.
            val controls = findHostView("controls")
            val decorLoc = IntArray(2); decor.getLocationInWindow(decorLoc)
            val top = if (controls != null && controls.height > 0) {
                val loc = IntArray(2); controls.getLocationInWindow(loc)
                (loc[1] - decorLoc[1]).coerceIn(0, decor.height)
            } else (decor.height * 0.45f).toInt()
            val lp = overlay.layoutParams
            val height = (decor.height - top).coerceAtLeast(1)
            if (lp.width != decor.width || lp.height != height) {
                lp.width = decor.width; lp.height = height; overlay.layoutParams = lp
            }
            overlay.x = 0f; overlay.y = top.toFloat()
            if (overlay.visibility != View.VISIBLE) {
                overlay.visibility = View.VISIBLE
                overlay.bringToFront()
                ModernXposedRuntime.log(
                    "LyricKt lower-overlay shown top=$top height=$height transAlpha=$transAlpha"
                )
            }
        }

        private fun removeSwipeOverlay() {
            swipeOverlay?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            swipeOverlay = null; swipeForwarding = false; chromeWasShown = false
        }
        private val issueSeek = Runnable { queuedSeek?.let { target -> queuedSeek = null; performSeek(target) } }
        private val seekAfterPreview = Runnable { main.post(issueSeek) }
        private val seekDeadline = Runnable { releaseSeek("deadline") }
        private val tick = object : Runnable {
            override fun run() {
                if (disposed || closed || !root.isAttachedToWindow) return
                if (root.isShown) {
                    runCatching { updateSwipeOverlay() }
                    refreshHostStyle()
                    runCatching { draw() }.onFailure {
                        ModernXposedRuntime.log("LyricKt display failed; restored native list", it)
                        reset()
                    }
                }
                main.postDelayed(this, 100L)
            }
        }
        private val scrollRelay = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val listener = chromeListener ?: return
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        userScrolling = true
                        playback.method("chromeScrollState").invoke(listener, native, newState)
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> finishChromeScroll()
                }
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val listener = chromeListener ?: return
                if (userScrolling && dy != 0) playback.method("chromeScrolled").invoke(listener, native, dx, dy)
            }
        }
        private val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = start()
            override fun onViewDetachedFromWindow(v: View) { main.removeCallbacks(tick) }
        }
        private val viewportLayoutListener = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (l != oldL || t != oldT || r != oldR || b != oldB) {
                updateViewport()
            }
        }
        private var lastAppliedViewport: Pair<Float?, LyricTypography>? = null
        private var lastReconcileAttemptAt = 0L
        private val rootLoc = IntArray(2)
        private val artLoc = IntArray(2)
        init {
            sessionsByParent[parent] = this
            root.addOnAttachStateChangeListener(attachment)
            root.addOnLayoutChangeListener(viewportLayoutListener)
            parent.addOnLayoutChangeListener(viewportLayoutListener)
            view.onFollowRecovery = { detail -> ModernXposedRuntime.log("LyricKt follow recovered song=${document?.id} $detail") }
            com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.registerHost(parent, native, view)
            suppressAllCompeting(includeNative = isWaitingForSong(currentSong.current()?.details?.appleMusicId))
        }

        fun start() {
            if (!disposed) {
                suppressAllCompeting(includeNative = owns || isWaitingForSong(currentSong.current()?.details?.appleMusicId))
                applyHostStyle()
                applyPreferences()
                main.removeCallbacks(tick)
                main.post(tick)
            }
        }
        fun resume() {
            releaseSeek("page resumed")
            discontinuity = true
            val frag = fragmentRef.get()
            if (frag != null) runCatching { reconcileSong?.invoke(frag) }
            val currentId = currentSong.current()?.details?.appleMusicId
            val fragId = frag?.let { runCatching { fragmentSongId?.invoke(it) }.getOrNull() }
            if (document != null && document?.id != currentId) {
                reset(keepNativeSuppressed = isWaitingForSong(currentId))
            } else {
                suppressAllCompeting(includeNative = owns || isWaitingForSong(currentId))
            }
            val direct = latestReadyDocument?.takeIf {
                it.id == currentId && (fragId == null || fragId == currentId)
            }
            if (direct != null && document?.id != currentId) {
                frag?.let { documents[it] = direct }
                submit(direct)
            }
            connectChromeScrollRelay()
            start()
        }
        fun clockChanged(jump: Boolean) { discontinuity = discontinuity || jump; start() }

        fun isForeignLyricChild(child: View): Boolean =
            child !== view && child !== native && !com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isPaneView(child)

        fun shouldSuppressChild(child: View): Boolean =
            child !== view && !com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isPaneView(child)

        fun shouldSuppressNow(child: View): Boolean {
            if (disposed || closed) return false
            if (isForeignLyricChild(child)) return true
            if (child === native) {
                return owns || isWaitingForSong(currentSong.current()?.details?.appleMusicId)
            }
            return false
        }

        fun recordSuppressedVisibility(child: View, value: Int) {
            if (!shouldSuppressChild(child)) return
            suppressedNative[child] = this
            suppressedChildren.getOrPut(child) { SavedChildState(value, child.alpha) }.visibility = value
        }

        fun recordSuppressedAlpha(child: View, value: Float) {
            if (!shouldSuppressChild(child)) return
            suppressedNative[child] = this
            suppressedChildren.getOrPut(child) { SavedChildState(child.visibility, value) }.alpha = value
        }

        fun suppressChild(child: View) {
            if (!shouldSuppressChild(child)) return
            suppressedNative[child] = this
            suppressedChildren.getOrPut(child) { SavedChildState(child.visibility, child.alpha) }
            if (child.visibility != View.GONE) child.visibility = View.GONE
            if (child.alpha != 0f) child.alpha = 0f
        }

        fun suppressAllCompeting(includeNative: Boolean) {
            if (disposed || closed) return
            if (includeNative) suppressChild(native)
            for (index in 0 until parent.childCount) {
                val child = parent.getChildAt(index)
                if (isForeignLyricChild(child)) suppressChild(child)
            }
        }

        fun releaseNativeOnly() {
            if (disposed || owns) return
            val saved = suppressedChildren.remove(native)
            if (suppressedNative[native] === this) suppressedNative.remove(native)
            if (saved != null) {
                // Cold start on a no-lyrics track: the saved state can be
                // captured before the host ever showed the native page
                // (alpha=0/GONE). Restoring that verbatim leaves a blank
                // lyrics page forever; the native placeholder must show.
                native.alpha = if (saved.alpha > 0f) saved.alpha else 1f
                native.visibility = if (saved.visibility == View.GONE) View.VISIBLE else saved.visibility
                ModernXposedRuntime.log(
                    "LyricKt native released savedAlpha=${saved.alpha} savedVis=${saved.visibility}"
                )
            } else if (native.alpha == 0f || native.visibility == View.GONE) {
                native.alpha = 1f
                native.visibility = View.VISIBLE
            }
        }

        private fun suppressCompetingChildren() {
            suppressAllCompeting(includeNative = owns || isWaitingForSong(currentSong.current()?.details?.appleMusicId))
        }

        fun applyPreferences(animate: Boolean = false) {
            if (disposed) return
            val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
            val brightnessKey = Triple(
                policy.highlightBrightness(root.context),
                policy.baseBrightness(root.context),
                policy.auxiliaryBrightness(root.context),
            )
            val spatial = policy.rubyPronunciation(root.context)
            val belowMain = policy.kanjiKanaBelowMain(root.context)
            val layoutOrder = policy.lyricLayoutOrder(root.context)
            val brightnessChanged = brightnessKey != lastBrightnessKey
            val layoutChanged = spatial != lastSpatialPronunciation ||
                belowMain != lastKanjiKanaBelowMain ||
                layoutOrder != lastLineLayoutOrder
            if (!owns || brightnessChanged) {
                lastBrightnessKey = brightnessKey
                view.setTextBrightness(brightnessKey.first, brightnessKey.second, brightnessKey.third)
            }
            if (!owns || layoutChanged) {
                if (animate) contentTransition.cancel(view)
                if (!owns || spatial != lastSpatialPronunciation) {
                    lastSpatialPronunciation = spatial
                    view.setSpatialPronunciation(spatial)
                }
                if (!owns || belowMain != lastKanjiKanaBelowMain) {
                    lastKanjiKanaBelowMain = belowMain
                    view.setKanjiKanaBelowMain(belowMain)
                }
                if (!owns || layoutOrder != lastLineLayoutOrder) {
                    lastLineLayoutOrder = layoutOrder
                    view.setLineLayoutOrder(layoutOrder)
                }
            }
        }

        fun applyHostStyle(fontChanged: Boolean = false) {
            if (disposed) return
            updateViewport()
            view.setFontWeight(hostStyle.weight)
            if (fontChanged) view.refreshTypeface()
        }

        private fun updateViewport() {
            if (disposed) return
            val ctx = root.context
            val config = ctx.resources.configuration
            val isDualPaneHost = (root.parent as? View)?.id == FragmentDualPanePolicy.RIGHT_HOST_ID
            val isTabletLandscape = isDualPaneHost ||
                TabletModeQualifier.isOfficialTabletLandscape(ctx) ||
                (config.orientation == Configuration.ORIENTATION_LANDSCAPE && config.smallestScreenWidthDp >= 600)
            if (!isTabletLandscape) {
                val target = null to hostStyle.typography
                if (lastAppliedViewport != target) {
                    lastAppliedViewport = target
                    view.setViewport(null, hostStyle.typography)
                }
                return
            }
            val laidOut = view.isAttachedToWindow && view.width > 0 && view.height > 0
            val lyricWidth = if (laidOut) view.width else (parent.width - parent.paddingLeft - parent.paddingRight)
            val lyricHeight = if (laidOut) view.height else (parent.height - parent.paddingTop - parent.paddingBottom)
            if (lyricWidth <= 1 || lyricHeight <= 1) return

            val rootView = root.rootView
            val playerId = ctx.resources.getIdentifier("player_root", "id", ModuleConstants.RESOURCE_PACKAGE)
                .takeIf { it != 0 } ?: ctx.resources.getIdentifier("player_root", "id", ctx.packageName)
            val playerView = if (playerId != 0) rootView.findViewById<View>(playerId) ?: rootView else rootView
            val playerWidth = (playerView.width.takeIf { it > 1 } ?: rootView.width.takeIf { it > 1 } ?: ctx.resources.displayMetrics.widthPixels).toFloat()
            val playerHeight = (playerView.height.takeIf { it > 1 } ?: rootView.height.takeIf { it > 1 } ?: ctx.resources.displayMetrics.heightPixels).toFloat()

            val artworkId = ctx.resources.getIdentifier("fullplayerSongImage", "id", ModuleConstants.RESOURCE_PACKAGE)
                .takeIf { it != 0 } ?: ctx.resources.getIdentifier("fullplayerSongImage", "id", ctx.packageName)
            val altArtworkId = ctx.resources.getIdentifier("artwork_image", "id", ModuleConstants.RESOURCE_PACKAGE)
                .takeIf { it != 0 } ?: ctx.resources.getIdentifier("artwork_image", "id", ctx.packageName)
            val artwork = (if (artworkId != 0) rootView.findViewById<View>(artworkId) else null)
                ?.takeIf { it.isShown && it.width > 1 && it.height > 1 }
                ?: (if (altArtworkId != 0) rootView.findViewById<View>(altArtworkId) else null)
                    ?.takeIf { it.isShown && it.width > 1 && it.height > 1 }

            val focusCenter = if (artwork != null) {
                artwork.getLocationOnScreen(artLoc)
                val top = if (laidOut) {
                    view.getLocationOnScreen(rootLoc)
                    rootLoc[1]
                } else {
                    parent.getLocationOnScreen(rootLoc)
                    rootLoc[1] + parent.paddingTop
                }
                val center = artLoc[1] - top + artwork.height * artwork.scaleY / 2f
                kotlin.math.round(center).toFloat().coerceIn(0f, lyricHeight.toFloat())
            } else {
                kotlin.math.round(lyricHeight * 0.42f).coerceIn(0f, lyricHeight.toFloat())
            }

            val metrics = ctx.resources.displayMetrics
            val density = metrics.density.coerceAtLeast(1f)
            val referenceScale = 1.5f
            val mainPx = maxOf(maxOf(playerHeight * 0.05f, playerWidth * 0.025f), 14f * referenceScale)
            val mainDp = mainPx / density
            val minimumSubline = 10f * referenceScale
            val backgroundPx = maxOf(mainPx * 0.7f, minimumSubline)
            val rightPadding = if (playerWidth <= 1600f * referenceScale || playerHeight <= 1000f * referenceScale) 0.08f else 0.15f

            @Suppress("DEPRECATION")
            fun sp(px: Float): Float = if (Build.VERSION.SDK_INT >= 34) {
                TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, px, metrics)
            } else px / (density * config.fontScale.coerceAtLeast(0.5f))

            val tabletTypography = LyricTypography(
                mainTextSizeSp = sp(mainPx),
                backgroundTextSizeSp = sp(backgroundPx),
                translationTextSizeSp = sp(maxOf(mainPx * 0.5f, minimumSubline)),
                pronunciationTextSizeSp = sp(mainPx * 0.5f),
                backgroundTranslationTextSizeSp = sp(maxOf(backgroundPx * 0.5f, minimumSubline)),
                backgroundPronunciationTextSizeSp = sp(backgroundPx * 0.5f),
                lineSpacingDp = (mainDp * 0.8f - 12f).coerceAtLeast(0f),
                leftContentInsetDp = mainDp,
                rightContentInsetDp = mainDp + lyricWidth / density * rightPadding,
                textSizeOffsetSp = hostStyle.typography.textSizeOffsetSp,
                lineSpacingOffsetDp = hostStyle.typography.lineSpacingOffsetDp,
            )
            val target = focusCenter to tabletTypography
            if (lastAppliedViewport != target) {
                lastAppliedViewport = target
                view.setViewport(focusCenter, tabletTypography)
            }
        }

        fun observeExternalSeek(player: Any?, target: Long) {
            if (disposed || !owns || issuingOwnSeek || document?.id != currentSong.current()?.details?.appleMusicId) return
            val sample = sample() ?: return
            if (sample.player !== player) return
            cancelQueuedSeek()
            pendingSeek = Seek(target, sample.position, SystemClock.uptimeMillis())
            armSeekDeadline()
            discontinuity = false
            view.previewSeek(target)
            ModernXposedRuntime.log("LyricKt external seek requested target=$target origin=${sample.position}")
        }

        fun externalSeekCompleted(player: Any?, failure: Throwable?) {
            if (disposed || !owns || issuingOwnSeek || sample()?.player !== player) return
            if (failure != null) { releaseSeek("player rejected seek"); return }
            clockChanged(true)
        }

        private fun armSeekDeadline() { main.removeCallbacks(seekDeadline); main.postDelayed(seekDeadline, 2_500L) }
        private fun releaseSeek(reason: String) {
            if (pendingSeek == null && queuedSeek == null) return
            main.removeCallbacks(seekDeadline)
            pendingSeek = null; cancelQueuedSeek()
            view.cancelSeekPreview()
            runCatching { sample() }.getOrNull()?.let { view.syncPlayback(it.position, it.playing, true) }
            discontinuity = true
            ModernXposedRuntime.log("LyricKt seek gates released: $reason song=${document?.id}")
        }

        private var pendingDocument: Document? = null
        private val applyPending = Runnable {
            val next = pendingDocument ?: return@Runnable
            pendingDocument = null
            if (!disposed && !closed && currentSong.current()?.details?.appleMusicId == next.id) applyDocument(next)
        }

        fun submit(next: Document) {
            if (disposed || pendingDocument == next) return
            main.removeCallbacks(applyPending)
            pendingDocument = null
            if (document == next) return
            if (document?.id == next.id) {
                // Native and plugin deliveries may briefly alternate A -> B -> A.
                // Keep the visible lyrics until a changed document settles.
                pendingDocument = next
                main.postDelayed(applyPending, 1250L)
                return
            }
            applyDocument(next)
        }

        private fun applyDocument(next: Document) {
            if (document?.id != next.id) reset()
            document = next
            prepared = null
            val stamp = ++revision
            parse?.cancel()
            val shared = parsedDocument(next)
            parse = worker.launch {
                try {
                    val song = shared.await()
                    ensureActive()
                    check(song.lines.isNotEmpty()) { "Empty parsed document" }
                    val chatSnapshot = synchronized(subLyricChats) { subLyricChats.toList() }
                    if (owns && baseSong == song && prepared == null && chatSnapshot.isEmpty()) {
                        return@launch
                    }
                    val augmented = ListenTogetherSubLyricInjector.inject(song, chatSnapshot)
                    ensureActive()
                    val result = NativeLyricsView.prepareSong(augmented)
                    withContext(Dispatchers.Main) {
                        if (!disposed && !closed && revision == stamp &&
                            currentSong.current()?.details?.appleMusicId == next.id) {
                            baseSong = song
                            prepared = result
                            ModernXposedRuntime.log("LyricKt document prepared song=${next.id} lines=${song.lines.size}")
                            start()
                        }
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Throwable) { withContext(Dispatchers.Main) {
                    if (!disposed && revision == stamp) {
                        reset(forceReleaseNative = true)
                        ModernXposedRuntime.log("LyricKt TTML parse failed; restored native list", error)
                    }
                } }
            }
        }

        private fun sample(): Sample? {
            val fragment = fragmentRef.get() ?: return null
            val player = playback.method("mediaBrowser").invoke(fragment) ?: return null
            val position = playback.method("mediaPosition").invoke(player) as Long
            if (position < 0) return null
            return Sample(player, position, playback.method("isPlaying").invoke(player) as Boolean)
        }

        private var nextAppearanceCheck = 0L
        private fun syncHostAppearance(fragment: Any, animate: Boolean = false) {
            // Initial installation and replacement always refresh immediately.
            val now = SystemClock.uptimeMillis()
            if (animate && now < nextAppearanceCheck) return
            nextAppearanceCheck = now + 200L
            val adapter = playback.field("nativeAdapter").get(fragment)
            val directDoc = owns && document != null && latestReadyDocument == document
            val auxState = if (directDoc || !owns || lastTranslation == null || lastPronunciation == null) {
                NativeLyricsAuxiliaryControls.selectionState(fragment)
            } else {
                null
            }
            val nextTranslation = if (directDoc && auxState != null) {
                auxState.selected(false)
            } else {
                adapter?.let { playback.field("translationSelected").getBoolean(it) } ?: auxState?.selected(false)
            }
            val nextPronunciation = if (directDoc && auxState != null) {
                auxState.selected(true)
            } else {
                adapter?.let { playback.field("pronunciationSelected").getBoolean(it) } ?: auxState?.selected(true)
            }
            val settings = config.settings()
            val annotationsChanged = nextTranslation != null && nextPronunciation != null &&
                (!owns || nextTranslation != lastTranslation || nextPronunciation != lastPronunciation)
            val blurChanged = !owns || settings.futureBlurEnabled != lastFutureBlurEnabled ||
                settings.lyricBlurRadiusOffsetPx != lastBlurRadiusOffsetPx
            if (animate && (annotationsChanged || blurChanged)) contentTransition.cancel(view)
            if (annotationsChanged) {
                lastTranslation = nextTranslation
                lastPronunciation = nextPronunciation
                view.showAnnotations(nextTranslation!!, nextPronunciation!!)
            }
            if (blurChanged) {
                lastFutureBlurEnabled = settings.futureBlurEnabled
                lastBlurRadiusOffsetPx = settings.lyricBlurRadiusOffsetPx
                view.setDistanceBlur(settings.futureBlurEnabled, settings.lyricBlurRadiusOffsetPx)
            }
            applyPreferences(animate = animate)
        }

        private fun finishChromeScroll() {
            if (!userScrolling) return
            val listener = chromeListener ?: return
            userScrolling = false
            runCatching { playback.method("chromeScrollState").invoke(listener, native, RecyclerView.SCROLL_STATE_IDLE) }
        }

        private fun draw() {
            val doc = document ?: run {
                suppressAllCompeting(includeNative = isWaitingForSong(currentSong.current()?.details?.appleMusicId))
                return
            }
            if (currentSong.current()?.details?.appleMusicId != doc.id) {
                reset(keepNativeSuppressed = isWaitingForSong(currentSong.current()?.details?.appleMusicId))
                return
            }
            val frag = fragmentRef.get()
            val fragId = frag?.let { runCatching { fragmentSongId?.invoke(it) }.getOrNull() }
            if (fragId != null && fragId != doc.id) {
                val nowCheck = SystemClock.uptimeMillis()
                if (nowCheck - lastReconcileAttemptAt >= 1_000L) {
                    lastReconcileAttemptAt = nowCheck
                    runCatching { reconcileSong?.invoke(frag) }
                    val updatedId = currentSong.current()?.details?.appleMusicId
                    if (updatedId != doc.id) {
                        reset(keepNativeSuppressed = isWaitingForSong(updatedId))
                        return
                    }
                }
            }
            suppressCompetingChildren()
            if (queuedSeek != null) return
            val sample = sample() ?: return
            val fragment = fragmentRef.get() ?: return
            val ready = prepared
            if (ready != null) {
                if (!owns) {
                    mount(fragment, ready, sample)
                    prepared = null
                    previous = sample.position; sampledAt = SystemClock.uptimeMillis()
                    wasPlaying = sample.playing; lastPlayer = sample.player
                    discontinuity = false
                    return
                }
                contentTransition.cancel(view)
                syncHostAppearance(fragment, animate = false)
                view.replacePreparedSong(ready)
                prepared = null
            }
            if (!owns) return
            syncHostAppearance(fragment, animate = true)
            suppressCompetingChildren()
            val now = SystemClock.uptimeMillis()
            val pending = pendingSeek
            if (pending != null) {
                val landed = LyricKtPlaybackPolicy.seekLanded(pending.target, pending.origin,
                    sample.position, now - pending.at, discontinuity, sample.playing)
                if (landed || now - pending.at >= 2_500) {
                    pendingSeek = null
                    main.removeCallbacks(seekDeadline)
                    view.confirmSeek(sample.position, sample.playing, if (landed) pending.target else null)
                    ModernXposedRuntime.log("LyricKt seek settled target=${pending.target} actual=${sample.position} confirmed=$landed")
                    discontinuity = false
                } else view.syncPlayback(sample.position, sample.playing)
            } else {
                val jump = discontinuity || sample.player !== lastPlayer ||
                    LyricKtPlaybackPolicy.jumped(previous, sample.position, now - sampledAt, wasPlaying, sample.playing)
                view.syncPlayback(sample.position, sample.playing, jump)
                discontinuity = false
                view.recoverPlaybackFollow()
            }
            previous = sample.position; sampledAt = now; wasPlaying = sample.playing; lastPlayer = sample.player
        }

        private fun mount(fragment: Any, song: NativeLyricsView.PreparedSong, sample: Sample) {
            check(view.parent == null)
            parent.addView(view, FrameLayout.LayoutParams(native.layoutParams as FrameLayout.LayoutParams))
            // Mark ownership before calls that can fail, so reset always removes a partially mounted view.
            owns = true
            suppressCompetingChildren()
            syncHostAppearance(fragment)
            view.setPreparedSong(song, sample.position, sample.playing)
            updateViewport()
            view.onSeek = { target ->
                cancelQueuedSeek(); pendingSeek = null; queuedSeek = target
                armSeekDeadline()
                view.postOnAnimation(seekAfterPreview)
            }
            connectChromeScrollRelay()
            installTapTargetForwarding()
            contentTransition.reveal(view, outgoing = null) {
                !disposed && !closed && owns && document?.id == currentSong.current()?.details?.appleMusicId
            }
            replay[native] = this
            ModernXposedRuntime.log("LyricKt display mounted song=${document?.id}")
        }

        private fun connectChromeScrollRelay() {
            if (!owns || chromeListener != null) return
            runCatching {
                val listeners = playback.field("chromeScrollListeners").get(native) as? List<*>
                val listener = listeners?.firstOrNull(playback.method("chromeScrollState").declaringClass::isInstance)
                    ?: return
                // Borrow the listener without detaching it. The native list is hidden,
                // but AM++ still expects to find it during mount and recovery.
                if (!keepHostListener) playback.method("removeChromeScrollListener").invoke(native, listener)
                chromeListener = listener
                view.addOnScrollListener(scrollRelay)
            }.onFailure { ModernXposedRuntime.log("LyricKt chrome scroll relay unavailable", it) }
        }

        private fun performSeek(target: Long) {
            if (disposed || !owns || currentSong.current()?.details?.appleMusicId != document?.id) return
            val sample = sample() ?: return
            pendingSeek = Seek(target, sample.position, SystemClock.uptimeMillis())
            discontinuity = false
            runCatching {
                issuingOwnSeek = true
                val ready = playback.method("playWhenReady").invoke(sample.player) as Boolean
                playback.method("seek").invoke(sample.player, target)
                if (!ready) playback.method("play").invoke(sample.player)
                issuingOwnSeek = false
            }.onFailure {
                issuingOwnSeek = false
                pendingSeek = null; view.confirmSeek(sample.position, sample.playing)
                main.removeCallbacks(seekDeadline)
                ModernXposedRuntime.log("LyricKt seek failed", it)
            }
            start()
        }

        private fun cancelQueuedSeek() {
            queuedSeek = null; view.removeCallbacks(seekAfterPreview); main.removeCallbacks(issueSeek)
        }

        fun injectChatMessage(message: com.tcrrry.lyrics.listentogether.ListenTogetherManager.ChatMessage): Boolean {
            if (disposed || closed || !owns) return false
            if (com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isActiveIn(parent)) return false
            val base = baseSong ?: return false
            val docId = document?.id ?: return false
            synchronized(subLyricChats) {
                if (subLyricChats.any { it.chatId == message.id }) return true
            }
            val posMs = runCatching { sample()?.position }.getOrNull() ?: previous.coerceAtLeast(0L)
            val lineIndex = ListenTogetherSubLyricInjector.pickTargetLineIndex(base, posMs)
            if (lineIndex < 0) return false
            val formatted = ListenTogetherSubLyricInjector.formatChatLine(message.senderName, message.text)
            val snapshot = synchronized(subLyricChats) {
                subLyricChats += ListenTogetherSubLyricInjector.SubLyricChat(
                    chatId = message.id,
                    lineIndex = lineIndex,
                    text = formatted,
                    receivedPosMs = posMs,
                    arrivedAtUptimeMs = SystemClock.uptimeMillis(),
                )
                while (subLyricChats.size > 20) subLyricChats.removeAt(0)
                subLyricChats.toList()
            }
            worker.launch {
                val preparedSong = runCatching {
                    NativeLyricsView.prepareSong(ListenTogetherSubLyricInjector.inject(base, snapshot))
                }.getOrNull() ?: return@launch
                withContext(Dispatchers.Main) {
                    if (!disposed && !closed && owns && document?.id == docId && baseSong === base) {
                        view.replacePreparedSong(preparedSong)
                    }
                }
            }
            return true
        }

        fun reset(
            animateOut: Boolean = false,
            keepNativeSuppressed: Boolean = false,
            forceReleaseNative: Boolean = false,
        ) {
            if (forceReleaseNative && waitingSongId == document?.id) {
                clearWaitingGate()
            }
            main.removeCallbacks(applyPending)
            pendingDocument = null
            revision++; parse?.cancel(); parse = null; prepared = null; document = null
            baseSong = null
            synchronized(subLyricChats) { subLyricChats.clear() }
            main.removeCallbacks(seekDeadline)
            pendingSeek = null; cancelQueuedSeek(); replay.remove(native)
            contentTransition.close()
            if (owns) {
                owns = false
                ModernXposedRuntime.log("LyricKt display released; native recovery available")
                view.removeOnScrollListener(scrollRelay)
                chromeListener?.let { listener -> runCatching {
                    finishChromeScroll()
                    if (!keepHostListener) playback.method("addChromeScrollListener").invoke(native, listener)
                } }
                userScrolling = false
                chromeListener = null
                removeTapTargetForwarding()
                removeSwipeOverlay()
                view.onSeek = null; view.setSong(null); parent.removeView(view)
            }
            val holdNative = !disposed && !forceReleaseNative && keepNativeSuppressed
            if (holdNative) {
                suppressChild(native)
            } else {
                val savedNative = suppressedChildren.remove(native)
                if (suppressedNative[native] === this) suppressedNative.remove(native)
                if (savedNative != null) {
                    // Same cold-start blank-page guard as releaseNativeOnly:
                    // never restore the native page to alpha=0/GONE.
                    native.alpha = if (savedNative.alpha > 0f) savedNative.alpha else 1f
                    native.visibility = if (savedNative.visibility == View.GONE) View.VISIBLE else savedNative.visibility
                }
            }
            // Never restore foreign host-module views (e.g. AM++ NativeLyricsView) on song
            // reset; keep them suppressed across loading and song switches until close().
            if (disposed) {
                val toRestore = suppressedChildren.entries.map { it.key to it.value }
                suppressedChildren.clear()
                toRestore.forEach { (child, saved) ->
                    if (suppressedNative[child] === this) suppressedNative.remove(child)
                    child.alpha = saved.alpha
                    child.visibility = saved.visibility
                }
            } else {
                suppressAllCompeting(includeNative = holdNative)
            }
            lastTranslation = null; lastPronunciation = null
            lastSpatialPronunciation = null; lastKanjiKanaBelowMain = null; lastLineLayoutOrder = null
            lastFutureBlurEnabled = null; lastBlurRadiusOffsetPx = null; lastBrightnessKey = null
            previous = -1L; lastPlayer = null; discontinuity = true
        }

        override fun close() {
            if (disposed) return
            disposed = true; main.removeCallbacks(tick)
            root.removeOnAttachStateChangeListener(attachment)
            root.removeOnLayoutChangeListener(viewportLayoutListener)
            parent.removeOnLayoutChangeListener(viewportLayoutListener)
            if (sessionsByParent[parent] === this) sessionsByParent.remove(parent)
            com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.unregisterHost(parent)
            contentTransition.close()
            reset(animateOut = false, forceReleaseNative = true); fragmentRef.clear()
        }
    }

    private inline fun onMain(crossinline action: () -> Unit) {
        if (Looper.myLooper() === main.looper) action() else main.post { action() }
    }

    override fun close() { if (!closed) { closed = true; worker.cancel(); registration.close() } }

    companion object {
        private const val WAITING_TIMEOUT_MS = 10_000L
        private val activeBridges = Collections.newSetFromMap(WeakHashMap<PluginLyricKtBridge, Boolean>())

        fun isDisplayingLyrics(): Boolean = activeBridges.any { bridge ->
            !bridge.closed && bridge.sessions.values.any { session ->
                session.displaying && session.view.isShown
            }
        }
    }
}
