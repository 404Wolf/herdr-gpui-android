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

import org.junit.Test;

/** The composer's input mode through pane updates, typing and the keys' strip, as ComposerBar drives it. */
public final class BarStateScenarioTest {
    private final BarState bar = new BarState();

    private BarLayout.Cluster cluster() {
        return bar.layout(false).cluster;
    }

    @Test public void aPaneListLostWhileTypingToClaudeKeepsTypingAndTheQuickButtons() {
        assertFalse(bar.pane("h", "t1", AGENT));
        assertTrue(bar.startTyping());
        // A reconnect that is not a resume: the list is gone, the pane is the same.
        assertFalse("the keyboard stays", bar.pane("h", "t1", UNKNOWN));
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        // The pane really is a shell now (claude quit): the keyboard goes, its keys come.
        assertTrue("the keyboard is put away", bar.pane("h", "t1", SHELL));
        assertFalse(bar.typing());
        assertEquals(SHELL_KEYS, cluster());
    }

    @Test public void anUnknownKindKeepsTheLastAnswerOnlyForTheSamePane() {
        bar.pane("h", "t1", AGENT);
        bar.pane("h", "t1", UNKNOWN);
        assertEquals(QUICK, cluster());
        // The pane on screen ran ahead of the list: nothing is known of it yet.
        bar.pane("h", "t2", UNKNOWN);
        assertEquals(NONE, cluster());
        assertFalse("no draft where no composer shows", bar.startTyping());
        // The same pane id on another computer is another pane.
        bar.pane("h", "t1", AGENT);
        bar.pane("other", "t1", UNKNOWN);
        assertEquals(NONE, cluster());
        bar.pane("h", "t3", SHELL);
        bar.pane("h", "t3", UNKNOWN);
        assertEquals("a shell's answer is kept too", SHELL_KEYS, cluster());
    }

    @Test public void typingNeverStartsOnAShell() {
        bar.pane("h", "t1", SHELL);
        assertFalse(bar.startTyping());
        assertEquals(SHELL_KEYS, cluster());
    }

    @Test public void typingOnAfterASwitchToAPaneNotListedYet() {
        bar.pane("h", "t1", AGENT);
        bar.startTyping();
        bar.pane("h", "t2", UNKNOWN);
        assertTrue(bar.typing());
        assertEquals(QUICK, cluster());
        // Typing ends before the list names it: nothing is known of it.
        assertTrue(bar.stopTyping());
        assertEquals(NONE, cluster());
    }

    @Test public void theKeysStripIsResetWhenTypingStartsOrStopsAndOnAPaneSwitch() {
        bar.pane("h", "t1", AGENT);
        bar.toggleKeys();
        assertTrue(bar.layout(false).keysStrip);
        bar.startTyping();
        assertFalse("typing starts with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        assertTrue("toggled while typing", bar.layout(false).keysStrip);
        bar.stopTyping();
        assertFalse("typing ends with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        bar.pane("h", "t2", AGENT);
        assertFalse("another pane starts with no strip", bar.layout(false).keysStrip);
        bar.toggleKeys();
        bar.toggleKeys();
        assertFalse("a second toggle closes it", bar.layout(false).keysStrip);
        bar.toggleKeys();
        bar.closeKeys();
        assertFalse("a swipe down closes it", bar.layout(false).keysStrip);
    }

    @Test public void theKeysStripNeverOpensOnAShellAndHidesWhileCovered() {
        bar.pane("h", "t1", SHELL);
        bar.toggleKeys();
        assertFalse(bar.layout(false).keysStrip);
        bar.pane("h", "t1", AGENT);
        bar.toggleKeys();
        bar.covered(true);
        assertFalse(bar.layout(false).keysStrip);
        bar.covered(false);
        assertTrue("uncovered, the toggle still stands", bar.layout(false).keysStrip);
    }

    @Test public void theKeyDeckMakesWayForComposerTyping() {
        bar.pane("h", "t1", AGENT);
        assertTrue(bar.layout(true).keyDeck);
        bar.startTyping();
        assertFalse(bar.layout(true).keyDeck);
        bar.stopTyping();
        assertTrue(bar.layout(true).keyDeck);
    }
}
