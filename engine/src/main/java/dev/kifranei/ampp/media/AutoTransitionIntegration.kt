package dev.kifranei.ampp.media

import android.animation.ValueAnimator
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import com.tcrrry.lyrics.listentogether.ListenTogetherManager
import com.tcrrry.lyrics.sing.AutoTransitionGate
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * 1.4.9.10: Sing separation and the smart audio transition must never run
 * together (dual-renderer crossfade feeds the singleton separation engine
 * two tracks at once; field log 2026-12-20 22:08:57 transition planned 5 s
 * but ended after 781 ms with sink underruns). While separation is running
 * for the current track the audio transition is skipped entirely; the
 * cover dissolve is a purely visual effect and stays allowed.
 */
internal object SingTransitionPolicy {
    fun audioTransitionAllowed(runtimeEnabled: Boolean, separationActive: Boolean): Boolean =
        runtimeEnabled && !separationActive

    fun coverTransitionAllowed(runtimeEnabled: Boolean, animate: Boolean): Boolean =
        runtimeEnabled && animate

    /**
     * 1.5.1.18: mic tapped ON mid-crossfade. Suppression stops the
     * plugin volume drive (doFadeIn/doFadeOut early-return) and
     * maybeStart returns false, so the incoming renderer keeps the
     * last partial fade-in volume for the whole next track (very
     * quiet, no noise). Whenever suppression begins while a fade is
     * in flight the renderer volumes must be finalized first:
     * incoming -> 1, outgoing -> 0.
     */
    fun shouldFinalizeVolumesOnSuppress(
        wasSuppressed: Boolean,
        suppressedNow: Boolean,
        crossfadeInProgress: Boolean,
    ): Boolean = !wasSuppressed && suppressedNow && crossfadeInProgress

    /**
     * 1.5.1.20: prepareForCrossFade can recompute a much shorter plan
     * than the fade the host actually started (field log 2026-12-23
     * 17:54:37: actual-start planned=7s, prepare plan=2s, timeout
     * registered 5s). The timeout finalize then cleared
     * crossfadeInProgress -- and with it the separation-enable gate --
     * at +5.0s while the host fade was still running (outLevel=0.194
     * at +4.0s, planned 7s), so a mic tap at +5.26s leaked through,
     * suppressed the fade and left the next track silent. The
     * finalize timeout must cover the longer of the prepare plan and
     * the actual in-flight fade, plus the usual grace.
     */
    fun effectiveTransitionTimeoutMs(
        preparePlanSec: Int,
        actualPlannedSec: Int,
        actualStarted: Boolean,
    ): Long {
        val effectiveSec = maxOf(
            preparePlanSec,
            if (actualStarted) actualPlannedSec else 0,
        )
        return (effectiveSec * 1000L + 3_000L).coerceIn(4_000L, 15_000L)
    }

    /**
     * 1.5.1.20: a timeout finalize that fires before the actual fade
     * could have ended must defer instead of clearing the gate.
     * Genuine end paths (maybeStart false / reset / seek cancel)
     * clear the actual-transition start first, so they never defer.
     */
    fun shouldDeferTransitionFinalize(elapsedMs: Long, plannedSec: Int): Boolean =
        plannedSec > 0 && elapsedMs < plannedSec * 1000L + 500L
}

internal object AutoMixRescueWindow {
    fun shouldRescue(
        posUs: Long,
        durationUs: Long,
        secondOffsetUs: Long,
        plannedSec: Int,
        seekEnabled: Boolean,
    ): Boolean {
        if (durationUs <= 3_000_000L || posUs < 0L || posUs >= durationUs || plannedSec <= 0) return false
        val remUs = durationUs - posUs
        val maxRescueRemUs = (plannedSec.coerceIn(1, 12) + 2) * 1_000_000L
        if (remUs < 800_000L || remUs > maxRescueRemUs) return false
        val plannedTriggerUs = (durationUs - plannedSec * 1_000_000L).coerceAtLeast(1_000_000L)
        val validSecondOffset = secondOffsetUs in (durationUs - maxRescueRemUs) until durationUs
        val triggerUs = if (seekEnabled) {
            if (validSecondOffset) minOf(secondOffsetUs, plannedTriggerUs) else plannedTriggerUs
        } else {
            if (validSecondOffset) secondOffsetUs else plannedTriggerUs
        }
        return if (seekEnabled) {
            posUs >= triggerUs
        } else {
            posUs in triggerUs..(triggerUs + 2_000_000L)
        }
    }
}

internal object ArtworkCachePolicy {
    fun targetRasterSize(
        viewWidth: Int,
        viewHeight: Int,
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        maxDim: Int = 1400,
    ): Pair<Int, Int> {
        val rawW = maxOf(viewWidth, intrinsicWidth.takeIf { it > 1 } ?: 0).coerceAtLeast(1)
        val rawH = maxOf(viewHeight, intrinsicHeight.takeIf { it > 1 } ?: 0).coerceAtLeast(1)
        val largest = maxOf(rawW, rawH)
        if (largest <= maxDim) return rawW to rawH
        val scale = maxDim.toFloat() / largest.toFloat()
        return (rawW * scale).toInt().coerceAtLeast(1) to (rawH * scale).toInt().coerceAtLeast(1)
    }

    fun shouldCacheBitmap(
        viewWidth: Int,
        viewHeight: Int,
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        existingWidth: Int,
        existingHeight: Int,
    ): Boolean {
        if (viewWidth < 120 || viewHeight < 120) return false
        val hasIntrinsic = intrinsicWidth > 1 && intrinsicHeight > 1
        if (hasIntrinsic && maxOf(viewWidth, viewHeight) >= 360) {
            if (intrinsicWidth < (viewWidth * 0.6f).toInt() && intrinsicHeight < (viewHeight * 0.6f).toInt()) {
                return false
            }
        }
        val (targetW, targetH) = targetRasterSize(viewWidth, viewHeight, intrinsicWidth, intrinsicHeight)
        if (existingWidth > 0 && existingHeight > 0 && targetW <= existingWidth && targetH <= existingHeight) {
            return false
        }
        return true
    }

    fun canUseCachedFallback(
        cachedWidth: Int,
        cachedHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
    ): Boolean {
        if (cachedWidth < 120 || cachedHeight < 120) return false
        if (viewWidth > 1 && viewHeight > 1) {
            return cachedWidth >= (viewWidth * 0.75f).toInt() && cachedHeight >= (viewHeight * 0.75f).toInt()
        }
        return true
    }
}

/**
 * AI DJ 自动过渡（Auto-Transition）主模块。
 *
 * 这是 iOS「自动过渡」功能的 Android 插件实现，不是简单 crossfade：
 *   1. 从 Apple Music 原生 AudioAnalysis 取当前/下一首的 BPM、调性、节拍轴、淡化点、能量；
 *   2. TransitionPlanner 用 Camelot 调性匹配 + BPM 匹配计算最佳淡化时长、速度比、曲线；
 *   3. hook ExoPlayer AudioFadeControl 的 prepareForCrossFade/doCrossFade，注入智能参数；
 *   4. hook setPlaybackParameters，在淡化期间对下一首做 beat match 速度匹配，结束恢复原速；
 *   5. 切歌时封面做淡入+缩放过渡动画。
 *
 * 实验性标注：beat match 的 PlaybackParameters 在双渲染期(fadeIn/fadeOut 同时渲染)的行为
 * 需要真机调试；若速度调整导致音频 glitch，可关闭 speed match（设置里只保留调性+曲线智能）。
 */
internal class AutoTransitionIntegration(
    private val build: TargetBuild,
    private val loader: ClassLoader,
    private val enabled: () -> Boolean,
    private val defaultDurationSec: () -> Int,
    private val speedMatch: () -> Boolean,
    private val animate: () -> Boolean,
    private val skipIntro: () -> Boolean = { false },
    private val useEqualizer: () -> Boolean = { false },
    private val preferAppleCurve: () -> Boolean = { false },
    private val allowAlbumSequential: () -> Boolean = { true },
    private val allowSingleRepeat: () -> Boolean = { true },
    private val allowSeekTrigger: () -> Boolean = { true },
    private val showQueueButton: () -> Boolean = { true },
    private val analysisCacheFile: java.io.File? = null,
    private val onRuntimeToggle: ((Boolean) -> Unit)? = null,
    // Live Sing separation state, consulted at every audio-transition
    // entry point (1.4.9.10). Previously this was folded into [enabled],
    // which is only evaluated at install / host-mix sync, so toggling
    // separation mid-track never actually suppressed the transition.
    private val separationActive: () -> Boolean = { false },
) {
    private val ownStateCall = ThreadLocal<Boolean>()
    @Volatile
    private var activeAnalysisProvider: AudioAnalysisProvider? = null
    private var lastProbeLogMs: Long = 0L
    private var lastVolumeLogMs: Long = 0L
    @Volatile
    private var activeFadeDurationMs: Long = 6_000L

    @Volatile private var hostMixActive = false
    internal fun yieldsToHost() = hostMixActive

    @Volatile private var lastSingSuppressed = false
    /** True while Sing separation is running: skip audio transition, keep cover. */
    internal fun audioSuppressedBySing(): Boolean {
        val suppressed = separationActive()
        if (suppressed != lastSingSuppressed) {
            lastSingSuppressed = suppressed
            flog(
                if (suppressed) {
                    "Sing separation active: smart audio transition skipped (cover dissolve only)"
                } else {
                    "Sing separation inactive: smart audio transition re-armed"
                }
            )
            if (SingTransitionPolicy.shouldFinalizeVolumesOnSuppress(
                    wasSuppressed = !suppressed,
                    suppressedNow = suppressed,
                    crossfadeInProgress = crossfadeInProgress,
                )
            ) {
                // 1.5.1.18: finalize renderer volumes BEFORE the volume
                // drive hooks go silent, otherwise the incoming track
                // stays at the partial fade-in volume all song.
                crossfadeInProgress = false
                val fc = transitionFadeControl
                if (fc != null) {
                    // Capture levels BEFORE driving: .18 logged the
                    // post-drive values, so "was" always read 1.0/0.0.
                    val wasInLevel = fadeFloat("fadeInLevel")
                    val wasOutLevel = fadeFloat("fadeOutLevel")
                    driveRendererVolumes(fc, transitionOutHolder, transitionInHolder, 0f, 1f)
                    flog(
                        "Sing suppressed mid-crossfade: renderer volumes finalized " +
                            "in=1.0 out=0.0 (was inLevel=$wasInLevel " +
                            "outLevel=$wasOutLevel)"
                    )
                } else {
                    flog("Sing suppressed mid-crossfade: no fadeControl captured, volumes not finalized")
                }
                restoreRendererSpeed()
                main.post {
                    if (transitionStartedMs > 0L) endActualTransitionLog()
                    AutoTransitionProgressBar.setTransitionActive(false)
                    AutoMixEqualizer.stop()
                }
            }
        }
        return suppressed
    }

    /** Audio crossfade/seek/EQ/speed may run only when Sing is not separating. */
    private fun audioEnabled(): Boolean =
        SingTransitionPolicy.audioTransitionAllowed(runtimeEnabled, audioSuppressedBySing())

    internal fun observeHostMix(scope: PluginScope) {
        val loader = MediaRuntime.context.javaClass.classLoader ?: return
        val type = runCatching { loader.loadClass("dev.amenhancer.module.hook.AutoMixPlayback") }.getOrNull() ?: return
        val observer = PluginScope()
        scope.onClose(observer::close)
        runCatching {
            val state = type.getDeclaredField("enabled").apply { isAccessible = true }
            fun update(active: Boolean) {
                if (hostMixActive == active) return
                hostMixActive = active
                main.post {
                    if (!scope.isActive || hostMixActive != active) return@post
                    if (active) {
                        crossfadeInProgress = false
                        activePlan = null
                        releaseFadeOverride()
                        AutoTransitionProgressBar.setTransitionActive(false)
                        AutoMixEqualizer.stop()
                    }
                    AutoTransitionUi.syncVisible(!active && showQueueButton())
                    syncExternalEnabled(enabled())
                }
            }
            val work = type.getDeclaredMethod("onWork", Any::class.java)
            MediaRuntime.observeMethod(work, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    update(state.getBoolean(param.thisObject))
                }
            }, observer)
            MediaRuntime.observeMethod(type.getDeclaredMethod("setEnabled", Boolean::class.javaPrimitiveType),
                object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable == null) update(state.getBoolean(param.thisObject))
                    }
                }, observer)
            observer.activate()
            scope.suspended = { hostMixActive }
        }.onFailure { observer.close(); MediaRuntime.log("AM++ AutoMix observer unavailable", it) }
    }

    fun syncExternalEnabled(requested: Boolean) {
        val newState = requested && !hostMixActive
        AutoTransitionUi.syncEnabled(newState)
        if (newState == runtimeEnabled) {
            if (newState && !crossfadeStateApplied) armNativeCrossfadeEngineIfNeeded()
            return
        }
        runtimeEnabled = newState
        if (newState) {
            armNativeCrossfadeEngineIfNeeded()
        } else {
            if (!hostMixActive) releaseFadeOverride()
        }
    }

    fun syncQueueButtonVisible(visible: Boolean) {
        AutoTransitionUi.syncVisible(visible && !hostMixActive)
    }

    private fun effectiveFallbackSec(): Int =
        defaultDurationSec().let { if (it <= 0) 6 else it.coerceIn(2, 20) }

    fun analysisCacheStats(): Pair<Int, Long> =
        activeAnalysisProvider?.cacheStats() ?: AudioAnalysisProvider.readCacheStats(analysisCacheFile)

    fun clearAnalysisCache(): Boolean =
        activeAnalysisProvider?.clearCache() ?: AudioAnalysisProvider.deletePersistedCache(analysisCacheFile)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var activePlan: TransitionPlan? = null

    /**
     * Audio crossfade in flight. Every write is mirrored to
     * [AutoTransitionGate] (1.5.1.19) so SingController can refuse a
     * fresh separation enable for exactly this window (prepare ->
     * maybeStart false / reset / timeout finalize / seek cancel /
     * scope close all clear it here). Separation already on entering
     * the transition suppresses it before this ever turns true.
     */
    @Volatile private var crossfadeInProgress = false
        set(value) {
            field = value
            AutoTransitionGate.setTransitionActive(value)
        }
    @Volatile private var introSkipApplied = false

    private fun isManualSkipOrZeroAuto(): Boolean {
        if (crossfadeInProgress) return false
        val manual = lastDurationMs > 0L && lastDurationMs - lastPositionMs > 15_000L
        // Sing-suppressed track change: no audio plan is computed, so a
        // stale plan duration of 0 must not kill the cover dissolve at a
        // natural track end. Only a genuine manual skip skips the cover.
        if (audioSuppressedBySing()) return manual
        return manual || activePlan?.durationSec == 0
    }
    @Volatile private var transitionFadeControl: Any? = null
    // 1.5.1.18: holders of the in-flight fade, so suppression can
    // finalize renderer volumes (incoming=1, outgoing=0) mid-fade.
    @Volatile private var transitionOutHolder: Any? = null
    @Volatile private var transitionInHolder: Any? = null
    private var transitionStartedMs = 0L
    private var transitionModeName: String = "?"
    private var transitionPlannedSec: Int = 0
    private var transitionOutId: String? = null
    private var transitionInId: String? = null
    private var transitionInStartUs: Long? = null
    private var transitionSampler: Runnable? = null
    private var transitionFieldsDumped = false
    private var lastCueLog = ""
    private var lastAutoSkipLog = ""
    private var speedRenderer: Any? = null
    private var playbackParamsClass: Class<*>? = null
    private val artworkBySong = object : LinkedHashMap<String, android.graphics.Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap>?): Boolean = size > 8
    }
    private var transitionCurve: FadeCurve = FadeCurve.GENTLE
    private var transitionDurationMs: Long = 0L
    @Volatile private var crossfadeStartTimeMs = 0L  // crossfade 开始时间（用于计算正确进度）
    @Volatile private var exoMediaPlayer: Any? = null
    @Volatile private var lastPositionMs: Long = 0L
    @Volatile private var lastDurationMs: Long = 0L
    @Volatile private var runtimeEnabled = false
    @Volatile private var crossfadeStateApplied = false
    private val stateLock = Any()
    private var setCrossFadeStateMethod: Method? = null
    private var setCrossFadeDurationMethod: Method? = null

    // ---- DJ Filter Sweep：V形低通扫频，让过渡听起来像 DJ 混音而非普通淡出淡入 ----
    // 原理：crossfade 期间低通截止频率从 18kHz→800Hz→18kHz（V形），
    // DJ Filter Sweep 已禁用：原地修改 ByteBuffer 会导致 Apple Music AudioTrack 嘶嘶声
    // 等功率音量曲线已通过 calculateFadeInLevel hook 实现，crossfade 期间不碰 PCM 数据

    // ---- 封面动画状态（提升为类成员，供 triggerCoverDissolve 访问）----
    private var coverView: android.widget.ImageView? = null
    private var currentCoverDrawable: android.graphics.drawable.Drawable? = null
    private var lastCoverDrawable: android.graphics.drawable.Drawable? = null
    private var pendingNewCover: android.graphics.drawable.Drawable? = null  // 被阻止的新封面，等 crossfade 开始时溶解
    private var coverDissolve: DissolveDrawable? = null
    private var coverOverlay: android.widget.ImageView? = null
    private var lastCoverBitmap: android.graphics.Bitmap? = null
    private var coverOverlayView: android.widget.ImageView? = null
    private var visualFinalizeRunnable: Runnable? = null
    private var coverRegional: RegionalDissolveDrawable? = null
    private var coverRegionalAnimator: android.animation.ValueAnimator? = null
    private var coverTransition: android.graphics.drawable.TransitionDrawable? = null
    private var coverTransitionTarget: android.graphics.drawable.Drawable? = null
    private var coverOverlayAnimator: android.animation.ValueAnimator? = null
    private var coverAnimator: android.animation.ValueAnimator? = null
    private var noiseBitmap: android.graphics.Bitmap? = null
    @Volatile private var waitingForCover = false
    @Volatile private var waitingCoverSinceMs = 0L
    private val isSettingCover = java.util.WeakHashMap<android.widget.ImageView, Boolean>()
    // 超时兜底：切歌后如果 crossfade 迟迟不开始，允许显示新封面（避免一直停在旧封面）
    private val coverHoldHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var coverHoldRunnable: Runnable? = null
    // 过渡总超时兜底：crossfade 开始后 durationSec+8s 内 maybeStart false 没来就强制结束
    // （否则进度条辉光/封面动画永远卡住——日志铁证：用户切页面后 maybeStart 停止被调用）
    private var transitionEndRunnable: Runnable? = null
    // 抑制 finalize：cancel 旧 animator 时防止其 onAnimationEnd 连带清理刚设置的新 dissolve
    @Volatile private var suppressFinalize = false

    // CrossFadeState 是 @IntDef 注解：AUTOMATIC=0, MANUAL=1, OFF=2
    private val STATE_AUTOMATIC = 0
    private val STATE_OFF = 2
    @Volatile private var previousFadeState = STATE_OFF
    @Volatile private var previousFadeDuration: Int? = null
    // Native engine was forced OFF because Sing started separating; the
    // saved previous state/duration must survive until re-arm.
    @Volatile private var singDisarmedNative = false

    /** Force the host crossfade engine OFF while Sing separates. */
    private fun disarmNativeCrossfadeForSing() {
        if (!crossfadeStateApplied) return
        val player = exoMediaPlayer ?: return
        val setter = setCrossFadeStateMethod ?: return
        synchronized(stateLock) {
            if (!crossfadeStateApplied) return
            crossfadeStateApplied = false
            singDisarmedNative = true
            runCatching {
                ownStateCall.set(true)
                try {
                    setter.invoke(player, STATE_OFF)
                } finally { ownStateCall.remove() }
                flog("setCrossFadeState(2=OFF) disarmed for Sing separation")
            }.onFailure { flog("disarm for Sing failed: $it") }
        }
    }
    private fun releaseFadeOverride() {
        if (!crossfadeStateApplied) return
        crossfadeStateApplied = false
        val player = exoMediaPlayer ?: return
        val setter = setCrossFadeStateMethod ?: return
        runCatching {
            ownStateCall.set(true)
            try {
                previousFadeDuration?.let { setCrossFadeDurationMethod?.invoke(player, it) }
                setter.invoke(player, previousFadeState)
            } finally { ownStateCall.remove(); previousFadeDuration = null }
        }.onFailure { flog("Failed to restore original crossfade state: $it") }
    }

    private fun flog(msg: String) {
        MediaRuntime.log("auto_transition: $msg")
        FileLogger.log(msg)
    }

    fun install(): TargetCapabilityInstall {
        val scope = PluginScope()
        try {
            var applied = 0
            observeHostMix(scope)
            runtimeEnabled = enabled() && !hostMixActive
            FileLogger.init(MediaRuntime.context.application)

            // 反射准备 setter 方法（参数都是 int）
            val exoCls = runCatching { loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer") }.getOrNull()
            if (exoCls != null) {
                setCrossFadeStateMethod = runCatching {
                    exoCls.getDeclaredMethod("setCrossFadeState", Int::class.javaPrimitiveType).apply { isAccessible = true }
                }.getOrNull()
                setCrossFadeDurationMethod = runCatching {
                    exoCls.getDeclaredMethod("setCrossFadeDuration", Int::class.javaPrimitiveType).apply { isAccessible = true }
                }.getOrNull()
            }
            flog("setter state=${setCrossFadeStateMethod != null} duration=${setCrossFadeDurationMethod != null}")

            // ---- 0.5) 防止宿主关闭原生 CrossFadeState：runtimeEnabled 时兜底强制改回 AUTOMATIC(0) ----
            val cfStateHook = setCrossFadeStateMethod
            if (cfStateHook != null) {
                var lastGuardLogMs = 0L
                MediaRuntime.hookMethod(cfStateHook, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        if (ownStateCall.get() == true) return
                        val requested = param.args.getOrNull(0) as? Int ?: return
                        previousFadeState = requested
                        if (runtimeEnabled && audioSuppressedBySing()) {
                            // Sing is separating: never let the host arm its
                            // crossfade engine, whatever it asks for. The
                            // requested state is restored on re-arm.
                            if (requested != STATE_OFF) param.args[0] = STATE_OFF
                            crossfadeStateApplied = false
                            singDisarmedNative = true
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastGuardLogMs > 10_000L) {
                                lastGuardLogMs = now
                                flog("拦截宿主 setCrossFadeState($requested) -> Sing 分离中强制 OFF(2)，仅封面过渡")
                            }
                            return
                        }
                        if (!runtimeEnabled) {
                            if (requested != STATE_AUTOMATIC) crossfadeStateApplied = false
                            return
                        }
                        if (requested != STATE_AUTOMATIC) {
                            param.args[0] = STATE_AUTOMATIC
                            crossfadeStateApplied = true
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastGuardLogMs > 10_000L) {
                                lastGuardLogMs = now
                                flog("拦截宿主 setCrossFadeState($requested) -> 强制维持 AUTOMATIC(0)")
                            }
                        }
                    }
                }, scope).let { if (it) applied++ }
            }

            // ---- 0) UI 注入：队列页 AutoMix 按钮 ----
            val uiScope = PluginScope()
            scope.onClose(uiScope::close)
            uiScope.activate()
            AutoTransitionUi.enabled = runtimeEnabled
            AutoTransitionUi.showButton = !hostMixActive && showQueueButton()
            AutoTransitionUi.onToggle = toggle@{ newState ->
                if (hostMixActive) { AutoTransitionUi.syncEnabled(false); return@toggle }
                runtimeEnabled = newState
                if (newState) {
                    armNativeCrossfadeEngineIfNeeded()
                } else {
                    releaseFadeOverride()
                }
                onRuntimeToggle?.invoke(newState)
                flog("UI toggled -> $newState (persisted, zero-stutter soft gate)")
            }
            val uiInstalled = AutoTransitionUi.install(uiScope, MediaRuntime.context.application, build.packageName)
            if (uiInstalled) applied++
            val pbInstalled = AutoTransitionProgressBar.install(scope, build.packageName)
            if (pbInstalled) applied++

            // ---- 1) 音频分析数据提供者（hook getAudioAnalysis + 主动获取）----
            val analysis = AudioAnalysisProvider(loader, analysisCacheFile)
            activeAnalysisProvider = analysis
            if (analysis.install(scope)) applied++

            // ---- 1.5) 捕获 ExoMediaPlayer 实例（多途径：构造函数 + 多个方法）----
            val exoPlayerCls = runCatching { loader.loadClass("com.apple.android.music.playback.player.ExoMediaPlayer") }.getOrNull()
            if (exoPlayerCls != null) {
                // hook 构造函数
                for (ctor in exoPlayerCls.declaredConstructors) {
                    ctor.isAccessible = true
                    if (MediaRuntime.observeMethod(ctor, object : PluginMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable == null) {
                                exoMediaPlayer = param.thisObject
                                flog("ExoMediaPlayer instance captured via constructor")
                                if (runtimeEnabled) armNativeCrossfadeEngineIfNeeded()
                            }
                        }
                    }, scope)) applied++
                }
                // hook getCrossFadeDuration / getCrossFadeState 作为兜底
                for (methodName in listOf("getCrossFadeDuration", "getCrossFadeState", "getCrossFadeMode")) {
                    val m = runCatching { exoPlayerCls.getDeclaredMethod(methodName) }.getOrNull()
                    m?.isAccessible = true
                    if (m != null && MediaRuntime.observeMethod(m, object : PluginMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable == null && exoMediaPlayer == null) {
                                exoMediaPlayer = param.thisObject
                                flog("ExoMediaPlayer instance captured via $methodName")
                                if (runtimeEnabled) armNativeCrossfadeEngineIfNeeded()
                            }
                        }
                    }, scope)) applied++
                }
                // 记录播放位置/时长，用于区分“自然结束”和“手动切歌”，同时兜底热激活并在中段跳转时取消残留过渡动效。
                for (methodName in listOf("getCurrentPosition", "getDuration")) {
                    val m = runCatching { exoPlayerCls.getDeclaredMethod(methodName) }.getOrNull()
                    m?.isAccessible = true
                    if (m != null && MediaRuntime.observeMethod(m, object : PluginMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            exoMediaPlayer = param.thisObject
                            if (runtimeEnabled && audioSuppressedBySing()) {
                                // Separation started mid-track: disarm the
                                // host engine now, not at track end.
                                disarmNativeCrossfadeForSing()
                            } else if (runtimeEnabled && !crossfadeStateApplied) {
                                armNativeCrossfadeEngineIfNeeded()
                            }
                            val value = (param.result as? Long) ?: return
                            if (methodName == "getCurrentPosition") {
                                val prevPos = lastPositionMs
                                lastPositionMs = value
                                val animActive = crossfadeInProgress || AutoTransitionProgressBar.isTransitionActive()
                                if (animActive && lastDurationMs > 25_000L && value > 15_000L && (lastDurationMs - value) > 18_000L) {
                                    if (kotlin.math.abs(value - prevPos) > 3_000L || !crossfadeInProgress) {
                                        crossfadeInProgress = false
                                        main.post {
                                            if (transitionStartedMs > 0L) endActualTransitionLog()
                                            finalizeCoverTransition()
                                            flog("crossfade cancelled (mid-track seek/position pos=${value / 1000}s/${lastDurationMs / 1000}s)")
                                        }
                                    }
                                }
                            } else {
                                lastDurationMs = value
                            }
                        }
                    }, scope)) applied++
                }
                for (seekMethod in exoPlayerCls.declaredMethods.filter { it.name == "seekTo" }) {
                    seekMethod.isAccessible = true
                    if (MediaRuntime.observeMethod(seekMethod, object : PluginMethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            val seekMs = param.args.firstOrNull { it is Long } as? Long ?: return
                            val animActive = crossfadeInProgress || AutoTransitionProgressBar.isTransitionActive()
                            if (animActive && lastDurationMs > 25_000L && seekMs > 12_000L && (lastDurationMs - seekMs) > 18_000L) {
                                crossfadeInProgress = false
                                main.post {
                                    if (transitionStartedMs > 0L) endActualTransitionLog()
                                    finalizeCoverTransition()
                                    flog("crossfade cancelled (seekTo ${seekMs / 1000}s)")
                                }
                            }
                        }
                    }, scope)) applied++
                }
            } else {
                flog("ExoMediaPlayer class NOT FOUND!")
            }

            // ---- PCM 采集状态（hook AudioTrack.write，本地音频特征提取）----
            // 必须在所有 hook 之前定义，因为 prepareForCrossFade/maybeStart 里都引用 latestLocalAnalysis
            var pcmSamples: ShortArray? = null
            var pcmSampleCount = 0
            var pcmAnalyzed = false
            /** 最近一次本地分析结果，切歌时注入到上一首歌曲 ID 的 localCache。 */
            var latestLocalAnalysis: SongAudioAnalysis? = null
            var latestLocalSongId: String? = null
            var localInjectedForId: String? = null
            val analyzeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            /** 当前播放歌曲 ID（用于 PCM 采集关联）。 */
            var currentSongId: String? = null

            // ---- 2) 核心：hook PlayerAudioFadeControl（正确签名，带 MediaPeriodHolder 参数）----
            val holderCls = runCatching { loader.loadClass("com.google.android.exoplayer2.MediaPeriodHolder") }.getOrNull()
            val fadeCls = runCatching { loader.loadClass("com.apple.android.music.playback.player.PlayerAudioFadeControl") }.getOrNull()
            if (holderCls == null) flog("MediaPeriodHolder class NOT FOUND!")
            if (fadeCls == null) flog("PlayerAudioFadeControl class NOT FOUND!")

            fun methodSig(cls: Class<*>?, name: String, vararg params: Class<*>): Method? {
                val m = runCatching { cls?.getDeclaredMethod(name, *params) }.getOrNull()
                m?.isAccessible = true
                if (m == null) flog("HOOK MISS: $name(${params.joinToString { it.simpleName }})")
                else flog("HOOK OK: $name(${params.joinToString { it.simpleName }})")
                return m
            }

            // prepareForCrossFade(MediaPeriodHolder, MediaPeriodHolder) —— 计算 plan 的时机
            val applePrepare = if (fadeCls != null && holderCls != null)
                methodSig(fadeCls, "prepareForCrossFade", holderCls, holderCls) else null
            if (applePrepare != null) {
                MediaRuntime.hookMethod(applePrepare, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled) return
                        if (audioSuppressedBySing()) {
                            crossfadeInProgress = false
                            setCrossFadeDurationField(param.thisObject, 0)
                            flog("prepareForCrossFade: Sing 分离中，跳过音频过渡（仅封面）")
                            return
                        }
                        // 新的过渡开始：prepare 阶段就要允许跳前奏（此时 period 还没被引擎锁死）
                        introSkipApplied = false
                        // 从 MediaPeriodHolder 获取当前/下一首的音频分析数据（主动调用 getAudioAnalysis）
                        // prepareForCrossFade 触发时 holder 一定就绪（crossfade 已开始），这里能拿到 BPM/调性
                        analysis.updateFromHolders(param.args[0], param.args[1], param.thisObject)
                        // 兜底：current 为 null 时用最近一次本地分析结果
                        if (analysis.current == null && latestLocalAnalysis != null) {
                            analysis.current = latestLocalAnalysis
                            flog("prepareForCrossFade 兜底 current: bpm=${latestLocalAnalysis!!.bpm} key=${latestLocalAnalysis!!.key}")
                        }
                        var plan = TransitionPlanner.plan(analysis.current, analysis.next, defaultDurationSec())
                        plan = applyAppleCue(plan, analysis.current)
                        activePlan = plan
                        if (plan.durationSec <= 0) {
                            crossfadeInProgress = false
                            setCrossFadeDurationField(param.thisObject, 0)
                            flog("prepareForCrossFade: 规划为跳过过渡 (${plan.reason})")
                            return
                        }
                        activeFadeDurationMs = (plan.durationSec * 1000L).coerceAtLeast(800L)
                        if (!crossfadeInProgress) {
                            crossfadeStartTimeMs = android.os.SystemClock.elapsedRealtime()
                        }
                        crossfadeInProgress = true
                        transitionFadeControl = param.thisObject
                        transitionOutHolder = param.args.getOrNull(0)
                        transitionInHolder = param.args.getOrNull(1)
                        BassSwapProcessor.reset()  // 重置低频交换滤波器状态
                        // 播放条辉光和 Mixing 标签的呼吸节奏跟随当前歌曲 BPM
                        // 1.5.1.20: never let a recomputed short prepare
                        // plan shrink the finalize timeout below the
                        // actual in-flight fade (gate leak, see policy).
                        val maxAnimMs = SingTransitionPolicy.effectiveTransitionTimeoutMs(
                            preparePlanSec = plan.durationSec,
                            actualPlannedSec = transitionPlannedSec,
                            actualStarted = transitionStartedMs > 0L,
                        )
                        coverView?.rootView?.let(AutoTransitionProgressBar::setRootView)
                        AutoTransitionProgressBar.setBpm(analysis.current?.bpm)
                        AutoTransitionProgressBar.setTransitionActive(true, maxAnimMs)
                        // 过渡总超时兜底：maxAnimMs 内 maybeStart false 没来就强制结束
                        transitionEndRunnable?.let { coverHoldHandler.removeCallbacks(it) }
                        val endRunnable = Runnable { finalizeCoverTransition() }
                        transitionEndRunnable = endRunnable
                        coverHoldHandler.postDelayed(endRunnable, maxAnimMs)
                        flog("transitionEndTimeout 已注册: ${maxAnimMs / 1000}s")
                        val curSilence = analysis.current?.let { "尾静${"%.1f".format(it.endSilenceSec)}s" } ?: ""
                        val nxtSilence = analysis.next?.let { "首静${"%.1f".format(it.startSilenceSec)}s intro${"%.1f".format(it.introEndSec)}s" } ?: ""
                        flog("plan=${plan.reason} duration=${plan.durationSec}s speed=${plan.speedRatio} cur=${analysis.current?.bpm} nxt=${analysis.next?.bpm} $curSilence $nxtSilence")
                        // 写入引擎字段：prepareForCrossFade 在 maybeStartCrossFading 内部被调用，
                        // 引擎随后读取 crossFadeDuration 字段——在这里写（09:53 验证 crossfade 正常不提前结束）
                        setCrossFadeDurationField(param.thisObject, plan.durationSec)
                        // 非 Apple 曲线模式下 crossingTimeUs 必须置 0：反编译确认该字段是 fadeOut 绝对微秒时间点，
                        // 若写入 durationSec（如 7s）会在 outgoing=200s 时让 doCrossFade 立刻误判为 FADE_IN 阶段。
                        if (!preferAppleCurve()) {
                            writeFieldSafe(param.thisObject, "crossingTimeUs", 0f)
                            syncTransitionsDuration(param.thisObject, activeFadeDurationMs * 1000L)
                        } else {
                            val existingUs = (readFieldSafe(param.thisObject, "crossingTimeUs") as? Number)?.toFloat()
                            flog("crossingTimeUs preserved=${existingUs?.div(1_000_000f)}s (Apple曲线模式)")
                        }
                        // 首静音/Intro 跳过：如果下一首开头有较长静音或 intro，
                        // 反射设置 fadeInPeriodHolder 的起始位置，跳过空白段。
                        // 取首静音和 intro 结束位置的较大值（至少 1 秒才跳过）。
                        val skipSec = activePlan?.introSkipSec ?: 4f
                        if (skipIntro() && skipSec > 1f && !introSkipApplied) {
                            introSkipApplied = true
                            skipNextSongIntro(param.args[1], skipSec)
                            flog("skip intro(prepare): ${"%.1f".format(skipSec)}s (plan ${activePlan?.mode?.name})")
                        }
                        // 只对 fadeIn 单个 renderer 设置速度，避免全局 PlaybackParameters 导致双渲染 AudioTrack glitch。
                        if (plan.needsSpeedMatch && speedMatch()) applyRendererSpeed(param.thisObject, param.args.getOrNull(1), plan.speedRatio)
                    }
                }, scope).let { if (it) applied++ }
            }

            // ---- 封面动画状态已提升为类成员变量（coverView/currentCoverDrawable/lastCoverDrawable/coverDissolve/coverAnimator/noiseBitmap/waitingForCover/isSettingCover）----

            // maybeStartCrossFading(MediaPeriodHolder, MediaPeriodHolder, long)Z —— 观察，true→false 作为 crossfade 结束信号
            val longCls = Long::class.javaPrimitiveType
            val maybeStart = if (fadeCls != null && holderCls != null && longCls != null)
                methodSig(fadeCls, "maybeStartCrossFading", holderCls, holderCls, longCls) else null
            if (maybeStart != null) {
                var lastResult: Boolean? = null
                var lastPlanSec = -1
                MediaRuntime.hookMethod(maybeStart, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        if (runtimeEnabled && audioSuppressedBySing()) {
                            // Keep the song id fresh for cover caching, but
                            // never start the audio crossfade/seek while
                            // Sing separates. Cover dissolve is triggered
                            // by the cover hooks on track change.
                            val resolvedId = param.args.getOrNull(0)?.let { analysis.extractIdFromHolder(it) }
                            if (!resolvedId.isNullOrBlank()) currentSongId = resolvedId
                            param.result = false
                            return
                        }
                        if (runtimeEnabled && ListenTogetherManager.shouldSuspendLocalMix()) {
                            param.result = false
                            return
                        }
                        if (!runtimeEnabled) {
                            return
                        }
                        val fadeControl = param.thisObject
                        // 先保存旧歌曲 ID，再更新当前 ID（切歌时注入需要旧 ID）
                        val prevSongId = currentSongId
                        val resolvedId = param.args.getOrNull(0)?.let { analysis.extractIdFromHolder(it) }
                        if (!resolvedId.isNullOrBlank()) {
                            currentSongId = resolvedId
                        }
                        // 把本地分析结果仅注入一次到对应歌曲 ID，避免每帧刷写与串歌。
                        val localNow = latestLocalAnalysis
                        if (localNow != null) {
                            val targetId = latestLocalSongId ?: currentSongId ?: prevSongId
                            if (!targetId.isNullOrBlank() && targetId != localInjectedForId) {
                                analysis.injectLocalAnalysis(targetId, localNow, fromApple = false)
                                latestLocalSongId = targetId
                                localInjectedForId = targetId
                            }
                        }
                        // maybeStartCrossFading 每帧被调用，只在 holder 变化时重算（切歌时）
                        val changed = analysis.updateFromHoldersIfChanged(param.args[0], param.args[1], fadeControl)
                        // 每次调用都兜底：current 为 null 时用最近分析结果（不只是 changed 时）
                        if (analysis.current == null && latestLocalAnalysis != null) {
                            analysis.current = latestLocalAnalysis
                            flog("用最近分析兜底 current: bpm=${latestLocalAnalysis!!.bpm} key=${latestLocalAnalysis!!.key}")
                        }
                        // 每次都用最新的 current/next 重算 plan（不只是 changed 时）
                        // 因为 current 可能在兜底后才变成非 null，需要立即重算并写入字段
                        if (analysis.current != null) {
                            var plan = TransitionPlanner.plan(analysis.current, analysis.next, defaultDurationSec())
                            plan = applyAppleCue(plan, analysis.current)
                            activePlan = plan
                            AutoTransitionProgressBar.setBpm(analysis.current?.bpm)
                            if (plan.durationSec != lastPlanSec) {
                                lastPlanSec = plan.durationSec
                                setCrossFadeDurationField(fadeControl, plan.durationSec)
                                flog("plan(pre)=${plan.reason} duration=${plan.durationSec}s speed=${plan.speedRatio} cur=${analysis.current?.bpm} nxt=${analysis.next?.bpm}")
                            }
                        }
                        if (changed) {
                            pcmSampleCount = 0
                            pcmAnalyzed = false
                            latestLocalAnalysis = null
                            latestLocalSongId = null
                            localInjectedForId = null
                            if (analysis.current == null && analysis.next == null) {
                                analysis.updateFromHolders(param.args[1], param.args[0], fadeControl)
                            }
                        }
                        val skipPlan = activePlan
                        if (!crossfadeInProgress && skipPlan != null && skipPlan.durationSec <= 0) {
                            val skipSig = "${currentSongId ?: ""}|${skipPlan.reason}"
                            if (skipSig != lastAutoSkipLog) {
                                lastAutoSkipLog = skipSig
                                flog("auto-skip: 跳过本首混音 (${skipPlan.reason})")
                            }
                            param.result = false
                            return
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled || ListenTogetherManager.shouldSuspendLocalMix()) return
                        if (audioSuppressedBySing()) {
                            // No rescue, no progress/EQ, no cover trigger from
                            // here: cover hooks own the visual transition.
                            if (param.result == true) param.result = false
                            lastResult = false
                            return
                        }
                        if (param.result == false && (activePlan?.durationSec ?: 1) > 0) {
                            val fc = param.thisObject
                            val rPos = (param.args.getOrNull(2) as? Long) ?: 0L
                            if (fc != null && tryRescueCrossFadeStart(fc, param.args.getOrNull(0), param.args.getOrNull(1), rPos)) {
                                param.result = true
                            }
                        }
                        val result = param.result as? Boolean
                        if (result != lastResult) {
                            lastResult = result
                            flog("maybeStartCrossFading -> $result")
                            if (result == true && (activePlan?.durationSec ?: 1) > 0) {
                                val planNow = activePlan
                                val fallbackSec = effectiveFallbackSec()
                                val maxAnimMs = ((planNow?.durationSec ?: fallbackSec) * 1000L + 3_000L).coerceIn(4_000L, 13_000L)
                                coverView?.rootView?.let(AutoTransitionProgressBar::setRootView)
                                AutoTransitionProgressBar.setBpm(analysis.current?.bpm)
                                AutoTransitionProgressBar.setTransitionActive(true, maxAnimMs)
                                if (useEqualizer()) {
                                    AutoMixEqualizer.start(
                                        (planNow?.durationSec ?: fallbackSec) * 1000L,
                                        planNow?.eqDepthDb ?: 6f,
                                        planNow?.mode?.name ?: "FILTER_MIX",
                                    )
                                }
                                val skip = planNow?.introSkipSec ?: 0f
                                if (skipIntro() && skip > 1f && !introSkipApplied) {
                                    introSkipApplied = true
                                    skipNextSongIntro(param.args.getOrNull(1), skip)
                                    flog("skip intro(maybeStart): ${"%.1f".format(skip)}s (plan ${planNow?.mode?.name})")
                                }
                                startActualTransitionLog(param.thisObject, param.args.getOrNull(0), param.args.getOrNull(1), planNow)
                                // 音乐过渡开始：触发噪声溶解动画
                                // 封面切换可能发生在 crossfade 开始之后（日志证实差约1秒），
                                // 所以如果 lastCover/pendingNewCover 还没缓存，设置 waitingForCover，等封面切换后补触发
                                val v = coverView
                                val oldCover = lastCoverDrawable
                                val newCover = pendingNewCover
                                flog("cover: maybeStart true, coverView=${v != null} lastCover=${oldCover != null} pendingNew=${newCover != null}")
                                if (isIrregularCover(oldCover) || isIrregularCover(newCover) ||
                                    isIrregularCover(currentCoverDrawable)) {
                                    flog("cover: 异形封面，跳过溶解等待（只智能过渡）")
                                    waitingForCover = false
                                    removeCoverOverlay()
                                    val pending = pendingNewCover
                                    if (v != null && pending != null) {
                                        main.post {
                                            isSettingCover[v] = true
                                            v.setImageDrawable(pending)
                                            isSettingCover[v] = false
                                            currentCoverDrawable = pending
                                            pendingNewCover = null
                                            lastCoverDrawable = null
                                        }
                                    }
                                } else if (true) {
                                    if (v != null && oldCover != null && newCover != null) {
                                        waitingForCover = false
                                        triggerCoverDissolve(v, oldCover, newCover)
                                    } else {
                                        waitingForCover = true
                                        waitingCoverSinceMs = System.currentTimeMillis()
                                        val since = waitingCoverSinceMs
                                        flog("cover: crossfade 已开始但封面未切换，等待 setImageDrawable 后补触发")
                                        // 1.5.1.13: preinstall the old-cover overlay NOW.
                                        // Log 09:23:36: host cleared the cover to null
                                        // 70ms before the new cover arrived and only
                                        // then was the overlay installed, so the cover
                                        // flashed black for ~4 frames. Cover it from
                                        // the moment we start waiting instead.
                                        val waitView = v
                                        val waitOld = currentCoverDrawable
                                            ?: waitView?.drawable?.takeUnless { isBlankArtwork(it) }
                                        if (waitView != null && waitOld != null) {
                                            lastCoverDrawable = waitOld
                                            main.post {
                                                if (waitingForCover && waitingCoverSinceMs == since) {
                                                    runCatching { ensureCoverOverlay(waitView, waitOld) }
                                                }
                                            }
                                        }
                                        armCoverWaitTimeout(since)
                                    }
                                }
                            }
                            // true→false 表示 crossfade 结束；UI 收尾统一投递到主线程，不阻塞音频线程
                            if (result == false && crossfadeInProgress) {
                                crossfadeInProgress = false
                                main.post {
                                    endActualTransitionLog()
                                    finalizeCoverTransition()
                                    flog("crossfade finished (maybeStart false)")
                                }
                            }
                        }
                    }
                }, scope).let { if (it) applied++ }
            }

            // isCrossFadeEnabled()Z —— 确保引擎认为已启用
            val isEnabled = methodSig(fadeCls, "isCrossFadeEnabled")
            if (isEnabled != null) {
                MediaRuntime.hookMethod(isEnabled, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        if (runtimeEnabled && (audioSuppressedBySing() ||
                                ListenTogetherManager.shouldSuspendLocalMix())
                        ) {
                            // Align with Sing's own crossfade guard instead of
                            // fighting it (this hook used to force true).
                            param.result = false
                            return
                        }
                        if (!runtimeEnabled) {
                            return
                        }
                        param.result = true
                    }
                }, scope).let { if (it) applied++ }
            }

            // isTransitionDataAvailable()Z —— 强制走 fallback 路径
            // 有 AudioAnalysis 数据的歌曲，引擎走 Automation 路径（Apple 自己的淡化曲线），
            // crossFadeDuration 完全不参与（日志为证：plan=12s/15s 但实际淡化由 automation 决定）。
            // hook 返回 false → 引擎走 fallback → 用 MediaPlayerContext.getCrossFadeDuration()（我们的智能时长）
            // → LevelComposer 线性淡化。代价：丢失 Apple 的 automation 音量曲线，但获得我们的乐句对齐动态时长。
            val isTransData = methodSig(fadeCls, "isTransitionDataAvailable")
            if (isTransData != null) {
                MediaRuntime.hookMethod(isTransData, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled) return
                        if (audioSuppressedBySing() || !preferAppleCurve()) {
                            param.result = false
                        }
                    }
                }, scope).let { if (it) applied++ }
            }

            // ---- 提升触发率 1) 解锁同专辑连续曲目：areSequentialItems(item1, item2) -> false ----
            // 宿主 canFadeBetweenPeriods 实际调用 PlayerAudioFadeControl$Companion.areSequentialItems，
            // 同时兼容直接挂在 fadeCls 上的签名。
            val companionCls = runCatching {
                loader.loadClass("com.apple.android.music.playback.player.PlayerAudioFadeControl\$Companion")
            }.getOrNull()
            val seqTargets = listOfNotNull(fadeCls, companionCls).flatMap { cls ->
                cls.declaredMethods.filter { it.name == "areSequentialItems" && it.parameterCount == 2 }
                    .onEach { it.isAccessible = true }
            }
            if (seqTargets.isNotEmpty()) {
                var lastBypassLogMs = 0L
                val seqHook = object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !audioEnabled() || !allowAlbumSequential()) return
                        param.result = false
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastBypassLogMs > 10_000L) {
                            lastBypassLogMs = now
                            flog("areSequentialItems -> false（已放行同专辑连续曲目过渡）")
                        }
                    }
                }
                var hookedCount = 0
                for (m in seqTargets) {
                    if (MediaRuntime.hookMethod(m, seqHook, scope)) {
                        applied++
                        hookedCount++
                    }
                }
                if (hookedCount > 0) flog("areSequentialItems hook OK ($hookedCount targets)")
            }

            // ---- 提升触发率 2) 适配单曲循环：areTheSameMediaPeriods(out, in) -> false ----
            val samePeriodMethod = if (fadeCls != null && holderCls != null)
                methodSig(fadeCls, "areTheSameMediaPeriods", holderCls, holderCls) else null
            if (samePeriodMethod != null) {
                var lastRepeatLogMs = 0L
                MediaRuntime.hookMethod(samePeriodMethod, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !audioEnabled() || !allowSingleRepeat() ||
                            ListenTogetherManager.shouldSuspendLocalMix()) return
                        param.result = false
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastRepeatLogMs > 10_000L) {
                            lastRepeatLogMs = now
                            flog("areTheSameMediaPeriods -> false（已放行单曲循环）")
                        }
                    }
                }, scope).let { if (it) { applied++; flog("areTheSameMediaPeriods hook OK") } }
            }

            // ---- 提升触发率 3) canFadeBetweenPeriods 预兜底 & repeatMode==1 放行 ----
            val canFadeMethod = if (fadeCls != null && holderCls != null)
                methodSig(fadeCls, "canFadeBetweenPeriods", holderCls, holderCls) else null
            if (canFadeMethod != null) {
                var lastBlockLogMs = 0L
                var lastPreWarmMs = 0L
                MediaRuntime.hookMethod(canFadeMethod, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        if (runtimeEnabled && (audioSuppressedBySing() ||
                                ListenTogetherManager.shouldSuspendLocalMix())
                        ) {
                            param.result = false
                            return
                        }
                        if (!runtimeEnabled) {
                            return
                        }
                        val fc = param.thisObject ?: return
                        val map = readFieldSafe(fc, "transitionsMap") as? Map<*, *>
                        if (map != null && map.isEmpty()) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - lastPreWarmMs > 4_000L) {
                                lastPreWarmMs = now
                                applyCrossfadeDuration(effectiveFallbackSec())
                            }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled || ListenTogetherManager.shouldSuspendLocalMix()) return
                        if (audioSuppressedBySing()) {
                            param.result = false
                            return
                        }
                        if (param.result != false) return
                        val outHolder = param.args.getOrNull(0)
                        val inHolder = param.args.getOrNull(1)
                        val fc = param.thisObject ?: return
                        val map = readFieldSafe(fc, "transitionsMap") as? Map<*, *>
                        val mapSize = map?.size ?: -1
                        val mp = readFieldSafe(fc, "mediaPlayer")
                        val repeatMode = runCatching {
                            mp?.javaClass?.getMethod("getRepeatMode")?.invoke(mp) as? Int
                        }.getOrNull() ?: -1

                        if (outHolder != null && inHolder != null && mapSize >= 2 &&
                            repeatMode == 1 && allowSingleRepeat()
                        ) {
                            param.result = true
                            return
                        }

                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastBlockLogMs > 8_000L) {
                            lastBlockLogMs = now
                            val outPrep = outHolder?.let { readFieldSafe(it, "prepared") as? Boolean }
                            val inPrep = inHolder?.let { readFieldSafe(it, "prepared") as? Boolean }
                            flog("canFadeBetweenPeriods=false (out=${outHolder != null}, outPrep=$outPrep, in=${inHolder != null}, inPrep=$inPrep, transitionsMap=$mapSize, repeatMode=$repeatMode)")
                        }
                    }
                }, scope).let { if (it) { applied++; flog("canFadeBetweenPeriods hook OK") } }
            }

            // calculateFadeInLevel(F)F —— 等功率交叉淡化曲线（cos²/sin²）
            // 原生用线性或指数曲线，中间点会有音量凹陷。等功率曲线保证重叠区总能量恒定。
            // 只在 crossfade 期间替换，其他场景（播放/暂停淡入淡出）保持原生曲线。
            // 关键修复：fallback 路径（isTransitionDataAvailable=false）下原生进度公式错误
            // （(fadeOut.startPositionUs - fadeInCurrentPos) / duration，startPositionUs=0 → 恒负），
            // 导致 fadeInLevel 恒为 0。这里用 crossfade 已进行时间 / 总时长 计算正确进度。
            val floatCls = Float::class.javaPrimitiveType
            val calcFadeIn = if (floatCls != null) methodSig(fadeCls, "calculateFadeInLevel", floatCls) else null
            if (calcFadeIn != null) {
                MediaRuntime.hookMethod(calcFadeIn, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !audioEnabled()) return
                        if (!crossfadeInProgress) return  // 非 crossfade 期间保持原生曲线
                        val durationMs = (activePlan?.durationSec ?: effectiveFallbackSec()) * 1000L
                        val elapsed = android.os.SystemClock.elapsedRealtime() - crossfadeStartTimeMs
                        val progress = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                        // 等功率淡入：sin²(progress * π/2)，从 0 平滑到 1
                        val equalPower = Math.sin(progress * Math.PI / 2.0).let { it * it }.toFloat()
                        param.result = equalPower
                    }
                }, scope).let { if (it) { applied++; flog("calculateFadeInLevel hook OK（等功率曲线+时间进度）") } }
            }

            // ---- 2.6) 本地音频特征提取（hook AudioTrack.write，不依赖 Apple AudioAnalysis）----
            // DefaultAudioSink hook 不生效（Apple 用 SVMediaCodecAudioRenderer/SVAudioRendererV2，不走 ExoPlayer sink）。
            // 换 AudioTrack.write——所有音频最终都写到这里，无法绕过。从 AudioTrack.getSampleRate/getChannelCount
            // 获取格式。采集当前播放歌曲的 PCM，后台分析，结果在切歌时注入 localCache。
            // 采集 10 秒 PCM：BPM 检测 8 秒以上即可（@120BPM = 16拍=1乐句），
            // 缩短采集时长让下一首在 crossfade 结束后更快被分析，减少 next=null 的窗口
            val TARGET_SECONDS = 10

            runCatching {
                val audioTrackCls = android.media.AudioTrack::class.java
                // write(ByteBuffer audioData, int sizeInBytes, int writeMode) —— 最底层 PCM 入口
                val writeMethod = audioTrackCls.getDeclaredMethod("write",
                    java.nio.ByteBuffer::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
                MediaRuntime.hookMethod(writeMethod, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        // 快速守卫：crossfade 期间或已分析/已有官方分析时不触碰 AudioTrack 属性，避免实时音频线程阻塞与装箱开销
                        if (param.throwable != null || !audioEnabled() || crossfadeInProgress || pcmAnalyzed) return
                        if (analysis.hasAppleAnalysis(currentSongId)) return
                        val track = param.thisObject as? android.media.AudioTrack ?: return
                        val buf = param.args[0] as? java.nio.ByteBuffer ?: return
                        val sizeInBytes = param.args[1] as? Int ?: 0
                        if (sizeInBytes <= 0 || !buf.hasRemaining()) return
                        val sampleRate = runCatching { track.sampleRate }.getOrNull() ?: 44100
                        val channels = runCatching { track.channelCount }.getOrNull() ?: 2
                        // 检测音频格式：ENCODING_PCM_FLOAT=4 时 ByteBuffer 里是 float，不是 short
                        val audioFormat = runCatching { track.audioFormat }.getOrNull() ?: android.media.AudioFormat.ENCODING_PCM_16BIT
                        val isFloatPcm = audioFormat == android.media.AudioFormat.ENCODING_PCM_FLOAT

                        val targetSamples = TARGET_SECONDS * sampleRate * channels
                        val currentBuf = pcmSamples
                        if (currentBuf == null || currentBuf.size < targetSamples) {
                            pcmSamples = ShortArray(targetSamples)
                            pcmSampleCount = 0
                        }
                        val dest = pcmSamples ?: return
                        if (pcmSampleCount >= targetSamples) {
                            pcmAnalyzed = true
                            val pcmCopy = dest.copyOf(pcmSampleCount)
                            val sr = sampleRate
                            val ch = channels
                            val capturedId = currentSongId
                            analyzeExecutor.execute {
                                runCatching {
                                    val result = AudioFeatureExtractor.extract(pcmCopy, sr, ch)
                                    if (result.usable) {
                                        latestLocalAnalysis = result
                                        val injectId = capturedId ?: currentSongId
                                        latestLocalSongId = injectId
                                        localInjectedForId = injectId
                                        injectId?.let { id -> runCatching { analysis.injectLocalAnalysis(id, result, fromApple = false) } }
                                        FileLogger.log("本地分析完成 id=$injectId bpm=${result.bpm} key=${result.key} energy=${result.energy} dance=${result.danceability} beats=${result.beats?.size ?: 0} fmt=${if (isFloatPcm) "float" else "short"}")
                                    } else {
                                        FileLogger.log("本地分析不可用 bpm=${result.bpm} key=${result.key}")
                                    }
                                }.onFailure { FileLogger.log("PCM分析异常: ${it.message}") }
                            }
                            return
                        }
                        // 根据格式零装箱写入原始 ShortArray
                        if (isFloatPcm) {
                            val floatBuf = buf.asFloatBuffer()
                            val floatCount = sizeInBytes / 4
                            val toRead = minOf(floatBuf.remaining(), floatCount, targetSamples - pcmSampleCount)
                            if (toRead <= 0) return
                            val wasEmpty = pcmSampleCount == 0
                            var peak = 0
                            for (i in 0 until toRead) {
                                val s = (floatBuf.get() * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                                dest[pcmSampleCount + i] = s
                                if (wasEmpty) {
                                    val a = kotlin.math.abs(s.toInt())
                                    if (a > peak) peak = a
                                }
                            }
                            if (wasEmpty && peak < 400) return
                            pcmSampleCount += toRead
                        } else {
                            val shortBuf = buf.asShortBuffer()
                            val shortBytes = sizeInBytes / 2
                            val toRead = minOf(shortBuf.remaining(), shortBytes, targetSamples - pcmSampleCount)
                            if (toRead <= 0) return
                            val wasEmpty = pcmSampleCount == 0
                            shortBuf.get(dest, pcmSampleCount, toRead)
                            if (wasEmpty) {
                                var peak = 0
                                for (i in 0 until toRead) {
                                    val a = kotlin.math.abs(dest[pcmSampleCount + i].toInt())
                                    if (a > peak) peak = a
                                }
                                if (peak < 400) return
                            }
                            pcmSampleCount += toRead
                        }
                    }
                }, scope).let { if (it) { applied++; flog("AudioTrack.write hook OK（本地PCM采集已启动）") } }
            }.onFailure { flog("hook AudioTrack.write 失败: ${it.message}") }

            // getCrossFadeDuration()I —— 返回智能时长（秒，int！不是微秒）
            // 注意：PlayerAudioFadeControl 自己的 getCrossFadeDuration() 无人调用（日志为证）；
            // 引擎真正消费的时长来自 MediaPlayerContext.getCrossFadeDuration()（见下方 2.5 hook）。
            // 这里保留仅为兜底防御。
            val appleDuration = methodSig(fadeCls, "getCrossFadeDuration")
            if (appleDuration != null) {
                var lastLoggedSec = -1
                MediaRuntime.hookMethod(appleDuration, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled) return
                        if (audioSuppressedBySing()) {
                            param.result = 0
                            return
                        }
                        // 实时计算，不依赖 activePlan（调用时机可能早于 activePlan 设置）
                        val sec = activePlan?.durationSec
                            ?: TransitionPlanner.plan(analysis.current, analysis.next, defaultDurationSec()).durationSec
                        param.result = sec
                        if (sec != lastLoggedSec) {
                            lastLoggedSec = sec
                            flog("getCrossFadeDuration() -> $sec s (实时计算)")
                        }
                    }
                }, scope).let { if (it) applied++ }
            }

            // ---- 2.5) 真正生效的时长入口：hook BaseMediaPlayerContext.getCrossFadeDuration() ----
            // 反编译确认：BaseMediaPlayerContext 实现读 preferences.getCrossFadeDuration()（Apple 设置）。
            // 注意：prepareForCrossFade 本身不调用此方法，真正调用点在 computeTransitionJob/setCrossFadeState
            // 等预计算阶段，可能早于 activePlan 被设置——因此这里必须实时计算 plan，不能读 activePlan。
            runCatching {
                val baseCtxCls = loader.loadClass("com.apple.android.music.playback.player.BaseMediaPlayerContext")
                val ctxDuration = baseCtxCls.getDeclaredMethod("getCrossFadeDuration").apply { isAccessible = true }
                var lastCtxSec = -1
                MediaRuntime.hookMethod(ctxDuration, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !runtimeEnabled) return
                        if (audioSuppressedBySing()) {
                            param.result = 0
                            if (lastCtxSec != 0) {
                                lastCtxSec = 0
                                flog("MediaPlayerContext.getCrossFadeDuration() -> 0 s (Sing 分离中跳过音频过渡)")
                            }
                            return
                        }
                        // 实时计算 plan：从 analysis.current/next 算动态时长，不依赖 activePlan
                        val sec = activePlan?.durationSec
                            ?: TransitionPlanner.plan(analysis.current, analysis.next, defaultDurationSec()).durationSec
                        param.result = sec
                        if (sec != lastCtxSec) {
                            lastCtxSec = sec
                            flog("MediaPlayerContext.getCrossFadeDuration() -> $sec s (实时计算，引擎真实消费入口)")
                        }
                    }
                }, scope).let { if (it) applied++ }
            }.onFailure { flog("hook BaseMediaPlayerContext.getCrossFadeDuration failed: ${it}") }

            // doFadeIn / doFadeOut：单一真相源接管双路等功率曲线，避免与 doCrossFade/主线程重复下发音量消息及末尾提前 COMPLETED 硬切
            val doFadeInMethod = if (fadeCls != null && holderCls != null && longCls != null)
                methodSig(fadeCls, "doFadeIn", holderCls, longCls) else null
            val doFadeOutMethod = if (fadeCls != null && holderCls != null && longCls != null)
                methodSig(fadeCls, "doFadeOut", holderCls, longCls) else null
            var doFadeInHooked = false
            var doFadeOutHooked = false
            if (doFadeInMethod != null) {
                doFadeInHooked = MediaRuntime.hookMethod(doFadeInMethod, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !audioEnabled() || !crossfadeInProgress || preferAppleCurve()) return
                        val fc = param.thisObject ?: return
                        val holder = param.args.getOrNull(0) ?: return
                        val elapsedMs = android.os.SystemClock.elapsedRealtime() - crossfadeStartTimeMs
                        val step = AutoMixFadeCurve.computeStep(elapsedMs, activeFadeDurationMs, activePlan?.outgoingDuck ?: 1f)
                        sendRendererVolume(fc, holder, step.inVol)
                        param.result = step.reportedIn
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (nowMs - lastVolumeLogMs > 1_500L) {
                            lastVolumeLogMs = nowMs
                            flog("doFadeIn vol: p=${"%.2f".format(step.progress)} in=${"%.2f".format(step.inVol)} out=${"%.2f".format(step.outVol)} repIn=${"%.2f".format(step.reportedIn)} repOut=${"%.2f".format(step.reportedOut)} dur=${activeFadeDurationMs / 1000}s")
                        }
                    }
                }, scope).also { if (it) { applied++; flog("doFadeIn single-source equal-power OK") } }
            }
            if (doFadeOutMethod != null) {
                doFadeOutHooked = MediaRuntime.hookMethod(doFadeOutMethod, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || !audioEnabled() || !crossfadeInProgress || preferAppleCurve()) return
                        val fc = param.thisObject ?: return
                        val holder = param.args.getOrNull(0) ?: return
                        val elapsedMs = android.os.SystemClock.elapsedRealtime() - crossfadeStartTimeMs
                        val step = AutoMixFadeCurve.computeStep(elapsedMs, activeFadeDurationMs, activePlan?.outgoingDuck ?: 1f)
                        sendRendererVolume(fc, holder, step.outVol)
                        param.result = step.reportedOut
                    }
                }, scope).also { if (it) { applied++; flog("doFadeOut single-source equal-power OK") } }
            }

            // reset()V —— 原生引擎释放淡出轨并复位时立即清状态，并切回主线程收尾 UI/动画
            val resetMethod = methodSig(fadeCls, "reset")
            if (resetMethod != null) {
                MediaRuntime.hookMethod(resetMethod, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val hasActive = crossfadeInProgress ||
                            AutoTransitionProgressBar.isTransitionActive() ||
                            coverRegional != null ||
                            coverOverlayView != null
                        if (hasActive) {
                            crossfadeInProgress = false
                            main.post {
                                if (transitionStartedMs > 0L) endActualTransitionLog()
                                finalizeCoverTransition()
                                flog("crossfade finished (reset)")
                            }
                        }
                    }
                }, scope).let { if (it) applied++ }
            }

            // doCrossFade(MediaPeriodHolder, MediaPeriodHolder, long)V —— 仅当 doFadeIn/doFadeOut 未命中时作为兜底驱动
            val appleDo = if (fadeCls != null && holderCls != null && longCls != null)
                methodSig(fadeCls, "doCrossFade", holderCls, holderCls, longCls) else null
            if (appleDo != null) {
                MediaRuntime.hookMethod(appleDo, object : PluginMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (doFadeInHooked && doFadeOutHooked) return
                        if (param.throwable != null || !audioEnabled() || !crossfadeInProgress || preferAppleCurve()) return
                        val fc = param.thisObject ?: return
                        val phaseName = (readFieldSafe(fc, "fadePhase") as? Enum<*>)?.name
                        if (phaseName != "FADE_OUT" && phaseName != "FADE_IN") return

                        val elapsedMs = (android.os.SystemClock.elapsedRealtime() - crossfadeStartTimeMs).coerceAtLeast(0L)
                        val step = AutoMixFadeCurve.computeStep(elapsedMs, activeFadeDurationMs, activePlan?.outgoingDuck ?: 1f)
                        driveRendererVolumes(fc, param.args.getOrNull(0), param.args.getOrNull(1), step.outVol, step.inVol)

                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        if (nowMs - lastVolumeLogMs > 1_500L) {
                            lastVolumeLogMs = nowMs
                            flog("doCrossFade(fallback) vol: p=${"%.2f".format(step.progress)} out=${"%.2f".format(step.outVol)} in=${"%.2f".format(step.inVol)} dur=${activeFadeDurationMs / 1000}s phase=$phaseName")
                        }
                    }
                }, scope).let { if (it) { applied++; flog("doCrossFade equal-power volume drive OK") } }
            }

            // ---- 3) 切歌封面溶解式形变动画（LayerDrawable 交叉淡化+scale）----
            // 时机：setImageDrawable 时缓存新封面但保持旧封面显示；maybeStart true（音乐过渡开始）
            // 时触发溶解；maybeStart false（过渡结束）时确保完成。动画与音乐 crossfade 完全同步。
            val imageId = PluginProfiles.find(build.packageName, build.versionName, build.versionCode)
                ?.document?.optJSONObject("playerRecovery")?.optString("imageId")
            val cachedImageResId = java.util.concurrent.atomic.AtomicInteger(0)
            fun resolveTargetImageId(view: android.view.View): Int {
                val cached = cachedImageResId.get()
                if (cached != 0) return cached
                if (imageId.isNullOrBlank()) return 0
                val resolved = view.resources.getIdentifier(imageId, "id", build.packageName)
                if (resolved != 0) cachedImageResId.set(resolved)
                return resolved
            }
            flog("cover hook: animate=${animate()} imageId=$imageId")
            val setImageDrawable = android.widget.ImageView::class.java.getDeclaredMethod("setImageDrawable", android.graphics.drawable.Drawable::class.java)
            if (animate() && !imageId.isNullOrBlank() && MediaRuntime.hookMethod(setImageDrawable, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null || !runtimeEnabled) return
                    try {
                        val view = param.thisObject as? android.widget.ImageView ?: return
                        if (view.id == android.view.View.NO_ID) return
                        val targetId = resolveTargetImageId(view)
                        if (targetId == 0 || view.id != targetId) {
                            return
                        }
                        if (isSettingCover[view] == true) return  // 正在设置 transition，让原方法执行
                        // 捕获 rootView 给 ProgressBar 用于查找音质标签
                        AutoTransitionProgressBar.setRootView(view.rootView)

                        val newDrawable = param.args[0] as? android.graphics.drawable.Drawable
                        // 全屏播放页打开时，云同步歌曲的封面常常先被宿主清成白色占位，
                        // 再异步加载。仅在缓存分辨率匹配当前视图尺寸时顶上，避免平板端低清糊图。
                        if (coverDissolve == null && pendingNewCover == null) {
                            if (newDrawable != null && !isBlankArtwork(newDrawable)) {
                                val id = currentSongId
                                val existing = id?.let { artworkBySong[it] }?.takeUnless { it.isRecycled }
                                val shouldCache = id != null && !crossfadeInProgress && ArtworkCachePolicy.shouldCacheBitmap(
                                    viewWidth = view.width,
                                    viewHeight = view.height,
                                    intrinsicWidth = newDrawable.intrinsicWidth,
                                    intrinsicHeight = newDrawable.intrinsicHeight,
                                    existingWidth = existing?.width ?: 0,
                                    existingHeight = existing?.height ?: 0,
                                )
                                if (shouldCache && id != null) {
                                    val (w, h) = ArtworkCachePolicy.targetRasterSize(
                                        view.width,
                                        view.height,
                                        newDrawable.intrinsicWidth,
                                        newDrawable.intrinsicHeight,
                                    )
                                    runCatching {
                                        val bmp = drawableToBitmap(newDrawable, w, h)
                                        artworkBySong[id] = bmp
                                        flog("cover: 缓存封面 ${w}x$h song=$id")
                                    }
                                }
                            } else if (!isManualSkipOrZeroAuto() && !waitingForCover && !crossfadeInProgress) {
                                // 1.5.1.13: cache fallback only for a stable
                                // same-song reopen. Log 09:25-09:29:
                                // currentSongId stayed "Peace|Elle Coves"
                                // across frequent manual skips (Sing
                                // suppression keeps the outgoing holder id),
                                // so every white placeholder was filled with
                                // Peace's cover over other tracks' lyrics.
                                // During a switch, fall through to the
                                // block-the-clear guard below instead.
                                val song = currentSongId
                                val bmp = song?.let { artworkBySong[it] }?.takeUnless { it.isRecycled }
                                if (bmp != null && hasVideoLayerNear(view)) {
                                    flog("cover: 视频层存在，白屏占位不使用封面缓存顶替（防静态帧盖视频）")
                                    param.result = null
                                    return
                                }
                                if (bmp != null && ArtworkCachePolicy.canUseCachedFallback(bmp.width, bmp.height, view.width, view.height)) {
                                    isSettingCover[view] = true
                                    view.setImageBitmap(bmp)
                                    view.alpha = 1f
                                    view.imageAlpha = 255
                                    view.visibility = android.view.View.VISIBLE
                                    isSettingCover[view] = false
                                    param.result = null
                                    flog("cover: 白屏占位，使用封面缓存直接显示 ${bmp.width}x${bmp.height} song=$song alpha=${view.alpha}")
                                    return
                                }
                            }
                        }

                        // 1.5.1.14: only block the clear while actually
                        // waiting for a cover / crossfading. .13 also
                        // blocked on isManualSkipOrZeroAuto(), which is
                        // true for most of a song (remaining > 15s), so
                        // collapsing the lyrics page (host rebind clears
                        // artwork_image, 10:28:13 log) entered a fake
                        // cover wait, preinstalled overlays repeatedly
                        // and the 8s timeout then cleared the cover,
                        // leaving the cover page blank.
                        // 1.5.1.13: host clears the cover to null/blank at
                        // track switch, ~70ms before the new cover arrives.
                        // The cache fallback above only helps when the NEW
                        // song is already cached (currentSongId has moved
                        // on), so the clear used to show through as a black
                        // flash. While waiting for the cover / crossfading,
                        // block the clear and keep the old cover (overlay
                        // preinstalled at waiting start) until the real new
                        // cover is captured below.
                        if ((newDrawable == null || isBlankArtwork(newDrawable)) &&
                            (waitingForCover || crossfadeInProgress) &&
                            !hasVideoLayerNear(view) &&
                            pendingNewCover == null && coverDissolve == null &&
                            (currentCoverDrawable != null || lastCoverDrawable != null ||
                                view.drawable != null)
                        ) {
                            val old = lastCoverDrawable ?: currentCoverDrawable ?: view.drawable
                            if (old != null && !isBlankArtwork(old)) {
                                lastCoverDrawable = old
                                coverView = view
                                ensureCoverOverlay(view, old)
                            }
                            if (!waitingForCover) {
                                waitingForCover = true
                                waitingCoverSinceMs = System.currentTimeMillis()
                                armCoverWaitTimeout(waitingCoverSinceMs)
                            }
                            flog("cover: 过渡等待期拦截宿主置空封面（防黑闪）")
                            param.result = null
                            return
                        }

                        // 1.5.1.15: same-song rebind clear (collapsing
                        // lyrics, 11:04 Save Myself blank cover): host
                        // sets null outside any transition and may not
                        // set a cover again for seconds. Keep the cover
                        // already on the view; a real new cover set
                        // afterwards still proceeds normally. No fake
                        // waiting state is entered (the .13 failure).
                        if ((newDrawable == null || isBlankArtwork(newDrawable)) &&
                            !waitingForCover && !crossfadeInProgress &&
                            pendingNewCover == null && coverDissolve == null &&
                            view.drawable != null && !isBlankArtwork(view.drawable) &&
                            !hasVideoLayerNear(view)
                        ) {
                            flog("cover: 同歌 rebind 置空，保留现封面（防空白）")
                            param.result = null
                            return
                        }

                        if (newDrawable != null && isManualSkipOrZeroAuto() &&
                            (coverDissolve != null || coverRegional != null || coverOverlayView != null || pendingNewCover != null || AutoTransitionProgressBar.isTransitionActive())
                        ) {
                            flog("cover: 手动切歌或自动跳过(0s)，立即清理残留过渡动画")
                            finalizeCoverTransition()
                            if (newDrawable !is android.graphics.drawable.LayerDrawable) {
                                currentCoverDrawable = newDrawable.constantState?.newDrawable()?.mutate() ?: newDrawable
                            }
                            return
                        }

                        // 过渡已捕获首张新图/溶解进行中时，后到封面（通常是高清图）记录为最新图，
                        // 阻止宿主直接设置（叠层下保持旧图），动画结束回写最新图而非首张模糊/白图。
                        if (newDrawable != null && recordLatestCoverDuringTransition(view, newDrawable)) {
                            param.result = null
                            return
                        }

                        // 关键：封面溶解动画进行中（coverDissolve != null）时，阻止引擎的 setImageDrawable 调用
                        // 否则引擎会在 crossfade 期间再次设置封面，把我们的 DissolveDrawable 替换掉，动画被打断
                        if (coverDissolve != null) {
                            flog("cover: 动画进行中，阻止 setImageDrawable 调用")
                            param.result = null
                            return
                        }

                        // 异形封面：不扣新封面等溶解，直接切下一首封面
                        // （智能音频过渡照常）。否则跳过溶解后旧封面滞留。
                        if (newDrawable != null && newDrawable !is android.graphics.drawable.LayerDrawable &&
                            !isBlankArtwork(newDrawable) &&
                            (isIrregularCover(currentCoverDrawable) || isIrregularCover(newDrawable) ||
                                isIrregularCover(view.drawable))) {
                            flog("cover: 异形封面，直接切换新封面（不溶解，只智能过渡）")
                            removeCoverOverlay()
                            pendingNewCover = null
                            lastCoverDrawable = null
                            waitingForCover = false
                            currentCoverDrawable = newDrawable.constantState?.newDrawable()?.mutate() ?: newDrawable
                            return
                        }

                        // 核心逻辑：切歌时阻止新封面直接显示，保持旧封面，等 crossfade 开始时再做溶解
                        // 否则会"先闪一下新封面，再闪回旧封面开始动画"
                        if (newDrawable != null && newDrawable !is android.graphics.drawable.LayerDrawable) {
                            if (currentCoverDrawable != null && currentCoverDrawable !== newDrawable && pendingNewCover == null) {
                                // 手动切歌或本首自动跳过混音（0s）：直接显示新封面，不滞留旧图。
                                if (isManualSkipOrZeroAuto()) {
                                    flog("cover: 手动切歌或自动跳过(0s)，跳过过渡动画")
                                    if (coverRegional != null || coverOverlayView != null || AutoTransitionProgressBar.isTransitionActive()) {
                                        finalizeCoverTransition()
                                    }
                                    currentCoverDrawable = newDrawable.constantState?.newDrawable()?.mutate() ?: newDrawable
                                    return
                                }
                                // 这是一次封面切换：缓存旧封面和新封面，阻止引擎设置新封面
                                lastCoverDrawable = currentCoverDrawable
                                lastCoverDrawable?.let { old -> ensureCoverOverlay(view, old) }
                                pendingNewCover = newDrawable.constantState?.newDrawable()?.mutate() ?: newDrawable
                                coverView = view
                                flog("cover: 切歌，阻止新封面直接显示，保持旧封面，等待 crossfade 开始溶解")

                                // 取消之前的超时兜底
                                coverHoldRunnable?.let { coverHoldHandler.removeCallbacks(it) }
                                // 超时兜底：如果 8 秒内 crossfade 还没开始，就允许显示新封面（避免一直停在旧封面）
                                val holdView = view
                                val runnable = Runnable {
                                    runCatching {
                                        // pendingNewCover 可能已被后到的高清图更新，超时显示最新图，
                                        // 不能再用捕获时的旧引用做 identity 判断（否则永不触发）。
                                        val latest = pendingNewCover
                                        if (coverDissolve == null && coverRegional == null && !crossfadeInProgress && latest != null) {
                                            flog("cover: 超时兜底，允许显示新封面（最新图）")
                                            isSettingCover[holdView] = true
                                            holdView.setImageDrawable(latest)
                                            currentCoverDrawable = latest
                                            isSettingCover[holdView] = false
                                            pendingNewCover = null
                                            lastCoverDrawable = null
                                        }
                                    }
                                }
                                coverHoldRunnable = runnable
                                coverHoldHandler.postDelayed(runnable, 8000)

                                // 封面已经切换：无论引擎是否走 maybeStartCrossFading，都立即做视觉过渡。
                                // 真机日志：部分曲目 maybeStartCrossFading 始终 false（引擎硬切），
                                // 只等它会导致“封面直接跳新图/白闪”，没有任何动画。
                                val v = view
                                val old = lastCoverDrawable
                                val new = pendingNewCover
                                if (old != null && new != null) {
                                    waitingForCover = false
                                    view.post {
                                        runCatching { triggerCoverDissolve(v, old, new) }
                                    }
                                } else if (waitingForCover && crossfadeInProgress) {
                                    waitingForCover = false
                                    view.post {
                                        runCatching {
                                            if (old != null && new != null) triggerCoverDissolve(v, old, new)
                                        }
                                    }
                                }
                                // 阻止引擎设置新封面（保持旧封面显示）
                                param.result = null
                                return
                            }
                            // 非切换场景（首次设置封面、或同一张封面）：让原方法正常执行，
                            // 执行后更新 currentCoverDrawable（否则它永远是 null，后续切歌无法缓存 lastCover）
                            if (newDrawable != null && newDrawable !is android.graphics.drawable.LayerDrawable && currentCoverDrawable == null) {
                                val newRef = newDrawable
                                view.post {
                                    runCatching {
                                        val actual = view.drawable
                                        currentCoverDrawable = if (actual != null && actual !is android.graphics.drawable.LayerDrawable) {
                                            actual.constantState?.newDrawable()?.mutate() ?: actual
                                        } else {
                                            newRef.constantState?.newDrawable()?.mutate() ?: newRef
                                        }
                                        flog("cover: currentCoverDrawable 已更新（首次设置）")
                                    }
                                }
                            }
                        }
                        // 让原方法正常执行（不阻止封面替换）
                        return
                    } catch (e: Throwable) {
                        flog("cover: 缓存异常 ${e.message}")
                    }
                }
            }, scope)) applied++

            // 真机日志：切歌时 artwork_image 的 setImageDrawable 参数经常是 null（new=false），
            // 新封面实际通过 setImageBitmap 设置，导致上面的 hook 完全漏掉切歌。
            // 这里补一个 setImageBitmap hook，并把封面过渡解耦（不依赖 maybeStartCrossFading）。
            // 注意：原先的全局 ImageView.setImageDrawable cachedArtwork observer 仅写入从不读取，
            // 且在主线程对每个 ImageView 抛 NotFoundException/分配 Bitmap，已移除。
            runCatching {
                val setImageBitmap = android.widget.ImageView::class.java.getDeclaredMethod(
                    "setImageBitmap", android.graphics.Bitmap::class.java,
                )
                if (animate() && !imageId.isNullOrBlank()) {
                    val hooked = MediaRuntime.hookMethod(setImageBitmap, object : PluginMethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null || !runtimeEnabled) return
                            val view = param.thisObject as? android.widget.ImageView ?: return
                            if (view.id == android.view.View.NO_ID) return
                            val targetId = resolveTargetImageId(view)
                            if (targetId == 0 || view.id != targetId) return
                            if (view.width < 120 || view.height < 120) return
                            if (isSettingCover[view] == true || coverDissolve != null) return
                            val bitmap = param.args[0] as? android.graphics.Bitmap
                            // 1.5.1.13: same black-flash guard as
                            // setImageDrawable: a null/blank bitmap during
                            // the cover wait must not clear the old cover,
                            // and must not be captured as the "new" cover
                            // to dissolve to.
                            if ((bitmap == null || isBlankBitmap(bitmap)) &&
                                (waitingForCover || crossfadeInProgress || pendingNewCover != null) &&
                                !hasVideoLayerNear(view)
                            ) {
                                val old = lastCoverDrawable ?: currentCoverDrawable ?: view.drawable
                                if (old != null && !isBlankArtwork(old)) {
                                    lastCoverDrawable = old
                                    coverView = view
                                    ensureCoverOverlay(view, old)
                                }
                                flog("cover: 过渡等待期拦截空白 bitmap（防黑闪）")
                                param.result = null
                                return
                            }
                            if (bitmap == null) {
                                // 1.5.1.15: same rebind-clear guard.
                                if (!waitingForCover && !crossfadeInProgress &&
                                    pendingNewCover == null &&
                                    view.drawable != null && !isBlankArtwork(view.drawable) &&
                                    !hasVideoLayerNear(view)
                                ) {
                                    flog("cover: 同歌 rebind 空 bitmap，保留现封面（防空白）")
                                    param.result = null
                                }
                                return
                            }
                            val incoming = android.graphics.drawable.BitmapDrawable(view.resources, bitmap)
                            // 过渡进行中后到的高清图：记录为最新图，不要当成又一次切歌重新捕获，
                            // 否则溶解结束仍回写首张模糊/白图，这张高清图被 param.result 吞掉。
                            if ((pendingNewCover != null || coverRegional != null) && !isManualSkipOrZeroAuto()) {
                                if (!isBlankBitmap(bitmap)) {
                                    recordLatestCoverDuringTransition(view, incoming)
                                } else {
                                    flog("cover: 过渡期间到达空白 bitmap，保留已捕获封面")
                                }
                                param.result = null
                                return
                            }
                            val previous = view.drawable ?: return
                            if (isManualSkipOrZeroAuto()) {
                                if (coverRegional != null || coverOverlayView != null || pendingNewCover != null || AutoTransitionProgressBar.isTransitionActive()) {
                                    finalizeCoverTransition()
                                }
                                currentCoverDrawable = incoming.constantState?.newDrawable()?.mutate() ?: incoming
                                flog("cover: 手动切歌或自动跳过(0s)(setImageBitmap)，跳过过渡动画")
                                return
                            }
                            val oldCopy = previous.constantState?.newDrawable()?.mutate() ?: previous
                            val newCopy = incoming.constantState?.newDrawable()?.mutate() ?: incoming
                            lastCoverDrawable = oldCopy
                            ensureCoverOverlay(view, oldCopy)
                            pendingNewCover = newCopy
                            currentCoverDrawable = oldCopy
                            coverView = view
                            waitingForCover = false
                            AutoTransitionProgressBar.setRootView(view.rootView)
                            param.result = null
                            view.post { runCatching { triggerCoverDissolve(view, oldCopy, newCopy) } }
                            flog("cover: setImageBitmap -> fallback dissolve (old=${previous.javaClass.simpleName})")
                        }
                    }, scope)
                    if (hooked) applied++
                }
            }.onFailure { flog("cover: setImageBitmap hook failed: ${it.message}") }

            scope.onClose {
                runtimeEnabled = false
                crossfadeInProgress = false
                AutoTransitionProgressBar.setTransitionActive(false)
                if (!hostMixActive) releaseFadeOverride()
                AutoMixEqualizer.stop()
                activeAnalysisProvider = null
                analysis.close()
                analyzeExecutor.shutdownNow()
            }
            scope.activate()
            return TargetCapabilityInstall.Active(
                "AI DJ 自动过渡已启用：音频分析接入 + Camelot 调性匹配 + BPM 变速匹配 + 智能淡化曲线" +
                    if (applied > 0) "（$applied 处 hook）" else "（hook 未命中，可能版本不兼容）")
        } catch (error: Throwable) { scope.close(); throw error }
    }

    /** 在淡化期间对下一首设置播放速度（beat match）。通过 ExoMediaPlayer.player 字段拿 ExoPlayer 实例。 */
    private fun applySpeedMatch(ratio: Float) {
        val holder = exoMediaPlayer ?: return
        runCatching {
            val playerField = holder.javaClass.getDeclaredField("player").apply { isAccessible = true }
            val exoPlayer = playerField.get(holder) ?: return
            val paramsClass = loader.loadClass("com.google.android.exoplayer2.PlaybackParameters")
            // 优先 (speed, pitch) 构造，pitch=1 保持音调不变；失败回退单参数 (speed)
            val params = runCatching {
                paramsClass.getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                    .newInstance(ratio, 1f)
            }.getOrElse {
                paramsClass.getConstructor(Float::class.javaPrimitiveType).newInstance(ratio)
            }
            exoPlayer.javaClass.getMethod("setPlaybackParameters", paramsClass).invoke(exoPlayer, params)
            flog("beat match applied speed=%.2f pitch=1.0".format(ratio))
        }.onFailure { flog("speed match failed: ${it}") }
    }

    /** 淡化结束后恢复原速。 */
    private fun restoreSpeed() {
        val holder = exoMediaPlayer ?: return
        runCatching {
            val playerField = holder.javaClass.getDeclaredField("player").apply { isAccessible = true }
            val exoPlayer = playerField.get(holder) ?: return
            val paramsClass = loader.loadClass("com.google.android.exoplayer2.PlaybackParameters")
            val params = runCatching {
                paramsClass.getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                    .newInstance(1f, 1f)
            }.getOrElse {
                paramsClass.getConstructor(Float::class.javaPrimitiveType).newInstance(1f)
            }
            exoPlayer.javaClass.getMethod("setPlaybackParameters", paramsClass).invoke(exoPlayer, params)
            flog("playback speed restored to 1.0")
        }.onFailure { flog("speed restore failed: ${it}") }
    }

    private fun tryRescueCrossFadeStart(
        fc: Any,
        fadeOutHolder: Any?,
        fadeInHolder: Any?,
        rendererPosUs: Long,
    ): Boolean {
        if (audioSuppressedBySing()) return false
        if (fadeOutHolder == null || fadeInHolder == null) return false
        val phaseObj = readFieldSafe(fc, "fadePhase") ?: return false
        if ((phaseObj as? Enum<*>)?.name != "IDLE") return false

        val prepared = (readFieldSafe(fadeInHolder, "prepared") as? Boolean) == true
        if (!prepared) return false

        val periodPosUs = runCatching {
            fadeOutHolder.javaClass.getMethod("toPeriodTime", Long::class.javaPrimitiveType)
                .invoke(fadeOutHolder, rendererPosUs) as? Long
        }.getOrNull()
        val posUs = when {
            periodPosUs != null && periodPosUs >= 0L -> periodPosUs
            lastPositionMs > 0L -> lastPositionMs * 1000L
            else -> return false
        }

        val info = readFieldSafe(fadeOutHolder, "info")
        val infoDurUs = (info?.let { readFieldSafe(it, "durationUs") } as? Long)?.takeIf { it > 3_000_000L }
        val itemDurUs = if (infoDurUs == null && lastDurationMs <= 3_000L) {
            runCatching {
                val mp = readFieldSafe(fadeOutHolder, "mediaPeriod")
                val item = mp?.let { readFieldSafe(it, "mediaItem") }
                (item?.javaClass?.getMethod("getDuration")?.invoke(item) as? Long)?.takeIf { it > 3_000L }?.times(1000L)
            }.getOrNull()
        } else null
        val durationUs = infoDurUs ?: lastDurationMs.takeIf { it > 3_000L }?.times(1000L) ?: itemDurUs ?: return false
        val remUs = durationUs - posUs

        val plannedSec = activePlan?.durationSec ?: effectiveFallbackSec()
        val secondOffsetUs = (readFieldSafe(fc, "secondTrackOffsetUs") as? Long) ?: 0L
        val seekEnabled = allowSeekTrigger()
        if (!AutoMixRescueWindow.shouldRescue(posUs, durationUs, secondOffsetUs, plannedSec, seekEnabled)) return false

        val actualSec = (remUs / 1_000_000L).toInt().coerceIn(1, plannedSec.coerceAtLeast(1))
        val fadeOutPhase = phaseObj.javaClass.enumConstants
            ?.firstOrNull { (it as? Enum<*>)?.name == "FADE_OUT" } ?: return false

        crossfadeInProgress = true
        transitionFadeControl = fc
        transitionOutHolder = fadeOutHolder
        transitionInHolder = fadeInHolder
        crossfadeStartTimeMs = android.os.SystemClock.elapsedRealtime()
        activeFadeDurationMs = (actualSec * 1000L).coerceAtLeast(800L)

        writeFieldSafe(fc, "secondTrackOffsetUs", posUs)
        writeFieldSafe(fc, "crossingTimeUs", if (preferAppleCurve()) (posUs + actualSec * 500_000L).toFloat() else 0f)
        syncTransitionsMap(fc, posUs, activeFadeDurationMs * 1000L)
        setCrossFadeDurationField(fc, actualSec)
        val curPlan = activePlan
        if (curPlan != null && curPlan.durationSec > actualSec) {
            activePlan = curPlan.copy(durationSec = actualSec)
        }
        writeFieldSafe(fc, "fadePhase", fadeOutPhase)
        writeFieldSafe(fc, "lastMsgTs", System.currentTimeMillis())

        flog("maybeStart 兜底拉起 FADE_OUT: pos=${posUs / 1_000_000L}s/${durationUs / 1_000_000L}s rem=${actualSec}s (origOffset=${secondOffsetUs / 1_000_000L}s)")
        return true
    }

    private fun syncTransitionsDuration(fc: Any, durationUs: Long) {
        val map = readFieldSafe(fc, "transitionsMap") as? Map<*, *> ?: return
        for ((k, v) in map) {
            val keyName = (k as? Enum<*>)?.name ?: continue
            if (v != null && (keyName == "FADE_OUT" || keyName == "FADE_IN")) {
                writeFieldSafe(v, "durationUs", durationUs)
            }
        }
    }

    private fun syncTransitionsMap(fc: Any, startUs: Long, durationUs: Long) {
        val map = readFieldSafe(fc, "transitionsMap") as? Map<*, *> ?: return
        for ((k, v) in map) {
            val keyName = (k as? Enum<*>)?.name ?: continue
            if (v != null && (keyName == "FADE_OUT" || keyName == "FADE_IN")) {
                writeFieldSafe(v, "startUs", startUs)
                writeFieldSafe(v, "durationUs", durationUs)
            }
        }
    }

    private fun sendRendererVolume(fc: Any, holder: Any?, vol: Float) {
        if (holder == null) return
        val renderers = readFieldSafe(fc, "renderers") as? Array<*> ?: return
        runCatching {
            val idx = holder.javaClass.getMethod("getRendererIdx").invoke(holder) as? Int ?: return@runCatching
            val r = renderers.getOrNull(idx) ?: return@runCatching
            r.javaClass.getMethod("handleMessage", Int::class.javaPrimitiveType, Any::class.java)
                .invoke(r, 2, java.lang.Float.valueOf(vol.coerceIn(0f, 1f)))
        }
    }

    private fun driveRendererVolumes(fc: Any, outHolder: Any?, inHolder: Any?, outVol: Float, inVol: Float) {
        sendRendererVolume(fc, outHolder, outVol)
        sendRendererVolume(fc, inHolder, inVol)
        setFloatField(fc, "fadeOutLevel", outVol)
        setFloatField(fc, "fadeInLevel", inVol)
    }

    private fun readFieldSafe(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: Throwable) {
                c = c.superclass
            }
        }
        return null
    }

    private fun writeFieldSafe(target: Any, name: String, value: Any?): Boolean {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return true
            } catch (_: Throwable) {
                c = c.superclass
            }
        }
        return false
    }

    /** 接管时保存原生状态与时长，关闭或让位时恢复。 */
    private fun armNativeCrossfadeEngineIfNeeded() {
        if (hostMixActive || !runtimeEnabled || audioSuppressedBySing()) return
        synchronized(stateLock) {
            if (crossfadeStateApplied) return
            val holder = exoMediaPlayer ?: return
            val setter = setCrossFadeStateMethod ?: return
            crossfadeStateApplied = true
            if (!singDisarmedNative) {
                previousFadeState = runCatching { holder.javaClass.getMethod("getCrossFadeState").invoke(holder) as Int }
                    .getOrDefault(previousFadeState)
                previousFadeDuration = runCatching { holder.javaClass.getMethod("getCrossFadeDuration").invoke(holder) as Int }.getOrNull()
            }
            singDisarmedNative = false
            val armed = runCatching {
                ownStateCall.set(true)
                try {
                    setter.invoke(holder, STATE_AUTOMATIC)
                    flog("setCrossFadeState(0=AUTOMATIC) armed OK")
                } finally {
                    ownStateCall.remove()
                }
            }.onFailure {
                crossfadeStateApplied = false
                flog("setCrossFadeState failed: ${it}")
            }.isSuccess
            if (armed) {
                applyCrossfadeDuration(effectiveFallbackSec())
            }
        }
    }

    /**
     * 设置原生引擎的 crossfade 时长（秒）——仅启动时调用（此时无 crossfade 在进行）。
     */
    private fun applyCrossfadeDuration(sec: Int) {
        if (audioSuppressedBySing()) return
        val holder = exoMediaPlayer ?: return
        runCatching {
            setCrossFadeDurationMethod?.invoke(holder, sec)
            flog("setCrossFadeDuration($sec s) OK (启动默认)")
        }.onFailure { flog("setCrossFadeDuration failed: ${it}") }
    }

    /**
     * 直接反射写 PlayerAudioFadeControl.crossFadeDuration 私有字段（秒）。
     *
     * 关键时序：maybeStartCrossFading 每帧被调用，引擎在内部读取 crossFadeDuration 字段决定淡化。
     * 在 maybeStartCrossFading 的 before hook 里（引擎读取字段前）写入智能时长，
     * 原生引擎本次 crossfade 就会用这个时长。
     */
    private fun setCrossFadeDurationField(fadeControl: Any?, sec: Int) {
        if (fadeControl == null) return
        runCatching {
            val f = fadeControl.javaClass.getDeclaredField("crossFadeDuration")
            f.isAccessible = true
            f.setInt(fadeControl, sec)
            flog("crossFadeDuration field -> ${sec}s (maybeStart before, 引擎读取前)")
        }.onFailure { flog("setCrossFadeDurationField failed: ${it}") }
    }

    /**
     * 触发封面噪声溶解动画。
     * @param oldCover 旧封面（上一首）
     * @param newCover 新封面（下一首，从 pendingNewCover 取，因为引擎的 setImageDrawable 被阻止了）
     */
    private fun isBlankBitmap(bmp: android.graphics.Bitmap): Boolean {
        var sum = 0L; var sum2 = 0L; var n = 0
        val stepX = (bmp.width / 12).coerceAtLeast(1)
        val stepY = (bmp.height / 12).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                val v = ((android.graphics.Color.red(c) + android.graphics.Color.green(c) + android.graphics.Color.blue(c)) / 3)
                sum += v; sum2 += v.toLong() * v; n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return true
        val mean = sum.toDouble() / n
        val varv = (sum2.toDouble() / n) - mean * mean
        return mean > 242 && varv < 40
    }

    private fun viewToBitmap(view: android.view.View): android.graphics.Bitmap {
        val w = view.width.coerceAtLeast(1)
        val h = view.height.coerceAtLeast(1)
        val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        return bitmap
    }

    private fun drawableToBitmap(drawable: android.graphics.drawable.Drawable, w: Int, h: Int): android.graphics.Bitmap {
        val bitmap = android.graphics.Bitmap.createBitmap(w.coerceAtLeast(1), h.coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(canvas)
        return bitmap
    }

    /**
     * 触发封面“积雪融化”式分区溶解：旧封面→新封面不是整体 alpha，而是按 FBM 噪声阈值
     * 一块一块切换，区域之间用羽化过渡。
     */
    private fun scheduleVisualFinalize(delayMs: Long) {
        visualFinalizeRunnable?.let { coverHoldHandler.removeCallbacks(it) }
        val r = Runnable {
            if (crossfadeInProgress) return@Runnable  // 音频还在过渡，交给 maybeStart false 收尾
            finalizeCoverTransition()
        }
        visualFinalizeRunnable = r
        coverHoldHandler.postDelayed(r, delayMs)
    }

    /** 1.5.1.13: if no new cover ever arrives (no-artwork track), do not
     * hold the old cover forever: after 8s still waiting with nothing
     * captured and no crossfade running, drop the overlay and let the
     * host blank show. */
    private fun armCoverWaitTimeout(since: Long) {
        coverHoldHandler.postDelayed({
            if (waitingForCover && waitingCoverSinceMs == since &&
                !crossfadeInProgress &&
                pendingNewCover == null && coverDissolve == null &&
                coverRegional == null
            ) {
                flog("cover: waitingForCover 超时无新封面，撤防闪 overlay")
                waitingForCover = false
                coverOverlayView?.let { ov ->
                    ov.animate().cancel()
                    (ov.parent as? android.view.ViewGroup)?.removeView(ov)
                }
                coverOverlayView = null
                val cv = coverView
                // 1.5.1.14: never clear a known cover on timeout. The
                // wait can be entered by a page-switch rebind of the
                // SAME song (10:28 log); clearing here left the cover
                // page blank with no host re-set coming. Restore the
                // last/current cover; only a genuinely coverless
                // track (nothing known) stays blank.
                val known = lastCoverDrawable ?: currentCoverDrawable
                lastCoverDrawable = null
                if (cv != null && known != null && !isBlankArtwork(known) &&
                    !hasVideoLayerNear(cv)) {
                    isSettingCover[cv] = true
                    cv.setImageDrawable(known)
                    isSettingCover[cv] = false
                    currentCoverDrawable = known
                    flog("cover: waitingForCover 超时，恢复已知封面（不置空）")
                }
            }
        }, 8000L)
    }


    // 1.5.1.16: motion artwork / MV cover guard. While a sibling
    // TextureView/SurfaceView video layer is visible near the cover,
    // the host legitimately hides/clears the static artwork_image.
    // Retaining the static cover (same-song rebind guard), topping a
    // white placeholder from cache with VISIBLE+alpha=1, or preinstalling
    // the old-cover overlay can leave a static frame over the video
    // (cardigan MV portrait, 2026-12-23). With a video layer present:
    // do not intercept the host clear, do not cache-top, no overlay.
    private fun hasVideoLayerNear(view: android.view.View): Boolean {
        return runCatching {
            var node: android.view.View = view
            repeat(4) {
                val parent = node.parent as? android.view.ViewGroup ?: return@runCatching false
                for (i in 0 until parent.childCount) {
                    if (isVideoLayer(parent.getChildAt(i), 2)) return@runCatching true
                }
                node = parent
            }
            false
        }.getOrDefault(false)
    }

    private fun isVideoLayer(v: android.view.View?, depth: Int): Boolean {
        if (v == null || v.visibility != android.view.View.VISIBLE || v.alpha < 0.05f) return false
        if (v is android.view.TextureView || v is android.view.SurfaceView) return true
        val name = v.javaClass.name
        if (name.contains("Video") && (name.contains("View") || name.contains("Surface"))) return true
        if (depth > 0 && v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                if (isVideoLayer(v.getChildAt(i), depth - 1)) return true
            }
        }
        return false
    }

    private fun removeCoverOverlay() {
        coverOverlayView?.let { ov ->
            ov.animate().cancel()
            (ov.parent as? android.view.ViewGroup)?.removeView(ov)
        }
        coverOverlayView = null
    }

    private fun ensureCoverOverlay(view: android.widget.ImageView, oldCover: android.graphics.drawable.Drawable): android.widget.ImageView? {
        if (hasVideoLayerNear(view)) {
            flog("cover: 视频层存在，跳过 old-cover overlay（防静态帧盖视频）")
            removeCoverOverlay()
            return null
        }
        val w = view.width
        val h = view.height
        if (w < 120 || h < 120) return null
        val existing = coverOverlayView
        if (existing != null && existing.parent != null) {
            if (existing.width == w && existing.height == h) return existing
            // 1.5.1.14: artwork size animates during lyrics
            // expand/collapse; resize/reposition the overlay in
            // place instead of remove/re-add every rebind (10:28:13
            // log: six preinstalls in 350ms), which churned the
            // cover container layout mid-transition.
            val lp = existing.layoutParams
            if (lp != null && (lp.width != w || lp.height != h)) {
                lp.width = w; lp.height = h; existing.layoutParams = lp
            }
            existing.x = view.left.toFloat()
            existing.y = view.top.toFloat()
            return existing
        }
        val parent = view.parent as? android.view.ViewGroup ?: return null
        val (bmpW, bmpH) = ArtworkCachePolicy.targetRasterSize(w, h, oldCover.intrinsicWidth, oldCover.intrinsicHeight)
        val bmp = drawableToBitmap(oldCover, bmpW, bmpH)
        lastCoverBitmap = bmp
        val overlay = android.widget.ImageView(view.context).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            setImageBitmap(bmp)
            layoutParams = android.view.ViewGroup.LayoutParams(w, h)
        }
        parent.addView(overlay)
        overlay.x = view.left.toFloat()
        overlay.y = view.top.toFloat()
        overlay.bringToFront()
        coverOverlayView = overlay
        flog("cover: old-cover overlay preinstalled (防闪)")
        return overlay
    }

    private fun isBlankArtwork(d: android.graphics.drawable.Drawable): Boolean {
        if (d is android.graphics.drawable.ColorDrawable) {
            val c = d.color
            return android.graphics.Color.alpha(c) == 0 ||
                (android.graphics.Color.red(c) > 245 && android.graphics.Color.green(c) > 245 && android.graphics.Color.blue(c) > 245)
        }
        return d.intrinsicWidth <= 1 && d.intrinsicHeight <= 1
    }

    /**
     * 封面过渡已捕获首张新图（pendingNewCover）或溶解动画进行中时，宿主还会再设置封面：
     * 高清图往往比缓存的模糊小图/白色占位晚到。旧逻辑不记录这次到达，动画结束时把
     * 最初捕获的模糊/白图写回，覆盖中途到达的高清图且宿主不再重设，封面一直模糊。
     * 这里把 pendingNewCover 始终更新为最新到达的非空白封面，并同步溶解中的新图；
     * 动画结束与 finalize 都回写 pendingNewCover，即最新图。返回 true 表示已接管，
     * 调用方应阻止宿主本次设置（叠层动画期间宿主视图保持旧图）。
     */
    private fun recordLatestCoverDuringTransition(
        view: android.widget.ImageView,
        drawable: android.graphics.drawable.Drawable,
    ): Boolean {
        if (pendingNewCover == null && coverRegional == null) return false
        if (isBlankArtwork(drawable)) {
            flog("cover: 过渡期间到达空白占位，保留已捕获封面")
            return true
        }
        val copy = drawable.constantState?.newDrawable()?.mutate() ?: drawable
        pendingNewCover = copy
        coverView = view
        val regional = coverRegional
        if (regional != null && view.width > 0 && view.height > 0) {
            runCatching {
                val bmp = drawableToBitmap(copy, view.width, view.height)
                regional.updateNewBitmap(bmp)
                lastCoverBitmap = bmp
            }
        }
        flog("cover: 过渡期间记录最新封面 ${drawable.javaClass.simpleName} ${drawable.intrinsicWidth}x${drawable.intrinsicHeight}")
        return true
    }

    /** Irregular (non-square) artwork: dissolve overlay is square-slot
     *  geometry and leaves the next cover blank after an irregular track
     *  (2026-12-29 Daymarks). Skip dissolve, smart audio transition only. */
    private fun isIrregularCover(drawable: android.graphics.drawable.Drawable?): Boolean {
        val w = drawable?.intrinsicWidth ?: return false
        val h = drawable.intrinsicHeight
        if (w <= 0 || h <= 0) return false
        return kotlin.math.abs(w.toFloat() / h.toFloat() - 1f) > 0.05f
    }

    private fun triggerCoverDissolve(view: android.widget.ImageView, oldCover: android.graphics.drawable.Drawable, capturedNewCover: android.graphics.drawable.Drawable) {
        runCatching {
            if (coverRegional != null) return@runCatching
            if (isIrregularCover(oldCover) || isIrregularCover(capturedNewCover) ||
                isIrregularCover(pendingNewCover)) {
                flog("cover: 异形封面，跳过溶解过渡（只智能过渡）")
                removeCoverOverlay()
                val newCover = pendingNewCover ?: capturedNewCover
                isSettingCover[view] = true
                view.setImageDrawable(newCover)
                isSettingCover[view] = false
                currentCoverDrawable = newCover.constantState?.newDrawable()?.mutate() ?: newCover
                pendingNewCover = null
                lastCoverDrawable = null
                waitingForCover = false
                return@runCatching
            }
            // 捕获后、动画启动前高清图可能已到达并更新 pendingNewCover，溶解目标用最新图。
            val newCover = pendingNewCover ?: capturedNewCover
            if (hasVideoLayerNear(view)) {
                flog("cover: 视频层存在，跳过封面溶解（防静态帧盖视频）")
                removeCoverOverlay()
                currentCoverDrawable = newCover.constantState?.newDrawable()?.mutate() ?: newCover
                pendingNewCover = null
                lastCoverDrawable = null
                waitingForCover = false
                return@runCatching
            }
            val w = view.width
            val h = view.height
            if (w < 120 || h < 120) {
                isSettingCover[view] = true
                view.setImageDrawable(newCover)
                isSettingCover[view] = false
                currentCoverDrawable = newCover.constantState?.newDrawable()?.mutate() ?: newCover
                pendingNewCover = null
                lastCoverDrawable = null
                return@runCatching
            }
            val (oldW, oldH) = ArtworkCachePolicy.targetRasterSize(w, h, oldCover.intrinsicWidth, oldCover.intrinsicHeight)
            val (newW, newH) = ArtworkCachePolicy.targetRasterSize(w, h, newCover.intrinsicWidth, newCover.intrinsicHeight)
            val oldBitmap = drawableToBitmap(oldCover, oldW, oldH)
            val newBitmap = drawableToBitmap(newCover, newW, newH)
            if (noiseBitmap == null || noiseBitmap!!.isRecycled) {
                noiseBitmap = generateFbmNoiseBitmap(512, 512, scale = 12f)
            }
            val dissolve = RegionalDissolveDrawable(oldBitmap, newBitmap, noiseBitmap!!)
            // 旧封面叠在封面 ImageView 的同一父容器里，盖住宿主的闪烁/空白占位；
            // 溶解只作用在这个叠层上，宿主的封面在动画结束前保持旧图。
            val overlay = ensureCoverOverlay(view, oldCover) ?: return@runCatching
            overlay.setImageDrawable(dissolve)
            isSettingCover[view] = true
            view.setImageDrawable(oldCover)
            isSettingCover[view] = false
            currentCoverDrawable = newCover.constantState?.newDrawable()?.mutate() ?: newCover
            coverRegional = dissolve
            lastCoverBitmap = newBitmap
            val scale = runCatching {
                android.provider.Settings.Global.getFloat(
                    MediaRuntime.context.application.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }.getOrDefault(1f).coerceAtLeast(0.1f)
            val dur = (1_450L / scale).toInt().coerceIn(700, 1_800)
            overlay.scaleX = 0.982f
            overlay.scaleY = 0.982f
            overlay.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(dur.toLong())
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
                .start()
            val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = dur.toLong()
                interpolator = android.view.animation.DecelerateInterpolator(1.35f)
                addUpdateListener { dissolve.progress = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        runCatching {
                            // 已被 finalize 收尾（coverRegional 已置空并回写最新图）时，
                            // cancel 触发的 end 不能再把捕获的旧图写回。
                            if (coverRegional !== dissolve) return@runCatching
                            coverOverlayView?.let { ov ->
                                ov.animate().cancel()
                                (ov.parent as? android.view.ViewGroup)?.removeView(ov)
                            }
                            coverOverlayView = null
                            // 回写动画期间最新到达的封面（高清图），而不是最初捕获的模糊/白图。
                            val latest = pendingNewCover ?: newCover
                            val latestBitmap = if (latest === newCover) newBitmap
                                else runCatching { drawableToBitmap(latest, w, h) }.getOrDefault(newBitmap)
                            val finalCover = if (isBlankBitmap(latestBitmap) && !isBlankBitmap(newBitmap)) newCover else latest
                            isSettingCover[view] = true
                            if (isBlankBitmap(latestBitmap) && isBlankBitmap(newBitmap)) {
                                flog("cover: 新封面仍是空白占位，先保留旧封面")
                            } else {
                                view.setImageDrawable(finalCover)
                            }
                            isSettingCover[view] = false
                            currentCoverDrawable = finalCover.constantState?.newDrawable()?.mutate() ?: finalCover
                            if (coverRegional === dissolve) coverRegional = null
                            if (!crossfadeInProgress) {
                                pendingNewCover = null
                                lastCoverDrawable = null
                                finalizeCoverTransition()
                            }
                        }
                    }
                })
            }
            coverRegionalAnimator = animator
            animator.start()
            flog("cover: 分区融化过渡启动 dur=${dur}ms")
            if (!crossfadeInProgress) {
                scheduleVisualFinalize(dur + 400L)
            }
        }.onFailure { flog("cover: triggerDissolve 异常 ${it.message}") }
    }

    private fun holderStartUs(holder: Any?): Long? = runCatching {
        if (holder == null) return null
        val info = holder.javaClass.getField("info").get(holder) ?: return null
        info.javaClass.getField("startPositionUs").getLong(info)
    }.getOrNull()

    private fun holderId(holder: Any?): String? = runCatching {
        if (holder == null) return null
        val mp = holder.javaClass.getField("mediaPeriod").get(holder)
        val item = mp.javaClass.getDeclaredField("mediaItem").apply { isAccessible = true }.get(mp)
        item.javaClass.getMethod("getId").invoke(item) as? String
            ?: item.javaClass.getMethod("getStoreId").invoke(item) as? String
    }.getOrNull()

    private fun fadeFloat(name: String): Float? = runCatching {
        val fc = transitionFadeControl ?: return null
        fc.javaClass.getDeclaredField(name).apply { isAccessible = true }.getFloat(fc)
    }.getOrNull()

    private fun curveValue(progress: Float, curve: FadeCurve): Float = when (curve) {
        FadeCurve.LINEAR -> progress
        FadeCurve.STEEP -> {
            val s = progress * progress * (3f - 2f * progress)
            s * s
        }
        else -> Math.sin(progress * Math.PI / 2.0).let { (it * it).toFloat() }
    }

    private fun setFloatField(target: Any?, name: String, value: Float) {
        if (target == null) return
        runCatching {
            target.javaClass.getDeclaredField(name).apply { isAccessible = true }.setFloat(target, value)
        }
    }

    /**
     * 柔和接歌点选择：自动模式下委派给 TransitionPlanner.refineAutoDurationWithTail（0~10s），
     * 尾段响度/人声持续到结尾时可缩短至 1~2s 或直接 0s 自动跳过；手动固定时长完全尊重用户设定。
     */
    private fun applyAppleCue(plan: TransitionPlan, current: SongAudioAnalysis?): TransitionPlan {
        val refined = TransitionPlanner.refineAutoDurationWithTail(plan, current, lastDurationMs, defaultDurationSec())
        if (refined !== plan) {
            val sig = "${refined.mode}|${refined.durationSec}|${refined.enabled}|${lastDurationMs}"
            if (sig != lastCueLog) {
                lastCueLog = sig
                flog("cue: refined=${refined.durationSec}s enabled=${refined.enabled} mode=${refined.mode} (原 ${plan.durationSec}s) -> ${refined.reason}")
            }
        }
        return refined
    }

    private fun applyRendererSpeed(fadeControl: Any?, inHolder: Any?, ratio: Float) {
        runCatching {
            val idx = fadeControl?.javaClass?.getDeclaredField("fadeInRendererIndex")
                ?.apply { isAccessible = true }?.getInt(fadeControl)
            if (idx == null) { flog("renderer speed: no fadeInRendererIndex"); return }
            val player = exoMediaPlayer?.javaClass?.getField("player")?.get(exoMediaPlayer) ?: return
            val renderers = runCatching {
                player.javaClass.getDeclaredField("renderers").apply { isAccessible = true }.get(player) as? Array<*>
            }.getOrNull() ?: runCatching {
                player.javaClass.getMethod("getRenderer", Int::class.javaPrimitiveType).invoke(player, idx)?.let { arrayOf(it) }
            }.getOrNull()
            val renderer = renderers?.getOrNull(idx) ?: return
            val ppCls = loader.loadClass("com.google.android.exoplayer2.PlaybackParameters")
            playbackParamsClass = ppCls
            val pp = ppCls.getConstructor(Float::class.javaPrimitiveType).newInstance(ratio)
            renderer.javaClass.getMethod("setPlaybackParameters", ppCls).invoke(renderer, pp)
            speedRenderer = renderer
            flog("renderer speed applied: renderer=$idx speed=$ratio (per-renderer, no global player)")
        }.onFailure { flog("renderer speed failed: ${it.message}") }
    }

    private fun restoreRendererSpeed() {
        val renderer = speedRenderer ?: return
        val ppCls = playbackParamsClass ?: return
        runCatching {
            val one = ppCls.getConstructor(Float::class.javaPrimitiveType).newInstance(1f)
            renderer.javaClass.getMethod("setPlaybackParameters", ppCls).invoke(renderer, one)
            flog("renderer speed restored 1.0")
        }.onFailure { flog("renderer speed restore failed: ${it.message}") }
        speedRenderer = null
    }

    private fun actualPositionMs(): Long? = runCatching {
        val p = exoMediaPlayer ?: return null
        (p.javaClass.getMethod("getCurrentPosition").invoke(p) as? Long)
    }.getOrNull()

    private fun startActualTransitionLog(fadeControl: Any?, outHolder: Any?, inHolder: Any?, plan: TransitionPlan?) {
        transitionFadeControl = fadeControl
        transitionOutHolder = outHolder
        transitionInHolder = inHolder
        transitionStartedMs = android.os.SystemClock.elapsedRealtime()
        transitionModeName = plan?.mode?.name ?: "?"
        transitionPlannedSec = plan?.durationSec ?: 0
        setFloatField(fadeControl, "fadeInLevel", 0f)
        setFloatField(fadeControl, "fadeOutLevel", 1f)
        transitionOutId = holderId(outHolder)
        transitionInId = holderId(inHolder)
        val inStartUs = holderStartUs(inHolder)
        transitionInStartUs = inStartUs
        val eq = AutoMixEqualizer.snapshot()
        flog(
            "TRANSITION actual-start: outId=$transitionOutId inId=$transitionInId " +
                "outPos=${(actualPositionMs() ?: lastPositionMs) / 1000f}s/outDur=${lastDurationMs / 1000f}s " +
                "inActualStart=${inStartUs?.div(1_000_000f)}s " +
                "mode=${plan?.mode} mixability=${plan?.mixability} planned=${plan?.durationSec}s " +
                "curve=${plan?.curve} eqDepth=${plan?.eqDepthDb}dB inLevel=${fadeFloat("fadeInLevel")} outLevel=${fadeFloat("fadeOutLevel")} eq=[$eq]"
        )
        transitionCurve = plan?.curve ?: FadeCurve.GENTLE
        transitionDurationMs = activeFadeDurationMs.coerceAtLeast(800L)
        val sampler = object : Runnable {
            override fun run() {
                if (!crossfadeInProgress) return
                val elapsed = android.os.SystemClock.elapsedRealtime() - transitionStartedMs
                flog(
                    "TRANSITION tick: +${elapsed}ms inLevel=${"%.3f".format(fadeFloat("fadeInLevel") ?: -1f)} " +
                        "outLevel=${"%.3f".format(fadeFloat("fadeOutLevel") ?: -1f)} " +
                        "phase=${fadeFloat("fadePhase")} pos=${(actualPositionMs() ?: lastPositionMs) / 1000f}s " +
                        "eq=[${AutoMixEqualizer.snapshot()}]"
                )
                coverHoldHandler.postDelayed(this, 1000L)
            }
        }
        transitionSampler = sampler
        coverHoldHandler.postDelayed(sampler, 1000L)
    }

    private fun endActualTransitionLog() {
        val elapsed = android.os.SystemClock.elapsedRealtime() - transitionStartedMs
        transitionSampler?.let { coverHoldHandler.removeCallbacks(it) }
        transitionSampler = null
        flog(
            "TRANSITION actual-end: elapsed=${elapsed}ms planned=${transitionPlannedSec}s mode=$transitionModeName " +
                "finalIn=${"%.3f".format(fadeFloat("fadeInLevel") ?: -1f)} " +
                "finalOut=${"%.3f".format(fadeFloat("fadeOutLevel") ?: -1f)} " +
                "incomingPos=${(actualPositionMs() ?: lastPositionMs) / 1000f}s inActualStart=${transitionInStartUs?.div(1_000_000f)}s eq=[${AutoMixEqualizer.snapshot()}]"
        )
        setFloatField(transitionFadeControl, "fadeInLevel", 1f)
        setFloatField(transitionFadeControl, "fadeOutLevel", 0f)
        transitionFadeControl = null
        transitionOutHolder = null
        transitionInHolder = null
        transitionStartedMs = 0L
        introSkipApplied = false
    }

    private fun dumpFadeTransitionFields(holder: Any) {
        runCatching {
            for (name in listOf("fadeControl", "fadeInTransition", "fadeOutTransition")) {
                val f = holder.javaClass.getDeclaredField(name).apply { isAccessible = true }
                val v = f.get(holder) ?: continue
                val sb = StringBuilder()
                for (ff in v.javaClass.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(ff.modifiers)) continue
                    ff.isAccessible = true
                    val vv = runCatching { ff.get(v) }.getOrNull()
                    sb.append("${ff.name}=$vv(${ff.type.simpleName}); ")
                }
                flog("fade-diag: $name ${v.javaClass.name} fields: $sb")
            }
        }.onFailure { flog("fade-diag failed: ${it.message}") }
    }

    private fun finalizeCoverTransition() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { finalizeCoverTransition() }
            return
        }
        // 1.5.1.20: timeout finalize must not clear the transition
        // (and the separation-enable gate) while the actual host fade
        // is still within its planned window; reschedule for the
        // remainder instead. Real end paths clear transitionStartedMs
        // via endActualTransitionLog() before calling this.
        if (crossfadeInProgress && transitionStartedMs > 0L) {
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - transitionStartedMs
            if (SingTransitionPolicy.shouldDeferTransitionFinalize(elapsedMs, transitionPlannedSec)) {
                val deferMs = (transitionPlannedSec * 1000L + 500L - elapsedMs).coerceAtLeast(250L)
                flog("cover: finalizeCoverTransition deferred ${deferMs}ms (actual fade still running elapsed=${elapsedMs}ms planned=${transitionPlannedSec}s)")
                transitionEndRunnable?.let { coverHoldHandler.removeCallbacks(it) }
                val endRunnable = Runnable { finalizeCoverTransition() }
                transitionEndRunnable = endRunnable
                coverHoldHandler.postDelayed(endRunnable, deferMs)
                return
            }
        }
        runCatching {
            val wasActive = crossfadeInProgress ||
                coverDissolve != null ||
                coverRegional != null ||
                coverOverlayView != null ||
                pendingNewCover != null ||
                AutoTransitionProgressBar.isTransitionActive()
            if (!wasActive) return@runCatching
            flog("cover: finalizeCoverTransition（收尾）")
            crossfadeInProgress = false
            waitingForCover = false
            AutoTransitionProgressBar.setTransitionActive(false)
            if (useEqualizer()) AutoMixEqualizer.stop()
            if (speedMatch() && speedRenderer != null) restoreRendererSpeed()
            activePlan = null
            // 清理所有定时任务
            coverHoldRunnable?.let { coverHoldHandler.removeCallbacks(it) }
            coverHoldRunnable = null
            transitionEndRunnable?.let { coverHoldHandler.removeCallbacks(it) }
            transitionEndRunnable = null
            visualFinalizeRunnable?.let { coverHoldHandler.removeCallbacks(it) }
            visualFinalizeRunnable = null
            // 先置空 coverRegional 再 cancel：animator 的 onAnimationEnd 据此识别
            // 已被 finalize 收尾，不再回写捕获图；最终封面由下面统一写 pendingNewCover（最新图）。
            val regionalAnimator = coverRegionalAnimator
            coverRegionalAnimator = null
            coverRegional = null
            regionalAnimator?.cancel()
            coverOverlayView?.let { ov ->
                ov.animate().cancel()
                (ov.parent as? android.view.ViewGroup)?.removeView(ov)
            }
            coverOverlayView = null
            coverOverlayAnimator?.cancel()
            coverOverlayAnimator = null
            coverOverlay?.let { overlay -> (overlay.parent as? android.view.ViewGroup)?.removeView(overlay) }
            coverOverlay = null
            // 封面收尾：显示最终封面（新封面）
            val v = coverView
            val dissolve = coverDissolve
            if (v != null && dissolve != null) {
                isSettingCover[v] = true
                val finalCover = dissolve.newDrawable
                v.setImageDrawable(finalCover)
                currentCoverDrawable = finalCover.constantState?.newDrawable()?.mutate() ?: finalCover
                isSettingCover[v] = false
            } else {
                val newCover = pendingNewCover
                if (v != null && newCover != null && !isBlankArtwork(newCover)) {
                    isSettingCover[v] = true
                    v.setImageDrawable(newCover)
                    currentCoverDrawable = newCover.constantState?.newDrawable()?.mutate() ?: newCover
                    isSettingCover[v] = false
                }
            }
            lastCoverDrawable = null
            pendingNewCover = null
            coverDissolve = null
            coverAnimator?.cancel()
            coverAnimator = null
        }.onFailure { flog("cover: finalizeCoverTransition 异常 ${it.message}") }
    }

    /**
     * 跳过下一首的首静音/Intro 段。
     *
     * 通过反射修改 fadeInPeriodHolder 的 MediaPeriodInfo.startPositionUs，
     * 让下一首从 skipSec 位置开始播放，跳过开头的静音或前奏。
     *
     * 尝试两种方式：
     *   1. 直接修改 holder.info.startPositionUs 字段
     *   2. 修改 holder.rendererPositionOffsetUs（渲染器位置偏移）
     * 两种方式都用 runCatching 包裹，失败不影响正常播放。
     */
    private fun skipNextSongIntro(fadeInHolder: Any?, skipSec: Float) {

        if (fadeInHolder == null || skipSec <= 1f) return
        val skipUs = (skipSec * 1_000_000L).toLong()
        runCatching {
            // 方式 1：修改 info.startPositionUs
            val infoField = fadeInHolder.javaClass.getField("info").apply { isAccessible = true }
            val info = infoField.get(fadeInHolder)
            if (info != null) {
                val startPosField = info.javaClass.getField("startPositionUs").apply { isAccessible = true }
                val oldStart = startPosField.getLong(info)
                startPosField.setLong(info, skipUs)
                flog("skip intro: info.startPositionUs ${oldStart/1_000_000}s -> ${skipUs/1_000_000}s (绝对位置 ${skipSec}s)")
                runCatching {
                    val mediaPeriod = fadeInHolder.javaClass.getField("mediaPeriod").get(fadeInHolder)
                    mediaPeriod?.javaClass?.getMethod("discardBuffer", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                        ?.invoke(mediaPeriod, skipUs, false)
                    flog("skip intro: discardBuffer(${skipSec}s) OK")
                }.onFailure { flog("skip intro: discardBuffer failed: ${it.message}") }
                runCatching {
                    val streams = fadeInHolder.javaClass.getField("sampleStreams").get(fadeInHolder) as? Array<*> ?: return@runCatching
                    var n = 0
                    for (s in streams) {
                        if (s == null) continue
                        s.javaClass.getMethod("skipData", Long::class.javaPrimitiveType).invoke(s, skipUs)
                        n++
                    }
                    flog("skip intro: skipData(${skipSec}s) on $n streams")
                }.onFailure { flog("skip intro: skipData failed: ${it.message}") }
                return
            }
        }.onFailure { flog("skip intro (info.startPositionUs) failed: ${it.message}") }

        runCatching {
            // 方式 2：修改 rendererPositionOffsetUs
            val offsetField = fadeInHolder.javaClass.getField("rendererPositionOffsetUs").apply { isAccessible = true }
            val oldOffset = offsetField.getLong(fadeInHolder)
            offsetField.setLong(fadeInHolder, oldOffset + skipUs)
            flog("skip intro: rendererPositionOffsetUs ${oldOffset/1_000_000}s -> ${(oldOffset+skipUs)/1_000_000}s (跳过${skipSec}s)")
        }.onFailure { flog("skip intro (rendererPositionOffsetUs) failed: ${it.message}") }
    }
}

// ============================================================
// 噪声溶解 Drawable：用噪声阈值遮罩实现像素级溶解（非简单 alpha 交叉淡化）
// 原理：n = noise(uv)，mask = smoothstep(t-f, t+f, n)，result = mix(old, new, mask)
// 噪声值低的像素先切换、高的后切换，看起来是"从各处渗出来"而非整体淡化
// ============================================================
internal class DissolveDrawable(
    val oldDrawable: android.graphics.drawable.Drawable,
    val newDrawable: android.graphics.drawable.Drawable,
    @Suppress("unused") private val noiseBitmap: android.graphics.Bitmap
) : android.graphics.drawable.Drawable() {

    var progress: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidateSelf() }

    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val oldBitmap: android.graphics.Bitmap = snapshot(oldDrawable)
    private val newBitmap: android.graphics.Bitmap = snapshot(newDrawable)

    private fun snapshot(source: android.graphics.drawable.Drawable): android.graphics.Bitmap {
        val width = source.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(1024) ?: 512
        val height = source.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(1024) ?: 512
        val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        source.setBounds(0, 0, width, height)
        source.draw(canvas)
        return bitmap
    }

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val p = progress.coerceIn(0f, 1f)
        // iOS AutoMix: both artworks keep their frame; soft cross-dissolve through a white bloom.
        paint.alpha = ((1f - p).coerceIn(0f, 1f) * 255f).toInt()
        canvas.drawBitmap(oldBitmap, null, b, paint)
        paint.alpha = (p.coerceIn(0f, 1f) * 255f).toInt()
        canvas.drawBitmap(newBitmap, null, b, paint)
        val bloom = (kotlin.math.sin((p * Math.PI).toFloat()) * 0.22f * 255f).toInt()
        if (bloom > 0) {
            paint.alpha = bloom
            paint.color = android.graphics.Color.WHITE
            canvas.drawRect(b, paint)
        }
        paint.alpha = 255
        paint.color = android.graphics.Color.WHITE
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth(): Int = newBitmap.width
    override fun getIntrinsicHeight(): Int = newBitmap.height
}
internal fun generateFbmNoiseBitmap(width: Int, height: Int, scale: Float = 12f): android.graphics.Bitmap {
    val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ALPHA_8)
    val random = java.util.Random(42)
    val gridSize = 16
    val grid = FloatArray(gridSize * gridSize) { random.nextFloat() }

    fun hash(x: Int, y: Int): Float {
        val ix = ((x % gridSize) + gridSize) % gridSize
        val iy = ((y % gridSize) + gridSize) % gridSize
        return grid[iy * gridSize + ix]
    }

    fun valueNoise(x: Float, y: Float): Float {
        val ix = x.toInt()
        val iy = y.toInt()
        val fx = x - ix
        val fy = y - iy
        val sx = fx * fx * (3f - 2f * fx)  // smoothstep
        val sy = fy * fy * (3f - 2f * fy)
        val a = hash(ix, iy)
        val b = hash(ix + 1, iy)
        val c = hash(ix, iy + 1)
        val d = hash(ix + 1, iy + 1)
        return (a * (1f - sx) + b * sx) * (1f - sy) + (c * (1f - sx) + d * sx) * sy
    }

    fun fbm(x: Float, y: Float): Float {
        var v = 0f
        var amp = 0.5f
        var px = x
        var py = y
        repeat(3) {
            v += amp * valueNoise(px, py)
            px *= 2f
            py *= 2f
            amp *= 0.5f
        }
        return v.coerceIn(0f, 1f)
    }

    val pixels = ByteArray(width * height)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val n = fbm(x / width.toFloat() * scale, y / height.toFloat() * scale)
            pixels[y * width + x] = (n * 255f).toInt().coerceIn(0, 255).toByte()
        }
    }
    val buffer = java.nio.ByteBuffer.wrap(pixels)
    bitmap.copyPixelsFromBuffer(buffer)
    return bitmap
}

// ============================================================================
// DJ Low-Pass Sweep：V形低通扫频滤波器
//
// 原理：crossfade 期间低通截止频率呈 V 形变化——
//   progress=0   → cutoff=18kHz（全频）
//   progress=0.5 → cutoff=1500Hz（变闷，模拟 outgoing 低通 + incoming 尚未全频）
//   progress=1   → cutoff=18kHz（恢复全频）
//
// 注意：绝不修改 ByteBuffer 的 order！asShortBuffer/asFloatBuffer 自动使用
// buffer 原始字节序。Apple Music 有两个 AudioTrack（48k float LE + 44k short BE），
// 强制改 order 会导致 BIG_ENDIAN track 的数据字节错乱，产生嘶嘶声。
// ============================================================================
private class DjLowPassSweep {
    companion object {
        private const val MAX_CHANNELS = 8
        private const val MIN_CUTOFF = 1500f  // V 形底部（更温和，避免太闷）
        private const val MAX_CUTOFF = 18000f
        private const val Q = 0.707f
        private const val SLEW_PER_MS = 80f
    }

    /** 单个 AudioTrack 的滤波器状态 */
    private class TrackState {
        // 转置直接形式 II 状态：s1, s2（每声道）
        val s1 = FloatArray(MAX_CHANNELS)
        val s2 = FloatArray(MAX_CHANNELS)
        var b0 = 1f; var b1 = 0f; var b2 = 0f
        var a1 = 0f; var a2 = 0f
        var currentCutoff = MAX_CUTOFF
        var lastSampleRate = 44100
        var lastTimeMs = 0L

        fun reset() {
            s1.fill(0f); s2.fill(0f)
            b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
            currentCutoff = MAX_CUTOFF
            lastTimeMs = 0L
        }
    }

    private val states = java.util.WeakHashMap<android.media.AudioTrack, TrackState>()

    fun reset() {
        // crossfade 开始时重置所有 track 状态
        for (s in states.values) s.reset()
    }

    private fun getState(track: android.media.AudioTrack): TrackState {
        return states.getOrPut(track) { TrackState() }
    }

    private fun targetCutoff(progress: Float): Float {
        val t = if (progress <= 0.5f) 1f - progress * 2f else (progress - 0.5f) * 2f
        val logMin = Math.log(MIN_CUTOFF.toDouble())
        val logMax = Math.log(MAX_CUTOFF.toDouble())
        return Math.exp(logMin + (logMax - logMin) * t).toFloat()
    }

    private fun updateCoeffs(st: TrackState, sampleRate: Int, cutoffHz: Float) {
        val sr = sampleRate.coerceIn(8000, 192000)
        val fc = cutoffHz.coerceIn(20f, sr * 0.45f)
        val w0 = 2.0 * Math.PI * fc / sr
        val cosw0 = Math.cos(w0)
        val sinw0 = Math.sin(w0)
        val alpha = sinw0 / (2.0 * Q)
        val a0 = 1.0 + alpha
        st.b0 = ((1.0 - cosw0) / 2.0 / a0).toFloat()
        st.b1 = ((1.0 - cosw0) / a0).toFloat()
        st.b2 = ((1.0 - cosw0) / 2.0 / a0).toFloat()
        st.a1 = (-2.0 * cosw0 / a0).toFloat()
        st.a2 = ((1.0 - alpha) / a0).toFloat()
    }

    /** 转置直接形式 II：数值更稳定，系数变化时瞬态更小 */
    private fun processSample(st: TrackState, input: Float, ch: Int): Float {
        val out = st.b0 * input + st.s1[ch]
        st.s1[ch] = st.b1 * input - st.a1 * out + st.s2[ch]
        st.s2[ch] = st.b2 * input - st.a2 * out
        return out
    }

    fun applyToBuffer(
        track: android.media.AudioTrack,
        buf: java.nio.ByteBuffer,
        sizeInBytes: Int,
        sampleRate: Int,
        channels: Int,
        isFloatPcm: Boolean,
        progress: Float
    ) {
        if (sizeInBytes <= 0 || channels <= 0) return
        val ch = channels.coerceAtMost(MAX_CHANNELS)
        val st = getState(track)

        // 截止频率平滑（slew limit）
        val target = targetCutoff(progress)
        val now = android.os.SystemClock.elapsedRealtime()
        if (st.lastTimeMs > 0) {
            val dt = (now - st.lastTimeMs).coerceAtLeast(1L)
            val maxDelta = SLEW_PER_MS * dt
            val delta = target - st.currentCutoff
            st.currentCutoff += delta.coerceIn(-maxDelta, maxDelta)
        } else {
            st.currentCutoff = target
        }
        st.lastTimeMs = now

        if (sampleRate != st.lastSampleRate && sampleRate in 8000..192000) {
            st.lastSampleRate = sampleRate
            st.reset()
            st.currentCutoff = target
        }
        updateCoeffs(st, st.lastSampleRate, st.currentCutoff)

        // 注意：绝不修改 buf.order()！asFloatBuffer/asShortBuffer 自动使用 buffer 原始字节序。
        // Apple Music 有两个 AudioTrack（48k float LE + 44k short BE），强制改 order 会
        // 导致 BIG_ENDIAN track 数据字节错乱产生嘶嘶声（日志铁证）。
        try {
            if (isFloatPcm) {
                val floatCount = sizeInBytes / 4
                if (floatCount <= 0) return
                val samples = FloatArray(floatCount)
                buf.asFloatBuffer().get(samples)
                var bad = 0
                var i = 0
                while (i < floatCount) {
                    val c = i % ch
                    val inp = samples[i]
                    if (inp.isNaN() || inp.isInfinite()) { bad++; i++; continue }
                    val out = processSample(st, inp, c)
                    if (out.isNaN() || out.isInfinite()) { bad++; i++; continue }
                    samples[i] = out.coerceIn(-1f, 1f)
                    i++
                }
                if (bad < floatCount / 10) {
                    buf.asFloatBuffer().put(samples)
                }
            } else {
                val shortCount = sizeInBytes / 2
                if (shortCount <= 0) return
                val samples = ShortArray(shortCount)
                buf.asShortBuffer().get(samples)
                var bad = 0
                var i = 0
                while (i < shortCount) {
                    val c = i % ch
                    val inf = samples[i] / 32768f
                    if (inf.isNaN() || inf.isInfinite()) { bad++; i++; continue }
                    val outf = processSample(st, inf, c)
                    if (outf.isNaN() || outf.isInfinite()) { bad++; i++; continue }
                    samples[i] = (outf * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    i++
                }
                if (bad < shortCount / 10) {
                    buf.asShortBuffer().put(samples)
                }
            }
        } catch (_: Exception) {
            // 滤波异常时不写回，保持原始数据
        }
    }
}

internal data class FadeCurveStep(
    val inVol: Float,
    val outVol: Float,
    val reportedIn: Float,
    val reportedOut: Float,
    val progress: Float,
)

internal object AutoMixFadeCurve {
    fun computeStep(elapsedMs: Long, durationMs: Long, outgoingDuck: Float = 1f): FadeCurveStep {
        val safeDuration = durationMs.coerceAtLeast(800L)
        val progress = (elapsedMs.coerceAtLeast(0L).toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
        val done = progress >= 0.985f
        val angle = progress * (Math.PI / 2.0)
        val inVol = if (done) 1f else kotlin.math.sin(angle).let { it * it }.toFloat().coerceIn(0f, 1f)
        val baseOut = if (done) 0f else kotlin.math.cos(angle).let { it * it }.toFloat().coerceIn(0f, 1f)
        val duck = outgoingDuck.coerceIn(1f, 2f).toDouble()
        val outVol = if (done || baseOut <= 0.001f) 0f else Math.pow(baseOut.toDouble(), duck).toFloat().coerceIn(0f, 1f)
        val reportedIn = if (done) 1f else inVol.coerceAtMost(0.945f)
        val reportedOut = if (done) 0f else outVol.coerceAtLeast(0.055f)
        return FadeCurveStep(
            inVol = inVol,
            outVol = outVol,
            reportedIn = reportedIn,
            reportedOut = reportedOut,
            progress = progress,
        )
    }
}
























