package dev.herdr.android.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Delayed;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A scheduler on a {@link FakeClock}: work runs inline, delayed work only when {@link #advance}
 * passes its deadline, earliest first. Only one-shot {@code schedule(Runnable, ...)} and
 * {@code execute} are supported; the rest throw. A task's {@code get} returns once it has run
 * and throws while it is pending (advance the clock first) or cancelled. After
 * {@code shutdown} new work is rejected and pending delayed work still runs as time advances,
 * as with {@link java.util.concurrent.ScheduledThreadPoolExecutor}'s default.
 */
public final class FakeScheduler extends AbstractExecutorService implements ScheduledExecutorService {
    private final FakeClock clock;
    private final List<Task> tasks = new ArrayList<>();
    private boolean shutdown;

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

        @Override public Object get() {
            if (cancelled) throw new CancellationException();
            if (!done) throw new IllegalStateException("not run yet: advance the clock past its deadline");
            return null;
        }

        @Override public Object get(long timeout, TimeUnit unit) { return get(); }
    }

    @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        if (shutdown) throw new RejectedExecutionException("shut down");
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
        if (shutdown) throw new RejectedExecutionException("shut down");
        command.run();
    }

    @Override public void shutdown() {
        shutdown = true;
    }

    @Override public List<Runnable> shutdownNow() {
        shutdown = true;
        List<Runnable> never = new ArrayList<>();
        for (Task t : tasks) if (!t.cancelled) never.add(t.run);
        tasks.clear();
        return never;
    }

    @Override public boolean isShutdown() { return shutdown; }

    /** Shut down with nothing left pending. */
    @Override public boolean isTerminated() {
        if (!shutdown) return false;
        for (Task t : tasks) if (!t.cancelled) return false;
        return true;
    }

    /** Never waits: time moves only by {@link #advance}. */
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
}
