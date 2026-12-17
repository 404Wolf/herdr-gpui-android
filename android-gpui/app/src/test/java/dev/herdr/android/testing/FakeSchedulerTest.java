package dev.herdr.android.testing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class FakeSchedulerTest {
    private final FakeClock clock = new FakeClock(100);
    private final FakeScheduler scheduler = new FakeScheduler(clock);
    private final List<String> ran = new ArrayList<>();

    @Test public void delayedWorkRunsWhenTimePassesItsDeadlineEarliestFirst() {
        scheduler.schedule(() -> { ran.add("late at " + clock.now()); }, 30, TimeUnit.MILLISECONDS);
        scheduler.schedule(() -> { ran.add("early at " + clock.now()); }, 10, TimeUnit.MILLISECONDS);
        scheduler.execute(() -> { ran.add("now"); });
        scheduler.advance(9);
        assertEquals(Arrays.asList("now"), ran);
        scheduler.advance(50);
        assertEquals(Arrays.asList("now", "early at 110", "late at 130"), ran);
        assertEquals(159, clock.now());
    }

    @Test public void aTasksGetFailsUntilItHasRunAndWhenCancelled() throws Exception {
        ScheduledFuture<?> due = scheduler.schedule(() -> { ran.add("due"); }, 5, TimeUnit.MILLISECONDS);
        assertThrows(IllegalStateException.class, due::get);
        scheduler.advance(5);
        assertNull(due.get());
        ScheduledFuture<?> dropped = scheduler.schedule(() -> { ran.add("dropped"); }, 5, TimeUnit.MILLISECONDS);
        assertTrue(dropped.cancel(false));
        scheduler.advance(10);
        assertThrows(CancellationException.class, dropped::get);
        assertEquals(Arrays.asList("due"), ran);
    }

    @Test public void shutdownRejectsNewWorkAndLetsPendingWorkFinish() {
        scheduler.schedule(() -> { ran.add("pending"); }, 5, TimeUnit.MILLISECONDS);
        scheduler.shutdown();
        assertTrue(scheduler.isShutdown());
        assertFalse(scheduler.isTerminated());
        assertThrows(RejectedExecutionException.class, () -> scheduler.execute(() -> { ran.add("new"); }));
        assertThrows(RejectedExecutionException.class,
                () -> scheduler.schedule(() -> { ran.add("new"); }, 1, TimeUnit.MILLISECONDS));
        scheduler.advance(5);
        assertEquals(Arrays.asList("pending"), ran);
        assertTrue(scheduler.isTerminated());
    }

    @Test public void shutdownNowHandsBackWhatNeverRan() {
        Runnable never = () -> { ran.add("never"); };
        scheduler.schedule(never, 5, TimeUnit.MILLISECONDS);
        assertEquals(Arrays.asList(never), scheduler.shutdownNow());
        scheduler.advance(10);
        assertTrue(ran.isEmpty());
        assertTrue(scheduler.isTerminated());
    }

    @Test public void periodicAndCallableSchedulingAreNotSupported() {
        assertThrows(UnsupportedOperationException.class,
                () -> scheduler.scheduleAtFixedRate(() -> { }, 1, 1, TimeUnit.MILLISECONDS));
        assertThrows(UnsupportedOperationException.class,
                () -> scheduler.scheduleWithFixedDelay(() -> { }, 1, 1, TimeUnit.MILLISECONDS));
        assertThrows(UnsupportedOperationException.class, () -> scheduler.schedule(() -> 1, 1, TimeUnit.MILLISECONDS));
    }
}
