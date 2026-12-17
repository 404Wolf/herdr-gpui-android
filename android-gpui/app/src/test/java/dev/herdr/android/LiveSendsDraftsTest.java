package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.LiveSends;
import dev.herdr.android.composer.SendOwner;
import java.util.List;
import org.junit.Test;

/**
 * Live-only messages that were never typed come back into the real draft store, and the drafts
 * saved after a retirement hold every one of them, however long.
 */
public final class LiveSendsDraftsTest {
    private static String chars(char c, int n) {
        return String.valueOf(c).repeat(n);
    }

    private static SendOwner owner(String pane) {
        return SendOwner.of("h", "r", pane, "h", "r", pane, 5, 9);
    }

    /** The store as the app finds it at its next start, from what was saved. */
    private static ComposerDrafts restarted(String saved) {
        ComposerDrafts after = new ComposerDrafts();
        after.restoreOffered(saved);
        return after;
    }

    @Test
    public void twoLongMessagesForOnePaneEachSurviveARestart() {
        ComposerDrafts drafts = new ComposerDrafts();
        drafts.setHost("h");
        String first = chars('a', 40_000), second = chars('b', 40_000);
        LiveSends[] box = new LiveSends[1];
        LiveSends sends = box[0] = new LiveSends(() -> box[0].apply(drafts::giveBack));
        sends.queued(5, owner("A"), first);
        sends.queued(5, owner("A"), second);
        // The window goes before native took either: both come back, then the drafts are saved.
        sends.retire(5, generation -> { });
        String saved = drafts.encode();
        List<String> kept = restarted(saved).all();
        assertTrue("the first message was saved", kept.contains(first));
        assertTrue("the second message was saved", kept.contains(second));
    }

    @Test
    public void aMessageThatFitsGoesToTheEndOfItsDraft() {
        ComposerDrafts drafts = new ComposerDrafts();
        drafts.setHost("h");
        drafts.switchTo("A");
        drafts.edit("typed since");
        assertTrue(drafts.giveBack("h", "A", "fix it"));
        assertEquals("typed since fix it", drafts.text());
    }

    @Test
    public void aMessageThatWouldOverfillItsDraftIsOfferedBesideIt() {
        ComposerDrafts drafts = new ComposerDrafts();
        drafts.setHost("h");
        drafts.switchTo("A");
        String typed = chars('t', 60_000), message = chars('m', 10_000);
        drafts.edit(typed);
        assertFalse(drafts.giveBack("h", "A", message));
        assertEquals("the draft typed is left as it is", typed, drafts.text());
        ComposerDrafts.Draft offered = drafts.offered();
        assertNotNull(offered);
        assertEquals(message, offered.text);
        List<String> kept = restarted(drafts.encode()).all();
        assertTrue(kept.contains(typed));
        assertTrue(kept.contains(message));
    }
}
