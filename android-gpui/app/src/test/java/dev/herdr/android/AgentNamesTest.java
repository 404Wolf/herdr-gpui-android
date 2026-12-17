package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.junit.Test;

/**
 * factory-jmc. Wolf: "i never need to see t3xz or the code since i do not use
 * that", and "the dot is enough for state no need for working or done".
 */
public final class AgentNamesTest {
    private static FleetTree.Member agent(String id, String name, String task, String helper, String title) {
        FleetTree.Member m = new FleetTree.Member();
        m.id = id;
        m.name = name;
        m.task = task;
        m.helper = helper;
        m.title = title;
        m.kind = "claude";
        return m;
    }

    @Test public void aDeaconIsCalledDeaconNotItsConversationsTitle() {
        // macro's deacon t1b6 (11-22): no hc name, role=deacon, Codex's title "Restart stuck Herdr agents | deacon".
        FleetTree.Member m = agent("t1b6", "", "", "", "Restart stuck Herdr agents | deacon");
        m.role = "deacon";
        assertEquals("deacon", AgentNames.of(m));
        m.name = "server-deacon";
        assertEquals("its own hc name still wins", "server-deacon", AgentNames.of(m));
        FleetTree.Member worker = agent("t3x9", "", "", "", "Restart stuck Herdr agents");
        assertEquals("a worker without a name still falls back to its title", "Restart stuck Herdr agents", AgentNames.of(worker));
    }

    @Test public void aRowIsItsShortNameNeverItsId() {
        assertEquals("phone-rail", AgentNames.of(agent("t3qx", "phone-rail", "phone-rail", "", "Phone-rail lane B")));
        // No name: the task label, as written.
        assertEquals("usage-view", AgentNames.of(agent("t3qx", "", "usage-view", "", "")));
        // A task that is a bead id names the bead, not the agent: the title is next.
        assertEquals("Fix the totals", AgentNames.of(agent("t3qx", "", "factory-setup.21", "", "Fix the totals")));
        // Nothing but ids: never the id, an honest "no task label" (drawn dim).
        assertEquals(AgentNames.UNNAMED, AgentNames.of(agent("t3qx", "t3qx", "", "", "t3qx")));
        assertEquals(AgentNames.UNNAMED, AgentNames.of(agent("server/t1z", "server/t1z", "", "", "")));
        assertTrue(AgentNames.unnamed(agent("t5", "", "", "", "")));
    }

    @Test public void aHelperShowsItsOwnPurposeNotItsWorkersTitle() {
        assertEquals("design-review: right-panel",
                AgentNames.of(agent("t4a", "phone-rail-review", "right-panel", "design-review", "Phone-rail lane B")));
        // Without a usable task, its role alone; still never the worker's title or an id.
        assertEquals("audit", AgentNames.of(agent("t4a", "", "factory-setup.2", "audit", "Phone-rail lane B")));
    }

    @Test public void aHarnessNameIsTheProgramNotTheAgent() {
        // Antigravity (agy) as a recognized harness: its default names never name a row.
        assertEquals(AgentNames.UNNAMED, AgentNames.of(agent("t9", "agy", "", "", "Antigravity")));
        assertEquals(AgentNames.UNNAMED, AgentNames.of(agent("t9", "gemini", "", "", "Gemini CLI")));
        assertEquals(AgentNames.UNNAMED, AgentNames.of(agent("t9", "", "", "", "Claude Code")));
        assertEquals("phone-rail", AgentNames.of(agent("t9", "phone-rail", "", "", "Antigravity")));
        assertEquals("fix the agy launcher", AgentNames.of(agent("t9", "agy", "fix the agy launcher", "", "")));
        assertTrue(FleetTree.genericName("antigravity") && FleetTree.genericName("agy"));
    }

    @Test public void aliasesAndBeadIdsAreRecognised() {
        for (String alias : new String[] {"t3xz", "T1B6", "server/t1z", "ab12", "x", ""}) assertTrue(alias, AgentNames.alias(alias));
        for (String name : new String[] {"phone-rail", "factory-pm", "Phone-rail lane B", "deacon"}) assertFalse(name, AgentNames.alias(name));
        assertTrue(AgentNames.beadId("factory-setup.21"));
        assertTrue(AgentNames.beadId("bd-a1b2.3.1"));
        assertFalse(AgentNames.beadId("phone-rail"));
    }

    @Test public void twoAgentsWithTheSameNameAreToldApartByFolderElseOrder() {
        FleetTree.Member a = agent("t1", "worker", "", "", ""), b = agent("t2", "worker", "", "", "");
        a.cwd = "/w/factory-phone-rail";
        b.cwd = "/w/factory-phone-usage";
        AgentNames.disambiguate(Arrays.asList(a, b));
        assertEquals("worker · factory-phone-rail", FleetPanes.displayTitle(a));
        assertEquals("worker · factory-phone-usage", FleetPanes.displayTitle(b));
        b.cwd = "/x/factory-phone-rail";
        AgentNames.disambiguate(Arrays.asList(a, b));
        assertEquals("worker", FleetPanes.displayTitle(a));
        assertEquals("worker · 2", FleetPanes.displayTitle(b));
        FleetTree.Member alone = agent("t3", "solo-agent", "", "", "");
        AgentNames.disambiguate(Arrays.asList(alone));
        assertEquals("solo-agent", FleetPanes.displayTitle(alone));
    }

    @Test public void theStateIsSaidToAScreenReaderNotDrawnAsWords() {
        assertEquals("needs you", AgentNames.stateWords("blocked", ""));
        assertEquals("needs you", AgentNames.stateWords("idle", "question"));
        assertEquals("working", AgentNames.stateWords("working", ""));
        assertEquals("state unknown", AgentNames.stateWords("", ""));
        assertEquals("state unknown", AgentNames.stateWords("unknown", ""));
        assertEquals("state unknown", AgentNames.stateWords(null, ""));
    }

    @Test public void membersCarryTheirNameTaskAndHelperFromTheView() throws Exception {
        JSONArray panes = new JSONArray("[{\"id\":\"t3qx\",\"title\":\"Phone-rail lane B\",\"name\":\"phone-rail\",\"task\":\"phone-rail\","
                + "\"kind\":\"claude\",\"workspace_id\":\"s1\",\"tab_id\":\"a\"},"
                + "{\"id\":\"t4\",\"labels\":{\"helper\":\"review\",\"task\":\"usage-view\"},\"kind\":\"claude\",\"workspace_id\":\"s1\",\"tab_id\":\"b\"},"
                + "{\"id\":\"t5\",\"name\":null,\"kind\":\"claude\",\"workspace_id\":\"s1\",\"tab_id\":\"c\"}]");
        List<FleetTree.Member> m = FleetPanes.members(null, null, panes, FleetTree.Member::new);
        assertEquals("phone-rail", FleetPanes.displayTitle(m.get(0)));
        assertEquals("review: usage-view", FleetPanes.displayTitle(m.get(1)));
        assertEquals(AgentNames.UNNAMED, FleetPanes.displayTitle(m.get(2)));
    }

    @Test public void theCrumbNamesTheAgentOnScreenAsItsRowDoesNeverItsId() {
        FleetTree.Member named = agent("t19", "phone-rail", "", "", "Phone-rail lane B");
        named.role = "pm";
        FleetTree.Member bare = agent("t20", "", "", "", "t20");
        List<FleetTree.Member> members = Arrays.asList(named, bare);
        assertEquals(FleetPanes.displayTitle(named), AgentNames.crumbTitle("✳ Claude Code", members, "t19"));
        assertEquals("phone-rail", AgentNames.crumbTitle("✳ Claude Code", members, "t19"));
        // Without a name of its own (nothing but its id) or a row at all, the pane's own title.
        assertEquals("✳ Claude Code", AgentNames.crumbTitle("✳ Claude Code", members, "t20"));
        assertEquals("vim", AgentNames.crumbTitle("vim", members, "t21"));
        assertEquals("vim", AgentNames.crumbTitle("vim", java.util.Collections.<FleetTree.Member>emptyList(), "t19"));
        // Two agents of one name: the crumb tells them apart as their rows do, by folder; the one
        // on screen found wherever it is in the list.
        FleetTree.Member a = agent("t1", "worker", "", "", ""), b = agent("t2", "worker", "", "", "");
        a.cwd = "/w/factory-phone-rail";
        b.cwd = "/w/factory-phone-usage";
        AgentNames.disambiguate(Arrays.asList(a, b));
        assertEquals("worker · factory-phone-usage", AgentNames.crumbTitle("✳ Claude Code", Arrays.asList(bare, a, b), "t2"));
        assertEquals("worker · factory-phone-rail", AgentNames.crumbTitle("✳ Claude Code", Arrays.asList(bare, b, a), "t1"));
    }

    @Test public void aRowsMarkIsOnlyTheFoldedNeedAndItsStateIsSaidInWords() {
        // The dot is the state: no word beside it, only a "!" for blocked work folded under the row.
        assertEquals("", AgentNames.rowMark(false));
        assertEquals("!", AgentNames.rowMark(true));
        assertEquals("Focus pane factory, working", AgentNames.rowDescription("factory", "", "working", false, false));
        assertEquals("Focus pane factory, needs you", AgentNames.rowDescription("factory", "", "question", false, false));
        assertEquals("Focus pane factory, needs you", AgentNames.rowDescription("factory", "", "blocked", false, false));
        assertEquals("Focus pane factory, state unknown", AgentNames.rowDescription("factory", "", "", false, false));
        assertEquals("Focus pane factory, 2 workers, idle, something under it needs you, long press for more",
                AgentNames.rowDescription("factory", "2 workers", "idle", true, true));
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void noIdIsDrawnInTheRailOrHome() {
        String rail = SourceText.terminal(), home = SourceText.of("HomeActivity");
        // Old spellings that drew an id or a role badge: none comes back.
        assertFalse(rail.contains("\"Copy terminal id\""));
        assertFalse(home.contains("\"Copy terminal id\""));
        assertFalse(rail.contains("chromeTitle(FleetPanes.displayTitle(m), m.id)"));
        assertFalse(rail.contains("pm.pm.id + "));
        assertFalse(rail.contains("String sub = deacon.id"));
        assertFalse(home.contains("\"Deacon \" + deacon.id"));
        assertFalse(home.contains("second.add(agent.id)"));
        assertFalse(rail.contains("\" (\" + w.terminal + \" only)\""));
        assertFalse(rail.contains("FleetTree.roleBadge("));
        // The crumb's and a row's words are AgentNames' (tested above); the views take them.
        String crumb = SourceText.body(SourceText.of("GpuiTerminalActivity"), "updateCrumb");
        assertTrue(crumb.contains("        title = AgentNames.crumbTitle(title, rail.railMembers, current.paneId);\n"
                + "        String named = "));
        // The crumb draws that title (no id in its place).
        assertTrue(crumb.contains("        if (!title.isEmpty()) parts.add(RailTree.withoutSpace(title, spaceLabel));\n"));
        assertEquals("host, repo, space and title, nothing else", 4, crumb.split("parts\\.add\\(", -1).length - 1);
        String row = SourceText.body(SourceText.of("RailController"), "updateRailPaneRow");
        assertTrue(row.contains("String state = AgentNames.rowMark(bubbled);\n"
                + "        if (!state.contentEquals(holder.state.getText())) holder.state.setText(state);"));
        assertTrue(row.contains("String described = AgentNames.rowDescription(title, sub, status, bubbled, holder.foldKey != null);\n"
                + "        if (!described.contentEquals("));
        assertTrue(row.contains("holder.row.setContentDescription(described);"));
    }
}
