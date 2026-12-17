package dev.herdr.android.composer;

import static dev.herdr.android.composer.BarLayout.Cluster.NONE;
import static dev.herdr.android.composer.BarLayout.Cluster.QUICK;
import static dev.herdr.android.composer.BarLayout.Cluster.SHELL_KEYS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The composer's bar through what the activity sees of the pane on screen: rows as the core's
 * list carries them, classified by {@link PaneKind#of}, proof or not ({@link BarState.Seen}).
 * A true return from {@link BarState#pane} is the composer's cue to put the keyboard away.
 */
public final class BarStateScenarioTest {
    private static final String BOOT = "boot-a";
    private final BarState bar = new BarState();

    private static JSONObject row(String label, String program) throws Exception {
        return PaneKindTest.row(label, program);
    }

    /** The pane on host h (revision r1) as this connection's own list shows it, attached. */
    private boolean confirmed(String pane, JSONObject row) {
        return bar.pane("h", "r1", pane, new BarState.Seen(PaneKind.of(row), BOOT, true));
    }

    /** The same, from a list that is not proof (inherited, cached, or a pick still queued). */
    private boolean unproven(String pane, JSONObject row, String boot) {
        return bar.pane("h", "r1", pane, new BarState.Seen(PaneKind.of(row), boot, false));
    }

    private BarLayout.Cluster cluster() {
        return bar.layout(false).cluster;
    }

    @Test public void anAgentsLabelLostAndBackWhileTypingKeepsTypingThenAProvenShellEndsIt() throws Exception {
        confirmed("t1", row("claude", "claude"));
        assertTrue(bar.startTyping());
        // /clear, or a quit and a restart: the row loses its label, claude still runs.
        assertFalse("the keyboard stays", confirmed("t1", row("", "claude")));
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        assertFalse(confirmed("t1", row("claude", "claude")));
        assertTrue(bar.typing());
        // Claude quit for good: no label, and the shell runs again.
        assertTrue("the keyboard is put away", confirmed("t1", row("", "zsh")));
        assertFalse(bar.typing());
        assertEquals(SHELL_KEYS, cluster());
        assertFalse("no draft on a shell", bar.startTyping());
    }

    @Test public void anUnlabelledRowKeepsTheComposerOfAnAgentButAPlainOneKeepsItsKeys() throws Exception {
        confirmed("t1", row("claude", "claude"));
        confirmed("t1", row("", null));
        assertEquals("a core that does not report programs: the agent's composer stays", QUICK, cluster());
        confirmed("t2", row("", null));
        assertEquals("a pane never seen as an agent keeps the keys it always had", SHELL_KEYS, cluster());
        confirmed("t3", row("", "vim"));
        assertEquals(SHELL_KEYS, cluster());
    }

    @Test public void aMissingListKeepsTheLastProvenKindForTheSamePane() throws Exception {
        confirmed("t1", row("claude", "claude"));
        bar.startTyping();
        // A reconnect that is not a resume: no list yet, and no boot until the first ready poll.
        assertFalse(unproven("t1", null, ""));
        assertTrue(bar.typing());
        bar.stopTyping();
        assertEquals(QUICK, cluster());
        assertTrue("typing can start again", bar.startTyping());
        bar.stopTyping();
        confirmed("t4", row("", "zsh"));
        unproven("t4", null, "");
        assertEquals(SHELL_KEYS, cluster());
        unproven("t5", null, "");
        assertEquals("nothing known of it", NONE, cluster());
        assertFalse("no draft where no composer shows", bar.startTyping());
    }

    @Test public void aQueuedPickOfAShellIsNoProofUntilTheCoreAttachesIt() throws Exception {
        confirmed("t1", row("claude", "claude"));
        bar.startTyping();
        assertFalse("picked, not attached: the keyboard stays", unproven("t2", row("", "zsh"), BOOT));
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        // The attach is refused: the core stays on the agent.
        assertFalse(confirmed("t1", row("claude", "claude")));
        assertTrue(bar.typing());
        // Picked again, and this time the core attaches it.
        unproven("t2", row("", "zsh"), BOOT);
        assertTrue("the keyboard is put away", confirmed("t2", row("", "zsh")));
        assertEquals(SHELL_KEYS, cluster());
    }

    @Test public void anInheritedOrCachedAgentRowShowsTheComposerButProvesNothing() throws Exception {
        // An offline stand-in from the cache: its agent's drafts still go to the outbox.
        unproven("t1", row("claude", "claude"), "");
        assertEquals(QUICK, cluster());
        assertTrue(bar.startTyping());
        bar.stopTyping();
        // An inherited row that says shell ends nothing, and shows the keys only as before.
        unproven("t1", row("", "zsh"), "");
        assertEquals("unproven, and nothing proven for this pane", SHELL_KEYS, cluster());
        confirmed("t1", row("claude", "claude"));
        unproven("t1", row("", "zsh"), "");
        assertEquals("an agent proven here wins over an unproven shell", QUICK, cluster());
    }

    @Test public void theSamePaneIdOnAnotherTargetIsAnotherPane() throws Exception {
        confirmed("t1", row("claude", "claude"));
        bar.pane("h", "r2", "t1", new BarState.Seen(PaneKind.UNKNOWN, "", false));
        assertEquals("the profile's endpoint or session was edited", NONE, cluster());
        confirmed("t1", row("claude", "claude"));
        bar.pane("other", "r1", "t1", new BarState.Seen(PaneKind.UNKNOWN, "", false));
        assertEquals("another computer", NONE, cluster());
        confirmed("t1", row("claude", "claude"));
        unproven("t1", null, "");
        assertEquals("reconnecting, the core not known yet", QUICK, cluster());
        unproven("t1", null, BOOT);
        assertEquals("the same core", QUICK, cluster());
        unproven("t1", null, "boot-b");
        assertEquals("the core restarted: its t1 is another terminal", NONE, cluster());
    }

    @Test public void aRawShellConnectionHasTheShellsKeys() {
        bar.pane("h", "r1", "", new BarState.Seen(PaneKind.SHELL, "", true));
        assertEquals(SHELL_KEYS, cluster());
        assertFalse(bar.startTyping());
    }

    @Test public void theKeysStripOpensOnlyByItsToggleAndIsResetByTypingAndPaneSwitches() throws Exception {
        confirmed("t1", row("claude", "claude"));
        assertFalse("never by itself", bar.layout(false).keysStrip);
        bar.toggleKeys();
        assertTrue(bar.layout(false).keysStrip);
        bar.startTyping();
        assertFalse("typing starts with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        assertTrue("toggled while typing", bar.layout(false).keysStrip);
        bar.stopTyping();
        assertFalse("typing ends with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        confirmed("t2", row("codex", "node"));
        assertFalse("another pane starts with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        bar.closeKeys();
        assertFalse("a swipe down closes it", bar.layout(false).keysStrip);
        bar.toggleKeys();
        bar.covered(true);
        assertFalse("not over the file page", bar.layout(false).keysStrip);
        bar.covered(false);
        assertTrue(bar.layout(false).keysStrip);
        confirmed("t3", row("", "zsh"));
        bar.toggleKeys();
        assertFalse("a shell's keys are in its bar", bar.layout(false).keysStrip);
    }

    @Test public void theKeyDeckMakesWayForComposerTyping() throws Exception {
        confirmed("t1", row("claude", "claude"));
        assertTrue(bar.layout(true).keyDeck);
        assertFalse(bar.layout(false).keyDeck);
        bar.startTyping();
        assertFalse(bar.layout(true).keyDeck);
        bar.stopTyping();
        assertTrue(bar.layout(true).keyDeck);
    }
}
