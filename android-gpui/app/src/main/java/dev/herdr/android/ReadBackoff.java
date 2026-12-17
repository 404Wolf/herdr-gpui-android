package dev.herdr.android;

import java.util.HashMap;
import java.util.Map;

/**
 * Reads that failed wait before they are asked again: {@link #FIRST_MS} after the first failure,
 * doubling with each further one up to {@link #MAX_MS}. A success, or the reader opening the thing
 * again, forgets the failures. Keyed by what is read; times are a monotonic clock's milliseconds.
 * Bounded: a key not asked again within {@link #MAX_MS} of its wait running out was given up on
 * and is dropped, and past {@link #MAX_KEYS} the wait that ends soonest goes; a key still being
 * retried keeps its sequence.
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

    /** Whether {@code key}'s last read failed and its wait has not run out at {@code nowMs}. */
    boolean waiting(String key, long nowMs) {
        Wait w = waits.get(key);
        return w != null && nowMs < w.untilMs;
    }

    /** {@code key}'s read failed at {@code nowMs}: it waits, longer each time it fails again. */
    void failed(String key, long nowMs) {
        waits.values().removeIf(w -> w.untilMs + MAX_MS <= nowMs);
        Wait last = waits.get(key);
        if (last == null && waits.size() >= MAX_KEYS) {
            String soonest = null;
            for (Map.Entry<String, Wait> e : waits.entrySet()) {
                if (soonest == null || e.getValue().untilMs < waits.get(soonest).untilMs) soonest = e.getKey();
            }
            waits.remove(soonest);
        }
        long length = last == null ? FIRST_MS : Math.min(MAX_MS, last.lengthMs * 2);
        waits.put(key, new Wait(nowMs + length, length));
    }

    /** {@code key} was read, or opened again: it is asked at once next time. */
    void forget(String key) {
        waits.remove(key);
    }

    /** How many keys hold a wait or its history. */
    int size() {
        return waits.size();
    }

    /** Another machine, or a connection live again: every wait goes. */
    void clear() {
        waits.clear();
    }
}
