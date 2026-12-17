package dev.herdr.android;

import java.util.ArrayList;
import java.util.List;

/**
 * Where each item of the terminal's overflow menu (⋯) sits. Android reads the
 * top 16 bits of a menu order as its category, so an order must stay within
 * 0..0xFFFF: a negative one ("Panes" at -2 to put it first) made
 * {@code MenuBuilder} throw on Android 14 and the app close.
 */
final class MoreMenu {
    private MoreMenu() { }

    static final int PANES = 0;
    static final int HOSTS = 1;
    static final int VIEW = 2;
    static final int SESSION = 3;
    static final int CLOSE = 4;
    static final int GESTURES = 5;
    /** The inline "img" can be dropped on a narrow grid; this keeps a route to attach an image. */
    static final int ATTACH = 6;
    /** The connected machine's aswap accounts (UsageView). */
    static final int USAGE = 7;

    /** One entry of the menu: where it sits, its words and its icon (0: none). Its id is its ordinal plus one. */
    enum Item {
        VIEW(MoreMenu.VIEW, "View options", R.drawable.ic_bar_view),
        SESSION(MoreMenu.SESSION, "Session actions", R.drawable.ic_bar_session),
        CLOSE(MoreMenu.CLOSE, "Back to hosts", R.drawable.ic_bar_close),
        PANES(MoreMenu.PANES, "Spaces & panes", R.drawable.ic_bar_panes),
        HOSTS(MoreMenu.HOSTS, "Hosts and agents", R.drawable.ic_bar_hosts),
        GESTURES(MoreMenu.GESTURES, "Gestures", 0),
        ATTACH(MoreMenu.ATTACH, "Attach image", 0),
        USAGE(MoreMenu.USAGE, "Usage", R.drawable.ic_bar_usage),
        /** The Overview and Tasks panel, shown or hidden: its words say which ({@link #label}). */
        PANEL(MoreMenu.USAGE, "Overview and tasks", 0),
        /** A refused binding's way out (11-24). */
        RECONFIRM(MoreMenu.VIEW, "Re-confirm this computer", 0),
        /** The composer's messages sent in the last minutes, quietly kept (composer.RecentlySent). */
        RECENT(MoreMenu.ATTACH, "Recently sent", 0);

        final int order;
        final int icon;
        private final String words;

        Item(int order, String words, int icon) {
            this.order = order;
            this.words = words;
            this.icon = icon;
        }

        int id() {
            return ordinal() + 1;
        }

        /** The entry for a menu item's {@code id}, or null. */
        static Item of(int id) {
            Item[] all = values();
            return id >= 1 && id <= all.length ? all[id - 1] : null;
        }

        /** Its words; the panel's say whether it hides or shows ({@code panelShown}). */
        String label(boolean panelShown) {
            return this == PANEL && panelShown ? "Hide overview and tasks" : words;
        }
    }

    /**
     * The entries, in the order they are added (the menu then sorts them by {@link Item#order},
     * ties as added). A raw {@code shell} has no panes, hosts, usage or panel; {@code navigation}
     * (an agent's barless pane) adds hosts and the gestures; an image goes only to an agent's
     * composer ({@code canAttach}); re-confirming is there only while the binding is
     * {@code refused}; and the recently sent messages only while there are some
     * ({@code recentlySent}).
     */
    static List<Item> items(boolean shell, boolean navigation, boolean canAttach, boolean refused,
            boolean recentlySent) {
        List<Item> out = new ArrayList<>();
        out.add(Item.VIEW);
        out.add(Item.SESSION);
        out.add(Item.CLOSE);
        // Panes is the menu's at every width now that the bar has no Panes button.
        if (!shell) out.add(Item.PANES);
        if (navigation && !shell) {
            out.add(Item.HOSTS);
            out.add(Item.GESTURES);
        }
        if (canAttach) out.add(Item.ATTACH);
        if (recentlySent) out.add(Item.RECENT);
        if (!shell) out.add(Item.USAGE);
        // The Work panel opens from the right edge (Wolf 11-22: no Work button); the menu offers
        // it too, for TalkBack and anyone the gesture doesn't suit, on the unfolded screen as on
        // the cover: a panel hidden there always has a visible way back (11-23).
        if (!shell) out.add(Item.PANEL);
        if (refused) out.add(Item.RECONFIRM);
        return out;
    }
}
