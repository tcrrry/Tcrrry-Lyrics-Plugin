package com.tcrrry.audioenhancer.host;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.List;

/** Platform {@link AudioTrack} and {@link AudioTrack.Builder} reflective targets for USB output hooks. */
public final class AudioTrackHostTargets {
    private AudioTrackHostTargets() {}

    /** Resolved {@link AudioTrack} method targets intercepted by USB exclusive direct output. */
    public static final class ExclusiveMethodTargets {
        public final Method play;
        public final List<Method> byteBufferWrites;
        public final List<Method> arrayWrites;
        public final Method pause;
        public final Method flush;
        public final Method stop;
        public final Method release;
        public final Method getPlayState;
        public final Method getPlaybackHeadPosition;
        public final Method getTimestamp;
        public final Method getUnderrunCount;
        public final Method setVolume;
        public final Method setStereoVolume;
        public final Method getLatency;

        ExclusiveMethodTargets(
                Method play,
                List<Method> byteBufferWrites,
                List<Method> arrayWrites,
                Method pause,
                Method flush,
                Method stop,
                Method release,
                Method getPlayState,
                Method getPlaybackHeadPosition,
                Method getTimestamp,
                Method getUnderrunCount,
                Method setVolume,
                Method setStereoVolume,
                Method getLatency) {
            this.play = play;
            this.byteBufferWrites = byteBufferWrites;
            this.arrayWrites = arrayWrites;
            this.pause = pause;
            this.flush = flush;
            this.stop = stop;
            this.release = release;
            this.getPlayState = getPlayState;
            this.getPlaybackHeadPosition = getPlaybackHeadPosition;
            this.getTimestamp = getTimestamp;
            this.getUnderrunCount = getUnderrunCount;
            this.setVolume = setVolume;
            this.setStereoVolume = setStereoVolume;
            this.getLatency = getLatency;
        }
    }

    public static Method track(String name, Class<?>... args) throws NoSuchMethodException {
        return AudioTrack.class.getDeclaredMethod(name, args);
    }

    public static Method optionalTrack(String name, Class<?>... args) {
        try {
            return AudioTrack.class.getDeclaredMethod(name, args);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    public static Method builder(String name, Class<?>... args) throws NoSuchMethodException {
        return AudioTrack.Builder.class.getDeclaredMethod(name, args);
    }

    public static Constructor<AudioTrack> constructor(Class<?>... args) throws NoSuchMethodException {
        return AudioTrack.class.getDeclaredConstructor(args);
    }

    public static Constructor<AudioTrack> attributesConstructor() throws NoSuchMethodException {
        return constructor(AudioAttributes.class, AudioFormat.class, int.class, int.class, int.class);
    }

    public static int classifyPlaybackConfigs(List<AudioPlaybackConfiguration> configs) {
        if (configs == null) return -1;
        for (AudioPlaybackConfiguration config : configs) {
            if (config == null || config.getAudioAttributes() == null) return -1;
            int usage = config.getAudioAttributes().getUsage();
            if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN) return 1;
        }
        return 0;
    }

    public static boolean isInitialized(AudioTrack track) {
        if (track == null) return false;
        try {
            int state = track.getState();
            return state == AudioTrack.STATE_INITIALIZED || state == AudioTrack.STATE_NO_STATIC_DATA;
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    public static boolean isMedia(AudioTrack track) {
        if (track == null) return false;
        try { return track.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA; }
        catch (RuntimeException | LinkageError error) { return true; }
    }

    public static boolean alreadyStarted(AudioTrack track) {
        try { return track.getPlayState() != AudioTrack.PLAYSTATE_STOPPED; }
        catch (RuntimeException | LinkageError unavailable) { return true; }
    }

    public static boolean isReleased(AudioTrack track) {
        if (track == null) return false;
        try { return track.getState() == AudioTrack.STATE_UNINITIALIZED; }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    public static ExclusiveMethodTargets resolveExclusiveMethodTargets() throws NoSuchMethodException {
        return new ExclusiveMethodTargets(
                track("play"),
                List.of(
                        track("write", ByteBuffer.class, int.class, int.class),
                        track("write", ByteBuffer.class, int.class, int.class, long.class)),
                List.of(
                        track("write", byte[].class, int.class, int.class),
                        track("write", byte[].class, int.class, int.class, int.class),
                        track("write", short[].class, int.class, int.class),
                        track("write", short[].class, int.class, int.class, int.class),
                        track("write", float[].class, int.class, int.class, int.class)),
                track("pause"),
                track("flush"),
                track("stop"),
                track("release"),
                track("getPlayState"),
                track("getPlaybackHeadPosition"),
                track("getTimestamp", AudioTimestamp.class),
                track("getUnderrunCount"),
                track("setVolume", float.class),
                track("setStereoVolume", float.class, float.class),
                optionalTrack("getLatency"));
    }
}
