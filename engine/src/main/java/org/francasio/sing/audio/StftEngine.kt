/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer on-demand native library loading (2026-12-09).
 */
package org.francasio.sing.audio

import org.francasio.sing.util.NativeEnv

/**
 * JNI wrapper for KissFFT-based STFT/ISTFT, center-cut Preserve Side DSP,
 * and SpeexDSP stereo resampler inside upstream v1.2 libsing_dsp.so.
 */
class StftEngine : AutoCloseable {

    companion object {
        const val N_FFT = 6144
        const val N_BINS = 2048
        const val MAX_N_BINS = 3072
        const val HOP_LENGTH = 1024
        const val N_FRAMES = 256
        const val TOTAL_SAMPLES = (N_FRAMES - 1) * HOP_LENGTH // 255 * 1024 = 261,120 samples (~5.92s @ 44.1kHz)
        const val TENSOR_SIZE = 4 * N_BINS * N_FRAMES         // 2,097,152 floats (dim_f = 2048)
        const val MAX_TENSOR_SIZE = 4 * MAX_N_BINS * N_FRAMES // 3,145,728 floats (dim_f = 3072)

        fun ensureNativeLoaded() {
            if (!NativeEnv.ensureDspLoaded()) {
                throw UnsatisfiedLinkError("libsing_dsp.so is not loaded")
            }
        }

        @JvmStatic
        external fun nativeResamplerCreate(fromRate: Int, toRate: Int): Long

        @JvmStatic
        external fun nativeResamplerProcess(handle: Long, inPcm: FloatArray, inFrames: Int, outPcm: FloatArray): Int

        @JvmStatic
        external fun nativeResamplerFinish(handle: Long, outPcm: FloatArray): Int

        @JvmStatic
        external fun nativeResamplerReset(handle: Long)

        @JvmStatic
        external fun nativeResamplerDestroy(handle: Long)
    }

    class NativeSpeexResampler(fromRate: Int, toRate: Int) : AutoCloseable {
        private var handle: Long

        init {
            ensureNativeLoaded()
            handle = nativeResamplerCreate(fromRate, toRate)
            if (handle == 0L) {
                throw IllegalStateException("Failed to create Speex resampler ($fromRate -> $toRate)")
            }
        }

        fun resample(inFloats: FloatArray, inFrames: Int, outFloats: FloatArray): Int {
            check(handle != 0L) { "NativeSpeexResampler is closed" }
            return nativeResamplerProcess(handle, inFloats, inFrames, outFloats)
        }

        fun reset() {
            if (handle != 0L) {
                nativeResamplerReset(handle)
            }
        }

        fun finish(outFloats: FloatArray): Int {
            check(handle != 0L) { "NativeSpeexResampler is closed" }
            return nativeResamplerFinish(handle, outFloats)
        }

        override fun close() {
            if (handle != 0L) {
                nativeResamplerDestroy(handle)
                handle = 0L
            }
        }
    }

    private var nativeHandle: Long

    init {
        ensureNativeLoaded()
        nativeHandle = nativeInit()
        if (nativeHandle == 0L) {
            throw IllegalStateException("Failed to initialize native StftEngine")
        }
    }

    fun configure(fftSize: Int, compensation: Float = 1.035f, isInstrumental: Boolean = false) {
        check(nativeHandle != 0L) { "StftEngine is closed" }
        nativeConfigure(nativeHandle, fftSize, compensation, isInstrumental)
    }

    fun forward(stereoPcm: FloatArray, outTensor: FloatArray, numBins: Int = N_BINS) {
        check(nativeHandle != 0L) { "StftEngine is closed" }
        require(stereoPcm.size >= TOTAL_SAMPLES * 2)
        require(outTensor.size >= 4 * numBins * N_FRAMES)
        nativeForward(nativeHandle, stereoPcm, outTensor, numBins)
    }

    fun inverse(inTensor: FloatArray, outStereoPcm: FloatArray, numBins: Int = N_BINS) {
        check(nativeHandle != 0L) { "StftEngine is closed" }
        require(inTensor.size >= 4 * numBins * N_FRAMES)
        require(outStereoPcm.size >= TOTAL_SAMPLES * 2)
        nativeInverse(nativeHandle, inTensor, outStereoPcm, numBins)
    }

    fun centerCutTensor(tensor: FloatArray, numBins: Int) {
        check(nativeHandle != 0L) { "StftEngine is closed" }
        require(tensor.size >= 4 * numBins * N_FRAMES)
        nativeCenterCutTensor(nativeHandle, tensor, numBins)
    }

    fun centerCutPcm(pcm: FloatArray, out: FloatArray, frames: Int) {
        check(nativeHandle != 0L) { "StftEngine is closed" }
        require(frames > 1 && pcm.size >= frames * 2 && out.size >= frames * 2)
        nativeCenterCutPcm(nativeHandle, pcm, out, frames)
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private external fun nativeInit(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeConfigure(handle: Long, fftSize: Int, compensation: Float, isInstrumental: Boolean)
    private external fun nativeForward(handle: Long, stereoPcm: FloatArray, outTensor: FloatArray, numBins: Int)
    private external fun nativeInverse(handle: Long, inTensor: FloatArray, outStereoPcm: FloatArray, numBins: Int)
    private external fun nativeCenterCutTensor(handle: Long, tensor: FloatArray, numBins: Int)
    private external fun nativeCenterCutPcm(handle: Long, pcm: FloatArray, out: FloatArray, frames: Int)
}
