/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer v1.2 ABI compatibility (2026-12-09).
 */
package org.francasio.sing.audio.backend

import android.util.Log
import org.francasio.sing.util.NativeEnv
import java.io.File

/**
 * Alibaba MNN inference backend matching upstream Sing for Android v1.2 libsing_dsp.so JNI ABI
 * (4-arg nativeCreate(path, threads, backendPref, lowPrecision)).
 */
class MnnInferenceBackend(
    modelFile: File,
    threads: Int,
    val target: String,
    override val modelSpec: SingModelSpec,
    backendPreference: Int = targetToPreference(target),
    lowPrecision: Boolean = true
) : InferenceBackend {

    companion object {
        private const val TAG = "AM++_Sing_MNN"
        const val BACKEND_AUTO = 0
        const val BACKEND_NPU = 1
        const val BACKEND_GPU = 2
        const val BACKEND_NNAPI = 3
        const val BACKEND_CPU = 4

        @JvmStatic
        fun targetToPreference(target: String): Int = when (target) {
            "NPU" -> BACKEND_NPU
            "GPU" -> BACKEND_GPU
            "NNAPI" -> BACKEND_NNAPI
            "CPU" -> BACKEND_CPU
            else -> BACKEND_AUTO
        }
    }

    override val providerName: String
    override val shortProviderName: String
    val isHardwareAccelerated: Boolean
    private var handle: Long = 0L

    init {
        if (!NativeEnv.ensureMnnLoaded()) {
            throw UnsatisfiedLinkError("libMNN.so is not loaded")
        }
        if (!NativeEnv.ensureDspLoaded()) {
            throw UnsatisfiedLinkError("libsing_dsp.so is not loaded")
        }
        handle = nativeCreate(modelFile.absolutePath, threads, backendPreference, lowPrecision)
        if (handle == 0L) {
            throw IllegalStateException("MNN failed to load ${modelFile.absolutePath}")
        }
        val backend = try {
            nativeBackendName(handle)
        } catch (_: Throwable) {
            "CPU"
        }
        val isHardware = backend != "CPU" && !backend.startsWith("CPU")
        isHardwareAccelerated = isHardware
        providerName = if (isHardware) {
            "${modelSpec.precision} via MNN $backend"
        } else {
            "${modelSpec.precision} via MNN $backend ($threads threads)"
        }
        shortProviderName = if (isHardware) {
            "MNN $backend"
        } else {
            "MNN $backend, $threads threads"
        }
        Log.i(TAG, "MNN backend ready: $shortProviderName")
    }

    override fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        if (handle == 0L) throw IllegalStateException("MNN engine closed")
        if (!nativeRun(handle, stftInput, vocalOutput)) {
            throw IllegalStateException("MNN run failed")
        }
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            nativeDestroy(h)
        }
    }

    // Exact v1.2 JNI signature: (Ljava/lang/String;IIZ)J
    private external fun nativeCreate(path: String, threads: Int, backendPref: Int, lowPrecision: Boolean): Long
    private external fun nativeBackendName(handle: Long): String
    private external fun nativeRun(handle: Long, input: FloatArray, output: FloatArray): Boolean
    private external fun nativeDestroy(handle: Long)
}
