package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.PluginContext;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * USB Bit-perfect output. The module controller creates it only while the module is on and closes it
 * when the module turns off. {@link #setEnabled} only requests or withdraws the system mixer preference;
 * it never stores user settings, so unplugging the device keeps the saved switch untouched.
 */
public interface UsbOutput extends AutoCloseable {
    final class Status {
        public final boolean supported;
        // Capability/permission prompts are not a live headphone route.
        public final boolean active;
        public final String message;
        public final UsbVolume.View volume;
        public final UsbSignalPathPolicy.SignalPathSnapshot signalPath;
        Status(boolean supported, String message) { this(supported, message, null); }
        Status(boolean supported, String message, UsbVolume.View volume) {
            this(supported, message, volume, false, null);
        }
        Status(boolean supported, String message, UsbVolume.View volume, boolean active) {
            this(supported, message, volume, active, null);
        }
        Status(boolean supported, String message, UsbVolume.View volume, boolean active,
                UsbSignalPathPolicy.SignalPathSnapshot signalPath) {
            this.active = active;
            this.volume = volume;
            this.supported = supported;
            this.message = message;
            this.signalPath = signalPath;
        }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Status)) return false;
            Status status = (Status)other;
            return active == status.active && supported == status.supported && volume == status.volume
                    && Objects.equals(message, status.message) && Objects.equals(signalPath, status.signalPath);
        }
        @Override public int hashCode() { return Objects.hash(supported, message, volume, active, signalPath); }
        @Override public String toString() { return (supported ? "supported: " : "unsupported: ") + message; }
    }

    Status status();
    void setEnabled(boolean enabled);
    /** Disabled output may still own old tracks. True registers a completion callback; false is already idle. */
    default boolean whenOutputReleased(Runnable ready) { return false; }
    default void reconcilePlatformReleased() {}
    default void setSpatialRendering(boolean active) {}
    /**
     * Delivers the current status immediately, then again only when it substantively changes.
     * Callbacks run on the main thread (the first one directly when subscribing from it). No polling is
     * involved. Close the returned handle to unsubscribe; closing this output also ends all subscriptions.
     */
    AutoCloseable observe(Consumer<Status> observer);
    void close();

    static UsbOutput create(PluginContext context, UsbAudioDeviceController physical) {
        if (Build.VERSION.SDK_INT < 34) return unavailable("需要 Android 14 或更高版本");
        try {
            return new UsbOutput34(context, physical);
        } catch (Exception | LinkageError failure) {
            context.log("USB output initialization failed", failure);
            throw new IllegalStateException("无法初始化 USB 输出检测，请查看插件日志", failure);
        }
    }
    static UsbOutput unavailable(String reason) {
        Status status = new Status(false, reason);
        return new UsbOutput() {
            public Status status() { return status; }
            public void setEnabled(boolean enabled) {}
            public AutoCloseable observe(Consumer<Status> observer) {
                Objects.requireNonNull(observer, "observer").accept(status);
                return () -> {};
            }
            public void close() {}
        };
    }

    /** Main-thread status fan-out with per-subscriber de-duplication and coalescing. */
    final class Observers {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final CopyOnWriteArrayList<Subscription> subscriptions = new CopyOnWriteArrayList<>();
        private final PluginContext runtime;
        private volatile Status current;
        private volatile boolean closed;

        Observers(PluginContext runtime, Status initial) {
            this.runtime = runtime;
            current = initial;
        }

        Status current() { return current; }

        /** Safe from any thread, including while holding the owner's lock: never calls observers inline. */
        void publish(Status next) {
            if (closed || next.equals(current)) return;
            current = next;
            for (Subscription subscription : subscriptions) subscription.schedule();
        }

        AutoCloseable add(Consumer<Status> observer) {
            Subscription subscription = new Subscription(Objects.requireNonNull(observer, "observer"));
            // After close the last status is still delivered once, but nothing follows.
            if (!closed) subscriptions.add(subscription);
            if (Looper.myLooper() == main.getLooper()) subscription.run();
            else subscription.schedule();
            return subscription;
        }

        void close() {
            closed = true;
            for (Subscription subscription : subscriptions) subscription.cancel();
            subscriptions.clear();
        }

        private final class Subscription implements AutoCloseable, Runnable {
            private final Consumer<Status> observer;
            private final AtomicBoolean posted = new AtomicBoolean();
            private volatile boolean cancelled;
            private Status delivered; // Main thread only.

            Subscription(Consumer<Status> observer) { this.observer = observer; }

            void schedule() {
                if (!cancelled && posted.compareAndSet(false, true)) main.post(this);
            }
            @Override public void run() {
                posted.set(false);
                if (cancelled) return;
                Status value = current;
                if (value.equals(delivered)) return;
                delivered = value;
                try {
                    observer.accept(value);
                } catch (RuntimeException error) {
                    runtime.log("USB status observer failed", error);
                }
            }
            void cancel() {
                cancelled = true;
                main.removeCallbacks(this);
            }
            @Override public void close() {
                cancel();
                subscriptions.remove(this);
            }
        }
    }
}
