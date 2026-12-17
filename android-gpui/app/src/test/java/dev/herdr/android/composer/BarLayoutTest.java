package dev.herdr.android.composer;

import static dev.herdr.android.composer.BarLayout.Cluster.NONE;
import static dev.herdr.android.composer.BarLayout.Cluster.QUICK;
import static dev.herdr.android.composer.BarLayout.Cluster.SHELL_KEYS;
import static dev.herdr.android.composer.BarLayout.Kind.AGENT;
import static dev.herdr.android.composer.BarLayout.Kind.SHELL;
import static dev.herdr.android.composer.BarLayout.Kind.UNKNOWN;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.BarLayout.Cluster;
import dev.herdr.android.composer.BarLayout.In;
import dev.herdr.android.composer.BarLayout.Kind;
import org.junit.Test;

public final class BarLayoutTest {
    private static Cluster cluster(Kind kind, Kind lastKnown, boolean typing) {
        return BarLayout.of(new In(kind).lastKnownSamePane(lastKnown).composerTyping(typing)).cluster;
    }

    @Test public void typingInTheComposerAlwaysKeepsTheQuickButtons() {
        for (Kind kind : Kind.values()) {
            for (Kind lastKnown : Kind.values()) assertEquals(kind + " after " + lastKnown, QUICK, cluster(kind, lastKnown, true));
        }
    }

    @Test public void notTypingTheKindDecidesAndUnknownKeepsTheSamePanesLastAnswer() {
        Object[][] table = {
            // kind,  last kind the list gave for this pane, expected
            {AGENT,   UNKNOWN, QUICK},
            {AGENT,   SHELL,   QUICK},
            {SHELL,   UNKNOWN, SHELL_KEYS},
            {SHELL,   AGENT,   SHELL_KEYS},
            {UNKNOWN, AGENT,   QUICK},
            {UNKNOWN, SHELL,   SHELL_KEYS},
            {UNKNOWN, UNKNOWN, NONE},
        };
        for (Object[] row : table) {
            assertEquals(row[0] + " after " + row[1], row[2], cluster((Kind) row[0], (Kind) row[1], false));
        }
    }

    @Test public void onlyAListedShellGetsTheShellKeys() {
        for (Kind kind : Kind.values()) {
            for (Kind lastKnown : Kind.values()) {
                for (boolean typing : new boolean[] {false, true}) {
                    boolean listedShell = kind == SHELL || kind == UNKNOWN && lastKnown == SHELL;
                    assertEquals(kind + " after " + lastKnown + " typing=" + typing, listedShell && !typing,
                            cluster(kind, lastKnown, typing) == SHELL_KEYS);
                }
            }
        }
    }

    @Test public void theKeysStripShowsOnlyWhenToggledOverAnUncoveredAgent() {
        assertTrue(BarLayout.of(new In(AGENT).keysToggled(true)).keysStrip);
        assertTrue(BarLayout.of(new In(UNKNOWN).lastKnownSamePane(AGENT).keysToggled(true)).keysStrip);
        assertTrue("typing may open it too", BarLayout.of(new In(SHELL).composerTyping(true).keysToggled(true)).keysStrip);
        assertFalse("never by itself", BarLayout.of(new In(AGENT)).keysStrip);
        assertFalse(BarLayout.of(new In(AGENT).keysToggled(true).covered(true)).keysStrip);
        assertFalse("a shell's keys are in its bar", BarLayout.of(new In(SHELL).keysToggled(true)).keysStrip);
        assertFalse(BarLayout.of(new In(UNKNOWN).keysToggled(true)).keysStrip);
    }

    @Test public void theKeyDeckNeedsRoomAndNoComposerTyping() {
        for (Kind kind : Kind.values()) {
            assertTrue(kind.toString(), BarLayout.of(new In(kind).deckRoom(true)).keyDeck);
            assertFalse(kind.toString(), BarLayout.of(new In(kind).deckRoom(true).composerTyping(true)).keyDeck);
            assertFalse(kind.toString(), BarLayout.of(new In(kind)).keyDeck);
        }
    }

    @Test public void aListedPaneIsAnAgentOnlyByAnAgentLabel() {
        assertEquals(AGENT, Kind.listed("claude"));
        assertEquals(AGENT, Kind.listed("codex"));
        assertEquals(AGENT, Kind.listed("aider"));
        assertEquals("unlabelled: a shell, or an agent that quit", SHELL, Kind.listed(""));
        assertEquals(SHELL, Kind.listed(null));
        assertEquals(SHELL, Kind.listed("zsh"));
        assertEquals(SHELL, Kind.listed("shell"));
    }
}
