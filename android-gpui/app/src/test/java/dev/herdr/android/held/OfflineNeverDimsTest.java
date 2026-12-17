package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.regex.Pattern;
import org.junit.Test;

/**
 * Wolf's ask: offline "should be a small indicator in a top corner, NEVER gray/dim the screen".
 * The banner that used to rise above the bottom bar is the corner indicator now, in a raw shell
 * too, and its actions open in place. These pin how the terminal activity wires it.
 */
public final class OfflineNeverDimsTest {
    // Source-text pins on the terminal's offline indicator: docs/source-pins.md, "held".
    // The never-dim rules themselves are lint, in SourceRulesTest.

    private static String terminal() {
        return SourceText.of("GpuiTerminalActivity");
    }

    @Test public void wolfAskOfflineNeverDims_theIndicatorAndItsActionsLiveInTheTabRowOnly() throws IOException {
        String terminal = terminal();
        // Built once, in the top row beside More: never over the terminal or above the bar.
        assertTrue(terminal.contains("tabRow.addView(linkBox, badgeAt);"));
        assertTrue(terminal.contains("linkBox.addView(linkPrimary, linkActionParams());"));
        assertTrue(terminal.contains("linkBox.addView(linkHosts, linkActionParams());"));
        // No banner left to build, in a Herdr pane or a raw shell.
        assertTrue(!Pattern.compile("\\bbanner\\s*[=.;]").matcher(terminal).find());
        // The crumb keeps saying where this is: no link text replaces it.
        assertTrue(!terminal.contains("OfflineSwitch.label("));
        assertTrue(!terminal.contains("Reconnecting to "));
        // A tap on the indicator opens its actions in place.
        assertTrue(SourceText.body(terminal, "toggleLinkActions").contains("linkActions.tap(linkLook.shown)"));
    }

    @Test public void wolfAskOfflineNeverDims_aRawShellsEndIsTheSameIndicator() throws IOException {
        String terminal = terminal();
        assertTrue(SourceText.body(terminal, "updateLinkBadge").contains("LinkBadge.shell(shellEnd, linkProblem)"));
        // Exited and lost stay apart, from what the host said.
        String pump = SourceText.body(terminal, "pumpShell");
        assertTrue(pump.contains("RemoteNative.shellExited(handle)"));
        assertTrue(pump.contains("LinkBadge.ShellEnd.EXITED") && pump.contains("LinkBadge.ShellEnd.LOST"));
        // A shell never holds or replays input: only a Herdr pane is resumable.
        assertTrue(SourceText.body(terminal, "resumable").contains("!shellMode()"));
        String reconnect = SourceText.body(terminal, "reconnectCurrentHost");
        String shellBranch = reconnect.substring(0, reconnect.indexOf("if (reconnectRunning) {"));
        assertTrue(shellBranch.contains("startShell();"));
        assertTrue(!shellBranch.contains("pendingInput") && !shellBranch.contains("holdUnsent"));
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) n++;
        return n;
    }

    @Test public void wolfAskOfflineNeverDims_aHeldFramesScrollReachesTheHeldFrame() throws IOException {
        // The routing is HeldScroll's (HeldScrollTest); the drag and the fling use it, and
        // its held side scrolls the phone's own rows.
        String terminal = terminal();
        String scroll = SourceText.code(SourceText.body(terminal, "requestScroll"));
        assertTrue(scroll.contains("return HeldScroll.scroll("));
        assertTrue(scroll.contains("public boolean held(int step) { return scrollHeld(step, false); }"));
        // The entry decides nothing itself: no early return or branch can refuse a held
        // frame before HeldScroll routes it (one return in the method; the sinks' own two).
        String entry = scroll.substring(0, scroll.indexOf("return HeldScroll.scroll("));
        assertEquals("requestScroll returns only HeldScroll's answer:\n" + entry, 0, count(entry, "return"));
        for (String branch : new String[] {"if (", "if(", "switch", "while", "throw", "? false", "?false"}) {
            assertTrue("requestScroll may not branch before HeldScroll: " + branch, !entry.contains(branch));
        }
        assertEquals(4, count(scroll, "return "));
        // The drag and the fling reach it with every step.
        assertTrue(terminal.contains("boolean atEdge = step != 0 && !requestScroll(step);"));
    }

    @Test public void wolfAskOfflineNeverDims_theTerminalSurfaceDrawsNoFocusWash() throws IOException {
        // When the keyboard's input proxy lets focus go (a shell ends, the link drops after
        // typing), focus returns to the terminal out of touch mode and Android's default focus
        // highlight would wash the whole terminal grey (#2d3138). The surface keeps its focus
        // and input; only that highlight is off, and nothing turns it back on.
        String terminal = terminal();
        String create = SourceText.code(SourceText.body(terminal, "createSurface"));
        int surface = create.indexOf("SurfaceView surface = new SurfaceView(this);");
        assertTrue(surface >= 0);
        String setup = create.substring(surface, create.indexOf("surface.getHolder().addCallback(this);"));
        assertTrue(setup.contains("surface.setDefaultFocusHighlightEnabled(false);"));
        assertTrue(setup.contains("surface.setFocusable(true);"));
        assertTrue(setup.contains("surface.setFocusableInTouchMode(true);"));
        assertTrue(!SourceText.code(terminal).contains("setDefaultFocusHighlightEnabled(true)"));
    }

    @Test public void wolfAskOfflineNeverDims_theIndicatorsTouchesAreDecidedByItsPress() throws IOException {
        // LinkActions.Press decides every event (LinkActionsTest): a press begun under the
        // row goes on to the terminal, a drag is never a click. The activity only does what
        // it says: it clicks only the control Press names and keeps an event only when told.
        String terminal = terminal();
        assertTrue(SourceText.code(SourceText.body(terminal, "dispatchTouchEvent")).contains("if (linkTouch(event)) return true;"));
        String touch = SourceText.code(SourceText.body(terminal, "linkTouch"));
        assertTrue(touch.contains("linkPress.down(linkRegions(targets), linkRowBottom(), x, y)"));
        assertTrue(touch.contains("linkPress.move(x, y, event.getPointerCount(), linkTouchSlop())"));
        assertTrue(touch.contains("case MotionEvent.ACTION_POINTER_DOWN:"));
        assertTrue(touch.contains("linkPress.up(x, y, pressed >= 0 && targets[pressed].isShown(), linkTouchSlop())"));
        assertTrue(touch.contains("verdict = linkPress.cancel();"));
        assertTrue(touch.contains("if (verdict == LinkActions.Press.CANCEL_THEN_KEEP) {"));
        assertTrue(touch.contains("cancel.setAction(MotionEvent.ACTION_CANCEL);\n            super.dispatchTouchEvent(cancel);"));
        assertTrue(touch.contains("int click = linkPress.takeClick();\n        if (click >= 0) targets[click].performClick();"));
        assertEquals(1, count(touch, "performClick"));
        assertEquals(2, count(touch, "return "));
        assertTrue(touch.contains("return verdict != LinkActions.Press.PASS;"));
        // The row's own bottom, not the grown regions, is where the terminal begins.
        assertTrue(SourceText.code(SourceText.body(terminal, "linkRowBottom")).contains("(View) linkBox.getParent()"));
    }

    @Test public void wolfAskOfflineNeverDims_theActionsStayAsLongAsTheUserGivesControls() throws IOException {
        // Six seconds by default; the user's "Time to take action" when longer; never while
        // TalkBack is on one of them (LinkActionsTest has the rules).
        String terminal = terminal();
        assertTrue(SourceText.code(SourceText.body(terminal, "toggleLinkActions")).contains("postLinkCollapse(linkActions.generation());"));
        String collapse = SourceText.code(SourceText.body(terminal, "postLinkCollapse"));
        assertTrue(collapse.contains(".getRecommendedTimeoutMillis("));
        assertTrue(collapse.contains("AccessibilityManager.FLAG_CONTENT_CONTROLS"));
        assertTrue(collapse.contains("AccessibilityManager.FLAG_CONTENT_TEXT"));
        assertTrue(collapse.contains("}, LinkActions.collapseAfter(recommended));"));
        assertTrue(collapse.contains("linkActions.timeout(at, linkAccessibilityFocused())"));
        assertTrue(collapse.contains("else if (linkActions.waiting(at)) postLinkCollapse(at);"));
        assertTrue(SourceText.code(SourceText.body(terminal, "linkAccessibilityFocused")).contains("view.isAccessibilityFocused()"));
    }
}
