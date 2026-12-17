package dev.herdr.android;

import java.util.function.DoubleSupplier;

/**
 * When to dial again after a reconnect failed (LinkMachine's backoff). A phone on a train loses
 * its path for seconds at a time and then gets it back without any network event, so the first
 * steps are short: the next dial is what notices the signal is back. After
 * {@link #SLOW_AFTER_MS} of failures it settles to one dial every {@link #SLOW_MS}: it never stops
 * while the terminal is on screen, and a dead spot of minutes costs a few packets, not a storm.
 * Every non-zero step varies by {@link #JITTER} either way, so phones never retry in step.
 * Any real network event starts it again ({@link #reset()}).
 */
final class LinkLadder {
    /** Delays before dials 1, 2, 3, ...; the last repeats until the ladder slows. */
    static final long[] STEPS_MS = {0, 250, 500, 1000, 1000, 2000, 2000, 4000};
    /** How long a run of failures may keep the short steps. */
    static final long SLOW_AFTER_MS = 120_000;
    /** The steady step after that. */
    static final long SLOW_MS = 10_000;
    /** A step varies by this fraction of itself, either way. */
    static final double JITTER = 0.2;

    /** Uniform in [0, 1): a test passes a fixed value. */
    private final DoubleSupplier random;
    private int step;
    /** When this run's first delay was asked for (uptime ms), or -1 before it. */
    private long startedAt = -1;

    LinkLadder(DoubleSupplier random) {
        this.random = random;
    }

    /** The delay before the next dial, at {@code nowMs}; advances the ladder. */
    long next(long nowMs) {
        if (startedAt < 0) startedAt = nowMs;
        long base = nowMs - startedAt >= SLOW_AFTER_MS ? SLOW_MS : STEPS_MS[Math.min(step, STEPS_MS.length - 1)];
        step++;
        if (base == 0) return 0;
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
