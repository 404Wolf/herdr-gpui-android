package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class LinkDialsTest {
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
            LinkAttempt attempt = new LinkAttempt(0, closer, handle -> open.decrementAndGet());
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

    @Test
    public void anAttemptsLifetimeEndsWhenItsCloseReturnsOrItIsHandedOverNotAtItsCancel() {
        Deferred closer = new Deferred();
        List<Long> closed = new ArrayList<>();
        AtomicInteger ended = new AtomicInteger();
        LinkAttempt cancelled = new LinkAttempt(0, closer, closed::add);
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

        LinkAttempt adopted = new LinkAttempt(0, closer, closed::add);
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
        LinkAttempt late = new LinkAttempt(0, Runnable::run, closed::add);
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
