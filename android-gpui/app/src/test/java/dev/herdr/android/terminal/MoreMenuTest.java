package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** The overflow menu's orders: valid for Android's MenuBuilder, and in the order shown. */
public final class MoreMenuTest {
    @Test public void everyOrderIsAValidMenuOrderAndTheyRunTopToBottom() {
        int[] orders = MoreMenu.all();
        for (int i = 0; i < orders.length; i++) {
            // MenuBuilder.getOrdering: (order & 0xffff0000) >> 16 must name a category; 0 is "none".
            assertTrue("order " + orders[i] + " has no category bits", (orders[i] & 0xffff0000) == 0);
            if (i > 0) assertTrue("panes, hosts, view, session, close, gestures", orders[i] > orders[i - 1]);
        }
    }

    private static List<String> labels(boolean shell, boolean navigation, boolean canAttach, boolean refused,
            boolean panelShown) {
        List<String> out = new ArrayList<>();
        for (MoreMenu.Item item : MoreMenu.items(shell, navigation, canAttach, refused)) out.add(item.label(panelShown));
        return out;
    }

    @Test public void aPaneOffersPanesUsageAndThePanelAndANavigationOneHostsAndGestures() {
        assertEquals(Arrays.asList("View options", "Session actions", "Back to hosts", "Spaces & panes", "Usage",
                "Overview and tasks"), labels(false, false, false, false, false));
        assertEquals(Arrays.asList("View options", "Session actions", "Back to hosts", "Spaces & panes", "Hosts and agents",
                "Gestures", "Usage", "Hide overview and tasks"), labels(false, true, false, false, true));
    }

    @Test public void aRawShellOffersOnlyItsOwn() {
        // No panes, hosts, usage or panel, even from a navigation menu.
        assertEquals(Arrays.asList("View options", "Session actions", "Back to hosts"), labels(true, true, false, false, true));
    }

    @Test public void attachAndReconfirmShowOnlyWhenTheyCanBeUsed() {
        List<String> both = labels(true, false, true, true, false);
        assertEquals(Arrays.asList("View options", "Session actions", "Back to hosts", "Attach image",
                "Re-confirm this computer"), both);
        assertTrue(labels(false, false, true, false, false).contains("Attach image"));
        assertTrue(labels(false, false, false, true, false).contains("Re-confirm this computer"));
    }

    @Test public void spacesAndPanesSitsFirstAndThePanelBesideUsage() {
        int first = Integer.MAX_VALUE;
        for (MoreMenu.Item item : MoreMenu.Item.values()) first = Math.min(first, item.order);
        assertEquals(first, MoreMenu.Item.PANES.order);
        assertEquals(MoreMenu.Item.USAGE.order, MoreMenu.Item.PANEL.order);
        assertEquals(MoreMenu.Item.VIEW.order, MoreMenu.Item.RECONFIRM.order);
    }

    @Test public void anItemsIdFindsItAndNothingElseDoes() {
        for (MoreMenu.Item item : MoreMenu.Item.values()) assertEquals(item, MoreMenu.Item.of(item.id()));
        assertNull(MoreMenu.Item.of(0));
        assertNull(MoreMenu.Item.of(MoreMenu.Item.values().length + 1));
    }

    // Source-text pin: docs/source-pins.md, "terminal". Wiring, needs a device test.
    @Test public void theMenuIsBuiltFromItsItemsAndEachRunsItsAction() {
        String more = SourceText.section(SourceText.terminal(), "private void showMoreActions(", "menu.show();");
        assertTrue(more.contains("for (MoreMenu.Item entry : MoreMenu.items(shell, navigation, attachTarget() != null, "
                + "here().refusedBy != null)) {"));
        assertTrue(more.contains("menu.getMenu().add(0, entry.id(), entry.order, entry.label(panelShown));"));
        assertTrue(more.contains("boolean panelShown = !shell && (ScreenLayout.cover(getResources().getConfiguration().screenWidthDp)\n"
                + "                ? workPanelOpen : !panelChoice().hidden);"));
        for (String action : new String[] {
                "if (chosen == MoreMenu.Item.RECONFIRM) showReconfirm();",
                "else if (chosen == MoreMenu.Item.USAGE) showUsage();",
                "else if (chosen == MoreMenu.Item.ATTACH) showAttachSources();",
                "else if (chosen == MoreMenu.Item.VIEW) showDisplayOptions();",
                "else if (chosen == MoreMenu.Item.SESSION) showSessionActions();",
                "else if (chosen == MoreMenu.Item.PANES) showPanes();",
                "else if (chosen == MoreMenu.Item.HOSTS) toggleSidebar();",
                "else if (chosen == MoreMenu.Item.GESTURES && terminalColumn != null) {"}) {
            assertTrue(action, more.contains(action));
        }
        assertTrue(more.contains("else if (chosen == MoreMenu.Item.PANEL) {\n"
                + "                if (ScreenLayout.cover(getResources().getConfiguration().screenWidthDp)) toggleWorkPanel(!workPanelOpen);\n"
                + "                else splitCommand(SplitScreen.Command.MENU_TOGGLE);"));
    }
}
