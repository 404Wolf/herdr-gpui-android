package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongPredicate;

public class LinkDialsTest {
    /** A native session whose work has ended by the time its close returns. */
    private static final LongPredicate ENDED_AT_CLOSE = handle -> true;

    /** A closer that runs nothing until the test says: a native close that takes its time. */
    private static final class Deferred implements Executor {
        final List<Runnable> closes = Collections.synchronizedList(new ArrayList<>());

        @Override public void execute(Runnable close) {
            closes.add(close);
        }

        void runOne() {
            closes.remove(0).run();
        }
    }

    /**
     * Review of PR #135: six dials in a burst, each replaced by the next, against closes that
     * take their time. A slot is given back only once a session's native close has returned,
     * so never more than two sessions are open; dials cancelled while they wait leave the
     * queue and never open one.
     */
    @Test
    public void neverMoreThanTwoSessionsAreOpenWhileTheirClosesAreSlow() throws Exception {
        LinkDials dials = new LinkDials(LinkMachine.MAX_RACERS);
        Deferred closer = new Deferred();
        AtomicInteger open = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Integer> opened = Collections.synchronizedList(new ArrayList<>());
        ConcurrentHashMap<Integer, CountDownLatch> published = new ConcurrentHashMap<>();
        List<LinkAttempt> attempts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final int id = i;
            published.put(id, new CountDownLatch(1));
            LinkAttempt attempt = new LinkAttempt(0, closer, handle -> open.decrementAndGet(), ENDED_AT_CLOSE);
            attempts.add(attempt);
            dials.dial(attempt, () -> {
                // The native session opens, and is the attempt's (then its dial waits for the list).
                most.accumulateAndGet(open.incrementAndGet(), Math::max);
                opened.add(id);
                assertTrue(attempt.publish(null, 100 + id));
                published.get(id).countDown();
            });
        }
        assertTrue(published.get(0).await(5, TimeUnit.SECONDS));
        assertTrue(published.get(1).await(5, TimeUnit.SECONDS));
        assertEquals(4, dials.waiting());
        // The machine replaces #0 and #1: cancelled, but their closes have not returned.
        dials.cancel(attempts.get(0));
        dials.cancel(attempts.get(1));
        assertEquals("their slots are still taken", 2, dials.alive());
        assertEquals(4, dials.waiting());
        // #2 and #3 are cancelled while they wait: out of the queue, never opened.
        dials.cancel(attempts.get(2));
        dials.cancel(attempts.get(3));
        assertEquals(2, dials.waiting());
        // One close returns: one slot, for #4.
        closer.runOne();
        assertTrue(published.get(4).await(5, TimeUnit.SECONDS));
        assertEquals(1, dials.waiting());
        closer.runOne();
        assertTrue(published.get(5).await(5, TimeUnit.SECONDS));
        dials.shutdown();
        assertEquals(LinkMachine.MAX_RACERS, most.get());
        assertEquals(Arrays.asList(0, 1, 4, 5), sorted(opened));
    }

    /**
     * Review of PR #135: a slot is held until a closed session's native work has ended, not
     * when its close returns. A stand-in whose close returns at once and whose worker exits
     * later keeps the next dial waiting until that exit; a session a cancelled dial opened but
     * could not publish holds its slot the same way.
     */
    @Test
    public void aSlotIsHeldUntilTheClosedSessionsNativeWorkHasEnded() throws Exception {
        Map<Long, CountDownLatch> exits = new ConcurrentHashMap<>();
        for (long handle : new long[] {100, 200}) exits.put(handle, new CountDownLatch(1));
        List<Long> closed = Collections.synchronizedList(new ArrayList<>());
        LongPredicate exited = handle -> {
            try {
                return exits.get(handle).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return false;
            }
        };
        ExecutorService closer = Executors.newCachedThreadPool();
        LinkDials dials = new LinkDials(1);
        LinkAttempt first = new LinkAttempt(0, closer, closed::add, exited);
        CountDownLatch firstOpened = new CountDownLatch(1);
        dials.dial(first, () -> {
            assertTrue(first.publish(null, 100));
            firstOpened.countDown();
        });
        LinkAttempt second = new LinkAttempt(0, closer, closed::add, exited);
        CountDownLatch secondRuns = new CountDownLatch(1);
        CountDownLatch secondCancelled = new CountDownLatch(1);
        dials.dial(second, () -> {
            secondRuns.countDown();
            try {
                secondCancelled.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            // Opened as it was cancelled: published too late, closed by the dial itself.
            assertFalse(second.publish(null, 200));
            second.discard(200);
        });
        LinkAttempt third = new LinkAttempt(0, closer, closed::add, exited);
        CountDownLatch thirdRuns = new CountDownLatch(1);
        dials.dial(third, thirdRuns::countDown);
        assertTrue(firstOpened.await(5, TimeUnit.SECONDS));
        dials.cancel(first);
        assertTrue(within(() -> closed.contains(100L)));
        // Its close returned; its worker still runs: the slot is still taken.
        assertFalse(secondRuns.await(200, TimeUnit.MILLISECONDS));
        assertEquals(1, dials.alive());
        exits.get(100L).countDown();
        assertTrue(secondRuns.await(5, TimeUnit.SECONDS));
        dials.cancel(second);
        secondCancelled.countDown();
        assertTrue(within(() -> closed.contains(200L)));
        assertFalse("the opened session's worker still runs", thirdRuns.await(200, TimeUnit.MILLISECONDS));
        assertEquals(1, dials.alive());
        exits.get(200L).countDown();
        assertTrue(thirdRuns.await(5, TimeUnit.SECONDS));
        assertTrue(within(() -> dials.alive() == 0));
        dials.shutdown();
        closer.shutdown();
    }

    /** Waits up to 5 s for {@code done}; whether it came. */
    private static boolean within(java.util.function.BooleanSupplier done) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > until) return false;
            Thread.sleep(5);
        }
        return true;
    }

    @Test
    public void anAttemptsLifetimeEndsWhenItsCloseReturnsOrItIsHandedOverNotAtItsCancel() {
        Deferred closer = new Deferred();
        List<Long> closed = new ArrayList<>();
        AtomicInteger ended = new AtomicInteger();
        LinkAttempt cancelled = new LinkAttempt(0, closer, closed::add, ENDED_AT_CLOSE);
        cancelled.begin(ended::incrementAndGet);
        assertTrue(cancelled.publish(null, 6));
        cancelled.release();
        assertEquals("its session is open", 0, ended.get());
        cancelled.cancel();
        cancelled.cancel();
        assertEquals("closing, not closed", 0, ended.get());
        assertFalse("nothing more starts for it", cancelled.retain());
        closer.runOne();
        assertEquals(Arrays.asList(6L), closed);
        assertEquals(1, ended.get());
        assertTrue("closed once", closer.closes.isEmpty());

        LinkAttempt adopted = new LinkAttempt(0, closer, closed::add, ENDED_AT_CLOSE);
        adopted.begin(ended::incrementAndGet);
        assertTrue(adopted.publish(null, 7));
        assertTrue("its landing", adopted.retain());
        adopted.release();
        assertEquals(7, adopted.take());
        assertEquals("the landing's work still runs", 1, ended.get());
        adopted.release();
        assertEquals(2, ended.get());
        assertEquals("handed over, never closed here", Arrays.asList(6L), closed);
    }

    @Test
    public void aSessionPublishedAfterItsCancelIsTheOpenersToClose() {
        List<Long> closed = new ArrayList<>();
        LinkAttempt late = new LinkAttempt(0, Runnable::run, closed::add, ENDED_AT_CLOSE);
        late.cancel();
        assertFalse("the opener still owns it", late.publish(null, 5));
        assertTrue(late.cancelled());
        assertEquals("nothing left to hand over", 0, late.take());
        assertTrue(closed.isEmpty());
    }

    private static List<Integer> sorted(List<Integer> values) {
        List<Integer> copy;
        synchronized (values) {
            copy = new ArrayList<>(values);
        }
        Collections.sort(copy);
        return copy;
    }
}
