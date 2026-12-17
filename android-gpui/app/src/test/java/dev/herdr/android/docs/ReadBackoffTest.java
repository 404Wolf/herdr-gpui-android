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

    @Test public void aFullSetOfRunningWaitsDefersANewFailureAndNeverDropsOne() {
        ReadBackoff backoff = new ReadBackoff();
        for (int i = 0; i < ReadBackoff.MAX_KEYS; i++) backoff.failed("k" + i, i);
        // A failure that finds every wait running: none goes; it, and every key with none, waits.
        backoff.failed("new", 100);
        for (int i = 0; i < ReadBackoff.MAX_KEYS; i++) assertTrue("k" + i, backoff.waiting("k" + i, 1_999));
        assertEquals(ReadBackoff.MAX_KEYS, backoff.size());
        assertTrue(backoff.waiting("new", 100 + ReadBackoff.MAX_MS - 1));
        assertTrue(backoff.waiting("other", 30_000));
        assertFalse(backoff.waiting("new", 100 + ReadBackoff.MAX_MS));
        // Asked for by name: not deferred.
        backoff.forget("other");
        assertFalse(backoff.waiting("other", 30_000));
        assertTrue(backoff.waiting("new", 30_000));
        // Once a wait has run out, a new failure takes its place, the one with the least history,
        // never a running one: "long" (asked again on time) keeps doubling.
        ReadBackoff room = new ReadBackoff();
        room.failed("long", 0);
        room.failed("long", 2_000);
        room.failed("long", 6_000);
        for (int i = 1; i < ReadBackoff.MAX_KEYS; i++) room.failed("k" + i, 2_000 + i);
        room.failed("running", 14_000);
        room.failed("new", 15_000);
        assertEquals(ReadBackoff.MAX_KEYS, room.size());
        assertTrue(room.waiting("new", 15_000));
        assertTrue(room.waiting("running", 15_999));
        room.failed("long", 15_000);
        assertTrue("16 s, not 2", room.waiting("long", 30_999));
        assertFalse(room.waiting("other", 15_000));
        // Another machine starts it all over, deferral included.
        backoff.clear();
        assertFalse(backoff.waiting("new", 200));
    }

    @Test public void givenUpWaitsAreDroppedAndTheyStayBoundedWhileARetryKeepsItsSequence() {
        ReadBackoff backoff = new ReadBackoff();
        // Bounded however many fail.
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
