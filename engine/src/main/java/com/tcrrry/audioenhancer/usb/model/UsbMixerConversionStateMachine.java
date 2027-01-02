package com.tcrrry.audioenhancer.usb.model;

import java.util.HashSet;
import java.util.Set;

/** One lease per pending creation, including unconverted exact-format builds.
 * Retiring tracks are counted by the adapter only after platform receipts. */
public final class UsbMixerConversionStateMachine {
    private final Set<Long> pending = new HashSet<>();
    private long sequence;
    private boolean hookFailed, refreshing, dirty, mixerInFlight;

    public long reserve() {
        pending.add(++sequence);
        return sequence;
    }

    public boolean finish(long token) { return pending.remove(token); }
    public int inFlight() { return pending.size(); }
    public boolean releasable(boolean enabled, int owners) {
        return releasable(enabled, inFlight(), owners);
    }

    public static boolean releasable(boolean enabled, int inFlight, int owners) {
        return !enabled && inFlight == 0 && owners == 0;
    }

    public boolean hookFailed() { return hookFailed; }
    public void hookFailed(boolean value) { hookFailed = value; }

    public boolean beginMixer() {
        if (mixerInFlight) return false;
        mixerInFlight = true;
        return true;
    }
    public void endMixer() { mixerInFlight = false; }

    public boolean beginRefresh() {
        if (refreshing || mixerInFlight) {
            dirty = true;
            return false;
        }
        refreshing = true;
        return true;
    }
    public void beginPass() { dirty = false; }
    public boolean dirty() { return dirty; }
    public void endRefresh() { refreshing = false; }
}
