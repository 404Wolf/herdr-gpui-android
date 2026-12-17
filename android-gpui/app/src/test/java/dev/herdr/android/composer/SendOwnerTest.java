package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A composer Send's text and its owner come from one pane, read together at the tap. */
public final class SendOwnerTest {
    private static final String HOST = "core-1", REV = "rev-7";

    @Test
    public void aDraftNotYetRebindedAfterASwitchHasNoOwner() {
        // The poll worker moved the connection to pane B; the composer still shows A's draft (its
        // rebind is posted to main). A Send now must not pair A's text with B's owner.
        assertNull(SendOwner.of(HOST, REV, "A", HOST, REV, "B", 4, 9));
        // Another computer or profile revision with the same pane id is another pane.
        assertNull(SendOwner.of(HOST, REV, "A", "core-2", REV, "A", 4, 9));
        assertNull(SendOwner.of(HOST, REV, "A", HOST, "rev-8", "A", 4, 9));
        // The composer caught up: B's draft, B's owner.
        SendOwner b = SendOwner.of(HOST, REV, "B", HOST, REV, "B", 4, 9);
        assertNotNull(b);
        assertEquals("B", b.pane);
        assertEquals(4, b.generation);
        assertEquals(9, b.attach);
        // No connection generation: nothing to own.
        assertNull(SendOwner.of(HOST, REV, "A", HOST, REV, "A", 0, 9));
    }

    @Test
    public void aWriteReachesOnlyTheOwnersPaneConnectionAndAttach() {
        SendOwner a = SendOwner.of(HOST, REV, "A", HOST, REV, "A", 4, 9);
        assertNotNull(a);
        assertTrue(a.writesTo(HOST, REV, "A", 4, 9));
        // Switched to B after the tap, before the write: refused, the draft stays.
        assertFalse(a.writesTo(HOST, REV, "B", 4, 9));
        // A reconnect (a new connection) or a re-attach of the same pane is not the tap's.
        assertFalse(a.writesTo(HOST, REV, "A", 5, 9));
        assertFalse(a.writesTo(HOST, REV, "A", 4, 10));
    }

    @Test
    public void aDeferredSendKeepsItsTapsOwnerAndChecksTheDraftAtItsEnd() {
        // Enter tapped in A while the words were still coming: its owner is read then.
        SendOwner tapped = SendOwner.of(HOST, REV, "A", HOST, REV, "A", 4, 9);
        assertNotNull(tapped);
        // At the end the screen shows B's draft: A's owner does not own it, nothing is sent.
        assertFalse(tapped.ownsDraft(HOST, REV, "B"));
        // Back in A, but the link reconnected meanwhile: the finished draft stays.
        assertTrue(tapped.ownsDraft(HOST, REV, "A"));
        assertFalse(tapped.writesTo(HOST, REV, "A", 6, 2));
    }

    @Test
    public void aShellOrCompanionOwnsItsOneTargetAsOnMain() {
        // A raw shell names no pane and may have no host or revision: its toolbar Enter still
        // has an owner, the one connection on screen.
        SendOwner shell = SendOwner.of("", null, "", null, null, "", 3, 0);
        assertNotNull(shell);
        assertTrue(shell.writesTo(null, null, "", 3, 0));
        assertFalse(shell.writesTo(null, null, "", 4, 0));
        // The companion's pane, on its own connection.
        SendOwner companion = SendOwner.of("", null, "t1", null, null, "t1", 2, 0);
        assertNotNull(companion);
        assertTrue(companion.writesTo("", "", "t1", 2, 0));
    }
}
