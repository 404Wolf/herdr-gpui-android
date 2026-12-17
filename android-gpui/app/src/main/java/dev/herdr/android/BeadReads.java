package dev.herdr.android;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/**
 * The Tasks panel's reads of one bead alone (a bead the machine's mirror lacks), one at a time:
 * which bead it reads next, and what a read's answer does. Pure and main-thread confined; the
 * panel sends each {@link Read} on its own thread and hands the answer back to {@link #done}.
 *
 * <p>A read that fails, comes back with nothing, or is too large to keep waits before it is asked
 * again ({@link ReadBackoff}), never back to back. Nothing is read while the connection on screen
 * is unusable; a connection that becomes live again, Wolf opening a bead or tapping its error asks
 * at once. Each read is sent on the connection it was chosen for ({@link Read#connection}), and its
 * answer is dropped when the machine or the connection on screen is another by then.
 */
final class BeadReads {
    /** A kept read this young is not read again. */
    static final long BEAD_FRESH_MS = 20_000;
    /** Beads in view are read ahead when their kept read is older than this. */
    static final long PREFETCH_MS = 5 * 60_000;
    /** Said when a bead's plan answered but is too large to keep (and so to show). */
    static final String TOO_LARGE = "its plan is too large to show here";

    /** What the panel knows of a bead it might read alone, and where a read is kept. */
    interface Kept {
        /** The machine's mirror has it: it opens with no read of its own. */
        boolean mirrored(String id);

        /** Its {@link BeadCache} key (machine, store, id). */
        String key(String id);

        /** Its last read alone, by key; null when none is kept. */
        BeadCache.Entry cached(String key);

        /** The fingerprint of its store as the last stores read saw it ("" unknown). */
        String storeFp(String id);

        /** Keeps a read; false when it is too large to keep ({@link BeadCache#bounded}). */
        boolean keep(String key, BeadCache.Entry entry);
    }

    /** One read: the bead, its key and store fingerprint, and what it was asked on. */
    static final class Read {
        final String id, key, fp;
        final boolean confirm;
        final int machine;
        final long connection;

        private Read(String id, String key, String fp, boolean confirm, int machine, long connection) {
            this.id = id;
            this.key = key;
            this.fp = fp;
            this.confirm = confirm;
            this.machine = machine;
            this.connection = connection;
        }
    }

    /** What an answer did. */
    enum Outcome { KEPT, FAILED, TOO_LARGE, OBSOLETE }

    /**
     * Beads read, and beads confirmed with bd: each once while the panel shows this machine (a
     * saved-host change clears them; closing and opening a bead does not). A stale read is still
     * read again when its store moves, and a bead with nothing kept whenever its wait allows.
     */
    private final Set<String> refreshed = new HashSet<>(), confirmed = new HashSet<>();
    private final ReadBackoff backoff = new ReadBackoff();
    /** Why a bead with nothing kept could not be read, by key. */
    private final Map<String, String> errors = new HashMap<>();
    /** Bumped on each saved-host change: an answer asked before it is another machine's. */
    private int machine;
    /** The live connection last seen (0: none usable). */
    private long connection;
    private Read reading;

    /** The panel moved to another saved host: what it read and waited on is that machine's. */
    void machineChanged() {
        machine++;
        refreshed.clear();
        confirmed.clear();
        backoff.clear();
    }

    /**
     * The connection on screen, as an identity while it is usable and 0 when not: nothing is
     * read without one, and a connection that becomes live (again, or another) asks at once.
     */
    void connection(long live) {
        if (live != 0 && live != connection) backoff.clear();
        connection = live;
    }

    /** Wolf opened a bead (that reads alone), or tapped its error: it is asked at once. */
    void askNow(String key) {
        backoff.forget(key);
    }

    /** A read is out: no other starts until its answer. */
    boolean reading() {
        return reading != null;
    }

    /** Whether {@code key} is being read now. */
    boolean reading(String key) {
        return reading != null && reading.key.equals(key);
    }

    /** Why {@code key} could not be read, or null. */
    String error(String key) {
        return errors.get(key);
    }

    /**
     * The read to send next, or null: one at a time, none while the panel is {@code paused}, Wolf
     * is {@code typing}, off a project's Tasks ({@code tasks}) or without a usable connection.
     * First an open bead the mirror lacks whose kept read is stale, or that says it may be stale
     * (confirmed once); then a bead in view, read ahead once when its kept read is older than
     * {@link #PREFETCH_MS}. A bead still waiting after a failure is passed over. The {@code wall}
     * clock is read for each bead's age after its lookups, as the panel's loop did; {@code nowMs}
     * is the monotonic clock the waits run on.
     */
    Read next(boolean paused, boolean typing, boolean tasks, Iterable<String> open, Iterable<String> visible,
            Kept beads, LongSupplier wall, long nowMs) {
        if (reading != null || paused || typing || !tasks || connection == 0) return null;
        for (String id : open) {
            if (beads.mirrored(id)) continue;
            String key = beads.key(id);
            if (backoff.waiting(key, nowMs)) continue;
            BeadCache.Entry kept = beads.cached(key);
            String fp = beads.storeFp(id);
            // Kept: shown at once; read again once when it is not fresh, and whenever its store moved.
            if (BeadCache.Entry.stale(kept, refreshed.contains(key), wall.getAsLong(), BEAD_FRESH_MS, fp)) {
                refreshed.add(key);
                return start(id, key, fp, false);
            }
            BeadsModel.Detail d = BeadCache.detail(kept.text);
            if (d.error == null && d.maybeStale && confirmed.add(key)) return start(id, key, fp, true);
        }
        // Then the beads in view, one at a time, so a tap on one finds it read. Each is read ahead
        // once while this machine shows, failed or not; one also open may still wait on its own.
        for (String id : visible) {
            if (beads.mirrored(id)) continue;
            String key = beads.key(id);
            if (backoff.waiting(key, nowMs)) continue;
            if (!BeadCache.Entry.readAhead(beads.cached(key), refreshed.contains(key), wall.getAsLong(), PREFETCH_MS)) continue;
            refreshed.add(key);
            return start(id, key, beads.storeFp(id), false);
        }
        return null;
    }

    private Read start(String id, String key, String fp, boolean confirm) {
        reading = new Read(id, key, fp, confirm, machine, connection);
        return reading;
    }

    /**
     * {@code read}'s {@code answer} (null: none came, the connection gone or the call failed on
     * the phone), with {@code live} the connection on screen now, as {@link #connection} takes it.
     * Kept, it is shown; failed, empty-handed or too large to keep, it waits before it is asked
     * again; asked on another machine or connection than the one on screen now, it is dropped and
     * changes nothing.
     */
    Outcome done(Read read, JSONObject answer, long live, Kept beads, LongSupplier wall, long nowMs) {
        if (reading == read) reading = null;
        connection(live);
        if (read.machine != machine || read.connection != connection) return Outcome.OBSOLETE;
        String text = answer == null ? null : textOf(answer);
        if (text == null) {
            // A failed read keeps what was kept; with nothing kept, it says why.
            if (beads.cached(read.key) == null) errors.put(read.key, answer == null ? "can't reach the machine" : errorOf(answer));
            backoff.failed(read.key, nowMs);
            return Outcome.FAILED;
        }
        if (!beads.keep(read.key, new BeadCache.Entry(text, wall.getAsLong(), read.fp))) {
            if (beads.cached(read.key) == null) errors.put(read.key, TOO_LARGE);
            backoff.failed(read.key, nowMs);
            return Outcome.TOO_LARGE;
        }
        errors.remove(read.key);
        backoff.forget(read.key);
        return Outcome.KEPT;
    }

    private static String textOf(JSONObject reply) {
        if (!reply.optBoolean("queued", false) || reply.has("error")) return null;
        return reply.optString("text", "");
    }

    private static String errorOf(JSONObject reply) {
        String e = reply.optString("error", "");
        return e.isEmpty() ? "can't reach the machine" : e;
    }
}
