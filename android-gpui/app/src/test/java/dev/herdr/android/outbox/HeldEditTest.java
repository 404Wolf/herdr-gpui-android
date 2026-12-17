package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** Edit as draft: the held text moves into the draft only when the draft is saved whole first. */
public final class HeldEditTest {
    @Test public void editCommitsTheDraftBeforeTheMessageLeaves() {
        List<String> steps = new ArrayList<>();
        boolean[] draftSaves = {true};
        HeldEdit.Steps fake = new HeldEdit.Steps() {
            @Override public String text(String id) { steps.add("text"); return "held words"; }
            @Override public boolean fits(String text) { return true; }
            @Override public boolean commitDraft(String text) { steps.add("commit " + text); return draftSaves[0]; }
            @Override public boolean take(String id) { steps.add("take"); return true; }
            @Override public void rollback() { steps.add("rollback"); }
        };
        assertEquals(HeldEdit.Result.EDITED, HeldEdit.run("m", fake));
        assertEquals(java.util.Arrays.asList("text", "commit held words", "take"), steps);
        steps.clear();
        draftSaves[0] = false;
        assertEquals(HeldEdit.Result.DRAFT_NOT_SAVED, HeldEdit.run("m", fake));
        assertEquals("a draft that could not be saved never takes the message",
                java.util.Arrays.asList("text", "commit held words", "rollback"), steps);
    }

    @Test public void aMessageThatCannotBeTakenLeavesTheDraftAsItWas() {
        List<String> steps = new ArrayList<>();
        HeldEdit.Steps sending = new HeldEdit.Steps() {
            @Override public String text(String id) { return "being sent"; }
            @Override public boolean fits(String text) { return true; }
            @Override public boolean commitDraft(String text) { steps.add("commit"); return true; }
            @Override public boolean take(String id) { steps.add("take"); return false; }
            @Override public void rollback() { steps.add("rollback"); }
        };
        assertEquals(HeldEdit.Result.NOT_TAKEN, HeldEdit.run("m", sending));
        assertEquals(java.util.Arrays.asList("commit", "take", "rollback"), steps);
        assertEquals(HeldEdit.Result.GONE, HeldEdit.run("m", new HeldEdit.Steps() {
            @Override public String text(String id) { return null; }
            @Override public boolean fits(String text) { throw new AssertionError(); }
            @Override public boolean commitDraft(String text) { throw new AssertionError(); }
            @Override public boolean take(String id) { throw new AssertionError(); }
            @Override public void rollback() { throw new AssertionError(); }
        }));
    }

    @Test public void editIntoANearlyFullDraftIsRefusedAndTheMessageKept() {
        List<String> steps = new ArrayList<>();
        HeldEdit.Steps nearlyFull = new HeldEdit.Steps() {
            @Override public String text(String id) { return "held words"; }
            @Override public boolean fits(String text) { steps.add("fits"); return false; }
            @Override public boolean commitDraft(String text) { steps.add("commit"); return true; }
            @Override public boolean take(String id) { steps.add("take"); return true; }
            @Override public void rollback() { steps.add("rollback"); }
        };
        assertEquals(HeldEdit.Result.TOO_LONG, HeldEdit.run("m", nearlyFull));
        assertEquals(java.util.Collections.singletonList("fits"), steps);
        assertFalse(ComposerDrafts.fits("x".repeat(ComposerDrafts.MAX_SAVED_CHARS - 3), "abcd"));
        assertTrue(ComposerDrafts.fits("short", "abcd"));
    }
}
