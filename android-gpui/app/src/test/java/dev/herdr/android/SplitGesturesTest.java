package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
    private static final WorkPanelLayout.Choice HIDDEN = new WorkPanelLayout.Choice(0, true);
    /** No finger down: the unfolded window with the Overview hidden. */
    private static final SplitScreen.State IDLE =
            SplitScreen.State.of(SplitScreen.Window.of(852), false, HIDDEN, RailPanel.DEFAULT);
    /** What the views hand on: only their identity matters here. */
    private static final Runnable DIVIDER_MOVE = () -> { }, EDGE_MOVE = () -> { }, NEW_MOVE = () -> { }, UP = () -> { };

    /** A live reveal: both streams down with a move waiting, and the reducer's motion. */
    private static SplitGestures live() {
        SplitGestures g = new SplitGestures();
        g.geometry(UNFOLDED, IDLE);
        g.divider.down();
        g.divider.move(DIVIDER_MOVE);
        g.edge.down();
        g.edge.move(EDGE_MOVE);
        g.motion(SplitScreen.reduce(IDLE, SplitScreen.Touch.edgeMove(500)).motion);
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
        assertNotNull(new SplitGestures().geometry(UNFOLDED, IDLE));
    }

    @Test public void aThemeOrAKeyboardLeavesALiveFingerAlone() {
        SplitGestures g = live();
        // The same width, orientation, content and left padding: a theme, or bottom insets.
        assertNull(g.geometry(new Geometry(852, false, 2236, 0), IDLE));
        assertEquals(SplitScreen.Gesture.REVEAL, g.motion().gesture);
        assertTrue(g.edge.current());
        assertSame(EDGE_MOVE, g.edge.frame());
        assertEquals(Collections.singletonList(UP), g.edge.up(UP));
    }

    @Test public void aFoldEndsTheStreamsAndTheMotionTogether() {
        SplitGestures g = live();
        assertNotNull(g.geometry(new Geometry(443, false, 1163, 0), IDLE));
        assertEnded(g);
    }

    @Test public void aTurnEndsThemEvenAtTheSameWidth() {
        SplitGestures g = live();
        assertNotNull(g.geometry(new Geometry(852, true, 2236, 0), IDLE));
        assertEnded(g);
    }

    @Test public void newSidePaddingEndsThemAtTheSameConfiguration() {
        // Insets alone: the content narrows, or its origin moves under the finger.
        SplitGestures narrower = live();
        assertNotNull(narrower.geometry(new Geometry(852, false, 2131, 0), IDLE));
        assertEnded(narrower);
        SplitGestures moved = live();
        assertNotNull(moved.geometry(new Geometry(852, false, 2236, 105), IDLE));
        assertEnded(moved);
    }

    @Test public void aNewFingerAfterTheChangeCounts() {
        SplitGestures g = live();
        g.geometry(new Geometry(941, true, 2470, 0), IDLE);
        g.edge.down();
        g.edge.move(NEW_MOVE);
        assertEquals(java.util.Arrays.asList(NEW_MOVE, UP), g.edge.up(UP));
    }

    @Test public void aNewGeometryUnderALiveRevealPutsTheRailBackAsStored() {
        // Unfolded, the Overview hidden: the reveal closes the docked rail (or the strip) to make room.
        for (RailPanel stored : new RailPanel[] {RailPanel.DEFAULT, RailPanel.DEFAULT.minimize()}) {
            SplitGestures g = new SplitGestures();
            SplitScreen.State idle = SplitScreen.State.of(SplitScreen.Window.of(852), false, HIDDEN, stored);
            SplitScreen.RailPlace kept = SplitScreen.frame(idle).rail;
            g.geometry(UNFOLDED, idle);
            g.edge.down();
            g.edge.move(EDGE_MOVE);
            SplitScreen.State revealing = SplitScreen.reduce(idle, SplitScreen.Touch.edgeMove(500));
            g.motion(revealing.motion);
            assertEquals(SplitScreen.RailPlace.CLOSED, SplitScreen.frame(revealing).rail);
            // New side insets at the same configuration: the reveal ends, and the rail comes back.
            SplitScreen.State after = g.geometry(new Geometry(852, false, 2131, 105), revealing);
            assertEnded(g);
            assertSame(SplitScreen.Motion.NONE, after.motion);
            SplitScreen.Frame f = SplitScreen.frame(after);
            assertEquals(stored.mode == RailPanel.Mode.OPEN ? SplitScreen.RailPlace.DOCKED : SplitScreen.RailPlace.STRIP, kept);
            assertEquals(kept, f.rail);
            assertFalse("the Overview stays hidden", f.panel.shown);
            assertTrue(after.choice.hidden);
        }
    }

    @Test public void newInsetsWithNoFingerDownKeepADrawerOpenedByHand() {
        // The cover, the drawer opened with the menu button: no gesture to end, nothing to put back.
        SplitScreen.State drawer = SplitScreen.State.now(new SplitScreen.Window(360, 360), false,
                WorkPanelLayout.Choice.DEFAULT, RailPanel.DEFAULT, new RailPanel.Shown(true, true, false),
                SplitScreen.Motion.NONE);
        SplitGestures g = new SplitGestures();
        g.geometry(new Geometry(360, false, 945, 0), drawer);
        assertSame(drawer, g.geometry(new Geometry(360, false, 840, 105), drawer));
        assertEquals(SplitScreen.RailPlace.DRAWER, SplitScreen.frame(drawer).rail);
        assertTrue(SplitScreen.frame(drawer).modal);
    }
}
