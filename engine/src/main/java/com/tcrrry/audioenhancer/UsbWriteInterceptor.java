package com.tcrrry.audioenhancer;

import android.media.AudioTrack;
import dev.amenhancer.plugin.api.PluginChain;
import dev.amenhancer.plugin.api.PluginInterceptor;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** One converter per integer AudioTrack, preserving the original native Float PCM contract. */
final class UsbWriteInterceptor implements PluginInterceptor {
    final UsbPcmConverter.Mode mode;
    private final int inputFrameBytes, outputFrameBytes;
    private final ThreadLocal<Boolean> writing = new ThreadLocal<>();
    private final AtomicBoolean inFlight = new AtomicBoolean();
    private final AtomicReference<ByteBuffer> scratch = new AtomicReference<>();
    private volatile boolean invalidFrameBoundary;

    UsbWriteInterceptor(UsbPcmConverter.Mode mode, int channels) {
        if (channels < 1) throw new IllegalArgumentException("Invalid channel count");
        this.mode = mode;
        inputFrameBytes = Math.multiplyExact(mode.inputBytesPerSample, channels);
        outputFrameBytes = Math.multiplyExact(mode.outputBytesPerSample, channels);
    }

    @Override public Object intercept(PluginChain chain) throws Throwable {
        // The platform may delegate between overloads on the same thread. That inner
        // call already has converted bytes, so it must not be converted again.
        if (writing.get() != null || mode == UsbPcmConverter.Mode.NONE) return chain.proceed();
        if (invalidFrameBoundary) return AudioTrack.ERROR_DEAD_OBJECT;
        Object[] args = chain.getArgs();
        // Only the host's ByteBuffer PCM contract can be mapped through these hooks.
        // Never feed a Float byte/short/float array to an integer track as raw samples.
        if (!(args[0] instanceof ByteBuffer) || !(args[1] instanceof Integer)) {
            return AudioTrack.ERROR_BAD_VALUE;
        }
        ByteBuffer source = (ByteBuffer) args[0];
        int requested = (Integer) args[1];
        if (requested < 0 || requested > source.remaining()) return AudioTrack.ERROR_BAD_VALUE;
        if (requested == 0) return 0;
        requested -= requested % inputFrameBytes;
        if (requested == 0) return AudioTrack.ERROR_BAD_VALUE;
        // A second writer cannot advance the same converted stream cursor concurrently.
        if (!inFlight.compareAndSet(false, true)) return 0;
        ByteBuffer output = null;
        try {
            if (invalidFrameBoundary) return AudioTrack.ERROR_DEAD_OBJECT;
            int start = source.position();
            output = UsbPcmConverter.convert(mode, source, requested, scratch.getAndSet(null));
            int submitted = output.remaining();
            args[0] = output;
            args[1] = submitted;
            writing.set(Boolean.TRUE);
            int written = (Integer) chain.proceed(args);
            if (written <= 0) return written;
            // The Android write contract returns whole frames. An impossible positive
            // result leaves ownership ambiguous: ask the host to recreate this track
            // instead of retrying partially consumed samples or duplicating audio.
            if (written > submitted || written % outputFrameBytes != 0) {
                invalidFrameBoundary = true;
                return AudioTrack.ERROR_DEAD_OBJECT;
            }
            int consumed = (written / outputFrameBytes) * inputFrameBytes;
            source.position(start + consumed);
            return consumed;
        } finally {
            writing.remove();
            if (output != null) scratch.compareAndSet(null, output);
            inFlight.set(false);
        }
    }
}
