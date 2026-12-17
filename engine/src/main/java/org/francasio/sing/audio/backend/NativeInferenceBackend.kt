/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer on-demand native library loading (2026-12-09).
 */
package org.francasio.sing.audio.backend

import android.util.Log
import org.francasio.sing.util.NativeEnv
import java.io.File

/**
 * Native Vi-NNet inference backend matching upstream Sing for Android v1.2 libsing_dsp.so JNI exports.
 */
class NativeInferenceBackend(
    modelFile: File,
    threads: Int,
    override val modelSpec: SingModelSpec
) : InferenceBackend {

    companion object {
        private const val TAG = "AM++_Sing_Native"
    }

    override val providerName: String
    override val shortProviderName: String
    override val numBins: Int = modelSpec.numBins

    private var handle: Long = 0L
    private val blockSize: Int = modelSpec.blockSize

    init {
        if (!NativeEnv.ensureDspLoaded()) {
            throw UnsatisfiedLinkError("libsing_dsp.so is not loaded")
        }
        if (blockSize !in 1..4096) {
            throw IllegalStateException("Native Vi-NNet requires blockSize in 1..4096, got $blockSize")
        }
        handle = nativeCreate(modelFile.absolutePath, threads)
        if (handle == 0L) {
            throw IllegalStateException("Native Vi-NNet engine failed to load ${modelFile.absolutePath}")
        }
        providerName = "Native Vi-NNet FP32 ($threads threads, NEON)"
        shortProviderName = "Native NEON, $threads threads"
        Log.i(TAG, "Native Vi-NNet engine ready: $providerName (block=$blockSize)")
    }

    @Synchronized
    override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        val h = handle
        if (h == 0L) throw IllegalStateException("Native Vi-NNet engine is closed")
        nativeProcess(h, inPcm, outPcm, frameCount, blockSize)
    }

    @Synchronized
    override fun resetStates() {
        val h = handle
        if (h != 0L) nativeReset(h)
    }

    @Synchronized
    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            try {
                nativeDestroy(h)
            } catch (t: Throwable) {
                Log.w(TAG, "Error destroying native engine: ${t.message}")
            }
        }
    }

    private external fun nativeCreate(path: String, threads: Int): Long
    private external fun nativeProcess(
        handle: Long,
        inPcm: FloatArray,
        outPcm: FloatArray,
        frameCount: Int,
        blockSize: Int
    )
    private external fun nativeReset(handle: Long)
    private external fun nativeDestroy(handle: Long)
}
