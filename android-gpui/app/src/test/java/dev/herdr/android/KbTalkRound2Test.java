package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.dictation.DictationEngine;
import dev.herdr.android.testing.SourceText;
import java.util.List;
import org.junit.Test;

/** Review of #48: the dictation controls never drop on narrow grids, img stays, Cancel and Send keep their pane. */
public final class KbTalkRound2Test {
    private static String ids(List<GhostText.Control> line) {
        StringBuilder out = new StringBuilder();
        for (GhostText.Control c : line) out.append(out.length() == 0 ? "" : " ").append(c.id);
        return out.toString();
    }

    /** The line the renderer draws (ghost.rs place_all): widest rung with the draft margin, else any that fits; null: its fallback. */
    private static List<GhostText.Control> rendered(ControlLine.State in, int cols) {
        List<List<GhostText.Control>> ladder = ControlLine.ladder(in);
        for (List<GhostText.Control> rung : ladder) if (ControlLine.width(rung) + ControlLine.MARGIN <= cols) return rung;
        for (List<GhostText.Control> rung : ladder) if (ControlLine.width(rung) <= cols) return rung;
        return java.util.Collections.emptyList();
    }

    private static ControlLine.State dictating(DictationEngine.State s, int queued, boolean expanded, boolean attach) {
        ControlLine.State in = new ControlLine.State();
        in.talks = ComposerBar.talks(s, "0:05", false, false, false, null);
        in.recording = ComposerBar.recording(s);
        in.dictating = true;
        in.clearable = true;
        in.queued = queued;
        in.expanded = expanded;
        in.attach = attach;
        return in;
    }

    @Test public void everyDictationStateKeepsHideCancelStopAndSendDownToTheNarrowestRealGrids() {
        DictationEngine.State[] states = {DictationEngine.State.CONNECTING, DictationEngine.State.LISTENING,
            DictationEngine.State.TRANSCRIBING, DictationEngine.State.ON_DEVICE, DictationEngine.State.OFFLINE_RECORDING};
        for (DictationEngine.State s : states) {
            for (int queued : new int[] {0, 3, 12}) {
                for (boolean expanded : new boolean[] {false, true}) {
                    for (int cols = 32; cols <= 140; cols++) {
                        String line = ids(rendered(dictating(s, queued, expanded, true), cols));
                        String at = s + " queued=" + queued + " expanded=" + expanded + " at " + cols + ": " + line;
                        assertTrue(at, line.contains("type") && line.contains("cancel")
                                && line.contains("talk") && line.contains("send"));
                    }
                }
            }
        }
    }

    @Test public void theTimerStaysAtTheCoverAndInnerScreensWidths() {
        for (int cols : new int[] {46, 98}) {
            for (int queued : new int[] {0, 3, 12}) {
                String line = ids(rendered(dictating(DictationEngine.State.LISTENING, queued, false, true), cols));
                assertTrue("timer at " + cols + " queued=" + queued + ": " + line, line.contains("status"));
            }
        }
    }

    @Test public void imgIsStillThereWhereTheBaseShowedIt() {
        ControlLine.State draft = new ControlLine.State();
        draft.talks = ComposerBar.talks(DictationEngine.State.IDLE, "0:05", false, false, false, null);
        draft.clearable = true;
        draft.attach = true;
        for (int cols = 40; cols <= 43; cols++) {
            assertTrue("a draft at " + cols, ids(rendered(draft, cols)).contains("attach"));
        }
        assertTrue("recording at 52", ids(rendered(
                dictating(DictationEngine.State.LISTENING, 0, false, true), 52)).contains("attach"));
    }

    @Test public void cancelKeepsWhatWasTypedBeforeTheDictatedWordsAndNeverDestroysAnEditOfThem() {
        ComposerDrafts drafts = new ComposerDrafts();
        drafts.switchTo("t1");
        drafts.edit("hello");
        drafts.dictationStarted();
        drafts.dictationPartial("dictated words");
        // An edit before the dictated tail survives the cancel; only the dictated words go.
        drafts.edit("hello there dictated words");
        assertEquals("hello there", drafts.dictationCancelled());
        // An edit inside the dictated words: nothing is destroyed, the draft is left as the user made it.
        drafts.dictationStarted();
        drafts.dictationPartial("more words");
        drafts.edit("hello there more wordz");
        assertEquals("hello there more wordz", drafts.dictationCancelled());
    }

    // Source-text pin: docs/source-pins.md, "composer". Wiring, needs a device test.
    @Test public void theBarsEnterAndDictationStartGoThroughTheOwnerAwareRouting() {
        // Enter asks the owner-aware decision (DictationRouting.enterFor, tested in
        // KbTalkRound2NewApiTest), never the owner-blind onEnter; a session's listener is
        // registered with the pane it starts in.
        String bar = SourceText.of("ComposerBar");
        assertTrue(SourceText.body(bar, "enter").startsWith("{\n        switch (routing.enterFor(dictationState)) {\n"));
        assertFalse(bar.contains("onEnter("));
        // The session starts after the start checks, in the body itself (under no other condition),
        // its listener registered with the pane it starts in.
        assertEquals("{\n"
                + "        if (!composing || dictating() || Dictation.busyElsewhere(this)) return;\n"
                + "        if (typing()) drafts.edit(field.getText().toString());\n"
                + "        drafts.dictationStarted();\n"
                + "        transcribedOnPhone = false;\n"
                + "        nothingHeard = null;\n"
                + "        desktopError = false;\n"
                + "        clearing.commit();\n"
                + "        final String pane = drafts.pane();\n"
                + "        routing.forget();\n"
                + "        Dictation.own(this);\n"
                + "        dictation.start(pane, routing.listener(pane));\n"
                + "    }", SourceText.body(bar, "startDictation"));
        assertEquals(1, bar.split("routing\\.listener\\(", -1).length - 1);
    }

    // Source-text pin: docs/source-pins.md, "composer". Wiring, needs a device test.
    @Test public void aLateFinalOrRecoveredWordsLandInTheDraftTheyWereSpokenFor() {
        // DictationRouting hands the words their own host and pane (DictationRoutingTest); the bar
        // appends them to that draft, not the one on screen, and the activity always names a pane.
        String bar = SourceText.of("ComposerBar");
        assertTrue(bar.contains("        @Override public void appendDictation(String hostId, String pane, String text, int[] unverifiedCuts) {\n"
                + "            String onHost = hostId == null ? \"\" : hostId;\n"
                + "            String draft = drafts.append(onHost, pane, text, unverifiedCuts);\n"));
        String gta = SourceText.terminal();
        assertTrue(gta.contains("                paneId = current == null ? \"\" : current.paneId;\n"));
        assertTrue(gta.contains("            composer.setPane(onHost, revision, paneId, agentKindOf(row), seen, PaneProvider.of(row).prompt);"));
    }
}
