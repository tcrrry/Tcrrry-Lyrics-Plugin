package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.PluginContext;
import java.util.function.Consumer;

/**
 * All route changes go through AudioRouteAuthority. The two engines retire or
 * prepare their own resources, but make no grant decisions. Closing an old
 * physical resource acknowledges that resource, not the intent that started it:
 * any completion wakes advance() for the newest request.
 */
final class AudioOutputController implements AutoCloseable {
    private final PluginContext runtime;
    private final AudioRouteAuthority authority;
    private final UsbExclusiveOutput exclusive;
    private final UsbAudioDeviceController physical;
    private final UsbOutput bitPerfect;
    private final UsbOutput.Observers exclusiveObservers, mixerObservers;
    private final AutoCloseable directStatus, systemStatus;
    private final Runnable wake = this::advanceAsync;
    private volatile boolean closed;
    private boolean closing, changing, advancing, dirty;
    private long preparedToken = -1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable retry = this::recheck;
    private boolean retryPosted;
    private int retries;
    private volatile String engineWait;

    private synchronized void recheck() {
        retryPosted = false;
        advanceAsync();
    }

    // An AudioTrack can reach UNINITIALIZED without our release hook
    // running. Retry the same receipt checks, never grant on a timeout.
    private void updateRetry() {
        AudioRouteAuthority.Phase phase = authority.phase();
        if (closed || closing || (phase != AudioRouteAuthority.Phase.QUIESCING
                && phase != AudioRouteAuthority.Phase.STARTING && !authority.awaitingLateRelease())) {
            if (retryPosted) main.removeCallbacks(retry);
            retryPosted = false;
            retries = 0;
            engineWait = null;
        } else if (!retryPosted) {
            long[] delays = { 100L, 150L, 250L, 400L, 600L };
            retryPosted = main.postDelayed(retry, delays[Math.min(delays.length - 1, retries)]);
            retries = Math.min(delays.length - 1, retries + 1);
        }
    }

    AudioOutputController(PluginContext runtime, UsbExclusiveConfig.Store configStore) {
        this(runtime, configStore, new AudioRouteAuthority(runtime));
    }

    AudioOutputController(PluginContext runtime, UsbExclusiveConfig.Store configStore, AudioRouteAuthority authority) {
        this.runtime = runtime;
        this.authority = authority;
        this.exclusive = new UsbExclusiveOutput(runtime, configStore, true);
        this.physical = exclusive.deviceAuthority();
        this.bitPerfect = UsbOutput.create(runtime, physical);
        exclusiveObservers = new UsbOutput.Observers(runtime, exclusive.status());
        mixerObservers = new UsbOutput.Observers(runtime, bitPerfect.status());
        authority.setListener(wake, exclusive, physical);
        directStatus = exclusive.observe(ignored -> { publish(); wake.run(); });
        systemStatus = bitPerfect.observe(ignored -> { publish(); wake.run(); });
    }

    synchronized void apply(Settings settings) {
        if (closed || closing) return;
        boolean master = settings.checked(Settings.Feature.USB);
        boolean direct = master && settings.enabled(Settings.Feature.USB_EXCLUSIVE);
        boolean mixer = master && settings.enabled(Settings.Feature.BIT_PERFECT) && !direct;
        AudioRouteAuthority.Mode target = direct ? AudioRouteAuthority.Mode.EXCLUSIVE
                : mixer ? AudioRouteAuthority.Mode.SYSTEM_MIXER : AudioRouteAuthority.Mode.NATIVE;

        // Physical identity observation is necessary before either USB engine is
        // allowed to acquire. Observer-only startup admits no new native streams.
        authority.install();
        changing = true;
        try {
        if (target != AudioRouteAuthority.Mode.NATIVE && !physical.startListening())
            throw new IllegalStateException("USB 设备生命周期监听未能注册，未接管播放");
        long previous = authority.generation();
        long token = authority.request(target);
        if (token != previous || authority.phase() != AudioRouteAuthority.Phase.STABLE) {
            preparedToken = -1;
            // Close engine admission while the common route gate is quiescing.
            exclusive.setEnabled(false);
            bitPerfect.setEnabled(false);
            physical.requestCloseReconcile();
        }
        } finally { changing = false; }
        advance(true);
        publish();
    }

    static Runnable guardedTransition(Runnable transition, Consumer<Throwable> failure) {
        return () -> {
            try { transition.run(); }
            catch (RuntimeException | LinkageError error) { failure.accept(error); }
        };
    }

    private synchronized void advanceAsync() {
        if (closed || authority.phase() == AudioRouteAuthority.Phase.CLOSED) return;
        if (changing) { dirty = true; return; }
        long token = authority.generation();
        guardedTransition(() -> advance(false), error -> {
            authority.fail(token, "USB 异步交接未确认，请重新应用设置");
            runtime.log("USB delayed output transition failed", error);
        }).run();
    }

    private void advance(boolean synchronous) {
        // A release/status observation may synchronously wake a simulated main
        // handler. Do not reenter an incomplete teardown/start transaction.
        if (advancing) { dirty = true; return; }
        advancing = true;
        try {
            int passes = 0;
            do {
                dirty = false;
                try { advanceOnce(); }
                catch (RuntimeException | LinkageError error) {
                    preparedToken = -1;
                    authority.fail(authority.generation(), "USB 模式启动或退出未确认，请重新应用设置");
                    try { exclusive.setEnabled(false); }
                    catch (RuntimeException | LinkageError e) { if (e != error) error.addSuppressed(e); }
                    try { bitPerfect.setEnabled(false); }
                    catch (RuntimeException | LinkageError e) { if (e != error) error.addSuppressed(e); }
                    runtime.log("USB delayed output transition failed", error);
                    // A failed unstarted transition from native has no new
                    // physical owner: restore normal native admission only if
                    // both engines actually relinquished any partial setup.
                    try { recoverFailedSetup(); }
                    catch (RuntimeException | LinkageError cleanup) {
                        if (cleanup != error) error.addSuppressed(cleanup);
                        runtime.log("USB failed-setup retirement pending", cleanup);
                    }
                    if (synchronous) throw error;
                }
                publish();
            } while (dirty && !closed && ++passes < 8);
        } finally { advancing = false; updateRetry(); }
    }

    private void advanceOnce() {
        if (closed) return;
        AudioRouteAuthority.Phase phase = authority.phase();
        if (phase == AudioRouteAuthority.Phase.STABLE) {
            // A pre-start track can first announce itself after the USB grant.
            // Reconcile just the ownership records, without cycling the DAC.
            if (authority.awaitingLateRelease()) authority.reconcileReleased();
            if (authority.mode() == AudioRouteAuthority.Mode.NATIVE) finishNative();
            return;
        }
        if (phase == AudioRouteAuthority.Phase.FAILED) { recoverFailedSetup(); return; }
        if (phase == AudioRouteAuthority.Phase.CLOSED) return;
        long token = authority.generation();
        AudioRouteAuthority.Mode target = authority.desired();
        authority.reconcileReleased();
        exclusive.reconcilePlatformReleased();
        bitPerfect.reconcilePlatformReleased();

        if (preparedToken != token) {
            // Both resource paths independently acknowledge retirement; neither
            // can grant output. Never unregister the central observation window.
            if (exclusive.isDraining()) exclusive.discardDormantTracks(authority.sealDormantTracks(token));
            boolean waitExclusive = exclusive.whenDrained(wake);
            boolean waitSystem = bitPerfect.whenOutputReleased(wake);
            engineWait = waitExclusive ? "正在等待原 USB 独占会话结束"
                    : waitSystem || physical.hasMixerLease() ? "正在等待系统逐比特输出退出"
                    : physical.outputPending() ? "正在等待 USB 设备完成交接" : null;
            if (engineWait != null) return;
            if (!authority.canPrepare(token)) return;
            if (target != AudioRouteAuthority.Mode.NATIVE && !authority.platformReady()) return;
            if (!authority.beginSetup(token)) return;
            if (target != AudioRouteAuthority.Mode.NATIVE && !physical.listenerReady())
                throw new IllegalStateException("USB 设备身份监听失效，未接管播放");
            if (target == AudioRouteAuthority.Mode.EXCLUSIVE) exclusive.setEnabled(true);
            else if (target == AudioRouteAuthority.Mode.SYSTEM_MIXER) bitPerfect.setEnabled(true);
            preparedToken = token;
        }
        // Engine hooks are now installed, but their play/write operations are held
        // by the common gate. Commit rechecks the actual current generation and
        // all in-flight creation/operation tickets before opening that gate.
        if (authority.commit(token) && target == AudioRouteAuthority.Mode.NATIVE) finishNative();
    }

    private void recoverFailedSetup() {
        // Resource acknowledgements remain valid after a failed intent. Once
        // they arrive, return safe native playback while retaining the error;
        // a later explicit apply can retry the desired USB mode.
        authority.reconcileReleased();
        exclusive.reconcilePlatformReleased();
        bitPerfect.reconcilePlatformReleased();
        if (!exclusive.whenDrained(wake) && !bitPerfect.whenOutputReleased(wake)
                && !physical.outputPending() && !physical.hasMixerLease()) {
            authority.restoreNativeAfterFailedSetup(authority.generation());
            if (authority.phase() == AudioRouteAuthority.Phase.STABLE
                    && authority.mode() == AudioRouteAuthority.Mode.NATIVE) finishNative();
        }
    }

    private void finishNative() {
        // A shared mixer side-effect token is retired only by its exact
        // restoration/removal receipt, not a local desired-mode change.
        if (physical.outputPending() || physical.hasMixerLease()) return;
        if (physical.listenerReady()) physical.stopListening();
        if (closing) finishClose();
    }

    boolean isDraining() {
        return authority.phase() != AudioRouteAuthority.Phase.STABLE || authority.awaitingLateRelease()
                || exclusive.isDraining();
    }

    private UsbOutput.Status routeStatus(UsbOutput.Status underlying, boolean requested, boolean isExclusive) {
        String notice = authority.notice();
        if (notice == null || !requested && authority.phase() == AudioRouteAuthority.Phase.STABLE
                && !authority.hasUnconfirmedHooks()) return underlying;
        String receipt = physical.closeWaitStatus();
        if (receipt == null && engineWait != null && authority.phase() == AudioRouteAuthority.Phase.QUIESCING)
            receipt = engineWait;
        String effective = receipt == null ? notice : receipt;
        UsbSignalPathPolicy.SignalPathSnapshot overridden = !isExclusive ? underlying.signalPath
                : UsbSignalPathPolicy.withRouteNotice(underlying.signalPath, effective, physical.routeQuarantined());
        return new UsbOutput.Status(underlying.supported, effective, underlying.volume, underlying.active, overridden);
    }

    private void publish() {
        if (closed) return;
        AudioRouteAuthority.Mode requested = authority.desired();
        exclusiveObservers.publish(routeStatus(exclusive.status(), requested == AudioRouteAuthority.Mode.EXCLUSIVE, true));
        mixerObservers.publish(routeStatus(bitPerfect.status(), requested == AudioRouteAuthority.Mode.SYSTEM_MIXER, false));
    }

    void setBypassUsbForNativeDolby(boolean allowed, boolean bypass) {
        if (!closed) exclusive.setNativeDolbyRoute(allowed, bypass);
    }

    void setSpatialRendering(boolean active) {
        if (closed) return;
        exclusive.setSpatialRendering(active);
        bitPerfect.setSpatialRendering(active);
    }

    UsbOutput.Status exclusiveStatus() { return exclusiveObservers.current(); }
    AutoCloseable observeExclusiveStatus(Consumer<UsbOutput.Status> observer) { return exclusiveObservers.add(observer); }
    UsbOutput.Status bitPerfectStatus() { return mixerObservers.current(); }
    AutoCloseable observeBitPerfectStatus(Consumer<UsbOutput.Status> observer) { return mixerObservers.add(observer); }
    UsbExclusiveConfig exclusiveConfig() { return exclusive.currentConfig(); }
    boolean updateExclusiveConfig(UsbExclusiveConfig next) { return exclusive.updateConfig(next); }
    int rememberedDacVolumeCount() { return exclusive.rememberedDacVolumeCount(); }
    int clearRememberedDacVolumes() { return exclusive.clearRememberedDacVolumes(); }
    void setExclusiveVolume(UsbVolume.View origin, int index) { if (!closed) exclusive.setVolume(origin, index); }
    boolean requestUsbPermission() {
        boolean prompted = exclusive.requestPermission();
        physical.requestCloseReconcile();
        advanceAsync();
        return prompted;
    }

    String diagnosticDetail() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("authorityPhase=").append(authority.phase())
                .append(" mode=").append(authority.mode())
                .append(" desired=").append(authority.desired())
                .append(" draining=").append(isDraining())
                .append(" quarantined=").append(physical.routeQuarantined());
        UsbAudioDeviceController.ActiveStream s = physical.owner();
        if (s == null) return sb.append(" activeStream=none").toString();
        long h = s.handle;
        sb.append(" device=").append(s.deviceName)
                .append(" rate=").append(s.sampleRate).append('x').append(s.channels)
                .append(" lease=").append(s.leaseState)
                .append(" playing=").append(s.playing)
                .append(" paused=").append(s.paused)
                .append(" started=").append(s.started)
                .append(" ready=").append(s.ready)
                .append(" failed=").append(s.failed)
                .append(" waitingForInput=").append(s.health.waitingForInput())
                .append(" queueTargetMs=").append(s.queueTargetMs)
                .append(" accepted=").append(s.acceptedFrames)
                .append(" base=").append(s.health.base())
                .append(" head=").append(s.head())
                .append(" underruns=").append(s.underruns())
                .append(" hwVol=").append(s.hardwareVolumeActive)
                .append(" gain=").append(s.systemGain);
        if (h != 0) {
            try { sb.append("\n  nativeReport: ").append(NeriSession.USB.runtimeReport(h)); }
            catch (Throwable error) { sb.append("\n  nativeReportError: ").append(error.getMessage()); }
        }
        return sb.toString();
    }

    @Override public synchronized void close() {
        if (closed || closing) return;
        closing = true;
        updateRetry();
        // On plugin shutdown, force the existing direct transport to retire.
        // Keep its track/physical receipts until actually acknowledged.
        changing = true;
        try {
            // Physical admission and gates must close even if AM++ already
            // invalidated our logical hooks and a new registration is illegal.
            // These are independent owned resources, not an attempt to extend
            // the lifetime of the host's closed scope.
            Throwable failure = QualityPlugin.closeSteps(
                    () -> physical.acceptStreams(false),
                    physical::resetAllStreams,
                    () -> authority.request(AudioRouteAuthority.Mode.NATIVE),
                    () -> { preparedToken = -1; exclusive.setEnabled(false); },
                    () -> bitPerfect.setEnabled(false),
                    physical::requestCloseReconcile);
            changing = false;
            if (failure != null) {
                authority.fail(authority.generation(), "USB 关闭未完成，请彻底退出 Apple Music");
                runtime.log("USB shutdown awaiting verified release", failure);
            }
            advance(false);
        } catch (RuntimeException | LinkageError error) {
            authority.fail(authority.generation(), "USB 关闭未完成，请彻底退出 Apple Music");
            runtime.log("USB shutdown awaiting verified release", error);
        } finally { changing = false; }
    }

    private void finishClose() {
        if (closed) return;
        closed = true;
        authority.setListener(null, null, null);
        Throwable failure = QualityPlugin.closeSteps(
                exclusive::close, bitPerfect::close,
                () -> closeStatus(directStatus), () -> closeStatus(systemStatus),
                exclusiveObservers::close, mixerObservers::close, authority::close);
        if (failure != null) runtime.log("USB resource retirement was not fully confirmed", failure);
    }

    private static void closeStatus(AutoCloseable subscription) {
        try { subscription.close(); }
        catch (Exception error) { throw new IllegalStateException("USB status cleanup failed", error); }
    }
}
