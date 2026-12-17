package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import dev.herdr.android.core.HostProfile;
import dev.herdr.android.core.Shortcut;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * The terminal's Java side of the bridge that runs without Android (was tests/GpuiBridgeSelfTest,
 * run by hand): shortcuts, titles and hardware characters as the renderer gets them, the shortcut
 * tap gate, and the one launch grant. Parsing the renderer's commands and replies uses
 * android.util.JsonReader, which only a device has.
 */
public final class TerminalBridgeTest {
    private static String repeat(String text, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) out.append(text);
        return out.toString();
    }

    /** {@code action} is refused as invalid or stale. */
    private static void rejected(String what, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            return;
        }
        fail(what + " was accepted");
    }

    @Test public void shortcutsKeepTheirExplicitActionsAndNeverAddEnter() throws Exception {
        JSONArray shortcuts = new JSONArray(GpuiTerminalProtocol.shortcuts("Stop = key:ctrl+c\nStatus = text:git status"));
        assertEquals(2, shortcuts.length());
        assertEquals("macros preserve explicit actions", "git status", shortcuts.getJSONObject(1).getString("text"));
        JSONObject text = new JSONObject(GpuiTerminalProtocol.shortcutCommand(Shortcut.text("Status", "git status")));
        assertEquals("text", text.getString("type"));
        assertEquals("a text macro is its text, without Enter", "git status", text.getString("text"));
        JSONObject keys = new JSONObject(GpuiTerminalProtocol.shortcutCommand(Shortcut.keys("Next", "down,enter")));
        assertEquals("keys", keys.getString("type"));
        assertEquals("a key macro keeps its ordered batch", 2, keys.getJSONArray("keys").length());
    }

    @Test public void aTitleIsOneLineAndKeepsWholeCharactersAtItsCap() {
        assertFalse("title is single line", GpuiTerminalProtocol.title("a\nb").contains("\n"));
        assertEquals("title keeps complete Unicode at cap", 256, GpuiTerminalProtocol.title(repeat("😀", 200)).length());
        assertEquals("Terminal", GpuiTerminalProtocol.title("  "));
    }

    @Test public void aHardwareKeysCharacterIsKeptWholeAndNoneThatIsNotOneIsTaken() {
        assertEquals("hardware layout Unicode is preserved", "é", GpuiTerminalProtocol.physicalText(0xe9));
        assertEquals("supplementary hardware characters are complete", "😀", GpuiTerminalProtocol.physicalText(0x1f600));
        rejected("the combining accent marker", () -> GpuiTerminalProtocol.physicalText(0x80000060));
        rejected("a surrogate", () -> GpuiTerminalProtocol.physicalText(0xd800));
        rejected("NUL", () -> GpuiTerminalProtocol.physicalText(0));
        rejected("past Unicode", () -> GpuiTerminalProtocol.physicalText(0x110000));
    }

    @Test public void aShortcutFiresOnceOnASingleFingersReleaseInsideIt() {
        GpuiShortcutTouch tap = new GpuiShortcutTouch();
        assertTrue("macro waits for release", !tap.event(0, true, true) && tap.isPressed());
        assertTrue("macro commits synchronously on valid release", tap.event(1, true, true) && !tap.isPressed());
        assertFalse("repeated release cannot duplicate a macro", tap.event(1, true, true));
        tap.event(0, true, true);
        tap.event(2, false, true);
        assertFalse("drag outside cancels macro", tap.event(1, true, true));
        tap.event(0, true, true);
        tap.event(3, true, true);
        assertFalse("scroll interception cancels macro", tap.event(1, true, true));
        tap.event(0, true, true);
        tap.event(5, true, false);
        assertFalse("multitouch cannot trigger macro", tap.event(1, true, true));
    }

    @Test public void aLaunchGrantIsTakenOnceExpiresAndAnOldReleaseLeavesANewOne() {
        SavedHost host = new SavedHost("test", new HostProfile("Local test", "https://invalid.example", "fixture-not-real"), "Stop = key:ctrl+c");
        GpuiLaunch.Session pending = GpuiLaunch.reserve(host, "pane:1", "Test", 0);
        try {
            rejected("a second grant while one waits", () -> GpuiLaunch.reserve(host, "pane:2", "Other", 0));
            assertSame("launch grant is consumed once", pending, GpuiLaunch.consume(1));
            assertNull("consumed grant is unavailable", GpuiLaunch.consume(2));
            rejected("a grant while one is open", () -> GpuiLaunch.reserve(host, "pane:2", "Other", 3));
            GpuiLaunch.release(pending);
            assertNull("released grant cannot be restored", GpuiLaunch.consume(4));
            GpuiLaunch.reserve(host, "pane:1", "Test", 0);
            assertNull("unconsumed grants expire", GpuiLaunch.consume(TimeUnit.SECONDS.toNanos(30)));
            GpuiLaunch.Session next = GpuiLaunch.reserve(host, "pane:2", "Next", TimeUnit.SECONDS.toNanos(31));
            GpuiLaunch.release(pending);
            assertSame("old release cannot clear new grant", next, GpuiLaunch.consume(TimeUnit.SECONDS.toNanos(32)));
            GpuiLaunch.release(next);
            rejected("a pane id with a space", () -> GpuiLaunch.reserve(host, "pane 1", "Test", 0));
            rejected("a pane id past 128 characters", () -> GpuiLaunch.reserve(host, repeat("p", 129), "Test", 0));
        } finally {
            GpuiLaunch.release(GpuiLaunch.consume(Long.MAX_VALUE));
        }
    }
}
