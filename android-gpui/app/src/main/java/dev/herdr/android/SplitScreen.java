package dev.herdr.android;

/**
 * The terminal, the work panel and the rail beside each other, as one
 * reducer: a panel event (the divider, the right edge's reveal, the ⋮ menu,
 * TalkBack, a new configuration) takes a {@link State} to the next, and
 * {@link #frame} says where each part goes.
 *
 * <p>Wolf's full-screen Overview on the Fold (12-16): unfolded with the panel
 * hidden, the rail docked open; a swipe in from the right edge grew the panel
 * beside the docked rail, and the release kept the panel but never asked the
 * rail again, so the open rail turned into a drawer with its scrim over the
 * terminal and the panel. Here the rail is recomputed on every event, and on
 * the unfolded split a shown or revealing panel takes the rail's room: the
 * rail is never docked then, and a panel event never leaves it open as a
 * drawer (the ☰ button can still open the drawer afterwards). The terminal's
 * minimum is measured after the rail, and the reveal's release lands on the
 * saved width, half the split when none was saved (Wolf, 12-16). Pure: dp in,
 * a frame out.
 */
final class SplitScreen {
    /** Where the rail is in a frame. */
    enum RailPlace { DOCKED, STRIP, DRAWER, CLOSED }

    /** The docked rail's width at {@code widthDp}: a third of the window, from 140 to 240 dp. */
    static int railDockedDp(int widthDp) {
        return Math.min(240, Math.max(140, widthDp / 3));
    }

    /** What the activity has: the window, the kept choices, the rail now and a finger on the panel. */
    static final class State {
        final int widthDp;
        final boolean shell;
        /** The panel's kept split for this orientation. */
        final WorkPanelLayout.Choice choice;
        /** The docked rail's kept choice. */
        final RailPanel stored;
        /** The rail as it is shown now, a drawer opened by hand included. */
        final RailPanel.Shown rail;
        /** The panel's share while a finger moves the divider or reveals it; NaN otherwise. */
        final float live;

        State(int widthDp, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored, RailPanel.Shown rail,
                float live) {
            this.widthDp = widthDp;
            this.shell = shell;
            this.choice = choice == null ? WorkPanelLayout.Choice.DEFAULT : choice;
            this.stored = stored == null ? RailPanel.DEFAULT : stored;
            this.rail = rail;
            this.live = live;
        }

        /** A start: the kept choices, as this window shows them, and no finger down. */
        static State of(int widthDp, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored) {
            return settled(widthDp, shell, choice, stored, Float.NaN);
        }

        private static State settled(int widthDp, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored,
                float live) {
            State bare = new State(widthDp, shell, choice, stored, null, live);
            RailPanel.Shown rail = RailPanel.Shown.configured(bare.stored, !bare.railCompact(), shell);
            return new State(widthDp, shell, choice, stored, rail, live);
        }

        /** The same window and rail choice with the panel at {@code next} and the finger at {@code live}. */
        private State panel(WorkPanelLayout.Choice next, float live) {
            return settled(widthDp, shell, next, stored, live);
        }

        boolean cover() {
            return ScreenLayout.cover(widthDp);
        }

        /** A finger is on the divider or revealing the panel. */
        boolean moving() {
            return !Float.isNaN(live);
        }

        /**
         * No room to dock the rail: the cover, or the unfolded split while the
         * panel shows or a finger is bringing it in.
         */
        boolean railCompact() {
            return cover() || WorkPanelLayout.splitsWithRail(widthDp, shell, choice.hidden && !moving());
        }
    }

    /** What happened to the panel. */
    static final class Event {
        enum Kind {
            /** A new width, shell or orientation (its own kept choice): {@link #resized}. */
            RESIZED,
            /** A finger in from the right edge, at {@link #xDp}, while the panel is hidden. */
            EDGE_MOVE,
            /** That finger let go at {@link #xDp}. */
            EDGE_UP,
            /** A finger moving the divider, at {@link #xDp}. */
            DIVIDER_MOVE,
            /** The divider let go at {@link #xDp}. */
            DIVIDER_UP,
            /** The finger's gesture is over without a choice: a tap, or the system took it. */
            CANCEL,
            /** The ⋮ menu's "Overview and tasks": a hidden panel back, a shown one hidden. */
            MENU_TOGGLE,
            /** TalkBack's Hide on the divider. */
            HIDE,
            /** TalkBack's double-tap on the right edge. */
            SHOW,
        }

        final Kind kind;
        /** The finger's x from the window's left, dp (the gestures only). */
        final float xDp;
        /** The new window (RESIZED only). */
        final int widthDp;
        final boolean shell;
        final WorkPanelLayout.Choice choice;

        private Event(Kind kind, float xDp, int widthDp, boolean shell, WorkPanelLayout.Choice choice) {
            this.kind = kind;
            this.xDp = xDp;
            this.widthDp = widthDp;
            this.shell = shell;
            this.choice = choice;
        }

        static final Event CANCEL = of(Kind.CANCEL), MENU_TOGGLE = of(Kind.MENU_TOGGLE), HIDE = of(Kind.HIDE),
                SHOW = of(Kind.SHOW);

        private static Event of(Kind kind) {
            return new Event(kind, Float.NaN, 0, false, null);
        }

        /** Folded, unfolded, turned or restarted: the window and that orientation's kept choice. */
        static Event resized(int widthDp, boolean shell, WorkPanelLayout.Choice choice) {
            return new Event(Kind.RESIZED, Float.NaN, widthDp, shell, choice);
        }

        static Event edgeMove(float xDp) {
            return new Event(Kind.EDGE_MOVE, xDp, 0, false, null);
        }

        static Event edgeUp(float xDp) {
            return new Event(Kind.EDGE_UP, xDp, 0, false, null);
        }

        static Event dividerMove(float xDp) {
            return new Event(Kind.DIVIDER_MOVE, xDp, 0, false, null);
        }

        static Event dividerUp(float xDp) {
            return new Event(Kind.DIVIDER_UP, xDp, 0, false, null);
        }
    }

    private SplitScreen() {}

    /** {@code s} after {@code e}; the rail is asked again every time. */
    static State reduce(State s, Event e) {
        if (e.kind == Event.Kind.RESIZED) return State.settled(e.widthDp, e.shell, e.choice, s.stored, Float.NaN);
        // The cover's page and a raw shell have no split to move: ScreenLayout and the cover's pull own them.
        boolean split = !s.cover() && !s.shell;
        int w = s.widthDp;
        WorkPanelLayout.Choice c = s.choice;
        switch (e.kind) {
            case EDGE_MOVE:
                if (!split || !c.hidden) return s;
                return s.panel(c, WorkPanelLayout.dragged(WorkPanelLayout.snapped(e.xDp, w), w));
            case EDGE_UP:
                if (!split || !c.hidden) return s.panel(c, Float.NaN);
                return s.panel(WorkPanelLayout.revealed(WorkPanelLayout.snapped(e.xDp, w), w, c.share), Float.NaN);
            case DIVIDER_MOVE:
                if (!split || c.hidden) return s;
                return s.panel(c, WorkPanelLayout.dragged(WorkPanelLayout.snapped(e.xDp, w), w));
            case DIVIDER_UP:
                if (!split || c.hidden) return s.panel(c, Float.NaN);
                return s.panel(WorkPanelLayout.released(WorkPanelLayout.snapped(e.xDp, w), w, c.share), Float.NaN);
            case MENU_TOGGLE:
                return split ? s.panel(WorkPanelLayout.toggled(c), Float.NaN) : s;
            case HIDE:
                return split ? s.panel(new WorkPanelLayout.Choice(c.share, true), Float.NaN) : s;
            case SHOW:
                return split ? s.panel(WorkPanelLayout.shownAgain(c), Float.NaN) : s;
            case CANCEL:
            default:
                return s.panel(c, Float.NaN);
        }
    }

    /** Where everything goes for {@code s}. */
    static final class Frame {
        /** The panel: docked at its share, hidden, or the cover's page (the cover's own open state is ScreenLayout's). */
        final WorkPanelLayout panel;
        final RailPlace rail;
        /** The room the rail takes beside the terminal; a drawer floats over it and takes none. */
        final int railDp;
        /** What the terminal is left with. */
        final int terminalDp;

        private Frame(WorkPanelLayout panel, RailPlace rail, int railDp, int terminalDp) {
            this.panel = panel;
            this.rail = rail;
            this.railDp = railDp;
            this.terminalDp = terminalDp;
        }
    }

    static Frame frame(State s) {
        boolean compact = s.railCompact();
        RailPlace rail = s.rail.open ? (s.rail.drawer(compact) ? RailPlace.DRAWER : RailPlace.DOCKED)
                : s.rail.strip(compact) ? RailPlace.STRIP : RailPlace.CLOSED;
        int railDp = rail == RailPlace.DOCKED ? railDockedDp(s.widthDp) : rail == RailPlace.STRIP ? RailPanel.STRIP_DP : 0;
        WorkPanelLayout panel = s.moving() && !s.cover() && !s.shell
                ? WorkPanelLayout.live(s.widthDp, s.live, railDp)
                : WorkPanelLayout.of(s.widthDp, s.shell, false, s.choice, railDp);
        int panelDp = panel.shown && !panel.overlay ? Math.round(s.widthDp * panel.share) : 0;
        return new Frame(panel, rail, railDp, Math.max(0, s.widthDp - railDp - panelDp));
    }
}
