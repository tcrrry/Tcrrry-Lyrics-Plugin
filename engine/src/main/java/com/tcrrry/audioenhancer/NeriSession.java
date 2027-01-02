package com.tcrrry.audioenhancer;

import android.media.AudioFormat;
import android.media.AudioTrack;
import com.tcrrry.audioenhancer.usb.model.UsbTransportHealthStateMachine;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveIoGate;
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge;

/**
 * One AudioTrack epoch. Only the controller's serial lane may negotiate, prepare, play,
 * pause, flush or close. Writers borrow a handle with Neri's gate and never wait on
 * control transfers. A write and a gain transition must agree on exactly one gain.
 */
class NeriSession {
    static final UsbExclusiveNativeBridge USB = UsbExclusiveNativeBridge.INSTANCE;
    final int sampleRate, channels, sourceEncoding, frameBytes;
    final UsbExclusiveIoGate gate = new UsbExclusiveIoGate();
    final AtomicBoolean released = new AtomicBoolean();
    final AtomicBoolean startPosted = new AtomicBoolean();
    private final ReentrantLock writer = new ReentrantLock();
    volatile long handle, acceptedFrames;
    volatile boolean playing, ready, started, failed, transferred, retiring;
    volatile float systemGain;
    private volatile float trackGain = 1f;
    // Only touched under writer. A newly prepared handle must pass the full guard again.
    private long gainHandle;
    private float appliedGain;
    private volatile long baseFrames, frozenHead;
    private volatile int count;
    private long lastUnderrunBytes;
    private boolean underflow;
    volatile Runnable startRequest;
    private volatile int epoch;
    // The ring is allocated once. Limit the *ring*, not staged USB packets or
    // replay frames. Only the gated writer consumes space, the DAC makes room.
    volatile int queueTargetMs;
    int outputFrameBytes;
    long capacityFrames;
    private long ringUpperBound;
    private long retryAfterNs;
    volatile boolean perfect;
    volatile boolean processed;
    volatile boolean hardwareVolumeActive;

    NeriSession(int rate, int ch, int encoding) {
        sampleRate = rate;
        channels = ch;
        sourceEncoding = encoding;
        frameBytes = ch * (encoding == AudioFormat.ENCODING_PCM_16BIT ? 2
                : encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 3 : 4);
    }

    static float clampGain(float gain) {
        return Float.isFinite(gain) ? Math.max(0f, Math.min(1f, gain)) : 0f;
    }

    private float effective() {
        return clampGain(systemGain) * trackGain;
    }

    // Set the upstream mute guard first. The native write entry also sets targetGain;
    // leaving BitPerfect enabled for a non-unity gain would ignore that attenuation.
    private boolean applyLocked() {
        long h = handle;
        if (h == 0 || released.get()) return false;
        float gain = effective();
        boolean exact = gain == 1f && sourceEncoding != AudioFormat.ENCODING_PCM_FLOAT;
        // A live adjustment within the same positive-gain mode is not an audio
        // focus event. A transient focus mute here can insert a zero packet and
        // restart the native 80 ms ramp on every drag update. Retain the full
        // guard for startup, mute, unmute and all bit-perfect mode changes.
        boolean live = ready && gainHandle == h && exact == perfect && gain > 0f && appliedGain > 0f;
        boolean ok = live ? gain == appliedGain || USB.setPlayerVolume(h, gain)
                : USB.setPlayerFocusMuted(h, true) && USB.setPlayerBitPerfect(h, exact)
                    && USB.setPlayerVolume(h, gain) && USB.setPlayerFocusMuted(h, false);
        if (!ok) {
            if (live) USB.setPlayerFocusMuted(h, true);
            gainHandle = 0;
            failed = true;
            gate.close();
            return false;
        }
        gainHandle = ready ? h : 0L;
        appliedGain = gain;
        perfect = exact;
        if (!exact) processed = true;
        return true;
    }

    boolean applySystemGain(float gain, boolean hardware) {
        writer.lock();
        try {
            systemGain = clampGain(gain);
            hardwareVolumeActive = hardware;
            return applyLocked();
        } finally {
            writer.unlock();
        }
    }

    /** Forces the next gain update to run the full focus-mute/unmute guard sequence. */
    void invalidateGainGuard() {
        writer.lock();
        try {
            gainHandle = 0L;
        } finally {
            writer.unlock();
        }
    }

    /** Transient zero guard before the new native PCM epoch is open. With
     * zero accepted frames in that epoch and a closed write gate, this
     * cannot have processed any delivered source PCM. Preserve all previous
     * processing history; actual subsequent volume/mute uses applySystemGain. */
    boolean applyStartupMute() {
        writer.lock();
        try {
            boolean temporary = !ready && !gate.isOpen() && acceptedFrames == baseFrames;
            boolean alreadyProcessed = processed;
            systemGain = 0f;
            hardwareVolumeActive = false;
            boolean ok = applyLocked();
            if (ok && temporary) processed = alreadyProcessed;
            return ok;
        } finally {
            writer.unlock();
        }
    }

    // Every change still reaches the gain guard. Only changes to the visible
    // fidelity label or a failure need a main-thread USB status refresh.
    boolean playerGain(float gain) {
        writer.lock();
        try {
            boolean wasProcessed = processed, wasPerfect = perfect, wasTrackAtten = trackGain < 1f;
            trackGain = clampGain(gain);
            if (ready && handle != 0 && !retiring && !failed && !released.get()) applyLocked();
            return failed || wasProcessed != processed || wasPerfect != perfect
                    || (systemGain >= 1f && wasTrackAtten != (trackGain < 1f));
        } finally {
            writer.unlock();
        }
    }

    float currentTrackGain() { return trackGain; }

    boolean suspendWrites() {
        gate.close();
        epoch++;
        try {
            return gate.awaitDrained(500L);
        } catch (Exception cancelled) {
            // Kotlin does not declare checked exceptions on awaitDrained.
            if (cancelled instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    void allowWrites() {
        if (!retiring && !failed && playing && !released.get()) gate.open();
    }

    // The controller owns the closed I/O gate until it has transferred pre-play PCM.
    // No later writer may overtake it, including on a rapid pause/resume.
    int prime(ByteBuffer source) {
        writer.lock();
        try {
            if (retiring || released.get() || !ready || failed || gate.isOpen()) return -1;
            int n = USB.writePlayerPcm(handle, source, source.position(), source.remaining(), effective());
            if (n < 0 || n > source.remaining() || n % frameBytes != 0) return -1;
            acceptedFrames += n / frameBytes;
            ringUpperBound += n / frameBytes;
            return n;
        } finally {
            writer.unlock();
        }
    }

    private int writeBudget(int requested) {
        if (outputFrameBytes <= 0 || capacityFrames <= 0) return requested;
        long target = Math.min(capacityFrames, Math.max(1, sampleRate * (long) queueTargetMs / 1000));
        if (ringUpperBound + requested / frameBytes > target) {
            if (retryAfterNs != 0 && System.nanoTime() - retryAfterNs < 0) return 0;
            long free = USB.playerPcmFreeBytesPrimitive(handle);
            if (free < 0L) {
                failed = true;
                return -1;
            }
            ringUpperBound = Math.max(0, capacityFrames - free / outputFrameBytes);
            if (ringUpperBound >= target) {
                retryAfterNs = System.nanoTime() + 2_000_000L;
                return 0;
            }
            retryAfterNs = 0;
        }
        return (int) Math.min(requested, (target - ringUpperBound) * frameBytes);
    }

    /** Return consumed bytes, never advance the caller's buffer. */
    int write(ByteBuffer source, int bytes, boolean blocking) {
        if (source == null || !source.isDirect() || bytes < 0 || bytes > source.remaining()
                || bytes % frameBytes != 0) return AudioTrack.ERROR_BAD_VALUE;
        if (bytes == 0) return 0;
        int token = epoch;
        long end = blocking ? System.nanoTime() + 500_000_000L : 0L;
        int used = 0;
        long waitNs = 2_000_000L;
        while (true) {
            if (released.get() || failed || retiring) return used == 0 ? AudioTrack.ERROR_DEAD_OBJECT : used;
            if (!playing || token != epoch || Thread.currentThread().isInterrupted()) return used;
            if (ready && gate.tryEnterWrite()) {
                int taken = 0;
                try {
                    if (writer.tryLock()) {
                        try {
                            if (!gate.isOpen() || !playing || token != epoch || failed) return used;
                            int part = Math.min(65536, bytes - used);
                            part -= part % frameBytes;
                            part = writeBudget(part);
                            if (part < 0) return used == 0 ? AudioTrack.ERROR_DEAD_OBJECT : used;
                            if (part > 0)
                                taken = USB.writePlayerPcm(handle, source, source.position() + used, part, effective());
                            if (taken < 0 || taken > part || taken % frameBytes != 0) {
                                failed = true;
                                return used == 0 ? AudioTrack.ERROR_DEAD_OBJECT : used;
                            }
                            acceptedFrames += taken / frameBytes;
                            ringUpperBound += taken / frameBytes;
                        } finally {
                            writer.unlock();
                        }
                    }
                } finally {
                    gate.exitWrite();
                }
                if (taken > 0) {
                    used += taken;
                    waitNs = 2_000_000L;
                    if (!started && startRequest != null && startPosted.compareAndSet(false, true))
                        startRequest.run();
                    if (used == bytes || !blocking) return used;
                    continue;
                }
            }
            if (!blocking || System.nanoTime() >= end) return used;
            LockSupport.parkNanos(waitNs);
            waitNs = Math.min(8_000_000L, waitNs * 2);
        }
    }

    long head() {
        long h = handle;
        if (!playing || !ready || !started || h == 0 || released.get()) return frozenHead;
        long base = baseFrames;
        int token = epoch;
        long frames = Math.min(acceptedFrames, base + USB.completedAudioFrames(h));
        synchronized (this) {
            if (playing && epoch == token && h == handle && frames > frozenHead) {
                frozenHead = frames;
                transferred = true;
            }
            return frozenHead;
        }
    }

    long droppedFrames(NeriPolicy.Report report) {
        return report == null ? -1L : report.droppedFrames(outputFrameBytes);
    }

    long droppedFrames() {
        long h = handle;
        return h == 0 ? -1L : droppedFrames(NeriPolicy.parseReport(USB.runtimeReport(h)));
    }

    boolean isDrained(UsbTransportHealthStateMachine health) {
        long h = handle;
        if (h == 0 || USB.queuedPlayerFrames(h) != 0) return false;
        long completed = USB.completedAudioFrames(h);
        return health.isLosslesslyDrained(acceptedFrames, completed, 0)
                || health.isDrained(acceptedFrames, completed, droppedFrames(), 0);
    }

    synchronized void resetClock(boolean preserve) {
        baseFrames = frozenHead = preserve ? frozenHead : 0;
        acceptedFrames = baseFrames;
        ringUpperBound = retryAfterNs = 0;
        count = 0;
        transferred = false;
        lastUnderrunBytes = 0;
        underflow = false;
        startPosted.set(false);
    }

    void observeUnderrun(long bytes) {
        // Native exposes aggregate bytes only. Count observed episodes, not bytes or packets.
        boolean next = bytes > lastUnderrunBytes;
        if (next && !underflow && count < Integer.MAX_VALUE) ++count;
        underflow = next;
        lastUnderrunBytes = bytes;
    }
    int underruns() { return count; }
    long positionUs() {
        // Only confirmed transfers count. The ring and outstanding packets are
        // already excluded from head(), including while a new DAC is opening.
        long frames = head();
        return frames / sampleRate * 1_000_000L + frames % sampleRate * 1_000_000L / sampleRate;
    }

    boolean compatibleWith(NeriSession next) {
        return next.sampleRate == sampleRate && next.channels == channels
                && next.sourceEncoding == sourceEncoding;
    }
}
