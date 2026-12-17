package dev.herdr.android;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The owned inputs someone waits on (a live Send, a held message, the flush tail), by attempt,
 * from the moment they are queued until their outcome. The pump takes each before it writes it
 ({@link #take}), so one settled meanwhile is never written late. One not taken within
 * {@link #TAKE_MS} was dropped with its connection's queue (it retired, paused or was held):
 * {@link InputOutcome.Kind#UNWRITTEN}, and should it still be in a queue, {@link #take} refuses
 * it. One taken is answered by its writer; with no answer within {@link #ANSWER_MS} (its session
 * ended, or was parked) it may have been written: {@link InputOutcome.Kind#UNSURE}, well past the
 * native side's own bound ({@link #expire}). Each is settled exactly once; its listener runs
 * outside this object's lock. Any thread.
 */
final class InputAttempts {
    private static final class Attempt {
        final long since;
        final Consumer<InputOutcome> to;
        boolean taken;
        long takenAt;

        Attempt(long since, Consumer<InputOutcome> to) {
            this.since = since;
            this.to = to;
        }
    }

    /** An attempt its pump did not take within this long was dropped with its queue. */
    static final long TAKE_MS = 10_000;
    /** A taken attempt with no answer after this long may have been written. */
    static final long ANSWER_MS = 45_000;

    private final Map<String, Attempt> open = new HashMap<>();

    /** {@code attempt} is about to be queued at {@code nowMs}; {@code to} hears its outcome. */
    synchronized void expect(String attempt, long nowMs, Consumer<InputOutcome> to) {
        open.put(attempt, new Attempt(nowMs, to));
    }

    /** Whether anything waits for an outcome. */
    synchronized boolean waiting() {
        return !open.isEmpty();
    }

    /** It was never queued after all: nobody is told anything. */
    synchronized void forget(String attempt) {
        open.remove(attempt);
    }

    /**
     * The pump took {@code attempt} at {@code nowMs} to write it: false when it was
     * already settled (or is unknown), and then it must not be written.
     */
    synchronized boolean take(String attempt, long nowMs) {
        Attempt a = open.get(attempt);
        if (a == null || a.taken) return false;
        a.taken = true;
        a.takenAt = nowMs;
        return true;
    }

    /** Settles {@code attempt} with {@code outcome}, once; false when it was not open. */
    boolean settle(String attempt, InputOutcome outcome) {
        Attempt a;
        synchronized (this) {
            a = open.remove(attempt);
        }
        if (a == null) return false;
        a.to.accept(outcome);
        return true;
    }

    /** Settles what waited past {@link #TAKE_MS} untaken, or {@link #ANSWER_MS} unanswered, by {@code nowMs}. */
    void expire(long nowMs) {
        settleAll(a -> !a.taken && nowMs - a.since >= TAKE_MS, InputOutcome.unwritten("retired"));
        settleAll(a -> a.taken && nowMs - a.takenAt >= ANSWER_MS, InputOutcome.UNSURE);
    }

    private void settleAll(java.util.function.Predicate<Attempt> which, InputOutcome outcome) {
        List<Attempt> settled = new ArrayList<>();
        synchronized (this) {
            for (Iterator<Attempt> it = open.values().iterator(); it.hasNext(); ) {
                Attempt a = it.next();
                if (!which.test(a)) continue;
                it.remove();
                settled.add(a);
            }
        }
        for (Attempt a : settled) a.to.accept(outcome);
    }
}
