package com.tcrrry.audioenhancer.usb.model;

/**
 * Pure JVM per-AudioTrack admission, conflict, and deferred-play state machine.
 *
 * <p>Preserves a temporarily blocked {@code play()} intent on an eligible USB exclusive
 * track while a late-discovered legacy platform track is releasing, tagging each deferred
 * play claim with a monotonic per-track control sequence so {@code pause()}, {@code stop()},
 * {@code release()}, revocation, explicit {@code play()}, or route generation changes
 * invalidate any in-flight deferred play before playback state is mutated.
 */
public final class UsbRouteTicketStateMachine implements UsbRouteTypes {
    public enum Kind { UNDECIDED, PLATFORM, CONTROLLED }

    private record State(
            long generation,
            Mode mode,
            Kind kind,
            boolean blocked,
            boolean released,
            boolean initializedObserved,
            boolean mayOwnPcm,
            boolean lateOwner,
            long controlSeq,
            long pendingDeferredSeq,
            long activeDeferredSeq) {}

    private State state;
    private int inFlight;

    public UsbRouteTicketStateMachine(
            long generation,
            Mode mode,
            boolean blocked,
            boolean mayOwnPcm,
            boolean initializedObserved) {
        this.state = new State(
                generation,
                mode,
                Kind.UNDECIDED,
                blocked,
                false,
                initializedObserved,
                mayOwnPcm,
                false,
                0L,
                0L,
                0L);
    }

    public long generation() { return state.generation(); }
    public Mode mode() { return state.mode(); }
    public Kind kind() { return state.kind(); }
    public boolean blocked() { return state.blocked(); }
    public boolean released() { return state.released(); }
    public boolean initializedObserved() { return state.initializedObserved(); }
    public boolean mayOwnPcm() { return state.mayOwnPcm(); }
    public boolean lateOwner() { return state.lateOwner(); }
    public boolean deferredPlay() { return state.pendingDeferredSeq() > 0L; }
    public long controlSeq() { return state.controlSeq(); }
    public long activeDeferredSeq() { return state.activeDeferredSeq(); }
    public int inFlight() { return inFlight; }

    public boolean ownsResources(boolean hasRawPlatformLease) {
        return inFlight != 0 || !state.released() && (state.mayOwnPcm() || hasRawPlatformLease);
    }

    public void setKind(Kind kind) {
        state = new State(state.generation(), state.mode(), kind, state.blocked(), state.released(),
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                state.controlSeq(), state.pendingDeferredSeq(), state.activeDeferredSeq());
    }

    public void observeInitialized(boolean initialized) {
        if (!initialized || state.initializedObserved()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                true, state.mayOwnPcm(), state.lateOwner(),
                state.controlSeq(), state.pendingDeferredSeq(), state.activeDeferredSeq());
    }

    public void markMayOwnPcm() {
        if (state.mayOwnPcm()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                state.initializedObserved(), true, state.lateOwner(),
                state.controlSeq(), state.pendingDeferredSeq(), state.activeDeferredSeq());
    }

    public void markLateOwner() {
        if (state.lateOwner()) return;
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                state.initializedObserved(), state.mayOwnPcm(), true,
                state.controlSeq() + 1L, 0L, 0L);
    }

    public void revokeAdmission() {
        state = new State(state.generation(), state.mode(), state.kind(), true, state.released(),
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                state.controlSeq() + 1L, 0L, 0L);
    }

    public void unblockCommittedPending(long token, boolean hasRawPlatformLease) {
        if (state.generation() == token && !ownsResources(hasRawPlatformLease) && !state.released()) {
            state = new State(state.generation(), state.mode(), state.kind(), false, false,
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                    state.controlSeq(), state.pendingDeferredSeq(), state.activeDeferredSeq());
        }
    }

    public void markReleased() {
        state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), true,
                state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                state.controlSeq() + 1L, 0L, 0L);
    }

    public void onControl(String method) {
        if ("pause".equals(method) || "stop".equals(method)) {
            state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                    state.controlSeq() + 1L, 0L, 0L);
        }
    }

    /**
     * Records a deferred play intent when an eligible EXCLUSIVE controlled track is
     * temporarily blocked solely because an incompatible legacy owner has not released yet.
     *
     * @return {@code true} if the caller should set {@code pending.play = true} instead.
     */
    public boolean recordConflictingPlay(
            boolean hasPending,
            boolean managed,
            Phase phase,
            long currentGeneration,
            Kind resolvedKind) {
        if (state.blocked() || state.released() || state.mode() != Mode.EXCLUSIVE
                || phase != Phase.STABLE || state.generation() != currentGeneration
                || resolvedKind != Kind.CONTROLLED) {
            return false;
        }
        if (hasPending) {
            return true;
        }
        if (managed) {
            long nextSeq = state.controlSeq() + 1L;
            state = new State(state.generation(), state.mode(), state.kind(), false, false,
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                    nextSeq, nextSeq, 0L);
        }
        return false;
    }

    /**
     * Enters an admitted play or write call, atomically claiming any valid deferred play
     * grant as a monotonic per-track control sequence ({@code > 0}) that must be verified
     * and consumed via {@link #confirmDeferredPlay(long, Phase, long)} inside the session
     * playback-state synchronization boundary.
     */
    public long enter(Kind resolvedKind, boolean isPlayCall, boolean hasPending, long currentGeneration) {
        boolean nextMayOwnPcm = state.mayOwnPcm() || !hasPending;
        if (isPlayCall) {
            state = new State(state.generation(), state.mode(), resolvedKind, state.blocked(), state.released(),
                    state.initializedObserved(), nextMayOwnPcm, state.lateOwner(),
                    state.controlSeq() + 1L, 0L, 0L);
            inFlight++;
            return 0L;
        }
        long claimedSeq = 0L;
        if (state.pendingDeferredSeq() > 0L
                && state.pendingDeferredSeq() == state.controlSeq()
                && !state.blocked()
                && !state.released()
                && state.generation() == currentGeneration) {
            claimedSeq = state.pendingDeferredSeq();
        }
        long nextActive = claimedSeq > 0L ? claimedSeq : state.activeDeferredSeq();
        state = new State(state.generation(), state.mode(), resolvedKind, state.blocked(), state.released(),
                state.initializedObserved(), nextMayOwnPcm, state.lateOwner(),
                state.controlSeq(), 0L, nextActive);
        inFlight++;
        return claimedSeq;
    }

    /**
     * Verifies and consumes a previously claimed deferred play grant at the playback-state
     * synchronization boundary. Returns {@code true} only if no pause, stop, release, explicit
     * play, admission revocation, or route generation/phase transition invalidated {@code grantSeq}.
     */
    public boolean confirmDeferredPlay(long grantSeq, Phase currentPhase, long currentGeneration) {
        if (grantSeq <= 0L) {
            return false;
        }
        boolean valid = state.activeDeferredSeq() == grantSeq
                && state.controlSeq() == grantSeq
                && !state.blocked()
                && !state.released()
                && currentPhase == Phase.STABLE
                && state.generation() == currentGeneration
                && state.mode() == Mode.EXCLUSIVE
                && state.kind() == Kind.CONTROLLED;
        if (state.activeDeferredSeq() == grantSeq) {
            state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                    state.controlSeq(), state.pendingDeferredSeq(), 0L);
        }
        return valid;
    }

    public void abortDeferredPlay(long grantSeq) {
        if (grantSeq > 0L && state.activeDeferredSeq() == grantSeq) {
            state = new State(state.generation(), state.mode(), state.kind(), state.blocked(), state.released(),
                    state.initializedObserved(), state.mayOwnPcm(), state.lateOwner(),
                    state.controlSeq(), state.pendingDeferredSeq(), 0L);
        }
    }

    public void leave() {
        if (inFlight <= 0) {
            throw new IllegalStateException("Unbalanced leave on USB route ticket");
        }
        inFlight--;
    }
}
