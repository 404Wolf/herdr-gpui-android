package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import org.junit.Test;

/**
 * Item 71, latest-touched device wins (the phone's side): every way Wolf
 * uses the phone reaches {@code RemoteNative.used()}, which the session on
 * screen turns into WINDOW_FOCUS 1 and the next attach into its idle time
 * (core_session's tests cover the frames). Source guards, without a window
 * or JNI.
 */
public final class FocusByUseTest {
    private static final String UI = "GpuiTerminalActivity";

    // Source-text pin: docs/source-pins.md, "remote".
    @Test public void aTouchAnywhereInHerdrIsAUseBeforeAnyViewSeesIt() throws IOException {
        String touch = SourceText.section(SourceText.of(UI), "@Override public boolean dispatchTouchEvent(", "@Override public boolean dispatchKeyEvent(");
        assertTrue(touch.contains("ACTION_DOWN) markUsed();"));
        int used = touch.indexOf("markUsed()");
        assertTrue("a use, then the touch as before", used >= 0 && used < touch.indexOf("super.dispatchTouchEvent(event)"));
    }

    // Source-text pin: docs/source-pins.md, "remote".
    @Test public void keysTypingTheKeyboardFoldsAndComingToTheFrontAreUsesToo() throws IOException {
        String ui = SourceText.of(UI);
        String keys = SourceText.section(ui, "@Override public boolean dispatchKeyEvent(", "if (displayDialog != null");
        assertTrue("every key down, before any routing", keys.contains("ACTION_DOWN && event.getRepeatCount() == 0) markUsed();"));
        assertTrue(SourceText.section(ui, "@Override protected void onResume(", "@Override protected void onPause(").contains("markUsed();"));
        assertTrue("the keyboard showing", ui.contains("if (ime && !imeShown) markUsed();"));
        String config = SourceText.section(ui, "@Override public void onConfigurationChanged(", "terminalRoot.post(");
        assertTrue("a fold, an unfold or a turn", config.contains("markUsed();") && config.contains("screenWidthDp"));
        // A posture change (tabletop) that keeps the window's size, from the watcher.
        String watcher0 = SourceText.section(ui, "FoldPosture.Uses folds = new FoldPosture.Uses();", "applyPosture();");
        int fold = watcher0.indexOf("if (folds.isUse(posture, update)) markUsed();");
        assertTrue("counted before the same-posture return", fold >= 0 && fold < watcher0.indexOf("if (update.equals(posture)) return;"));
        // Typing into the composer: the keyboard's window sends Herdr no touches.
        assertTrue(SourceText.section(ui, "private ComposerBar.Host composerHost(", "@Override public void enterKey(")
                .contains("public void typed() { markUsed(); }"));
        String watcher = SourceText.section(SourceText.of("ComposerBar"), "@Override public void afterTextChanged(", "EnterPaths.withoutTypedNewline(");
        int typed = watcher.indexOf("host.typed();");
        assertTrue("an edit the program made is not Wolf's", typed > watcher.indexOf("if (updatingField) return;"));
    }

    // Source-text pin: docs/source-pins.md, "remote".
    @Test public void theRailsKeysAreAUseAndStillNeverReachTheTerminal() throws IOException {
        // Item 83's ctrl-alt-w / ctrl-alt-b and item 71's use share dispatchKeyEvent.
        String keys = SourceText.section(SourceText.of(UI), "@Override public boolean dispatchKeyEvent(", "nativeSendKey(");
        int used = keys.indexOf("markUsed();");
        int rail = keys.indexOf("if (railKeyCode(event) && !shellMode())");
        assertTrue("every key down is a use, the rail's too", used >= 0 && rail > used);
        String branch = keys.substring(rail, keys.indexOf("return true;", rail));
        assertTrue("the rail branch acts and consumes the key", branch.contains("railKey(code == KeyEvent.KEYCODE_W)"));
        assertTrue("before anything is sent to the terminal", !branch.contains("nativeSend"));
    }

    @Test public void onlyAStartedHerdrSessionReportsUse() {
        GpuiLaunch.Session herdr = new GpuiLaunch.Session((SavedRemoteHost) null, 0, "t1", "pane", 0, false);
        GpuiLaunch.Session shell = new GpuiLaunch.Session((SavedRemoteHost) null, "shell", 0);
        assertTrue(GpuiLaunch.Session.reportsUse(herdr, true));
        assertFalse("not yet started", GpuiLaunch.Session.reportsUse(herdr, false));
        assertFalse("a raw shell has no daemon to tell", GpuiLaunch.Session.reportsUse(shell, true));
        assertFalse("no session", GpuiLaunch.Session.reportsUse(null, true));
    }

    // Source-text pin: docs/source-pins.md, "remote".
    @Test public void aUseIsReportedByTheSessionsRule() {
        assertEquals("        if (!GpuiLaunch.Session.reportsUse(launch, hostStarted)) return;\n        RemoteNative.used();\n",
                SourceText.body(SourceText.of(UI), "markUsed").replaceAll("^\\{\\n|    \\}$", ""));
        assertTrue(SourceText.of("RemoteNative").contains("static native void used();"));
    }
}
