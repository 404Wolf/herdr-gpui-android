package dev.herdr.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import org.junit.Test;

/**
 * The rail lives in RailController, not in the terminal activity; a rail tap selects and reveals
 * its branch, and the rail stays open (Wolf, 11-22).
 */
public final class RailControllerTest {
    // Source-text pin on where the rail lives: docs/source-pins.md, "fleet".
    @Test public void theActivityHoldsOneRailAndNoneOfItsRenderer() throws IOException {
        String gta = SourceText.of("GpuiTerminalActivity");
        String rail = SourceText.of("RailController");
        assertTrue(gta.contains("final RailController rail = new RailController(this);"));
        for (String moved : new String[] {"void refreshSidebar(boolean force)", "void addHostRows(", "void railStartDeacon(",
                "void openRailWorktree(", "void showMachinePicker()", "RailHostRow createRailHostRow(", "railHostRows ="}) {
            assertFalse(moved, gta.contains(moved));
            assertTrue(moved, rail.contains(moved));
        }
        // The rail's state is its own: rows, folds, pins, the Deacon flow.
        assertTrue(rail.contains("PinsRail pinsRail;"));
        assertTrue(rail.contains("private final DeaconFlow deaconFlow = DeaconFlow.shared();"));
        assertFalse(gta.contains("DeaconFlow"));
    }

    // Source-text pin on the rail's tap: docs/source-pins.md, "fleet".
    @Test public void aTapSelectsAndRevealsButTheRailStaysOpen() throws IOException {
        // Wolf (11-22, 12:25): the tapped item opens and its branch unfolds; he closes the rail himself.
        String gta = SourceText.of("GpuiTerminalActivity");
        String rail = SourceText.of("RailController");
        assertFalse(gta.contains("closeRailDrawer"));
        assertFalse(rail.contains("closeRailDrawer"));
        assertFalse(rail.contains("hideSidebar"));
        // A row's tap is a picked focus (or a switch to it), which asks for the reveal of its branch.
        String open = rail.substring(rail.indexOf("private void openRailPane("), rail.indexOf("private void openRailPane(") + 300);
        assertTrue(open.contains("a.focusRemotePane(current, paneId);"));
        assertTrue(open.contains("else switchToRailPane(host, paneId);"));
        assertTrue(gta.contains("    void focusRemotePane(Connection target, String paneId) {\n        focusRemotePane(target, paneId, true);"));
        assertTrue(gta.contains("if (picked) rail.requestRailReveal(target.hostId, paneId);"));
        // Back still closes the drawer; only a selection no longer does.
        assertTrue(gta.contains("if (splitFrame().modal) {\n            hideSidebar();"));
    }
}
