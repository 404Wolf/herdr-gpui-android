package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.PaneProvider;
import org.json.JSONObject;

import org.junit.Test;

/** Wolf 11-22: an empty Send types the held messages now, the harness's own way. */
public final class HeldFlushTest {
    @Test public void anEmptySendFlushesFirstAndTheNextGoesOnlyAfterTheOneBeforeWasWritten() throws Exception {
        String gta = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(
                "src/main/java/dev/herdr/android/GpuiTerminalActivity.java")), java.nio.charset.StandardCharsets.UTF_8);
        int next = gta.indexOf("private void flushNext(OfferGate.Tap tap, int sent) {");
        String body = gta.substring(next, gta.indexOf("private PaneProvider paneProvider(Here here) {", next));
        assertTrue("the next only after WRITTEN", body.contains("if (outcome == Outbox.Outcome.WRITTEN) {\n                flushNext(tap, sent + 1);"));
        assertTrue("the pane must still be the one tapped", body.contains("!here.mayType(tap, covered())"));
        assertTrue(body.contains("sent >= HeldFlush.MAX"));
    }

    private static PaneProvider pane(String provider, String sendNow) throws Exception {
        return PaneProvider.of(new JSONObject().put("id", "t1").put("provider", provider).put("send_now", sendNow));
    }

    /** One send-now key after a flush that typed something into a working agent that has one. */
    @Test public void theSendNowKeyFollowsOnlyAFlushIntoAWorkingAgent() throws Exception {
        assertEquals("alt+m", HeldFlush.sendNowKey(pane("antigravity", "alt+m"), "working", 2));
        assertEquals("ctrl+enter", HeldFlush.sendNowKey(pane("claude-code", "ctrl+enter"), "working", 1));
        assertNull("nothing typed", HeldFlush.sendNowKey(pane("antigravity", "alt+m"), "working", 0));
        assertNull("idle: submitted, not queued", HeldFlush.sendNowKey(pane("antigravity", "alt+m"), "idle", 2));
        assertNull("Codex steers by itself", HeldFlush.sendNowKey(pane("codex", ""), "working", 2));
        assertNull(HeldFlush.sendNowKey(PaneProvider.NONE, "working", 2));
    }
}
