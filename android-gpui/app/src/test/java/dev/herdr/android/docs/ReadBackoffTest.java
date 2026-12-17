package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** A bead whose read alone fails waits before it is read again, never back to back (fake clock). */
public final class ReadBackoffTest {
    /**
     * The panel's loop for one bead with nothing kept (always stale), stepping every millisecond,
     * as back to back as a read's end posting the next step can: when each read was asked.
     */
    private static List<Long> readsWhileFailing(ReadBackoff backoff, long fromMs, long toMs) {
        List<Long> asked = new ArrayList<>();
        for (long now = fromMs; now < toMs; now++) {
            if (backoff.waiting("h\ns\nx-1", now)) continue;
            asked.add(now);
            backoff.failed("h\ns\nx-1", now);
        }
        return asked;
    }

    @Test public void aFailingReadIsAskedAfter2sThenDoublingTo60sNeverBackToBack() {
        ReadBackoff backoff = new ReadBackoff();
        assertEquals(Arrays.asList(0L, 2_000L, 6_000L, 14_000L, 30_000L, 62_000L, 122_000L, 182_000L),
                readsWhileFailing(backoff, 0, 200_000));
    }

    @Test public void aSuccessOrANewOpenAsksAtOnceAndStartsAgainAt2s() {
        ReadBackoff backoff = new ReadBackoff();
        readsWhileFailing(backoff, 0, 20_000);
        assertTrue(backoff.waiting("h\ns\nx-1", 20_000));
        // Read at last (or opened again): asked at once, and a new failure waits 2 s, not 16.
        backoff.forget("h\ns\nx-1");
        assertEquals(Arrays.asList(20_000L, 22_000L), readsWhileFailing(backoff, 20_000, 25_000));
        // Only its own key waits; another machine forgets them all.
        assertFalse(backoff.waiting("h\ns\nx-2", 22_500));
        backoff.clear();
        assertFalse(backoff.waiting("h\ns\nx-1", 22_500));
    }

    @Test public void givenUpWaitsAreDroppedAndTheyStayBoundedWhileARetryKeepsItsSequence() {
        ReadBackoff backoff = new ReadBackoff();
        // A bead asked again on time keeps doubling, however many others fail around it.
        long now = 0;
        backoff.failed("kept", now);
        for (int i = 0; i < 3 * ReadBackoff.MAX_KEYS; i++) backoff.failed("other-" + i, now);
        assertTrue(backoff.size() <= ReadBackoff.MAX_KEYS);
        // One given up on (not asked within a full wait after its own ran out) goes.
        ReadBackoff given = new ReadBackoff();
        given.failed("abandoned", 0);
        given.failed("retried", 0);
        given.failed("retried", 2_000);
        given.failed("retried", 6_000);
        given.failed("retried", 14_000);
        given.failed("retried", 30_000);
        given.failed("retried", 62_000);
        assertEquals("the abandoned one went, the retried one stays", 1, given.size());
        given.failed("retried", 122_000);
        assertTrue("still at the cap", given.waiting("retried", 181_999));
        assertFalse(given.waiting("retried", 182_000));
    }
}
