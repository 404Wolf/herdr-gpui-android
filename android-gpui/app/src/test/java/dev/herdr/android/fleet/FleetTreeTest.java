package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** The per-computer Fleet tree, per the desktop's Fleet tree contract. */
public final class FleetTreeTest {
    private static int nextSpace;

    private static FleetTree.Member m(String id, String space, String spaceName, int spaceIndex, int tabIndex,
            String cwd, String status) {
        FleetTree.Member m = new FleetTree.Member();
        m.id = id;
        m.title = id;
        m.space = space;
        m.spaceName = spaceName;
        m.spaceIndex = spaceIndex;
        m.tabIndex = tabIndex;
        m.cwd = cwd;
        m.status = status;
        m.kind = status.isEmpty() ? "" : "claude";
        return m;
    }

    private static FleetTree.Member label(FleetTree.Member m, String role, String project) {
        m.role = role;
        m.project = project;
        return m;
    }

    private static List<String> ids(List<? extends FleetTree.Member> list) {
        List<String> out = new ArrayList<>();
        for (FleetTree.Member m : list) out.add(m.id);
        return out;
    }

    private static List<String> pmNames(FleetTree.PmTree tree) {
        List<String> out = new ArrayList<>();
        for (FleetTree.PmRow row : tree.pms) out.add(row.name());
        return out;
    }

    private static List<String> agentIds(FleetTree.SpaceNode node) {
        List<String> out = new ArrayList<>();
        for (FleetTree.AgentNode a : node.agents) out.add(a.member.id);
        return out;
    }

    private static FleetTree.Project project(FleetTree.Fleet fleet, String name) {
        for (FleetTree.Project p : fleet.projects) if (p.name.equals(name)) return p;
        throw new AssertionError("no project " + name + " in " + names(fleet));
    }

    private static List<String> names(FleetTree.Fleet fleet) {
        List<String> out = new ArrayList<>();
        for (FleetTree.Project p : fleet.projects) out.add(p.name);
        return out;
    }

    /** git look text for repos: main checkout first, then worktrees. */
    private static String look(String[][] places, String common, String... worktrees) {
        StringBuilder text = new StringBuilder();
        for (String[] p : places) text.append("P\t").append(String.join("\t", p)).append('\n');
        text.append("R\t").append(common).append('\n');
        for (String wt : worktrees) {
            String[] f = wt.split("=");
            text.append("worktree ").append(f[0]).append("\nHEAD 0\n");
            text.append(f.length > 1 ? "branch refs/heads/" + f[1] : "detached").append("\n\n");
        }
        return text.append("E\n").toString();
    }

    // ── Deacon ───────────────────────────────────────────────────────────

    @Test public void duplicateDeaconLabelsKeepTheOldestAndShowTheRestAsOtherAgents() {
        FleetTree.Member young = label(m("t9", "s1", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        young.createdMs = 500;
        FleetTree.Member old = label(m("t3", "s2", "misc", 1, 0, "/h", "working"), "deacon", "");
        old.createdMs = 100;
        FleetTree.Member untimed = label(m("t1", "s1", "deacon", 0, 1, "/h", "idle"), "deacon", "");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(young, old, untimed), null);
        assertSame(old, fleet.deacon);
        assertEquals(new HashSet<>(Arrays.asList("t9", "t1")), new HashSet<>(ids(fleet.others)));
    }

    // ── Switching computers ──────────────────────────────────────────────

    @Test public void switchingComputersLandsOnTheLiveDeaconUnlessALiveTerminalWasPicked() {
        FleetTree.Member deacon = label(m("t1", "sd", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member pm = label(m("t5", "sa", "app", 1, 0, "/a", "working"), "pm", "app");
        List<FleetTree.Member> live = Arrays.asList(pm, deacon);
        assertEquals("t1", FleetTree.switchLanding(null, live));
        assertEquals("t1", FleetTree.switchLanding("", live));
        assertEquals("t5", FleetTree.switchLanding("t5", live));
        // A name from a cached list that the live one lacks: the live Deacon.
        assertEquals("t1", FleetTree.switchLanding("t99", live));
        // No Deacon: the caller's own fallback ("").
        assertEquals("", FleetTree.switchLanding(null, Collections.singletonList(pm)));
        assertEquals("", FleetTree.switchLanding("t99", Collections.<FleetTree.Member>emptyList()));
    }

    // ── The sidebar at rest ──────────────────────────────────────────────

    @Test public void theSidebarAtRestIsTheDeaconThenEachPmWithEverythingElseFolded() {
        FleetTree.Member deacon = label(m("t1", "sd", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member helper = m("t2", "sd", "deacon", 0, 1, "/h", "working");
        FleetTree.Member pmA = label(m("t10", "sa", "alpha", 1, 0, "/a", "idle"), "pm", "alpha");
        FleetTree.Member workerA = label(m("t11", "sa", "alpha", 1, 1, "/a", "working"), "worker", "alpha");
        workerA.parent = "t10";
        FleetTree.Member pmB = label(m("t20", "sb", "beta", 2, 0, "/b", "idle"), "pm", "beta");
        // Blocked work stays folded too: its PM row says so with a red "!".
        FleetTree.Member workerB = label(m("t21", "sb2", "beta-wt", 3, 0, "/b-wt", "blocked"), "worker", "beta");
        FleetTree.Member shell = m("t30", "sl", "scratch", 4, 0, "/tmp", "");
        FleetTree.Member stray = m("t40", "", "", 9, 0, "/x", "working");
        FleetTree.Fleet fleet = FleetTree.build(
                Arrays.asList(stray, shell, workerB, pmB, workerA, pmA, helper, deacon), null);

        assertEquals(Arrays.asList("t1", "t10", "t20"), ids(FleetTree.shownByDefault(fleet)));
        // Folded, not dropped: every terminal is still in the tree behind a chevron.
        assertEquals(Arrays.asList("t2"), ids(fleet.helpers));
        assertEquals(Arrays.asList("t40"), ids(fleet.others));
        assertEquals(Arrays.asList("t30"), ids(fleet.loose.get(0).members));
        assertEquals(Arrays.asList("t11"), ids(project(fleet, "alpha").entries.get(0).members));
        FleetTree.PmTree tree = FleetTree.pmTree(fleet);
        assertEquals(Arrays.asList("alpha", "beta"), pmNames(tree));
        assertFalse(tree.pms.get(0).blocked());
        assertTrue(tree.pms.get(1).blocked());
        assertEquals(Arrays.asList("t21"), ids(FleetTree.flatten(tree.pms.get(1).workers)));
        assertEquals(Arrays.asList("t40"), ids(tree.otherMembers));
        assertEquals(Arrays.asList("t30"), ids(tree.outsideLoose.get(0).members));
    }

    @Test public void repositoriesAndSubAgentsStartOpenWhileWorkersStayFolded() {
        assertFalse(FleetTree.foldedByDefault(FleetTree.Fold.REPO));
        assertFalse(FleetTree.foldedByDefault(FleetTree.Fold.AGENT));
        for (FleetTree.Fold fold : new FleetTree.Fold[] {FleetTree.Fold.DEACON, FleetTree.Fold.PROJECT,
                FleetTree.Fold.OTHERS, FleetTree.Fold.IDLE, FleetTree.Fold.OUTSIDE}) {
            assertTrue(fold.name(), FleetTree.foldedByDefault(fold));
        }
    }

    @Test public void withNoDeaconTheSidebarAtRestIsJustThePms() {
        FleetTree.Member pm = label(m("t10", "sa", "alpha", 0, 0, "/a", "idle"), "pm", "alpha");
        FleetTree.Member worker = label(m("t11", "sa", "alpha", 0, 1, "/a", "working"), "worker", "alpha");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(worker, pm), null);
        assertEquals(Arrays.asList("t10"), ids(FleetTree.shownByDefault(fleet)));
    }

    @Test public void anUnlabelledAgentInTheDeaconSpaceIsTheFallbackDeaconOnly() {
        FleetTree.Member shell = m("t0", "sd", "Deacon", 0, 0, "/h", "");
        FleetTree.Member first = m("t5", "sd", "Deacon", 0, 1, "/h", "idle");
        FleetTree.Member helper = m("t6", "sd", "Deacon", 0, 2, "/h", "working");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(helper, shell, first), null);
        assertSame(first, fleet.deacon);
        assertEquals(Arrays.asList("t6"), ids(fleet.helpers));
        // The shell-only rest of the deacon space is not a project.
        assertTrue(fleet.projects.isEmpty());
    }

    @Test public void aMissingOrOfflineMachineOffersNoDuplicateStart() {
        FleetTree.Fleet empty = FleetTree.build(new ArrayList<>(), null);
        assertNull(empty.deacon);
        assertEquals(FleetTree.DeaconAction.NONE, FleetTree.deaconAction(false, null, false));
        assertEquals(FleetTree.DeaconAction.START, FleetTree.deaconAction(true, null, false));
        // A start in flight (or within the guard) never offers a second one.
        assertEquals(FleetTree.DeaconAction.STARTING, FleetTree.deaconAction(true, null, true));
        FleetTree.Member deacon = label(m("t1", "s", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        assertEquals(FleetTree.DeaconAction.OPEN, FleetTree.deaconAction(true, deacon, true));
        // Offline: a cached Deacon is neither opened nor replaced.
        assertEquals(FleetTree.DeaconAction.NONE, FleetTree.deaconAction(false, deacon, false));
    }

    @Test public void gitIsAskedOnlyForConnectedUnfoldedMachinesAndBounded() {
        long now = 1_000_000;
        assertFalse(FleetTree.gitDue(false, false, false, true, now, 0, 300_000, 15_000));
        assertFalse(FleetTree.gitDue(true, true, false, true, now, 0, 300_000, 15_000));
        assertFalse(FleetTree.gitDue(true, false, true, true, now, 0, 300_000, 15_000));
        assertTrue(FleetTree.gitDue(true, false, false, true, now, now - 20_000, 300_000, 15_000));
        assertFalse(FleetTree.gitDue(true, false, false, false, now, now - 20_000, 300_000, 15_000));
        assertTrue(FleetTree.gitDue(true, false, false, false, now, now - 300_000, 300_000, 15_000));
    }

    @Test public void newProjectTalksToTheDeaconInPlainWords() {
        FleetTree.Member deacon = label(m("t1", "s", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(deacon), null);
        assertSame(deacon, FleetTree.newProjectTarget(fleet));
        assertEquals("I want to start a new project on Macro (Google). Help me choose its goal and folder,"
                + " then set up its project manager and worktree.", FleetTree.newProjectPrompt("Macro (Google)\n"));
    }

    @Test public void rawRoleValuesAreNoRoleAndAKeptShellIsNotARunningDeacon() {
        assertEquals("", FleetTree.role("kache"));
        assertEquals("pm", FleetTree.role(" pm "));
        FleetTree.Member deacon = label(m("t1", "s", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        deacon.program = "aswap";
        assertTrue(FleetTree.running(deacon));
        deacon.program = "-zsh";
        assertFalse(FleetTree.running(deacon));
        deacon.program = "/run/current-system/sw/bin/bash";
        assertFalse(FleetTree.running(deacon));
        deacon.program = "";
        assertTrue(FleetTree.running(deacon));
        // A kept shell still holds the role: it is shown, and Start is not offered.
        assertEquals(FleetTree.DeaconAction.OPEN, FleetTree.deaconAction(true, deacon, false));
    }

    @Test public void aDeaconWithClaudeMissingFailsVisiblyAndARetryLaunchesNothing() {
        FleetTree.Member launched = label(m("t9", "spX", "deacon", 0, 0, "/h/Config", ""), "deacon", "");
        launched.kind = "claude"; // labelled at birth with the harness
        // The login shell is still starting claude: wait.
        launched.program = "zsh";
        assertEquals(FleetTree.StartHealth.WAITING, FleetTree.startHealth(launched, 3_000, 45_000));
        // claude: command not found (127); the kept terminal stays a plain shell: failed, not "started".
        assertEquals(FleetTree.StartHealth.FAILED, FleetTree.startHealth(launched, 45_000, 45_000));
        // The terminal is gone (exited): failed.
        assertEquals(FleetTree.StartHealth.FAILED, FleetTree.startHealth(null, 6_000, 45_000));
        // Retry: the kept shell is still the canonical Deacon, so Start is not offered and nothing launches.
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(launched), null);
        assertSame(launched, fleet.deacon);
        assertFalse(FleetTree.running(launched));
        assertEquals(FleetTree.DeaconAction.OPEN, FleetTree.deaconAction(true, fleet.deacon, false));
        // A healthy start: claude (through aswap) in the foreground, or a status report.
        launched.program = "aswap";
        assertEquals(FleetTree.StartHealth.RUNNING, FleetTree.startHealth(launched, 4_000, 45_000));
        launched.program = "zsh";
        launched.status = "idle";
        assertEquals(FleetTree.StartHealth.RUNNING, FleetTree.startHealth(launched, 4_000, 45_000));
    }

    // ── Projects and managers ───────────────────────────────────────────

    @Test public void anExplicitWorkerIsNeverPromotedAndUnlabelledProjectsInferTheirLead() {
        FleetTree.Member worker = label(m("t2", "s1", "billing", 0, 0, "/w/billing", "working"), "worker", "billing");
        FleetTree.Member other = m("t3", "s1", "billing", 0, 1, "/w/billing", "idle");
        FleetTree.Member lead = m("t7", "s2", "zulip", 1, 0, "/w/zulip", "idle");
        FleetTree.Member second = m("t8", "s2", "zulip", 1, 1, "/w/zulip", "working");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(worker, other, second, lead), null);
        FleetTree.Project billing = project(fleet, "billing");
        // Desktop sidebar inference considers unlabelled roots even after an explicit worker.
        assertSame(other, billing.pm);
        assertTrue(billing.pmInferred);
        assertEquals(Arrays.asList("t2"), agentIds(billing.entries.get(0)));
        FleetTree.PmRow row = FleetTree.pmTree(fleet).allProjects.get(0);
        assertSame(billing, row.project);
        assertFalse(row.labelledPm());
        assertEquals(1, row.subAgents);
        assertEquals(Arrays.asList("t2"), ids(FleetTree.flatten(row.workers)));
        FleetTree.Project zulip = project(fleet, "zulip");
        assertSame(lead, zulip.pm);
        assertTrue(zulip.pmInferred);
        assertEquals(Arrays.asList("t8"), agentIds(zulip.entries.get(0)));
    }

    @Test public void aLabelledPmLeadsItsProjectOnceAndWorkersNestByParent() {
        FleetTree.Member pm = label(m("t1", "s1", "botd", 0, 0, "/w/botd", "idle"), "pm", "botd");
        FleetTree.Member w = label(m("t2", "s1", "botd", 0, 1, "/w/botd", "working"), "worker", "botd");
        w.parent = "t1";
        FleetTree.Member sub = m("t3", "s1", "botd", 0, 2, "/w/botd", "working");
        sub.parent = "t2";
        sub.project = "botd";
        FleetTree.Member sparse = m("t4", "s1", "botd", 0, 3, "/w/botd", "idle");
        sparse.parent = "t99"; // parent links are sparse: an unknown parent is top level
        sparse.project = "botd";
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(sub, w, pm, sparse), null);
        FleetTree.Project botd = project(fleet, "botd");
        assertSame(pm, botd.pm);
        assertEquals(1, fleet.projects.size());
        FleetTree.SpaceNode row = botd.entries.get(0);
        assertEquals(Arrays.asList("t2", "t4"), agentIds(row));
        assertEquals("t3", row.agents.get(0).children.get(0).member.id);
        assertEquals(2, botd.tally[2]);
        assertEquals(2, botd.tally[3]);
    }

    @Test public void aSpacelessSubAgentJoinsItsParentsPlace() {
        FleetTree.Member pm = label(m("t19", "s1", "monopoly", 0, 0, "/srv/monopoly", "done"), "pm", "new-world");
        FleetTree.Member sub = label(m("t100", "loose", "", Integer.MAX_VALUE, Integer.MAX_VALUE, "/srv/monopoly", "done"),
                "worker", "new-world");
        sub.parent = "t19";
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(pm, sub), null);
        assertTrue(fleet.others.isEmpty());
        assertEquals(Arrays.asList("t100"), agentIds(project(fleet, "new-world").entries.get(0)));
    }

    @Test public void worktreesJoinTheirMainCheckoutsLabelledProject() {
        FleetTree.Member pm = label(m("t19", "s1", "monopoly", 0, 0, "/srv/monopoly", "idle"), "pm", "new-world");
        FleetTree.Member wt = m("t2", "s2", "", 1, 0, "/srv/wt/socket", "working");
        FleetTree.Member stray = label(m("t5", "s3", "elsewhere", 2, 0, "/srv/other", "idle"), "", "new-world");
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/srv/monopoly", "/srv/monopoly/.git", "/srv/monopoly", "dev"},
                {"/srv/wt/socket", "/srv/monopoly/.git", "/srv/wt/socket", "socket"}},
                "/srv/monopoly/.git", "/srv/monopoly=dev", "/srv/wt/socket=socket", "/srv/wt/closed=c")
                + "P\t/srv/other\t/srv/other/.git\t/srv/other\tmain\nR\t/srv/other/.git\nworktree /srv/other\n\n"
                + "worktree /srv/other-wt\nbranch refs/heads/o\n\nE\n", 200);
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(pm, wt, stray), git);
        assertEquals(Arrays.asList("new-world"), names(fleet));
        FleetTree.Project p = project(fleet, "new-world");
        // The PM is the project row; its main checkout holds no one else, so no extra row.
        assertEquals(2, p.entries.size());
        assertEquals("/srv/monopoly/.git", p.repo);
        // Only the PM's repo lists closed worktrees; the stray space's repo never does.
        assertEquals(1, p.closed.size());
        assertEquals("/srv/wt/closed", p.closed.get(0).path);
    }

    // ── Worktrees ────────────────────────────────────────────────────────

    @Test public void aWorkerTabInItsOwnWorktreeIsItsOwnOpenRowInsideThePmSpace() {
        // One PM space: the PM's tab in the main checkout, a worker's tab in a custom worktree.
        FleetTree.Member pm = label(m("t67", "hm", "home-manager", 0, 0, "/c/home-manager", "working"), "pm", "home-manager");
        FleetTree.Member worker = label(m("t6m", "hm", "home-manager", 0, 3, "/wt/fleet tree/sub", "working"),
                "worker", "home-manager");
        worker.parent = "t67";
        FleetTree.Member mainWorker = label(m("t6n", "hm", "home-manager", 0, 4, "/c/home-manager", "idle"),
                "worker", "home-manager");
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/home-manager", "/c/home-manager/.git", "/c/home-manager", "main"},
                {"/wt/fleet tree/sub", "/c/home-manager/.git", "/wt/fleet tree", "wolf/fleet-workflow-tree"}},
                "/c/home-manager/.git", "/c/home-manager=main", "/wt/fleet tree=wolf/fleet-workflow-tree",
                "/wt/elsewhere=other"), 200);
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(mainWorker, worker, pm), git);
        FleetTree.Project p = project(fleet, "home-manager");
        assertSame(pm, p.pm);
        assertEquals(2, p.entries.size());
        FleetTree.SpaceNode main = p.entries.get(0), wt = p.entries.get(1);
        assertFalse(main.worktree);
        assertEquals(Arrays.asList("t6n"), agentIds(main));
        assertTrue(wt.worktree);
        assertEquals("/wt/fleet tree", wt.key);
        assertEquals("fleet tree", wt.name);
        assertEquals("wolf/fleet-workflow-tree", wt.branch);
        // Tapping the worktree focuses the worker's own tab.
        assertSame(worker, wt.members.get(0));
        // Open in a tab means not "unopened".
        assertEquals(1, p.closed.size());
        assertEquals("/wt/elsewhere", p.closed.get(0).path);
    }

    @Test public void spacesAtOneWorktreeMergeIntoOneRowAndUnrelatedReposStaySeparate() {
        // The server: many unlabelled "Kache lane" spaces at the same worktree.
        List<FleetTree.Member> all = new ArrayList<>();
        all.add(m("t1", "k0", "kache", 0, 0, "/srv/kache", "idle"));
        for (int i = 1; i <= 5; i++) {
            all.add(m("t1" + i, "lane" + i, "Kache lane " + i, i, 0, "/srv/lanes/kache-a/src", "working"));
        }
        all.add(m("t20", "z", "zulip", 9, 0, "/srv/zulip", "idle"));
        all.add(m("t21", "n", "notes", 10, 0, "/srv/notes", "idle"));
        FleetTree.GitLook git = FleetTree.parseGitLook(
                look(new String[][] {
                    {"/srv/kache", "/srv/kache/.git", "/srv/kache", "main"},
                    {"/srv/lanes/kache-a/src", "/srv/kache/.git", "/srv/lanes/kache-a", "lane-a"},
                }, "/srv/kache/.git", "/srv/kache=main", "/srv/lanes/kache-a=lane-a", "/srv/other place/b=b",
                        "/srv/gone=old")
                + "P\t/srv/zulip\t/srv/zulip/.git\t/srv/zulip\tmain\n"
                + "R\t/srv/zulip/.git\nworktree /srv/zulip\nbranch refs/heads/main\n\nE\n"
                + "P\t/srv/notes\n", 200);
        FleetTree.Fleet fleet = FleetTree.build(all, git);
        assertEquals(Arrays.asList("kache", "zulip", "notes"), names(fleet));
        FleetTree.Project kache = project(fleet, "kache");
        assertEquals("t1", kache.pm.id);
        // ONE row for the five lanes, with every agent (the main checkout holds only the lead).
        assertEquals(1, kache.entries.size());
        FleetTree.SpaceNode lanes = kache.entries.get(0);
        assertTrue(lanes.worktree);
        assertEquals("/srv/lanes/kache-a", lanes.key);
        assertEquals("lane-a", lanes.branch);
        assertEquals(5, lanes.spaces.size());
        assertEquals(5, lanes.agents.size());
        // Closed worktrees: the custom path is listed; open ones are not.
        List<String> closed = new ArrayList<>();
        for (FleetTree.GitWorktree wt : kache.closed) closed.add(wt.path);
        assertEquals(Arrays.asList("/srv/other place/b", "/srv/gone"), closed);
        assertTrue(project(fleet, "zulip").closed.isEmpty());
    }

    @Test public void withoutGitTheWorktreeFolderConventionGroupsAndArbitraryPathsStayApart() {
        FleetTree.Member a = m("t1", "s1", "", 0, 0, "/h/.herdr/worktrees/macro/wolf-x/src", "working");
        FleetTree.Member b = m("t2", "s2", "", 1, 0, "/h/.herdr/worktrees/macro/wolf-x", "idle");
        FleetTree.Member c = m("t3", "s3", "lab", 2, 0, "/opt/custom/lab-tree", "idle");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(a, b, c), null);
        assertEquals(Arrays.asList("macro", "lab"), names(fleet));
        FleetTree.Project macro = project(fleet, "macro");
        assertEquals(1, macro.entries.size());
        assertEquals(2, macro.entries.get(0).spaces.size());
    }

    @Test public void everyUnopenedWorktreeIsKeptAndPagedSoTheLastCanBeChosen() {
        StringBuilder porcelain = new StringBuilder("worktree /r\nbare\n\n");
        for (int i = 0; i < 75; i++) porcelain.append("worktree /r/wt").append(i).append("\nbranch refs/heads/b").append(i).append("\n\n");
        porcelain.append("worktree /r/stale\nbranch refs/heads/s\nprunable gitdir file points to non-existent location\n\n");
        FleetTree.GitLook git = FleetTree.parseGitLook("P\t/r/wt0\t/r\t/r/wt0\tb0\nR\t/r\n" + porcelain + "E\n",
                FleetTree.PER_REPO);
        FleetTree.Project p = FleetTree.build(Arrays.asList(m("t1", "s", "r", 0, 0, "/r/wt0", "idle")), git).projects.get(0);
        // The full catalog: 74 unopened (wt0 is open; bare and prunable skipped), nothing cut.
        assertEquals(74, p.closed.size());
        assertFalse(p.closedIncomplete);
        for (FleetTree.GitWorktree wt : p.closed) assertFalse(wt.path.equals("/r/stale") || wt.path.equals("/r/wt0"));
        // Home and the rail draw shownClosed() rows; each "+N more" tap adds a page.
        assertEquals(30, FleetTree.shownClosed(p, 0));
        assertEquals(60, FleetTree.shownClosed(p, 1));
        assertEquals(74, FleetTree.shownClosed(p, 2));
        assertEquals("/r/wt74", p.closed.get(FleetTree.shownClosed(p, 2) - 1).path);
    }

    @Test public void aCutShortGitAnswerIsNeverShownAsComplete() {
        String body = "worktree /r\nbranch refs/heads/main\n\nworktree /r/a\nbranch refs/heads/a\n\n";
        // The core marks a list it had to cut ("T").
        FleetTree.GitLook marked = FleetTree.parseGitLook("P\t/r\t/r/.git\t/r\tmain\nR\t/r/.git\n" + body + "T\nE\n", 100);
        assertTrue(FleetTree.build(Arrays.asList(m("t1", "s", "r", 0, 0, "/r", "idle")), marked).projects.get(0).closedIncomplete);
        // An answer that stops inside a list.
        FleetTree.GitLook cut = FleetTree.parseGitLook("P\t/r\t/r/.git\t/r\tmain\nR\t/r/.git\n" + body, 100);
        assertTrue(cut.truncated.contains("/r/.git"));
        // More entries than the phone reads per repo.
        FleetTree.GitLook many = FleetTree.parseGitLook("P\t/r\t/r/.git\t/r\tmain\nR\t/r/.git\n" + body + "E\n", 1);
        assertTrue(many.truncated.contains("/r/.git"));
        // The whole exec output was truncated.
        FleetTree.GitLook all = FleetTree.parseGitLook("P\t/r\t/r/.git\t/r\tmain\nR\t/r/.git\n" + body + "E\n", 100);
        assertFalse(FleetTree.build(Arrays.asList(m("t1", "s", "r", 0, 0, "/r", "idle")), all).projects.get(0).closedIncomplete);
        all.allTruncated = true;
        assertTrue(FleetTree.build(Arrays.asList(m("t1", "s", "r", 0, 0, "/r", "idle")), all).projects.get(0).closedIncomplete);
    }

    @Test public void aChildInAnotherCheckoutStaysInItsOwnWorktree() {
        FleetTree.Member pm = label(m("t1", "s", "app", 0, 0, "/r/app", "idle"), "pm", "app");
        FleetTree.Member worker = label(m("t2", "s", "app", 0, 1, "/r/wt-a", "working"), "worker", "app");
        worker.parent = "t1";
        FleetTree.Member sub = label(m("t3", "s", "app", 0, 2, "/r/wt-b/src", "working"), "worker", "app");
        sub.parent = "t2"; // its parent works in another checkout
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/r/app", "/r/app/.git", "/r/app", "main"},
                {"/r/wt-a", "/r/app/.git", "/r/wt-a", "a"},
                {"/r/wt-b/src", "/r/app/.git", "/r/wt-b", "b"}},
                "/r/app/.git", "/r/app=main", "/r/wt-a=a", "/r/wt-b=b"), 200);
        FleetTree.Project p = FleetTree.build(Arrays.asList(pm, worker, sub), git).projects.get(0);
        FleetTree.SpaceNode a = null, b = null;
        for (FleetTree.SpaceNode n : p.entries) {
            if (n.key.equals("/r/wt-a")) a = n;
            if (n.key.equals("/r/wt-b")) b = n;
        }
        assertEquals(Arrays.asList("t2"), agentIds(a));
        assertTrue(a.agents.get(0).children.isEmpty());
        assertEquals(Arrays.asList("t3"), agentIds(b));
        assertSame(sub, b.members.get(0));
        assertTrue(p.closed.isEmpty());
    }

    @Test public void reopeningAWorktreeFindsTheTerminalAlreadyThere() {
        FleetTree.Member there = m("t5", "s9", "", 3, 0, "/r/wt-c/src", "");
        List<FleetTree.Member> all = Arrays.asList(m("t1", "s", "app", 0, 0, "/r/wt-cc", "idle"), there);
        assertSame(there, FleetTree.memberAt(all, "/r/wt-c/"));
        assertNull(FleetTree.memberAt(all, "/r/wt-d"));
    }

    @Test public void newProjectGoesToEachComputersOwnDeacon() {
        String[] computers = {"laptop", "server", "Macro (Google)"};
        Set<String> targets = new HashSet<>();
        for (String computer : computers) {
            FleetTree.Member d = label(m("t1", "s", "deacon", 0, 0, "/h", "idle"), "deacon", "");
            d.title = computer;
            FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(d, m("t2", "x", "app", 1, 0, "/w/app", "idle")), null);
            assertSame(d, FleetTree.newProjectTarget(fleet));
            targets.add(FleetTree.newProjectTarget(fleet).title);
            assertTrue(FleetTree.newProjectPrompt(computer).startsWith("I want to start a new project on " + computer + ". "));
        }
        assertEquals(3, targets.size());
        // An offline computer offers neither Start nor launches.
        assertEquals(FleetTree.DeaconAction.NONE, FleetTree.deaconAction(false, null, false));
    }

    @Test public void oneRepoUnderSeveralProjectLabelsListsItsWorktreesOnce() {
        // Wolf's desktop: home-manager, hypr2d and motion-cues all live in the home-manager repo.
        FleetTree.Member hm = label(m("t1", "s1", "home-manager", 0, 0, "/c/home-manager", "idle"), "pm", "home-manager");
        FleetTree.Member hypr = label(m("t2", "s2", "hypr2d", 1, 0, "/wt/hypr2d", "working"), "pm", "hypr2d");
        FleetTree.Member cues = label(m("t3", "s3", "motion-cues", 2, 0, "/wt/cues", "idle"), "pm", "motion-cues");
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/home-manager", "/c/home-manager/.git", "/c/home-manager", "main"},
                {"/wt/hypr2d", "/c/home-manager/.git", "/wt/hypr2d", "hypr2d"},
                {"/wt/cues", "/c/home-manager/.git", "/wt/cues", "cues"}},
                "/c/home-manager/.git", "/c/home-manager=main", "/wt/hypr2d=hypr2d", "/wt/cues=cues",
                "/wt/idle-a=a", "/wt/idle-b=b"), 200);
        // Order must not matter: the owner is the project named after the repo.
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(cues, hypr, hm), git);
        assertEquals(3, fleet.projects.size());
        Set<String> seen = new HashSet<>();
        int lists = 0;
        for (FleetTree.Project p : fleet.projects) {
            if (!p.closed.isEmpty()) lists++;
            for (FleetTree.GitWorktree wt : p.closed) assertTrue("listed twice: " + wt.path, seen.add(wt.path));
            for (FleetTree.SpaceNode row : p.entries) assertTrue("shown twice: " + row.key, seen.add(row.key));
        }
        assertEquals(1, lists);
        assertEquals(Arrays.asList("/wt/idle-a", "/wt/idle-b"), closedPaths(project(fleet, "home-manager")));
        // Without a project named after the repo, the PM on the main checkout owns the list.
        hm.project = "dotfiles";
        FleetTree.Fleet renamed = FleetTree.build(Arrays.asList(cues, hypr, hm), git);
        assertEquals(Arrays.asList("/wt/idle-a", "/wt/idle-b"), closedPaths(project(renamed, "dotfiles")));
        assertTrue(project(renamed, "hypr2d").closed.isEmpty() && project(renamed, "motion-cues").closed.isEmpty());
    }

    private static List<String> closedPaths(FleetTree.Project p) {
        List<String> out = new ArrayList<>();
        for (FleetTree.GitWorktree wt : p.closed) out.add(wt.path);
        return out;
    }

    @Test public void twoManagersInOneSpaceEachLeadTheirOwnProject() {
        // The laptop: t67 (PM home-manager) and t5t (PM botd) are tabs of one space;
        // t5t works from ~/Config (no git); botd's worker is in another space and repo.
        FleetTree.Member t67 = label(m("t67", "hm", "home-manager", 0, 0, "/c/home-manager", "working"), "pm", "home-manager");
        FleetTree.Member t5t = label(m("t5t", "hm", "home-manager", 0, 5, "/c", "done"), "pm", "botd");
        FleetTree.Member hmWorker = label(m("t6m", "hm", "home-manager", 0, 3, "/wt/fleet", "working"), "worker", "home-manager");
        hmWorker.parent = "t67";
        FleetTree.Member botdWorker = label(m("t5h", "b", "botd", 1, 0, "/wt/botd-w5", "working"), "worker", "");
        botdWorker.parent = "t5t"; // no project label: inherits its parent's
        FleetTree.Member shell = m("t4h", "hm", "home-manager", 0, 6, "/c/home-manager", ""); // a shell in the shared space
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/home-manager", "/c/home-manager/.git", "/c/home-manager", "main"},
                {"/wt/fleet", "/c/home-manager/.git", "/wt/fleet", "fleet"},
                {"/wt/botd-w5", "/p/botd/.git", "/wt/botd-w5", "w5"},
                {"/c"}}, "/c/home-manager/.git", "/c/home-manager=main", "/wt/fleet=fleet", "/wt/hm-idle=idle")
                + "R\t/p/botd/.git\nworktree /p/botd\nbranch refs/heads/main\n\nworktree /wt/botd-w5\nbranch refs/heads/w5\n\n"
                + "worktree /wt/botd-idle\nbranch refs/heads/bi\n\nE\n", 200);
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(t5t, shell, hmWorker, botdWorker, t67), git);
        FleetTree.Project hm = project(fleet, "home-manager");
        FleetTree.Project botd = project(fleet, "botd");
        assertSame(t67, hm.pm);
        assertSame(t5t, botd.pm);
        // botd: its worker's row only, its own repo's worktrees; no ghost home-manager row.
        assertEquals("/p/botd/.git", botd.repo);
        assertEquals(1, botd.entries.size());
        assertEquals("/wt/botd-w5", botd.entries.get(0).key);
        // Its main checkout is not open anywhere, so it is listed too.
        assertEquals(Arrays.asList("/p/botd", "/wt/botd-idle"), closedPaths(botd));
        for (FleetTree.SpaceNode row : botd.entries) assertFalse(row.key.startsWith("/c/home-manager"));
        // home-manager keeps its worker and its own worktree list.
        assertEquals("/c/home-manager/.git", hm.repo);
        assertEquals(Arrays.asList("/wt/hm-idle"), closedPaths(hm));
        // Every terminal exactly once; the shell of the shared space stays loose.
        List<String> all = new ArrayList<>();
        for (FleetTree.Project p : fleet.projects) {
            if (p.pm != null) all.add(p.pm.id);
            for (FleetTree.SpaceNode n : p.entries) all.addAll(ids(n.members));
        }
        for (FleetTree.SpaceNode n : fleet.loose) all.addAll(ids(n.members));
        all.addAll(ids(fleet.others));
        Collections.sort(all);
        assertEquals(Arrays.asList("t4h", "t5h", "t5t", "t67", "t6m"), all);
    }

    @Test public void aPmOutsideGitWithNoWorkersHasNoBorrowedCheckout() {
        FleetTree.Member a = label(m("t1", "s", "home-manager", 0, 0, "/c/home-manager", "idle"), "pm", "home-manager");
        FleetTree.Member b = label(m("t2", "s", "home-manager", 0, 1, "/c", "idle"), "pm", "botd");
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/home-manager", "/c/home-manager/.git", "/c/home-manager", "main"}, {"/c"}},
                "/c/home-manager/.git", "/c/home-manager=main", "/wt/x=x"), 200);
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(a, b), git);
        FleetTree.Project botd = project(fleet, "botd");
        assertSame(b, botd.pm);
        assertTrue(botd.entries.isEmpty());
        assertEquals("", botd.repo);
        assertTrue(botd.closed.isEmpty());
        assertEquals(Arrays.asList("/wt/x"), closedPaths(project(fleet, "home-manager")));
    }

    @Test public void anOrphanWithNoSpaceAndAMissingParentIsKeptUnderOtherAgents() {
        FleetTree.Member orphan = m("t9", "loose", "", Integer.MAX_VALUE, Integer.MAX_VALUE, "/h", "working");
        orphan.parent = "t404"; // not listed on this computer
        FleetTree.Member grandchild = m("t10", "", "", Integer.MAX_VALUE, Integer.MAX_VALUE, "/h", "idle");
        grandchild.parent = "t9";
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(orphan, grandchild), null);
        assertEquals(new HashSet<>(Arrays.asList("t9", "t10")), new HashSet<>(ids(fleet.others)));
    }

    @Test public void aWorkerInANewLinkedWorktreeOfThePmSpaceKeepsItsWorktreeRow() {
        // The herdr-flow-smoke fixture: PM t6w in the main checkout, worker t6x a tab in the same
        // space, in a linked worktree created after the last git look (so git does not know it yet).
        FleetTree.Member pm = label(m("t6w", "sp9", "herdr-flow-smoke", 0, 0, "/tmp/smoke", "idle"), "pm", "herdr-flow-smoke");
        FleetTree.Member worker = label(m("t6x", "sp9", "herdr-flow-smoke", 0, 1,
                "/h/.herdr/worktrees/smoke/smoke-marker", "working"), "worker", "herdr-flow-smoke");
        worker.parent = "t6w";
        FleetTree.GitLook stale = FleetTree.parseGitLook(look(new String[][] {
                {"/tmp/smoke", "/tmp/smoke/.git", "/tmp/smoke", "main"}}, "/tmp/smoke/.git", "/tmp/smoke=main"), 200);
        FleetTree.GitLook fresh = FleetTree.parseGitLook(look(new String[][] {
                {"/tmp/smoke", "/tmp/smoke/.git", "/tmp/smoke", "main"},
                {"/h/.herdr/worktrees/smoke/smoke-marker", "/tmp/smoke/.git", "/h/.herdr/worktrees/smoke/smoke-marker", "smoke-marker"}},
                "/tmp/smoke/.git", "/tmp/smoke=main", "/h/.herdr/worktrees/smoke/smoke-marker=smoke-marker"), 200);
        for (FleetTree.GitLook git : new FleetTree.GitLook[] {stale, fresh, null}) {
            FleetTree.Project p = FleetTree.build(Arrays.asList(pm, worker), git).projects.get(0);
            assertSame(pm, p.pm);
            assertEquals(1, p.entries.size());
            FleetTree.SpaceNode row = p.entries.get(0);
            assertTrue(row.worktree);
            assertEquals("smoke-marker", row.name);
            assertEquals(Arrays.asList("t6x"), agentIds(row));
            assertTrue(p.closed.isEmpty() || !closedPaths(p).contains(row.key));
            // No worktree row in the sidebar: the worktree is the worker's second line.
            FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(pm, worker), git));
            assertEquals(1, tree.pms.size());
            assertEquals("t6x", tree.pms.get(0).workers.get(0).member.id);
            assertEquals("⑂ smoke-marker", tree.pms.get(0).workers.get(0).where);
        }
        // The PM's own checkout is its row's second line; a worker beside it says the same.
        FleetTree.Member beside = label(m("t7", "sp9", "herdr-flow-smoke", 0, 2, "/tmp/smoke", "idle"), "worker", "herdr-flow-smoke");
        FleetTree.PmRow row = FleetTree.pmTree(FleetTree.build(Arrays.asList(pm, worker, beside), fresh)).pms.get(0);
        assertEquals("smoke · main", row.where);
        assertEquals(Arrays.asList("⑂ smoke-marker", "smoke · main"),
                Arrays.asList(row.workers.get(0).where, row.workers.get(1).where));
    }

    @Test public void aPmsHerdrGroupPutsItInANamedGroupAboveTheRepositories() {
        FleetTree.Member deacon = label(m("t3", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member factory = label(m("t2", "f", "factory", 1, 0, "/c/f", "working"), "pm", "factory");
        FleetTree.Member aswap = label(m("t6", "a", "aswap", 2, 0, "/c/a", "idle"), "pm", "aswap");
        FleetTree.Member agents = label(m("t7", "g", "agents", 3, 0, "/c/g", "idle"), "pm", "agents");
        FleetTree.Member plain = label(m("t8", "p", "plain", 4, 0, "/c/p", "idle"), "pm", "plain");
        FleetTree.Member worker = label(m("t9", "f", "factory", 1, 1, "/c/f", "working"), "worker", "factory");
        worker.parent = "t2";
        factory.group = FleetTree.groupName("herdr");
        aswap.group = FleetTree.groupName(" herdr ");
        agents.group = FleetTree.groupName("Agents");
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(deacon, factory, aswap, agents, plain, worker), null));
        // By name, case aside; each lists its PMs as a repository would; the Deacon stays outside.
        assertEquals(2, tree.groups.size());
        assertEquals("Agents", tree.groups.get(0).name);
        assertEquals("herdr", tree.groups.get(1).name);
        assertEquals(Arrays.asList("aswap", "factory"),
                Arrays.asList(tree.groups.get(1).projects.get(0).name(), tree.groups.get(1).projects.get(1).name()));
        assertEquals("2 projects", tree.groups.get(1).countLabel());
        assertSame(deacon, tree.deacon);
        // Workers stay under their own PM.
        assertEquals("t9", tree.groups.get(1).projects.get(1).workers.get(0).member.id);
        // An unlabelled PM keeps its place in the repositories: the plain fallback.
        int placed = 0;
        for (FleetTree.RepoRow repo : tree.repos) {
            for (FleetTree.PmRow row : repo.projects) {
                assertEquals("plain", row.name());
                placed++;
            }
        }
        assertEquals(1, placed);
        // Groups open at rest, like repositories.
        assertFalse(FleetTree.foldedByDefault(FleetTree.Fold.GROUP));
    }

    @Test public void aSavedOrderPlacesTheGroupsTheirPmsAndTheReposPmsByBirthOtherwise() throws Exception {
        FleetTree.Member factory = label(m("t2", "f", "factory", 1, 0, "/c/f", "idle"), "pm", "factory");
        FleetTree.Member aswap = label(m("t6", "a", "aswap", 2, 0, "/c/a", "idle"), "pm", "aswap");
        FleetTree.Member newpm = label(m("t5", "n", "newpm", 3, 0, "/c/n", "idle"), "pm", "newpm");
        FleetTree.Member agents = label(m("t7", "g", "teammate", 4, 0, "/c/g", "idle"), "pm", "teammate");
        factory.group = aswap.group = newpm.group = "herdr";
        agents.group = "agents";
        factory.createdMs = 30;
        aswap.createdMs = 10;
        newpm.createdMs = 20;
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(factory, aswap, newpm, agents), null);
        // No order: groups by name, a group's PMs by birth (the desktop's fallback).
        FleetTree.PmTree plain = FleetTree.pmTree(fleet);
        assertEquals("agents", plain.groups.get(0).name);
        assertEquals(Arrays.asList("aswap", "newpm", "factory"), names(plain.groups.get(1)));
        // Wolf's order: his groups and his PMs in a group first; a new one after them.
        fleet.order = new org.json.JSONObject("{\"repos\":[],\"projects\":{},\"groups\":[\"herdr\"],"
                + "\"grouped\":{\"herdr\":[\"factory\",\"gone\",\"aswap\"]}}");
        FleetTree.PmTree ordered = FleetTree.pmTree(fleet);
        assertEquals("herdr", ordered.groups.get(0).name);
        assertEquals(Arrays.asList("factory", "aswap", "newpm"), names(ordered.groups.get(0)));
        // What a drop plans on: the sections as drawn, with each PM's order id and lead.
        List<RailOrder.Section> sections = FleetTree.orderSections(ordered);
        assertEquals("group:herdr", sections.get(0).key);
        assertEquals("t2", sections.get(0).projects.get(0).lead);
        assertEquals("factory", sections.get(0).projects.get(0).orderId);
    }

    private static List<String> names(FleetTree.RepoRow row) {
        List<String> out = new ArrayList<>();
        for (FleetTree.PmRow r : row.projects) out.add(r.name());
        return out;
    }

    @Test public void theOlderGroupLabelGroupsTooAfterHerdrGroup() throws Exception {
        org.json.JSONArray panes = new org.json.JSONArray("[{\"id\":\"t1\",\"role\":\"pm\",\"group\":\"new\",\"old_group\":\"old\"},"
                + "{\"id\":\"t2\",\"labels\":{\"role\":\"pm\",\"group\":\"old\"}},"
                + "{\"id\":\"t3\",\"labels\":{\"role\":\"pm\",\"herdr.group\":\"new\",\"group\":\"old\"}}]");
        List<FleetTree.Member> got = FleetPanes.members(new org.json.JSONArray(), new org.json.JSONArray(), panes, FleetTree.Member::new);
        assertEquals("new", got.get(0).group);
        assertEquals("old", got.get(0).oldGroup);
        assertEquals("old", got.get(1).group);
        assertEquals("old", got.get(1).oldGroup);
        assertEquals("new", got.get(2).group);
        assertEquals("old", got.get(2).oldGroup);
    }

    @Test public void aGroupNameIsPlainAndBounded() {
        assertEquals("herdr", FleetTree.groupName("  herdr "));
        assertEquals("", FleetTree.groupName(null));
        assertEquals("", FleetTree.groupName("none"));
        assertEquals("", FleetTree.groupName("a\u0007b"));
        assertEquals("", FleetTree.groupName("a\u202eb"));
        assertEquals("", FleetTree.groupName(new String(new char[FleetTree.GROUP_CHARS + 1]).replace('\0', 'x')));
        assertEquals("web · 2", FleetTree.groupName("web · 2"));
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void theRailDrawsTheSectionsAfterTheDeacon() throws Exception {
        // The order of the sections is FleetTree.sections' (tested above); the rail draws them after the Deacon.
        String rail = SourceText.terminal();
        int deacon = rail.indexOf("FleetTree.Member deacon = fleet.deacon;");
        int sections = rail.indexOf("for (FleetTree.Section section : FleetTree.sections(tree)) {");
        assertTrue(deacon > 0 && sections > deacon);
        // The focused agent's group opens, as its repository would.
        assertTrue(rail.contains("if (pm.project == focusedProject) revealRepos.add(railKey(host, \"group/\" + group.key));"));
    }

    @Test public void thePhoneReadsTheGroupFromTheCoresViewOrTheRawLabel() throws Exception {
        org.json.JSONArray panes = new org.json.JSONArray("[{\"id\":\"t2\",\"role\":\"pm\",\"group\":\"herdr\"},"
                + "{\"id\":\"t3\",\"labels\":{\"role\":\"pm\",\"herdr.group\":\"agents\"}},{\"id\":\"t4\",\"role\":\"pm\"}]");
        List<FleetTree.Member> members = FleetPanes.members(null, null, panes, FleetTree.Member::new);
        assertEquals(Arrays.asList("herdr", "agents", ""),
                Arrays.asList(members.get(0).group, members.get(1).group, members.get(2).group));
    }

    @Test public void theSidebarGroupsPmsByRepoWithTheirCheckoutBelow() {
        FleetTree.Member deacon = label(m("t3", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member hm = label(m("t67", "hm", "home-manager", 1, 0, "/c/hm", "working"), "pm", "home-manager");
        FleetTree.Member hypr = label(m("t4m", "hy", "hypr2d", 2, 0, "/wt/hypr", "idle"), "pm", "hypr2d");
        FleetTree.Member botd = label(m("t5t", "hm", "home-manager", 1, 4, "/c", "blocked"), "pm", "botd"); // outside git
        FleetTree.Member stray = m("t9", "x", "scratch", 3, 0, "/tmp/x", ""); // a shell outside git
        FleetTree.Member kept = m("t8", "k", "", 4, 0, "/c/hm/sub", ""); // a shell in the repo
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/hm", "/c/hm/.git", "/c/hm", "main"},
                {"/wt/hypr", "/c/hm/.git", "/wt/hypr", "hypr"},
                {"/c/hm/sub", "/c/hm/.git", "/c/hm", "main"}, {"/c"}, {"/tmp/x"}},
                "/c/hm/.git", "/c/hm=main", "/wt/hypr=hypr", "/wt/idle=idle"), 200);
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(deacon, hm, hypr, botd, stray, kept), git);
        FleetTree.PmTree tree = FleetTree.pmTree(fleet);
        assertSame(deacon, tree.deacon);
        // One row per PM, by project name; the repo (or worktree) is the PM's second line.
        assertEquals(Arrays.asList("botd", "home-manager", "hypr2d"), pmNames(tree));
        assertEquals(2, tree.repos.size());
        assertEquals("hm", tree.repos.get(0).name);
        assertEquals("2 projects", tree.repos.get(0).countLabel());
        assertEquals("botd", tree.repos.get(1).name);
        assertEquals("1 project", tree.repos.get(1).countLabel());
        assertEquals(Arrays.asList("c", "hm · main", "⑂ hypr"),
                Arrays.asList(tree.pms.get(0).where, tree.pms.get(1).where, tree.pms.get(2).where));
        // Blocked is on the row itself (botd's PM), not in a separate list.
        assertTrue(tree.pms.get(0).blocked());
        assertFalse(tree.pms.get(1).blocked());
        // The repo's unopened worktrees stay with ONE owner (offered from its PM's menu).
        assertEquals(Arrays.asList("/wt/idle"), closedPaths(tree.pms.get(1).project));
        assertTrue(tree.pms.get(2).project.closed.isEmpty());
        // Loose shells are kept under their repo or Outside git.
        assertTrue(tree.otherMembers.isEmpty());
        assertEquals(Arrays.asList("t8"), ids(tree.repos.get(0).loose.get(0).members));
        assertEquals(Arrays.asList("t9"), ids(tree.outsideLoose.get(0).members));
        assertFalse(tree.othersBlocked());
    }

    private static List<String> sections(FleetTree.PmTree tree, boolean folded) {
        List<String> out = new ArrayList<>();
        for (FleetTree.Section s : FleetTree.sections(tree)) {
            out.add(s.kind + " " + s.title + " [" + s.meta(folded) + "] " + s.railFold() + " " + s.foldKind()
                    + " " + s.foldedAtRest());
        }
        return out;
    }

    @Test public void theSectionsRunGroupsThenRepositoriesThenTheNonemptyFootGroups() {
        FleetTree.Member deacon = label(m("t3", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member hm = label(m("t67", "hm", "home-manager", 1, 0, "/c/hm", "working"), "pm", "home-manager");
        FleetTree.Member factory = label(m("t2", "f", "factory", 2, 0, "/c/f", "idle"), "pm", "factory");
        factory.group = FleetTree.groupName("herdr");
        FleetTree.Member shell = m("t30", "sl", "scratch", 3, 0, "/tmp/x", ""); // a shell outside git
        FleetTree.Member stray = m("t40", "", "", 9, 0, "/x", "blocked"); // an agent with no place
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/hm", "/c/hm/.git", "/c/hm", "main"}, {"/c/f"}, {"/tmp/x"}},
                "/c/hm/.git", "/c/hm=main"), 200);
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(deacon, hm, factory, shell, stray), git));
        assertEquals(Arrays.asList(
                "GROUP herdr [1 project] group/herdr GROUP false",
                "REPO hm [1 project] repo/" + tree.repos.get(0).key + " REPO false",
                "OUTSIDE Outside git [1] outside:open OUTSIDE true",
                "OTHERS Other agents [! 1] other-agents:open OTHERS true"), sections(tree, false));
        // Folded, a repository shows its totals beside its count, as its label does.
        assertEquals(tree.repos.get(0).label(true), FleetTree.sections(tree).get(1).meta(true));
    }

    @Test public void aGroupedPmIsInTheSectionsHomeAndTheRailBothDraw() {
        // A PM labelled herdr.group leaves its repository for its group: the group is the only
        // place it is drawn, on Home as on the rail (Home once skipped the groups and lost it).
        FleetTree.Member pm = label(m("t2", "f", "factory", 1, 0, "/c/f", "idle"), "pm", "factory");
        pm.group = FleetTree.groupName("herdr");
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(pm), null));
        List<String> drawn = new ArrayList<>();
        for (FleetTree.Section section : FleetTree.sections(tree)) {
            if (section.repo == null) continue;
            for (FleetTree.PmRow row : section.repo.projects) drawn.add(section.kind + " " + section.title + ": " + row.name());
        }
        assertEquals(Arrays.asList("GROUP herdr: factory"), drawn);
    }

    /** Groups agents (teammate) and herdr (factory, the newest; newpm; aswap, the oldest). */
    private static List<FleetTree.Member> grouped() {
        FleetTree.Member factory = label(m("t2", "f", "factory", 1, 0, "/c/f", "idle"), "pm", "factory");
        FleetTree.Member aswap = label(m("t6", "a", "aswap", 2, 0, "/c/a", "idle"), "pm", "aswap");
        FleetTree.Member newpm = label(m("t5", "n", "newpm", 3, 0, "/c/n", "idle"), "pm", "newpm");
        FleetTree.Member teammate = label(m("t7", "g", "teammate", 4, 0, "/c/g", "idle"), "pm", "teammate");
        factory.group = aswap.group = newpm.group = "herdr";
        teammate.group = "agents";
        factory.createdMs = 30;
        aswap.createdMs = 10;
        newpm.createdMs = 20;
        return Arrays.asList(factory, aswap, newpm, teammate);
    }

    private static List<String> drawn(FleetTree.PmTree tree) {
        List<String> out = new ArrayList<>();
        for (FleetTree.Section section : FleetTree.sections(tree)) {
            List<FleetTree.PmRow> rows = section.repo != null ? section.repo.projects
                    : section.kind == FleetTree.Section.Kind.OUTSIDE ? tree.outside : new ArrayList<>();
            for (FleetTree.PmRow row : rows) out.add(section.title + ": " + row.name());
        }
        return out;
    }

    private static final String CUSTOM =
            "{\"repos\":[],\"projects\":{},\"groups\":[\"herdr\"],\"grouped\":{\"herdr\":[\"factory\",\"newpm\",\"aswap\"]}}";
    private static final List<String> IN_CUSTOM = Arrays.asList("herdr: factory", "herdr: newpm", "herdr: aswap", "agents: teammate");
    private static final List<String> IN_NONE = Arrays.asList("agents: teammate", "herdr: aswap", "herdr: newpm", "herdr: factory");

    private static List<String> drawnIn(org.json.JSONObject order) {
        FleetTree.Fleet fleet = FleetTree.build(grouped(), null);
        fleet.order = order;
        return drawn(FleetTree.pmTree(fleet));
    }

    @Test public void theLastOrderReadPlacesTheGroupsAndTheirPmsAndAPollWithoutOneKeepsIt() throws Exception {
        assertEquals("no order: groups by name, PMs by birth", IN_NONE, drawnIn(null));
        // One view's orders: a poll with Wolf's order, then the same again, then one without (its read failed).
        HostOrders orders = new HostOrders();
        orders.read("laptop", "rev-1", new org.json.JSONObject(CUSTOM));
        assertEquals(IN_CUSTOM, drawnIn(orders.of("laptop", "rev-1")));
        orders.read("laptop", "rev-1", new org.json.JSONObject(CUSTOM));
        assertEquals("steady", IN_CUSTOM, drawnIn(orders.of("laptop", "rev-1")));
        orders.read("laptop", "rev-1", FleetTree.orderOf(new org.json.JSONObject().put("panes", new org.json.JSONArray())
                .put("projects_order", org.json.JSONObject.NULL)));
        assertEquals("a poll without one keeps it", IN_CUSTOM, drawnIn(orders.of("laptop", "rev-1")));
        // A machine the rail mirrors: its reply's order, read on the revision the mirror connected on.
        HostSampling.Reply mirrored = HostSampling.Reply.read(new org.json.JSONObject()
                .put("panes", new org.json.JSONArray().put(new org.json.JSONObject().put("id", "t1")))
                .put("projects_order", new org.json.JSONObject(CUSTOM)));
        HostOrders.Seen seen = new HostOrders.Seen("rev-9", mirrored.order);
        orders.read("server", seen.revision, seen.order);
        assertEquals(IN_CUSTOM, drawnIn(orders.of("server", "rev-9")));
        assertNull("another machine's is its own", orders.of("desk", "rev-1"));
        assertNull(FleetTree.orderOf(new org.json.JSONObject()));
        assertNull(FleetTree.orderOf(null));
    }

    @Test public void aStoredFoldKeyEndingInOpenKeepsItsMeaningOnEachView() {
        // The rail's old rule: a key ending ":open" starts folded and its presence opens it.
        java.util.Set<String> stored = new java.util.HashSet<>();
        assertTrue(FleetTree.railFolded("h/fleet/repo/app:open", stored));
        assertFalse(FleetTree.railFolded("h/fleet/repo/app", stored));
        stored.add("h/fleet/repo/app:open");
        stored.add("h/fleet/repo/app");
        assertFalse("a stored repo/app:open still opens it", FleetTree.railFolded("h/fleet/repo/app:open", stored));
        assertTrue(FleetTree.railFolded("h/fleet/repo/app", stored));
        // A repository and a group named so: the same key, and Home starts them as the rail does.
        FleetTree.Member app = label(m("t2", "a", "app", 1, 0, "/c/app:open", "idle"), "pm", "app");
        FleetTree.Member queue = label(m("t3", "q", "queue", 2, 0, "/c/q", "idle"), "pm", "queue");
        queue.group = "queue:open";
        FleetTree.Member herdr = label(m("t4", "h", "herdr", 3, 0, "/c/h", "idle"), "pm", "herdr");
        herdr.group = "herdr";
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {
                {"/c/app:open", "/c/app:open/.git", "/c/app:open", "main"}, {"/c/q"}, {"/c/h"}},
                "/c/app:open/.git", "/c/app:open=main"), 200);
        List<String> shown = new ArrayList<>();
        for (FleetTree.Section section : FleetTree.sections(FleetTree.pmTree(FleetTree.build(Arrays.asList(app, queue, herdr), git)))) {
            assertEquals(FleetTree.foldedAtRest(section.railFold()), section.foldedAtRest());
            shown.add(section.railFold() + " " + section.foldedAtRest() + " home " + section.foldedAtRestOnHome());
        }
        // Home's repositories keep Home's own default (open), as they always had; its group headings,
        // new there, start as the rail's do.
        assertTrue(shown.toString(), shown.contains("repo/app:open true home false"));
        assertTrue(shown.toString(), shown.contains("group/queue:open true home true"));
        assertTrue(shown.toString(), shown.contains("group/herdr false home false"));
    }

    @Test public void aLabelAloneChangesWhatPlacesAMemberAndAnEmptiedGroupGoes() {
        List<FleetTree.Member> members = grouped();
        FleetTree.Member teammate = members.get(3);
        String before = teammate.placement();
        teammate.group = "crew";
        String renamed = teammate.placement();
        assertFalse("renamed", before.equals(renamed));
        teammate.group = "";
        String cleared = teammate.placement();
        assertFalse("cleared", renamed.equals(cleared));
        FleetTree.Member plain = label(m("t8", "p", "plain", 5, 0, "/c/p", "idle"), "pm", "plain");
        String unlabelled = plain.placement();
        plain.group = "herdr";
        assertFalse("added", unlabelled.equals(plain.placement()));
        // The last member's label cleared: its group is no longer drawn, and it is drawn once, elsewhere.
        List<String> rows = drawn(FleetTree.pmTree(FleetTree.build(members, null)));
        for (String row : rows) assertFalse(row, row.startsWith("agents:"));
        int teammates = 0;
        for (String row : rows) if (row.endsWith(": teammate")) teammates++;
        assertEquals(1, teammates);
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void homeDrawsAGroupsPmsAsTheRailDoes() {
        String body = SourceText.section(SourceText.of("HomeActivity"), "private List<Row> bodyRows(", "return rows;");
        String home = SourceText.code(body.substring(body.indexOf("for (FleetTree.Section section : FleetTree.sections(tree)) {")));
        assertTrue(home.contains("case GROUP:\n"
                + "                    for (FleetTree.PmRow pm : section.repo.projects) group.kids.add(pmRow(machine, pm));"));
        // No continue in the loop, no test of a section's kind, and each one's rows added whole.
        assertFalse(home.contains("continue"));
        assertFalse(home.contains("section.kind =="));
        assertFalse(home.contains("Kind.GROUP"));
        assertEquals(1, home.split("rows\\.add\\(", -1).length - 1);
        assertTrue(home.contains("                    break;\n            }\n            rows.add(group);\n        }\n"));
        String rail = SourceText.of("RailController");
        int at = rail.indexOf("for (FleetTree.Section section : FleetTree.sections(tree)) {");
        String loop = SourceText.code(rail.substring(at, rail.indexOf("private static String railCheckoutKey(", at)));
        assertTrue(loop.contains("case GROUP:\n"
                + "                    for (FleetTree.PmRow pm : section.repo.projects) railPm("));
        assertEquals("only a folded section skips its rows", 1, loop.split("continue", -1).length - 1);
        assertTrue(loop.contains("if (folded) continue;"));
        // Both read a section's fold by the rail's old rule (FleetTree.railFolded, foldedAtRest).
        assertTrue(loop.contains("String key = railKey(host, section.railFold());\n            boolean folded = railFolded(key);"));
        assertTrue(rail.contains("return FleetTree.railFolded(foldKey, collapsedRepos());"));
        assertTrue(home.contains("group.foldedByDefault = section.foldedAtRestOnHome();"));
    }

    // Source-text pin: docs/source-pins.md, "fleet". Wiring, needs a device test.
    @Test public void homeDrawsInTheViewsOrderAndRedrawsWhenItOrAPlacementChanges() {
        // Each view keeps its own HostOrders, read on the connection's revision and drawn on the profile's.
        String home = SourceText.of("HomeActivity");
        assertTrue(home.contains("    private final HostOrders orders = new HostOrders();"));
        assertTrue(home.contains("fleet.order = orders.of(machine.host.id, machine.host.connectionRevision);\n        FleetTree.PmTree tree = FleetTree.pmTree(fleet);"));
        assertTrue(home.contains(".append(String.valueOf(orders.of(machine.host.id, machine.host.connectionRevision)))"));
        assertTrue(home.contains("                    machine.view = view;\n                    machine.liveHandle = handle;\n"
                + "                    orders.read(machine.host.id, machine.handleRevision, FleetTree.orderOf(view));"));
        assertTrue(home.contains("                    machine.handle = ready;\n                    machine.handleRevision = host.connectionRevision;"));
        assertTrue(home.contains("orders.seed(host.id, host.connectionRevision, entry.orderRevision, entry.order);"));
        assertTrue(home.contains("new HomeCache.Entry(machine.view, machine.gitText, machine.gitTruncated,\n"
                + "                        orders.of(machine.host.id, machine.host.connectionRevision), machine.host.connectionRevision)"));
        assertTrue(home.contains("orders.keepOnly(machines.keySet());"));
        assertTrue(home.contains(".append('\\t').append(agent.placement())"));
        String rail = SourceText.of("RailController");
        assertTrue(rail.contains("    private final HostOrders railOrders = new HostOrders();"));
        assertTrue(rail.contains("        if (live && current != null) railOrders.read(host.id, current.connectionRevision, current.projectsOrder);\n"
                + "        HostOrders.Seen mirrored = live || sample == null ? null : sample.order;\n"
                + "        if (mirrored != null) railOrders.read(host.id, mirrored.revision, mirrored.order);\n"
                + "        fleet.order = orderOf(host.id);"));
        assertTrue(rail.contains("        return railOrders.of(hostId, RemoteHostStore.connectionRevision(hostId));\n    }"));
        assertTrue(rail.contains("railOrders.keepOnly(savedIds);"));
        String gta = SourceText.of("GpuiTerminalActivity");
        assertTrue(gta.contains("current.projectsOrder = FleetTree.orderOf(state);"));
        assertTrue(gta.contains("                        sample.connectionRevision = host.connectionRevision;"));
        assertTrue(gta.contains("                    sample.order = new HostOrders.Seen(sample.connectionRevision, reply.order);"));
        // No order is shared between the views.
        assertFalse(SourceText.of("FleetPanes").contains("projects_order") || SourceText.of("FleetPanes").contains("Orders"));
    }

    @Test public void emptyFootGroupsAreLeftOut() {
        FleetTree.Member pm = label(m("t1", "a", "app", 0, 0, "/w/app", "idle"), "pm", "app");
        FleetTree.GitLook git = FleetTree.parseGitLook(look(new String[][] {{"/w/app", "/w/app/.git", "/w/app", "main"}},
                "/w/app/.git", "/w/app=main"), 200);
        List<FleetTree.Section> only = FleetTree.sections(FleetTree.pmTree(FleetTree.build(Arrays.asList(pm), git)));
        assertEquals(1, only.size());
        assertEquals(FleetTree.Section.Kind.REPO, only.get(0).kind);
    }

    @Test public void blockedWorkBubblesToItsPmAndTheDeacon() {
        FleetTree.Member deacon = label(m("t3", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member helper = m("t5", "d", "deacon", 0, 1, "/h", "blocked");
        FleetTree.Member worker = label(m("t1", "a", "app", 1, 1, "/w/app", "error"), "worker", "app");
        FleetTree.Member pm = label(m("t2", "a", "app", 1, 0, "/w/app", "idle"), "pm", "app");
        FleetTree.Member idle = label(m("t4", "b", "web", 2, 0, "/w/web", "idle"), "pm", "web");
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(worker, idle, pm, deacon, helper), null));
        assertTrue(tree.deaconBlocked());
        assertEquals(Arrays.asList("app", "web"), pmNames(tree));
        assertTrue(tree.pms.get(0).blocked());
        assertFalse(tree.pms.get(1).blocked());
        assertTrue(FleetTree.blocked(worker));
        assertFalse(FleetTree.blocked(pm));
    }

    @Test public void workersNestUnderTheirPmByParentAcrossCheckouts() {
        FleetTree.Member pm = label(m("t1", "a", "app", 0, 0, "/w/app", "idle"), "pm", "app");
        FleetTree.Member fix = label(m("t2", "b", "fix", 1, 0, "/h/.herdr/worktrees/app/fix", "working"), "worker", "app");
        fix.parent = "t1";
        // A sub-agent of that worker, in yet another space: one step deeper, not a sibling.
        FleetTree.Member sub = m("t3", "c", "sub", 2, 0, "/h/.herdr/worktrees/app/fix-sub", "working");
        sub.parent = "t2";
        FleetTree.Member loose = label(m("t4", "a", "app", 0, 1, "/w/app", "idle"), "worker", "app");
        // A parent loop never hides anyone.
        FleetTree.Member x = label(m("t5", "a", "app", 0, 2, "/w/app", "idle"), "worker", "app");
        FleetTree.Member y = label(m("t6", "a", "app", 0, 3, "/w/app", "idle"), "worker", "app");
        x.parent = "t6";
        y.parent = "t5";
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(y, x, loose, sub, fix, pm), null));
        assertEquals(1, tree.pms.size());
        FleetTree.PmRow row = tree.pms.get(0);
        assertSame(pm, row.pm);
        List<String> roots = new ArrayList<>();
        for (FleetTree.AgentNode node : row.workers) roots.add(node.member.id);
        assertEquals(Arrays.asList("t4", "t5", "t6", "t2"), roots);
        FleetTree.AgentNode fixNode = row.workers.get(3);
        assertEquals("⑂ fix", fixNode.where);
        assertEquals(Arrays.asList("t3"), Collections.singletonList(fixNode.children.get(0).member.id));
        assertEquals("⑂ fix-sub", fixNode.children.get(0).where);
        assertTrue(tree.others.isEmpty());
    }

    @Test public void onlyLabelledProjectsLeadARowAndEveryTerminalIsShownOnce() {
        FleetTree.Member deacon = label(m("t1", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member helper = m("t2", "d", "deacon", 0, 1, "/h", "working");
        FleetTree.Member pm = label(m("t10", "a", "Zeta", 1, 0, "/w/zeta", "idle"), "pm", "Zeta");
        FleetTree.Member worker = label(m("t11", "a", "Zeta", 1, 1, "/w/zeta", "working"), "worker", "Zeta");
        // Labelled workers whose PM is gone keep their project's row ("no PM").
        FleetTree.Member orphan = label(m("t20", "b", "alpha", 2, 0, "/w/alpha", "working"), "worker", "alpha");
        // An unlabelled agent in its own repo is not a PM: it goes under Other terminals.
        FleetTree.Member unlabelled = m("t30", "c", "notes", 3, 0, "/w/notes", "idle");
        FleetTree.Member shell = m("t31", "c", "notes", 3, 1, "/w/notes", "");
        FleetTree.Member another = label(m("t40", "e", "misc", 4, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member stray = m("t50", "", "", 9, 0, "/x", "working");
        // A bare shell with no space, role or status is a terminal too.
        FleetTree.Member bare = m("t60", "", "", 9, 1, "/x", "");
        List<FleetTree.Member> all = Arrays.asList(bare, stray, another, shell, unlabelled, orphan, worker, pm, helper,
                deacon);
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(all, null));
        // Case-insensitive by name: alpha before Zeta.
        assertEquals(Arrays.asList("alpha", "Zeta"), pmNames(tree));
        assertNull(tree.pms.get(0).pm);
        assertEquals(Arrays.asList("t20"), ids(FleetTree.flatten(tree.pms.get(0).workers)));
        assertSame(pm, tree.pms.get(1).pm);
        assertEquals(Arrays.asList("t40", "t50"), ids(tree.otherMembers));
        assertEquals(2, tree.outside.size());
        assertEquals(Arrays.asList("t60"), ids(tree.outsideLoose.get(0).members));
        List<String> shown = new ArrayList<>();
        shown.add(tree.deacon.id);
        shown.addAll(ids(tree.helpers));
        for (FleetTree.PmRow row : tree.allProjects) {
            if (row.pm != null) shown.add(row.pm.id);
            shown.addAll(ids(FleetTree.flatten(row.workers)));
        }
        for (FleetTree.RepoRow repo : tree.repos) for (FleetTree.SpaceNode node : repo.loose) shown.addAll(ids(node.members));
        for (FleetTree.SpaceNode node : tree.outsideLoose) shown.addAll(ids(node.members));
        shown.addAll(ids(FleetTree.flatten(tree.others)));
        Collections.sort(shown);
        List<String> every = ids(all);
        Collections.sort(every);
        assertEquals(every, shown);
        // At rest: the Deacon and the PMs only.
        assertEquals(Arrays.asList("t1", "t10"), ids(FleetTree.shownByDefault(FleetTree.build(all, null))));
    }

    private static final FleetTree.GitLook REPO = FleetTree.parseGitLook(look(new String[][] {
            {"/w/repo", "/w/repo/.git", "/w/repo", "main"}}, "/w/repo/.git", "/w/repo=main", "/w/fix=fix"), 200);

    private static List<String> catalogPaths(List<FleetTree.Project> catalogs) {
        List<String> out = new ArrayList<>();
        for (FleetTree.Project p : catalogs) out.addAll(closedPaths(p));
        return out;
    }

    @Test public void aPmOffersItsRepoWorktreesEvenWhenAnInferredProjectOwnsTheCatalog() {
        FleetTree.Member pm = label(m("t1", "s1", "feature", 0, 0, "/w/repo", "idle"), "pm", "feature");
        FleetTree.PmTree alone = FleetTree.pmTree(FleetTree.build(Collections.singletonList(pm), REPO));
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(alone.pms.get(0).catalogs));
        // An unlabelled agent in a space named after the repo becomes the catalog's owner
        // (repoOwner), but its project has no row: the PM working in that repo offers it.
        FleetTree.Member inferred = m("t2", "s2", "repo", 1, 0, "/w/repo", "working");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(pm, inferred), REPO);
        assertEquals(Arrays.asList("/w/fix"), closedPaths(project(fleet, "repo")));
        FleetTree.PmTree tree = FleetTree.pmTree(fleet);
        assertEquals(Arrays.asList("feature"), pmNames(tree));
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(tree.pms.get(0).catalogs));
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(tree.repos.get(0).catalogs));
        assertTrue(tree.otherMembers.isEmpty());
        assertEquals(2, tree.repos.get(0).projects.size());
    }

    @Test public void aProjectWithWorkersButNoPmOffersItsCatalogOnItsOwnRow() {
        FleetTree.Member worker = label(m("t1", "s1", "repo", 0, 0, "/w/repo", "working"), "worker", "repo");
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Collections.singletonList(worker), REPO));
        assertEquals(1, tree.pms.size());
        assertNull(tree.pms.get(0).pm);
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(tree.pms.get(0).catalogs));
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(tree.repos.get(0).catalogs));
    }

    @Test public void aCatalogWithoutALabelledPmStaysUnderItsRepo() {
        FleetTree.Member inferred = m("t2", "s2", "repo", 0, 0, "/w/repo", "working");
        FleetTree.Member elsewhere = label(m("t1", "s1", "web", 1, 0, "/w/web", "idle"), "pm", "web");
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(inferred, elsewhere), REPO));
        assertEquals(Arrays.asList("web"), pmNames(tree));
        assertTrue(tree.pms.get(0).catalogs.isEmpty());
        assertEquals(Arrays.asList("/w/fix"), catalogPaths(tree.repos.get(0).catalogs));
    }

    @Test public void aCheckoutIsOneShortLine() {
        FleetTree.SpaceNode wt = new FleetTree.SpaceNode("/h/.herdr/worktrees/app/fix");
        wt.worktree = true;
        wt.name = "fix";
        assertEquals("⑂ fix", FleetTree.where(wt, "app"));
        wt.branch = "wolf/fix";
        assertEquals("⑂ wolf/fix", FleetTree.where(wt, "app"));
        FleetTree.SpaceNode main = new FleetTree.SpaceNode("/w/app");
        main.name = "app";
        main.repo = "/w/app/.git";
        main.branch = "main";
        assertEquals("main", FleetTree.where(main, "app"));
        assertEquals("app · main", FleetTree.where(main, "billing"));
        main.branch = "";
        assertEquals("", FleetTree.where(main, "app"));
        FleetTree.SpaceNode plain = new FleetTree.SpaceNode("space:s");
        plain.name = "scratch";
        assertEquals("scratch", FleetTree.where(plain, ""));
        assertEquals("", FleetTree.where(null, ""));
    }

    @Test public void projectsStartFoldedNothingOpensAtStartupAndAManualFoldIsKept() {
        FleetTree.Folds folds = new FleetTree.Folds(new HashSet<>());
        assertTrue(folds.folded("hm"));
        assertTrue(folds.folded("botd"));
        // Startup: the active worker's project is not opened.
        assertFalse(folds.focusSeen("t6m", Arrays.asList("hm")));
        assertTrue(folds.folded("hm"));
        // Wolf opens and folds by hand.
        folds.toggle("botd");
        assertFalse(folds.folded("botd"));
        // Moving to another window later opens its project once...
        assertTrue(folds.focusSeen("t5h", Arrays.asList("hm")));
        assertFalse(folds.folded("hm"));
        // ...and a fold made after that is kept while the focus stays.
        folds.toggle("hm");
        assertFalse(folds.focusSeen("t5h", Arrays.asList("hm")));
        assertTrue(folds.folded("hm"));
        // The focused agent's project is found by PM or worker.
        FleetTree.Member pm = label(m("t1", "s", "app", 0, 0, "/w/app", "idle"), "pm", "app");
        FleetTree.Member w = label(m("t2", "s", "app", 0, 1, "/w/app-wt", "working"), "worker", "app");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(pm, w), null);
        assertEquals("app", FleetTree.projectOf(fleet, "t2").name);
        assertEquals("app", FleetTree.projectOf(fleet, "t1").name);
        assertNull(FleetTree.projectOf(fleet, "t9"));
    }

    @Test public void aLabelledPmOutsideGitHasItsOwnRowAnUnlabelledOneDoesNot() {
        // project "phone", PM t2x in ~/Config (not a git repo).
        FleetTree.Member phone = label(m("t2x", "hm", "home-manager", 0, 3, "/c", "working"), "pm", "phone");
        FleetTree.Member loose = m("t9", "n", "notes", 1, 0, "/notes", "idle"); // unlabelled agent, no git
        FleetTree.GitLook git = FleetTree.parseGitLook("P\t/c\nP\t/notes\n", 200);
        FleetTree.PmTree tree = FleetTree.pmTree(FleetTree.build(Arrays.asList(phone, loose), git));
        assertEquals(Arrays.asList("phone"), pmNames(tree));
        assertSame(phone, tree.pms.get(0).pm);
        assertEquals("c", tree.pms.get(0).where);
        assertTrue(tree.otherMembers.isEmpty());
        assertSame(loose, tree.outside.get(0).pm);
    }

    @Test public void pickingAComputerResolvesToItsExactDeaconOrToStart() {
        // One computer: two deacon candidates; the canonical (oldest) one is focused.
        FleetTree.Member older = label(m("t6k", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        older.createdMs = 10;
        FleetTree.Member newer = label(m("t9", "d", "deacon", 0, 1, "/h", "working"), "deacon", "");
        newer.createdMs = 20;
        FleetTree.Member pm = label(m("t67", "hm", "home-manager", 1, 0, "/c", "working"), "pm", "home-manager");
        assertSame(older, FleetTree.pickTarget(Arrays.asList(newer, pm, older)));
        // Another computer with no Deacon: no target, the picker shows Start Deacon.
        List<FleetTree.Member> none = Arrays.asList(pm);
        assertNull(FleetTree.pickTarget(none));
        assertEquals(FleetTree.DeaconAction.START,
                FleetTree.deaconAction(true, FleetTree.pickTarget(none), false));
    }

    @Test public void anOfflineComputerOrAStaleDeaconIsNeverFocused() {
        FleetTree.Member cached = label(m("t6k", "d", "deacon", 0, 0, "/h", "idle"), "deacon", "");
        FleetTree.Member pm = label(m("t67", "hm", "home-manager", 1, 0, "/c", "working"), "pm", "home-manager");
        // Offline or disconnected: the cached list still holds a Deacon, but it is not focused or offered.
        assertEquals(FleetTree.Pick.OFFLINE, FleetTree.pick(false, Arrays.asList(cached, pm)));
        assertEquals(FleetTree.DeaconAction.NONE, FleetTree.deaconAction(false, cached, false));
        // Online, but the cached Deacon is not among the live terminals now: Start Deacon, no focus.
        assertEquals(FleetTree.Pick.START, FleetTree.pick(true, Arrays.asList(pm)));
        // Online and live: focus exactly it.
        assertEquals(FleetTree.Pick.FOCUS, FleetTree.pick(true, Arrays.asList(cached, pm)));
        assertSame(cached, FleetTree.pickTarget(Arrays.asList(cached, pm)));
    }

    @Test public void shellOnlySpacesAndSpacelessAgentsStayVisible() {
        FleetTree.Member shell = m("t1", "s1", "scratch", 0, 0, "/h", "");
        FleetTree.Member loose = m("t2", "loose", "", 0, 0, "/h", "working");
        FleetTree.Member agent = m("t3", "s2", "app", 1, 0, "/w/app", "idle");
        FleetTree.Fleet fleet = FleetTree.build(Arrays.asList(shell, loose, agent), null);
        assertEquals(1, fleet.loose.size());
        assertEquals(Arrays.asList("t1"), ids(fleet.loose.get(0).members));
        assertEquals(Arrays.asList("t2"), ids(fleet.others));
        Set<String> shown = new HashSet<>(ids(fleet.others));
        for (FleetTree.SpaceNode n : fleet.loose) shown.addAll(ids(n.members));
        for (FleetTree.Project p : fleet.projects) {
            if (p.pm != null) shown.add(p.pm.id);
            for (FleetTree.SpaceNode n : p.entries) shown.addAll(ids(n.members));
        }
        assertEquals(new HashSet<>(Arrays.asList("t1", "t2", "t3")), shown);
    }

    @Test public void porcelainParsesDetachedAndBranches() {
        List<FleetTree.GitWorktree> list = FleetTree.parsePorcelain(
                "worktree /a\nHEAD 1\nbranch refs/heads/main\n\nworktree /b c\nHEAD 2\ndetached\n", 10);
        assertEquals(2, list.size());
        assertEquals("main", list.get(0).branch);
        assertEquals("/b c", list.get(1).path);
        assertEquals("", list.get(1).branch);
    }
}
