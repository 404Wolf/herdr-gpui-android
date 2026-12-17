package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.SplitScreen.Event;
import dev.herdr.android.SplitScreen.Frame;
import dev.herdr.android.SplitScreen.RailPlace;
import dev.herdr.android.SplitScreen.State;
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

    private static State run(State s, Event... events) {
        for (Event e : events) s = SplitScreen.reduce(s, e);
        return s;
    }

    private static State unfoldedHidden(WorkPanelLayout.Choice hidden) {
        return run(State.of(FOLDED, false, hidden, RailPanel.DEFAULT), Event.resized(UNFOLDED, false, hidden));
    }

    @Test public void unfoldedHiddenASwipeFromTheRightEdgeGivesAHalfSplitBesideTheTerminal() {
        State unfolded = unfoldedHidden(HIDDEN);
        Frame before = SplitScreen.frame(unfolded);
        assertFalse(before.panel.shown);
        assertEquals("hidden, the rail docks again", RailPlace.DOCKED, before.rail);

        State revealing = run(unfolded, Event.edgeMove(400));
        Frame live = SplitScreen.frame(revealing);
        assertTrue(live.panel.shown);
        assertEquals("the revealing panel takes the rail's room", RailPlace.CLOSED, live.rail);
        assertEquals(400, live.terminalDp);

        State released = run(revealing, Event.edgeUp(400));
        Frame split = SplitScreen.frame(released);
        assertTrue(split.panel.shown);
        assertFalse(split.panel.overlay);
        assertEquals("no width saved: half", 0.5f, split.panel.share, 0f);
        assertEquals("neither docked nor a drawer over the terminal", RailPlace.CLOSED, split.rail);
        assertEquals(UNFOLDED / 2, split.terminalDp);
        assertFalse(released.choice.hidden);
        assertFalse(released.moving());
    }

    @Test public void theRevealLandsOnTheSavedWidthWhereverItIsLetGo() {
        WorkPanelLayout.Choice saved = new WorkPanelLayout.Choice(0.38f, true);
        for (float x : new float[] {90, 300, 600, 800}) {
            State s = run(unfoldedHidden(saved), Event.edgeMove(x), Event.edgeUp(x));
            assertEquals("let go at " + x, 0.38f, SplitScreen.frame(s).panel.share, 1e-6f);
            assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        }
        // Flung nearly across: the finger is followed only as far as the terminal's minimum.
        Frame far = SplitScreen.frame(run(unfoldedHidden(saved), Event.edgeMove(10)));
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, far.terminalDp);
    }

    @Test public void aRevealLetGoAtTheEdgeOrCancelledLeavesItHiddenAndTheRailDocked() {
        State atEdge = run(unfoldedHidden(HIDDEN), Event.edgeMove(UNFOLDED - 30), Event.edgeUp(UNFOLDED - 2));
        assertTrue(atEdge.choice.hidden);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(atEdge).rail);
        State cancelled = run(unfoldedHidden(HIDDEN), Event.edgeMove(500), Event.CANCEL);
        assertTrue(cancelled.choice.hidden);
        assertFalse(SplitScreen.frame(cancelled).panel.shown);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(cancelled).rail);
    }

    @Test public void theMenuShowsAndHidesItTheSameWay() {
        State shown = run(unfoldedHidden(HIDDEN), Event.MENU_TOGGLE);
        Frame split = SplitScreen.frame(shown);
        assertEquals(0.5f, split.panel.share, 0f);
        assertEquals(RailPlace.CLOSED, split.rail);
        State hidden = run(shown, Event.MENU_TOGGLE);
        assertFalse(SplitScreen.frame(hidden).panel.shown);
        assertEquals("hiding the panel gives the rail back", RailPlace.DOCKED, SplitScreen.frame(hidden).rail);
        // TalkBack's actions are the same two.
        assertEquals(shown.choice, run(hidden, Event.SHOW).choice);
        assertEquals(hidden.choice, run(shown, Event.HIDE).choice);
    }

    @Test public void unfoldedShownTheSplitIsThereAtOnce() {
        State s = run(State.of(FOLDED, false, SHOWN, RailPanel.DEFAULT), Event.resized(UNFOLDED, false, SHOWN));
        Frame f = SplitScreen.frame(s);
        assertTrue(f.panel.shown && !f.panel.overlay);
        assertEquals(0.5f, f.panel.share, 0f);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertTrue(f.terminalDp >= WorkPanelLayout.TERMINAL_MIN_DP);
    }

    @Test public void draggingTheDividerOffTheEdgeHidesItAndTheRailComesBackAsItWasKept() {
        RailPanel strip = RailPanel.DEFAULT.minimize();
        State s = run(State.of(UNFOLDED, false, new WorkPanelLayout.Choice(0.42f, false), strip),
                Event.dividerMove(700), Event.dividerMove(UNFOLDED - 1));
        assertEquals("the finger is followed, nothing kept yet", 0.42f, s.choice.share, 0f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        s = run(s, Event.dividerUp(UNFOLDED - 1));
        assertTrue(s.choice.hidden);
        assertEquals(0.42f, s.choice.share, 0f);
        assertEquals("a minimized rail is the strip again", RailPlace.STRIP, SplitScreen.frame(s).rail);
        // And the reveal brings it back at the width it had.
        s = run(s, Event.edgeMove(600), Event.edgeUp(600));
        assertEquals(0.42f, SplitScreen.frame(s).panel.share, 1e-6f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        // A divider let go elsewhere keeps exactly that width.
        s = run(s, Event.dividerMove(500), Event.dividerUp(500));
        assertEquals((UNFOLDED - 500f) / UNFOLDED, s.choice.share, 1e-6f);
    }

    @Test public void aDrawerOpenedByHandNeverOutlivesAPanelEvent() {
        // The ☰ drawer over the split, then the menu hides the panel: the rail docks, no scrim left.
        State drawer = new State(UNFOLDED, false, SHOWN, RailPanel.DEFAULT, new RailPanel.Shown(true, false, false),
                Float.NaN);
        assertEquals(RailPlace.DRAWER, SplitScreen.frame(drawer).rail);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(run(drawer, Event.MENU_TOGGLE)).rail);
        // The gesture's drawer over a hidden panel's wide terminal: a reveal shuts it.
        State floated = new State(UNFOLDED, false, HIDDEN, RailPanel.DEFAULT, new RailPanel.Shown(true, true, false),
                Float.NaN);
        assertEquals(RailPlace.DRAWER, SplitScreen.frame(floated).rail);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(run(floated, Event.edgeMove(400))).rail);
    }

    @Test public void onTheUnfoldedSplitAShownOrRevealingPanelNeverHasTheRailBesideOrOverIt() {
        Event[][] gestures = {
            {Event.edgeMove(300)}, {Event.edgeMove(300), Event.edgeUp(300)}, {Event.MENU_TOGGLE},
            {Event.SHOW}, {Event.edgeMove(120), Event.edgeMove(700), Event.edgeUp(700)},
            {Event.MENU_TOGGLE, Event.dividerMove(200)}, {Event.MENU_TOGGLE, Event.dividerUp(600)},
        };
        for (int w = WorkPanelLayout.COVER_DP; w <= WorkPanelLayout.SPLIT_DP; w += 23) {
            for (RailPanel.Mode mode : RailPanel.Mode.values()) {
                for (Event[] gesture : gestures) {
                    State s = run(State.of(w, false, HIDDEN, RailPanel.DEFAULT.with(mode)), gesture);
                    Frame f = SplitScreen.frame(s);
                    if (!f.panel.shown) continue;
                    String at = w + " dp, rail " + mode;
                    assertTrue(at, f.rail == RailPlace.CLOSED);
                    assertTrue(at, f.terminalDp >= WorkPanelLayout.TERMINAL_MIN_DP);
                }
            }
        }
    }

    @Test public void foldingPutsThePageAwayAndTheCoverIgnoresTheSplitsGestures() {
        State split = run(unfoldedHidden(HIDDEN), Event.MENU_TOGGLE);
        State folded = run(split, Event.edgeMove(400), Event.resized(FOLDED, false, split.choice));
        Frame f = SplitScreen.frame(folded);
        assertFalse("a fold ends the gesture", folded.moving());
        assertTrue(f.panel.overlay);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertEquals(FOLDED, f.terminalDp);
        // The cover's pull is the page's own (ScreenLayout, PanelDivider): nothing here moves or is kept.
        assertSame(folded, SplitScreen.reduce(folded, Event.edgeMove(200)));
        assertEquals(folded.choice, run(folded, Event.MENU_TOGGLE, Event.HIDE).choice);
        // Unfolded again: the split as it was kept.
        Frame back = SplitScreen.frame(run(folded, Event.resized(UNFOLDED, false, folded.choice)));
        assertEquals(0.5f, back.panel.share, 0f);
        assertEquals(RailPlace.CLOSED, back.rail);
    }

    @Test public void turningTheScreenUsesThatOrientationsOwnChoice() {
        WorkPanelLayout.Choice portrait = new WorkPanelLayout.Choice(0.4f, true), landscape = new WorkPanelLayout.Choice(0.3f, false);
        State s = run(unfoldedHidden(portrait), Event.resized(TURNED, false, landscape));
        assertEquals(0.3f, SplitScreen.frame(s).panel.share, 1e-6f);
        assertEquals(RailPlace.CLOSED, SplitScreen.frame(s).rail);
        s = run(s, Event.resized(UNFOLDED, false, portrait));
        assertFalse(SplitScreen.frame(s).panel.shown);
        assertEquals(RailPlace.DOCKED, SplitScreen.frame(s).rail);
    }

    @Test public void aRestartComesBackToTheSameFrame() {
        WorkPanelLayout.Choice hidden = new WorkPanelLayout.Choice(0.35f, true);
        RailPanel rail = RailPanel.DEFAULT.minimize();
        State before = run(State.of(FOLDED, false, hidden, rail), Event.resized(UNFOLDED, false, hidden),
                Event.edgeMove(300), Event.edgeUp(300));
        // As the activity keeps them: the split's text, the rail's names.
        State after = State.of(UNFOLDED, false, WorkPanelLayout.Choice.parse(before.choice.stored()),
                RailPanel.read(RailPanel.name(rail.mode), RailPanel.name(rail.last), null));
        Frame was = SplitScreen.frame(before);
        Frame is = SplitScreen.frame(after);
        assertEquals(was.panel.share, is.panel.share, 1e-3f);
        assertEquals(was.rail, is.rail);
        assertEquals(was.terminalDp, is.terminalDp, 1);
    }

    @Test public void wideTheRailStaysDockedAndTheTerminalsMinimumIsMeasuredAfterIt() {
        State s = State.of(WIDE, false, SHOWN, RailPanel.DEFAULT);
        Frame f = SplitScreen.frame(s);
        assertEquals(RailPlace.DOCKED, f.rail);
        assertEquals(240, f.railDp);
        assertEquals(0.3f, f.panel.share, 0f);
        // Dragged nearly across, the terminal keeps its minimum beside the rail, live and kept.
        Frame live = SplitScreen.frame(run(s, Event.dividerMove(100)));
        assertEquals(RailPlace.DOCKED, live.rail);
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, live.terminalDp, 1);
        Frame kept = SplitScreen.frame(run(s, Event.dividerMove(100), Event.dividerUp(100)));
        assertEquals(WorkPanelLayout.TERMINAL_MIN_DP, kept.terminalDp, 1);
    }

    @Test public void aShellHasNoPanelAndNoRail() {
        State shell = State.of(UNFOLDED, true, HIDDEN, RailPanel.DEFAULT);
        assertSame(shell, SplitScreen.reduce(shell, Event.edgeMove(300)));
        Frame f = SplitScreen.frame(run(shell, Event.MENU_TOGGLE));
        assertFalse(f.panel.shown);
        assertEquals(RailPlace.CLOSED, f.rail);
        assertEquals(UNFOLDED, f.terminalDp);
    }

    @Test public void theDockedRailIsAThirdOfTheWindowWithinItsBounds() {
        assertEquals(140, SplitScreen.railDockedDp(300));
        assertEquals(200, SplitScreen.railDockedDp(600));
        assertEquals(240, SplitScreen.railDockedDp(UNFOLDED));
    }
}
