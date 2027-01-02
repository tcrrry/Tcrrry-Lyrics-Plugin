package com.tcrrry.audioenhancer.usb.model;

/** Serialized under the authority monitor, except for platform observations
 * published after querying the service outside the monitor. */
public final class UsbRoutePhaseStateMachine implements UsbRouteTypes {
    private record Route(Mode actual, Mode desired, Phase phase, long generation) {}
    private Route route = new Route(Mode.NATIVE, Mode.NATIVE, Phase.STABLE, 0);
    private int creating, calls, lateOwners;
    private boolean trustedBaseline;
    private long observationEpoch;
    private String failure;
    private volatile String platformWait;

    public Mode actual() { return route.actual(); }
    public Mode desired() { return route.desired(); }
    public Phase phase() { return route.phase(); }
    public long generation() { return route.generation(); }
    public String platformWait() { return platformWait; }
    public void platformWait(String status) { platformWait = status; }
    public String failure() { return failure; }
    public void hookStatus(String message) { failure = message; }
    public boolean trustedBaseline() { return trustedBaseline; }
    public long observationEpoch() { return observationEpoch; }
    public boolean requireQuiet() { return !trustedBaseline || desired() == Mode.SYSTEM_MIXER; }
    public void confirmQuietBaseline() { trustedBaseline = true; }
    public void confirmQuietBaseline(long expectedEpoch) {
        if (observationEpoch == expectedEpoch && phase() != Phase.CLOSED) trustedBaseline = true;
    }
    public void observationLost() { trustedBaseline = false; observationEpoch++; }
    public void beginCreation() { creating++; }
    public void finishCreation() { creating--; }
    public void enter() { calls++; }
    public void leave() { calls--; }
    public void lateOwner() { lateOwners++; }
    public void releaseLateOwner() { lateOwners--; }
    public boolean awaitingLateRelease() { return phase() == Phase.STABLE && lateOwners != 0; }
    public boolean idle() { return creating == 0 && calls == 0; }
    public boolean writing() { return calls != 0; }
    public boolean creating() { return creating != 0; }
    public boolean nativeOnly() { return desired() == Mode.NATIVE && actual() == Mode.NATIVE; }

    public long request(Mode target) {
        if (phase() == Phase.CLOSED) throw new IllegalStateException("USB 路由已关闭");
        if (phase() == Phase.STABLE ? target == actual() : desired() == target && phase() != Phase.FAILED)
            return generation();
        platformWait = failure = null;
        route = new Route(actual(), target, Phase.QUIESCING, generation() + 1);
        return generation();
    }

    public boolean quiescent(long token) {
        return token == generation() && (phase() == Phase.QUIESCING || phase() == Phase.STARTING) && idle();
    }

    public boolean start(long token) {
        if (!quiescent(token)) return false;
        route = new Route(actual(), desired(), Phase.STARTING, token);
        return true;
    }

    public boolean commit(long token) {
        if (!quiescent(token) || phase() != Phase.STARTING) return false;
        route = new Route(desired(), desired(), Phase.STABLE, token);
        platformWait = failure = null;
        return true;
    }

    public void fail(long token, String message) {
        if (token != generation() || phase() == Phase.CLOSED) return;
        route = new Route(actual(), desired(), Phase.FAILED, token);
        failure = message;
    }

    public boolean canRestore(long token) {
        return token == generation() && phase() == Phase.FAILED && (actual() == Mode.NATIVE || idle());
    }

    public void restore(long token) {
        if (canRestore(token)) route = new Route(Mode.NATIVE, desired(), Phase.STABLE, token);
    }

    public void close() {
        trustedBaseline = false;
        route = new Route(actual(), desired(), Phase.CLOSED, generation());
    }
}
