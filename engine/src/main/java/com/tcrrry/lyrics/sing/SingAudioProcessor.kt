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

    @Volatile var vocalVolume: Float = SingConfig.DEFAULT_VOCAL_VOLUME
        set(value) {
            field = value
            aiEngine?.vocalGainHint = SingStemMixer.perceptualGain(value)
        }
    @Volatile var accompanimentVolume: Float = SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME
        set(value) {
            field = value
            aiEngine?.accompanimentGainHint = SingStemMixer.perceptualGain(value)
        }
    @Volatile var smoothRamp: Boolean = true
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

    @Volatile private var exitRequested = false
    @Volatile private var exiting = false
    @Volatile var onStalled: (() -> Unit)? = null

    @Synchronized fun stopAfterDrain() {
        if (isEnabled && aiEngine?.active == true && sourceFrames > outputFramesWritten) {
            exitRequested = true
        } else isEnabled = false
    }

    // Called only from existing PCM callbacks. Never block the UI waiting for inference.
    private fun prepareExit(engine: SingSeparationEngine) {
        if (exiting || !isEnabled || !engine.active) return
        if (!exitRequested && !engine.inferenceExpired()) return
        val timedOut = !exitRequested
        onEndOfStream()
        engine.startExit()
        exiting = true
        exitRequested = false
        if (timedOut) onStalled?.invoke()
    }

    private fun drainBeforeInput(engine:SingSeparationEngine,rate:Int,encoding:Int,allocator:OutputBufferAllocator):Boolean {
        prepareExit(engine)
        if (!exiting) return false
        if (drainPendingDirect(rate,2,encoding,allocator)) return true
        isEnded() // completes the transition to bypass once the resampler has drained
        allocator.allocate(0).apply { clear(); flip() }
        return true
    }

    @Volatile
    @set:Synchronized
    var isEnabled: Boolean = false
        set(value) {
            val was = field
            if (value && exiting) {
                aiEngine?.deactivate()
                resetResampling()
            }
            exitRequested = false
            exiting = false
            field = value
            if (value && !was) {
                burstBackoffUntilMs = 0L
                backpressureCount = 0L
            } else if (!value && was) {
                burstBackoffUntilMs = 0L
                aiEngine?.deactivate()
                downResampler?.reset()
                upResampler?.reset()
            }
        }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    val isPriming: Boolean
        get() = isEnabled && aiEngine?.let { it.active && !it.isPrimed && !it.isEndOfStream } == true

    val isEndOfStream: Boolean
        get() = aiEngine?.isEndOfStream == true

    @Volatile
    private var aiEngine: SingSeparationEngine? = null

    @Volatile
    private var released = false

    private var smoothedVocal: Float = SingStemMixer.perceptualGain(SingConfig.DEFAULT_VOCAL_VOLUME)
    private var smoothedAccompaniment: Float = SingStemMixer.perceptualGain(SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME)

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
        val status = "$base · 实际 ${engine.qualityStatus} · ${engine.purityMode.label}"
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
            effectiveQualityLabel = engine.qualityStatus,
            purityLabel = engine.purityMode.label,
            pathLabel = activePathLabel,
            providerShort = activeProviderShort,
            lastError = engine.lastWorkerError,
            rawChannelCount = lastConfiguredChannelCount,
        )
    }

    @Volatile private var cachedBurstClass: Class<*>? = null
    @Volatile private var cachedConsumeOut: Method? = null
    @Volatile private var cachedConsumeIn: Method? = null
    @Volatile private var burstBackoffUntilMs: Long = 0L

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
        get() = isEnabled && (aiEngine?.needsBurst == true)

    @Synchronized
    fun attachBackend(backend: InferenceBackend) {
        attachBackendInternal(backend, dspBridge = null)
    }

    @Synchronized
    @JvmName("attachBackendForTest")
    internal fun attachBackendForTest(backend: InferenceBackend, dspBridge: SingDspBridge) {
        attachBackendInternal(backend, dspBridge = dspBridge)
    }

    private fun attachBackendInternal(backend: InferenceBackend, dspBridge: SingDspBridge?) {
        if (released) return
        val existing = aiEngine
        if (existing != null && existing.usesBackend(backend)) {
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            existing.qualityMode = qualityMode
            existing.purityMode = purityMode
            existing.vocalGainHint = SingStemMixer.perceptualGain(vocalVolume)
            existing.accompanimentGainHint = SingStemMixer.perceptualGain(accompanimentVolume)
            existing.onClockResyncNeeded = onClockResyncNeeded
            isEngineReady = true
            return
        }
        isEngineReady = false
        if (existing == null) {
            val created = if (dspBridge != null) {
                SingSeparationEngine(backend, dspBridge, LongSupplier { System.currentTimeMillis() })
            } else {
                SingSeparationEngine(backend)
            }
            created.preserveSide = preserveSide
            created.ecoMode = ecoMode
            created.qualityMode = qualityMode
            created.purityMode = purityMode
            created.vocalGainHint = SingStemMixer.perceptualGain(vocalVolume)
            created.accompanimentGainHint = SingStemMixer.perceptualGain(accompanimentVolume)
            created.onClockResyncNeeded = onClockResyncNeeded
            aiEngine = created
        } else {
            existing.updateBackend(backend)
            existing.preserveSide = preserveSide
            existing.ecoMode = ecoMode
            existing.qualityMode = qualityMode
            existing.purityMode = purityMode
            existing.vocalGainHint = SingStemMixer.perceptualGain(vocalVolume)
            existing.accompanimentGainHint = SingStemMixer.perceptualGain(accompanimentVolume)
            existing.onClockResyncNeeded = onClockResyncNeeded
        }
        resetResampling()
        isEngineReady = true
    }

    @Synchronized
    fun detachBackend() {
        isEngineReady = false
        isEnabled = false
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
        val outputCapacity = ((framesModel * sampleRate.toLong() + targetRate - 1) / targetRate + 2).toInt()
        ensureCapacity(maxOf(65536, maxOf(framesModel, outputCapacity) * 2))

        val targetV = SingStemMixer.perceptualGain(vocalVolume)
        val targetA = SingStemMixer.perceptualGain(accompanimentVolume)
        val startV: Float
        val endV: Float
        val startA: Float
        val endA: Float
        if (smoothRamp) {
            // Larger fader jumps take a little longer; small adjustments retain the original response.
            val delta = maxOf(kotlin.math.abs(targetV-smoothedVocal),kotlin.math.abs(targetA-smoothedAccompaniment))
            val tau = SingStemMixer.DEFAULT_GAIN_RAMP_TAU_SEC + .045f * ((delta-.15f)/.85f).coerceIn(0f,1f)
            val alpha = SingStemMixer.smoothingAlpha(framesModel, targetRate, tau)
            startV = smoothedVocal
            endV = startV + alpha * (targetV - startV)
            startA = smoothedAccompaniment
            endA = startA + alpha * (targetA - startA)
        } else {
            startV = targetV
            endV = targetV
            startA = targetA
            endA = targetA
        }

        val popped: Int
        val produced = if (sampleRate == targetRate) {
            popped = engine.popAndBlend(outFloats, framesModel, startV, endV, startA, endA)
            popped
        } else {
            configureResampling(sampleRate, targetRate)
            popped = engine.popAndBlend(resampledOutFloats, framesModel, startV, endV, startA, endA)
            if (popped > 0) upResampler!!.resample(resampledOutFloats, popped, outFloats) else 0
        }
        if (popped > 0) {
            if (!smoothRamp) {
                smoothedVocal = targetV
                smoothedAccompaniment = targetA
            } else {
                val frac = (popped.toFloat() / framesModel.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                val nextV = if (popped >= framesModel) endV else startV + (endV - startV) * frac
                val nextA = if (popped >= framesModel) endA else startA + (endA - startA) * frac
                smoothedVocal = if (kotlin.math.abs(targetV - nextV) < 1e-5f) targetV else nextV
                smoothedAccompaniment = if (kotlin.math.abs(targetA - nextA) < 1e-5f) targetA else nextA
            }
        }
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
    @Synchronized
    fun processDirect(
        inputBuffer: ByteBuffer,
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator
    ) {
        if (!inputBuffer.hasRemaining()) return
        try {
            val singActive = isEnabled
            val engine = aiEngine
            val bytesPerSample = PcmOutput.bytesPerSample(encoding)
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
            if (drainBeforeInput(engine, sampleRate, encoding, allocator)) return
            if (!engine.active) {
                engine.activate()
                resetResampling()
            } else if (sourceEnded || downResamplerDraining) {
                engine.reset()
                resetResampling()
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
            val popped = engine.popAndBlend(resampledOutFloats, toPop, smoothedVocal, smoothedAccompaniment)
            if (popped <= 0) break
            guard++
        }
    }

    @Synchronized
    fun drainPendingDirect(
        sampleRate: Int,
        channelCount: Int,
        encoding: Int,
        allocator: OutputBufferAllocator
    ): Boolean {
        val engine = aiEngine ?: return false
        prepareExit(engine)
        if (!isEnabled || !engine.active || !engine.isEndOfStream) return false
        if (channelCount != 2 || !PcmOutput.isSupportedEncoding(encoding)) return false
        if (engine.availableVocalFrames > 0L && sourceFrames <= outputFramesWritten) {
            discardTailFramesIfSourceBudgetExhausted(engine)
        }
        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(allocator, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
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
            if ((exitRequested || exiting || engine.inferenceExpired()) &&
                drainBeforeInput(engine,sampleRate,encoding,allocatorForHostProcessor(processorObj))) return
            if (!engine.active) {
                engine.activate()
                resetResampling()
            } else if (sourceEnded || downResamplerDraining) {
                engine.reset()
                resetResampling()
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
    fun reset() {
        if (exitRequested || exiting) isEnabled = false
        burstBackoffUntilMs = 0L
        aiEngine?.reset()
        resetResampling()
        Arrays.fill(inFloats, 0.0f)
        Arrays.fill(outFloats, 0.0f)
        Arrays.fill(resampledInFloats, 0.0f)
        Arrays.fill(resampledOutFloats, 0.0f)
        smoothedVocal = SingStemMixer.perceptualGain(vocalVolume)
        smoothedAccompaniment = SingStemMixer.perceptualGain(accompanimentVolume)
    }

    @Synchronized
    fun onEndOfStream() {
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
    fun isEnded(): Boolean {
        val engine = aiEngine ?: return true
        if (!isEnabled || !engine.active) return true
        prepareExit(engine)
        val done = engine.isEnded() && (upResampler == null || outputResamplerDrained)
        if (done && exiting) isEnabled = false
        return done
    }

    fun maybeBurstDecode(rendererObj: Any) {
        val engine = aiEngine ?: return
        if (!isEnabled || !engine.needsBurst) return
        val primed = engine.isPrimed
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
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun drainPendingOutput(processorObj: Any): ByteBuffer? {
        val engine = aiEngine ?: return null
        prepareExit(engine)
        if (!isEnabled || !engine.active || !engine.isEndOfStream) return null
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
