package com.tcrrry.audioenhancer.usb.model;

/** Global native barrier and per-handle close receipts. Only a new process resets quarantine. */
public final class UsbCloseBarrierStateMachine {
    public static final int CLOSE_PENDING = 1, CLOSE_CONFIRMED = 2, CLOSE_DETACHED = 3,
            CLOSE_FAILED = 4, CLOSE_UNSAFE = 5;
    private static final long NOTICE_NS = 2_000_000_000L;

    private int receipt = CLOSE_CONFIRMED;
    private int retries;
    private long waitingSince;
    private boolean waiting;
    private String terminalReason;

    public boolean clear() { return receipt == CLOSE_CONFIRMED; }
    public boolean quarantined() { return terminalReason != null; }
    public boolean pending() { return !clear() && !quarantined(); }

    private static boolean terminal(int status) {
        return status == CLOSE_FAILED || status == CLOSE_UNSAFE;
    }

    private static long delayMs(int attempts) {
        if (attempts <= 8) return 50;
        return Math.min(5000L, 100L << Math.min(6, (attempts - 9) / 4));
    }

    private void quarantine(int status, String reason) {
        if (quarantined()) return;
        receipt = status;
        terminalReason = reason;
    }

    /** Call under the controller lock. Only global confirmation can satisfy the barrier. */
    public void observeBarrier(int status, long nowNs) {
        if (quarantined()) return;
        if (terminal(status)) {
            quarantine(status, status == CLOSE_UNSAFE
                    ? "USB 底层资源已关闭，但硬件音量或接口恢复未确认，请彻底退出应用后重新启动"
                    : "USB 底层关闭失败，资源释放未确认，请彻底退出应用后重新启动");
            return;
        }
        receipt = status;
        if (clear()) {
            retries = 0;
            waiting = false;
        } else if (!waiting) {
            waitingSince = nowNs;
            waiting = true;
        }
    }

    /** Advance backoff only when scheduling a new retry. Zero means do not schedule. */
    public long nextRetryMs() {
        if (!pending()) return 0;
        retries = Math.min(retries + 1, 100);
        return delayMs(retries);
    }

    public String closeWaitStatus(long nowNs, long oldestClosingStreamStartedNs) {
        if (quarantined()) return terminalReason;
        if (oldestClosingStreamStartedNs != 0 && nowNs - oldestClosingStreamStartedNs >= NOTICE_NS)
            return "USB 关闭尚未确认，已保留路由保护，正在自动重查";
        if (waiting && nowNs - waitingSince >= NOTICE_NS)
            return "USB 底层关闭尚未确认，正在自动重查";
        return null;
    }

    /** One handle can complete while a different handle still blocks the global barrier. */
    public static final class Handle {
        private volatile long startedNs;
        private volatile int status;
        private int attempts;

        public boolean terminal() { return UsbCloseBarrierStateMachine.terminal(status); }
        public long startedNs() { return startedNs; }
        public void begin(long nowNs) { if (startedNs == 0) startedNs = nowNs; }
        public void closed() { startedNs = 0; attempts = 0; }

        public long nextRetryMs() {
            if (terminal() || status == CLOSE_CONFIRMED || status == CLOSE_DETACHED) return 0;
            attempts = Math.min(attempts + 1, 100);
            return delayMs(attempts);
        }
    }

    public enum Action { RETRY, KEEP_DESCRIPTOR, CLOSE_DESCRIPTOR, CLOSE_UNSAFE_DESCRIPTOR }

    public Action observeHandle(Handle handle, int status) {
        if (handle.terminal()) return Action.KEEP_DESCRIPTOR;
        handle.status = status;
        if (status == CLOSE_CONFIRMED || status == CLOSE_DETACHED) return Action.CLOSE_DESCRIPTOR;
        if (status == CLOSE_UNSAFE) {
            quarantine(status, "USB 底层资源已关闭，但恢复硬件音量或接口失败，请彻底退出应用后重新启动");
            return Action.CLOSE_UNSAFE_DESCRIPTOR;
        }
        if (status == CLOSE_FAILED) {
            quarantine(status, "USB 关闭失败，底层资源未确认释放，请彻底退出应用后重新启动");
            return Action.KEEP_DESCRIPTOR;
        }
        if (!quarantined()) receipt = CLOSE_PENDING;
        return Action.RETRY;
    }

    public void descriptorFailed(Handle handle) {
        handle.status = CLOSE_FAILED;
        quarantine(CLOSE_FAILED, "USB 文件描述符关闭未确认，请彻底退出应用后重新启动");
    }
}
