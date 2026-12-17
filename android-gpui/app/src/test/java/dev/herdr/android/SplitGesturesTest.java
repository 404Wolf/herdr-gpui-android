package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.SplitGestures.Geometry;
import java.util.Collections;
import org.junit.Test;

/**
 * The size callback, the insets callback and the orientation report one
 * geometry: a new one ends the divider's and the edge's streams and the
 * reducer's motion together, and anything else leaves a live finger alone.
 */
public final class SplitGesturesTest {
    private static final Geometry UNFOLDED = new Geometry(852, false, 2236, 0);
    /** What the views hand on: only their identity matters here. */
    private static final Runnable DIVIDER_MOVE = () -> { }, EDGE_MOVE = () -> { }, NEW_MOVE = () -> { }, UP = () -> { };

    /** A live reveal: both streams down with a move waiting, and the reducer's motion. */
    private static SplitGestures live() {
        SplitGestures g = new SplitGestures();
        g.geometry(UNFOLDED);
        g.divider.down();
        g.divider.move(DIVIDER_MOVE);
        g.edge.down();
        g.edge.move(EDGE_MOVE);
        SplitScreen.State hidden = SplitScreen.State.of(SplitScreen.Window.of(852), false,
                new WorkPanelLayout.Choice(0, true), RailPanel.DEFAULT);
        g.motion(SplitScreen.reduce(hidden, SplitScreen.Touch.edgeMove(500)).motion);
        assertEquals(SplitScreen.Gesture.REVEAL, g.motion().gesture);
        return g;
    }

    private static void assertEnded(SplitGestures g) {
        assertSame(SplitScreen.Motion.NONE, g.motion());
        assertFalse(g.divider.current());
        assertFalse(g.edge.current());
        assertNull("the waiting move is dropped", g.edge.frame());
        assertEquals("and so is the release", Collections.emptyList(), g.edge.up(UP));
        assertEquals(Collections.emptyList(), g.divider.up(UP));
    }

    @Test public void theFirstGeometryLaysTheFrameOut() {
        assertTrue(new SplitGestures().geometry(UNFOLDED));
    }

    @Test public void aThemeOrAKeyboardLeavesALiveFingerAlone() {
        SplitGestures g = live();
        // The same width, orientation, content and left padding: a theme, or bottom insets.
        assertFalse(g.geometry(new Geometry(852, false, 2236, 0)));
        assertEquals(SplitScreen.Gesture.REVEAL, g.motion().gesture);
        assertTrue(g.edge.current());
        assertSame(EDGE_MOVE, g.edge.frame());
        assertEquals(Collections.singletonList(UP), g.edge.up(UP));
    }

    @Test public void aFoldEndsTheStreamsAndTheMotionTogether() {
        SplitGestures g = live();
        assertTrue(g.geometry(new Geometry(443, false, 1163, 0)));
        assertEnded(g);
    }

    @Test public void aTurnEndsThemEvenAtTheSameWidth() {
        SplitGestures g = live();
        assertTrue(g.geometry(new Geometry(852, true, 2236, 0)));
        assertEnded(g);
    }

    @Test public void newSidePaddingEndsThemAtTheSameConfiguration() {
        // Insets alone: the content narrows, or its origin moves under the finger.
        SplitGestures narrower = live();
        assertTrue(narrower.geometry(new Geometry(852, false, 2131, 0)));
        assertEnded(narrower);
        SplitGestures moved = live();
        assertTrue(moved.geometry(new Geometry(852, false, 2236, 105)));
        assertEnded(moved);
    }

    @Test public void aNewFingerAfterTheChangeCounts() {
        SplitGestures g = live();
        g.geometry(new Geometry(941, true, 2470, 0));
        g.edge.down();
        g.edge.move(NEW_MOVE);
        assertEquals(java.util.Arrays.asList(NEW_MOVE, UP), g.edge.up(UP));
    }
}
