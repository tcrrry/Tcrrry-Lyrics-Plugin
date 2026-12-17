/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer on-demand native library loading (2026-12-09).
 */
package org.francasio.sing.audio

import org.francasio.sing.util.NativeEnv

/**
 * JNI wrapper for VR-Arch 3-band STFT/ISTFT DSP inside upstream v1.2 libsing_dsp.so.
 */
class VrDspEngine(windowFrames: Int = VrChunking.WINDOW_FRAMES) : AutoCloseable {

    companion object {
        const val VR_N_FFT = 768
        const val VR_TOTAL_BINS = 769
        const val OFFSET_FRAMES = VrChunking.CONTEXT_FRAMES

        @JvmStatic
        private external fun nativeInit(windowFrames: Int): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeSetWindowFrames(handle: Long, windowFrames: Int)

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeForward(handle: Long, stereoPcm: FloatArray, outTensor: FloatArray)

        @JvmStatic
        private external fun nativeInverse(handle: Long, inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean)
    }

    private var nativeHandle: Long
    var windowFrames: Int = windowFrames
        private set

    init {
        if (!NativeEnv.ensureDspLoaded()) {
            throw UnsatisfiedLinkError("libsing_dsp.so is not loaded")
        }
        nativeHandle = nativeInit(windowFrames)
        if (nativeHandle == 0L) {
            throw IllegalStateException("Failed to initialize native VrDspEngine")
        }
    }

    val roiFrames: Int
        get() = windowFrames - 2 * OFFSET_FRAMES

    val chunkSamples: Int
        get() = (windowFrames - 1) * 512

    val roiSamples: Int
        get() = roiFrames * 512

    val validRoiSamples: Int
        get() = VrChunking.validSamples(windowFrames)

    val inputTensorSize: Int
        get() = 2 * VR_TOTAL_BINS * windowFrames

    val outputTensorSize: Int
        get() = 2 * VR_TOTAL_BINS * roiFrames

    fun setWindowSize(frames: Int) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        windowFrames = frames
        nativeSetWindowFrames(nativeHandle, frames)
    }

    fun forward(stereoPcm: FloatArray, outTensor: FloatArray) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        require(stereoPcm.size >= chunkSamples * 2)
        require(outTensor.size >= inputTensorSize)
        nativeForward(nativeHandle, stereoPcm, outTensor)
    }

    fun inverse(inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean = false) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        require(inMaskTensor.size >= outputTensorSize)
        require(outStereoPcm.size >= roiSamples * 2)
        nativeInverse(nativeHandle, inMaskTensor, outStereoPcm, isInstrumental)
    }

    fun reset() {
        if (nativeHandle != 0L) {
            nativeReset(nativeHandle)
        }
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }
}
