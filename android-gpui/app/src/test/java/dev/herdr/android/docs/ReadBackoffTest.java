package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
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

    // Source-text pin: docs/source-pins.md, "docs". Wiring, needs a device test.
    @Test public void thePanelsBeadReadsWaitOnTheBackoff() {
        String panel = SourceText.of("WorkPanel");
        String step = SourceText.body(panel, "step");
        // Both loops, the open beads' and the beads in view, skip a bead that is waiting.
        assertEquals(2, step.split("if \\(backoff\\.waiting\\(bead, SystemClock\\.elapsedRealtime\\(\\)\\)\\) continue;", -1).length - 1);
        String read = SourceText.body(panel, "readBead");
        assertTrue(read.contains("backoff.failed(key, SystemClock.elapsedRealtime());\n                return;\n            }\n"
                + "            backoff.forget(key);"));
        assertTrue(SourceText.body(panel, "opened").contains("backoff.forget(beadKey(id));"));
        // Every open goes through opened(); another machine clears every wait.
        assertEquals(3, panel.split("opened\\((own|id)\\);", -1).length - 1);
        assertFalse(panel.contains("openedAt.put(id, SystemClock.elapsedRealtime());\n                loggedPlan"));
        assertTrue(panel.contains("            confirmed.clear();\n            backoff.clear();\n"));
    }
}
