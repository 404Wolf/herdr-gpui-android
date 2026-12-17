package dev.herdr.android;

import java.util.HashMap;
import java.util.Map;

/**
 * Reads that failed wait before they are asked again: {@link #FIRST_MS} after the first failure,
 * doubling with each further one up to {@link #MAX_MS}. A success, or the reader opening the thing
 * again, forgets the failures. Keyed by what is read; times are a monotonic clock's milliseconds.
 *
 * <p>Bounded, and a wait still running never goes: a key not asked again within {@link #MAX_MS}
 * of its wait running out was given up on and is dropped; past {@link #MAX_KEYS} a new failure
 * takes the place of a key whose wait has run out (the one with the least history), and when
 * every wait is still running it is deferred instead, with every other key that holds none, for
 * {@link #MAX_MS}. A key forgotten since (asked for by name) is not deferred.
 */
final class ReadBackoff {
    static final long FIRST_MS = 2_000;
    static final long MAX_MS = 60_000;
    static final int MAX_KEYS = 64;

    /** A key's wait: until when, and how long the last one was. */
    private static final class Wait {
        final long untilMs, lengthMs;

        Wait(long untilMs, long lengthMs) {
            this.untilMs = untilMs;
            this.lengthMs = lengthMs;
        }
    }

    private final Map<String, Wait> waits = new HashMap<>();
    /** Until when a key with no wait of its own waits: the last failure that found no room. */
    private long deferredUntil;
    /** The key last forgotten: asked for by name, so never deferred. */
    private String asked;

    /** Whether {@code key} waits at {@code nowMs}: on its last failure, or deferred while full. */
    boolean waiting(String key, long nowMs) {
        Wait w = waits.get(key);
        if (w != null) return nowMs < w.untilMs;
        return nowMs < deferredUntil && !key.equals(asked);
    }

    /** {@code key}'s read failed at {@code nowMs}: it waits, longer each time it fails again. */
    void failed(String key, long nowMs) {
        waits.values().removeIf(w -> w.untilMs + MAX_MS <= nowMs);
        Wait last = waits.get(key);
        if (key.equals(asked)) asked = null;
        if (last == null && waits.size() >= MAX_KEYS) {
            String room = null;
            for (Map.Entry<String, Wait> e : waits.entrySet()) {
                Wait w = e.getValue();
                if (w.untilMs > nowMs) continue;
                if (room == null || w.lengthMs < waits.get(room).lengthMs) room = e.getKey();
            }
            if (room == null) {
                deferredUntil = nowMs + MAX_MS;
                return;
            }
            waits.remove(room);
        }
        long length = last == null ? FIRST_MS : Math.min(MAX_MS, last.lengthMs * 2);
        waits.put(key, new Wait(nowMs + length, length));
    }

    /** {@code key} was read, or opened again: it is asked at once next time. */
    void forget(String key) {
        waits.remove(key);
        asked = key;
    }

    /** How many keys hold a wait or its history. */
    int size() {
        return waits.size();
    }

    /** Another machine, or a connection live again: every wait goes. */
    void clear() {
        waits.clear();
        deferredUntil = 0;
        asked = null;
    }
}
