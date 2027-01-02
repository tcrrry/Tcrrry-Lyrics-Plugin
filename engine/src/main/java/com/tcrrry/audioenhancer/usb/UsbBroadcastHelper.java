package com.tcrrry.audioenhancer.usb;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.PowerManager;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeRoutePolicy;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Android broadcast registration split and optional kernel ALSA-to-USB bus verification helper.
 *
 * <p>On Android 13/14+ (API 33+), system broadcasts such as {@code VOLUME_CHANGED_ACTION} originate
 * from {@code system_server} and require {@link Context#RECEIVER_EXPORTED}, whereas the plugin's
 * own explicit-package {@code USB_PERMISSION} PendingIntent stays {@link Context#RECEIVER_NOT_EXPORTED}.
 */
public final class UsbBroadcastHelper {
    private UsbBroadcastHelper() {}

    public static void registerReceivers(
            Application app,
            BroadcastReceiver permissionReceiver,
            BroadcastReceiver systemReceiver,
            String permissionAction,
            String volumeChangedAction,
            String muteChangedAction,
            String routeChangedAction) {
        IntentFilter permFilter = new IntentFilter();
        permFilter.addAction(permissionAction);

        IntentFilter sysFilter = new IntentFilter();
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        sysFilter.addAction(Intent.ACTION_SCREEN_OFF);
        sysFilter.addAction(Intent.ACTION_SCREEN_ON);
        sysFilter.addAction(volumeChangedAction);
        sysFilter.addAction(muteChangedAction);
        sysFilter.addAction(routeChangedAction);

        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(permissionReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED);
                app.registerReceiver(systemReceiver, sysFilter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(permissionReceiver, permFilter);
                app.registerReceiver(systemReceiver, sysFilter);
            }
        } catch (RuntimeException | LinkageError error) {
            unregisterReceivers(app, permissionReceiver, systemReceiver);
            throw error;
        }
    }

    public static void unregisterReceivers(
            Application app,
            BroadcastReceiver permissionReceiver,
            BroadcastReceiver systemReceiver) {
        try { app.unregisterReceiver(systemReceiver); }
        catch (RuntimeException | LinkageError ignored) {}
        try { app.unregisterReceiver(permissionReceiver); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    public static PowerManager.WakeLock createPartialWakeLock(
            Application app, BiConsumer<String, Throwable> logError) {
        if (app == null || app.checkSelfPermission(Manifest.permission.WAKE_LOCK)
                != PackageManager.PERMISSION_GRANTED) return null;
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return null;
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audioenhancer:usb_exclusive");
            wl.setReferenceCounted(false);
            return wl;
        } catch (RuntimeException error) {
            if (logError != null) logError.accept("WakeLock creation failed", error);
            return null;
        }
    }

    /** Returns {@code [visible, screenOff]} from current process importance and PowerManager. */
    public static boolean[] queryInitialVisibility(Application app) {
        try {
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            boolean visible = info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
            PowerManager power = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            boolean screenOff = power != null && !power.isInteractive();
            return new boolean[] {visible, screenOff};
        } catch (RuntimeException | LinkageError ignored) {
            return new boolean[] {false, false};
        }
    }

    public static boolean requestUsbPermission(
            Application app,
            UsbManager usbManager,
            String permissionAction,
            UsbDevice dev,
            BiConsumer<String, Throwable> logError) {
        try {
            Intent permIntent = new Intent(permissionAction).setPackage(app.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, 0, permIntent, flags);
            usbManager.requestPermission(dev, pi);
            return true;
        } catch (RuntimeException error) {
            if (logError != null) logError.accept("UsbManager.requestPermission failed", error);
            return false;
        }
    }

    /**
     * Reads {@code /proc/asound/card<N>/usbbus} when permitted by SELinux and compares it against
     * {@code directDevicePath}. Returns {@code null} when unreadable (standard non-root Android).
     * Uses API-1 {@link FileInputStream} so Android 8–15 (API 26–35) never fails with
     * {@code NoSuchMethodError} on Java 11+ {@code Path.of}/{@code Files.readString}.
     */
    public static Boolean probeAlsaUsbBusMatch(int alsaCard, String directDevicePath) {
        return probeAlsaUsbBusMatch(alsaCard, directDevicePath, "/proc/asound/card" + alsaCard + "/usbbus");
    }

    public static Boolean probeAlsaUsbBusMatch(int alsaCard, String directDevicePath, String procPath) {
        if (alsaCard < 0 || directDevicePath == null || directDevicePath.isEmpty()
                || procPath == null || procPath.isEmpty()) return null;
        File file = new File(procPath);
        if (!file.canRead()) return null;
        byte[] buf = new byte[64];
        int total = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while (total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0) {
                total += n;
            }
        } catch (IOException | RuntimeException | LinkageError ignored) {
            return null;
        }
        String content = new String(buf, 0, total, StandardCharsets.US_ASCII);
        return UsbVolumeRoutePolicy.kernelUsbBusMatchesPath(content, directDevicePath);
    }

    /**
     * Checks whether an ALSA USB output port ({@code card=X;device=Y;}) is uniquely backed by the
     * sole connected USB audio device matching {@code directDeviceId} / {@code directPath}.
     */
    public static boolean matchesSoleAlsaPort(
            Application app,
            UsbManager usbManager,
            int directDeviceId,
            String directPath,
            AudioDeviceInfo port,
            int alsaCard) {
        if (Build.VERSION.SDK_INT < 26 || app == null || usbManager == null
                || port == null || directPath == null) return false;
        String targetAddr = Build.VERSION.SDK_INT >= 28 ? port.getAddress() : "";
        if (alsaCard < 0 && targetAddr != null && !targetAddr.isEmpty()) return false;
        try {
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            AudioDeviceInfo[] outputs = manager == null ? null : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (outputs == null) return false;
            boolean portVisible = false;
            for (AudioDeviceInfo out : outputs) {
                if (out == null || !out.isSink() || !isUsbAudioSinkType(out.getType())) continue;
                String outAddr = Build.VERSION.SDK_INT >= 28 ? out.getAddress() : "";
                if (alsaCard >= 0) {
                    if (UsbVolumeRoutePolicy.parseAlsaCard(outAddr) != alsaCard) return false;
                } else if (outAddr != null && !outAddr.isEmpty()) {
                    return false;
                }
                if (out.getId() == port.getId() && Objects.equals(outAddr, targetAddr)) portVisible = true;
            }
            if (!portVisible) return false;
            Map<String, UsbDevice> listed = usbManager.getDeviceList();
            if (listed == null) return false;
            UsbDevice sole = null;
            for (UsbDevice d : listed.values()) {
                if (!UsbDacVolumeCoordinator.isUsbAudioDevice(d)) continue;
                if (sole != null) return false;
                sole = d;
            }
            return sole != null && sole.getDeviceId() == directDeviceId && directPath.equals(sole.getDeviceName());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean isUsbAudioSinkType(int type) {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }
}
