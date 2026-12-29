/*
 * Apple Music audio-pipeline, vocal-control & badge-avoidance hooks ported from
 * Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Rewritten for AM++ PluginHooks / HookGroup with:
 * - Dynamic SingProxyAudioProcessor injection into DefaultAudioSink (incl. live Configuration)
 *   so real-time separation works reliably even when AM++ loads plugins asynchronously after
 *   ExoMediaPlayer was created without VocalsAudioProcessor;
 * - Null-safe ExoMediaPlayer / ForwardingMediaPlayer guards;
 * - Structural quality-badge avoidance via HostResolver so Apple Music's "唱歌模式开" pill
 *   never overlaps whether EXTENDED_BADGE is ON or OFF (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import org.francasio.sing.audio.PcmOutput
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot

/**
 * Manages all Apple Music Sing hooks inside a single AM++ [HookGroup].
 */
internal class SingPipelineHooks @JvmOverloads constructor(
    private val runtime: PluginContext,
    private val processor: SingAudioProcessor,
    private val onUserToggleSeparation: (Boolean) -> Boolean,
    private val onNativeSliderLevel: (Float) -> Unit,
    private val onLongPressVocalControl: (View) -> Unit,
    private val isSingReadyForUi: () -> Boolean,
    private val allowZeroFloor: () -> Boolean,
    private val currentVocalVolume: () -> Float = { processor.vocalVolume },
    private val isTwoWaySlider: () -> Boolean = { false },
    private val onExternalConflictDetected: () -> Unit = {},
    private val currentAccompanimentVolume: () -> Float = { processor.accompanimentVolume },
    private val onNativeSliderDragFinished: () -> Unit = {},
    private val currentSeparationActive: () -> Boolean = { processor.isEnabled && !processor.isExitingDrain }
) : AutoCloseable {

    companion object {
        private const val VOCAL_STATE_PROVIDER = "com.apple.android.music.playback.player.VocalAttenuationStateProvider"
        private const val VOCAL_STATE_COMPANION = "$VOCAL_STATE_PROVIDER\$Companion"
        private const val PREM_RESAMPLE = "com.apple.android.music.playback.processors.PremResampleAudioProcessor"
        private const val SV_AUDIO_RENDERER = "com.apple.android.music.playback.renderer.SVAudioRendererV2"
        private const val EXO_MEDIA_PLAYER = "com.apple.android.music.playback.player.ExoMediaPlayer"
        private const val FORWARDING_MEDIA_PLAYER = "com.apple.android.music.playback.player.ForwardingMediaPlayer"
        private const val DEFAULT_AUDIO_SINK = "com.google.android.exoplayer2.audio.DefaultAudioSink"
        private const val AUDIO_TRACK_POSITION_TRACKER = "com.google.android.exoplayer2.audio.AudioTrackPositionTracker"
        private const val EXO_FORMAT = "com.google.android.exoplayer2.Format"
        private const val AUDIO_PROCESSOR = "com.google.android.exoplayer2.audio.AudioProcessor"
        private const val AUDIO_FORMAT = "com.google.android.exoplayer2.audio.AudioProcessor\$AudioFormat"
        private const val VOCALS_PROCESSOR = "com.apple.android.music.playback.processors.VocalsAudioProcessor"
        private const val LOCAL_CONTROLLER = "com.apple.android.music.playback.controller.LocalMediaPlayerController"
        private const val FADE_CONTROL = "com.apple.android.music.playback.player.PlayerAudioFadeControl"
        private const val VOCAL_CONTROL_VIEW = "com.apple.android.music.common.views.VocalAttenuationControl"
        private const val VOCAL_CONTROL_VIEW_FALLBACK = "com.apple.android.music.lyrics.views.VocalAttenuationControl"
        private const val VOCAL_CONTROL_STATE_ENUM = "com.apple.android.music.common.views.VocalAttenuationControl\$d"
        private const val LYRICS_FRAGMENT = "com.apple.android.music.player.fragment.PlayerLyricsViewFragment"
        private const val HOST_BADGE_ANIM_HELPER = "q8.X2"
        private const val PLAYER_BOTTOM_SHEET_BEHAVIOR = "com.apple.android.music.player.PlayerBottomSheetBehavior"
        private const val STATIC_COLLAPSED_BEHAVIOR = "com.apple.android.music.common.behavior.StaticCollapsedBottomSheetBehavior"
        private const val BOTTOM_SHEET_BEHAVIOR = "com.google.android.material.bottomsheet.BottomSheetBehavior"
        private const val COORDINATOR_LAYOUT = "androidx.coordinatorlayout.widget.CoordinatorLayout"
        const val VOCAL_SHEET_HIT_SLOP_DP = 8f

        @JvmStatic
        fun ensureVocalsProcessorOnHost(
            host: Any,
            vocalsClass: Class<*>,
            supplier: () -> Any?
        ): Boolean {
            var hasNonNull = false
            fun inspectObject(target: Any, depth: Int) {
                var c: Class<*>? = target.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (Modifier.isStatic(f.modifiers)) continue
                        val ft = f.type
                        if (vocalsClass.isAssignableFrom(ft)) {
                            try {
                                f.isAccessible = true
                                val current = f.get(target)
                                if (current != null) {
                                    hasNonNull = true
                                } else {
                                    val candidate = supplier()
                                    if (candidate != null && ft.isInstance(candidate)) {
                                        f.set(target, candidate)
                                        hasNonNull = true
                                    }
                                }
                            } catch (_: Throwable) {}
                        } else if (depth == 0 && ft.isArray && ft.componentType?.isPrimitive != true) {
                            try {
                                f.isAccessible = true
                                val arr = f.get(target) as? Array<*> ?: continue
                                for (elem in arr) {
                                    if (elem != null && elem.javaClass.name.contains("SVAudioRenderer")) {
                                        inspectObject(elem, 1)
                                    }
                                }
                            } catch (_: Throwable) {}
                        } else if (depth == 0 && ft.name.contains("SVAudioRenderer")) {
                            try {
                                f.isAccessible = true
                                val elem = f.get(target)
                                if (elem != null) inspectObject(elem, 1)
                            } catch (_: Throwable) {}
                        }
                    }
                    c = c.superclass
                }
            }
            inspectObject(host, 0)
            return hasNonNull
        }

        /**
         * Pure-JVM testable helper: resolves the post-resampler PCM format (outputSampleRate,
         * channelCount, outputEncoding) from an ExoPlayer `DefaultAudioSink$Configuration` object.
         *
         * Crucial for 24-bit/32-bit Lossless tracks: ExoPlayer's `FloatResamplingAudioProcessor`
         * sits upstream in `toFloatPcmAvailableAudioProcessors` and converts 24-bit/32-bit integer
         * input into `ENCODING_PCM_FLOAT` (`outputEncoding = 4`, 4 bytes/sample). Reading
         * `outputEncoding` + `outputPcmFrameSize` FIRST prevents 3-byte vs 4-byte framing corruption
         * and prevents dividing `inputPcmFrameSize` (6 bytes) by `bytesPerSample(outputEncoding)` (4).
         */
        @JvmStatic
        fun extractFormatSpecFromConfiguration(cfg: Any): IntArray? {
            fun readInt(target: Any, name: String, def: Int): Int {
                var c: Class<*>? = target.javaClass
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField(name)
                        f.isAccessible = true
                        return f.getInt(target)
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    } catch (_: Throwable) {
                        return def
                    }
                }
                return def
            }

            var fmtObj: Any? = null
            var c: Class<*>? = cfg.javaClass
            while (c != null && c != Any::class.java && fmtObj == null) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    if (f.type.name == EXO_FORMAT || f.name == "inputFormat") {
                        try {
                            f.isAccessible = true
                            fmtObj = f.get(cfg)
                            if (fmtObj != null) break
                        } catch (_: Throwable) {}
                    }
                }
                c = c.superclass
            }

            val inputCh = if (fmtObj != null) readInt(fmtObj, "channelCount", -1) else -1
            val outSr = readInt(cfg, "outputSampleRate", readInt(cfg, "inputSampleRate", -1))
            val outEnc = readInt(cfg, "outputEncoding", -1)
            val outBps = PcmOutput.bytesPerSample(outEnc)
            if (outSr > 0 && outBps > 0) {
                val outFrameSize = readInt(cfg, "outputPcmFrameSize", -1)
                val outCh = when {
                    outFrameSize > 0 && outFrameSize % outBps == 0 -> outFrameSize / outBps
                    inputCh > 0 -> inputCh
                    else -> -1
                }
                if (outCh > 0) {
                    return intArrayOf(outSr, outCh, outEnc)
                }
            }

            if (fmtObj != null) {
                val inSr = readInt(fmtObj, "sampleRate", -1)
                val inEnc = readInt(fmtObj, "pcmEncoding", -1)
                if (inSr > 0 && inputCh > 0 && PcmOutput.isSupportedEncoding(inEnc)) {
                    return intArrayOf(inSr, inputCh, inEnc)
                }
            }
            return null
        }
        @JvmStatic
        fun isAutoMixEqualizer(processor: Any?): Boolean {
            if (processor == null) return false
            if (processor.javaClass.name.contains("AutoMixPcmEqualizer", ignoreCase = true)) return true
            if (Proxy.isProxyClass(processor.javaClass)) {
                val handlerName = try {
                    Proxy.getInvocationHandler(processor).javaClass.name
                } catch (_: Throwable) {
                    null
                }
                if (handlerName != null && handlerName.contains("AutoMix", ignoreCase = true)) return true
            }
            return try {
                processor.toString().contains("AutoMix EQ", ignoreCase = true)
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun isSingProxy(processor: Any?): Boolean {
            if (processor == null || !Proxy.isProxyClass(processor.javaClass)) return false
            return try {
                Proxy.getInvocationHandler(processor) is SingProxyAudioProcessor
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun isInitializedVocalsProcessor(processor: Any?): Boolean {
            if (processor == null || !processor.javaClass.name.contains("VocalsAudioProcessor")) return false
            var c: Class<*>? = processor.javaClass
            while (c != null && c != Any::class.java) {
                try {
                    val f = c.getDeclaredField("vocalAttenuationStateProvider")
                    f.isAccessible = true
                    return f.get(processor) != null
                } catch (_: NoSuchFieldException) {
                    c = c.superclass
                } catch (_: Throwable) {
                    return false
                }
            }
            return false
        }

        @JvmStatic
        fun normalizeNativeSliderRaw(raw: Float, floor: Float?, allowZeroFloor: Boolean): Float {
            if (!raw.isFinite()) return 0.0f
            if (!allowZeroFloor) {
                return raw.coerceIn(0.0f, 1.0f)
            }
            if (floor != null && floor in 0.01f..0.35f) {
                val scaled = ((raw - floor) / (1.0f - floor)).coerceIn(0.0f, 1.0f)
                return when {
                    scaled <= 0.004f -> 0.0f
                    scaled >= 0.996f -> 1.0f
                    else -> scaled
                }
            }
            return when {
                raw <= 0.005f -> 0.0f
                raw >= 0.995f -> 1.0f
                else -> raw.coerceIn(0.0f, 1.0f)
            }
        }

        @JvmStatic
        fun findVocalGestureListenerClass(controlCls: Class<*>, cl: ClassLoader): Class<*>? {
            fun matchesGestureAndTouch(cls: Class<*>): Boolean =
                View.OnTouchListener::class.java.isAssignableFrom(cls) &&
                    GestureDetector.SimpleOnGestureListener::class.java.isAssignableFrom(cls)

            controlCls.declaredClasses.firstOrNull(::matchesGestureAndTouch)?.let { return it }

            // R8 in newer Apple Music builds (e.g. 1631) strips MemberClasses metadata so
            // getDeclaredClasses() is empty; probe outer$a..z / A..Z / 0..9 directly.
            val baseName = controlCls.name
            val suffixes = ('a'..'z') + ('A'..'Z') + ('0'..'9')
            for (ch in suffixes) {
                val candidate = try {
                    Class.forName("$baseName\$$ch", false, cl)
                } catch (_: Throwable) {
                    null
                }
                if (candidate != null && matchesGestureAndTouch(candidate)) {
                    return candidate
                }
            }

            // Fallback: inspect listener fields on controlCls itself.
            for (f in controlCls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val ft = f.type
                if (matchesGestureAndTouch(ft)) return ft
            }
            for (f in controlCls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val ft = f.type
                if (View.OnTouchListener::class.java.isAssignableFrom(ft)) return ft
            }
            return null
        }

        @JvmStatic
        fun resolveOuterVocalControl(listener: Any, controlCls: Class<*>, fallbackView: View?): Any? {
            var c: Class<*>? = listener.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    if (controlCls.isAssignableFrom(f.type)) {
                        try {
                            f.isAccessible = true
                            val outer = f.get(listener)
                            if (controlCls.isInstance(outer)) return outer
                        } catch (_: Throwable) {}
                    }
                }
                c = c.superclass
            }
            return if (controlCls.isInstance(fallbackView)) fallbackView else null
        }

        @JvmStatic
        fun shouldSuppressVocalTapToggle(
            expandedOrDragged: Boolean,
            exceededTouchSlop: Boolean,
            holdDurationMs: Long,
            longPressThresholdMs: Long = VOCAL_TAP_MAX_HOLD_MS
        ): Boolean {
            return expandedOrDragged || exceededTouchSlop || holdDurationMs >= longPressThresholdMs
        }

        @JvmStatic
        fun shouldSuppressTopDragAutoDisable(
            gestureHookInstalled: Boolean,
            wasActive: Boolean,
            wantEnable: Boolean,
            lastDragRawLevel: Float,
            elapsedSinceDragMs: Long
        ): Boolean {
            return !gestureHookInstalled &&
                wasActive &&
                !wantEnable &&
                lastDragRawLevel >= 0.95f &&
                elapsedSinceDragMs in 0L..500L
        }

        enum class SliderDetentZone {
            NONE,
            BOTTOM,
            MID,
            TOP
        }

        @JvmStatic
        fun denormalizeToNativeSliderFraction(
            level: Float,
            floor: Float?,
            allowZeroFloor: Boolean,
            capBelowOne: Boolean = true
        ): Float {
            val l = if (level.isFinite()) level.coerceIn(0.0f, 1.0f) else 1.0f
            val maxVal = if (capBelowOne) 0.9999f else 1.0f
            return if (allowZeroFloor && floor != null && floor in 0.01f..0.35f) {
                (floor + l * (maxVal - floor)).coerceIn(floor, maxVal)
            } else {
                l.coerceIn(0.0f, maxVal)
            }
        }

        @JvmStatic
        fun resolveSliderDetentZone(normalizedLevel: Float, twoWay: Boolean): SliderDetentZone {
            if (!normalizedLevel.isFinite()) return SliderDetentZone.NONE
            return when {
                normalizedLevel <= 0.015f -> SliderDetentZone.BOTTOM
                normalizedLevel >= 0.985f -> SliderDetentZone.TOP
                twoWay && kotlin.math.abs(normalizedLevel - 0.5f) <= 0.025f -> SliderDetentZone.MID
                else -> SliderDetentZone.NONE
            }
        }

        const val DOUBLE_TAP_CONFIRM_WINDOW_MS = 250L
        const val VOCAL_TAP_MAX_HOLD_MS = 500L
        const val VOCAL_LONG_PRESS_EXTRA_DELAY_MS = 180L
        const val VOCAL_LONG_PRESS_MIXER_MS = 400L

        // 1.4.9.31: landscape has no native volume slider, so long-press
        // always opens the mixer; portrait separation-on expands slider.
        @JvmStatic
        fun shouldOpenMixerOnLongPress(separationActive: Boolean, landscape: Boolean): Boolean =
            landscape || !separationActive

        @JvmStatic
        fun shouldSuppressQualityBadge(
            karaokeViewPresent: Boolean,
            karaokeVisible: Boolean,
            fallbackAvoidanceActive: Boolean
        ): Boolean = if (karaokeViewPresent) karaokeVisible else fallbackAvoidanceActive

        /**
         * Host hides vocal_ctrl (GONE) on tracks without lyrics even though
         * isVocalAttenuationAllowed is forced true, stranding an active
         * separation with no way to toggle it off. GONE therefore becomes
         * VISIBLE whenever Sing is ready (or already separating); INVISIBLE
         * is left alone because it belongs to immersive auto-hide.
         */
        @JvmStatic
        fun resolveMicVisibility(requested: Int, separationActive: Boolean, singReady: Boolean): Int =
            if (requested == View.GONE && (separationActive || singReady)) View.VISIBLE else requested

        /**
         * Guard-loop restore decision: only while separating, and only when
         * sibling lyrics controls (translations button) are shown, so an
         * immersive INVISIBLE/alpha fade is never fought.
         */
        @JvmStatic
        fun shouldRestoreMic(
            separationActive: Boolean,
            micVisibility: Int,
            micAlpha: Float,
            siblingControlsShown: Boolean
        ): Boolean = separationActive && siblingControlsShown &&
            (micVisibility != View.VISIBLE || micAlpha < 0.99f)

        /**
         * 1.4.9.30: overlay must not outlive the lyrics page. After a
         * dynamic cover ends the host returns to the control page with
         * the mic faded to alpha=0 (isShown stays true), and the stale
         * overlay over the menu button toggled separation on menu taps.
         * Show the overlay only while the mic is effectively visible:
         * own alpha, ancestor alpha and on-screen rect all present.
         * No-lyrics shield alpha (~0.35) still passes; blank-page
         * alpha=0 passes again once alphaRestore sets it back to 1.
         */
        /**
         * 1.5.1.2: alphaRestore must never interrupt immersive auto-hide.
         * The .32 hostShielded check merged mic+translations, so a
         * translations button disabled for "no translation" made a plain
         * lyrics-page fade look host-shielded and the restore cancelled
         * the host animation, breaking its hidden state (lyrics would
         * not scroll, swipe-down only exited). Restore a control only
         * when that control itself is shielded AND its alpha is stable
         * (no-lyrics shield ~0.35 / blank page 0), never mid-fade.
         */
        @JvmStatic
        fun isAlphaFading(previousAlpha: Float, alpha: Float): Boolean =
            previousAlpha >= 0f && alpha < previousAlpha - 0.02f

        @JvmStatic
        fun shouldAlphaRestore(
            micAlpha: Float,
            transAlpha: Float,
            micShielded: Boolean,
            transShielded: Boolean,
            micFading: Boolean,
            transFading: Boolean,
            autoHideEpisode: Boolean = false
        ): Boolean = !autoHideEpisode && (
            (micShielded && micAlpha < 0.99f && !micFading) ||
                (transShielded && transAlpha < 0.99f && !transFading)
            )

        /**
         * 1.5.1.10: rapid mic taps interrupt the host expand/collapse
         * animation and can leave only the mic at alpha~0 (still
         * enabled/clickable, translations fully shown). That is not
         * auto-hide (both controls fade) and not the no-lyrics shield
         * (mic disabled), so the shielded-only restore never fired and
         * the mic stayed transparent until tapped again. Restore when
         * the mic alone is faded, translations are fully shown and
         * alpha is stable (not mid-fade).
         */
        @JvmStatic
        fun shouldRestoreMicAlphaOnly(
            micAlpha: Float,
            transAlpha: Float,
            transShown: Boolean,
            micFading: Boolean,
            autoHideEpisode: Boolean = false
        ): Boolean = !autoHideEpisode && transShown &&
            micAlpha < 0.99f && transAlpha >= 0.99f && !micFading

        /**
         * 1.5.1.11: 00:15 log proved the mic can vanish with alpha=1.0
         * and isShown=true (guard alpha=1.0, screenshot mic missing,
         * translations shown): rapid taps interrupt the host
         * expand/collapse animation, which the alpha-only restore
         * cannot see. The 450ms visual-state coalescing is the main
         * prevention; this is only a last-resort scale repair.
         *
         * 1.5.1.12: 09:19 log showed the .11 restore was overbroad.
         * The control's own translationY (-982 collapsed / -835
         * expanded, height 256/403) is legitimate host positioning,
         * and icon-sized children legitimately stay alpha=0/INVISIBLE
         * in one state (MaskingView is the lit highlight layer, hidden
         * while separation is off; xp0 is a state glyph). Restoring
         * those left the mic permanently lit and made the guard fight
         * the host every tick. Only near-zero scale is unambiguous.
         */
        @JvmStatic
        fun isMicContentStuck(
            scaleX: Float,
            scaleY: Float,
            translationX: Float,
            translationY: Float,
            width: Int,
            height: Int
        ): Boolean =
            kotlin.math.abs(scaleX) < 0.5f || kotlin.math.abs(scaleY) < 0.5f

        @JvmStatic
        fun shouldRestoreMicContent(
            transAlpha: Float,
            transShown: Boolean,
            autoHideEpisode: Boolean = false
        ): Boolean = !autoHideEpisode && transShown && transAlpha >= 0.99f

        /**
         * 1.5.1.22: rapid double tap can leave the expanded pill
         * (273x403, alpha=1, shown) with every content child hidden
         * by the interrupted host expand/collapse animation: a long
         * blank bar, separation still on, long-press slider dead.
         * Outer-view checks cannot see it. Blank = expanded height
         * while no sized child is effectively visible.
         */
        @JvmStatic
        fun isMicBlankExpanded(
            containerShown: Boolean,
            containerAlpha: Float,
            containerHeight: Int,
            sizedChildCount: Int,
            visibleChildCount: Int
        ): Boolean = containerShown && containerAlpha >= 0.99f &&
            containerHeight >= 320 && sizedChildCount > 0 && visibleChildCount == 0

        /**
         * 1.5.1.14: register-time unhide must not fight host page
         * state. 10:28 log/screenshots: separation off, lyrics page
         * mounted, mic shown=false alpha=0, yet the cover-page
         * chrome (duplicate title/progress/play row) stayed over the
         * lyrics and the cover page was blank after collapsing.
         * Forcing a GONE mic VISIBLE+alpha=1 on every register
         * (separation off, merely Sing-ready) keeps the lyrics
         * chrome group in a shown layout during cover<->lyrics
         * transitions. Unhide only while separating, or when the
         * translations sibling is shown (lyrics controls really up,
         * incl. no-lyrics shield where the button must stay
         * reachable to toggle separation on).
         */
        @JvmStatic
        fun shouldUnhideMicOnRegister(
            separationActive: Boolean,
            translationsShown: Boolean
        ): Boolean = separationActive || translationsShown

        /**
         * 1.5.1.3: the descending-alpha check alone was not enough. The
         * guard ticks every 400ms, so an auto-hide fade can finish
         * between ticks; once alpha is stable at 0 the host may also
         * have disabled the hidden controls, which looked exactly like
         * the no-lyrics shield and alphaRestore/unshield fired,
         * breaking the host hidden state again (lyrics would not
         * scroll after controls auto-hid). Latch an auto-hide episode:
         * controls that were fully shown and then faded to ~0 stay
         * untouched until the host shows them again on its own.
         * No-lyrics shield (~0.35, never ~0) and blank page (alpha 0
         * without ever being shown) do not latch.
         */
        @JvmStatic
        fun nextAutoHideEpisode(
            episode: Boolean,
            chromeWasShown: Boolean,
            effectiveMicAlpha: Float,
            transAlpha: Float
        ): Boolean = when {
            effectiveMicAlpha >= 0.99f && transAlpha >= 0.99f -> false
            episode -> true
            chromeWasShown && effectiveMicAlpha < 0.05f -> true
            else -> false
        }

        @JvmStatic
        fun shouldShowMicOverlay(
            isShown: Boolean,
            micAlpha: Float,
            ancestorAlpha: Float,
            rectVisibleFraction: Float,
            windowVisible: Boolean
        ): Boolean = isShown && windowVisible && micAlpha > 0.05f &&
            ancestorAlpha > 0.02f && rectVisibleFraction >= 0.5f

        data class PlayerSheetBehaviorMethods(
            val onInterceptTouchEvent: Method,
            val onTouchEvent: Method?,
            val onStartNestedScroll: Method?
        )

        @JvmStatic
        fun resolvePlayerSheetBehaviorMethods(
            playerBsbCls: Class<*>,
            bsbCls: Class<*>,
            coordinatorCls: Class<*>
        ): PlayerSheetBehaviorMethods? {
            val interceptMethod = playerBsbCls.declaredMethods.singleOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == coordinatorCls &&
                    m.parameterTypes[1] == View::class.java &&
                    m.parameterTypes[2] == MotionEvent::class.java
            }?.apply { isAccessible = true } ?: return null

            val touchMethod = bsbCls.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.name != interceptMethod.name &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == coordinatorCls &&
                    m.parameterTypes[1] == View::class.java &&
                    m.parameterTypes[2] == MotionEvent::class.java
            }?.apply { isAccessible = true }

            val startNestedScrollMethod = bsbCls.declaredMethods.singleOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    m.parameterTypes.size == 6 &&
                    m.parameterTypes[0] == coordinatorCls &&
                    m.parameterTypes[1] == View::class.java &&
                    m.parameterTypes[2] == View::class.java &&
                    m.parameterTypes[3] == View::class.java &&
                    m.parameterTypes[4] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[5] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            return PlayerSheetBehaviorMethods(interceptMethod, touchMethod, startNestedScrollMethod)
        }

        @JvmStatic
        fun isPointInExpandedBounds(
            rawX: Float,
            rawY: Float,
            left: Float,
            top: Float,
            width: Float,
            height: Float,
            padPx: Float
        ): Boolean {
            if (!rawX.isFinite() || !rawY.isFinite() ||
                !left.isFinite() || !top.isFinite() ||
                !width.isFinite() || !height.isFinite() ||
                !padPx.isFinite() || width <= 0f || height <= 0f
            ) {
                return false
            }
            val pad = padPx.coerceAtLeast(0f)
            return rawX >= left - pad &&
                rawX <= left + width + pad &&
                rawY >= top - pad &&
                rawY <= top + height + pad
        }

        class VocalSheetInterceptLatch {
            private var latched = false

            val isLatched: Boolean
                get() = latched

            fun onDown(shouldBlock: Boolean): Boolean {
                latched = shouldBlock
                return latched
            }

            fun onEvent(actionMasked: Int, activeVocalDrag: Boolean): Boolean {
                val block = latched || activeVocalDrag
                if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                    latched = false
                }
                return block
            }

            fun reset() {
                latched = false
            }
        }

        @JvmStatic
        fun shouldTriggerVocalLongPress(
            exceededTouchSlop: Boolean,
            draggedOrScrolled: Boolean,
            alreadyTriggered: Boolean
        ): Boolean = !exceededTouchSlop && !draggedOrScrolled && !alreadyTriggered

        @JvmStatic
        fun shouldTriggerDoubleTapMixer(
            elapsedSinceFirstTapUpMs: Long,
            windowMs: Long = DOUBLE_TAP_CONFIRM_WINDOW_MS
        ): Boolean = elapsedSinceFirstTapUpMs in 0L..windowMs

        @JvmStatic
        fun shouldThrottleRapidToggle(
            elapsedSinceLastToggleMs: Long,
            cooldownMs: Long = 280L
        ): Boolean = elapsedSinceLastToggleMs in 0L until cooldownMs

        @JvmStatic
        fun stepFullRangeSliderFraction(
            currentFraction: Float,
            distanceY: Float,
            trackHeightPx: Float,
            capBelowOne: Boolean = true
        ): Float {
            val maxVal = if (capBelowOne) 0.9999f else 1.0f
            val cur = if (currentFraction.isFinite()) currentFraction.coerceIn(0.0f, maxVal) else 0.5f
            if (!distanceY.isFinite() || !trackHeightPx.isFinite() || trackHeightPx <= 32f) return cur
            val delta = (distanceY / trackHeightPx).coerceIn(-0.5f, 0.5f)
            return (cur + delta).coerceIn(0.0f, maxVal)
        }

        @JvmStatic
        fun invokePlaybackStateUpdated(controller: Any): Boolean {
            return try {
                var c: Class<*>? = controller.javaClass
                while (c != null && c != Any::class.java) {
                    val m = c.declaredMethods.firstOrNull {
                        it.name == "onPlaybackStateUpdated" && it.parameterTypes.size == 1
                    }
                    if (m != null) {
                        m.isAccessible = true
                        m.invoke(controller, null)
                        return true
                    }
                    c = c.superclass
                }
                false
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun isSinkEndOfStreamHandled(sink: Any): Boolean {
            return try {
                var c: Class<*>? = sink.javaClass
                while (c != null && c != Any::class.java) {
                    try {
                        val f = c.getDeclaredField("handledEndOfStream")
                        f.isAccessible = true
                        return f.getBoolean(sink)
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                true
            } catch (_: Throwable) {
                true
            }
        }

        @JvmStatic
        fun isRendererOutputEos(renderer: Any): Boolean {
            return try {
                var inF: Field? = null
                var outF: Field? = null
                var c: Class<*>? = renderer.javaClass
                while (c != null && c != Any::class.java && (inF == null || outF == null)) {
                    if (inF == null) {
                        inF = try { c.getDeclaredField("inputStreamReceivedEOS").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
                    }
                    if (outF == null) {
                        outF = try { c.getDeclaredField("outputStreamReceivedEOS").apply { isAccessible = true } } catch (_: NoSuchFieldException) { null }
                    }
                    c = c.superclass
                }
                inF != null && outF != null && inF.getBoolean(renderer) && outF.getBoolean(renderer)
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun insertProcessorBeforeAutoMix(
            existing: Array<*>,
            audioProcessorClass: Class<*>,
            element: Any
        ): Array<Any?> {
            val ordered = ArrayList<Any?>(existing.size + 1)
            for (item in existing) {
                if (item != null && item !== element) {
                    ordered.add(item)
                }
            }
            val firstEq = ordered.indexOfFirst { isAutoMixEqualizer(it) }
            if (firstEq >= 0) {
                ordered.add(firstEq, element)
            } else {
                ordered.add(element)
            }
            @Suppress("UNCHECKED_CAST")
            val arr = java.lang.reflect.Array.newInstance(audioProcessorClass, ordered.size) as Array<Any?>
            for (i in ordered.indices) {
                arr[i] = ordered[i]
            }
            return arr
        }

        @JvmStatic
        fun isOrderedBeforeAutoMix(existing: Array<*>, element: Any): Boolean {
            val elemIdx = existing.indexOfFirst { it === element }
            if (elemIdx < 0) return false
            val firstEq = existing.indexOfFirst { isAutoMixEqualizer(it) }
            return firstEq < 0 || elemIdx < firstEq
        }

        @JvmStatic
        fun appendProcessorToConfigObject(
            container: Any,
            audioProcessorClass: Class<*>,
            element: Any
        ): Boolean {
            var injected = false
            var c: Class<*>? = container.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    val ft = f.type
                    if (!ft.isArray || ft.componentType != audioProcessorClass) continue
                    try {
                        f.isAccessible = true
                        val arr = f.get(container) as? Array<*> ?: continue
                        if (isOrderedBeforeAutoMix(arr, element)) {
                            injected = true
                            continue
                        }
                        val updated = insertProcessorBeforeAutoMix(arr, audioProcessorClass, element)
                        f.set(container, updated)
                        injected = true
                    } catch (_: Throwable) {}
                }
                c = c.superclass
            }
            return injected
        }
    }

    private data class SinkAudioSpec(val sampleRate: Int, val channelCount: Int, val encoding: Int)

    private class TrackedBadgeViews(
        val withText: View?,
        val noText: View?,
        var karaoke: View?
    ) {
        var savedWithTextVis: Int? = null
        var savedNoTextVis: Int? = null
        var savedKaraokeVis: Int? = null
        var suppressed: Boolean = false
        var everSuppressed: Boolean = false
        var fadingOut: Boolean = false
        var lastHandledTransitionSeq: Long = -1L
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var preDrawHost: WeakReference<View>? = null
    }

    private class PendingProxyBinding(
        val proxy: SingProxyAudioProcessor,
        val sinkRef: AtomicReference<WeakReference<Any>?>
    )

    private class VocalTouchGestureState {
        var downTimeMs: Long = 0L
        var downX: Float = 0f
        var downY: Float = 0f
        var expandedOrDragged: Boolean = false
        var scrolledOrDragged: Boolean = false
        var exceededTouchSlop: Boolean = false
        var doubleTapHandled: Boolean = false
        var doubleTapCandidate: Boolean = false
        var lastTapUpTimeMs: Long = 0L
        var pendingSingleTapRunnable: Runnable? = null
        var pendingTapPressedView: WeakReference<View>? = null
        var lastDetentZone: SliderDetentZone = SliderDetentZone.NONE
        var lastHapticMs: Long = 0L
        var inOnScroll: Boolean = false
        var lastScrollDy: Float = 0f
        var virtualFraction: Float = Float.NaN
        var virtualFractionInitialized: Boolean = false
        var singleTapUpFired: Boolean = false
        var suppressUpTapFallback: Boolean = false
        var fingerDown: Boolean = false
        var allowNativeShowPress: Boolean = false
        var pendingLongPressExpandRunnable: Runnable? = null
        var pendingLongPressMixerRunnable: Runnable? = null
        var longPressMixerHandled: Boolean = false
        var pendingShowPressEvent: MotionEvent? = null
        var optimisticDesired: Boolean? = null
        var optimisticPrevious: Boolean? = null
        var preScrollFloats: FloatArray? = null
    }

    private val hooks = SingHookGroup()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sinkSingState = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val sinkFormats = Collections.synchronizedMap(WeakHashMap<Any, SinkAudioSpec>())
    private val sinkProxies = Collections.synchronizedMap(WeakHashMap<Any, SingProxyAudioProcessor>())
    private val sinkHasNativeVocals = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val sinkChainLabels = Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val sinkFormatLabels = Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val proxiesByInstance = Collections.synchronizedMap(WeakHashMap<Any, PendingProxyBinding>())
    private val trackedBadges = Collections.synchronizedMap(WeakHashMap<View, TrackedBadgeViews>())
    private val vocalGestureStates = Collections.synchronizedMap(WeakHashMap<Any, VocalTouchGestureState>())
    private val playerSheetVocalLatches = Collections.synchronizedMap(WeakHashMap<Any, VocalSheetInterceptLatch>())
    private var loggedSinkMount = false

    @Volatile private var installed = false
    @Volatile private var internalSeekInProgress = false
    @Volatile private var syncingHostState = false
    @Volatile private var suppressHostInitLevelUntilMs: Long = 0L
    @Volatile private var suppressNativeLevelUntilMs: Long = 0L
    @Volatile private var suppressHostModeUntilMs: Long = 0L
    @Volatile private var lastNativeSliderDragMs: Long = 0L
    @Volatile private var lastNativeSliderRaw: Float = 0f
    @Volatile private var vocalControlFloor: Float? = null
    @Volatile private var vocalGestureHookInstalled = false
    @Volatile private var detectedSliderFractionField: Field? = null
    @Volatile private var vocalControlRef: WeakReference<View>? = null
    @Volatile private var cachedSetSliderFractionMethod: Method? = null
    @Volatile private var lastObservedSliderFraction: Float = Float.NaN
    @Volatile private var pendingSeekRunnable: Runnable? = null
    @Volatile private var lastHostToggleMs: Long = 0L
    @Volatile private var activeVocalDrag: Boolean = false
    @Volatile private var activeScrollState: VocalTouchGestureState? = null
    @Volatile private var cachedSinkPlayToEndMethod: Method? = null
    @Volatile private var cachedSinkHandledEosField: Field? = null
    @Volatile private var cachedRendererInputEosField: Field? = null
    @Volatile private var cachedRendererOutputEosField: Field? = null
    @Volatile private var cachedControllerPlaybackUpdatedMethod: Method? = null
    @Volatile private var lastClockResyncDispatchMs: Long = 0L
    @Volatile private var controllerRef: WeakReference<Any>? = null
    @Volatile private var knownVocalsProcessorRef: WeakReference<Any>? = null
    @Volatile private var activeSinkRef: WeakReference<Any>? = null
    @Volatile private var activeRendererRef: WeakReference<Any>? = null
    @Volatile private var activeVocalsRef: WeakReference<Any>? = null
    @Volatile private var cachedRendererSinkField: Field? = null
    @Volatile private var vocalsProcessorClass: Class<*>? = null
    @Volatile private var audioProcessorClass: Class<*>? = null
    @Volatile private var audioFormatClass: Class<*>? = null
    @Volatile private var badgeStateSub: AutoCloseable? = null
    // 1.4.9.23 mic visibility guard (no-lyrics tracks); replaces the
    // reverted 1.4.9.21/.22 landscape positioning.
    private val micViews = Collections.synchronizedMap(WeakHashMap<View, Boolean>())
    @Volatile private var micGuard: Runnable? = null
    @Volatile private var micLogMs: Long = 0L
    @Volatile private var micOverlay: View? = null
    @Volatile private var micOverlayTarget: WeakReference<View>? = null
    @Volatile private var lastNativeMicDownMs: Long = 0L
    @Volatile private var transOverlay: View? = null
    @Volatile private var transOverlayTarget: WeakReference<View>? = null
    // 1.4.9.29 blank-page: host can leave mic/translate alpha=0 after a
    // cold start on a no-lyrics track (buttons missing, page blank).
    // Restore alpha once per fade episode; re-arm only after the host
    // shows them again, so we never fight the fade every 400ms (.24 spinner).
    @Volatile private var alphaRestoreArmed: Boolean = true
    @Volatile private var alphaLowTicks: Int = 0
    @Volatile private var lastMicAlpha: Float = -1f
    @Volatile private var lastTransAlpha: Float = -1f
    // 1.5.1.3 auto-hide episode latch (see nextAutoHideEpisode).
    @Volatile private var chromeWasShown: Boolean = false
    @Volatile private var autoHideEpisode: Boolean = false
    @Volatile private var micAlphaOnlyLowTicks: Int = 0
    // 1.5.1.10: coalesce host visual-state applies; rapid taps queued
    // r()/p() expand/collapse calls (twice per tap: optimistic+notify)
    // that interrupted each other's animation and left the mic alpha~0.
    @Volatile private var visualStateGeneration: Long = 0L
    @Volatile private var lastVisualStateAppliedMs: Long = 0L
    @Volatile private var micContentStuckTicks: Int = 0

    private fun isActiveSink(sink: Any): Boolean {
        val cur = activeSinkRef?.get()
        return cur == null || cur === sink
    }

    private fun createSinkProxyWithOwner(ownerRef: AtomicReference<WeakReference<Any>?>): PendingProxyBinding? {
        val apCls = audioProcessorClass ?: return null
        val afCls = audioFormatClass ?: return null
        return try {
            val proxy = SingProxyAudioProcessor(
                processor = processor,
                audioProcessorInterface = apCls,
                audioFormatClass = afCls,
                isNativeVocalsActive = {
                    val owner = ownerRef.get()?.get()
                    owner != null && sinkHasNativeVocals[owner] == true
                },
                onActiveInput = {
                    ownerRef.get()?.get()?.let { s ->
                        val prev = activeSinkRef?.get()
                        activeSinkRef = WeakReference(s)
                        if (prev !== s) {
                            drainGuard.reset()
                            val cLabel = sinkChainLabels[s]
                            val fLabel = sinkFormatLabels[s]
                            if (!cLabel.isNullOrBlank()) {
                                processor.updatePipelineTelemetry(cLabel, fLabel.orEmpty())
                            }
                        }
                    }
                },
                shouldControlEngine = {
                    val owner = ownerRef.get()?.get()
                    owner == null || isActiveSink(owner)
                },
                sinkDraining = {
                    val owner = ownerRef.get()?.get()
                    owner != null && ((getField(owner, "drainingAudioProcessorIndex") as? Int) ?: -1) >= 0
                }
            )
            val binding = PendingProxyBinding(proxy, ownerRef)
            proxiesByInstance[proxy.proxyInstance] = binding
            binding
        } catch (t: Throwable) {
            runtime.log("Sing 创建代理 AudioProcessor 失败", t)
            null
        }
    }

    private fun getOrCreateSinkProxy(sink: Any): SingProxyAudioProcessor? {
        sinkProxies[sink]?.let { return it }
        synchronized(sinkProxies) {
            sinkProxies[sink]?.let { return it }
            // Check if createAudioProcessors already injected a per-renderer proxy into this sink's arrays.
            for (fieldName in arrayOf("toIntPcmAvailableAudioProcessors", "toFloatPcmAvailableAudioProcessors")) {
                val arr = try { getField(sink, fieldName) as? Array<*> } catch (_: Throwable) { null } ?: continue
                for (elem in arr) {
                    if (elem != null && isSingProxy(elem)) {
                        val binding = proxiesByInstance[elem]
                        if (binding != null) {
                            val currentOwner = binding.sinkRef.get()?.get()
                            if (currentOwner == null || currentOwner === sink) {
                                binding.sinkRef.set(WeakReference(sink))
                                sinkProxies[sink] = binding.proxy
                                return binding.proxy
                            }
                        }
                    }
                }
            }
            val ownerRef = AtomicReference<WeakReference<Any>?>(WeakReference(sink))
            val created = createSinkProxyWithOwner(ownerRef)?.proxy ?: return null
            sinkProxies[sink] = created
            return created
        }
    }

    @Synchronized
    fun install() {
        if (installed) return
        val cl = runtime.hostClassLoader
        vocalsProcessorClass = findClass(VOCALS_PROCESSOR, cl)
        audioProcessorClass = findClass(AUDIO_PROCESSOR, cl)
        audioFormatClass = findClass(AUDIO_FORMAT, cl)

        try {
            installVocalStateHooks(cl)
            installTrackEligibilityHooks(cl)
            installResamplerGuard(cl)
            installRendererHooks(cl)
            installAudioSinkHooks(cl)
            installVocalsProcessorHooks(cl)
            installExoPlayerVocalGuards(cl)
            installCrossFadeGuard(cl)
            installPlaybackControllerHooks(cl)
            installVocalControlTouchHooks(cl)
            installBadgeAvoidanceHooks(cl)
            processor.onClockResyncNeeded = { withFollowUps ->
                if (withFollowUps) {
                    val track = activeSinkRef?.get()?.let { getField(it, "audioTrack") } as? android.media.AudioTrack
                    if (track != null) {
                        initialHead = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                        pendingTrack = WeakReference(track)
                    }
                }
                notifyHostPlaybackClockResync(withFollowUps)
            }
            badgeStateSub = SingBadgeState.addListener(Runnable {
                val active = SingBadgeState.isSingBadgeAvoidanceActive
                val transition = SingBadgeState.lastTransition
                val seq = SingBadgeState.transitionSeq
                mainHandler.post { applyBadgeAvoidanceToTrackedViews(active, transition, seq, fromHostBind = false) }
            })
            installed = true
        } catch (t: Throwable) {
            badgeStateSub?.let { try { it.close() } catch (_: Throwable) {} }
            badgeStateSub = null
            hooks.close()
            throw t
        }
    }

    override fun close() {
        synchronized(this) {
            installed = false
            controllerRef = null
            knownVocalsProcessorRef = null
            activeSinkRef = null
            activeRendererRef = null
            activeVocalsRef = null
            cachedRendererSinkField = null
            sinkSingState.clear()
            sinkFormats.clear()
            sinkProxies.clear()
            sinkHasNativeVocals.clear()
            sinkChainLabels.clear()
            sinkFormatLabels.clear()
            proxiesByInstance.clear()
            synchronized(vocalGestureStates) {
                for (st in vocalGestureStates.values) {
                    st.pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
                    st.pendingSingleTapRunnable = null
                    st.pendingTapPressedView?.get()?.isPressed = false
                    st.pendingTapPressedView = null
                    cancelPendingLongPressExpand(st)
                    st.fingerDown = false
                    st.allowNativeShowPress = false
                    st.doubleTapHandled = false
                    st.doubleTapCandidate = false
                    st.inOnScroll = false
                    st.virtualFractionInitialized = false
                    st.virtualFraction = Float.NaN
                    st.singleTapUpFired = false
                    st.suppressUpTapFallback = false
                }
                vocalGestureStates.clear()
            }
            playerSheetVocalLatches.clear()
            cancelPendingSyncSeek()
            vocalGestureHookInstalled = false
            detectedSliderFractionField = null
            vocalControlRef = null
            micGuard?.let { mainHandler.removeCallbacks(it) }; micGuard = null; micViews.clear()
            cachedSetSliderFractionMethod = null
            lastObservedSliderFraction = Float.NaN
            activeVocalDrag = false
            activeScrollState = null
            lastHostToggleMs = 0L
            cachedSinkPlayToEndMethod = null
            cachedSinkHandledEosField = null
            cachedRendererInputEosField = null
            cachedRendererOutputEosField = null
            cachedControllerPlaybackUpdatedMethod = null
            lastClockResyncDispatchMs = 0L
            processor.onClockResyncNeeded = null
            badgeStateSub?.let { try { it.close() } catch (_: Throwable) {} }
            badgeStateSub = null
            SingBadgeState.resetImmediate()
            mainHandler.post {
                applyBadgeAvoidanceToTrackedViews(
                    active = false,
                    transition = SingBadgeTransition.RESTORE_IMMEDIATE,
                    transitionSeq = SingBadgeState.transitionSeq,
                    fromHostBind = false
                )
                detachAllBadgePreDrawGuards()
                trackedBadges.clear()
            }
            SingClockSync.reset()
            hooks.close()
        }
    }

    private fun dispatchPlaybackClockUpdate() {
        if (!installed || !processor.isEnabled) return
        val ctrl = controllerRef?.get() ?: return
        val cached = cachedControllerPlaybackUpdatedMethod?.takeIf {
            it.declaringClass.isInstance(ctrl)
        }
        if (cached != null) {
            try {
                cached.invoke(ctrl, null)
            } catch (_: Throwable) {}
            return
        }
        var c: Class<*>? = ctrl.javaClass
        while (c != null && c != Any::class.java) {
            val m = c.declaredMethods.firstOrNull {
                it.name == "onPlaybackStateUpdated" && it.parameterTypes.size == 1
            }
            if (m != null) {
                m.isAccessible = true
                cachedControllerPlaybackUpdatedMethod = m
                try {
                    m.invoke(ctrl, null)
                } catch (_: Throwable) {}
                return
            }
            c = c.superclass
        }
    }

    private fun notifyHostPlaybackClockResync(withFollowUps: Boolean) {
        if (!installed || !processor.isEnabled) return
        val now = System.currentTimeMillis()
        if (!withFollowUps && now - lastClockResyncDispatchMs < 300L) return
        lastClockResyncDispatchMs = now
        mainHandler.post { dispatchPlaybackClockUpdate() }
        if (withFollowUps) {
            mainHandler.postDelayed({ dispatchPlaybackClockUpdate() }, 250L)
            mainHandler.postDelayed({ dispatchPlaybackClockUpdate() }, 700L)
        }
    }

    private val drainGuard = SingDrainGuard()
    private var pendingTrack: WeakReference<android.media.AudioTrack>? = null
    private var initialHead = 0
    private var nextHeadCheckMs = 0L

    // First separated PCM is still upstream of AutoMix and the hardware queue.
    // Refresh the controller once more only when the actual playback head advances.
    private fun observePlaybackStart(sink: Any) {
        val ref = pendingTrack ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextHeadCheckMs) return
        nextHeadCheckMs = now + 80L
        val track = ref.get()
        if (track == null || getField(sink, "audioTrack") !== track || processor.isPriming) {
            pendingTrack = null
            return
        }
        val head = runCatching { track.playbackHeadPosition }.getOrNull() ?: return
        if (head != initialHead && head != 0) {
            pendingTrack = null
            notifyHostPlaybackClockResync(true)
        }
    }

    private fun needsFinalDrain(sink: Any): Boolean =
        !fastIsSinkEndOfStreamHandled(sink) && getField(sink, "pendingConfiguration") == null &&
            getField(sink, "audioTrack") != null

    private fun fastIsSinkEndOfStreamHandled(sink: Any): Boolean {
        val f = cachedSinkHandledEosField?.takeIf { it.declaringClass.isInstance(sink) }
            ?: findField(sink.javaClass, "handledEndOfStream")?.also { cachedSinkHandledEosField = it }
            ?: return true
        return try {
            f.getBoolean(sink)
        } catch (_: Throwable) {
            true
        }
    }

    private fun fastIsRendererOutputEos(renderer: Any): Boolean {
        val inF = cachedRendererInputEosField?.takeIf { it.declaringClass.isInstance(renderer) }
            ?: findField(renderer.javaClass, "inputStreamReceivedEOS")?.also { cachedRendererInputEosField = it }
            ?: return false
        val outF = cachedRendererOutputEosField?.takeIf { it.declaringClass.isInstance(renderer) }
            ?: findField(renderer.javaClass, "outputStreamReceivedEOS")?.also { cachedRendererOutputEosField = it }
            ?: return false
        return try {
            inF.getBoolean(renderer) && outF.getBoolean(renderer)
        } catch (_: Throwable) {
            false
        }
    }

    private fun cancelPendingSyncSeek() {
        val pending = pendingSeekRunnable
        if (pending != null) {
            mainHandler.removeCallbacks(pending)
            pendingSeekRunnable = null
        }
    }

    private fun setDisallowParentIntercept(view: View?, disallow: Boolean) {
        var p = view?.parent
        var depth = 0
        while (p != null && depth < 64) {
            try {
                p.requestDisallowInterceptTouchEvent(disallow)
            } catch (_: Throwable) {}
            p = p.parent
            depth++
        }
    }

    private fun isEventInVocalControlRegion(coordinator: View, ev: MotionEvent): Boolean {
        val ctrl = vocalControlRef?.get() ?: return false
        if (!ctrl.isAttachedToWindow || !ctrl.isShown || ctrl.width <= 0 || ctrl.height <= 0) {
            return false
        }
        val ctrlToken = ctrl.windowToken
        val coordToken = coordinator.windowToken
        if ((ctrlToken != null || coordToken != null) && ctrlToken !== coordToken) {
            return false
        }
        val loc = IntArray(2)
        ctrl.getLocationOnScreen(loc)
        val w = ctrl.width * kotlin.math.abs(ctrl.scaleX).coerceAtLeast(1f)
        val h = ctrl.height * kotlin.math.abs(ctrl.scaleY).coerceAtLeast(1f)
        val padPx = VOCAL_SHEET_HIT_SLOP_DP * (ctrl.resources?.displayMetrics?.density ?: 3f)
        return isPointInExpandedBounds(
            rawX = ev.rawX,
            rawY = ev.rawY,
            left = loc[0].toFloat(),
            top = loc[1].toFloat(),
            width = w,
            height = h,
            padPx = padPx
        )
    }

    private fun installPlayerSheetVocalDragGuard(cl: ClassLoader) {
        val playerBsbCls = findClass(PLAYER_BOTTOM_SHEET_BEHAVIOR, cl) ?: return
        val bsbCls = findClass(BOTTOM_SHEET_BEHAVIOR, cl) ?: playerBsbCls.superclass ?: return
        val coordCls = findClass(COORDINATOR_LAYOUT, cl) ?: return
        val methods = resolvePlayerSheetBehaviorMethods(playerBsbCls, bsbCls, coordCls) ?: return

        fun isTargetPlayerBehavior(receiver: Any?): Boolean =
            receiver != null &&
                playerBsbCls.isInstance(receiver) &&
                receiver.javaClass.name != STATIC_COLLAPSED_BEHAVIOR

        hooks.add(runtime.hooks.hook(methods.onInterceptTouchEvent, false, object : PluginHook {
            override fun before(call: PluginCall) {
                val behavior = call.receiver ?: return
                if (!isTargetPlayerBehavior(behavior)) return
                val coordinator = call.arguments.getOrNull(0) as? View ?: return
                val ev = call.arguments.getOrNull(2) as? MotionEvent ?: return
                val block = synchronized(playerSheetVocalLatches) {
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        val shouldBlock = activeVocalDrag || isEventInVocalControlRegion(coordinator, ev)
                        if (shouldBlock) {
                            val latch = VocalSheetInterceptLatch().also { it.onDown(true) }
                            playerSheetVocalLatches[behavior] = latch
                        } else {
                            playerSheetVocalLatches.remove(behavior)
                        }
                        shouldBlock
                    } else {
                        val latch = playerSheetVocalLatches[behavior]
                        val blocked = if (latch != null) {
                            latch.onEvent(ev.actionMasked, activeVocalDrag)
                        } else {
                            activeVocalDrag
                        }
                        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                            playerSheetVocalLatches.remove(behavior)
                        }
                        blocked
                    }
                }
                if (block) {
                    call.returnResult(false)
                }
            }
        }))

        methods.onTouchEvent?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val behavior = call.receiver ?: return
                    if (!isTargetPlayerBehavior(behavior)) return
                    val ev = call.arguments.getOrNull(2) as? MotionEvent ?: return
                    val block = synchronized(playerSheetVocalLatches) {
                        val blocked = activeVocalDrag || playerSheetVocalLatches[behavior]?.isLatched == true
                        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                            playerSheetVocalLatches.remove(behavior)
                        }
                        blocked
                    }
                    if (block) {
                        call.returnResult(false)
                    }
                }
            }))
        }

        methods.onStartNestedScroll?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val behavior = call.receiver ?: return
                    if (!isTargetPlayerBehavior(behavior)) return
                    val block = synchronized(playerSheetVocalLatches) {
                        activeVocalDrag || playerSheetVocalLatches[behavior]?.isLatched == true
                    }
                    if (block) {
                        call.returnResult(false)
                    }
                }
            }))
        }

        runtime.log("Sing 已挂载播放页底部弹窗防下滑收起保护 (${playerBsbCls.name})", null)
    }

    private fun requestSyncSeek(controller: Any?, targetMs: Long, delayMs: Long = 80L) {
        if (targetMs < 0L) return
        runtime.log("Sing sync seek scheduled targetMs=$targetMs delayMs=$delayMs t=${System.currentTimeMillis()}", null)
        cancelPendingSyncSeek()
        val task = object : Runnable {
            override fun run() {
                if (pendingSeekRunnable === this) {
                    pendingSeekRunnable = null
                }
                try {
                    val ctrl = controllerRef?.get() ?: controller ?: return
                    internalSeekInProgress = true
                    findMethod(ctrl.javaClass, "seekToPosition", Long::class.javaPrimitiveType!!)
                        ?.invoke(ctrl, targetMs.coerceAtLeast(0L))
                } catch (_: Throwable) {
                } finally {
                    internalSeekInProgress = false
                }
            }
        }
        pendingSeekRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun isVisualZeroFloorActive(): Boolean =
        allowZeroFloor() && cachedSetSliderFractionMethod != null

    fun syncNativeSliderLevel(vocalGain: Float, accompanimentGain: Float, twoWay: Boolean) {
        if (!installed) return
        val normalized = SingStemMixer.unmapNativeSlider(vocalGain, accompanimentGain, twoWay)
        val effectiveFloor = if (isVisualZeroFloorActive()) null else vocalControlFloor
        val nativeFraction = denormalizeToNativeSliderFraction(
            level = normalized,
            floor = effectiveFloor,
            allowZeroFloor = allowZeroFloor(),
            capBelowOne = processor.isEnabled
        )
        mainHandler.post {
            if (!installed) return@post
            syncingHostState = true
            try {
                val ctrlView = vocalControlRef?.get()
                if (ctrlView != null && ctrlView.isAttachedToWindow) {
                    try {
                        cachedSetSliderFractionMethod?.invoke(ctrlView, nativeFraction)
                            ?: detectedSliderFractionField?.setFloat(ctrlView, nativeFraction)
                    } catch (_: Throwable) {}
                }
                if (processor.isEnabled) {
                    val controller = controllerRef?.get()
                    if (controller != null) {
                        try {
                            findMethod(controller.javaClass, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)
                                ?.invoke(controller, nativeFraction)
                        } catch (_: Throwable) {}
                    }
                }
            } finally {
                syncingHostState = false
            }
        }
    }


    /**
     * 1.5.1.12: last-resort repair for a mic left invisible by an
     * interrupted host expand/collapse animation: restore near-zero
     * scale only. Never touch translation (host positioning, e.g.
     * translationY=-982 collapsed) or child alpha/visibility
     * (MaskingView highlight and state glyphs are legitimately
     * hidden in one state; restoring them left the mic always lit
     * in 1.5.1.11). Returns true if anything was repaired.
     */
    private fun restoreMicContentIfStuck(mic: View, reason: String): Boolean {
        var repaired = false
        fun fix(v: View, isSelf: Boolean) {
            if (isMicContentStuck(
                    v.scaleX, v.scaleY, v.translationX, v.translationY, v.width, v.height
                )
            ) {
                logMicForce(
                    "micContentRestore $reason view=${v.javaClass.simpleName} self=$isSelf " +
                        "alpha=${v.alpha} scale=${v.scaleX}x${v.scaleY} " +
                        "trans=${v.translationX},${v.translationY} size=${v.width}x${v.height} vis=${v.visibility}"
                )
                runCatching {
                    v.animate()?.cancel()
                    if (kotlin.math.abs(v.scaleX) < 0.5f) v.scaleX = 1f
                    if (kotlin.math.abs(v.scaleY) < 0.5f) v.scaleY = 1f
                    v.invalidate()
                }
                repaired = true
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) fix(v.getChildAt(i), false)
        }
        runCatching { fix(mic, true) }
        if (repaired) runCatching { mic.invalidate() }
        return repaired
    }

    private fun micContentStuck(mic: View): Boolean {
        var stuck = false
        fun scan(v: View) {
            if (stuck) return
            if (isMicContentStuck(v.scaleX, v.scaleY, v.translationX, v.translationY, v.width, v.height)) {
                stuck = true; return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) scan(v.getChildAt(i))
        }
        runCatching { scan(mic) }
        return stuck
    }

    /**
     * 1.5.1.22: settle-time repair for the blank expanded pill.
     * Only when every sized child is effectively hidden (never the
     * .11 overbroad restore): bring children back, except the
     * MaskingView highlight while separation is off (.12 lesson).
     */
    private fun restoreBlankExpandedMic(mic: View, desired: Boolean): Boolean {
        if (mic !is ViewGroup) return false
        val children = mutableListOf<View>()
        fun collect(v: View) {
            if (v is ViewGroup) for (i in 0 until v.childCount) {
                val c = v.getChildAt(i); children.add(c); collect(c)
            }
        }
        runCatching { collect(mic) }
        val sized = children.filter { it.width > 0 && it.height > 0 }
        val visible = sized.count {
            it.visibility == View.VISIBLE && it.alpha > 0.05f &&
                kotlin.math.abs(it.scaleX) >= 0.5f && kotlin.math.abs(it.scaleY) >= 0.5f
        }
        if (!isMicBlankExpanded(mic.isShown, mic.alpha, mic.height, sized.size, visible)) return false
        logMicForce(
            "micBlankRestore desired=$desired size=${mic.width}x${mic.height} children=" +
                sized.joinToString(",") {
                    "${it.javaClass.simpleName}:${it.width}x${it.height}:a=${it.alpha}:vis=${it.visibility}:s=${it.scaleX}x${it.scaleY}"
                }
        )
        for (c in sized) {
            if (!desired && c.javaClass.simpleName.contains("Masking")) continue
            runCatching {
                c.animate()?.cancel()
                if (c.visibility == View.INVISIBLE) c.visibility = View.VISIBLE
                if (c.alpha < 0.99f) c.alpha = 1f
                if (kotlin.math.abs(c.scaleX) < 0.5f) c.scaleX = 1f
                if (kotlin.math.abs(c.scaleY) < 0.5f) c.scaleY = 1f
                c.invalidate()
            }
        }
        mic.invalidate()
        return true
    }

    /** Drive host VocalAttenuationControl visual (1635: r(Z)=to ON expand, p(Z)=to OFF collapse).
     * Rotation leaves several mic instances registered (portrait clone + landscape);
     * vocalControlRef may point at a detached one whose r/p throws, so apply to the
     * tapped view first and every attached registered instance. */
    fun applyHostVisualState(desired: Boolean, source: String, preferred: View? = null) {
        val generation = ++visualStateGeneration
        // 1.5.1.22: coalesce window 450->700ms (host expand/collapse
        // outlasts 450ms; a second tap inside it froze the pill blank).
        // 1.5.1.11: 40ms coalescing was not enough: taps ~150ms apart
        // each applied r()/p() and interrupted the previous host
        // expand/collapse animation, leaving the mic invisible with
        // alpha=1. Apply immediately only if the previous apply is
        // >=450ms old (animation settled); otherwise defer to that
        // boundary so a tap burst applies once, with the final state.
        val nowMs = System.currentTimeMillis()
        val sinceApplied = nowMs - lastVisualStateAppliedMs
        val delayMs = if (lastVisualStateAppliedMs == 0L || sinceApplied >= 700L) 40L
            else (700L - sinceApplied).coerceAtLeast(40L)
        mainHandler.postDelayed({
            if (generation != visualStateGeneration) return@postDelayed
            lastVisualStateAppliedMs = System.currentTimeMillis()
            suppressHostModeUntilMs = System.currentTimeMillis() + 1200L
            suppressNativeLevelUntilMs = System.currentTimeMillis() + 1200L
            val targets = LinkedHashSet<View>()
            preferred?.takeIf { it.javaClass.simpleName == "VocalAttenuationControl" }?.let { targets.add(it) }
            synchronized(micViews) { micViews.keys.toList() }
                .filter { it.javaClass.simpleName == "VocalAttenuationControl" && it.isAttachedToWindow }
                .forEach { targets.add(it) }
            vocalControlRef?.get()?.takeIf { it.isAttachedToWindow }?.let { targets.add(it) }
            var ok=false; var method="none"; var error=""
            for (ctrlView in targets) {
                // 1635 landscape: p(true)/r(true) throws inside the host
                // onTouchStateListener before the collapse/expand coroutine is
                // launched, so the bar never animates. The boolean only gates
                // that listener (host mode sync is suppressed by us anyway);
                // false still runs the native animation. Fall back to true.
                val m = findMethod(ctrlView.javaClass, if (desired) "r" else "p", Boolean::class.javaPrimitiveType!!)
                if (m != null) {
                    for (arg in booleanArrayOf(false, true)) {
                        try { m.invoke(ctrlView, arg); method=m.name+"("+arg+")"; ok=true; break }
                        catch (t: Throwable) {
                            val cause=(t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                            error=cause.javaClass.simpleName+":"+cause.message
                        }
                    }
                }
                ctrlView.invalidate()
            }
            if (!ok) {
                for (ctrlView in targets) runCatching {
                    ctrlView.isSelected = desired; ctrlView.isActivated = desired
                    if (ctrlView is android.view.ViewGroup) for (i in 0 until ctrlView.childCount) {
                        ctrlView.getChildAt(i).isActivated = desired
                        ctrlView.getChildAt(i).isSelected = desired
                    }
                    method="activatedFallback"; ok=true
                }
            }
            runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing visualState applied desired=$desired source=$source method=$method ok=$ok targets=${targets.size} err=$error t=${System.currentTimeMillis()}") }
            // After the host animation settles, repair a mic left
            // transparent by an interrupted expand/collapse.
            mainHandler.postDelayed({
                if (generation != visualStateGeneration) return@postDelayed
                val targets2 = synchronized(micViews) { micViews.keys.toList() }
                    .filter { it.javaClass.simpleName == "VocalAttenuationControl" && it.isAttachedToWindow && it.isShown }
                for (ctrlView in targets2) {
                    if (ctrlView.alpha < 0.99f) {
                        logMicForce("visualState settle alphaRestore alpha=${ctrlView.alpha} desired=$desired")
                        runCatching { ctrlView.animate()?.cancel(); ctrlView.alpha = 1f; ctrlView.invalidate() }
                    }
                    restoreMicContentIfStuck(ctrlView, "visualState settle desired=$desired")
                    restoreBlankExpandedMic(ctrlView, desired)
                }
            }, 650L)
        }, delayMs)
    }

    fun notifyHostSeparationState(active: Boolean) {
        val controller = controllerRef?.get() ?: return
        val posBefore = readControllerPosition(controller)
        val cushionMs = if (!active) processor.bufferedCushionMs else 0L
        if (active) {
            suppressHostInitLevelUntilMs = System.currentTimeMillis() + 800L
        }
        applyHostVisualState(active, "notify")
        mainHandler.post {
            syncingHostState = true
            try {
                // 1.4.9.6: do NOT invoke host setVocalAttenuationMode / sync seek on
                // enable: both flush the sink queue -> ~0.5s silence while priming
                // dry frames are discarded. Engine + r()/p() visual already applied.
                if (active) {
                    val normalized = SingStemMixer.unmapNativeSlider(
                        currentVocalVolume(),
                        currentAccompanimentVolume(),
                        isTwoWaySlider()
                    )
                    val effectiveFloor = if (isVisualZeroFloorActive()) null else vocalControlFloor
                    val targetFraction = denormalizeToNativeSliderFraction(
                        level = normalized,
                        floor = effectiveFloor,
                        allowZeroFloor = allowZeroFloor(),
                        capBelowOne = true
                    )
                    val levelMethod = findMethod(controller.javaClass, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)
                    levelMethod?.invoke(controller, targetFraction)
                    vocalControlRef?.get()?.let { ctrlView ->
                        runCatching { cachedSetSliderFractionMethod?.invoke(ctrlView, targetFraction) }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                syncingHostState = false
            }
            if (false) {
            } else if (!active && posBefore >= 0L && cushionMs > 240L && !processor.isExitingDrain) {
                val delayMs = cushionMs - 240L
                cancelPendingSyncSeek()
                val disableSeekTask = object : Runnable {
                    override fun run() {
                        if (pendingSeekRunnable === this) {
                            pendingSeekRunnable = null
                        }
                        try {
                            val ctrl = controllerRef?.get() ?: controller
                            val nowPos = readControllerPosition(ctrl).takeIf { it >= 0L } ?: posBefore
                            val targetMs = if (nowPos >= posBefore + delayMs / 2) {
                                (nowPos - delayMs).coerceAtLeast(0L)
                            } else {
                                (posBefore - 300L).coerceAtLeast(0L)
                            }
                            internalSeekInProgress = true
                            findMethod(ctrl.javaClass, "seekToPosition", Long::class.javaPrimitiveType!!)
                                ?.invoke(ctrl, targetMs)
                        } catch (_: Throwable) {
                        } finally {
                            internalSeekInProgress = false
                        }
                    }
                }
                pendingSeekRunnable = disableSeekTask
                mainHandler.postDelayed(disableSeekTask, 120L)
            }
        }
    }

    private fun obtainOrCreateVocalsProcessor(): Any? {
        knownVocalsProcessorRef?.get()?.let { return it }
        val cls = vocalsProcessorClass ?: return null
        return synchronized(this) {
            knownVocalsProcessorRef?.get()?.let { return@synchronized it }
            try {
                clearStaticForceDisable(cls)
                val zeroArg = cls.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() }
                val instance = if (zeroArg != null) {
                    zeroArg.isAccessible = true
                    zeroArg.newInstance()
                } else {
                    null
                }
                if (instance != null) {
                    try { setField(instance, "FORCE_DISABLE", false) } catch (_: Throwable) {}
                    knownVocalsProcessorRef = WeakReference(instance)
                }
                instance
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun clearStaticForceDisable(procCls: Class<*>) {
        try {
            val f = findField(procCls, "FORCE_DISABLE") ?: return
            if (Modifier.isStatic(f.modifiers)) {
                f.setBoolean(null, false)
            }
        } catch (_: Throwable) {}
    }

    private fun installVocalStateHooks(cl: ClassLoader) {
        for (clsName in listOf(VOCAL_STATE_COMPANION, VOCAL_STATE_PROVIDER)) {
            val cls = findClass(clsName, cl) ?: continue
            findMethod(cls, "isDeviceSupported")?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        call.returnResult(true)
                    }
                }))
            }
            findMethod(cls, "isCodecInputSupported", String::class.java)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val mime = (call.arguments.firstOrNull() as? String)?.trim()?.lowercase().orEmpty()
                        val allowed = mime.contains("mp4a") || mime.contains("aac") || mime.contains("alac") ||
                            mime.contains("ac3") || mime.contains("ac-3") || mime.contains("ec-3") || mime.contains("joc")
                        if (allowed) {
                            call.returnResult(true)
                        }
                    }
                }))
            }
        }
    }

    private fun installTrackEligibilityHooks(cl: ClassLoader) {
        val itemClasses = listOf(
            "com.apple.android.music.model.BasePlaybackItem",
            "com.apple.android.music.playback.model.StoreMediaItem",
            "com.apple.android.music.playback.model.LibraryMediaItem",
            "com.apple.android.music.playback.model.RadioMediaItem"
        )
        for (name in itemClasses) {
            val cls = findClass(name, cl) ?: continue
            val m = findMethod(cls, "isVocalAttenuationAllowed") ?: continue
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (isSingReadyForUi()) {
                        call.returnResult(true)
                    }
                }
            }))
        }
    }

    private fun installResamplerGuard(cl: ClassLoader) {
        val resampleCls = findClass(PREM_RESAMPLE, cl) ?: return
        val formatCls = audioFormatClass ?: return
        val notSet = try {
            formatCls.getField("NOT_SET").get(null)
        } catch (_: Throwable) {
            null
        } ?: return
        val configure = findMethod(resampleCls, "configure", formatCls) ?: return
        hooks.add(runtime.hooks.hook(configure, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (processor.isEnabled) {
                    call.returnResult(notSet)
                }
            }
        }))
    }

    private fun sinkOfRenderer(renderer: Any): Any? {
        val cached = cachedRendererSinkField
        if (cached != null && cached.declaringClass.isInstance(renderer)) {
            return try { cached.get(renderer) } catch (_: Throwable) { null }
        }
        var c: Class<*>? = renderer.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (f.name == "audioSink" || f.type.name.contains("AudioSink")) {
                    try {
                        f.isAccessible = true
                        val v = f.get(renderer)
                        if (v != null) {
                            cachedRendererSinkField = f
                            return v
                        }
                    } catch (_: Throwable) {}
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun formatSpecLabel(spec: SinkAudioSpec?): String {
        if (spec == null) return ""
        val rateText = if (spec.sampleRate % 1000 == 0) {
            "${spec.sampleRate / 1000} kHz"
        } else {
            String.format(Locale.US, "%.1f kHz", spec.sampleRate / 1000.0)
        }
        val encText = when (spec.encoding) {
            PcmOutput.ENCODING_PCM_FLOAT -> "Float32"
            PcmOutput.ENCODING_PCM_16BIT -> "16-bit"
            PcmOutput.ENCODING_PCM_24BIT -> "24-bit"
            PcmOutput.ENCODING_PCM_32BIT -> "32-bit"
            else -> "PCM(${spec.encoding})"
        }
        val chText = if (spec.channelCount == 2) "2ch" else "${spec.channelCount}ch"
        return "$rateText $encText $chText"
    }

    private fun formatChainLabel(activeProcessors: Array<*>): String {
        val names = ArrayList<String>(activeProcessors.size)
        for (p in activeProcessors) {
            if (p == null) continue
            val label = when {
                isAutoMixEqualizer(p) -> "AutoMixEQ"
                isSingProxy(p) -> "SingProxy"
                p.javaClass.name.contains("VocalsAudioProcessor") -> "Vocals"
                p.javaClass.name.contains("FloatResampling") -> "FloatResampler"
                p.javaClass.name.contains("Sonic") -> "Sonic"
                p.javaClass.name.contains("Trimming") -> "Trim"
                p.javaClass.name.contains("ChannelMapping") -> "ChMap"
                else -> p.javaClass.simpleName.ifEmpty { "Proc" }
            }
            names.add(label)
        }
        return if (names.isEmpty()) "Passthrough" else names.joinToString(" → ")
    }

    private var lastTraceMs = 0L

    private fun traceStream(renderer: Any, sink: Any, reason: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (reason == "render" && now - lastTraceMs < 5000L) return
        lastTraceMs = now
        val flags = listOf("inputStreamReceivedEOS", "outputStreamReceivedEOS", "outputStreamChanged",
            "reconfigurationInProgress", "reconfigureOutputBuffers").joinToString("") {
            if (getField(renderer, it) == true) "1" else "0"
        }
        runtime.log("SingStream $reason flags=$flags written=${getField(sink, "writtenPcmBytes")}" +
            " drain=${getField(sink, "drainingAudioProcessorIndex")} pending=${getField(sink, "pendingConfiguration") != null}" +
            " eos=${processor.isEndOfStream} handled=${fastIsSinkEndOfStreamHandled(sink)} " +
            processor.runtimeDiagnosticsSummary(), null)
    }

    private fun installRendererHooks(cl: ClassLoader) {
        val rendererCls = findClass(SV_AUDIO_RENDERER, cl) ?: return
        val apCls = audioProcessorClass

        // Non-destructive SVAudioRendererV2.createAudioProcessors(): keep all existing processors,
        // and insert VocalsAudioProcessor or a per-renderer SingProxyAudioProcessor strictly BEFORE AutoMixEQ.
        if (apCls != null) {
            findMethod(rendererCls, "createAudioProcessors")?.let { m ->
                hooks.add(runtime.hooks.hook(m, PluginHooks.PRIORITY_LOW, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable != null) return
                        val arr = call.result as? Array<*> ?: return
                        if (arr.any { ExternalSingConflictGuard.isExternalSingProxy(it) }) {
                            onExternalConflictDetected()
                            return
                        }
                        val existingVocals = arr.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                        if (existingVocals != null) {
                            knownVocalsProcessorRef = WeakReference(existingVocals)
                            if (!isOrderedBeforeAutoMix(arr, existingVocals)) {
                                call.returnResult(insertProcessorBeforeAutoMix(arr, apCls, existingVocals))
                            }
                            return
                        }
                        val existingProxy = arr.firstOrNull { isSingProxy(it) }
                        if (existingProxy != null) {
                            if (!isOrderedBeforeAutoMix(arr, existingProxy)) {
                                call.returnResult(insertProcessorBeforeAutoMix(arr, apCls, existingProxy))
                            }
                            return
                        }
                        val addition = createSinkProxyWithOwner(AtomicReference(null))?.proxy?.proxyInstance
                            ?: return
                        call.returnResult(insertProcessorBeforeAutoMix(arr, apCls, addition))
                    }
                }))
            }
        }

        findMethod(rendererCls, "onPositionReset", Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (!processor.isEnabled) return
                    val renderer = call.receiver ?: return
                    val curRenderer = activeRendererRef?.get()
                    val curSink = activeSinkRef?.get()
                    val matchesRenderer = curRenderer == null || curRenderer === renderer
                    val matchesSink = curSink == null || sinkOfRenderer(renderer) === curSink
                    if (matchesRenderer && matchesSink) {
                        drainGuard.reset()
                        pendingTrack = null
                        processor.reset()
                    }
                }
            }))
        }

        rendererCls.declaredMethods.firstOrNull { it.name == "onStreamChanged" && it.parameterCount == 2 }?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val renderer = call.receiver ?: return
                    if (!processor.isEnabled || activeRendererRef?.get() !== renderer) return
                    val sink = sinkOfRenderer(renderer) ?: return
                    if (activeSinkRef?.get() !== sink) return
                    traceStream(renderer, sink, "replace")

                }
            }))
        }

        findMethod(rendererCls, "render", Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!)?.let { m ->
            runCatching { runtime.hooks.deoptimize(m) }
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    val renderer = call.receiver ?: return
                    if (!processor.isEnabled) return
                    val sink = sinkOfRenderer(renderer) ?: return
                    if (!isActiveSink(sink)) return
                    if (activeRendererRef?.get() !== renderer) activeRendererRef = WeakReference(renderer)
                    traceStream(renderer, sink, "render")
                    observePlaybackStart(sink)
                    if (!fastIsRendererOutputEos(renderer) &&
                        !(processor.isEndOfStream && getField(renderer, "reconfigureOutputBuffers") == true)) {
                        if (processor.needsBurst && !processor.isEndOfStream) processor.maybeBurstDecode(renderer)
                        return
                    }
                    // Only renderer EOS warrants stopping AudioTrack. Processor EOS also
                    // occurs inside handleBuffer during configuration / speed changes.
                    if (!needsFinalDrain(sink)) return
                    val playToEnd = cachedSinkPlayToEndMethod?.takeIf {
                        it.declaringClass.isInstance(sink)
                    } ?: findMethod(sink.javaClass, "playToEndOfStream")?.also {
                        cachedSinkPlayToEndMethod = it
                    }
                    try {
                        playToEnd?.invoke(sink)
                    } catch (t: Throwable) {
                        runtime.log("Sing 曲末排空失败", t)
                    }
                }
            }))
        }

        findMethod(rendererCls, "getPositionUs")?.let { m ->
            runCatching { runtime.hooks.deoptimize(m) }
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (!processor.isEnabled) return
                    val raw = (call.result as? Number)?.toLong() ?: return
                    val adjusted = SingClockSync.adjustPositionUs(raw)
                    if (adjusted != raw) {
                        call.returnResult(adjusted)
                    }
                }
            }))
        }
    }

    private fun extractFormatSpecFromSink(sink: Any, preferPending: Boolean = false): SinkAudioSpec? {
        // Always prefer live DefaultAudioSink$Configuration's post-resampler output fields
        // (outputSampleRate, outputEncoding, outputPcmFrameSize) so 24-bit/32-bit Lossless
        // tracks converted by FloatResamplingAudioProcessor report ENCODING_PCM_FLOAT (4 bytes)
        // instead of raw 24-bit inputFormat.pcmEncoding (3 bytes).
        try {
            val fieldOrder = if (preferPending) {
                arrayOf("pendingConfiguration", "configuration")
            } else {
                arrayOf("configuration", "pendingConfiguration")
            }
            for (name in fieldOrder) {
                val cfg = try { getField(sink, name) } catch (_: Throwable) { null } ?: continue
                val parsed = extractFormatSpecFromConfiguration(cfg)
                if (parsed != null) {
                    return SinkAudioSpec(parsed[0], parsed[1], parsed[2]).also {
                        sinkFormats[sink] = it
                    }
                }
            }
            var c: Class<*>? = sink.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val cfg = f.get(sink) ?: continue
                    if (!cfg.javaClass.name.contains("Configuration")) continue
                    val parsed = extractFormatSpecFromConfiguration(cfg)
                    if (parsed != null) {
                        return SinkAudioSpec(parsed[0], parsed[1], parsed[2]).also {
                            sinkFormats[sink] = it
                        }
                    }
                }
                c = c.superclass
            }
        } catch (_: Throwable) {}
        return sinkFormats[sink]
    }

    private fun hasLiveConfiguration(sink: Any): Boolean {
        var c: Class<*>? = sink.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                try {
                    f.isAccessible = true
                    val obj = f.get(sink) ?: continue
                    if (obj.javaClass.name.contains("Configuration")) return true
                } catch (_: Throwable) {}
            }
            c = c.superclass
        }
        return false
    }

    private fun ensureSinkHasSingProcessor(sink: Any) {
        val apCls = audioProcessorClass ?: return
        try {
            val toInt = getField(sink, "toIntPcmAvailableAudioProcessors") as? Array<*>
            val toFloat = getField(sink, "toFloatPcmAvailableAudioProcessors") as? Array<*>
            if ((toInt != null && toInt.any { ExternalSingConflictGuard.isExternalSingProxy(it) }) ||
                (toFloat != null && toFloat.any { ExternalSingConflictGuard.isExternalSingProxy(it) })
            ) {
                onExternalConflictDetected()
                return
            }
            val existingVocals = toInt?.firstOrNull { isInitializedVocalsProcessor(it) }
                ?: toFloat?.firstOrNull { isInitializedVocalsProcessor(it) }

            val sinkProxy = getOrCreateSinkProxy(sink)
            val targetProcessor: Any? = if (existingVocals != null) {
                knownVocalsProcessorRef = WeakReference(existingVocals)
                existingVocals
            } else {
                sinkProxy?.proxyInstance
            }
            if (targetProcessor == null) return

            val isProxy = isSingProxy(targetProcessor)

            if (toInt != null && !isOrderedBeforeAutoMix(toInt, targetProcessor)) {
                setField(sink, "toIntPcmAvailableAudioProcessors", insertProcessorBeforeAutoMix(toInt, apCls, targetProcessor))
            }
            if (toFloat != null && !isOrderedBeforeAutoMix(toFloat, targetProcessor)) {
                setField(sink, "toFloatPcmAvailableAudioProcessors", insertProcessorBeforeAutoMix(toFloat, apCls, targetProcessor))
            }

            // CRITICAL: ExoPlayer's setupAudioProcessors() reads configuration.availableAudioProcessors
            // (which is already cached after configure()). Patch configuration & pendingConfiguration too!
            var c: Class<*>? = sink.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val obj = f.get(sink) ?: continue
                    if (obj.javaClass.name.contains("Configuration")) {
                        appendProcessorToConfigObject(obj, apCls, targetProcessor)
                    }
                }
                c = c.superclass
            }

            // Configure ONLY this sink's proxy with the sink's LIVE post-resampler PCM format.
            if (isProxy && sinkProxy != null && processor.isEnabled) {
                extractFormatSpecFromSink(sink)?.let { spec ->
                    sinkProxy.configureRaw(spec.sampleRate, spec.channelCount, spec.encoding)
                }
            }
        } catch (t: Throwable) {
            runtime.log("Sing 挂载 DefaultAudioSink 处理器失败", t)
        }
    }

    private fun installAudioSinkHooks(cl: ClassLoader) {
        val sinkCls = findClass(DEFAULT_AUDIO_SINK, cl) ?: return
        val apCls = audioProcessorClass ?: return

        for (ctor in sinkCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    ensureSinkHasSingProcessor(sink)
                }
            }))
        }

        // During a configuration change, first let processBuffers consume all
        // in-flight upstream PCM. Otherwise EOS may overtake FloatResampler.
        val pump = findMethod(sinkCls, "processBuffers", Long::class.javaPrimitiveType!!)
        if (pump != null) findMethod(sinkCls, "drainAudioProcessorsToEndOfStream")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val sink = call.receiver ?: return
                    if (!processor.isEnabled || activeSinkRef?.get() !== sink ||
                        getField(sink, "drainingAudioProcessorIndex") != -1) return
                    val proxy = sinkProxies[sink]?.proxyInstance ?: return
                    val chain = getField(sink, "activeAudioProcessors") as? Array<*> ?: return
                    val index = chain.indexOfFirst { it === proxy }
                    if (index < 0) return
                    val outputs = getField(sink, "outputBuffers") as? Array<*> ?: return
                    fun hasInput() = (getField(sink, "inputBuffer") as? ByteBuffer)?.hasRemaining() == true ||
                        (0 until index).any { (outputs.getOrNull(it) as? ByteBuffer)?.hasRemaining() == true }
                    if (hasInput()) {
                        try {
                            pump.invoke(sink, Long.MIN_VALUE + 1L)
                            if (hasInput()) call.returnResult(false)
                        } catch (t: Throwable) {
                            runtime.log("Sing 上游尾帧交回宿主处理", t)
                        }
                    }
                }
            }))
        }

        // Observe all DefaultAudioSink.configure(...) overloads (ExoPlayer 2.11 uses int-based args):
        // - before: ensure our processor is in toInt/toFloat BEFORE Configuration snapshots the chain;
        // - after: read pendingConfiguration first, then configuration, to update ONLY this sink's proxy.
        val configureMethods = sinkCls.declaredMethods.filter { m ->
            m.name == "configure" && m.parameterTypes.isNotEmpty()
        }
        for (m in configureMethods) {
            m.isAccessible = true
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    ensureSinkHasSingProcessor(sink)
                }

                override fun after(call: PluginObservation) {
                    if (call.throwable != null) return
                    val sink = call.receiver ?: return
                    val spec = extractFormatSpecFromSink(sink, preferPending = true) ?: return
                    processor.reportConfiguredChannelCount(spec.channelCount)
                    val sinkProxy = sinkProxies[sink] ?: getOrCreateSinkProxy(sink)
                    sinkProxy?.configureRaw(spec.sampleRate, spec.channelCount, spec.encoding)
                }
            }))
        }

        findMethod(sinkCls, "setupAudioProcessors")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    sinkHasNativeVocals[sink] = false
                    if (processor.isEnabled) {
                        ensureSinkHasSingProcessor(sink)
                    }
                }

                override fun after(call: PluginObservation) {
                    val sink = call.receiver ?: return
                    val active = processor.isEnabled
                    sinkSingState[sink] = active
                    try {
                        var finalActive = getField(sink, "activeAudioProcessors") as? Array<*> ?: return
                        if (finalActive.any { ExternalSingConflictGuard.isExternalSingProxy(it) }) {
                            onExternalConflictDetected()
                            return
                        }
                        val hasNativeVocals = finalActive.any { isInitializedVocalsProcessor(it) }
                        val proxyInChain = finalActive.firstOrNull { isSingProxy(it) }
                        val hasProxy = proxyInChain != null
                        sinkHasNativeVocals[sink] = active && hasNativeVocals

                        if (!active && (hasNativeVocals || hasProxy)) {
                            val kept = finalActive.filter { p ->
                                p != null && !isSingProxy(p) && !p.javaClass.name.contains("VocalsAudioProcessor")
                            }
                            finalActive.filter { p ->
                                p != null && (isSingProxy(p) || p.javaClass.name.contains("VocalsAudioProcessor"))
                            }.forEach { p ->
                                findMethod(p!!.javaClass, "flush")?.invoke(p)
                            }
                            @Suppress("UNCHECKED_CAST")
                            val newActive = java.lang.reflect.Array.newInstance(apCls, kept.size) as Array<Any?>
                            kept.forEachIndexed { i, p -> newActive[i] = p }
                            setField(sink, "activeAudioProcessors", newActive)
                            setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(kept.size))
                            findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                            sinkHasNativeVocals[sink] = false
                            finalActive = newActive
                        } else if (active && hasNativeVocals && hasProxy) {
                            // Prefer native VocalsAudioProcessor when active, and guarantee it precedes AutoMixEQ.
                            val vocalsElem = finalActive.first { isInitializedVocalsProcessor(it) }!!
                            finalActive.filter { isSingProxy(it) }.forEach { p ->
                                findMethod(p!!.javaClass, "flush")?.invoke(p)
                            }
                            val withoutProxy = finalActive.filter { p -> p != null && !isSingProxy(p) }.toTypedArray()
                            val reordered = insertProcessorBeforeAutoMix(withoutProxy, apCls, vocalsElem)
                            setField(sink, "activeAudioProcessors", reordered)
                            setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(reordered.size))
                            findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                            finalActive = reordered
                        } else if (active && !hasNativeVocals && !hasProxy) {
                            // Direct fallback: configure this sink's dedicated proxy and insert strictly BEFORE AutoMixEQ.
                            val sinkProxy = getOrCreateSinkProxy(sink)
                            if (sinkProxy != null) {
                                extractFormatSpecFromSink(sink)?.let { spec ->
                                    sinkProxy.configureRaw(spec.sampleRate, spec.channelCount, spec.encoding)
                                }
                                if (sinkProxy.isActiveNow()) {
                                    val newActive = insertProcessorBeforeAutoMix(finalActive, apCls, sinkProxy.proxyInstance)
                                    setField(sink, "activeAudioProcessors", newActive)
                                    setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(newActive.size))
                                    findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                                    finalActive = newActive
                                    if (!loggedSinkMount) {
                                        loggedSinkMount = true
                                        runtime.log("Sing 已通过 DirectAudioSink 挂载实时分离代理处理器", null)
                                    }
                                }
                            }
                        } else if (active && (hasNativeVocals || hasProxy)) {
                            val singElem = finalActive.firstOrNull {
                                isInitializedVocalsProcessor(it) || isSingProxy(it)
                            }
                            if (singElem != null && !isOrderedBeforeAutoMix(finalActive, singElem)) {
                                val reordered = insertProcessorBeforeAutoMix(finalActive, apCls, singElem)
                                setField(sink, "activeAudioProcessors", reordered)
                                setField(sink, "outputBuffers", arrayOfNulls<ByteBuffer>(reordered.size))
                                findMethod(sink.javaClass, "flushAudioProcessors")?.invoke(sink)
                                finalActive = reordered
                                runtime.log("Sing 已将分离处理器调整至 AutoMixEQ 上游以确保局部写入零回环", null)
                            }
                            if (!loggedSinkMount) {
                                loggedSinkMount = true
                                val via = if (hasNativeVocals) "VocalsAudioProcessor" else "DirectAudioSink"
                                runtime.log("Sing 音频处理链已激活 ($via)", null)
                            }
                        }

                        if (active) {
                            val chainLabel = formatChainLabel(finalActive)
                            val liveSpec = extractFormatSpecFromSink(sink)
                            if (liveSpec != null) {
                                processor.reportConfiguredChannelCount(liveSpec.channelCount)
                            }
                            val specLabel = formatSpecLabel(liveSpec)
                            sinkChainLabels[sink] = chainLabel
                            sinkFormatLabels[sink] = specLabel
                            if (isActiveSink(sink)) {
                                processor.updatePipelineTelemetry(chainLabel, specLabel)
                            }
                        }
                    } catch (t: Throwable) {
                        runtime.log("Sing 同步 DefaultAudioSink.activeAudioProcessors 失败", t)
                    }
                }
            }))
        }

        val writeBufferMethod = sinkCls.declaredMethods.firstOrNull { m ->
            m.name == "writeBuffer" &&
                m.parameterTypes.size >= 2 &&
                m.parameterTypes[0] == ByteBuffer::class.java &&
                m.parameterTypes[1] == Long::class.javaPrimitiveType
        }?.apply { isAccessible = true }

        val handleBufferMethods = sinkCls.declaredMethods.filter { m ->
            m.name == "handleBuffer" &&
                m.parameterTypes.size >= 2 &&
                m.parameterTypes[0] == ByteBuffer::class.java &&
                m.parameterTypes[1] == Long::class.javaPrimitiveType
        }
        for (m in handleBufferMethods) {
            m.isAccessible = true
            runCatching { runtime.hooks.deoptimize(m) }
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val sink = call.receiver ?: return
                    val active = processor.isEnabled
                    if (sinkSingState[sink] == active) return
                    try {
                        if (active) {
                            ensureSinkHasSingProcessor(sink)
                        }
                        val inputBuf = getField(sink, "inputBuffer")
                        if (inputBuf == null) {
                            var outputBuf = getField(sink, "outputBuffer") as? ByteBuffer
                            if (outputBuf != null && writeBufferMethod != null) {
                                val ts = (call.arguments[1] as? Number)?.toLong() ?: 0L
                                if (writeBufferMethod.parameterTypes.size == 2) {
                                    writeBufferMethod.invoke(sink, outputBuf, ts)
                                } else {
                                    val wbArgs = arrayOfNulls<Any?>(writeBufferMethod.parameterTypes.size)
                                    wbArgs[0] = outputBuf
                                    wbArgs[1] = ts
                                    for (i in 2 until wbArgs.size) {
                                        wbArgs[i] = if (i < call.arguments.size) call.arguments[i] else 0
                                    }
                                    writeBufferMethod.invoke(sink, *wbArgs)
                                }
                                outputBuf = getField(sink, "outputBuffer") as? ByteBuffer
                            }
                            if (outputBuf != null) {
                                call.returnResult(false)
                                return
                            }
                            findMethod(sink.javaClass, "setupAudioProcessors")?.invoke(sink)
                        }
                    } catch (t: Throwable) {
                        runtime.log("Sing 动态重建音频处理链失败", t)
                    }
                }
            }))
        }

        // Prevent SVAudioRendererV2.isEnded() from declaring EOS while SingSeparationEngine
        // still holds undrained separated frames OR DefaultAudioSink hasn't finished
        // flushing outputBuffer & stopping AudioTrack (handledEndOfStream == false).
        findMethod(sinkCls, "hasPendingData")?.let { m ->
            runCatching { runtime.hooks.deoptimize(m) }
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (call.throwable != null || call.result == true || !processor.isEnabled) return
                    val sink = call.receiver ?: return
                    val renderer = activeRendererRef?.get() ?: return
                    if (!isActiveSink(sink) || sinkOfRenderer(renderer) !== sink ||
                        (!fastIsRendererOutputEos(renderer) && !(processor.isEndOfStream && getField(renderer, "reconfigureOutputBuffers") == true)) || !needsFinalDrain(sink)) return
                    val bytes = (getField(sink, "writtenPcmBytes") as? Number)?.toLong() ?: 0L
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (drainGuard.hold(sink, bytes, now)) {
                        call.returnResult(true)
                    } else if (drainGuard.reportOnce()) {
                        runtime.log("Sing 曲末连续 12 秒无写入，交回宿主处理。bytes=$bytes " +
                            processor.runtimeDiagnosticsSummary(), null)
                    }
                }
            }))
        }

        val posTrackerCls = findClass(AUDIO_TRACK_POSITION_TRACKER, cl)
        if (posTrackerCls != null) {
            findMethod(posTrackerCls, "isStalled", Long::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        if (processor.isPriming) {
                            call.returnResult(false)
                        }
                    }
                }))
            }
        }
    }

    private fun installVocalsProcessorHooks(cl: ClassLoader) {
        val procCls = vocalsProcessorClass ?: return
        clearStaticForceDisable(procCls)
        val formatCls = audioFormatClass

        if (formatCls != null) {
            findMethod(procCls, "onConfigure", formatCls)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val target = call.receiver ?: return
                        val fmt = call.arguments.firstOrNull()
                        if (fmt != null) {
                            val ch = readIntField(fmt, "channelCount", 0)
                            if (ch > 0) processor.reportConfiguredChannelCount(ch)
                        }
                        if (!isInitializedVocalsProcessor(target) && call.arguments.isNotEmpty() && fmt != null) {
                            call.returnResult(fmt)
                        }
                    }

                    override fun after(call: PluginCall) {
                        if (call.throwable == null && call.arguments.isNotEmpty() && call.arguments[0] != null) {
                            call.returnResult(call.arguments[0])
                        }
                    }
                }))
            }
        }

        for (ctor in procCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val target = call.receiver ?: return
                    knownVocalsProcessorRef = WeakReference(target)
                    try {
                        setField(target, "FORCE_DISABLE", false)
                    } catch (_: Throwable) {}
                }
            }))
        }

        findMethod(procCls, "queueInput", ByteBuffer::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val target = call.receiver ?: return
                    val buf = call.arguments.firstOrNull() as? ByteBuffer ?: return
                    if (processor.isEnabled && buf.hasRemaining() &&
                        !processor.wouldRejectStream(target)
                    ) {
                        activeVocalsRef = WeakReference(target)
                    }
                    processor.processQueueInput(target, buf)
                    call.returnResult(null)
                }
            }))
        }

        findMethod(procCls, "onFlush")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (!processor.isEnabled) return
                    // Ownership decides: a retired stream's flush only
                    // ends its retirement, never resets the new stream.
                    call.receiver?.let { processor.reset(it) }
                }
            }))
        }

        findMethod(procCls, "onQueueEndOfStream")?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    if (!processor.isEnabled) return
                    call.receiver?.let { processor.onEndOfStream(it) }
                }
            }))
        }

        findMethod(procCls, "getOutput")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val target = call.receiver ?: return
                    if (!processor.isEnabled) return
                    val currentOut = try {
                        getField(target, "outputBuffer") as? ByteBuffer
                    } catch (_: Throwable) {
                        null
                    }
                    if (currentOut == null || !currentOut.hasRemaining()) {
                        processor.drainPendingOutput(target)
                    }
                }
            }))
        }

        findMethod(procCls, "isEnded")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (processor.isEnabled && call.result == true) {
                        call.returnResult(processor.isEnded(call.receiver))
                    }
                }
            }))
        }

        // Note: slider volume updates are handled exclusively at LocalMediaPlayerController.setVocalAttenuationLevel
        // (and ExoMediaPlayer fallback), NOT on VocalsAudioProcessor.setLevel, preventing double-invocation and
        // host init setLevel(1.0f) clobbering user's vocalVolume to unity gain.

        findMethod(procCls, "setMode", Int::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (syncingHostState) return
                    val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: return
                    val wantEnable = mode == 1
                    val accepted = onUserToggleSeparation(wantEnable)
                    if (wantEnable && !accepted) {
                        call.returnResult(null)
                    }
                }
            }))
        }
    }

    private fun installExoPlayerVocalGuards(cl: ClassLoader) {
        val exoCls = findClass(EXO_MEDIA_PLAYER, cl)
        val vocalsCls = vocalsProcessorClass
        if (exoCls != null) {
            findMethod(exoCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: 0
                        val hasProcessor = vocalsCls != null &&
                            ensureVocalsProcessorOnHost(player, vocalsCls) { obtainOrCreateVocalsProcessor() }
                        if (!hasProcessor) {
                            if (!syncingHostState) {
                                onUserToggleSeparation(mode == 1)
                            }
                            call.returnResult(null)
                        }
                    }

                    override fun after(call: PluginCall) {
                        val err = call.throwable
                        if (err is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationMode 空指针", err)
                            call.returnResult(null)
                        }
                    }
                }))
            }

            findMethod(exoCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun before(call: PluginCall) {
                        val player = call.receiver ?: return
                        val hasProcessor = vocalsCls != null &&
                            ensureVocalsProcessorOnHost(player, vocalsCls) { obtainOrCreateVocalsProcessor() }
                        if (!hasProcessor) {
                            call.returnResult(null)
                        }
                    }

                    override fun after(call: PluginCall) {
                        val err = call.throwable
                        if (err is NullPointerException) {
                            runtime.log("Sing 拦截 ExoMediaPlayer.setVocalAttenuationLevel 空指针", err)
                            call.returnResult(null)
                        }
                    }
                }))
            }
        }

        val fwdCls = findClass(FORWARDING_MEDIA_PLAYER, cl)
        if (fwdCls != null) {
            findMethod(fwdCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            call.returnResult(null)
                        }
                    }
                }))
            }
            findMethod(fwdCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                    override fun after(call: PluginCall) {
                        if (call.throwable is NullPointerException) {
                            call.returnResult(null)
                        }
                    }
                }))
            }
        }
    }

    private fun installCrossFadeGuard(cl: ClassLoader) {
        val fadeCls = findClass(FADE_CONTROL, cl) ?: return
        findMethod(fadeCls, "isCrossFadeEnabled")?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if (processor.isEnabled) {
                        call.returnResult(false)
                    }
                }
            }))
        }
    }

    private fun installPlaybackControllerHooks(cl: ClassLoader) {
        val ctrlCls = findClass(LOCAL_CONTROLLER, cl) ?: return
        for (ctor in ctrlCls.declaredConstructors) {
            ctor.isAccessible = true
            hooks.add(runtime.hooks.observe(ctor, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                }
            }))
        }

        findMethod(ctrlCls, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                    if (syncingHostState) return
                    // Host animates slider level on tap before mode change; that
                    // flip rewrote preset gains (vocal0->1/accomp1->0) and made
                    // separation-on ineffective. Only real drags may set level.
                    if (!activeVocalDrag &&
                        (processor.isExitingDrain ||
                            System.currentTimeMillis() < suppressNativeLevelUntilMs)
                    ) return
                    // Only apply native slider level when Sing is actively running.
                    if (!processor.isEnabled) return
                    val raw = (call.arguments.firstOrNull() as? Number)?.toFloat() ?: 0f
                    // Suppress Apple Music's automatic init/sync setVocalAttenuationLevel(1.0f)
                    // right after Sing turns ON so it NEVER wipes user's vocalVolume back to 1.0f!
                    val now = System.currentTimeMillis()
                    val effectiveFloor = if (isVisualZeroFloorActive()) null else vocalControlFloor
                    if (now < suppressHostInitLevelUntilMs && raw >= 0.995f && currentVocalVolume() < 0.95f) {
                        val restored = denormalizeToNativeSliderFraction(
                            level = SingStemMixer.unmapNativeSlider(
                                currentVocalVolume(),
                                currentAccompanimentVolume(),
                                isTwoWaySlider()
                            ),
                            floor = effectiveFloor,
                            allowZeroFloor = allowZeroFloor(),
                            capBelowOne = true
                        )
                        if (call.arguments.isNotEmpty()) call.arguments[0] = restored
                        return
                    }
                    if (raw.isFinite()) {
                        lastNativeSliderDragMs = now
                        lastNativeSliderRaw = raw
                    }
                    val level = normalizeNativeSliderRaw(raw, effectiveFloor, allowZeroFloor())
                    if (call.arguments.isNotEmpty()) {
                        call.arguments[0] = level
                    }
                    onNativeSliderLevel(level)
                }
            }))
        }

        findMethod(ctrlCls, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val controller = call.receiver ?: return
                    controllerRef = WeakReference(controller)
                    if (System.currentTimeMillis() < suppressHostModeUntilMs) {
                        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing hostMode suppressed visualSync t=${System.currentTimeMillis()}") }
                        call.returnResult(null); return
                    }
                    if (syncingHostState) return
                    val mode = (call.arguments.firstOrNull() as? Number)?.toInt() ?: return
                    val wantEnable = mode == 1
                    val wasActive = currentSeparationActive()
                    val now = System.currentTimeMillis()
                    if (wasActive != wantEnable && shouldThrottleRapidToggle(now - lastHostToggleMs)) {
                        call.returnResult(null)
                        mainHandler.post {
                            syncingHostState = true
                            try {
                                findMethod(controller.javaClass, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)
                                    ?.invoke(controller, if (wasActive) 1 else 0)
                            } catch (_: Throwable) {
                            } finally {
                                syncingHostState = false
                            }
                        }
                        return
                    }
                    if (shouldSuppressTopDragAutoDisable(
                            gestureHookInstalled = vocalGestureHookInstalled,
                            wasActive = wasActive,
                            wantEnable = wantEnable,
                            lastDragRawLevel = lastNativeSliderRaw,
                            elapsedSinceDragMs = now - lastNativeSliderDragMs
                        )
                    ) {
                        onNativeSliderLevel(1.0f)
                        call.returnResult(null)
                        mainHandler.post {
                            syncingHostState = true
                            try {
                                findMethod(controller.javaClass, "setVocalAttenuationMode", Int::class.javaPrimitiveType!!)
                                    ?.invoke(controller, 1)
                                findMethod(controller.javaClass, "setVocalAttenuationLevel", Float::class.javaPrimitiveType!!)
                                    ?.invoke(controller, 0.9999f)
                            } catch (_: Throwable) {
                            } finally {
                                syncingHostState = false
                            }
                        }
                        return
                    }
                    if (wasActive != wantEnable) {
                        lastHostToggleMs = now
                    }
                    val posBefore = if (wasActive != wantEnable) readControllerPosition(controller) else -1L
                    val cushionMs = if (wasActive && !wantEnable) processor.bufferedCushionMs else 0L

                    if (wantEnable) {
                        suppressHostInitLevelUntilMs = now + 800L
                    }
                    val accepted = onUserToggleSeparation(wantEnable)
                    if (wantEnable && !accepted) {
                        call.returnResult(null)
                        return
                    }
                    // 1.4.9.6: no sync seek on enable (sink flush silence).

                    if (wasActive && !wantEnable && posBefore >= 0L && cushionMs > 240L && !processor.isExitingDrain) {
                        val delayMs = cushionMs - 240L
                        cancelPendingSyncSeek()
                        val disableSeekTask = object : Runnable {
                            override fun run() {
                                if (pendingSeekRunnable === this) {
                                    pendingSeekRunnable = null
                                }
                                try {
                                    val ctrl = controllerRef?.get() ?: controller
                                    val nowPos = readControllerPosition(ctrl).takeIf { it >= 0L } ?: posBefore
                                    val targetMs = if (nowPos >= posBefore + delayMs / 2) {
                                        (nowPos - delayMs).coerceAtLeast(0L)
                                    } else {
                                        (posBefore - 300L).coerceAtLeast(0L)
                                    }
                                    internalSeekInProgress = true
                                    findMethod(ctrl.javaClass, "seekToPosition", Long::class.javaPrimitiveType!!)
                                        ?.invoke(ctrl, targetMs)
                                } catch (_: Throwable) {
                                } finally {
                                    internalSeekInProgress = false
                                }
                            }
                        }
                        pendingSeekRunnable = disableSeekTask
                        mainHandler.postDelayed(disableSeekTask, 120L)
                    }
                }
            }))
        }

        for (name in listOf("onPlaybackStateChanged", "onPlaybackStateUpdated")) {
            ctrlCls.declaredMethods.firstOrNull { it.name == name }?.let { m ->
                m.isAccessible = true
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun before(call: PluginObservation) {
                        call.receiver?.let { if (controllerRef?.get() == null) controllerRef = WeakReference(it) }
                    }
                }))
            }
        }

        findMethod(ctrlCls, "seekToPosition", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                    if (!internalSeekInProgress) {
                        cancelPendingSyncSeek()
                        SingBadgeState.onPlaybackSeekOrSkip()
                    }
                }
            }))
        }
        for (name in listOf("skipToNextItem", "skipToPreviousItem")) {
            findMethod(ctrlCls, name)?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        call.receiver?.let { controllerRef = WeakReference(it) }
                        cancelPendingSyncSeek()
                        SingBadgeState.onPlaybackSeekOrSkip()
                    }
                }))
            }
        }
        findMethod(ctrlCls, "skipToQueueItemWithId", Long::class.javaPrimitiveType!!)?.let { m ->
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    call.receiver?.let { controllerRef = WeakReference(it) }
                    cancelPendingSyncSeek()
                    SingBadgeState.onPlaybackSeekOrSkip()
                }
            }))
        }
    }


    private fun idNameOf(v: View): String = try {
        if (v.id == View.NO_ID) "" else v.resources.getResourceEntryName(v.id) ?: ""
    } catch (_: Throwable) { "" }

    private fun collectAll(root: View, out: MutableList<View>) {
        out.add(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) collectAll(root.getChildAt(i), out)
    }

    private fun isMicCandidate(v: View): Boolean =
        v.javaClass.simpleName == "VocalAttenuationControl" || idNameOf(v) == "vocal_ctrl"

    private fun logMic(msg: String) {
        val now = System.currentTimeMillis()
        if (now - micLogMs < 3000L) return
        micLogMs = now
        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing micVis $msg t=$now") }
    }

    private fun logMicForce(msg: String) {
        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing micVis $msg t=${System.currentTimeMillis()}") }
    }

    /** Track a host mic view; un-hide it if the host already GONE'd it. */
    private fun registerMicView(v: View) {
        micViews[v] = true
        if (v.javaClass.simpleName == "VocalAttenuationControl" &&
            (v.isAttachedToWindow || vocalControlRef?.get()?.isAttachedToWindow != true)) {
            vocalControlRef = WeakReference(v)
        }
        val transShownForRegister = runCatching {
            val root = v.rootView
            val tid = root?.resources?.getIdentifier(
                "translations_button", "id", runtime.hostPackageName
            ) ?: 0
            tid != 0 && root?.findViewById<View>(tid)?.isShown == true
        }.getOrDefault(false)
        if (v.visibility == View.GONE &&
            shouldUnhideMicOnRegister(currentSeparationActive(), transShownForRegister) &&
            resolveMicVisibility(View.GONE, currentSeparationActive(), isSingReadyForUi()) == View.VISIBLE
        ) {
            logMic("register unhide ${v.javaClass.simpleName}/${idNameOf(v)} sep=${currentSeparationActive()}")
            v.visibility = View.VISIBLE
            if (v.alpha < 0.99f) { v.animate()?.cancel(); v.alpha = 1f }
        }
        ensureMicGuard()
    }

    private fun discoverMicViews(root: View?) {
        if (root == null) return
        val all = mutableListOf<View>(); collectAll(root, all)
        all.filter { isMicCandidate(it) }.forEach { registerMicView(it) }
    }

    /**
     * While separating, restore a mic the host hid for a no-lyrics track
     * (INVISIBLE/alpha/ancestor), but only when sibling lyrics controls are
     * shown so immersive auto-hide is untouched. Never moves the view.
     */

    // 1.4.9.25: host touch never reaches mic gesture listener on no-lyrics
    // tracks (en/clk already true, alpha shielded, overlay/intercept above).
    // Own transparent overlay over mic bounds handles tap/long-press only
    // while separation active and host alpha shield detected.
    private fun ancestorAlphaOf(v: View): Float {
        var alpha = 1f
        var parent = v.parent
        while (parent is View && parent !== v.rootView) {
            alpha *= parent.alpha
            parent = parent.parent
        }
        return alpha
    }

    private fun rectVisibleFractionOf(v: View): Float {
        if (v.width <= 0 || v.height <= 0) return 0f
        val rect = android.graphics.Rect()
        if (!v.getGlobalVisibleRect(rect)) return 0f
        val area = rect.width().toFloat() * rect.height().toFloat()
        return area / (v.width.toFloat() * v.height.toFloat())
    }

    private fun isOverlayTargetVisible(v: View): Boolean = shouldShowMicOverlay(
        isShown = v.isShown,
        micAlpha = v.alpha,
        ancestorAlpha = ancestorAlphaOf(v),
        rectVisibleFraction = rectVisibleFractionOf(v),
        windowVisible = v.windowVisibility == View.VISIBLE
    )

    private fun isLandscape(v: View?): Boolean {
        if (v == null) return false
        val root = v.rootView
        if (root != null && root.width > 0 && root.height > 0) return root.width > root.height
        return v.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
    }

    private fun ensureMicOverlay(mic: View) {
        if (autoHideEpisode || !isOverlayTargetVisible(mic)) { hideMicOverlay(); return }
        val root = mic.rootView as? ViewGroup ?: return
        var ov = micOverlay
        if (ov == null || ov.parent !== root) {
            ov?.let { (it.parent as? ViewGroup)?.removeView(it) }
            ov = View(mic.context)
            ov.isClickable = false
            var downAt = 0L; var longFired = false; var longTask: Runnable? = null; var nativeHandled = false
            ov.setOnTouchListener { _, ev ->
                val target = micOverlayTarget?.get()
                // 1.5.1.7: buttons hidden (auto-hide) -> overlay must
                // disappear and never consume any part of the gesture,
                // or it blocks lyrics scrolling under it.
                if (target == null || !isOverlayTargetVisible(target)) {
                    hideMicOverlay(); return@setOnTouchListener false
                }
                fun forward(): Boolean {
                    if (target == null || !target.isAttachedToWindow) return false
                    val copy = MotionEvent.obtain(ev)
                    val ml = IntArray(2); target.getLocationInWindow(ml)
                    val ol = IntArray(2); ov.getLocationInWindow(ol)
                    copy.offsetLocation((ol[0] - ml[0]).toFloat(), (ol[1] - ml[1]).toFloat())
                    val handled = runCatching { target.dispatchTouchEvent(copy) }.getOrDefault(false)
                    copy.recycle(); return handled
                }
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Lyrics page gone (control page/menu): let the
                        // touch fall through instead of toggling the mic.
                        if (target == null || !isOverlayTargetVisible(target)) {
                            logMicForce("overlay down passThrough alpha=${target?.alpha}")
                            return@setOnTouchListener false
                        }
                        downAt = ev.eventTime; longFired = false
                        val before = lastNativeMicDownMs
                        forward()
                        nativeHandled = lastNativeMicDownMs != before
                        logMicForce("overlay down nativeHandled=$nativeHandled sep=${currentSeparationActive()}")
                        if (!nativeHandled) {
                            val task = Runnable {
                                if (!shouldOpenMixerOnLongPress(
                                        currentSeparationActive(), isLandscape(target)
                                    )) return@Runnable
                                longFired = true
                                target?.let { t ->
                                    runCatching { t.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                                    logMicForce("overlay longPress openMixer landscape=${isLandscape(t)} sep=${currentSeparationActive()}")
                                    onLongPressVocalControl(t)
                                }
                            }
                            longTask = task; mainHandler.postDelayed(task, 400L)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> { forward(); true }
                    MotionEvent.ACTION_UP -> {
                        longTask?.let { mainHandler.removeCallbacks(it) }
                        forward()
                        if (!nativeHandled && !longFired && ev.eventTime - downAt < 400L) {
                            val desired = !currentSeparationActive()
                            logMicForce("overlay tap fallback toggle desired=$desired")
                            if (onUserToggleSeparation(desired)) {
                                applyHostVisualState(desired, "overlayTap")
                                notifyHostSeparationState(desired)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> { longTask?.let { mainHandler.removeCallbacks(it) }; forward(); true }
                    else -> true
                }
            }
            root.addView(ov, ViewGroup.LayoutParams(1, 1))
            micOverlay = ov
            logMic("overlay installed")
        }
        micOverlayTarget = WeakReference(mic)
        val loc = IntArray(2); mic.getLocationInWindow(loc)
        val rloc = IntArray(2); root.getLocationInWindow(rloc)
        val lp = ov.layoutParams
        if (lp.width != mic.width || lp.height != mic.height) {
            lp.width = mic.width; lp.height = mic.height; ov.layoutParams = lp
        }
        val nx = (loc[0] - rloc[0]).toFloat(); val ny = (loc[1] - rloc[1]).toFloat()
        if (kotlin.math.abs(ov.x - nx) > 0.5f) ov.x = nx
        if (kotlin.math.abs(ov.y - ny) > 0.5f) ov.y = ny
        if (ov.visibility != View.VISIBLE) { ov.visibility = View.VISIBLE; ov.bringToFront() }
    }
    private fun hideMicOverlay() { micOverlay?.visibility = View.GONE }

    // 1.4.9.27: same host shield hits translations_button on no-lyrics
    // tracks (alpha faded, touch intercepted above). Transparent overlay
    // forwards touch to the button; fallback performClick if unhandled.
    private fun ensureTransOverlay(trans: View) {
        if (autoHideEpisode || !isOverlayTargetVisible(trans)) { hideTransOverlay(); return }
        val root = trans.rootView as? ViewGroup ?: return
        var ov = transOverlay
        if (ov == null || ov.parent !== root) {
            ov?.let { (it.parent as? ViewGroup)?.removeView(it) }
            ov = View(trans.context)
            ov.isClickable = false
            var downAt = 0L; var forwardedHandled = false
            ov.setOnTouchListener { _, ev ->
                val target = transOverlayTarget?.get()
                if (target == null || !isOverlayTargetVisible(target)) {
                    hideTransOverlay(); return@setOnTouchListener false
                }
                fun forward(): Boolean {
                    if (target == null || !target.isAttachedToWindow) return false
                    val copy = MotionEvent.obtain(ev)
                    val tl = IntArray(2); target.getLocationInWindow(tl)
                    val ol = IntArray(2); ov.getLocationInWindow(ol)
                    copy.offsetLocation((ol[0] - tl[0]).toFloat(), (ol[1] - tl[1]).toFloat())
                    val handled = runCatching { target.dispatchTouchEvent(copy) }.getOrDefault(false)
                    copy.recycle(); return handled
                }
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (target == null || !isOverlayTargetVisible(target)) {
                            return@setOnTouchListener false
                        }
                        downAt = ev.eventTime; forwardedHandled = forward()
                        logMicForce("trans overlay down handled=$forwardedHandled")
                        true
                    }
                    MotionEvent.ACTION_MOVE -> { forward(); true }
                    MotionEvent.ACTION_UP -> {
                        val upHandled = forward()
                        if (!forwardedHandled && !upHandled && ev.eventTime - downAt < 400L) {
                            logMicForce("trans overlay tap fallback performClick")
                            target?.let { t ->
                                t.isEnabled = true; t.isClickable = true
                                runCatching { t.performClick() }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> { forward(); true }
                    else -> true
                }
            }
            root.addView(ov, ViewGroup.LayoutParams(1, 1))
            transOverlay = ov
            logMic("trans overlay installed")
        }
        transOverlayTarget = WeakReference(trans)
        val loc = IntArray(2); trans.getLocationInWindow(loc)
        val rloc = IntArray(2); root.getLocationInWindow(rloc)
        val lp = ov.layoutParams
        if (lp.width != trans.width || lp.height != trans.height) {
            lp.width = trans.width; lp.height = trans.height; ov.layoutParams = lp
        }
        val nx = (loc[0] - rloc[0]).toFloat(); val ny = (loc[1] - rloc[1]).toFloat()
        if (kotlin.math.abs(ov.x - nx) > 0.5f) ov.x = nx
        if (kotlin.math.abs(ov.y - ny) > 0.5f) ov.y = ny
        if (ov.visibility != View.VISIBLE) { ov.visibility = View.VISIBLE; ov.bringToFront() }
    }
    private fun hideTransOverlay() { transOverlay?.visibility = View.GONE }

    private fun ensureMicGuard() {
        if (micGuard != null) return
        val r = object : Runnable {
            override fun run() {
                if (!installed) { micGuard = null; return }
                try {
                    // 1.4.9.29: process only the single visible mic. Stale
                    // mic instances (other sheets) previously hid the
                    // overlays installed for the visible one, and gating on
                    // Sing-ready left a shown mic unclickable. Overlay
                    // forwarding is harmless when native touch works.
                    run {
                        val views = synchronized(micViews) { micViews.keys.toList() }
                        val best = views.filter { it.isAttachedToWindow }
                            .maxByOrNull { (if (it.isShown) 1L shl 40 else 0L) + it.width.toLong() * it.height }
                        logMic("guard views=${views.size} shown=${best?.isShown} alpha=${best?.alpha} scale=${best?.scaleX}x${best?.scaleY} size=${best?.width}x${best?.height} sep=${currentSeparationActive()} ready=${isSingReadyForUi()}")
                        for (mic in listOfNotNull(best)) {
                            // 1.5.1.3: update auto-hide latch before any
                            // continue, so a fade ending in INVISIBLE /
                            // ancestor-alpha 0 still latches the episode.
                            run {
                                val rootE = mic.rootView
                                val transIdE = rootE?.resources?.getIdentifier(
                                    "translations_button", "id", runtime.hostPackageName) ?: 0
                                val transE = if (transIdE != 0) rootE?.findViewById<View>(transIdE) else null
                                val effE = mic.alpha * ancestorAlphaOf(mic)
                                val transEAlpha = transE?.alpha ?: 1f
                                if (effE >= 0.99f && transEAlpha >= 0.99f) chromeWasShown = true
                                val wasE = autoHideEpisode
                                autoHideEpisode = nextAutoHideEpisode(
                                    autoHideEpisode, chromeWasShown, effE, transEAlpha
                                )
                                if (autoHideEpisode != wasE) {
                                    logMicForce(
                                        "autoHideEpisode=$autoHideEpisode effMic=$effE trans=$transEAlpha " +
                                            "shown=${mic.isShown} micEn=${mic.isEnabled} micClk=${mic.isClickable} " +
                                            "transEn=${transE?.isEnabled} transClk=${transE?.isClickable}"
                                    )
                                    if (autoHideEpisode) alphaLowTicks = 0
                                }
                                // 1.5.1.7: as soon as the buttons are
                                // hidden (auto-hide episode or both faded
                                // out), the mic/translation overlays must
                                // disappear so they cannot block lyrics
                                // scrolling in the lower half.
                                if (autoHideEpisode || (effE <= 0.05f && transEAlpha <= 0.05f)) {
                                    hideMicOverlay(); hideTransOverlay()
                                }
                            }
                            if (!mic.isShown) { hideMicOverlay(); hideTransOverlay(); continue }
                            // 1.4.9.30: lyrics page not visible (dynamic
                            // cover ended -> control page): ancestors faded
                            // or mic clipped off-screen. Hide overlays and
                            // do not alphaRestore/unshield there, or the
                            // overlay sits over the menu button.
                            val ancAlpha = ancestorAlphaOf(mic)
                            val rectFrac = rectVisibleFractionOf(mic)
                            if (ancAlpha <= 0.02f || rectFrac < 0.5f ||
                                mic.windowVisibility != View.VISIBLE
                            ) {
                                logMic("guard pageHidden ancAlpha=$ancAlpha rect=$rectFrac alpha=${mic.alpha}")
                                hideMicOverlay(); hideTransOverlay(); continue
                            }
                            ensureMicOverlay(mic)
                            val hiddenAncestors = mutableListOf<View>()
                            var parent = mic.parent
                            while (parent is View && parent !== mic.rootView) {
                                if (parent.visibility != View.VISIBLE) hiddenAncestors.add(parent)
                                parent = parent.parent
                            }
                            // 1.4.9.24: host also shields no-lyrics controls
                            // (disabled/non-clickable, alpha ~0.35) so visible
                            // mic/translate receive no touch (no tap log).
                            // Restore interaction on mic, translate, ancestors.
                            val root0 = mic.rootView
                            val transId0 = root0?.resources?.getIdentifier(
                                "translations_button", "id", runtime.hostPackageName) ?: 0
                            val trans0 = if (transId0 != 0) root0?.findViewById<View>(transId0) else null
                            if (trans0 != null && trans0.isShown) ensureTransOverlay(trans0) else hideTransOverlay()
                            // Blank page after cold start (no-lyrics): mic and
                            // translate stay alpha=0, so the buttons are
                            // missing even though overlays work. Restore alpha
                            // once per episode (2 low ticks = not mid-animation),
                            // then stay out of the host fade until it shows
                            // them again on its own.
                            val micAlpha = mic.alpha
                            val transAlpha = trans0?.alpha ?: 1f
                            // 1.4.9.32: immersive auto-hide also fades mic/trans
                            // (alpha 0.86->0 over ~seconds, still enabled).
                            // Restoring alpha mid-fade cancelled the host
                            // animation and broke its hidden state: lyrics
                            // would not scroll, swipe-down only exited.
                            // Only restore when host-shielded (no-lyrics:
                            // disabled/non-clickable), never for plain fade.
                            // 1.5.1.2: shield is per-control (a translations
                            // button disabled for no-translation must not
                            // make the mic look shielded) and alpha must be
                            // stable, so a descending auto-hide fade is
                            // never interrupted even if a control is disabled.
                            val micShielded = !mic.isEnabled || !mic.isClickable
                            val transShielded = trans0 != null &&
                                (!trans0.isEnabled || !trans0.isClickable)
                            val micFading = isAlphaFading(lastMicAlpha, micAlpha)
                            val transFading = isAlphaFading(lastTransAlpha, transAlpha)
                            lastMicAlpha = micAlpha; lastTransAlpha = transAlpha
                            // 1.5.1.3: latch auto-hide episode. Effective
                            // alpha includes ancestors (host may fade the
                            // chrome group, not the mic itself).
                            val effMicAlpha = micAlpha * ancAlpha
                            if (effMicAlpha >= 0.99f && transAlpha >= 0.99f) {
                                chromeWasShown = true
                            }
                            val wasEpisode = autoHideEpisode
                            autoHideEpisode = nextAutoHideEpisode(
                                autoHideEpisode, chromeWasShown, effMicAlpha, transAlpha
                            )
                            if (autoHideEpisode != wasEpisode) {
                                logMicForce(
                                    "autoHideEpisode=$autoHideEpisode effMic=$effMicAlpha " +
                                        "trans=$transAlpha micEn=${mic.isEnabled} micClk=${mic.isClickable} " +
                                        "transEn=${trans0?.isEnabled} transClk=${trans0?.isClickable}"
                                )
                                if (autoHideEpisode) alphaLowTicks = 0
                            }
                            if (micAlpha >= 0.99f && transAlpha >= 0.99f) {
                                alphaRestoreArmed = true; alphaLowTicks = 0
                            } else if (alphaRestoreArmed && mic.width > 0 &&
                                trans0?.isShown == true && shouldAlphaRestore(
                                    micAlpha, transAlpha, micShielded, transShielded,
                                    micFading, transFading, autoHideEpisode
                                )
                            ) {
                                alphaLowTicks++
                                if (alphaLowTicks >= 2) {
                                    alphaRestoreArmed = false; alphaLowTicks = 0
                                    logMicForce("alphaRestore mic=$micAlpha trans=$transAlpha micShielded=$micShielded transShielded=$transShielded sep=${currentSeparationActive()}")
                                    if (micShielded && !micFading) {
                                        runCatching { mic.animate()?.cancel(); mic.alpha = 1f }
                                        // 1.5.1.13: do NOT un-fade ancestors.
                                        // The title/star row shares the mic's
                                        // chrome-group ancestors and the host
                                        // fades it out on the lyrics page;
                                        // restoring ancestor alpha brought the
                                        // title row back on top of the
                                        // translation/mic row after frequent
                                        // track switches (09:25 screenshot:
                                        // title+star overlapping both buttons
                                        // while separation was on). Restore
                                        // only the controls themselves; a
                                        // genuinely hidden page is already
                                        // excluded by the ancAlpha guard above.
                                        logMic("alphaRestore ancAlpha=$ancAlpha (ancestors untouched)")
                                    }
                                    if (transShielded && !transFading) {
                                        trans0?.let { t -> runCatching { t.animate()?.cancel(); t.alpha = 1f } }
                                    }
                                    // Alpha back to 1: overlay may show now.
                                    ensureMicOverlay(mic)
                                    trans0?.let { if (it.isShown) ensureTransOverlay(it) }
                                }
                            } else {
                                alphaLowTicks = 0
                            }
                            // 1.5.1.10: mic alone transparent (rapid taps),
                            // translations fully shown: restore mic alpha
                            // after 2 stable ticks; repeatable, not once
                            // per episode, since each burst of taps can
                            // re-interrupt the host animation.
                            if (mic.width > 0 && shouldRestoreMicAlphaOnly(
                                    micAlpha, transAlpha, trans0?.isShown == true,
                                    micFading, autoHideEpisode
                                )
                            ) {
                                micAlphaOnlyLowTicks++
                                if (micAlphaOnlyLowTicks >= 2) {
                                    micAlphaOnlyLowTicks = 0
                                    logMicForce("alphaRestore micOnly mic=$micAlpha trans=$transAlpha sep=${currentSeparationActive()}")
                                    runCatching { mic.animate()?.cancel(); mic.alpha = 1f; mic.invalidate() }
                                    ensureMicOverlay(mic)
                                }
                            } else {
                                micAlphaOnlyLowTicks = 0
                            }
                            // 1.5.1.11/.12: mic invisible with alpha=1
                            // (stuck near-zero scale only; translation
                            // and child alpha/visibility are legitimate
                            // host state) while translations are fully
                            // shown: repair after 2 stable ticks so a
                            // legit expand/collapse animation is never
                            // interrupted mid-flight.
                            if (mic.width > 0 && shouldRestoreMicContent(
                                    transAlpha, trans0?.isShown == true, autoHideEpisode
                                ) && micContentStuck(mic)
                            ) {
                                micContentStuckTicks++
                                if (micContentStuckTicks >= 2) {
                                    micContentStuckTicks = 0
                                    restoreMicContentIfStuck(mic, "guard")
                                    ensureMicOverlay(mic)
                                }
                            } else {
                                micContentStuckTicks = 0
                            }
                            // 1.5.1.2: never unshield mid auto-hide fade either;
                            // re-enabling controls while the host is hiding
                            // them can break its hidden state the same way.
                            // 1.5.1.14: unshield only on the lyrics page
                            // (translations sibling shown); enabling
                            // ancestors/controls during cover<->lyrics
                            // transitions fights host chrome state.
                            val shielded = !autoHideEpisode && !micFading && !transFading &&
                                trans0?.isShown == true &&
                                (micShielded || transShielded ||
                                    hiddenAncestors.any { !it.isEnabled })
                            if (shielded) {
                                logMic("unshield mic en=${mic.isEnabled} clk=${mic.isClickable} alpha=${mic.alpha} trans en=${trans0?.isEnabled} clk=${trans0?.isClickable} alpha=${trans0?.alpha}")
                                var par = mic.parent
                                while (par is View && par !== mic.rootView) {
                                    if (!par.isEnabled) par.isEnabled = true
                                    par = par.parent
                                }
                                if (micShielded) { mic.isEnabled = true; mic.isClickable = true }
                                // Do not cancel host fade / force alpha: fighting
                                // it every 400ms retriggers recompose+lyrics fetch.
                                // 1.4.9.29: host shield also applies at
                                // alpha=1; never hide overlay for alpha.
                                ensureMicOverlay(mic)
                                // Only unshield translations together with the
                                // mic (no-lyrics shield); alone it usually
                                // means no translation for this track.
                                if (micShielded && transShielded) {
                                    trans0?.let { it.isEnabled = true; it.isClickable = true }
                                }
                            }
                            if (mic.isShown && mic.alpha >= 0.99f && mic.isEnabled) {
                                ensureMicOverlay(mic)
                                continue
                            }
                            val root = mic.rootView ?: continue
                            val transId = root.resources.getIdentifier(
                                "translations_button", "id", runtime.hostPackageName
                            )
                            val trans = if (transId != 0) root.findViewById<View>(transId) else null
                            val siblingsShown = trans?.isShown == true
                            val restoreSelf = !autoHideEpisode && shouldRestoreMic(
                                separationActive = true,
                                micVisibility = mic.visibility,
                                micAlpha = mic.alpha,
                                siblingControlsShown = siblingsShown
                            )
                            if (autoHideEpisode) continue
                            if (!restoreSelf && hiddenAncestors.isEmpty()) continue
                            if (!siblingsShown) continue
                            logMic(
                                "guard restore ${mic.javaClass.simpleName}/${idNameOf(mic)} " +
                                    "vis=${mic.visibility} alpha=${mic.alpha} " +
                                    "ancestors=${hiddenAncestors.map { "${it.javaClass.simpleName}/${idNameOf(it)}:${it.visibility}" }}"
                            )
                            // 1.5.1.13: never resurrect hidden ancestors
                            // either (same title-row overlap as above);
                            // only the mic itself.
                            mic.visibility = View.VISIBLE
                            ensureMicOverlay(mic)
                        }
                    }
                } catch (_: Throwable) {}
                mainHandler.postDelayed(this, 400L)
            }
        }
        micGuard = r
        mainHandler.post(r)
    }

    /**
     * Block the host's GONE write on the mic itself (no-lyrics tracks).
     * View.setVisibility is hooked globally but only GONE writes on mic
     * candidates are touched; also hook a control-class override if present,
     * since an optimized super-call may bypass the View entry.
     */
    private fun installMicVisibilityHook(controlCls: Class<*>) {
        val targets = mutableListOf<Method>()
        runCatching {
            targets.add(
                View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            )
        }
        runCatching {
            controlCls.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .takeIf { it.declaringClass == controlCls }
                ?.let { targets.add(it) }
        }
        for (m in targets) {
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val requested = (call.arguments.firstOrNull() as? Number)?.toInt() ?: return
                    if (requested != View.GONE) return
                    val v = call.receiver as? View ?: return
                    if (!micViews.containsKey(v) && !isMicCandidate(v)) return
                    val resolved = resolveMicVisibility(
                        requested, currentSeparationActive(), isSingReadyForUi()
                    )
                    if (resolved == requested) return
                    if (call.arguments.isNotEmpty()) call.arguments[0] = resolved
                    logMic("block GONE ${v.javaClass.simpleName}/${idNameOf(v)} sep=${currentSeparationActive()}")
                    registerMicView(v)
                }
            }))
        }
    }

    private fun installVocalControlTouchHooks(cl: ClassLoader) {
        val controlCls = findClass(VOCAL_CONTROL_VIEW, cl)
            ?: findClass(VOCAL_CONTROL_VIEW_FALLBACK, cl)
            ?: return
        // 1.4.9.23: mic must stay reachable on no-lyrics tracks. Register it
        // on attach and block host GONE writes; no positioning is touched
        // (1.4.9.21/.22 landscape positioning reverted to 1.4.9.20 behavior).
        installMicVisibilityHook(controlCls)
        ensureMicGuard()
        try {
            val m = View::class.java.getDeclaredMethod("onAttachedToWindow")
            m.isAccessible = true
            hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                override fun after(call: PluginObservation) {
                    val v = call.receiver as? View ?: return
                    if (controlCls.isInstance(v)) registerMicView(v)
                }
            }))
        } catch (_: Throwable) {}
        // Discover Apple Music's native non-zero vocal floor constant (if present) for linear rescaling.
        try {
            for (f in controlCls.declaredFields) {
                if (Modifier.isStatic(f.modifiers) && f.type == Float::class.javaPrimitiveType) {
                    f.isAccessible = true
                    val v = f.getFloat(null)
                    if (v in 0.02f..0.25f) {
                        vocalControlFloor = v
                        break
                    }
                }
            }
        } catch (_: Throwable) {}

        val getSliderValueMethod = findMethod(controlCls, "getSliderValue")
        val setSliderFractionMethod = findMethod(controlCls, "setSliderFraction", Float::class.javaPrimitiveType!!)
        cachedSetSliderFractionMethod = setSliderFractionMethod
        val candidateFloatFields = controlCls.declaredFields.filter { f ->
            !Modifier.isStatic(f.modifiers) &&
                !Modifier.isFinal(f.modifiers) &&
                f.type == Float::class.javaPrimitiveType
        }.onEach { it.isAccessible = true }
        val fallbackFractionField = if (candidateFloatFields.size == 1) {
            candidateFloatFields[0]
        } else {
            null
        }
        detectedSliderFractionField = fallbackFractionField

        for (listenerSetterName in listOf("setOnTouchStateListener", "setOnSliderChangedListener")) {
            controlCls.declaredMethods.firstOrNull { m ->
                m.name == listenerSetterName && m.parameterTypes.size == 1
            }?.let { m ->
                m.isAccessible = true
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun before(call: PluginObservation) {
                        (call.receiver as? View)?.let { registerMicView(it) }
                    }
                }))
            }
        }

        setSliderFractionMethod?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val ctrlView = call.receiver as? View
                    if (ctrlView != null) {
                        registerMicView(ctrlView)
                    }
                    val value = (call.arguments.firstOrNull() as? Number)?.toFloat() ?: return
                    if (value.isFinite()) {
                        lastObservedSliderFraction = value
                    }
                    if (!syncingHostState && processor.isEnabled && activeVocalDrag) {
                        val scrollState = if (isVisualZeroFloorActive()) activeScrollState else null
                        if (scrollState != null && scrollState.inOnScroll) {
                            val trackHeight = (ctrlView?.let { it.height - it.paddingTop - it.paddingBottom } ?: 0)
                                .toFloat()
                                .takeIf { it > 64f }
                                ?: (160f * (ctrlView?.resources?.displayMetrics?.density ?: 3f))
                            if (!scrollState.virtualFractionInitialized) {
                                scrollState.virtualFraction = lastObservedSliderFraction
                                    .takeIf { it.isFinite() }
                                    ?: SingStemMixer.unmapNativeSlider(
                                        currentVocalVolume(),
                                        currentAccompanimentVolume(),
                                        isTwoWaySlider()
                                    ).coerceIn(0.0f, 0.9999f)
                                scrollState.virtualFractionInitialized = true
                            }
                            val next = stepFullRangeSliderFraction(
                                currentFraction = scrollState.virtualFraction,
                                distanceY = scrollState.lastScrollDy,
                                trackHeightPx = trackHeight,
                                capBelowOne = true
                            )
                            scrollState.virtualFraction = next
                            lastObservedSliderFraction = next
                            if (call.arguments.isNotEmpty()) {
                                call.arguments[0] = next
                            }
                            return
                        }
                        if (value >= 0.9999f) {
                            if (call.arguments.isNotEmpty()) {
                                call.arguments[0] = 0.9999f
                            }
                            lastObservedSliderFraction = 0.9999f
                        }
                    }
                }
            }))
        }

        val gestureCls = findVocalGestureListenerClass(controlCls, cl)
        if (gestureCls == null) {
            runtime.log("Sing 未找到原生滑块手势类 (VocalAttenuationControl)", null)
            return
        }

        fun gestureState(listener: Any): VocalTouchGestureState =
            synchronized(vocalGestureStates) {
                vocalGestureStates.getOrPut(listener) { VocalTouchGestureState() }
            }

        fun clearPendingTapFeedback(state: VocalTouchGestureState) {
            // 1.5.1.12: long press twitched twice — DOWN shrinks the
            // mic to 0.92, then the long-press trigger (mixer at
            // 400ms / native slider expand at ~280ms) cancelled the
            // pending tap and bounced scale back to 1 while the
            // finger was still down. Keep the pressed scale for the
            // whole hold; the UP/CANCEL path (fingerDown=false)
            // restores it exactly once.
            if (state.fingerDown) return
            state.pendingTapPressedView?.get()?.let { v ->
                v.isPressed = false
                runCatching { v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start() }
            }
            state.pendingTapPressedView = null
        }

        fun logTap(msg: String) {
            runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing mic tap $msg t=${System.currentTimeMillis()}") }
        }

        fun cancelPendingSingleTap(state: VocalTouchGestureState) {
            state.pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
            state.pendingSingleTapRunnable = null
            clearPendingTapFeedback(state)
        }

        fun openMixerFromDoubleTap(state: VocalTouchGestureState, controlView: View, v: View?) {
            // Double tap: revert the optimistic single-tap toggle first.
            val prev = state.optimisticPrevious
            if (prev != null && state.optimisticDesired != null &&
                state.optimisticDesired != prev
            ) {
                logTap("doubleTap revert optimistic to=$prev")
                suppressNativeLevelUntilMs = System.currentTimeMillis() + 900L
                if (onUserToggleSeparation(prev)) { applyHostVisualState(prev, "doubleTapRevert"); notifyHostSeparationState(prev) }
            }
            state.optimisticDesired = null
            state.optimisticPrevious = null
            cancelPendingSingleTap(state)
            cancelPendingLongPressExpand(state)
            state.doubleTapHandled = true
            state.doubleTapCandidate = false
            state.expandedOrDragged = true
            state.inOnScroll = false
            state.virtualFractionInitialized = false
            state.virtualFraction = Float.NaN
            if (activeScrollState === state) activeScrollState = null
            activeVocalDrag = false
            setDisallowParentIntercept(controlView, false)
            if (v != null && v !== controlView) setDisallowParentIntercept(v, false)
            runCatching { controlView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
            onLongPressVocalControl(controlView)
        }

        fun cancelPendingLongPressMixer(state: VocalTouchGestureState) {
            state.pendingLongPressMixerRunnable?.let { mainHandler.removeCallbacks(it) }
            state.pendingLongPressMixerRunnable = null
        }

        fun openMixerFromLongPress(state: VocalTouchGestureState, controlView: View) {
            // Long press opens the mixer only: no optimistic toggle was
            // applied on DOWN, and suppressUpTapFallback stops the UP
            // from toggling separation on release.
            logTap("longPress openMixer")
            cancelPendingSingleTap(state)
            cancelPendingLongPressExpand(state)
            cancelPendingLongPressMixer(state)
            state.longPressMixerHandled = true
            state.doubleTapCandidate = false
            state.suppressUpTapFallback = true
            state.expandedOrDragged = true
            state.inOnScroll = false
            if (activeScrollState === state) activeScrollState = null
            activeVocalDrag = false
            setDisallowParentIntercept(controlView, false)
            clearPendingTapFeedback(state)
            runCatching { controlView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
            onLongPressVocalControl(controlView)
        }

        fun scheduleVocalTapOrDoubleTap(state: VocalTouchGestureState, controlView: View, nowUp: Long) {
            // Single tap only toggles separation. Double tap no longer
            // opens the mixer (it toggled on then off); long press does.
            cancelPendingSingleTap(state)
            state.lastTapUpTimeMs = nowUp
            // Optimistic toggle on tap UP: do not wait 250ms double-tap window
            // + host performClick animation (~390ms) before activating.
            // Double tap reverts this and opens the mixer instead.
            val previous = currentSeparationActive()
            val desired = !previous
            suppressNativeLevelUntilMs = System.currentTimeMillis() + 900L
            val accepted = onUserToggleSeparation(desired)
            logTap("up optimisticToggle desired=$desired previous=$previous accepted=$accepted")
            if (accepted) {
                state.optimisticPrevious = previous
                state.optimisticDesired = desired
                applyHostVisualState(desired, "optimisticUp", controlView)
                notifyHostSeparationState(desired)
            }
            // Immediate feedback while the 250 ms double-tap window runs: the tap
            // itself is only dispatched after the window, but the user should not
            // stare at an unresponsive mic button in the meantime.
            state.pendingTapPressedView = WeakReference(controlView)
            logTap("up scheduleSingleTap windowMs=140")
            runCatching {
                controlView.isPressed = true
                controlView.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70L)
                    .withEndAction { runCatching { controlView.animate().scaleX(1f).scaleY(1f).setDuration(140L).start() } }
                    .start()
                controlView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            val tapTask = object : Runnable {
                override fun run() {
                    if (state.pendingSingleTapRunnable === this) {
                        state.pendingSingleTapRunnable = null
                    }
                    clearPendingTapFeedback(state)
                    // Confirm only: toggle already applied optimistically on UP.
                    // performClick here would double-toggle via host mode hook.
                    logTap("singleTap confirm desired=${state.optimisticDesired}")
                    state.optimisticDesired = null
                    state.optimisticPrevious = null
                }
            }
            state.pendingSingleTapRunnable = tapTask
            mainHandler.postDelayed(tapTask, 140L)
        }

        var onTouchHooked = false
        var onSingleTapHooked = false

        findMethod(gestureCls, "onTouch", View::class.java, MotionEvent::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val listener = call.receiver ?: return
                    val v = call.arguments.getOrNull(0) as? View ?: return
                    val ev = call.arguments.getOrNull(1) as? MotionEvent ?: return
                    val state = gestureState(listener)
                    val control = resolveOuterVocalControl(listener, controlCls, v)
                    val controlView = (control as? View) ?: v
                    registerMicView(controlView)

                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            // Prevent CoordinatorLayout / PlayerBottomSheetBehavior from stealing
                            // downward drags on the expanded Sing slider and collapsing the player sheet.
                            setDisallowParentIntercept(v, true)
                            if (controlView !== v) setDisallowParentIntercept(controlView, true)

                            cancelPendingLongPressExpand(state)
                            state.fingerDown = true
                            // Pressed animation must start on DOWN, not after the
                            // 250 ms double-tap window (vibration was immediate,
                            // the visual lagged behind it).
                            state.pendingTapPressedView = WeakReference(controlView)
                            lastNativeMicDownMs = System.currentTimeMillis()
                            logTap("down pressedAnimationStart view=${controlView.javaClass.simpleName}")
                            runCatching {
                                controlView.isPressed = true
                                // Host custom view has no pressed-state drawable:
                                // isPressed alone is invisible. Scale is visible
                                // on the same frame as DOWN.
                                controlView.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70L).start()
                                if (v !== controlView) {
                                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70L).start()
                                }
                                controlView.invalidate()
                            }
                            state.allowNativeShowPress = false
                            state.downTimeMs = ev.eventTime
                            state.downX = ev.rawX
                            state.downY = ev.rawY
                            state.expandedOrDragged = false
                            state.scrolledOrDragged = false
                            state.exceededTouchSlop = false
                            state.doubleTapHandled = false
                            state.doubleTapCandidate = false
                            state.inOnScroll = false
                            state.lastScrollDy = 0f
                            state.virtualFractionInitialized = false
                            state.virtualFraction = Float.NaN
                            state.singleTapUpFired = false
                            state.suppressUpTapFallback = false
                            if (activeScrollState === state) activeScrollState = null
                            state.longPressMixerHandled = false
                            cancelPendingLongPressMixer(state)
                            val mixerTask = object : Runnable {
                                override fun run() {
                                    if (state.pendingLongPressMixerRunnable === this) {
                                        state.pendingLongPressMixerRunnable = null
                                    }
                                    if (state.fingerDown && !state.exceededTouchSlop &&
                                        !state.scrolledOrDragged && !state.longPressMixerHandled
                                    ) {
                                        openMixerFromLongPress(state, controlView)
                                    }
                                }
                            }
                            if (shouldOpenMixerOnLongPress(
                                    currentSeparationActive(), isLandscape(controlView)
                                )) {
                                state.pendingLongPressMixerRunnable = mixerTask
                                mainHandler.postDelayed(mixerTask, VOCAL_LONG_PRESS_MIXER_MS)
                            } else {
                                logTap("longPress mixer suppressed sep=true landscape=false")
                            }
                            state.lastDetentZone = resolveSliderDetentZone(
                                SingStemMixer.unmapNativeSlider(
                                    currentVocalVolume(),
                                    currentAccompanimentVolume(),
                                    isTwoWaySlider()
                                ),
                                isTwoWaySlider()
                            )
                            activeVocalDrag = true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (state.doubleTapHandled) {
                                call.returnResult(true)
                                return
                            }
                            setDisallowParentIntercept(v, true)
                            if (controlView !== v) setDisallowParentIntercept(controlView, true)
                            if (!state.exceededTouchSlop) {
                                val slop = try {
                                    ViewConfiguration.get(v.context).scaledTouchSlop.toFloat()
                                } catch (_: Throwable) {
                                    16f
                                }
                                if (hypot((ev.rawX - state.downX).toDouble(), (ev.rawY - state.downY).toDouble()) > slop) {
                                    cancelPendingLongPressExpand(state)
                                    cancelPendingLongPressMixer(state)
                                    state.exceededTouchSlop = true
                                    state.expandedOrDragged = true
                                    state.scrolledOrDragged = true
                                    state.doubleTapCandidate = false
                                    state.suppressUpTapFallback = true
                                    cancelPendingSingleTap(state)
                                }
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            logTap("up")
                            if (v !== controlView) runCatching {
                                v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                            }
                            state.fingerDown = false
                            cancelPendingLongPressExpand(state)
                            cancelPendingLongPressMixer(state)
                            if (state.longPressMixerHandled) {
                                state.longPressMixerHandled = false
                                state.suppressUpTapFallback = true
                                call.returnResult(true)
                                return
                            }
                            state.doubleTapCandidate = false
                            state.inOnScroll = false
                            state.virtualFractionInitialized = false
                            state.virtualFraction = Float.NaN
                            if (activeScrollState === state) activeScrollState = null
                            activeVocalDrag = false
                            setDisallowParentIntercept(v, false)
                            if (controlView !== v) setDisallowParentIntercept(controlView, false)
                            if (state.doubleTapHandled) {
                                state.doubleTapHandled = false
                                state.suppressUpTapFallback = true
                                call.returnResult(true)
                                return
                            }
                            if (control != null) {
                                val fracField = detectedSliderFractionField ?: fallbackFractionField
                                val sliderVal = try {
                                    fracField?.getFloat(control)
                                        ?: (getSliderValueMethod?.invoke(control) as? Number)?.toFloat()
                                        ?: lastObservedSliderFraction.takeIf { it.isFinite() }
                                        ?: 0f
                                } catch (_: Throwable) {
                                    0f
                                }
                                // Clamping 1.0f -> 0.9999f prevents Apple Music's native H < 1.0f check from launching auto-off.
                                if (sliderVal >= 0.9999f) {
                                    try {
                                        fracField?.setFloat(control, 0.9999f)
                                        setSliderFractionMethod?.invoke(control, 0.9999f)
                                    } catch (_: Throwable) {}
                                    lastNativeSliderRaw = 1.0f
                                    lastNativeSliderDragMs = System.currentTimeMillis()
                                    // Only a real drag may rewrite gains; a tap UP
                                    // clamp flipping vocal/accomp broke presets.
                                    if (processor.isEnabled && !processor.isExitingDrain &&
                                        (state.exceededTouchSlop || state.scrolledOrDragged)
                                    ) {
                                        onNativeSliderLevel(1.0f)
                                    }
                                }
                            }
                            onNativeSliderDragFinished()
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            state.fingerDown = false
                            cancelPendingSingleTap(state)
                            cancelPendingLongPressExpand(state)
                            cancelPendingLongPressMixer(state)
                            state.longPressMixerHandled = false
                            state.doubleTapCandidate = false
                            state.inOnScroll = false
                            state.virtualFractionInitialized = false
                            state.virtualFraction = Float.NaN
                            state.suppressUpTapFallback = true
                            if (activeScrollState === state) activeScrollState = null
                            activeVocalDrag = false
                            setDisallowParentIntercept(v, false)
                            if (controlView !== v) setDisallowParentIntercept(controlView, false)
                            if (state.doubleTapHandled) {
                                state.doubleTapHandled = false
                                call.returnResult(true)
                                return
                            }
                            onNativeSliderDragFinished()
                        }
                    }
                }

                override fun after(call: PluginCall) {
                    val listener = call.receiver
                    val v = call.arguments.getOrNull(0) as? View
                    val ev = call.arguments.getOrNull(1) as? MotionEvent ?: return
                    if (activeVocalDrag &&
                        (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) &&
                        call.result == false
                    ) {
                        call.returnResult(true)
                    }
                    if (ev.actionMasked == MotionEvent.ACTION_UP && listener != null && v != null) {
                        val state = gestureState(listener)
                        if (!state.singleTapUpFired &&
                            !state.suppressUpTapFallback &&
                            !state.doubleTapHandled &&
                            !state.doubleTapCandidate
                        ) {
                            val holdMs = (ev.eventTime - state.downTimeMs).coerceAtLeast(0L)
                            if (!shouldSuppressVocalTapToggle(
                                    expandedOrDragged = state.expandedOrDragged,
                                    exceededTouchSlop = state.exceededTouchSlop,
                                    holdDurationMs = holdMs,
                                    longPressThresholdMs = VOCAL_TAP_MAX_HOLD_MS
                                )
                            ) {
                                val controlView = (resolveOuterVocalControl(listener, controlCls, v) as? View)
                                    ?: vocalControlRef?.get()
                                    ?: v
                                state.singleTapUpFired = true
                                scheduleVocalTapOrDoubleTap(state, controlView, ev.eventTime)
                                call.returnResult(true)
                            }
                        }
                        // No pending tap (suppressed/long-press/drag): release the
                        // DOWN pressed visual instead of leaving it stuck.
                        if (state.pendingSingleTapRunnable == null && !state.fingerDown) {
                            clearPendingTapFeedback(state)
                        }
                    }
                }
            }))
            onTouchHooked = true
        }

        findMethod(gestureCls, "onDoubleTap", MotionEvent::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val listener = call.receiver ?: return
                    // Double tap intentionally does nothing now; the
                    // mixer opens on long press instead.
                    call.returnResult(true)
                }
            }))
        }

        findMethod(gestureCls, "onShowPress", MotionEvent::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val listener = call.receiver ?: return
                    val state = gestureState(listener)
                    if (state.allowNativeShowPress) {
                        return
                    }
                    // Suppress Apple Music's immediate 100ms drag-expansion so normal taps
                    // anywhere on the slider cancel Sing instead of entering drag mode, and
                    // re-trigger native onShowPress after an intentional long-press (~280ms total).
                    call.returnResult(null)
                    // 1.4.9.30: separation on -> long-press alone expands
                    // the native slider (drag then adjusts), no mixer.
                    // Separation off -> keep expansion suppressed so the
                    // 400ms long-press mixer wins.
                    if (!currentSeparationActive() ||
                        isLandscape(vocalControlRef?.get()) ||
                        !processor.isEnabled ||
                        !state.fingerDown ||
                        state.scrolledOrDragged ||
                        state.exceededTouchSlop ||
                        state.doubleTapHandled ||
                        state.expandedOrDragged
                    ) {
                        return
                    }
                    val ev = call.arguments.firstOrNull() as? MotionEvent ?: return
                    cancelPendingLongPressExpand(state)
                    val savedEv = try { MotionEvent.obtain(ev) } catch (_: Throwable) { return }
                    state.pendingShowPressEvent = savedEv
                    val expandTask = object : Runnable {
                        override fun run() {
                            if (state.pendingLongPressExpandRunnable === this) {
                                state.pendingLongPressExpandRunnable = null
                            }
                            val copy = state.pendingShowPressEvent
                            state.pendingShowPressEvent = null
                            try {
                                if (!installed ||
                                    !currentSeparationActive() ||
                                    isLandscape(vocalControlRef?.get()) ||
                                    !state.fingerDown ||
                                    state.scrolledOrDragged ||
                                    state.exceededTouchSlop ||
                                    state.doubleTapHandled ||
                                    state.expandedOrDragged ||
                                    copy == null
                                ) {
                                    return
                                }
                                logTap("longPress expandNativeSlider sep=true")
                                cancelPendingSingleTap(state)
                                state.expandedOrDragged = true
                                state.suppressUpTapFallback = true
                                val controlView = (resolveOuterVocalControl(listener, controlCls, null) as? View)
                                    ?: vocalControlRef?.get()
                                if (controlView != null) {
                                    setDisallowParentIntercept(controlView, true)
                                }
                                state.allowNativeShowPress = true
                                try {
                                    m.invoke(listener, copy)
                                } catch (_: Throwable) {
                                } finally {
                                    state.allowNativeShowPress = false
                                }
                            } finally {
                                runCatching { copy?.recycle() }
                            }
                        }
                    }
                    state.pendingLongPressExpandRunnable = expandTask
                    mainHandler.postDelayed(expandTask, VOCAL_LONG_PRESS_EXTRA_DELAY_MS)
                }
            }))
        }

        val onScrollMethod = gestureCls.declaredMethods.firstOrNull { m ->
            m.name == "onScroll" && m.parameterTypes.size == 4
        }
        if (onScrollMethod != null) {
            onScrollMethod.isAccessible = true
            hooks.add(runtime.hooks.observe(onScrollMethod, object : PluginObserver {
                override fun before(call: PluginObservation) {
                    val listener = call.receiver ?: return
                    val state = gestureState(listener)
                    cancelPendingLongPressExpand(state)
                    cancelPendingLongPressMixer(state)
                    state.expandedOrDragged = true
                    state.scrolledOrDragged = true
                    state.doubleTapCandidate = false
                    state.inOnScroll = true
                    state.lastScrollDy = (call.arguments.getOrNull(3) as? Number)?.toFloat() ?: 0f
                    activeScrollState = state
                    cancelPendingSingleTap(state)
                    val control = resolveOuterVocalControl(listener, controlCls, null)
                    (control as? View)?.let { setDisallowParentIntercept(it, true) }
                    if (detectedSliderFractionField == null && candidateFloatFields.isNotEmpty()) {
                        if (control != null) {
                            state.preScrollFloats = FloatArray(candidateFloatFields.size) { i ->
                                try { candidateFloatFields[i].getFloat(control) } catch (_: Throwable) { Float.NaN }
                            }
                        }
                    }
                }

                override fun after(call: PluginObservation) {
                    val listener = call.receiver ?: return
                    val state = gestureState(listener)
                    state.inOnScroll = false
                    if (activeScrollState === state) activeScrollState = null
                    val control = resolveOuterVocalControl(listener, controlCls, null)
                    if (detectedSliderFractionField == null && candidateFloatFields.isNotEmpty()) {
                        val pre = state.preScrollFloats
                        if (pre != null && control != null) {
                            val changed = ArrayList<Pair<Field, Float>>()
                            for (i in candidateFloatFields.indices) {
                                if (i >= pre.size) break
                                val f = candidateFloatFields[i]
                                val afterVal = try { f.getFloat(control) } catch (_: Throwable) { continue }
                                val beforeVal = pre[i]
                                if (afterVal.isFinite() && afterVal in 0.0f..1.0f &&
                                    (!beforeVal.isFinite() || kotlin.math.abs(afterVal - beforeVal) > 1e-4f)
                                ) {
                                    changed.add(f to afterVal)
                                }
                            }
                            if (changed.size == 1) {
                                detectedSliderFractionField = changed[0].first
                            } else if (changed.size > 1) {
                                val methodVal = try {
                                    (getSliderValueMethod?.invoke(control) as? Number)?.toFloat()
                                } catch (_: Throwable) {
                                    null
                                }
                                val matched = if (methodVal != null) {
                                    changed.firstOrNull { kotlin.math.abs(it.second - methodVal) <= 0.02f }
                                } else {
                                    null
                                }
                                detectedSliderFractionField = (matched ?: changed.firstOrNull { it.first.name == "H" } ?: changed[0]).first
                            }
                        }
                    }

                    val controlView = (control as? View) ?: vocalControlRef?.get()
                    val rawFrac = try {
                        val f = detectedSliderFractionField ?: fallbackFractionField
                        f?.getFloat(control)
                            ?: (getSliderValueMethod?.invoke(control) as? Number)?.toFloat()
                            ?: lastObservedSliderFraction
                    } catch (_: Throwable) {
                        lastObservedSliderFraction
                    }
                    if (rawFrac.isFinite()) {
                        val effectiveFloor = if (isVisualZeroFloorActive()) null else vocalControlFloor
                        val norm = normalizeNativeSliderRaw(rawFrac, effectiveFloor, allowZeroFloor())
                        val zone = resolveSliderDetentZone(norm, isTwoWaySlider())
                        if (zone != SliderDetentZone.NONE && zone != state.lastDetentZone) {
                            val now = SystemClock.uptimeMillis()
                            if (now - state.lastHapticMs >= 90L) {
                                state.lastHapticMs = now
                                runCatching { controlView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                            }
                        }
                        state.lastDetentZone = zone
                    }
                }
            }))
        }

        findMethod(gestureCls, "onSingleTapUp", MotionEvent::class.java)?.let { m ->
            hooks.add(runtime.hooks.hook(m, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val listener = call.receiver ?: return
                    val ev = call.arguments.firstOrNull() as? MotionEvent
                    val state = gestureState(listener)
                    state.singleTapUpFired = true
                    val holdMs = if (ev != null) (ev.eventTime - state.downTimeMs).coerceAtLeast(0L) else 0L
                    if (state.doubleTapHandled || shouldSuppressVocalTapToggle(
                            expandedOrDragged = state.expandedOrDragged,
                            exceededTouchSlop = state.exceededTouchSlop,
                            holdDurationMs = holdMs,
                            longPressThresholdMs = VOCAL_TAP_MAX_HOLD_MS
                        )
                    ) {
                        state.suppressUpTapFallback = true
                        call.returnResult(true)
                        return
                    }
                    val controlView = (resolveOuterVocalControl(listener, controlCls, null) as? View)
                        ?: vocalControlRef?.get()
                        ?: return
                    val nowUp = ev?.eventTime ?: SystemClock.uptimeMillis()
                    scheduleVocalTapOrDoubleTap(state, controlView, nowUp)
                    call.returnResult(true)
                }
            }))
            onSingleTapHooked = true
        }

        vocalGestureHookInstalled = onTouchHooked && onSingleTapHooked
        if (vocalGestureHookInstalled) {
            runtime.log("Sing 已挂载原生滑块防误触与手势保护钩子 (${gestureCls.name})", null)
        } else {
            runtime.log("Sing 原生滑块防误触钩子挂载不完整 (touch=$onTouchHooked, tap=$onSingleTapHooked)", null)
        }
        installPlayerSheetVocalDragGuard(cl)
    }

    private fun trackBadgeViewsByIdentity(
        withText: View?,
        noText: View?,
        karaoke: View?,
        refreshSavedVisibility: Boolean
    ): TrackedBadgeViews? {
        val key = withText ?: noText ?: return null
        return synchronized(trackedBadges) {
            val existing = trackedBadges[key]
                ?: noText?.let { trackedBadges[it] }
                ?: withText?.let { trackedBadges[it] }
            val entry = if (existing != null && existing.withText === withText && existing.noText === noText) {
                if (karaoke != null && existing.karaoke !== karaoke) {
                    existing.karaoke = karaoke
                }
                existing
            } else {
                TrackedBadgeViews(withText, noText, karaoke)
            }
            if (withText != null) trackedBadges[withText] = entry
            if (noText != null) trackedBadges[noText] = entry
            if (refreshSavedVisibility) {
                val wtVis = withText?.visibility
                val ntVis = noText?.visibility
                if (!entry.suppressed || wtVis != View.INVISIBLE) {
                    entry.savedWithTextVis = wtVis
                }
                if (!entry.suppressed || ntVis != View.INVISIBLE) {
                    entry.savedNoTextVis = ntVis
                }
                if (!SingBadgeState.isSingBadgeAvoidanceActive) {
                    entry.suppressed = false
                }
            }
            entry
        }
    }

    private fun cancelPendingLongPressExpand(state: VocalTouchGestureState) {
        state.pendingLongPressExpandRunnable?.let { mainHandler.removeCallbacks(it) }
        state.pendingLongPressExpandRunnable = null
        state.pendingShowPressEvent?.let { ev ->
            runCatching { ev.recycle() }
        }
        state.pendingShowPressEvent = null
    }

    private fun isKaraokeBadgeVisible(karaoke: View?): Boolean =
        karaoke != null && karaoke.visibility == View.VISIBLE && karaoke.alpha > 0.02f

    private fun findLyricsSheetRootFromVocalControl(ctrl: View?): View? {
        if (ctrl == null) return null
        return try {
            val res = ctrl.resources
            val pkg = runtime.hostPackageName
            val karaokeId = res.getIdentifier("karaoke_badge", "id", pkg)
            val withTextId = res.getIdentifier("audio_badge_with_text", "id", pkg)
            val noTextId = res.getIdentifier("audio_badge_no_text", "id", pkg)
            if (karaokeId == 0 && withTextId == 0 && noTextId == 0) return null
            var cur: View? = ctrl
            var depth = 0
            while (cur != null && depth < 16) {
                val hasKaraoke = karaokeId != 0 && cur.findViewById<View>(karaokeId) != null
                val hasAudioBadge = (withTextId != 0 && cur.findViewById<View>(withTextId) != null) ||
                    (noTextId != 0 && cur.findViewById<View>(noTextId) != null)
                if (hasKaraoke && hasAudioBadge) {
                    return cur
                }
                cur = cur.parent as? View
                depth++
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun attachBadgePreDrawGuard(entry: TrackedBadgeViews, fallbackHost: View?) {
        if (entry.preDrawListener != null) return
        val host = (entry.withText?.parent as? View) ?: (entry.noText?.parent as? View) ?: fallbackHost ?: return
        val vto = host.viewTreeObserver ?: return
        if (!vto.isAlive) return
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!installed) {
                    val curVto = host.viewTreeObserver
                    if (curVto != null && curVto.isAlive) {
                        curVto.removeOnPreDrawListener(this)
                    }
                    if (entry.preDrawListener === this) {
                        entry.preDrawListener = null
                        entry.preDrawHost = null
                    }
                    return true
                }
                val hideNow = shouldSuppressQualityBadge(
                    karaokeViewPresent = entry.karaoke != null,
                    karaokeVisible = isKaraokeBadgeVisible(entry.karaoke),
                    fallbackAvoidanceActive = SingBadgeState.isSingBadgeAvoidanceActive
                )
                if (hideNow) {
                    if (!entry.fadingOut) {
                        entry.withText?.let { v ->
                            if (!SingBadgeState.isManagedView(v)) {
                                if (v.visibility == View.VISIBLE && entry.savedWithTextVis == null) {
                                    entry.savedWithTextVis = View.VISIBLE
                                }
                                entry.suppressed = true
                                entry.everSuppressed = true
                                if (v.visibility == View.VISIBLE || v.alpha > 0.01f) {
                                    v.animate()?.cancel()
                                    v.alpha = 0f
                                    if (v.visibility == View.VISIBLE) v.visibility = View.INVISIBLE
                                }
                            }
                        }
                        entry.noText?.let { v ->
                            if (!SingBadgeState.isManagedView(v)) {
                                if (v.visibility == View.VISIBLE && entry.savedNoTextVis == null) {
                                    entry.savedNoTextVis = View.VISIBLE
                                }
                                entry.suppressed = true
                                entry.everSuppressed = true
                                if (v.visibility == View.VISIBLE || v.alpha > 0.01f) {
                                    v.animate()?.cancel()
                                    v.alpha = 0f
                                    if (v.visibility == View.VISIBLE) v.visibility = View.INVISIBLE
                                }
                            }
                        }
                    }
                } else if (entry.suppressed) {
                    entry.suppressed = false
                    entry.fadingOut = false
                    entry.withText?.let { v ->
                        if (!SingBadgeState.isManagedView(v)) {
                            v.animate()?.cancel()
                            if (v.visibility == View.INVISIBLE && entry.savedWithTextVis == View.VISIBLE) {
                                v.visibility = View.VISIBLE
                            }
                            if (v.visibility == View.VISIBLE) {
                                v.alpha = 1f
                            }
                        }
                    }
                    entry.noText?.let { v ->
                        if (!SingBadgeState.isManagedView(v)) {
                            v.animate()?.cancel()
                            if (v.visibility == View.INVISIBLE && entry.savedNoTextVis == View.VISIBLE) {
                                v.visibility = View.VISIBLE
                            }
                            if (v.visibility == View.VISIBLE) {
                                v.alpha = 1f
                            }
                        }
                    }
                    entry.savedWithTextVis = null
                    entry.savedNoTextVis = null
                    entry.savedKaraokeVis = null
                } else if (entry.everSuppressed) {
                    entry.withText?.let { v ->
                        if (!SingBadgeState.isManagedView(v) && v.visibility == View.VISIBLE && v.alpha < 0.99f) {
                            v.animate()?.cancel()
                            v.alpha = 1f
                        }
                    }
                    entry.noText?.let { v ->
                        if (!SingBadgeState.isManagedView(v) && v.visibility == View.VISIBLE && v.alpha < 0.99f) {
                            v.animate()?.cancel()
                            v.alpha = 1f
                        }
                    }
                }
                return true
            }
        }
        vto.addOnPreDrawListener(listener)
        entry.preDrawListener = listener
        entry.preDrawHost = WeakReference(host)
    }

    private fun detachAllBadgePreDrawGuards() {
        val entries = synchronized(trackedBadges) {
            val seen = java.util.IdentityHashMap<TrackedBadgeViews, Boolean>()
            val list = ArrayList<TrackedBadgeViews>()
            for (e in trackedBadges.values) {
                if (seen.put(e, true) == null) list.add(e)
            }
            list
        }
        for (entry in entries) {
            val listener = entry.preDrawListener ?: continue
            val host = entry.preDrawHost?.get()
            if (host != null) {
                val vto = host.viewTreeObserver
                if (vto != null && vto.isAlive) {
                    runCatching { vto.removeOnPreDrawListener(listener) }
                }
            }
            entry.preDrawListener = null
            entry.preDrawHost = null
        }
    }

    private fun discoverAndTrackBadgesFromRoot(root: View?): TrackedBadgeViews? {
        if (root == null) return null
        return try {
            val pkg = runtime.hostPackageName
            val withTextId = root.resources.getIdentifier("audio_badge_with_text", "id", pkg)
            val noTextId = root.resources.getIdentifier("audio_badge_no_text", "id", pkg)
            val karaokeId = root.resources.getIdentifier("karaoke_badge", "id", pkg)
            val withText = if (withTextId != 0) root.findViewById<View>(withTextId) else null
            val noText = if (noTextId != 0) root.findViewById<View>(noTextId) else null
            val karaoke = if (karaokeId != 0) root.findViewById<View>(karaokeId) else null
            val tracked = trackBadgeViewsByIdentity(
                withText = withText,
                noText = noText,
                karaoke = karaoke,
                refreshSavedVisibility = false
            )
            if (tracked != null) {
                attachBadgePreDrawGuard(tracked, root)
            }
            tracked
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Structural quality-badge avoidance so Apple Music's "唱歌模式已开启 / Sing" pill shows cleanly
     * in the badge slot even when AM++'s MENU / EXTENDED_BADGE module is OFF.
     * Uses non-exclusive observe() so it coexists cleanly with [PlayerBadgeBinder] when MENU is ON.
     */
    private fun installBadgeAvoidanceHooks(cl: ClassLoader) {
        // Guard PlayerLyricsViewFragment.onCreateView & karaoke-badge updater void(VocalAttenuationControl$d)
        val lyricsFragCls = findClass(LYRICS_FRAGMENT, cl)
        if (lyricsFragCls != null) {
            findMethod(
                lyricsFragCls,
                "onCreateView",
                LayoutInflater::class.java,
                ViewGroup::class.java,
                Bundle::class.java
            )?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        val view = call.result as? View ?: return
                        discoverMicViews(view)
                        val tracked = discoverAndTrackBadgesFromRoot(view)
                        if (tracked != null && SingBadgeState.isSingBadgeAvoidanceActive) {
                            applyAvoidanceToEntry(
                                entry = tracked,
                                active = true,
                                transition = SingBadgeTransition.HOLD_HIDDEN,
                                transitionSeq = SingBadgeState.transitionSeq,
                                fromHostBind = true
                            )
                        }
                    }
                }))
            }

            // Guard host karaoke-badge updater void(VocalAttenuationControl$d) so its fade animations
            // never flash the lossless/quality badge back over the "唱歌模式已开启 / Sing" pill.
            val vacDCls = findClass(VOCAL_CONTROL_STATE_ENUM, cl)
            if (vacDCls != null) {
                val updater = lyricsFragCls.declaredMethods.firstOrNull { m ->
                    m.returnType == Void.TYPE &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == vacDCls
                }
                if (updater != null) {
                    updater.isAccessible = true
                    hooks.add(runtime.hooks.observe(updater, object : PluginObserver {
                        override fun after(call: PluginObservation) {
                            val fragView = runCatching {
                                val frag = call.receiver ?: return@runCatching null
                                findMethod(frag.javaClass, "getView")?.invoke(frag) as? View
                            }.getOrNull()
                            discoverMicViews(fragView)
                            discoverAndTrackBadgesFromRoot(fragView)
                            applyBadgeAvoidanceToTrackedViews(
                                active = SingBadgeState.isSingBadgeAvoidanceActive,
                                transition = SingBadgeState.lastTransition,
                                transitionSeq = SingBadgeState.transitionSeq,
                                fromHostBind = true
                            )
                        }
                    }))
                }
            }
        }

        // 3. Guard host badge fade-animation helper q8.X2.I(View, int, boolean) when present
        val x2Cls = findClass(HOST_BADGE_ANIM_HELPER, cl)
        if (x2Cls != null) {
            findMethod(x2Cls, "I", View::class.java, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)?.let { m ->
                hooks.add(runtime.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        val v = call.arguments.firstOrNull() as? View ?: return
                        if (!SingBadgeState.isSingBadgeAvoidanceActive) return
                        val targetVis = (call.arguments.getOrNull(1) as? Number)?.toInt() ?: View.VISIBLE
                        if (targetVis != View.VISIBLE) return
                        val isTracked = synchronized(trackedBadges) { trackedBadges.containsKey(v) }
                        if (isTracked || SingBadgeState.isManagedView(v)) {
                            v.animate()?.cancel()
                            v.alpha = 0f
                            v.visibility = View.INVISIBLE
                        }
                    }
                }))
            }
        }
    }

    private fun applyBadgeAvoidanceToTrackedViews(
        active: Boolean,
        transition: SingBadgeTransition,
        transitionSeq: Long,
        fromHostBind: Boolean
    ) {
        if (active) {
            findLyricsSheetRootFromVocalControl(vocalControlRef?.get())?.let { discoverAndTrackBadgesFromRoot(it) }
        }
        val uniqueEntries = synchronized(trackedBadges) {
            val seen = java.util.IdentityHashMap<TrackedBadgeViews, Boolean>()
            val list = ArrayList<TrackedBadgeViews>()
            for (e in trackedBadges.values) {
                if (seen.put(e, true) == null) list.add(e)
            }
            list
        }
        for (entry in uniqueEntries) {
            if (SingBadgeState.isManagedView(entry.withText) ||
                SingBadgeState.isManagedView(entry.noText) ||
                SingBadgeState.isManagedView(entry.karaoke)
            ) {
                continue
            }
            try {
                applyAvoidanceToEntry(entry, active, transition, transitionSeq, fromHostBind)
            } catch (_: Throwable) {}
        }
    }

    private fun fadeOutBadgeView(view: View, entry: TrackedBadgeViews) {
        if (view.visibility == View.VISIBLE && view.alpha > 0.01f) {
            entry.fadingOut = true
            view.animate()?.cancel()
            view.animate()
                ?.alpha(0f)
                ?.setDuration(SingBadgeState.FADE_OUT_DURATION_MS)
                ?.withEndAction {
                    entry.fadingOut = false
                    if (SingBadgeState.isSingBadgeAvoidanceActive) {
                        view.alpha = 0f
                        view.visibility = View.INVISIBLE
                    }
                }
                ?.start()
        } else {
            view.animate()?.cancel()
            view.alpha = 0f
            if (view.visibility == View.VISIBLE) {
                view.visibility = View.INVISIBLE
            }
        }
    }

    private fun restoreBadgeView(view: View, savedVis: Int?, animateFadeIn: Boolean) {
        view.animate()?.cancel()
        if (savedVis != null) {
            view.visibility = savedVis
        }
        if (animateFadeIn && view.visibility == View.VISIBLE) {
            view.alpha = 0f
            view.animate()
                ?.alpha(1f)
                ?.setDuration(SingBadgeState.FADE_IN_DURATION_MS)
                ?.start()
        } else {
            view.alpha = 1f
        }
    }

    private fun applyAvoidanceToEntry(
        entry: TrackedBadgeViews,
        active: Boolean,
        transition: SingBadgeTransition,
        transitionSeq: Long,
        fromHostBind: Boolean
    ) {
        val effectiveActive = shouldSuppressQualityBadge(
            karaokeViewPresent = entry.karaoke != null,
            karaokeVisible = isKaraokeBadgeVisible(entry.karaoke),
            fallbackAvoidanceActive = active
        )
        if (effectiveActive) {
            if (!entry.suppressed) {
                if (entry.savedWithTextVis == null) entry.savedWithTextVis = entry.withText?.visibility
                if (entry.savedNoTextVis == null) entry.savedNoTextVis = entry.noText?.visibility
                entry.suppressed = true
            }
            entry.everSuppressed = true
            val shouldAnimateFadeOut = !fromHostBind &&
                transition == SingBadgeTransition.FADE_OUT &&
                transitionSeq != entry.lastHandledTransitionSeq
            entry.lastHandledTransitionSeq = transitionSeq

            if (shouldAnimateFadeOut) {
                entry.withText?.let { fadeOutBadgeView(it, entry) }
                entry.noText?.let { fadeOutBadgeView(it, entry) }
            } else if (!entry.fadingOut) {
                // Keep quality badges quietly hidden while active without interrupting
                // an in-flight fade-out or shifting layout with GONE.
                entry.withText?.let {
                    it.animate()?.cancel()
                    it.alpha = 0f
                    if (it.visibility == View.VISIBLE) it.visibility = View.INVISIBLE
                }
                entry.noText?.let {
                    it.animate()?.cancel()
                    it.alpha = 0f
                    if (it.visibility == View.VISIBLE) it.visibility = View.INVISIBLE
                }
            }
        } else if (entry.suppressed) {
            entry.suppressed = false
            entry.fadingOut = false
            val animateFadeIn = !fromHostBind &&
                transition == SingBadgeTransition.FADE_IN &&
                transitionSeq != entry.lastHandledTransitionSeq
            entry.lastHandledTransitionSeq = transitionSeq
            entry.withText?.let { restoreBadgeView(it, entry.savedWithTextVis, animateFadeIn) }
            entry.noText?.let { restoreBadgeView(it, entry.savedNoTextVis, animateFadeIn) }
            entry.savedWithTextVis = null
            entry.savedNoTextVis = null
            entry.savedKaraokeVis = null
        } else if (entry.everSuppressed) {
            entry.withText?.let { v ->
                if (v.visibility == View.VISIBLE && v.alpha < 0.99f) {
                    v.animate()?.cancel()
                    v.alpha = 1f
                }
            }
            entry.noText?.let { v ->
                if (v.visibility == View.VISIBLE && v.alpha < 0.99f) {
                    v.animate()?.cancel()
                    v.alpha = 1f
                }
            }
        }
    }

    private fun readControllerPosition(controller: Any): Long {
        return try {
            (findMethod(controller.javaClass, "getCurrentPosition")?.invoke(controller) as? Number)?.toLong() ?: -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun findFieldByTypeName(target: Any, typeName: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (f.type.name == typeName) {
                    f.isAccessible = true
                    return f.get(target)
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun readIntField(target: Any, name: String, defaultValue: Int): Int {
        return try {
            findField(target.javaClass, name)?.getInt(target) ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
    }

    private fun findClass(name: String, cl: ClassLoader): Class<*>? = try {
        Class.forName(name, false, cl)
    } catch (_: Throwable) {
        null
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun getField(target: Any, name: String): Any? =
        findField(target.javaClass, name)?.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        findField(target.javaClass, name)?.set(target, value)
    }
}


// Only extends an empty host sink. Never overrides real AudioTrack pending data.
internal class SingDrainGuard {
    private var owner: WeakReference<Any>? = null
    private var lastBytes = -1L
    private var since = 0L
    private var reported = false

    fun reset() { owner = null }

    fun hold(sink: Any, bytes: Long, nowMs: Long): Boolean {
        if (owner?.get() !== sink || bytes != lastBytes) {
            owner = WeakReference(sink)
            lastBytes = bytes
            since = nowMs
            reported = false
        }
        return nowMs - since < 12_000L
    }

    fun reportOnce(): Boolean = (!reported).also { reported = true }
}
