package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Send and Enter carry the draft's pane from the tap to the write: the composer's snapshot
 * ({@link PanePick#target}) names it, and a pane attached in between never takes the input.
 */
public final class InputOwnerTest {
    private static final long CONNECTION = 7;
    private final PanePick pick = new PanePick();
    private String shown = "A";
    private long now = 1_000;

    /** The composer's snapshot: the draft shown belongs to the pane input goes to now. */
    private InputOwner draftOwner() {
        return new InputOwner("h", pick.target(shown).pane, CONNECTION);
    }

    @Test public void aSendForAStaysWithAWhenAPickOfBIsAttachedBeforeItIsWritten() {
        shown = pick.polled(shown, "A", true, now);
        // B is picked: the draft shown is still A's, the pane drawn.
        shown = "B";
        pick.ask("B", now);
        InputOwner owner = draftOwner();
        assertEquals("A", owner.pane);
        assertTrue("A still attached: it may be typed now", owner.mayWrite(CONNECTION, pick.attached()));
        // Send tapped; the core attaches B while the draft is saved.
        now += 100;
        shown = pick.polled(shown, "B", true, now);
        assertEquals("B", pick.target(shown).pane);
        assertEquals("held, it goes into A's lane", "A", owner.pane);
        assertTrue(owner.sameComputer("h"));
        assertFalse("typed live, it is refused: B is attached", owner.mayWrite(CONNECTION, pick.attached()));
    }

    @Test public void anotherConnectionOrComputerIsNotTheDraftsOwn() {
        shown = pick.polled(shown, "A", true, now);
        InputOwner owner = draftOwner();
        assertFalse("a reconnect attached A again: not the attach typed for", owner.mayWrite(CONNECTION + 1, "A"));
        assertFalse(owner.sameComputer("other"));
        assertFalse("no pane: nothing is written", new InputOwner("h", "", CONNECTION).mayWrite(CONNECTION, ""));
    }
}
