package com.tcrrry.audioenhancer.usb.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure JVM hardware-identity and per-DAC volume memory state machine.
 *
 * <p>Enforces unseen-DAC 1/max startup safety, optional 60% auto-restore ceiling,
 * downward-floor cross-scale mapping, strict anti-pollution commit filtering,
 * and bounded LRU retention without any Android, I/O, or reflection dependencies.
 */
public final class UsbDacVolumeMemoryStateMachine {
    public static final int MAX_REMEMBERED_DACS = 32;
    public static final int MIN_SCALE_MAX = 5;
    public static final int CAP_PERCENT = 60;

    public enum CommitSource {
        EXPLICIT_SLIDER,
        CONFIRMED_USER_STEP,
        EXPLICIT_TAIL_MUTE,
        AUTOMATIC_OR_SYSTEM
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    public record DacIdentity(
            String storageKey,
            int vendorId,
            int productId,
            String serialNumber,
            String manufacturerName,
            String productName,
            String displayName) {

        public static DacIdentity of(
                int vendorId,
                int productId,
                String serialNumber,
                String manufacturerName,
                String productName) {
            if (vendorId <= 0 || vendorId > 0xffff || productId < 0 || productId > 0xffff) {
                return null;
            }
            int vid = vendorId;
            int pid = productId;
            String validSerial = sanitizeSerial(serialNumber);
            String validMfg = sanitizeDescriptorToken(manufacturerName);
            String validProd = sanitizeDescriptorToken(productName);
            if (validSerial == null && (validMfg == null || validProd == null)) {
                // Without a verified serial, both manufacturer and product descriptors are
                // required to distinguish models sharing a generic USB bridge VID/PID.
                return null;
            }
            String key = validSerial != null
                    ? String.format(Locale.ROOT, "sn:%04x:%04x:%s", vid, pid, validSerial)
                    : String.format(
                            Locale.ROOT,
                            "id2:%04x:%04x:%s:%s",
                            vid,
                            pid,
                            encodeLosslessToken(validMfg),
                            encodeLosslessToken(validProd));
            String display = buildDisplayName(vid, pid, manufacturerName, productName);
            return new DacIdentity(
                    key,
                    vid,
                    pid,
                    validSerial,
                    validMfg != null ? validMfg : trimOrEmpty(manufacturerName),
                    validProd != null ? validProd : trimOrEmpty(productName),
                    display);
        }

        /**
         * Monotonically refines a live connection's persistence identity when previously
         * unreadable serial or descriptor fields become available, without ever downgrading
         * a valid identity during transient descriptor read glitches.
         */
        public static DacIdentity refine(DacIdentity current, DacIdentity observed) {
            if (observed == null) {
                return current;
            }
            if (current == null) {
                return observed;
            }
            if (current.vendorId != observed.vendorId || current.productId != observed.productId) {
                return current;
            }
            // Upgrade serial-less fallback -> verified serial on the same physical attachment.
            if (current.serialNumber == null && observed.serialNumber != null) {
                return observed;
            }
            // Never downgrade a verified serial or drop non-empty descriptor fields.
            if (current.serialNumber != null) {
                return current;
            }
            boolean fillsMfg = current.manufacturerName.isEmpty() && !observed.manufacturerName.isEmpty();
            boolean fillsProd = current.productName.isEmpty() && !observed.productName.isEmpty();
            boolean dropsMfg = !current.manufacturerName.isEmpty() && observed.manufacturerName.isEmpty();
            boolean dropsProd = !current.productName.isEmpty() && observed.productName.isEmpty();
            if ((fillsMfg || fillsProd) && !dropsMfg && !dropsProd) {
                return observed;
            }
            return current;
        }
    }

    public record RememberedVolume(
            int value,
            int max,
            boolean muted,
            long updatedAtMs,
            String displayName) {

        public RememberedVolume {
            if (max < MIN_SCALE_MAX) {
                throw new IllegalArgumentException("max must be >= " + MIN_SCALE_MAX + ", got " + max);
            }
            if (value < 0 || value > max) {
                throw new IllegalArgumentException("value out of range: " + value + "/" + max);
            }
            if (muted != (value == 0)) {
                throw new IllegalArgumentException("muted must equal (value == 0)");
            }
            displayName = trimOrEmpty(displayName);
        }

        public static RememberedVolume ofOrNull(
                int value, int max, boolean muted, long updatedAtMs, String displayName) {
            if (max < MIN_SCALE_MAX || value < 0 || value > max || muted != (value == 0)) {
                return null;
            }
            return new RememberedVolume(value, max, muted, updatedAtMs, displayName);
        }
    }

    public record RestoreDecision(
            int level,
            int max,
            boolean pendingFirstProof,
            boolean restoredFromMemory,
            boolean restoredMuted,
            boolean capped) {}

    private final LinkedHashMap<String, RememberedVolume> entries = new LinkedHashMap<>();

    public static RestoreDecision unseenDecision(
            int currentMax, boolean routeAndMuteKnown, boolean userOrSystemMuted) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        if (userOrSystemMuted) {
            return new RestoreDecision(0, max, false, false, false, false);
        }
        if (!routeAndMuteKnown) {
            return new RestoreDecision(0, max, true, false, false, false);
        }
        return new RestoreDecision(1, max, false, false, false, false);
    }

    public static int capLevel(int currentMax) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        return Math.max(1, (int) (max * (long) CAP_PERCENT / 100L));
    }

    public RestoreDecision resolveInitialLevel(
            DacIdentity identity,
            int currentMax,
            boolean routeAndMuteKnown,
            boolean userOrSystemMuted,
            boolean rememberEnabled,
            boolean capAt60Percent) {
        int max = Math.max(MIN_SCALE_MAX, currentMax);
        RememberedVolume saved = (rememberEnabled && identity != null)
                ? entries.get(identity.storageKey())
                : null;
        if (saved == null) {
            return unseenDecision(max, routeAndMuteKnown, userOrSystemMuted);
        }
        if (userOrSystemMuted || saved.muted()) {
            return new RestoreDecision(0, max, false, true, saved.muted(), false);
        }
        if (!routeAndMuteKnown) {
            return new RestoreDecision(0, max, true, false, false, false);
        }
        int mapped;
        if (saved.max() == max) {
            mapped = saved.value();
        } else {
            mapped = (int) ((long) saved.value() * max / saved.max());
            mapped = Math.max(1, Math.min(max, mapped));
        }
        int restored = mapped;
        boolean capped = false;
        if (capAt60Percent) {
            int cap = capLevel(max);
            if (restored > cap) {
                restored = cap;
                capped = true;
            }
        }
        return new RestoreDecision(restored, max, false, true, false, capped);
    }

    public boolean recordUserCommittedVolume(
            DacIdentity identity,
            CommitSource source,
            boolean rememberEnabled,
            boolean verifiedOwner,
            int value,
            int max,
            boolean muted,
            long nowMs) {
        if (!rememberEnabled || identity == null || !verifiedOwner || source == null
                || source == CommitSource.AUTOMATIC_OR_SYSTEM) {
            return false;
        }
        if (source == CommitSource.EXPLICIT_TAIL_MUTE && (value != 0 || !muted)) {
            return false;
        }
        RememberedVolume next = RememberedVolume.ofOrNull(value, max, muted, nowMs, identity.displayName());
        if (next == null) {
            return false;
        }
        String key = identity.storageKey();
        entries.remove(key);
        entries.put(key, next);
        evictOverflow();
        return true;
    }

    public RememberedVolume lookup(DacIdentity identity) {
        return identity == null ? null : entries.get(identity.storageKey());
    }

    public RememberedVolume lookupKey(String storageKey) {
        return storageKey == null ? null : entries.get(storageKey);
    }

    public int count() {
        return entries.size();
    }

    public int clear() {
        int removed = entries.size();
        entries.clear();
        return removed;
    }

    public Map<String, RememberedVolume> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    public UsbDacVolumeMemoryStateMachine copy() {
        UsbDacVolumeMemoryStateMachine clone = new UsbDacVolumeMemoryStateMachine();
        clone.entries.putAll(this.entries);
        return clone;
    }

    public static boolean isStrictlyLower(int value, int max, boolean muted, RememberedVolume previous) {
        if (previous == null || previous.muted() || previous.value() <= 0 || max < MIN_SCALE_MAX) {
            return false;
        }
        if (muted || value <= 0) {
            return true;
        }
        return (long) value * previous.max() < (long) previous.value() * max;
    }

    public static boolean hasValidSerial(String raw) {
        return sanitizeSerial(raw) != null;
    }

    /**
     * Accepts only lossless canonical keys: {@code sn:<4hex>:<4hex>:<serial>} and
     * {@code id2:<4hex>:<4hex>:<encMfg>:<encProduct>}. Legacy lossy {@code id:...} keys
     * from v1.7.0 are rejected so ambiguous records can never auto-restore onto another DAC.
     */
    public static boolean isValidStorageKey(String key) {
        if (key == null) {
            return false;
        }
        if (key.startsWith("sn:")) {
            if (key.length() < 14 || key.charAt(7) != ':' || key.charAt(12) != ':') {
                return false;
            }
            if (!isLowerHex4(key, 3) || !isLowerHex4(key, 8)) {
                return false;
            }
            if ("0000".equals(key.substring(3, 7))) {
                return false;
            }
            String serial = key.substring(13);
            String sanitized = sanitizeSerial(serial);
            return sanitized != null && sanitized.equals(serial);
        }
        if (key.startsWith("id2:")) {
            if (key.length() < 15 || key.charAt(8) != ':' || key.charAt(13) != ':') {
                return false;
            }
            if (!isLowerHex4(key, 4) || !isLowerHex4(key, 9)) {
                return false;
            }
            if ("0000".equals(key.substring(4, 8))) {
                return false;
            }
            int sep = key.indexOf(':', 14);
            if (sep <= 14 || sep + 1 >= key.length() || key.indexOf(':', sep + 1) >= 0) {
                return false;
            }
            if (!isValidEncodedToken(key, 14, sep) || !isValidEncodedToken(key, sep + 1, key.length())) {
                return false;
            }
            String decodedMfg = decodeLosslessToken(key, 14, sep);
            String decodedProd = decodeLosslessToken(key, sep + 1, key.length());
            return sanitizeDescriptorToken(decodedMfg) != null
                    && sanitizeDescriptorToken(decodedProd) != null;
        }
        return false;
    }

    public void loadEntries(Map<String, RememberedVolume> loaded) {
        entries.clear();
        if (loaded == null || loaded.isEmpty()) {
            return;
        }
        List<Map.Entry<String, RememberedVolume>> valid = new ArrayList<>();
        for (Map.Entry<String, RememberedVolume> entry : loaded.entrySet()) {
            String key = entry.getKey();
            RememberedVolume vol = entry.getValue();
            if (!isValidStorageKey(key) || vol == null) {
                continue;
            }
            valid.add(entry);
        }
        valid.sort(Comparator.comparingLong(e -> e.getValue().updatedAtMs()));
        int start = Math.max(0, valid.size() - MAX_REMEMBERED_DACS);
        for (int i = start; i < valid.size(); i++) {
            Map.Entry<String, RememberedVolume> entry = valid.get(i);
            entries.put(entry.getKey(), entry.getValue());
        }
    }

    private void evictOverflow() {
        while (entries.size() > MAX_REMEMBERED_DACS) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, RememberedVolume> entry : entries.entrySet()) {
                long ts = entry.getValue().updatedAtMs();
                if (oldestKey == null || ts < oldestTs) {
                    oldestKey = entry.getKey();
                    oldestTs = ts;
                }
            }
            if (oldestKey == null) {
                break;
            }
            entries.remove(oldestKey);
        }
    }

    static String sanitizeSerial(String raw) {
        return sanitizePrintableToken(raw, false);
    }

    static String sanitizeDescriptorToken(String raw) {
        return sanitizePrintableToken(raw, true);
    }

    private static String sanitizePrintableToken(String raw, boolean rejectGenericPlaceholders) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || isAllZeros(trimmed)) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if ("unknown".equals(lower) || "null".equals(lower)) return null;
        if (rejectGenericPlaceholders && ("none".equals(lower) || "n/a".equals(lower)
                || "na".equals(lower) || "undefined".equals(lower))) return null;
        return trimmed;
    }

    /** Lossless, injective UTF-8 percent-encoding so distinct serial-less models never collide. */
    static String encodeLosslessToken(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        byte[] utf8 = trimmed.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(utf8.length);
        for (byte b : utf8) {
            int u = b & 0xFF;
            if (isUnreservedByte(u)) out.append((char) u);
            else out.append('%').append(HEX[(u >>> 4) & 0x0F]).append(HEX[u & 0x0F]);
        }
        return out.toString();
    }

    static String decodeLosslessToken(String s, int start, int end) {
        byte[] buf = new byte[end - start];
        int len = 0;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c == '%') {
                int hi = Character.digit(s.charAt(i + 1), 16), lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) return null;
                buf[len++] = (byte) ((hi << 4) | lo);
                i += 2;
            } else {
                buf[len++] = (byte) c;
            }
        }
        return new String(buf, 0, len, StandardCharsets.UTF_8);
    }

    private static boolean isUnreservedByte(int u) {
        return (u >= 'A' && u <= 'Z') || (u >= 'a' && u <= 'z') || (u >= '0' && u <= '9')
                || u == '.' || u == '-' || u == '_';
    }

    private static boolean isLowerHex4(String s, int offset) {
        for (int i = 0; i < 4; i++) {
            char c = s.charAt(offset + i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static boolean isUpperHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
    }

    private static boolean isValidEncodedToken(String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= end || !isUpperHex(s.charAt(i + 1)) || !isUpperHex(s.charAt(i + 2))) return false;
                i += 2;
            } else if (!isUnreservedByte(c)) return false;
        }
        return true;
    }

    private static boolean isAllZeros(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) != '0') return false;
        }
        return !value.isEmpty();
    }

    private static String trimOrEmpty(String value) { return value == null ? "" : value.trim(); }

    private static String buildDisplayName(int vid, int pid, String manufacturerName, String productName) {
        String prod = trimOrEmpty(productName);
        if (!prod.isEmpty()) return prod;
        String mfg = trimOrEmpty(manufacturerName);
        if (!mfg.isEmpty()) return mfg;
        return String.format(Locale.ROOT, "USB DAC (%04X:%04X)", vid, pid);
    }
}
