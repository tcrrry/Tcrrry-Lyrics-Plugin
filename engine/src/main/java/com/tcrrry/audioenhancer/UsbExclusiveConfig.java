package com.tcrrry.audioenhancer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Properties;

/** Pure-Java configuration for USB exclusive output (hardware volume control, buffer duration & system volume link). */
public final class UsbExclusiveConfig {
    static final String FILENAME = "usb-exclusive.properties";
    static final int DEFAULT_BUFFER_MS = 120;
    static final int MIN_BUFFER_MS = 40;
    static final int MAX_BUFFER_MS = 400;

    public enum SpatialAudioPolicy {
        BLOCK_SPATIAL, SYSTEM_FALLBACK;

        static SpatialAudioPolicy parse(String value) {
            return SYSTEM_FALLBACK.name().equals(value) ? SYSTEM_FALLBACK : BLOCK_SPATIAL;
        }
    }

    public final SpatialAudioPolicy spatialAudioPolicy;
    public final boolean hardwareVolume;
    public final int bufferDurationMs;
    public final boolean systemVolumeLink, smartUsb;

    UsbExclusiveConfig(boolean hardwareVolume, int bufferDurationMs) {
        this(hardwareVolume, bufferDurationMs, SpatialAudioPolicy.BLOCK_SPATIAL, true, false);
    }

    private UsbExclusiveConfig(
            boolean hardwareVolume,
            int bufferDurationMs,
            SpatialAudioPolicy policy,
            boolean systemVolumeLink, boolean smartUsb) {
        this.smartUsb = smartUsb;
        this.spatialAudioPolicy = Objects.requireNonNull(policy);
        this.hardwareVolume = hardwareVolume;
        this.bufferDurationMs = clampBufferMs(bufferDurationMs);
        this.systemVolumeLink = systemVolumeLink;
    }

    static UsbExclusiveConfig defaults() {
        return new UsbExclusiveConfig(true, DEFAULT_BUFFER_MS);
    }

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    public UsbExclusiveConfig withHardwareVolume(boolean enabled) {
        return new UsbExclusiveConfig(enabled, bufferDurationMs, spatialAudioPolicy, systemVolumeLink, smartUsb);
    }

    public UsbExclusiveConfig withBufferDurationMs(int ms) {
        return new UsbExclusiveConfig(hardwareVolume, ms, spatialAudioPolicy, systemVolumeLink, smartUsb);
    }

    public UsbExclusiveConfig withSpatialAudioPolicy(SpatialAudioPolicy policy) {
        return new UsbExclusiveConfig(hardwareVolume, bufferDurationMs, policy, systemVolumeLink, smartUsb);
    }

    public UsbExclusiveConfig withSystemVolumeLink(boolean enabled) {
        return new UsbExclusiveConfig(hardwareVolume, bufferDurationMs, spatialAudioPolicy, enabled, smartUsb);
    }

    public UsbExclusiveConfig withSmartUsb(boolean enabled) {
        return new UsbExclusiveConfig(hardwareVolume, bufferDurationMs, spatialAudioPolicy, systemVolumeLink, enabled);
    }

    static String updateToast(UsbExclusiveConfig previous, UsbExclusiveConfig next) {
        if (previous != null && next != null) {
            if (previous.smartUsb != next.smartUsb)
                return next.smartUsb ? "已开启智能 USB 独占" : "已关闭智能 USB 独占";
            if (previous.spatialAudioPolicy != next.spatialAudioPolicy) {
                return "已更新 USB 空间音频回退策略";
            }
            if (previous.systemVolumeLink != next.systemVolumeLink) {
                return next.systemVolumeLink ? "已开启 USB 系统音量联动" : "已关闭 USB 系统音量联动";
            }
        }
        return "已更新硬件音量设置";
    }

    byte[] encode() throws IOException {
        Properties props = new Properties();
        props.setProperty("smartUsb", Boolean.toString(smartUsb));
        props.setProperty("version", "1");
        props.setProperty("spatialAudioPolicy", spatialAudioPolicy.name());
        props.setProperty("hardwareVolume", Boolean.toString(hardwareVolume));
        props.setProperty("bufferDurationMs", Integer.toString(bufferDurationMs));
        props.setProperty("systemVolumeLink", Boolean.toString(systemVolumeLink));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        props.store(out, null);
        return out.toByteArray();
    }

    private static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null) return defaultValue;
        String trimmed = raw.trim();
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        return defaultValue;
    }

    static UsbExclusiveConfig decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) return defaults();
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(bytes));
        boolean hwVol = Boolean.parseBoolean(props.getProperty("hardwareVolume", "true"));
        int bufMs = DEFAULT_BUFFER_MS;
        String rawMs = props.getProperty("bufferDurationMs");
        if (rawMs != null) {
            try {
                bufMs = Integer.parseInt(rawMs.trim());
            } catch (NumberFormatException ignored) {}
        }
        boolean linkVol = parseBoolean(props.getProperty("systemVolumeLink"), true);
        return new UsbExclusiveConfig(
                hwVol, bufMs, SpatialAudioPolicy.parse(props.getProperty("spatialAudioPolicy")), linkVol, parseBoolean(props.getProperty("smartUsb"), false));
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof UsbExclusiveConfig that)) return false;
        return hardwareVolume == that.hardwareVolume
                && bufferDurationMs == that.bufferDurationMs
                && spatialAudioPolicy == that.spatialAudioPolicy
                && smartUsb == that.smartUsb && systemVolumeLink == that.systemVolumeLink;
    }

    @Override public int hashCode() {
        return Objects.hash(hardwareVolume, bufferDurationMs, spatialAudioPolicy, systemVolumeLink, smartUsb);
    }

    static final class Store {
        private final File file;

        Store(File dataDir) {
            this.file = new File(dataDir, FILENAME);
        }

        UsbExclusiveConfig read() {
            if (!file.isFile()) return defaults();
            try {
                return decode(Files.readAllBytes(file.toPath()));
            } catch (IOException | RuntimeException ignored) {
                return defaults();
            }
        }

        void write(UsbExclusiveConfig config) throws IOException {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create config directory: " + parent);
            }
            File temp = new File(parent, FILENAME + ".tmp");
            Files.write(temp.toPath(), config.encode());
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
