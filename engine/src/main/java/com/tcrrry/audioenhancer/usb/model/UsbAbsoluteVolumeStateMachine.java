package com.tcrrry.audioenhancer.usb.model;

import com.tcrrry.audioenhancer.usb.model.UsbVolumeEchoStateMachine.ObservationKind;
import java.util.Objects;

/**
 * Pure JVM level-triggered state machine for direct bidirectional absolute USB volume linkage
 * (matching v1.5.5 semantics without startup/step volume-protection clamps) plus independent
 * 0..100% local USB volume control when {@code systemVolumeLink} is disabled.
 *
 * <p>Zero Android, AudioTrack, AudioManager, UsbManager, threading, or reflection dependencies.
 */
public final class UsbAbsoluteVolumeStateMachine {
    public static final int LOCAL_MAX = 100;
    public static final int DEFAULT_INDEPENDENT_LEVEL = 20;
    public static final long PENDING_WRITE_SETTLE_NS = 250_000_000L;

    public record SystemReading(
            Object routeKey,
            String targetLabel,
            int min,
            int max,
            int rawIndex,
            boolean streamMuted,
            boolean writable,
            boolean independentMode) {

        public boolean usableSystemRoute() {
            return !independentMode
                    && routeKey != null
                    && min == 0
                    && max >= 1
                    && rawIndex >= min
                    && rawIndex <= max;
        }

        public int effectiveSystemLevel() {
            return (streamMuted || rawIndex <= 0) ? 0 : rawIndex;
        }

        public boolean sameRoute(SystemReading other) {
            return other != null
                    && independentMode == other.independentMode
                    && Objects.equals(routeKey, other.routeKey)
                    && min == other.min
                    && max == other.max
                    && writable == other.writable;
        }

        public boolean samePhysicalRoute(SystemReading other) {
            return other != null
                    && !independentMode
                    && !other.independentMode
                    && Objects.equals(routeKey, other.routeKey)
                    && min == other.min
                    && max == other.max;
        }
    }

    public record Snapshot(
            Object token,
            int value,
            int max,
            boolean following,
            boolean verified,
            boolean muted,
            String target) {
        public float ratio() {
            return muted || max <= 0 ? 0f : (float) value / max;
        }
    }

    public record Evaluation(Snapshot snapshot, boolean needsSystemWrite, int systemWriteIndex) {}

    private final UsbVolumeEchoStateMachine echo = new UsbVolumeEchoStateMachine();
    private long lease = Long.MIN_VALUE;
    private int value = DEFAULT_INDEPENDENT_LEVEL;
    private int max = LOCAL_MAX;
    private int localPercent = DEFAULT_INDEPENDENT_LEVEL;
    private boolean initialized;
    private boolean following;
    private SystemReading lastReading;
    private long pendingWriteDeadlineNs;
    private Object token = new Object();

    public void beginTrack(long nextLease) {
        token = new Object();
        if (nextLease == lease) {
            return;
        }
        lease = nextLease;
        initialized = false;
        following = false;
        value = DEFAULT_INDEPENDENT_LEVEL;
        max = LOCAL_MAX;
        localPercent = DEFAULT_INDEPENDENT_LEVEL;
        lastReading = null;
        pendingWriteDeadlineNs = 0L;
        echo.clear();
    }

    public boolean initialized() {
        return initialized;
    }

    public Snapshot currentSnapshot() {
        boolean aligned = following
                && lastReading != null
                && lastReading.writable()
                && !echo.writeSuppressed()
                && lastReading.effectiveSystemLevel() == value;
        String target = following && lastReading != null && lastReading.targetLabel() != null
                ? lastReading.targetLabel()
                : "";
        return new Snapshot(token, value, max, following, aligned, value <= 0, target);
    }

    /**
     * Evaluates an observation (poll, broadcast hint, startup, route switch, or mode toggle) and an
     * optional explicit user slider gesture. Purely level-triggered: identical current system facts
     * converge to the exact system level regardless of foreground/background state or event order.
     */
    public Evaluation evaluate(
            SystemReading now,
            Object gestureToken,
            int gestureMax,
            int requestedIndex,
            Integer rememberedIndependentPercent,
            long nowNs) {
        boolean hasValidGesture = gestureToken != null
                && gestureToken == token
                && gestureMax == max
                && requestedIndex >= 0
                && requestedIndex <= max;
        boolean usable = now != null && now.usableSystemRoute();

        if (!initialized) {
            initialized = true;
            if (usable) {
                following = true;
                max = now.max();
                value = now.effectiveSystemLevel();
                syncLocalPercentFromCurrent();
                lastReading = now;
            } else {
                following = false;
                max = LOCAL_MAX;
                int start = sanitizeIndependentStart(rememberedIndependentPercent);
                value = start;
                localPercent = start;
                lastReading = now != null && now.independentMode() ? now : null;
            }
            if (!hasValidGesture) {
                return new Evaluation(currentSnapshot(), false, 0);
            }
        } else if (usable) {
            boolean sameRoute = following && now.sameRoute(lastReading);
            if (!sameRoute) {
                token = new Object();
                hasValidGesture = false;
                echo.clear();
                pendingWriteDeadlineNs = 0L;
                following = true;
                max = now.max();
                value = now.effectiveSystemLevel();
                syncLocalPercentFromCurrent();
                lastReading = now;
            } else {
                reconcileSameSystemRoute(now, hasValidGesture, nowNs);
                lastReading = now;
            }
        } else {
            boolean wasFollowing = following;
            boolean prevIndep = lastReading != null && lastReading.independentMode();
            boolean curIndep = now != null && now.independentMode();
            if (wasFollowing || prevIndep != curIndep) {
                token = new Object();
                hasValidGesture = false;
                echo.clear();
                pendingWriteDeadlineNs = 0L;
                following = false;
                max = LOCAL_MAX;
                if (curIndep && !wasFollowing && rememberedIndependentPercent != null) {
                    localPercent = sanitizeIndependentStart(rememberedIndependentPercent);
                }
                value = localPercent;
            }
            lastReading = curIndep ? now : null;
        }

        if (!hasValidGesture) {
            return new Evaluation(currentSnapshot(), false, 0);
        }

        if (following && usable && now.writable()) {
            if (now.effectiveSystemLevel() == requestedIndex) {
                echo.clear();
                pendingWriteDeadlineNs = 0L;
                value = requestedIndex;
                syncLocalPercentFromCurrent();
                return new Evaluation(currentSnapshot(), false, 0);
            }
            return new Evaluation(currentSnapshot(), true, requestedIndex);
        }

        echo.clear();
        pendingWriteDeadlineNs = 0L;
        value = requestedIndex;
        if (following) {
            syncLocalPercentFromCurrent();
        } else {
            localPercent = requestedIndex;
        }
        return new Evaluation(currentSnapshot(), false, 0);
    }

    /**
     * Completes a system {@code setStreamVolume} write initiated for {@link Evaluation#needsSystemWrite()}.
     */
    public Snapshot onSystemWriteCompleted(
            SystemReading before,
            int requestedIndex,
            boolean wroteOk,
            SystemReading after,
            long nowNs) {
        boolean afterUsable = after != null && after.usableSystemRoute();
        if (!afterUsable || before == null || !after.sameRoute(before)) {
            token = new Object();
            echo.clear();
            pendingWriteDeadlineNs = 0L;
            if (afterUsable) {
                following = true;
                max = after.max();
                value = after.effectiveSystemLevel();
                syncLocalPercentFromCurrent();
                lastReading = after;
            } else {
                following = false;
                max = LOCAL_MAX;
                value = localPercent;
                lastReading = after != null && after.independentMode() ? after : null;
            }
            return currentSnapshot();
        }

        int beforeEffective = before.effectiveSystemLevel();
        int afterEffective = after.effectiveSystemLevel();
        lastReading = after;

        if (wroteOk && afterEffective == requestedIndex) {
            value = requestedIndex;
            syncLocalPercentFromCurrent();
            pendingWriteDeadlineNs = 0L;
            echo.onWriteAttempt(
                    lease, before.routeKey(), before.min(), before.max(),
                    beforeEffective, requestedIndex, true, after.rawIndex(), after.streamMuted(), false);
            return currentSnapshot();
        }

        if (wroteOk && afterEffective != beforeEffective) {
            // System accepted a clamped level (e.g. Safe Media Volume limit); stay 1:1 aligned with system.
            value = afterEffective;
            syncLocalPercentFromCurrent();
            pendingWriteDeadlineNs = 0L;
            echo.clear();
            return currentSnapshot();
        }

        // Write was either refused (DND SecurityException) or pending async AudioService commit.
        value = requestedIndex;
        syncLocalPercentFromCurrent();
        echo.onWriteAttempt(
                lease, before.routeKey(), before.min(), before.max(),
                beforeEffective, requestedIndex, wroteOk, after.rawIndex(), after.streamMuted(), false);
        pendingWriteDeadlineNs = wroteOk ? nowNs + PENDING_WRITE_SETTLE_NS : 0L;
        return currentSnapshot();
    }

    /**
     * Upper bound on gain during end-of-track draining of an already retiring AudioTrack.
     * Never raises a retiring tail above its final playing volume, while still honoring mutes/drops.
     */
    public int tailCeiling(SystemReading now) {
        if (now == null) {
            return Integer.MAX_VALUE;
        }
        if (!now.independentMode() && now.effectiveSystemLevel() == 0 && (now.streamMuted() || now.usableSystemRoute())) {
            return 0;
        }
        if (!following || !now.usableSystemRoute() || !now.samePhysicalRoute(lastReading)) {
            return Integer.MAX_VALUE;
        }
        return Math.min(value, now.effectiveSystemLevel());
    }

    public void retainTailAttenuation(Object appliedToken, int appliedValue, int appliedMax, SystemReading observed) {
        if (appliedToken != token || appliedMax != max || appliedValue < 0 || appliedValue > value) {
            return;
        }
        value = appliedValue;
        if (following) {
            syncLocalPercentFromCurrent();
        } else {
            localPercent = appliedValue;
        }
        if (observed != null && observed.usableSystemRoute() && observed.samePhysicalRoute(lastReading)) {
            lastReading = new SystemReading(
                    lastReading.routeKey(),
                    lastReading.targetLabel(),
                    lastReading.min(),
                    lastReading.max(),
                    observed.rawIndex(),
                    observed.streamMuted(),
                    lastReading.writable(),
                    false);
            echo.clearPendingOnly();
            pendingWriteDeadlineNs = 0L;
        }
    }

    private void reconcileSameSystemRoute(SystemReading now, boolean hasValidGesture, long nowNs) {
        int prevSys = lastReading.effectiveSystemLevel();
        int curSys = now.effectiveSystemLevel();
        if (hasValidGesture) {
            return;
        }
        if (echo.pendingWrite() != null) {
            int originSys = echo.pendingWrite().beforeLevel();
            if (pendingWriteDeadlineNs != 0L && nowNs - pendingWriteDeadlineNs >= 0L) {
                pendingWriteDeadlineNs = 0L;
                if (curSys != originSys || curSys != prevSys) {
                    // System moved (e.g. clamped by Safe Media Volume or external key): align 1:1.
                    echo.clear();
                    value = curSys;
                    syncLocalPercentFromCurrent();
                } else {
                    // System never moved at all (silent DND refusal): hold slider level locally
                    // until an external system volume change arrives.
                    echo.clearPendingOnly();
                }
                return;
            }
            if (curSys == prevSys) {
                // Still awaiting async AudioService readback within settle window; hold target value.
                return;
            }
            var dec = echo.observeSameRoute(
                    lease, now.routeKey(), now.min(), now.max(),
                    prevSys, now.rawIndex(), now.streamMuted());
            if (dec.kind() == ObservationKind.ABSORB_BASELINE_ONLY) {
                if (dec.writeSuppressedCleared()) {
                    pendingWriteDeadlineNs = 0L;
                    value = curSys;
                    syncLocalPercentFromCurrent();
                }
                return;
            }
            pendingWriteDeadlineNs = 0L;
            echo.clear();
            value = curSys;
            syncLocalPercentFromCurrent();
            return;
        }
        if (echo.writeSuppressed()) {
            if (curSys != prevSys) {
                // External hardware volume key or system panel moved STREAM_MUSIC: resume 1:1 tracking!
                echo.clear();
                value = curSys;
                syncLocalPercentFromCurrent();
            }
            return;
        }
        value = curSys;
        syncLocalPercentFromCurrent();
    }

    private void syncLocalPercentFromCurrent() {
        if (max > 0) {
            int pct = Math.round(100f * value / max);
            localPercent = Math.max(0, Math.min(LOCAL_MAX, pct));
        }
    }

    private static int sanitizeIndependentStart(Integer rememberedPercent) {
        if (rememberedPercent == null) {
            return DEFAULT_INDEPENDENT_LEVEL;
        }
        return Math.max(0, Math.min(LOCAL_MAX, rememberedPercent));
    }
}
