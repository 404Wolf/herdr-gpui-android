package dev.herdr.android;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Where reconnect attempts do their real work (reading the saved host and key, opening the
 * native session, waiting for its list, landing it), and what bounds their sessions: at most
 * {@code slots} attempts are alive at once, counted from a dial's start to the moment its
 * session's native work has ended after its close (or it was handed over, or it never opened
 * one; see {@link LinkAttempt}). A burst of network callbacks never has more sessions running
 * than the machine has racers, however slow a session is to stop. A dial waits for a slot in a queue that a cancel
 * takes it out of, so a cancelled dial never starts and never waits there; the work itself
 * checks again just before it opens a session ({@link LinkAttempt#cancelled()}).
 */
final class LinkDials {
    private final int slots;
    /** One thread per slot: each alive attempt runs at most one piece of work at a time. */
    private final ExecutorService threads;
    private final ArrayDeque<Waiting> waiting = new ArrayDeque<>();
    private int alive;

    private static final class Waiting {
        final LinkAttempt attempt;
        final Runnable work;

        Waiting(LinkAttempt attempt, Runnable work) {
            this.attempt = attempt;
            this.work = work;
        }
    }

    LinkDials(int slots) {
        this.slots = slots;
        threads = new ThreadPoolExecutor(slots, slots, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "herdr-link-dial");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Runs {@code work}, the dial of {@code attempt}, once a slot is free, unless it is cancelled by then. Any thread. */
    void dial(LinkAttempt attempt, Runnable work) {
        synchronized (this) {
            if (attempt.cancelled()) return;
            if (alive >= slots) {
                waiting.add(new Waiting(attempt, work));
                return;
            }
            alive++;
        }
        start(attempt, work);
    }

    /** Runs {@code work} (its landing) for an attempt still alive; false, running nothing, for one that is not. Any thread. */
    boolean land(LinkAttempt attempt, Runnable work) {
        if (!attempt.retain()) return false;
        execute(attempt, work);
        return true;
    }

    /** Cancels {@code attempt}: out of the queue if it waits there, its session closed if it has one. Any thread. */
    void cancel(LinkAttempt attempt) {
        synchronized (this) {
            for (Iterator<Waiting> all = waiting.iterator(); all.hasNext(); ) {
                if (all.next().attempt == attempt) all.remove();
            }
        }
        attempt.cancel();
    }

    /** Attempts alive now (for tests and logs). */
    synchronized int alive() {
        return alive;
    }

    /** Dials waiting for a slot. */
    synchronized int waiting() {
        return waiting.size();
    }

    void shutdown() {
        threads.shutdownNow();
    }

    private void start(LinkAttempt attempt, Runnable work) {
        attempt.begin(this::ended);
        execute(attempt, work);
    }

    private void execute(LinkAttempt attempt, Runnable work) {
        try {
            threads.execute(() -> {
                try {
                    if (!attempt.cancelled()) work.run();
                } finally {
                    attempt.release();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException gone) {
            attempt.release();
        }
    }

    /** An attempt's lifetime ended: its slot goes to the next dial still wanted. */
    private void ended() {
        Waiting next;
        synchronized (this) {
            alive--;
            do {
                next = waiting.poll();
            } while (next != null && next.attempt.cancelled());
            if (next != null) alive++;
        }
        if (next != null) start(next.attempt, next.work);
    }
}
