package com.tcrrry.audioenhancer.usb.model;

import java.nio.ByteBuffer;
import java.util.EnumSet;

/** One streaming track. The adapter serializes transitions with its route proof under one lock. */
public final class UsbPcmTrackGuardStateMachine {
    public enum Write { OUTER, NESTED, CONFLICT, DENIED }
    private enum Flag { STOPPING, REBUILDING, RELEASED, ADMISSION_DENIED, VERIFY_DRAIN, REQUIRE_BOUNDARY }

    private final boolean streaming;
    private final EnumSet<Flag> flags = EnumSet.noneOf(Flag.class);
    private long writer, activity, acceptedBytes;
    private Object pendingSource;
    private int pendingStart, pendingEnd;
    private long waitingSince, lastPin;
    private boolean waiting, pinned;

    public UsbPcmTrackGuardStateMachine(boolean streaming) {
        this.streaming = streaming;
    }

    public void denyAdmission() { flags.add(Flag.ADMISSION_DENIED); }
    public boolean admissionDenied() { return flags.contains(Flag.ADMISSION_DENIED); }
    public boolean rebuilding() { return flags.contains(Flag.REBUILDING); }
    public boolean released() { return flags.contains(Flag.RELEASED); }
    public boolean writing() { return writer != 0; }
    public boolean hasQueuedBytes() { return acceptedBytes != 0; }
    public boolean needsDrainProof() { return flags.contains(Flag.VERIFY_DRAIN); }

    public void setRebuilding(boolean value) {
        if (value) flags.add(Flag.REBUILDING);
        else flags.remove(Flag.REBUILDING);
    }

    public boolean isClean() {
        return !writing() && !flags.contains(Flag.REQUIRE_BOUNDARY)
                && pendingSource == null && !flags.contains(Flag.STOPPING);
    }

    public boolean dormant() {
        return activity == 0 && !hasQueuedBytes() && isClean() && !needsDrainProof() && !rebuilding();
    }

    private boolean blocked() {
        return rebuilding() || released() || flags.contains(Flag.STOPPING);
    }

    public boolean playAttempt() {
        activity++;
        return !blocked();
    }

    public void stop() {
        resetWait();
        flags.add(Flag.STOPPING);
        flags.add(Flag.VERIFY_DRAIN);
        activity++;
    }

    public void beginRelease() {
        setRebuilding(true);
        activity++;
    }

    public void releaseConfirmed() {
        flags.add(Flag.RELEASED);
        if (!writing()) clearQueue();
    }

    // A platform overload may call another overload on the same thread.
    // Only the outer return certifies consumption. A second writer invalidates the range.
    public Write beginWrite(long callerId) {
        if (blocked() || admissionDenied()) return Write.DENIED;
        activity++;
        if (writing()) {
            if (writer == callerId) return Write.NESTED;
            flags.add(Flag.REQUIRE_BOUNDARY);
            return Write.CONFLICT;
        }
        if (callerId <= 0) throw new IllegalArgumentException("callerId");
        writer = callerId;
        return Write.OUTER;
    }

    public void finishWrite(Object source, int start, int count, int accepted) {
        if (!writing()) throw new IllegalStateException("No writer");
        writer = 0;
        if (released()) clearQueue();
        else account(source, start, count, accepted);
    }

    // The PCM payload is never identity. Exact object identity or the same
    // array backing/range is sufficient; unrelated direct views require a
    // real host boundary unless a future sink adapter supplies a stable token.
    private boolean continuesRange(Object source, int start) {
        if (start != pendingStart) return false;
        if (source == pendingSource) return true;
        if (!(pendingSource instanceof ByteBuffer a) || !(source instanceof ByteBuffer b)
                || !a.hasArray() || !b.hasArray()) return false;
        return a.array() == b.array() && a.arrayOffset() == b.arrayOffset()
                && a.capacity() == b.capacity() && a.limit() == b.limit();
    }

    // ByteBuffer positions are bytes. Array offsets and results are elements.
    // Only a contiguous retry of the same range can retire a partial write.
    // Interleaved sources require an explicit flush/stop/release boundary.
    private void account(Object source, int start, int count, int accepted) {
        if (accepted < 0 || accepted > count || start < 0 || start > Integer.MAX_VALUE - count) {
            flags.add(Flag.REQUIRE_BOUNDARY);
            return;
        }
        acceptedBytes += (long) accepted * (source instanceof short[] ? 2 : source instanceof float[] ? 4 : 1);
        if (flags.contains(Flag.REQUIRE_BOUNDARY)) return;
        if (pendingSource != null && !continuesRange(source, start)) {
            flags.add(Flag.REQUIRE_BOUNDARY);
            return;
        }
        pendingEnd = Math.max(pendingEnd, start + count);
        pendingStart = start + accepted;
        pendingSource = pendingStart < pendingEnd ? source : null;
        if (pendingSource == null) pendingEnd = 0;
    }

    /** A nonpositive frame size means no linear PCM completion proof is available. */
    public boolean playedQueue(int frameBytes, int playbackHead) {
        return !hasQueuedBytes() || frameBytes > 0 && acceptedBytes % frameBytes == 0
                && Integer.toUnsignedLong(playbackHead) >= acceptedBytes / frameBytes;
    }

    public long beforeFlush() {
        return !streaming || writing() ? -1 : activity;
    }

    public boolean flushed(long before, boolean receipt) {
        if (!receipt || !streaming || before < 0 || activity != before || writing()) return false;
        clearQueue();
        return true;
    }

    private void clearQueue() {
        flags.remove(Flag.REQUIRE_BOUNDARY);
        flags.remove(Flag.VERIFY_DRAIN);
        flags.remove(Flag.STOPPING);
        pendingSource = null;
        pendingStart = pendingEnd = 0;
        acceptedBytes = 0;
        resetWait();
    }

    public void resetWait() {
        waiting = pinned = false;
    }

    public boolean retryPin(long nowNs) {
        if (pinned && nowNs - lastPin < 80_000_000L) return false;
        pinned = true;
        lastPin = nowNs;
        return true;
    }

    /** Expiry requests track rebuild. It never clears the ownership guard. */
    public boolean routeExpired(long nowNs) {
        if (!waiting) {
            waitingSince = nowNs;
            waiting = true;
        }
        return nowNs - waitingSince >= 3_500_000_000L;
    }
}
