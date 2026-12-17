package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.InputOwner;
import dev.herdr.android.composer.PanePick;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** Who a gesture types for, read once at the gesture: never a pane a pick still waits on. */
public final class InputOwnerTest {
    private final AtomicInteger epochReads = new AtomicInteger();

    private InputOwner tap(PanePick pick, String pane, String corePane, boolean inputOpen, long epoch) {
        return InputOwner.onScreen("hostA", "rev1", 3, 7, pane, corePane, pick, true, true, 41, inputOpen, () -> {
            epochReads.incrementAndGet();
            return epoch;
        });
    }

    @Test public void theAttachedPaneTakesInputWithTheEpochReadAtTheGesture() {
        InputOwner owner = tap(new PanePick(), "t1", "t1", true, 9);
        assertTrue(owner.writable());
        assertEquals(41, owner.attach);
        assertEquals(9, owner.epoch);
        assertEquals("t1", owner.pane);
    }

    @Test public void aPaneAPickStillWaitsOnIsNoTargetUntilTheCoreAttachesIt() {
        PanePick pick = new PanePick();
        pick.ask("t2", 1_000);
        InputOwner waiting = tap(pick, "t2", "t1", true, 9);
        assertFalse("the core still shows t1", waiting.writable());
        assertEquals(0, epochReads.get());
        pick.polled("t2", "t2", true, 1_100);
        assertTrue(tap(pick, "t2", "t2", true, 9).writable());
    }

    @Test public void aClosedLinkOrAnotherPaneIsNoTargetAndItsEpochIsNeverRead() {
        assertFalse(tap(new PanePick(), "t1", "t1", false, 9).writable());
        assertFalse(tap(new PanePick(), "t1", "t2", true, 9).writable());
        assertFalse("a closed gate's epoch", tap(new PanePick(), "t1", "t1", true, -1).writable());
        assertEquals("read only for the attached pane with input open", 1, epochReads.get());
    }

    @Test public void anOwnerIsItsConnectionOnlyAtTheRevisionGenerationAndSessionItWasReadOn() {
        InputOwner owner = tap(new PanePick(), "t1", "t1", true, 9);
        assertTrue(owner.matches("hostA", "rev1", 3, 7));
        assertFalse("the profile was edited", owner.matches("hostA", "rev2", 3, 7));
        assertFalse("a new connection", owner.matches("hostA", "rev1", 4, 7));
        assertFalse("a new session", owner.matches("hostA", "rev1", 3, 8));
        assertFalse(owner.matches("hostB", "rev1", 3, 7));
    }

    @Test public void aShellAndTheCompanionAreBoundByTheirConnectionAlone() {
        InputOwner shell = InputOwner.shell("hostA", "rev1", 5);
        assertTrue("a transport is never refused for having no attach", shell.writable());
        assertTrue(shell.matches("hostA", "rev1", 5, 0));
        assertFalse(shell.matches("hostA", "rev1", 6, 0));
        InputOwner companion = InputOwner.companion(null, null, 2, "t1");
        assertTrue(companion.writable());
        assertTrue(companion.matches(null, null, 2, 99));
        assertEquals(InputOwner.Kind.COMPANION, companion.kind);
    }
}
