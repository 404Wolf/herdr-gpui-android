package dev.herdr.android;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * What the right panel (Overview | Tasks) shows, pure so it can be tested:
 * whose it is, which tabs it has, the Tasks rows as the tree folds, and a
 * bead's plan as one Markdown document (the Fable spec: description, then
 * Design, Acceptance, Notes, and the Outcome of a closed bead). The settled
 * preview (t3fp, 8787) and the desktop panel are the reference.
 */
final class PanelModel {
    private PanelModel() { }

    /** A kept read this young is not read again on open. */
    static final long BEAD_FRESH_MS = 20_000;
    /** Beads in view are read ahead when their kept read is older than this. */
    static final long PREFETCH_MS = 5 * 60_000;

    /** How old kept beads may be before they say their age. */
    static final long BEADS_AGE_SHOWN_MS = 2 * SyncEngine.Kind.BEADS.ttlMs;

    /** The project's beads stores as the Tasks tab draws them: the engine's mirror, as last taken. */
    static final class TaskStores {
        Map<String, BeadsModel.Store> map = new HashMap<>();
        /** Why the last read failed, or null. */
        String error;
        /** When the beads drawn were read, while that is old enough to say (wall clock; 0: fresh). */
        long keptAt;
        /** Whether a read has answered: until one does, nothing kept and nothing wrong is the skeleton. */
        private boolean answered;

        /** Another machine: back to the skeleton. */
        void forget() {
            map = new HashMap<>();
            error = null;
            keptAt = 0;
            answered = false;
        }

        /**
         * The mirror's beads, unless nothing is kept and nothing is wrong yet (the skeleton's rule,
         * {@link PanelSync.Beads#loading}). A read that answers with no stores and no error still
         * ends the skeleton (t46v). Kept beads say how old they are once older than
         * {@link #BEADS_AGE_SHOWN_MS}: the {@code clock} is read for that, after the stores are taken.
         * A loading mirror after an answer (the connection gone, say) keeps what was taken.
         */
        void take(PanelSync.Beads b, LongSupplier clock) {
            if (b.loading()) return;
            map = b.stores();
            error = b.error;
            answered = true;
            keptAt = b.atMs > 0 && clock.getAsLong() - b.atMs > BEADS_AGE_SHOWN_MS ? b.atMs : 0;
        }

        /** Nothing to draw yet: the Tasks skeleton. */
        boolean skeleton() {
            return map.isEmpty() && !answered;
        }

        /** What a redraw compares: each store's fingerprint, the error, the age said and whether a read answered. */
        String signature() {
            StringBuilder s = new StringBuilder();
            for (Map.Entry<String, BeadsModel.Store> e : map.entrySet()) s.append('|').append(e.getKey()).append(e.getValue().fp);
            return s.append('|').append(error).append('|').append(keptAt).append('|').append(answered).toString();
        }
    }

    /** The panel's next read of one bead alone: which, and whether it confirms a maybe-stale read. */
    static final class BeadRead {
        final String id;
        final boolean confirm;

        BeadRead(String id, boolean confirm) {
            this.id = id;
            this.confirm = confirm;
        }
    }

    /** What the panel knows of a bead it might read alone. */
    interface BeadsKept {
        /** The machine's mirror has it: it opens with no read of its own. */
        boolean mirrored(String id);

        /** Its {@link BeadCache} key (machine, store, id). */
        String key(String id);

        /** Its last read alone, by key; null when none is kept. */
        BeadCache.Entry cached(String key);

        /** The fingerprint of its store as the last stores read saw it ("" unknown). */
        String storeFp(String id);
    }

    /**
     * The bead the panel reads alone next, or null: one at a time (none while a read is
     * {@code inFlight}), none while the panel is {@code paused} or Wolf is {@code typing}, and only
     * on a project's Tasks ({@code tasks}). First an open bead the mirror lacks whose kept read is
     * stale, or that says it may be stale (confirmed once); then a bead in view, read ahead once
     * when its kept read is older than {@link #PREFETCH_MS}. A bead picked is marked in
     * {@code refreshed} (or {@code confirmed}): the panel's sets, which last as long as the panel
     * and are cleared only when its saved host changes, so closing and opening a bead again does
     * not clear them. A stale read is still read again when its store moves, and a bead with nothing
     * kept whenever it is picked. The {@code clock} is read for each bead's age after its lookups,
     * as the panel's loop did.
     */
    static BeadRead nextBeadRead(boolean inFlight, boolean paused, boolean typing, boolean tasks,
            Iterable<String> open, Iterable<String> visible, Set<String> refreshed, Set<String> confirmed,
            BeadsKept beads, LongSupplier clock) {
        if (inFlight || paused || typing || !tasks) return null;
        for (String id : open) {
            if (beads.mirrored(id)) continue;
            String key = beads.key(id);
            BeadCache.Entry kept = beads.cached(key);
            String fp = beads.storeFp(id);
            // Kept: shown at once; read again once when it is not fresh, and whenever its store moved.
            if (BeadCache.Entry.stale(kept, refreshed.contains(key), clock.getAsLong(), BEAD_FRESH_MS, fp)) {
                refreshed.add(key);
                return new BeadRead(id, false);
            }
            BeadsModel.Detail d = BeadCache.detail(kept.text);
            if (d.error == null && d.maybeStale && confirmed.add(key)) return new BeadRead(id, true);
        }
        // Then the beads in view, one at a time, so a tap on one finds it read.
        for (String id : visible) {
            if (beads.mirrored(id)) continue;
            String key = beads.key(id);
            if (!BeadCache.Entry.readAhead(beads.cached(key), refreshed.contains(key), clock.getAsLong(), PREFETCH_MS)) continue;
            refreshed.add(key);
            return new BeadRead(id, false);
        }
        return null;
    }

    /** The agent the panel is for: the one on screen. */
    static final class Agent {
        final String id, role, project, name, bead, label;

        Agent(String id, String role, String project, String name, String bead, String label) {
            this.id = id;
            this.role = role;
            this.project = project;
            this.name = name;
            this.bead = bead;
            this.label = label;
        }

        /** Its status doc's name (DocModel), or null when it can't have one. */
        String doc() {
            return DocModel.nameFor(role, project, name);
        }

        /** An agent with a project has its project's Tasks; the deacon has every machine's (factory-9zz.14). */
        boolean hasTasks() {
            return "deacon".equals(role) || project != null && !project.isEmpty();
        }

        /** The same agent, doc and bead: nothing to read again. */
        String key() {
            return id + "\n" + role + "\n" + project + "\n" + name + "\n" + bead;
        }
    }

    /**
     * The agent {@code paneId} is, from the live machine's members: its role,
     * its project (its own label, else its PM's, as the rail places it), its
     * hc name, its bead (BeadsModel.beadOf), and what to call it.
     */
    static Agent agentOf(List<? extends FleetTree.Member> members, String paneId) {
        FleetTree.Member m = null;
        for (FleetTree.Member x : members) if (x.id.equals(paneId)) m = x;
        if (m == null) return null;
        String project = m.project;
        if (project.isEmpty()) {
            FleetTree.Project p = FleetTree.projectOf(FleetTree.build(members, null), paneId);
            project = p == null ? "" : p.name;
        }
        String role = m.role.isEmpty() && FleetTree.deaconSpace(m) && m.project.isEmpty() ? "" : m.role;
        String label = AgentNames.unnamed(m) ? AgentNames.UNNAMED : FleetPanes.displayTitle(m);
        return new Agent(m.id, role, project, m.name, BeadsModel.beadOf(m.id, members), label);
    }

    enum Tab { OVERVIEW, TASKS }

    /** The tab shown: Tasks only where there are tasks. */
    static Tab tab(Tab wanted, Agent agent) {
        return wanted == Tab.TASKS && agent != null && agent.hasTasks() ? Tab.TASKS : Tab.OVERVIEW;
    }

    /** One row of the Tasks tree as it folds. */
    static final class Row {
        final BeadsModel.Node node;
        final int depth;
        final boolean epic, folded, open;
        /** "3/7 done · 2 in progress" for an epic, else "". */
        final String progress;
        /** The row after an unfolded node's children: "4 closed". */
        final int closedAfter;

        Row(BeadsModel.Node node, int depth, boolean epic, boolean folded, boolean open, String progress, int closedAfter) {
            this.node = node;
            this.depth = depth;
            this.epic = epic;
            this.folded = folded;
            this.open = open;
            this.progress = progress;
            this.closedAfter = closedAfter;
        }
    }

    /** The tree as rows: epics first at depth 0, children under an unfolded parent, {@code open} beads expanded. */
    static List<Row> rows(List<BeadsModel.Node> roots, Set<String> folded, Set<String> open) {
        List<Row> out = new ArrayList<>();
        for (BeadsModel.Node n : roots) add(out, n, 0, folded, open);
        return out;
    }

    private static void add(List<Row> out, BeadsModel.Node n, int depth, Set<String> folded, Set<String> open) {
        boolean epic = depth == 0 && BeadsModel.isEpic(n.bead);
        boolean shut = folded.contains(n.bead.id);
        String progress = "";
        if (epic) {
            int working = 0;
            for (BeadsModel.Node k : n.children) if ("in_progress".equals(k.bead.status)) working++;
            BeadsModel.Epic e = BeadsModel.progress(n);
            progress = e.closed + "/" + e.total + " done" + (working > 0 ? " · " + working + " in progress" : "");
        }
        out.add(new Row(n, depth, epic, shut, open.contains(n.bead.id), progress, shut ? 0 : n.closed));
        if (shut) return;
        for (BeadsModel.Node k : n.children) add(out, k, depth + 1, folded, open);
    }

    /**
     * A tap on a bead's title (no disclosure triangles): open, it closes, with
     * its beads folded away; closed, it opens its plan and unfolds its beads.
     * True when it is now open.
     */
    static boolean toggle(String id, boolean kids, Set<String> open, Set<String> folded) {
        if (open.remove(id)) {
            if (kids) folded.add(id);
            return false;
        }
        open.add(id);
        folded.remove(id);
        return true;
    }

    /** The ids above {@code id} in the tree, nearest first: unfolded so the agent's own bead shows. */
    static List<String> parentsOf(List<BeadsModel.Node> roots, String id) {
        Map<String, String> up = new HashMap<>();
        for (BeadsModel.Node n : roots) parents(n, null, up);
        List<String> out = new ArrayList<>();
        for (String p = up.get(id); p != null && !out.contains(p); p = up.get(p)) out.add(p);
        return out;
    }

    private static void parents(BeadsModel.Node n, String parent, Map<String, String> up) {
        if (parent != null) up.put(n.bead.id, parent);
        for (BeadsModel.Node k : n.children) parents(k, n.bead.id, up);
    }

    /**
     * A bead's plan as one document (the Fable spec, the preview's plan()):
     * its description (without a first heading that only repeats its title),
     * then "### Design", "### Acceptance", "### Notes", and "### Outcome" when
     * it is closed; a section that already starts with a heading keeps it.
     * Empty when nothing is written.
     */
    static String plan(BeadsModel.Detail d) {
        String title = d.title == null ? "" : d.title.trim().toLowerCase(java.util.Locale.ROOT);
        List<String> parts = new ArrayList<>();
        for (String[] s : d.sections) {
            String name = s[0].equals("Description") ? "" : s[0];
            String text = section(name, s[1], title);
            if (!text.isEmpty()) parts.add(text);
        }
        if ("closed".equals(d.status) && d.closeReason != null) {
            String outcome = section("Outcome", d.closeReason, title);
            if (!outcome.isEmpty()) parts.add(outcome);
        }
        return String.join("\n\n", parts);
    }

    private static String section(String label, String text, String title) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "";
        if (label.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^#\\s+(.*)\\n?").matcher(t);
            if (m.find() && m.group(1).trim().toLowerCase(java.util.Locale.ROOT).equals(title)) t = t.substring(m.end()).trim();
            return t;
        }
        return t.matches("(?s)^#{1,6}\\s.*") ? t : "### " + label + "\n\n" + t;
    }

    /** "No plan written yet · 3 beads below" when a bead has no plan. */
    static String noPlan(BeadsModel.Node node) {
        int kids = node == null ? 0 : node.children.size() + node.closed;
        return "No plan written yet" + (kids > 0 ? " · " + kids + (kids == 1 ? " bead below" : " beads below") : "") + ".";
    }

    /** "wolf · 11-22 10:00": a comment's author and minute. */
    static String byLine(BeadsModel.Comment c) {
        String at = c.at == null ? "" : c.at.replace('T', ' ');
        if (at.length() >= 16) at = at.substring(5, 16);
        return (c.author == null ? "someone" : c.author) + (at.isEmpty() ? "" : " · " + at);
    }

    /**
     * Who is clearly working on bead {@code id}: the live agents on this
     * machine whose issue label is that bead and whose project (its own label,
     * or its parent's) is {@code project}. Never a guess from titles or names.
     */
    static List<FleetTree.Member> assignees(List<? extends FleetTree.Member> members, String id, String project) {
        Map<String, FleetTree.Member> byId = new HashMap<>();
        for (FleetTree.Member m : members) byId.put(m.id, m);
        List<FleetTree.Member> out = new ArrayList<>();
        for (FleetTree.Member m : members) {
            if (!(m instanceof BeadsModel.Term) || !id.equals(((BeadsModel.Term) m).issue)) continue;
            if (!m.isAgent() || !FleetTree.running(m)) continue;
            FleetTree.Member parent = byId.get(m.parent);
            String own = !m.project.isEmpty() ? m.project : parent == null ? "" : parent.project;
            if (own.equals(project)) out.add(m);
        }
        return out;
    }
}
