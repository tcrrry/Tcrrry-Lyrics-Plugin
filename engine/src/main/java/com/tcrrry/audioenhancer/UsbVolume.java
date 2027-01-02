package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.usb.UsbDacVolumeCoordinator;
import com.tcrrry.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.Evaluation;
import com.tcrrry.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.Snapshot;
import com.tcrrry.audioenhancer.usb.model.UsbAbsoluteVolumeStateMachine.SystemReading;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Thin adapter over {@link UsbAbsoluteVolumeStateMachine} owned by the serial USB control lane.
 * Directly synchronizes USB DAC gain and Android {@code STREAM_MUSIC} volume bidirectionally by
 * absolute level when linked, or controls an independent 0..100% scale when unlinked.
 */
public final class UsbVolume {
    interface SystemVolume {
        Reading read();
        void write(int index, BooleanSupplier current);
        default void write(int index, Reading expected, BooleanSupplier current) { write(index, current); }
    }

    static final class Reading {
        final Object route;
        final String target;
        final int min, max, index;
        final boolean mute, writable, independent;

        Reading(long route, String target, int min, int max, int index, boolean mute) {
            this(route == 0 ? null : Long.valueOf(route), target, min, max, index, mute, true, false);
        }
        Reading(Object route, String target, int min, int max, int index, boolean mute) {
            this(route, target, min, max, index, mute, true, false);
        }
        Reading(Object route, String target, int min, int max, int index, boolean mute, boolean writable) {
            this(route, target, min, max, index, mute, writable, false);
        }
        private Reading(Object route, String target, int min, int max, int index,
                        boolean mute, boolean writable, boolean independent) {
            this.route = route;
            this.target = target;
            this.min = min;
            this.max = max;
            this.index = index;
            this.mute = mute || (!independent && index <= 0);
            this.writable = writable;
            this.independent = independent;
        }

        static Reading independent() {
            return new Reading(null, null, 0, UsbAbsoluteVolumeStateMachine.LOCAL_MAX, 0, false, false, true);
        }

        boolean usable() {
            return !independent && route != null && min == 0 && max >= 1 && index >= min && index <= max;
        }

        boolean samePhysicalRoute(Reading other) {
            return other != null && !independent && !other.independent
                    && java.util.Objects.equals(route, other.route)
                    && min == other.min && max == other.max;
        }

        boolean sameRoute(Reading other) {
            return other != null && independent == other.independent
                    && java.util.Objects.equals(route, other.route)
                    && min == other.min && max == other.max
                    && writable == other.writable;
        }

        int level() { return mute ? 0 : index; }

        SystemReading toModelReading() {
            return new SystemReading(route, target, min, max, index, mute, writable, independent);
        }
    }

    public static final class View {
        public final Object token;
        public final long commandEpoch;
        public final int value, max;
        public final boolean following, verified, muted;
        public final String target;

        private View(Object token, int value, int max, boolean following,
                     boolean verified, boolean muted, String target, long commandEpoch) {
            this.commandEpoch = commandEpoch;
            this.token = token;
            this.value = value;
            this.max = max;
            this.following = following;
            this.verified = verified;
            this.muted = muted;
            this.target = target;
        }

        static View fromSnapshot(Snapshot s) {
            return new View(s.token(), s.value(), s.max(), s.following(), s.verified(), s.muted(), s.target(), -1L);
        }

        View command(long epoch) {
            return new View(token, value, max, following, verified, muted, target, epoch);
        }

        View attenuated(int index) {
            int level = Math.max(0, Math.min(index, value));
            return new View(token, level, max, following, verified && level == value, muted || level == 0, target, commandEpoch);
        }

        float ratio() { return muted || max <= 0 ? 0f : (float) value / max; }

        boolean matches(View v) {
            return v != null && token == v.token && value == v.value && max == v.max
                    && following == v.following && verified == v.verified && muted == v.muted;
        }
    }

    @FunctionalInterface
    interface IndependentLevelResolver {
        Integer resolveIndependentPercent();
    }

    private final AtomicReference<DacIdentity> persistenceIdentity;
    private final LongSupplier clock;
    private final IndependentLevelResolver independentResolver;
    private final UsbAbsoluteVolumeStateMachine machine = new UsbAbsoluteVolumeStateMachine();

    UsbVolume() { this(System::nanoTime, (IndependentLevelResolver) null, null); }
    UsbVolume(LongSupplier clock) { this(clock, (IndependentLevelResolver) null, null); }
    UsbVolume(UsbDacVolumeCoordinator memory, DacIdentity initialIdentity) {
        this.persistenceIdentity = new AtomicReference<>(initialIdentity);
        this.clock = System::nanoTime;
        this.independentResolver = () -> {
            DacIdentity id = this.persistenceIdentity.get();
            if (memory == null || id == null) return null;
            RestoreDecision d = memory.resolveInitialLevel(id, UsbAbsoluteVolumeStateMachine.LOCAL_MAX, true, false);
            return d.restoredFromMemory() ? (d.restoredMuted() ? 0 : d.level()) : null;
        };
    }
    private UsbVolume(LongSupplier clock, IndependentLevelResolver independentResolver, DacIdentity identity) {
        this.persistenceIdentity = new AtomicReference<>(identity);
        this.clock = clock;
        this.independentResolver = independentResolver;
    }

    DacIdentity persistenceIdentity() { return persistenceIdentity.get(); }
    boolean awaitingInitialization() { return !machine.initialized(); }

    void refinePersistenceIdentity(DacIdentity observed) {
        persistenceIdentity.updateAndGet(current -> DacIdentity.refine(current, observed));
    }

    DacIdentity resolvePersistenceIdentity(Supplier<DacIdentity> probe) {
        DacIdentity current = persistenceIdentity.get();
        if (current == null || current.serialNumber() == null) {
            refinePersistenceIdentity(probe.get());
            current = persistenceIdentity.get();
        }
        return current;
    }

    void beginTrack(long newLease) {
        machine.beginTrack(newLease);
    }

    private static Reading read(SystemVolume system) {
        try { return system.read(); }
        catch (RuntimeException | LinkageError ignored) { return null; }
    }

    int tailCeiling(Reading now) {
        return machine.tailCeiling(now == null ? null : now.toModelReading());
    }

    void retainTailAttenuation(View applied, Reading observed) {
        if (applied == null) return;
        machine.retainTailAttenuation(
                applied.token, applied.value, applied.max, observed == null ? null : observed.toModelReading());
    }

    View update(SystemVolume system, View gesture, int index, BooleanSupplier current) {
        if (!current.getAsBoolean()) return null;
        Reading now = read(system);
        if (!current.getAsBoolean()) return null;
        SystemReading modelNow = now == null ? null : now.toModelReading();
        Integer rememberedIndependent = (now != null && now.independent && independentResolver != null)
                ? independentResolver.resolveIndependentPercent()
                : null;
        long nowNs = clock.getAsLong();
        Evaluation eval = machine.evaluate(
                modelNow,
                gesture != null ? gesture.token : null,
                gesture != null ? gesture.max : -1,
                index,
                rememberedIndependent,
                nowNs);
        if (!eval.needsSystemWrite()) {
            return current.getAsBoolean() ? View.fromSnapshot(eval.snapshot()) : null;
        }
        if (!current.getAsBoolean()) return null;
        boolean wrote = false;
        try {
            system.write(eval.systemWriteIndex(), now, current);
            wrote = true;
        } catch (RuntimeException | LinkageError ignored) {
            // DND or policy refused setStreamVolume; state machine applies user drag locally.
        }
        Reading after = read(system);
        if (!current.getAsBoolean()) return null;
        Snapshot done = machine.onSystemWriteCompleted(
                modelNow,
                eval.systemWriteIndex(),
                wrote,
                after == null ? null : after.toModelReading(),
                clock.getAsLong());
        return current.getAsBoolean() ? View.fromSnapshot(done) : null;
    }
}
