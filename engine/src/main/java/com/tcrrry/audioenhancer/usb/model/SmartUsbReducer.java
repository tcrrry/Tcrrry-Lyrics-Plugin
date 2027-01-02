package com.tcrrry.audioenhancer.usb.model;

/** Times are elapsed milliseconds. An unknown playback list never grants resume. */
public final class SmartUsbReducer {
    private SmartUsbReducer() {}
    public enum Action { WAIT, PAUSE, RELEASE, RESUME }
    public record Facts(boolean enabled, boolean playing, boolean paused, boolean external,
            boolean focusLoss, boolean canPause, boolean ownsPause, boolean safeResume,
            long busyMs, long pausedMs, long quietMs) {
        public Facts(boolean enabled, boolean playing, boolean paused, boolean external,
                boolean canPause, boolean ownsPause, boolean safeResume,
                long busyMs, long pausedMs, long quietMs) {
            this(enabled, playing, paused, external, false, canPause, ownsPause, safeResume,
                    busyMs, pausedMs, quietMs);
        }
    }
    /** Sustained unfocused external media/game threshold (avoids false pauses on silent app launch). */
    public static final long UNFOCUSED_EXTERNAL_PAUSE_MS = 1200L;

    public static Action decide(Facts f) {
        if (!f.enabled || (f.playing && f.paused)) return Action.WAIT;
        if (f.paused && (f.external || f.focusLoss || f.pausedMs >= 3000)) return Action.RELEASE;
        if (f.playing && f.canPause && !f.ownsPause) {
            if (f.focusLoss) return Action.PAUSE;
            if (f.external && f.busyMs >= UNFOCUSED_EXTERNAL_PAUSE_MS) return Action.PAUSE;
        }
        if (!f.playing && !f.paused && !f.external && !f.focusLoss && f.ownsPause && f.safeResume && f.quietMs >= 2000)
            return Action.RESUME;
        return Action.WAIT;
    }
}
