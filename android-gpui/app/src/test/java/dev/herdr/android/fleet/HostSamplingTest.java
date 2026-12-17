package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

/** The rail's mirrors read only what it shows, at full pace (factory audit, PR 8, Java side). */
public final class HostSamplingTest {
    @Test public void hiddenMachinesAreReadSlowly() {
        // Connected with three machines saved: only the one on screen is on the rail.
        assertTrue(HostSampling.onlyCurrent("server", true, 3));
        assertTrue(HostSampling.shown("server", "server", true, 3));
        assertFalse(HostSampling.shown("laptop", "server", true, 3));
        // Not connected, or one machine: every machine shows.
        assertTrue(HostSampling.shown("laptop", "server", false, 3));
        assertTrue(HostSampling.shown("laptop", null, true, 3));
        assertTrue(HostSampling.shown("server", "server", true, 1));
        assertEquals(3_000, HostSampling.every(true));
        assertEquals(20_000, HostSampling.every(false));
    }

    @Test public void aHiddenMachinesNewListNeverRebuildsTheRail() throws JSONException {
        HostSampling.Reply listed = HostSampling.Reply.read(new JSONObject(
                "{\"panes\":[{\"id\":\"t1\"}],\"workspaces\":[],\"tabs\":[],\"token\":42}"));
        assertEquals(HostSampling.Reply.Kind.LISTED, listed.kind);
        assertEquals(42, listed.revision);
        assertEquals("t1", listed.panes.getJSONObject(0).getString("id"));
        assertTrue(listed.rebuildsRail(true));
        assertFalse("its picker counts it; the rail waits", listed.rebuildsRail(false));
    }

    @Test public void aReplyIsUnchangedClosedEmptyOrANewList() throws JSONException {
        assertEquals(HostSampling.Reply.Kind.UNCHANGED, HostSampling.Reply.read(new JSONObject("{\"unchanged\":true}")).kind);
        assertEquals(HostSampling.Reply.Kind.CLOSED, HostSampling.Reply.read(new JSONObject("{\"state\":\"closed\"}")).kind);
        assertEquals(HostSampling.Reply.Kind.EMPTY, HostSampling.Reply.read(new JSONObject("{\"panes\":[]}")).kind);
        assertEquals(HostSampling.Reply.Kind.EMPTY, HostSampling.Reply.read(new JSONObject("{}")).kind);
        // Older cores say revision, not token.
        assertEquals(7, HostSampling.Reply.read(new JSONObject("{\"panes\":[{\"id\":\"t1\"}],\"revision\":7}")).revision);
        for (String nothingNew : new String[] {"{\"unchanged\":true}", "{\"state\":\"closed\"}", "{}"}) {
            assertFalse(nothingNew, HostSampling.Reply.read(new JSONObject(nothingNew)).rebuildsRail(true));
        }
    }

    @Test public void theNextReadComesAtItsPaceSlightlyEarly() {
        assertEquals(10_000 + HostSampling.SHOWN_MS - 500, HostSampling.nextPoll(10_000, true));
        assertEquals(10_000 + HostSampling.HIDDEN_MS - 500, HostSampling.nextPoll(10_000, false));
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void theRailsSignatureSkipsMachinesItDoesNotShow() {
        assertTrue(SourceText.of("RailController").contains("if (!a.railShows(host.id)) continue;"));
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void thePollUsesTheCadenceAndOnlyAShownListRebuildsTheRail() {
        // The tests above have the cadence and the reply; this is the poll's use of them.
        String poll = SourceText.section(SourceText.terminal(), "boolean shown = railShows(hostId);",
                "} catch (Exception | LinkageError failure) {\n            closeSample(sample);");
        assertTrue(poll.contains("if (now < sample.nextPollAt) return;\n        sample.nextPollAt = HostSampling.nextPoll(now, shown);"));
        String listed = SourceText.section(poll, "case LISTED:", "return;");
        assertTrue(listed.contains("if (reply.rebuildsRail(shown)) {\n"
                + "                        sidebarSignature = \"\";\n"
                + "                        if (!destroyed) runOnUiThread(() -> rail.refreshSidebar(false));\n"
                + "                    }"));
        assertEquals("the rail is invalidated in that guard only", 1, listed.split("sidebarSignature = ", -1).length - 1);
    }
}
