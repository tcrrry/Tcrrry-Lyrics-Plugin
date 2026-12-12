package com.tcrrry.playbackintent;

import android.app.Activity;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginObservation;
import dev.amenhancer.plugin.api.PluginObserver;
import dev.amenhancer.plugin.api.PluginRegistration;

/** Observes native button clicks and Compose/list taps without replacing host listeners. */
final class PlaybackIntentClickObserver {
    private final PlaybackIntentClickGate gate;
    private final Runnable onUserAction;
    private final ThreadLocal<java.util.ArrayDeque<Long>> calls = new ThreadLocal<>();
    private volatile boolean active;
    private float downX, downY;
    private boolean trackingTap;
    private int cachedTouchSlopPx = -1;

    PlaybackIntentClickObserver(PlaybackIntentClickGate gate, Runnable onUserAction) { this.gate = gate; this.onUserAction = onUserAction; }
    void start() { active = true; }
    void stop() { active = false; trackingTap = false; gate.clear(); calls.remove(); }

    void register(PluginContext context, java.util.List<PluginRegistration> registrations) throws Exception {
        PluginObserver viewObserver = new PluginObserver() {
            @Override public void before(PluginObservation call) {
                if (!active || !(call.getReceiver() instanceof View)) return;
                View view = (View) call.getReceiver();
                java.util.ArrayDeque<Long> stack = calls.get();
                if (stack == null) { stack = new java.util.ArrayDeque<>(); calls.set(stack); }
                String name = resourceName(view);
                boolean target = isTarget(view);
                long id = 0L;
                // An outer click can delegate to the real collection button via callOnClick.
                // If an ancestor already authorized this action, never arm it a second time.
                if (target && stack.stream().noneMatch(token -> token != 0L)) {
                    onUserAction.run();
                    id = gate.click(true);
                } else if (stack.isEmpty() && !isNonPlaybackControl(name)) {
                    // Record general list/track clicks without wiping any already-prepared async queue request.
                    id = gate.tap();
                }
                stack.push(id);
            }
            @Override public void after(PluginObservation call) {
                java.util.ArrayDeque<Long> stack = calls.get();
                if (stack == null || stack.isEmpty()) return;
                long id = stack.pop();
                if (id != 0 && (call.getThrowable() != null || Boolean.FALSE.equals(call.getResult()))) gate.cancel(id);
                if (stack.isEmpty()) calls.remove();
            }
        };
        registrations.add(context.getHooks().observe(View.class.getDeclaredMethod("performClick"), viewObserver));
        registrations.add(context.getHooks().observe(View.class.getDeclaredMethod("callOnClick"), viewObserver));

        // Capture Compose / custom-touch taps on 1629+ album/playlist buttons and track rows (zero-alloc on main thread).
        registrations.add(context.getHooks().observe(
                Activity.class.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class),
                new PluginObserver() {
                    @Override public void before(PluginObservation call) {
                        if (!active || Looper.myLooper() != Looper.getMainLooper()) return;
                        Object[] args = call.getArguments();
                        if (args == null || args.length == 0 || !(args[0] instanceof MotionEvent)) return;
                        MotionEvent event = (MotionEvent) args[0];
                        if (cachedTouchSlopPx < 0) {
                            int slop = ViewConfiguration.get(context.getApplication()).getScaledTouchSlop();
                            cachedTouchSlopPx = slop > 0 ? slop : 24;
                        }
                        switch (event.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                downX = event.getRawX();
                                downY = event.getRawY();
                                trackingTap = true;
                                break;
                            case MotionEvent.ACTION_POINTER_DOWN:
                            case MotionEvent.ACTION_CANCEL:
                                trackingTap = false;
                                break;
                            case MotionEvent.ACTION_MOVE:
                                if (trackingTap) {
                                    float dx = Math.abs(event.getRawX() - downX);
                                    float dy = Math.abs(event.getRawY() - downY);
                                    if (dx > cachedTouchSlopPx || dy > cachedTouchSlopPx) {
                                        trackingTap = false;
                                    }
                                }
                                break;
                            case MotionEvent.ACTION_UP:
                                if (trackingTap) {
                                    float dx = event.getRawX() - downX;
                                    float dy = event.getRawY() - downY;
                                    if ((dx * dx) + (dy * dy) <= (float) cachedTouchSlopPx * cachedTouchSlopPx) {
                                        gate.tap();
                                    }
                                    trackingTap = false;
                                }
                                break;
                            default:
                                break;
                        }
                    }
                }));
    }

    long authorizeAlbumCommand() {
        if (!active) return 0L;
        onUserAction.run();
        return gate.click(true);
    }

    static boolean isNonPlaybackControl(String name) {
        return "btn_back".equals(name)
                || "player_queue".equals(name)
                || "player_lyrics".equals(name)
                || "player_dismiss".equals(name)
                || "mini_player".equals(name)
                || "mini_player_container".equals(name)
                || "mini_player_artwork".equals(name)
                || "toolbar".equals(name)
                || "navigation_bar_item".equals(name)
                || "bottom_navigation".equals(name)
                || "button_repeat".equals(name)
                || "button_shuffle".equals(name)
                || "button_autoplay".equals(name);
    }

    private static String resourceName(View view) {
        if (view.getId() == View.NO_ID) return "";
        try {
            String pkg = view.getResources().getResourcePackageName(view.getId());
            if (!"com.apple.android.music".equals(pkg) && !"com.tcrrry.ampplyrics.coexist".equals(pkg)) return "";
            return view.getResources().getResourceEntryName(view.getId());
        } catch (android.content.res.Resources.NotFoundException ignored) { return ""; }
    }

    static boolean isTarget(View view) {
        String name = resourceName(view);
        boolean group = false;
        ViewParent parent = view.getParent();
        while (parent instanceof View) {
            String parentName = resourceName((View) parent);
            if ("button_group_play_shuffle".equals(parentName) || "button_group_play_shuffle_action".equals(parentName)
                    || "playback_buttons".equals(parentName) || "playback_buttons_uber".equals(parentName)) {
                group = true; break;
            }
            parent = parent.getParent();
        }
        return PlaybackIntentClickGate.isTarget(name, group);
    }
}
