package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.SplitScreen.Command;
import dev.herdr.android.SplitScreen.Frame;
import dev.herdr.android.SplitScreen.Gesture;
import dev.herdr.android.SplitScreen.RailPlace;
import dev.herdr.android.SplitScreen.State;
import dev.herdr.android.SplitScreen.Touch;
import dev.herdr.android.SplitScreen.Window;
import org.junit.Test;

/**
 * The terminal, the work panel and the rail through fold, unfold, swipes and
 * the menu (Wolf's full-screen Overview of 12-16): on the unfolded split a
 * shown or revealing panel sits beside the terminal, never under a docked
 * rail or a drawer's scrim, and the reveal lands on the saved width.
 */
public final class SplitScreenTest {
    /** A Fold's cover and inner screen, portrait, and the inner screen turned. */
    private static final int FOLDED = 443, UNFOLDED = 852, TURNED = 941;
    /** A tablet: the panel docks beside a docked rail. */
    private static final int WIDE = 1280;
    private static final WorkPanelLayout.Choice SHOWN = WorkPanelLayout.Choice.DEFAULT,
            HIDDEN = new WorkPanelLayout.Choice(0, true);

    /** The events in order: {@link Touch}es and {@link Command}s. */
    private static State run(State s, Object... events) {
        for (Object e : events) {
            s = e instanceof Touch ? SplitScreen.reduce(s, (Touch) e) : SplitScreen.reduce(s, (Command) e);
        }
        return s;
    }

    private static State at(int widthDp, WorkPanelLayout.Choice choice, RailPanel rail) {
        return State.of(Window.of(widthDp), false, choice, rail);
    }

    /** Folded, then unfolded with {@code choice}: a new configuration keeps the choices and nothing else. */
    private static State unfolded(WorkPanelLayout.Choice choice) {
        State folded = at(FOLDED, choice, RailPanel.DEFAULT);
        return State.of(Window.of(UNFOLDED), false, folded.choice, folded.stored);
    }

    @Test public void unfoldedHiddenASwipeFromTheRightEdgeGivesAHalfSplitBesideTheTerminal() {
        State unfolded = unfolded(HIDDEN);
        Frame before = SplitScreen.frame(unfolded);
        assertFalse(before.panel.shown);
        assertEquals("hidden, the rail docks again", RailPlace.DOCKED, before.rail);

        State revealing = run(unfolded, Touch.edgeMove(400));
        assertEquals(Gesture.REVEAL, revealing.motion.gesture);
        Frame live = SplitScreen.frame(revealing);
        assertTrue(live.panel.shown);
        assertEquals("the revealing panel takes the rail's room", RailPlace.CLOSED, live.rail);
        assertFalse(live.modal);
        assertEquals(400, live.terminalDp);

        State released = run(revealing, Touch.edgeUp(400));
        Frame split = SplitScreen.frame(released);
        assertTrue(split.panel.shown);
        assertFalse(split.panel.overlay);
        assertEquals("no width saved: half", 0.5f, split.panel.share, 0f);
        assertEquals("neither docked nor a drawer over the terminal", RailPlace.CLOSED, split.rail);
        assertFalse("no scrim, Back leaves the terminal", split.modal);
        assertEquals(UNFOLDED / 2, split.terminalDp);
        assertFalse(released.choice.hidden);
        assertEquals(Gesture.NONE, released.motion.gesture);
    }

    @Test public void theRevealLandsOnTheSavedWidthWhereverItIsLetGo() {
        WorkPanelLayout.Choice saved = new WorkPanelLayout.Choice(0.38f, true);
        for (float x : new float[] {90, 300, 600, 800}) {
            Frame f = SplitScreen.frame(run(unfolded(saved), Touch.edgeMove(x), Touch.edgeUp(x)));
            assertEquals("let go at " + x, 0.38f, f.panel.share, 1e-6f);
            assertEquals(RailPlace.CLOSED, f.rail);
        }
        // Flung nearly across: the finger is followed only as far as the terminal's minimum.
        Frame far = SplitScreen.frame(run(unfolded(saved), Touch.edgeMove(10)));
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, far.terminalDp);
    }

    @Test public void aRevealLetGoAtTheEdgeOrCancelledLeavesItHiddenAndTheRailDocked() {
        State atEdge = run(unfolded(HIDDEN), Touch.edgeMove(UNFOLDED - 30), Touch.edgeUp(UNFOLDED - 2));
        assertTrue(atEdge.choice.hidden);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(atEdge).rail);
        State cancelled = run(unfolded(HIDDEN), Touch.edgeMove(500), Command.CANCEL);
        assertTrue(cancelled.choice.hidden);
        assertFalse(SplitScreen.frame(cancelled).panel.shown);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(cancelled).rail);
    }

    @Test public void aReleaseOnlyEndsTheGestureItBelongsTo() {
        State hidden = unfolded(HIDDEN), shown = unfolded(SHOWN);
        // No move seen (a stream a new layout ended): the release changes nothing.
        assertSame(hidden, SplitScreen.reduce(hidden, Touch.edgeUp(400)));
        assertSame(shown, SplitScreen.reduce(shown, Touch.dividerUp(400)));
        // The divider's release does not end a reveal, nor the edge's a drag.
        State revealing = run(hidden, Touch.edgeMove(400));
        assertSame(revealing, SplitScreen.reduce(revealing, Touch.dividerUp(400)));
        assertSame(revealing, SplitScreen.reduce(revealing, Touch.dividerMove(300)));
        State dragging = run(shown, Touch.dividerMove(500));
        assertSame(dragging, SplitScreen.reduce(dragging, Touch.edgeUp(400)));
    }

    @Test public void theMenuShowsAndHidesItTheSameWay() {
        State shown = run(unfolded(HIDDEN), Command.MENU_TOGGLE);
        Frame split = SplitScreen.frame(shown);
        assertEquals(0.5f, split.panel.share, 0f);
        assertEquals(RailPlace.CLOSED, split.rail);
        State hidden = run(shown, Command.MENU_TOGGLE);
        assertFalse(SplitScreen.frame(hidden).panel.shown);
        assertEquals("hiding the panel gives the rail back", RailPlace.DOCKED, SplitScreen.frame(hidden).rail);
        // TalkBack's actions are the same two.
        assertEquals(shown.choice, run(hidden, Command.SHOW).choice);
        assertEquals(hidden.choice, run(shown, Command.HIDE).choice);
    }

    @Test public void unfoldedShownTheSplitIsThereAtOnce() {
        Frame f = SplitScreen.frame(unfolded(SHOWN));
        assertTrue(f.panel.shown && !f.panel.overlay);
        assertEquals(0.5f, f.panel.share, 0f);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertTrue(f.terminalDp >= WorkPanelLayout.TERMINAL_MIN_DP);
    }

    @Test public void draggingTheDividerOffTheEdgeHidesItAndTheRailComesBackAsItWasKept() {
        RailPanel strip = RailPanel.DEFAULT.minimize();
        State s = run(at(UNFOLDED, new WorkPanelLayout.Choice(0.42f, false), strip),
                Touch.dividerMove(700), Touch.dividerMove(UNFOLDED - 1));
        assertEquals("the finger is followed, nothing kept yet", 0.42f, s.choice.share, 0f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        s = run(s, Touch.dividerUp(UNFOLDED - 1));
        assertTrue(s.choice.hidden);
        assertEquals(0.42f, s.choice.share, 0f);
        assertEquals("a minimized rail is the strip again", RailPlace.STRIP, SplitScreen.frame(s).rail);
        // And the reveal brings it back at the width it had.
        s = run(s, Touch.edgeMove(600), Touch.edgeUp(600));
        assertEquals(0.42f, SplitScreen.frame(s).panel.share, 1e-6f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        // A divider let go elsewhere keeps exactly that width.
        s = run(s, Touch.dividerMove(500), Touch.dividerUp(500));
        assertEquals((UNFOLDED - 500f) / UNFOLDED, s.choice.share, 1e-6f);
    }

    @Test public void aDrawerOpenedByHandOutlivesOnlyEventsThatChangeNothing() {
        // The ☰ drawer over the split: its scrim, and Back closes it.
        State drawer = State.now(Window.of(UNFOLDED), false, SHOWN, RailPanel.DEFAULT,
                new RailPanel.Shown(true, false, false), SplitScreen.Motion.NONE);
        Frame open = SplitScreen.frame(drawer);
        assertEquals(RailPlace.DRAWER, open.rail);
        assertTrue(open.modal);
        // An idle cancel (a tap on the divider) or showing a shown panel leaves it open.
        assertSame(drawer, SplitScreen.reduce(drawer, Command.CANCEL));
        assertSame(drawer, SplitScreen.reduce(drawer, Command.SHOW));
        // The menu hides the panel: the rail docks, no scrim left.
        Frame hidden = SplitScreen.frame(run(drawer, Command.MENU_TOGGLE));
        assertEquals(RailPlace.DOCKED, hidden.rail);
        assertFalse(hidden.modal);
        // The gesture's drawer over a hidden panel's wide terminal: a reveal shuts it.
        State floated = State.now(Window.of(UNFOLDED), false, HIDDEN, RailPanel.DEFAULT,
                new RailPanel.Shown(true, true, false), SplitScreen.Motion.NONE);
        assertEquals(RailPlace.DRAWER, SplitScreen.frame(floated).rail);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(run(floated, Touch.edgeMove(400))).rail);
    }

    @Test public void onTheUnfoldedSplitAShownOrRevealingPanelNeverHasTheRailBesideOrOverIt() {
        for (int w = WorkPanelLayout.COVER_DP; w <= WorkPanelLayout.SPLIT_DP; w += 23) {
            Object[][] gestures = {
                {Touch.edgeMove(w * 0.6f)},
                {Touch.edgeMove(w * 0.6f), Touch.edgeUp(w * 0.6f)},
                {Command.MENU_TOGGLE},
                {Command.SHOW},
                {Touch.edgeMove(w * 0.1f), Touch.edgeMove(w * 0.8f), Touch.edgeUp(w * 0.8f)},
                {Touch.edgeMove(w - 30), Touch.edgeUp(w - 1)},
                {Command.MENU_TOGGLE, Touch.dividerMove(w * 0.3f)},
                {Command.MENU_TOGGLE, Touch.dividerMove(w * 0.7f), Touch.dividerUp(w * 0.7f)},
                {Command.MENU_TOGGLE, Touch.dividerMove(w - 1), Touch.dividerUp(w - 1)},
            };
            boolean[] shows = {true, true, true, true, true, false, true, true, false};
            for (RailPanel.Mode mode : RailPanel.Mode.values()) {
                RailPlace kept = mode == RailPanel.Mode.OPEN ? RailPlace.DOCKED
                        : mode == RailPanel.Mode.MINIMIZED ? RailPlace.STRIP : RailPlace.CLOSED;
                for (int g = 0; g < gestures.length; g++) {
                    Frame f = SplitScreen.frame(run(at(w, HIDDEN, RailPanel.DEFAULT.with(mode)), gestures[g]));
                    String where = w + " dp, rail " + mode + ", gesture " + g;
                    assertEquals(where, shows[g], f.panel.shown);
                    assertFalse(where, f.modal);
                    if (f.panel.shown) {
                        assertEquals(where, RailPlace.CLOSED, f.rail);
                        assertTrue(where, f.terminalDp >= WorkPanelLayout.TERMINAL_MIN_DP);
                    } else {
                        assertEquals(where, kept, f.rail);
                    }
                }
            }
        }
    }

    @Test public void foldingMidSwipeEndsItAndItsReleaseIsDropped() {
        State revealing = run(unfolded(HIDDEN), Touch.edgeMove(400));
        assertEquals(Gesture.REVEAL, revealing.motion.gesture);
        State folded = State.of(Window.of(FOLDED), false, revealing.choice, revealing.stored);
        Frame f = SplitScreen.frame(folded);
        assertEquals("a fold ends the gesture", Gesture.NONE, folded.motion.gesture);
        assertTrue(f.panel.overlay);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertEquals(FOLDED, f.terminalDp);
        // The cover's pull is the page's own (ScreenLayout, PanelDivider): nothing here moves or is kept.
        assertSame(folded, SplitScreen.reduce(folded, Touch.edgeUp(400)));
        assertSame(folded, SplitScreen.reduce(folded, Touch.edgeMove(200)));
        assertSame(folded, SplitScreen.reduce(folded, Command.MENU_TOGGLE));
        // Unfolded again: still hidden, the rail docked.
        State again = State.of(Window.of(UNFOLDED), false, folded.choice, folded.stored);
        assertFalse(SplitScreen.frame(again).panel.shown);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(again).rail);
    }

    @Test public void turningMidDragNeverKeepsTheOldLayoutsReleaseInTheNewOrientation() {
        WorkPanelLayout.Choice portrait = new WorkPanelLayout.Choice(0.42f, false), landscape = new WorkPanelLayout.Choice(0.3f, false);
        State dragging = run(at(UNFOLDED, portrait, RailPanel.DEFAULT), Touch.dividerMove(400));
        State turned = State.of(Window.of(TURNED), false, landscape, dragging.stored);
        State after = SplitScreen.reduce(turned, Touch.dividerUp(400));
        assertSame(turned, after);
        assertEquals(landscape, after.choice);
    }

    @Test public void turningTheScreenUsesThatOrientationsOwnChoice() {
        WorkPanelLayout.Choice portrait = new WorkPanelLayout.Choice(0.4f, true), landscape = new WorkPanelLayout.Choice(0.3f, false);
        State s = State.of(Window.of(TURNED), false, landscape, unfolded(portrait).stored);
        assertEquals(0.3f, SplitScreen.frame(s).panel.share, 1e-6f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        s = State.of(Window.of(UNFOLDED), false, portrait, s.stored);
        assertFalse(SplitScreen.frame(s).panel.shown);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(s).rail);
    }

    @Test public void aRestartComesBackToTheSameFrame() {
        WorkPanelLayout.Choice hidden = new WorkPanelLayout.Choice(0.35f, true);
        RailPanel rail = RailPanel.DEFAULT.minimize();
        State before = run(at(UNFOLDED, hidden, rail), Touch.edgeMove(300), Touch.edgeUp(300));
        // As the activity keeps them: the split's text, the rail's names.
        State after = at(UNFOLDED, WorkPanelLayout.Choice.parse(before.choice.stored()),
                RailPanel.read(RailPanel.name(rail.mode), RailPanel.name(rail.last), null));
        Frame was = SplitScreen.frame(before), is = SplitScreen.frame(after);
        assertEquals(was.panel.share, is.panel.share, 1e-3f);
        assertEquals(was.rail, is.rail);
        assertEquals(was.terminalDp, is.terminalDp, 1);
    }

    @Test public void wideTheRailStaysDockedAndTheDividerKeepsTheWidthItShowed() {
        State s = at(WIDE, SHOWN, RailPanel.DEFAULT);
        Frame f = SplitScreen.frame(s);
        assertEquals(RailPlace.DOCKED, f.rail);
        assertEquals(240, f.railDp);
        assertEquals(0.3f, f.panel.share, 0f);
        // Dragged nearly across: the terminal keeps its minimum beside the rail, live and kept.
        Frame live = SplitScreen.frame(run(s, Touch.dividerMove(100)));
        assertEquals(RailPlace.DOCKED, live.rail);
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, live.terminalDp, 1);
        State kept = run(s, Touch.dividerMove(100), Touch.dividerUp(100));
        assertEquals("kept as shown", live.panel.share, kept.choice.share, 1e-6f);
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, SplitScreen.frame(kept).terminalDp, 1);
        // The rail closed by hand afterwards: the panel stays as wide, the terminal takes the room.
        State closed = State.now(Window.of(WIDE), false, kept.choice, kept.stored,
                new RailPanel.Shown(false, false, false), SplitScreen.Motion.NONE);
        Frame wider = SplitScreen.frame(closed);
        assertEquals(Math.round(WIDE * live.panel.share), WIDE - wider.terminalDp);
    }

    @Test public void wideTheEdgeRevealKeepsTheWidthItIsLetGoAt() {
        // No snap there: the reveal keeps where it is let go, a saved width or none.
        for (WorkPanelLayout.Choice hidden : new WorkPanelLayout.Choice[] {HIDDEN, new WorkPanelLayout.Choice(0.25f, true)}) {
            State s = run(at(WIDE, hidden, RailPanel.DEFAULT), Touch.edgeMove(768), Touch.edgeUp(768));
            assertFalse(s.choice.hidden);
            assertEquals(0.4f, s.choice.share, 1e-6f);
            assertEquals("both dock", RailPlace.DOCKED, SplitScreen.frame(s).rail);
            State edge = run(at(WIDE, hidden, RailPanel.DEFAULT), Touch.edgeMove(WIDE - 30), Touch.edgeUp(WIDE - 1));
            assertTrue(edge.choice.hidden);
            assertEquals(hidden.share, edge.choice.share, 0f);
        }
    }

    @Test public void theSplitIsMeasuredInsideTheBarsAndTheCutout() {
        // 24 dp of side padding (a landscape bar or a cutout): the terminal keeps its minimum in what is left.
        Window padded = new Window(WIDE, WIDE - 24);
        State s = run(State.of(padded, false, SHOWN, RailPanel.DEFAULT), Touch.dividerMove(100));
        Frame live = SplitScreen.frame(s);
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, live.terminalDp, 1);
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP,
                SplitScreen.frame(run(s, Touch.dividerUp(100))).terminalDp, 1);
        // The mode is still the window's: 652 dp is unfolded, though 628 dp of it is content.
        assertTrue(new Window(652, 628).unfoldedSplit());
    }

    @Test public void aShellHasNoPanelAndNoRail() {
        State shell = State.of(Window.of(UNFOLDED), true, HIDDEN, RailPanel.DEFAULT);
        assertSame(shell, SplitScreen.reduce(shell, Touch.edgeMove(300)));
        assertSame(shell, SplitScreen.reduce(shell, Command.MENU_TOGGLE));
        Frame f = SplitScreen.frame(shell);
        assertFalse(f.panel.shown);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertEquals(UNFOLDED, f.terminalDp);
    }

    @Test public void theRailsWidthsComeFromTheContent() {
        assertEquals(140, SplitScreen.railDockedDp(300));
        assertEquals(200, SplitScreen.railDockedDp(600));
        assertEquals(240, SplitScreen.railDockedDp(UNFOLDED));
        assertEquals(320, SplitScreen.railDrawerDp(UNFOLDED));
        assertEquals(Math.round(300 * 0.86f), SplitScreen.railDrawerDp(300));
    }

    @Test public void aNewConfigurationKeepsAFingerThatItsGeometryDidNotEnd() {
        // A theme mid-drag: the configuration is applied again, and the drag still lets go.
        State dragging = run(at(UNFOLDED, SHOWN, RailPanel.DEFAULT), Touch.dividerMove(400));
        State themed = State.configured(Window.of(UNFOLDED), false, SHOWN, RailPanel.DEFAULT, dragging.motion);
        assertEquals(Gesture.DRAG, themed.motion.gesture);
        State let = run(themed, Touch.dividerUp(400));
        assertEquals(Gesture.NONE, let.motion.gesture);
        assertEquals((UNFOLDED - 400f) / UNFOLDED, let.choice.share, 1e-6f);
        // A new geometry already ended it: configured with no motion, the release is dropped.
        State folded = State.configured(Window.of(UNFOLDED), false, SHOWN, RailPanel.DEFAULT, SplitScreen.Motion.NONE);
        assertSame(folded, SplitScreen.reduce(folded, Touch.dividerUp(400)));
    }

    @Test public void newSidePaddingResizesTheDrawer() {
        // The cover with a drawer open: 40 dp of side insets narrow it with the content.
        Frame bare = SplitScreen.frame(State.now(new Window(360, 360), false, SHOWN, RailPanel.DEFAULT,
                new RailPanel.Shown(true, true, false), SplitScreen.Motion.NONE));
        Frame inset = SplitScreen.frame(State.now(new Window(360, 320), false, SHOWN, RailPanel.DEFAULT,
                new RailPanel.Shown(true, true, false), SplitScreen.Motion.NONE));
        assertEquals(RailPlace.DRAWER, bare.rail);
        assertEquals(310, bare.railDp);
        assertEquals(275, inset.railDp);
        assertTrue(inset.modal);
    }

    @Test public void thePixelsNeverTakeFromTheTerminalsMinimum() {
        // The review's case: 3,343 px at 2.625 is 1,274 dp; the widest panel beside a 240 dp rail.
        float density = 2.625f;
        Window w = new Window(1300, 1274);
        State s = run(State.of(w, false, SHOWN, RailPanel.DEFAULT), Touch.dividerMove(0), Touch.dividerUp(0));
        Frame f = SplitScreen.frame(s);
        assertEquals(RailPlace.DOCKED, f.rail);
        SplitScreen.Widths px = SplitScreen.widths(f, 3343, density);
        assertEquals(630, px.railPx);
        assertTrue(px.terminalPx + " px", px.terminalPx >= Math.ceil(WorkPanelLayout.TERMINAL_MIN_DP * density));
        assertEquals(3343, px.railPx + px.panelPx + px.terminalPx);
        // A drawer floats: it takes nothing from the split.
        Frame cover = SplitScreen.frame(State.now(new Window(360, 360), false, SHOWN, RailPanel.DEFAULT,
                new RailPanel.Shown(true, true, false), SplitScreen.Motion.NONE));
        SplitScreen.Widths drawer = SplitScreen.widths(cover, 945, density);
        assertEquals(Math.round(310 * density), drawer.railPx);
        assertEquals(945, drawer.terminalPx);
    }
}
