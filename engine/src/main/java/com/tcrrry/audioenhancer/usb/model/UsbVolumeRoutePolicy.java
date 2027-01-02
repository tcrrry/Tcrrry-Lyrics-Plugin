package com.tcrrry.audioenhancer.usb.model;

/**
 * Pure JVM policy resolving Android system media-volume route correlation for USB exclusive output.
 *
 * <p>When {@code systemLinkEnabled} is active, any valid local Android media sink ({@code USB},
 * {@code WIRED}, or {@code SPEAKER} when user-space {@code libusb} detaches the kernel USB audio
 * driver) links bidirectionally and absolutely with {@code AudioManager.STREAM_MUSIC}, matching
 * v1.5.5 behavior while still rejecting competing external Bluetooth/remote sinks or a proven
 * different USB DAC in multi-DAC setups. Zero Android/IO/reflection imports.
 */
public final class UsbVolumeRoutePolicy {
    private UsbVolumeRoutePolicy() {}

    public enum RouteKind {
        NONE,
        SPEAKER,
        WIRED,
        USB,
        UNSUPPORTED
    }

    public enum Resolution {
        INDEPENDENT,
        REJECT,
        LOCAL_ABSOLUTE,
        EXACT_USB,
        KERNEL_VERIFIED_USB,
        SOLE_ALSA_USB;

        public boolean linksToSystem() {
            return this == LOCAL_ABSOLUTE || matchesDirectUsb();
        }

        public boolean isWritableSystemRoute() {
            return linksToSystem();
        }

        public boolean matchesDirectUsb() {
            return this == EXACT_USB || this == KERNEL_VERIFIED_USB || this == SOLE_ALSA_USB;
        }
    }

    public record Facts(
            boolean systemLinkEnabled,
            boolean apiSupported,
            boolean audioAvailable,
            boolean directOwnerActive,
            int activeRouteCount,
            RouteKind routeKind,
            boolean sinkAndValidId,
            boolean exactUsbMatchesDirect,
            boolean exactUsbMatchesOther,
            int alsaCard,
            Boolean kernelBusMatches,
            boolean soleUsbIsDirect,
            boolean portVisibleAndUniqueAlsaCard) {}

    /**
     * Parses the ALSA sound card index from an Android USB {@code AudioDeviceInfo} address such as
     * {@code card=1;device=0;} or {@code card=2;device=0}. Returns {@code -1} for non-ALSA strings
     * (including {@code /dev/bus/usb/...} paths, blank strings, or malformed values).
     */
    public static int parseAlsaCard(String address) {
        if (address == null || address.isEmpty() || address.startsWith("/dev/")) {
            return -1;
        }
        int card = -1;
        boolean hasDevice = false;
        int start = 0;
        int len = address.length();
        while (start < len) {
            int semi = address.indexOf(';', start);
            int end = semi < 0 ? len : semi;
            if (end > start) {
                int eq = address.indexOf('=', start);
                if (eq <= start || eq >= end - 1) {
                    return -1;
                }
                String key = address.substring(start, eq).trim();
                int parsed = parseNonNegativeInt(address, eq + 1, end);
                if (parsed < 0) {
                    return -1;
                }
                if ("card".equals(key)) {
                    if (card >= 0) return -1;
                    card = parsed;
                } else if ("device".equals(key)) {
                    if (hasDevice) return -1;
                    hasDevice = true;
                } else {
                    return -1;
                }
            }
            if (semi < 0) break;
            start = semi + 1;
        }
        return card >= 0 && hasDevice ? card : -1;
    }

    private static int parseNonNegativeInt(String s, int from, int to) {
        while (from < to && s.charAt(from) <= ' ') from++;
        while (to > from && s.charAt(to - 1) <= ' ') to--;
        if (from >= to || to - from > 6) return -1;
        int val = 0;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = val * 10 + (c - '0');
        }
        return val;
    }

    /**
     * Verifies whether a kernel {@code /proc/asound/cardX/usbbus} line (e.g. {@code "001/002"})
     * matches the {@code UsbDevice.getDeviceName()} node (e.g. {@code "/dev/bus/usb/001/002"}).
     */
    public static boolean kernelUsbBusMatchesPath(String procUsbbusContent, String directDevicePath) {
        if (procUsbbusContent == null || directDevicePath == null) return false;
        String trimmed = procUsbbusContent.trim();
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash >= trimmed.length() - 1 || trimmed.indexOf('/', slash + 1) >= 0) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (i == slash) continue;
            char c = trimmed.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return directDevicePath.equals("/dev/bus/usb/" + trimmed);
    }

    /**
     * Unrelated Android system media-route changes must not invalidate an already established
     * independent USB volume baseline (physical DAC replugs still rotate the USB lease).
     */
    public static boolean shouldInvalidateOnMediaEpochChange(boolean previousWasIndependent) {
        return !previousWasIndependent;
    }

    /**
     * Pure level-triggered policy deciding whether a volume observation represents a route or
     * linkage-mode boundary that must rotate the gesture token.
     */
    public static boolean shouldResetRoute(
            boolean mediaRouteInvalidated,
            boolean currentUsable,
            boolean previousUsable,
            boolean sameRoute,
            boolean currentIndependent,
            boolean previousIndependent) {
        if (currentIndependent && previousIndependent) {
            return false;
        }
        if (currentIndependent != previousIndependent) {
            return true;
        }
        return mediaRouteInvalidated || (!sameRoute && (currentUsable || previousUsable));
    }

    /** Pure level-triggered resolution of media-volume linkage authority. */
    public static Resolution resolve(Facts facts) {
        if (facts == null) return Resolution.REJECT;
        if (!facts.systemLinkEnabled()) return Resolution.INDEPENDENT;
        if (!facts.apiSupported() || !facts.audioAvailable() || !facts.directOwnerActive()) {
            return Resolution.REJECT;
        }
        if (facts.activeRouteCount() != 1 || !facts.sinkAndValidId() || facts.routeKind() == null) {
            return Resolution.REJECT;
        }
        if (facts.routeKind() == RouteKind.SPEAKER || facts.routeKind() == RouteKind.WIRED) {
            return Resolution.LOCAL_ABSOLUTE;
        }
        if (facts.routeKind() != RouteKind.USB) {
            return Resolution.REJECT;
        }
        if (facts.exactUsbMatchesDirect()) {
            return Resolution.EXACT_USB;
        }
        if (facts.exactUsbMatchesOther()) {
            return Resolution.REJECT;
        }
        if (facts.kernelBusMatches() != null) {
            return facts.kernelBusMatches() ? Resolution.KERNEL_VERIFIED_USB : Resolution.REJECT;
        }
        if (facts.soleUsbIsDirect() && facts.portVisibleAndUniqueAlsaCard()) {
            return Resolution.SOLE_ALSA_USB;
        }
        return Resolution.REJECT;
    }
}
