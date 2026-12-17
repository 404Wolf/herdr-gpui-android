package dev.herdr.android.testing;

import java.util.function.LongSupplier;

/**
 * A clock that moves only when the test moves it, for production code that takes its time as a
 * {@link LongSupplier} (milliseconds). Pass the clock itself where the code asks for one.
 */
public final class FakeClock implements LongSupplier {
    private long now;

    public FakeClock(long startMs) {
        now = startMs;
    }

    @Override public synchronized long getAsLong() {
        return now;
    }

    public synchronized long now() {
        return now;
    }

    /** Moves time on by {@code ms} and returns the new time. */
    public synchronized long advance(long ms) {
        now += ms;
        return now;
    }

    public synchronized void set(long ms) {
        now = ms;
    }
}
