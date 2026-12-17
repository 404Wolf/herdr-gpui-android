package dev.herdr.android;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Where reconnect attempts do their real work (reading the saved host and key, opening the
 * native session, waiting for its list, landing it): at most {@link LinkMachine#MAX_RACERS}
 * threads, so a burst of network callbacks never has more sessions opening at once than the
 * machine has racers. Work for an attempt cancelled before its turn never starts; the work
 * itself checks again just before it opens a session ({@link LinkAttempt#cancelled()}).
 */
final class LinkDials {
    private final ExecutorService threads;

    LinkDials(int slots) {
        threads = new ThreadPoolExecutor(slots, slots, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "herdr-link-dial");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** Runs {@code work} for {@code attempt} on a free slot, unless it was cancelled by then. Any thread. */
    void run(LinkAttempt attempt, Runnable work) {
        threads.execute(() -> {
            if (!attempt.cancelled()) work.run();
        });
    }

    void shutdown() {
        threads.shutdownNow();
    }
}
