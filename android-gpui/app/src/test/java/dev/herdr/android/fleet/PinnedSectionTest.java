package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

/** The rail's Pinned section and the pin button (factory-9zz.2, P3), without a window. */
public final class PinnedSectionTest {
    private static final ZoneId UTC = ZoneId.of("UTC");
    private static final MachineKey DESK = MachineKey.of("core-desk", "SHA256:desk");
    private static final MachineKey LAPTOP = MachineKey.of("core-lap", "SHA256:lap");
    /** 2026-11-22 14:02 UTC. */
    private static final long AT = 1795356120000L;

    private static Pins.Pin pin(MachineKey m, String address, String label, String machine, Pins.Seen seen,
            String status, String incarnation, String seenIncarnation) {
        return new Pins.Pin(Pins.Key.of(m, address, 1000L), incarnation, seenIncarnation, "p-" + machine, "s", label,
                machine, seen, status, AT, AT);
    }

    private static Pins.Context onDesk(boolean live, boolean reconnecting) {
        Pins.Context now = new Pins.Context();
        now.onScreen = DESK;
        now.screenLive = live;
        now.reconnecting = reconnecting;
        return now;
    }

    @Test public void aLivePinIsItsDotAndNameOthersSayTheirStateAndTheMachineIsAlwaysTagged() {
        Pins.Pin here = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.LISTED, "working", "claude", "claude");
        Pins.Pin there = pin(LAPTOP, "t9", "billing-pm", "wolf-laptop-2026", Pins.Seen.LISTED, "idle", null, null);
        Pins.Pin ended = pin(DESK, "t4", "old-worker", "desktop", Pins.Seen.GONE, "", null, null);
        FleetTree.Member live = new FleetTree.Member();
        live.id = "t3qx";
        live.name = "phone-rail";
        live.status = "working";
        Map<String, FleetTree.Member> onScreen = new HashMap<>();
        onScreen.put("t3qx", live);
        List<PinnedSection.Row> rows = PinnedSection.rows(Arrays.asList(here, there, ended), onDesk(true, false),
                onScreen, here.key, UTC);
        assertEquals("phone-rail", rows.get(0).name);
        assertEquals("", rows.get(0).words);
        assertTrue(rows.get(0).live && rows.get(0).selected);
        assertEquals("desktop", rows.get(0).machine);
        assertEquals("phone-rail on desktop, working", rows.get(0).described());
        // Another machine, not mirrored: offline, with when it was last seen; the tag is compact.
        assertEquals("billing-pm", rows.get(1).name);
        assertEquals("offline · 14:02", rows.get(1).words);
        assertEquals("wolf-laptop…", rows.get(1).machine);
        assertEquals("ended", rows.get(2).words);
    }

    @Test public void reconnectingUnavailableAndRestartedAreSaid() {
        Pins.Pin here = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.LISTED, "idle", "claude", "codex");
        List<PinnedSection.Row> rows = PinnedSection.rows(Collections.singletonList(here), onDesk(false, true),
                Collections.emptyMap(), null, UTC);
        assertEquals("reconnecting · restarted", rows.get(0).words);
        Pins.Context gone = onDesk(true, false);
        gone.unresolved = Collections.singleton(here.key);
        assertEquals("unavailable · restarted",
                PinnedSection.rows(Collections.singletonList(here), gone, Collections.emptyMap(), null, UTC).get(0).words);
        Pins.Context live = onDesk(true, false);
        assertEquals("restarted",
                PinnedSection.rows(Collections.singletonList(here), live, Collections.emptyMap(), null, UTC).get(0).words);
    }

    @Test public void aPinIsNeverNamedByAnId() {
        Pins.Pin bare = pin(LAPTOP, "t9", "t9", "laptop", Pins.Seen.LISTED, "", null, null);
        PinnedSection.Row row = PinnedSection.rows(Collections.singletonList(bare), onDesk(true, false),
                Collections.emptyMap(), null, UTC).get(0);
        assertEquals(AgentNames.UNNAMED, row.name);
        assertTrue(row.unnamed);
        assertEquals("?", PinnedSection.machineTag(""));
        assertEquals("laptop", PinnedSection.machineTag(" laptop "));
    }

    @Test public void theSectionRedrawsOnlyWhenWhatItShowsChanges() {
        Pins.Pin here = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.LISTED, "idle", null, null);
        String a = PinnedSection.signature(PinnedSection.rows(Collections.singletonList(here), onDesk(true, false),
                Collections.emptyMap(), null, UTC));
        String b = PinnedSection.signature(PinnedSection.rows(Collections.singletonList(here), onDesk(true, false),
                Collections.emptyMap(), null, UTC));
        assertEquals(a, b);
        String c = PinnedSection.signature(PinnedSection.rows(Collections.singletonList(here), onDesk(false, false),
                Collections.emptyMap(), null, UTC));
        assertFalse(a.equals(c));
    }

    @Test public void theButtonSaysWhatATapDoesOrWhyItCant() throws Exception {
        assertEquals("Pin phone-rail on desktop", PinButton.described(false, "phone-rail", "desktop", null));
        assertEquals("Unpin phone-rail on desktop", PinButton.described(true, "phone-rail", "desktop", null));
        assertEquals("Can't pin yet: this machine isn't confirmed yet",
                PinButton.described(false, "x", "y", "this machine isn't confirmed yet"));
        JSONObject pane = new JSONObject().put("id", "t3qx").put("created_ms", 1000L);
        assertNull(PinsRail.cant(true, DESK, pane));
        assertEquals("pins are loading", PinsRail.cant(false, DESK, pane));
        assertEquals("this machine isn't confirmed yet", PinsRail.cant(true, null, pane));
        assertEquals("this terminal's start time isn't known", PinsRail.cant(true, DESK, new JSONObject().put("id", "t3qx")));
        assertEquals("it runs on another machine",
                PinsRail.cant(true, DESK, new JSONObject().put("id", "laptop/t1").put("created_ms", 5L)));
        assertEquals(Pins.Key.of(DESK, "t3qx", 1000L), PinsRail.keyOf(DESK, pane));
        assertTrue(PinButton.TARGET_DP >= 48);
        assertEquals(FleetTree.LEAD_ROW_DP, PinnedSection.ROW_DP);
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void thePinIsWhiteAndSitsAtTheWholeScreensRightWhenThePanelIsDocked() throws Exception {
        // Wolf: white, not grey, pinned or not; the outline/filled glyph tells them apart.
        assertEquals(0xFFFFFFFF, PinButton.tint(0xFFFFFFFF));
        String gta = SourceText.terminal();
        assertTrue(gta.contains("placeTopRight(layout.shown && !layout.overlay);"));
        assertTrue(gta.contains("android.view.ViewGroup to = docked ? workPanel.trailing() : tabRow;"));
        for (String glyph : new String[] {"ic_pin_outline", "ic_pin_filled"}) {
            String xml = SourceText.file("../../android/app/src/main/res/drawable/" + glyph + ".xml");
            assertTrue(glyph, xml.contains("android:width=\"20dp\"") && xml.contains("android:height=\"20dp\""));
        }
    }

    @Test public void thePinNamesTheAgentFromTheListBeforeTheRailWasEverDrawn() throws Exception {
        org.json.JSONArray panes = new org.json.JSONArray("[{\"id\":\"t3qx\",\"name\":\"lobby-shell\",\"kind\":\"claude\","
                + "\"created_ms\":1000,\"workspace_id\":\"s1\",\"tab_id\":\"a\"}]");
        java.util.List<FleetTree.Member> none = Collections.emptyList();
        assertEquals("lobby-shell", PinsRail.nameIn(none, panes, "t3qx"));
        assertEquals(AgentNames.UNNAMED, PinsRail.nameIn(none, new org.json.JSONArray(), "t3qx"));
    }

    @Test public void aRefusedOpenSaysWhy() {
        Pins.Pin p = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.GONE, "", null, null);
        assertTrue(PinsRail.refusal(Pins.Verify.ENDED, p).startsWith("phone-rail has ended"));
        assertTrue(PinsRail.refusal(Pins.Verify.NOT_LISTED_YET, p).contains("isn't listed yet"));
        assertTrue(PinsRail.refusal(Pins.Verify.WRONG_MACHINE, p).contains("not the machine on screen"));
        // A pin whose terminal address now names another terminal (another creation time) is ended, never opened.
        org.json.JSONArray panes = new org.json.JSONArray().put(new org.json.JSONObject(
                java.util.Map.of("id", "t3qx", "created_ms", 2000L)));
        assertEquals(Pins.Verify.ENDED, Pins.verify(p.key, "core-desk", "SHA256:desk", panes));
    }

    /** Which way opening {@code pin} goes, and with which verdict: "HERE GO", "AFTER_SWITCH", ... */
    private static String open(Pins.Pin pin, MachineKey machine, boolean live, String profile, boolean switching,
            Pins.Verify verdict, int[] asked) {
        PinsRail.Opening o = PinsRail.opening(pin, machine, live, profile, switching, () -> {
            asked[0]++;
            return verdict;
        });
        return o.way + (o.verdict == null ? "" : " " + o.verdict);
    }

    @Test public void aPinOpensOnlyAsTheVeryTerminalOnTheMachineOnScreenElseOnItsOwn() {
        Pins.Pin listed = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.LISTED, "", null, null);
        Pins.Pin gone = pin(DESK, "t3qx", "phone-rail", "desktop", Pins.Seen.GONE, "", null, null);
        int[] asked = {0};
        // On the machine on screen: verified against the list now, and only then opened; switching
        // or not, live or not, that machine decides.
        assertEquals("HERE GO", open(listed, DESK, true, "p-desktop", false, Pins.Verify.GO, asked));
        assertEquals("HERE GO", open(listed, DESK, false, "elsewhere", true, Pins.Verify.GO, asked));
        assertEquals(2, asked[0]);
        for (Pins.Verify v : new Pins.Verify[] {Pins.Verify.ENDED, Pins.Verify.NOT_LISTED_YET, Pins.Verify.WRONG_MACHINE}) {
            assertEquals("REFUSED " + v, open(listed, DESK, true, "p-desktop", false, v, asked));
        }
        // An ended pin is refused without asking.
        asked[0] = 0;
        assertEquals("REFUSED ENDED", open(gone, DESK, true, "p-desktop", false, Pins.Verify.GO, asked));
        // Another machine's, during a switch: kept until it settles.
        assertEquals("AFTER_SWITCH", open(listed, LAPTOP, true, "p-desktop", true, Pins.Verify.GO, asked));
        assertEquals("AFTER_SWITCH", open(listed, null, true, "p-desktop", true, Pins.Verify.GO, asked));
        // Its own profile on screen, open, its machine not said yet: when it says.
        assertEquals("AFTER_HELLO", open(listed, null, true, "p-desktop", false, Pins.Verify.GO, asked));
        // Closed, another profile, no connection, another machine: to the machine it is on.
        assertEquals("ELSEWHERE", open(listed, null, false, "p-desktop", false, Pins.Verify.GO, asked));
        assertEquals("ELSEWHERE", open(listed, null, true, "p-laptop", false, Pins.Verify.GO, asked));
        assertEquals("ELSEWHERE", open(listed, null, true, null, false, Pins.Verify.GO, asked));
        assertEquals("ELSEWHERE", open(listed, LAPTOP, true, "p-desktop", false, Pins.Verify.GO, asked));
        assertEquals("only the machine on screen's list is asked", 0, asked[0]);
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void theActivityWiresTheButtonTheSectionTheObserveAndTheOpen() throws IOException {
        String rail = SourceText.terminal();
        assertTrue(rail.contains("tabRow.addView(rail.pinsRail.button().view()"));
        assertTrue(rail.contains("rail.pinsRail.button().extendTouch(crumb, tabMenu);"));
        // Right under the machine chooser, the first host's row (Wolf, 9zz.10).
        assertTrue(rail.contains("RailHostRow first = hosts.isEmpty() ? null : railHostRows.get(\"host:\" + hosts.get(0).id);"));
        assertTrue(rail.contains("order.add(at + 1, pinsRail.section(savedIds));"));
        // Observed only from the proven list of the connection on screen, where seenLists is kept.
        int seen = rail.indexOf("seenLists.put(current.hostId");
        assertTrue(seen > 0 && rail.indexOf("Pins.shared(this).observe(current.machine, current.panes)", seen) - seen < 300);
        // Only a proven list (the poll's selected: ready, pane and boot known) updates pins.
        assertTrue(rail.contains("if (selected && current.ownList && rail.pinsRail != null && current.machine != null) {"));
        assertTrue(rail.contains("Pins.shared(this).relabel(current.machine, names);\n                            rail.checkPinArrival(current);"));
        // Opening asks PinsRail.opening (tested above) with what is on screen, and does what it says.
        assertTrue(SourceText.body(rail, "openPin").startsWith("{\n        Connection now;\n"
                + "        synchronized (a.stateLock) { now = a.connection; }\n"
                + "        PinsRail.Opening opening = PinsRail.opening(pin, now == null ? null : now.machine,\n"
                + "                now != null && !now.isClosed(), a.currentHostId, a.switchingHost,\n"
                + "                () -> Pins.verify(pin.key, now.remoteBoot, now.fingerprint, now.panes));\n"
                + "        switch (opening.way) {\n"
                + "            case HERE:\n"
                + "                a.focusRemotePane(now, pin.key.address);\n"
                + "                Pins.shared(a).opened(pin.key);\n"
                + "                return;\n"
                + "            case REFUSED:\n"
                + "                a.note(PinsRail.refusal(opening.verdict, pin));\n"
                + "                return;\n"
                + "            case AFTER_SWITCH:\n"
                + "                a.hostPicks.keep(new HostPick(pin.profile, pin.key.address, true, pin));\n"
                + "                a.note(HostPick.note(a.hostName(a.switchingTo), pin.machineName));\n"
                + "                return;\n"
                + "            case AFTER_HELLO:\n"
                + "                pinAwaitingHello = pin;\n"
                + "                a.note(\"Waiting for \" + pin.machineName + \" to answer\u2026\");\n"
                + "                return;\n"
                + "            case ELSEWHERE:\n"
                + "            default:\n"
                + "                break;\n"
                + "        }\n"
                + "        SavedRemoteHost host = pinHost(pin);\n"));
    }
}
