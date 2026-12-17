package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import org.junit.Test;

/** Wolf 11-22: edge swipes replace the Work button; the left edge opens the sidebar. */
public final class EdgeStripTest {
    @Test public void theStripIsCentredAndNeverTallerThanAndroidHonours() {
        int[] r = EdgeStrip.left(1000, 2000, 50, 400);
        assertEquals(0, r[0]);
        assertEquals(50, r[2]);
        assertEquals(400, r[3] - r[1]);
        assertEquals(800, r[1]);
        int[] small = EdgeStrip.left(40, 100, 50, 400);
        assertEquals(40, small[2]);
        assertEquals(100, small[3] - small[1]);
    }

    /** dp as px at density 2. */
    private static int dp(int value) {
        return value * 2;
    }

    @Test public void aPullFromTheStripOpensTheRailSoonerThanOneFromFurtherIn() {
        // From the strip (down within 40 dp): 24 dp pulls it; from further in: 60 dp.
        assertFalse(EdgeStrip.opensRail(false, 1000, 60, 48, 0, EdgeStripTest::dp));
        assertTrue(EdgeStrip.opensRail(false, 1000, 60, 49, 0, EdgeStripTest::dp));
        assertFalse(EdgeStrip.opensRail(false, 1000, 80, 100, 0, EdgeStripTest::dp));
        assertFalse(EdgeStrip.opensRail(false, 1000, 80, 120, 0, EdgeStripTest::dp));
        assertTrue(EdgeStrip.opensRail(false, 1000, 80, 121, 0, EdgeStripTest::dp));
    }

    @Test public void onlyAClearlySidewaysPullFromTheLeftHalfOpensIt() {
        assertFalse("mostly vertical", EdgeStrip.opensRail(false, 1000, 60, 150, 100, EdgeStripTest::dp));
        assertTrue("just past 1.5 times the vertical", EdgeStrip.opensRail(false, 1000, 60, 151, 100, EdgeStripTest::dp));
        assertFalse("leftward", EdgeStrip.opensRail(false, 1000, 60, -200, 0, EdgeStripTest::dp));
        assertTrue(EdgeStrip.opensRail(false, 1000, 499, 200, 0, EdgeStripTest::dp));
        assertFalse("from the right half", EdgeStrip.opensRail(false, 1000, 500, 200, 0, EdgeStripTest::dp));
        assertFalse("no terminal laid out yet", EdgeStrip.opensRail(false, 0, 10, 200, 0, EdgeStripTest::dp));
    }

    @Test public void aGestureWithAnOwnerNeverOpensIt() {
        assertFalse(EdgeStrip.opensRail(true, 1000, 10, 400, 0, EdgeStripTest::dp));
    }

    // Source-text pin: docs/source-pins.md, "panel". Wiring, needs a device test.
    @Test public void noWorkButtonAndTheEdgeYieldsToAGestureWithAnOwner() throws Exception {
        String gta = SourceText.of("GpuiTerminalActivity");
        assertFalse(gta.contains("\"Work\""));
        String call = "EdgeStrip.opensRail(edgeClaimed || sidebarOpen || scrolling || panning, width, touchDownX,\n"
                + "                    event.getX() - edgeStartX, Math.abs(event.getY() - touchDownY), this::dp)";
        // A pull it accepts, and only that, claims the gesture and opens the rail.
        assertTrue(gta.contains("            if (" + call + ") {\n"
                + "                edgeClaimed = true;\n"
                + "                claimRendererTouch();\n"
                + "                showRailOverlay();\n"
                + "                return true;\n"
                + "            }\n"));
        assertEquals(1, gta.split("EdgeStrip\\.opensRail\\(", -1).length - 1);
        assertTrue(gta.contains("EdgeStrip.left(r - l, b - t, dp(EdgeStrip.WIDTH_DP), dp(EdgeStrip.TALL_DP))"));
        int dispatch = gta.indexOf("private boolean dispatchTerminalTouch(MotionEvent event, int masked) {");
        assertTrue("a selection takes its touches before the edge looks", gta.indexOf("selection.onTouch(event)", dispatch)
                < gta.indexOf(call, dispatch));
    }
}
