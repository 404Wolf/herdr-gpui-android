package dev.herdr.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import org.junit.Test;

/** Audit A1: opening a connection never runs on the thread that pumps the terminal on screen. */
public final class ConnectorSplitTest {
    // Source-text pin: docs/source-pins.md, "remote". Wiring, needs a device test.
    @Test public void switchesRunOnTheConnectorReconnectsOnTheirDialsPumpsOnTheWorker() throws Exception {
        String gta = SourceText.terminal();
        String switching = SourceText.section(gta, "    void switchHost(SavedRemoteHost host, String pane, boolean picked) {",
                "private HostLanding switchLanding(");
        assertTrue(switching.contains("connector.execute(() -> {"));
        assertFalse("a switch never waits on the pump's thread", switching.contains("worker.execute("));
        String reconnect = SourceText.section(gta, "publishCurrent(\"Reconnecting…\");", ".listed(DIAL_MS);");
        assertTrue("a reconnect's attempts dial on their own threads", reconnect.contains("dials.dial(attempt, () -> {"));
        assertTrue(gta.contains("next.poll = worker.scheduleWithFixedDelay(() -> pump(next), 0, COMMAND_POLL_MS, TimeUnit.MILLISECONDS);"));
        assertTrue("all stop with the activity",
                gta.contains("worker.shutdownNow();\n        connector.shutdownNow();\n        dials.shutdown();"));
    }

    // Source-text pin: docs/source-pins.md, "remote". Wiring, needs a device test.
    @Test public void aSwitchsWaitsAreBoundedTogether() throws Exception {
        String wait = SourceText.section(SourceText.terminal(), "    void switchHost(SavedRemoteHost host, String pane, boolean picked) {",
                "private HostLanding switchLanding(");
        assertTrue("the activity only adapts HostLanding", wait.contains("landing.await(host.id, forcedPane, true, MACHINE_SWITCH_READY_MS);"));
        assertTrue(HostLanding.LANDING_MS <= 30_000);
    }
}
