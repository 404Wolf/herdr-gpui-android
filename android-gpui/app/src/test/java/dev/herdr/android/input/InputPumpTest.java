package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.composer.EnterTwice;
import dev.herdr.android.composer.InputOwner;
import dev.herdr.android.composer.PaneProvider;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

/** The pump: one write order, outcomes by attempt, stale as a refusal, the double Enter. */
public final class InputPumpTest {
    /** A transport that records what it was handed, in order, and answers as told. */
    private static final class Wire implements InputPump.Transport {
        final boolean plain;
        final List<String> written = new ArrayList<>();
        final Deque<InputOutcome> now = new ArrayDeque<>();
        final Map<String, InputOutcome> later = new LinkedHashMap<>();
        boolean fails;

        Wire(boolean plain) {
            this.plain = plain;
        }

        @Override public boolean takesPlain() { return plain; }

        @Override public void writePlain(String raw) throws IOException {
            written.add("plain " + field(raw, "type"));
        }

        @Override public InputOutcome writeOwned(GpuiTerminalProtocol.Owned owned) throws IOException {
            if (fails) throw new IOException("the socket broke mid-write");
            String sendNow = "send_now".equals(owned.type) ? " " + field(owned.command, "provider") : "";
            written.add(owned.type + sendNow + "@" + owned.attach + "/" + owned.epoch);
            return now.poll();
        }

        private static String field(String json, String name) throws IOException {
            try {
                return new JSONObject(json).getString(name);
            } catch (org.json.JSONException invalid) {
                throw new IOException(invalid);
            }
        }

        @Override public Map<String, InputOutcome> answered() {
            Map<String, InputOutcome> out = new LinkedHashMap<>(later);
            later.clear();
            return out;
        }
    }

    private final InputAttempts attempts = new InputAttempts();
    private final InputPump pump = new InputPump(attempts, new EnterTwice());
    private final List<String> heard = new ArrayList<>();
    private static final InputOwner T1 = Owners.core("t1", 41, 3);

    private static final InputPump.Panes WORKING_AGY = new InputPump.Panes() {
        @Override public PaneProvider provider(String pane) {
            try {
                return PaneProvider.of(new JSONObject().put("id", pane).put("provider", "antigravity")
                        .put("send_now", "alt+m"));
            } catch (org.json.JSONException impossible) {
                throw new AssertionError(impossible);
            }
        }

        @Override public String status(String pane) { return "working"; }
    };

    private static String owned(String command, InputOwner owner, String attempt) throws Exception {
        return GpuiTerminalProtocol.ownedCommand(command, owner, attempt);
    }

    private void expect(String attempt) {
        attempts.expect(attempt, 0,
                outcome -> heard.add(attempt + " " + outcome.kind + (outcome.why.isEmpty() ? "" : " " + outcome.why)));
    }

    private InputPump.Step take(String raw, Wire wire, long at) throws IOException {
        return pump.take(raw, wire, 7, at, 700, WORKING_AGY);
    }

    @Test public void aCoreTakesNoUntargetedKeyButAShellOrTheCompanionDoes() throws Exception {
        Wire core = new Wire(false);
        assertEquals(InputPump.Step.REFUSED, take("{\"type\":\"keys\",\"keys\":[\"a\"]}", core, 0));
        assertTrue("never sent to whatever is attached later", core.written.isEmpty());
        Wire shell = new Wire(true);
        assertEquals(InputPump.Step.TYPED, take("{\"type\":\"enter\"}", shell, 0));
        assertEquals(List.of("plain enter"), shell.written);
        assertEquals(InputPump.Step.CLOSE, take("{\"type\":\"close\"}", core, 0));
        assertEquals(InputPump.Step.IDLE, take(null, core, 0));
    }

    @Test public void aMessageIsSettledByItsWritersAnswerNeverByBeingQueued() throws Exception {
        Wire core = new Wire(false);
        expect("m1");
        assertEquals(InputPump.Step.TYPED, take(owned("{\"type\":\"compose\",\"text\":\"hi\"}", T1, "m1"), core, 0));
        assertEquals("carried as stamped at the gesture", List.of("compose@41/3"), core.written);
        assertTrue("queued is not written", heard.isEmpty());
        core.later.put("m1", InputOutcome.REACHED);
        pump.drain(core);
        assertEquals(List.of("m1 REACHED"), heard);
    }

    @Test public void aStaleTargetIsARefusalNeverAFailure() throws Exception {
        Wire core = new Wire(false);
        expect("m1");
        core.now.add(InputOutcome.unwritten("stale"));
        assertEquals(InputPump.Step.SETTLED, take(owned("{\"type\":\"compose\",\"text\":\"hi\"}", T1, "m1"), core, 0));
        assertEquals(List.of("m1 UNWRITTEN stale"), heard);
        core.now.add(InputOutcome.unwritten("stale"));
        assertEquals("a key nobody waits on: a note", InputPump.Step.REFUSED,
                take(owned("{\"type\":\"text\",\"text\":\"x\"}", T1, ""), core, 0));
    }

    @Test public void oneSettledBeforeItsTurnIsNeverWritten() throws Exception {
        Wire core = new Wire(false);
        expect("m1");
        attempts.expire(InputAttempts.TAKE_MS);
        String message = owned("{\"type\":\"compose\",\"text\":\"hi\"}", T1, "m1");
        assertEquals(InputPump.Step.SETTLED, take(message, core, InputAttempts.TAKE_MS));
        assertTrue(core.written.isEmpty());
        assertEquals(List.of("m1 UNWRITTEN retired"), heard);
    }

    @Test public void everythingReachesTheWriterInTheOrderItWasQueued() throws Exception {
        Wire core = new Wire(false);
        expect("m1");
        take(owned("{\"type\":\"text\",\"text\":\"a\"}", T1, ""), core, 0);
        take(owned("{\"type\":\"compose\",\"text\":\"b\"}", T1, "m1"), core, 1);
        take(owned("{\"type\":\"keys\",\"keys\":[\"esc\"]}", T1, ""), core, 2);
        take(owned("{\"type\":\"send_now\",\"provider\":\"antigravity\",\"within_ms\":5000,\"alone\":true}", T1, ""), core, 3);
        assertEquals(List.of("text@41/3", "compose@41/3", "keys@41/3", "send_now antigravity@41/3"), core.written);
    }

    @Test public void aWriterThatFailsAfterTakingAMessageLeavesItUnsure() throws Exception {
        Wire core = new Wire(false);
        core.fails = true;
        expect("m1");
        String message = owned("{\"type\":\"compose\",\"text\":\"hi\"}", T1, "m1");
        assertThrows(IOException.class, () -> take(message, core, 0));
        assertEquals(List.of("m1 UNSURE"), heard);
    }

    @Test public void aSecondEnterOnTheSameAttachIsTheAgentsSendNow() throws Exception {
        Wire core = new Wire(false);
        String enter = owned("{\"type\":\"enter\"}", T1, "");
        take(enter, core, 1_000);
        take(enter, core, 1_300);
        assertEquals(List.of("enter@41/3", "send_now antigravity@41/3"), core.written);
        // Outside the window, or on another attach of the same pane: an Enter like any other.
        take(enter, core, 6_000);
        take(owned("{\"type\":\"keys\",\"keys\":[\"enter\"]}", Owners.core("t1", 42, 3), ""), core, 6_100);
        assertEquals("keys@42/3", core.written.get(3));
    }

    @Test public void aRefusedOrUnwrittenEnterNeverCounts() throws Exception {
        Wire core = new Wire(false);
        String enter = owned("{\"type\":\"enter\"}", T1, "");
        core.now.add(InputOutcome.unwritten("stale"));
        assertEquals(InputPump.Step.REFUSED, take(enter, core, 1_000));
        take(enter, core, 1_100);
        assertEquals("the refused one did not count", "enter@41/3", core.written.get(1));
        // Taken, then answered unwritten at the write: it does not count either.
        core.later.put("enter-7-2", InputOutcome.unwritten("closed"));
        pump.drain(core);
        take(enter, core, 1_200);
        assertEquals("enter@41/3", core.written.get(2));
    }
}
