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
        java.util.function.BooleanSupplier never = () -> { throw new AssertionError("offline asked too soon"); };
        assertEquals(HostPick.Now.WAIT, HostPick.now(true, true, false, never));
        assertEquals(HostPick.Now.HERE, HostPick.now(false, true, false, never));
        assertEquals(HostPick.Now.TRUST_FIRST, HostPick.now(false, false, false, never));
        assertEquals(HostPick.Now.OFFLINE, HostPick.now(false, false, true, () -> true));
        assertEquals(HostPick.Now.CONNECT, HostPick.now(false, false, true, () -> false));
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
        String head = gta.substring(start, gta.indexOf("pendingShell.clear();", start));
        // What a pick does is HostPick.now's (tested above); a waiting one is kept, not dropped.
        assertTrue(head.contains("HostPick.Now now = HostPick.now(switchingHost, host.id.equals(currentHostId), "
                + "!host.expectedFingerprint.isEmpty(),\n                () -> monitor != null && monitor.offline());"));
        assertTrue(head.contains("if (now == HostPick.Now.WAIT) {\n"
                + "            // Not dropped (factory audit, PR 6): the latest pick runs once this switch settles.\n"
                + "            hostPicks.keep(new HostPick(host.id, pane, picked, null));"));
        assertTrue(head.contains("if (now == HostPick.Now.HERE) return;"));
        // Every end of a switch runs the waiting pick (audit A3): a stale landing, every failure
        // after HostPick.failed sorts it, and adoptHost.
        String failed = SourceText.section(gta, "switch (HostPick.failed(destroyed || !hostResumed, hostEpoch.stale(epoch), failure)) {",
                "});");
        assertTrue(failed.trim().endsWith("}\n                    runWaitingPick();"));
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
