package dev.herdr.android;

import java.util.function.DoubleSupplier;

/**
 * When LinkMachine dials next, counted from when the last dial began: the dials run in
 * parallel to it, so one lost in a dead path never delays the next. A phone on a train loses
 * its path for seconds at a time and then gets it back without any network event, so for its
 * first ten seconds a dial goes out every second: the next dial is what notices the signal is
 * back, within two seconds of it. After
 * {@link #SLOW_AFTER_MS} it settles to one dial every {@link #SLOW_MS}: it never stops while the
 * terminal is on screen, and a dead spot of minutes costs a few packets, not a storm. Every step
 * varies by {@link #JITTER} either way, so phones never dial in step. Any real network event
 * starts it again ({@link #reset()}).
 */
final class LinkLadder {
    /** Delays after dials 1, 2, 3, ... before the next; the last repeats until the ladder slows. */
    static final long[] STEPS_MS = {1000, 1000, 1000, 1000, 1000, 1000, 1000, 1000, 1000, 1000, 2000, 2000, 4000};
    /** How long a run of failures may keep the short steps. */
    static final long SLOW_AFTER_MS = 120_000;
    /** The steady step after that. */
    static final long SLOW_MS = 10_000;
    /** A step varies by this fraction of itself, either way. */
    static final double JITTER = 0.2;

    /** Uniform in [0, 1): a test passes a fixed value. */
    private final DoubleSupplier random;
    private int step;
    /** When this run's first delay was asked for (the machine's clock), or -1 before it. */
    private long startedAt = -1;

    LinkLadder(DoubleSupplier random) {
        this.random = random;
    }

    /** The delay before the next dial, at {@code nowMs}; advances the ladder. */
    long next(long nowMs) {
        if (startedAt < 0) startedAt = nowMs;
        long base = nowMs - startedAt >= SLOW_AFTER_MS ? SLOW_MS : STEPS_MS[Math.min(step, STEPS_MS.length - 1)];
        step++;
        return Math.round(base * (1 - JITTER + 2 * JITTER * random.getAsDouble()));
    }

    /** The link worked, or a network event happened: the next delay is the first again. */
    void reset() {
        step = 0;
        startedAt = -1;
    }

    /** Delays asked for since the last reset. */
    int steps() {
        return step;
    }
}
