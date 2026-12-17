package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** A pane row, as the core's list carries it (core_session's pane projection), and what it proves. */
public final class PaneKindTest {
    static JSONObject row(String label, String program) throws Exception {
        JSONObject row = new JSONObject().put("id", "t1").put("kind", label);
        return program == null ? row : row.put("program", program);
    }

    @Test public void anAgentLabelIsAnAgentWhateverRuns() throws Exception {
        assertEquals(PaneKind.AGENT, PaneKind.of(row("claude", "claude")));
        assertEquals(PaneKind.AGENT, PaneKind.of(row("Codex", "node")));
        assertEquals("a wrapper's name", PaneKind.AGENT, PaneKind.of(row("antigravity", "aswap")));
    }

    /**
     * The agent the native view detects is evidence too: an Antigravity pane with no label (its
     * status.app or its aswap foreground) is an agent's, though its program reads "aswap".
     */
    @Test public void aDetectedAgentIsAnAgentWithoutALabel() throws Exception {
        assertEquals(PaneKind.AGENT, PaneKind.of(row("", "aswap").put("provider", "antigravity")));
        assertEquals(PaneKind.AGENT, PaneKind.of(row("", "zsh").put("provider", "antigravity")));
        assertEquals(PaneKind.AGENT, PaneKind.of(row("", null).put("provider", "claude-code")));
        // "shell" (or a name this build does not know) is no evidence either way.
        assertEquals(PaneKind.SHELL, PaneKind.of(row("", "zsh").put("provider", "shell")));
        assertEquals(PaneKind.UNLABELLED, PaneKind.of(row("", "vim").put("provider", "shell")));
        assertEquals(PaneKind.UNLABELLED, PaneKind.of(row("", "vim").put("provider", "pi")));
    }

    @Test public void aShellIsProvenByItsProgramOrAShellLabel() throws Exception {
        assertEquals(PaneKind.SHELL, PaneKind.of(row("", "zsh")));
        assertEquals("a login shell", PaneKind.SHELL, PaneKind.of(row("", "-bash")));
        assertEquals(PaneKind.SHELL, PaneKind.of(row("", "/run/current-system/sw/bin/fish")));
        assertEquals("a shell's name as the label", PaneKind.SHELL, PaneKind.of(row("zsh", "zsh")));
        assertEquals("a shell label on a core that does not report the program", PaneKind.SHELL,
                PaneKind.of(row("shell", null)));
        assertEquals(PaneKind.SHELL, PaneKind.of(row("Bash", "")));
    }

    @Test public void aMissingLabelAloneProvesNothing() throws Exception {
        assertEquals("an agent between sessions", PaneKind.UNLABELLED, PaneKind.of(row("", "claude")));
        assertEquals("another program", PaneKind.UNLABELLED, PaneKind.of(row("", "vim")));
        assertEquals("a core that does not report the program", PaneKind.UNLABELLED, PaneKind.of(row("", null)));
        assertEquals(PaneKind.UNLABELLED, PaneKind.of(new JSONObject().put("id", "t1")));
    }

    @Test public void noRowIsUnknown() {
        assertEquals(PaneKind.UNKNOWN, PaneKind.of(null));
    }

    @Test public void anAgentLabelIsAnySetLabelButAShellsName() {
        assertTrue(PaneKind.isAgentLabel("claude"));
        assertTrue(PaneKind.isAgentLabel("aider"));
        assertFalse(PaneKind.isAgentLabel(""));
        assertFalse(PaneKind.isAgentLabel(null));
        assertFalse(PaneKind.isAgentLabel("bash"));
    }
}
