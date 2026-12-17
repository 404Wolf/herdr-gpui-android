package dev.herdr.android;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.json.JSONObject;

/**
 * One view's projects.order for each machine it draws (Wolf's order of its groups, repos and
 * PMs, the core's doc), as last read for the profile's connection: keyed by host id and the
 * profile's connection revision, so a retargeted profile starts without the old core's order. A
 * listed read without one (the core's read of it failed, or it has none) keeps the last; a disk
 * copy only fills a slot this revision has not read. Each view owns one and uses it on its main
 * thread; the two views may briefly differ.
 */
final class HostOrders {
    /** An order as read on one connection revision; what a mirror hands the thread that draws it. */
    static final class Seen {
        final String revision;
        final JSONObject order;

        Seen(String revision, JSONObject order) {
            this.revision = revision;
            this.order = order;
        }
    }

    private final Map<String, Seen> slots = new HashMap<>();

    /** A listed read of {@code hostId} on {@code revision}: a new revision drops the old order; null keeps the last. */
    void read(String hostId, String revision, JSONObject order) {
        if (hostId == null || revision == null) return;
        Seen slot = slots.get(hostId);
        if (slot != null && !slot.revision.equals(revision)) slots.remove(hostId);
        if (order != null) slots.put(hostId, new Seen(revision, order));
    }

    /** A disk copy of {@code hostId}'s order, kept under {@code copied}: only for {@code revision}, and only where it read none. */
    void seed(String hostId, String revision, String copied, JSONObject order) {
        if (hostId == null || order == null || revision == null || !revision.equals(copied)) return;
        Seen slot = slots.get(hostId);
        if (slot == null || !slot.revision.equals(revision)) slots.put(hostId, new Seen(revision, order));
    }

    /** {@code hostId}'s order on {@code revision}, or null when none was read on it. */
    JSONObject of(String hostId, String revision) {
        Seen slot = hostId == null ? null : slots.get(hostId);
        return slot != null && Objects.equals(slot.revision, revision) ? slot.order : null;
    }

    /** Forgets machines no longer saved. */
    void keepOnly(Collection<String> hostIds) {
        slots.keySet().retainAll(hostIds);
    }
}
