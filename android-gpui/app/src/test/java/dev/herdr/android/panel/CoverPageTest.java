package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import org.junit.Test;

/** The cover's Work panel (Wolf, 11-22): a full page pulled in from the right edge, settled full or gone. */
public final class CoverPageTest {
    private static final int COVER = 412;

    @Test public void thePageFollowsTheFingerAndSettlesFullOrGone() {
        // Pulled in from the right edge: the page's left edge is under the finger.
        assertEquals(0f, WorkPanelLayout.coverRevealed(COVER, COVER), 0f);
        assertEquals(0.25f, WorkPanelLayout.coverRevealed(COVER * 0.75f, COVER), 1e-6f);
        assertEquals(1f, WorkPanelLayout.coverRevealed(-20, COVER), 0f);
        // Dragged back toward the right.
        assertEquals(0.75f, WorkPanelLayout.coverDismissing(COVER * 0.25f, COVER), 1e-6f);
        assertEquals(1f, WorkPanelLayout.coverDismissing(-30, COVER), 0f);
        // Released slowly: the nearer side; flung: the fling's side, wherever it is.
        assertTrue(WorkPanelLayout.coverOpens(0.6f, 0));
        assertFalse(WorkPanelLayout.coverOpens(0.4f, 0));
        assertTrue(WorkPanelLayout.coverOpens(0.2f, -800));
        assertFalse(WorkPanelLayout.coverOpens(0.9f, 800));
        // Its offset while partly in, in px.
        assertEquals(750f, WorkPanelLayout.coverOffset(0.25f, 1000), 1e-3f);
        assertEquals(0f, WorkPanelLayout.coverOffset(1.4f, 1000), 0f);
        // The unfolded split is untouched: still finger-tracking, no full-page snap.
        assertEquals(0.3f, WorkPanelLayout.live(949, 0.3f, 0).share, 1e-6f);
        assertFalse(WorkPanelLayout.of(949, false, false).overlay);
    }

    @Test public void thePageClaimsOnlyAClearlySidewaysRightwardDragWithNothingSelected() {
        float slop = 16;
        assertTrue(WorkPanelLayout.coverPageClaims(40, 10, slop, () -> false));
        assertFalse("within the slop", WorkPanelLayout.coverPageClaims(12, 0, slop, () -> false));
        assertFalse("leftward scrolls nothing away", WorkPanelLayout.coverPageClaims(-40, 0, slop, () -> false));
        assertFalse("mostly vertical: the page scrolls", WorkPanelLayout.coverPageClaims(40, 30, slop, () -> false));
        assertTrue("just past 1.5 times the vertical", WorkPanelLayout.coverPageClaims(46, 30, slop, () -> false));
        assertFalse("a selection handle's drag", WorkPanelLayout.coverPageClaims(40, 0, slop, () -> true));
        // Exactly at a bound is not past it.
        assertFalse("exactly the slop", WorkPanelLayout.coverPageClaims(16, 0, slop, () -> false));
        assertFalse("exactly 1.5 times the vertical", WorkPanelLayout.coverPageClaims(45, 30, slop, () -> false));
        assertFalse("mostly upward: the page scrolls", WorkPanelLayout.coverPageClaims(40, -30, slop, () -> false));
        // The selection is asked last: never for a drag the geometry already refuses.
        java.util.function.BooleanSupplier never = () -> {
            throw new AssertionError("the selection was asked before the geometry refused");
        };
        assertFalse("within the slop", WorkPanelLayout.coverPageClaims(5, 0, slop, never));
        assertFalse("past the slop, mostly vertical", WorkPanelLayout.coverPageClaims(40, 30, slop, never));
        assertFalse("past the slop, mostly upward", WorkPanelLayout.coverPageClaims(40, -30, slop, never));
    }

    // Source-text pin: docs/source-pins.md, "panel". Wiring, needs a device test.
    @Test public void theEdgeOpensItOnTheCoverAndThePageTakesOnlyClearlySidewaysDrags() throws IOException {
        String divider = SourceText.of("PanelDivider");
        // On the cover the strip is there while the page is away; the pull reports how much shows.
        assertTrue(divider.contains("layout.overlay && (!layout.shown || revealing)"));
        assertTrue(divider.contains("float visible = WorkPanelLayout.coverRevealed(xDp, windowDp);"));
        assertTrue(divider.contains("WorkPanelLayout.coverOpens(WorkPanelLayout.coverRevealed(xDp, windowDp), vx)"));
        assertTrue(divider.contains("setSystemGestureExclusionRects"));
        String panel = SourceText.of("WorkPanel");
        // The page's own dismiss: cover only, rightward past the slop, never over a selection.
        assertTrue(panel.contains("if (!onCover || !shown) return false;"));
        // A claim starts the page's own drag; anything else leaves the touch to what it scrolls.
        assertTrue(panel.contains("if (WorkPanelLayout.coverPageClaims(dx, dy, slop, () -> SelectableText.anySelected(body))) {\n"
                + "                        dragging = true;\n"
                + "                        return true;\n"
                + "                    }\n"
                + "                    return false;"));
        assertTrue(panel.contains("getScaledTouchSlop()"));
        assertTrue(panel.contains("host.coverSettled(WorkPanelLayout.coverOpens(visible, speed.getXVelocity() / density()));"));
        // Folding keeps the tab's scroll.
        assertTrue(panel.contains("if (!on) scrollOf[tab.ordinal()] = scroll.getScrollY();"));
        String gta = SourceText.of("GpuiTerminalActivity");
        // The viewer's dismiss owns the screen while it shows.
        assertTrue(gta.contains("panelDivider.place(filePager == null || !filePager.showingFile(), layout,"));
        assertTrue(gta.contains("float offset = coverMoving ? WorkPanelLayout.coverOffset(coverLive, rootWidth) : 0;"));
        assertTrue(gta.contains("page.animate().translationX(open ? 0 : root().getWidth())"));
    }
}
