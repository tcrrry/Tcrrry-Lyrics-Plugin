/*
 * ONNX Runtime / QNN HTP / MNN / Native Vi-NNet backend orchestration ported from
 * Sing for Android (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Adapted for AM++ AudioEnhancer v1.2 runtime ABI with explicit NPU->GPU/NNAPI->CPU fallback (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.annotation.SuppressLint
import android.util.Half
import android.util.Log
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.backend.InferenceBackend
import org.francasio.sing.audio.backend.MnnInferenceBackend
import org.francasio.sing.audio.backend.NativeInferenceBackend
import org.francasio.sing.audio.backend.SingModelSpec
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.EnumSet

/**
 * Pure-JVM deterministic planner for backend execution provider fallback order.
 */
object SingBackendPlanner {
    enum class ProviderAttempt(val label: String) {
        NATIVE_VINET("Native Vi-NNet (NEON)"),
        MNN_AUTO("MNN Auto (GPU/CPU)"),
        MNN_NPU("MNN NPU"),
        MNN_GPU("MNN GPU (OpenCL/Vulkan)"),
        MNN_NNAPI("MNN NNAPI"),
        MNN_CPU("MNN CPU"),
        QNN_HTP_STRICT("QNN HTP (NPU Strict)"),
        QNN_HTP_PARTITIONED("QNN HTP (NPU Partitioned)"),
        ORT_NNAPI("ONNX NNAPI"),
        ORT_XNNPACK("ONNX CPU (XNNPACK)"),
        ORT_CPU("ONNX CPU (Default)")
    }

    @JvmStatic
    @JvmOverloads
    fun planFallbackChain(
        target: SingConfig.HardwareTarget,
        version: SingModelVersion,
        profile: SingDeviceProfile,
        isHeavyModel: Boolean = false
    ): List<ProviderAttempt> {
        if (version.isVinet) {
            return listOf(ProviderAttempt.NATIVE_VINET)
        }
        if (version.isMnn) {
            if (profile.isEmulatedOrTranslated) {
                return listOf(ProviderAttempt.MNN_CPU)
            }
            return when (target) {
                SingConfig.HardwareTarget.NPU -> if (profile.supportsMediaTekApu) {
                    listOf(
                        ProviderAttempt.MNN_NNAPI,
                        ProviderAttempt.MNN_GPU,
                        ProviderAttempt.MNN_CPU
                    )
                } else {
                    listOf(
                        ProviderAttempt.MNN_NPU,
                        ProviderAttempt.MNN_GPU,
                        ProviderAttempt.MNN_CPU
                    )
                }
                SingConfig.HardwareTarget.GPU -> listOf(
                    ProviderAttempt.MNN_GPU,
                    ProviderAttempt.MNN_CPU
                )
                SingConfig.HardwareTarget.NNAPI -> listOf(
                    ProviderAttempt.MNN_NNAPI,
                    ProviderAttempt.MNN_GPU,
                    ProviderAttempt.MNN_CPU
                )
                SingConfig.HardwareTarget.CPU -> listOf(ProviderAttempt.MNN_CPU)
                SingConfig.HardwareTarget.AUTO -> when {
                    version.precision.equals("int8", ignoreCase = true) -> listOf(
                        ProviderAttempt.MNN_CPU,
                        ProviderAttempt.MNN_GPU
                    )
                    isHeavyModel && profile.isAllBigCore && !profile.supportsQnnHtp -> listOf(
                        ProviderAttempt.MNN_CPU,
                        ProviderAttempt.MNN_GPU
                    )
                    !profile.supportsQnnHtp -> listOf(
                        ProviderAttempt.MNN_GPU,
                        ProviderAttempt.MNN_AUTO,
                        ProviderAttempt.MNN_CPU
                    )
                    else -> listOf(
                        ProviderAttempt.MNN_AUTO,
                        ProviderAttempt.MNN_GPU,
                        ProviderAttempt.MNN_CPU
                    )
                }
            }
        }

        // ONNX model: build safe hardware-to-CPU fallback chain.
        val isFp32 = version.precision.equals("fp32", ignoreCase = true)
        if (profile.isEmulatedOrTranslated) {
            return if (isFp32) {
                listOf(ProviderAttempt.ORT_XNNPACK, ProviderAttempt.ORT_CPU)
            } else {
                listOf(ProviderAttempt.ORT_CPU)
            }
        }
        val allowQnn = profile.supportsQnnHtp && (
            target == SingConfig.HardwareTarget.AUTO || target == SingConfig.HardwareTarget.NPU
        )
        val chain = ArrayList<ProviderAttempt>()
        if (allowQnn) {
            chain.add(ProviderAttempt.QNN_HTP_STRICT)
            chain.add(ProviderAttempt.QNN_HTP_PARTITIONED)
        }
        if (target == SingConfig.HardwareTarget.NNAPI ||
            target == SingConfig.HardwareTarget.AUTO ||
            target == SingConfig.HardwareTarget.NPU ||
            target == SingConfig.HardwareTarget.GPU
        ) {
            chain.add(ProviderAttempt.ORT_NNAPI)
        }
        if (isFp32) {
            chain.add(ProviderAttempt.ORT_XNNPACK)
        }
        chain.add(ProviderAttempt.ORT_CPU)
        return chain.distinct()
    }
}

/**
 * ONNX Runtime inference backend supporting STFT (MDX-Net / Kim Inst), VR 3-band,
 * and Time-Domain models with both FP16 and FP32 tensor IO.
 */
@SuppressLint("HalfFloat")
class SingOnnxBackend(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    override val providerName: String,
    override val shortProviderName: String,
    override val modelSpec: SingModelSpec
) : InferenceBackend {

    companion object {
        private const val TAG = "AM++_Sing_ONNX"
    }

    override val numBins: Int = if (modelSpec.isTimeDomain) {
        modelSpec.numBins
    } else {
        val inInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
        val inShape = inInfo?.shape
        if (inShape != null && inShape.size >= 4 && inShape[2] > 0) {
            inShape[2].toInt()
        } else {
            modelSpec.numBins
        }
    }

    private val isInputFp16: Boolean = run {
        val inInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
        inInfo?.type == OnnxJavaType.FLOAT16
    }
    private val isOutputFp16: Boolean = run {
        val outInfo = session.outputInfo.values.firstOrNull()?.info as? TensorInfo
        outInfo?.type == OnnxJavaType.FLOAT16
    }

    private val isVr = modelSpec.isVrModel
    private val stftChannels = if (isVr) 2 else 4
    private val stftFrames = if (isVr) 512 else StftEngine.N_FRAMES
    private val vrNumBins = if (isVr && numBins <= 0) 769 else numBins
    private val floatCount = stftChannels * vrNumBins * stftFrames
    private val stftShape = longArrayOf(1L, stftChannels.toLong(), vrNumBins.toLong(), stftFrames.toLong())
    private val stftShortBufferIn: ShortBuffer? = if (!modelSpec.isTimeDomain && isInputFp16) {
        ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
    } else null

    // Optional time-domain ONNX state management
    private val inputNames: List<String>
    private val outputNames: List<String>
    private val isAudioInFp16: Boolean
    private val isAudioOutFp16: Boolean
    private val audioShape = longArrayOf(2L, 1L, 1L, modelSpec.blockSize.coerceAtLeast(1).toLong())
    private val inAudioFloatBuffer: FloatBuffer?
    private val inAudioShortBuffer: ShortBuffer?
    private val numStates: Int
    private val stateBuffersA: Array<Buffer>?
    private val stateBuffersB: Array<Buffer>?
    private val stateTensorsA: Array<OnnxTensor>?
    private val stateTensorsB: Array<OnnxTensor>?
    private var pingPong = 0

    init {
        if (modelSpec.isTimeDomain) {
            val audioInName = session.inputNames.find { it == "audio" || !it.contains("in_state") }
                ?: session.inputNames.first()
            val audioOutName = session.outputNames.find { it == "audio_out" || !it.contains("out_state") }
                ?: session.outputNames.first()
            val stateInNames = session.inputNames.filter { it != audioInName && it.contains("in_state") }.sorted()
            val stateOutNames = stateInNames.map { it.replace("__in_state", "__out_state") }
            val mainInFloats = 2 * modelSpec.blockSize.coerceAtLeast(1)

            inputNames = listOf(audioInName) + stateInNames
            outputNames = listOf(audioOutName) + stateOutNames
            isAudioInFp16 = (session.inputInfo[audioInName]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16
            isAudioOutFp16 = (session.outputInfo[audioOutName]?.info as? TensorInfo)?.type == OnnxJavaType.FLOAT16

            if (isAudioInFp16) {
                inAudioShortBuffer = ByteBuffer.allocateDirect(mainInFloats * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                inAudioFloatBuffer = null
            } else {
                inAudioFloatBuffer = ByteBuffer.allocateDirect(mainInFloats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                inAudioShortBuffer = null
            }

            numStates = stateInNames.size
            if (numStates > 0) {
                val shapes = Array(numStates) { i ->
                    (session.inputInfo[stateInNames[i]]?.info as? TensorInfo)?.shape ?: longArrayOf()
                }
                val types = Array(numStates) { i ->
                    (session.inputInfo[stateInNames[i]]?.info as? TensorInfo)?.type ?: OnnxJavaType.FLOAT16
                }
                fun allocBuffers(): Array<Buffer> = Array(numStates) { i ->
                    val elems = shapes[i].fold(1L) { acc, d -> acc * if (d > 0) d else 1L }.toInt()
                    val bytes = elems * if (types[i] == OnnxJavaType.FLOAT16) 2 else 4
                    val bb = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
                    if (types[i] == OnnxJavaType.FLOAT16) bb.asShortBuffer() else bb.asFloatBuffer()
                }
                fun allocTensors(bufs: Array<Buffer>): Array<OnnxTensor> = Array(numStates) { i ->
                    when (val b = bufs[i]) {
                        is ShortBuffer -> OnnxTensor.createTensor(env, b, shapes[i], OnnxJavaType.FLOAT16)
                        is FloatBuffer -> OnnxTensor.createTensor(env, b, shapes[i])
                        else -> error("Unsupported state buffer type")
                    }
                }
                stateBuffersA = allocBuffers()
                stateBuffersB = allocBuffers()
                stateTensorsA = allocTensors(stateBuffersA)
                stateTensorsB = allocTensors(stateBuffersB)
            } else {
                stateBuffersA = null
                stateBuffersB = null
                stateTensorsA = null
                stateTensorsB = null
            }
        } else {
            inputNames = emptyList()
            outputNames = emptyList()
            isAudioInFp16 = false
            isAudioOutFp16 = false
            inAudioFloatBuffer = null
            inAudioShortBuffer = null
            numStates = 0
            stateBuffersA = null
            stateBuffersB = null
            stateTensorsA = null
            stateTensorsB = null
        }
    }

    override fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        val inputName = session.inputNames.firstOrNull() ?: "input"
        val inputTensor = if (isInputFp16) {
            val sb = stftShortBufferIn
                ?: ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            sb.rewind()
            for (i in 0 until floatCount) {
                sb.put(i, Half.toHalf(stftInput[i]))
            }
            sb.rewind()
            OnnxTensor.createTensor(env, sb, stftShape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(stftInput, 0, floatCount), stftShape)
        }

        try {
            val result = session.run(mapOf(inputName to inputTensor))
            try {
                val outputTensor = result.get(0) as OnnxTensor
                val outCount = if (isVr) {
                    val roiFrames = (stftFrames - 256).coerceAtLeast(256)
                    2 * vrNumBins * roiFrames
                } else {
                    floatCount
                }
                if (isOutputFp16) {
                    val sb = outputTensor.shortBuffer
                    sb.rewind()
                    for (i in 0 until outCount) {
                        vocalOutput[i] = Half.toFloat(sb.get(i))
                    }
                } else {
                    val fb = outputTensor.floatBuffer
                    fb.rewind()
                    fb.get(vocalOutput, 0, outCount)
                }
            } finally {
                result.close()
            }
        } finally {
            inputTensor.close()
        }
    }

    override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        val blockSize = modelSpec.blockSize
        val toCopy = minOf(frameCount, blockSize)
        val audioTensor = if (isAudioInFp16) {
            val sb = inAudioShortBuffer ?: error("Missing FP16 audio buffer")
            sb.rewind()
            for (i in 0 until toCopy) {
                sb.put(i, Half.toHalf(inPcm[i * 2]))
                sb.put(blockSize + i, Half.toHalf(inPcm[i * 2 + 1]))
            }
            for (i in toCopy until blockSize) {
                sb.put(i, 0.toShort())
                sb.put(blockSize + i, 0.toShort())
            }
            sb.rewind()
            OnnxTensor.createTensor(env, sb, audioShape, OnnxJavaType.FLOAT16)
        } else {
            val fb = inAudioFloatBuffer ?: error("Missing FP32 audio buffer")
            fb.rewind()
            for (i in 0 until toCopy) {
                fb.put(i, inPcm[i * 2])
                fb.put(blockSize + i, inPcm[i * 2 + 1])
            }
            for (i in toCopy until blockSize) {
                fb.put(i, 0.0f)
                fb.put(blockSize + i, 0.0f)
            }
            fb.rewind()
            OnnxTensor.createTensor(env, fb, audioShape)
        }

        val inTensors = if (pingPong == 0) stateTensorsA else stateTensorsB
        val outBuffers = if (pingPong == 0) stateBuffersB else stateBuffersA
        val inputMap = HashMap<String, OnnxTensor>(1 + numStates)
        inputMap[inputNames[0]] = audioTensor
        if (numStates > 0 && inTensors != null) {
            for (i in 0 until numStates) inputMap[inputNames[i + 1]] = inTensors[i]
        }

        try {
            val result = session.run(inputMap)
            try {
                val outOpt = result.get(outputNames[0])
                val outTensor = (if (outOpt.isPresent) outOpt.get() else result.get(0)) as OnnxTensor
                if (isAudioOutFp16) {
                    val sb = outTensor.shortBuffer
                    sb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = Half.toFloat(sb.get(i))
                        outPcm[i * 2 + 1] = Half.toFloat(sb.get(blockSize + i))
                    }
                } else {
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = fb.get(i)
                        outPcm[i * 2 + 1] = fb.get(blockSize + i)
                    }
                }
                if (numStates > 0 && outBuffers != null) {
                    for (i in 0 until numStates) {
                        val opt = result.get(outputNames[i + 1])
                        val st = (if (opt.isPresent) opt.get() else result.get(i + 1)) as OnnxTensor
                        when (val dst = outBuffers[i]) {
                            is ShortBuffer -> {
                                dst.clear()
                                val src = st.shortBuffer
                                src.rewind()
                                dst.put(src)
                                dst.rewind()
                            }
                            is FloatBuffer -> {
                                dst.clear()
                                val src = st.floatBuffer
                                src.rewind()
                                dst.put(src)
                                dst.rewind()
                            }
                        }
                    }
                    pingPong = 1 - pingPong
                }
            } finally {
                result.close()
            }
        } finally {
            audioTensor.close()
        }
    }

    override fun resetStates() {
        if (numStates > 0 && stateBuffersA != null && stateBuffersB != null) {
            for (bufs in listOf(stateBuffersA, stateBuffersB)) {
                for (b in bufs) {
                    when (b) {
                        is ShortBuffer -> {
                            b.clear()
                            while (b.hasRemaining()) b.put(0.toShort())
                            b.rewind()
                        }
                        is FloatBuffer -> {
                            b.clear()
                            while (b.hasRemaining()) b.put(0.0f)
                            b.rewind()
                        }
                    }
                }
            }
            pingPong = 0
        }
    }

    override fun close() {
        stateTensorsA?.forEach { try { it.close() } catch (_: Throwable) {} }
        stateTensorsB?.forEach { try { it.close() } catch (_: Throwable) {} }
        try {
            session.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing ORT session: ${t.message}")
        }
    }
}

/**
 * Instantiates the best available [InferenceBackend] following [SingBackendPlanner.planFallbackChain].
 */
class SingBackendFactory(
    private val runtimeManager: SingRuntimeManager,
    private val profile: SingDeviceProfile
) {
    companion object {
        private const val TAG = "AM++_Sing_Factory"
    }

    @Volatile
    private var sharedOrtEnv: OrtEnvironment? = null

    @Synchronized
    fun createBackend(
        modelEntry: SingModelEntry,
        version: SingModelVersion,
        modelFile: File,
        config: SingConfig
    ): InferenceBackend {
        val spec = modelEntry.toModelSpec(version)
        val plan = SingBackendPlanner.planFallbackChain(
            target = config.hardwareTarget,
            version = version,
            profile = profile,
            isHeavyModel = modelEntry.numBins >= 3072
        )
        val threads = SingConfig.clampThreads(config.cpuThreads)

        // Ensure required native runtime libraries are present and loaded.
        if (version.isOnnx) {
            val wantQnn = plan.any {
                it == SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT ||
                    it == SingBackendPlanner.ProviderAttempt.QNN_HTP_PARTITIONED
            }
            runtimeManager.ensureOnnxReady(requireQnn = wantQnn)
        } else {
            runtimeManager.ensureDspReady()
        }

        val errors = ArrayList<String>()
        for (i in plan.indices) {
            val attempt = plan[i]
            try {
                val created = when (attempt) {
                    SingBackendPlanner.ProviderAttempt.NATIVE_VINET ->
                        NativeInferenceBackend(modelFile, threads, spec)

                    SingBackendPlanner.ProviderAttempt.MNN_AUTO ->
                        MnnInferenceBackend(modelFile, threads, "AUTO", spec, MnnInferenceBackend.BACKEND_AUTO, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_NPU ->
                        MnnInferenceBackend(modelFile, threads, "NPU", spec, MnnInferenceBackend.BACKEND_NPU, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_GPU ->
                        MnnInferenceBackend(modelFile, threads, "GPU", spec, MnnInferenceBackend.BACKEND_GPU, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_NNAPI ->
                        MnnInferenceBackend(modelFile, threads, "NNAPI", spec, MnnInferenceBackend.BACKEND_NNAPI, config.mnnLowPrecision)
                    SingBackendPlanner.ProviderAttempt.MNN_CPU ->
                        MnnInferenceBackend(modelFile, threads, "CPU", spec, MnnInferenceBackend.BACKEND_CPU, false)

                    SingBackendPlanner.ProviderAttempt.QNN_HTP_STRICT ->
                        createOnnxQnnBackend(modelFile, spec, threads, strict = true)
                    SingBackendPlanner.ProviderAttempt.QNN_HTP_PARTITIONED ->
                        createOnnxQnnBackend(modelFile, spec, threads, strict = false)
                    SingBackendPlanner.ProviderAttempt.ORT_NNAPI ->
                        createOnnxNnapiBackend(modelFile, spec, threads)
                    SingBackendPlanner.ProviderAttempt.ORT_XNNPACK ->
                        createOnnxXnnpackBackend(modelFile, spec, threads)
                    SingBackendPlanner.ProviderAttempt.ORT_CPU ->
                        createOnnxCpuBackend(modelFile, spec, threads)
                }
                val hasLaterGpu = (i + 1 until plan.size).any {
                    plan[it] == SingBackendPlanner.ProviderAttempt.MNN_GPU
                }
                if (created is MnnInferenceBackend &&
                    (attempt == SingBackendPlanner.ProviderAttempt.MNN_NPU ||
                        attempt == SingBackendPlanner.ProviderAttempt.MNN_NNAPI) &&
                    !created.isHardwareAccelerated &&
                    hasLaterGpu
                ) {
                    Log.w(TAG, "${attempt.label} fell back silently to CPU; trying MNN GPU instead")
                    try { created.close() } catch (_: Throwable) {}
                    errors.add("${attempt.label}: 回退到了 CPU")
                    continue
                }
                return created
            } catch (t: Throwable) {
                val msg = "${attempt.label}: ${t.javaClass.simpleName}: ${t.message}"
                errors.add(msg)
                Log.w(TAG, "Backend attempt failed -> fallback ($msg)")
            }
        }
        throw IllegalStateException("所有推理后端均初始化失败: ${errors.joinToString(" | ")}")
    }

    data class SingBackendBenchmarkResult(
        val providerLabel: String,
        val target: SingConfig.HardwareTarget,
        val avgMs: Long,
        val realtimeFactor: Double,
        val recommendedQualityMode: String,
        val error: String = ""
    )

    fun benchmarkBackends(
        modelEntry: SingModelEntry,
        version: SingModelVersion,
        modelFile: File,
        config: SingConfig
    ): List<SingBackendBenchmarkResult> {
        val candidates: List<Pair<String, SingConfig.HardwareTarget>> = when {
            version.isVinet -> listOf("Native Vi-NNet" to SingConfig.HardwareTarget.CPU)
            version.isMnn && version.precision.equals("int8", ignoreCase = true) -> listOf(
                "MNN CPU" to SingConfig.HardwareTarget.CPU,
                "MNN GPU (OpenCL/Vulkan)" to SingConfig.HardwareTarget.GPU
            )
            version.isMnn -> listOf(
                "MNN GPU (OpenCL/Vulkan)" to SingConfig.HardwareTarget.GPU,
                "MNN NNAPI" to SingConfig.HardwareTarget.NNAPI,
                "MNN CPU" to SingConfig.HardwareTarget.CPU
            )
            profile.supportsQnnHtp -> listOf(
                "QNN HTP NPU" to SingConfig.HardwareTarget.NPU,
                "ONNX NNAPI" to SingConfig.HardwareTarget.NNAPI,
                "ONNX CPU" to SingConfig.HardwareTarget.CPU
            )
            else -> listOf(
                "ONNX NNAPI" to SingConfig.HardwareTarget.NNAPI,
                "ONNX CPU" to SingConfig.HardwareTarget.CPU
            )
        }

        val spec = modelEntry.toModelSpec(version)
        val threads = SingConfig.clampThreads(config.cpuThreads)
        val chunkAudioSec = when {
            spec.isTimeDomain -> spec.blockSize.coerceAtLeast(1).toDouble() / spec.sampleRate.coerceAtLeast(1)
            spec.isVrModel -> (256.0 * 512.0) / spec.sampleRate.coerceAtLeast(1)
            else -> StftEngine.TOTAL_SAMPLES.toDouble() / spec.sampleRate.coerceAtLeast(1)
        }

        if (version.isOnnx) {
            val wantQnn = profile.supportsQnnHtp
            runtimeManager.ensureOnnxReady(requireQnn = wantQnn)
        } else {
            runtimeManager.ensureDspReady()
        }

        val out = ArrayList<SingBackendBenchmarkResult>(candidates.size)
        for ((label, target) in candidates) {
            val cfg = config.copy(hardwareTarget = target)
            var backend: InferenceBackend? = null
            try {
                backend = createBackend(modelEntry, version, modelFile, cfg)
                val b = backend
                val bins = b.numBins.coerceAtLeast(1)
                if (spec.isTimeDomain) {
                    val block = spec.blockSize.coerceAtLeast(1)
                    val inBuf = FloatArray(block * 2)
                    val outBuf = FloatArray(block * 2)
                    b.runTimeDomain(inBuf, outBuf, block)
                    val t0 = System.nanoTime()
                    repeat(2) { b.runTimeDomain(inBuf, outBuf, block) }
                    val elapsedMs = ((System.nanoTime() - t0) / 2_000_000L).coerceAtLeast(1L)
                    val rtf = (chunkAudioSec * 1000.0) / elapsedMs.toDouble()
                    out.add(SingBackendBenchmarkResult("[${target.key}] ${b.shortProviderName}", target, elapsedMs, rtf, "标准 (1×)"))
                } else {
                    val stftFrames = if (spec.isVrModel) 512 else StftEngine.N_FRAMES
                    val stftChannels = if (spec.isVrModel) 2 else 4
                    val inSize = stftChannels * bins * stftFrames
                    val outSize = if (spec.isVrModel) 2 * bins * 256 else inSize
                    val inBuf = FloatArray(inSize)
                    val outBuf = FloatArray(outSize)
                    b.run(inBuf, outBuf)
                    val t0 = System.nanoTime()
                    repeat(2) { b.run(inBuf, outBuf) }
                    val elapsedMs = ((System.nanoTime() - t0) / 2_000_000L).coerceAtLeast(1L)
                    val rtf = (chunkAudioSec * 1000.0) / elapsedMs.toDouble()
                    val rec = when {
                        rtf >= 6.0 -> "极致 (4×)"
                        rtf >= 3.0 -> "高纯净 (2×)"
                        else -> "标准 (1×)"
                    }
                    out.add(SingBackendBenchmarkResult("[${target.key}] ${b.shortProviderName}", target, elapsedMs, rtf, rec))
                }
            } catch (t: Throwable) {
                out.add(
                    SingBackendBenchmarkResult(
                        providerLabel = "[${target.key}] $label ($threads 线程)",
                        target = target,
                        avgMs = 0L,
                        realtimeFactor = 0.0,
                        recommendedQualityMode = "不可用",
                        error = t.message ?: t.javaClass.simpleName
                    )
                )
            } finally {
                if (backend != null) {
                    try { backend.close() } catch (_: Throwable) {}
                }
            }
        }
        return out
    }

    private fun env(): OrtEnvironment =
        sharedOrtEnv ?: OrtEnvironment.getEnvironment().also { sharedOrtEnv = it }

    private fun createOnnxQnnBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int,
        strict: Boolean
    ): SingOnnxBackend {
        val qnnHtp = File(runtimeManager.runtimeDir, "libQnnHtp.so")
        if (!qnnHtp.isFile) {
            throw IllegalStateException("libQnnHtp.so unavailable in ${runtimeManager.runtimeDir.absolutePath}")
        }
        val arch = profile.hexagonArch ?: "htp"
        val cacheDir = runtimeManager.qnnCacheDir.apply { mkdirs() }
        val modeTag = if (strict) "strict" else "part"
        val cacheFile = File(cacheDir, "${spec.id}_${spec.precision}_${arch}_${modeTag}_ctx.onnx")
        val tmpCacheFile = File(cacheDir, "${cacheFile.name}.tmp")
        val timeFrames = if (spec.isVrModel) 512L else StftEngine.N_FRAMES.toLong()

        fun buildOptions(contextOutputPath: String?): OrtSession.SessionOptions {
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            opts.addConfigEntry("session.intra_op.allow_spinning", "0")
            if (strict) {
                opts.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            if (contextOutputPath != null) {
                opts.addConfigEntry("ep.context_enable", "1")
                opts.addConfigEntry("ep.context_embed_mode", "1")
                opts.addConfigEntry("ep.context_file_path", contextOutputPath)
            }
            try {
                opts.setSymbolicDimensionValue("batch_size", 1L)
                opts.setSymbolicDimensionValue("batch", 1L)
                opts.setSymbolicDimensionValue("time", timeFrames)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not pin symbolic dimensions for QNN: ${t.message}")
            }
            val qnnOpts = LinkedHashMap<String, String>()
            qnnOpts["backend_path"] = qnnHtp.absolutePath
            qnnOpts["htp_performance_mode"] = "burst"
            qnnOpts["htp_graph_finalization_optimization_mode"] = "3"
            if (profile.supportsHtpFp16 && spec.precision.equals("fp16", ignoreCase = true)) {
                qnnOpts["enable_htp_fp16_precision"] = "1"
            }
            opts.addQnn(qnnOpts)
            return opts
        }

        val archLabel = profile.hexagonArch ?: "HTP"
        val modeLabel = if (strict) "Strict" else "Partitioned"

        // Fast path: load precompiled embedded ONNX EP-context wrapper directly if cached.
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            val cachedOpts = buildOptions(contextOutputPath = null)
            try {
                val session = env().createSession(cacheFile.absolutePath, cachedOpts)
                return SingOnnxBackend(
                    env = env(),
                    session = session,
                    providerName = "${spec.precision.uppercase()} via Qualcomm QNN $archLabel ($modeLabel, Cached)",
                    shortProviderName = "QNN $archLabel ($modeLabel)",
                    modelSpec = spec
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Cached QNN EP context unusable, recompiling: ${t.message}")
                cacheFile.delete()
            } finally {
                cachedOpts.close()
            }
        }

        tmpCacheFile.delete()
        val compileOpts = buildOptions(contextOutputPath = tmpCacheFile.absolutePath)
        try {
            val session = env().createSession(modelFile.absolutePath, compileOpts)
            if (tmpCacheFile.isFile && tmpCacheFile.length() > 0L) {
                if (!tmpCacheFile.renameTo(cacheFile)) {
                    try {
                        tmpCacheFile.copyTo(cacheFile, overwrite = true)
                    } catch (_: Throwable) {}
                }
            }
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via Qualcomm QNN $archLabel ($modeLabel)",
                shortProviderName = "QNN $archLabel ($modeLabel)",
                modelSpec = spec
            )
        } finally {
            tmpCacheFile.delete()
            compileOpts.close()
        }
    }

    private fun createOnnxNnapiBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val timeFrames = if (spec.isVrModel) 512L else StftEngine.N_FRAMES.toLong()
        fun openAndVerify(flags: EnumSet<NNAPIFlags>): SingOnnxBackend {
            val opts = OrtSession.SessionOptions()
            val session = try {
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.setIntraOpNumThreads(threads)
                try {
                    opts.setSymbolicDimensionValue("batch_size", 1L)
                    opts.setSymbolicDimensionValue("batch", 1L)
                    opts.setSymbolicDimensionValue("time", timeFrames)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not pin symbolic dimensions for NNAPI: ${t.message}")
                }
                opts.addNnapi(flags)
                env().createSession(modelFile.absolutePath, opts)
            } finally {
                opts.close()
            }
            val backend = SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX NNAPI (FP16)",
                shortProviderName = "ONNX NNAPI (FP16)",
                modelSpec = spec
            )
            try {
                val bins = backend.numBins.coerceAtLeast(1)
                if (spec.isTimeDomain) {
                    val block = spec.blockSize.coerceAtLeast(1)
                    backend.runTimeDomain(FloatArray(block * 2), FloatArray(block * 2), block)
                    backend.resetStates()
                } else {
                    val stftFrames = if (spec.isVrModel) 512 else StftEngine.N_FRAMES
                    val stftChannels = if (spec.isVrModel) 2 else 4
                    val inSize = stftChannels * bins * stftFrames
                    val outSize = if (spec.isVrModel) 2 * bins * 256 else inSize
                    backend.run(FloatArray(inSize), FloatArray(outSize))
                }
                return backend
            } catch (t: Throwable) {
                try { backend.close() } catch (_: Throwable) {}
                throw t
            }
        }

        return try {
            openAndVerify(EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.CPU_DISABLED))
        } catch (t: Throwable) {
            Log.w(TAG, "NNAPI CPU_DISABLED failed, retrying with USE_FP16 only: ${t.message}")
            openAndVerify(EnumSet.of(NNAPIFlags.USE_FP16))
        }
    }

    private fun createOnnxXnnpackBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val opts = OrtSession.SessionOptions()
        val timeFrames = if (spec.isVrModel) 512L else StftEngine.N_FRAMES.toLong()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            opts.setIntraOpNumThreads(1)
            opts.addConfigEntry("session.intra_op.allow_spinning", "0")
            try {
                opts.setSymbolicDimensionValue("batch_size", 1L)
                opts.setSymbolicDimensionValue("batch", 1L)
                opts.setSymbolicDimensionValue("time", timeFrames)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not pin symbolic dimensions for XNNPACK: ${t.message}")
            }
            opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            val session = env().createSession(modelFile.absolutePath, opts)
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX XNNPACK CPU ($threads 线程)",
                shortProviderName = "XNNPACK CPU ($threads 线程)",
                modelSpec = spec
            )
        } finally {
            opts.close()
        }
    }

    private fun createOnnxCpuBackend(
        modelFile: File,
        spec: SingModelSpec,
        threads: Int
    ): SingOnnxBackend {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(threads)
            opts.addConfigEntry("session.intra_op.allow_spinning", "0")
            val session = env().createSession(modelFile.absolutePath, opts)
            return SingOnnxBackend(
                env = env(),
                session = session,
                providerName = "${spec.precision.uppercase()} via ONNX CPU ($threads 线程)",
                shortProviderName = "ONNX CPU ($threads 线程)",
                modelSpec = spec
            )
        } finally {
            opts.close()
        }
    }
}
