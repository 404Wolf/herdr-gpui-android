package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.RecentlySent;
import dev.herdr.android.composer.SendDoubts;
import java.util.List;
import org.junit.Test;

/**
 * What a Send leaves behind: a quiet trace of what left (kept ten minutes, bounded, across a
 * restart), and the doubt of one that may have left (a normal Send of it asks first).
 */
public final class SentTraceTest {
    private static List<String> texts(List<RecentlySent.Entry> entries) {
        List<String> out = new java.util.ArrayList<>();
        for (RecentlySent.Entry e : entries) out.add(e.text);
        return out;
    }

    @Test public void whatLeftIsKeptTenMinutesNewestFirstAndSurvivesARestart() {
        RecentlySent trace = new RecentlySent();
        trace.add("first", "PM herdr", 1_000);
        trace.add("second", "PM herdr", 2_000);
        RecentlySent restarted = RecentlySent.decode(trace.encode());
        assertEquals(List.of("second", "first"), texts(restarted.recent(2_000)));
        assertEquals("PM herdr", restarted.recent(2_000).get(0).where);
        assertEquals(List.of("second"), texts(restarted.recent(1_000 + RecentlySent.KEEP_MS)));
        assertTrue(restarted.purge(2_000 + RecentlySent.KEEP_MS));
        assertTrue(restarted.recent(2_000 + RecentlySent.KEEP_MS).isEmpty());
        assertTrue("nothing unreadable comes back", RecentlySent.decode("{broken").recent(0).isEmpty());
    }

    @Test public void theTraceIsBoundedTheOldestGoingFirst() {
        RecentlySent trace = new RecentlySent();
        for (int i = 0; i < RecentlySent.MAX + 5; i++) trace.add("m" + i, "", 100 + i);
        List<RecentlySent.Entry> kept = trace.recent(200);
        assertEquals(RecentlySent.MAX, kept.size());
        assertEquals("m" + (RecentlySent.MAX + 4), kept.get(0).text);
        assertFalse(texts(kept).contains("m0"));
    }

    @Test public void aDoubtIsTheExactDraftOfItsOwnerAndGoesWhenResolved() {
        SendDoubts doubts = new SendDoubts();
        doubts.add("hostA\u0001t1", "run the tests", 1);
        SendDoubts restarted = SendDoubts.decode(doubts.encode());
        assertTrue(restarted.doubtful("hostA\u0001t1", "run the tests"));
        assertFalse("another pane's draft", restarted.doubtful("hostA\u0001t2", "run the tests"));
        assertFalse("edited since", restarted.doubtful("hostA\u0001t1", "run the tests now"));
        assertTrue(restarted.remove("hostA\u0001t1", "run the tests"));
        assertFalse(restarted.doubtful("hostA\u0001t1", "run the tests"));
    }

    @Test public void doubtsAreBounded() {
        SendDoubts doubts = new SendDoubts();
        for (int i = 0; i <= SendDoubts.MAX; i++) doubts.add("o", "m" + i, i);
        assertFalse("the oldest went", doubts.doubtful("o", "m0"));
        assertTrue(doubts.doubtful("o", "m" + SendDoubts.MAX));
    }
}
