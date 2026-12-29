/*
 * Real-time ExoPlayer AudioProcessor bridge ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volumes,
 * non-intrusive reflection caching, and strict stereo-only safety passthrough (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import android.util.Log
import org.francasio.sing.audio.PcmOutput
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.backend.InferenceBackend
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongSupplier

/**
 * Snapshot of live streaming vocal separation buffer & inference telemetry.
 */
data class SingMonitorSnapshot(
    val active: Boolean = false,
    val hasAudioStream: Boolean = false,
    val cushionSec: Double = 0.0,
    val vocalSec: Double = 0.0,
    val inferMs: Long = 0L,
    val underrunCount: Long = 0L,
    val backpressureCount: Long = 0L,
    val resetCount: Long = 0L,
    val effectiveQualityLabel: String = "",
    val purityLabel: String = "",
    val pathLabel: String = "未接管",
    val providerShort: String = "未加载",
    val lastError: String = "",
    val rawChannelCount: Int = 0,
)

/**
 * Bridges ExoPlayer's `VocalsAudioProcessor` PCM lifecycle (`queueInput`, `queueEndOfStream`,
 * `getOutput`, `isEnded`, `onFlush`/`onReset`) to [SingSeparationEngine].
 */
class SingAudioProcessor {
    @Volatile private var lastUnderrunLogMs: Long = 0L
    @Volatile private var lastBurstLogMs: Long = 0L
    companion object {
        private const val TAG = "AM++_Sing_Processor"
        private val methodCache = ConcurrentHashMap<String, Method>()
        private val fieldCache = ConcurrentHashMap<String, Field>()

        private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method {
            val key = "${clazz.name}#$name(${params.joinToString(",") { it.name }})"
            return methodCache.computeIfAbsent(key) {
                var c: Class<*>? = clazz
                while (c != null) {
                    try {
                        return@computeIfAbsent c.getDeclaredMethod(name, *params).apply { isAccessible = true }
                    } catch (_: NoSuchMethodException) {
                        c = c.superclass
                    }
                }
                throw NoSuchMethodException("Method $key not found")
            }
        }

        private fun findField(clazz: Class<*>, name: String): Field {
            val key = "${clazz.name}#$name"
            return fieldCache.computeIfAbsent(key) {
                var c: Class<*>? = clazz
                while (c != null) {
                    try {
                        return@computeIfAbsent c.getDeclaredField(name).apply { isAccessible = true }
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                throw NoSuchFieldException("Field $key not found")
            }
        }

        @JvmStatic
        fun passThrough(processorObj: Any, inputBuffer: ByteBuffer) {
            if (!inputBuffer.hasRemaining()) return
            try {
                val outputBytes = inputBuffer.remaining()
                val replaceMethod = findMethod(processorObj.javaClass, "replaceOutputBuffer", Int::class.javaPrimitiveType!!)
                val outputBuf = replaceMethod.invoke(processorObj, outputBytes) as ByteBuffer
                outputBuf.clear()
                PcmOutput.copy(inputBuffer, outputBuf)
                inputBuffer.position(inputBuffer.limit())
                outputBuf.position(outputBytes)
                outputBuf.flip()
            } catch (t: Throwable) {
                Log.e(TAG, "Error in passThrough: ${t.message}", t)
                inputBuffer.position(inputBuffer.limit())
            }
        }
    }

    // Dual slider volumes as one atomic snapshot so the audio thread never reads a
    // torn vocal/accompaniment pair mid-update (e.g. two-way slider / preset).
    private val volumeSnapshot = AtomicReference(
        SingStemMixer.DualGains(
            SingConfig.DEFAULT_VOCAL_VOLUME,
            SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME
        )
    )

    var vocalVolume: Float
        get() = volumeSnapshot.get().vocalGain
        set(value) {
            volumeSnapshot.updateAndGet { it.copy(vocalGain = value) }
            publishGainHintsIfInstant()
        }
    var accompanimentVolume: Float
        get() = volumeSnapshot.get().accompanimentGain
        set(value) {
            volumeSnapshot.updateAndGet { it.copy(accompanimentGain = value) }
            publishGainHintsIfInstant()
        }

    /** Atomically replaces both slider volumes (preset / two-way slider / config). */
    fun setVolumes(vocal: Float, accompaniment: Float) {
        volumeSnapshot.set(SingStemMixer.DualGains(vocal, accompaniment))
        publishGainHintsIfInstant()
    }

    /**
     * Engine gain hints follow the smoothed (audible) gains, not the setter target,
     * while a crossfade is running; [writeAvailableOutput] republishes them after
     * each emitted buffer. With smoothing off the target is audible immediately.
     */
    private fun publishGainHintsIfInstant() {
        if (smoothRamp) return
        val snap = volumeSnapshot.get()
        aiEngine?.vocalGainHint = SingStemMixer.perceptualGain(snap.vocalGain)
        aiEngine?.accompanimentGainHint = SingStemMixer.perceptualGain(snap.accompanimentGain)
    }

    @Volatile
    @set:Synchronized
    var smoothRamp: Boolean = true
        set(value) {
            field = value
            if (!value) {
                val snap = volumeSnapshot.get()
                gainRamp.snap(
                    SingStemMixer.perceptualGain(snap.vocalGain),
                    SingStemMixer.perceptualGain(snap.accompanimentGain)
                )
                aiEngine?.vocalGainHint = gainRamp.currentVocal
                aiEngine?.accompanimentGainHint = gainRamp.currentAccompaniment
            }
        }
    @Volatile var preserveSide: Boolean = false
        set(value) {
            field = value
            aiEngine?.preserveSide = value
        }
    @Volatile var ecoMode: Boolean = true
        set(value) {
            field = value
            aiEngine?.ecoMode = value
        }
    @Volatile var qualityMode: SingConfig.QualityMode = SingConfig.QualityMode.STANDARD
        set(value) {
            field = value
            aiEngine?.qualityMode = value
        }
    @Volatile var purityMode: SingConfig.PurityMode = SingConfig.PurityMode.OFF
        set(value) {
            field = value
            aiEngine?.purityMode = value
        }
    @Volatile var onClockResyncNeeded: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            aiEngine?.onClockResyncNeeded = value
        }

    // Single source of truth for the toggle lifecycle (1.4.9.8): one enum
    // instead of isEnabled + isExitingDrain booleans that could disagree
    // across rapid toggles. EXITING = desired off, drain-exit in progress
    // (pipeline still emitting the dry ring); isEnabled stays true there
    // so the audio path keeps running until drained.
    enum class ToggleState { OFF, ON, EXITING }

    @Volatile var toggleState: ToggleState = ToggleState.OFF
        private set

    val isExitingDrain: Boolean get() = toggleState == ToggleState.EXITING
    val isRepriming: Boolean get() = aiEngine?.isRepriming == true

    var isEnabled: Boolean
        get() = toggleState != ToggleState.OFF
        @Synchronized set(value) {
            when {
                value && toggleState == ToggleState.EXITING -> {
                    // Re-enabled during drain-exit: cancel exit, keep
                    // pipeline. Engine reprimes first if the drain already
                    // consumed the cushion (1.4.9.8 alternation fix).
                    toggleState = ToggleState.ON
                    aiEngine?.cancelExit()
                    val snap = volumeSnapshot.get()
                    gainRamp.snap(
                        SingStemMixer.perceptualGain(snap.vocalGain),
                        SingStemMixer.perceptualGain(snap.accompanimentGain)
                    )
                }
                !value && toggleState == ToggleState.ON -> {
                    val engine = aiEngine
                    if (engine != null && engine.active && bufferedCushionMs > 240L) {
                        // Drain-exit: crossfade to dry and emit buffered dry
                        // ring; passthrough resumes aligned, no seek-back.
                        toggleState = ToggleState.EXITING
                        engine.beginExit()
                        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing drain-exit begin cushionMs=$bufferedCushionMs t=${System.currentTimeMillis()}") }
                    } else {
                        toggleState = ToggleState.OFF
                        burstBackoffUntilMs = 0L
                        clearStreamOwnership()
                        aiEngine?.deactivate()
                        downResampler?.reset()
                        upResampler?.reset()
                    }
                }
                value && toggleState == ToggleState.OFF -> {
                    toggleState = ToggleState.ON
                    burstBackoffUntilMs = 0L
                    backpressureCount = 0L
                    // Onset is crossfaded dry -> blended in the engine; start
                    // gains at target so the two ramps do not stack.
                    val snap = volumeSnapshot.get()
                    gainRamp.snap(
                        SingStemMixer.perceptualGain(snap.vocalGain),
                        SingStemMixer.perceptualGain(snap.accompanimentGain)
                    )
                    aiEngine?.vocalGainHint = gainRamp.currentVocal
                    aiEngine?.accompanimentGainHint = gainRamp.currentAccompaniment
                }
                // Repeated enable while ON, repeated disable while OFF or
                // while EXITING (desired already off): no-op, never force
                // an immediate deactivate that would skip the cushion.
                else -> Unit
            }
        }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    val isPriming: Boolean
        get() = isEnabled && aiEngine?.let {
            it.active && !it.isEndOfStream && (!it.isPrimed || it.isRepriming)
        } == true

    val isEndOfStream: Boolean
        get() = aiEngine?.isEndOfStream == true

    @Volatile
    private var aiEngine: SingSeparationEngine? = null

    @Volatile
    private var released = false

    private val gainRamp = SingGainRamp(
        SingStemMixer.perceptualGain(SingConfig.DEFAULT_VOCAL_VOLUME),
        SingStemMixer.perceptualGain(SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME)
    )

    private var inFloats = FloatArray(65536)
    private var outFloats = FloatArray(65536)
    private var resampledInFloats = FloatArray(65536)
    private var resampledOutFloats = FloatArray(65536)

    private var downResampler: StftEngine.NativeSpeexResampler? = null
    private var upResampler: StftEngine.NativeSpeexResampler? = null
    private var currentSampleRate = -1
    private var currentTargetSampleRate = -1
    private var sourceFrames = 0L
    private var outputFramesWritten = 0L
    private var sourceEnded = false
    private var downResamplerDraining = false
    private var outputResamplerDrained = false

    @Volatile var totalProcessedFrames: Long = 0L
        private set
    @Volatile var activePathLabel: String = "未接管"
        private set
    @Volatile var backpressureCount: Long = 0L
        private set
    @Volatile var activeChainLabel: String = ""
        private set
    @Volatile var activeInputFormatLabel: String = ""
        private set
    @Volatile var lastConfiguredChannelCount: Int = 0
        private set

    fun updatePipelineTelemetry(chain: String, inputFormat: String) {
        activeChainLabel = chain
        activeInputFormatLabel = inputFormat
    }

    fun reportConfiguredChannelCount(channelCount: Int) {
        if (channelCount > 0) {
            lastConfiguredChannelCount = channelCount
        }
    }

    fun runtimeDiagnosticsSummary(): String {
        val engine = aiEngine ?: return "等待音频流"
        if (!isEnabled || !engine.active) return "待机"
        val rate = engine.modelSampleRate.toLong().coerceAtLeast(1L)
        val cushionSec = (engine.cushionFrames.toDouble() / rate.toDouble())
        val vocalSec = (engine.availableVocalFrames.toDouble() / rate.toDouble())
        val inferMs = engine.avgInferenceMs
        val err = engine.lastWorkerError
        val base = String.format(
            Locale.US,
            "缓冲 %.1fs(人声 %.1fs) · 推理 %dms · 欠载 %d · 反压 %d · 重置 %d",
            cushionSec,
            vocalSec,
            inferMs,
            engine.underrunFallbackCount,
            backpressureCount,
            engine.resetCount
        )
        val effSuffix = if (engine.effectiveQualityMode != engine.qualityMode) {
            " · 已自适应降档(${engine.effectiveQualityMode.label})"
        } else {
            ""
        }
        val status = "$base · 实际 ${engine.effectiveQualityMode.label} · ${engine.purityMode.label}$effSuffix"
        return if (err.isNotBlank()) "$status · 异常: $err" else status
    }

    fun monitorSnapshot(): SingMonitorSnapshot {
        val engine = aiEngine ?: return SingMonitorSnapshot(
            active = false,
            hasAudioStream = false,
            pathLabel = activePathLabel,
            providerShort = activeProviderShort,
            rawChannelCount = lastConfiguredChannelCount,
        )
        val rate = engine.modelSampleRate.toLong().coerceAtLeast(1L)
        val cushionSec = (engine.cushionFrames.toDouble() / rate.toDouble()).coerceAtLeast(0.0)
        val vocalSec = (engine.availableVocalFrames.toDouble() / rate.toDouble()).coerceAtLeast(0.0)
        return SingMonitorSnapshot(
            active = isEnabled && engine.active,
            hasAudioStream = true,
            cushionSec = cushionSec,
            vocalSec = vocalSec,
            inferMs = engine.avgInferenceMs,
            underrunCount = engine.underrunFallbackCount,
            backpressureCount = backpressureCount,
            resetCount = engine.resetCount,
            effectiveQualityLabel = engine.effectiveQualityMode.label,
            purityLabel = engine.purityMode.label,
            pathLabel = activePathLabel,
            providerShort = activeProviderShort,
            lastError = engine.lastWorkerError,
            rawChannelCount = lastConfiguredChannelCount,
        )
    }

    // 1.4.9.9 single-stream ownership. The engine is a singleton, but a
    // track transition (AutoMix crossfade forces two MediaPeriods to
    // overlap even though Sing's crossfade guard asks otherwise) runs
    // two renderers/sinks at once, each with its own proxy/Vocals
    // processor feeding this processor. Without ownership both streams
    // interleaved chunk-by-chunk into the same ring: the model separated
    // alternating slices of two songs and the output was harsh noise,
    // and either sink's flush reset the other's priming. Now the first
    // stream owns the engine; a different stream taking over resets the
    // pipeline cleanly and retires the previous owner, whose remaining
    // (fading-out) PCM passes through dry and can neither feed, reset,
    // nor EOS the engine until it flushes/EOSes and a later stream on
    // that sink legitimately claims again.
    private var streamOwner: Any? = null
    private var retiredStreamOwner: Any? = null
    private var streamResetNeeded: Boolean = false
    private var lastStreamSampleRate: Int = -1
    private var lastStreamEncoding: Int = -1

    private enum class StreamClaim { OWNER, TAKEOVER, REJECTED }

    /** True if [owner]'s PCM would be rejected as a retired stream. */
    @Synchronized
    fun wouldRejectStream(owner: Any?): Boolean =
        owner != null && streamOwner != null && streamOwner !== owner &&
            owner === retiredStreamOwner

    /** True if [owner] may control the engine (owner or unclaimed). */
    @Synchronized
    fun isStreamOwner(owner: Any?): Boolean =
        owner == null || streamOwner == null || streamOwner === owner

    @Synchronized
    private fun claimStream(owner: Any?): StreamClaim {
        if (owner == null) return StreamClaim.OWNER
        if (streamOwner === owner) return StreamClaim.OWNER
        if (wouldRejectStream(owner)) return StreamClaim.REJECTED
        val takeover = streamOwner != null || streamResetNeeded
        if (streamOwner != null) retiredStreamOwner = streamOwner
        if (owner === retiredStreamOwner) retiredStreamOwner = null
        streamOwner = owner
        streamResetNeeded = false
        if (takeover) {
            runCatching {
                com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing(
                    "Sing stream takeover: new stream owns engine, previous retired to dry passthrough t=${System.currentTimeMillis()}"
                )
            }
        }
        return if (takeover) StreamClaim.TAKEOVER else StreamClaim.OWNER
    }

    private fun clearStreamOwnership() {
        streamOwner = null
        retiredStreamOwner = null
        streamResetNeeded = false
    }

    @Volatile private var cachedBurstClass: Class<*>? = null
    @Volatile private var cachedConsumeOut: Method? = null
    @Volatile private var cachedConsumeIn: Method? = null
    @Volatile private var burstBackoffUntilMs: Long = 0L
    // 1.4.9.13: track change fired repeated resets; merge those with
    // no new source frames so resamplers/gain are not reset 8 times.
    private var lastProcessorResetMs: Long = 0L

    fun interface OutputBufferAllocator {
        fun allocate(byteCount: Int): ByteBuffer
    }

    val bufferedCushionMs: Long
        get() = aiEngine?.let { engine ->
            val cushion = engine.cushionFrames
            val rate = engine.modelSampleRate.toLong()
            if (cushion > 0L && rate > 0L) (cushion * 1000L) / rate else 0L
        } ?: 0L

    val activeProviderName: String
        get() = aiEngine?.providerName ?: "未加载"

    val activeProviderShort: String
        get() = aiEngine?.shortProviderName ?: "未加载"

    val needsBurst: Boolean
        get() = isEnabled && !isExitingDrain && (aiEngine?.needsBurst == true)

    @Synchronized
    fun finishExitIfDrained(): Boolean {
        if (!isExitingDrain) return false
        val engine = aiEngine ?: return false
        if (!engine.isExitDrained) return false
        engine.deactivate()
        toggleState = ToggleState.OFF
        clearStreamOwnership()
        val volumes = volumeSnapshot.get()
        gainRamp.snap(
            SingStemMixer.perceptualGain(volumes.vocalGain),
            SingStemMixer.perceptualGain(volumes.accompanimentGain)
        )
        downResampler?.reset(); upResampler?.reset()
        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing drain-exit drained, passthrough resumed t=${System.currentTimeMillis()}") }
        return true
    }

    @Synchronized
    fun attachBackend(backend: InferenceBackend) {
        attachBackendInternal(backend, dspBridge = null)
    }

    @Synchronized
    @JvmName("attachBackendForTest")
    internal fun attachBackendForTest(
        backend: InferenceBackend,
        dspBridge: SingDspBridge,
        clockMs: LongSupplier = LongSupplier { System.currentTimeMillis() }
    ) {
        attachBackendInternal(backend, dspBridge = dspBridge, clockMs = clockMs)
    }

    private fun attachBackendInternal(
        backend: InferenceBackend,
        dspBridge: SingDspBridge?,
        clockMs: LongSupplier = LongSupplier { System.currentTimeMillis() }
    ) {
        if (released) return
        if (!isEnabled) {
            val snap = volumeSnapshot.get()
            gainRamp.snap(
                SingStemMixer.perceptualGain(snap.vocalGain),
                SingStemMixer.perceptualGain(snap.accompanimentGain)
            )
        }
        val existing = aiEngine
        if (existing != null && existing.usesBackend(backend)) {
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            existing.qualityMode = qualityMode
            existing.purityMode = purityMode
            existing.vocalGainHint = gainRamp.currentVocal
            existing.accompanimentGainHint = gainRamp.currentAccompaniment
            existing.onClockResyncNeeded = onClockResyncNeeded
            isEngineReady = true
            return
        }
        isEngineReady = false
        if (existing == null) {
            val created = if (dspBridge != null) {
                SingSeparationEngine(backend, dspBridge, clockMs)
            } else {
                SingSeparationEngine(backend)
            }
            created.preserveSide = preserveSide
            created.ecoMode = ecoMode
            created.qualityMode = qualityMode
            created.purityMode = purityMode
            created.vocalGainHint = gainRamp.currentVocal
            created.accompanimentGainHint = gainRamp.currentAccompaniment
            created.onClockResyncNeeded = onClockResyncNeeded
            aiEngine = created
        } else {
            existing.updateBackend(backend)
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            existing.qualityMode = qualityMode
            existing.purityMode = purityMode
            existing.vocalGainHint = gainRamp.currentVocal
            existing.accompanimentGainHint = gainRamp.currentAccompaniment
            existing.onClockResyncNeeded = onClockResyncNeeded
        }
        resetResampling()
        isEngineReady = true
    }

    @Synchronized
    fun detachBackend() {
        isEngineReady = false
        aiEngine?.deactivate()
        toggleState = ToggleState.OFF
        clearStreamOwnership()
        val old = aiEngine
        aiEngine = null
        resetResampling()
        old?.release()
    }

    private fun ensureCapacity(requiredSamples: Int) {
        if (inFloats.size < requiredSamples) {
            val newSize = maxOf(inFloats.size * 2, requiredSamples + 8192)
            inFloats = FloatArray(newSize)
            outFloats = FloatArray(newSize)
            resampledInFloats = FloatArray(newSize)
            resampledOutFloats = FloatArray(newSize)
        }
    }

    private fun configureResampling(sampleRate: Int, targetSampleRate: Int) {
        if (sampleRate == currentSampleRate &&
            targetSampleRate == currentTargetSampleRate &&
            downResampler != null &&
            upResampler != null
        ) return
        downResampler?.close()
        upResampler?.close()
        downResampler = StftEngine.NativeSpeexResampler(sampleRate, targetSampleRate)
        upResampler = StftEngine.NativeSpeexResampler(targetSampleRate, sampleRate)
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
        downResamplerDraining = false
    }

    private fun resetResampling() {
        lastStreamSampleRate = -1
        lastStreamEncoding = -1
        downResampler?.close()
        upResampler?.close()
        downResampler = null
        upResampler = null
        currentSampleRate = -1
        currentTargetSampleRate = -1
        sourceFrames = 0L
        outputFramesWritten = 0L
        sourceEnded = false
        downResamplerDraining = false
        outputResamplerDrained = false
    }

    private fun writePcmOutput(allocator: OutputBufferAllocator, frames: Int, encoding: Int): Int {
        val count = minOf(frames.toLong(), maxOf(0L, sourceFrames - outputFramesWritten)).toInt()
        val bytes = count * 2 * PcmOutput.bytesPerSample(encoding)
        val output = allocator.allocate(bytes)
        output.clear()
        output.order(ByteOrder.LITTLE_ENDIAN)
        if (count > 0) PcmOutput.write(output, outFloats, count * 2, encoding)
        output.position(bytes)
        output.flip()
        outputFramesWritten += count
        return count
    }

    private fun writeAvailableOutput(
        allocator: OutputBufferAllocator,
        engine: SingSeparationEngine,
        sampleRate: Int,
        encoding: Int,
        framesModel: Int
    ): Int {
        val targetRate = engine.modelSampleRate
        // 1.4.9.12: while priming or drain-exiting, request at least one
        // whole dry chunk so a short held input buffer cannot fragment
        // the sink output into underrun-sized pieces; engine pacing
        // (priming) and cushion/budget (exit) still bound emission.
        val requestFrames = SingSeparationEngine.outputRequestFrames(
            framesModel,
            primingOrExiting = !engine.isPrimed || engine.exiting || engine.isRepriming,
            sampleRate = targetRate
        )
        val outputCapacity = ((requestFrames * sampleRate.toLong() + targetRate - 1) / targetRate + 2).toInt()
        ensureCapacity(maxOf(65536, maxOf(requestFrames, outputCapacity) * 2))

        val volumes = volumeSnapshot.get()
        val rampWasActive = gainRamp.isActive
        gainRamp.retarget(
            SingStemMixer.perceptualGain(volumes.vocalGain),
            SingStemMixer.perceptualGain(volumes.accompanimentGain),
            targetRate,
            smoothRamp
        )
        if (!rampWasActive && gainRamp.isActive) {
            runCatching {
                com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing(
                    "Sing gain ramp start vocal ${gainRamp.currentVocal}->${gainRamp.targetVocal} " +
                        "accompaniment ${gainRamp.currentAccompaniment}->${gainRamp.targetAccompaniment} " +
                        "fullScaleMs=${SingStemMixer.GAIN_RAMP_FULL_SCALE_MS} t=${System.currentTimeMillis()}"
                )
            }
        }
        gainRamp.prepare(requestFrames)
        val startV = gainRamp.bufferStartVocal
        val endV = gainRamp.bufferEndVocal
        val startA = gainRamp.bufferStartAccompaniment
        val endA = gainRamp.bufferEndAccompaniment

        val popped: Int
        val produced = if (sampleRate == targetRate) {
            popped = engine.popAndBlend(outFloats, requestFrames, startV, endV, startA, endA)
            popped
        } else {
            configureResampling(sampleRate, targetRate)
            popped = engine.popAndBlend(resampledOutFloats, requestFrames, startV, endV, startA, endA)
            if (popped > 0) upResampler!!.resample(resampledOutFloats, popped, outFloats) else 0
        }
        // Advance only by emitted frames; a starved buffer (popped == 0) keeps
        // the ramp parked at the current smoothed gains.
        if (popped == 0 && !engine.isWithholdingOutput) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastUnderrunLogMs > 200L) { lastUnderrunLogMs = nowMs
                runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing sink underrun popped=0 framesModel=$requestFrames t=$nowMs") } }
        } else if (popped in 1 until requestFrames / 2 &&
            (engine.exiting || engine.isRepriming || !engine.isPrimed)
        ) {
            // Short output buffers during start/exit are the audible
            // stutter precursor the popped=0 log cannot see.
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastUnderrunLogMs > 200L) { lastUnderrunLogMs = nowMs
                runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing("Sing short output popped=$popped framesModel=$requestFrames exiting=${engine.exiting} repriming=${engine.isRepriming} primed=${engine.isPrimed} t=$nowMs") } }
        }
        gainRamp.commit(popped)
        engine.vocalGainHint = gainRamp.currentVocal
        engine.accompanimentGainHint = gainRamp.currentAccompaniment
        return writePcmOutput(allocator, produced, encoding)
    }

    private fun allocatorForHostProcessor(processorObj: Any): OutputBufferAllocator {
        val replaceMethod = findMethod(processorObj.javaClass, "replaceOutputBuffer", Int::class.javaPrimitiveType!!)
        return OutputBufferAllocator { bytes ->
            replaceMethod.invoke(processorObj, bytes) as ByteBuffer
        }
    }

    /**
     * Zero-reflection direct PCM entry point used by [SingProxyAudioProcessor] when
     * `DefaultAudioSink` runs our injected ExoPlayer `AudioProcessor` proxy directly.
     */
    /**
     * Prepares the pipeline for [owner]'s stream before feeding: a
     * takeover (new track/sink) or a sample-rate change on the same
     * sink (new stream without a flush) resets engine + resamplers so
     * no previous-track cushion, resampler state, or frame budget can
     * leak into the new stream. Caller must hold the processor lock
     * (all entry points are @Synchronized) and have claimed ownership.
     */
    private fun prepareStreamLocked(
        claim: StreamClaim,
        sampleRate: Int,
        encoding: Int
    ) {
        val engine = aiEngine ?: return
        val rateChanged = lastStreamSampleRate > 0 && sampleRate != lastStreamSampleRate
        if (claim == StreamClaim.TAKEOVER || rateChanged) {
            if (isExitingDrain) {
                // User already turned separation off; the new stream
                // stays dry instead of reviving the drain-exit pipeline.
                engine.deactivate()
                toggleState = ToggleState.OFF
                clearStreamOwnership()
            } else if (engine.active) {
                engine.reset()
            }
            resetResampling()
            Arrays.fill(inFloats, 0.0f)
            Arrays.fill(outFloats, 0.0f)
            Arrays.fill(resampledInFloats, 0.0f)
            Arrays.fill(resampledOutFloats, 0.0f)
            val volumes = volumeSnapshot.get()
            gainRamp.snap(
                SingStemMixer.perceptualGain(volumes.vocalGain),
                SingStemMixer.perceptualGain(volumes.accompanimentGain)
            )
            engine.vocalGainHint = gainRamp.currentVocal
            engine.accompanimentGainHint = gainRamp.currentAccompaniment
        }
        lastStreamSampleRate = sampleRate
        lastStreamEncoding = encoding
    }

    @Synchronized
    fun processDirect(
        inputBuffer: ByteBuffer,
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator,
        owner: Any? = null
    ) {
        if (!inputBuffer.hasRemaining()) return
        try {
            finishExitIfDrained()
            val singActive = isEnabled
            val engine = aiEngine
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)
            // Retired (fading-out) stream: dry passthrough, never feed
            // or disturb the engine the new stream owns.
            if (singActive && wouldRejectStream(owner)) {
                val outBytes = inputBuffer.remaining()
                val out = allocator.allocate(outBytes)
                out.clear()
                PcmOutput.copy(inputBuffer, out)
                inputBuffer.position(inputBuffer.limit())
                out.position(outBytes)
                out.flip()
                return
            }
            if (!singActive || engine == null || !isEngineReady ||
                channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0
            ) {
                if (engine?.active == true) {
                    engine.deactivate()
                    resetResampling()
                }
                val outBytes = inputBuffer.remaining()
                val out = allocator.allocate(outBytes)
                out.clear()
                PcmOutput.copy(inputBuffer, out)
                inputBuffer.position(inputBuffer.limit())
                out.position(outBytes)
                out.flip()
                return
            }
            val claim = claimStream(owner)
            prepareStreamLocked(claim, sampleRate, encoding)
            if (!isEnabled) {
                // Takeover during drain-exit turned the pipeline off.
                val outBytes = inputBuffer.remaining()
                val out = allocator.allocate(outBytes)
                out.clear()
                PcmOutput.copy(inputBuffer, out)
                inputBuffer.position(inputBuffer.limit())
                out.position(outBytes)
                out.flip()
                return
            }
            if (!engine.active) {
                engine.activate()
                resetResampling()
                lastStreamSampleRate = sampleRate
                lastStreamEncoding = encoding
            } else if (sourceEnded || downResamplerDraining) {
                engine.reset()
                resetResampling()
                lastStreamSampleRate = sampleRate
                lastStreamEncoding = encoding
            }
            val frameCount = inputBuffer.remaining() / (channelCount * bytesPerSample)
            if (frameCount <= 0) {
                inputBuffer.position(inputBuffer.limit())
                return
            }

            val targetRate = engine.modelSampleRate
            val framesToAdd = if (sampleRate == targetRate) {
                frameCount
            } else {
                ((frameCount * targetRate.toLong() + sampleRate - 1) / sampleRate).toInt() + 1
            }

            if (!engine.canAcceptInput(framesToAdd)) {
                backpressureCount++
                if (writeAvailableOutput(allocator, engine, sampleRate, encoding, framesToAdd) > 0) return
                if (finishExitIfDrained()) {
                    val outBytes = inputBuffer.remaining()
                    val out = allocator.allocate(outBytes)
                    out.clear(); PcmOutput.copy(inputBuffer, out)
                    inputBuffer.position(inputBuffer.limit())
                    out.position(outBytes); out.flip(); return
                }
                engine.awaitProgress(20)
                val out = allocator.allocate(0)
                out.position(0)
                out.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            PcmOutput.readToFloat(inputBuffer, inFloats, totalSamples, encoding)
            sourceFrames += frameCount
            totalProcessedFrames += frameCount
            activePathLabel = "DirectAudioSink"

            val framesModel = if (sampleRate == targetRate) {
                engine.pushInput(inFloats, frameCount)
                frameCount
            } else {
                configureResampling(sampleRate, targetRate)
                val produced = downResampler!!.resample(inFloats, frameCount, resampledInFloats)
                engine.pushInput(resampledInFloats, produced)
                produced
            }
            writeAvailableOutput(allocator, engine, sampleRate, encoding, framesModel)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in processDirect, falling back to passthrough: ${t.message}", t)
            val outBytes = inputBuffer.remaining()
            val out = allocator.allocate(outBytes)
            out.clear()
            PcmOutput.copy(inputBuffer, out)
            inputBuffer.position(inputBuffer.limit())
            out.position(outBytes)
            out.flip()
        }
    }

    private fun discardTailFramesIfSourceBudgetExhausted(engine: SingSeparationEngine) {
        if (sourceFrames > outputFramesWritten) return
        ensureCapacity(65536)
        var guard = 0
        while (engine.availableVocalFrames > 0L && guard < 256) {
            val toPop = minOf(2048L, engine.availableVocalFrames).toInt()
            val popped = engine.popAndBlend(resampledOutFloats, toPop, gainRamp.currentVocal, gainRamp.currentAccompaniment)
            if (popped <= 0) break
            guard++
        }
    }

    @Synchronized
    fun drainPendingDirect(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator,
        owner: Any? = null
    ): Boolean {
        if (!isStreamOwner(owner)) return false
        val engine = aiEngine ?: return false
        // 1.5.1.17: also drain when priming watchdog expired (host
        // stopped pulling after tail burst), not only at EOS.
        if (!isEnabled || !engine.active ||
            (!engine.isEndOfStream && !engine.shouldForcePrimingDrain())) return false
        if (channelCount != 2 || !PcmOutput.isSupportedEncoding(encoding)) return false
        if (engine.availableVocalFrames > 0L && sourceFrames <= outputFramesWritten) {
            discardTailFramesIfSourceBudgetExhausted(engine)
        }
        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(allocator, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
        } else if (engine.shouldForcePrimingDrain() ||
            (engine.isEndOfStream && engine.pendingFrames > 0L)) {
            // 1.5.1.20: EOS short tail held dry (availableVocal=0)
            // must still drain when the host pulls getOutput.
            // No separated frames yet: emit pending dry so tail plays
            // and host keeps pulling toward EOS/next track.
            writeAvailableOutput(allocator, engine, sampleRate, encoding, 2048)
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !outputResamplerDrained) {
            val tail = upResampler?.finish(outFloats) ?: 0
            outputResamplerDrained = true
            writePcmOutput(allocator, tail, encoding)
        } else 0
        return written > 0
    }

    @Synchronized
    fun processQueueInput(processorObj: Any, inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        try {
            finishExitIfDrained()
            val singActive = isEnabled
            val engine = aiEngine
            if (!singActive || engine == null || !isEngineReady) {
                if (engine?.active == true) {
                    engine.deactivate()
                    downResampler?.reset()
                    upResampler?.reset()
                }
                passThrough(processorObj, inputBuffer)
                try {
                    findField(processorObj.javaClass, "mode").setInt(processorObj, 0)
                } catch (_: Throwable) {}
                return
            }

            if (singActive && wouldRejectStream(processorObj)) {
                passThrough(processorObj, inputBuffer)
                return
            }
            val inputFormat = findField(processorObj.javaClass, "inputAudioFormat").get(processorObj)
                ?: run {
                    passThrough(processorObj, inputBuffer)
                    return
                }
            val encoding = findField(inputFormat.javaClass, "encoding").getInt(inputFormat)
            val channelCount = findField(inputFormat.javaClass, "channelCount").getInt(inputFormat)
            val sampleRate = findField(inputFormat.javaClass, "sampleRate").getInt(inputFormat)
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)

            // Strictly stereo-only safety guard: never run stereo separation on Atmos/multichannel PCM!
            if (channelCount != 2 || sampleRate !in 8000..384000 || bytesPerSample <= 0) {
                engine.deactivate()
                resetResampling()
                passThrough(processorObj, inputBuffer)
                return
            }
            val claim = claimStream(processorObj)
            prepareStreamLocked(claim, sampleRate, encoding)
            if (!isEnabled) {
                passThrough(processorObj, inputBuffer)
                return
            }
            if (!engine.active) {
                engine.activate()
                resetResampling()
                lastStreamSampleRate = sampleRate
                lastStreamEncoding = encoding
            } else if (sourceEnded || downResamplerDraining) {
                engine.reset()
                resetResampling()
                lastStreamSampleRate = sampleRate
                lastStreamEncoding = encoding
            }

            val frameCount = inputBuffer.remaining() / (channelCount * bytesPerSample)
            if (frameCount <= 0) {
                inputBuffer.position(inputBuffer.limit())
                return
            }

            val targetRate = engine.modelSampleRate
            val framesToAdd = if (sampleRate == targetRate) {
                frameCount
            } else {
                ((frameCount * targetRate.toLong() + sampleRate - 1) / sampleRate).toInt() + 1
            }

            val allocator = allocatorForHostProcessor(processorObj)
            if (!engine.canAcceptInput(framesToAdd)) {
                backpressureCount++
                if (writeAvailableOutput(allocator, engine, sampleRate, encoding, framesToAdd) > 0) return
                if (finishExitIfDrained()) { passThrough(processorObj, inputBuffer); return }
                engine.awaitProgress(20)
                val outputBuf = allocator.allocate(0)
                outputBuf.position(0)
                outputBuf.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            PcmOutput.readToFloat(inputBuffer, inFloats, totalSamples, encoding)
            sourceFrames += frameCount
            totalProcessedFrames += frameCount
            activePathLabel = "VocalsAudioProcessor"

            val framesModel = if (sampleRate == targetRate) {
                engine.pushInput(inFloats, frameCount)
                frameCount
            } else {
                configureResampling(sampleRate, targetRate)
                val produced = downResampler!!.resample(inFloats, frameCount, resampledInFloats)
                engine.pushInput(resampledInFloats, produced)
                produced
            }
            writeAvailableOutput(allocator, engine, sampleRate, encoding, framesModel)
            setProcessorVisualFields(processorObj, SingConfig.clampGain(vocalVolume), 1)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in processQueueInput, falling back to passthrough: ${t.message}", t)
            passThrough(processorObj, inputBuffer)
        }
    }

    private fun setProcessorVisualFields(processorObj: Any, level: Float, mode: Int) {
        try {
            findField(processorObj.javaClass, "level").setFloat(processorObj, level)
            findField(processorObj.javaClass, "mode").setInt(processorObj, mode)
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun reset(owner: Any? = null) {
        if (owner != null && streamOwner != null && streamOwner !== owner) {
            // A retired stream flushing must not reset the new stream's
            // pipeline; it only ends its retirement, so a later stream
            // on that sink may claim (and cleanly take over) again.
            if (owner === retiredStreamOwner) retiredStreamOwner = null
            return
        }
        val nowMs = System.currentTimeMillis()
        if (lastProcessorResetMs > 0L &&
            nowMs - lastProcessorResetMs in 0L..SingSeparationEngine.RESET_MERGE_WINDOW_MS &&
            sourceFrames == 0L
        ) {
            // Still run the engine merge check (it logs the merge);
            // skip resampler/gain churn for the duplicate.
            aiEngine?.reset()
            return
        }
        lastProcessorResetMs = nowMs
        burstBackoffUntilMs = 0L
        if (owner != null && streamOwner === owner) {
            streamOwner = null
            streamResetNeeded = false
        }
        if (owner == null) clearStreamOwnership()
        if (isExitingDrain) {
            aiEngine?.deactivate()
            toggleState = ToggleState.OFF
            clearStreamOwnership()
            resetResampling()
            val volumes = volumeSnapshot.get()
            gainRamp.snap(
                SingStemMixer.perceptualGain(volumes.vocalGain),
                SingStemMixer.perceptualGain(volumes.accompanimentGain)
            )
            return
        }
        aiEngine?.reset()
        resetResampling()
        Arrays.fill(inFloats, 0.0f)
        Arrays.fill(outFloats, 0.0f)
        Arrays.fill(resampledInFloats, 0.0f)
        Arrays.fill(resampledOutFloats, 0.0f)
        val volumes = volumeSnapshot.get()
        gainRamp.snap(
            SingStemMixer.perceptualGain(volumes.vocalGain),
            SingStemMixer.perceptualGain(volumes.accompanimentGain)
        )
        aiEngine?.vocalGainHint = gainRamp.currentVocal
        aiEngine?.accompanimentGainHint = gainRamp.currentAccompaniment
    }

    @Synchronized
    fun onEndOfStream(owner: Any? = null) {
        if (owner != null && streamOwner != null && streamOwner !== owner) {
            // Retired EOS does not end retirement: late final buffers
            // from that sink must not take the engine back. Its flush
            // (next stream on that sink) ends retirement instead.
            return
        }
        if (sourceEnded) return
        sourceEnded = true
        val engine = aiEngine
        if (isEnabled && engine?.active == true && currentSampleRate != engine.modelSampleRate) {
            val tail = downResampler?.finish(resampledInFloats) ?: 0
            downResamplerDraining = true
            if (tail > 0) engine.pushInput(resampledInFloats, tail)
        }
        engine?.onEndOfStream()
    }

    @Synchronized
    fun isEnded(owner: Any? = null): Boolean {
        // A retired stream already passed through dry; it is ended as
        // far as its sink is concerned and must not wait on the engine.
        if (owner != null && streamOwner != null && streamOwner !== owner) return true
        val engine = aiEngine ?: return true
        if (!isEnabled || !engine.active) return true
        return engine.isEnded() && (upResampler == null || outputResamplerDrained)
    }

    fun maybeBurstDecode(rendererObj: Any) {
        val engine = aiEngine ?: return
        if (!isEnabled || !engine.needsBurst) return
        // Repriming bursts like priming (output withheld, sink unblocked):
        // full iteration budget, no primed-state backoff.
        val primed = engine.isPrimed && !engine.isRepriming
        val now = if (primed) System.currentTimeMillis() else 0L
        if (primed && now < burstBackoffUntilMs) return

        val cls = rendererObj.javaClass
        if (cachedBurstClass !== cls) {
            cachedConsumeOut = try { findMethod(cls, "consumeDecoderOutputBuffers") } catch (_: Throwable) { null }
            cachedConsumeIn = try { findMethod(cls, "consumeFromInputStream") } catch (_: Throwable) { null }
            cachedBurstClass = cls
        }
        val consumeOut = cachedConsumeOut ?: return
        val consumeIn = cachedConsumeIn ?: return

        try {
            val maxIter = if (primed) 8 else 64
            var burst = 0
            var stalled = false
            while (burst < maxIter && engine.needsBurst) {
                val before = engine.totalInputFrames
                val hasOut = consumeOut.invoke(rendererObj) as? Boolean ?: false
                if (engine.isEndOfStream) break
                consumeIn.invoke(rendererObj)
                val after = engine.totalInputFrames
                burst++
                if (!hasOut || after <= before) {
                    stalled = true
                    break
                }
            }
            if (primed && stalled) {
                burstBackoffUntilMs = System.currentTimeMillis() + 250L
            }
            if (!primed) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastBurstLogMs >= 100L) {
                    lastBurstLogMs = nowMs
                    runCatching {
                        com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing(
                            "Sing ${if (engine.isRepriming) "reprime" else "priming"} burst iter=$burst stalled=$stalled inWrite=${engine.totalInputFrames} cushionMs=$bufferedCushionMs t=$nowMs"
                        )
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun drainPendingOutput(processorObj: Any): ByteBuffer? {
        if (!isStreamOwner(processorObj)) return null
        val engine = aiEngine ?: return null
        if (!isEnabled || !engine.active ||
            (!engine.isEndOfStream && !engine.shouldForcePrimingDrain())) return null
        val inputFormat = try {
            findField(processorObj.javaClass, "inputAudioFormat").get(processorObj) ?: return null
        } catch (_: Throwable) {
            return null
        }
        val channelCount = findField(inputFormat.javaClass, "channelCount").getInt(inputFormat)
        val sampleRate = findField(inputFormat.javaClass, "sampleRate").getInt(inputFormat)
        val encoding = findField(inputFormat.javaClass, "encoding").getInt(inputFormat)
        if (channelCount != 2) return null

        val allocator = allocatorForHostProcessor(processorObj)
        if (engine.availableVocalFrames > 0L && sourceFrames <= outputFramesWritten) {
            discardTailFramesIfSourceBudgetExhausted(engine)
        }
        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(allocator, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
        } else if (engine.shouldForcePrimingDrain() ||
            (engine.isEndOfStream && engine.pendingFrames > 0L)) {
            // 1.5.1.20: EOS short tail held dry (availableVocal=0)
            // must still drain when the host pulls getOutput.
            writeAvailableOutput(allocator, engine, sampleRate, encoding, 2048)
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !outputResamplerDrained) {
            val tail = upResampler?.finish(outFloats) ?: 0
            outputResamplerDrained = true
            writePcmOutput(allocator, tail, encoding)
        } else 0
        return if (written > 0) {
            try {
                findField(processorObj.javaClass, "outputBuffer").get(processorObj) as? ByteBuffer
            } catch (_: Throwable) {
                null
            }
        } else null
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        aiEngine?.release()
        aiEngine = null
        resetResampling()
    }
}
