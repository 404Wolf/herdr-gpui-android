package dev.herdr.android;

import java.util.function.LongConsumer;

/**
 * A reconnect attempt's session, from its dial until it is adopted or closed. Its handle is
 * published under its lock, so a cancel from the main thread and the dial's own failure close it
 * exactly once; a cancel before its turn means it never opens one ({@link LinkDials}).
 */
final class LinkAttempt {
    final long startedAt;
    /** Closes a session: off the main thread in the app (closing takes the session's locks). */
    private final LongConsumer close;
    private SavedRemoteHost host;
    private long handle;
    private boolean cancelled;

    LinkAttempt(long startedAt, LongConsumer close) {
        this.startedAt = startedAt;
        this.close = close;
    }

    /** Whether it was cancelled: then nothing more may be started for it. Any thread. */
    synchronized boolean cancelled() {
        return cancelled;
    }

    /** Holds {@code handle}; false (the caller still owns it) once cancelled. */
    synchronized boolean publish(SavedRemoteHost host, long handle) {
        if (cancelled) return false;
        this.host = host;
        this.handle = handle;
        return true;
    }

    synchronized long handle() {
        return handle;
    }

    synchronized SavedRemoteHost host() {
        return host;
    }

    /** Hands the session over (to the terminal): this attempt no longer closes it. */
    synchronized long take() {
        long taken = cancelled ? 0 : handle;
        handle = 0;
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
        if (closing > 0) close.accept(closing);
    }
}
