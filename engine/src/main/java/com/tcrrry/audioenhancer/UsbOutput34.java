package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.usb.model.UsbMixerConversionStateMachine;
import com.tcrrry.audioenhancer.host.AudioTrackHostTargets;
import java.lang.reflect.Method;
import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginChain;
import java.util.function.BiConsumer;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginInterceptor;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Android 14+ USB DAC bit-perfect mixer request with pre-creation hook and lossless Float PCM alignment. */
final class UsbOutput34 implements UsbOutput {
    private static final String[] STOP_METHODS = {"pause", "stop"};
    private static final int MAX_REFRESH_PASSES = 4;

    private final PluginContext runtime;
    private final AudioManager manager;
    private final UsbAudioDeviceController physical;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = main::post;
    private final Observers observers;
    private final Object conversionLock = new Object();
    /** Media tracks seen by the play hook; true while play() is in flight. Weak so released tracks vanish. */
    private final Map<AudioTrack, Boolean> tracks = new WeakHashMap<>();
    /** Converted tracks currently open; write hooks stay alive until every converted track releases. */
    private final Map<AudioTrack, UsbWriteInterceptor> conversions = new WeakHashMap<>();
    private final Map<AudioTrack.Builder, BuilderState> builders = new WeakHashMap<>();
    private final Set<AudioTrack> routed = Collections.newSetFromMap(new WeakHashMap<>());
    private final HookGroup playbackHooks;
    private final HookGroup writeHooks;
    // Old system tracks must complete release before the controller may claim the
    // same USB output in direct mode. A stopped/paused track can still own PCM.
    private final HookGroup releaseHooks;
    private final Set<AudioTrack> ownedSystemTracks =
            Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Set<AudioTrack> retiringTracks =
            Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private boolean releaseHookInstalled;
    private Runnable afterOutputReleased;
    private final ThreadLocal<Deque<PendingCreation>> pendingCreations = ThreadLocal.withInitial(ArrayDeque::new);
    private volatile boolean enabled, closed;
    private final UsbMixerConversionStateMachine leases = new UsbMixerConversionStateMachine();
    private boolean devicesRegistered;
    private boolean mixerListening, writeHooksInstalled;
    /** Our live request, with the preference that existed before it so it can be put back. */
    private Request applied;
    /** Last request the system refused; not retried until device, attributes or format change. */
    private Request rejected;

    private final AudioRouting.OnRoutingChangedListener routing = router -> refresh();
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { refresh(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { refresh(); }
    };
    private final AudioManager.OnPreferredMixerAttributesChangedListener mixer =
            (attributes, device, settings) -> refresh();

    private interface BuilderUpdater {
        void apply(BuilderState state, Object arg);
    }

    private static final class Request {
        final AudioAttributes attributes;
        final AudioDeviceInfo device;
        final AudioMixerAttributes desired, previous;
        final UsbAudioDeviceController.Attachment attachment;
        UsbAudioDeviceController.MixerLease lease;
        Request(AudioAttributes attributes, AudioDeviceInfo device,
                AudioMixerAttributes desired, AudioMixerAttributes previous,
                UsbAudioDeviceController.Attachment attachment) {
            this.attachment = attachment;
            this.attributes = attributes;
            this.device = device;
            this.desired = desired;
            this.previous = previous;
        }
        boolean same(AudioAttributes attributes, AudioDeviceInfo device, AudioMixerAttributes desired,
                     UsbAudioDeviceController.Attachment attachment) {
            return this.device.getId() == device.getId() && this.attachment.equals(attachment)
                    && this.attributes.equals(attributes) && this.desired.equals(desired);
        }
    }

    private static final class BuilderState {
        AudioAttributes attributes;
        AudioFormat format;
        int bufferSize = -1;
        int transferMode = AudioTrack.MODE_STREAM;
        boolean adjusting;
    }

    record PendingCreation(UsbPcmConverter.Mode mode, int channels, long token) {
        static final PendingCreation EMPTY = new PendingCreation(null, 1, 0);
    }

    synchronized PendingCreation reserveCreation(UsbPcmConverter.Mode mode, int channels) {
        return new PendingCreation(mode, channels, leases.reserve());
    }

    private record PreparedTrack(AudioFormat format, int bufferSize, PendingCreation pending) {}

    private static final class SelectedMixer {
        final AudioMixerAttributes mixer;
        final UsbPcmConverter.Mode mode;
        final int priority;

        SelectedMixer(AudioMixerAttributes mixer, UsbPcmConverter.Mode mode, int priority) {
            this.mixer = mixer;
            this.mode = mode;
            this.priority = priority;
        }
    }

    UsbOutput34(PluginContext runtime) throws Exception {
        this(runtime, null); // isolated lifecycle fixtures; no mixer request without physical authority
    }

    UsbOutput34(PluginContext runtime, UsbAudioDeviceController physical) throws Exception {
        this.runtime = runtime;
        playbackHooks = new HookGroup(runtime);
        writeHooks = new HookGroup(runtime);
        releaseHooks = new HookGroup(runtime);
        this.physical = physical;
        manager = (AudioManager)runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
        if (manager == null) throw new IllegalStateException("Audio service unavailable");
        observers = new Observers(runtime, new Status(false, "正在检测 USB 音频设备"));
        try {
            manager.registerAudioDeviceCallback(devices, main);
            devicesRegistered = true;
            refresh();
        } catch (Exception | LinkageError error) {
            close();
            throw error;
        }
    }

    @Override public Status status() { return observers.current(); }
    @Override public AutoCloseable observe(Consumer<Status> observer) { return observers.add(observer); }

    @Override public synchronized void setEnabled(boolean value) {
        if (closed) return;
        // Turning on again after a failed hook installation retries it.
        if (enabled == value && !(value && leases.hookFailed())) return;
        if (!value) {
            captureRetiringTracks();
        } else {
            afterOutputReleased = null; // A newer route request supersedes the old callback.
        }
        enabled = value;
        if (value) attach();
        else {
            try { restore(); } catch (RuntimeException error) { failed(error); }
            detach();
        }
        refresh();
        if (value && leases.hookFailed()) throw new IllegalStateException("USB 播放监听未能启用");
    }

    private void attach() {
        detach();
        try {
            if (playbackHooks.closeUnconfirmed() || writeHooks.closeUnconfirmed() || releaseHooks.closeUnconfirmed())
                throw new IllegalStateException("旧系统 USB 监听卸载未确认，请重启 Apple Music");
            playbackHooks.requireInstallAllowed();
            if (!ensureReleaseHook()) throw new IllegalStateException("USB system track release observer unavailable");
            attachCreationHooks();
            Method play = AudioTrackHostTargets.track("play");
            playbackHooks.add(runtime.getHooks().observe(play, new PluginObserver() {
                @Override public void before(PluginObservation call) {
                    prepare((AudioTrack)call.getReceiver());
                }
                @Override public void after(PluginObservation call) {
                    played((AudioTrack)call.getReceiver());
                }
            }));
            for (String name : STOP_METHODS) {
                playbackHooks.add(runtime.getHooks().observe(AudioTrackHostTargets.track(name), new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (call.getThrowable() == null) stopped((AudioTrack)call.getReceiver(), false);
                    }
                }));
            }
            manager.addOnPreferredMixerAttributesChangedListener(mainExecutor, mixer);
            mixerListening = true;
            // Tracks known from an earlier "on" period may already be playing again.
            for (AudioTrack track : tracks.keySet()) listen(track);
        } catch (Exception | LinkageError error) {
            runtime.log("USB playback hooks unavailable", error);
            detach();
            leases.hookFailed(true);
        }
    }

    private void observeBuilderSetter(String method, Class<?> argType, Class<?> expectedValue, BuilderUpdater updater)
            throws NoSuchMethodException {
        playbackHooks.add(runtime.getHooks().observe(
                AudioTrackHostTargets.builder(method, argType),
                new PluginObserver() {
                    @Override public void after(PluginObservation call) {
                        if (closed || !enabled || call.getThrowable() != null) return;
                        Object recv = call.getReceiver();
                        Object[] args = call.getArguments();
                        if (!(recv instanceof AudioTrack.Builder) || args == null || args.length < 1) return;
                        if (!expectedValue.isInstance(args[0])) return;
                        synchronized (conversionLock) {
                            BuilderState state = builderStateLocked((AudioTrack.Builder) recv);
                            if (!state.adjusting) updater.apply(state, args[0]);
                        }
                    }
                }));
    }

    private void finishCreatedTrack(Object created, Throwable error) {
        Deque<PendingCreation> deque = pendingCreations.get();
        PendingCreation pending = deque.pollFirst();
        if (deque.isEmpty()) pendingCreations.remove();
        finishCreatedTrack(pending, created, error);
    }

    private void finishCreatedTrack(PendingCreation pending, Object created, Throwable error) {
        if (pending == null || pending.mode == null) return;
        synchronized (this) {
            if (!leases.finish(pending.token)) return;
            if (error == null && created instanceof AudioTrack trackInitialized
                    && AudioRouteAuthority.platformInitialized(trackInitialized)) {
                AudioTrack track = (AudioTrack) created;
                ownedSystemTracks.add(track);
                if (pending.mode != UsbPcmConverter.Mode.NONE) {
                    synchronized (conversionLock) {
                        conversions.put(track, new UsbWriteInterceptor(pending.mode, pending.channels));
                    }
                }
                if (!enabled) retiringTracks.add(track);
                return;
            }
            maybeDetachWriteHooks();
            maybeFinishOutputRelease();
            if (closed) return;
        }
        if (error != null) {
            runtime.log("USB converted AudioTrack creation failed", error);
            synchronized (this) {
                if (applied != null) {
                    rejected = new Request(applied.attributes, applied.device, applied.desired, null, applied.attachment);
                    try { restore(); }
                    catch (RuntimeException restoreError) {
                        runtime.log("USB restore after creation failure failed", restoreError);
                    }
                    main.post(this::refresh);
                }
            }
            return;
        }
    }

    private void attachCreationHooks() throws NoSuchMethodException {
        playbackHooks.add(runtime.getHooks().hook(
                AudioTrackHostTargets.constructor(
                        AudioAttributes.class, AudioFormat.class, int.class, int.class, int.class),
                false,
                new PluginHook() {
                    @Override public void before(PluginCall call) {
                        PendingCreation pending = PendingCreation.EMPTY;
                        try {
                            Object[] args = call.getArguments();
                            if (args != null && args.length >= 5
                                    && args[0] instanceof AudioAttributes
                                    && args[1] instanceof AudioFormat
                                    && args[2] instanceof Integer
                                    && args[3] instanceof Integer
                                    && (Integer) args[3] == AudioTrack.MODE_STREAM) {
                                PreparedTrack prep = prepareTrackCreation(
                                        (AudioAttributes) args[0],
                                        (AudioFormat) args[1],
                                        (Integer) args[2]);
                                if (prep != null) {
                                    pending = prep.pending;
                                    if (prep.pending.mode != UsbPcmConverter.Mode.NONE) {
                                        args[1] = prep.format;
                                        args[2] = prep.bufferSize;
                                    }
                                }
                            }
                        } finally {
                            pendingCreations.get().push(pending);
                        }
                    }

                    @Override public void after(PluginCall call) {
                        finishCreatedTrack(call.getReceiver(), call.getThrowable());
                    }
                }));

        observeBuilderSetter("setAudioAttributes", AudioAttributes.class, AudioAttributes.class,
                (state, arg) -> state.attributes = (AudioAttributes) arg);
        observeBuilderSetter("setAudioFormat", AudioFormat.class, AudioFormat.class,
                (state, arg) -> state.format = (AudioFormat) arg);
        observeBuilderSetter("setBufferSizeInBytes", int.class, Integer.class,
                (state, arg) -> state.bufferSize = (Integer) arg);
        observeBuilderSetter("setTransferMode", int.class, Integer.class,
                (state, arg) -> state.transferMode = (Integer) arg);

        playbackHooks.add(runtime.getHooks().intercept(
                AudioTrackHostTargets.builder("build"), false, chain -> {
                    AudioTrack.Builder builder = (AudioTrack.Builder) chain.getThisObject();
                    AudioAttributes attrs;
                    AudioFormat format;
                    int size;
                    synchronized (conversionLock) {
                        BuilderState state = builders.get(builder);
                        boolean eligible = state != null && !state.adjusting
                                && state.transferMode == AudioTrack.MODE_STREAM;
                        attrs = eligible ? state.attributes : null;
                        format = eligible ? state.format : null;
                        size = eligible ? state.bufferSize : 0;
                    }
                    if (attrs == null || format == null) return chain.proceed();
                    PreparedTrack prep = prepareTrackCreation(attrs, format, Math.max(0, size));
                    if (prep == null) return chain.proceed();

                    // Each invocation owns its creation. A nested constructor has a
                    // separate before/after stack and cannot consume the builder state.
                    PendingCreation pending = prep.pending;
                    if (prep.pending.mode == UsbPcmConverter.Mode.NONE) {
                        return buildConverted(chain, () -> {}, () -> {},
                                (track, error) -> finishCreatedTrack(pending, track, error));
                    }
                    boolean resize = size > 0 && prep.bufferSize > 0 && size != prep.bufferSize;
                    return buildConverted(chain,
                            () -> adjustBuilder(builder, prep.format, resize ? prep.bufferSize : 0),
                            () -> {
                                try { adjustBuilder(builder, format, resize ? size : 0); }
                                catch (RuntimeException error) { runtime.log("USB builder restore failed", error); }
                            },
                            (track, error) -> finishCreatedTrack(pending, track, error));
                }));
    }

    static Object buildConverted(PluginChain chain, Runnable apply, Runnable restore,
                                 BiConsumer<Object, Throwable> finish) throws Throwable {
        Object track;
        try {
            apply.run();
            track = chain.proceed();
        } catch (Throwable failure) {
            try { finish.accept(null, failure); }
            catch (RuntimeException cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        } finally {
            restore.run();
        }
        finish.accept(track, null);
        return track;
    }

    private void adjustBuilder(AudioTrack.Builder builder, AudioFormat format, int size) {
        synchronized (conversionLock) {
            BuilderState state = builders.get(builder);
            if (state != null) state.adjusting = true;
        }
        try {
            builder.setAudioFormat(format);
            if (size > 0) builder.setBufferSizeInBytes(size);
        } finally {
            synchronized (conversionLock) {
                BuilderState state = builders.get(builder);
                if (state != null) state.adjusting = false;
            }
        }
    }

    private BuilderState builderStateLocked(AudioTrack.Builder builder) {
        BuilderState state = builders.get(builder);
        if (state == null) {
            state = new BuilderState();
            builders.put(builder, state);
        }
        return state;
    }

    private boolean ensureWriteHooks() {
        if (writeHooks.closeUnconfirmed()) return false;
        if (writeHooksInstalled) return true;
        if (HookGroup.installBlocked(runtime)) return false;
        PluginInterceptor writeHook = chain -> {
            Object track = chain.getThisObject();
            if (!(track instanceof AudioTrack)) return chain.proceed();
            UsbWriteInterceptor conversion;
            synchronized (conversionLock) {
                conversion = conversions.get(track);
            }
            return conversion == null ? chain.proceed() : conversion.intercept(chain);
        };
        try {
            writeHooks.add(runtime.getHooks().intercept(
                    AudioTrackHostTargets.track("write", ByteBuffer.class, int.class, int.class),
                    false, writeHook));
            writeHooks.add(runtime.getHooks().intercept(
                    AudioTrackHostTargets.track("write", ByteBuffer.class, int.class, int.class, long.class),
                    false, writeHook));
            // A converted AudioTrack has an integer encoding for its entire life.
            // Guard the other overloads too so raw Float bytes cannot enter it.
            // Install these only while conversion is possible/owned; normal tracks
            // still proceed unchanged, and nested platform delegation proceeds once.
            for (Class<?> type : new Class<?>[]{byte[].class, short[].class, float[].class}) {
                if (type != float[].class) {
                    writeHooks.add(runtime.getHooks().intercept(
                            AudioTrackHostTargets.track("write", type, int.class, int.class),
                            false, writeHook));
                }
                writeHooks.add(runtime.getHooks().intercept(
                        AudioTrackHostTargets.track("write", type, int.class, int.class, int.class),
                        false, writeHook));
            }
            writeHooksInstalled = true;
            return true;
        } catch (Exception | LinkageError error) {
            runtime.log("USB write hooks unavailable", error);
            try { writeHooks.close(); }
            catch (RuntimeException cleanupError) { runtime.log("USB write hook cleanup failed", cleanupError); }
            writeHooksInstalled = false;
            return false;
        }
    }

    private boolean ensureReleaseHook() {
        if (releaseHooks.closeUnconfirmed()) return false;
        if (releaseHookInstalled) return true;
        if (HookGroup.installBlocked(runtime)) return false;
        try {
            releaseHooks.add(runtime.getHooks().observe(AudioTrackHostTargets.track("release"),
                    new PluginObserver() {
                        @Override public void after(PluginObservation call) {
                            if (call.getThrowable() == null && call.getReceiver() instanceof AudioTrack track
                                    && AudioRouteAuthority.platformReleased(track)) {
                                stopped(track, true);
                            }
                        }
                    }));
            releaseHookInstalled = true;
            return true;
        } catch (Exception | LinkageError error) {
            runtime.log("USB release observation unavailable", error);
            try { releaseHooks.close(); } catch (RuntimeException cleanup) {
                runtime.log("USB release observation cleanup failed", cleanup);
            }
            return false;
        }
    }

    // Call under this monitor, before disabling playback hooks. Track references
    // are retained only for an already observed owner until actual release.
    private void captureRetiringTracks() {
        retiringTracks.addAll(tracks.keySet());
        retiringTracks.addAll(ownedSystemTracks);
        synchronized (conversionLock) {
            retiringTracks.addAll(conversions.keySet());
        }
    }

    static boolean canReleaseOutput(boolean enabled, int inFlight, int oldTracks) {
        return UsbMixerConversionStateMachine.releasable(enabled, inFlight, oldTracks);
    }

    @Override public synchronized boolean whenOutputReleased(Runnable callback) {
        if (enabled) throw new IllegalStateException("System output must stop accepting before handoff");
        if (applied == null && leases.releasable(enabled, retiringTracks.size())) return false;
        afterOutputReleased = callback;
        return true;
    }

    @Override public synchronized void reconcilePlatformReleased() {
        var known = Collections.newSetFromMap(new java.util.IdentityHashMap<AudioTrack, Boolean>());
        known.addAll(retiringTracks);
        known.addAll(ownedSystemTracks);
        known.addAll(tracks.keySet());
        for (AudioTrack track : known)
            if (AudioRouteAuthority.platformReleased(track)) stopped(track, true);
        if (!enabled && retiringTracks.isEmpty() && applied != null)
            try { restore(); } catch (RuntimeException error) { failed(error); }
        maybeFinishOutputRelease();
    }

    private synchronized void maybeFinishOutputRelease() {
        if (applied != null || !leases.releasable(enabled, retiringTracks.size())) return;
        if (releaseHookInstalled) {
            try { releaseHooks.close(); }
            catch (RuntimeException error) { runtime.log("USB release hook cleanup failed", error); }
            releaseHookInstalled = false;
        }
        Runnable ready = afterOutputReleased;
        afterOutputReleased = null;
        if (ready != null) main.post(ready); // Never re-enter controller while holding an output lock.
    }

    private void releaseConversion(AudioTrack track) {
        boolean becameEmpty;
        synchronized (conversionLock) {
            if (conversions.remove(track) == null) return;
            becameEmpty = conversions.isEmpty();
        }
        if (becameEmpty) main.post(this::maybeDetachWriteHooks);
    }

    private synchronized void maybeDetachWriteHooks() {
        if (!writeHooksInstalled) return;
        synchronized (conversionLock) {
            if (!leases.releasable(enabled, conversions.size())) return;
        }
        try { writeHooks.close(); }
        catch (RuntimeException error) { runtime.log("USB write hook cleanup failed", error); }
        writeHooksInstalled = false;
    }

    static boolean canDetachConverters(boolean enabled, int inFlight, int converted) {
        return UsbMixerConversionStateMachine.releasable(enabled, inFlight, converted);
    }

    private void detach() {
        leases.hookFailed(false);
        try { playbackHooks.close(); }
        catch (RuntimeException error) { runtime.log("USB hook cleanup failed", error); }
        if (mixerListening) {
            mixerListening = false;
            try { manager.removeOnPreferredMixerAttributesChangedListener(mixer); }
            catch (RuntimeException error) { runtime.log("USB mixer listener cleanup failed", error); }
        }
        for (AudioTrack track : routed) {
            try { track.removeOnRoutingChangedListener(routing); }
            catch (RuntimeException error) { runtime.log("USB route listener removal failed", error); }
        }
        routed.clear();
        // A play() that was in flight when the hooks went away may never report back.
        for (Map.Entry<AudioTrack, Boolean> entry : tracks.entrySet()) entry.setValue(false);
        synchronized (conversionLock) {
            builders.clear();
        }
        maybeDetachWriteHooks();
        maybeFinishOutputRelease();
    }

    private void listen(AudioTrack track) {
        if (!routed.add(track)) return;
        try {
            track.addOnRoutingChangedListener(routing, main);
        } catch (RuntimeException error) {
            routed.remove(track);
            runtime.log("USB route listener registration failed", error);
        }
    }

    private PreparedTrack prepareTrackCreation(AudioAttributes attributes, AudioFormat format, int bufferSize) {
        if (closed || !enabled) return null;
        if (attributes == null || format == null) return null;
        if (attributes.getUsage() != AudioAttributes.USAGE_MEDIA) return null;
        if (format.getSampleRate() <= 0 || format.getChannelCount() <= 0) return null;
        if (!UsbPcmConverter.isLinearPcm(format.getEncoding())) return null;
        if (runtime.getApplication().checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        synchronized (this) {
            // If partial hook registration could not be fully removed, it
            // must not admit another converted AudioTrack after setup failed.
            if (closed || !enabled || leases.hookFailed()) return null;
            AudioDeviceInfo device = plannedUsbDevice(attributes);
            if (device == null) return null;
            SelectedMixer selected = selectBestMixerAttributes(device, format);
            if (selected == null) return null;
            if (!requestMixerAttributes(attributes, device, selected.mixer)) {
                main.post(this::refresh);
                return null;
            }
            if (selected.mode == UsbPcmConverter.Mode.NONE) {
                return new PreparedTrack(format, bufferSize, reserveCreation(selected.mode, format.getChannelCount()));
            }
            if (!ensureWriteHooks()) return null;
            AudioFormat converted = new AudioFormat.Builder(format)
                    .setEncoding(selected.mode.outputEncoding)
                    .build();
            int minBytes = 0;
            if (format.getChannelMask() != AudioFormat.CHANNEL_INVALID && format.getChannelMask() != 0) {
                int reported = AudioTrack.getMinBufferSize(
                        format.getSampleRate(), format.getChannelMask(), selected.mode.outputEncoding);
                if (reported > 0) minBytes = reported;
            }
            int targetBuf = UsbPcmConverter.targetBufferSize(
                    selected.mode, bufferSize, format.getChannelCount(), minBytes);
            return new PreparedTrack(converted, targetBuf, reserveCreation(selected.mode, converted.getChannelCount()));
        }
    }

    private synchronized void prepare(AudioTrack track) {
        if (closed || !enabled || leases.hookFailed()) return;
        try {
            if (track.getAudioAttributes().getUsage() != AudioAttributes.USAGE_MEDIA) return;
            tracks.put(track, true); // The play call is about to start this stream.
            listen(track);
            refresh();
        } catch (RuntimeException error) {
            failed(error);
        }
    }
    private synchronized void played(AudioTrack track) {
        if (closed || !tracks.containsKey(track)) return;
        tracks.put(track, false); // From here the real play state decides.
        refresh();
    }
    private synchronized void stopped(AudioTrack track, boolean released) {
        if (released) {
            releaseConversion(track);
            ownedSystemTracks.remove(track);
            retiringTracks.remove(track);
            if (!enabled && retiringTracks.isEmpty() && applied != null)
                try { restore(); } catch (RuntimeException error) { failed(error); }
            maybeFinishOutputRelease();
        }
        if (closed || !tracks.containsKey(track)) return;
        if (released) {
            tracks.remove(track);
            if (routed.remove(track)) {
                try { track.removeOnRoutingChangedListener(routing); }
                catch (RuntimeException error) { runtime.log("USB route listener removal failed", error); }
            }
        } else {
            tracks.put(track, false);
        }
        refresh();
    }

    private static boolean usb(AudioDeviceInfo device) {
        return device != null && device.isSink() && (device.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
                || device.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                || device.getType() == AudioDeviceInfo.TYPE_USB_ACCESSORY);
    }
    private List<AudioMixerAttributes> perfectFormats(AudioDeviceInfo device) {
        List<AudioMixerAttributes> formats = new ArrayList<>();
        for (AudioMixerAttributes attributes : manager.getSupportedMixerAttributes(device)) {
            if (attributes.getMixerBehavior() == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) formats.add(attributes);
        }
        return formats;
    }
    static boolean sameGeometry(AudioFormat actual, AudioFormat supported) {
        return actual.getSampleRate() == supported.getSampleRate()
                && actual.getChannelMask() == supported.getChannelMask()
                && actual.getChannelIndexMask() == supported.getChannelIndexMask();
    }
    static boolean matches(AudioFormat actual, AudioFormat supported) {
        return sameGeometry(actual, supported) && actual.getEncoding() == supported.getEncoding();
    }
    private SelectedMixer selectBestMixerAttributes(AudioDeviceInfo device, AudioFormat actual) {
        List<AudioMixerAttributes> formats = perfectFormats(device);
        if (formats.isEmpty()) return null;
        SelectedMixer best = null;
        for (AudioMixerAttributes candidate : formats) {
            AudioFormat supported = candidate.getFormat();
            if (!sameGeometry(actual, supported)) continue;
            int priority = UsbPcmConverter.conversionPriority(actual.getEncoding(), supported.getEncoding());
            if (priority < 0) continue;
            if (best == null || priority < best.priority) {
                best = new SelectedMixer(
                        candidate,
                        UsbPcmConverter.selectConversion(actual.getEncoding(), supported.getEncoding()),
                        priority);
                if (priority == 0) break;
            }
        }
        return best;
    }
    private AudioDeviceInfo plannedUsbDevice(AudioAttributes attributes) {
        List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(attributes);
        return planned.size() == 1 && usb(planned.get(0)) ? planned.get(0) : null;
    }
    private AudioDeviceInfo destination(AudioTrack track) {
        if (Build.VERSION.SDK_INT >= 36) {
            List<AudioDeviceInfo> actual = Api36.routes(track);
            if (actual.size() > 1) return null;
            if (actual.size() == 1) return actual.get(0);
        } else {
            AudioDeviceInfo routed = track.getRoutedDevice();
            if (routed != null) return routed;
        }
        // Before play(), routing may not yet exist. Query only the planned route.
        List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(track.getAudioAttributes());
        return planned.size() == 1 ? planned.get(0) : null;
    }

    private static final class Api36 {
        static List<AudioDeviceInfo> routes(AudioTrack track) {
            List<AudioDeviceInfo> routes = track.getRoutedDevices();
            return routes == null ? Collections.emptyList() : routes;
        }
    }

    static boolean confirmsSingleRoute(int expected, int... actual) {
        return expected >= 0 && actual.length == 1 && actual[0] == expected;
    }

    private boolean confirmedUsbRoute(AudioTrack track, AudioDeviceInfo expected) {
        if (physical == null || applied == null || applied.lease == null) return false;
        List<AudioDeviceInfo> actual = Build.VERSION.SDK_INT >= 36
                ? Api36.routes(track) : java.util.Collections.singletonList(track.getRoutedDevice());
        return applied.lease.proof.matches(expected) && physical.validRouteProof(applied.lease.proof, actual);
    }
    private boolean connected(int id) {
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getId() == id) return true;
        }
        return false;
    }

    private boolean requestMixerAttributes(
            AudioAttributes attributes, AudioDeviceInfo device, AudioMixerAttributes matched) {
        if (!leases.beginMixer()) return false;
        try { return requestMixerInternal(attributes, device, matched); }
        finally { leases.endMixer(); }
    }

    private boolean requestMixerInternal(
            AudioAttributes attributes, AudioDeviceInfo device, AudioMixerAttributes matched) {
        UsbAudioDeviceController.Attachment attachment = physical == null ? null : physical.captureSystemAttachment(device);
        if (attachment == null) return false;
        if (applied != null && applied.same(attributes, device, matched, attachment)) {
            return physical.validMixerLease(applied.lease, device)
                    && matched.equals(manager.getPreferredMixerAttributes(attributes, device));
        }
        if (rejected != null && rejected.same(attributes, device, matched, attachment)) {
            restoreInternal();
            return false;
        }
        restoreInternal();
        if (applied != null) return false;
        rejected = null;
        UsbAudioDeviceController.MixerLease lease = physical.reserveMixerLease(attachment, device);
        if (lease == null) return false;
        AudioMixerAttributes previous;
        try {
            if (!physical.validMixerLease(lease, device)) {
                physical.releaseMixerLease(lease);
                return false;
            }
            previous = manager.getPreferredMixerAttributes(attributes, device);
        } catch (RuntimeException error) {
            physical.releaseMixerLease(lease); // no mutating call occurred
            throw error;
        }
        if (!physical.validMixerLease(lease, device)) {
            physical.releaseMixerLease(lease);
            return false;
        }
        // Publish ownership before invoking even a potentially side-effecting false/throw.
        Request request = new Request(attributes, device, matched, previous, attachment);
        request.lease = lease;
        applied = request;
        boolean accepted = manager.setPreferredMixerAttributes(attributes, device, matched);
        if (!physical.validMixerLease(lease, device)) return false;
        AudioMixerAttributes observed = manager.getPreferredMixerAttributes(attributes, device);
        if (!physical.validMixerLease(lease, device)) return false;
        if (!accepted || !matched.equals(observed)) {
            rejected = new Request(attributes, device, matched, null, attachment);
            restoreInternal(); // verifies any side effect before releasing admission
            return false;
        }
        return true;
    }

    private volatile boolean spatialRendering;

    @Override public void setSpatialRendering(boolean active) {
        if (spatialRendering == active) return;
        spatialRendering = active;
        if (enabled) refresh();
    }

    private synchronized void refresh() {
        if (closed) return;
        if (!leases.beginRefresh()) return;
        try {
            int passes = 0;
            do {
                leases.beginPass();
                try {
                    if (physical != null && physical.listenerReady())
                        physical.reconcilePorts(physical.routeGeneration(), manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
                    refreshState();
                    if (!enabled) maybeFinishOutputRelease();
                } catch (RuntimeException error) {
                    failed(error);
                }
            } while (leases.dirty() && !closed && ++passes < MAX_REFRESH_PASSES);
        } finally {
            leases.endRefresh();
        }
    }
    private void publish(boolean supported, String message) {
        observers.publish(new Status(supported, message));
    }
    private void refreshState() {
        if (runtime.getApplication().checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            restore();
            publish(false, "Apple Music 没有修改音频设置的权限。");
            return;
        }
        boolean anyUsb = false, anyPerfect = false;
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!usb(device)) continue;
            anyUsb = true;
            if (!perfectFormats(device).isEmpty()) anyPerfect = true;
        }
        if (!anyUsb) {
            restore();
            publish(false, "未检测到 USB 音频设备，请检查连接。");
            return;
        }
        if (!anyPerfect) {
            restore();
            publish(false, "已连接的 USB 设备暂不支持逐比特输出。");
            return;
        }
        if (!enabled) {
            restore();
            rejected = null;
            publish(true, leases.releasable(enabled, retiringTracks.size())
                    ? "已连接支持逐比特输出的 USB 设备。"
                    : "等待旧系统音轨释放后切换输出；如停顿请重新播放或切歌。");
            return;
        }
        if (leases.hookFailed()) {
            restore();
            publish(true, "无法获取 Apple Music 的播放状态，逐比特输出未生效。");
            return;
        }
        AudioTrack current = null;
        AudioDeviceInfo device = null;
        for (Map.Entry<AudioTrack, Boolean> entry : tracks.entrySet()) {
            AudioTrack track = entry.getKey();
            AudioDeviceInfo output;
            try {
                if (!entry.getValue() && track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) continue;
                if (Build.VERSION.SDK_INT >= 36 && Api36.routes(track).size() > 1) {
                    restore();
                    publish(true, "系统正在同时向多个设备输出，未请求逐比特输出。");
                    return;
                }
                output = destination(track);
            } catch (RuntimeException error) {
                continue; // Released or otherwise unusable track.
            }
            if (output == null || !usb(output)) continue;
            if (current != null) {
                restore();
                publish(true, "多个音频流正在播放。恢复单路播放后将重试。");
                return;
            }
            current = track;
            device = output;
        }
        if (current == null) {
            restore();
            rejected = null;
            publish(true, "下次开始播放时将请求逐比特输出。");
            return;
        }
        List<AudioMixerAttributes> formats = perfectFormats(device);
        if (formats.isEmpty()) {
            restore();
            publish(false, "当前 USB 设备暂不支持逐比特输出。");
            return;
        }
        AudioFormat actual = current.getFormat();
        AudioMixerAttributes matched = null;
        for (AudioMixerAttributes candidate : formats) {
            if (matches(actual, candidate.getFormat())) { matched = candidate; break; }
        }
        if (matched == null) {
            restore();
            SelectedMixer fallback = actual.getEncoding() == AudioFormat.ENCODING_PCM_FLOAT
                    ? selectBestMixerAttributes(device, actual) : null;
            if (fallback != null && rejected != null
                    && rejected.same(current.getAudioAttributes(), device, fallback.mixer,
                        physical == null ? null : physical.captureSystemAttachment(device))) {
                publish(true, "系统未接受逐比特输出请求，正在使用默认输出。");
            } else if (fallback != null) {
                publish(true, "当前音轨为浮点 PCM，切歌或重新播放时将重试 · "
                        + actual.getSampleRate() + " Hz");
            } else {
                publish(true, "当前音频格式不支持逐比特输出 · " + actual.getSampleRate() + " Hz");
            }
            return;
        }
        AudioAttributes attributes = current.getAudioAttributes();
        if (!requestMixerAttributes(attributes, device, matched)) {
            publish(true, "系统未接受逐比特输出请求，正在使用默认输出。");
            return;
        }
        AudioMixerAttributes preference = manager.getPreferredMixerAttributes(attributes, device);
        if (applied == null || !physical.validSystemAttachment(applied.attachment)
                || !matched.equals(preference)) {
            // Someone else changed it; do not fight back, and restore() will leave theirs alone.
            publish(true, "系统输出设置已更改，请重新播放。");
            return;
        }
        String progress = confirmedUsbRoute(current, device)
                ? "系统已接受逐比特请求，USB 路由及格式匹配（未验证实际逐比特传输）"
                : "系统已接受逐比特输出请求，正在确认输出设备";
        UsbWriteInterceptor conv;
        synchronized (conversionLock) {
            conv = conversions.get(current);
        }
        String detail = conv != null
                ? " · " + actual.getSampleRate() + " Hz (Float 已对齐至 " + UsbPcmConverter.encodingLabel(conv.mode.outputEncoding) + "，非原始位深证明)"
                : " · " + actual.getSampleRate() + " Hz";
        publish(true, (spatialRendering ? "SpatialEnhancer 空间渲染 PCM（非原始音轨逐比特）" : progress) + detail);
    }

    /**
     * Withdraws our request. The earlier preference is put back only while ours is still the active one,
     * so a value another plugin set afterwards is never overwritten.
     */
    private void restore() {
        if (!leases.beginMixer()) throw new IllegalStateException("USB 混音器请求仍在执行");
        try { restoreInternal(); }
        finally { leases.endMixer(); }
    }

    private void restoreInternal() {
        Request request = applied;
        if (request == null) return;
        if (!enabled && !retiringTracks.isEmpty()) return; // actual platform release first
        // The old request belongs to an attachment, not a reusable AudioPort ID.
        // Never restore its settings onto a replacement DAC.
        if (physical == null) throw new IllegalStateException("USB attachment authority unavailable");
        if (!physical.mixerPhysicallyRemoved(request.lease)) {
            if (!physical.validMixerLease(request.lease, request.device))
                throw new IllegalStateException("旧 USB 系统混音器归属未确认，等待设备路由");
            AudioMixerAttributes current = manager.getPreferredMixerAttributes(request.attributes, request.device);
            if (!physical.validMixerLease(request.lease, request.device))
                throw new IllegalStateException("USB 混音器查询期间路由已变化");
            if (request.desired.equals(current) && !java.util.Objects.equals(current, request.previous)) {
                if (!physical.validMixerLease(request.lease, request.device))
                    throw new IllegalStateException("USB 混音器恢复前路由已变化");
                boolean success = request.previous == null
                        ? manager.clearPreferredMixerAttributes(request.attributes, request.device)
                        : manager.setPreferredMixerAttributes(request.attributes, request.device, request.previous);
                if (!physical.validMixerLease(request.lease, request.device))
                    throw new IllegalStateException("USB 混音器恢复期间路由已变化");
                AudioMixerAttributes observed = manager.getPreferredMixerAttributes(request.attributes, request.device);
                if (!physical.validMixerLease(request.lease, request.device)
                        || !success || !java.util.Objects.equals(observed, request.previous))
                    throw new IllegalStateException("Could not verify restored preferred USB mixer");
            }
        }
        physical.releaseMixerLease(request.lease);
        applied = null;
    }
    private void failed(RuntimeException error) {
        runtime.log("USB output request failed", error);
        publish(false, "USB 输出检测或配置失败，详情见插件日志");
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            captureRetiringTracks();
            enabled = false;
            afterOutputReleased = null;
            if (devicesRegistered) {
                devicesRegistered = false;
                try { manager.unregisterAudioDeviceCallback(devices); }
                catch (RuntimeException error) { runtime.log("USB device callback cleanup failed", error); }
            }
            // The old AudioTrack's encoding is immutable. Keep only its write/release
            // hooks until the last integer track (including an in-flight build) is gone.
            detach();
            try { restore(); }
            catch (RuntimeException error) { runtime.log("USB settings restoration failed", error); }
            // If restore failed, retain the record for a real retirement/route event.
            tracks.clear();
            main.removeCallbacksAndMessages(null);
            maybeDetachWriteHooks();
            maybeFinishOutputRelease();
        }
        observers.close();
    }
}
