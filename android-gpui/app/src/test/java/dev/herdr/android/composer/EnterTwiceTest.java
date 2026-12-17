package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

/** Enter twice sends what a working agent queued at once, on one attach only. */
public final class EnterTwiceTest {
    private static final long WINDOW = 700;

    private static PaneProvider agent(String provider, String sendNow) throws Exception {
        return PaneProvider.of(new JSONObject().put("id", "t1").put("provider", provider).put("send_now", sendNow));
    }

    @Test public void theSecondEnterOnTheSameAttachIsTheSendNowKey() throws Exception {
        PaneProvider agy = agent("antigravity", "alt+m");
        EnterTwice twice = new EnterTwice();
        assertNull(twice.press("h/1/7", 1_000, WINDOW, agy, "working"));
        assertEquals("alt+m", twice.press("h/1/7", 1_400, WINDOW, agy, "working"));
        // The gesture is spent: a third Enter starts it again.
        assertNull(twice.press("h/1/7", 1_500, WINDOW, agy, "working"));
        assertEquals("ctrl+enter", twice.press("h/1/7", 1_600, WINDOW,
                agent("claude-code", "ctrl+enter"), "working"));
    }

    @Test public void anotherAttachTheWindowAnIdleAgentOrAKeyBetweenEndIt() throws Exception {
        PaneProvider agy = agent("antigravity", "alt+m");
        EnterTwice twice = new EnterTwice();
        twice.press("h/1/7", 1_000, WINDOW, agy, "working");
        assertNull("a reattach of the same pane", twice.press("h/1/8", 1_100, WINDOW, agy, "working"));
        assertNull("too late", twice.press("h/1/8", 1_900, WINDOW, agy, "working"));
        assertNull("idle: nothing queued", twice.press("h/1/8", 2_000, WINDOW, agy, "idle"));
        twice.press("h/1/8", 3_000, WINDOW, agy, "working");
        twice.other();
        assertNull("a key between", twice.press("h/1/8", 3_100, WINDOW, agy, "working"));
        assertNull("off", new EnterTwice().press("a", 1, 0, agy, "working"));
        EnterTwice codex = new EnterTwice();
        codex.press("a", 1_000, WINDOW, agent("codex", ""), "working");
        assertNull("Codex steers by itself", codex.press("a", 1_100, WINDOW, agent("codex", ""), "working"));
    }
}
