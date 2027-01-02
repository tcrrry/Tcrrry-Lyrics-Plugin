package com.tcrrry.audioenhancer.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** Per-owner FIFO. Enqueue at commit, drain only after releasing the owner lock. */
public final class OrderedPublisher<T> {
    private static final class Subscription<T> {
        volatile Consumer<T> target;
        Subscription(Consumer<T> target) { this.target = Objects.requireNonNull(target); }
    }
    private record Delivery<T>(T value, List<Subscription<T>> recipients) {}
    private final List<Subscription<T>> listeners = new ArrayList<>();
    private final ArrayDeque<Delivery<T>> queue = new ArrayDeque<>();
    private boolean draining;

    public synchronized Runnable subscribe(Consumer<T> target, T initial) {
        Subscription<T> sub = new Subscription<>(target);
        listeners.add(sub);
        if (initial != null) queue.add(new Delivery<>(initial, List.of(sub)));
        return () -> {
            synchronized (this) {
                sub.target = null;
                listeners.remove(sub);
            }
        };
    }

    public synchronized void enqueue(T value) {
        if (!listeners.isEmpty()) queue.add(new Delivery<>(value, List.copyOf(listeners)));
    }

    public void drain() {
        synchronized (this) {
            if (draining || queue.isEmpty()) return;
            draining = true;
        }
        for (;;) {
            Delivery<T> delivery;
            synchronized (this) {
                delivery = queue.poll();
                if (delivery == null) {
                    draining = false;
                    return;
                }
            }
            for (Subscription<T> sub : delivery.recipients()) {
                Consumer<T> target = sub.target;
                if (target == null) continue;
                try { target.accept(delivery.value()); }
                catch (Throwable ignored) { /* Keep subsequent playback observers live. */ }
            }
        }
    }
}
