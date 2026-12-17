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
    @Test public void everyEntrysOrderIsAValidMenuOrder() {
        for (MoreMenu.Item item : MoreMenu.Item.values()) {
            // MenuBuilder.getOrdering: (order & 0xffff0000) >> 16 must name a category; 0 is "none".
            assertTrue(item + " " + item.order + " has category bits", (item.order & 0xffff0000) == 0);
        }
    }

    /** What the menu shows: its entries sorted by order, ties as added (Android's MenuBuilder). */
    private static List<String> shown(boolean shell, boolean navigation, boolean canAttach, boolean refused) {
        List<MoreMenu.Item> items = new ArrayList<>(MoreMenu.items(shell, navigation, canAttach, refused, false));
        items.sort(java.util.Comparator.comparingInt(item -> item.order));
        List<String> out = new ArrayList<>();
        for (MoreMenu.Item item : items) out.add(item.label(false));
        return out;
    }

    @Test public void theMenuShowsSpacesAndPanesFirstThenHostsReconfirmBesideViewAndThePanelAfterUsage() {
        assertEquals(Arrays.asList("Spaces & panes", "Hosts and agents", "View options", "Re-confirm this computer",
                "Session actions", "Back to hosts", "Gestures", "Attach image", "Usage", "Overview and tasks"),
                shown(false, true, true, true));
        assertEquals(Arrays.asList("Spaces & panes", "View options", "Session actions", "Back to hosts", "Usage",
                "Overview and tasks"), shown(false, false, false, false));
    }

    @Test public void eachEntryHasItsIconAndTheRestNone() {
        assertEquals(R.drawable.ic_bar_view, MoreMenu.Item.VIEW.icon);
        assertEquals(R.drawable.ic_bar_session, MoreMenu.Item.SESSION.icon);
        assertEquals(R.drawable.ic_bar_close, MoreMenu.Item.CLOSE.icon);
        assertEquals(R.drawable.ic_bar_panes, MoreMenu.Item.PANES.icon);
        assertEquals(R.drawable.ic_bar_hosts, MoreMenu.Item.HOSTS.icon);
        assertEquals(R.drawable.ic_bar_usage, MoreMenu.Item.USAGE.icon);
        for (MoreMenu.Item none : Arrays.asList(MoreMenu.Item.GESTURES, MoreMenu.Item.ATTACH, MoreMenu.Item.PANEL,
                MoreMenu.Item.RECONFIRM, MoreMenu.Item.RECENT)) {
            assertEquals(none.toString(), 0, none.icon);
        }
    }

    private static List<String> labels(boolean shell, boolean navigation, boolean canAttach, boolean refused,
            boolean panelShown) {
        List<String> out = new ArrayList<>();
        for (MoreMenu.Item item : MoreMenu.items(shell, navigation, canAttach, refused, false)) out.add(item.label(panelShown));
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

    @Test public void recentlySentShowsOnlyWhileSomethingWasSentAfterAttachInAShellToo() {
        List<MoreMenu.Item> none = MoreMenu.items(false, false, true, false, false);
        assertTrue(!none.contains(MoreMenu.Item.RECENT));
        List<MoreMenu.Item> some = new ArrayList<>(MoreMenu.items(true, false, true, false, true));
        some.sort(java.util.Comparator.comparingInt(item -> item.order));
        List<String> out = new ArrayList<>();
        for (MoreMenu.Item item : some) out.add(item.label(false));
        assertEquals(Arrays.asList("View options", "Session actions", "Back to hosts", "Attach image", "Recently sent"), out);
    }

    @Test public void anItemsIdFindsItAndNothingElseDoes() {
        for (MoreMenu.Item item : MoreMenu.Item.values()) assertEquals(item, MoreMenu.Item.of(item.id()));
        assertNull(MoreMenu.Item.of(0));
        assertNull(MoreMenu.Item.of(MoreMenu.Item.values().length + 1));
    }

    // Source-text pin: docs/source-pins.md, "terminal". Wiring, needs a device test.
    @Test public void theMenuIsBuiltFromItsItemsAndEachRunsItsAction() {
        // The whole method as written: every entry MoreMenu.items returns is added with its id, order,
        // words, and icon tinted; the tapped item's id picks its entry, and each entry runs its action.
        String more = SourceText.code(SourceText.body(SourceText.of("GpuiTerminalActivity"), "showMoreActions"));
        assertEquals("{\n"
                + "        android.content.Context themed = new android.view.ContextThemeWrapper(this, chrome.popupTheme());\n"
                + "        android.widget.PopupMenu menu = new android.widget.PopupMenu(themed, anchor);\n"
                + "        ColorStateList tint = ColorStateList.valueOf(themeColor(themed, android.R.attr.textColorPrimary));\n"
                + "        boolean shell = shellMode();\n"
                + "        boolean panelShown = !shell && (ScreenLayout.cover(getResources().getConfiguration().screenWidthDp)\n"
                + "                ? workPanelOpen : !panelChoice().hidden);\n"
                + "        boolean recent = composer != null && !composer.recentlySent().isEmpty();\n"
                + "        for (MoreMenu.Item entry : MoreMenu.items(shell, navigation, attachTarget() != null, here().refusedBy != null,\n"
                + "                recent)) {\n"
                + "            android.view.MenuItem added = menu.getMenu().add(0, entry.id(), entry.order, entry.label(panelShown));\n"
                + "            if (entry.icon != 0) added.setIcon(entry.icon).setIconTintList(tint);\n"
                + "        }\n"
                + "        menu.setForceShowIcon(true);\n"
                + "        menu.setOnMenuItemClickListener(item -> {\n"
                + "            MoreMenu.Item chosen = MoreMenu.Item.of(item.getItemId());\n"
                + "            if (chosen == MoreMenu.Item.RECONFIRM) showReconfirm();\n"
                + "            else if (chosen == MoreMenu.Item.PANEL) {\n"
                + "                if (ScreenLayout.cover(getResources().getConfiguration().screenWidthDp)) toggleWorkPanel(!workPanelOpen);\n"
                + "                else splitCommand(SplitScreen.Command.MENU_TOGGLE);\n"
                + "            }\n"
                + "            else if (chosen == MoreMenu.Item.USAGE) showUsage();\n"
                + "            else if (chosen == MoreMenu.Item.ATTACH) showAttachSources();\n"
                + "            else if (chosen == MoreMenu.Item.RECENT) showRecentlySent();\n"
                + "            else if (chosen == MoreMenu.Item.VIEW) showDisplayOptions();\n"
                + "            else if (chosen == MoreMenu.Item.SESSION) showSessionActions();\n"
                + "            else if (chosen == MoreMenu.Item.PANES) showPanes();\n"
                + "            else if (chosen == MoreMenu.Item.HOSTS) toggleSidebar();\n"
                + "            else if (chosen == MoreMenu.Item.GESTURES && terminalColumn != null) {\n"
                + "                GestureHint.show(this, terminalColumn, chrome);\n"
                + "            }\n"
                + "            else finish();\n"
                + "            return true;\n"
                + "        });\n"
                + "        menu.show();\n"
                + "    }", more);
    }
}
