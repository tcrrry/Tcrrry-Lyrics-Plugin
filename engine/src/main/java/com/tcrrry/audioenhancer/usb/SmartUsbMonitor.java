package com.tcrrry.audioenhancer.usb;

import android.content.Context;
import android.media.*;
import android.media.session.*;
import android.os.*;
import com.tcrrry.audioenhancer.usb.model.SmartUsbReducer;
import dev.amenhancer.plugin.api.PluginContext;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.function.*;

/** One main-looper owner. No binder work from the PCM writer or USB event thread. */
public final class SmartUsbMonitor {
    public record Stream(long id, boolean playing, boolean paused, BooleanSupplier closedOnSameDac) {}
    private record Ticket(Stream stream, MediaController controller, long requested, long position, long updated) {}
    private record Loss(long id, long at) {}
    private final java.util.concurrent.atomic.AtomicReference<Loss> loss = new java.util.concurrent.atomic.AtomicReference<>();
    private final SmartUsbTrace trace;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PluginContext runtime;
    private final Supplier<Stream> read;
    private final LongPredicate release;
    private final Runnable task = this::tick;
    private final AudioManager.AudioPlaybackCallback callback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> ignored) { wake(); }
    };
    private volatile WeakReference<MediaSession> session = new WeakReference<>(null);
    private volatile boolean enabled, closed;
    private AudioManager audio;
    private boolean listening;
    private Ticket ticket;
    private record Times(long busy, long quiet, long paused) {
        static final Times EMPTY = new Times(-1, -1, -1);
        Times sample(boolean external, boolean clear, boolean stopped, long now) {
            return new Times(since(external, busy, now), since(clear, quiet, now), since(stopped, paused, now));
        }
    }
    private long current = -1;
    private Times times = Times.EMPTY;
    private final List<AudioPlaybackConfiguration> baseline = new java.util.ArrayList<>();

    public SmartUsbMonitor(PluginContext runtime, Supplier<Stream> read, LongPredicate release) {
        this.runtime = runtime;
        trace = new SmartUsbTrace(runtime.getApplication());
        this.read = read;
        this.release = release;
    }

    public void observe(MediaSession value) {
        if (closed || session.get() == value) return;
        session = new WeakReference<>(value);
        if (enabled) wake();
    }

    public void focus(int change) {
        if (!enabled || closed) return;
        if (change == AudioManager.AUDIOFOCUS_GAIN) { loss.set(null); return; }
        if (change != AudioManager.AUDIOFOCUS_LOSS && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) return;
        Stream owner = read.get();
        if (owner == null || !owner.playing || owner.paused) return;
        loss.set(new Loss(owner.id, SystemClock.elapsedRealtime()));
        trace.add("focus loss " + change + " stream=" + owner.id);
        wake();
    }

    public void update(boolean on) {
        if (closed) return;
        boolean changed = enabled != on;
        enabled = on;
        if (!on) loss.set(null);
        if (changed || on) wake();
    }

    public void close() {
        closed = true;
        enabled = false;
        session.clear();
        loss.set(null);
        wake();
    }

    private void wake() {
        main.removeCallbacks(task);
        main.post(task);
    }

    private void reset() {
        ticket = null;
        current = -1;
        times = Times.EMPTY;
        baseline.clear();
        if (listening) {
            try { audio.unregisterAudioPlaybackCallback(callback); }
            catch (RuntimeException ignored) {}
            listening = false;
        }
    }

    private List<AudioPlaybackConfiguration> media() {
        List<AudioPlaybackConfiguration> list = audio.getActivePlaybackConfigurations();
        if (list == null) return null;
        var result = new java.util.ArrayList<AudioPlaybackConfiguration>();
        for (var c : list) {
            if (c == null || c.getAudioAttributes() == null) return null;
            AudioAttributes attrs = c.getAudioAttributes();
            if (attrs.getContentType() == AudioAttributes.CONTENT_TYPE_SONIFICATION) continue;
            switch (attrs.getUsage()) {
                case AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME -> result.add(c);
                default -> {}
            }
        }
        return result;
    }

    private void tick() {
        main.removeCallbacks(task);
        if (!enabled || closed) { reset(); return; }
        try {
            Stream s = read.get();
            if (s == null && ticket == null) { reset(); return; }
            if (audio == null) audio = (AudioManager) runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
            if (!listening) {
                audio.registerAudioPlaybackCallback(callback, main);
                listening = true;
            }
            evaluate(s);
        } catch (RuntimeException | LinkageError e) {
            reset();
            trace.add("unavailable " + e.getClass().getSimpleName());
            runtime.log("Smart USB observation unavailable", e);
        }
    }

    private void evaluate(Stream s) {
        long now = SystemClock.elapsedRealtime();
        var players = media();
        Loss hint = loss.get();
        boolean yieldSoon = hint != null && s != null && hint.id == s.id && now - hint.at < 1500;
        if (s != null && s.id != current) {
            ticket = null;
            current = s.id;
            times = Times.EMPTY;
            baseline.clear();
            if (players != null) baseline.addAll(players);
            trace.add("stream=" + current + " baseline=" + baseline.size() + " session=" + (session.get()!=null));
            runtime.log("Smart USB monitoring stream=" + current + " baseline=" + baseline.size(), null);
        }
        if (players != null) baseline.retainAll(players);
        boolean external = players != null && !baseline.containsAll(players);
        boolean clear = players != null && !external;
        boolean playing = s != null && s.playing;
        boolean paused = s != null && s.paused;
        if (external != (times.busy >= 0) || paused != (times.paused >= 0))
            trace.add("external=" + external + " paused=" + paused + " focusLoss=" + yieldSoon);
        times = times.sample(external, clear, paused, now);

        MediaSession host = session.get();
        MediaController controller = host != null && host.isActive() ? host.getController() : null;
        PlaybackState state = controller == null ? null : controller.getPlaybackState();
        boolean music = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        boolean stopped = state != null && state.getState() == PlaybackState.STATE_PAUSED;
        if (ticket != null) {
            if (controller == null || !controller.getSessionToken().equals(ticket.controller.getSessionToken())
                    || now - ticket.requested > 300000 || audio.getMode() != AudioManager.MODE_NORMAL) {
                ticket = null;
            } else if (ticket.updated < 0) {
                if (now - ticket.requested > 2500) ticket = null;
                else if (stopped) ticket = new Ticket(ticket.stream, controller, ticket.requested,
                        state.getPosition(), state.getLastPositionUpdateTime());
                else if (!music) ticket = null;
            } else if (!stopped || state.getPosition() != ticket.position
                    || state.getLastPositionUpdateTime() != ticket.updated) ticket = null;
        }
        boolean safe = ticket != null && ticket.updated >= 0 && s == null && clear
                && elapsed(times.quiet, now) >= 2000 && ticket.stream.closedOnSameDac.getAsBoolean()
                && (state.getActions() & PlaybackState.ACTION_PLAY) != 0;
        var action = SmartUsbReducer.decide(new SmartUsbReducer.Facts(enabled && !closed, playing, paused,
                external, yieldSoon, music && (state.getActions() & PlaybackState.ACTION_PAUSE) != 0,
                ticket != null, safe, elapsed(times.busy, now), elapsed(times.paused, now), elapsed(times.quiet, now)));
        if (!enabled || closed) return;
        switch (action) {
            case PAUSE -> {
                ticket = new Ticket(s, controller, now, -1, -1);
                trace.add("pause requested");
                runtime.log("Smart USB pause for media", null);
                controller.getTransportControls().pause();
            }
            case RELEASE -> {
                if (release.test(s.id)) {
                    trace.add("release paused stream=" + s.id);
                    runtime.log("Smart USB releasing paused DAC", null);
                }
            }
            case RESUME -> {
                ticket = null;
                var latest = media();
                if (enabled && !closed && read.get() == null && latest != null && baseline.containsAll(latest)
                        && audio.getMode() == AudioManager.MODE_NORMAL) {
                    trace.add("resume requested");
                    runtime.log("Smart USB resume after quiet", null);
                    controller.getTransportControls().play();
                }
            }
            default -> {}
        }
        if (yieldSoon) main.postDelayed(task, 18);
        else if (ticket != null || paused || external && playing) main.postDelayed(task, 150);
        else if (s == null) reset();
    }

    private static long since(boolean active, long start, long now) {
        return !active ? -1 : start < 0 ? now : start;
    }
    private static long elapsed(long start, long now) { return start < 0 ? 0 : now - start; }
}
