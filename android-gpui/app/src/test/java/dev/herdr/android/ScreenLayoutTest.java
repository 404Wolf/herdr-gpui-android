package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Wolf's broken fold (12-06): the overview at the right, the folded look, the
 * keyboard over the overview and the bottom-right buttons, and no "hide". The
 * layout's mode, the panel, the rail and the keyboard's button were decided
 * apart; they now come from one ScreenLayout, recomputed on every insets,
 * configuration and posture change.
 */
public final class ScreenLayoutTest {
    private static final WorkPanelLayout.Choice SHOWN = WorkPanelLayout.Choice.DEFAULT;
    /** Pixel Fold: the cover and the inner screen, portrait. */
    private static final int COVER = 411, INNER = 701;

    private static String source(String name) throws IOException {
        return new String(Files.readAllBytes(Paths.get("src/main/java/dev/herdr/android/" + name + ".java")),
                StandardCharsets.UTF_8);
    }

    @Test public void oneWidthDecidesFoldedForThePanelTheRailAndBack() {
        for (int dp = 300; dp <= 1300; dp++) {
            ScreenLayout s = ScreenLayout.of(null, dp, false, true, SHOWN, false);
            assertEquals("the panel's page and the folded mode agree at " + dp, s.cover, s.panel.overlay);
            assertTrue("folded means no docked rail at " + dp,
                    !s.cover || SplitScreen.State.of(SplitScreen.Window.of(dp), false, SHOWN, RailPanel.DEFAULT).railCompact());
        }
        // Between the old 600 and 640 the page covered the terminal while Back and the toolbar
        // treated the window as unfolded: now that window is folded throughout.
        ScreenLayout between = ScreenLayout.of(null, 620, false, true, SHOWN, false);
        assertTrue(between.cover);
        assertTrue(SplitScreen.State.of(SplitScreen.Window.of(620), false, SHOWN, RailPanel.DEFAULT).railCompact());
        assertTrue(between.panel.overlay);
        assertFalse(ScreenLayout.of(null, INNER, false, false, SHOWN, false).cover);
    }

    @Test public void theCoversPageNeverOutlivesAFold() {
        ScreenLayout folded = ScreenLayout.of(null, COVER, false, true, SHOWN, false);
        assertTrue(folded.coverOpen);
        assertTrue(folded.panel.shown);
        // Unfolded: docked at the right, and the cover's open page is over.
        ScreenLayout unfolded = ScreenLayout.of(folded, INNER, false, folded.coverOpen, SHOWN, false);
        assertTrue(unfolded.modeChanged);
        assertFalse(unfolded.coverOpen);
        assertFalse(unfolded.panel.overlay);
        // Folded again: the terminal, not the page the earlier fold left open.
        ScreenLayout again = ScreenLayout.of(unfolded, COVER, false, true, SHOWN, false);
        assertTrue(again.modeChanged);
        assertFalse("a fold closes the page even when it was still marked open", again.coverOpen);
        assertFalse(again.panel.shown);
        // Within one mode it stays as the user left it.
        ScreenLayout kept = ScreenLayout.of(again, COVER, false, true, SHOWN, true);
        assertFalse(kept.modeChanged);
        assertTrue(kept.coverOpen);
    }

    @Test public void theKeyboardNeverChangesTheMode() {
        ScreenLayout before = ScreenLayout.of(null, INNER, false, false, SHOWN, false);
        ScreenLayout typing = ScreenLayout.of(before, INNER, false, false, SHOWN, true);
        assertFalse(typing.modeChanged);
        assertFalse(typing.cover);
        assertTrue(typing.keyboardUp);
        assertEquals(before.panel.shown, typing.panel.shown);
        assertEquals(before.panel.share, typing.panel.share, 0f);
    }

    @Test public void aShellHasNoPage() {
        ScreenLayout shell = ScreenLayout.of(null, COVER, true, true, SHOWN, false);
        assertFalse(shell.coverOpen);
        assertFalse(shell.panel.shown);
    }

    @Test public void anyKeyboardUpShowsHide() {
        ControlLine.State in = new ControlLine.State();
        in.typing = false;
        in.keyboardUp = true;
        GhostText.Control first = ControlLine.slots(in).get(0);
        assertEquals("type", first.id);
        assertEquals("a keyboard the composer didn't raise still has a way down", "hide", first.spans[0]);
        in.keyboardUp = false;
        assertEquals("type", ControlLine.slots(in).get(0).spans[0]);
    }

    @Test public void everyChangeRecomputesTheOneLayout() throws IOException {
        String gta = source("GpuiTerminalActivity");
        assertTrue("one folded test", gta.contains("return ScreenLayout.cover(getResources().getConfiguration().screenWidthDp);"));
        assertFalse("no second threshold", gta.contains("screenWidthDp < 600"));
        assertFalse(gta.contains("screenWidthDp < WorkPanelLayout.COVER_DP"));
        assertTrue(gta.contains("screen = ScreenLayout.of(screen, widthDp, shellMode(), workPanelOpen, choice, imeShown);"));
        assertTrue(gta.contains("workPanelOpen = screen.coverOpen;"));
        // Insets (the keyboard) and the posture lay the panel out again, not only a new width.
        int insets = gta.indexOf("root.setOnApplyWindowInsetsListener(");
        int end = gta.indexOf("return insets;", insets);
        assertTrue(gta.substring(insets, end).contains("root.post(this::applyWorkPanel);"));
        assertTrue(gta.contains("applyPosture();\n                applyWorkPanel();"));
        // The edge strip sits in the room the keyboard leaves, not the whole window.
        assertTrue(source("PanelDivider").contains("parent.getHeight() - parent.getPaddingTop() - parent.getPaddingBottom()"));
        // The cluster's "hide" puts away a keyboard the composer did not raise.
        assertTrue(source("ComposerBar").contains("else if (keyboardUp) host.hideKeyboard();"));
    }
}
