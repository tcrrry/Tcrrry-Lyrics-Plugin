package com.tcrrry.audioenhancer.host;

import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import dev.amenhancer.plugin.api.*;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Only sessions created in the host process. Never send a global media key. */
public final class SmartSessionHook {
    private static final AtomicReference<WeakReference<MediaSession>> LATEST_SESSION =
            new AtomicReference<>(new WeakReference<>(null));

    private SmartSessionHook() {}

    public static MediaSession lastObservedSession() {
        WeakReference<MediaSession> ref = LATEST_SESSION.get();
        return ref != null ? ref.get() : null;
    }

    public static void clearObservedSession() {
        LATEST_SESSION.set(new WeakReference<>(null));
    }

    public static PluginRegistration installGlobal(PluginContext runtime) throws NoSuchMethodException {
        return install(runtime, session -> LATEST_SESSION.set(new WeakReference<>(session)));
    }

    public static PluginRegistration install(PluginContext runtime, Consumer<MediaSession> receiver)
            throws NoSuchMethodException {
        return runtime.getHooks().observe(MediaSession.class.getMethod("setPlaybackState", PlaybackState.class),
                new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (call.getThrowable() == null && call.getReceiver() instanceof MediaSession session
                                && call.getArguments()[0] instanceof PlaybackState state
                                && state.getState() == PlaybackState.STATE_PLAYING) {
                            LATEST_SESSION.set(new WeakReference<>(session));
                            receiver.accept(session);
                        }
                    }
                });
    }

    public static PluginRegistration focus(PluginContext runtime, java.util.function.IntConsumer receiver)
            throws ReflectiveOperationException {
        Class<?> player = runtime.getHostClassLoader().loadClass(
                "com.apple.android.music.playback.controller.LocalMediaPlayerController");
        var method = player.getMethod("onAudioFocusChange", int.class);
        if (method.getDeclaringClass().isInterface()) throw new NoSuchMethodException("focus implementation");
        return runtime.getHooks().observe(method, new PluginObserver() {
            @Override public void before(PluginObservation call) {
                if (player.isInstance(call.getReceiver()) && call.getArguments()[0] instanceof Integer change)
                    receiver.accept(change);
            }
        });
    }
}
