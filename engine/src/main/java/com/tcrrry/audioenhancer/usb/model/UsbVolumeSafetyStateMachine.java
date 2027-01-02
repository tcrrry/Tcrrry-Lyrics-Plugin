package com.tcrrry.audioenhancer.usb.model;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Lease and mute preference are serialized by the owner lock. Each stream has a separate channel. */
public final class UsbVolumeSafetyStateMachine {
    public static final long HARDWARE_VERIFY_INTERVAL_NS = 15_000_000_000L;
    private record Attachment(int id, String path, long epoch) {}
    public record Level(Object token, int value, int max, boolean muted) {}
    private record TailRequest(Object token, long mediaEpoch, long memoryEpoch) {}

    private Attachment owner;
    private Attachment hardwareFaultOwner;
    private long generation = 1;
    private boolean explicitMute;
    private volatile boolean preferHardware;

    public void preferHardware(boolean enabled) { preferHardware = enabled; }
    public void clearHardwareFault() { hardwareFaultOwner = null; }
    public void markHardwareFault(int id, String path, long epoch) {
        hardwareFaultOwner = new Attachment(id, path, epoch);
    }
    public boolean hardwareFaulted(int id, String path, long epoch) {
        return new Attachment(id, path, epoch).equals(hardwareFaultOwner);
    }
    public boolean explicitMute() { return explicitMute; }
    public long generation() { return generation; }
    public void invalidateLease() { generation++; }

    public long lease(int id, String path, long epoch) {
        Attachment key = new Attachment(id, path, epoch);
        if (!key.equals(owner)) {
            invalidateLease();
            owner = key;
            if (!key.equals(hardwareFaultOwner)) hardwareFaultOwner = null;
        }
        return generation;
    }

    public void revoke(int id, String path, long epoch) {
        Attachment key = new Attachment(id, path, epoch);
        if (key.equals(owner)) invalidateLease();
        if (key.equals(hardwareFaultOwner)) hardwareFaultOwner = null;
    }

    /** Only a verified current gain and matching user action can change persistent mute intent. */
    public void commitMuteIntent(boolean verifiedOwner, long commandEpoch, long currentEpoch,
            Level prior, Level next, Level gesture, int requested, boolean raw, Object stepToken, float gain) {
        if (!verifiedOwner || commandEpoch != currentEpoch || prior == null || next == null
                || prior.token == null || prior.token != next.token) return;
        if (gesture != null && gesture.token == prior.token && gesture.max == prior.max
                && next.max == gesture.max && requested >= 0 && requested <= gesture.max
                && next.value == requested) {
            if (requested == 0 && next.muted && gain == 0f) explicitMute = true;
            else if (requested > 0 && !next.muted && gain > 0f) explicitMute = false;
        } else if (gesture == null && raw && stepToken == prior.token && prior.muted && prior.value == 0
                && next.value == 1 && !next.muted && gain > 0f) {
            explicitMute = false;
        }
    }

    public boolean commitTailMuteIntent(Channel tail, boolean verifiedOwner, long epoch, Level level, float gain) {
        TailRequest request = tail.request;
        if (verifiedOwner && level != null && request != null && request.token == level.token
                && request.mediaEpoch == epoch && level.muted && gain == 0f) {
            explicitMute = true;
            return true;
        }
        return false;
    }

    public boolean wantsHardware(Channel channel) {
        return preferHardware && channel.floor > 0f && channel.floor <= 1f && !channel.softwareOnly
                && (owner == null || !owner.equals(hardwareFaultOwner));
    }

    public boolean wantsHardware(Channel channel, int id, String path, long epoch) {
        return preferHardware && channel.floor > 0f && channel.floor <= 1f && !channel.softwareOnly
                && !hardwareFaulted(id, path, epoch);
    }

    /** Hardware observations are owned by the serial USB lane. Drain requests can arrive concurrently. */
    public static final class Channel {
        private float floor;
        private boolean dirty, softwareOnly;
        private long lastVerifiedNs;
        private final AtomicInteger ceiling = new AtomicInteger(Integer.MAX_VALUE);
        private final AtomicBoolean checkVolume = new AtomicBoolean();
        private TailRequest request; // accessed under the same owner lock as the lease

        public void inherit(Channel previous) {
            floor = previous.floor;
            dirty = previous.dirty;
        }

        public void setFloor(float value) { floor = value; }
        public boolean dirty() { return dirty; }
        public boolean softwareOnly() { return softwareOnly; }
        public void hardwareWriteStarted() { dirty = true; }
        public void hardwareVerified(long nowNs) { lastVerifiedNs = nowNs; }
        public boolean hasVerifiedHardware() { return lastVerifiedNs != 0L; }
        public void hardwareFailed() { softwareOnly = true; }
        public void handleClosed() { dirty = false; }

        public boolean verificationDue(boolean wanted, boolean active, long nowNs) {
            return wanted && active && nowNs - lastVerifiedNs >= HARDWARE_VERIFY_INTERVAL_NS;
        }

        public boolean needsRestore(float ratio, boolean hardwareApplied) {
            return ratio > 0 && !hardwareApplied && dirty;
        }

        public boolean restoreConfirmed(float ratio) {
            dirty = false;
            return !(softwareOnly && ratio >= 1f);
        }

        public float gain(boolean hardwareApplied, float ratio, int index, int max) {
            return hardwareApplied ? hardwareResidual(ratio, floor) : softwareVolume(index, max);
        }

        public void requestTailCheck() { checkVolume.set(true); }
        public boolean pollTail(boolean followingPoll) { return checkVolume.getAndSet(false) || followingPoll; }
        public void limitTail(int limit) { ceiling.accumulateAndGet(Math.max(0, limit), Math::min); }
        public void muteTail() { ceiling.set(0); }
        public int tailLimit() { return ceiling.get(); }
        public long requestedMemoryEpoch() { return request == null ? -1 : request.memoryEpoch; }
        public void requestExplicitMute(Object token, long epoch, long memoryEpoch) {
            request = new TailRequest(token, epoch, memoryEpoch);
            muteTail();
        }
    }

    // nativeGetQueuedPlayerFrames includes ring, staged USB transfers and paused replay.
    // Releasing an attenuated hardware control is only safe after all three have
    // emptied and every admitted frame has settled as completed or explicitly dropped.
    public static boolean emptyEpoch(long accepted, long base, long completed, long dropped, long queued) {
        return new UsbFrameAccounting(accepted, base, completed, dropped, queued).isDrained();
    }

    public static boolean emptyEpoch(long accepted, long base, long completed, long queued) {
        return emptyEpoch(accepted, base, completed, 0L, queued);
    }

    // The hardware already attenuates to the requested step, except below its
    // floor. Fill only the missing attenuation; never compensate a quieter step.
    public static float hardwareResidual(float ratio, float floor) {
        if (!(floor > 0f && floor <= 1f && ratio > 0f && ratio <= 1f)) return 0f;
        return Math.min(1f, ratio * ratio / floor);
    }

    public static boolean needsVolumePause(boolean started, boolean wasHardware, boolean wantHardware,
                                    boolean dirty, float ratio) {
        // Ongoing hardware-to-hardware adjustments only use a verified control
        // transfer. The old test backend stopped and re-armed the whole USB bus.
        return started && ratio > 0f && (wantHardware || dirty) && !(wasHardware && wantHardware);
    }

    public static float softwareVolume(int current, int max) {
        if (current <= 0 || max <= 0) return 0f;
        float ratio = Math.min(1f, (float) current / max);
        return ratio * ratio;
    }

    public static boolean canRestore(
            boolean previouslyDirty,
            long accepted,
            long base,
            long completed,
            long dropped,
            long queued) {
        return !previouslyDirty || emptyEpoch(accepted, base, completed, dropped, queued);
    }

    public static boolean canRestore(boolean previouslyDirty, long accepted, long base, long completed, long queued) {
        return canRestore(previouslyDirty, accepted, base, completed, 0L, queued);
    }
}
