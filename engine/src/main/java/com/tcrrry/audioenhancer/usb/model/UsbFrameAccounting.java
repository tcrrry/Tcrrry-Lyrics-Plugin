package com.tcrrry.audioenhancer.usb.model;

/**
 * Immutable frame-lifecycle accounting for one native USB handle epoch.
 *
 * <p>Conservation law across an active native epoch (from {@code preparePlayerPcm} or
 * {@code flushPlayerPcm}): {@code accepted - base == completed + dropped + queued}.
 * <ul>
 *   <li>{@code accepted}: total PCM frames admitted into this AudioTrack epoch.</li>
 *   <li>{@code base}: accepted frames settled before an in-place handle reopen.</li>
 *   <li>{@code completed}: frames confirmed transmitted on the USB bus in the current handle
 *       (sole source of the real playback clock).</li>
 *   <li>{@code dropped}: frames explicitly settled as dropped by native in the current handle
 *       (negative marks an unverified, missing, or misaligned report and fails closed).</li>
 *   <li>{@code queued}: frames still waiting in native ring, staged USB transfers, or replay.</li>
 * </ul>
 */
public record UsbFrameAccounting(
        long accepted,
        long base,
        long completed,
        long dropped,
        long queued) {

    /**
     * Converts native {@code playerDroppedBytes} to whole output frames, failing closed
     * ({@code -1}) if the report is invalid, missing the field, negative, misaligned,
     * or disagrees with the negotiated output frame width.
     */
    public static long verifiedDroppedFrames(
            boolean reportValid,
            long droppedBytes,
            int outputFrameBytes,
            int reportedChannels,
            int reportedSubslotBytes) {
        if (!reportValid || droppedBytes < 0 || outputFrameBytes <= 0) return -1L;
        if (reportedChannels > 0 && reportedSubslotBytes > 0
                && (long) reportedChannels * reportedSubslotBytes != outputFrameBytes) {
            return -1L;
        }
        if (droppedBytes % outputFrameBytes != 0L) return -1L;
        return droppedBytes / outputFrameBytes;
    }

    /** Overflow-safe admitted frame count {@code accepted - base} for the current native epoch. */
    public long epochAccepted() {
        return base >= 0 && accepted >= base ? accepted - base : -1L;
    }

    /**
     * Overflow-safe un-settled frames {@code (accepted - base) - completed - dropped},
     * or {@code -1} if any counter is negative/unverified or exceeds {@code accepted - base}.
     */
    public long expectedQueued() {
        long epoch = epochAccepted();
        if (epoch < 0 || completed < 0 || dropped < 0 || completed > epoch) return -1L;
        long afterCompleted = epoch - completed;
        if (dropped > afterCompleted) return -1L;
        return afterCompleted - dropped;
    }

    /** True iff every admitted frame in this epoch is accounted for as completed, dropped, or queued. */
    public boolean isConsistent() {
        long expected = expectedQueued();
        return expected >= 0 && queued >= 0 && expected == queued;
    }

    /**
     * True iff the queue is empty and every admitted frame in this epoch has settled
     * as either confirmed played ({@code completed}) or explicitly dropped ({@code dropped}).
     */
    public boolean isDrained() {
        return queued == 0 && expectedQueued() == 0;
    }

    /**
     * True iff the queue is empty with zero dropped frames and all admitted frames
     * confirmed played on the USB bus.
     */
    public boolean isLosslesslyDrained() {
        return dropped == 0 && isDrained();
    }

    /**
     * Strict consistency check after pausing the transport: every frame is accounted for and
     * {@code base + completed} has not regressed below the last confirmed playback {@code head}.
     */
    public boolean isConsistentWithHead(long confirmedHead) {
        return isConsistent() && confirmedHead >= 0 && base + completed >= confirmedHead;
    }
}
