package com.tcrrry.audioenhancer.usb;

import android.content.Context;
import java.io.File;
import java.io.FileWriter;
import java.util.concurrent.ForkJoinPool;

/** Bounded, app-scoped preview diagnostics. No track names, other app identities or device serials. */
final class SmartUsbTrace {
    private final Context app;
    SmartUsbTrace(Context app) { this.app = app; }
    void add(String event) {
        long time = System.currentTimeMillis();
        try { ForkJoinPool.commonPool().execute(() -> append(time + " " + event)); }
        catch (RuntimeException ignored) {}
    }
    private synchronized void append(String line) {
        try {
            File dir = app.getExternalFilesDir(null);
            if (dir == null) return;
            File file = new File(dir, "smart-usb-preview.log");
            try (FileWriter out = new FileWriter(file, file.length() < 65536)) {
                out.write(line + "\n");
            }
        } catch (Exception ignored) {}
    }
}
