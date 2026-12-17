package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LinkLadderTest {
    @Test
    public void theStepsStartShortAndSettleAtFourSeconds() {
        LinkLadder ladder = new LinkLadder(() -> 0.5);
        long[] seen = new long[10];
        for (int i = 0; i < seen.length; i++) seen[i] = ladder.next(i * 100L);
        assertEquals(0, seen[0]);
        assertEquals(250, seen[1]);
        assertEquals(500, seen[2]);
        assertEquals(1_000, seen[3]);
        assertEquals(1_000, seen[4]);
        assertEquals(2_000, seen[5]);
        assertEquals(2_000, seen[6]);
        for (int i = 7; i < seen.length; i++) assertEquals(4_000, seen[i]);
    }

    @Test
    public void everyStepButTheFirstVariesByAFifthEitherWay() {
        LinkLadder low = new LinkLadder(() -> 0.0);
        LinkLadder high = new LinkLadder(() -> 0.999_999);
        assertEquals(0, low.next(0));
        assertEquals(0, high.next(0));
        assertEquals(200, low.next(0));
        assertEquals(300, high.next(0));
        for (int i = 0; i < 10; i++) {
            long l = low.next(0), h = high.next(0);
            assertTrue(l < h);
        }
    }

    @Test
    public void afterTwoMinutesOfFailuresItDialsEveryTenSecondsForever() {
        LinkLadder ladder = new LinkLadder(() -> 0.5);
        ladder.next(0);
        assertEquals(250, ladder.next(1_000));
        assertEquals(LinkLadder.SLOW_MS, ladder.next(LinkLadder.SLOW_AFTER_MS));
        for (int i = 0; i < 100; i++) assertEquals(LinkLadder.SLOW_MS, ladder.next(LinkLadder.SLOW_AFTER_MS + i * 10_000L));
    }

    @Test
    public void aResetStartsAgainFromTheFirstStep() {
        LinkLadder ladder = new LinkLadder(() -> 0.5);
        for (int i = 0; i < 9; i++) ladder.next(i);
        ladder.reset();
        assertEquals(0, ladder.steps());
        assertEquals(0, ladder.next(500_000));
        assertEquals(250, ladder.next(500_001));
    }
}
