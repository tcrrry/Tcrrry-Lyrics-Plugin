package com.tcrrry.audioenhancer.usb.model;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Physical USB identities and framework port ownership. Transitions run under the controller's
 * stateLock. The route generation is also sampled by writers without taking that lock.
 */
public final class UsbAttachmentPortStateMachine {
    public record Port(int id, boolean usbSink, String address) {
        public boolean matches(String path) {
            return usbSink && path != null && !path.isEmpty() && path.equals(address);
        }
    }

    private record Device(long epoch, String path, boolean detached, long latestQuery) {
        Device withQuery(long query) { return new Device(epoch, path, detached, query); }
    }

    // A single entry commits ownership and its physical epoch together.
    private record Owner(int deviceId, long epoch) {}
    private static final Owner RETIRED_PORT = new Owner(-1, 0);
    private static final Owner EXACT_NAME_ONLY = new Owner(-2, 0);
    private final Map<Integer, Device> devices = new HashMap<>();
    private final Map<Integer, Owner> portOwners = new HashMap<>();
    private final Set<String> pendingPortChecks = new HashSet<>();
    private final Set<Integer> authorizedBindings = new HashSet<>();
    private final Set<Integer> ambiguousDetachIds = new HashSet<>();
    private boolean unknownDetachedPorts;
    private long nextAttachmentEpoch, nextPermissionQuery;
    private volatile long routeGeneration;

    public long routeGeneration() { return routeGeneration; }
    public void invalidateRoutes() { routeGeneration++; }

    public void resetIdle() {
        devices.clear();
        portOwners.clear();
        authorizedBindings.clear();
        pendingPortChecks.clear();
        unknownDetachedPorts = false;
        // Preserve the monotonic counters and raw-detach ambiguity across listener lifetimes.
        invalidateRoutes();
    }

    public void listenerGap() {
        ambiguousDetachIds.addAll(devices.keySet());
        devices.replaceAll((id, old) -> new Device(++nextAttachmentEpoch, old.path, old.detached, 0));
        invalidateRoutes();
    }

    public long attachmentEpoch(int id) {
        return devices.computeIfAbsent(id, key -> new Device(++nextAttachmentEpoch, null, false, 0)).epoch;
    }

    public boolean changedPath(int id, String path) {
        Device old = devices.get(id);
        return old != null && old.path != null && !old.path.equals(path);
    }

    /** First enumeration can fill a missing path. Replacement must retire the old owner first. */
    public long observe(int id, String path) {
        if (changedPath(id, path)) throw new IllegalStateException("Replacement needs attach");
        long epoch = attachmentEpoch(id);
        Device old = devices.get(id);
        if (old.path == null) devices.put(id, new Device(epoch, path, old.detached, old.latestQuery));
        return epoch;
    }

    public boolean detached(int id) {
        Device d = devices.get(id);
        return d != null && d.detached;
    }

    public boolean current(int id, String path, long epoch) {
        Device d = devices.get(id);
        return d != null && !d.detached && d.epoch == epoch && path != null && path.equals(d.path);
    }

    public boolean retired(int id, long epoch) {
        Device d = devices.get(id);
        return d != null && (d.detached || d.epoch != epoch);
    }

    private void retireOwnership(int id) {
        authorizedBindings.remove(id);
        portOwners.replaceAll((port, owner) -> owner.deviceId == id ? RETIRED_PORT : owner);
        invalidateRoutes();
    }

    public boolean attach(int id, String path, boolean audioDevice) {
        if (!audioDevice && !devices.containsKey(id)) return false;
        if (devices.containsKey(id)) ambiguousDetachIds.add(id);
        devices.put(id, new Device(++nextAttachmentEpoch, path, false, 0));
        retireOwnership(id);
        return true;
    }

    public boolean acceptsRawDetach(int id, String path, boolean audioDevice) {
        return (audioDevice || devices.containsKey(id)) && !changedPath(id, path);
    }

    // Enumeration can also be empty during kernel rebind. After ID reuse or a listener
    // gap a raw broadcast cannot certify removal of the current file descriptor.
    public boolean confirmedAbsent(int id, boolean absent) {
        return absent && !ambiguousDetachIds.contains(id);
    }

    public boolean detach(int id, String removedPath, long expectedEpoch,
                          boolean physicalConfirmed, List<Port> visible) {
        Device old = devices.get(id);
        if (old == null || old.epoch != expectedEpoch) return false;
        ambiguousDetachIds.add(id);
        devices.put(id, new Device(++nextAttachmentEpoch, old.path, physicalConfirmed || old.detached, 0));
        retireOwnership(id);
        if (removedPath != null && !removedPath.isEmpty()) pendingPortChecks.add(removedPath);
        // Repeat the check at the next pin. Framework publication can lag the broadcast.
        unknownDetachedPorts = true;
        if (visible != null) quarantine(visible);
        return true;
    }

    public long beginPermissionQuery(int id, String path, long epoch) {
        if (!current(id, path, epoch)) return 0;
        long query = ++nextPermissionQuery;
        devices.put(id, devices.get(id).withQuery(query));
        return query;
    }

    public boolean finishPermissionQuery(int id, String path, long epoch, long query) {
        if (query == 0 || !current(id, path, epoch) || devices.get(id).latestQuery != query)
            return false;
        devices.put(id, devices.get(id).withQuery(0));
        return true;
    }

    public void revokeBinding(int id) {
        if (authorizedBindings.remove(id)) invalidateRoutes();
    }

    private void quarantine(List<Port> visible) {
        for (Port port : visible) {
            if (!port.usbSink) continue;
            Owner owner = portOwners.get(port.id);
            if (owner != null && owner != EXACT_NAME_ONLY) continue;
            portOwners.put(port.id, pendingPortChecks.contains(port.address) ? RETIRED_PORT : EXACT_NAME_ONLY);
        }
    }

    public boolean reconcile(long generation, List<Port> visible) {
        if (generation != routeGeneration || visible == null) return false;
        if (unknownDetachedPorts) {
            quarantine(visible);
            pendingPortChecks.clear();
            unknownDetachedPorts = false;
        }
        // Only actual disappearance removes a quarantine. A non-USB record with the
        // same ID is still visible and cannot act as a disappearance receipt.
        portOwners.keySet().removeIf(id -> {
            for (Port port : visible) if (port.id == id) return false;
            return true;
        });
        return true;
    }

    public boolean stalePort(int port, int id, boolean alias) {
        Owner owner = portOwners.get(port);
        if (owner == null) return false;
        if (owner == EXACT_NAME_ONLY) return alias;
        Device d = devices.get(id);
        return owner == RETIRED_PORT || owner.deviceId != id || d == null || owner.epoch != d.epoch;
    }

    /** System mixer captures need no host permission. Exclusive fallback bindings do. */
    public boolean bind(long generation, Port port, int id, String path, long epoch, boolean authorized) {
        if (generation != routeGeneration || !current(id, path, epoch)
                || !port.matches(path) || stalePort(port.id, id, false)) return false;
        portOwners.put(port.id, new Owner(id, epoch));
        if (authorized) authorizedBindings.add(id);
        return true;
    }
}
