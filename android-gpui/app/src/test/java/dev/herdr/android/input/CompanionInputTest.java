package dev.herdr.android;

import static org.junit.Assert.assertEquals;

import dev.herdr.android.composer.InputOwner;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** The companion acknowledges each request: the only ACCEPTED, and the UNSURE it leaves. */
public final class CompanionInputTest {
    private static final InputOwner PANE = InputOwner.companion("hostA", "rev1", 2, "t1");

    /** The companion's pane: what it was asked, and how request {@code failAt} (0: none) fails. */
    private static class Pane implements CompanionInput.Requests {
        final List<String> asked = new ArrayList<>();
        int failAt;
        IOException failure;
        boolean current = true;

        private void ask(String what) throws IOException {
            asked.add(what);
            if (asked.size() == failAt) throw failure;
        }

        @Override public void text(String text) throws IOException { ask("text " + text); }

        @Override public void keys(List<String> keys) throws IOException { ask("keys " + keys); }

        @Override public boolean current() { return current; }
    }

    private static InputOutcome write(String command, Pane pane) throws Exception {
        String owned = GpuiTerminalProtocol.ownedCommand(command, PANE, "a1");
        return CompanionInput.write(GpuiTerminalProtocol.owned(owned), pane);
    }

    private static final String MESSAGE = "{\"type\":\"compose\",\"text\":\"run it\"}";

    @Test public void aMessageBothRepliesAcknowledgedIsAccepted() throws Exception {
        Pane pane = new Pane();
        assertEquals(InputOutcome.Kind.ACCEPTED, write(MESSAGE, pane).kind);
        assertEquals(List.of("text run it", "keys [enter]"), pane.asked);
    }

    @Test public void refusedBeforeTheTextNothingWasWritten() throws Exception {
        Pane pane = new Pane();
        pane.failAt = 1;
        pane.failure = new CompanionInput.Refused(new IOException("503 before it applied"));
        InputOutcome outcome = write(MESSAGE, pane);
        assertEquals(InputOutcome.Kind.UNWRITTEN, outcome.kind);
        assertEquals(List.of("text run it"), pane.asked);
    }

    @Test public void aTimeoutOnTheTextOrAFailureAfterItMayHaveBeenSent() throws Exception {
        Pane timeout = new Pane();
        timeout.failAt = 1;
        timeout.failure = new IOException("timed out");
        assertEquals(InputOutcome.Kind.UNSURE, write(MESSAGE, timeout).kind);
        assertEquals("never Enter after an uncertain text", 1, timeout.asked.size());
        Pane enter = new Pane();
        enter.failAt = 2;
        enter.failure = new IOException("reset");
        assertEquals(InputOutcome.Kind.UNSURE, write(MESSAGE, enter).kind);
    }

    @Test public void aConnectionReplacedAfterTheTextNeverPressesEnterAndIsUnsure() throws Exception {
        Pane pane = new Pane() {
            @Override public void text(String text) throws IOException {
                super.text(text);
                current = false;
            }
        };
        assertEquals(InputOutcome.Kind.UNSURE, write(MESSAGE, pane).kind);
        assertEquals(List.of("text run it"), pane.asked);
    }

    @Test public void keysAndADoubleEntersSendNowAreTheirKeysOrEnter() throws Exception {
        Pane pane = new Pane();
        assertEquals(InputOutcome.Kind.ACCEPTED, write("{\"type\":\"keys\",\"keys\":[\"esc\"]}", pane).kind);
        write("{\"type\":\"enter\"}", pane);
        write("{\"type\":\"send_now\",\"provider\":\"claude-code\",\"within_ms\":5000,\"alone\":false}", pane);
        assertEquals(List.of("keys [esc]", "keys [enter]", "keys [enter]"), pane.asked);
    }
}
