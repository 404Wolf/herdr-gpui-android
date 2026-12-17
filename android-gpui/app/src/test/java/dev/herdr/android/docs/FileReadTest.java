package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

/** A file read through a session answers; a session that fails it is a reply, never a crash (11-22). */
public final class FileReadTest {
    @Test public void aReadAsksTheSessionForThePathAsTheTerminalNamesIt() throws JSONException {
        List<JSONObject> asked = new ArrayList<>();
        String reply = FileRead.through(json -> {
            try {
                asked.add(new JSONObject(json));
            } catch (JSONException e) {
                throw new AssertionError(e);
            }
            return "{\"queued\":true,\"text\":\"x\"}";
        }, "t5", "docs/PLAN.md", 0);
        assertEquals("{\"queued\":true,\"text\":\"x\"}", reply);
        JSONObject read = asked.get(0);
        assertEquals("file.read", read.getString("op"));
        assertEquals("t5", read.getString("terminal"));
        assertEquals("docs/PLAN.md", read.getString("path"));
        assertFalse("the whole file", read.has("limit"));
    }

    @Test public void aPrefetchAsksForItsLinesOnly() throws JSONException {
        List<String> asked = new ArrayList<>();
        FileRead.through(json -> {
            asked.add(json);
            return "{}";
        }, "t5", "a.md", 40);
        assertEquals(40, new JSONObject(asked.get(0)).getInt("limit"));
    }

    @Test public void aClosedOrBusySessionIsAReplyThatSaysSo() throws JSONException {
        JSONObject closed = new JSONObject(FileRead.through(json -> {
            throw new RemoteError(RemoteError.CLOSED, "", "session closed");
        }, "t5", "a.md", 40));
        assertFalse(closed.getBoolean("queued"));
        assertEquals("closed", closed.getString("error"));
        JSONObject busy = new JSONObject(FileRead.through(json -> {
            throw new RemoteError(RemoteError.BUSY, "", "busy");
        }, "t5", "a.md", 0));
        assertEquals("busy", busy.getString("error"));
        // Any other failure, never with its message (which may carry a path or a secret).
        JSONObject other = new JSONObject(FileRead.through(json -> {
            throw new IllegalStateException("handle 7 for /home/me/.ssh/id gone");
        }, "t5", "a.md", 0));
        assertEquals("failed", other.getString("error"));
        assertTrue(!other.toString().contains("ssh"));
    }
}
