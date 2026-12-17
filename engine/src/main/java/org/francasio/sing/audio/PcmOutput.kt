/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer integration (2026-12-09).
 */
package org.francasio.sing.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Encodes and decodes PCM samples in the format negotiated with ExoPlayer's AudioSink. */
object PcmOutput {
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_FLOAT = 4
    const val ENCODING_PCM_24BIT = 0x20000000
    const val ENCODING_PCM_32BIT = 0x30000000

    @JvmStatic
    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        ENCODING_PCM_16BIT -> 2
        ENCODING_PCM_24BIT -> 3
        ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT -> 4
        else -> 0
    }

    @JvmStatic
    fun isSupportedEncoding(encoding: Int): Boolean = bytesPerSample(encoding) > 0

    @JvmStatic
    fun copy(input: ByteBuffer, output: ByteBuffer) {
        output.put(input)
    }

    @JvmStatic
    fun readToFloat(input: ByteBuffer, outSamples: FloatArray, sampleCount: Int, encoding: Int): Int {
        input.order(ByteOrder.LITTLE_ENDIAN)
        when (encoding) {
            ENCODING_PCM_FLOAT -> {
                for (i in 0 until sampleCount) {
                    outSamples[i] = input.getFloat()
                }
            }
            ENCODING_PCM_16BIT -> {
                for (i in 0 until sampleCount) {
                    outSamples[i] = input.getShort().toFloat() / 32768f
                }
            }
            ENCODING_PCM_24BIT -> {
                for (i in 0 until sampleCount) {
                    val b0 = input.get().toInt() and 0xFF
                    val b1 = input.get().toInt() and 0xFF
                    val b2 = input.get().toInt() // sign-extended high byte
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    outSamples[i] = sample24.toFloat() / 8388608f
                }
            }
            ENCODING_PCM_32BIT -> {
                for (i in 0 until sampleCount) {
                    outSamples[i] = (input.getInt().toDouble() / 2147483648.0).toFloat()
                }
            }
            else -> throw IllegalArgumentException("Unsupported PCM encoding: $encoding")
        }
        return sampleCount
    }

    @JvmStatic
    fun write(buffer: ByteBuffer, samples: FloatArray, count: Int, encoding: Int) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val value = samples[i].let { if (it.isFinite()) it.coerceIn(-1f, 1f) else 0f }
            when (encoding) {
                ENCODING_PCM_FLOAT -> buffer.putFloat(value)
                ENCODING_PCM_16BIT -> buffer.putShort((value.toDouble() * 32768.0).toLong().coerceIn(-32768L, 32767L).toShort())
                ENCODING_PCM_24BIT -> {
                    val pcm = (value.toDouble() * 8388608.0).toLong().coerceIn(-8388608L, 8388607L).toInt()
                    buffer.put(pcm.toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put((pcm shr 16).toByte())
                }
                ENCODING_PCM_32BIT -> buffer.putInt((value.toDouble() * 2147483648.0).toLong().coerceIn(-2147483648L, 2147483647L).toInt())
                else -> error("Unsupported PCM encoding: $encoding")
            }
        }
    }
}
