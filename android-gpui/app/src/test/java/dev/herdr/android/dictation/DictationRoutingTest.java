package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.dictation.DictationEngine;
import dev.herdr.android.dictation.DictationException;
import dev.herdr.android.dictation.PendingClip;
import dev.herdr.android.dictation.PendingClips;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * A session's text goes to the pane it was spoken for, and an Enter pressed while it finishes
 * is settled exactly once at its end, in the pane it was pressed in (cases from t1vg's review
 * of #14: a pane switch during the phone's fallback, then Enter on the new pane).
 */
public final class DictationRoutingTest {
    /** The composer, as far as routing sees it: Enter waits on a finishing session, else sends. */
    private static final class Composer implements DictationRouting.Bar {
        final ComposerDrafts drafts = new ComposerDrafts();
        final DictationRouting routing = new DictationRouting(drafts, this);
        final List<String> sent = new ArrayList<>();
        DictationEngine.State state = DictationEngine.State.IDLE;
        boolean offlineTag;
        final List<String> notices = new ArrayList<>();
        dev.herdr.android.dictation.DictationException.Reason nothingHeard;
        boolean desktopError;

        @Override public void showText(String text) { }

        @Override public void setDictationState(DictationEngine.State s) {
            state = s;
        }

        /** A tap on Send now, for the pane on screen. */
        void enter() {
            enter(Owners.TAP);
        }

        @Override public void enter(dev.herdr.android.composer.InputOwner owner) {
            // ComposerBar.enter's own decision: while a session records or transcribes, Enter waits.
            if (DictationRouting.onEnter(state) != DictationRouting.Enter.SEND) {
                routing.sendWhenDone(owner);
                return;
            }
            String outgoing = drafts.outgoing();
            if (outgoing == null) return;
            sent.add(drafts.pane() + ":" + outgoing);
            sentFor.add(owner);
            drafts.sent();
        }

        /** Who each send was for. */
        final List<dev.herdr.android.composer.InputOwner> sentFor = new ArrayList<>();

        @Override public void notice(String text) {
            notices.add(text);
        }

        @Override public void nothingHeard(dev.herdr.android.dictation.DictationException.Reason reason) {
            nothingHeard = reason;
        }

        @Override public void desktopError() {
            desktopError = true;
        }

        @Override public void appendDictation(String pane, String text) {
            drafts.append(pane, text);
        }

        /** As ComposerBar's: into the draft of the computer and pane it was spoken on. */
        @Override public void appendDictation(String hostId, String pane, String text, int[] cuts) {
            drafts.append(hostId == null ? "" : hostId, pane, text, cuts);
        }

        @Override public String paneName(String hostId, String pane) {
            return "PM " + pane;
        }

        Boolean phoneWords;

        @Override public void phoneWords(boolean asItHears) {
            phoneWords = asItHears;
        }

        @Override public void clipLength(String clipId, long durationMs) { }

        boolean saves = true;

        @Override public boolean persistNow() {
            return saves;
        }

        @Override public void transcribedOnPhone() {
            offlineTag = true;
        }

        /** A session started on pane A falls back, and Wolf switches to B (it keeps going). */
        DictationEngine.Listener dictateOnAThenSwitchToB() {
            drafts.switchTo("A");
            drafts.edit("before");
            drafts.dictationStarted();
            DictationEngine.Listener a = routing.listener("A");
            state = DictationEngine.State.TRANSCRIBING;
            drafts.dictationEnded();
            drafts.switchTo("B");
            drafts.edit("beta");
            return a;
        }
    }

    private static PendingClip clip(String target) {
        return PendingClips.of("clip-1", target, 1L, 2000L);
    }

    @Test public void enterWaitsWhileASessionRecordsOrTranscribes() {
        for (DictationEngine.State st : DictationEngine.State.values()) {
            DictationRouting.Enter expected;
            switch (st) {
                case CONNECTING: case LISTENING: case ON_DEVICE: case OFFLINE_RECORDING:
                    expected = DictationRouting.Enter.STOP_THEN_SEND;
                    break;
                case TRANSCRIBING:
                    expected = DictationRouting.Enter.SEND_WHEN_DONE;
                    break;
                default:
                    expected = DictationRouting.Enter.SEND;
            }
            assertEquals(st.name(), expected, DictationRouting.onEnter(st));
        }
    }

    @Test public void theOldPanesFinalSendsTheEnterPressedOnTheNewPane() {
        Composer c = new Composer();
        DictationEngine.Listener a = c.dictateOnAThenSwitchToB();
        c.enter();
        assertEquals("waits for the session", Collections.emptyList(), c.sent);
        a.onFinal("alpha", true);
        assertEquals(Arrays.asList("B:beta"), c.sent);
        assertFalse(c.routing.sendPending());
        assertTrue("the text joined A's draft", c.drafts.switchTo("A").contains("alpha"));
    }

    /** factory-9zz.16: text that lands in another pane's draft says where, so it never looks lost. */
    @Test public void textForAPaneSwitchedAwayFromSaysWhereItWent() {
        Composer c = new Composer();
        DictationEngine.Listener a = c.dictateOnAThenSwitchToB();
        a.onFinal("alpha", true);
        assertTrue(c.notices.toString(), c.notices.contains("Dictation added to PM A's draft"));
        Composer here = new Composer();
        here.drafts.switchTo("A");
        DictationEngine.Listener same = here.routing.listener("A");
        same.onFinal("words", true);
        for (String n : here.notices) assertFalse(n, n.startsWith("Dictation added to"));
    }

    @Test public void anErrorAfterAPaneSwitchLandsTheLastWordsHeardInTheirOwnPaneOnce() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.edit("before");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        a.onPartial("first words");
        a.onPartial("the last words");
        // Wolf switches to B: the partial leaves A's draft (ComposerBar.setPane), the session goes on.
        c.drafts.dictationCancelled();
        c.drafts.switchTo("B");
        c.drafts.edit("beta");
        a.onError(new DictationException(DictationException.Reason.UNREACHABLE, "The desktop went away"));
        c.drafts.switchTo("A");
        assertEquals("the words heard last, once, after what was there", "before the last words", c.drafts.outgoing());
        c.drafts.switchTo("B");
        assertEquals("beta", c.drafts.outgoing());
        assertTrue(c.notices.toString(), c.notices.contains("Dictation added to PM A's draft"));
        // Nothing heard before the error: nothing is added, and nothing said about it.
        Composer quiet = new Composer();
        quiet.drafts.switchTo("A");
        DictationEngine.Listener q = quiet.routing.listener("A");
        quiet.drafts.switchTo("B");
        q.onError(new DictationException(DictationException.Reason.UNREACHABLE, "The desktop went away"));
        quiet.drafts.switchTo("A");
        assertEquals(null, quiet.drafts.outgoing());
        for (String n : quiet.notices) assertFalse(n, n.startsWith("Dictation added to"));
        // The same pane id on two computers: the words go to the one they were spoken on.
        Composer two = new Composer();
        two.drafts.setHost("hostA");
        two.drafts.switchTo("t1");
        two.drafts.edit("on A");
        two.drafts.dictationStarted();
        DictationEngine.Listener onA = two.routing.listener("t1");
        onA.onPartial("spoken on A");
        two.drafts.dictationCancelled();
        two.drafts.setHost("hostB");
        two.drafts.switchTo("t1");
        two.drafts.edit("on B");
        onA.onError(new DictationException(DictationException.Reason.UNREACHABLE, "The desktop went away"));
        assertEquals("on B", two.drafts.outgoing());
        two.drafts.setHost("hostA");
        two.drafts.switchTo("t1");
        assertEquals("on A spoken on A", two.drafts.outgoing());
    }

    /** factory-9zz.16: the composer learns whether the phone's words come as it hears or later. */
    @Test public void thePhonesKindOfWordsReachesTheComposer() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.routing.listener("A").onPhoneWords(false);
        assertEquals(Boolean.FALSE, c.phoneWords);
    }

    @Test public void theOldPanesQueuedClipSendsTheEnterPressedOnTheNewPane() throws Exception {
        Composer c = new Composer();
        DictationEngine.Listener a = c.dictateOnAThenSwitchToB();
        c.enter();
        a.onPending(clip("A"));
        a.onState(DictationEngine.State.PENDING);
        assertEquals("the Enter on B is not lost", Arrays.asList("B:beta"), c.sent);
        assertFalse(c.routing.sendPending());
    }

    @Test public void anOldPanesQueuedClipLeavesNoEnterForALaterDictation() throws Exception {
        Composer c = new Composer();
        DictationEngine.Listener a = c.dictateOnAThenSwitchToB();
        c.enter();
        a.onPending(clip("A"));
        a.onState(DictationEngine.State.PENDING);
        // A later dictation on B, with no Enter: it must not send by itself.
        c.drafts.dictationStarted();
        DictationEngine.Listener b = c.routing.listener("B");
        c.state = DictationEngine.State.TRANSCRIBING;
        b.onFinal("new private utterance", true);
        b.onState(DictationEngine.State.IDLE);
        assertEquals(Arrays.asList("B:beta"), c.sent);
        assertTrue(c.drafts.text().contains("new private utterance"));
    }

    @Test public void anEnterPressedOnTheOldPaneIsDroppedOnceThatPaneIsGone() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.edit("before");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        c.state = DictationEngine.State.TRANSCRIBING;
        c.enter(); // on A
        c.drafts.dictationEnded();
        c.drafts.switchTo("B");
        c.drafts.edit("beta");
        a.onFinal("alpha", false);
        assertEquals("neither A (not on screen) nor B (no Enter there)", Collections.emptyList(), c.sent);
        assertFalse(c.routing.sendPending());
    }

    @Test public void aDeferredSendIsForTheOwnerReadAtItsTapNeverOneReadAtTheEnd() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        c.state = DictationEngine.State.TRANSCRIBING;
        // Tapped on attach 41 in epoch 3; the pane re-attaches (attach 42) before the final.
        dev.herdr.android.composer.InputOwner tapped = Owners.core("A", 41, 3);
        c.enter(tapped);
        a.onFinal("alpha", false);
        assertEquals(1, c.sent.size());
        assertTrue("the tap's owner, whose attach the write then refuses", c.sentFor.get(0) == tapped);
    }

    @Test public void onTheSamePaneTheFinalIsSentWithTheDraft() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.edit("note:");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        c.state = DictationEngine.State.ON_DEVICE;
        c.enter();
        a.onFinal("alpha", true);
        assertEquals(1, c.sent.size());
        assertTrue(c.sent.get(0), c.sent.get(0).startsWith("A:note:") && c.sent.get(0).contains("alpha"));
        assertTrue("marked offline", c.offlineTag);
    }

    @Test public void onTheSamePaneAQueuedClipIsSentAsItsChip() throws Exception {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        c.state = DictationEngine.State.OFFLINE_RECORDING;
        c.enter();
        a.onPending(clip("A"));
        assertEquals(1, c.sent.size());
        assertTrue(c.sent.get(0), c.sent.get(0).contains(DictationToken.of("clip-1")));
        assertEquals(DictationEngine.State.PENDING, c.state);
    }

    @Test public void anErrorDropsTheWaitingEnter() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.edit("draft");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        c.state = DictationEngine.State.TRANSCRIBING;
        c.enter();
        a.onError(new DictationException(DictationException.Reason.AUDIO, "The recording could not be saved"));
        assertEquals(Collections.emptyList(), c.sent);
        assertFalse(c.routing.sendPending());
    }

    @Test public void nothingHeardIsSaidInTalkNotInANote() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.dictationStarted();
        DictationEngine.Listener l = c.routing.listener("A");
        l.onError(new dev.herdr.android.dictation.DictationException(
                dev.herdr.android.dictation.DictationException.Reason.SILENT_AUDIO, "The mic sent silence"));
        assertEquals(dev.herdr.android.dictation.DictationException.Reason.SILENT_AUDIO, c.nothingHeard);
        assertTrue(c.notices.isEmpty());
        assertEquals(DictationEngine.State.IDLE, c.state);
        l.onDesktopError();
        assertTrue(c.desktopError);
    }

    @Test public void eachReasonHasItsOwnWords() {
        java.util.Set<String> said = new java.util.HashSet<>();
        for (dev.herdr.android.dictation.DictationException.Reason r
                : dev.herdr.android.dictation.DictationException.Reason.values()) {
            if (r.nothingHeard()) assertTrue(r.toString(), said.add(ComposerBar.nothingHeardWords(r, true)));
        }
        assertEquals("mic sent silence", ComposerBar.nothingHeardWords(
                dev.herdr.android.dictation.DictationException.Reason.SILENT_AUDIO, true));
    }

    @Test public void aFinalWhoseDraftCouldNotBeSavedTellsTheEngineToKeepTheRecording() {
        Composer c = new Composer();
        c.drafts.switchTo("A");
        c.drafts.dictationStarted();
        DictationEngine.Listener a = c.routing.listener("A");
        a.onFinal("words", false);
        assertTrue(a.finalStored());
        c.saves = false;
        c.drafts.dictationStarted();
        DictationEngine.Listener b = c.routing.listener("A");
        b.onFinal("more words", false);
        assertFalse("not saved: the engine keeps the recording", b.finalStored());
        assertTrue("the words stay on screen", c.drafts.text().contains("more words"));
    }
}
