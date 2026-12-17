package dev.herdr.android;

import java.util.HashMap;
import java.util.Map;

/**
 * Reads that failed wait before they are asked again: {@link #FIRST_MS} after the first failure,
 * doubling with each further one up to {@link #MAX_MS}. A success, or the reader opening the thing
 * again, forgets the failures. Keyed by what is read; times are a monotonic clock's milliseconds.
 */
final class ReadBackoff {
    static final long FIRST_MS = 2_000;
    static final long MAX_MS = 60_000;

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
        Wait last = waits.get(key);
        long length = last == null ? FIRST_MS : Math.min(MAX_MS, last.lengthMs * 2);
        waits.put(key, new Wait(nowMs + length, length));
    }

    /** {@code key} was read, or opened again: it is asked at once next time. */
    void forget(String key) {
        waits.remove(key);
    }

    /** Another machine: every wait goes. */
    void clear() {
        waits.clear();
    }
}
