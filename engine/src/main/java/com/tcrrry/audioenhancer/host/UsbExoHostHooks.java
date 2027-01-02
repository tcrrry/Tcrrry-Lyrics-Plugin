package com.tcrrry.audioenhancer.host;

import android.media.AudioTrack;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Host Anti-Corruption Layer (ACL) for ExoPlayer &amp; Apple Music audio-renderer reflection hooks
 * used by USB Exclusive output.
 *
 * <p>Isolates all {@code MediaCodecAudioRenderer}, {@code SVAudioRendererV2},
 * {@code DefaultAudioSink}, and {@code AudioTrackPositionTracker} reflective member lookups inside
 * {@code com.tcrrry.audioenhancer.host} so USB routing state machines stay free of host reflection.
 */
public final class UsbExoHostHooks {
    private static final String DEFAULT_AUDIO_SINK =
            "com.google.android.exoplayer2.audio.DefaultAudioSink";
    private static final String AUDIO_SINK_WRITE_EXCEPTION =
            "com.google.android.exoplayer2.audio.AudioSink$WriteException";
    private static final String POSITION_TRACKER =
            "com.google.android.exoplayer2.audio.AudioTrackPositionTracker";
    private static final String SV_AUDIO_RENDERER_V2 =
            "com.apple.android.music.playback.renderer.SVAudioRendererV2";
    private static final String MEDIA_CODEC_AUDIO_RENDERER =
            "com.google.android.exoplayer2.audio.MediaCodecAudioRenderer";

    private UsbExoHostHooks() {}

    /** Callback contract for verified USB presentation position override (returns &lt; 0 to pass through). */
    @FunctionalInterface
    public interface ClockPositionProvider {
        long activeUsbPositionUs(Object audioTrackCandidate);
    }

    /** Callback contract for coordinating a host {@code DefaultAudioSink} track rebuild after USB unplug. */
    @FunctionalInterface
    public interface SinkTrackRebuildCoordinator {
        /** Null declines the rebuild. The returned receipt belongs to this exact track lifetime. */
        Consumer<Object> beginRebuildIfEligible(AudioTrack currentTrack);
    }

    /** Action returned by {@link FailedTrackRecoveryCoordinator} around {@code DefaultAudioSink.handleBuffer}. */
    public enum RecoveryDirective { PASS_THROUGH, DEFER, REBUILD }

    /** Action returned by {@link LiveSwitchCoordinator} during a live USB/native route transition. */
    public enum LiveSwitchDirective { PASS_THROUGH, FLUSH_AND_DEFER, DEFER }

    /** Coordinates bounded {@code DefaultAudioSink.flush()} track rebuilds after recoverable USB failures. */
    @FunctionalInterface
    public interface FailedTrackRecoveryCoordinator {
        RecoveryDirective evaluate(AudioTrack currentTrack, boolean afterWriteException);
    }

    /** Coordinates seamless live {@code DefaultAudioSink.flush()} rebuilds when toggling USB Exclusive mid-song. */
    @FunctionalInterface
    public interface LiveSwitchCoordinator {
        LiveSwitchDirective evaluate(AudioTrack currentTrack, boolean fromPlay);
    }

    /** Throwing supplier seam for invoking the original {@code DefaultAudioSink.handleBuffer} body. */
    @FunctionalInterface
    public interface BufferInvocation {
        Object proceed() throws Throwable;
    }

    /**
     * Resolves the effective format for the current decoder output buffer: prefers the explicit
     * buffer format argument over {@code renderer.inputFormat}, which may already refer to the next
     * queued stream during gapless transition.
     */
    public static Object resolveRendererOutputFormat(
            Object bufferFormat, Field inputFormatField, Object renderer)
            throws IllegalAccessException {
        return bufferFormat != null ? bufferFormat : inputFormatField.get(renderer);
    }

    /** Deoptimizes hot ExoPlayer audio sink &amp; tracker methods before installing runtime hooks. */
    public static void deoptimizeHotAudioTargets(PluginContext runtime) {
        ClassLoader hostLoader = runtime.getHostClassLoader();
        if (hostLoader == null) return;
        PluginHooks ph = runtime.getHooks();
        for (String clsName : new String[] {DEFAULT_AUDIO_SINK, POSITION_TRACKER}) {
            try {
                Class<?> cls = Class.forName(clsName, false, hostLoader);
                for (Method m : cls.getDeclaredMethods()) {
                    String n = m.getName();
                    if (n.contains("write")
                            || n.contains("handleBuffer")
                            || n.contains("Buffer")
                            || n.contains("Position")
                            || n.contains("Latency")
                            || n.equals("play")
                            || n.equals("pause")
                            || n.equals("flush")) {
                        ph.deoptimize(m);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Installs decoder-output format observers for Apple Music &amp; ExoPlayer audio renderers. */
    public static void installRendererDolbyHooks(
            PluginContext runtime,
            ThreadLocal<Boolean> rendererDolbyFlag,
            BooleanSupplier nativeDolbyAllowed,
            BiPredicate<String, String> isDolby,
            Consumer<PluginRegistration> register) {
        bindRenderer(
                runtime,
                SV_AUDIO_RENDERER_V2,
                "consumeDecoderOutputBuffers",
                rendererDolbyFlag,
                nativeDolbyAllowed,
                isDolby,
                register);
        bindRenderer(
                runtime,
                MEDIA_CODEC_AUDIO_RENDERER,
                "processOutputBuffer",
                rendererDolbyFlag,
                nativeDolbyAllowed,
                isDolby,
                register);
    }

    private static void bindRenderer(
            PluginContext runtime,
            String type,
            String methodName,
            ThreadLocal<Boolean> rendererDolbyFlag,
            BooleanSupplier nativeDolbyAllowed,
            BiPredicate<String, String> isDolby,
            Consumer<PluginRegistration> register) {
        try {
            Class<?> renderer = Class.forName(type, false, runtime.getHostClassLoader());
            Field input = renderer.getDeclaredField("inputFormat");
            input.setAccessible(true);
            Field mime = input.getType().getField("sampleMimeType");
            Field codecs = input.getType().getField("codecs");
            for (Method m : renderer.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                int last = m.getParameterCount() - 1;
                boolean hasOutputFormat =
                        last >= 0 && m.getParameterTypes()[last] == input.getType();
                register.accept(
                        runtime.getHooks()
                                .intercept(
                                        m,
                                        PluginHooks.PRIORITY_HIGH,
                                        false,
                                        chain -> {
                                            if (!nativeDolbyAllowed.getAsBoolean()) {
                                                return chain.proceed();
                                            }
                                            Boolean previous = rendererDolbyFlag.get();
                                            try {
                                                Object format =
                                                        resolveRendererOutputFormat(
                                                                hasOutputFormat
                                                                        ? chain.getArg(last)
                                                                        : null,
                                                                input,
                                                                chain.getThisObject());
                                                if (format != null) {
                                                    rendererDolbyFlag.set(
                                                            isDolby.test(
                                                                    (String) mime.get(format),
                                                                    (String) codecs.get(format)));
                                                }
                                                return chain.proceed();
                                            } finally {
                                                if (previous == null) rendererDolbyFlag.remove();
                                                else rendererDolbyFlag.set(previous);
                                            }
                                        }));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            runtime.log("USB renderer format unavailable: " + type, e);
        }
    }

    /** Installs the {@code AudioTrackPositionTracker.getCurrentPositionUs(boolean)} clock hook. */
    public static PluginRegistration installPositionTrackerClockHook(
            PluginContext runtime, int priority, ClockPositionProvider provider) {
        try {
            Class<?> tracker = runtime.getHostClassLoader().loadClass(POSITION_TRACKER);
            Field track = tracker.getDeclaredField("audioTrack");
            Method position = tracker.getDeclaredMethod("getCurrentPositionUs", boolean.class);
            if (track.getType() != AudioTrack.class || position.getReturnType() != long.class) {
                return null;
            }
            track.setAccessible(true);
            return runtime.getHooks()
                    .intercept(
                            position,
                            priority,
                            false,
                            chain -> {
                                long posUs =
                                        provider.activeUsbPositionUs(
                                                track.get(chain.getThisObject()));
                                return posUs < 0L ? chain.proceed() : posUs;
                            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            runtime.log("USB clock using AudioTrack playback head", e);
            return null;
        }
    }

    /** Executes a synchronized host {@code DefaultAudioSink.flush()} track rebuild when eligible. */
    public static void resumeHostSink(
            Object sink,
            Field audioTrackField,
            Method flushMethod,
            SinkTrackRebuildCoordinator coordinator)
            throws ReflectiveOperationException {
        AudioTrack track = (AudioTrack) audioTrackField.get(sink);
        if (track == null) return;
        Consumer<Object> complete = coordinator.beginRebuildIfEligible(track);
        if (complete == null) return;
        try {
            flushMethod.invoke(sink);
        } finally {
            complete.accept(audioTrackField.get(sink));
        }
    }

    /** Installs {@code DefaultAudioSink.play()} interception to trigger clean host clock rebuilds. */
    public static PluginRegistration installDefaultAudioSinkResumeHook(
            PluginContext runtime,
            int priority,
            BooleanSupplier isFinishingSystem,
            SinkTrackRebuildCoordinator coordinator) {
        try {
            Class<?> sink = runtime.getHostClassLoader().loadClass(DEFAULT_AUDIO_SINK);
            Field audioTrack = sink.getDeclaredField("audioTrack");
            Method flush = sink.getDeclaredMethod("flush");
            if (audioTrack.getType() != AudioTrack.class || flush.getReturnType() != void.class) {
                return null;
            }
            audioTrack.setAccessible(true);
            flush.setAccessible(true);
            return runtime.getHooks()
                    .intercept(
                            sink.getDeclaredMethod("play"),
                            priority,
                            false,
                            chain -> {
                                if (isFinishingSystem.getAsBoolean()) {
                                    try {
                                        resumeHostSink(
                                                chain.getThisObject(),
                                                audioTrack,
                                                flush,
                                                coordinator);
                                    } catch (ReflectiveOperationException | RuntimeException err) {
                                        runtime.log("USB sink resume unavailable", err);
                                    }
                                }
                                return chain.proceed();
                            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            runtime.log("USB sink resume unavailable", error);
            return null;
        }
    }

    /**
     * Wraps one {@code DefaultAudioSink.handleBuffer(ByteBuffer, long)} invocation so recoverable
     * USB track failures cleanly trigger {@code DefaultAudioSink.flush()} (rebuilding the track at
     * the exact current presentation timestamp) instead of looping {@code WriteException(-6)} inside
     * {@code SVAudioRendererV2} or aborting playback in {@code MediaCodecAudioRenderer}.
     */
    public static Object handleHostBufferRecovery(
            Object sink,
            Field audioTrackField,
            Method flushMethod,
            Class<?> writeExceptionClass,
            FailedTrackRecoveryCoordinator coordinator,
            BufferInvocation proceed)
            throws Throwable {
        AudioTrack track = readSinkTrack(sink, audioTrackField);
        if (track != null) {
            RecoveryDirective before = coordinator.evaluate(track, false);
            if (before == RecoveryDirective.DEFER) return Boolean.FALSE;
            if (before == RecoveryDirective.REBUILD) invokeSinkFlush(sink, flushMethod);
        }
        try {
            return proceed.proceed();
        } catch (Throwable error) {
            if (isWriteException(writeExceptionClass, error)) {
                AudioTrack failedTrack = readSinkTrack(sink, audioTrackField);
                if (failedTrack != null) {
                    RecoveryDirective after = coordinator.evaluate(failedTrack, true);
                    if (after == RecoveryDirective.DEFER) return Boolean.FALSE;
                    if (after == RecoveryDirective.REBUILD) {
                        invokeSinkFlush(sink, flushMethod);
                        return Boolean.FALSE;
                    }
                }
            }
            throw error;
        }
    }

    private static boolean isWriteException(Class<?> writeExceptionClass, Throwable error) {
        if (writeExceptionClass == null || error == null) return false;
        if (writeExceptionClass.isInstance(error)) return true;
        return error instanceof InvocationTargetException ite
                && writeExceptionClass.isInstance(ite.getCause());
    }

    private static AudioTrack readSinkTrack(Object sink, Field audioTrackField) {
        try {
            return (AudioTrack) audioTrackField.get(sink);
        } catch (IllegalAccessException | RuntimeException ignored) {
            return null;
        }
    }

    private static void invokeSinkFlush(Object sink, Method flushMethod) throws Throwable {
        try {
            flushMethod.invoke(sink);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof RuntimeException || cause instanceof Error) throw cause;
            throw new RuntimeException("USB sink flush failed", cause != null ? cause : ite);
        } catch (IllegalAccessException ignored) {
        }
    }

    /** Installs {@code DefaultAudioSink.handleBuffer(ByteBuffer, long)} interception for USB track recovery. */
    public static PluginRegistration installDefaultAudioSinkRecoveryHook(
            PluginContext runtime,
            int priority,
            FailedTrackRecoveryCoordinator coordinator) {
        try {
            ClassLoader loader = runtime.getHostClassLoader();
            Class<?> sink = loader.loadClass(DEFAULT_AUDIO_SINK);
            Class<?> writeEx = loader.loadClass(AUDIO_SINK_WRITE_EXCEPTION);
            Field audioTrack = sink.getDeclaredField("audioTrack");
            Method flush = sink.getDeclaredMethod("flush");
            Method handleBuffer = sink.getDeclaredMethod("handleBuffer", ByteBuffer.class, long.class);
            if (audioTrack.getType() != AudioTrack.class
                    || flush.getReturnType() != void.class
                    || handleBuffer.getReturnType() != boolean.class) {
                return null;
            }
            audioTrack.setAccessible(true);
            flush.setAccessible(true);
            return runtime.getHooks()
                    .intercept(
                            handleBuffer,
                            priority,
                            false,
                            chain -> handleHostBufferRecovery(
                                    chain.getThisObject(),
                                    audioTrack,
                                    flush,
                                    writeEx,
                                    coordinator,
                                    chain::proceed));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            runtime.log("USB sink recovery hook unavailable", error);
            return null;
        }
    }

    /**
     * Wraps one {@code DefaultAudioSink.handleBuffer(...)} invocation during an active USB/native
     * route switch so the current {@code AudioTrack} is flushed cleanly at the current presentation
     * timestamp without requiring the user to skip tracks.
     */
    public static Object handleHostBufferLiveSwitch(
            Object sink,
            Field audioTrackField,
            Method flushMethod,
            LiveSwitchCoordinator coordinator,
            BufferInvocation proceed)
            throws Throwable {
        AudioTrack track = readSinkTrack(sink, audioTrackField);
        LiveSwitchDirective directive = coordinator.evaluate(track, false);
        if (directive == LiveSwitchDirective.FLUSH_AND_DEFER) {
            invokeSinkFlush(sink, flushMethod);
            return Boolean.FALSE;
        }
        if (directive == LiveSwitchDirective.DEFER) {
            return Boolean.FALSE;
        }
        return proceed.proceed();
    }

    /**
     * Installs temporary {@code DefaultAudioSink.handleBuffer(...)} and {@code DefaultAudioSink.play()}
     * hooks inside the route authority gate so toggling USB Exclusive mid-song takes effect immediately.
     */
    public static void installDefaultAudioSinkLiveSwitchHooks(
            PluginContext runtime,
            int priority,
            LiveSwitchCoordinator coordinator,
            Consumer<PluginRegistration> register) {
        try {
            ClassLoader loader = runtime.getHostClassLoader();
            if (loader == null) return;
            Class<?> sink = loader.loadClass(DEFAULT_AUDIO_SINK);
            Field audioTrack = sink.getDeclaredField("audioTrack");
            Method flush = sink.getDeclaredMethod("flush");
            if (audioTrack.getType() != AudioTrack.class || flush.getReturnType() != void.class) {
                return;
            }
            audioTrack.setAccessible(true);
            flush.setAccessible(true);
            PluginHooks ph = runtime.getHooks();
            for (Method m : sink.getDeclaredMethods()) {
                if (!m.getName().equals("handleBuffer")) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length < 2
                        || params[0] != ByteBuffer.class
                        || params[1] != long.class
                        || m.getReturnType() != boolean.class) {
                    continue;
                }
                m.setAccessible(true);
                register.accept(
                        ph.intercept(
                                m,
                                priority,
                                false,
                                chain -> handleHostBufferLiveSwitch(
                                        chain.getThisObject(),
                                        audioTrack,
                                        flush,
                                        coordinator,
                                        chain::proceed)));
            }
            Method play = sink.getDeclaredMethod("play");
            if (play.getReturnType() == void.class) {
                play.setAccessible(true);
                register.accept(
                        ph.intercept(
                                play,
                                priority,
                                false,
                                chain -> {
                                    AudioTrack track = readSinkTrack(chain.getThisObject(), audioTrack);
                                    if (track != null
                                            && coordinator.evaluate(track, true)
                                                    == LiveSwitchDirective.FLUSH_AND_DEFER) {
                                        invokeSinkFlush(chain.getThisObject(), flush);
                                    }
                                    return chain.proceed();
                                }));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            runtime.log("USB live-switch sink hook unavailable", error);
        }
    }
}
