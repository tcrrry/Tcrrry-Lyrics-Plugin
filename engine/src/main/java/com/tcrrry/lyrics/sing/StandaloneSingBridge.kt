package com.tcrrry.lyrics.sing

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Bridges AM++ 1.7.6's standalone Sing control ([dev.amenhancer.player.PlayerSingControlKt],
 * [dev.amenhancer.player.PlayerSingGesture], and [dev.amenhancer.module.hook.StandaloneVocalAttenuation])
 * directly to Tcrrry Sing so:
 *
 * 1. Dragging the bottom-right Sing slider NEVER snaps back to stale/clamped Apple Music
 *    `MediaBrowser.extras` values — AM++ reads Tcrrry Sing's authoritative `(enabled, level)`.
 * 2. Tapping the Sing capsule while ON reliably toggles Sing OFF on the first tap:
 *    - Scopes `ViewConfiguration.getTapTimeout()` inside `PlayerSingControl` to 280ms (instead of
 *      Android's 100ms) so normal human taps stay on Compose's native `toggle()` path without
 *      falling into the 100ms coroutine-race black hole or prematurely expanding into slider drag.
 *    - Filters sub-slop thumb roll jitter inside `PlayerSingGesture.drag()` and rescues short
 *      non-dragged releases up to 450ms, while immediate vertical swipes past touchSlop still
 *      expand the slider with zero delay.
 * 3. Suppresses stale asynchronous Apple Music `setVocalAttenuationMode` / `setMode` callbacks
 *    during our standalone command window so an OFF toggle can never be bounced back ON.
 */
internal object StandaloneSingBridge {
    internal const val STANDALONE_MIN_LEVEL = 0.05f
    internal const val STANDALONE_HOLD_TIMEOUT_MS = 280
    internal const val TAP_RESCUE_MAX_HOLD_MS = 450L
    private const val MIN_DRAG_DEADZONE_PX = 24f
    private const val DRAG_DEADZONE_TRAVEL_FRACTION = 0.05f
    private const val HOST_COMMAND_SUPPRESS_WINDOW_MS = 800L
    private const val RESCUE_TOGGLE_COOLDOWN_MS = 300L

    private data class GestureTracker(
        var pressUptimeMs: Long = 0L,
        var didRealDrag: Boolean = false,
        var maxAbsDisplacementY: Float = 0f,
        var onToggle: Any? = null,
        var lastVocalEnabled: Boolean = false,
    )

    private val lock = Any()
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val registrations = ArrayList<PluginRegistration>()
    private val gestureTrackers = WeakHashMap<Any, GestureTracker>()
    private val inStandaloneCommand = ThreadLocal<Boolean>()
    private val inPlayerSingControlDepth = ThreadLocal<Int>()

    @Volatile private var installed = false
    @Volatile private var lastConfirmedSliderLevel: Float? = null
    @Volatile private var lastSliderSentUptimeMs: Long = 0L
    @Volatile private var suppressLocalControllerUntilUptimeMs: Long = 0L
    @Volatile private var lastStandaloneDesiredEnabled: Boolean? = null
    @Volatile private var lastToggleUptimeMs: Long = 0L
    @Volatile private var refreshPlayersFn: (() -> Unit)? = null

    private fun isActiveForTcrrrySing(): Boolean {
        val controller = SingCoordinator.controller() ?: return false
        return controller.isModuleEnabledNow() && !SingCoordinator.isAudioEnhancerConflictActive()
    }

    fun isHandlingHostCommand(): Boolean =
        inStandaloneCommand.get() == true ||
            SystemClock.uptimeMillis() < suppressLocalControllerUntilUptimeMs

    /**
     * Returns Tcrrry Sing's authoritative enabled state while an async standalone toggle/level
     * command is still propagating through Apple Music's MediaSession/Handler queue.
     */
    fun standaloneDesiredEnabledIfSuppressing(): Boolean? =
        if (isHandlingHostCommand()) lastStandaloneDesiredEnabled else null

    fun notifyStateChanged() {
        lastConfirmedSliderLevel = null
        lastStandaloneDesiredEnabled = null
        refreshPlayersFn?.invoke()
    }

    internal fun dragDeadzonePx(travel: Float): Float {
        val safeTravel = if (travel.isFinite() && travel > 0f) travel else 0f
        return maxOf(MIN_DRAG_DEADZONE_PX, safeTravel * DRAG_DEADZONE_TRAVEL_FRACTION)
    }

    internal fun isRealStandaloneDrag(absDisplacementY: Float, travel: Float, elapsedMs: Long): Boolean {
        if (!absDisplacementY.isFinite()) return false
        if (elapsedMs >= TAP_RESCUE_MAX_HOLD_MS) return true
        return absDisplacementY >= dragDeadzonePx(travel)
    }

    internal fun mapStandaloneLevelToNormalized(level: Float, allowZeroFloor: Boolean): Float {
        if (!level.isFinite()) return 0f
        if (!allowZeroFloor) return level.coerceIn(0f, 1f)
        val scaled = ((level - STANDALONE_MIN_LEVEL) / (1f - STANDALONE_MIN_LEVEL)).coerceIn(0f, 1f)
        return when {
            scaled <= 0.01f -> 0f
            scaled >= 0.99f -> 1f
            else -> scaled
        }
    }

    internal fun mapNormalizedToStandaloneLevel(normalized: Float, allowZeroFloor: Boolean): Float {
        val n = if (normalized.isFinite()) normalized.coerceIn(0f, 1f) else 1f
        return if (allowZeroFloor) {
            (STANDALONE_MIN_LEVEL + n * (1f - STANDALONE_MIN_LEVEL)).coerceIn(STANDALONE_MIN_LEVEL, 1f)
        } else {
            n.coerceIn(STANDALONE_MIN_LEVEL, 1f)
        }
    }

    fun install(context: PluginContext): Boolean = synchronized(lock) {
        if (installed) return true
        val loader = context.javaClass.classLoader ?: return false
        return runCatching {
            val vocalAttenClass = loader.loadClass("dev.amenhancer.module.hook.StandaloneVocalAttenuation")
            val stateMethod = vocalAttenClass.declaredMethods.firstOrNull {
                it.name == "state" && it.parameterTypes.size == 3
            } ?: return false
            val setEnabledMethod = vocalAttenClass.declaredMethods.firstOrNull {
                it.name == "setEnabled" && it.parameterTypes.size == 3
            } ?: return false
            val setLevelMethod = vocalAttenClass.declaredMethods.firstOrNull {
                it.name == "setLevel" && it.parameterTypes.size == 2
            } ?: return false

            val playbackVocalClass = loader.loadClass("dev.amenhancer.module.hook.PlaybackVocalAttenuation")
            val playbackVocalCtor: Constructor<*> = playbackVocalClass.getDeclaredConstructor(
                Boolean::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val playbackVocalGetEnabled: Method? = runCatching {
                playbackVocalClass.getMethod("getEnabled")
            }.getOrNull()

            val runtimeClass = runCatching { loader.loadClass("dev.amenhancer.module.hook.FragmentContentRuntime") }.getOrNull()
            val runtimeInstance = runCatching { runtimeClass?.getDeclaredField("INSTANCE")?.get(null) }.getOrNull()
            val refreshMethod = runCatching { runtimeClass?.getMethod("refreshPlayers") }.getOrNull()
            if (runtimeInstance != null && refreshMethod != null) {
                refreshPlayersFn = {
                    main.post {
                        if (installed) runCatching { refreshMethod.invoke(runtimeInstance) }
                    }
                }
            }

            // 1. Authoritative Sing state for AM++ 1.7.6 standalone UI — prevents stale Apple Music
            //    MediaBrowser.extras from snapping the slider back after dragging.
            registrations += context.hooks.hook(stateMethod, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (call.throwable != null) return
                    if (call.result == null && !StandaloneSingVisibility.allowMissingState(
                            call.arguments.getOrNull(0) as? android.os.Bundle,
                            call.arguments.getOrNull(2) != false,
                        )) return
                    val controller = SingCoordinator.controller() ?: return
                    if (!isActiveForTcrrrySing()) return
                    val enabled = controller.isSeparationActiveNow()
                    val now = SystemClock.uptimeMillis()
                    val exactLevel = lastConfirmedSliderLevel?.takeIf { now - lastSliderSentUptimeMs <= 1500L }
                        ?: controller.standaloneSliderFraction(STANDALONE_MIN_LEVEL)
                    runCatching {
                        call.returnResult(playbackVocalCtor.newInstance(enabled, exactLevel))
                    }
                }
            })

            // 2. Direct toggle bridge: immediately toggle Tcrrry Sing & preserve our saved level.
            registrations += context.hooks.hook(setEnabledMethod, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val controller = SingCoordinator.controller() ?: return
                    if (!isActiveForTcrrrySing()) return
                    val wantEnable = (call.arguments.getOrNull(1) as? Boolean) ?: return
                    inStandaloneCommand.set(true)
                    com.tcrrry.lyrics.sources.LyricsTraffic.mic.incrementAndGet()
                    val accepted = controller.applyStandaloneToggle(wantEnable)
                    val now = SystemClock.uptimeMillis()
                    lastToggleUptimeMs = now
                    if (wantEnable && !accepted) {
                        lastStandaloneDesiredEnabled = false
                        suppressLocalControllerUntilUptimeMs = now + HOST_COMMAND_SUPPRESS_WINDOW_MS
                        inStandaloneCommand.remove()
                        call.returnResult(null)
                        refreshPlayersFn?.invoke()
                        context.log("Standalone Sing 切换被拒绝: wantEnable=true", null)
                        return
                    }
                    val level = controller.standaloneSliderFraction(STANDALONE_MIN_LEVEL)
                    lastConfirmedSliderLevel = level
                    lastSliderSentUptimeMs = now
                    lastStandaloneDesiredEnabled = wantEnable
                    suppressLocalControllerUntilUptimeMs = now + HOST_COMMAND_SUPPRESS_WINDOW_MS
                    if (call.arguments.size >= 3) {
                        call.arguments[2] = level
                    }
                    refreshPlayersFn?.invoke()
                    context.log("Standalone Sing 切换: wantEnable=$wantEnable level=$level", null)
                }

                override fun after(call: PluginCall) {
                    inStandaloneCommand.remove()
                }
            })

            // 3. Direct slider level bridge: apply dragged level directly to Tcrrry Sing and lock
            //    the exact float AM++ expects so PlayerSingGesture.confirm(level) succeeds with zero snap-back.
            registrations += context.hooks.hook(setLevelMethod, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    val controller = SingCoordinator.controller() ?: return
                    if (!isActiveForTcrrrySing()) return
                    val raw = (call.arguments.getOrNull(1) as? Number)?.toFloat() ?: return
                    if (!raw.isFinite()) return
                    val bounded = raw.coerceIn(STANDALONE_MIN_LEVEL, 1f)
                    inStandaloneCommand.set(true)
                    val normalized = mapStandaloneLevelToNormalized(bounded, controller.isAllowZeroFloorNow())
                    controller.applyStandaloneSliderLevel(normalized)
                    val now = SystemClock.uptimeMillis()
                    lastConfirmedSliderLevel = bounded
                    lastSliderSentUptimeMs = now
                    lastStandaloneDesiredEnabled = controller.isSeparationActiveNow()
                    suppressLocalControllerUntilUptimeMs = now + HOST_COMMAND_SUPPRESS_WINDOW_MS
                    refreshPlayersFn?.invoke()
                }

                override fun after(call: PluginCall) {
                    inStandaloneCommand.remove()
                }
            })

            // 4. Tap reliability hooks on PlayerSingControl / PlayerSingGesture & scoped getTapTimeout.
            installGestureTapHooks(context, loader, playbackVocalGetEnabled)

            runCatching {
                registrations += StandaloneSingVisibility.install(context, loader) {
                    installed && isActiveForTcrrrySing()
                }
            }.onFailure { context.log("当前 AM++ 不支持歌词工具栏共享显隐，保留原生逻辑", it) }
            installed = true
            context.onClose(::close)
            refreshPlayersFn?.invoke()
            context.log("AM++ 独立播放器人声分离按键与滑块桥已接入", null)
            true
        }.onFailure {
            close()
            context.log("AM++ 独立播放器人声分离桥接入失败", it)
        }.getOrDefault(false)
    }

    private fun installGestureTapHooks(
        context: PluginContext,
        loader: ClassLoader,
        playbackVocalGetEnabled: Method?,
    ) {
        val controlKt = runCatching { loader.loadClass("dev.amenhancer.player.PlayerSingControlKt") }.getOrNull() ?: return
        val controlMethod = controlKt.declaredMethods.firstOrNull {
            it.name == "PlayerSingControl" && it.parameterTypes.size >= 12
        } ?: return
        val gestureClass = runCatching { loader.loadClass("dev.amenhancer.player.PlayerSingGesture") }.getOrNull() ?: return
        val pressMethod = runCatching { gestureClass.getMethod("press") }.getOrNull() ?: return
        val dragMethod = runCatching {
            gestureClass.getMethod(
                "drag",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
        }.getOrNull() ?: return
        val releaseMethod = runCatching { gestureClass.getMethod("release") }.getOrNull() ?: return
        val cancelMethod = runCatching { gestureClass.getMethod("cancel") }.getOrNull()
        val toggleInvoke: Method? = runCatching { controlMethod.parameterTypes[10].getMethod("invoke") }.getOrNull()

        // Scope ViewConfiguration.getTapTimeout() -> 280ms exclusively while PlayerSingControl composes,
        // eliminating AM++'s 100ms holdMs tap-swallow & coroutine race while keeping instant vertical drags.
        runCatching {
            val tapTimeoutMethod = ViewConfiguration::class.java.getMethod("getTapTimeout")
            registrations += context.hooks.hook(tapTimeoutMethod, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    if ((inPlayerSingControlDepth.get() ?: 0) > 0 && isActiveForTcrrrySing()) {
                        call.returnResult(STANDALONE_HOLD_TIMEOUT_MS)
                    }
                }
            })
        }

        registrations += context.hooks.hook(controlMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (!isActiveForTcrrrySing()) return
                val depth = inPlayerSingControlDepth.get() ?: 0
                inPlayerSingControlDepth.set(depth + 1)
                if (StandaloneSingVisibility.disablePassiveInput(call.arguments)) return
                val vocal = call.arguments.getOrNull(0)
                val gesture = call.arguments.getOrNull(1) ?: return
                val onToggle = call.arguments.getOrNull(10) ?: return
                val vocalEnabled = runCatching { playbackVocalGetEnabled?.invoke(vocal) as? Boolean }.getOrNull()
                synchronized(gestureTrackers) {
                    val tracker = gestureTrackers.getOrPut(gesture) { GestureTracker() }
                    tracker.onToggle = onToggle
                    if (vocalEnabled != null) {
                        tracker.lastVocalEnabled = vocalEnabled
                    }
                }
            }

            override fun after(call: PluginCall) {
                val cur = inPlayerSingControlDepth.get() ?: 0
                if (cur <= 0) return
                val next = cur - 1
                if (next <= 0) {
                    inPlayerSingControlDepth.remove()
                } else {
                    inPlayerSingControlDepth.set(next)
                }
            }
        })

        registrations += context.hooks.hook(pressMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (!isActiveForTcrrrySing()) return
                val gesture = call.receiver ?: return
                synchronized(gestureTrackers) {
                    val tracker = gestureTrackers.getOrPut(gesture) { GestureTracker() }
                    tracker.pressUptimeMs = SystemClock.uptimeMillis()
                    tracker.lastVocalEnabled = SingCoordinator.controller()?.isSeparationActiveNow() == true
                    tracker.didRealDrag = false
                    tracker.maxAbsDisplacementY = 0f
                }
            }
        })

        registrations += context.hooks.hook(dragMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (!isActiveForTcrrrySing()) return
                val gesture = call.receiver ?: return
                val displacementY = (call.arguments.getOrNull(1) as? Number)?.toFloat() ?: 0f
                val travel = (call.arguments.getOrNull(2) as? Number)?.toFloat() ?: 0f
                val absDisp = abs(displacementY)
                val now = SystemClock.uptimeMillis()
                val suppress = synchronized(gestureTrackers) {
                    val tracker = gestureTrackers.getOrPut(gesture) { GestureTracker() }
                    if (absDisp > tracker.maxAbsDisplacementY) {
                        tracker.maxAbsDisplacementY = absDisp
                    }
                    if (tracker.didRealDrag) {
                        false
                    } else {
                        val elapsed = (now - tracker.pressUptimeMs).coerceAtLeast(0L)
                        if (isRealStandaloneDrag(tracker.maxAbsDisplacementY, travel, elapsed)) {
                            tracker.didRealDrag = true
                            false
                        } else {
                            true
                        }
                    }
                }
                if (suppress) {
                    call.returnResult(null)
                }
            }
        })

        fun rescue(tracker: GestureTracker) {
            val down = tracker.pressUptimeMs
            val up = com.tcrrry.lyrics.plugin.PlayerContinuity.tapUp
            if (up == 0L || down == 0L || up < down || up - down > TAP_RESCUE_MAX_HOLD_MS || tracker.didRealDrag) return
            tracker.pressUptimeMs = 0L
            val initial = tracker.lastVocalEnabled
            val toggle = tracker.onToggle ?: return
            main.post {
                val controller = SingCoordinator.controller() ?: return@post
                if (!installed || !controller.isModuleEnabledNow() || lastToggleUptimeMs >= down ||
                    tracker.pressUptimeMs != 0L || com.tcrrry.lyrics.plugin.PlayerContinuity.tapUp != up || controller.isSeparationActiveNow() != initial) return@post
                runCatching { toggleInvoke?.invoke(toggle) }
            }
        }

        registrations += context.hooks.hook(releaseMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (!isActiveForTcrrrySing()) return
                val gesture = call.receiver ?: return
                val tracker = synchronized(gestureTrackers) { gestureTrackers[gesture] } ?: return
                if (tracker.didRealDrag) SingCoordinator.controller()?.flushStandalonePersist()
                else rescue(tracker)
            }
        })

        if (cancelMethod != null) {
            registrations += context.hooks.hook(cancelMethod, false, object : PluginHook {
                override fun after(call: PluginCall) {
                    if (!isActiveForTcrrrySing()) return
                    val gesture = call.receiver ?: return
                    synchronized(gestureTrackers) {
                        gestureTrackers[gesture]?.let {
                            rescue(it)
                            it.didRealDrag = false
                            it.maxAbsDisplacementY = 0f
                        }
                    }
                }
            })
        }
    }

    fun close() = synchronized(lock) {
        installed = false
        lastConfirmedSliderLevel = null
        lastSliderSentUptimeMs = 0L
        suppressLocalControllerUntilUptimeMs = 0L
        lastStandaloneDesiredEnabled = null
        lastToggleUptimeMs = 0L
        refreshPlayersFn = null
        inStandaloneCommand.remove()
        inPlayerSingControlDepth.remove()
        synchronized(gestureTrackers) { gestureTrackers.clear() }
        registrations.forEach { runCatching { it.close() } }
        registrations.clear()
    }
}
