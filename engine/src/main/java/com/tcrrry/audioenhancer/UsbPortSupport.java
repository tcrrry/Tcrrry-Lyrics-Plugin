package com.tcrrry.audioenhancer;

/** Minimal compatibility shims for the ported XExcent AudioEnhancer 1.7.9-smart.2 USB stack. */
final class Settings {
    enum Feature {
        USB,
        USB_EXCLUSIVE,
        BIT_PERFECT
    }

    private final boolean usb;
    private final boolean usbExclusive;
    private final boolean bitPerfect;

    Settings(boolean usb, boolean usbExclusive, boolean bitPerfect) {
        this.usb = usb;
        this.usbExclusive = usbExclusive;
        this.bitPerfect = bitPerfect;
    }

    boolean checked(Feature feature) {
        return switch (feature) {
            case USB -> usb;
            case USB_EXCLUSIVE -> usbExclusive;
            case BIT_PERFECT -> bitPerfect;
        };
    }

    boolean enabled(Feature feature) {
        return switch (feature) {
            case USB -> usb;
            case USB_EXCLUSIVE -> usb && usbExclusive;
            case BIT_PERFECT -> usb && bitPerfect;
        };
    }
}

final class QualityPlugin {
    private QualityPlugin() {}

    static Throwable closeSteps(Runnable... steps) {
        Throwable first = null;
        for (Runnable step : steps) {
            try {
                step.run();
            } catch (Throwable failure) {
                if (first == null) first = failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        return first;
    }
}

final class AudioFormatUtil {
    private AudioFormatUtil() {}

    public static boolean isDolby(String mime, String codecs) {
        return "audio/eac3-joc".equals(mime)
                || "audio/eac3".equals(mime)
                || "audio/ac3".equals(mime)
                || "ec-3".equals(codecs)
                || "ac-3".equals(codecs);
    }

    public static boolean isAlac(String mime, String codecs) {
        return "audio/alac".equals(mime) || "alac".equals(codecs);
    }

    public static boolean isAac(String mime, String codecs) {
        return "audio/mp4a-latm".equals(mime)
                || "audio/mp4a".equals(mime)
                || "audio/aac".equals(mime)
                || (codecs != null && codecs.startsWith("mp4a"));
    }

    public static String displayCodec(String mime, String codecs) {
        if ("audio/eac3-joc".equals(mime) || "ec-3".equals(codecs)) return "Dolby Atmos (E-AC-3 JOC)";
        if ("audio/eac3".equals(mime) || "audio/ac3".equals(mime) || "ac-3".equals(codecs)) return "Dolby Audio";
        if (isAlac(mime, codecs)) return "ALAC";
        if (isAac(mime, codecs)) return "AAC";
        if (codecs != null && !codecs.isBlank()) return codecs;
        if (mime != null && !mime.isBlank()) return mime;
        return "PCM";
    }
}
