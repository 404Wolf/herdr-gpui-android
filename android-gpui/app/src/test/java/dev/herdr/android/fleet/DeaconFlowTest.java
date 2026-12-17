package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** One Deacon flow for Home and the rail (factory audit, PR 10), without a window. */
public final class DeaconFlowTest {
    private static FleetTree.Member deacon(String id, String status, String program) {
        FleetTree.Member m = new FleetTree.Member();
        m.id = id;
        m.role = "deacon";
        m.status = status;
        m.program = program;
        m.kind = "claude";
        return m;
    }

    @Test public void oneStartAtATimeAndAFreshOneIsPendingUntilClaudeRuns() {
        DeaconFlow flow = new DeaconFlow();
        assertTrue(flow.begin("server"));
        assertFalse(flow.begin("server"));
        assertEquals(DeaconFlow.Started.PENDING, flow.started("server", "t9", true, null, 1_000));
        // Still busy: neither screen launches a second.
        assertTrue(flow.of("server").busy());
        assertFalse(flow.begin("server"));
        List<FleetTree.Member> none = Collections.emptyList();
        assertEquals(DeaconFlow.Check.WAITING, flow.check("server", "server", none, 3_000));
        List<FleetTree.Member> running = Collections.singletonList(deacon("t9", "idle", "claude"));
        assertEquals(DeaconFlow.Check.RUNNING, flow.check("server", "server", running, 4_000));
        assertFalse(flow.of("server").busy());
        assertEquals("", flow.of("server").error);
    }

    @Test public void aLaunchThatDiesOrNeverStartsSaysWhy() {
        DeaconFlow flow = new DeaconFlow();
        flow.begin("laptop");
        flow.started("laptop", "t3", true, null, 0);
        assertEquals(DeaconFlow.Check.FAILED, flow.check("laptop", "laptop", Collections.emptyList(), 6_000));
        assertEquals(DeaconFlow.stoppedRightAway("laptop"), flow.of("laptop").error);
        flow.begin("laptop");
        flow.started("laptop", "t4", true, null, 0);
        List<FleetTree.Member> shell = Collections.singletonList(deacon("t4", "", "zsh"));
        assertEquals(DeaconFlow.Check.FAILED, flow.check("laptop", "laptop", shell, DeaconFlow.START_MS + 1));
        assertEquals(DeaconFlow.didNotStart("laptop"), flow.of("laptop").error);
        // No terminal back: a failure with the core's words.
        flow.begin("laptop");
        assertEquals(DeaconFlow.Started.FAILED, flow.started("laptop", "", false, "denied", 0));
        assertEquals("denied", flow.of("laptop").error);
        assertEquals("Could not start the Deacon: denied. Tap to try again.", DeaconFlow.couldNotStart("denied"));
        // An existing one is opened, not pending.
        flow.begin("laptop");
        assertEquals(DeaconFlow.Started.EXISTING, flow.started("laptop", "t1", false, null, 0));
        assertFalse(flow.of("laptop").busy());
    }

    @Test public void newProjectIsOneSendPerTap() {
        DeaconFlow flow = new DeaconFlow();
        assertTrue(flow.ask("server"));
        assertFalse(flow.ask("server"));
        flow.asked("server", "it did not answer");
        assertEquals("it did not answer", flow.of("server").askError);
        assertTrue(flow.ask("server"));
        assertEquals("", flow.of("server").askError);
    }

    /**
     * A pane.send answer (core_session's send_to): typed but not submitted, or maybe typed, is
     * its own outcome, never a failure offering to send it again.
     */
    @Test public void aTypedButUnsubmittedMessageIsNeitherSentNorFailed() throws Exception {
        org.json.JSONObject sent = new org.json.JSONObject().put("queued", true).put("terminal", "t1");
        org.json.JSONObject typed = new org.json.JSONObject().put("queued", false).put("typed", true)
                .put("submitted", "unknown").put("error", "typed, not submitted; check its prompt");
        org.json.JSONObject maybe = new org.json.JSONObject().put("queued", false).put("typed", "unknown")
                .put("submitted", "unknown");
        org.json.JSONObject blocked = new org.json.JSONObject().put("queued", false).put("refused", "blocked");
        assertEquals(DeaconFlow.Sent.SENT, DeaconFlow.Sent.of(sent));
        assertEquals(DeaconFlow.Sent.TYPED, DeaconFlow.Sent.of(typed));
        assertEquals(DeaconFlow.Sent.TYPED, DeaconFlow.Sent.of(maybe));
        assertEquals(DeaconFlow.Sent.FAILED, DeaconFlow.Sent.of(blocked));
        assertEquals(DeaconFlow.Sent.FAILED, DeaconFlow.Sent.of((org.json.JSONObject) null));

        DeaconFlow flow = new DeaconFlow();
        assertTrue(flow.ask("server"));
        flow.typed("server");
        DeaconFlow.State s = flow.of("server");
        assertFalse(s.asking);
        assertTrue("its row opens the Deacon", s.askTyped);
        assertEquals("no failure offers a resend", "", s.askError);
        // The next ask starts clean.
        assertTrue(flow.ask("server"));
        assertFalse(flow.of("server").askTyped);
    }

    /**
     * A send with no answer may still be typed (the core waits out a draft for minutes): only a
     * failure that kept it from the core offers to send again.
     */
    @Test public void aSendThatMayHaveReachedTheCoreIsUncertainNeverARetry() {
        for (String kept : new String[] {RemoteError.REFUSED, RemoteError.INVALID, RemoteError.CAPACITY, RemoteError.LOCAL}) {
            assertEquals(kept, DeaconFlow.Sent.FAILED, DeaconFlow.Sent.of(new RemoteError(kept, "", "x")));
        }
        assertEquals(DeaconFlow.Sent.FAILED, DeaconFlow.Sent.of(new UnsatisfiedLinkError("no native")));
        for (String lost : new String[] {RemoteError.TIMEOUT, RemoteError.BUSY, RemoteError.CLOSED, RemoteError.NETWORK, RemoteError.PROTOCOL}) {
            assertEquals(lost, DeaconFlow.Sent.TYPED, DeaconFlow.Sent.of(new RemoteError(lost, "", "x")));
        }
        assertEquals("an unreadable answer", DeaconFlow.Sent.TYPED, DeaconFlow.Sent.of(new org.json.JSONException("x")));
    }

    /** The warning's words claim neither that it was typed nor that it was not submitted. */
    @Test public void theWarningSaysTheMessageMayWaitUnsubmitted() {
        String words = DeaconFlow.maybeUnsubmitted();
        assertTrue(words, words.contains("may be waiting unsubmitted"));
        assertFalse(words, words.contains("not submitted"));
        assertFalse(words, words.toLowerCase(java.util.Locale.ROOT).contains("try again"));
    }

    /**
     * New project's '+' (Home and the rail ask DeaconFlow.next) while that warning stands opens the
     * prompt it may wait in, never a second copy; once the person opened it, '+' sends again.
     */
    @Test public void newProjectOpensTheUnresolvedPromptInsteadOfSendingAgain() {
        DeaconFlow flow = new DeaconFlow();
        assertEquals(DeaconFlow.Ask.SEND, flow.next("server"));
        assertTrue(flow.ask("server"));
        assertEquals("one is out", DeaconFlow.Ask.WAIT, flow.next("server"));
        flow.typed("server");
        assertEquals(DeaconFlow.Ask.OPEN_PROMPT, flow.next("server"));
        assertEquals("still, until it is opened", DeaconFlow.Ask.OPEN_PROMPT, flow.next("server"));
        assertEquals("another machine's Deacon is apart", DeaconFlow.Ask.SEND, flow.next("laptop"));
        flow.opened("server");
        assertFalse(flow.of("server").askTyped);
        assertEquals(DeaconFlow.Ask.SEND, flow.next("server"));
        // A refusal offers the retry: nothing was typed.
        assertTrue(flow.ask("server"));
        flow.asked("server", "server refused it");
        assertEquals(DeaconFlow.Ask.SEND, flow.next("server"));
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void homeAndTheRailDriveTheSameSharedFlow() throws IOException {
        String home = SourceText.of("HomeActivity");
        String rail = SourceText.terminal();
        assertTrue(home.contains("private final DeaconFlow deaconFlow = DeaconFlow.shared();"));
        assertTrue(rail.contains("private final DeaconFlow deaconFlow = DeaconFlow.shared();"));
        for (String gone : new String[] {"railDeaconPending", "railDeaconBusy", "railProjectBusy"}) assertFalse(rail.contains(gone));
        for (String gone : new String[] {"machine.deaconBusy", "machine.deaconPending", "machine.projectBusy", "machine.deaconError"}) {
            assertFalse(home.contains(gone));
        }
        assertTrue(DeaconFlow.shared() == DeaconFlow.shared());
    }
}
