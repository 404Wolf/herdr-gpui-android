package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** The panel's finger, as the activity gets it: a move a frame, the release last, nothing from an old layout. */
public final class GestureStreamTest {
    @Test public void movesAreCoalescedToTheLatestOncePerFrame() {
        GestureStream<String> s = new GestureStream<>();
        s.down();
        assertTrue("the first move posts the frame callback", s.move("m1"));
        assertFalse(s.move("m2"));
        assertEquals("m2", s.frame());
        assertNull("nothing waits after the frame", s.frame());
        assertTrue(s.move("m3"));
        assertEquals(Arrays.asList("m3", "up"), s.up("up"));
    }

    @Test public void aFastSwipeWhoseOnlyMoveWasCoalescedStillCounts() {
        GestureStream<String> s = new GestureStream<>();
        s.down();
        s.move("move");
        // Let go before the frame: the move goes first, then the release.
        assertEquals(Arrays.asList("move", "up"), s.up("up"));
        assertNull("the frame that was posted hands on nothing more", s.frame());
    }

    @Test public void aNewLayoutDropsTheWaitingMoveAndTheRelease() {
        GestureStream<String> s = new GestureStream<>();
        s.down();
        s.move("old move");
        s.end();
        assertNull(s.frame());
        assertFalse(s.move("late move"));
        assertNull(s.frame());
        assertEquals(Collections.emptyList(), s.up("old release"));
        // The next finger is a new stream.
        s.down();
        assertTrue(s.current());
        assertTrue(s.move("new move"));
        assertEquals("new move", s.frame());
    }

    @Test public void aNewFingerBeforeTheOldFrameRanIsHandedOnByThatFrame() {
        GestureStream<String> s = new GestureStream<>();
        s.down();
        assertTrue(s.move("old"));
        s.end();
        s.down();
        assertFalse("a frame is already posted", s.move("new"));
        assertEquals("new", s.frame());
    }

    @Test public void aTapHandsOnOnlyTheRelease() {
        GestureStream<String> s = new GestureStream<>();
        s.down();
        assertEquals(Collections.singletonList("tap"), s.up("tap"));
        assertFalse(s.current());
    }
}
