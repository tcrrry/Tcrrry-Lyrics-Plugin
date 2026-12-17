/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer integration (2026-12-09).
 */
package org.francasio.sing.audio.backend

/**
 * Decoupled metadata describing one loaded Sing separation model variant.
 */
data class SingModelSpec(
    val id: String,
    val name: String,
    val fileName: String,
    val precision: String,
    val fftSize: Int,
    val numBins: Int,
    val compensation: Float,
    val isInstrumental: Boolean,
    val isTimeDomain: Boolean,
    val isVrModel: Boolean,
    val isNativeEngine: Boolean,
    val isMnnEngine: Boolean,
    val blockSize: Int,
    val sampleRate: Int
)

interface InferenceBackend : AutoCloseable {
    val providerName: String
    val shortProviderName: String
    val modelSpec: SingModelSpec

    val numBins: Int
        get() = modelSpec.numBins

    fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        throw UnsupportedOperationException("STFT inference not supported by this backend")
    }

    fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        throw UnsupportedOperationException("Time-domain inference not supported by this backend")
    }

    fun resetStates() {}
}
