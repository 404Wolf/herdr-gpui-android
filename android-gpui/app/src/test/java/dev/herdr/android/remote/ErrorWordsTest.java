package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import org.junit.Test;

/** A remote failure's words come from its kind alone (factory audit, PR 9). */
public final class ErrorWordsTest {
    private static String say(String kind, String core) {
        return ErrorWords.of(new RemoteError(kind, core, "anything at all, never shown"), "server");
    }

    @Test public void eachKindHasItsOwnWords() {
        assertEquals("server is busy; trying again", say(RemoteError.BUSY, ""));
        assertEquals("server is busy; trying again", say(RemoteError.REFUSED, "unavailable"));
        assertEquals("That isn't on server any more", say(RemoteError.REFUSED, "not_found"));
        assertEquals("server didn't allow it", say(RemoteError.REFUSED, "denied"));
        assertEquals("server refused it", say(RemoteError.REFUSED, "weird"));
        assertEquals("server didn't answer in time; it may still finish there", say(RemoteError.TIMEOUT, ""));
        assertEquals("The connection to server ended", say(RemoteError.CLOSED, ""));
        assertEquals("Can't reach server", say(RemoteError.NETWORK, ""));
        assertEquals("Too much is going on with server; try again in a moment", say(RemoteError.CAPACITY, ""));
        assertEquals("server answered something this app can't read", say(RemoteError.PROTOCOL, ""));
        assertEquals("That isn't something server can do here", say(RemoteError.INVALID, ""));
        assertEquals("Something went wrong on this phone", say(RemoteError.LOCAL, ""));
        assertEquals("Can't reach server", ErrorWords.of(new IllegalStateException("x"), "server"));
        assertEquals("Can't reach the computer", ErrorWords.of(null, null));
        // No words are ever taken from the failure's own message.
        assertFalse(say(RemoteError.REFUSED, "denied").contains("anything"));
        assertTrue(ErrorWords.retries(new RemoteError(RemoteError.BUSY, "", "")));
        assertFalse(ErrorWords.retries(new RemoteError(RemoteError.TIMEOUT, "", "")));
    }

    @Test public void aFailedOpsReasonIsItsKindsWordsNeverItsMessage() {
        String secret = "token=hunter2 at /home/wolf/private";
        assertEquals("Something went wrong on this phone",
                OpTiming.reason("beads.stores", new RemoteError(RemoteError.LOCAL, "", secret)));
        assertEquals("Can't reach the computer", OpTiming.reason("usage.look", new IllegalStateException(secret)));
        assertFalse(OpTiming.reason("x", new RemoteError(RemoteError.REFUSED, "denied", secret)).contains("hunter2"));
    }

    // Source-text pin on the rail's and Home's call sites: docs/source-pins.md, "remote".
    @Test public void theRailAndHomeSayItByKind() throws IOException {
        String gta = SourceText.terminal();
        String home = SourceText.of("HomeActivity");
        assertTrue(gta.contains("failure = ErrorWords.of(error, target.hostName);"));
        assertTrue(home.contains("failure = ErrorWords.of(error, host.name);"));
    }
}
