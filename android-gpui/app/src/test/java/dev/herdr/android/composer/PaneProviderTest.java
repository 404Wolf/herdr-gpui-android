package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** The phone reads a pane's agent from the native view's fields, never from its label or program. */
public final class PaneProviderTest {
    /** Panes as the native view writes them (rust/src/provider.rs, Provider::view_fields). */
    private static JSONArray panes() throws Exception {
        return new JSONArray()
                // The deacon labelled claude that runs Antigravity: the view says which it is.
                .put(pane("t1", "claude", "antigravity", "alt+m", "claude").put("submit", "ctrl+enter"))
                .put(pane("t2", "claude", "claude-code", "ctrl+enter", "claude").put("submit", "enter"))
                .put(pane("t3", "codex", "codex", "", "codex").put("submit", "enter"))
                .put(pane("t4", "gemini", "gemini", "", "gemini").put("submit", "enter"))
                .put(pane("t5", "", "shell", "", "other").put("submit", "enter"))
                // From an older native build: no provider fields at all.
                .put(new JSONObject().put("id", "t6").put("kind", "claude"));
    }

    private static JSONObject pane(String id, String label, String provider, String sendNow, String prompt) throws Exception {
        return new JSONObject().put("id", id).put("kind", label).put("provider", provider)
                .put("send_now", sendNow).put("prompt", prompt);
    }

    /** The one key an input command presses, or null for no command. */
    private static String key(String command) throws Exception {
        if (command == null) return null;
        JSONObject keys = new JSONObject(command);
        assertEquals("keys", keys.getString("type"));
        assertEquals(1, keys.getJSONArray("keys").length());
        return keys.getJSONArray("keys").getString(0);
    }

    @Test public void eachPaneIsReadFromItsProviderFields() throws Exception {
        Object[][] table = {
                // id, provider, send-now while working, ghost prompt, dialog kind, submit, agent
                {"t1", PaneProvider.Name.ANTIGRAVITY, "alt+m", "claude", "other", "ctrl+enter", true},
                {"t2", PaneProvider.Name.CLAUDE_CODE, "ctrl+enter", "claude", "claude", "enter", true},
                {"t3", PaneProvider.Name.CODEX, null, "codex", "codex", "enter", true},
                {"t4", PaneProvider.Name.GEMINI, null, "gemini", "gemini", "enter", true},
                {"t5", PaneProvider.Name.SHELL, null, "other", "other", "enter", false},
                {"t6", PaneProvider.Name.SHELL, null, "other", "other", "enter", false},
        };
        JSONArray panes = panes();
        for (Object[] row : table) {
            PaneProvider p = PaneProvider.of(panes, (String) row[0]);
            String why = (String) row[0];
            assertEquals(why, row[1], p.name);
            assertEquals(why, row[2], p.sendNowWhile("working"));
            assertEquals(why, row[2], key(p.sendNowCommand()));
            assertEquals(why, row[3], p.prompt);
            assertEquals(why, row[4], p.dialogKind());
            assertEquals(why, row[5], key(p.submitCommand()));
            assertEquals(why, row[6], p.isAgent());
        }
    }

    /** Double Enter: the second sends the queued message now only while the agent works. */
    @Test public void theSendNowKeyIsOnlyForAWorkingAgent() throws Exception {
        PaneProvider agy = PaneProvider.of(panes(), "t1");
        assertEquals("alt+m", agy.sendNowWhile("working"));
        for (String status : new String[] {"idle", "done", "blocked", "", null}) {
            assertNull(String.valueOf(status), agy.sendNowWhile(status));
        }
    }

    @Test public void aPaneTheViewDoesNotListIsNone() throws Exception {
        assertSame(PaneProvider.NONE, PaneProvider.of(panes(), "t9"));
        assertSame(PaneProvider.NONE, PaneProvider.of(null, "t1"));
        assertSame(PaneProvider.NONE, PaneProvider.of(panes(), null));
        assertEquals("other", PaneProvider.NONE.prompt);
        assertEquals("enter", key(PaneProvider.NONE.submitCommand()));
        assertSame(PaneProvider.NONE, PaneProvider.of((JSONObject) null));
    }
}
