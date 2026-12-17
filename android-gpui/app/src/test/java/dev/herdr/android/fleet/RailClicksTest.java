package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** Tap destinations plus source guards for Android listeners, without starting a window or JNI. */
public final class RailClicksTest {
    private static FleetTree.Member member(String id, String role, String parent, int order) {
        FleetTree.Member m = new FleetTree.Member();
        m.id = id;
        m.role = role;
        m.parent = parent;
        m.project = "app";
        m.space = "app";
        m.spaceName = "app";
        m.spaceIndex = 0;
        m.tabIndex = order;
        m.cwd = "/work/app";
        return m;
    }

    @Test public void aProjectTapOpensItsPmEvenWhenWorkersCameFirstInThePoll() {
        FleetTree.Member worker = member("t2", "worker", "t1", 0);
        FleetTree.Member pm = member("t1", "pm", "", 1);
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(worker, pm), null));
        assertSame(pm, FleetTree.projectTarget(tree.pms.get(0)));
    }

    @Test public void aProjectWithoutAPmOpensItsFirstRootWorkerAndKeepsChildrenReachable() {
        FleetTree.Member root = member("t2", "worker", "t-gone", 1);
        FleetTree.Member child = member("t3", "worker", "t2", 0);
        FleetTree.PmRow row = FleetTree.pmTree(FleetTree.build(Arrays.asList(child, root), null)).pms.get(0);
        assertNull(row.pm);
        assertSame(root, FleetTree.projectTarget(row));
        assertSame(child, row.workers.get(0).children.get(0).member);
        assertEquals(2, FleetTree.flatten(row.workers).size());
    }

    @Test public void anEmptyProjectHasNoInventedTerminal() {
        assertNull(FleetTree.projectTarget(new FleetTree.PmRow(new FleetTree.Project("empty"))));
    }

    @Test public void aNoPmTapSkipsABareShellBeforeItsFirstWorker() {
        FleetTree.Member shell = member("t1", "", "", 0);
        FleetTree.Member worker = member("t2", "worker", "", 1);
        FleetTree.PmRow row = FleetTree.pmTree(FleetTree.build(Arrays.asList(worker, shell), null)).pms.get(0);
        assertNull(row.pm);
        assertSame(shell, row.workers.get(0).member);
        assertSame(worker, FleetTree.projectTarget(row));
    }

    @Test public void aNoPmTapFindsAWorkerBeneathAShellBeforeALaterRootWorker() {
        FleetTree.Member shell = member("t1", "", "", 0);
        FleetTree.Member nested = member("t2", "worker", "t1", 1);
        FleetTree.Member later = member("t3", "worker", "", 2);
        FleetTree.PmRow row = FleetTree.pmTree(FleetTree.build(Arrays.asList(later, nested, shell), null)).pms.get(0);
        assertNull(row.pm);
        assertSame(shell, row.workers.get(0).member);
        assertSame(nested, row.workers.get(0).children.get(0).member);
        assertSame(nested, FleetTree.projectTarget(row));
    }

    @Test public void aShellIsTheFallbackOnlyWhenNoAgentIsLeft() {
        FleetTree.PmRow row = new FleetTree.PmRow(new FleetTree.Project("app"));
        FleetTree.Member shell = member("t1", "", "", 0);
        row.workers.add(new FleetTree.AgentNode(shell));
        assertSame(shell, FleetTree.projectTarget(row));
        FleetTree.Member agent = member("t2", "", "t1", 1);
        agent.status = "working";
        row.workers.get(0).children.add(new FleetTree.AgentNode(agent));
        assertSame(agent, FleetTree.projectTarget(row));
    }

    @Test public void aCatalogRowCountsTheFullListAndSaysWhenItIsIncomplete() {
        FleetTree.Project project = new FleetTree.Project("app");
        project.closed.add(new FleetTree.GitWorktree("/work/wt0", "", false, false));
        assertEquals("1 unopened worktree", FleetTree.unopenedLabel(project));
        for (int i = 1; i < 75; i++) {
            project.closed.add(new FleetTree.GitWorktree("/work/wt" + i, "fix" + i, false, false));
        }
        assertEquals("75 unopened worktrees", FleetTree.unopenedLabel(project));
        assertEquals(30, FleetTree.shownClosed(project, 0));
        assertEquals(60, FleetTree.shownClosed(project, 1));
        assertEquals(75, FleetTree.shownClosed(project, 2));
        project.closedIncomplete = true;
        assertEquals("75 unopened worktrees (incomplete)", FleetTree.unopenedLabel(project));
    }

    @Test public void worktreeTapsUseTheLatestTerminalsAndNeverANeighboringPath() {
        FleetTree.Member neighbor = member("t1", "", "", 0);
        neighbor.cwd = "/work/fix-other";
        FleetTree.Member shell = member("t2", "", "", 1);
        shell.cwd = "/work/fix/src";
        assertNull(FleetTree.memberAt(Collections.singletonList(neighbor), "/work/fix/"));
        assertSame(shell, FleetTree.memberAt(Arrays.asList(neighbor, shell), "/work/fix/"));
        // A terminal that vanished between drawing the catalog and tapping it is never reused.
        assertNull(FleetTree.memberAt(Collections.emptyList(), "/work/fix"));
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void homeAndTheRailWireTheCatalogAndWorktreeToPrimaryTaps() throws IOException {
        String home = SourceText.of("HomeActivity");
        String rail = SourceText.terminal();
        assertTrue(home.contains("FleetTree.projectTarget(pm)"));
        assertTrue(rail.contains("FleetTree.projectTarget(pm)"));
        assertTrue(home.contains("addCatalogRows(group, machine, repo)"));
        assertTrue(rail.contains("railCatalogRows(host, live, current, repo, 1, order, keep)"));
        assertFalse(home.contains("addCatalogRows(row, machine, pm.catalogs)"));
        assertFalse(rail.contains("railCatalogRows(host, live, current, pm.catalogs"));
        assertTrue(home.contains("() -> openWorktree(machine, wt.path)"));
        assertTrue(rail.contains("() -> openRailWorktree(host, current, wt)"));
        assertFalse(home.contains("closedWorktreeActions("));
        assertFalse(rail.contains("railClosedWorktree("));
        // Opening shells uses the endpoint; it never types a cd command into an existing agent.
        assertTrue(home.contains("put(\"op\", \"space.open\").put(\"folder\", path)"));
        assertTrue(rail.contains("put(\"op\", \"space.open\").put(\"folder\", wt.path)"));
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void worktreeOpensAreDeduplicatedAndLateResultsCannotStealAnotherSession() throws IOException {
        String home = SourceText.section(SourceText.of("HomeActivity"), "private void openWorktree(", "private void openTerminal(");
        String rail = SourceText.section(SourceText.terminal(), "private void openRailWorktree(", "private void maybeRailGitLook(");
        assertTrue(home.indexOf("FleetTree.memberAt(") < home.indexOf("machine.opening.add(path)"));
        assertTrue(home.contains("machine.opening.remove(path)"));
        assertTrue(home.contains("completeNavigation(machine, handle, intent"));
        assertTrue(rail.indexOf("FleetTree.memberAt(") < rail.indexOf("railWorktreeOpening.add(key)"));
        assertTrue(rail.contains("railWorktreeOpening.remove(key)"));
        assertTrue(rail.contains("!current.ready"));
        assertTrue(rail.contains("if (a.connection != current) return;"));
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void fleetMachineRowsAndIndependentPressTargetsHaveFeedbackAndActions() throws IOException {
        String home = SourceText.of("HomeActivity");
        String rail = SourceText.terminal();
        String overview = SourceText.section(home, "private void fleetOverview(", "private void openAgent(");
        assertTrue(overview.contains("row.setOnClickListener(v -> pickMachine(machine))"));
        String tree = SourceText.section(home, "private LinearLayout treeLine(", "private TextView chevronSlot(");
        assertTrue(tree.contains("toggle.setBackground(ripple())"));
        String chip = SourceText.section(home, "private TextView chip(", "private View agentLine(");
        assertTrue(chip.contains("RippleDrawable("));
        String space = SourceText.section(rail, "private RailWorkspaceRow createRailWorkspaceRow(", "private void updateRailWorkspaceRow(");
        // Header rows fold with the same control as PM rows, full height.
        assertTrue(space.contains("holder.mark = new RailDisclosure(a, a.chrome)"));
        assertTrue(space.contains("holder.mark.setOnClickListener("));
        assertTrue(space.contains("holder.mark.offerOn(holder.row)"));
        assertTrue(space.contains("new LinearLayout.LayoutParams(dp(FleetTree.PM_CHEVRON_DP), -1)"));
        // A Deacon or PM row folds with its own disclosure button, the row's full height and 48dp wide.
        String pane = SourceText.section(rail, "private RailPaneRow createRailPaneRow(", "private void updateRailPaneRow(");
        assertTrue(pane.contains("holder.mark = new RailDisclosure(a, a.chrome)"));
        assertTrue(pane.contains("holder.mark.setOnClickListener("));
        assertTrue(pane.contains("holder.mark.offerOn(holder.row)"));
        assertTrue(pane.contains("new LinearLayout.LayoutParams(dp(FleetTree.PM_CHEVRON_DP), -1)"));
        String agent = SourceText.section(rail, "private RailPaneRow railAgent(", "private RailWorkspaceRow railHeader(");
        assertTrue(agent.contains("row.mark.bind(foldSays != null, folded, foldSays)"));
        assertTrue(agent.contains("FleetTree.LEAD_ROW_DP"));
        // The fold control folds only; with nothing to fold, its empty column taps the row.
        String fold = pane.substring(pane.indexOf("holder.mark.setOnClickListener("), pane.indexOf("holder.mark.offerOn("));
        assertTrue(fold.indexOf("toggleRepo(holder.foldKey)") < fold.indexOf("else holder.row.performClick()"));
        assertFalse(fold.contains("focusRemotePane"));
        // The project bar's window chips (item 70; tabPill before them) press with a ripple too.
        String pill = SourceText.section(rail, "private TextView windowChip(", "private void showTabActions(");
        assertTrue(pill.contains("RippleDrawable("));
        String header = SourceText.section(rail, "private RailWorkspaceRow createRailWorkspaceRow(", "private void updateRailWorkspaceRow(");
        String primary = header.substring(header.indexOf("holder.row.setOnClickListener("));
        assertTrue(primary.indexOf("holder.firstPane.isEmpty()") < primary.indexOf("holder.foldKey != null"));
    }

}
