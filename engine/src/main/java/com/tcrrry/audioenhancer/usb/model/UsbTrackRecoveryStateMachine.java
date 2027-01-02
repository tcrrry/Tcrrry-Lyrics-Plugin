package com.tcrrry.audioenhancer.usb.model;

import java.util.Objects;

/**
 * Pure JVM state machine governing bounded host {@code AudioTrack} recovery rebuilds after
 * recoverable USB exclusive transport or volume-safety failures.
 *
 * <p>Zero Android, JNI, or reflection dependencies. Enforces:
 * <ul>
 *   <li>Fail-closed refusal on detach, permission loss, disabled mode, quarantine, Dolby bypass,
 *       unplayable open/format failures, or non-playing host tracks.</li>
 *   <li>At-most-once host track rebuild per failed native stream instance.</li>
 *   <li>Bounded waiting while native handle closure and close-barrier verification finish.</li>
 *   <li>True sliding-window rebuild budget ({@value #MAX_REBUILDS_PER_WINDOW} per any 30 s)
 *       with minimum 150 ms backoff, strictly scoped to one confirmed physical DAC attachment.</li>
 * </ul>
 */
public final class UsbTrackRecoveryStateMachine {
    public static final int MAX_REBUILDS_PER_WINDOW = 3;
    public static final long WINDOW_NS = 30_000_000_000L;
    public static final long MIN_BACKOFF_NS = 150_000_000L;
    public static final long MAX_CLOSE_WAIT_NS = 4_000_000_000L;

    public enum FailureKind {
        NONE(false),
        SAME_HANDLE_REARM_FAILED(true),
        FRESH_OPEN_BLOCKED(true),
        START_RESTART_FAILED(true),
        STALL_RECOVERY_FAILED(true),
        HARDWARE_VOLUME_FAILED(true),
        TRANSPORT_ERROR(true),
        NON_RECOVERABLE(false);

        private final boolean recoverable;

        FailureKind(boolean recoverable) {
            this.recoverable = recoverable;
        }

        public boolean recoverable() {
            return recoverable;
        }
    }

    public enum Decision {
        REBUILD_HOST_TRACK,
        WAIT_CLOSE,
        WAIT_BACKOFF,
        DECLINE_NOT_RECOVERABLE,
        DECLINE_ALREADY_REBUILT,
        DECLINE_BUDGET_EXHAUSTED
    }

    public record RebuildFacts(
            int deviceId,
            String devicePath,
            long attachmentEpoch,
            long streamId,
            FailureKind failureKind,
            boolean exclusiveEnabled,
            boolean deviceAttachedAndPermitted,
            boolean routeQuarantined,
            boolean nativeDolbyBypass,
            boolean streamRetiredForDisable,
            boolean hostPlaying,
            boolean closeInProgress) {}

    private record AttachmentKey(int deviceId, String path, long epoch) {}

    private record FailedStream(long streamId, FailureKind kind) {}

    /** Immutable 3-slot sliding-window timestamp ledger (chronological: oldest -> newest). */
    private record RebuildBudget(int count, long oldestNs, long middleNs, long newestNs) {
        static final RebuildBudget EMPTY = new RebuildBudget(0, 0L, 0L, 0L);

        long lastRebuildNs() {
            return switch (count) {
                case 1 -> oldestNs;
                case 2 -> middleNs;
                case 3 -> newestNs;
                default -> 0L;
            };
        }

        RebuildBudget prune(long nowNs) {
            if (count == 0) return EMPTY;
            int kept = 0;
            long k0 = 0L, k1 = 0L, k2 = 0L;
            for (int i = 0; i < count; i++) {
                long ts = i == 0 ? oldestNs : (i == 1 ? middleNs : newestNs);
                if (!elapsedAtLeast(nowNs, ts, WINDOW_NS)) {
                    if (kept == 0) k0 = ts;
                    else if (kept == 1) k1 = ts;
                    else k2 = ts;
                    kept++;
                }
            }
            return kept == count ? this : new RebuildBudget(kept, k0, k1, k2);
        }

        RebuildBudget record(long nowNs) {
            return switch (count) {
                case 0 -> new RebuildBudget(1, nowNs, 0L, 0L);
                case 1 -> new RebuildBudget(2, oldestNs, nowNs, 0L);
                case 2 -> new RebuildBudget(3, oldestNs, middleNs, nowNs);
                default -> throw new IllegalStateException("rebuild budget full");
            };
        }
    }

    private record WindowState(
            AttachmentKey attachment,
            RebuildBudget budget,
            long lastRebuiltStreamId,
            long closeWaitStreamId,
            long closeWaitStartNs) {

        static WindowState fresh(AttachmentKey key) {
            return new WindowState(key, RebuildBudget.EMPTY, 0L, 0L, 0L);
        }

        WindowState withBudget(RebuildBudget nextBudget) {
            return new WindowState(
                    attachment, nextBudget, lastRebuiltStreamId, closeWaitStreamId, closeWaitStartNs);
        }

        WindowState withCloseWait(RebuildBudget nextBudget, long streamId, long startNs) {
            return new WindowState(attachment, nextBudget, lastRebuiltStreamId, streamId, startNs);
        }

        WindowState clearCloseWait(RebuildBudget nextBudget) {
            if (closeWaitStreamId == 0L && closeWaitStartNs == 0L && budget.equals(nextBudget)) {
                return this;
            }
            return new WindowState(attachment, nextBudget, lastRebuiltStreamId, 0L, 0L);
        }
    }

    private WindowState window;
    private FailedStream lastFailure;
    private long nextStreamId = 1L;

    public long nextStreamId() {
        return nextStreamId++;
    }

    public int rebuildsInWindow() {
        return window == null ? 0 : window.budget.count;
    }

    public int rebuildsInWindow(long nowNs) {
        return window == null ? 0 : window.budget.prune(nowNs).count;
    }

    public void reset() {
        window = null;
        lastFailure = null;
    }

    public void observeAttachment(int deviceId, String path, long epoch) {
        AttachmentKey key = new AttachmentKey(deviceId, path, epoch);
        if (window != null && !Objects.equals(window.attachment, key)) {
            window = WindowState.fresh(key);
        }
    }

    public void recordFailure(long streamId, FailureKind kind) {
        if (streamId <= 0L) return;
        FailureKind normalized = kind == null ? FailureKind.NON_RECOVERABLE : kind;
        if (lastFailure != null && lastFailure.streamId == streamId
                && lastFailure.kind == FailureKind.NON_RECOVERABLE) {
            return;
        }
        lastFailure = new FailedStream(streamId, normalized);
    }

    public FailureKind failureKindFor(
            long streamId, boolean streamFailed, boolean streamReady, boolean streamDetached) {
        if (!streamFailed || streamId <= 0L) return FailureKind.NONE;
        if (streamDetached) return FailureKind.NON_RECOVERABLE;
        if (lastFailure != null && lastFailure.streamId == streamId) {
            return lastFailure.kind;
        }
        return streamReady ? FailureKind.TRANSPORT_ERROR : FailureKind.NON_RECOVERABLE;
    }

    public static FailureKind classifyNativeTerminalFailure(
            String nativeAction, boolean reportValid, boolean deviceOnline) {
        if (!reportValid || !deviceOnline || "StopPreserveIntent".equals(nativeAction)) {
            return FailureKind.NON_RECOVERABLE;
        }
        if ("FreshOpen".equals(nativeAction)) return FailureKind.FRESH_OPEN_BLOCKED;
        if ("SameHandleRearm".equals(nativeAction)) return FailureKind.SAME_HANDLE_REARM_FAILED;
        return FailureKind.TRANSPORT_ERROR;
    }

    public Decision evaluateAndClaimRebuild(RebuildFacts facts, long nowNs) {
        if (facts == null
                || !facts.exclusiveEnabled()
                || !facts.deviceAttachedAndPermitted()
                || facts.routeQuarantined()
                || facts.nativeDolbyBypass()
                || facts.streamRetiredForDisable()
                || !facts.hostPlaying()
                || facts.streamId() <= 0L
                || facts.failureKind() == null
                || !facts.failureKind().recoverable()) {
            return Decision.DECLINE_NOT_RECOVERABLE;
        }

        AttachmentKey key = new AttachmentKey(facts.deviceId(), facts.devicePath(), facts.attachmentEpoch());
        WindowState cur = window != null && Objects.equals(window.attachment, key)
                ? window : WindowState.fresh(key);

        if (cur.lastRebuiltStreamId == facts.streamId()) {
            window = cur;
            return Decision.DECLINE_ALREADY_REBUILT;
        }

        RebuildBudget pruned = cur.budget.prune(nowNs);
        if (pruned.count >= MAX_REBUILDS_PER_WINDOW) {
            window = cur.withBudget(pruned);
            return Decision.DECLINE_BUDGET_EXHAUSTED;
        }

        if (facts.closeInProgress()) {
            long waitStart = cur.closeWaitStreamId == facts.streamId() ? cur.closeWaitStartNs : nowNs;
            window = cur.withCloseWait(pruned, facts.streamId(), waitStart);
            return elapsedAtLeast(nowNs, waitStart, MAX_CLOSE_WAIT_NS)
                    ? Decision.DECLINE_NOT_RECOVERABLE
                    : Decision.WAIT_CLOSE;
        }

        if (pruned.count > 0 && !elapsedAtLeast(nowNs, pruned.lastRebuildNs(), MIN_BACKOFF_NS)) {
            window = cur.clearCloseWait(pruned);
            return Decision.WAIT_BACKOFF;
        }

        window = new WindowState(key, pruned.record(nowNs), facts.streamId(), 0L, 0L);
        return Decision.REBUILD_HOST_TRACK;
    }

    private static boolean elapsedAtLeast(long nowNs, long startNs, long thresholdNs) {
        if (nowNs < startNs) return false;
        long diff = nowNs - startNs;
        return diff < 0L || diff >= thresholdNs;
    }
}
