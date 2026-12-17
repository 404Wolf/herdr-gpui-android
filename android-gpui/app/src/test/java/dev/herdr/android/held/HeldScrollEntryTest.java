package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * Scrolling keeps working offline: a drag's and a fling's signed steps go through
 * {@link HeldScroll#entry} to the held frame, the live session or the phone's own rows, sign and
 * size unchanged, decided from the pane on screen when each step arrives.
 */
public final class HeldScrollEntryTest {
    /** A pane as the screen reports it. */
    private static final class Pane {
        final String name;
        boolean closed, ready, inDoubt;
        long remoteHandle;

        Pane(String name) {
            this.name = name;
        }
    }

    /** The terminal screen, recording where each step went. */
    private static final class Screen implements HeldScroll.Screen<Pane> {
        Pane pane;
        boolean shell;
        /** The held frame is at its end: it takes no more steps. */
        boolean heldAtEnd;
        int reads;
        final List<String> went = new ArrayList<>();

        @Override public Pane pane() {
            reads++;
            return pane;
        }

        @Override public boolean shell() { return shell; }

        @Override public boolean closed(Pane pane) { return pane.closed; }

        @Override public long remoteHandle(Pane pane) { return pane.remoteHandle; }

        @Override public boolean ready(Pane pane) { return pane.ready; }

        @Override public boolean inDoubt(Pane pane) { return pane.inDoubt; }

        @Override public boolean held(int lines) {
            went.add("held " + lines);
            return !heldAtEnd;
        }

        @Override public boolean live(Pane pane, int lines) {
            went.add("live " + pane.name + " " + lines);
            return true;
        }

        @Override public boolean local(Pane pane, int lines) {
            went.add("local " + pane.name + " " + lines);
            return true;
        }
    }

    private static final int[] DRAG = {7, -7};
    /** A fling's decaying steps, back in time then forward. */
    private static final int[] FLING = {12, 9, 6, 4, 2, 1, -12, -9, -6, -4, -2, -1};

    private static List<String> scroll(Screen screen, int... steps) {
        for (int step : steps) assertTrue("step " + step + " was taken", HeldScroll.entry(screen, step));
        return screen.went;
    }

    private static List<String> each(String where, int... steps) {
        List<String> went = new ArrayList<>();
        for (int step : steps) went.add(where + step);
        return went;
    }

    private static Pane attached(long handle) {
        Pane pane = new Pane("t1");
        pane.remoteHandle = handle;
        pane.ready = true;
        return pane;
    }

    @Test public void withNoPaneOpenEveryStepScrollsTheHeldFrame() {
        assertEquals(each("held ", DRAG), scroll(new Screen(), DRAG));
        assertEquals(each("held ", FLING), scroll(new Screen(), FLING));
    }

    @Test public void aClosedPanesStepsScrollItsHeldFrame() {
        Screen screen = new Screen();
        screen.pane = attached(7);
        screen.pane.closed = true;
        assertEquals(each("held ", FLING), scroll(screen, FLING));
        // Closed before it ever attached (no remote handle): still the held frame.
        Screen neverAttached = new Screen();
        neverAttached.pane = new Pane("t1");
        neverAttached.pane.closed = true;
        assertEquals(each("held ", DRAG), scroll(neverAttached, DRAG));
    }

    @Test public void aReconnectNotYetAttachedScrollsTheHeldFrame() {
        Screen screen = new Screen();
        screen.pane = attached(7);
        screen.pane.ready = false;
        assertEquals(each("held ", FLING), scroll(screen, FLING));
    }

    @Test public void aLivePaneScrollsThroughItsSession() {
        Screen screen = new Screen();
        screen.pane = attached(7);
        assertEquals(each("live t1 ", FLING), scroll(screen, FLING));
    }

    @Test public void aLivePaneInDoubtScrollsOnThePhoneOnlyAndAHeldOneStaysHeld() {
        Screen screen = new Screen();
        screen.pane = attached(7);
        screen.pane.inDoubt = true;
        assertEquals(each("local t1 ", DRAG), scroll(screen, DRAG));
        Screen held = new Screen();
        held.pane = attached(7);
        held.pane.ready = false;
        held.pane.inDoubt = true;
        assertEquals(each("held ", DRAG), scroll(held, DRAG));
    }

    @Test public void aRawShellScrollsThroughItsOwnTerminalEvenInDoubt() {
        Screen screen = new Screen();
        screen.shell = true;
        screen.pane = attached(7);
        screen.pane.inDoubt = true;
        assertEquals(each("live t1 ", DRAG), scroll(screen, DRAG));
    }

    @Test public void eachStepGoesToThePaneOnScreenWhenItArrives() {
        Screen screen = new Screen();
        screen.pane = attached(7);
        assertTrue(HeldScroll.entry(screen, 3));
        // The link drops mid-fling: the next step finds the pane closed and scrolls the held frame.
        screen.pane.closed = true;
        assertTrue(HeldScroll.entry(screen, 2));
        // Another pane takes the screen.
        Pane other = new Pane("t2");
        other.remoteHandle = 9;
        other.ready = true;
        screen.pane = other;
        assertTrue(HeldScroll.entry(screen, -1));
        assertEquals(Arrays.asList("live t1 3", "held 2", "live t2 -1"), screen.went);
        assertEquals("one read of the screen per step", 3, screen.reads);
    }

    @Test public void aStepNothingCouldTakeStopsTheFling() {
        Screen screen = new Screen();
        screen.heldAtEnd = true;
        assertFalse(HeldScroll.entry(screen, 4));
        assertEquals(Arrays.asList("held 4"), screen.went);
        // A live pane with no remote handle has nowhere to send a step.
        Screen unattached = new Screen();
        unattached.pane = new Pane("t1");
        unattached.pane.ready = true;
        assertFalse(HeldScroll.entry(unattached, 4));
        assertTrue(unattached.went.isEmpty());
    }

    // Source-text pin: docs/source-pins.md, "held". Wiring, needs a device test.
    @Test public void theActivityForwardsTheDragsAndTheFlingsStepsUnchanged() {
        // The tests above drive HeldScroll.entry with a fake screen; this is the activity's side:
        // every signed step reaches entry as it came, and each sink is the screen's own.
        String terminal = SourceText.terminal();
        String scroll = SourceText.code(SourceText.body(terminal, "requestScroll"));
        assertEquals("return HeldScroll.entry(scrollScreen, lines);", scroll.substring(scroll.indexOf('{') + 1,
                scroll.lastIndexOf('}')).trim());
        String screen = SourceText.section(terminal, "private final HeldScroll.Screen<Connection> scrollScreen", "};");
        assertTrue(screen.contains("public boolean held(int lines) { return scrollHeld(lines, false); }"));
        assertTrue(screen.contains("public boolean live(Connection pane, int lines) { return scrollLive(pane, lines); }"));
        assertTrue(screen.contains("public boolean local(Connection pane, int lines) { return scrollLocalOnly(pane, lines); }"));
        assertTrue("the fling", terminal.contains("boolean atEdge = step != 0 && !requestScroll(step);"));
        assertTrue("the drag", terminal.contains("scrollFraction -= lines;\n                    requestScroll(lines);"));
    }
}
