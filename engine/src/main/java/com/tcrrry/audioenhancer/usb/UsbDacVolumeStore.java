package com.tcrrry.audioenhancer.usb;

import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeMemoryStateMachine.RememberedVolume;
import com.tcrrry.audioenhancer.usb.model.UsbDacVolumeSyncStateMachine.LoadStatus;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Atomic properties persistence store for per-DAC remembered USB volumes.
 */
public final class UsbDacVolumeStore {
    public static final String FILENAME = "usb-dac-volumes.properties";
    private static final int MAX_DECODE_ENTRIES = 256;

    private final File file;

    public UsbDacVolumeStore(File dataDirectory) {
        this.file = dataDirectory == null ? null : new File(dataDirectory, FILENAME);
    }

    public static byte[] encode(Map<String, RememberedVolume> entries) throws IOException {
        Properties props = new Properties();
        props.setProperty("version", "1");
        int idx = 0;
        if (entries != null) {
            for (Map.Entry<String, RememberedVolume> entry : entries.entrySet()) {
                String key = entry.getKey();
                RememberedVolume vol = entry.getValue();
                if (key == null || key.trim().isEmpty() || vol == null) {
                    continue;
                }
                String prefix = "dac." + idx + ".";
                props.setProperty(prefix + "key", key);
                props.setProperty(prefix + "value", Integer.toString(vol.value()));
                props.setProperty(prefix + "max", Integer.toString(vol.max()));
                props.setProperty(prefix + "muted", Boolean.toString(vol.muted()));
                props.setProperty(prefix + "updatedAtMs", Long.toString(vol.updatedAtMs()));
                props.setProperty(prefix + "displayName", vol.displayName());
                idx++;
            }
        }
        props.setProperty("count", Integer.toString(idx));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        props.store(out, null);
        return out.toByteArray();
    }

    public static Map<String, RememberedVolume> decode(byte[] bytes) throws IOException {
        LinkedHashMap<String, RememberedVolume> result = new LinkedHashMap<>();
        if (bytes == null || bytes.length == 0) {
            return result;
        }
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(bytes));
        if (!"1".equals(props.getProperty("version"))) return result;
        return decodeVersion1(props);
    }

    private static Map<String, RememberedVolume> decodeStrict(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty DAC volume store file");
        }
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(bytes));
        if (!"1".equals(props.getProperty("version"))) {
            throw new IOException("Unsupported DAC volume store version: " + props.getProperty("version"));
        }
        return decodeVersion1(props);
    }

    private static Map<String, RememberedVolume> decodeVersion1(Properties props) {
        LinkedHashMap<String, RememberedVolume> result = new LinkedHashMap<>();
        int count = parseInt(props.getProperty("count"), 0);
        if (count <= 0) {
            return result;
        }
        int bounded = Math.min(count, MAX_DECODE_ENTRIES);
        for (int i = 0; i < bounded; i++) {
            String prefix = "dac." + i + ".";
            String key = props.getProperty(prefix + "key");
            if (key == null) {
                continue;
            }
            String trimmedKey = key.trim();
            if (!UsbDacVolumeMemoryStateMachine.isValidStorageKey(trimmedKey)) {
                continue;
            }
            int value = parseInt(props.getProperty(prefix + "value"), -1);
            int max = parseInt(props.getProperty(prefix + "max"), -1);
            String rawMuted = props.getProperty(prefix + "muted");
            if (!"true".equalsIgnoreCase(rawMuted) && !"false".equalsIgnoreCase(rawMuted)) {
                continue;
            }
            boolean muted = Boolean.parseBoolean(rawMuted.trim());
            long updatedAtMs = parseLong(props.getProperty(prefix + "updatedAtMs"), 0L);
            String displayName = props.getProperty(prefix + "displayName", "");
            RememberedVolume vol = RememberedVolume.ofOrNull(value, max, muted, updatedAtMs, displayName);
            if (vol != null) {
                result.put(trimmedKey, vol);
            }
        }
        UsbDacVolumeMemoryStateMachine normalizer = new UsbDacVolumeMemoryStateMachine();
        normalizer.loadEntries(result);
        return new LinkedHashMap<>(normalizer.snapshot());
    }

    public record LoadResult(LoadStatus status, Map<String, RememberedVolume> entries) {}

    public synchronized LoadResult loadResult() {
        if (file == null) {
            return new LoadResult(LoadStatus.MISSING, new LinkedHashMap<>());
        }
        Path path = file.toPath();
        try {
            // Avoid Files.exists(): indeterminate access errors (exists==false && notExists==false)
            // must fail closed as FAILED instead of being misclassified as MISSING.
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return new LoadResult(LoadStatus.FAILED, new LinkedHashMap<>());
            }
            byte[] bytes = Files.readAllBytes(path);
            return new LoadResult(LoadStatus.LOADED, decodeStrict(bytes));
        } catch (NoSuchFileException missing) {
            return new LoadResult(LoadStatus.MISSING, new LinkedHashMap<>());
        } catch (IOException | RuntimeException error) {
            return new LoadResult(LoadStatus.FAILED, new LinkedHashMap<>());
        }
    }

    public synchronized Map<String, RememberedVolume> load() {
        return loadResult().entries();
    }

    public synchronized void save(Map<String, RememberedVolume> entries) throws IOException {
        if (file == null) {
            return;
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create DAC volume store directory: " + parent);
        }
        File temp = new File(parent, FILENAME + ".tmp");
        boolean wroteTemp = false;
        try {
            Files.write(temp.toPath(), encode(entries));
            wroteTemp = true;
            try {
                Files.move(
                        temp.toPath(),
                        file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException error) {
            if (wroteTemp) {
                try {
                    Files.deleteIfExists(temp.toPath());
                } catch (IOException | RuntimeException ignored) {}
            }
            throw error;
        }
    }

    public synchronized boolean deleteMainFileQuietly() {
        if (file == null) {
            return true;
        }
        Path path = file.toPath();
        try {
            Files.deleteIfExists(path);
            return Files.notExists(path);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    public synchronized int count() {
        return load().size();
    }

    public synchronized int clear() throws IOException {
        int existing = load().size();
        if (file != null) {
            Files.deleteIfExists(file.toPath());
            File parent = file.getParentFile();
            if (parent != null) {
                try {
                    Files.deleteIfExists(new File(parent, FILENAME + ".tmp").toPath());
                } catch (IOException ignored) {
                    // Main file is already removed; leftover temp cleanup is best-effort.
                }
            }
        }
        return existing;
    }

    public static String clearToast(int clearedCount) {
        if (clearedCount < 0) return "清除失败，请重试";
        return clearedCount > 0
                ? "已清除 " + clearedCount + " 台 USB DAC 的音量记忆"
                : "当前没有已记住的 USB DAC 音量";
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
