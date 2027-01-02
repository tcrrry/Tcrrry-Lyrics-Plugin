package com.tcrrry.audioenhancer;

import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A group of registrations has one logical lifetime. A throwing close does not
 * certify removal, and must not prevent retirement attempts for other members.
 *
 * Native/host resource retirement is independent of this group. In particular
 * AM++ can invalidate its parent scope before our cleanup is called.
 */
final class HookGroup implements AutoCloseable {
    private enum Stage { OPEN, CLOSING, UNCERTAIN }
    // A module may discard its HookGroup after failed teardown. Keep one
    // retirement receipt for the exact AM++ context, independent of that module.
    // Weak identity avoids retaining expired host contexts or equating two scopes.
    private static final List<ScopeReceipt> scopes = new ArrayList<>();
    private static final class ScopeReceipt {
        final WeakReference<Object> context;
        volatile boolean uncertain;
        ScopeReceipt(Object context) { this.context = new WeakReference<>(context); }
    }
    private static synchronized ScopeReceipt receipt(Object context) {
        if (context == null) return new ScopeReceipt(null); // isolated fixture
        ScopeReceipt result = null;
        for (int i = scopes.size() - 1; i >= 0; i--) {
            ScopeReceipt current = scopes.get(i);
            Object owner = current.context.get();
            if (owner == null) scopes.remove(i);
            else if (owner == context) result = current;
        }
        if (result != null) return result;
        ScopeReceipt created = new ScopeReceipt(context);
        scopes.add(created);
        return created;
    }
    private final ScopeReceipt scope;
    HookGroup() { this(null); }
    HookGroup(Object context) { scope = receipt(context); }
    static boolean installBlocked(Object context) { return receipt(context).uncertain; }
    private final List<PluginRegistration> entries = new ArrayList<>();
    private volatile Stage stage = Stage.OPEN;
    private boolean batchInFlight;
    private int rejectedInFlight;
    // The receipt remains sticky until a new host lifetime. There is no API v2
    // proof that a registration throwing during close did or did not finish.
    private Throwable unconfirmed;

    boolean closeUnconfirmed() { return stage != Stage.OPEN; }

    // Called before invoking the host's registration API. add() also checks
    // the receipt, since retirement can start between this check and return.
    void requireInstallAllowed() {
        if (stage != Stage.OPEN || scope.uncertain)
            throw new IllegalStateException("Hook cleanup unconfirmed; restart the host before installing again");
    }

    private void publishStageLocked() {
        stage = unconfirmed != null ? Stage.UNCERTAIN
                : batchInFlight || rejectedInFlight != 0 ? Stage.CLOSING : Stage.OPEN;
    }

    private void remember(Throwable error) {
        scope.uncertain = true;
        if (unconfirmed == null) unconfirmed = error;
        else if (unconfirmed != error) unconfirmed.addSuppressed(error);
    }

    void add(PluginRegistration registration) {
        Objects.requireNonNull(registration);
        synchronized (this) {
            if (stage == Stage.OPEN && !scope.uncertain) {
                entries.add(registration);
                return;
            }
            rejectedInFlight++;
            publishStageLocked();
        }
        // Registration may have been created before the group became blocked.
        // It is not admitted to this generation; retire it without holding our lock.
        RuntimeException rejected = new IllegalStateException("Hook cleanup unconfirmed; restart the host before installing again");
        boolean completed = false;
        try {
            registration.close();
            completed = true;
        } catch (RuntimeException | LinkageError error) {
            synchronized (this) { remember(error); }
            rejected.addSuppressed(error);
            completed = true;
        } finally {
            synchronized (this) {
                if (!completed) remember(new IllegalStateException("Rejected registration cleanup interrupted"));
                rejectedInFlight--;
                publishStageLocked();
            }
        }
        throw rejected;
    }

    @Override public void close() {
        final List<PluginRegistration> batch;
        synchronized (this) {
            if (stage == Stage.CLOSING)
                throw new IllegalStateException("Hook cleanup still in progress");
            if (stage == Stage.UNCERTAIN)
                throw new IllegalStateException("Previous hook cleanup unconfirmed; restart the host", unconfirmed);
            if (entries.isEmpty()) return;
            batchInFlight = true;
            publishStageLocked();
            batch = new ArrayList<>(entries);
            entries.clear();
        }
        // close is allowed to enter host code. Do not hold the group monitor
        // across it, and never skip another registration on a recoverable fault.
        boolean completed = false;
        try {
            for (int i = batch.size() - 1; i >= 0; i--) {
                try {
                    batch.get(i).close();
                } catch (RuntimeException | LinkageError error) {
                    synchronized (this) { remember(error); }
                }
            }
            completed = true;
        } finally {
            synchronized (this) {
                if (!completed) remember(new IllegalStateException("Hook batch cleanup interrupted"));
                batchInFlight = false;
                // A rejected concurrent registration may also still be in teardown.
                publishStageLocked();
            }
        }
        synchronized (this) {
            if (stage == Stage.UNCERTAIN)
                throw new IllegalStateException("Hook cleanup unconfirmed; restart the host", unconfirmed);
            if (stage == Stage.CLOSING)
                throw new IllegalStateException("Hook cleanup still in progress");
        }
    }
}
