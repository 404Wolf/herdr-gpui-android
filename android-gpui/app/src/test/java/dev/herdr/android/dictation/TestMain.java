package dev.herdr.android.dictation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** The main thread's Handler, on a single-thread executor. */
/**
 * The engine's main thread. By default its timers run on the wall clock. {@link #manual}
 * gives it a virtual clock instead: time passes only when the test advances it
 * ({@link #advance}), and then every timer that falls due runs, in deadline order, as it
 * would have. A cleared timer never runs. So no timeout can beat a reply from the fake
 * desktop or recognizer on a loaded machine, and a test says which timers it expects
 * ({@link #live}) and how much time passes.
 */
public final class TestMain implements ServerDictationEngine.Main {
    private final ScheduledExecutorService exec;
    private final boolean manual;
    private final Map<Runnable, List<ScheduledFuture<?>>> delayed = new ConcurrentHashMap<>();
    /** Virtual timers (manual): {runnable, delay, deadline, order}, guarded by itself. */
    private final List<Object[]> timers = new ArrayList<>();
    private long now;
    private long order;
    /** Every delay the engine asked for, in order: its timeouts, checked without a clock. */
    public final List<Long> delays = Collections.synchronizedList(new ArrayList<>());

    TestMain(ScheduledExecutorService exec) {
        this(exec, false);
    }

    private TestMain(ScheduledExecutorService exec, boolean manual) {
        this.exec = exec;
        this.manual = manual;
    }

    /** A main thread on a virtual clock the test advances. */
    static TestMain manual(ScheduledExecutorService exec) {
        return new TestMain(exec, true);
    }

    @Override public void post(Runnable r) {
        exec.execute(r);
    }

    @Override public void postDelayed(Runnable r, long delayMs) {
        delays.add(delayMs);
        if (manual) {
            synchronized (timers) {
                timers.add(new Object[] {r, delayMs, now + delayMs, order++});
            }
            return;
        }
        delayed.computeIfAbsent(r, k -> Collections.synchronizedList(new ArrayList<>()))
                .add(exec.schedule(r, delayMs, TimeUnit.MILLISECONDS));
    }

    @Override public void remove(Runnable r) {
        synchronized (timers) {
            timers.removeIf(t -> t[0] == r);
        }
        List<ScheduledFuture<?>> futures = delayed.remove(r);
        if (futures != null) for (ScheduledFuture<?> f : futures) f.cancel(false);
    }

    /**
     * Manual: lets {@code ms} of virtual time pass. Each timer due by then runs on the main
     * thread, earliest deadline first (in the order set, on a tie), with the clock at its
     * deadline, so one it sets in turn runs too if due; one cleared before its turn never
     * runs. Waits for them.
     */
    public void advance(long ms) throws Exception {
        long target;
        synchronized (timers) {
            target = now + ms;
        }
        while (exec.submit(() -> {
            Object[] due = null;
            synchronized (timers) {
                for (Object[] t : timers) {
                    if ((Long) t[2] > target) continue;
                    if (due == null || (Long) t[2] < (Long) due[2]
                            || ((Long) t[2]).equals(due[2]) && (Long) t[3] < (Long) due[3]) {
                        due = t;
                    }
                }
                if (due == null) return false;
                timers.remove(due);
                now = (Long) due[2];
            }
            ((Runnable) due[0]).run();
            return true;
        }).get(60, TimeUnit.SECONDS)) {
            // the next one due
        }
        exec.submit(() -> {
            synchronized (timers) {
                now = Math.max(now, target);
            }
        }).get(60, TimeUnit.SECONDS);
    }

    /**
     * Manual: the live timers' lengths, earliest deadline first, read on the main thread
     * (after everything already posted to it).
     */
    public List<Long> live() throws Exception {
        return exec.submit(() -> {
            List<Object[]> sorted;
            synchronized (timers) {
                sorted = new ArrayList<>(timers);
            }
            sorted.sort((a, b) -> Long.compare((Long) a[2], (Long) b[2]));
            List<Long> out = new ArrayList<>();
            for (Object[] t : sorted) out.add((Long) t[1]);
            return out;
        }).get(60, TimeUnit.SECONDS);
    }
}
