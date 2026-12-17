package dev.herdr.android.testing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A scheduler on a {@link FakeClock}: work runs inline, delayed work only when {@link #advance}
 * passes its deadline, earliest first. Only one-shot {@code schedule(Runnable, ...)} and
 * {@code execute} are supported; the rest throw.
 */
public final class FakeScheduler extends AbstractExecutorService implements ScheduledExecutorService {
    private final FakeClock clock;
    private final List<Task> tasks = new ArrayList<>();

    public FakeScheduler(FakeClock clock) {
        this.clock = clock;
    }

    /** Moves time on by {@code ms}, running what falls due, in deadline order. */
    public void advance(long ms) {
        long until = clock.now() + ms;
        while (true) {
            Task next = null;
            for (Task t : tasks) if (!t.cancelled && t.due <= until && (next == null || t.due < next.due)) next = t;
            if (next == null) break;
            tasks.remove(next);
            clock.set(Math.max(clock.now(), next.due));
            next.done = true;
            next.run.run();
        }
        clock.set(until);
        tasks.removeIf(t -> t.cancelled);
    }

    private final class Task implements ScheduledFuture<Object> {
        final long due;
        final Runnable run;
        boolean cancelled, done;

        Task(long due, Runnable run) {
            this.due = due;
            this.run = run;
        }

        @Override public long getDelay(TimeUnit unit) {
            return unit.convert(due - clock.now(), TimeUnit.MILLISECONDS);
        }

        @Override public int compareTo(Delayed o) {
            return Long.compare(getDelay(TimeUnit.MILLISECONDS), o.getDelay(TimeUnit.MILLISECONDS));
        }

        @Override public boolean cancel(boolean interrupt) {
            if (done) return false;
            cancelled = true;
            return true;
        }

        @Override public boolean isCancelled() { return cancelled; }

        @Override public boolean isDone() { return done || cancelled; }

        @Override public Object get() { return null; }

        @Override public Object get(long timeout, TimeUnit unit) { return null; }
    }

    @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        Task t = new Task(clock.now() + unit.toMillis(delay), command);
        tasks.add(t);
        return t;
    }

    @Override public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        throw new UnsupportedOperationException();
    }

    @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period,
            TimeUnit unit) {
        throw new UnsupportedOperationException();
    }

    @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
            TimeUnit unit) {
        throw new UnsupportedOperationException();
    }

    @Override public void execute(Runnable command) {
        command.run();
    }

    @Override public void shutdown() { }

    @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }

    @Override public boolean isShutdown() { return false; }

    @Override public boolean isTerminated() { return false; }

    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
}
