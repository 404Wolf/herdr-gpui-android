package dev.herdr.android.composer;

import static dev.herdr.android.composer.BarLayout.Cluster.NONE;
import static dev.herdr.android.composer.BarLayout.Cluster.QUICK;
import static dev.herdr.android.composer.BarLayout.Cluster.SHELL_KEYS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

/**
 * The composer's bar through what the activity sees of the pane on screen: rows as the core's
 * list carries them, classified by {@link PaneKind#of}, proof or not ({@link BarState.Seen}).
 * A true return from {@link BarState#pane} is the composer's cue to put the keyboard away.
 */
public final class BarStateScenarioTest {
    /** The core's id (the wire's boot_id). */
    private static final String BOOT = "core-a";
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

    /**
     * A ready connection to host h as the activity polls it: the pane shown (a pick moves it at
     * once), the {@link PanePick} reconciling it with the core's replies, and the core's own
     * list. {@link #look} is the composer's refresh: input goes where the pick says, and the
     * sighting is proof only of the pane the core attached.
     */
    private final class Link {
        final PanePick pick = new PanePick();
        final Map<String, JSONObject> rows = new HashMap<>();
        String shown;
        long now = 1_000;

        Link(String attached) {
            shown = attached;
            full(attached);
        }

        void pickPane(String pane) {
            shown = pane;
            pick.ask(pane, now);
        }

        /** A full reply: the core's focused, attached pane. */
        void full(String corePane) {
            shown = pick.polled(shown, corePane, true, now);
        }

        /** A reply that says nothing moved: read in full only when a pick is due. */
        void compact(String corePane) {
            if (pick.due(corePane, now)) full(corePane);
        }

        /** The composer's refresh; true: the keyboard is put away. */
        boolean look() {
            PanePick.Target target = pick.target(shown);
            return bar.pane("h", "r1", target.pane,
                    new BarState.Seen(PaneKind.of(rows.get(target.pane)), BOOT, target.attached));
        }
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

    @Test public void aRefusedPickLapsesOnQuietRepliesAndInputStaysOnTheAttachedAgent() throws Exception {
        Link link = new Link("t1");
        link.rows.put("t1", row("claude", "claude"));
        link.rows.put("t2", row("", "zsh"));
        link.look();
        assertTrue(bar.startTyping());
        link.pickPane("t2");
        assertFalse("picked, not attached: the keyboard stays", link.look());
        assertEquals("input stays on the pane still drawn", "t1", link.pick.target(link.shown).pane);
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        // The core refuses: it stays on t1 and its replies say nothing moved.
        link.now += 1_000;
        link.compact("t1");
        assertEquals("the pick waits", "t2", link.shown);
        link.now += PanePick.WAIT_MS;
        link.compact("t1");
        assertEquals("the wait is over: the core's pane is shown again", "t1", link.shown);
        assertFalse(link.look());
        assertTrue(bar.typing());
        // Picked again, and this time the core attaches it.
        link.pickPane("t2");
        link.look();
        link.now += 200;
        link.full("t2");
        assertTrue("the keyboard is put away", link.look());
        assertEquals(SHELL_KEYS, cluster());
    }

    @Test public void aConfirmedSwitchWhileTypingKeepsTheDraftOnlyForAnAgent() throws Exception {
        Link link = new Link("t1");
        link.rows.put("t1", row("claude", null));
        link.rows.put("t2", row("codex", null));
        link.rows.put("t3", row("", null));
        link.look();
        assertTrue(bar.startTyping());
        // An older core reports no programs: the same pane losing its label keeps the draft.
        link.rows.put("t1", row("", null));
        assertFalse(link.look());
        assertTrue(bar.typing());
        link.rows.put("t1", row("claude", null));
        link.pickPane("t2");
        link.full("t2");
        assertFalse("another agent: typing goes on", link.look());
        assertTrue(bar.typing());
        link.rows.put("t2", row("", null));
        assertFalse("and survives its label going", link.look());
        // A switch to a pane nothing says is an agent ends it.
        link.pickPane("t3");
        assertFalse(link.look());
        link.full("t3");
        assertTrue("the keyboard is put away", link.look());
        assertFalse(bar.typing());
        assertEquals("a pane never seen as an agent keeps the keys it always had", SHELL_KEYS, cluster());
    }

    @Test public void anAttachBeforeItsRowArrivesEndsNothingAndTheRowDecides() throws Exception {
        Link link = new Link("t1");
        link.rows.put("t1", row("claude", "claude"));
        link.look();
        assertTrue(bar.startTyping());
        // The core attaches t2 before its list names it.
        link.pickPane("t2");
        link.full("t2");
        assertFalse("no row: the keyboard stays", link.look());
        assertTrue(bar.typing());
        link.rows.put("t2", row("codex", "node"));
        assertFalse("an agent's row: typing goes on", link.look());
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        // The same with a pane whose row, when it comes, is an unlabelled one.
        link.pickPane("t3");
        link.full("t3");
        assertFalse(link.look());
        assertTrue(bar.typing());
        link.rows.put("t3", row("", null));
        assertTrue("the keyboard is put away", link.look());
        assertFalse(bar.typing());
    }

    @Test public void aShellLabelProvesAShellOnACoreThatDoesNotReportPrograms() throws Exception {
        confirmed("t1", row("claude", null));
        bar.startTyping();
        assertTrue("the keyboard is put away", confirmed("t1", row("shell", null)));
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
        unproven("t1", null, "core-b");
        assertEquals("another core: its t1 is another terminal", NONE, cluster());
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
