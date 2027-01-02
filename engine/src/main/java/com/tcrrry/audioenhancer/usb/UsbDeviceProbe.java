package com.tcrrry.audioenhancer.usb;

import android.app.Application;
import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import com.tcrrry.audioenhancer.usb.model.UsbAttachmentPortStateMachine.Port;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Stateless Android {@link UsbManager}, {@link AudioManager}, and {@link AudioTrack} probe helpers
 * extracted from legacy USB controller classes to keep hardware queries isolated in {@code usb}.
 */
public final class UsbDeviceProbe {
    private UsbDeviceProbe() {}

    public static boolean isUsbAudioSink(AudioDeviceInfo device) {
        if (device == null) return false;
        int type = device.getType();
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    public static String portAddress(AudioDeviceInfo port) {
        return Build.VERSION.SDK_INT >= 28 && port != null ? Api28.address(port) : null;
    }

    public static Port portFact(AudioDeviceInfo port) {
        boolean usb = isUsbAudioSink(port) && port.isSink();
        return new Port(port.getId(), usb, usb ? portAddress(port) : null);
    }

    public static List<Port> portFacts(AudioDeviceInfo[] outputs) {
        if (outputs == null) return null;
        var facts = new ArrayList<Port>(outputs.length);
        for (AudioDeviceInfo output : outputs) {
            if (output != null) facts.add(portFact(output));
        }
        return facts;
    }

    public static boolean matchesPort(UsbDevice device, AudioDeviceInfo port) {
        return portFact(port).matches(device.getDeviceName());
    }

    public static AudioDeviceInfo[] outputPorts(Application app) {
        if (app == null) return null;
        try {
            AudioManager manager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            return manager == null ? null : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public static boolean isPortAbsent(Application app, int portId) {
        AudioDeviceInfo[] outputs = outputPorts(app);
        if (outputs == null) return false;
        for (AudioDeviceInfo output : outputs) {
            if (output != null && output.getId() == portId) return false;
        }
        return true;
    }

    public static Port findUniqueMatchingPort(Application app, int portId, String expectedPath) {
        AudioDeviceInfo[] outputs = outputPorts(app);
        if (outputs == null) return null;
        Port matched = null;
        for (AudioDeviceInfo output : outputs) {
            if (output == null || output.getId() != portId) continue;
            if (matched != null) return null;
            matched = portFact(output);
            if (!matched.matches(expectedPath)) return null;
        }
        return matched;
    }

    public static boolean hasAnyUsbAudioDevice(UsbManager usbManager) {
        if (usbManager == null) return false;
        try {
            for (UsbDevice dev : usbManager.getDeviceList().values()) {
                if (UsbDacVolumeCoordinator.isUsbAudioDevice(dev)) return true;
            }
        } catch (RuntimeException unavailable) {
            return true;
        }
        return false;
    }

    public static UsbDevice findExactDevice(UsbManager usbManager, UsbDevice target) {
        if (target == null || usbManager == null) return null;
        String path = target.getDeviceName();
        if (path == null || path.isEmpty()) return null;
        UsbDevice found = null;
        try {
            Map<String, UsbDevice> listed = usbManager.getDeviceList();
            if (listed == null) return null;
            for (UsbDevice d : listed.values()) {
                if (!UsbDacVolumeCoordinator.isUsbAudioDevice(d)) continue;
                if (d.getDeviceId() == target.getDeviceId() || path.equals(d.getDeviceName())) {
                    if (d.getDeviceId() != target.getDeviceId() || !path.equals(d.getDeviceName())
                            || found != null) return null;
                    found = d;
                }
            }
        } catch (RuntimeException unavailable) {
            return null;
        }
        return found;
    }

    public static boolean isDeviceAbsent(UsbManager usbManager, int id, String path) {
        if (usbManager == null) return false;
        try {
            Map<String, UsbDevice> map = usbManager.getDeviceList();
            if (map == null) return false;
            for (UsbDevice device : map.values()) {
                if (device.getDeviceId() == id || Objects.equals(device.getDeviceName(), path)) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static UsbDevice findUniqueUsbDeviceForPort(
            Application app,
            UsbManager usbManager,
            AudioDeviceInfo port,
            Predicate<AudioDeviceInfo[]> reconcile) {
        if (Build.VERSION.SDK_INT < 28 || port == null || !isUsbAudioSink(port)) return null;
        UsbDevice found = null;
        try {
            AudioDeviceInfo[] outputs = outputPorts(app);
            if (outputs == null || !reconcile.test(outputs)) return null;
            boolean visible = false;
            for (AudioDeviceInfo output : outputs) {
                if (output == null || output.getId() != port.getId()) continue;
                if (visible || !isUsbAudioSink(output)
                        || !Objects.equals(portAddress(output), portAddress(port))) return null;
                visible = true;
            }
            if (!visible) return null;
            Map<String, UsbDevice> listed = usbManager.getDeviceList();
            if (listed == null) return null;
            for (UsbDevice d : listed.values()) {
                if (!UsbDacVolumeCoordinator.isUsbAudioDevice(d) || !matchesPort(d, port)) continue;
                if (found != null) return null;
                found = d;
            }
        } catch (RuntimeException unavailable) {
            return null;
        }
        return found;
    }

    public static List<AudioDeviceInfo> actualTrackRoutes(AudioTrack track) {
        if (Build.VERSION.SDK_INT >= 36) return Api36.routes(track);
        AudioDeviceInfo actual = track.getRoutedDevice();
        return actual == null ? List.of() : List.of(actual);
    }

    public static void copyArrayToBuffer(Object array, int offset, int bytes, int width, ByteBuffer dst) {
        if (width == 1) dst.put((byte[]) array, offset, bytes);
        else if (width == 2) {
            short[] s = (short[]) array;
            for (int i = 0; i < bytes / 2; i++) dst.putShort(s[offset + i]);
        } else {
            float[] f = (float[]) array;
            for (int i = 0; i < bytes / 4; i++) dst.putFloat(f[offset + i]);
        }
        dst.flip();
    }

    public static ByteBuffer copyPcmBytes(ByteBuffer src, ByteBuffer dst, int bytes) {
        int pos = src.position();
        if (src.hasArray()) dst.put(src.array(), src.arrayOffset() + pos, bytes);
        else for (int i = 0; i < bytes; i++) dst.put(src.get(pos + i));
        dst.flip();
        return dst;
    }

    private static final class Api28 {
        static String address(AudioDeviceInfo port) { return port.getAddress(); }
    }

    private static final class Api36 {
        static List<AudioDeviceInfo> routes(AudioTrack track) { return track.getRoutedDevices(); }
    }
}
