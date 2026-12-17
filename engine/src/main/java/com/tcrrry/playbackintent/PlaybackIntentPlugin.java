package com.tcrrry.playbackintent;

import dev.amenhancer.plugin.api.*;
import java.util.ArrayList;
import java.util.List;

public final class PlaybackIntentPlugin extends AmppPlugin {
    private final List<PluginRegistration> registrations = new ArrayList<>();
    private PlaybackIntentCoordinator coordinator;
    private PluginContext runtime;
    private HostContract host;
    private NativeRepeatButtonBridge nativeRepeat;
    private RepeatCommand repeatCommand;
    private volatile boolean active;
    private volatile int lastModeIntent = PlaybackIntentPolicy.INTENT_NONE;
    private final ThreadLocal<Boolean> reconcilingMode = new ThreadLocal<>();
    private final RadioRepeatExperiment radio = new RadioRepeatExperiment();
    private final PlaybackIntentClickGate clickGate = new PlaybackIntentClickGate(android.os.SystemClock::uptimeMillis, 10_000L);
    private final PlaybackIntentClickObserver clickObserver = new PlaybackIntentClickObserver(clickGate, () -> { if (coordinator != null) coordinator.newUserAction(); });
    private final ThreadLocal<Boolean> readingRadio = new ThreadLocal<>();

    @Override public void onLoad(PluginContext context) throws Exception {
        if (!PlaybackIntentPolicy.supportsHost(context.getHostPackageName(), context.getHostVersionName(), context.getHostVersionCode()))
            throw new PluginUnsupportedException("播放模式优化仅适配 Apple Music 7.0.0-beta / 1609、1613，7.0.0 / 1614、7.0.1 / 1622、7.0.3 / 1626、7.1.0-beta / 1629、1631 和 7.1.0 / 1635");
        runtime = context;
        host = new HostContract(context.getHostClassLoader());
        coordinator = new PlaybackIntentCoordinator(host);
        repeatCommand = new RepeatCommand(host, radio, coordinator);
        nativeRepeat = new NativeRepeatButtonBridge(context, host, radio, repeatCommand);
        registrations.add(context.claimResource("com.tcrrry.playbackintent.queue-modes", true));
        nativeRepeat.register(registrations);
        clickObserver.register(context, registrations);
        if (context.getHostVersionCode() == 1622L || context.getHostVersionCode() == 1626L) {
            try {
                new AlbumComposePlaybackBridge(clickObserver, clickGate).register(context, registrations);
            } catch (Exception error) {
                context.log("Album Compose playback unavailable", error);
            }
        }
        registrations.add(context.getHooks().observe(host.addItems, new PluginObserver() {
            @Override public void before(PluginObservation call) throws Exception {
                synchronized (call.getReceiver()) {
                    Object[] args = call.getArguments();
                    int insertion = (Integer) args[1];
                    boolean explicit = PlaybackIntentPolicy.replacesQueue(insertion)
                            && (insertion == 7 || clickGate.consumeAny());
                    coordinator.requested(call.getReceiver(), args[0], insertion, explicit);
                }
            }
            @Override public void after(PluginObservation call) {
                if (call.getThrowable() != null) coordinator.requestFailed(call.getArguments()[0]);
            }
        }));
        registrations.add(context.getHooks().observe(host.setRepeat, new PluginObserver() {
            @Override public void before(PluginObservation call) {
                synchronized (call.getReceiver()) {
                    if (reconcilingMode.get() == null) {
                        Object[] args = call.getArguments();
                        if (args != null && args.length > 0 && args[0] instanceof Integer) {
                            lastModeIntent = ((Integer) args[0]) == 1
                                    ? PlaybackIntentPolicy.INTENT_REPEAT_ONE
                                    : PlaybackIntentPolicy.INTENT_NONE;
                        }
                    }
                    coordinator.modeCommand(call.getReceiver());
                    radio.clear(call.getReceiver());
                }
            }
        }));
        registrations.add(context.getHooks().observe(host.applyRepeat, new PluginObserver() {
            @Override public void before(PluginObservation call) throws Exception {
                if (reconcilingMode.get() != null) return;
                Object manager = call.getReceiver();
                synchronized (manager) {
                    int repeat = (Integer) call.getArguments()[0];
                    if (repeat == 1) {
                        lastModeIntent = PlaybackIntentPolicy.INTENT_REPEAT_ONE;
                    } else if (lastModeIntent == PlaybackIntentPolicy.INTENT_REPEAT_ONE) {
                        lastModeIntent = PlaybackIntentPolicy.INTENT_NONE;
                    }
                    if (active && PlaybackIntentPolicy.conflictsWithRepeatOne(repeat, host.shuffle(manager))
                            && host.canRepeat(manager) && host.canShuffle(manager)) {
                        invokeApplyShuffle(manager, 0);
                    }
                }
            }
        }));
        registrations.add(context.getHooks().observe(host.applyShuffle, new PluginObserver() {
            @Override public void before(PluginObservation call) throws Exception {
                if (reconcilingMode.get() != null) return;
                Object manager = call.getReceiver();
                synchronized (manager) {
                    int shuffle = (Integer) call.getArguments()[0];
                    if (!active || shuffle <= 0) return;
                    lastModeIntent = PlaybackIntentPolicy.INTENT_SHUFFLE;
                    if (radio.wantsOverride(manager)) {
                        radio.clear(manager);
                        host.notifyModes(manager);
                    }
                    boolean activeConflict = PlaybackIntentPolicy.conflictsWithRepeatOne(host.activeRepeat(manager), shuffle);
                    boolean storedConflict = host.repeat(manager) == 1;
                    if ((activeConflict || storedConflict) && host.canShuffle(manager)) {
                        if (host.canRepeat(manager)) {
                            invokeApplyRepeat(manager, 0);
                        } else if (storedConflict) {
                            host.clearAtNativePublication(manager);
                        }
                    }
                }
            }
        }));
        registrations.add(context.getHooks().observe(host.addItemsInternal, new PluginObserver() {
            @Override public void before(PluginObservation call) {
                Object[] args = call.getArguments();
                coordinator.beginCommit(call.getReceiver(), args[0], (Integer) args[1]);
            }
            @Override public void after(PluginObservation call) {
                boolean clearedFallback = false;
                Object manager = call.getReceiver();
                try {
                    if (call.getThrowable() == null && active) {
                        synchronized (manager) {
                            clearedFallback = coordinator.afterCommitFallback(manager);
                            if (clearedFallback) radio.clear(manager);
                        }
                        if (clearedFallback) {
                            runtime.log("Playback intent: stale repeat cleared via post-commit fallback", null);
                            try { host.notifyModes(manager); } catch (Exception ignored) {}
                        }
                    }
                } catch (Exception error) {
                    runtime.log("Playback intent post-commit fallback failed", error);
                } finally {
                    coordinator.endCommit();
                }
            }
        }));
        registrations.add(context.getHooks().observe(host.publish, new PluginObserver() {
            @Override public void before(PluginObservation call) throws Exception {
                synchronized (call.getReceiver()) {
                    radio.observe(call.getReceiver());
                    if (coordinator.beforeNativePublication(call.getReceiver())) {
                        radio.clear(call.getReceiver());
                        runtime.log("Playback intent: stale repeat cleared at new queue commit", null);
                    }
                }
            }
            @Override public void after(PluginObservation call) throws Exception {
                nativeRepeat.refresh();
                if (active && call.getThrowable() == null) restoreCompatibleModes(call.getReceiver());
            }
        }));
        registrations.add(context.getHooks().observe(host.setCurrentIndex, new PluginObserver() {
            @Override public void after(PluginObservation call) {
                if (call.getThrowable() == null) { radio.observe(call.getReceiver()); nativeRepeat.refresh(); }
            }
        }));
        registrations.add(context.getHooks().hook(host.getRepeat, false, new PluginHook() {
            @Override public void after(PluginCall call) throws Exception {
                if (call.getThrowable() == null && radio.latest() == null) radio.observe(call.getReceiver());
                if (call.getThrowable() != null || readingRadio.get() != null || !radio.wantsOverride(call.getReceiver())) return;
                readingRadio.set(true);
                try {
                    synchronized (call.getReceiver()) {
                        int original = (Integer) call.getResult();
                        int effective = radio.effective(call.getReceiver(), original, host.radioSnapshot(call.getReceiver()));
                        if (effective != original) call.returnResult(effective);
                    }
                } catch (Exception error) {
                    radio.clear(call.getReceiver());
                    runtime.log("Radio experiment stopped after an unavailable snapshot", error);
                } finally { readingRadio.remove(); }
            }
        }));
        context.onClose(this::onStop);
    }

    private void invokeApplyRepeat(Object manager, int repeatMode) throws Exception {
        reconcilingMode.set(true);
        try {
            host.applyRepeat.invoke(manager, repeatMode);
        } finally {
            reconcilingMode.remove();
        }
    }

    private void invokeApplyShuffle(Object manager, int shuffleMode) throws Exception {
        reconcilingMode.set(true);
        try {
            host.applyShuffle.invoke(manager, shuffleMode, true);
        } finally {
            reconcilingMode.remove();
        }
    }

    // Reconcile conflicting repeat-one + shuffle modes respecting whichever intent the user triggered latest.
    private void restoreCompatibleModes(Object manager) throws Exception {
        synchronized (manager) {
            if (!PlaybackIntentPolicy.conflictsWithRepeatOne(host.activeRepeat(manager), host.shuffle(manager))) return;
        }
        host.postQueueWork(manager, () -> {
            synchronized (manager) {
                if (!active || radio.latest() != manager) return;
                try {
                    if (PlaybackIntentPolicy.conflictsWithRepeatOne(host.activeRepeat(manager), host.shuffle(manager))
                            && host.canRepeat(manager) && host.canShuffle(manager)) {
                        if (PlaybackIntentPolicy.shouldClearRepeatOnConflict(lastModeIntent)) {
                            invokeApplyRepeat(manager, 0);
                        } else {
                            invokeApplyShuffle(manager, 0);
                        }
                    }
                } catch (Exception error) {
                    runtime.log("Saved playback modes could not be reconciled", error);
                }
            }
        });
    }

    @Override public void onStart() {
        coordinator.start(); clickObserver.start(); radio.start(); nativeRepeat.start(); active = true;
    }
    public Object observedQueue() { return radio.latest(); }
    public void resumeObservedQueue(Object manager) throws Exception {
        if (manager != null && host.getRepeat.getDeclaringClass().isInstance(manager)) {
            radio.observe(manager);
            host.notifyModes(manager);
        }
    }
    @Override public PluginSettingsSession createSettings(android.content.Context context) {
        return new RadioExperimentSettings(context, radio, host, repeatCommand, runtime);
    }
    @Override public void onStop() {
        active = false;
        Object manager = radio.latest();
        clickObserver.stop();
        radio.stop();
        if (nativeRepeat != null) nativeRepeat.stop();
        if (coordinator != null) coordinator.stop();
        for (int i = registrations.size() - 1; i >= 0; i--) {
            try { registrations.get(i).close(); }
            catch (Exception error) { if (runtime != null) runtime.log("Playback intent cleanup failed", error); }
        }
        registrations.clear();
        if (host != null && manager != null) {
            try { host.notifyModes(manager); }
            catch (Exception error) { if (runtime != null) runtime.log("Radio restore notification failed", error); }
        }
    }
}
