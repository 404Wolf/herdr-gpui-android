package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.json.JSONObject;
import org.junit.Test;

/** The composer's input for one pane's attach, as queued and as the pump takes it back. */
public final class OwnedCommandTest {
    @Test public void anOwnedCommandCarriesItsTargetAndIdAroundTheCommand() throws Exception {
        String raw = GpuiTerminalProtocol.ownedCommand(GpuiTerminalProtocol.composeCommand("hi"), "t5", 7, "id-1");
        JSONObject json = new JSONObject(raw);
        assertEquals("owned", json.getString("type"));
        GpuiTerminalProtocol.Owned owned = GpuiTerminalProtocol.owned(raw);
        assertEquals("t5", owned.pane);
        assertEquals(7, owned.attach);
        assertEquals("id-1", owned.id);
        assertEquals("compose", new JSONObject(owned.command).getString("type"));
        assertEquals("hi", new JSONObject(owned.command).getString("text"));
        // The double-Enter's send-now keeps the same target and id.
        GpuiTerminalProtocol.Owned swapped = GpuiTerminalProtocol.owned(owned.with("{\"type\":\"keys\",\"keys\":[\"ctrl+enter\"]}"));
        assertEquals("t5", swapped.pane);
        assertEquals(7, swapped.attach);
        assertEquals("id-1", swapped.id);
        assertEquals("keys", new JSONObject(swapped.command).getString("type"));
        assertNull("any other command is not owned", GpuiTerminalProtocol.owned(GpuiTerminalProtocol.ENTER_COMMAND));
    }

    @Test public void anOwnedCommandNeedsAnAttachedPaneAndAnId() {
        assertThrows(IllegalArgumentException.class,
                () -> GpuiTerminalProtocol.ownedCommand(GpuiTerminalProtocol.ENTER_COMMAND, "t5", 0, "id"));
        assertThrows(IllegalArgumentException.class,
                () -> GpuiTerminalProtocol.ownedCommand(GpuiTerminalProtocol.ENTER_COMMAND, "", 7, "id"));
        assertThrows(IllegalArgumentException.class,
                () -> GpuiTerminalProtocol.ownedCommand(GpuiTerminalProtocol.ENTER_COMMAND, "t5", 7, ""));
    }

    @Test public void onlyAWrittenReplyIsWritten() throws Exception {
        assertEquals(SendHandoff.Written.WRITTEN, GpuiTerminalProtocol.ownedOutcome("{\"queued\":true}"));
        assertEquals("another attach on screen", SendHandoff.Written.NOT_WRITTEN,
                GpuiTerminalProtocol.ownedOutcome("{\"queued\":false,\"stale\":true}"));
        assertEquals(SendHandoff.Written.NOT_WRITTEN, GpuiTerminalProtocol.ownedOutcome("{\"queued\":false}"));
    }
}
