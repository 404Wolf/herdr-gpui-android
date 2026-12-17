package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.json.JSONObject;
import org.junit.Test;

public final class ComposeCommandTest {
    @Test
    public void composeIsOneTextSlotKeepingLineBreaks() throws Exception {
        JSONObject command = new JSONObject(GpuiTerminalProtocol.composeCommand("two\nlines"));
        assertEquals("compose", command.getString("type"));
        assertEquals("two\nlines", command.getString("text"));
        assertEquals(2, command.length());
    }

    @Test
    public void anOwnedCommandNamesItsPaneAndAttachAndNothingElseChanges() throws Exception {
        dev.herdr.android.composer.SendOwner owner =
                dev.herdr.android.composer.SendOwner.of("h", "r", "t1", "h", "r", "t1", 3, 8);
        JSONObject compose = new JSONObject(GpuiTerminalProtocol.owned(GpuiTerminalProtocol.composeCommand("hi"), owner));
        assertEquals("compose", compose.getString("type"));
        assertEquals("hi", compose.getString("text"));
        assertEquals("t1", compose.getJSONObject("owner").getString("pane"));
        assertEquals(8, compose.getJSONObject("owner").getLong("attach"));
        assertEquals(2, compose.getJSONObject("owner").length());
        assertEquals(3, compose.length());
        JSONObject enter = new JSONObject(GpuiTerminalProtocol.owned("{\"type\":\"enter\"}", owner));
        assertEquals("enter", enter.getString("type"));
        assertEquals(2, enter.length());
    }

    @Test
    public void blankOrOversizedTextIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> GpuiTerminalProtocol.composeCommand(""));
        assertThrows(IllegalArgumentException.class, () -> GpuiTerminalProtocol.composeCommand(" \n "));
        StringBuilder big = new StringBuilder();
        for (int i = 0; i <= dev.herdr.android.core.Shortcut.MAX_TEXT_BYTES; i++) big.append('a');
        assertThrows(IllegalArgumentException.class, () -> GpuiTerminalProtocol.composeCommand(big.toString()));
    }
}
