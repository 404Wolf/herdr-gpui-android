package dev.herdr.android;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One computer's Fleet tree (Deacon › projects/PM › main and worktree rows ›
 * workers), per the desktop's Fleet tree contract v1/v1.1 (spaces-wolf). It is
 * built per core connection, so agents of two computers never share a Deacon.
 * The sidebar draws {@link #pmTree}: the Deacon and projects grouped by repo, with each
 * checkout reduced to a terminal's second line. Plain data in, plain data
 * out: tested without Android.
 */
final class FleetTree {
    private FleetTree() { }

    /** One terminal of this computer, as Home knows it. */
    static class Member {
        String id = "", title = "", status = "", space = "", spaceName = "", tab = "";
        String role = "", project = "", parent = "", kind = "", cwd = "", msg = "", waitKind = "";
        /**
         * Its hc name ("phone-rail") and the factory's task= and helper= labels:
         * what the row calls it (AgentNames), never its id.
         */
        String name = "", task = "", helper = "";
        /**
         * A PM's sidebar group: its herdr.group label, else its older group=
         * label (factory-r8f.6, -r8f.8: herdr.group ?? group); "" when it has none.
         */
        String group = "";
        /** Its older group= label, which a drop never clears ("" none). */
        String oldGroup = "";

        /**
         * What places it in the tree: role, project, parent, folder and group. A view keyed on
         * what it draws includes this, so a change to any of them (a label alone) redraws.
         */
        String placement() {
            return role + '\t' + project + '\t' + parent + '\t' + cwd + '\t' + group;
        }
        /** Tells it from another agent here with the same name: its folder, or "2" (AgentNames.disambiguate). */
        String nameNote = "";
        /** The foreground program's name, when the core says ("" when unknown). */
        String program = "";
        long statusMs, createdMs;
        int spaceIndex = Integer.MAX_VALUE, tabIndex = Integer.MAX_VALUE;

        /** Agents report a status or carry a harness or role; a bare shell does not. */
        boolean isAgent() {
            return !status.isEmpty() || !kind.isEmpty() || !role.isEmpty();
        }

        boolean hasSpace() {
            return !space.isEmpty() && !"loose".equals(space);
        }
    }

    /** What git says of one folder: its repo (common dir), checkout top and branch. */
    static final class Place {
        final String common, top, branch;
        /** Optional bounded counts: null is unknown, zero is a resolved no-ahead/no-behind answer. */
        final Integer ahead, behind;
        Place(String common, String top, String branch) {
            this(common, top, branch, null, null);
        }
        Place(String common, String top, String branch, Integer ahead, Integer behind) {
            this.common = trimSlash(common);
            this.top = trimSlash(top);
            this.branch = branch == null ? "" : branch;
            this.ahead = ahead;
            this.behind = behind;
        }
    }

    /** One `git worktree list --porcelain` entry. */
    static final class GitWorktree {
        final String path, branch;
        final boolean bare, prunable;
        GitWorktree(String path, String branch, boolean bare, boolean prunable) {
            this.path = trimSlash(path);
            this.branch = branch == null ? "" : branch;
            this.bare = bare;
            this.prunable = prunable;
        }
    }

    /** One machine's git answers: folder → place, repo common dir → its worktrees. */
    static final class GitLook {
        final Map<String, Place> places = new HashMap<>();
        final Map<String, List<GitWorktree>> repos = new HashMap<>();
        /** Each repo's remote URL (origin's, else the first), by common dir; absent: none, or an older core. */
        final Map<String, String> remotes = new HashMap<>();
        final Set<String> outside = new HashSet<>();
        /** Repos whose worktree list was cut short; all of them when the whole answer was. */
        final Set<String> truncated = new HashSet<>();
        boolean allTruncated;
    }

    /** An agent and the agents that name it as parent within the same project. */
    static final class AgentNode {
        final Member member;
        /** Its checkout, as the row's second line ({@link #where}); "" when unknown. */
        String where = "";
        final List<AgentNode> children = new ArrayList<>();
        AgentNode(Member member) { this.member = member; }
    }

    /**
     * A main checkout or worktree row: every space pointing at the same
     * checkout merges into one row, with all of their agents.
     */
    static final class SpaceNode {
        final String key;
        String name = "", branch = "";
        boolean worktree;
        final List<String> spaces = new ArrayList<>();
        final List<Member> members = new ArrayList<>();
        final List<AgentNode> agents = new ArrayList<>();
        int order = Integer.MAX_VALUE;
        /** The git repo (common dir) this checkout belongs to, or "" outside git. */
        String repo = "";
        SpaceNode(String key) { this.key = key; }
    }

    static final class Project {
        final String name;
        Member pm;
        /** True when no agent is labelled pm and the lead was inferred from space/tab order. */
        boolean pmInferred;
        final List<SpaceNode> entries = new ArrayList<>();
        /** Every one of the repo's worktrees no space has open (the full catalog). */
        final List<GitWorktree> closed = new ArrayList<>();
        /** True when git's answer was cut short, so the list may miss some. */
        boolean closedIncomplete;
        /** The repo (git common dir) whose worktrees are listed, or "". */
        String repo = "";
        /** The PM's own checkout row (kept even when it held only the PM), for its second line. */
        SpaceNode pmRow;
        /** blocked, done, working, idle over the project's agents. */
        final int[] tally = new int[4];
        Project(String name) { this.name = name; }

        int agents() {
            int n = pm == null ? 0 : 1;
            for (SpaceNode entry : entries) n += entry.members.size();
            return n;
        }
    }

    static final class Fleet {
        private final GitLook git;
        private Fleet(GitLook git) { this.git = git; }
        /** The one canonical Deacon, or null: then Home offers "Start Deacon". */
        Member deacon;
        /** Unlabelled agents of the deacon's own space: its helpers. */
        final List<Member> helpers = new ArrayList<>();
        final List<Project> projects = new ArrayList<>();
        /** Spaces with no project: shown under "Spaces", never dropped. */
        final List<SpaceNode> loose = new ArrayList<>();
        /** Extra deacon candidates and terminals (agents or bare shells) with no space. */
        final List<Member> others = new ArrayList<>();
        /** Every terminal of this computer, in space/tab order. */
        final List<Member> all = new ArrayList<>();
        /** Wolf's order of this computer's groups, repos and PMs (its core doc projects.order), or null. */
        org.json.JSONObject order;
    }

    /** Unopened worktrees shown before "+N more"; a tap shows a page more. */
    static final int CLOSED_CAP = 30;
    /** Worktrees read per repo; past it the list says it is incomplete. */
    static final int PER_REPO = 5000;

    /** How many of a project's unopened worktrees to draw after {@code pages} taps on "+N more". */
    static int shownClosed(Project project, int pages) {
        long n = (long) CLOSED_CAP * (Math.max(0, pages) + 1);
        return (int) Math.min(project.closed.size(), n);
    }

    private static long created(Member m) {
        return m.createdMs <= 0 ? Long.MAX_VALUE : m.createdMs;
    }

    private static final Comparator<Member> PLACE = (a, b) -> {
        int c = Integer.compare(a.spaceIndex, b.spaceIndex);
        if (c == 0) c = Integer.compare(a.tabIndex, b.tabIndex);
        if (c == 0) c = Long.compare(created(a), created(b));
        return c != 0 ? c : a.id.compareTo(b.id);
    };

    /** Deacon tie-break: oldest created_ms, then space/tab order, then address. */
    private static final Comparator<Member> AGE = (a, b) -> {
        int c = Long.compare(created(a), created(b));
        return c != 0 ? c : PLACE.compare(a, b);
    };

    /** deacon, pm or worker; any other label value is treated as no role. */
    /** At most this many characters of a group's name. */
    static final int GROUP_CHARS = 40;

    /** A herdr.group label as a group's name: trimmed, plain and bounded, else "" (no group). */
    static String groupName(String value) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || "none".equals(v) || v.codePointCount(0, v.length()) > GROUP_CHARS) return "";
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) return "";
        }
        return v;
    }

    static String role(String value) {
        String v = value == null ? "" : value.trim();
        return v.equals("deacon") || v.equals("pm") || v.equals("worker") ? v : "";
    }

    private static final Set<String> SHELLS = new HashSet<>(Arrays.asList(
            "sh", "bash", "zsh", "fish", "dash", "ksh", "nu", "tcsh", "csh", "login"));

    /** False when a shell is in the foreground: the agent ended and its terminal was kept. */
    static boolean running(Member m) {
        String p = m.program.trim();
        if (p.startsWith("-")) p = p.substring(1);
        return p.isEmpty() || !SHELLS.contains(lastSegment(p));
    }

    static boolean deaconSpace(Member m) {
        return "deacon".equals(m.spaceName.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * The canonical Deacon: role=deacon (oldest, then order), else the first
     * unlabelled agent in a space named "deacon". The fallback applies only here.
     */
    static Member canonicalDeacon(List<? extends Member> members) {
        List<Member> labelled = new ArrayList<>();
        for (Member m : members) if ("deacon".equals(m.role)) labelled.add(m);
        if (!labelled.isEmpty()) return Collections.min(labelled, AGE);
        List<Member> fallback = new ArrayList<>();
        for (Member m : members) if (m.role.isEmpty() && m.isAgent() && deaconSpace(m)) fallback.add(m);
        return fallback.isEmpty() ? null : Collections.min(fallback, PLACE);
    }

    /** The folder git is asked about for a space: its first agent's, else any member's. */
    static String probe(List<? extends Member> spaceMembers) {
        for (Member m : spaceMembers) if (m.isAgent() && !m.cwd.isEmpty()) return trimSlash(m.cwd);
        for (Member m : spaceMembers) if (!m.cwd.isEmpty()) return trimSlash(m.cwd);
        return "";
    }

    static Fleet build(List<? extends Member> members, GitLook git) {
        if (git == null) git = new GitLook();
        Fleet fleet = new Fleet(git);
        List<Member> sorted = new ArrayList<>(members);
        Collections.sort(sorted, PLACE);
        fleet.deacon = canonicalDeacon(sorted);
        fleet.all.addAll(sorted);

        // A sub-agent without a place of its own takes its parent's (parent links are sparse).
        Map<String, Member> byId = new HashMap<>();
        for (Member m : sorted) byId.put(m.id, m);
        Map<String, String> adopted = new HashMap<>();
        for (Member m : sorted) {
            Member up = m;
            // A parent that is not listed ends the walk (null): the agent stays under Other agents.
            for (int hops = 0; hops < 8 && up != null && !up.hasSpace() && !up.parent.isEmpty(); hops++) {
                up = byId.get(up.parent);
            }
            if (!m.hasSpace() && up != null && up.hasSpace()) adopted.put(m.id, up.space);
        }
        // Spaces in order; agents without one go to Other agents, shells to checkout rows.
        Map<String, List<Member>> spaces = new LinkedHashMap<>();
        for (Member m : sorted) {
            if (m == fleet.deacon) continue;
            if ("deacon".equals(m.role)) { fleet.others.add(m); continue; }
            String space = m.hasSpace() ? m.space : adopted.get(m.id);
            // No space (nor a parent's to adopt): kept, shells too, so every terminal is listed once.
            if (space == null) {
                fleet.others.add(m);
                continue;
            }
            if (m.project.isEmpty() && m.role.isEmpty() && deaconSpace(m) && m.isAgent()) {
                if (fleet.deacon != null && fleet.deacon.space.equals(m.space)) fleet.helpers.add(m);
                else if (fleet.deacon != null && deaconSpace(fleet.deacon)) fleet.helpers.add(m);
                else fleet.others.add(m);
                continue;
            }
            spaces.computeIfAbsent(space, k -> new ArrayList<>()).add(m);
        }

        // Each AGENT's project, not each space's: a PM's workers are tabs in
        // its space, but two managers can share one space too (t67 for
        // home-manager and t5t for botd). In order: its own project label;
        // its parent's project (same computer); its space's label when that
        // space carries exactly one; its own repo (a linked worktree joins
        // its main checkout's project); the folder convention; its space's name.
        Map<String, String> spaceOfMember = new HashMap<>();
        Map<String, Set<String>> spaceLabels = new HashMap<>();
        List<Member> placed = new ArrayList<>();
        for (Map.Entry<String, List<Member>> entry : spaces.entrySet()) {
            Set<String> labels = new java.util.TreeSet<>();
            for (Member m : entry.getValue()) {
                spaceOfMember.put(m.id, entry.getKey());
                placed.add(m);
                if (!m.project.isEmpty()) labels.add(m.project);
            }
            spaceLabels.put(entry.getKey(), labels);
        }
        Collections.sort(placed, PLACE);
        Map<String, String> projectOf = new HashMap<>();
        for (Member m : placed) if (m.isAgent() || !m.project.isEmpty()) {
            String p = labelledProject(m, byId, spaceOfMember, spaceLabels, new HashSet<>());
            if (!p.isEmpty()) projectOf.put(m.id, p);
        }
        // Repos: the project of the agents on each repo's main checkout.
        Map<String, String> repoProject = new HashMap<>();
        for (Member m : placed) {
            if (!m.isAgent()) continue;
            Place own = git.places.get(trimSlash(m.cwd));
            if (own == null || own.common.isEmpty() || !own.top.equals(mainTop(own, git))) continue;
            if (!projectOf.containsKey(m.id)) projectOf.put(m.id, spaceTitle(spaces.get(spaceOfMember.get(m.id))));
            repoProject.putIfAbsent(own.common, projectOf.get(m.id));
        }
        for (Member m : placed) {
            if (!m.isAgent() || projectOf.containsKey(m.id)) continue;
            Place own = git.places.get(trimSlash(m.cwd));
            String name = "";
            if (own != null && !own.common.isEmpty()) {
                name = repoProject.containsKey(own.common) ? repoProject.get(own.common) : repoName(own.common);
            }
            if (name.isEmpty()) name = conventionRepo(Collections.singletonList(m));
            if (name.isEmpty()) name = spaceTitle(spaces.get(spaceOfMember.get(m.id)));
            if (!name.isEmpty()) projectOf.put(m.id, name);
        }
        // Shells follow their space when all its agents are in one project; else they stay loose.
        Map<String, Set<String>> spaceProjects = new HashMap<>();
        for (Member m : placed) {
            if (projectOf.containsKey(m.id)) {
                spaceProjects.computeIfAbsent(spaceOfMember.get(m.id), k -> new HashSet<>()).add(projectOf.get(m.id));
            }
        }
        for (Member m : placed) {
            if (projectOf.containsKey(m.id)) continue;
            Set<String> ps = spaceProjects.get(spaceOfMember.get(m.id));
            if (ps != null && ps.size() == 1) projectOf.put(m.id, ps.iterator().next());
        }

        // Groups: each project holds its own members only, so one physical
        // space can take part in several projects; every terminal is placed once.
        Map<String, Project> projects = new LinkedHashMap<>();
        Map<String, Map<String, SpaceNode>> entries = new HashMap<>();
        Map<String, SpaceNode> looseBySpace = new LinkedHashMap<>();
        // Every checkout some terminal (a PM too) is in: never listed as unopened.
        Set<String> open = new HashSet<>();
        Map<String, Integer> spaceOrder = new HashMap<>();
        for (String space : spaces.keySet()) spaceOrder.put(space, spaceOrder.size());
        for (Member m : placed) {
            String space = spaceOfMember.get(m.id);
            int at = spaceOrder.get(space);
            Place spacePlace = git.places.get(probe(spaces.get(space)));
            String name = projectOf.get(m.id);
            if (name == null) {
                Place own = git.places.get(trimSlash(m.cwd));
                Place use = own != null ? own : spacePlace;
                String convention = conventionTop(Collections.singletonList(m));
                String key = use != null && !use.top.isEmpty() ? use.top
                        : convention != null ? convention : "space:" + space;
                SpaceNode node = looseBySpace.get(key);
                if (node == null) {
                    looseBySpace.put(key, node = new SpaceNode(key));
                }
                open.add(node.key);
                fill(node, space, m, use, at, git);
                continue;
            }
            Project project = projects.get(name);
            if (project == null) projects.put(name, project = new Project(name));
            Map<String, SpaceNode> rows = entries.computeIfAbsent(name, k -> new LinkedHashMap<>());
            // Its OWN checkout first; the space's only when that space is this project's alone.
            Place own = git.places.get(trimSlash(m.cwd));
            Set<String> inSpace = spaceProjects.getOrDefault(space, Collections.emptySet());
            boolean spaceIsOurs = inSpace.size() <= 1;
            Place use = own != null ? own : spaceIsOurs ? spacePlace : null;
            String convention = conventionTop(Collections.singletonList(m));
            String key = own != null && !own.top.isEmpty() ? own.top
                    : convention != null ? convention
                    : use != null && !use.top.isEmpty() ? use.top : "space:" + space;
            SpaceNode node = rows.get(key);
            if (node == null) rows.put(key, node = new SpaceNode(key));
            fill(node, space, m, use, at, git);
            open.add(key);
        }
        fleet.loose.addAll(looseBySpace.values());

        for (Project project : projects.values()) {
            List<SpaceNode> rows = new ArrayList<>(entries.get(project.name).values());
            List<Member> all = new ArrayList<>();
            for (SpaceNode row : rows) all.addAll(row.members);
            Collections.sort(all, PLACE);
            for (Member m : all) {
                if ("pm".equals(m.role) && project.pm == null) project.pm = m;
            }
            // Infer only an unlabelled root agent, never a worker or its nested sub-agent.
            if (project.pm == null) {
                Set<String> ids = new HashSet<>();
                for (Member member : all) ids.add(member.id);
                for (Member m : all) {
                    if (m.role.isEmpty() && countedAgent(m) && !ids.contains(m.parent)) {
                        project.pm = m;
                        project.pmInferred = true;
                        break;
                    }
                }
            }
            // The repo listed: the PM's own; a PM outside git uses its own
            // members' repo, never another project's checkout.
            Place pmPlace = project.pm == null ? null : git.places.get(trimSlash(project.pm.cwd));
            if (pmPlace != null && !pmPlace.common.isEmpty()) project.repo = pmPlace.common;
            else {
                for (Member m : all) {
                    Place own = git.places.get(trimSlash(m.cwd));
                    if (own != null && !own.common.isEmpty()) { project.repo = own.common; break; }
                }
            }
            // Main checkout first, then worktrees, in space order.
            Set<String> tallied = new HashSet<>();
            Collections.sort(rows, (a, b) -> a.worktree != b.worktree ? (a.worktree ? 1 : 0) - (b.worktree ? 1 : 0)
                    : Integer.compare(a.order, b.order));
            for (SpaceNode row : rows) {
                if (project.pm != null && row.members.contains(project.pm)) project.pmRow = row;
                row.members.remove(project.pm);
                // A row that only held the PM is the PM row itself: no ghost checkout row.
                if (row.members.isEmpty()) continue;
                nest(row, project.pm);
                for (Member m : row.members) {
                    if (countedAgent(m) && tallied.add(m.id)) count(project.tally, m);
                }
                project.entries.add(row);
            }
            if (project.pm != null && countedAgent(project.pm) && tallied.add(project.pm.id)) {
                count(project.tally, project.pm);
            }
            fleet.projects.add(project);
        }
        for (SpaceNode node : fleet.loose) nest(node, null);
        // Each repo's unopened worktrees are listed once, under one owner
        // project, minus every checkout open anywhere on this computer.
        Set<String> listed = new HashSet<>();
        for (Project project : fleet.projects) {
            if (project.repo.isEmpty() || !listed.add(project.repo)) continue;
            closedWorktrees(repoOwner(fleet.projects, project.repo, git), git, open);
        }
        return fleet;
    }

    /** An agent's project from labels: its own, its parent's, its space's when unambiguous. */
    private static String labelledProject(Member m, Map<String, Member> byId, Map<String, String> spaceOf,
            Map<String, Set<String>> spaceLabels, Set<String> seen) {
        if (!m.project.isEmpty()) return m.project;
        if (!seen.add(m.id)) return "";
        Member parent = m.parent.isEmpty() ? null : byId.get(m.parent);
        if (parent != null && parent != m && !"deacon".equals(parent.role)) {
            String up = labelledProject(parent, byId, spaceOf, spaceLabels, seen);
            if (!up.isEmpty()) return up;
        }
        Set<String> labels = spaceLabels.get(spaceOf.get(m.id));
        return labels != null && labels.size() == 1 ? labels.iterator().next() : "";
    }

    private static void fill(SpaceNode node, String space, Member m, Place place, int order, GitLook git) {
        if (!node.spaces.contains(space)) node.spaces.add(space);
        node.members.add(m);
        node.order = Math.min(node.order, order);
        List<Member> one = Collections.singletonList(m);
        if (place != null && place.top.equals(node.key)) {
            if (node.branch.isEmpty()) node.branch = place.branch;
            if (node.repo.isEmpty()) node.repo = place.common;
            node.worktree = !place.top.equals(mainTop(place, git));
        } else if (conventionTop(one) != null && conventionTop(one).equals(node.key)) {
            node.worktree = true;
        }
        // A worktree row is named after its checkout; a main or plain row after its space.
        if (node.worktree) {
            node.name = lastSegment(node.key);
        } else if (node.name.isEmpty() && node.key.startsWith("space:") && !m.cwd.isEmpty()) {
            // Outside git in a space shared by projects: named by its folder, not the space.
            node.name = lastSegment(m.cwd);
        } else if (node.name.isEmpty()) {
            String title = spaceTitle(one);
            node.name = title.isEmpty() ? lastSegment(node.key) : title;
        }
    }

    /** The repo's main checkout: git's first worktree entry, else the common dir's parent. */
    private static String mainTop(Place place, GitLook git) {
        List<GitWorktree> list = git.repos.get(place.common);
        if (list != null && !list.isEmpty() && !list.get(0).bare) return list.get(0).path;
        return place.common.endsWith("/.git") ? place.common.substring(0, place.common.length() - 5) : "";
    }

    /** Agents nest under their parent when it is shown in the same row; the PM is the project row. */
    private static void nest(SpaceNode row, Member pm) {
        Collections.sort(row.members, PLACE);
        row.agents.addAll(nestAll(row.members, pm, Collections.emptyMap()));
    }

    /**
     * {@code members} in place order, each under its parent when that parent
     * is among them; the rest (the PM's own children among them) are roots.
     */
    private static List<AgentNode> nestAll(List<Member> members, Member pm, Map<Member, String> where) {
        List<Member> sorted = new ArrayList<>(members);
        Collections.sort(sorted, PLACE);
        Map<String, AgentNode> nodes = new LinkedHashMap<>();
        for (Member m : sorted) {
            AgentNode node = new AgentNode(m);
            node.where = where.getOrDefault(m, "");
            nodes.putIfAbsent(m.id, node);
        }
        Set<String> placed = new HashSet<>();
        for (AgentNode node : nodes.values()) {
            String parent = node.member.parent;
            AgentNode up = parent.isEmpty() || parent.equals(node.member.id) || pm != null && parent.equals(pm.id)
                    ? null : nodes.get(parent);
            // A parent cycle would hide both; only an ancestor chain that ends nests.
            if (up != null && !cycles(node.member, nodes)) { up.children.add(node); placed.add(node.member.id); }
        }
        List<AgentNode> roots = new ArrayList<>();
        for (AgentNode node : nodes.values()) if (!placed.contains(node.member.id)) roots.add(node);
        return roots;
    }

    private static boolean cycles(Member start, Map<String, AgentNode> nodes) {
        Set<String> seen = new HashSet<>();
        Member at = start;
        while (at != null && !at.parent.isEmpty()) {
            if (!seen.add(at.id)) return true;
            AgentNode up = nodes.get(at.parent);
            at = up == null ? null : up.member;
        }
        return false;
    }

    /**
     * The one project that lists a repo's unopened worktrees: the one named
     * after the repo, else the one whose PM works in the main checkout, else
     * the first in order. Other projects labelled onto that repo keep their
     * agents but never repeat the list.
     */
    static Project repoOwner(List<Project> projects, String repo, GitLook git) {
        Project first = null, onMain = null;
        String name = repoName(repo);
        for (Project p : projects) {
            if (!repo.equals(p.repo)) continue;
            if (p.name.equals(name)) return p;
            if (first == null) first = p;
            if (onMain == null && p.pm != null) {
                Place place = git.places.get(trimSlash(p.pm.cwd));
                if (place != null && place.top.equals(mainTop(place, git))) onMain = p;
            }
        }
        return onMain != null ? onMain : first;
    }

    private static void closedWorktrees(Project project, GitLook git, Set<String> open) {
        List<GitWorktree> list = git.repos.get(project.repo);
        if (list == null) return;
        for (GitWorktree wt : list) {
            if (wt.bare || wt.prunable || open.contains(wt.path)) continue;
            project.closed.add(wt);
        }
        project.closedIncomplete = git.allTruncated || git.truncated.contains(project.repo);
    }

    private static void count(int[] tally, Member member) {
        if (blocked(member)) {
            tally[0]++;
            return;
        }
        switch (member.status) {
            case "done": tally[1]++; break;
            case "working": tally[2]++; break;
            case "idle": tally[3]++; break;
            default: break;
        }
    }

    private static String spaceTitle(List<Member> list) {
        for (Member m : list) if (!m.spaceName.trim().isEmpty()) return m.spaceName.trim();
        String probe = probe(list);
        return probe.isEmpty() ? "" : lastSegment(probe);
    }

    /** "/w/kache/.git" → "kache"; a bare "kache.git" → "kache". */
    static String repoName(String common) {
        String p = trimSlash(common);
        if (p.endsWith("/.git")) p = p.substring(0, p.length() - 5);
        String name = lastSegment(p);
        return name.endsWith(".git") ? name.substring(0, name.length() - 4) : name;
    }

    /** Without git: ~/.herdr/worktrees/<repo>/<name> is the fallback convention. */
    private static String conventionRepo(List<Member> list) {
        for (Member m : list) {
            String repo = RailTree.repoOfPath(m.cwd);
            if (repo != null) return repo;
        }
        return "";
    }

    private static String conventionTop(List<Member> list) {
        for (Member m : list) {
            String name = RailTree.worktreeOfPath(m.cwd);
            if (name == null) continue;
            int at = m.cwd.indexOf("/.herdr/worktrees/");
            return m.cwd.substring(0, at) + "/.herdr/worktrees/" + RailTree.repoOfPath(m.cwd) + "/" + name;
        }
        return null;
    }

    /**
     * The machine's git look, as the core's "git.look" exec prints it:
     * "P\t<folder>\t<common>\t<top>\t<branch>[\t<ahead>\t<behind>]" (just "P\t<folder>"
     * outside git), then per repo "R\t<common>", its porcelain and "E".
     */
    static GitLook parseGitLook(String text, int perRepo) {
        GitLook look = new GitLook();
        String repo = null;
        StringBuilder porcelain = new StringBuilder();
        String[] lines = (text == null ? "" : text).split("\n", -1);
        for (int at = 0; at < lines.length; at++) {
            String line = lines[at];
            if (repo != null) {
                if (line.equals("E")) {
                    List<GitWorktree> list = parsePorcelain(porcelain.toString(), perRepo + 1);
                    if (list.size() > perRepo) {
                        list = new ArrayList<>(list.subList(0, perRepo));
                        look.truncated.add(repo);
                    }
                    look.repos.put(repo, list);
                    repo = null;
                } else if (line.equals("T")) {
                    look.truncated.add(repo); // the core cut this repo's list short
                } else porcelain.append(line).append('\n');
                continue;
            }
            String[] f = line.split("\t", -1);
            if (f.length >= 4 && f[0].equals("P")) {
                look.places.put(trimSlash(f[1]), new Place(f[2], f[3], f.length > 4 ? f[4] : "",
                        at + 1 < lines.length && f.length > 5 ? refCount(f[5]) : null,
                        at + 1 < lines.length && f.length > 6 ? refCount(f[6]) : null));
                look.outside.remove(trimSlash(f[1]));
            } else if (at + 1 < lines.length && f.length == 2 && f[0].equals("P")) {
                look.outside.add(trimSlash(f[1]));
                look.places.remove(trimSlash(f[1]));
            } else if (f.length >= 3 && f[0].equals("U")) {
                if (!f[2].isEmpty()) look.remotes.put(trimSlash(f[1]), f[2]);
            } else if (f.length >= 2 && f[0].equals("R")) {
                repo = trimSlash(f[1]);
                porcelain.setLength(0);
            }
        }
        // An answer that ends inside a repo's list was cut short too.
        if (repo != null) {
            look.repos.put(repo, parsePorcelain(porcelain.toString(), perRepo));
            look.truncated.add(repo);
        }
        return look;
    }

    private static Integer refCount(String text) {
        if (text.isEmpty() || text.length() > 10) return null;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) < '0' || text.charAt(i) > '9') return null;
        try { return Integer.valueOf(text); }
        catch (NumberFormatException outOfRange) { return null; }
    }

    /** A folder's own checkout numbers, shown even when its branch label is suppressed. */
    static String changes(GitLook git, String cwd) {
        if (git == null) return "";
        Place place = git.places.get(trimSlash(cwd));
        if (place == null) return "";
        List<String> words = new ArrayList<>();
        if (place.ahead != null && place.ahead > 0) words.add("↑" + place.ahead);
        if (place.behind != null && place.behind > 0) words.add("↓" + place.behind);
        return String.join(" ", words);
    }

    /** `git worktree list --porcelain` → entries, main checkout first. */
    static List<GitWorktree> parsePorcelain(String text, int limit) {
        List<GitWorktree> out = new ArrayList<>();
        String path = null, branch = "";
        boolean bare = false, prunable = false;
        for (String line : (text == null ? "" : text).split("\n", -1)) {
            if (line.startsWith("worktree ")) {
                path = line.substring(9);
                branch = "";
                bare = prunable = false;
            } else if (line.startsWith("branch ")) {
                branch = line.substring(7).replaceFirst("^refs/heads/", "");
            } else if (line.equals("bare")) {
                bare = true;
            } else if (line.startsWith("prunable")) {
                prunable = true;
            } else if (line.isEmpty() && path != null) {
                if (out.size() < limit) out.add(new GitWorktree(path, branch, bare, prunable));
                path = null;
            }
        }
        if (path != null && out.size() < limit) out.add(new GitWorktree(path, branch, bare, prunable));
        return out;
    }

    /** What a machine row offers for its Deacon. */
    enum DeaconAction { OPEN, START, STARTING, NONE }

    /**
     * Open the one Deacon; Start only on a connected machine with none and
     * nothing in flight (so taps never launch twice); offline offers nothing.
     */
    static DeaconAction deaconAction(boolean connected, Member deacon, boolean inFlight) {
        // Offline: what is shown is a cached view; nothing to open, nothing to start.
        if (!connected) return DeaconAction.NONE;
        if (deacon != null) return DeaconAction.OPEN;
        return inFlight ? DeaconAction.STARTING : DeaconAction.START;
    }

    /**
     * Whether to ask a machine's git now: only connected, unfolded machines
     * with no look in flight; at most every {@code everyMs}, or {@code newMs}
     * once a folder it has not asked about appears.
     */
    static boolean gitDue(boolean connected, boolean folded, boolean inFlight, boolean newFolder,
            long now, long lastAt, long everyMs, long newMs) {
        if (!connected || folded || inFlight) return false;
        return now - lastAt >= (newFolder ? newMs : everyMs);
    }

    enum StartHealth { WAITING, RUNNING, FAILED }

    /**
     * A just-launched agent: RUNNING once it reports a status or a non-shell
     * program runs in it; FAILED when its terminal is gone, or still a plain
     * shell after {@code limitMs} (claude missing, exit 127, kept as a shell).
     */
    static StartHealth startHealth(Member launched, long elapsedMs, long limitMs) {
        if (launched == null) return StartHealth.FAILED;
        if (!launched.status.isEmpty()) return StartHealth.RUNNING;
        if (!launched.program.trim().isEmpty() && running(launched)) return StartHealth.RUNNING;
        return elapsedMs >= limitMs ? StartHealth.FAILED : StartHealth.WAITING;
    }

    /** A terminal already working in {@code folder} (fresh view, not the git cache), or null. */
    static Member memberAt(List<? extends Member> members, String folder) {
        String root = trimSlash(folder);
        for (Member m : members) if (within(trimSlash(m.cwd), root)) return m;
        return null;
    }

    static boolean within(String path, String root) {
        return !root.isEmpty() && (path.equals(root) || path.startsWith(root.endsWith("/") ? root : root + "/"));
    }

    /**
     * Project folds as the desktop sidebar keeps them: every project starts
     * folded (a repo shows only its PM rows; opening one shows its worktrees
     * and workers). Stored keys mark open projects and collapsed repositories.
     * Nothing is revealed at startup; a later focus change opens the focused agent's
     * project once, and a fold made after that is kept.
     */
    static final class Folds {
        final Set<String> stored;
        private String focus;
        Folds(Set<String> stored) { this.stored = stored; }

        boolean folded(String projectKey) { return !stored.contains(projectKey); }

        void toggle(String key) { if (!stored.remove(key)) stored.add(key); }

        /** The focused terminal, seen on a refresh: true when this reveals (opens) {@code keys}. */
        boolean focusSeen(String now, java.util.Collection<String> keys) {
            return focusSeen(now, keys, Collections.emptyList());
        }

        /** Open the new selection's project and its repo; a manual fold survives subsequent polls. */
        boolean focusSeen(String now, java.util.Collection<String> keys, java.util.Collection<String> collapsedRepos) {
            return focusSeen(now, keys, collapsedRepos, false);
        }

        /** An explicit pick can arrive at startup or target the currently focused pane. */
        boolean focusSeen(String now, java.util.Collection<String> keys,
                java.util.Collection<String> collapsedRepos, boolean picked) {
            if (now == null || now.isEmpty()) return false;
            boolean reveal = picked || focus != null && !now.equals(focus);
            focus = now;
            if (!reveal) return false;
            boolean changed = stored.addAll(keys);
            return stored.removeAll(collapsedRepos) || changed;
        }
    }

    /** The rows of the sidebar that can fold, for {@link #foldedByDefault}. */
    enum Fold {
        /** Repository headings start open so their PMs are visible at rest. */
        REPO,
        /** The Deacon's own helpers, under the Deacon row. */
        DEACON,
        /** A PM row: its workers, nested by parent. */
        PROJECT,
        /** No-PM projects without an agent, nested under their repository. */
        IDLE,
        /** Projects and checkouts without a known repository. */
        OUTSIDE,
        /** Agents that have no project/checkout placement. */
        OTHERS,
        /** A named group of PMs (their herdr.group label): open at rest, like a repository. */
        GROUP,
        /** An agent's own sub-agents. */
        AGENT
    }

    /**
     * The sidebar at rest is Deacon › PMs, as the desktop Fleet: everything
     * under the Deacon or a PM (helpers, workers, leftovers) waits behind its
     * chevron; once a PM is opened, its workers show their own sub-agents.
     */
    /**
     * The rail's stored-fold rule, as old as its fold set (rail_collapsed): a key ending in ":open"
     * names a row that starts folded, which the key's presence opens; any other key's presence folds
     * it. Kept as is so no stored bit changes meaning.
     */
    static boolean foldedAtRest(String railKey) {
        return railKey.endsWith(":open");
    }

    /** Whether the rail's row under {@code railKey} is folded, with {@code stored} its fold set. */
    static boolean railFolded(String railKey, java.util.Set<String> stored) {
        return foldedAtRest(railKey) != stored.contains(railKey);
    }

    static boolean foldedByDefault(Fold fold) {
        return fold != Fold.AGENT && fold != Fold.REPO && fold != Fold.GROUP;
    }

    // A step deeper than the 16dp it was: rows inside a group or a repo read as inside it (Wolf, factory-r8f.8).
    static final int RAIL_DEPTH_DP = 20;
    /** The Deacon's and a PM's fold column ({@link RailDisclosure}): a 48dp touch target. */
    static final int PM_CHEVRON_DP = 28;
    /**
     * Row heights, tighter as Wolf's OLED preview has them, and a little
     * tighter again (Wolf, 11-22): a Deacon or PM row is 34dp and an agent's 36dp. Each whole row (full height and width) is
     * its own tap target, so no row needs a TouchDelegate reaching into its
     * neighbours; the lead's fold button is the row's height and 48dp wide.
     */
    static final int LEAD_ROW_DP = 34, AGENT_ROW_DP = 36;
    /** Above a group or repository header (Wolf, 11-22: a dp or two less between projects and groups). */
    static final int GROUP_GAP_DP = 0;

    /**
     * What a screen reader hears for a lead row's fold control, or null when
     * the row folds nothing ({@code foldKey} null). {@code deaconHelpers} is the
     * Deacon's own row, whose fold holds its helpers.
     */
    static String foldSays(String lead, boolean deaconHelpers, int workerRows, boolean folded, String foldKey) {
        if (foldKey == null || lead == null) return null;
        String verb = folded ? "Show " : "Hide ";
        if (workerRows == 0) return verb + (deaconHelpers ? "the Deacon's helpers" : "workers under " + lead);
        return verb + workerRows + (workerRows == 1 ? " row under " : " rows under ") + lead;
    }

    /** The fold's spoken state: "collapsed" or "expanded". */
    static String foldState(boolean folded) {
        return folded ? "collapsed" : "expanded";
    }

    static int railAgentPadding(int depth, boolean underPm) {
        // A worker has no chevron of its own. Account for the PM's wider chevron before indenting it.
        return 4 + RAIL_DEPTH_DP * depth + (underPm ? PM_CHEVRON_DP - RAIL_DEPTH_DP + 10 : 0);
    }

    /** One PM row of the sidebar: a project's manager, where it works, and its workers. */
    static final class PmRow {
        final Project project;
        /** The project's labelled PM, or null when its labelled workers have none ("no PM"). */
        final Member pm;
        /** The PM's checkout, as the row's second line ({@link #where}). */
        String where = "";
        /** Every other terminal of the project, across its checkouts, nested by parent. */
        final List<AgentNode> workers = new ArrayList<>();
        /** Projects whose unopened-worktree catalog this row's menu offers ("Worktrees…"). */
        final List<Project> catalogs = new ArrayList<>();
        int subAgents, workerRows;
        boolean hasAgents;
        Long ahead;
        PmRow(Project project) {
            this.project = project;
            this.pm = project.pm;
        }

        String name() { return project.name; }

        /** Its id in projects.order: its name, or name#<PM's address> when two PMs here share it. */
        String orderId = "";

        /** The repo it sits in without a group (its section there: repo:<name>). */
        String home = "";

        /** The PM or any of its workers is blocked: the row says so even while folded. */
        boolean blocked() { return project.tally[0] > 0; }

        boolean labelledPm() {
            return pm != null && !project.pmInferred && "pm".equals(pm.role) && countedAgent(pm);
        }

        String countsLabel() { return counts(subAgents, ahead, project.tally); }

        String foldKey(String hostId) {
            return hostId + "/fleet/" + (pm == null ? "p/" + name() : "pm/" + pm.id) + ":open";
        }

        String workerFoldKey(String hostId, String id) {
            return workerRows > 0 && (pm == null || !pm.id.equals(id)) && contains(id) ? foldKey(hostId) : null;
        }

        boolean contains(String id) {
            if (pm != null && pm.id.equals(id)) return true;
            for (SpaceNode node : project.entries) for (Member member : node.members) if (member.id.equals(id)) return true;
            return false;
        }
    }

    /** A kept terminal running a shell contributes no agent, even if it retains role/harness labels. */
    static boolean countedAgent(Member member) { return member.isAgent() && running(member); }

    /** Shared PM/repo totals: PM included in statuses, excluded from the agent subtotal. */
    private static String counts(int subAgents, Long ahead, int[] tally) {
        List<String> words = new ArrayList<>();
        if (subAgents > 0) words.add("≡" + subAgents);
        if (ahead != null && ahead > 0) words.add("↑" + ahead);
        if (tally[0] > 0) words.add(tally[0] + "!");
        if (tally[2] > 0) words.add(tally[2] + "~");
        if (tally[1] > 0) words.add(tally[1] + "✓");
        return String.join(" ", words);
    }

    /** PM, else the first agent in display order, falling back to a shell when no agent remains. */
    static Member projectTarget(PmRow row) {
        if (row.pm != null && countedAgent(row.pm)) return row.pm;
        Member agent = firstAgent(row.workers);
        return agent != null ? agent : row.pm != null ? row.pm : row.workers.isEmpty() ? null : row.workers.get(0).member;
    }

    /** Prefer agents in display preorder, including a worker nested beneath a shell parent. */
    private static Member firstAgent(List<AgentNode> nodes) {
        for (AgentNode node : nodes) {
            if (countedAgent(node.member)) return node.member;
            Member child = firstAgent(node.children);
            if (child != null) return child;
        }
        return null;
    }

    /** A visible tap target for the full catalog, including entries beyond the first page. */
    static String unopenedLabel(Project project) {
        int count = project.closed.size();
        return count + (count == 1 ? " unopened worktree" : " unopened worktrees")
                + (project.closedIncomplete ? " (incomplete)" : "");
    }

    /** A repository header and its project/PM rows. No physical spaces are added to this view. */
    static final class RepoRow {
        final String key, name;
        final List<PmRow> projects = new ArrayList<>();
        final List<PmRow> idle = new ArrayList<>();
        final List<SpaceNode> loose = new ArrayList<>();
        final List<Project> catalogs = new ArrayList<>();
        private final int[] tally = new int[4];
        private int subAgents;
        private Long ahead = 0L;
        private boolean git;
        RepoRow(String key, String name) { this.key = key; this.name = name; }

        String countLabel() {
            return projects.size() + (projects.size() == 1 ? " project" : " projects");
        }

        boolean blocked() {
            return tally[0] > 0;
        }

        String label(boolean folded) {
            String totals = folded ? counts(subAgents, ahead, tally) : blocked() ? "!" : "";
            return countLabel() + (totals.isEmpty() ? "" : "  " + totals);
        }

        private void add(PmRow row) {
            projects.add(row);
            subAgents += row.subAgents;
            ahead = ahead == null || row.ahead == null ? null : ahead + row.ahead;
            for (int i = 0; i < tally.length; i++) tally[i] += row.project.tally[i];
        }

        String catalogName(Project owner) {
            if (catalogs.size() < 2) return name;
            String path = trimSlash(owner.repo);
            if (path.endsWith("/.git")) path = path.substring(0, path.length() - 5);
            int parent = path.lastIndexOf('/', Math.max(0, path.lastIndexOf('/') - 1));
            return path.substring(parent + 1);
        }
    }

    private static String repoGroup(PmRow row) {
        if (!row.project.repo.isEmpty()) return repoName(row.project.repo);
        Member lead = projectTarget(row);
        String convention = lead == null ? null : RailTree.repoOfPath(lead.cwd);
        return convention == null ? row.name() : convention;
    }

    private static String repoGroup(SpaceNode node) {
        if (!node.repo.isEmpty()) return repoName(node.repo);
        for (Member member : node.members) {
            String convention = RailTree.repoOfPath(member.cwd);
            if (convention != null) return convention;
        }
        return "";
    }

    /** Same display name shares a header; canonical repo ids still separate catalogs. */
    private static RepoRow repoGroup(Map<String, RepoRow> groups, String name, boolean git) {
        RepoRow group = groups.computeIfAbsent(name, k -> new RepoRow(k, k));
        group.git |= git;
        return group;
    }

    private static void groupSidebar(PmTree tree, Fleet fleet, List<SpaceNode> loose) {
        Map<String, RepoRow> groups = new LinkedHashMap<>();
        Set<String> known = new HashSet<>();
        // Collect every known name before placing a gitless project, including later checkouts.
        for (PmRow row : tree.allProjects) {
            Member lead = projectTarget(row);
            if (row.labelledPm() || !row.project.repo.isEmpty()
                    || lead != null && RailTree.repoOfPath(lead.cwd) != null) known.add(repoGroup(row));
        }
        for (SpaceNode node : loose) {
            String name = repoGroup(node);
            if (!name.isEmpty()) known.add(name);
        }
        Map<String, RepoRow> named = new java.util.TreeMap<>((a, b) -> {
            int c = a.compareToIgnoreCase(b);
            return c != 0 ? c : a.compareTo(b);
        });
        // A PM's id in projects.order: its name, told apart by its address when two share it.
        Map<String, Integer> sameName = new HashMap<>();
        for (PmRow row : tree.allProjects) if (row.labelledPm()) sameName.merge(row.name(), 1, Integer::sum);
        for (PmRow row : tree.allProjects) {
            if (!row.labelledPm()) continue;
            row.orderId = ProjectModel.orderId(row.name(), sameName.get(row.name()) > 1 ? row.pm.id : null);
            row.home = repoGroup(row);
            if (!row.pm.group.isEmpty()) named.computeIfAbsent(row.pm.group, k -> new RepoRow(k, k)).add(row);
            else repoGroup(groups, row.home, !row.project.repo.isEmpty()).add(row);
        }
        org.json.JSONObject order = fleet.order;
        for (RepoRow group : named.values()) {
            // By birth, then name (the desktop's fallback, factory-r8f.8), then Wolf's order of them.
            group.projects.sort((a, b) -> {
                int c = Long.compare(created(a.pm), created(b.pm));
                return c != 0 ? c : a.name().compareTo(b.name());
            });
            List<PmRow> placed = ProjectModel.orderBy(new ArrayList<>(group.projects), orderList(order, "grouped", group.name),
                    r -> r.orderId, PmRow::name);
            group.projects.clear();
            group.projects.addAll(placed);
        }
        tree.groups.addAll(ProjectModel.orderBy(new ArrayList<>(named.values()), orderList(order, "groups", null), g -> g.name, null));
        for (PmRow row : tree.allProjects) {
            if (row.labelledPm()) continue;
            String name = repoGroup(row);
            if (!known.contains(name)) { tree.outside.add(row); continue; }
            RepoRow group = repoGroup(groups, name, !row.project.repo.isEmpty());
            if (row.hasAgents) group.add(row);
            else group.idle.add(row);
        }
        for (SpaceNode node : loose) {
            String name = repoGroup(node);
            if (name.isEmpty()) tree.outsideLoose.add(node);
            else repoGroup(groups, name, !node.repo.isEmpty()).loose.add(node);
        }
        Set<String> catalogs = new HashSet<>();
        Set<String> scanned = new HashSet<>();
        for (Project project : fleet.projects) {
            if (!project.repo.isEmpty()) scanned.add(project.repo);
            if (!project.closed.isEmpty() && catalogs.add(project.repo)) {
                repoGroup(groups, repoName(project.repo), true).catalogs.add(project);
            }
        }
        // A repository known only through shells/stray checkouts still owns its unopened list.
        Set<String> open = new HashSet<>();
        for (Member member : fleet.all) {
            Place place = fleet.git.places.get(trimSlash(member.cwd));
            if (place != null && !place.top.isEmpty()) open.add(place.top);
            String convention = conventionTop(Collections.singletonList(member));
            if (convention != null) open.add(convention);
        }
        List<String> repos = new ArrayList<>(fleet.git.repos.keySet());
        Collections.sort(repos);
        for (String common : repos) {
            if (scanned.contains(common)) continue;
            Project owner = new Project(repoName(common));
            owner.repo = common;
            closedWorktrees(owner, fleet.git, open);
            if (!owner.closed.isEmpty()) repoGroup(groups, owner.name, true).catalogs.add(owner);
        }
        List<RepoRow> drawn = new ArrayList<>();
        for (RepoRow group : groups.values()) if (group.git) drawn.add(group);
        for (RepoRow group : groups.values()) if (!group.git) drawn.add(group);
        // Wolf's order of the repos, and of each repo's PMs, over the rail's own (factory-r8f.8).
        for (RepoRow repo : drawn) {
            List<PmRow> placed = ProjectModel.orderBy(new ArrayList<>(repo.projects), orderList(order, "projects", repo.name),
                    r -> r.orderId, PmRow::name);
            repo.projects.clear();
            repo.projects.addAll(placed);
        }
        tree.repos.addAll(ProjectModel.orderBy(drawn, orderList(order, "repos", null), g -> g.name, null));
    }

    /** One list of projects.order: a top list ({@code in} null) or {@code key[in]}; null when it has none. */
    static List<String> orderList(org.json.JSONObject order, String key, String in) {
        if (order == null) return null;
        org.json.JSONArray a = in == null ? order.optJSONArray(key)
                : order.optJSONObject(key) == null ? null : order.optJSONObject(key).optJSONArray(in);
        if (a == null) return null;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) if (a.opt(i) instanceof String) out.add(a.optString(i));
        return out;
    }

    /**
     * The rail's sections as drawn, for a drop's plan (RailOrder.dropPlan):
     * the named groups, then the repos, each with its PMs (labelled PMs only:
     * the rows that drag).
     */
    static List<RailOrder.Section> orderSections(PmTree tree) {
        List<RailOrder.Section> out = new ArrayList<>();
        for (RepoRow g : tree.groups) out.add(section(g, true));
        for (RepoRow r : tree.repos) out.add(section(r, false));
        return out;
    }

    private static RailOrder.Section section(RepoRow row, boolean group) {
        RailOrder.Section s = new RailOrder.Section((group ? "group:" : "repo:") + row.name, row.name, group);
        for (PmRow p : row.projects) {
            if (!p.labelledPm()) continue;
            RailOrder.Item item = new RailOrder.Item(p.name(), p.pm.id, p.pm.createdMs, p.pm.group.equals(p.pm.oldGroup) ? "" : p.pm.group,
                    p.pm.oldGroup, p.home);
            item.orderId = p.orderId;
            s.projects.add(item);
        }
        return s;
    }

    /** A checkout row opens an agent when present, otherwise its first shell. */
    static Member checkoutTarget(SpaceNode node) {
        Member agent = firstAgent(node.agents);
        return agent != null ? agent : node.members.isEmpty() ? null : node.members.get(0);
    }

    static String checkoutLabel(SpaceNode node) {
        String name = node.name.isEmpty() ? "Terminal" : node.name;
        return node.branch.isEmpty() || node.branch.equals(name) ? name : name + " · " + node.branch;
    }

    private static Long projectAhead(Project project, GitLook git, Map<String, Place> tops) {
        Map<String, Integer> checkouts = new HashMap<>();
        if (project.pm != null && !checkoutAhead(checkouts, project.pm, project.pmRow, git, tops)) return null;
        for (SpaceNode node : project.entries) for (Member member : node.members) {
            if (!checkoutAhead(checkouts, member, node, git, tops)) return null;
        }
        long total = 0;
        for (int count : checkouts.values()) total += count;
        return total;
    }

    /** Unknown folders cannot borrow another checkout's count through a shared space. */
    private static boolean checkoutAhead(Map<String, Integer> counts, Member member, SpaceNode node,
            GitLook git, Map<String, Place> tops) {
        String cwd = trimSlash(member.cwd);
        if (git.outside.contains(cwd)) return true;
        Place place = cwd.isEmpty() ? (node == null ? null : tops.get(node.key)) : git.places.get(cwd);
        if (place == null) return false;
        if (place.common.isEmpty()) return true;
        if (place.top.isEmpty()) return false;
        Place canonical = tops.get(place.top);
        Integer ahead = place.ahead != null ? place.ahead : (canonical == null ? null : canonical.ahead);
        if (ahead == null) return false;
        counts.putIfAbsent(place.top, ahead);
        return true;
    }

    /** Copy/merge before nesting: exactly one row identity per checkout, including unplaced shells. */
    private static void mergeLoose(Map<String, SpaceNode> rows, Set<String> members, SpaceNode source) {
        SpaceNode row = rows.computeIfAbsent(source.key, SpaceNode::new);
        if (row.name.isEmpty()) row.name = source.name;
        if (row.repo.isEmpty()) row.repo = source.repo;
        if (row.branch.isEmpty()) row.branch = source.branch;
        row.worktree |= source.worktree;
        row.order = Math.min(row.order, source.order);
        for (String space : source.spaces) if (!row.spaces.contains(space)) row.spaces.add(space);
        for (Member member : source.members) if (members.add(member.id)) row.members.add(member);
    }

    /**
     * What the sidebar (the terminal's rail and Home) draws for one computer:
     * the Deacon, repository headings with PM/live projects, idle projects,
     * stray checkouts and catalogs, then the two nonempty foot groups.
     */
    static final class PmTree {
        Member deacon;
        /** Unlabelled agents of the Deacon's space, behind the Deacon's chevron. */
        final List<Member> helpers = new ArrayList<>();
        /** One per project a labelled PM (or labelled workers) leads, by project name. */
        final List<PmRow> pms = new ArrayList<>();
        /** All project rows, including inferred/no-PM and idle projects, in first space order. */
        final List<PmRow> allProjects = new ArrayList<>();
        /**
         * Named groups of PMs (herdr.group), by name, above the repositories:
         * presentation only; a PM without the label stays in its repository.
         */
        final List<RepoRow> groups = new ArrayList<>();
        /** Git repositories first, then other groups; project order within each category. */
        final List<RepoRow> repos = new ArrayList<>();
        /** Unplaced/extra agents, nested by parent; shells stay reachable as checkouts. */
        final List<AgentNode> others = new ArrayList<>();
        /** The same terminals flat, in place order. */
        final List<Member> otherMembers = new ArrayList<>();
        final List<PmRow> outside = new ArrayList<>();
        final List<SpaceNode> outsideLoose = new ArrayList<>();

        int outsideCount() { return outside.size() + outsideLoose.size(); }

        /** Anything under Other agents is blocked. */
        boolean othersBlocked() {
            for (Member m : otherMembers) if (blocked(m)) return true;
            return false;
        }

        /** The Deacon or one of its helpers is blocked. */
        boolean deaconBlocked() {
            if (deacon != null && blocked(deacon)) return true;
            for (Member m : helpers) if (blocked(m)) return true;
            return false;
        }
    }

    static boolean blocked(Member m) {
        return "blocked".equals(m.status) || "error".equals(m.status)
                || "question".equals(m.status) || "question".equals(m.waitKind);
    }

    /**
     * A project leads its own sidebar row when an agent in it is labelled
     * pm, or (its PM gone) when its agents are labelled workers. A project
     * inferred from folders and space order alone is not a PM.
     */
    static boolean managed(Project project) {
        if (project.pmInferred) return false;
        if (project.pm != null) return true;
        for (SpaceNode row : project.entries) for (Member m : row.members) if ("worker".equals(m.role)) return true;
        return false;
    }

    /**
     * A checkout as one short line: "⑂ branch" for a linked worktree (its
     * folder when detached), else "repo · branch", leaving out the repo when
     * it is the project's own name.
     */
    static String where(SpaceNode node, String project) {
        if (node == null) return "";
        if (node.worktree) return "⑂ " + (node.branch.isEmpty() ? node.name : node.branch);
        String name = node.repo.isEmpty() ? node.name : repoName(node.repo);
        if (name.equals(project)) name = "";
        String branch = node.branch.equals(name) ? "" : node.branch;
        if (name.isEmpty()) return branch;
        return branch.isEmpty() ? name : name + " · " + branch;
    }

    /**
     * A poll's projects.order (the core's doc of Wolf's order of groups, repos and PMs, as the
     * desktop keeps it), or null when the core has none. Home and the rail read it here.
     */
    static org.json.JSONObject orderOf(org.json.JSONObject view) {
        return view == null ? null : view.optJSONObject("projects_order");
    }

    /**
     * One top-level section of a machine's tree under its Deacon, as Home and the rail both draw
     * it: a named group of PMs, a repository, Outside git, or Other agents; its heading, the
     * meta beside it, and how it folds.
     */
    static final class Section {
        enum Kind { GROUP, REPO, OUTSIDE, OTHERS }

        final Kind kind;
        /** Its heading. */
        final String title;
        /** Its fold key under the machine's ("repo/<key>", "outside", ...). */
        final String fold;
        /** The group or repository drawn (GROUP, REPO); null for the foot sections. */
        final RepoRow repo;
        private final String meta;

        private Section(Kind kind, String title, String fold, RepoRow repo, String meta) {
            this.kind = kind;
            this.title = title;
            this.fold = fold;
            this.repo = repo;
            this.meta = meta;
        }

        /** How it folds: a group or repository open at rest, the foot sections folded. */
        Fold foldKind() {
            switch (kind) {
                case GROUP: return Fold.GROUP;
                case REPO: return Fold.REPO;
                case OUTSIDE: return Fold.OUTSIDE;
                default: return Fold.OTHERS;
            }
        }

        /**
         * Its key in the rail's fold set, under the machine's: {@link #fold}, marked ":open" when its
         * kind starts folded. A group or repository whose own name ends in ":open" reads as marked
         * too ({@link #railFolded}); fixing that needs its stored keys moved, so it stays.
         */
        String railFold() {
            return foldedByDefault(foldKind()) ? fold + ":open" : fold;
        }

        /** Whether it starts folded on the rail, by the rail's rule for its key. */
        boolean foldedAtRest() {
            return FleetTree.foldedAtRest(railFold());
        }

        /**
         * Whether it starts folded on Home. A group heading, new to Home, follows the rail's rule,
         * so both agree; a repository and the foot sections keep Home's own default for their kind,
         * as Home always had it (its stored folds mean what they meant).
         */
        boolean foldedAtRestOnHome() {
            return kind == Kind.GROUP ? foldedAtRest() : foldedByDefault(foldKind());
        }

        /** Beside the heading: a group's or repository's counts (their totals while folded); else a count. */
        String meta(boolean folded) {
            return repo != null ? repo.label(folded) : meta;
        }
    }

    /**
     * {@code tree}'s sections in the order Home and the rail draw them: the named groups, the
     * repositories, then Outside git and Other agents when they hold anything; Other agents'
     * count says "!" when one of them is blocked. A grouped PM is in its group only, so a view
     * that skips the groups loses it.
     */
    static List<Section> sections(PmTree tree) {
        List<Section> out = new ArrayList<>();
        for (RepoRow group : tree.groups) out.add(new Section(Section.Kind.GROUP, group.name, "group/" + group.key, group, ""));
        for (RepoRow repo : tree.repos) out.add(new Section(Section.Kind.REPO, repo.name, "repo/" + repo.key, repo, ""));
        if (tree.outsideCount() > 0) {
            out.add(new Section(Section.Kind.OUTSIDE, "Outside git", "outside", null, "" + tree.outsideCount()));
        }
        if (!tree.others.isEmpty()) {
            out.add(new Section(Section.Kind.OTHERS, "Other agents", "other-agents", null,
                    (tree.othersBlocked() ? "! " : "") + tree.otherMembers.size()));
        }
        return out;
    }

    /**
     * Shared placement and counts for the sidebar. PMs and live no-PM projects
     * lead their repo; idle projects, checkouts and catalogs remain reachable,
     * with Outside git and Other agents folded at the foot.
     */
    static PmTree pmTree(Fleet fleet) {
        PmTree tree = new PmTree();
        tree.deacon = fleet.deacon;
        tree.helpers.addAll(fleet.helpers);
        Map<String, Place> tops = new HashMap<>();
        for (Place place : fleet.git.places.values()) {
            if (!place.top.isEmpty() && (!tops.containsKey(place.top) || place.ahead != null)) tops.put(place.top, place);
        }
        for (Project project : fleet.projects) {
            PmRow row = new PmRow(project);
            String own = managed(project) ? project.name : "";
            row.where = where(project.pmRow, own);
            Map<Member, String> where = new HashMap<>();
            List<Member> workers = new ArrayList<>();
            for (SpaceNode checkout : project.entries) {
                for (Member member : checkout.members) {
                    workers.add(member);
                    where.put(member, where(checkout, own));
                }
            }
            // A kept lead running a shell is still reachable as a child of its no-PM row.
            if (project.pm != null && !countedAgent(project.pm)) {
                workers.add(project.pm);
                where.put(project.pm, row.where);
            }
            row.workers.addAll(nestAll(workers, project.pm, where));
            row.hasAgents = project.pm != null && countedAgent(project.pm);
            row.ahead = projectAhead(project, fleet.git, tops);
            Set<String> counted = new HashSet<>();
            if (project.pm != null) counted.add(project.pm.id);
            for (Member member : flatten(row.workers)) {
                row.workerRows++;
                if (countedAgent(member)) {
                    row.hasAgents = true;
                    if (counted.add(member.id)) row.subAgents++;
                }
            }
            tree.allProjects.add(row);
            if (managed(project)) tree.pms.add(row);
        }
        Map<String, SpaceNode> looseRows = new LinkedHashMap<>();
        Set<String> looseMembers = new HashSet<>();
        for (SpaceNode node : fleet.loose) mergeLoose(looseRows, looseMembers, node);
        for (Member member : fleet.others) {
            if (countedAgent(member)) { tree.otherMembers.add(member); continue; }
            Place place = fleet.git.places.get(trimSlash(member.cwd));
            SpaceNode node = new SpaceNode(place != null && !place.top.isEmpty() ? place.top : "terminal:" + member.id);
            node.name = lastSegment(place == null ? member.cwd : place.top);
            if (place != null) { node.repo = place.common; node.branch = place.branch; }
            node.members.add(member);
            mergeLoose(looseRows, looseMembers, node);
        }
        Collections.sort(tree.pms, (a, b) -> {
            int c = a.name().compareToIgnoreCase(b.name());
            return c != 0 ? c : a.name().compareTo(b.name());
        });
        // Preserve optional long-press shortcuts; visible catalogs live on the repo, once.
        for (Project project : fleet.projects) {
            if (project.closed.isEmpty()) continue;
            PmRow home = catalogRow(tree.pms, project);
            if (home == null) {
                for (PmRow row : tree.allProjects) if (row.project == project) { home = row; break; }
            }
            if (home != null) home.catalogs.add(project);
        }
        List<SpaceNode> loose = new ArrayList<>();
        for (SpaceNode node : looseRows.values()) {
            if (node.members.isEmpty()) continue;
            nest(node, null);
            loose.add(node);
        }
        groupSidebar(tree, fleet, loose);
        Collections.sort(tree.otherMembers, PLACE);
        tree.others.addAll(nestAll(tree.otherMembers, null, Collections.emptyMap()));
        return tree;
    }

    /**
     * The PM row whose menu offers {@code owner}'s catalog: its own row when
     * it has one; else (an owner inferred from folders) the first PM row, by
     * name, working in the same repo; otherwise the caller keeps the owner's shortcut.
     */
    private static PmRow catalogRow(List<PmRow> pms, Project owner) {
        for (PmRow row : pms) if (row.project == owner) return row;
        if (owner.repo.isEmpty()) return null;
        for (PmRow row : pms) if (owner.repo.equals(row.project.repo)) return row;
        return null;
    }

    /** Every terminal under {@code nodes}, depth first. */
    static List<Member> flatten(List<AgentNode> nodes) {
        List<Member> out = new ArrayList<>();
        for (AgentNode node : nodes) {
            out.add(node.member);
            out.addAll(flatten(node.children));
        }
        return out;
    }

    /**
     * The agents the sidebar shows before anything is opened: the Deacon,
     * then each PM by project name. Built on {@link #foldedByDefault} so Home,
     * the rail and this list cannot disagree.
     */
    static List<Member> shownByDefault(Fleet fleet) {
        PmTree tree = pmTree(fleet);
        List<Member> out = new ArrayList<>();
        if (tree.deacon != null) {
            out.add(tree.deacon);
            if (!foldedByDefault(Fold.DEACON)) out.addAll(tree.helpers);
        }
        for (RepoRow repo : tree.repos) for (PmRow row : repo.projects) {
            Member target = projectTarget(row);
            if (target != null) out.add(target);
            if (!foldedByDefault(Fold.PROJECT)) out.addAll(flatten(row.workers));
        }
        if (!foldedByDefault(Fold.OTHERS)) out.addAll(tree.otherMembers);
        return out;
    }

    /** The project holding terminal {@code id} (as its PM or in one of its rows), or null. */
    static Project projectOf(Fleet fleet, String id) {
        for (Project p : fleet.projects) {
            if (p.pm != null && p.pm.id.equals(id)) return p;
            for (SpaceNode row : p.entries) for (Member m : row.members) if (m.id.equals(id)) return p;
        }
        return null;
    }

    private static final Set<String> GENERIC_NAMES = new HashSet<>(Arrays.asList(
            "general", "pm", "deacon", "worker", "main", "shell", "zsh", "bash", "claude", "claude code", "codex",
            "gemini", "agy", "antigravity"));

    /** A tab or title that names no task: a role, a shell, a harness, a number, a terminal id. */
    static boolean genericName(String name) {
        String n = name == null ? "" : name.trim();
        return n.isEmpty() || GENERIC_NAMES.contains(n.toLowerCase(Locale.ROOT)) || n.matches("\\d+")
                || RailTree.isTerminalId(n);
    }

    /**
     * What picking a computer in the Fleet picker focuses: the exact
     * terminal of its one canonical live Deacon, or null, when the picker
     * shows Start Deacon instead (nothing is ever started by a pick).
     */
    static Member pickTarget(List<? extends Member> members) {
        return canonicalDeacon(members);
    }

    /**
     * Where switching to a computer lands, on every path (a computer row, the
     * rail's computer header or picker, falling back to another host): an
     * explicit terminal that is live there wins; else that computer's
     * canonical live Deacon; else "" and the caller keeps its own fallback
     * (the remembered or a busy terminal). {@code liveMembers} must be the new
     * session's own list, so a cached or vanished Deacon is never focused.
     */
    static String switchLanding(String explicit, List<? extends Member> liveMembers) {
        String wanted = explicit == null ? "" : explicit;
        if (!wanted.isEmpty()) for (Member m : liveMembers) if (m.id.equals(wanted)) return wanted;
        Member deacon = pickTarget(liveMembers);
        return deacon == null ? "" : deacon.id;
    }

    /** What a pick does: focus the Deacon, offer Start Deacon, or nothing (offline). */
    enum Pick { FOCUS, START, OFFLINE }

    /**
     * A pick on a computer that is offline or disconnected is unavailable:
     * its list is a cached view, so its Deacon is never focused and nothing
     * is offered. Online, {@code members} are the core's live terminals right
     * now; a cached Deacon missing from them gets Start Deacon, never a spawn.
     */
    static Pick pick(boolean connected, List<? extends Member> liveMembers) {
        if (!connected) return Pick.OFFLINE;
        return pickTarget(liveMembers) != null ? Pick.FOCUS : Pick.START;
    }

    /** Who "New project" talks to: the computer's Deacon, never an automatic PM. */
    static Member newProjectTarget(Fleet fleet) {
        return fleet.deacon;
    }

    /** The one message "New project" sends to the machine's Deacon (same words as the desktop). */
    static String newProjectPrompt(String computer) {
        return "I want to start a new project on " + computer.replaceAll("\\p{Cntrl}", "").trim()
                + ". Help me choose its goal and folder, then set up its project manager and worktree.";
    }

    static String lastSegment(String path) {
        String p = trimSlash(path);
        return p.substring(p.lastIndexOf('/') + 1);
    }

    static String trimSlash(String path) {
        String p = path == null ? "" : path;
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }
}
