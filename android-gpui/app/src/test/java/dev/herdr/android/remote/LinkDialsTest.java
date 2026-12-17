package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class LinkDialsTest {
    @Test
    public void aBurstNeverOpensMoreThanTwoAndCancelledAttemptsNeverOpen() throws Exception {
        LinkDials dials = new LinkDials(LinkMachine.MAX_RACERS);
        AtomicInteger open = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Integer> opened = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        List<LinkAttempt> attempts = new ArrayList<>();
        // Six network callbacks in a burst, each a dial.
        for (int i = 0; i < 6; i++) {
            final int id = i;
            LinkAttempt attempt = new LinkAttempt(0, handle -> { });
            attempts.add(attempt);
            dials.run(attempt, () -> {
                most.accumulateAndGet(open.incrementAndGet(), Math::max);
                opened.add(id);
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                open.decrementAndGet();
                done.countDown();
            });
        }
        // Four are cancelled while they wait for a slot.
        for (int i = 2; i < 6; i++) attempts.get(i).cancel();
        Thread.sleep(100);
        release.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        dials.shutdown();
        assertEquals(LinkMachine.MAX_RACERS, most.get());
        assertEquals(java.util.Arrays.asList(0, 1), new ArrayList<>(opened));
    }

    @Test
    public void aSessionPublishedAfterItsCancelIsTheOpenersToCloseAndOneBeforeIsClosedOnce() {
        List<Long> closed = new ArrayList<>();
        LinkAttempt late = new LinkAttempt(0, closed::add);
        late.cancel();
        assertFalse("the opener still owns it", late.publish(null, 5));
        assertTrue(late.cancelled());

        LinkAttempt early = new LinkAttempt(0, closed::add);
        assertTrue(early.publish(null, 6));
        early.cancel();
        early.cancel();
        assertEquals(java.util.Arrays.asList(6L), closed);
        assertEquals("nothing left to hand over", 0, early.take());
    }
}
