package dev.herdr.android;

/**
 * The terminal screen's layout as one decision: folded or not, where the work
 * panel goes, whether the rail can dock, and whether the keyboard is up.
 *
 * <p>Wolf's broken fold (12-06): these were decided apart, at different
 * times. The panel's page used 640 dp for "the cover" while Back, the toolbar
 * and the rail used 600 dp; the cover's open page outlived a fold and came
 * back over the terminal; the keyboard changed the root's padding without the
 * panel being laid out again; and the cluster's "hide" followed only the
 * composer's own typing, so a keyboard raised any other way had no way down.
 * Every insets, configuration or posture change now recomputes this one value
 * from the window's width, the keyboard and the panel's state. Pure.
 */
final class ScreenLayout {
    /** The folded layout (the cover): one threshold for the panel, the rail, the toolbar and Back. */
    final boolean cover;
    /** The cover's page is open. Never outside the cover, and a change of mode closes it. */
    final boolean coverOpen;
    /** The folded/unfolded mode differs from the last layout: in-flight gestures end. */
    final boolean modeChanged;
    /** The on-screen keyboard is over this window: the cluster's first slot puts it away. */
    final boolean keyboardUp;
    /** No room to dock the rail: the cover, or the unfolded split while the panel shows. */
    final boolean railCompact;
    /** The panel's place, from the same mode. */
    final WorkPanelLayout panel;

    private ScreenLayout(boolean cover, boolean coverOpen, boolean modeChanged, boolean keyboardUp,
            boolean railCompact, WorkPanelLayout panel) {
        this.cover = cover;
        this.coverOpen = coverOpen;
        this.modeChanged = modeChanged;
        this.keyboardUp = keyboardUp;
        this.railCompact = railCompact;
        this.panel = panel;
    }

    /** The cover's width: the only "folded" test (an unknown width, 0, counts as folded). */
    static boolean cover(int widthDp) {
        return widthDp < WorkPanelLayout.COVER_DP;
    }

    /**
     * The layout at {@code widthDp} (the configuration's, which a keyboard never
     * changes), following {@code before} (null the first time).
     * {@code coverOpen}: the cover's page was opened; {@code keyboardUp}: the
     * window's insets say the keyboard is visible, whoever raised it.
     */
    static ScreenLayout of(ScreenLayout before, int widthDp, boolean shell, boolean coverOpen,
            WorkPanelLayout.Choice choice, boolean keyboardUp) {
        boolean cover = cover(widthDp);
        boolean changed = before != null && before.cover != cover;
        boolean open = cover && coverOpen && !changed && !shell;
        WorkPanelLayout.Choice c = choice == null ? WorkPanelLayout.Choice.DEFAULT : choice;
        boolean railCompact = cover || WorkPanelLayout.splitsWithRail(widthDp, shell, c.hidden);
        return new ScreenLayout(cover, open, changed, keyboardUp, railCompact,
                WorkPanelLayout.of(widthDp, shell, open, c));
    }
}
