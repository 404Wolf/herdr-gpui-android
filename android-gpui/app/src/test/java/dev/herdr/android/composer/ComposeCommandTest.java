package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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
    public void theOwnerNeverCostsTheLongestMessageItsRoom() throws Exception {
        // Every byte of the longest text escaped (6 chars each), and the longest pane id escaped
        // too, fit the mailbox's envelope.
        StringBuilder text = new StringBuilder("x");
        for (int i = 1; i < dev.herdr.android.core.Shortcut.MAX_TEXT_BYTES; i++) text.append('\u0001');
        StringBuilder pane = new StringBuilder();
        for (int i = 0; i < GpuiTerminalProtocol.MAX_OWNER_PANE; i++) pane.append('\u0002');
        dev.herdr.android.composer.SendOwner owner = dev.herdr.android.composer.SendOwner.of(
                "h", "r", pane.toString(), "h", "r", pane.toString(), 3, Long.MAX_VALUE);
        String owned = GpuiTerminalProtocol.owned(GpuiTerminalProtocol.composeCommand(text.toString()), owner);
        assertTrue(owned.length() <= GpuiTerminalProtocol.MAX_COMMAND_JSON_CHARS);
        dev.herdr.android.composer.SendOwner longer = dev.herdr.android.composer.SendOwner.of(
                "h", "r", pane + "x", "h", "r", pane + "x", 3, 1);
        assertThrows(IllegalArgumentException.class,
                () -> GpuiTerminalProtocol.owned(GpuiTerminalProtocol.composeCommand("hi"), longer));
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
