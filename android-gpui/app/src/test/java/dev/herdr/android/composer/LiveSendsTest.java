package dev.herdr.android.composer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * A live-only message's draft is cleared when it is queued; it is written for its owner's pane,
 * or given back to that pane's draft on every other end. The pump's side, with a fake native
 * write and the main thread's give-back recorded.
 */
public final class LiveSendsTest {
    private static final String RAW = "{\"type\":\"compose\",\"text\":\"fix it\",\"owner\":{\"pane\":\"A\",\"attach\":9}}";

    /** What reached the main thread: "host/pane:text". */
    private final List<String> givenBack = new ArrayList<>();
    private final LiveSends sends = new LiveSends((host, pane, text) -> givenBack.add(host + "/" + pane + ":" + text));
    /** The terminal argument each native write was given. */
    private final List<String> terminals = new ArrayList<>();

    private static SendOwner owner(String pane) {
        return SendOwner.of("h", "r", pane, "h", "r", pane, 5, 9);
    }

    private LiveSends.Write replies(String reply) {
        return (terminal, raw) -> {
            terminals.add(terminal);
            return reply;
        };
    }

    @Test
    public void javaAlreadyOnAnotherPaneStillWritesForTheOwner() throws Exception {
        // A pick of B is on its way: Java shows B, native still shows A at the owner's attach.
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertTrue(sends.write(taken, true, "A", "B", RAW, replies("{\"queued\":true}")));
        assertEquals("the owner's pane, never the one Java shows", List.of("A"), terminals);
        sends.drained(5);
        assertEquals("written: nothing comes back", List.of(), givenBack);
    }

    @Test
    public void nativeAlreadyOnAnotherPaneRefusesAndTheDraftComesBack() throws Exception {
        // Java still shows A; native has moved to B: refused, not a link failure.
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertFalse(sends.write(taken, true, "A", "A", RAW, replies("{\"queued\":false,\"why\":\"stale\"}")));
        assertEquals(List.of("h/A:fix it"), givenBack);
        sends.drained(5);
        assertEquals("given back once", 1, givenBack.size());
    }

    @Test
    public void aStaleMessageGoesBackToItsOwnPaneNotTheOneShown() throws Exception {
        // Both have moved to B by the write: A's message is refused and goes to A's draft, while
        // B (shown, with a draft of its own) is left alone.
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertFalse(sends.write(taken, true, "A", "B", RAW, replies("{\"queued\":false,\"why\":\"stale\"}")));
        assertEquals(List.of("A"), terminals);
        assertEquals(List.of("h/A:fix it"), givenBack);
    }

    @Test
    public void aMessageTakenAsTheLinksInputClosedGoesBackUnwritten() throws Exception {
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertFalse(sends.write(taken, false, "A", "B", RAW, replies("{\"queued\":true}")));
        assertEquals("nothing reached native", List.of(), terminals);
        assertEquals(List.of("h/A:fix it"), givenBack);
        sends.drained(5);
        assertEquals("given back once", 1, givenBack.size());
    }

    @Test
    public void aMessageNativeDidNotAdmitComesBackOnceAndTheLinkStillFails() {
        // Native admits a message whole or not at all: queued:false means none of it was typed.
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertThrows(IOException.class, () -> sends.write(taken, true, "A", "A", RAW, replies("{\"queued\":false}")));
        assertEquals(List.of("h/A:fix it"), givenBack);
        sends.drained(5);
        assertEquals("given back once", 1, givenBack.size());
    }

    /** A stand-in for the native mailbox: what is queued per generation, cleared when closed. */
    private static final class Mailbox {
        final List<String> queued = new ArrayList<>();
        final List<String> events;
        Mailbox(List<String> events) { this.events = events; }
        void deactivate(long generation) {
            queued.clear();
            events.add("closed " + generation);
        }
    }

    @Test
    public void aStopGivesBackWhatTheClosedMailboxHeldBeforeTheDraftsAreSaved() {
        List<String> events = new ArrayList<>();
        LiveSends stopping = new LiveSends((host, pane, text) -> events.add("back " + pane + ":" + text));
        Mailbox mailbox = new Mailbox(events);
        mailbox.queued.add("fix it");
        stopping.queued(5, owner("A"), "fix it");
        // The connection stops before the pump took it: closed, then given back, at once.
        stopping.retire(5, mailbox::deactivate);
        events.add("drafts saved");
        assertEquals(List.of("closed 5", "back A:fix it", "drafts saved"), events);
        assertTrue(mailbox.queued.isEmpty());
        // Nothing is left to give back twice.
        stopping.drained(5);
        assertEquals(3, events.size());
    }

    @Test
    public void aRetiredMailboxLeavesANewerGenerationsMessagesWaiting() {
        Mailbox mailbox = new Mailbox(new ArrayList<>());
        sends.queued(5, owner("A"), "old");
        sends.queued(6, owner("A"), "new");
        sends.retire(5, mailbox::deactivate);
        assertEquals(List.of("h/A:old"), givenBack);
        assertEquals(6, sends.take(6, "A", "new").generation);
        sends.drained(5);
        assertEquals("given back once", 1, givenBack.size());
    }

    @Test
    public void aMailboxEmptiedByASwitchGivesBackWhatItHeld() throws Exception {
        sends.queued(5, owner("A"), "first");
        sends.queued(5, owner("A"), "second");
        sends.queued(6, owner("B"), "newer");
        assertTrue(sends.write(sends.take(5, "A", "first"), true, "A", "A", RAW, replies("{\"queued\":true}")));
        // The poll saw B's attach pending and deactivated the mailbox: the next take is empty.
        sends.drained(5);
        assertEquals(List.of("h/A:second"), givenBack);
        // A newer generation's mailbox is not this one's: its message stays until it is settled.
        assertNull(sends.take(5, "B", "newer"));
        sends.drained(6);
        assertEquals(List.of("h/A:second", "h/B:newer"), givenBack);
    }

    @Test
    public void aRetiredConnectionsMessagesComeBackWithTheNextOnesEmptyMailbox() {
        sends.queued(5, owner("A"), "left behind");
        sends.drained(7);
        assertEquals(List.of("h/A:left behind"), givenBack);
    }

    @Test
    public void aFailedWriteGivesTheMessageBackAndStillFailsTheLink() {
        sends.queued(5, owner("A"), "fix it");
        LiveSends.Sent taken = sends.take(5, "A", "fix it");
        assertThrows(IOException.class, () -> sends.write(taken, true, "A", "A", RAW, (terminal, raw) -> {
            throw new IOException("link lost");
        }));
        assertEquals(List.of("h/A:fix it"), givenBack);
    }

    @Test
    public void aStaleEnterIsRefusedWithNothingToGiveBack() throws Exception {
        assertFalse(sends.write(null, true, "A", "A", "{\"type\":\"enter\"}", replies("{\"queued\":false,\"why\":\"stale\"}")));
        assertEquals(List.of(), givenBack);
    }

    @Test
    public void anUnownedKeyGoesToThePaneShownAsOnMain() throws Exception {
        assertTrue(sends.write(null, true, null, "B", "{\"type\":\"keys\",\"keys\":[\"up\"]}", replies("{\"queued\":true}")));
        assertEquals(List.of("B"), terminals);
        // Only an owned command may be refused as stale; anything else unqueued fails as before.
        assertThrows(IOException.class, () -> sends.write(null, true, null, "B", "{}", replies("{\"queued\":false,\"why\":\"stale\"}")));
    }
}
