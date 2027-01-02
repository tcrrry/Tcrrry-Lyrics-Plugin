package com.tcrrry.audioenhancer;

import android.media.AudioFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Linear PCM format selection and native-byte-order float-to-integer alignment for USB playback.
 * Keeps Android 14+ AudioManager/AudioMixerAttributes symbols out of this class so JVM tests and
 * older Android releases can load it without verification errors.
 */
final class UsbPcmConverter {
    enum Mode {
        NONE(0, 0, AudioFormat.ENCODING_INVALID),
        FLOAT_TO_PCM_32(4, 4, AudioFormat.ENCODING_PCM_32BIT),
        FLOAT_TO_PCM_24_PACKED(4, 3, AudioFormat.ENCODING_PCM_24BIT_PACKED);

        final int inputBytesPerSample;
        final int outputBytesPerSample;
        final int outputEncoding;

        Mode(int inputBytesPerSample, int outputBytesPerSample, int outputEncoding) {
            this.inputBytesPerSample = inputBytesPerSample;
            this.outputBytesPerSample = outputBytesPerSample;
            this.outputEncoding = outputEncoding;
        }
    }

    private static final double SCALE_FLOAT_TO_24 = 2147483647.0d / 256.0d;
    private static final double SCALE_FLOAT_TO_32 = 2147483648.0d;
    private static final long MIN_24_BIT = -8388608L;
    private static final long MAX_24_BIT = 8388607L;

    private UsbPcmConverter() {}

    static boolean isLinearPcm(int encoding) {
        return encoding == AudioFormat.ENCODING_PCM_16BIT
                || encoding == AudioFormat.ENCODING_PCM_8BIT
                || encoding == AudioFormat.ENCODING_PCM_FLOAT
                || encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED
                || encoding == AudioFormat.ENCODING_PCM_32BIT;
    }

    /** Returns {@code null} when the encoding is unsupported. Float-to-integer conversion is exact only for representable source samples. */
    static Mode selectConversion(int sourceEncoding, int targetEncoding) {
        if (!isLinearPcm(sourceEncoding) || !isLinearPcm(targetEncoding)) return null;
        if (sourceEncoding == targetEncoding) return Mode.NONE;
        if (sourceEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            if (targetEncoding == AudioFormat.ENCODING_PCM_32BIT) return Mode.FLOAT_TO_PCM_32;
            if (targetEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) return Mode.FLOAT_TO_PCM_24_PACKED;
        }
        return null;
    }

    /** Smaller non-negative values have higher priority; returns {@code -1} when unsupported. */
    static int conversionPriority(int sourceEncoding, int targetEncoding) {
        Mode mode = selectConversion(sourceEncoding, targetEncoding);
        if (mode == null) return -1;
        switch (mode) {
            case NONE:
                return 0;
            case FLOAT_TO_PCM_32:
                return 1;
            case FLOAT_TO_PCM_24_PACKED:
                return 2;
            default:
                return -1;
        }
    }

    static String encodingLabel(int encoding) {
        switch (encoding) {
            case AudioFormat.ENCODING_PCM_16BIT:
                return "16-bit PCM";
            case AudioFormat.ENCODING_PCM_8BIT:
                return "8-bit PCM";
            case AudioFormat.ENCODING_PCM_FLOAT:
                return "Float PCM";
            case AudioFormat.ENCODING_PCM_24BIT_PACKED:
                return "24-bit PCM";
            case AudioFormat.ENCODING_PCM_32BIT:
                return "32-bit PCM";
            default:
                return "encoding#" + encoding;
        }
    }

    /**
     * Inverts Apple Music's {@code FloatResamplingAudioProcessor} {@code (s24 << 8) * (1 / 2147483647.0)}
     * scaling back to an exact signed 24-bit sample in {@code [-8388608, 8388607]}.
     */
    static int floatToSigned24(float sample) {
        if (!Float.isFinite(sample)) return 0; // Invalid samples must never turn into full-scale noise.
        long rounded = Math.round(((double) sample) * SCALE_FLOAT_TO_24);
        if (rounded < MIN_24_BIT) return (int) MIN_24_BIT;
        if (rounded > MAX_24_BIT) return (int) MAX_24_BIT;
        return (int) rounded;
    }

    static int floatToSigned32(float sample) {
        if (!Float.isFinite(sample)) return 0;
        long rounded = Math.round(((double) sample) * SCALE_FLOAT_TO_32);
        if (rounded < Integer.MIN_VALUE) return Integer.MIN_VALUE;
        if (rounded > Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) rounded;
    }

    static int targetBufferSize(Mode mode, int sourceSizeBytes, int channelCount, int minBufferBytes) {
        int channels = Math.max(1, channelCount);
        if (mode == null || mode == Mode.NONE) {
            return Math.max(sourceSizeBytes, minBufferBytes);
        }
        int inFrame = channels * mode.inputBytesPerSample;
        int outFrame = channels * mode.outputBytesPerSample;
        int frames = Math.max(1, (Math.max(0, sourceSizeBytes) + inFrame - 1) / inFrame);
        int minAligned = minBufferBytes <= 0
                ? outFrame
                : ((minBufferBytes + outFrame - 1) / outFrame) * outFrame;
        return Math.max(frames * outFrame, minAligned);
    }

    /**
     * Reads up to {@code sizeInBytes} bytes from {@code src} starting at {@code src.position()} without
     * mutating {@code src}'s position, limit, or byte order. Android PCM bytes are native-endian
     * regardless of the ByteBuffer view metadata (duplicate/slice/read-only views may reset order).
     */
    static ByteBuffer convert(Mode mode, ByteBuffer src, int sizeInBytes, ByteBuffer dst) {
        if (mode == null || mode == Mode.NONE || src == null) return src;
        int readable = Math.min(Math.max(0, sizeInBytes), src.remaining());
        int sampleCount = readable / mode.inputBytesPerSample;
        int requiredOut = sampleCount * mode.outputBytesPerSample;
        ByteBuffer out = (dst != null && dst.capacity() >= requiredOut)
                ? dst
                : ByteBuffer.allocateDirect(Math.max(16, requiredOut));
        out.clear();
        out.order(mode == Mode.FLOAT_TO_PCM_32 ? ByteOrder.nativeOrder() : ByteOrder.LITTLE_ENDIAN);

        ByteBuffer nativePcm = src.duplicate().order(ByteOrder.nativeOrder());
        int base = src.position();
        if (mode == Mode.FLOAT_TO_PCM_32) {
            for (int i = 0; i < sampleCount; i++) {
                float sample = nativePcm.getFloat(base + (i << 2));
                out.putInt(floatToSigned32(sample));
            }
        } else if (mode == Mode.FLOAT_TO_PCM_24_PACKED) {
            for (int i = 0; i < sampleCount; i++) {
                float sample = nativePcm.getFloat(base + (i << 2));
                int s24 = floatToSigned24(sample);
                out.put((byte) (s24 & 0xFF));
                out.put((byte) ((s24 >> 8) & 0xFF));
                out.put((byte) ((s24 >> 16) & 0xFF));
            }
        }
        out.flip();
        return out;
    }

    /** Maps bytes written in the converted target encoding back to consumed float input bytes. */
    static int consumedInputBytes(Mode mode, int writtenOutputBytes, int requestedInputBytes) {
        if (writtenOutputBytes < 0) return writtenOutputBytes;
        if (writtenOutputBytes == 0) return 0;
        if (mode == null || mode == Mode.NONE) return writtenOutputBytes;
        int alignedInput = (Math.max(0, requestedInputBytes) / mode.inputBytesPerSample) * mode.inputBytesPerSample;
        int samplesWritten = writtenOutputBytes / mode.outputBytesPerSample;
        int consumed = samplesWritten * mode.inputBytesPerSample;
        return Math.min(alignedInput, consumed);
    }
}
