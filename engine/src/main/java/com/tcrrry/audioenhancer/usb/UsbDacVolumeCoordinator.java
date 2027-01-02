package com.tcrrry.audioenhancer.usb;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import com.tcrrry.audioenhancer.usb.UsbDacVolumeStore.LoadResult;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.CommitSource;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.DacIdentity;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RestoreDecision;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.CommitPlan;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeSafetyStateMachine.Level;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Thread-safe adapter bridging Android {@link UsbDevice} identification,
 * {@link UsbDacVolumeSyncStateMachine}, and {@link UsbDacVolumeStore}.
 */
public final class UsbDacVolumeCoordinator {
    private final Object lock = new Object();
    private final UsbDacVolumeSyncStateMachine sync = new UsbDacVolumeSyncStateMachine();
    private final UsbDacVolumeStore store;
    private final LongSupplier clockMs;
    private boolean rememberEnabled;
    private boolean capAt60Percent;
    private boolean livePolicy;
    private volatile long epoch;

    public long epoch() { return epoch; }

    // A delayed open may carry an older configuration snapshot. Once a live
    // policy is supplied, only that controller can change it.
    public void configureStream(boolean remember, boolean cap) {
        synchronized (lock) {
            if (!livePolicy) applyPolicy(remember, cap);
        }
    }

    private void applyPolicy(boolean remember, boolean cap) {
        if (rememberEnabled != remember) epoch++;
        rememberEnabled = remember;
        capAt60Percent = cap;
    }

    public UsbDacVolumeCoordinator(File dataDirectory, boolean rememberEnabled, boolean capAt60Percent) {
        this(dataDirectory, rememberEnabled, capAt60Percent, System::currentTimeMillis);
    }

    public UsbDacVolumeCoordinator(
            File dataDirectory, boolean rememberEnabled, boolean capAt60Percent, LongSupplier clockMs) {
        this.store = new UsbDacVolumeStore(dataDirectory);
        this.clockMs = clockMs;
        this.rememberEnabled = rememberEnabled;
        this.capAt60Percent = capAt60Percent;
        LoadResult initial = this.store.loadResult();
        this.sync.onDiskLoaded(initial.status(), initial.entries());
    }

    private boolean ensureDiskSyncedLocked() {
        if (sync.diskSynced()) {
            return true;
        }
        LoadResult loaded = store.loadResult();
        return sync.onDiskLoaded(loaded.status(), loaded.entries());
    }

    private void tryFlushTombstonesLocked() {
        Map<String, RememberedVolume> flush = sync.stageTombstoneFlush();
        if (flush == null) {
            return;
        }
        try {
            store.save(flush);
            sync.onSaveSucceeded(flush);
        } catch (IOException | RuntimeException ignored) {
            // Storage still unwritable; tombstones stay active for the next writable attempt.
        }
    }

    public void updatePolicy(boolean rememberEnabled, boolean capAt60Percent) {
        synchronized (lock) {
            livePolicy = true;
            applyPolicy(rememberEnabled, capAt60Percent);
        }
    }

    public RestoreDecision resolveInitialLevel(
            DacIdentity identity, int currentMax, boolean routeAndMuteKnown, boolean userOrSystemMuted) {
        synchronized (lock) {
            if (ensureDiskSyncedLocked() && sync.hasPendingTombstones()) {
                tryFlushTombstonesLocked();
            }
            return sync.resolveInitialLevel(
                    identity, currentMax, routeAndMuteKnown, userOrSystemMuted, rememberEnabled, capAt60Percent);
        }
    }

    public boolean recordLiveCommit(
            DacIdentity identity,
            boolean verifiedOwner,
            Level prior,
            Level next,
            Level gesture,
            int requested,
            boolean raw,
            Object stepToken,
            long commandEpoch,
            float appliedGain,
            Consumer<Throwable> onError) {
        if (identity == null || !verifiedOwner || prior == null || next == null
                || prior.token() == null || prior.token() != next.token()) {
            return false;
        }
        boolean gainMatches = next.muted()
                ? (next.value() == 0 && appliedGain == 0f)
                : (next.value() > 0 && appliedGain > 0f);
        if (!gainMatches) {
            return false;
        }
        if (gesture != null && gesture.token() == prior.token() && gesture.max() == prior.max()
                && next.max() == gesture.max() && requested >= 0 && requested <= gesture.max()
                && next.value() == requested) {
            return recordCommittedVolume(
                    identity, CommitSource.EXPLICIT_SLIDER, commandEpoch, next.value(), next.max(), next.muted(), onError);
        }
        int stepDelta = Math.abs(next.value() - prior.value());
        if (gesture == null && raw && stepToken == prior.token()
                && next.max() == prior.max()
                && stepDelta >= 1) {
            return recordCommittedVolume(
                    identity, CommitSource.CONFIRMED_USER_STEP, commandEpoch, next.value(), next.max(), next.muted(), onError);
        }
        return false;
    }

    public boolean recordCommittedVolume(
            DacIdentity identity,
            CommitSource source,
            long commandEpoch,
            int value,
            int max,
            boolean muted,
            Consumer<Throwable> onError) {
        synchronized (lock) {
            if (!rememberEnabled || identity == null || commandEpoch != epoch) {
                return false;
            }
            long nowMs = clockMs.getAsLong();
            CommitPlan plan = sync.stageCommit(identity, source, true, true, value, max, muted, nowMs);
            if (plan.needsDiskReload()) {
                if (!ensureDiskSyncedLocked()) {
                    sync.onSaveFailed(identity, value, max, muted);
                    if (onError != null) {
                        onError.accept(new IOException("Existing USB DAC volume store is unreadable; refusing overwrite"));
                    }
                    return false;
                }
                plan = sync.stageCommit(identity, source, true, true, value, max, muted, nowMs);
            }
            if (plan.refused() || plan.snapshotToSave() == null) {
                return false;
            }
            try {
                store.save(plan.snapshotToSave());
                sync.onSaveSucceeded(plan.snapshotToSave());
                return true;
            } catch (IOException | RuntimeException error) {
                if (onError != null) {
                    onError.accept(error);
                }
                boolean allowPurgeSoleEntry = sync.onSaveFailed(identity, value, max, muted);
                if (allowPurgeSoleEntry && store.deleteMainFileQuietly()) {
                    // Only purge the file when this DAC was the sole persisted entry;
                    // never delete other DACs' valid records.
                    sync.onWholeFilePurged();
                } else {
                    LoadResult actual = store.loadResult();
                    if (actual.status() == LoadStatus.FAILED) {
                        sync.onDiskReadFailed();
                    } else {
                        sync.onDiskLoaded(actual.status(), actual.entries());
                    }
                }
                return false;
            }
        }
    }

    public int rememberedCount() {
        synchronized (lock) {
            ensureDiskSyncedLocked();
            return sync.rememberedCount();
        }
    }

    public int clearAll(Consumer<Throwable> onError) {
        synchronized (lock) {
            try {
                int diskCleared = store.clear();
                epoch++; // Queued gestures may still affect playback, but cannot recreate cleared entries.
                int inMemory = sync.onClearSucceeded();
                return Math.max(inMemory, diskCleared);
            } catch (IOException | RuntimeException error) {
                if (onError != null) {
                    onError.accept(error);
                }
                // Resync in-memory state with disk so UI count and retry button stay accurate.
                LoadResult actual = store.loadResult();
                if (actual.status() == LoadStatus.FAILED) {
                    sync.onDiskReadFailed();
                } else {
                    sync.onDiskLoaded(actual.status(), actual.entries());
                }
                return -1;
            }
        }
    }

    public static DacIdentity identify(UsbDevice device) {
        if (device == null) {
            return null;
        }
        int vid = 0;
        int pid = 0;
        try {
            vid = device.getVendorId();
            pid = device.getProductId();
        } catch (RuntimeException ignored) {
            return null;
        }
        String serial = null;
        try {
            serial = device.getSerialNumber();
        } catch (RuntimeException ignored) {
            // A denied serial query cannot prove this is the serial-less model.
            return null;
        }
        boolean hasSerial = UsbDacVolumeMemoryStateMachine.hasValidSerial(serial);
        String manufacturer = null;
        try {
            manufacturer = device.getManufacturerName();
        } catch (RuntimeException ignored) {
            if (!hasSerial) {
                return null;
            }
        }
        String product = null;
        try {
            product = device.getProductName();
        } catch (RuntimeException ignored) {
            if (!hasSerial) {
                return null;
            }
        }
        return DacIdentity.of(vid, pid, serial, manufacturer, product);
    }

    public static boolean isUsbAudioDevice(UsbDevice device) {
        if (device == null) {
            return false;
        }
        int count = device.getInterfaceCount();
        for (int i = 0; i < count; i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null
                    && intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO
                    && intf.getInterfaceSubclass() == 2) {
                for (int j = 0; j < intf.getEndpointCount(); j++) {
                    UsbEndpoint endpoint = intf.getEndpoint(j);
                    if (endpoint != null && endpoint.getDirection() == UsbConstants.USB_DIR_OUT
                            && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static String deviceDisplayName(UsbDevice device) {
        if (device == null) {
            return "USB DAC";
        }
        String product = device.getProductName();
        String mfg = device.getManufacturerName();
        if (product != null && !product.trim().isEmpty()) {
            return product.trim();
        }
        if (mfg != null && !mfg.trim().isEmpty()) {
            return mfg.trim();
        }
        return String.format(Locale.ROOT, "USB DAC (%04X:%04X)", device.getVendorId(), device.getProductId());
    }
}
