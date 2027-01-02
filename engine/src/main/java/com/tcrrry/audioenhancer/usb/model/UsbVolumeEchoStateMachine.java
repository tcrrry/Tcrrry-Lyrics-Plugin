package com.tcrrry.audioenhancer.usb.model;

import java.util.Objects;

/**
 * Pure JVM tracker for plugin-initiated Android media-volume writes.
 *
 * <p>Records the exact route, lease, target level, and command sequence whenever a plugin
 * {@code setStreamVolume} write is not immediately confirmed by readback, so a delayed ROM
 * readback or {@code VOLUME_CHANGED_ACTION} echo updates only the observed system baseline
 * instead of authorizing an unrequested volume increase, double attenuation, or memory commit.
 */
public final class UsbVolumeEchoStateMachine {
    public record PendingWrite(
            long lease,
            Object route,
            int min,
            int max,
            int beforeLevel,
            int lastObservedLevel,
            int targetLevel,
            long commandSeq,
            boolean automatic) {
        public boolean matchesRoute(
                long currentLease, Object currentRoute, int currentMin, int currentMax) {
            return lease == currentLease
                    && currentRoute != null
                    && Objects.equals(route, currentRoute)
                    && min == currentMin
                    && max == currentMax;
        }
    }

    public enum ObservationKind {
        NORMAL,
        ABSORB_BASELINE_ONLY
    }

    public record ObservationDecision(ObservationKind kind, boolean writeSuppressedCleared) {}

    private long commandSeq;
    private PendingWrite pending;
    private boolean writeSuppressed;

    public boolean writeSuppressed() {
        return writeSuppressed;
    }

    public PendingWrite pendingWrite() {
        return pending;
    }

    public long lastCommandSeq() {
        return commandSeq;
    }

    public void clear() {
        pending = null;
        writeSuppressed = false;
    }

    public void clearPendingOnly() {
        pending = null;
    }

    public void onWriteAttempt(
            long lease,
            Object route,
            int min,
            int max,
            int beforeLevel,
            int targetLevel,
            boolean wrote,
            int afterLevel,
            boolean afterMute,
            boolean automatic) {
        long seq = ++commandSeq;
        int effectiveAfter = afterMute ? 0 : afterLevel;
        if (wrote && effectiveAfter == targetLevel) {
            pending = null;
            writeSuppressed = false;
            return;
        }
        writeSuppressed = true;
        if (wrote && route != null && effectiveAfter != targetLevel) {
            pending = new PendingWrite(
                    lease, route, min, max, beforeLevel, effectiveAfter, targetLevel, seq, automatic);
        } else {
            pending = null;
        }
    }

    /**
     * Reconciles a same-route system volume observation against any pending unconfirmed write.
     *
     * <p>When a delayed echo of our own write cannot be ruled out, returns
     * {@link ObservationKind#ABSORB_BASELINE_ONLY} so the caller updates only the observed system
     * baseline without changing DAC gain or marking a step as confirmed user input.
     */
    public ObservationDecision observeSameRoute(
            long lease,
            Object route,
            int min,
            int max,
            int prevLevel,
            int curLevel,
            boolean curMute) {
        PendingWrite current = pending;
        if (current == null) {
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        if (!current.matchesRoute(lease, route, min, max)) {
            pending = null;
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        int effectiveCur = curMute ? 0 : curLevel;
        int target = current.targetLevel();
        if (curMute && target > 0) {
            pending = null;
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        if (effectiveCur == prevLevel) {
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        if (current.lastObservedLevel() < target) {
            if (effectiveCur > prevLevel && effectiveCur <= target) {
                if (effectiveCur == target) {
                    pending = null;
                    writeSuppressed = false;
                    return new ObservationDecision(ObservationKind.ABSORB_BASELINE_ONLY, true);
                }
                pending = new PendingWrite(
                        current.lease(),
                        current.route(),
                        current.min(),
                        current.max(),
                        current.beforeLevel(),
                        effectiveCur,
                        target,
                        current.commandSeq(),
                        current.automatic());
                return new ObservationDecision(ObservationKind.ABSORB_BASELINE_ONLY, false);
            }
            pending = null;
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        if (current.lastObservedLevel() > target) {
            if (effectiveCur < prevLevel && effectiveCur == target) {
                pending = null;
                writeSuppressed = false;
                return new ObservationDecision(ObservationKind.ABSORB_BASELINE_ONLY, true);
            }
            pending = null;
            return new ObservationDecision(ObservationKind.NORMAL, false);
        }
        pending = null;
        return new ObservationDecision(ObservationKind.NORMAL, false);
    }
}
