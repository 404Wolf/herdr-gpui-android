package dev.herdr.android;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

/**
 * A reconnect attempt's session, from its dial until it is adopted or closed. Its handle is
 * published under its lock, so a cancel from the main thread and the dial's own failure close it
 * exactly once; a cancel before its turn means it never opens one ({@link LinkDials}).
 *
 * <p>Its lifetime is what {@link LinkDials} counts: it begins when its dial gets a slot and
 * ends once it owns no session, none of its sessions' native work still runs, and none of its
 * own work runs. Neither a cancel nor the native close's return ends it: a close only asks the
 * session to stop, and its thread (runtime, transport, resolver) ends later; the lifetime ends
 * when {@code exited} says that thread has ended. Handing the session over ({@link #take}) ends
 * it too: the session is the terminal's.
 *
 * <p>Degraded mode: {@code exited} gives up after a bound (30 s in the app), and the slot is then
 * freed with that session's native work still running, logged as such ("still running … its
 * dial slot is freed"). The cap on sessions at once holds only while native work ends within
 * that bound; workers wedged past it are not counted, so repeated hangs can exceed it. This is
 * chosen over blocking every dial behind a worker that may never end.
 */
final class LinkAttempt {
    final long startedAt;
    /** Where a session is closed: off the main thread in the app (closing takes the session's locks). */
    private final Executor closer;
    private final LongConsumer close;
    /**
     * Waits for a closed session's native work to end: true once it has, false when it gave up
     * waiting (a native worker wedged for that long frees its slot rather than block every dial).
     */
    private final LongPredicate exited;
    private SavedRemoteHost host;
    private long handle;
    private boolean cancelled;
    /** What keeps its lifetime: work running, a session owned or closing. */
    private int holds;
    /** Run once when its lifetime ends; null before it began and after it ended. */
    private Runnable ended;

    LinkAttempt(long startedAt, Executor closer, LongConsumer close, LongPredicate exited) {
        this.startedAt = startedAt;
        this.closer = closer;
        this.close = close;
        this.exited = exited;
    }

    /** Whether it was cancelled: then nothing more may be started for it. Any thread. */
    synchronized boolean cancelled() {
        return cancelled;
    }

    /** Holds {@code handle}; false (the caller still owns it, and closes it) once cancelled. */
    synchronized boolean publish(SavedRemoteHost host, long handle) {
        if (cancelled) return false;
        this.host = host;
        this.handle = handle;
        holds++;
        return true;
    }

    synchronized long handle() {
        return handle;
    }

    synchronized SavedRemoteHost host() {
        return host;
    }

    /** Hands the session over (to the terminal): this attempt no longer closes it, and its lifetime ends. */
    long take() {
        long taken;
        synchronized (this) {
            taken = cancelled ? 0 : handle;
            if (taken == 0) return 0;
            handle = 0;
        }
        release();
        return taken;
    }

    /** Closes its session, now or as soon as it is published. Any thread. */
    void cancel() {
        long closing;
        synchronized (this) {
            cancelled = true;
            closing = handle;
            handle = 0;
        }
        if (closing <= 0) return;
        // Still held (as owned until now) until its native work has ended.
        closeHeld(closing);
    }

    /**
     * A session its dial opened but could not {@link #publish} (cancelled meanwhile): closed
     * like its own, and its lifetime lasts until that session's native work has ended. Called
     * by the dial's work, which still holds the lifetime.
     */
    void discard(long opened) {
        if (opened <= 0) return;
        synchronized (this) {
            holds++;
        }
        closeHeld(opened);
    }

    /** Closes {@code handle}, then releases the hold it kept once its native work ended. */
    private void closeHeld(long handle) {
        Runnable closeIt = () -> {
            try {
                close.accept(handle);
                // Bounded by the caller: past its wait the slot is freed all the same (degraded mode).
                exited.test(handle);
            } finally {
                release();
            }
        };
        try {
            closer.execute(closeIt);
        } catch (RejectedExecutionException gone) {
            // The closer is shut down (the activity is gone): here, never the main thread then.
            closeIt.run();
        }
    }

    /** Its dial got a slot: its lifetime begins, held by that work; {@code end} runs when it ends. */
    synchronized void begin(Runnable end) {
        ended = end;
        holds = 1;
    }

    /** More work for it (its landing), unless its lifetime has ended; the work must {@link #release} it. */
    synchronized boolean retain() {
        if (ended == null || cancelled) return false;
        holds++;
        return true;
    }

    /** Work for it finished. Any thread. */
    void release() {
        Runnable end = null;
        synchronized (this) {
            if (holds > 0 && --holds == 0) {
                end = ended;
                ended = null;
            }
        }
        if (end != null) end.run();
    }
}
