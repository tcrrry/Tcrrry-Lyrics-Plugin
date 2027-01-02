package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.usb.UsbBroadcastHelper;
import com.tcrrry.audioenhancer.usb.UsbDacVolumeCoordinator;
import com.tcrrry.audioenhancer.usb.UsbDeviceProbe;
import com.tcrrry.audioenhancer.usb.model.UsbAttachmentPortStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbAttachmentPortStateMachine.Port;
import com.tcrrry.audioenhancer.usb.model.UsbCloseBarrierStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbCloseBarrierStateMachine.Action;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.tcrrry.audioenhancer.usb.model.UsbSignalPathPolicy;
import com.tcrrry.audioenhancer.usb.model.UsbTrackRecoveryStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbTrackRecoveryStateMachine.FailureKind;
import com.tcrrry.audioenhancer.usb.model.UsbTransportHealthStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbTransportHealthStateMachine.Decision;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeSafetyStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.Level;
import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import dev.amenhancer.plugin.api.PluginContext;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import java.nio.ByteBuffer;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import static com.tcrrry.audioenhancer.NeriSession.USB;

/** The application owns UsbDeviceConnection. Only NeriPlayer claims USB and owns its duplicated fd. */
final class UsbAudioDeviceController implements AutoCloseable {
    static final String ACTION_USB_PERMISSION = "com.tcrrry.audioenhancer.USB_PERMISSION";
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    // Both broadcasts are optional hints. Public AudioManager state remains authoritative.
    private static final String ACTION_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String ACTION_ROUTE_CHANGED = "android.media.STREAM_DEVICES_CHANGED_ACTION";


    static final class DeviceSnapshot {
        final boolean hasDevice, authorized;
        final int deviceId;
        final String productName;
        final ActiveStream stream;
        final boolean tail;
        DeviceSnapshot(UsbDevice device, boolean authorized, ActiveStream stream, boolean tail) {
            this.stream = stream;
            this.tail = tail;
            this.hasDevice = device != null;
            this.authorized = authorized;
            this.deviceId = device == null ? -1 : device.getDeviceId();
            this.productName = deviceDisplayName(device);
        }
    }

    /** Immutable authority for one observed physical connection, not a reusable USB ID. */
    static final class Attachment {
        final UsbDevice device;
        final int deviceId;
        final String path;
        final long epoch;
        private Attachment(UsbDevice device, long epoch) {
            this.device = device;
            this.deviceId = device.getDeviceId();
            this.path = device.getDeviceName();
            this.epoch = epoch;
        }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Attachment)) return false;
            Attachment a = (Attachment) other;
            return deviceId == a.deviceId && epoch == a.epoch
                    && java.util.Objects.equals(path, a.path);
        }
        @Override public int hashCode() { return java.util.Objects.hash(deviceId, path, epoch); }
    }

    static final class RouteProof {
        final Attachment attachment;
        final int portId, type;
        final String address;
        RouteProof(Attachment a, AudioDeviceInfo port) {
            attachment = a; portId = port.getId(); type = port.getType();
            address = UsbDeviceProbe.portAddress(port);
        }
        boolean matches(AudioDeviceInfo port) {
            return port != null && port.isSink() && portId == port.getId() && type == port.getType()
                    && java.util.Objects.equals(address, UsbDeviceProbe.portAddress(port));
        }
    }

    RouteProof captureIntendedRouteProof(AudioDeviceInfo intended, Attachment exact) {
        if (Build.VERSION.SDK_INT < 28 || intended == null || exact == null) return null;
        synchronized (stateLock) {
            Attachment current = captureSystemAttachment(intended);
            return exact.equals(current) ? new RouteProof(exact, intended) : null;
        }
    }

    RouteProof captureRouteProof(AudioDeviceInfo intended, java.util.List<AudioDeviceInfo> actual) {
        RouteProof proof = captureIntendedRouteProof(intended, captureSystemAttachment(intended));
        return validRouteProof(proof, actual) ? proof : null;
    }

    boolean validRouteProof(RouteProof proof, java.util.List<AudioDeviceInfo> actual) {
        synchronized (stateLock) {
            return proof != null && sameAttachment(proof.attachment)
                    && actual != null && actual.size() == 1 && proof.matches(actual.get(0))
                    && !stalePort(proof.portId, proof.attachment.deviceId, false);
        }
    }

    boolean validRouteProof(long generation, RouteProof proof, java.util.List<AudioDeviceInfo> actual) {
        synchronized (stateLock) {
            return generation == routeGeneration() && validRouteProof(proof, actual);
        }
    }

    boolean bindPort(long generation, RouteProof proof, boolean formatFallback, Object lease) {
        synchronized (stateLock) {
            if (proof == null || !sameAttachment(proof.attachment)) return false;
            try {
                AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                boolean seen = false;
                for (AudioDeviceInfo port : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (port == null || port.getId() != proof.portId) continue;
                    if (seen || !proof.matches(port)) return false;
                    seen = true;
                }
                return seen && bindPort(generation, proof.portId, proof.attachment, formatFallback, false, lease);
            } catch (RuntimeException unavailable) { return false; }
        }
    }

    static final class MixerLease {
        final RouteProof proof;
        MixerLease(RouteProof proof) { this.proof = proof; }
    }

    private MixerLease mixerLease;
    private enum PhysicalMode { DIRECT, RAW, SYSTEM_BOUND, MIXER }
    /** Called under stateLock; old resources remain incompatible until exact retirement. */
    private boolean compatiblePhysicalMode(PhysicalMode requested) {
        if (requested != PhysicalMode.MIXER && mixerLease != null) return false;
        if (requested != PhysicalMode.RAW && !rawPlatformLeases.isEmpty()) return false;
        if (requested != PhysicalMode.SYSTEM_BOUND && !systemLeases.isEmpty()) return false;
        return requested == PhysicalMode.DIRECT || !outputPending();
    }
    private final Set<Attachment> physicallyRemoved = new HashSet<>();
    MixerLease reserveMixerLease(Attachment a, AudioDeviceInfo port) {
        synchronized (stateLock) {
            if (mixerLease != null || closed || !compatiblePhysicalMode(PhysicalMode.MIXER)) return null;
            RouteProof proof = captureIntendedRouteProof(port, a);
            return proof == null ? null : (mixerLease = new MixerLease(proof));
        }
    }
    boolean validMixerLease(MixerLease lease, AudioDeviceInfo port) {
        synchronized (stateLock) {
            return lease != null && lease == mixerLease && lease.proof.matches(port)
                    && lease.proof.attachment.equals(captureSystemAttachment(port));
        }
    }
    boolean mixerPhysicallyRemoved(MixerLease lease) {
        synchronized (stateLock) {
            return lease != null && lease == mixerLease
                    && physicallyRemoved.contains(lease.proof.attachment)
                    && UsbDeviceProbe.isPortAbsent(app, lease.proof.portId);
        }
    }
    boolean hasMixerLease() { synchronized (stateLock) { return mixerLease != null; } }
    void releaseMixerLease(MixerLease lease) {
        boolean released = false;
        synchronized (stateLock) {
            if (lease != null && mixerLease == lease) { physicallyRemoved.remove(lease.proof.attachment); mixerLease = null; released = true; }
        }
        if (released) notifyStateChanged();
    }

    // Physical lease lifecycle; transport playing/ready/started are orthogonal
    // facts and must not be used to decide whether another owner can claim USB.
    enum LeaseState {
        RESERVED, ACTIVE, PAUSE_REQUESTED, PAUSED, DRAINING, DISCARDING,
        PARKED, CLOSING, CLOSED, QUARANTINED;
        boolean commandable() {
            return this == RESERVED || this == ACTIVE || this == PAUSE_REQUESTED || this == PAUSED;
        }
    }

    record NegotiatedFormat(int rate, int bits, int subslot, int uac, String rateControl) {}
    static final class ActiveStream extends NeriSession {
        final long streamId;
        final UsbDevice device;
        final int deviceId, durationMs;
        final long attachmentEpoch, volumeLease;
        final Attachment attachment;
        volatile LeaseState leaseState = LeaseState.RESERVED;
        final UsbCloseBarrierStateMachine.Handle close = new UsbCloseBarrierStateMachine.Handle();
        long closingHandle;
        ScheduledFuture<?> closeRetry;
        final String deviceName;
        final UsbVolume volumeState;
        volatile boolean volumeVerified;
        final NeriPolicy.Recovery recovery = new NeriPolicy.Recovery();
        volatile UsbVolume.View volume;
        volatile int targetBits, uacVersion;
        final java.util.concurrent.atomic.AtomicReference<NegotiatedFormat> negotiated = new java.util.concurrent.atomic.AtomicReference<>();
        volatile boolean detached, fallback;
        // stateLock: a fresh reservation is not paused, even before its first play().
        volatile boolean paused;
        boolean handoff; // Finalized by the reserving session before play().
        ScheduledFuture<?> prefillRetry;
        long prefillProgressNs;
        volatile ByteBuffer prefill;
        UsbDeviceConnection connection;
        String nativeOpenStatus; // Serial USB lane only; refers to this AudioTrack epoch.
        ScheduledFuture<?> monitor, startTimeout;
        final UsbTransportHealthStateMachine health = new UsbTransportHealthStateMachine();
        final UsbVolumeSafetyStateMachine.Channel gain = new UsbVolumeSafetyStateMachine.Channel();
        volatile boolean cancelDrain;
        UsbVolumeUpdates updates;
        long lastLoggedUnderrunBytes;
        long lastLoggedIsoErrors;

        ActiveStream(long streamId, Attachment attachment, long lease, int rate, int ch, int encoding, UsbVolume volumeState, int duration) {
            super(rate, ch, encoding);
            this.streamId = streamId;
            this.attachment = attachment;
            attachmentEpoch = attachment.epoch;
            volumeLease = lease;
            device = attachment.device;
            deviceId = attachment.deviceId;
            deviceName = deviceDisplayName(device);
            this.volumeState = volumeState;
            this.durationMs = duration;
            this.queueTargetMs = duration;
        }
    }

    private final ScheduledThreadPoolExecutor lane = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(() -> {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
            catch (Throwable ignored) {}
            r.run();
        }, "AM++ USB session");
        t.setDaemon(true);
        return t;
    });
    private final UsbMediaVolume system;
    private final Map<Attachment, UsbVolume> levels = new HashMap<>();
    private final UsbVolumeSafetyStateMachine volumeSafety = new UsbVolumeSafetyStateMachine();
    private final UsbTrackRecoveryStateMachine trackRecovery = new UsbTrackRecoveryStateMachine();
    private final UsbDacVolumeCoordinator dacVolumeMemory;

    boolean explicitUsbMuteIntent() {
        synchronized (stateLock) { return volumeSafety.explicitMute(); }
    }

    // UsbManager enumeration may lag a driver rebind. Only retain the device
    // for the lifetime of an actual connection, including a parked interface.
    private volatile UsbDevice connectedDevice;
    private volatile ActiveStream connectedOwner;
    private volatile boolean acceptingStreams;
    private volatile boolean nativeDolby;
    private volatile UsbDevice handbackTarget;
    private final UsbAttachmentPortStateMachine physical = new UsbAttachmentPortStateMachine();
    private final java.util.concurrent.atomic.AtomicLong mediaVolumeEpoch = new java.util.concurrent.atomic.AtomicLong();
    long mediaVolumeEpoch() { return mediaVolumeEpoch.get(); }
    private volatile java.util.concurrent.Future<?> handback;
    private volatile ActiveStream activeStream;
    private volatile ActiveStream drainingStream;
    // A lease remains outstanding until native and Java FD closure both acknowledge.
    // No separate queue marker can erase an unconfirmed physical owner.
    private final Set<ActiveStream> closing = new HashSet<>();
    // System and exclusive admissions share stateLock; local renderer checks
    // are hints, never the final arbiter. Identity tokens survive route changes.
    private final Set<Object> systemLeases =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    // Ordinary AudioTrack passthrough while EXCLUSIVE mode is selected is
    // another owner type. Its exact authority ticket lives through actual
    // platform teardown, not just the first play/write.
    private final Set<Object> rawPlatformLeases =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final UsbCloseBarrierStateMachine barrier = new UsbCloseBarrierStateMachine();
    private ScheduledFuture<?> barrierRetry;
    private final AtomicBoolean closeReconcilePosted = new AtomicBoolean();
    private long attachmentEpoch(int id) {
        synchronized (stateLock) { return physical.attachmentEpoch(id); }
    }
    // Accessed only on the USB lane. Keep a muted, empty interface briefly
    // across AudioTrack recreation, never the previous track's Java clock.
    private volatile ActiveStream parked;
    private ScheduledFuture<?> parkTimeout;
    private final AtomicBoolean refreshPosted = new AtomicBoolean();
    private final AtomicBoolean disabled = new AtomicBoolean(true);

    private final PluginContext runtime;
    private final Application app;
    private final UsbManager usbManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PowerManager.WakeLock wakeLock;
    private final Object stateLock = new Object();
    private final Set<Integer> permissionDeniedOrAsked = new HashSet<>();
    // Every asynchronous permission observation is scoped to the exact attachment
    // and to the latest query issued for that epoch (not reusable device ID).
    static final class PermissionQuery {
        final Attachment attachment;
        final long id;
        PermissionQuery(Attachment attachment, long id) { this.attachment = attachment; this.id = id; }
    }
    PermissionQuery beginPermissionQuery(Attachment attachment) {
        synchronized (stateLock) {
            if (!sameAttachment(attachment)) return null;
            long id = physical.beginPermissionQuery(attachment.deviceId, attachment.path, attachment.epoch);
            return new PermissionQuery(attachment, id);
        }
    }
    void finishPermissionQuery(PermissionQuery query, boolean granted) {
        synchronized (stateLock) {
            if (query == null || !sameAttachment(query.attachment)) return;
            Attachment a = query.attachment;
            if (!physical.finishPermissionQuery(a.deviceId, a.path, a.epoch, query.id)) return;
            if (!granted) revokeOutput(query.attachment);
        }
    }
    private final Runnable onStateChanged;

    record OpenError(int deviceId, String message, int sampleRate, boolean waitingSystemUsb, boolean negotiationFailure) {}
    private volatile OpenError lastOpenError;
    OpenError openError(DeviceSnapshot device) { OpenError e = lastOpenError; return e != null && e.deviceId == device.deviceId ? e : null; }
    String lastOpenError(DeviceSnapshot device) { OpenError e = openError(device); return e != null ? e.message : null; }
    static final class Busy extends Exception {}
    private volatile boolean registered;
    private volatile boolean closed;

    private boolean trackingVisibility, visible, screenOff;
    private final Set<Activity> resumedActivities =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    // Expand USB buffer immediately on onActivityPaused (before another app's
    // launch burst / background cgroup demotion / CollectorTransition GC starts),
    // instead of waiting for onActivityStopped ~1 second later.
    private final Application.ActivityLifecycleCallbacks lifecycle = new Application.ActivityLifecycleCallbacks() {
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityResumed(Activity a) { activityChanged(a, true); }
        @Override public void onActivityPaused(Activity a) { activityChanged(a, false); }
        @Override public void onActivityStopped(Activity a) { activityChanged(a, false); }
        @Override public void onActivityDestroyed(Activity a) { activityChanged(a, false); }
        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    };

    private void activityChanged(Activity a, boolean resumed) {
        synchronized (stateLock) {
            if (!trackingVisibility || closed || disabled.get()) return;
            if (resumed) resumedActivities.add(a);
            else resumedActivities.remove(a);
            visible = !resumedActivities.isEmpty();
            updateQueueTarget();
        }
    }

    // stateLock. A smaller target simply defers new writes until the excess
    // has played. Never resize, flush or restart on a visibility transition.
    private void updateQueueTarget() {
        ActiveStream s = activeStream;
        if (s == null) return;
        int target = visible && !screenOff ? s.durationMs
                : s.health.extendedBuffer() ? NeriPolicy.RING_ALLOC_MS : NeriPolicy.backgroundQueueMs();
        if (s.queueTargetMs == target) return;
        s.queueTargetMs = target;
        if (!s.ready) return;
        execute(s, () -> {
            if (s.queueTargetMs == target) {
                runtime.log("USB PCM target=" + target + " ms", null);
                com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record("USB PCM target=" + target + " ms (visible=" + visible + " screenOff=" + screenOff + ")");
                notifyStateChanged();
            }
        });
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (closed || !registered || intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                synchronized (stateLock) {
                    screenOff = Intent.ACTION_SCREEN_OFF.equals(action);
                    updateQueueTarget();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) handleRawAttach(dev);
                notifyStateChanged();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    // Android raw broadcasts do not carry our epoch. If the exact
                    // path is still enumerated, the event can be a delayed old
                    // callback. Retire existing tokens conservatively but do not
                    // tell native that the *current* device physically detached.
                    handleRawDetach(dev);
                }
                notifyStateChanged();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (dev != null) {
                    synchronized (stateLock) {
                        UsbDevice current = exactCurrentDevice(dev);
                        if (current != null) {
                            physical.invalidateRoutes();
                            // Permission payload may be delayed across replug.
                            // Current Binder state supersedes this raw broadcast.
                            Attachment attachment = new Attachment(current, ensureAttachmentEpoch(current));
                            PermissionQuery query = beginPermissionQuery(attachment);
                            boolean granted = permitted(current);
                            if (granted) permissionDeniedOrAsked.remove(current.getDeviceId());
                            else permissionDeniedOrAsked.add(current.getDeviceId());
                            finishPermissionQuery(query, granted);
                        }
                    }
                }
                notifyStateChanged();
            } else if (ACTION_VOLUME_CHANGED.equals(action) || ACTION_MUTE_CHANGED.equals(action)
                    || ACTION_ROUTE_CHANGED.equals(action)) {
                // A numeric event is a bounded relative hint only. Its arrival
                // stream/token does NOT prove where the event was generated.
                if (ACTION_ROUTE_CHANGED.equals(action) && system.isLinkEnabled()) {
                    synchronized (stateLock) { mediaVolumeEpoch.incrementAndGet(); }
                }
                volumeBroadcast(intent, action);
            }
            if (closeInProgress() && (ACTION_ROUTE_CHANGED.equals(action)
                    || ACTION_USB_PERMISSION.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action))) requestCloseReconcile();
        }
    };
    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { receiver.onReceive(context, intent); }
    };
    UsbAudioDeviceController(PluginContext runtime, Runnable onStateChanged) {
        this.runtime = runtime;
        this.app = runtime.getApplication();
        this.usbManager = (UsbManager) app.getSystemService(Context.USB_SERVICE);
        this.dacVolumeMemory = new UsbDacVolumeCoordinator(runtime.getDataDirectory(), true, false);
        this.system = new UsbMediaVolume((AudioManager) app.getSystemService(Context.AUDIO_SERVICE),
                this, () -> {
                    ActiveStream owner = connectedOwner;
                    return owner == null ? null : owner.attachment;
                });
        lane.setRemoveOnCancelPolicy(true);
        lane.setKeepAliveTime(1L, TimeUnit.SECONDS);
        lane.allowCoreThreadTimeOut(true);
        lane.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.onStateChanged = onStateChanged;
        this.wakeLock = UsbBroadcastHelper.createPartialWakeLock(app, runtime::log);
    }

    boolean isUsbHostAvailable() {
        return usbManager != null;
    }

    boolean startListening() {
        synchronized (stateLock) {
            if (closed) return false;
            if (registered) { disabled.set(false); return true; }
            disabled.set(true);
            acceptingStreams = false;
            if (activeStream == null && drainingStream == null && closing.isEmpty() && parked == null && systemLeases.isEmpty() && mixerLease == null) {
                physical.resetIdle();
                levels.clear();
            }
            if (!trackingVisibility) {
                boolean[] vis = UsbBroadcastHelper.queryInitialVisibility(app);
                visible = vis[0];
                screenOff = vis[1];
                try {
                    app.registerActivityLifecycleCallbacks(lifecycle);
                    trackingVisibility = true;
                } catch (RuntimeException | LinkageError error) {
                    visible = false;
                    runtime.log("USB activity visibility unavailable", error);
                }
            }
            try {
                UsbBroadcastHelper.registerReceivers(app, permissionReceiver, receiver,
                        ACTION_USB_PERMISSION, ACTION_VOLUME_CHANGED, ACTION_MUTE_CHANGED, ACTION_ROUTE_CHANGED);
                registered = true;
                disabled.set(false);
                return true;
            } catch (RuntimeException | LinkageError error) {
                // Registration may throw after side effects. Roll back best-effort,
                // never publish an effective listener or admit unobserved attachments.
                registered = false;
                disabled.set(true);
                acceptingStreams = false;
                UsbBroadcastHelper.unregisterReceivers(app, permissionReceiver, receiver);
                if (trackingVisibility) {
                    trackingVisibility = false;
                    resumedActivities.clear();
                    try { app.unregisterActivityLifecycleCallbacks(lifecycle); }
                    catch (RuntimeException | LinkageError ignored) {}
                }
                runtime.log("USB broadcast receiver registration failed", error);
                return false;
            }
        }
    }

    boolean listenerReady() { return registered && !closed && !disabled.get(); }
    void stopListening() {
        disabled.set(true);
        synchronized (stateLock) {
            if (trackingVisibility) {
                trackingVisibility = false;
                resumedActivities.clear();
                try { app.unregisterActivityLifecycleCallbacks(lifecycle); }
                catch (RuntimeException | LinkageError ignored) {}
            }
            if (registered) {
                if (acceptingStreams) volumeSafety.invalidateLease();
                acceptingStreams = false;
                registered = false;
                // Invalidate every captured token across a gap in authoritative observation.
                physical.listenerGap();
                UsbBroadcastHelper.unregisterReceivers(app, permissionReceiver, receiver);
            }
        }
    }

    void syncVolumeMemoryConfig(boolean remember, boolean capAt60) { dacVolumeMemory.updatePolicy(remember, capAt60); }
    int rememberedDacVolumeCount() { return dacVolumeMemory.rememberedCount(); }
    int clearRememberedDacVolumes() { return dacVolumeMemory.clearAll(e -> runtime.log("清除 USB DAC 音量记忆失败", e)); }
    static boolean isUsbAudioDevice(UsbDevice device) { return UsbDacVolumeCoordinator.isUsbAudioDevice(device); }
    static String deviceDisplayName(UsbDevice device) { return UsbDacVolumeCoordinator.deviceDisplayName(device); }
    private UsbDevice findPrimaryUsbAudioDevice() {
        if (usbManager == null) return null;
        Map<String, UsbDevice> map;
        try {
            map = usbManager.getDeviceList();
        } catch (RuntimeException error) {
            runtime.log("UsbManager.getDeviceList failed", error);
            return null;
        }
        if (map == null || map.isEmpty()) {
            ActiveStream owner = activeStream;
            UsbDevice held = owner != null && !owner.detached ? owner.device : connectedDevice;
            if (!permitted(held)) return null;
            synchronized (stateLock) {
                return physical.detached(held.getDeviceId()) ? null : held;
            }
        }
        UsbDevice candidate = null;
        UsbDevice authorized = null;
        int candidates = 0, authorizedCount = 0;
        ActiveStream owner = activeStream;
        for (UsbDevice dev : map.values()) {
            if (!isUsbAudioDevice(dev)) continue;
            synchronized (stateLock) {
                if (physical.detached(dev.getDeviceId())) continue;
            }
            candidate = dev;
            candidates++;
            if (permitted(dev)) {
                if (owner != null && !owner.detached && owner.deviceId == dev.getDeviceId()
                        && owner.attachmentEpoch == attachmentEpoch(dev.getDeviceId())
                        && owner.device.getDeviceName().equals(dev.getDeviceName())) return dev;
                authorized = dev;
                authorizedCount++;
            }
        }
        // One physical permission is a choice, not a proof of AudioPort identity.
        // Multiple authorized DACs need an explicit user selection, not map order.
        return authorizedCount == 1 ? authorized : authorizedCount == 0 && candidates == 1 ? candidate : null;
    }

    DeviceSnapshot snapshot() {
        ActiveStream output;
        boolean tail;
        synchronized (stateLock) {
            // The next reservation cannot prepare until the serial drain finishes.
            tail = drainingStream != null;
            output = tail ? drainingStream : activeStream;
        }
        // Check permission for the actual output, even if another DAC is
        // enumerated while the previous one is confirming its final frames.
        UsbDevice dev = output != null && !output.detached ? output.device : findPrimaryUsbAudioDevice();
        Attachment queried;
        synchronized (stateLock) {
            UsbDevice current = exactCurrentDevice(dev);
            queried = output != null ? output.attachment : current == null ? null
                    : new Attachment(current, ensureAttachmentEpoch(current));
        }
        PermissionQuery query = beginPermissionQuery(queried);
        boolean authorized = permitted(dev);
        finishPermissionQuery(query, authorized);
        return new DeviceSnapshot(dev, authorized, output, tail);
    }

    private void revokeOutput(Attachment queried) {
        synchronized (stateLock) {
            if (!sameAttachment(queried) || permitted(queried.device)) return;
            // Authorization loss starts a new volume lease but does not change
            // physical attachment identity. Preserve explicit mute intent only;
            // UsbVolume.beginTrack resets the new lease's nonzero level.
            volumeSafety.revoke(queried.deviceId, queried.path, queried.epoch);
            int id = queried.deviceId;
            physical.revokeBinding(id);
            if (handbackTarget != null && handbackTarget.getDeviceId() == id) handbackTarget = null;
            if (drainingStream != null && queried.equals(drainingStream.attachment)) {
                drainingStream.cancelDrain = true;
                drainingStream.gain.muteTail();
            }
            ActiveStream owner = activeStream;
            if (owner != null && queried.equals(owner.attachment)) {
                owner.failed = true;
                owner.gate.close();
                trackRecovery.recordFailure(owner.streamId, FailureKind.NON_RECOVERABLE);
                releaseStream(owner, false);
            }
        }
    }

    private boolean authorized(ActiveStream s) {
        // A claimed interface can disappear briefly from UsbManager enumeration
        // during a kernel rebind. The exact live connection and listener epoch
        // remain the authority for this established direct owner; a new owner
        // must capture a current attachment before opening.
        synchronized (stateLock) {
            if (sameAttachment(s.attachment) && permitted(s.device)) return true;
        }
        revokeOutput(s.attachment);
        return false;
    }

    private boolean permitted(UsbDevice dev) {
        if (dev == null || usbManager == null) return false;
        // A failed Binder query isn't a denial. Recheck once at the existing
        // control point, never cache a grant or retry an explicit denial.
        try { return usbManager.hasPermission(dev); }
        catch (RuntimeException transientFailure) {
            try { return usbManager.hasPermission(dev); }
            catch (RuntimeException unavailable) { return false; }
        }
    }

    boolean requestPermission(boolean forcePrompt) {
        UsbDevice dev = findPrimaryUsbAudioDevice();
        if (dev == null || usbManager == null || closed) return false;
        try {
            if (usbManager.hasPermission(dev)) return true;
        } catch (RuntimeException ignored) {
            return false;
        }
        synchronized (stateLock) {
            if (!forcePrompt && !permissionDeniedOrAsked.add(dev.getDeviceId())) {
                return false;
            }
            if (forcePrompt) permissionDeniedOrAsked.add(dev.getDeviceId());
        }
        return UsbBroadcastHelper.requestUsbPermission(app, usbManager, ACTION_USB_PERMISSION, dev, runtime::log);
    }

    boolean hasTargetOrLease() {
        synchronized (stateLock) {
            if (outputPending() || connectedDevice != null || handbackTarget != null) return true;
        }
        return UsbDeviceProbe.hasAnyUsbAudioDevice(usbManager);
    }

    boolean hasAuthorizedPlaybackCandidate(int sampleRate, int channels, int encoding) {
        return !NeriPolicy.candidates(sampleRate, channels, encoding, 0).isEmpty()
                && permitted(findPrimaryUsbAudioDevice());
    }

    // Serialize admission with the final ownership check, including paused handoffs.
    void acceptStreams(boolean value) {
        synchronized (stateLock) {
            boolean next = value && listenerReady();
            if (acceptingStreams && !next) volumeSafety.invalidateLease();
            acceptingStreams = next;
            if (!acceptingStreams && !lane.isShutdown()) lane.execute(this::discardParked);
        }
    }

    // The USB lane owns every handle, including a parked interface. Never
    // close it from a selection callback or steal a playing deck's queue.
    void setNativeDolby(boolean bypass) {
        synchronized (stateLock) {
            if (closed || nativeDolby == bypass) return;
            nativeDolby = bypass;
            if (bypass) volumeSafety.invalidateLease();
            // Keep the actual DAC identity after dispose() clears connectedDevice.
            handbackTarget = !bypass ? null : activeStream != null ? activeStream.device : connectedDevice;
            if (handbackTarget != null && physical.detached(handbackTarget.getDeviceId())) handbackTarget = null;
            physical.invalidateRoutes();
            if (!bypass || lane.isShutdown()) return;
            ActiveStream owner = activeStream;
            if (owner != null && owner.paused) releaseStream(owner, false);
            handback = lane.submit(this::verifyHandback);
        }
    }

    long routeGeneration() { return physical.routeGeneration(); }
    static boolean matchesPort(UsbDevice device, AudioDeviceInfo port) {
        return UsbDeviceProbe.matchesPort(device, port);
    }

    boolean reconcilePorts(long generation, AudioDeviceInfo[] outputs) {
        synchronized (stateLock) {
            return generation == routeGeneration() && physical.reconcile(generation, UsbDeviceProbe.portFacts(outputs));
        }
    }

    boolean stalePort(int port, int deviceId, boolean alias) {
        synchronized (stateLock) { return physical.stalePort(port, deviceId, alias); }
    }

    boolean bindPort(long generation, int port, Attachment token, boolean formatFallback, boolean alias, Object lease) {
        synchronized (stateLock) {
            if (lease == null || !validAttachment(token) || alias || !compatiblePhysicalMode(PhysicalMode.SYSTEM_BOUND)) return false;
            int deviceId = token.deviceId;
            if (generation != routeGeneration() || stalePort(port, deviceId, alias)
                    || physical.detached(deviceId)) return false;
            Port matched = UsbDeviceProbe.findUniqueMatchingPort(app, port, token.path);
            if (matched == null) return false;
            if (formatFallback) {
                if (!formatRouteReady(deviceId)) return false;
            } else if (!systemTrackReady() || handbackTarget == null || handbackTarget.getDeviceId() != deviceId
                    || !token.path.equals(handbackTarget.getDeviceName())) {
                return false;
            }
            if (!sameAttachment(token) || !physical.bind(generation, matched,
                    deviceId, token.path, token.epoch, true)) return false;
            systemLeases.add(lease);
            return true;
        }
    }

    boolean reserveRawPlatform(Object ticket) {
        synchronized (stateLock) {
            if (ticket == null || closed || !compatiblePhysicalMode(PhysicalMode.RAW)) return false;
            rawPlatformLeases.add(ticket);
            return true;
        }
    }

    void releaseRawPlatform(Object ticket) {
        synchronized (stateLock) { rawPlatformLeases.remove(ticket); }
    }

    void releaseSystemLease(Object lease) {
        synchronized (stateLock) { systemLeases.remove(lease); }
    }
    boolean hasSystemLease() {
        synchronized (stateLock) { return !systemLeases.isEmpty(); }
    }

    // Empty enumeration alone is not evidence of unplugging (e.g. kernel rebind).
    boolean confirmedUnplug(int deviceId) {
        synchronized (stateLock) {
            if (!physical.detached(deviceId)) return false;
        }
        Map<String, UsbDevice> listed = usbManager.getDeviceList();
        if (listed == null) return false;
        for (UsbDevice device : listed.values()) {
            if (!isUsbAudioDevice(device)) continue;
            synchronized (stateLock) {
                if (!physical.detached(device.getDeviceId())) return false;
            }
        }
        synchronized (stateLock) {
            return physical.detached(deviceId) && handbackTarget == null;
        }
    }

    UsbDevice systemTarget() {
        UsbDevice target = handbackTarget;
        if (target == null) target = findPrimaryUsbAudioDevice();
        if (!permitted(target)) return null;
        synchronized (stateLock) {
            if (!nativeDolby || physical.detached(target.getDeviceId())) return null;
            if (handbackTarget == null) handbackTarget = target;
            return handbackTarget;
        }
    }

    private UsbDevice exactCurrentDevice(UsbDevice target) {
        return UsbDeviceProbe.findExactDevice(usbManager, target);
    }

    Attachment captureAttachment(UsbDevice target) {
        synchronized (stateLock) {
            if (!listenerReady() || target == null || physical.detached(target.getDeviceId())) return null;
            UsbDevice found = exactCurrentDevice(target);
            if (permitted(found)) return new Attachment(found, ensureAttachmentEpoch(found));
            // Only inherit a proven still-owned physical attachment when its
            // exact device object and live FD are held by the serial controller.
            ActiveStream held = connectedOwner;
            try {
                Map<String, UsbDevice> listed = usbManager.getDeviceList();
                if (listed != null && listed.isEmpty() && held != null && held.device == target
                        && held.connection != null && sameAttachment(held.attachment)
                        && permitted(target)) return held.attachment;
            } catch (RuntimeException unavailable) { /* no authority */ }
            return null;
        }
    }

    Attachment captureSystemAttachment(AudioDeviceInfo port) {
        synchronized (stateLock) {
            if (!listenerReady()) return null;
            UsbDevice found = UsbDeviceProbe.findUniqueUsbDeviceForPort(
                    app, usbManager, port, outputs -> reconcilePorts(routeGeneration(), outputs));
            if (found == null || physical.detached(found.getDeviceId()) || exactCurrentDevice(found) == null) return null;
            long epoch = ensureAttachmentEpoch(found);
            Attachment captured = new Attachment(found, epoch);
            return physical.bind(routeGeneration(), UsbDeviceProbe.portFact(port), captured.deviceId,
                    captured.path, epoch, false) ? captured : null;
        }
    }

    boolean matchesSoleAlsaVolumePort(Attachment direct, AudioDeviceInfo port, int alsaCard) {
        synchronized (stateLock) {
            return listenerReady() && direct != null && sameVolumeOwner(direct)
                    && !physical.detached(direct.deviceId)
                    && UsbBroadcastHelper.matchesSoleAlsaPort(app, usbManager, direct.deviceId, direct.path, port, alsaCard);
        }
    }

    // A different path for the same reusable ID retires prior owners like a raw attach.
    private long ensureAttachmentEpoch(UsbDevice device) {
        int id = device.getDeviceId();
        String path = device.getDeviceName();
        if (physical.changedPath(id, path)) handleRawAttach(device);
        return physical.observe(id, path);
    }

    private boolean sameAttachment(Attachment token) {
        synchronized (stateLock) {
            return token != null && listenerReady()
                    && physical.current(token.deviceId, token.path, token.epoch)
                    && token.path.equals(token.device.getDeviceName());
        }
    }

    boolean validSystemAttachment(Attachment token) {
        synchronized (stateLock) {
            return sameAttachment(token) && exactCurrentDevice(token.device) != null;
        }
    }

    // Invalid is not necessarily retired: Binder enumeration may temporarily
    // fail. Only observed epoch replacement or detach retires a captured token.
    boolean retiredAttachment(Attachment token) {
        synchronized (stateLock) {
            return token != null && physical.retired(token.deviceId, token.epoch);
        }
    }

    boolean sameVolumeOwner(Attachment token) {
        synchronized (stateLock) {
            ActiveStream owner = connectedOwner;
            return owner != null && (owner == activeStream || owner == drainingStream)
                    && token != null && token.equals(owner.attachment) && sameAttachment(token)
                    && owner.volumeVerified && owner.connection != null && owner.handle != 0
                    && !owner.released.get() && permitted(owner.device);
        }
    }

    boolean writableVolumeOwner(Attachment token) {
        synchronized (stateLock) {
            return activeStream != null && token != null && token.equals(activeStream.attachment)
                    && volumeAuthority(activeStream);
        }
    }

    boolean validAttachment(Attachment token) {
        synchronized (stateLock) {
            return sameAttachment(token) && permitted(exactCurrentDevice(token.device));
        }
    }

    // A card label alone cannot distinguish two physically identical DACs.
    // Allow different named DACs only when the selected port identifies one.
    boolean validSystemDevice(UsbDevice target, boolean alias) {
        return !alias && captureAttachment(target) != null;
    }

    boolean formatRouteReady(int deviceId) {
        synchronized (stateLock) {
            return !closed && !disabled.get() && !physical.detached(deviceId)
                    && activeStream == null && drainingStream == null && connectedDevice == null
                    && closing.isEmpty() && parked == null && !barrier.quarantined() && barrier.clear();
        }
    }

    // A marker queued before a late pause cannot certify the subsequent close.
    // Recheck the current marker and both owners after waiting outside stateLock.
    boolean beforeSystemTrack() {
        java.util.concurrent.Future<?> pending = handback;
        if (!nativeDolby || pending == null || activeStream != null) return false;
        try {
            pending.get(120, TimeUnit.MILLISECONDS);
            return systemTrackReady();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                | java.util.concurrent.CancellationException e) {
            runtime.log("USB interface handback pending or interrupted", e);
        }
        return false;
    }

    boolean systemTrackReady() {
        synchronized (stateLock) {
            if (!nativeDolby || closed || disabled.get() || activeStream != null
                    || handbackTarget != null && physical.detached(handbackTarget.getDeviceId())
                    || drainingStream != null || !closing.isEmpty() || barrier.quarantined() || !barrier.clear()
                    || handback == null || !handback.isDone()) return false;
            try {
                handback.get(); // Already completed. Also reject failed and cancelled closes.
                return parked == null && connectedDevice == null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                return false;
            }
        }
    }

    ActiveStream owner() { return activeStream; }
    boolean yieldPaused(long id) {
        synchronized (stateLock) {
            ActiveStream s = activeStream;
            if (s == null || s.streamId != id || s.leaseState != LeaseState.PAUSED
                    || !s.paused || s.playing || s.retiring || s.failed || s.detached) return false;
            s.cancelDrain = true; // Skip warm parking. Still require the normal verified close.
            releaseStream(s, false);
            return true;
        }
    }

    boolean closeInProgress() {
        synchronized (stateLock) { return !closing.isEmpty() || !barrier.clear(); }
    }

    boolean routeQuarantined() {
        synchronized (stateLock) { return barrier.quarantined(); }
    }

    String closeWaitStatus() {
        synchronized (stateLock) {
            long now = System.nanoTime(), oldest = 0;
            for (ActiveStream s : closing) {
                long start = s.close.startedNs();
                if (start != 0 && (oldest == 0 || now - start > now - oldest)) oldest = start;
            }
            return barrier.closeWaitStatus(now, oldest);
        }
    }

    boolean outputPending() {
        synchronized (stateLock) {
            return activeStream != null || drainingStream != null || parked != null
                    || connectedOwner != null || connectedDevice != null
                    || !closing.isEmpty() || barrier.quarantined() || !barrier.clear();
        }
    }

    boolean busy() {
        synchronized (stateLock) {
            return barrier.quarantined() || mixerLease != null || !systemLeases.isEmpty() || !rawPlatformLeases.isEmpty() || !closing.isEmpty() && drainingStream == null
                    || activeStream != null && activeStream.leaseState != LeaseState.PAUSED
                    && activeStream.leaseState != LeaseState.PAUSE_REQUESTED;
        }
    }

    // Reserve at play(), never at AudioTrack construction or preload. One serial lane
    // orders opens after previous native close, including fast release/recreate.
    ActiveStream openStream(int rate, int channels, int encoding, UsbExclusiveConfig config) throws Busy {
        if (!listenerReady() || !USB.ensureLoaded()) return null;
        if (busy()) throw new Busy();
        Attachment attachment = captureAttachment(findPrimaryUsbAudioDevice());
        if (attachment == null) return null;
        DacIdentity dacId = UsbDacVolumeCoordinator.identify(attachment.device);
        synchronized (stateLock) {
            if (!sameAttachment(attachment) || !acceptingStreams || nativeDolby || closed || disabled.get() || barrier.quarantined()
                    || physical.detached(attachment.deviceId)) return null;
            if (!compatiblePhysicalMode(PhysicalMode.DIRECT)
                    || !closing.isEmpty() && drainingStream == null) throw new Busy();
            boolean handoff = activeStream != null;
            if (handoff) {
                if (activeStream.leaseState != LeaseState.PAUSED
                        && activeStream.leaseState != LeaseState.PAUSE_REQUESTED) throw new Busy();
                // Queue retirement before the new owner can post prepare() on the same lane.
                releaseStream(activeStream, false);
            }
            dacVolumeMemory.configureStream(true, false);
            system.configureLink(config.systemVolumeLink);
            long lease = volumeSafety.lease(attachment.deviceId, attachment.path, attachment.epoch);
            trackRecovery.observeAttachment(attachment.deviceId, attachment.path, attachment.epoch);
            UsbVolume volume = levels.computeIfAbsent(attachment, key -> new UsbVolume(dacVolumeMemory, dacId));
            volume.refinePersistenceIdentity(dacId);
            int duration = config.bufferDurationMs == UsbExclusiveConfig.DEFAULT_BUFFER_MS
                    ? NeriPolicy.DEFAULT_FOREGROUND_QUEUE_MS : Math.max(100, config.bufferDurationMs);
            ActiveStream stream = new ActiveStream(
                    trackRecovery.nextStreamId(), attachment, lease, rate, channels, encoding, volume, duration);
            stream.handoff = handoff;
            stream.updates = new UsbVolumeUpdates(lane, (origin, index) -> updateLevel(stream, origin, index));
            stream.startRequest = () -> execute(stream, () -> startWhenReady(stream, false));
            volumeSafety.preferHardware(config.hardwareVolume);
            lastOpenError = null;
            activeStream = stream;
            physical.invalidateRoutes();
            updateQueueTarget();
            return stream;
        }
    }

    private boolean owns(ActiveStream s) {
        return activeStream == s && s.leaseState.commandable() && !s.retiring && !s.detached && !closed && !disabled.get()
                && !s.released.get() && sameAttachment(s.attachment);
    }

    private void execute(ActiveStream s, Runnable command) {
        if (closed || lane.isShutdown()) return;
        try {
            lane.execute(() -> {
                if (!owns(s)) return;
                try { command.run(); }
                catch (RuntimeException | LinkageError error) {
                    runtime.log("NeriPlayer USB session", error);
                    fail(s, "USB 会话异常，请重新播放");
                }
            });
        } catch (RejectedExecutionException ignored) { /* concurrent shutdown */ }
    }

    boolean mayFallback(ActiveStream s) {
        // No speakers, unverified routes or consumed bytes on an unsupported format.
        if (s.handoff || !s.fallback || s.acceptedFrames != 0 || s.prefill != null
                || activeStream != null || s.detached || !validAttachment(s.attachment)) return false;
        try {
            if (Build.VERSION.SDK_INT < 33) return false;
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (manager == null) return false;
            android.media.AudioAttributes media = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build();
            java.util.List<AudioDeviceInfo> planned = manager.getAudioDevicesForAttributes(media);
            return planned != null && planned.size() == 1
                    && captureIntendedRouteProof(planned.get(0), s.attachment) != null;
        } catch (RuntimeException ignored) { return false; }
    }

    static boolean verifiedRate(int uac, String status) {
        return UsbSignalPathPolicy.isVerifiedRateControl(uac, status);
    }

    private boolean verified(ActiveStream s, NeriPolicy.Report report, NeriPolicy.Candidate c) {
        return report.getValid() && !report.getTransportFailed()
                && report.getSampleRate() == s.sampleRate && report.getNegotiatedRate() == s.sampleRate
                && report.getChannelCount() == s.channels && report.getBitDepth() == c.getBitDepth()
                && report.getSubslotBytes() == c.getSubslotBytes()
                && verifiedRate(report.getUacVersion(), report.getRateControl());
    }

    private void discardParked() {
        ActiveStream old;
        synchronized (stateLock) {
            old = parked;
            // Publish closing ownership before withdrawing parked ownership.
            // No AudioTrack callback may observe a false idle between them.
            if (old != null) {
                closing.add(old);
                old.leaseState = LeaseState.DISCARDING;
            }
            parked = null;
            if (parkTimeout != null) parkTimeout.cancel(false);
            parkTimeout = null;
        }
        if (old != null) dispose(old); // JNI and FD operations remain on lane, outside lock
        notifyStateChanged();
    }

    private boolean park(ActiveStream s) {
        if (!acceptingStreams || nativeDolby || closed || disabled.get() || s.failed || s.detached || s.cancelDrain || !s.ready
                || s.handle == 0 || s.fallback || parked != null || s.gain.softwareOnly()) return false;
        long h = s.handle;
        if (!USB.setPlayerFocusMuted(h, true) || !USB.flushPlayerPcm(h)
                || USB.completedAudioFrames(h) != 0 || USB.queuedPlayerFrames(h) != 0) return false;
        s.ready = s.started = s.playing = false;
        s.startRequest = null;
        s.volume = null;
        s.negotiated.set(null);
        releaseWakeLockLocked();
        synchronized (stateLock) {
            if (!acceptingStreams || nativeDolby || closed || disabled.get() || s.detached
                    || lane.isShutdown() || s.attachmentEpoch != attachmentEpoch(s.deviceId)) return false;
            parkTimeout = lane.schedule(this::discardParked, 750, TimeUnit.MILLISECONDS);
            parked = s;
            s.leaseState = LeaseState.PARKED;
        }
        return true;
    }

    private boolean inheritInterface(ActiveStream s) {
        synchronized (stateLock) {
            ActiveStream old = parked;
            if (old == null) return false;
            if (owns(s) && connectedOwner == old && old.connection != null && old.handle != 0
                    && old.deviceId == s.deviceId && old.attachmentEpoch == s.attachmentEpoch
                    && old.volumeState == s.volumeState && old.volumeLease == s.volumeLease && !old.detached
                    && old.durationMs == s.durationMs && old.compatibleWith(s)) {
                // Transfer the exact FD and native handle to the already-reserved
                // new owner before withdrawing parked authority, atomically.
                if (parkTimeout != null) parkTimeout.cancel(false);
                parkTimeout = null;
                s.connection = old.connection;
                s.handle = old.handle;
                connectedOwner = s;
                connectedDevice = s.device;
                old.connection = null;
                old.handle = 0;
                old.released.set(true);
                old.leaseState = LeaseState.CLOSED;
                s.gain.inherit(old.gain);
                s.capacityFrames = old.capacityFrames;
                s.outputFrameBytes = old.outputFrameBytes;
                s.uacVersion = old.uacVersion;
                s.targetBits = old.targetBits;
                parked = null;
                return true;
            }
        }
        discardParked();
        return false;
    }

    private boolean prepare(ActiveStream s) {
        s.nativeOpenStatus = null;
        s.negotiated.set(null);
        s.volumeVerified = false; // actual report for the new/inherited handle is required again
        if (!owns(s) || !permitted(s.device)) return false;
        synchronized (stateLock) {
            if (barrier.quarantined() || !closing.isEmpty()) return false;
        }
        if (!verifyBarrier()) return false;
        if (inheritInterface(s)) {
            if (!s.applyStartupMute()) return false;
            NeriPolicy.Report report = NeriPolicy.parseReport(USB.runtimeReport(s.handle));
            if (report.getValid() && !report.getTransportFailed()
                    && report.getSampleRate() == s.sampleRate && report.getNegotiatedRate() == s.sampleRate
                    && report.getChannelCount() == s.channels && report.getBitDepth() == s.targetBits
                    && verifiedRate(report.getUacVersion(), report.getRateControl())) {
                if (!authorized(s)) return false;
                if (!beginVolumeTrack(s)) return false;
                if (!level(s, null, 0, true) || !owns(s)) return false;
                s.negotiated.set(new NegotiatedFormat(report.getNegotiatedRate(), report.getBitDepth(),
                        report.getSubslotBytes(), report.getUacVersion(), report.getRateControl()));
                s.ready = true;
                return s.applySystemGain(s.systemGain, s.hardwareVolumeActive);
            }
            s.negotiated.set(null);
            if (!closeHandle(s)) return false;
            s.gain.handleClosed();
        }
        synchronized (stateLock) {
            if (!owns(s) || barrier.quarantined() || !closing.isEmpty() || connectedOwner != null) return false;
        }
        if (!verifyBarrier()) return false;
        UsbDeviceConnection opened = usbManager.openDevice(s.device);
        synchronized (stateLock) {
            s.connection = opened;
            if (opened != null) {
                connectedDevice = s.device;
                connectedOwner = s;
            }
        }
        if (opened == null || opened.getFileDescriptor() < 0) return false;
        String reason = "";
        NeriPolicy.OpenRateEvidence rateEvidence = new NeriPolicy.OpenRateEvidence(s.sampleRate);
        for (NeriPolicy.Candidate c : NeriPolicy.candidates(s.sampleRate, s.channels, s.sourceEncoding, 0)) {
            if (!owns(s)) return false;
            long h = USB.open(s.connection, s.sampleRate, s.channels, c.getBitDepth(), c.getSubslotBytes());
            if (h == 0) {
                reason = USB.lastOpenError();
                if (!verifyBarrier()) return false;
                rateEvidence.observe(reason);
                if (!NeriPolicy.allowsAlternativeOutputRetry(reason)) break;
                continue;
            }
            s.handle = h;
            if (!owns(s) || !s.applyStartupMute()) return false;
            s.gain.setFloor(USB.hasHardwareVolume(h) ? USB.hardwareFloorGain(h) : 0f);
            if (!owns(s)
                    || !USB.configurePlayerBufferDuration(h, NeriPolicy.RING_ALLOC_MS)
                    || !USB.configurePlayerTransferWindow(h, s.queueTargetMs > s.durationMs
                            ? NeriPolicy.transferWindowMs(NeriPolicy.RING_ALLOC_MS, false)
                            : NeriPolicy.transferWindowMs(s.durationMs))
                    || !USB.preparePlayerPcm(h, s.sampleRate, s.channels, c.getNativeEncoding())) return false;
            NeriPolicy.Report report = NeriPolicy.parseReport(USB.runtimeReport(h));
            if (!verified(s, report, c)) {
                runtime.log("NeriPlayer refused " + s.sampleRate + " Hz: " + report.getRateControl()
                        + " / " + report.getError(), null);
                return false;
            }
            s.uacVersion = report.getUacVersion();
            s.targetBits = report.getBitDepth();
            s.outputFrameBytes = report.getSubslotBytes() * s.channels;
            s.capacityFrames = report.getPcmCapacityBytes() / s.outputFrameBytes;
            if (s.capacityFrames <= 0 || !authorized(s) || !owns(s)) return false;
            if (!beginVolumeTrack(s)) return false;
            if (!level(s, null, 0, true) || !owns(s)) return false;
            s.negotiated.set(new NegotiatedFormat(report.getNegotiatedRate(), report.getBitDepth(),
                    report.getSubslotBytes(), report.getUacVersion(), report.getRateControl()));
            s.ready = true;
            // A focus or player-volume change may have arrived during the blocking open.
            if (!s.applySystemGain(s.systemGain, s.hardwareVolumeActive)) return false;
            return true;
        }
        s.fallback = !s.handoff && s.acceptedFrames == 0 && s.prefill == null &&
                permitted(s.device) && NeriPolicy.allowsAlternativeOutputRetry(reason);
        s.nativeOpenStatus = rateEvidence.status(s.fallback);
        runtime.log("NeriPlayer USB " + s.sampleRate + " Hz: " + reason, null);
        return false;
    }

    void play(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || s.playing) return;
            s.paused = false;
            s.playing = true;
            s.leaseState = LeaseState.ACTIVE;
            execute(s, () -> resume(s));
        }
    }

    private void resume(ActiveStream s) {
        if (!s.playing || !owns(s) || !authorized(s)) return;
        boolean reopening = s.ready;
        if (!s.ready && !prepare(s)) {
            fail(s, s.nativeOpenStatus != null ? s.nativeOpenStatus :
                    "无法确认 DAC 的 " + s.sampleRate + " Hz 输出或安全音量，请检查设备");
            return;
        }
        if (!s.playing || !owns(s)) return;
        if (reopening && !level(s, null, 0, true)) {
            fail(s, "USB 恢复前无法确认音量", volumeFailureKind(s)); return;
        }
        s.health.resume();
        s.prefillProgressNs = System.nanoTime();
        finishResume(s, reopening);
    }

    // Keep the public gate closed until every staged byte has reached the ring.
    // Yield the lane between chunks so pause, unplug and volume updates can run.
    private void finishResume(ActiveStream s, boolean reopening) {
        if (!owns(s) || !s.playing) return;
        ByteBuffer data = s.prefill;
        if (data != null && data.hasRemaining()) {
            int end = data.limit();
            int chunk = Math.min(data.remaining() / s.frameBytes,
                    Math.min(65536 / s.frameBytes, Math.max(1, s.sampleRate * 75 / 1000)));
            int taken;
            try {
                data.limit(data.position() + chunk * s.frameBytes);
                taken = s.prime(data);
            } finally {
                data.limit(end);
            }
            if (taken > 0) {
                data.position(data.position() + taken);
                s.prefillProgressNs = System.nanoTime();
            }
            if (!owns(s)) return;
            if (taken < 0 || taken == 0 && System.nanoTime() - s.prefillProgressNs > 2_000_000_000L) {
                fail(s, "USB 预载写入中断，请重新播放");
                return;
            }
            if (data.hasRemaining()) {
                if (!s.playing) return;
                acquireWakeLockLocked();
                startWhenReady(s, true);
                if (!owns(s) || !s.playing) return;
                s.prefillRetry = lane.schedule(() -> {
                    s.prefillRetry = null;
                    try { finishResume(s, reopening); }
                    catch (RuntimeException | LinkageError error) {
                        runtime.log("USB prefill", error);
                        fail(s, "USB 预载失败，请重新播放");
                    }
                }, 4, TimeUnit.MILLISECONDS);
                return;
            }
            s.prefill = null;
        }
        if (!owns(s) || !s.playing) return;
        acquireWakeLockLocked();
        s.allowWrites();
        if (reopening || data != null) startWhenReady(s, reopening);
        if (!owns(s)) return;
        s.health.markProgress(System.nanoTime());
        scheduleMonitor(s);
        notifyStateChanged();
    }

    private void startWhenReady(ActiveStream s, boolean shortPreroll) {
        if (!owns(s) || !s.ready || !s.playing || s.started || s.failed) return;
        long queued = USB.queuedPlayerFrames(s.handle);
        if (queued == 0) {
            s.startPosted.set(false); return;
        }
        if (!NeriPolicy.shouldStart(queued, s.sampleRate,
                Math.min(s.capacityFrames, s.sampleRate * (long) s.queueTargetMs / 1000), shortPreroll)) {
            if (s.startTimeout == null) {
                // One fallback deadline also covers tiny tracks that will never fill the ring.
                s.startTimeout = lane.schedule(() -> {
                    s.startTimeout = null;
                    execute(s, () -> startWhenReady(s, true));
                }, Math.min(120, s.durationMs / 2), TimeUnit.MILLISECONDS);
            }
            return;
        }
        if (!authorized(s)) return;
        if (s.health.waitingForInput() && !level(s, null, 0, true)) {
            fail(s, "USB 恢复前无法确认权限或音量", volumeFailureKind(s)); return;
        }
        if (!owns(s) || !s.playing) return;
        if (!USB.playPlayerPcm(s.handle)) {
            fail(s, "USB 无法开始传输，请检查时钟或设备",
                    sameAttachment(s.attachment) && permitted(s.device)
                            ? FailureKind.START_RESTART_FAILED : FailureKind.NON_RECOVERABLE);
            return;
        }
        s.started = true;
        s.health.markProgress(System.nanoTime());
        notifyStateChanged();
    }

    void pause(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || s.paused) return;
            s.head();
            s.playing = false;
            s.updates.cancel();
            s.gate.close();
            s.paused = true;
            s.leaseState = LeaseState.PAUSE_REQUESTED;
            if (nativeDolby) {
                releaseStream(s, false);
                return;
            }
            execute(s, () -> {
                if (!s.suspendWrites() || (s.started && !USB.pausePlayerPcm(s.handle))) {
                    fail(s, "USB 暂停未能保留队列"); return;
                }
                s.started = false;
                s.startPosted.set(false);
                synchronized (stateLock) {
                    if (owns(s) && s.paused) s.leaseState = LeaseState.PAUSED;
                }
                cancelChecks(s);
                releaseWakeLockLocked();
                notifyStateChanged();
            });
        }
    }

    // Flush invalidates the whole epoch, not just the current buffer. The next play/write
    // obtains a new generation, hence no old transfer completion can advance its clock.
    void releaseStream(ActiveStream s) { releaseStream(s, false); }
    void releaseStream(ActiveStream s, boolean stop) {
        synchronized (stateLock) {
            if (s == null || s != activeStream) return;
            s.retiring = true;
            s.leaseState = stop ? LeaseState.DRAINING : LeaseState.DISCARDING;
            closing.add(s);
            if (s.updates.cancel()) s.gain.muteTail();
            if (stop && s.volume != null && s.volume.following) s.gain.requestTailCheck();
            s.gate.close();
            activeStream = null;
            // A second stop can retire a reservation queued behind the audible
            // tail. That reservation has no handle and must not steal its controls.
            if (stop && drainingStream == null) drainingStream = s;
            boolean handBack = nativeDolby;
            lane.execute(() -> {
                boolean retained = false;
                try {
                    cancelChecks(s);
                    boolean clear = s.suspendWrites();
                    if (clear && stop && s.playing && s.ready && !s.failed) drain(s);
                    if (clear && !handBack) retained = park(s);
                } catch (RuntimeException | LinkageError error) {
                    runtime.log("USB drain interrupted", error);
                } finally {
                    try {
                        if (!retained) dispose(s);
                        else synchronized (stateLock) { closing.remove(s); }
                    } finally {
                        synchronized (stateLock) {
                            if (drainingStream == s) drainingStream = null;
                        }
                        notifyStateChanged();
                    }
                }
            });
            if (handBack) handback = lane.submit(this::verifyHandback);
        }
    }

    private void drain(ActiveStream s) {
        long h = s.handle;
        if (h == 0 || s.detached || s.cancelDrain || disabled.get() || closed || !authorized(s)) return;
        if (!USB.drainPlayerPcm(h)) { runtime.log("USB drain refused", null); return; }
        if (!s.started && USB.queuedPlayerFrames(h) > 0 && !USB.playPlayerPcm(h)) {
            runtime.log("USB drain could not start", null); return;
        }
        long deadline = System.nanoTime() + (NeriPolicy.RING_ALLOC_MS + 1000L) * 1_000_000L;
        long nextPoll = 0;
        while (!s.isDrained(s.health)) {
            if (closed || disabled.get() || s.detached || s.cancelDrain || Thread.currentThread().isInterrupted()) return;
            if (System.nanoTime() >= deadline) {
                runtime.log("USB drain timed out; some queued frames unconfirmed", null); return;
            }
            long now = System.nanoTime();
            boolean poll = nextPoll == 0 || now >= nextPoll;
            if (poll) {
                nextPoll = now + 350_000_000L;
                if (!authorized(s)) return;
            }
            UsbVolume.Reading observed = null;
            if (s.gain.pollTail(poll && s.volume != null && s.volume.following)) {
                observed = system.read();
                int limit = s.volumeState.tailCeiling(observed);
                s.gain.limitTail(limit);
            }
            // The lane is occupied by drain(). Apply decreases here without
            // moving hardware controls, increasing gain or reopening the stream.
            UsbVolume.View level = s.volume;
            int cap = s.gain.tailLimit();
            if ((cap == 0 && s.systemGain > 0f) || (level != null && cap < level.value)) {
                float gain = cap == 0 ? 0f : s.systemGain * softwareVolume(cap, level.value);
                if (!s.applySystemGain(gain, s.hardwareVolumeActive)) return;
                if (level != null) {
                    s.volume = level.attenuated(cap);
                    s.volumeState.retainTailAttenuation(s.volume, observed);
                }
                if (cap == 0) commitTailMuteIntent(s, null);
                notifyStateChanged();
            }
            java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L);
        }
    }

    // Explicit route/device events can accelerate a delayed receipt check, but
    // never create another worker or release an unresolved owner.
    void requestCloseReconcile() {
        if (lane.isShutdown() || !closeReconcilePosted.compareAndSet(false, true)) return;
        try {
            lane.execute(() -> {
                closeReconcilePosted.set(false);
                reconcileCloseReceipts();
            });
        } catch (RejectedExecutionException stopped) { closeReconcilePosted.set(false); }
    }

    private void reconcileCloseReceipts() {
        ActiveStream[] pending;
        synchronized (stateLock) { pending = closing.toArray(new ActiveStream[0]); }
        for (ActiveStream s : pending) {
            if (s.close.terminal()) continue;
            if (s.closeRetry != null) s.closeRetry.cancel(false);
            s.closeRetry = null;
            retryClose(s);
        }
        if (barrier.pending()) {
            cancelBarrierRetry();
            verifyBarrier();
        }
        notifyStateChanged();
        maybeFinishShutdown();
    }

    private void cancelBarrierRetry() {
        if (barrierRetry != null) barrierRetry.cancel(false);
        barrierRetry = null;
    }

    private boolean verifyBarrier() {
        if (routeQuarantined()) return false;
        int status;
        try { status = USB.closeBarrier(); }
        catch (RuntimeException | LinkageError e) {
            status = UsbCloseBarrierStateMachine.CLOSE_FAILED;
            runtime.log("USB close barrier", e);
        }
        synchronized (stateLock) {
            barrier.observeBarrier(status, System.nanoTime());
            if (!barrier.pending()) cancelBarrierRetry();
            else if (barrierRetry == null && !lane.isShutdown()) {
                barrierRetry = lane.schedule(() -> {
                    barrierRetry = null;
                    verifyBarrier();
                    notifyStateChanged();
                    maybeFinishShutdown();
                }, barrier.nextRetryMs(), TimeUnit.MILLISECONDS);
            }
            return barrier.clear();
        }
    }

    private void verifyHandback() {
        discardParked();
        reconcileCloseReceipts();
        verifyBarrier();
        notifyStateChanged();
    }

    // Called only on the serial lane. A Pending receipt never drops the fd.
    // Pending/unknown receipts remain guarded with capped exponential backoff;
    // terminal failure never redoes a partial native finalizer.
    private boolean closeHandle(ActiveStream s) {
        if (s.close.terminal()) return false;
        s.close.begin(System.nanoTime());
        s.volumeVerified = false;
        s.ready = false;
        s.started = false;
        s.gate.close();
        synchronized (stateLock) {
            // Explicit ownership for in-place recovery closes too. An active
            // session may be concurrently retired by a playback callback.
            closing.add(s);
            s.leaseState = LeaseState.CLOSING;
        }
        long h = s.handle;
        if (h != 0) {
            int status;
            try {
                if (s.closingHandle == 0) {
                    s.closingHandle = h;
                    if (s.detached) USB.markDeviceDetached(h);
                    status = USB.closeVerified(h);
                } else {
                    if (s.detached) USB.markDeviceDetached(h);
                    status = USB.closeStatus(h);
                    if (status == 0) status = USB.closeVerified(h);
                }
            } catch (RuntimeException | LinkageError e) {
                status = 0;
                runtime.log("USB close receipt unavailable", e);
            }
            Action action;
            synchronized (stateLock) {
                action = barrier.observeHandle(s.close, status);
                if (s.close.terminal()) {
                    s.leaseState = LeaseState.QUARANTINED;
                    cancelBarrierRetry();
                }
            }
            if (action == Action.RETRY || action == Action.KEEP_DESCRIPTOR) {
                if (action == Action.RETRY && s.closeRetry == null && !lane.isShutdown()) {
                    s.closeRetry = lane.schedule(() -> {
                        s.closeRetry = null;
                        retryClose(s);
                    }, s.close.nextRetryMs(), TimeUnit.MILLISECONDS);
                } else runtime.log("USB close not confirmed; route quarantined", null);
                return false;
            }
            if (s.closeRetry != null) s.closeRetry.cancel(false);
            s.closeRetry = null;
            if (action == Action.CLOSE_DESCRIPTOR) {
                try { USB.forgetClose(h); }
                catch (RuntimeException | LinkageError e) { runtime.log("USB safe receipt retention", e); }
            }
            synchronized (stateLock) { s.handle = s.closingHandle = 0; }
        }
        UsbDeviceConnection connection = s.connection;
        if (connection != null) {
            try { connection.close(); }
            catch (RuntimeException e) {
                synchronized (stateLock) {
                    closing.add(s);
                    s.leaseState = LeaseState.QUARANTINED;
                    barrier.descriptorFailed(s.close);
                    cancelBarrierRetry();
                }
                runtime.log("USB fd closure unconfirmed; route quarantined", e);
                return false;
            }
            synchronized (stateLock) {
                s.connection = null;
                if (connectedOwner == s) { connectedOwner = null; connectedDevice = null; }
            }
        }
        verifyBarrier();
        releaseWakeLockLocked();
        synchronized (stateLock) {
            closing.remove(s);
            // In-place recovery may reuse the Java epoch only after exact
            // native closure; retiring sessions cannot return to ACTIVE.
            if (s.leaseState != LeaseState.QUARANTINED)
                s.leaseState = !s.retiring && activeStream == s
                        ? (s.paused ? LeaseState.PAUSED : LeaseState.ACTIVE) : LeaseState.CLOSED;
        }
        s.close.closed();
        maybeFinishShutdown();
        return true; // exact receipt verified; global barrier independently guards new claims
    }

    private void retryClose(ActiveStream s) {
        // A failed recovery must retire the stream; no old handle may be reopened.
        if (!s.released.get() && (s.retiring || s.failed || closed)) {
            if (closeHandle(s)) s.released.set(true);
            notifyStateChanged();
            maybeFinishShutdown();
        }
    }

    private void dispose(ActiveStream s) {
        if (s.released.get()) return;
        cancelChecks(s);
        s.volume = null;
        s.negotiated.set(null);
        s.startRequest = null;
        if (closeHandle(s)) s.released.set(true);
    }

    private void fail(ActiveStream s, String reason) { fail(s, reason, FailureKind.NON_RECOVERABLE); }
    private void fail(ActiveStream s, String reason, FailureKind kind) {
        synchronized (stateLock) {
            if (activeStream != s || s.retiring || s.released.get()) return;
            s.failed = true;
            s.gate.close();
            trackRecovery.recordFailure(s.streamId, kind);
            lastOpenError = new OpenError(s.deviceId, reason, s.sampleRate, s.fallback, !s.ready);
        }
        runtime.log(reason, null);
        releaseStream(s, false);
    }

    private FailureKind volumeFailureKind(ActiveStream s) {
        if (!volumeAuthority(s)) return FailureKind.NON_RECOVERABLE;
        return s.gain.dirty() || s.gain.softwareOnly() ? FailureKind.HARDWARE_VOLUME_FAILED : FailureKind.TRANSPORT_ERROR;
    }

    UsbTrackRecoveryStateMachine.Decision evaluateTrackRebuild(
            ActiveStream s, boolean exclusiveEnabled, boolean hostPlaying) {
        if (s == null || !s.failed) return UsbTrackRecoveryStateMachine.Decision.DECLINE_NOT_RECOVERABLE;
        boolean perm = permitted(s.device);
        boolean retireNow = false;
        UsbTrackRecoveryStateMachine.Decision decision;
        synchronized (stateLock) {
            boolean attachedAndPermitted = sameAttachment(s.attachment) && !s.detached && perm;
            FailureKind kind = trackRecovery.failureKindFor(s.streamId, s.failed, s.ready, s.detached);
            if (activeStream == s && !s.retiring && kind.recoverable() && exclusiveEnabled
                    && attachedAndPermitted && !barrier.quarantined() && !nativeDolby
                    && acceptingStreams && hostPlaying) {
                trackRecovery.recordFailure(s.streamId, kind);
                retireNow = true;
            }
            var facts = new UsbTrackRecoveryStateMachine.RebuildFacts(
                    s.deviceId, s.attachment.path, s.attachmentEpoch, s.streamId, kind,
                    exclusiveEnabled, attachedAndPermitted, barrier.quarantined(),
                    nativeDolby, !acceptingStreams || disabled.get() || closed,
                    hostPlaying, retireNow || closeInProgress());
            decision = trackRecovery.evaluateAndClaimRebuild(facts, System.nanoTime());
        }
        if (retireNow) {
            runtime.log("USB 传输故障关闭旧会话，准备自动重建音轨", null);
            releaseStream(s, false);
        } else if (decision == UsbTrackRecoveryStateMachine.Decision.REBUILD_HOST_TRACK) {
            runtime.log("USB 正在自动重建播放器音轨以恢复输出", null);
        } else if (decision == UsbTrackRecoveryStateMachine.Decision.DECLINE_BUDGET_EXHAUSTED) {
            runtime.log("USB 自动重建次数已达上限，请检查设备或重新播放", null);
        }
        return decision;
    }

    void resetAllStreams() {
        ActiveStream s = activeStream;
        if (s != null) releaseStream(s, false);
        ActiveStream d = drainingStream;
        if (d != null) d.cancelDrain = true;
        synchronized (stateLock) {
            trackRecovery.reset();
            if (!lane.isShutdown()) lane.execute(this::discardParked);
        }
        lastOpenError = null;
        notifyStateChanged();
    }

    private void cancelChecks(ActiveStream s) {
        if (s.monitor != null) s.monitor.cancel(false);
        if (s.startTimeout != null) s.startTimeout.cancel(false);
        if (s.prefillRetry != null) s.prefillRetry.cancel(false);
        s.prefillRetry = s.startTimeout = s.monitor = null;
    }

    private void scheduleMonitor(ActiveStream s) {
        if (!owns(s) || !s.playing || s.monitor != null) return;
        s.monitor = lane.schedule(() -> {
            s.monitor = null;
            execute(s, () -> sample(s));
        }, 350, TimeUnit.MILLISECONDS);
    }

    private void sample(ActiveStream s) {
        if (!owns(s) || !s.playing || !s.ready || !authorized(s)) return;
        if (s.failed) {
            fail(s, "USB 写入或增益控制失败，已停止", FailureKind.TRANSPORT_ERROR); return;
        }
        if (!level(s, null, 0, false) && s.playing) {
            fail(s, "USB 音量安全检查失败，已停止", volumeFailureKind(s)); return;
        }
        NeriPolicy.Report r = NeriPolicy.parseReport(USB.runtimeReport(s.handle));
        boolean underrun = s.health.observeUnderrun(r.getUnderrunBytes());
        int episodes = s.underruns();
        s.observeUnderrun(r.getUnderrunBytes());
        String action = s.recovery.evaluate(s.handle, r, System.nanoTime() / 1_000_000L);
        if (!owns(s) || !s.playing) return;
        long isoErr = r.getIsoPacketErrors();
        if (r.getUnderrunBytes() > s.lastLoggedUnderrunBytes || isoErr > s.lastLoggedIsoErrors
                || !"None".equals(action) || !r.getValid() || r.getTransportFailed()) {
            s.lastLoggedUnderrunBytes = r.getUnderrunBytes();
            s.lastLoggedIsoErrors = isoErr;
            String summary = NeriPolicy.recoverySummary(action, r, USB.queuedPlayerFrames(s.handle), s.acceptedFrames, s.head());
            runtime.log(summary, null);
            com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record(summary);
        }
        if ("SameHandleRearm".equals(action)) {
            if (rearmSameHandle(s)) scheduleMonitor(s);
            return;
        } else if ("FreshOpen".equals(action)) {
            if (s.health.freshOpenUsed() || !s.suspendWrites()) {
                fail(s, "USB 需要重开，已请求播放器重建音轨", FailureKind.FRESH_OPEN_BLOCKED); return;
            }
            long queued = USB.queuedPlayerFrames(s.handle);
            if (!s.health.claimFreshOpen(s.acceptedFrames, queued == 0 ? s.head() : -1, queued == 0 ? s.droppedFrames() : -1, queued)) {
                fail(s, "USB 需要重开，已请求播放器重建音轨", FailureKind.FRESH_OPEN_BLOCKED); return;
            }
            if (!closeHandle(s)) {
                fail(s, "USB 旧会话关闭未确认", FailureKind.NON_RECOVERABLE); return;
            }
            s.resetClock(true);
            s.gain.handleClosed();
            s.health.reopened(s.acceptedFrames);
            resume(s);
            return;
        } else if ("StopPreserveIntent".equals(action) || !r.getValid() || r.getTransportFailed()) {
            fail(s, "USB 传输中断，保留独占设置，请重播",
                    UsbTrackRecoveryStateMachine.classifyNativeTerminalFailure(action, r.getValid(), r.getDeviceOnline()));
            return;
        }
        long queued = USB.queuedPlayerFrames(s.handle), head = s.head();
        if (s.health.observeTransfer(s.transferred, r.getLostMusicFrames())) notifyStateChanged();
        long now = System.nanoTime();
        if (episodes != s.underruns()) {
            synchronized (stateLock) {
                if (owns(s) && s.health.extendOnUnderrun(s.queueTargetMs, s.durationMs)) updateQueueTarget();
            }
            notifyStateChanged();
        }
        Decision decision = s.health.sample(now, s.started, head, s.acceptedFrames, s.droppedFrames(r), queued, underrun);
        switch (decision) {
            case PAUSE_DRY, WAIT -> {
                runtime.log("USB waiting for PCM, confirmed=" + head + " underruns=" + s.underruns(), null);
                notifyStateChanged();
                if (decision == Decision.PAUSE_DRY && !pauseEmptyTransport(s, now)) return;
            }
            case RESUMED -> {
                runtime.log("USB PCM resumed", null);
                notifyStateChanged();
            }
            case REARM -> { if (!recoverStall(s, now)) return; }
            case STOP -> { fail(s, "USB 未能确认播放进度，请重播", FailureKind.STALL_RECOVERY_FAILED); return; }
            case NONE -> { }
        }
        scheduleMonitor(s);
    }

    private boolean rearmSameHandle(ActiveStream s) {
        if (!s.suspendWrites()) {
            fail(s, "USB 等待写入结束超时", FailureKind.SAME_HANDLE_REARM_FAILED); return false;
        }
        if (!owns(s) || !s.playing) return false;
        if (!USB.pausePlayerPcm(s.handle)) {
            fail(s, "USB 原会话暂停清理失败，请重新播放",
                    sameAttachment(s.attachment) && permitted(s.device)
                            ? FailureKind.SAME_HANDLE_REARM_FAILED : FailureKind.NON_RECOVERABLE);
            return false;
        }
        s.started = false;
        s.startPosted.set(false);
        long completed = USB.completedAudioFrames(s.handle), queued = USB.queuedPlayerFrames(s.handle);
        if (!s.health.consistentQueue(s.acceptedFrames, completed, s.droppedFrames(), queued)) {
            fail(s, "USB 队列与播放进度不一致，已停止", FailureKind.SAME_HANDLE_REARM_FAILED); return false;
        }
        if (!owns(s) || !s.playing) return false;
        s.invalidateGainGuard();
        if (!permitted(s.device) || !level(s, null, 0, true)) {
            fail(s, "USB 恢复前无法确认权限或音量", volumeFailureKind(s)); return false;
        }
        if (!owns(s) || !s.playing) return false;
        if (!USB.playPlayerPcm(s.handle)) {
            fail(s, "USB 原会话无法重新启动，请重新播放",
                    sameAttachment(s.attachment) && permitted(s.device)
                            ? FailureKind.SAME_HANDLE_REARM_FAILED : FailureKind.NON_RECOVERABLE);
            return false;
        }
        s.started = true;
        s.allowWrites();
        s.health.markProgress(System.nanoTime());
        runtime.log("USB 原会话已暂停清理并重新启动, queued=" + queued, null);
        notifyStateChanged();
        return true;
    }

    private boolean pauseEmptyTransport(ActiveStream s, long now) {
        if (!s.suspendWrites()) {
            fail(s, "USB 等待写入结束超时", FailureKind.STALL_RECOVERY_FAILED); return false;
        }
        if (!owns(s) || !s.playing) return false;
        if (USB.queuedPlayerFrames(s.handle) == 0 && s.health.isDrainedAtHead(s.acceptedFrames, s.head(), s.droppedFrames(), 0)) {
            if (!USB.pausePlayerPcm(s.handle)) {
                fail(s, "USB 空队列暂停失败", FailureKind.STALL_RECOVERY_FAILED); return false;
            }
            s.started = false;
            s.startPosted.set(false);
            s.health.dryPauseConfirmed(now);
        }
        s.allowWrites();
        return true;
    }

    private boolean recoverStall(ActiveStream s, long now) {
        if (!s.suspendWrites()) {
            fail(s, "USB 未能确认播放进度，请重播", FailureKind.STALL_RECOVERY_FAILED); return false;
        }
        if (!owns(s) || !s.playing) return false;
        if (s.health.unchanged(s.head())) {
            if (!USB.pausePlayerPcm(s.handle)) {
                fail(s, "USB 传输停滞，未能保留队列", FailureKind.STALL_RECOVERY_FAILED); return false;
            }
            s.started = false; s.invalidateGainGuard();
            long completed = USB.completedAudioFrames(s.handle), queued = USB.queuedPlayerFrames(s.handle);
            if (!s.health.consistentQueue(s.acceptedFrames, completed, s.droppedFrames(), queued)) {
                fail(s, "USB 队列与播放进度不一致，已停止", FailureKind.STALL_RECOVERY_FAILED); return false;
            }
            if (!owns(s) || !s.playing) return false;
            if (!permitted(s.device) || !level(s, null, 0, true)) {
                fail(s, "USB 恢复前无法确认权限或音量", volumeFailureKind(s)); return false;
            }
            if (!owns(s) || !s.playing) return false;
            s.startPosted.set(false);
            startWhenReady(s, true);
            if (!owns(s)) return false;
            s.health.rearmed(now);
            runtime.log("USB stalled, rearmed same handle, queued=" + queued, null);
            notifyStateChanged();
        }
        s.health.markProgress(System.nanoTime());
        s.allowWrites();
        return true;
    }

    static boolean emptyEpoch(long accepted, long base, long completed, long queued) { return UsbVolumeSafetyStateMachine.emptyEpoch(accepted, base, completed, queued); }
    static float hardwareResidual(float ratio, float floor) { return UsbVolumeSafetyStateMachine.hardwareResidual(ratio, floor); }
    static boolean needsVolumePause(boolean started, boolean wasHardware, boolean wantHardware, boolean dirty, float ratio) { return UsbVolumeSafetyStateMachine.needsVolumePause(started, wasHardware, wantHardware, dirty, ratio); }
    private boolean beginVolumeTrack(ActiveStream s) {
        synchronized (stateLock) {
            if (!owns(s) || connectedOwner != s || s.connection == null || s.handle == 0
                    || !permitted(s.device)) return false;
            s.volumeVerified = true;
            s.volumeState.beginTrack(s.volumeLease);
            return true;
        }
    }

    private static Level levelFact(UsbVolume.View view) {
        return view == null ? null : new Level(view.token, view.value, view.max, view.muted);
    }

    private boolean commitSliderVolume(
            ActiveStream s, UsbVolume.View prior, UsbVolume.View next,
            UsbVolume.View gesture, int requested, long epoch) {
        if (next == null) return false;
        synchronized (stateLock) {
            if (!volumeAuthority(s) || s.volume != prior) return false;
            boolean rawUnmute = gesture == null && prior != null && prior.token == next.token
                    && prior.muted && prior.value == 0 && !next.muted && next.value > 0;
            Level normalizedNext = rawUnmute ? new Level(next.token, 1, next.max, false) : levelFact(next);
            volumeSafety.commitMuteIntent(true, epoch, epoch, levelFact(prior),
                    normalizedNext, levelFact(gesture), requested, rawUnmute, rawUnmute ? prior.token : null, s.systemGain);
        }
        if (gesture == null) return false;
        return dacVolumeMemory.recordLiveCommit(persistId(s), true, levelFact(prior), levelFact(next),
                levelFact(gesture), requested, false, null, gesture.commandEpoch, s.systemGain,
                e -> runtime.log("保存 USB DAC 音量记忆失败", e));
    }

    private DacIdentity persistId(ActiveStream s) {
        return s.volumeState.resolvePersistenceIdentity(() -> UsbDacVolumeCoordinator.identify(s.device));
    }

    private boolean volumeAuthority(ActiveStream s) {
        synchronized (stateLock) {
            return owns(s) && connectedOwner == s && s.volumeVerified
                    && s.connection != null && s.handle != 0 && permitted(s.device);
        }
    }

    private boolean staleGain(ActiveStream s) {
        if (owns(s) && connectedOwner == s && s.handle != 0) s.applySystemGain(0f, false);
        return false;
    }

    private boolean level(ActiveStream s, UsbVolume.View origin, int index, boolean initial) {
        if (!volumeAuthority(s)) return false;
        if (initial || s.volumeState.awaitingInitialization()) persistId(s);
        long routeEpoch = mediaVolumeEpoch();
        long commitEpoch = routeEpoch;
        UsbVolume.View prior = s.volume;
        UsbVolume.View committedGesture = origin;
        UsbVolume.View next = s.volumeState.update(system, origin, index,
                () -> volumeAuthority(s) && mediaVolumeEpoch() == routeEpoch);
        if ((next == null || mediaVolumeEpoch() != routeEpoch) && volumeAuthority(s)) {
            commitEpoch = mediaVolumeEpoch();
            next = s.volumeState.update(system, null, 0, () -> volumeAuthority(s));
            committedGesture = null;
        }
        if (next == null || !volumeAuthority(s)) return staleGain(s);
        boolean want;
        synchronized (stateLock) {
            want = volumeSafety.wantsHardware(s.gain, s.deviceId, s.attachment.path, s.attachmentEpoch);
        }
        boolean verify = s.gain.verificationDue(want, s.hardwareVolumeActive, System.nanoTime());
        if (!initial && !verify && next.matches(s.volume) && (want == s.hardwareVolumeActive || next.muted)) {
            if (commitSliderVolume(s, prior, next, committedGesture, index, commitEpoch)) {
                s.volume = next;
                notifyStateChanged();
            }
            if (mediaVolumeEpoch() != commitEpoch && s.updates != null) s.updates.hint();
            return true;
        }

        float ratio = next.ratio();
        boolean hw = want && ratio > 0;
        boolean pauseForChange = needsVolumePause(s.started, s.hardwareVolumeActive, want, s.gain.dirty(), ratio);
        boolean wasHardware = s.gain.dirty();
        if (pauseForChange) {
            if (!s.suspendWrites() || !USB.pausePlayerPcm(s.handle)) return false;
            s.started = false;
        }
        if (!volumeAuthority(s)) return staleGain(s);
        if (hw) {
            boolean wasVerified = s.gain.hasVerifiedHardware();
            s.gain.hardwareWriteStarted();
            boolean appliedHw = USB.setHardwareVolume(s.handle, ratio);
            if (!appliedHw && wasVerified && volumeAuthority(s)) {
                // Native failMuted() already muted PCM and cleared appliedFraction; one safe retry
                // executes SET_CUR + GET_CUR verification while muted to survive transient glitches.
                s.invalidateGainGuard();
                appliedHw = USB.setHardwareVolume(s.handle, ratio);
            }
            if (!volumeAuthority(s)) return staleGain(s);
            if (appliedHw) {
                s.gain.hardwareVerified(System.nanoTime());
            } else {
                s.gain.hardwareFailed();
                synchronized (stateLock) { volumeSafety.markHardwareFault(s.deviceId, s.attachment.path, s.attachmentEpoch); }
                hw = false;
                if (s.started) {
                    if (!s.applySystemGain(0f, false) || !s.suspendWrites()
                            || !USB.pausePlayerPcm(s.handle)) return false;
                    s.started = false;
                    pauseForChange = true;
                }
            }
        }
        if (!volumeAuthority(s)) return staleGain(s);
        if (s.gain.needsRestore(ratio, hw)) {
            if (!UsbVolumeSafetyStateMachine.canRestore(wasHardware, s.acceptedFrames, s.health.base(),
                    wasHardware ? USB.completedAudioFrames(s.handle) : 0,
                    wasHardware ? s.droppedFrames() : 0, wasHardware ? USB.queuedPlayerFrames(s.handle) : 0)) return false;
            if (!USB.restoreHardwareVolume(s.handle) || !s.gain.restoreConfirmed(ratio)) return false;
        }
        if (!volumeAuthority(s)) return staleGain(s);
        float gain = s.gain.gain(hw, ratio, next.muted ? 0 : next.value, next.max);
        boolean changed = !next.matches(s.volume) || s.systemGain != gain || s.hardwareVolumeActive != hw;
        if (!s.applySystemGain(gain, hw)) return false;
        if (!volumeAuthority(s)) return staleGain(s);
        changed |= commitSliderVolume(s, prior, next, committedGesture, index, commitEpoch);
        s.volume = next;
        if (pauseForChange && owns(s) && s.playing) {
            if (!USB.playPlayerPcm(s.handle)) return false;
            s.started = true;
            if (s.prefill == null) s.allowWrites();
        }
        if (mediaVolumeEpoch() != commitEpoch && s.updates != null) s.updates.hint();
        if (initial || changed) notifyStateChanged();
        return true;
    }

    private void volumeBroadcast(Intent intent, String action) {
        if (!system.isLinkEnabled()) return;
        if (ACTION_VOLUME_CHANGED.equals(action) && intent != null) {
            int streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
            if (streamType != -1 && streamType != AudioManager.STREAM_MUSIC) return;
        }
        volumeHint();
    }

    private void volumeHint() {
        ActiveStream tail = drainingStream;
        if (tail != null) tail.gain.requestTailCheck();
        ActiveStream s = activeStream;
        if (s != null && (s.playing || s.ready) && owns(s) && s.updates != null) s.updates.hint();
    }

    void syncLiveHardwareVolume(boolean preferHardware) {
        synchronized (stateLock) {
            volumeSafety.preferHardware(preferHardware);
            if (preferHardware) volumeSafety.clearHardwareFault();
        }
        volumeHint();
    }

    void syncLiveSystemVolumeLink(boolean enabled) {
        system.markLiveLinkConfigured();
        if (lane.isShutdown()) {
            system.setLinkEnabled(enabled);
            return;
        }
        try {
            lane.execute(() -> {
                system.setLinkEnabled(enabled);
                volumeHint();
            });
        } catch (RuntimeException ignored) {
            system.setLinkEnabled(enabled);
        }
    }

    private void updateLevel(ActiveStream s, UsbVolume.View gesture, int value) {
        if (!owns(s) || !s.ready) return;
        try {
            if (!level(s, gesture, value, false) && s.playing) {
                fail(s, "USB 音量更新失败，已停止", volumeFailureKind(s));
            }
        } catch (RuntimeException | LinkageError error) {
            runtime.log("NeriPlayer USB volume", error);
            if (s.playing) fail(s, "USB 音量更新失败，已停止", volumeFailureKind(s));
        }
    }

    private boolean currentTailMuteOwner(ActiveStream tail, UsbVolume.View view) {
        return activeStream == null && drainingStream == tail && connectedOwner == tail
                && tail != null && tail.volumeVerified && tail.connection != null && tail.handle != 0
                && !tail.released.get() && !tail.detached && !tail.cancelDrain
                && sameAttachment(tail.attachment) && permitted(tail.device)
                && view != null && tail.volume != null && view.token == tail.volume.token;
    }

    private void commitTailMuteIntent(ActiveStream tail, UsbVolume.View gesture) {
        long memoryEpoch;
        UsbVolume.View view;
        synchronized (stateLock) {
            view = tail.volume;
            boolean verified = currentTailMuteOwner(tail, gesture == null ? view : gesture);
            long epoch = mediaVolumeEpoch();
            if (gesture != null) {
                if (!verified) { tail.gain.muteTail(); return; }
                tail.gain.requestExplicitMute(gesture.token, epoch, dacVolumeMemory.epoch());
            }
            if (!volumeSafety.commitTailMuteIntent(tail.gain, verified, epoch, levelFact(view), tail.systemGain)) return;
            memoryEpoch = tail.gain.requestedMemoryEpoch();
        }
        dacVolumeMemory.recordCommittedVolume(persistId(tail), CommitSource.EXPLICIT_TAIL_MUTE,
                memoryEpoch, 0, view.max, true, e -> runtime.log("保存 USB DAC 音量记忆失败", e));
    }

    void setVolume(UsbVolume.View origin, int index) {
        ActiveStream tail = drainingStream;
        UsbVolume.View tailVolume = tail != null ? tail.volume : null;
        if (origin != null && tailVolume != null && origin.token == tailVolume.token) {
            if (index == 0) commitTailMuteIntent(tail, origin);
            else if (index > 0 && index < tailVolume.value) tail.gain.limitTail(index);
        }
        ActiveStream s = activeStream;
        UsbVolume.View current = s == null ? null : s.volume;
        if (current == null || origin == null || origin.token != current.token
                || index < 0 || index > origin.max) return;
        if ((s.playing || s.ready) && owns(s) && s.updates != null) {
            s.updates.gesture(origin.command(dacVolumeMemory.epoch()), index);
        }
    }

    // Caller holds stateLock. Never carry a rate finding across device sessions.
    private void clearOpenError(int id) {
        OpenError error = lastOpenError;
        if (error != null && error.deviceId == id) lastOpenError = null;
    }

    private void handleDetached(int id) {
        handleDetached(id, null);
    }

    private void handleDetached(int id, UsbDevice removed) {
        handleDetached(id, removed, attachmentEpoch(id));
    }

    private void handleRawAttach(UsbDevice dev) {
        synchronized (stateLock) {
            if (!physical.attach(dev.getDeviceId(), dev.getDeviceName(), isUsbAudioDevice(dev))) return;
            ActiveStream owner = activeStream;
            if (owner != null && owner.deviceId == dev.getDeviceId()) {
                owner.failed = true;
                trackRecovery.recordFailure(owner.streamId, FailureKind.NON_RECOVERABLE);
                releaseStream(owner, false);
            }
            if (drainingStream != null && drainingStream.deviceId == dev.getDeviceId()) {
                drainingStream.cancelDrain = true;
                drainingStream.gain.muteTail();
            }
            ActiveStream held = parked;
            if (held != null && held.deviceId == dev.getDeviceId() && !lane.isShutdown())
                lane.execute(() -> { if (parked == held) discardParked(); });
            if (handbackTarget != null && handbackTarget.getDeviceId() == dev.getDeviceId())
                handbackTarget = null;
            permissionDeniedOrAsked.remove(dev.getDeviceId());
            levels.keySet().removeIf(a -> a.deviceId == dev.getDeviceId());
            clearOpenError(dev.getDeviceId());
        }
        if (closeInProgress()) requestCloseReconcile();
    }

    private void handleRawDetach(UsbDevice removed) {
        synchronized (stateLock) {
            int id = removed.getDeviceId();
            if (!physical.acceptsRawDetach(id, removed.getDeviceName(), isUsbAudioDevice(removed))) return;
            boolean absent = UsbDeviceProbe.isDeviceAbsent(usbManager, id, removed.getDeviceName());
            handleDetached(id, removed, attachmentEpoch(id), physical.confirmedAbsent(id, absent));
        }
        requestCloseReconcile();
    }

    private void handleDetached(int id, UsbDevice removed, long expectedEpoch) {
        handleDetached(id, removed, expectedEpoch, true);
    }

    private void handleDetached(int id, UsbDevice removed, long expectedEpoch, boolean physicalConfirmed) {
        AudioDeviceInfo[] visible = UsbDeviceProbe.outputPorts(app);
        synchronized (stateLock) {
            UsbDevice target = removed != null ? removed : handbackTarget;
            String path = target != null && target.getDeviceId() == id ? target.getDeviceName() : null;
            if (!physical.detach(id, path, expectedEpoch, physicalConfirmed, UsbDeviceProbe.portFacts(visible))) return;
            if (!lane.isShutdown()) lane.execute(() -> {
                if (parked != null && parked.deviceId == id && parked.attachmentEpoch == expectedEpoch) {
                    parked.detached = physicalConfirmed;
                    parked.cancelDrain = true;
                    discardParked();
                }
            });
            if (physicalConfirmed) {
                if (removed != null && mixerLease != null
                        && mixerLease.proof.attachment.equals(new Attachment(removed, expectedEpoch)))
                    physicallyRemoved.add(mixerLease.proof.attachment);
            }
            // Another authorized DAC may keep the published USB route active.
            // Invalidate both the physical target and every cached AudioTrack port
            // even if there is no off/on transition in the companion policy.
            if (handbackTarget != null && handbackTarget.getDeviceId() == id) {
                handbackTarget = null;
            }
            clearOpenError(id);
            levels.keySet().removeIf(a -> a.deviceId == id);
            permissionDeniedOrAsked.remove(id);
            for (ActiveStream pending : closing)
                if (pending.deviceId == id && pending.attachmentEpoch == expectedEpoch && physicalConfirmed) pending.detached = true;
            ActiveStream tail = drainingStream;
            if (tail != null && tail.deviceId == id && tail.attachmentEpoch == expectedEpoch) {
                tail.detached = physicalConfirmed; tail.cancelDrain = true; tail.gain.muteTail();
            }
            ActiveStream s = activeStream;
            if (s != null && s.deviceId == id && s.attachmentEpoch == expectedEpoch) {
                s.detached = physicalConfirmed;
                s.failed = true;
                trackRecovery.recordFailure(s.streamId, FailureKind.NON_RECOVERABLE);
                releaseStream(s, false);
            }
        }
    }

    static float softwareVolume(int current, int max) {
        return UsbVolumeSafetyStateMachine.softwareVolume(current, max);
    }

    private void acquireWakeLockLocked() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            try {
                wakeLock.acquire();
            } catch (RuntimeException error) {
                runtime.log("WakeLock acquire failed", error);
            }
        }
    }

    private void releaseWakeLockLocked() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {}
        }
    }

    void notifyStateChanged() {
        if (onStateChanged != null && !closed && refreshPosted.compareAndSet(false, true)) {
            main.post(() -> {
                refreshPosted.set(false);
                if (!closed) onStateChanged.run();
            });
        }
    }

    private void maybeFinishShutdown() {
        if (!closed || lane.isShutdown()) return;
        synchronized (stateLock) {
            if (activeStream != null || drainingStream != null || parked != null) return;
            if (connectedOwner != null && !connectedOwner.close.terminal()) return;
            if (connectedOwner == null && connectedDevice != null) return;
            for (ActiveStream s : closing)
                if (!s.close.terminal()) return;
            if (barrier.pending()) return;
            lane.shutdown();
        }
    }

    @Override public void close() {
        // One caller owns shutdown admission, retirement scheduling and the
        // final executor check. maybeFinishShutdown also takes stateLock;
        // it cannot terminate the lane between isShutdown and execute here.
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            stopListening();
            resetAllStreams();
            // A late native receipt remains consumable even after plugin shutdown.
            // Terminal FAILED/UNSAFE owners remain quarantined, not retried.
            if (!lane.isShutdown()) lane.execute(this::maybeFinishShutdown);
            levels.clear();
            permissionDeniedOrAsked.clear();
        }
        main.removeCallbacksAndMessages(null);
    }
}
