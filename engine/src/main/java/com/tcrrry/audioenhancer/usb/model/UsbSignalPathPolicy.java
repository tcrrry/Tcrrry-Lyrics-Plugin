package com.tcrrry.audioenhancer.usb.model;

/**
 * Pure level-triggered policy mapping observed USB Exclusive facts into an immutable, truthful
 * signal-path diagnostic snapshot and status presentation.
 *
 * <p>Zero Android/JNI/reflection dependencies. Distinguishes exact same-format integer copy,
 * lossless integer container widening, Float quantization, software attenuation, and spatial
 * rendering; never carries stale previous-track/DAC fields when not in a live stream; never
 * exposes serial numbers, USB bus paths, or raw native reports.
 */
public final class UsbSignalPathPolicy {
    public static final int PCM_16BIT = 2;
    public static final int PCM_FLOAT = 4;
    public static final int PCM_24BIT_PACKED = 21;
    public static final int PCM_32BIT = 22;
    public static final String UNCONFIRMED = "未确认";

    private UsbSignalPathPolicy() {}

    public enum Stage {
        UNSUPPORTED, QUARANTINED, HANDOFF, NO_DEVICE, DISABLED, HOOK_FAILED, UNAUTHORIZED,
        NATIVE_DOLBY_BYPASS, FALLBACK, IDLE_READY, PREPARING, WAITING_INPUT, PAUSED,
        DRAINING, TRANSFERRING
    }

    public record InputFacts(
            boolean usbHostAvailable, boolean nativeLoaded, boolean enabled, boolean draining,
            boolean hookFailed, boolean routeQuarantined, boolean closeInProgress, String closeNotice,
            boolean hasDevice, boolean hasTargetOrLease, boolean authorized, String deviceName,
            boolean bypassUsbForNativeDolby, String nativeDolbyNote, boolean spatialRendering,
            String openErrorMessage, int failedRequestRateHz, boolean openErrorWaitingSystemUsb,
            boolean openErrorNegotiation,
            boolean hasLiveStream, boolean streamTail, boolean streamReady, boolean streamStarted,
            boolean streamTransferred, boolean streamPlaying, boolean streamPaused,
            boolean streamWaitingInput, int inputSampleRateHz, int inputChannels, int inputEncoding,
            int negotiatedRateHz, int targetBits, int subslotBytes, int uacVersion, String rateControl,
            boolean perfect, boolean processed, boolean hardwareVolumeActive,
            boolean volumePresent, boolean volumeMuted, int volumeValue,
            float systemGain, float trackGain, int underruns, int queueTargetMs, int baseDurationMs) {

        public static InputFacts nonLive(
                boolean usbHostAvailable, boolean nativeLoaded, boolean enabled, boolean draining,
                boolean hookFailed, boolean routeQuarantined, boolean closeInProgress, String closeNotice,
                boolean hasDevice, boolean hasTargetOrLease, boolean authorized, String deviceName,
                boolean bypassUsbForNativeDolby, String nativeDolbyNote,
                String openErrorMessage, int failedRequestRateHz, boolean openErrorWaitingSystemUsb,
                boolean openErrorNegotiation) {
            return new InputFacts(
                    usbHostAvailable, nativeLoaded, enabled, draining, hookFailed, routeQuarantined,
                    closeInProgress, closeNotice, hasDevice, hasTargetOrLease, authorized, deviceName,
                    bypassUsbForNativeDolby, nativeDolbyNote, false,
                    openErrorMessage, failedRequestRateHz, openErrorWaitingSystemUsb, openErrorNegotiation,
                    false, false, false, false, false, false, false, false,
                    0, 0, 0, 0, 0, 0, 0, "", false, false, false, false, false, 0, 0f, 1f, 0, 0, 0);
        }
    }

    public record SignalPathSnapshot(
            Stage stage, String headerBadge, String deviceLine, String inputPcmLine,
            String dacNegotiationLine, String processingLine, String volumePathLine,
            String transportLine, String detailNote, boolean liveTransfer, boolean bitExactSegment) {}

    public record StatusPresentation(
            boolean supported, boolean active, String message, SignalPathSnapshot signalPath) {}

    public static boolean isVerifiedRateControl(int uac, String status) {
        if (uac == 2) return "active_alt_get_cur_verified".equals(status);
        return uac == 1 && ("set_cur_verified".equals(status)
                || "set_cur_verified_after_settle".equals(status)
                || "fixed_descriptor_no_control".equals(status)
                || (status != null && status.startsWith("fixed_descriptor_set_cur_unsupported:")));
    }

    public static String fidelityLabel(boolean spatial, boolean perfect) {
        if (spatial) return " · SpatialEnhancer 空间渲染 PCM（非原始音轨逐比特）";
        return perfect ? " · USB 段逐比特" : " · USB 段非逐比特";
    }

    public static String dolbyNote(int sdkInt) {
        return "原生杜比仅在可确认 DAC 关联时由 Android 输出；无法确认时请关闭独占并重新播放普通轨"
                + (sdkInt < 28 ? "（系统版本无法确认音频端口）"
                    : sdkInt < 36 ? "（系统只能检查当前路由，无法确认镜像输出）" : "");
    }

    public static StatusPresentation evaluatePresentation(InputFacts f, boolean outputPending) {
        return evaluatePresentation(f, outputPending, false);
    }

    public static StatusPresentation evaluatePresentation(InputFacts f, boolean outputPending, boolean musicLoss) {
        SignalPathSnapshot sp = evaluate(f, musicLoss);
        if (f == null || !f.usbHostAvailable()) {
            return new StatusPresentation(false, false, "系统不支持 USB Host 模式", sp);
        }
        if (f.routeQuarantined()) {
            String msg = firstNonBlank(sanitizeNote(f.closeNotice()),
                    "USB 关闭未确认，已隔离输出；请彻底退出并重新启动 Apple Music");
            return new StatusPresentation(false, true, msg, sp);
        }
        if ((f.enabled() || f.draining()) && !f.hookFailed() && f.hasLiveStream()
                && f.authorized() && f.nativeLoaded()) {
            String volNote = !f.volumePresent() ? "" : (f.volumeMuted() || f.volumeValue() == 0)
                    ? " · 静音" : !f.hardwareVolumeActive() ? " · 软件音量"
                    : f.systemGain() < 1f ? " · 硬件音量 + 软件衰减" : " · 硬件音量";
            String underrunNote = f.underruns() > 0 ? " · 欠载 " + f.underruns() : "";
            boolean active = f.streamReady() && f.streamStarted()
                    && f.streamTransferred() && f.streamPlaying();
            String prefix = f.streamTail() ? "正在播放曲尾 · " : f.streamPaused() ? "独占已暂停 · "
                    : f.streamWaitingInput() ? "等待播放器提供音频 · "
                    : active ? "独占直出中 · " : "正在准备 USB 独占 · ";
            if (f.draining()) prefix = "当前音轨停止后退出独占 · " + prefix;
            String path = !active ? "" : " · 已绕过 Android SRC"
                    + fidelityLabel(f.spatialRendering(), f.perfect() && !f.processed() && !musicLoss);
            String format = f.streamReady() ? " (UAC " + f.uacVersion() + ".0) · "
                    + f.inputSampleRateHz() + " Hz / " + f.targetBits() + "-bit" : "";
            String buf = f.queueTargetMs() > f.baseDurationMs()
                    ? " · 后台缓冲 " + f.queueTargetMs() + " ms" : "";
            String dev = sanitizeDeviceName(f.deviceName());
            return new StatusPresentation(true, true,
                    prefix + dev + format + path + volNote + underrunNote + buf, sp);
        }
        if (f.closeInProgress()) {
            String msg = firstNonBlank(sanitizeNote(f.closeNotice()),
                    "等待旧 USB 会话确认关闭，音频交接暂未完成");
            return new StatusPresentation(true, true, msg, sp);
        }
        if (!f.hasDevice()) {
            return new StatusPresentation(false, false, f.hasTargetOrLease()
                    ? "USB 设备身份或授权不明确；请检查权限并仅连接目标 DAC"
                    : "未检测到 USB 音频设备，请插入小尾巴或 DAC", sp);
        }
        String dev = sanitizeDeviceName(f.deviceName());
        if (!f.enabled()) {
            return new StatusPresentation(true, false,
                    "已检测到 " + dev + "，开启 USB 独占直出后可绕过 Android SRC", sp);
        }
        if (f.hookFailed()) {
            return new StatusPresentation(true, outputPending, "USB 独占监听未能启用，详情见插件日志", sp);
        }
        if (!f.nativeLoaded()) {
            return new StatusPresentation(false, false, "原生 USB 驱动库加载失败", sp);
        }
        if (!f.authorized()) {
            return new StatusPresentation(true, false,
                    "已检测到 " + dev + "（未授权），播放时或点击下方设备项申请 USB 权限", sp);
        }
        if (f.bypassUsbForNativeDolby()) {
            return new StatusPresentation(true, true, firstNonBlank(sanitizeNote(f.nativeDolbyNote()),
                    "原生杜比仅在可确认 DAC 关联时交由 Android 输出"), sp);
        }
        String err = sanitizeNote(f.openErrorMessage());
        if (!err.isEmpty()) {
            return new StatusPresentation(true, false, err, sp);
        }
        return new StatusPresentation(true, true,
                "已就绪 · " + dev + "，下次播放或切歌时进入 USB 独占直出", sp);
    }

    public static SignalPathSnapshot evaluate(InputFacts f) {
        return evaluate(f, false);
    }

    private static SignalPathSnapshot evaluate(InputFacts f, boolean musicLoss) {
        if (f == null || !f.usbHostAvailable()) {
            return nonLiveSnapshot(Stage.UNSUPPORTED, "不支持", "未连接", UNCONFIRMED, "系统不支持 USB Host 模式");
        }
        if (f.routeQuarantined()) {
            String note = firstNonBlank(sanitizeNote(f.closeNotice()),
                    "USB 关闭未确认，已隔离输出；请彻底退出并重新启动 Apple Music");
            return nonLiveSnapshot(Stage.QUARANTINED, "已隔离", deviceOrUnconfirmed(f), UNCONFIRMED, note);
        }
        if ((f.enabled() || f.draining()) && !f.hookFailed() && f.hasLiveStream()
                && f.authorized() && f.nativeLoaded()) {
            return evaluateLiveStream(f, musicLoss);
        }
        if (f.closeInProgress()) {
            String note = firstNonBlank(sanitizeNote(f.closeNotice()),
                    "等待旧 USB 会话确认关闭，音频交接暂未完成");
            return nonLiveSnapshot(Stage.HANDOFF, "正在交接", deviceOrUnconfirmed(f), UNCONFIRMED, note);
        }
        if (!f.hasDevice()) {
            String dev = f.hasTargetOrLease() ? "未确认（设备身份或授权不明确）" : "未连接";
            String note = f.hasTargetOrLease()
                    ? "请检查权限并仅连接目标 USB DAC" : "未检测到 USB 音频设备，请插入小尾巴或 DAC";
            return nonLiveSnapshot(Stage.NO_DEVICE, "未连接", dev, UNCONFIRMED, note);
        }
        String dev = sanitizeDeviceName(f.deviceName());
        if (!f.enabled()) {
            return nonLiveSnapshot(Stage.DISABLED, "未开启", dev, UNCONFIRMED,
                    "开启 USB 独占直出后可绕过 Android 系统重采样（SRC）");
        }
        if (f.hookFailed()) {
            return nonLiveSnapshot(Stage.HOOK_FAILED, "监听未启用", dev, UNCONFIRMED,
                    "USB 独占监听未能启用，详情见插件日志");
        }
        if (!f.nativeLoaded()) {
            return nonLiveSnapshot(Stage.UNSUPPORTED, "驱动不可用", dev, UNCONFIRMED, "原生 USB 驱动库加载失败");
        }
        if (!f.authorized()) {
            return nonLiveSnapshot(Stage.UNAUTHORIZED, "待授权", dev + "（未授权）", UNCONFIRMED,
                    "播放时或点击下方设备项申请 USB 访问权限");
        }
        if (f.bypassUsbForNativeDolby()) {
            String note = firstNonBlank(sanitizeNote(f.nativeDolbyNote()),
                    "原生杜比仅在可确认 DAC 关联时交由 Android 输出");
            return nonLiveSnapshot(Stage.NATIVE_DOLBY_BYPASS, "原生杜比旁路", dev, UNCONFIRMED, note);
        }
        String err = sanitizeNote(f.openErrorMessage());
        if (!err.isEmpty()) {
            boolean negFailure = f.openErrorWaitingSystemUsb() || f.openErrorNegotiation();
            String badge = f.openErrorWaitingSystemUsb() ? "未启用 · 等待确认系统 USB 路由"
                    : f.openErrorNegotiation() ? "格式协商未通过" : "输出已停止";
            String req = negFailure && f.failedRequestRateHz() > 0
                    ? "请求 " + formatRate(f.failedRequestRateHz()) + "（协商未通过）" : UNCONFIRMED;
            return nonLiveSnapshot(Stage.FALLBACK, badge, dev, req, err);
        }
        return nonLiveSnapshot(Stage.IDLE_READY, "已就绪", dev, UNCONFIRMED,
                "下次播放或切歌时进入 USB 独占直出");
    }

    /** Applies an authoritative route-controller notice without retaining stale live-transfer claims. */
    public static SignalPathSnapshot withRouteNotice(
            SignalPathSnapshot base, String notice, boolean quarantined) {
        String clean = sanitizeNote(notice);
        Stage stage = quarantined || (base != null && base.stage() == Stage.QUARANTINED)
                ? Stage.QUARANTINED : Stage.HANDOFF;
        String badge = stage == Stage.QUARANTINED ? "已隔离" : "正在交接";
        String dev = base != null && base.deviceLine() != null && !base.deviceLine().isBlank()
                ? base.deviceLine() : UNCONFIRMED;
        return nonLiveSnapshot(stage, badge, dev, UNCONFIRMED,
                clean.isEmpty() ? "正在等待 USB 路由完成交接" : clean);
    }

    public static SignalPathSnapshot hookFailedSnapshot() {
        return nonLiveSnapshot(Stage.HOOK_FAILED, "监听未启用", UNCONFIRMED, UNCONFIRMED,
                "USB 独占监听未能启用，详情见插件日志");
    }

    private static SignalPathSnapshot evaluateLiveStream(InputFacts f, boolean musicLoss) {
        String dev = sanitizeDeviceName(f.deviceName());
        boolean transferring = f.streamReady() && f.streamStarted()
                && f.streamTransferred() && f.streamPlaying();
        Stage stage = f.streamTail() ? Stage.DRAINING
                : f.streamPaused() ? Stage.PAUSED
                : f.streamWaitingInput() ? Stage.WAITING_INPUT
                : transferring ? Stage.TRANSFERRING : Stage.PREPARING;
        boolean liveTransfer = stage == Stage.TRANSFERRING;

        int rate = f.negotiatedRateHz() > 0 ? f.negotiatedRateHz() : f.inputSampleRateHz();
        String badge = switch (stage) {
            case TRANSFERRING -> rate > 0 ? "已在传输 · " + formatRate(rate) : "已在传输";
            case DRAINING -> "正在播放曲尾";
            case PAUSED -> "已暂停";
            case WAITING_INPUT -> "等待输入";
            default -> "正在准备";
        };
        if (f.draining() && stage != Stage.DRAINING) badge = "待退出 · " + badge;

        String inputPcm = formatInputPcm(f.inputSampleRateHz(), f.inputChannels(), f.inputEncoding());
        if (!f.streamReady()) {
            String note = f.draining() ? "当前音轨停止后退出 USB 独占" : "";
            return new SignalPathSnapshot(stage, badge, dev, inputPcm, UNCONFIRMED,
                    "正在协商 USB 输出格式", formatVolumePath(f), formatTransport(f), note, false, false);
        }

        String dacLine = formatDacNegotiation(
                f.negotiatedRateHz() > 0 ? f.negotiatedRateHz() : f.inputSampleRateHz(),
                f.targetBits(), f.subslotBytes(), f.uacVersion(), f.rateControl());
        float sysGain = clampGain(f.systemGain());
        float trkGain = clampGain(f.trackGain());
        boolean attenuatedNow = sysGain < 1f || trkGain < 1f
                || (f.volumePresent() && (f.volumeMuted() || f.volumeValue() <= 0));
        int inputBits = integerInputBits(f.inputEncoding());
        boolean isFloat = f.inputEncoding() == PCM_FLOAT;
        boolean isInt = inputBits > 0;
        int containerBits = f.subslotBytes() > 0 ? f.subslotBytes() * 8 : f.targetBits();
        int effectiveBits = f.targetBits() > 0 ? f.targetBits() : containerBits;
        boolean sameIntFormat = isInt && effectiveBits == inputBits && containerBits == inputBits;
        boolean losslessWidening = isInt && !sameIntFormat
                && effectiveBits >= inputBits && containerBits >= inputBits;
        boolean exactNow = !f.spatialRendering() && isInt && f.perfect() && !attenuatedNow
                && (sameIntFormat || losslessWidening);
        boolean bitExactSegment = liveTransfer && exactNow && !f.processed() && !musicLoss;

        String processing = formatProcessing(f.spatialRendering(), isFloat, isInt, inputBits,
                containerBits, sameIntFormat, losslessWidening, attenuatedNow, exactNow, f.processed());
        if (musicLoss) processing += "，本会话发生过 USB 丢帧";
        String note = f.draining() ? "当前音轨停止后将退出 USB 独占"
                : stage == Stage.DRAINING ? "正在排空当前曲尾，完成后释放 USB 独占" : "";
        return new SignalPathSnapshot(stage, badge, dev, inputPcm, dacLine, processing,
                formatVolumePath(f), formatTransport(f), note, liveTransfer, bitExactSegment);
    }

    private static SignalPathSnapshot nonLiveSnapshot(
            Stage stage, String badge, String dev, String inputLine, String note) {
        return new SignalPathSnapshot(stage, badge, dev, inputLine, UNCONFIRMED, UNCONFIRMED,
                UNCONFIRMED, UNCONFIRMED, note == null ? "" : note, false, false);
    }

    private static String formatInputPcm(int rateHz, int channels, int encoding) {
        if (rateHz <= 0 || channels <= 0) return UNCONFIRMED;
        String enc = switch (encoding) {
            case PCM_16BIT -> "16-bit 整数";
            case PCM_24BIT_PACKED -> "24-bit 整数";
            case PCM_32BIT -> "32-bit 整数";
            case PCM_FLOAT -> "Float";
            default -> "PCM";
        };
        return formatRate(rateHz) + " · " + channels + " 声道 · " + enc + "（宿主 AudioTrack）";
    }

    private static String formatDacNegotiation(
            int rateHz, int targetBits, int subslotBytes, int uacVersion, String rateControl) {
        if (rateHz <= 0) return UNCONFIRMED;
        int containerBits = subslotBytes > 0 ? subslotBytes * 8 : targetBits;
        int effectiveBits = targetBits > 0 ? targetBits : containerBits;
        StringBuilder sb = new StringBuilder(formatRate(rateHz));
        if (effectiveBits > 0) {
            if (containerBits > effectiveBits) {
                sb.append(" · ").append(effectiveBits).append(" 位有效 / ")
                        .append(containerBits).append(" 位容器");
            } else {
                sb.append(" · ").append(effectiveBits).append(" 位");
            }
        }
        String uacTag = formatUacTag(uacVersion, rateControl);
        if (!uacTag.isEmpty()) sb.append(" · ").append(uacTag);
        return sb.toString();
    }

    private static String formatUacTag(int uacVersion, String rateControl) {
        String rc = rateControl == null ? "" : rateControl;
        if (uacVersion == 2) {
            return "active_alt_get_cur_verified".equals(rc) ? "UAC 2（GET_CUR 已核实）" : "UAC 2";
        }
        if (uacVersion == 1) {
            if ("set_cur_verified".equals(rc) || "set_cur_verified_after_settle".equals(rc)) {
                return "UAC 1（SET_CUR 已核实）";
            }
            if (rc.startsWith("fixed_descriptor")) return "UAC 1（固定描述符档位）";
            return "UAC 1";
        }
        return uacVersion > 0 ? "UAC " + uacVersion : "";
    }

    private static String formatProcessing(
            boolean spatialRendering, boolean isFloat, boolean isInt, int inputBits, int containerBits,
            boolean sameIntFormat, boolean losslessWidening, boolean attenuatedNow,
            boolean exactNow, boolean everProcessed) {
        if (spatialRendering) return "未重采样；SpatialEnhancer 空间渲染 PCM（非原始音轨逐比特）";
        if (isFloat) return "未重采样；Float → 整数，USB 段非逐比特；接管前未核实";
        if (!isInt) return "未重采样；USB 段非逐比特；接管前未核实";
        if (attenuatedNow) return "未重采样；存在数字增益衰减，USB 段非逐比特；接管前未核实";
        if (!exactNow) return "未重采样；整数格式转换，USB 段非逐比特；接管前未核实";
        String core = sameIntFormat ? "未重采样；USB 段整数直通"
                : "未重采样；样本值保留，容器改变（" + inputBits + " 位 → " + containerBits + " 位容器）";
        return everProcessed ? core + "；本会话曾有数字处理；接管前未核实" : core + "；接管前未核实";
    }

    private static String formatVolumePath(InputFacts f) {
        if (!f.volumePresent()) return UNCONFIRMED;
        float sysGain = clampGain(f.systemGain());
        float trkGain = clampGain(f.trackGain());
        if (f.volumeMuted() || f.volumeValue() <= 0 || sysGain <= 0f) return "静音";
        String base = f.hardwareVolumeActive()
                ? (sysGain < 1f ? "硬件音量 + 软件衰减" : "DAC 硬件音量")
                : (sysGain < 1f ? "软件音量（已衰减）" : "软件音量（100%，未衰减）");
        return trkGain < 1f ? base + " · 含宿主音轨衰减" : base;
    }

    private static String formatTransport(InputFacts f) {
        String base = "本会话欠载 " + Math.max(0, f.underruns()) + " 次";
        if (f.queueTargetMs() > f.baseDurationMs() && f.queueTargetMs() > 0) {
            return base + " · 后台缓冲目标 " + f.queueTargetMs() + " ms";
        }
        return f.baseDurationMs() > 0 ? base + " · 缓冲目标 " + f.baseDurationMs() + " ms" : base;
    }

    public static String formatRate(int hz) {
        if (hz <= 0) return UNCONFIRMED;
        if (hz % 1000 == 0) return (hz / 1000) + " kHz";
        if (hz % 100 == 0) return (hz / 1000) + "." + ((hz % 1000) / 100) + " kHz";
        return hz + " Hz";
    }

    private static int integerInputBits(int encoding) {
        return switch (encoding) {
            case PCM_16BIT -> 16;
            case PCM_24BIT_PACKED -> 24;
            case PCM_32BIT -> 32;
            default -> 0;
        };
    }

    private static float clampGain(float g) {
        return Float.isFinite(g) ? Math.max(0f, Math.min(1f, g)) : 0f;
    }

    private static String deviceOrUnconfirmed(InputFacts f) {
        return f.hasDevice() ? sanitizeDeviceName(f.deviceName()) : UNCONFIRMED;
    }

    static String sanitizeDeviceName(String raw) {
        String clean = sanitizeNote(raw);
        return clean.isEmpty() ? "USB DAC" : clean;
    }

    static String sanitizeNote(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) sb.append(c);
        }
        String text = stripTokenPrefix(stripTokenPrefix(sb.toString().trim(), "/dev/bus/usb/"), "serial=");
        return text.trim();
    }

    private static String stripTokenPrefix(String text, String marker) {
        int idx = text.toLowerCase(java.util.Locale.ROOT).indexOf(marker);
        while (idx >= 0) {
            int end = idx + marker.length();
            while (end < text.length() && !Character.isWhitespace(text.charAt(end))
                    && text.charAt(end) != ',' && text.charAt(end) != ';' && text.charAt(end) != ')') {
                end++;
            }
            text = (text.substring(0, idx) + text.substring(end)).trim();
            idx = text.toLowerCase(java.util.Locale.ROOT).indexOf(marker);
        }
        return text;
    }

    private static String firstNonBlank(String primary, String fallback) {
        return (primary != null && !primary.isEmpty()) ? primary : fallback;
    }
}
