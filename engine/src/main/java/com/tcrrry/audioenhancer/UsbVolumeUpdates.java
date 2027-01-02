package com.tcrrry.audioenhancer;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A per-stream mailbox on the existing serial USB lane. No extra thread or poll. */
final class UsbVolumeUpdates {
    interface Sink { void apply(UsbVolume.View origin, int index); }
    private final ScheduledThreadPoolExecutor lane;
    private final Sink sink;
    private ScheduledFuture<?> task;
    private long generation;
    private UsbVolume.View gesture;
    private int index, pendingMutes;

    UsbVolumeUpdates(ScheduledThreadPoolExecutor lane, Sink sink) {
        this.lane = lane;
        this.sink = sink;
    }

    synchronized void hint() { schedule(12); }

    synchronized void gesture(UsbVolume.View origin, int value) {
        if (value == 0) {
            // Explicit mute runs immediately without delaying a subsequent positive drag.
            cancel();
            ++pendingMutes;
            try {
                lane.execute(() -> {
                    try { sink.apply(origin, 0); }
                    finally { synchronized (this) { --pendingMutes; } }
                });
            } catch (RejectedExecutionException ignored) { --pendingMutes; }
            return;
        }
        gesture = origin;
        index = value;
        schedule(20);
    }

    // A burst replaces the target, never postpones the deadline. Broadcasts
    // provide no level; only a user gesture is allowed to write to Android.
    private void schedule(int ms) {
        if (task != null) {
            if (task.getDelay(TimeUnit.MILLISECONDS) <= ms) return;
            task.cancel(false);
        }
        long token = ++generation;
        try {
            task = lane.schedule(() -> {
                UsbVolume.View origin;
                int value;
                synchronized (this) {
                    if (generation != token) return;
                    task = null;
                    origin = gesture;
                    value = index;
                    gesture = null;
                }
                sink.apply(origin, value);
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { cancel(); }
    }

    synchronized boolean cancel() {
        ++generation;
        if (task != null) task.cancel(false);
        task = null;
        gesture = null;
        return pendingMutes > 0;
    }
}
