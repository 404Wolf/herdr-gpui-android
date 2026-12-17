package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.junit.Test;

/** A cached rail row opens its terminal only if the machine still has that very one (factory audit, PR 7). */
public final class RailArrivalTest {
    @Test public void theSameTerminalOpensAReusedIdNever() throws Exception {
        JSONArray cached = new JSONArray("[{\"id\":\"t5\",\"created_ms\":1000,\"name\":\"phone-rail\"}]");
        RailArrival arrival = new RailArrival("server", "t5", RailArrival.createdOf(cached, "t5"), "phone-rail");
        assertEquals(1000, arrival.createdMs);
        assertEquals(RailArrival.Verdict.GO, arrival.check(new JSONArray("[{\"id\":\"t5\",\"created_ms\":1000}]")));
        // A restarted core gave t5 to another terminal: never opened.
        assertEquals(RailArrival.Verdict.ENDED, arrival.check(new JSONArray("[{\"id\":\"t5\",\"created_ms\":2000}]")));
        assertEquals(RailArrival.Verdict.NOT_LISTED, arrival.check(new JSONArray("[]")));
        assertEquals("phone-rail isn't on server any more", arrival.refusal("server"));
        // A cache without creation times can only check the id.
        RailArrival bare = new RailArrival("server", "t5", 0, "");
        assertEquals(RailArrival.Verdict.GO, bare.check(new JSONArray("[{\"id\":\"t5\",\"created_ms\":2000}]")));
        assertEquals("That terminal isn't on that computer any more", bare.refusal(""));
    }

    private static final JSONArray CACHED = cached();

    private static JSONArray cached() {
        try {
            return new JSONArray("[{\"id\":\"t5\",\"created_ms\":1000,\"name\":\"phone-rail\"}]");
        } catch (org.json.JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String neverRead(JSONArray panes) {
        throw new AssertionError("a live row reads no cache");
    }

    @Test public void aLiveRowOpensItsTerminalDirectlyAndLeavesNothingWaiting() {
        RailArrival.Waiting waiting = new RailArrival.Waiting();
        assertEquals("t5", waiting.tap("server", "t5", true, () -> { throw new AssertionError("no cache"); },
                RailArrivalTest::neverRead));
        assertNull(waiting.arrived("server"));
        assertEquals("a tap naming no terminal just switches", "", waiting.tap("server", "", false,
                () -> CACHED, RailArrivalTest::neverRead));
        assertNull(waiting.tap("server", null, false, () -> CACHED, RailArrivalTest::neverRead));
        assertNull(waiting.arrived("server"));
    }

    @Test public void aCachedRowSwitchesWithoutItsIdAndIsCheckedOnceOnArrival() throws Exception {
        RailArrival.Waiting waiting = new RailArrival.Waiting();
        List<JSONArray> named = new ArrayList<>();
        assertNull("the cached id is never forced on the switch", waiting.tap("server", "t5", false, () -> CACHED,
                panes -> {
                    named.add(panes);
                    return "phone-rail";
                }));
        assertEquals(List.of(CACHED), named);
        assertNull("another machine's list is not the answer", waiting.arrived("laptop"));
        assertNull(waiting.arrived(null));
        RailArrival arrival = waiting.arrived("server");
        assertEquals("t5", arrival.paneId);
        assertEquals(1000, arrival.createdMs);
        assertEquals(RailArrival.Verdict.ENDED, arrival.check(new JSONArray("[{\"id\":\"t5\",\"created_ms\":2000}]")));
        assertEquals("phone-rail isn't on server any more", arrival.refusal("server"));
        assertNull("checked once", waiting.arrived("server"));
    }

    @Test public void aNewerCachedTapReplacesTheOneWaiting() {
        RailArrival.Waiting waiting = new RailArrival.Waiting();
        waiting.tap("server", "t5", false, () -> CACHED, panes -> "phone-rail");
        waiting.tap("laptop", "t9", false, () -> null, panes -> "");
        assertNull(waiting.arrived("server"));
        RailArrival arrival = waiting.arrived("laptop");
        assertEquals("t9", arrival.paneId);
        assertEquals("no cache said when it was made: only its id is checked", 0, arrival.createdMs);
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void theRailsSwitchesGoThroughTheWaitingTap() {
        String rail = SourceText.of("RailController");
        assertTrue(rail.contains("a.switchHost(host, railArrivals.tap(host.id, paneId, mirrored, () -> {"));
        assertTrue(SourceText.of("GpuiTerminalActivity").contains("rail.checkRailArrival(current);"));
        assertTrue(rail.contains("else switchToRailPane(host, paneId);"));
        assertFalse(rail.contains("() -> switchHost(holder.host, holder.paneId)"));
    }
}
