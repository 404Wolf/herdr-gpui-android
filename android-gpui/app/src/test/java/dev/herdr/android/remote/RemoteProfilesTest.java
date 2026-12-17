package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import dev.herdr.android.core.QuickCommand;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * A saved profile's trust and revision through each edit (was tests/RemoteProfilesSelfTest, run
 * by hand). Keystore, Android lifecycle and real SSH need device tests.
 */
public final class RemoteProfilesTest {
    private static final String PIN = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    private static SavedRemoteHost tcp(String name, String host, int port, String username, String session) {
        return SavedRemoteHost.create(name, "tcp", host, port, "", "", "", username, session);
    }

    /** {@code action} is refused as invalid or stale. */
    private static void rejected(String what, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            return;
        }
        fail(what + " was accepted");
    }

    @Test public void trustIsOnlyEverExplicitAndAnEditOfAStaleProfileIsRefused() {
        List<SavedRemoteHost> values = new ArrayList<>();
        SavedRemoteHost first = RemoteHostStore.replaceProfile(values, null, tcp("Fixture", "fixture.invalid", 22, "test", "default"));
        assertTrue("new profiles have no implicit trust", first.expectedFingerprint.isEmpty());
        SavedRemoteHost trusted = RemoteHostStore.replaceTrust(values, first, PIN);
        assertEquals("explicit trust stores exact key", PIN, trusted.expectedFingerprint);
        assertNotEquals("trust rotates revision", first.connectionRevision, trusted.connectionRevision);
        rejected("the pre-trust profile", () -> RemoteHostStore.findExpected(values, first));
        rejected("trusting again", () -> RemoteHostStore.replaceTrust(values, trusted, PIN));
        rejected("a changed key", () -> RemoteHostStore.replaceTrust(values, trusted, "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"));

        List<QuickCommand> custom = Arrays.asList(new QuickCommand("Inspect", "/help", true));
        SavedRemoteHost commands = RemoteHostStore.replaceQuickCommands(values, trusted, custom);
        SavedRemoteHost keys = RemoteHostStore.replaceShortcuts(values, trusted, "Stop = key:ctrl+c\nHelp = text:/help");
        assertEquals("key edit preserves newer quick command edits", "/help", keys.quickCommands.get(0).getText());
        assertTrue("local key edit keeps exact connection identity", keys.matchesConnection(commands));
        assertEquals("local key edit preserves SSH trust", PIN, keys.expectedFingerprint);
        rejected("a broken key", () -> RemoteHostStore.replaceShortcuts(values, keys, "Broken = key:not-a-key"));
        assertSame("invalid key configuration leaves profile untouched", keys, values.get(0));

        SavedRemoteHost renamed = RemoteHostStore.replaceProfile(values, trusted, tcp("Renamed", "fixture.invalid", 22, "test", "default"));
        assertEquals("name-only edit keeps trust", PIN, renamed.expectedFingerprint);
        assertEquals("name-only edit keeps revision", keys.connectionRevision, renamed.connectionRevision);
        assertEquals("profile form preserves concurrent key edits", keys.shortcuts, renamed.shortcuts);
        assertEquals("profile form preserves quick commands", "/help", renamed.quickCommands.get(0).getText());
        SavedRemoteHost changed = RemoteHostStore.replaceProfile(values, renamed, tcp("Retargeted", "other.invalid", 2200, "test", "default"));
        assertTrue("changing SSH address clears trust", changed.expectedFingerprint.isEmpty());
        assertNotEquals("changing SSH address rotates revision", renamed.connectionRevision, changed.connectionRevision);
        rejected("trust on a stale profile", () -> RemoteHostStore.replaceTrust(values, renamed, PIN));
        rejected("commands on a stale profile", () -> RemoteHostStore.replaceQuickCommands(values, renamed, custom));
        rejected("keys on a stale profile", () -> RemoteHostStore.replaceShortcuts(values, renamed, "Stop = key:ctrl+c"));
        rejected("a stale profile form", () -> RemoteHostStore.replaceProfile(values, renamed, first));
        values.clear();
        rejected("trust on a deleted profile", () -> RemoteHostStore.replaceTrust(values, changed, PIN));
        rejected("a deleted profile's form", () -> RemoteHostStore.replaceProfile(values, changed, first));
    }

    @Test public void aProfileWithAnUnsafeAddressPortNameOrKeyIsRefused() {
        rejected("a URL as host", () -> tcp("Bad", "https://fixture.invalid", 22, "test", "default"));
        rejected("port 0", () -> tcp("Bad", "fixture.invalid", 0, "test", "default"));
        rejected("port 65536", () -> tcp("Bad", "fixture.invalid", 65536, "test", "default"));
        rejected("a user name with a space", () -> tcp("Bad", "fixture.invalid", 22, "test name", "default"));
        rejected("a session with a command", () -> tcp("Bad", "fixture.invalid", 22, "test", "default; echo unsafe"));
        rejected("an MD5 fingerprint", () -> SavedRemoteHost.fingerprint("MD5:not-sha256"));
    }
}
