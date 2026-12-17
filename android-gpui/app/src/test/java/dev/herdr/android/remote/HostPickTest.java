package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import org.junit.Test;

/** A pick during a switch is kept, not dropped (factory audit, PR 6). */
public final class HostPickTest {
    @Test public void theLatestPickWaitsAndRunsOnce() {
        HostPick.Queue queue = new HostPick.Queue();
        assertFalse(queue.waiting());
        queue.keep(new HostPick("server", "t1", true, null));
        queue.keep(new HostPick("laptop", null, true, null));
        assertTrue(queue.waiting());
        HostPick pick = queue.take();
        assertEquals("laptop", pick.hostId);
        assertNull(queue.take());
        assertEquals("Still switching to server · then laptop", HostPick.note("server", "laptop"));
        assertEquals("Still switching to server…", HostPick.note("server", "server"));
        assertEquals("Still switching to another computer…", HostPick.note("", null));
    }

    @Test public void aSwitchInFlightHoldsEveryPickThenTheMachineOnScreenThenTrust() {
        assertEquals(HostPick.Now.WAIT, HostPick.now(true, true, false));
        assertEquals("another, trusted machine waits too", HostPick.Now.WAIT, HostPick.now(true, false, true));
        assertEquals(HostPick.Now.HERE, HostPick.now(false, true, false));
        assertEquals(HostPick.Now.HERE, HostPick.now(false, true, true));
        assertEquals(HostPick.Now.TRUST_FIRST, HostPick.now(false, false, false));
        assertEquals(HostPick.Now.GO, HostPick.now(false, false, true));
    }

    @Test public void aFailedSwitchShowsTheCacheOnlyWhenTheMachineWasUnreachable() {
        Exception refused = new HostLanding.Refused("t1", "it ended");
        Exception down = new IllegalStateException("connection refused");
        assertEquals("the screen is gone", HostPick.Failed.DROPPED, HostPick.failed(true, false, down));
        assertEquals("another pick came since", HostPick.Failed.DROPPED, HostPick.failed(false, true, refused));
        assertEquals(HostPick.Failed.REFUSED, HostPick.failed(false, false, refused));
        assertEquals(HostPick.Failed.OFFLINE, HostPick.failed(false, false, down));
        assertEquals("a missing native library", HostPick.Failed.OFFLINE, HostPick.failed(false, false, new UnsatisfiedLinkError("x")));
    }

    // Source-text pin: docs/source-pins.md, "remote". Wiring, needs a device test.
    @Test public void everySwitchsEndRunsTheWaitingPickAndPinsOpenFromAnyState() throws IOException {
        String gta = SourceText.terminal();
        int start = gta.indexOf("    void switchHost(SavedRemoteHost host, String pane, boolean picked) {");
        String head = gta.substring(start, gta.indexOf("        switchingHost = true;", start));
        // What a pick does is HostPick.now's (tested above); a waiting one is kept, not dropped. The
        // machine switched from forgets its pending shell before the network is asked (it may throw).
        assertTrue(head.contains("        HostPick.Now now = HostPick.now(switchingHost, host.id.equals(currentHostId), "
                + "!host.expectedFingerprint.isEmpty());\n"
                + "        if (now == HostPick.Now.WAIT) {\n"
                + "            // Not dropped (factory audit, PR 6): the latest pick runs once this switch settles.\n"
                + "            hostPicks.keep(new HostPick(host.id, pane, picked, null));\n"
                + "            note(HostPick.note(hostName(switchingTo), host.name));\n"
                + "            return;\n"
                + "        }\n"
                + "        if (now == HostPick.Now.HERE) return;\n"
                + "        pendingShell.clear();\n"
                + "        if (now == HostPick.Now.TRUST_FIRST) {\n"
                + "            note(\"Trust \" + host.name + \" from Remote hosts first\");\n"
                + "            return;\n"
                + "        }\n"
                + "        if (machine != null && machine.status().offline()) {\n"
                + "            // No network at all: no attempt to wait on, show it from the cache.\n"
                + "            switchHostOffline(host, pane, picked);\n"
                + "            return;\n"
                + "        }\n"));
        // Every end of a switch runs the waiting pick (audit A3): a stale landing, adoptHost, and
        // every failure, which runs it in a finally so no arm HostPick.failed sorts it into skips it.
        String failed = SourceText.code(SourceText.section(gta, "runOnUiThread(() -> {\n                    switchingHost = false;",
                "                });"));
        assertEquals("runOnUiThread(() -> {\n"
                + "                    switchingHost = false;\n"
                + "                    switchingTo = null;\n"
                + "                    try {\n"
                + "                        switch (HostPick.failed(destroyed || !hostResumed, hostEpoch.stale(epoch), failure)) {",
                failed.substring(0, failed.indexOf(" {", failed.indexOf("switch (")) + 2).replaceAll("\n\\s*\n", "\n"));
        assertTrue(failed.trim().endsWith("} finally {\n                        runWaitingPick();\n                    }"));
        assertEquals(3, count(gta, "runWaitingPick();"));
        String pin = gta.substring(gta.indexOf("    void openPin(Pins.Pin pin)"), gta.indexOf("    volatile Pins.Pin pinAwaitingHello;"));
        assertTrue(pin.contains("hostPicks.keep(new HostPick(pin.profile, pin.key.address, true, pin));"));
        assertTrue(pin.contains("pinAwaitingHello = pin;"));
        assertTrue(gta.contains("Pins.Pin waiting = rail.pinAwaitingHello;"));
        // Pins follow names in the poll, beside observe, not in the rail's render.
        String render = gta.substring(gta.indexOf("private void addHostRows("), gta.indexOf("private void addHostRows(") + 4000);
        assertFalse(render.contains(".relabel("));
        int observe = gta.indexOf("Pins.shared(this).observe(current.machine, current.panes);");
        assertTrue(gta.indexOf("Pins.shared(this).relabel(current.machine, names);", observe) - observe < 600);
    }

    private static int count(String s, String what) {
        int n = 0;
        for (int at = s.indexOf(what); at >= 0; at = s.indexOf(what, at + 1)) n++;
        return n;
    }
}
