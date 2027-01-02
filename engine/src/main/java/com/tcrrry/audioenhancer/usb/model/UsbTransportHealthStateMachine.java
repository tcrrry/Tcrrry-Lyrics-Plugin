package com.tcrrry.audioenhancer.usb.model;

/** Monitor for one native transport. The USB lane owns transitions, UI reads waitingForInput. */
public final class UsbTransportHealthStateMachine {
    private static final long COOLDOWN_NS = 30_000_000_000L;
    private record Progress(long head, long sinceNs) {}
    private record Recovery(long head, long atNs) {}
    private record Starvation(long sinceNs, boolean waiting) {}

    private Progress progress = new Progress(0, 0);
    private Recovery recovery;
    private volatile Starvation starvation;
    private Long dryPauseNs;
    private boolean extendedBuffer, freshOpenUsed, transferAnnounced;
    private long lastUnderrun, base;
    private volatile boolean musicLoss;

    public boolean hasMusicLoss() { return musicLoss; }

    // Sticky for this host stream, including native rearm. No coupling to gain.
    public boolean observeMusicLoss(long lostFrames) {
        if (lostFrames <= 0 || musicLoss) return false;
        musicLoss = true;
        return true;
    }

    public boolean observeTransfer(boolean transferred, long lostFrames) {
        boolean changed = observeMusicLoss(lostFrames);
        return announceTransfer(transferred) || changed;
    }

    public enum Decision { NONE, WAIT, PAUSE_DRY, RESUMED, REARM, STOP }

    public boolean waitingForInput() {
        Starvation current = starvation;
        return current != null && current.waiting;
    }

    public long base() { return base; }
    public boolean extendedBuffer() { return extendedBuffer; }
    public void resume() { starvation = null; }
    public void markProgress(long nowNs) { progress = new Progress(progress.head, nowNs); }
    public boolean unchanged(long head) { return head == progress.head; }

    public boolean observeUnderrun(long bytes) {
        boolean increased = bytes > lastUnderrun;
        lastUnderrun = bytes;
        return increased;
    }

    public boolean announceTransfer(boolean transferred) {
        if (transferAnnounced || !transferred) return false;
        transferAnnounced = true;
        return true;
    }

    public boolean extendOnUnderrun(int queueTargetMs, int durationMs) {
        if (queueTargetMs <= durationMs || extendedBuffer) return false;
        extendedBuffer = true;
        return true;
    }

    public boolean freshOpenUsed() { return freshOpenUsed; }

    /**
     * Check after suspending writers. A nonempty queue, any dropped frames on the terminal
     * handle, or an unverified report exhausts this stream's in-place reopen budget.
     */
    public boolean claimFreshOpen(long accepted, long head, long dropped, long queued) {
        if (freshOpenUsed) return false;
        freshOpenUsed = true;
        return isLosslesslyDrainedAtHead(accepted, head, dropped, queued);
    }

    public boolean claimFreshOpen(long accepted, long head, long queued) {
        return claimFreshOpen(accepted, head, 0L, queued);
    }

    public static boolean empty(long accepted, long head, long queued) {
        return accepted >= 0 && accepted == head && queued == 0;
    }

    public boolean isDrained(long accepted, long completed, long dropped, long queued) {
        return new UsbFrameAccounting(accepted, base, completed, dropped, queued).isDrained();
    }

    public boolean isLosslesslyDrained(long accepted, long completed, long queued) {
        return new UsbFrameAccounting(accepted, base, completed, 0L, queued).isLosslesslyDrained();
    }

    public boolean isDrainedAtHead(long accepted, long head, long dropped, long queued) {
        if (base < 0 || head < base) return false;
        return isDrained(accepted, head - base, dropped, queued);
    }

    public boolean isLosslesslyDrainedAtHead(long accepted, long head, long dropped, long queued) {
        if (base < 0 || head < base) return false;
        return new UsbFrameAccounting(accepted, base, head - base, dropped, queued).isLosslesslyDrained();
    }

    public void reopened(long accepted) {
        base = accepted;
        transferAnnounced = false;
        lastUnderrun = 0;
    }

    public Decision sample(long nowNs, boolean started, long head, long accepted, boolean underrun) {
        long inferredQueued = head <= accepted ? accepted - head : -1L;
        return sample(nowNs, started, head, accepted, 0L, inferredQueued, underrun);
    }

    public Decision sample(
            long nowNs,
            boolean started,
            long head,
            long accepted,
            long dropped,
            long queued,
            boolean underrun) {
        boolean empty = isDrainedAtHead(accepted, head, dropped, queued);
        Decision decision = Decision.NONE;
        if (started && empty && underrun && unchanged(head)) {
            if (starvation == null) starvation = new Starvation(nowNs, false);
            if (!starvation.waiting && nowNs - starvation.sinceNs >= 700_000_000L) {
                starvation = new Starvation(starvation.sinceNs, true);
                decision = dryPauseNs == null || nowNs - dryPauseNs >= COOLDOWN_NS
                        ? Decision.PAUSE_DRY : Decision.WAIT;
            }
        } else if (waitingForInput()) {
            if (head > progress.head) {
                starvation = null;
                decision = Decision.RESUMED;
            }
        } else {
            starvation = null;
        }

        if (started && !empty && unchanged(head)) {
            if (nowNs - progress.sinceNs > 3_000_000_000L)
                return recovery == null ? Decision.REARM : Decision.STOP;
        } else {
            progress = new Progress(head, nowNs);
            if (recovery != null && head > recovery.head && nowNs - recovery.atNs >= COOLDOWN_NS)
                recovery = null;
        }
        return decision;
    }

    public void dryPauseConfirmed(long nowNs) { dryPauseNs = nowNs; }

    public boolean consistentQueue(long accepted, long completed, long dropped, long queued) {
        return new UsbFrameAccounting(accepted, base, completed, dropped, queued)
                .isConsistentWithHead(progress.head);
    }

    public boolean consistentQueue(long accepted, long completed, long queued) {
        return consistentQueue(accepted, completed, 0L, queued);
    }

    public void rearmed(long nowNs) { recovery = new Recovery(progress.head, nowNs); }
}
