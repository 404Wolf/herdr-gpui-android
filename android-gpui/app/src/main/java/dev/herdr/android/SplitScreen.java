package dev.herdr.android;

/**
 * The terminal, the work panel and the rail beside each other, as one
 * reducer: a panel event (a finger on the divider or the right edge, the ⋮
 * menu, TalkBack) takes a {@link State} to the next, and {@link #frame} is
 * the one projection the activity draws: the panel's place, the rail's place
 * and width, the drawer's scrim and whether Back belongs to it.
 *
 * <p>Wolf's full-screen Overview on the Fold (12-16): unfolded with the panel
 * hidden, the rail docked open; a swipe in from the right edge grew the panel
 * beside the docked rail, and the release kept the panel but never asked the
 * rail again. The rail's place follows {@code compact} (no room to dock), and
 * the panel showing made the window compact, so the still-open docked rail
 * became a drawer with its scrim over the terminal and the panel. That dock
 * to drawer transition is why every change of the panel asks the rail again
 * here, from its stored choice: on the unfolded split a shown or revealing
 * panel means the rail is neither docked nor left open as a drawer (the ☰
 * button can still open the drawer afterwards, and an event that changes
 * nothing leaves such a drawer alone). The terminal's minimum is measured
 * after the rail, in the content width the root really lays out (inside
 * the system bars' and cutout's padding), the same space the gestures'
 * x is in. On the unfolded split the reveal's release lands on the saved
 * width, half the split when none was saved (Wolf, 12-16); wider, it keeps
 * the width it is let go at, as before. Pure: dp in, a frame out.
 */
final class SplitScreen {
    /** Where the rail is in a frame. */
    enum RailPlace { DOCKED, STRIP, DRAWER, CLOSED }

    /** What a finger on the panel is doing. */
    enum Gesture { NONE, REVEAL, DRAG }

    /** The panel's commands: a finger's gesture ended without a choice, the ⋮ menu, TalkBack. */
    enum Command { CANCEL, MENU_TOGGLE, HIDE, SHOW }

    /** The docked rail's width: a third of the content, from 140 to 240 dp. */
    static int railDockedDp(int contentDp) {
        return Math.min(240, Math.max(140, contentDp / 3));
    }

    /** The drawer's width: enough to read titles, never the whole window. */
    static int railDrawerDp(int contentDp) {
        return contentDp > 0 ? Math.min(320, Math.round(contentDp * 0.86f)) : 300;
    }

    /**
     * The window: its configuration's width decides folded or unfolded (as
     * {@link ScreenLayout} does); the content width, inside the root's
     * padding, is what is split.
     */
    static final class Window {
        final int widthDp, contentDp;

        Window(int widthDp, int contentDp) {
            this.widthDp = widthDp;
            this.contentDp = contentDp;
        }

        /** A window with no bars or cutout at its sides. */
        static Window of(int widthDp) {
            return new Window(widthDp, widthDp);
        }

        boolean cover() {
            return ScreenLayout.cover(widthDp);
        }

        /** The unfolded split: the panel takes half and the rail's room (wider, both dock). */
        boolean unfoldedSplit() {
            return !cover() && widthDp <= WorkPanelLayout.SPLIT_DP;
        }
    }

    /** A finger on the divider or the edge, and the panel's share of the content under it. */
    static final class Motion {
        static final Motion NONE = new Motion(Gesture.NONE, 0);

        final Gesture gesture;
        final float share;

        private Motion(Gesture gesture, float share) {
            this.gesture = gesture;
            this.share = share;
        }
    }

    /** A finger's move or release on the divider or the right edge, at {@link #xDp} in the content. */
    static final class Touch {
        enum Kind { EDGE_MOVE, EDGE_UP, DIVIDER_MOVE, DIVIDER_UP }

        final Kind kind;
        final float xDp;

        private Touch(Kind kind, float xDp) {
            this.kind = kind;
            this.xDp = xDp;
        }

        static Touch edgeMove(float xDp) { return new Touch(Kind.EDGE_MOVE, xDp); }
        static Touch edgeUp(float xDp) { return new Touch(Kind.EDGE_UP, xDp); }
        static Touch dividerMove(float xDp) { return new Touch(Kind.DIVIDER_MOVE, xDp); }
        static Touch dividerUp(float xDp) { return new Touch(Kind.DIVIDER_UP, xDp); }
    }

    /** What the activity has: the window, the kept choices, the rail now and a finger on the panel. */
    static final class State {
        final Window window;
        final boolean shell;
        /** The panel's kept split for this orientation. */
        final WorkPanelLayout.Choice choice;
        /** The docked rail's kept choice. */
        final RailPanel stored;
        /** The rail as it is shown now, a drawer opened by hand included. */
        final RailPanel.Shown rail;
        final Motion motion;

        private State(Window window, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored,
                RailPanel.Shown rail, Motion motion) {
            this.window = window;
            this.shell = shell;
            this.choice = choice;
            this.stored = stored;
            this.rail = rail;
            this.motion = motion;
        }

        /** A start: the kept choices as this window shows them, no finger down. */
        static State of(Window window, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored) {
            return configured(window, shell, choice, stored, Motion.NONE);
        }

        /**
         * A new configuration: the kept choices as this window shows them,
         * the rail asked again. A finger's {@code motion} carries on: a new
         * geometry has already ended it (SplitGestures), and anything else
         * (a theme) leaves it alone.
         */
        static State configured(Window window, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored,
                Motion motion) {
            return settled(window, shell, choice == null ? WorkPanelLayout.Choice.DEFAULT : choice,
                    stored == null ? RailPanel.DEFAULT : stored, motion == null ? Motion.NONE : motion);
        }

        /**
         * As the activity has it now: the rail as shown (what the rail's own
         * buttons and gestures made it) and the motion the last event left.
         */
        static State now(Window window, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored,
                RailPanel.Shown rail, Motion motion) {
            State configured = of(window, shell, choice, stored);
            if (rail == null && motion == null) return configured;
            return new State(window, shell, configured.choice, configured.stored,
                    rail == null ? configured.rail : rail, motion == null ? Motion.NONE : motion);
        }

        private static State settled(Window window, boolean shell, WorkPanelLayout.Choice choice, RailPanel stored,
                Motion motion) {
            boolean compact = compact(window, shell, choice, motion);
            return new State(window, shell, choice, stored, RailPanel.Shown.configured(stored, !compact, shell), motion);
        }

        /** The panel at {@code next} and the finger at {@code motion}: the rail asked again. */
        private State panel(WorkPanelLayout.Choice next, Motion motion) {
            return settled(window, shell, next, stored, motion);
        }

        /** The panel can move: not the cover's page, not a raw shell. */
        boolean splits() {
            return !window.cover() && !shell;
        }

        /** No room to dock the rail: the cover, or the unfolded split while the panel shows or comes in. */
        boolean railCompact() {
            return compact(window, shell, choice, motion);
        }

        private static boolean compact(Window window, boolean shell, WorkPanelLayout.Choice choice, Motion motion) {
            boolean hidden = choice.hidden && motion.gesture != Gesture.REVEAL;
            return window.cover() || WorkPanelLayout.splitsWithRail(window.widthDp, shell, hidden);
        }
    }

    private SplitScreen() {}

    /**
     * {@code s} after a finger's move or release. A move starts or continues
     * its gesture; a release only ends the gesture it belongs to, so one from
     * a stream this state never saw move (a layout since replaced) changes nothing.
     */
    static State reduce(State s, Touch t) {
        if (!s.splits()) return s;
        int content = s.window.contentDp;
        WorkPanelLayout.Choice c = s.choice;
        float x = WorkPanelLayout.snapped(t.xDp, content);
        switch (t.kind) {
            case EDGE_MOVE:
                if (!c.hidden || s.motion.gesture == Gesture.DRAG) return s;
                return s.panel(c, new Motion(Gesture.REVEAL, WorkPanelLayout.dragged(x, content)));
            case EDGE_UP:
                if (s.motion.gesture != Gesture.REVEAL) return s;
                return s.panel(s.window.unfoldedSplit() ? WorkPanelLayout.revealed(x, content, c.share)
                        : WorkPanelLayout.released(x, content, c.share, railRoomDp(s)), Motion.NONE);
            case DIVIDER_MOVE:
                if (c.hidden || s.motion.gesture == Gesture.REVEAL) return s;
                return s.panel(c, new Motion(Gesture.DRAG, WorkPanelLayout.dragged(x, content)));
            case DIVIDER_UP:
            default:
                if (s.motion.gesture != Gesture.DRAG) return s;
                // What was shown under the finger is what is kept: the share clamped after the rail.
                return s.panel(WorkPanelLayout.released(x, content, c.share, railRoomDp(s)), Motion.NONE);
        }
    }

    /** {@code s} after a command; one that changes nothing returns {@code s}, a drawer opened by hand included. */
    static State reduce(State s, Command command) {
        WorkPanelLayout.Choice c = s.choice, next;
        switch (command) {
            case CANCEL:
                return s.motion.gesture == Gesture.NONE ? s : s.panel(c, Motion.NONE);
            case MENU_TOGGLE:
                next = WorkPanelLayout.toggled(c);
                break;
            case HIDE:
                next = new WorkPanelLayout.Choice(c.share, true);
                break;
            case SHOW:
            default:
                next = WorkPanelLayout.shownAgain(c);
                break;
        }
        if (!s.splits() || (next.equals(c) && s.motion.gesture == Gesture.NONE)) return s;
        return s.panel(next, Motion.NONE);
    }

    /** The room the rail takes beside the terminal in {@code s}: a drawer floats over it and takes none. */
    private static int railRoomDp(State s) {
        return frame(s).railRoomDp();
    }

    /** Where everything goes for one state: what the activity draws, hit-tests and gives Back to. */
    static final class Frame {
        /** The panel: docked at its share of the content, hidden, or the cover's page (its open state is ScreenLayout's). */
        final WorkPanelLayout panel;
        final RailPlace rail;
        /** The rail floats in the drawer's layer over the terminal (open or not), rather than docking beside it. */
        final boolean railFloats;
        /** No room to dock the rail: what the rail's own transitions (RailPanel.Shown) take. */
        final boolean railCompact;
        /** The rail view's width: docked, the strip, the drawer, or 0. */
        final int railDp;
        /** What the terminal is left with, between the rail and the panel. */
        final int terminalDp;
        /** An open drawer: its scrim covers the rest, and Back closes it. */
        final boolean modal;

        private Frame(WorkPanelLayout panel, RailPlace rail, boolean railFloats, boolean railCompact, int railDp,
                int terminalDp) {
            this.panel = panel;
            this.rail = rail;
            this.railFloats = railFloats;
            this.railCompact = railCompact;
            this.railDp = railDp;
            this.terminalDp = terminalDp;
            this.modal = rail == RailPlace.DRAWER;
        }

        int railRoomDp() {
            return rail == RailPlace.DRAWER ? 0 : railDp;
        }
    }

    /** A frame's widths in pixels, allocated once: what the views get. */
    static final class Widths {
        final int railPx, panelPx, terminalPx;

        private Widths(int railPx, int panelPx, int terminalPx) {
            this.railPx = railPx;
            this.panelPx = panelPx;
            this.terminalPx = terminalPx;
        }
    }

    /**
     * {@code f} in {@code contentPx} at {@code density}: the rail's and the
     * docked panel's widths rounded once, the terminal what is left. The
     * frame's dp are rounded, so where there is room for the terminal's
     * minimum, rounding never takes a pixel of it: the panel gives it back.
     */
    static Widths widths(Frame f, int contentPx, float density) {
        int rail = Math.round(f.railDp * density), room = f.rail == RailPlace.DRAWER ? 0 : rail;
        int panel = f.panel.shown && !f.panel.overlay ? Math.round(contentPx * f.panel.share) : 0;
        int spare = contentPx - room - (int) Math.ceil(WorkPanelLayout.TERMINAL_MIN_DP * density);
        if (spare >= 0) panel = Math.min(panel, spare);
        return new Widths(rail, panel, Math.max(0, contentPx - room - panel));
    }

    static Frame frame(State s) {
        int content = s.window.contentDp;
        boolean compact = s.railCompact(), floats = s.rail.drawer(compact);
        RailPlace rail = s.rail.open ? (floats ? RailPlace.DRAWER : RailPlace.DOCKED)
                : s.rail.strip(compact) ? RailPlace.STRIP : RailPlace.CLOSED;
        int railDp = rail == RailPlace.DOCKED ? railDockedDp(content)
                : rail == RailPlace.STRIP ? RailPanel.STRIP_DP
                : rail == RailPlace.DRAWER ? railDrawerDp(content) : 0;
        int room = rail == RailPlace.DRAWER ? 0 : railDp;
        WorkPanelLayout panel = s.motion.gesture != Gesture.NONE && s.splits()
                ? WorkPanelLayout.live(content, s.motion.share, room)
                : WorkPanelLayout.of(s.window.widthDp, s.shell, false, s.choice, content, room);
        int panelDp = panel.shown && !panel.overlay ? Math.round(content * panel.share) : 0;
        return new Frame(panel, rail, floats, compact, railDp, Math.max(0, content - room - panelDp));
    }
}
