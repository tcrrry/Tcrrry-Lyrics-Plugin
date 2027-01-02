package com.tcrrry.audioenhancer;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import com.tcrrry.audioenhancer.usb.UsbBroadcastHelper;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeRoutePolicy;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeRoutePolicy.Facts;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeRoutePolicy.Resolution;
import com.tcrrry.audioenhancer.usb.model.UsbVolumeRoutePolicy.RouteKind;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Bridges Android {@link AudioManager#STREAM_MUSIC} with {@link UsbVolume} for direct
 * bidirectional absolute volume linkage across USB, wired, and built-in speaker media routes.
 */
final class UsbMediaVolume implements UsbVolume.SystemVolume {
    private static final int MUSIC = AudioManager.STREAM_MUSIC;
    private final AudioManager audio;
    private final AudioAttributes media = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final AtomicBoolean linkEnabled = new AtomicBoolean(true);
    private final AtomicBoolean liveLinkConfigured = new AtomicBoolean(false);

    static final class Fingerprint {
        final UsbAudioDeviceController.Attachment owner;
        final boolean writableRoute;
        final int type, id;
        final long mediaEpoch;
        final String address;

        Fingerprint(
                UsbAudioDeviceController.Attachment owner,
                boolean writableRoute,
                AudioDeviceInfo port,
                long mediaEpoch) {
            this.owner = owner;
            this.writableRoute = writableRoute;
            this.mediaEpoch = mediaEpoch;
            this.type = port.getType();
            this.id = port.getId();
            this.address = Build.VERSION.SDK_INT >= 28 ? port.getAddress() : "";
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Fingerprint fp)) return false;
            return mediaEpoch == fp.mediaEpoch
                    && writableRoute == fp.writableRoute
                    && Objects.equals(owner, fp.owner)
                    && type == fp.type
                    && id == fp.id
                    && Objects.equals(address, fp.address);
        }

        @Override public int hashCode() {
            return Objects.hash(owner, writableRoute, type, id, address, mediaEpoch);
        }
    }

    private Fingerprint observedRoute;
    private final UsbAudioDeviceController physical;
    private final Supplier<UsbAudioDeviceController.Attachment> owner;

    UsbMediaVolume(
            AudioManager audio,
            UsbAudioDeviceController physical,
            Supplier<UsbAudioDeviceController.Attachment> owner) {
        this.audio = audio;
        this.physical = physical;
        this.owner = owner;
    }

    void configureLink(boolean enabled) {
        if (!liveLinkConfigured.get()) linkEnabled.set(enabled);
    }

    void markLiveLinkConfigured() {
        liveLinkConfigured.set(true);
    }

    void setLinkEnabled(boolean enabled) {
        liveLinkConfigured.set(true);
        linkEnabled.set(enabled);
    }

    boolean isLinkEnabled() {
        return linkEnabled.get();
    }

    static String localTarget(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
                return "扬声器";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return "有线耳机";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return "USB";
            default:
                return null;
        }
    }

    private static RouteKind routeKind(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
                return RouteKind.SPEAKER;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return RouteKind.WIRED;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return RouteKind.USB;
            default:
                return RouteKind.UNSUPPORTED;
        }
    }

    private static boolean isCompetingExternalSink(AudioDeviceInfo device) {
        if (device == null || !device.isSink()) return false;
        int type = device.getType();
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
                || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                || type == AudioDeviceInfo.TYPE_TELEPHONY
                || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                || UsbExclusiveOutput.SystemTrack.usb(device)) {
            return false;
        }
        return true;
    }

    private AudioDeviceInfo legacyMediaRoute() {
        AudioDeviceInfo[] outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs == null) return null;
        AudioDeviceInfo usb = null;
        AudioDeviceInfo wired = null;
        AudioDeviceInfo speaker = null;
        int card = -1;
        for (AudioDeviceInfo out : outputs) {
            if (out == null || !out.isSink()) continue;
            if (isCompetingExternalSink(out)) return null;
            if (UsbExclusiveOutput.SystemTrack.usb(out)) {
                String outAddr = Build.VERSION.SDK_INT >= 28 ? out.getAddress() : "";
                if (usb == null) {
                    usb = out;
                    card = UsbVolumeRoutePolicy.parseAlsaCard(outAddr);
                } else {
                    int nextCard = UsbVolumeRoutePolicy.parseAlsaCard(outAddr);
                    if (card >= 0 && nextCard != card) return null;
                    if (card < 0 && (!Objects.equals(outAddr, Build.VERSION.SDK_INT >= 28 ? usb.getAddress() : ""))) {
                        return null;
                    }
                }
            } else if (out.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || out.getType() == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                if (wired == null) wired = out;
            } else if (out.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    || out.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) {
                if (speaker == null) speaker = out;
            }
        }
        return usb != null ? usb : (wired != null ? wired : speaker);
    }

    private Fingerprint route() {
        boolean linked = linkEnabled.get();
        boolean apiSupported = Build.VERSION.SDK_INT >= 26;
        boolean audioAvailable = audio != null && !audio.isVolumeFixed() && audio.getMode() == AudioManager.MODE_NORMAL;
        if (!linked || !apiSupported || !audioAvailable) return null;
        long epoch = physical.mediaVolumeEpoch();
        UsbAudioDeviceController.Attachment direct = owner.get();
        boolean ownerActive = direct != null && physical.sameVolumeOwner(direct);
        if (!ownerActive) return null;

        int routeCount;
        AudioDeviceInfo device;
        if (Build.VERSION.SDK_INT >= 33) {
            List<AudioDeviceInfo> devices = audio.getAudioDevicesForAttributes(media);
            if (devices == null) return null;
            routeCount = devices.size();
            device = routeCount == 1 ? devices.get(0) : null;
        } else {
            device = legacyMediaRoute();
            routeCount = device != null ? 1 : 0;
        }

        RouteKind kind = device == null ? RouteKind.NONE : routeKind(device.getType());
        String address = (device != null && Build.VERSION.SDK_INT >= 28) ? device.getAddress() : "";
        boolean sinkAndValid = device != null && device.isSink() && device.getId() > 0;
        UsbAudioDeviceController.Attachment exactUsb = null;
        int alsaCard = -1;
        Boolean kernelBusMatches = null;
        boolean soleUsbAndUniqueCard = false;
        if (routeCount == 1 && sinkAndValid && kind == RouteKind.USB) {
            exactUsb = Build.VERSION.SDK_INT >= 28 ? physical.captureSystemAttachment(device) : null;
            if (exactUsb == null) {
                alsaCard = UsbVolumeRoutePolicy.parseAlsaCard(address);
                if (alsaCard >= 0) {
                    kernelBusMatches = UsbBroadcastHelper.probeAlsaUsbBusMatch(alsaCard, direct.path);
                }
                if (kernelBusMatches == null) {
                    soleUsbAndUniqueCard = physical.matchesSoleAlsaVolumePort(direct, device, alsaCard);
                }
            }
        }

        Resolution resolution = UsbVolumeRoutePolicy.resolve(new Facts(
                linked,
                apiSupported,
                audioAvailable,
                ownerActive,
                routeCount,
                kind,
                sinkAndValid,
                exactUsb != null && direct.equals(exactUsb),
                exactUsb != null && !direct.equals(exactUsb),
                alsaCard,
                kernelBusMatches,
                soleUsbAndUniqueCard,
                soleUsbAndUniqueCard));
        if (!resolution.linksToSystem()) return null;
        return epoch == physical.mediaVolumeEpoch()
                ? new Fingerprint(direct, resolution.isWritableSystemRoute(), device, epoch)
                : null;
    }

    @Override public synchronized UsbVolume.Reading read() {
        observedRoute = null;
        if (!linkEnabled.get()) {
            return UsbVolume.Reading.independent();
        }
        if (audio == null) {
            return null;
        }
        Fingerprint before = route();
        int value = audio.getStreamVolume(MUSIC);
        boolean muted = audio.isStreamMute(MUSIC);
        int min = Build.VERSION.SDK_INT >= 28 ? audio.getStreamMinVolume(MUSIC) : 0;
        int max = audio.getStreamMaxVolume(MUSIC);
        if (before != null && before.equals(route())) observedRoute = before;
        return new UsbVolume.Reading(
                observedRoute,
                observedRoute == null ? null : localTarget(observedRoute.type),
                min,
                max,
                value,
                muted,
                writable(observedRoute));
    }

    private boolean writable(Fingerprint route) {
        return route != null && route.writableRoute && physical.writableVolumeOwner(route.owner);
    }

    @Override public synchronized void write(int index, BooleanSupplier current) {
        throw new IllegalStateException("Expected route fingerprint required");
    }

    @Override public synchronized void write(int index, UsbVolume.Reading expected, BooleanSupplier current) {
        Fingerprint now = route();
        if (!linkEnabled.get() || expected == null || !expected.writable || !writable(now)
                || !Objects.equals(expected.route, now) || !current.getAsBoolean()) {
            throw new IllegalStateException("媒体路由已变化");
        }
        audio.setStreamVolume(MUSIC, index, 0);
        if (index > 0 && audio.isStreamMute(MUSIC)) {
            audio.adjustStreamVolume(MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        }
    }
}
