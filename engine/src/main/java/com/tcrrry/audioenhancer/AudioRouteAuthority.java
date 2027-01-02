package com.tcrrry.audioenhancer;

import com.tcrrry.audioenhancer.host.AudioTrackHostTargets;
import com.tcrrry.audioenhancer.host.UsbExoHostHooks;
import com.tcrrry.audioenhancer.usb.model.UsbRouteTypes;
import com.tcrrry.audioenhancer.usb.model.UsbRoutePhaseStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbRouteTicketStateMachine;
import com.tcrrry.audioenhancer.usb.model.UsbRouteTicketStateMachine.Kind;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import dev.amenhancer.plugin.api.*;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One process-local authority for ownership of media AudioTracks across native,
 * system-mixer and plugin-exclusive output. USB transport receipts and physical
 * attachment identity remain the device controller's responsibility.
 *
 * Creation/play/release observation stays installed from plugin load. No PCM
 * hook runs in ordinary native playback unless a revoked ticket still needs its
 * guard. A track created wholly inside one direct handoff can join only that
 * exact grant, through a checked USB session. A previous owner cannot cease
 * blocking a transition just by being paused,
 * stopped, forgotten by GC, or getting a normal void return from a Hook.
 */
final class AudioRouteAuthority implements AutoCloseable, UsbRouteTypes {
    private static final class Ticket {
        final WeakReference<AudioTrack> track;
        final UsbRouteTicketStateMachine state;
        volatile UsbExclusiveOutput.PendingTrack pending;
        long rebuiltForGeneration = -1L;
        // The exact logical ticket also holds the atomic physical-platform
        // reservation when an EXCLUSIVE-generation track passes through.
        UsbAudioDeviceController rawPlatformLease;
        Ticket(AudioTrack t, long generation, Mode mode, boolean blocked, boolean mayOwnPcm) {
            this.track = new WeakReference<>(t);
            this.state = new UsbRouteTicketStateMachine(generation, mode, blocked, mayOwnPcm, platformInitialized(t));
        }
        boolean ownsResources() { return state.ownsResources(rawPlatformLease != null); }
    }
    private record Entry(Ticket ticket, long deferredPlaySeq) {}
    private record Creation(long generation, Mode mode, boolean admissible, boolean pendingDirect) {}

    private final PluginContext runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager manager;
    private final HookGroup lifetime, gate;
    private final ArrayList<Ticket> tickets = new ArrayList<>();
    // Native-mode observations use weak references so GC/finalization is never blocked.
    private final IdentityHashMap<AudioTrack, Ticket> guarded = new IdentityHashMap<>();
    private final ThreadLocal<ArrayDeque<Creation>> creations = ThreadLocal.withInitial(ArrayDeque::new);
    private final AtomicBoolean updatePosted = new AtomicBoolean();
    private final AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            if (AudioTrackHostTargets.classifyPlaybackConfigs(configs) == 0) synchronized (AudioRouteAuthority.this) {
                if (installed && route.observationEpoch() == 0L) route.confirmQuietBaseline(0L);
            }
            changed();
        }
    };
    private Runnable onChange;
    private volatile UsbExclusiveOutput exclusive;
    private UsbAudioDeviceController physical;
    private final UsbRoutePhaseStateMachine route = new UsbRoutePhaseStateMachine();
    private boolean installed, gateInstalled, callbackRegistered, closeRequested;
    private long gateQuietSinceNs;
    private long liveSwitchDeadlineNs;
    private static final long LOCAL_GATE_QUIET_NS = 350_000_000L;
    private static final long LIVE_SWITCH_DEFER_NS = 2_500_000_000L;

    AudioRouteAuthority(PluginContext runtime) {
        this.runtime = runtime;
        lifetime = new HookGroup(runtime);
        gate = new HookGroup(runtime);
        manager = (AudioManager) runtime.getApplication().getSystemService(Context.AUDIO_SERVICE);
    }

    synchronized void setListener(Runnable next, UsbExclusiveOutput direct,
                                  UsbAudioDeviceController deviceAuthority) {
        onChange = next; exclusive = direct; physical = deviceAuthority;
    }

    void installAndProbe() {
        install();
        long epoch;
        synchronized (this) {
            if (!installed || route.trustedBaseline()) return;
            epoch = route.observationEpoch();
        }
        try {
            if (AudioTrackHostTargets.classifyPlaybackConfigs(manager.getActivePlaybackConfigurations()) == 0) {
                synchronized (this) { if (installed) route.confirmQuietBaseline(epoch); }
            }
        } catch (RuntimeException | LinkageError ignored) {}
    }

    synchronized void install() {
        if (installed) return;
        lifetime.requireInstallAllowed();
        if (closeRequested) throw new IllegalStateException("USB 路由观察器已关闭");
        try {
            if (manager == null) throw new IllegalStateException("AudioManager unavailable");
            PluginHooks hooks = runtime.getHooks();
            PluginObserver create = new PluginObserver() {
                @Override public void before(PluginObservation call) { beginCreation(); }
                @Override public void after(PluginObservation call) {
                    Object made = call.getResult() instanceof AudioTrack ? call.getResult() : call.getReceiver();
                    finishCreation(made instanceof AudioTrack ? (AudioTrack) made : null, call.getThrowable());
                }
            };
            lifetime.add(hooks.observe(AudioTrackHostTargets.attributesConstructor(),
                    PluginHooks.PRIORITY_HIGHEST, create));
            lifetime.add(hooks.observe(AudioTrackHostTargets.builder("build"),
                    PluginHooks.PRIORITY_HIGHEST, create));
            lifetime.add(hooks.intercept(AudioTrackHostTargets.track("play"),
                    PluginHooks.PRIORITY_HIGHEST, false, chain -> operate(chain, true)));
            lifetime.add(hooks.intercept(AudioTrackHostTargets.track("release"),
                    PluginHooks.PRIORITY_HIGHEST, false, chain -> {
                        AudioTrack track = (AudioTrack) chain.getThisObject();
                        Object result = chain.proceed();
                        if (platformReleased(track)) confirmedRelease(track);
                        return result;
                    }));
            manager.registerAudioPlaybackCallback(playback, main);
            callbackRegistered = true; installed = true; route.hookStatus(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            try { lifetime.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            installed = false;
            route.hookStatus("未能安装连续音轨生命周期监听，USB 接管未启动");
            throw new IllegalStateException(route.failure(), e);
        }
    }

    // Install only while USB mode/transition exists. Normal native audio writes
    // are unhooked. Keep this ahead of converters/direct writes.
    private synchronized void installGate() {
        if (gate.closeUnconfirmed()) throw new IllegalStateException("音轨写入监听卸载未确认，请重启 Apple Music");
        if (gateInstalled) return;
        gate.requireInstallAllowed();
        try {
            PluginHooks hooks = runtime.getHooks();
            // Preserve controls for a new sink constructed while the old one
            // drains, before the exclusive engine's own hooks are installed.
            for (String name : new String[]{"pause", "stop", "flush", "setVolume", "setStereoVolume"}) {
                Class<?>[] params = name.equals("setVolume") ? new Class<?>[]{float.class}
                        : name.equals("setStereoVolume") ? new Class<?>[]{float.class, float.class}
                        : new Class<?>[0];
                gate.add(hooks.intercept(AudioTrackHostTargets.track(name, params),
                        PluginHooks.PRIORITY_HIGHEST, false, chain -> {
                            UsbExclusiveOutput.PendingTrack pending;
                            synchronized (AudioRouteAuthority.this) {
                                Ticket t = find((AudioTrack) chain.getThisObject());
                                if (t != null) t.state.onControl(name);
                                pending = t != null ? t.pending : null;
                            }
                            if (pending != null && pending.control(name, chain)) return null;
                            return chain.proceed();
                        }));
            }
            gate.add(hooks.intercept(AudioTrackHostTargets.track("write", ByteBuffer.class,
                    int.class, int.class), PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            gate.add(hooks.intercept(AudioTrackHostTargets.track("write", ByteBuffer.class,
                    int.class, int.class, long.class), PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            for (Class<?> type : new Class<?>[]{byte[].class, short[].class, float[].class}) {
                if (type != float[].class) gate.add(hooks.intercept(
                        AudioTrackHostTargets.track("write", type, int.class, int.class),
                        PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
                gate.add(hooks.intercept(AudioTrackHostTargets.track("write", type, int.class, int.class, int.class),
                        PluginHooks.PRIORITY_HIGHEST, false, c -> operate(c, false)));
            }
            UsbExoHostHooks.deoptimizeHotAudioTargets(runtime);
            UsbExoHostHooks.installDefaultAudioSinkLiveSwitchHooks(
                    runtime, PluginHooks.PRIORITY_HIGHEST, this::evaluateLiveSwitch, gate::add);
            gateInstalled = true;
            gateQuietSinceNs = System.nanoTime();
            for (Ticket ticket : tickets) {
                AudioTrack track = ticket.track.get();
                if (track != null) guarded.put(track, ticket);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            try { gate.close(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            // Unknown deregistration can leave an interceptor alive. Preserve
            // ticket ownership and forbid another USB installation; native
            // steady-state operations can still traverse any remaining gate.
            gateInstalled = gate.closeUnconfirmed();
            if (gateInstalled) for (Ticket ticket : tickets) {
                AudioTrack track = ticket.track.get();
                if (track != null) guarded.put(track, ticket);
            }
            throw new IllegalStateException("USB 写入准入监听未能安装", e);
        }
    }

    synchronized long request(Mode target) {
        if (route.phase() == Phase.CLOSED || closeRequested) throw new IllegalStateException("USB 路由已关闭");
        if (route.phase() == Phase.STABLE && target == route.actual()) return route.generation();
        if (!installed) install();
        // Before revoking admission, ensure writes cannot escape between mode hooks.
        installGate();
        // Native writes before play can fill a stopped AudioTrack, but cannot
        // render without play(). Seal those objects behind the gate. If a
        // play escaped observation, conservatively retain the actual owner.
        if (route.actual() == Mode.NATIVE) for (Ticket t : tickets) {
            AudioTrack track = t.track.get();
            if (t.state.mode() == Mode.NATIVE && !t.state.mayOwnPcm() && !t.state.blocked()
                    && !t.state.released() && track != null && alreadyStarted(track)) t.state.markMayOwnPcm();
        }
        liveSwitchDeadlineNs = System.nanoTime() + LIVE_SWITCH_DEFER_NS;
        return route.request(target);
    }

    private UsbExoHostHooks.LiveSwitchDirective evaluateLiveSwitch(AudioTrack track, boolean fromPlay) {
        synchronized (this) {
            Phase phase = route.phase();
            if (closeRequested || (phase != Phase.QUIESCING && phase != Phase.STARTING)) {
                return UsbExoHostHooks.LiveSwitchDirective.PASS_THROUGH;
            }
            long gen = route.generation();
            if (track != null) {
                Ticket t = find(track);
                boolean blocking = t != null
                        ? (t.ownsResources() && t.state.generation() < gen && !t.state.released())
                        : (isMedia(track) && !platformReleased(track));
                if (blocking) {
                    if (t != null) {
                        if (t.rebuiltForGeneration == gen) {
                            return fromPlay
                                    ? UsbExoHostHooks.LiveSwitchDirective.PASS_THROUGH
                                    : UsbExoHostHooks.LiveSwitchDirective.DEFER;
                        }
                        t.rebuiltForGeneration = gen;
                    }
                    long now = System.nanoTime();
                    if (liveSwitchDeadlineNs < now + 1_800_000_000L) {
                        liveSwitchDeadlineNs = now + 1_800_000_000L;
                    }
                    return UsbExoHostHooks.LiveSwitchDirective.FLUSH_AND_DEFER;
                }
            }
            if (!fromPlay && track == null && System.nanoTime() < liveSwitchDeadlineNs) {
                return UsbExoHostHooks.LiveSwitchDirective.DEFER;
            }
            return UsbExoHostHooks.LiveSwitchDirective.PASS_THROUGH;
        }
    }

    synchronized void fail(long token, String message) {
        route.fail(token, message);
    }

    synchronized Mode mode() { return route.actual(); }
    synchronized Mode desired() { return route.desired(); }
    synchronized Phase phase() { return route.phase(); }
    synchronized boolean awaitingLateRelease() { return route.awaitingLateRelease(); }
    synchronized long generation() { return route.generation(); }
    synchronized boolean hasUnconfirmedHooks() {
        return gate.closeUnconfirmed() || lifetime.closeUnconfirmed();
    }

    synchronized boolean canPrepare(long token) {
        return route.quiescent(token) && (route.nativeOnly() || !hasUnretiredOwners());
    }

    // Once the common gate is installed a never-admitted USB deck needs only
    // its revocation, not a permanent child session. Freeze identities before
    // inspecting the engine so the two monitors are never held together.
    synchronized List<AudioTrack> sealDormantTracks(long token) {
        if (!gateInstalled || route.generation() != token || route.phase() != Phase.QUIESCING) return java.util.Collections.emptyList();
        List<AudioTrack> sealed = new ArrayList<>();
        for (Ticket ticket : tickets) {
            if (ticket.state.mode() != Mode.EXCLUSIVE || ticket.state.released() || ticket.ownsResources()) continue;
            AudioTrack track = ticket.track.get();
            if (track == null) continue;
            ticket.state.revokeAdmission();
            sealed.add(track);
        }
        return sealed;
    }

    synchronized boolean beginSetup(long token) {
        if (!canPrepare(token)) return false;
        if (route.phase() == Phase.STARTING) return true;
        // Old preloaded tracks with no possible PCM still get a dormant lease,
        // never a new grant based on their earlier creation. A cancelled enable
        // returning to native may keep genuinely original native owners.
        if (!route.nativeOnly())
            for (Ticket t : tickets) if (!t.state.mayOwnPcm() && !t.state.released()) t.state.revokeAdmission();
        return route.start(token);
    }

    // AudioManager rows are anonymous; require a quiet media boundary until
    // continuous local observation is proven (or after observation loss / mixer).
    boolean platformReady() {
        boolean requireQuiet, trusted, localGateQuiet;
        long epoch;
        synchronized (this) {
            requireQuiet = route.requireQuiet();
            trusted = route.trustedBaseline();
            epoch = route.observationEpoch();
            boolean ownersPending = hasUnretiredOwners();
            if (ownersPending) gateQuietSinceNs = System.nanoTime();
            localGateQuiet = installed && gateInstalled && route.desired() == Mode.EXCLUSIVE
                    && route.idle() && !ownersPending
                    && gateQuietSinceNs > 0L
                    && (System.nanoTime() - gateQuietSinceNs) >= LOCAL_GATE_QUIET_NS;
        }
        String wait = null;
        try {
            int state = AudioTrackHostTargets.classifyPlaybackConfigs(manager.getActivePlaybackConfigurations());
            if (state < 0) wait = "系统返回的播放状态不完整，正在自动复查";
            else if (state == 0) {
                synchronized (this) { if (installed) route.confirmQuietBaseline(epoch); }
            } else if (requireQuiet) {
                if (localGateQuiet) {
                    synchronized (this) { if (installed) route.confirmQuietBaseline(epoch); }
                } else {
                    wait = trusted ? "正在等待系统媒体播放停止，请暂停其他播放器"
                            : "正在等待旧音轨释放，请先暂停或切歌";
                }
            }
        } catch (RuntimeException | LinkageError error) {
            wait = "无法读取系统播放状态，正在自动复查";
            if (!wait.equals(route.platformWait())) runtime.log("USB 无法查询系统播放状态", error);
        }
        route.platformWait(wait);
        return wait == null;
    }

    boolean commit(long token) {
        Mode target;
        synchronized (this) {
            if (!canPrepare(token) || route.phase() != Phase.STARTING) return false;
            target = route.desired();
        }
        // Never call Binder while holding the gate lock.
        if (target != Mode.NATIVE && !platformReady()) return false;
        synchronized (this) {
            if (!canPrepare(token) || route.phase() != Phase.STARTING || route.desired() != target) return false;
            if (!route.commit(token)) return false;
            if (target == Mode.EXCLUSIVE) for (Ticket t : tickets) {
                if (t.pending != null) t.state.unblockCommittedPending(token, t.rawPlatformLease != null);
            }
            detachGateIfIdle();
            return true;
        }
    }

    private boolean hasUnretiredOwners() {
        // Do not drop a lost native reference as a release receipt. The active
        // playback check in commit plus gating of future unknown operations is
        // the independent proof required for a mode that claims USB.
        for (int i = tickets.size() - 1; i >= 0; i--) {
            Ticket t = tickets.get(i);
            if (t.track.get() == null && t.state.inFlight() == 0) {
                // Never discard a physical lease just because a weak Java
                // reference disappeared. Native-only lost observations have
                // the independent platform-idle + admission gate boundary.
                if (t.rawPlatformLease != null) return true;
                if (t.ownsResources()) route.observationLost();
                tickets.remove(i);
            } else if (t.ownsResources()) return true;
        }
        return false;
    }

    synchronized String notice() {
        if (route.failure() != null) return route.failure();
        if (awaitingLateRelease()) return "发现启动前的旧音轨，正在自动复查释放状态";
        if (route.phase() == Phase.STABLE) return null;
        if (route.phase() == Phase.CLOSED) return "USB 路由已关闭";
        if (route.creating()) return "等待播放器完成音轨创建，正在自动复查";
        if (route.writing()) return "等待播放器完成音频写入，正在自动复查";
        for (Ticket t : tickets) {
            if (t.ownsResources()) return "Apple Music 仍持有旧音轨，正在自动复查。可停止播放后重新选歌";
        }
        if (route.platformWait() != null) return route.platformWait();
        return "正在切换音频输出";
    }

    synchronized void beginCreation() {
        route.beginCreation();
        boolean pending = route.desired() == Mode.EXCLUSIVE && exclusive != null && !closeRequested
                && (route.phase() == Phase.QUIESCING || route.phase() == Phase.STARTING);
        creations.get().push(new Creation(route.generation(), pending ? Mode.EXCLUSIVE : route.actual(),
                route.phase() == Phase.STABLE && (!closeRequested || route.actual() == Mode.NATIVE), pending));
    }

    void finishCreation(AudioTrack track, Throwable error) {
        boolean media = error == null && isMedia(track);
        synchronized (this) {
            ArrayDeque<Creation> list = creations.get();
            Creation creation = list.poll();
            if (list.isEmpty()) creations.remove();
            if (creation == null) return;
            route.finishCreation();
            if (media && !platformReleased(track)) {
                boolean eligible = creation.admissible() && creation.generation() == route.generation()
                        && route.phase() == Phase.STABLE && (!closeRequested || route.actual() == Mode.NATIVE);
                boolean pending = creation.pendingDirect() && creation.generation() == route.generation()
                        && route.desired() == Mode.EXCLUSIVE && !closeRequested;
                Ticket existing = find(track);
                if (existing == null) {
                    if (!gateInstalled) {
                        tickets.removeIf(t -> {
                            if (t.track.get() != null) return false;
                            if (t.rawPlatformLease != null || t.state.inFlight() != 0) return false;
                            if (t.ownsResources()) route.observationLost();
                            return true;
                        });
                    }
                    Ticket ticket = new Ticket(track, creation.generation(), creation.mode(), !eligible,
                            eligible && creation.mode() == Mode.NATIVE && alreadyStarted(track));
                    if (pending && ticket.state.initializedObserved() && !alreadyStarted(track))
                        ticket.pending = new UsbExclusiveOutput.PendingTrack();
                    if (creation.mode() == Mode.NATIVE) ticket.state.setKind(Kind.PLATFORM);
                    tickets.add(ticket);
                    if (gateInstalled) guarded.put(track, ticket);
                } else {
                    existing.state.observeInitialized(platformInitialized(track));
                    if (!eligible) {
                        existing.state.revokeAdmission();
                        if (!pending || existing.state.generation() != creation.generation()) existing.pending = null;
                    }
                }
            }
            detachGateIfIdle();
        }
        changed();
    }

    private Ticket find(AudioTrack track) {
        if (gateInstalled) {
            Ticket t = guarded.get(track);
            if (t != null) return t;
        }
        for (Ticket t : tickets) if (t.track.get() == track) return t;
        return null;
    }

    static boolean platformInitialized(AudioTrack track) { return AudioTrackHostTargets.isInitialized(track); }
    private static boolean isMedia(AudioTrack track) { return AudioTrackHostTargets.isMedia(track); }
    private static boolean alreadyStarted(AudioTrack track) { return AudioTrackHostTargets.alreadyStarted(track); }
    static boolean platformReleased(AudioTrack track) { return AudioTrackHostTargets.isReleased(track); }

    // Shared concrete release receipt for the two engines. Called only *after*
    // the downstream release path; it needn't have executed the actual method.
    static boolean flushReceipt(int beforeHead, int afterHead, boolean emptyBefore,
                                int beforeState, int afterState, boolean initialized) {
        if (!initialized || beforeState != afterState
                || (beforeState != AudioTrack.PLAYSTATE_PAUSED && beforeState != AudioTrack.PLAYSTATE_STOPPED))
            return false;
        return emptyBefore || beforeHead != 0 && afterHead == 0;
    }

    /** Non-null entry reserves an operation; null means bypass (non-media); DENIED is explicit. */
    private static final Ticket DENIED = new Ticket(null, -1, Mode.NATIVE, true, false);
    private static final Ticket LATE_OWNER = new Ticket(null, -1, Mode.NATIVE, true, false);
    private static final Entry DENIED_ENTRY = new Entry(DENIED, 0L);
    private static final Entry LATE_OWNER_ENTRY = new Entry(LATE_OWNER, 0L);

    private Entry enter(AudioTrack track, boolean play) {
        // Resolve managed ownership before authority lock (child maps have own locks).
        boolean managed;
        UsbExclusiveOutput direct = exclusive;
        try { managed = direct != null && direct.managesTrack(track); }
        catch (RuntimeException | LinkageError error) { return DENIED_ENTRY; }
        synchronized (this) {
            Ticket ticket = find(track);
            if (ticket == null) {
                if (!isMedia(track)) return null;
                gateQuietSinceNs = System.nanoTime();
                boolean canObserve = route.phase() == Phase.STABLE && route.actual() == Mode.NATIVE;
                if (platformReleased(track)) return canObserve ? null : DENIED_ENTRY;
                boolean priorOwner = canObserve || alreadyStarted(track);
                ticket = new Ticket(track, route.generation(), Mode.NATIVE, !canObserve, priorOwner);
                if (!ticket.state.initializedObserved() && platformReleased(track)) return canObserve ? null : DENIED_ENTRY;
                ticket.state.setKind(Kind.PLATFORM);
                tickets.add(ticket);
                if (gateInstalled) guarded.put(track, ticket);
                if (priorOwner && !canObserve && route.phase() == Phase.STABLE) {
                    ticket.state.markLateOwner();
                    route.lateOwner();
                    return LATE_OWNER_ENTRY;
                }
            }
            if (ticket.state.blocked() || ticket.state.released() || route.phase() == Phase.CLOSED) {
                if (play && ticket.pending != null && ticket.state.generation() == route.generation()
                        && !ticket.state.released()
                        && (route.phase() == Phase.QUIESCING || route.phase() == Phase.STARTING))
                    ticket.pending.play = true;
                return DENIED_ENTRY;
            }
            if (route.phase() != Phase.STABLE
                    && (!ticket.state.mayOwnPcm() || ticket.state.generation() >= route.generation()))
                return DENIED_ENTRY;
            Kind next;
            if (ticket.state.mode() == Mode.EXCLUSIVE) {
                if (ticket.pending != null
                        && (ticket.state.inFlight() != 0 || route.generation() != ticket.state.generation()))
                    return DENIED_ENTRY;
                next = managed || ticket.pending != null ? Kind.CONTROLLED : Kind.PLATFORM;
                if (ticket.state.kind() != Kind.UNDECIDED && ticket.state.kind() != next) return DENIED_ENTRY;
                for (Ticket other : tickets) {
                    if (other == ticket || !other.ownsResources()) continue;
                    if (other.state.kind() != Kind.UNDECIDED && other.state.kind() != next) {
                        if (play && ticket.state.recordConflictingPlay(
                                ticket.pending != null, managed, route.phase(), route.generation(), next)) {
                            ticket.pending.play = true;
                        }
                        return DENIED_ENTRY;
                    }
                }
                if (next == Kind.PLATFORM && ticket.rawPlatformLease == null) {
                    if (physical == null || !physical.reserveRawPlatform(ticket)) return DENIED_ENTRY;
                    ticket.rawPlatformLease = physical;
                }
            } else next = Kind.PLATFORM;
            long deferredPlaySeq = ticket.state.enter(next, play, ticket.pending != null, route.generation());
            route.enter();
            return new Entry(ticket, deferredPlaySeq);
        }
    }

    private synchronized boolean confirmDeferredPlay(Ticket ticket, long deferredPlaySeq) {
        return ticket.state.confirmDeferredPlay(deferredPlaySeq, route.phase(), route.generation());
    }

    private Object operate(PluginChain chain, boolean play) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        Entry entry = enter(track, play);
        if (entry == null) return chain.proceed();
        Ticket ticket = entry.ticket();
        if (ticket == LATE_OWNER || ticket == DENIED) {
            if (ticket == LATE_OWNER) changed();
            return play ? null : AudioTrack.ERROR_DEAD_OBJECT;
        }
        try {
            UsbExclusiveOutput.PendingTrack pending = ticket.pending;
            if (pending != null) {
                UsbExclusiveOutput direct = exclusive;
                boolean attached = direct != null && direct.attachPendingTrack(track, pending);
                synchronized (this) {
                    if (!attached || ticket.pending != pending || ticket.state.released() || ticket.state.blocked()
                            || route.phase() != Phase.STABLE || route.generation() != ticket.state.generation()) {
                        return play ? null : AudioTrack.ERROR_DEAD_OBJECT;
                    }
                    ticket.pending = null;
                    ticket.state.markMayOwnPcm();
                }
            } else if (entry.deferredPlaySeq() > 0L) {
                UsbExclusiveOutput direct = exclusive;
                if (direct != null) direct.resumeDeferredPlay(track,
                        () -> confirmDeferredPlay(ticket, entry.deferredPlaySeq()));
            }
            return chain.proceed();
        }
        finally {
            boolean wake;
            synchronized (this) {
                if (entry.deferredPlaySeq() > 0L) ticket.state.abortDeferredPlay(entry.deferredPlaySeq());
                ticket.state.leave(); route.leave();
                if (ticket.state.inFlight() == 0 && ticket.state.released()) remove(ticket);
                wake = route.phase() != Phase.STABLE && !route.writing();
                if (wake || closeRequested) detachGateIfIdle();
            }
            if (wake) changed();
        }
    }

    void confirmedRelease(AudioTrack track) {
        boolean late;
        synchronized (this) {
            if (!platformReleased(track)) return;
            Ticket ticket = find(track);
            if (ticket == null || !ticket.state.initializedObserved()) return;
            late = ticket.state.lateOwner();
            ticket.state.markReleased();
            if (ticket.state.inFlight() == 0) remove(ticket);
            detachGateIfIdle();
        }
        changed(late);
    }

    synchronized void reconcileReleased() {
        for (int i = tickets.size() - 1; i >= 0; i--) {
            Ticket t = tickets.get(i);
            AudioTrack track = t.track.get();
            if (t.state.initializedObserved() && t.state.inFlight() == 0 && platformReleased(track)) {
                t.state.markReleased();
                remove(t);
            }
        }
        detachGateIfIdle();
    }

    synchronized void restoreNativeAfterFailedSetup(long token) {
        if (route.canRestore(token) && (route.actual() == Mode.NATIVE || !hasUnretiredOwners())) {
            route.restore(token);
            detachGateIfIdle();
        }
    }

    private void remove(Ticket ticket) {
        if (ticket.state.lateOwner()) route.releaseLateOwner();
        if (ticket.rawPlatformLease != null) {
            ticket.rawPlatformLease.releaseRawPlatform(ticket);
            ticket.rawPlatformLease = null;
        }
        tickets.remove(ticket);
        AudioTrack t = ticket.track.get();
        if (t != null) guarded.remove(t);
    }

    private void detachGateIfIdle() {
        if (gateInstalled && route.phase() == Phase.STABLE && route.actual() == Mode.NATIVE && route.idle()) {
            boolean remaining = false;
            for (int i = tickets.size() - 1; i >= 0; i--) {
                Ticket t = tickets.get(i);
                if (t.state.blocked() && (!t.state.released() || t.ownsResources())) {
                    if (!t.ownsResources()) {
                        AudioTrack track = t.track.get();
                        if (track == null) { tickets.remove(i); continue; }
                        guarded.remove(track);
                    }
                    remaining = true;
                }
            }
            if (remaining) return;
            if (gate.closeUnconfirmed()) {
                route.hookStatus("USB 写入监听卸载未确认，请重启 Apple Music");
                return; // never retry an unconfirmed deregistration
            }
            try { gate.close(); }
            catch (RuntimeException error) {
                route.hookStatus("USB 写入监听卸载未确认，请重启 Apple Music");
                runtime.log("USB write guard cleanup failed", error);
                return;
            }
            gateInstalled = false;
            guarded.clear();
        }
        if (closeRequested && route.phase() == Phase.STABLE && route.actual() == Mode.NATIVE && !gateInstalled) finishClose();
    }

    private void changed() { changed(false); }

    private void changed(boolean refreshStatus) {
        Runnable cb;
        synchronized (this) {
            cb = route.phase() == Phase.CLOSED || route.phase() == Phase.STABLE && !route.awaitingLateRelease() && !refreshStatus
                    ? null : onChange;
        }
        if (cb == null || !updatePosted.compareAndSet(false, true)) return;
        main.post(() -> {
            updatePosted.set(false);
            Runnable current;
            synchronized (AudioRouteAuthority.this) { current = onChange; }
            if (current != null) current.run();
        });
    }

    private void finishClose() {
        if (gate.closeUnconfirmed() || lifetime.closeUnconfirmed()) {
            route.hookStatus("USB 生命周期监听卸载未确认，请重启 Apple Music");
            return;
        }
        if (callbackRegistered) {
            callbackRegistered = false;
            try { manager.unregisterAudioPlaybackCallback(playback); }
            catch (RuntimeException | LinkageError e) { runtime.log("USB playback callback cleanup failed", e); }
        }
        try { lifetime.close(); }
        catch (RuntimeException e) {
            // Remaining native play hooks must continue as normal native, not
            // observe CLOSED and erroneously suppress further play. No USB
            // installation can occur after closeRequested.
            route.hookStatus("USB 生命周期监听卸载未确认，请重启 Apple Music");
            runtime.log("USB lifetime cleanup failed", e);
            return;
        }
        route.close();
        installed = false;
        tickets.clear();
        guarded.clear();
        main.removeCallbacksAndMessages(null);
    }

    @Override public synchronized void close() {
        closeRequested = true;
        detachGateIfIdle(); // never erase revoked live owners during an unresolved transition
    }
}
