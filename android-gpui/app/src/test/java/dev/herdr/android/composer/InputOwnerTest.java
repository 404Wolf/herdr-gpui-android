package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * A tap's owner against the core's replies (the real {@link PanePick}): what was typed for pane
 * A is A's, whatever is picked or attached before it is written.
 */
public final class InputOwnerTest {
    private static final long CONNECTION = 7;
    private final PanePick pick = new PanePick();
    private String shown = "A";
    private long attach = 41;
    private long now = 1_000;

    /** The core's full reply: {@code pane} attached, with a new attach when it changed. */
    private void attached(String pane) {
        if (!pane.equals(pick.attached())) attach++;
        shown = pick.polled(shown, pane, true, now);
    }

    /** A tap as the activity reads it: the draft's pane, and its attach if it is the attached one. */
    private InputOwner tap(String draftPane) {
        return new InputOwner("h", draftPane, CONNECTION, draftPane.equals(pick.attached()) ? attach : 0);
    }

    private boolean live(InputOwner owner) {
        return owner.liveOn("h", CONNECTION, pick.attached(), attach);
    }

    @Test public void aSendForAIsNeverBsWhenBIsAttachedBeforeItIsWritten() {
        attached("A");
        InputOwner owner = tap("A");
        assertTrue("A is attached: typed live on its attach", owner.attached() && live(owner));
        long tappedOn = owner.attach;
        // B is picked and attached while A's Send saves its draft (r3 B1).
        shown = "B";
        pick.ask("B", now);
        now += 100;
        attached("B");
        assertEquals("B", shown);
        assertEquals("held, it goes into A's lane", "A", owner.pane);
        assertEquals("typed live, it names A's attach, which the native side refuses now", tappedOn, owner.attach);
        assertFalse(live(owner));
    }

    @Test public void anEmptySendForAFlushesNothingOnceBIsAttached() {
        attached("A");
        InputOwner owner = tap("A");
        pick.ask("B", now);
        attached("B");
        // flushHeld(owner) types A's held messages only while A is live for this tap (r4 B2);
        // B's are never chosen, and its Enter stays A's.
        assertFalse(live(owner));
        assertEquals("A", owner.pane);
    }

    @Test public void aPaneNotAttachedAtTheTapIsNeverTypedLive() {
        attached("A");
        // B picked, not attached yet: the composer shows B's draft.
        shown = "B";
        pick.ask("B", now);
        InputOwner owner = tap("B");
        assertFalse(owner.attached());
        attached("B");
        assertFalse("attached later is not the attach tapped over", live(owner));
    }

    @Test public void anotherConnectionOrComputerIsNotTheTapsOwn() {
        attached("A");
        InputOwner owner = tap("A");
        assertFalse(owner.liveOn("h", CONNECTION + 1, "A", attach));
        assertFalse(owner.liveOn("other", CONNECTION, "A", attach));
        assertFalse(owner.sameComputer("other"));
        assertTrue(owner.sameComputer("h"));
    }
}
