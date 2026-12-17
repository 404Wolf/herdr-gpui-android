package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.junit.Test;

/** The right panel's choices, without a window (synthetic agents and beads). */
public final class PanelModelTest {
    private static List<BeadsModel.Node> tree() {
        return BeadsModel.beadTree(BeadsModel.parseBeads("[{\"id\":\"demo-1\",\"title\":\"Epic\",\"status\":\"open\",\"issue_type\":\"epic\"},"
                + "{\"id\":\"demo-1.1\",\"title\":\"Done one\",\"status\":\"closed\",\"parent\":\"demo-1\"},"
                + "{\"id\":\"demo-1.2\",\"title\":\"Working one\",\"status\":\"in_progress\",\"parent\":\"demo-1\"},"
                + "{\"id\":\"demo-1.2.1\",\"title\":\"Sub task\",\"status\":\"open\",\"parent\":\"demo-1.2\"},"
                + "{\"id\":\"demo-9\",\"title\":\"Loose\",\"status\":\"open\"}]").beads);
    }

    @Test public void theAgentOnScreenIsKnownByItsRoleProjectNameAndBead() throws Exception {
        JSONArray panes = new JSONArray("[{\"id\":\"t2\",\"role\":\"pm\",\"project\":\"demo\",\"name\":\"demo-pm\",\"workspace_id\":\"s1\",\"kind\":\"claude\"},"
                + "{\"id\":\"t3\",\"role\":\"worker\",\"project\":\"demo\",\"name\":\"agent-a\",\"issue\":\"demo-1.2\",\"parent\":\"t2\",\"workspace_id\":\"s1\",\"kind\":\"claude\"}]");
        List<? extends FleetTree.Member> members = BeadsModel.terms(null, null, panes);
        PanelModel.Agent pm = PanelModel.agentOf(members, "t2");
        assertEquals("demo", pm.doc());
        assertTrue(pm.hasTasks());
        PanelModel.Agent worker = PanelModel.agentOf(members, "t3");
        assertEquals("demo/agent-a", worker.doc());
        assertEquals("demo-1.2", worker.bead);
        assertEquals("agent-a", worker.label);
        assertNull(PanelModel.agentOf(members, "t9"));
        PanelModel.Agent deacon = new PanelModel.Agent("t1", "deacon", "", "deacon", null, "Deacon");
        assertEquals("_deacon", deacon.doc());
        // The deacon's Tasks: every task on every machine (factory-9zz.14).
        assertTrue(deacon.hasTasks());
        assertEquals(PanelModel.Tab.TASKS, PanelModel.tab(PanelModel.Tab.TASKS, deacon));
        assertEquals(PanelModel.Tab.TASKS, PanelModel.tab(PanelModel.Tab.TASKS, pm));
    }

    @Test public void tasksRowsFoldAndOpenAndSayAnEpicsProgress() {
        List<BeadsModel.Node> roots = tree();
        List<PanelModel.Row> rows = PanelModel.rows(roots, Collections.emptySet(), new HashSet<>(Collections.singleton("demo-1.2")));
        List<String> ids = new ArrayList<>();
        for (PanelModel.Row r : rows) ids.add(r.depth + ":" + r.node.bead.id + (r.open ? "+" : ""));
        assertTrue(ids.contains("1:demo-1.2+"));
        assertTrue(ids.contains("2:demo-1.2.1"));
        assertTrue(ids.contains("0:demo-9"));
        PanelModel.Row epic = rows.get(0);
        assertTrue(epic.epic);
        assertTrue(epic.progress, epic.progress.matches("1/3 done · 1 in progress|1/2 done · 1 in progress"));
        Set<String> folded = new HashSet<>(Collections.singleton("demo-1"));
        List<PanelModel.Row> shut = PanelModel.rows(roots, folded, Collections.emptySet());
        assertEquals(Arrays.asList("demo-1", "demo-9"), Arrays.asList(shut.get(0).node.bead.id, shut.get(1).node.bead.id));
        assertEquals(Arrays.asList("demo-1.2", "demo-1"), PanelModel.parentsOf(roots, "demo-1.2.1"));
    }

    @Test public void aBeadsPlanIsOneDocumentInTheFableOrder() {
        BeadsModel.Detail d = new BeadsModel.Detail();
        d.title = "Fix it";
        d.status = "closed";
        d.closeReason = "Shipped in #70.";
        d.sections.add(new String[] {"Description", "# Fix it\n\nWhy and what."});
        d.sections.add(new String[] {"Design", "One column."});
        d.sections.add(new String[] {"Acceptance", "## Done when\n\nIt works."});
        assertEquals("Why and what.\n\n### Design\n\nOne column.\n\n## Done when\n\nIt works.\n\n### Outcome\n\nShipped in #70.",
                PanelModel.plan(d));
        d.status = "open";
        assertFalse(PanelModel.plan(d).contains("Outcome"));
        BeadsModel.Detail empty = new BeadsModel.Detail();
        empty.title = "x";
        assertEquals("", PanelModel.plan(empty));
        assertEquals("No plan written yet · 2 beads below.", PanelModel.noPlan(tree().get(0)));
        assertEquals("wolf · 11-22 10:00", PanelModel.byLine(new BeadsModel.Comment("wolf", "t", "2026-11-22T10:00:00Z")));
    }

    @Test public void thePanelSplitsTheUnfoldedScreenAndCoversTheCover() {
        WorkPanelLayout cover = WorkPanelLayout.of(412, false, false);
        assertFalse(cover.shown);
        assertTrue(cover.toggle && cover.overlay);
        assertTrue(WorkPanelLayout.of(412, false, true).shown);
        WorkPanelLayout fold = WorkPanelLayout.of(840, false, false);
        assertTrue(fold.shown && !fold.overlay && !fold.toggle);
        assertEquals(0.5f, fold.share, 0f);
        assertTrue(WorkPanelLayout.splitsWithRail(840, false));
        assertFalse(WorkPanelLayout.splitsWithRail(1280, false));
        assertEquals(0.3f, WorkPanelLayout.of(1280, false, false).share, 0f);
        assertFalse(WorkPanelLayout.of(840, true, true).shown);
        assertFalse(WorkPanelLayout.splitsWithRail(840, true));
    }

    private static final String READ = "\u001e[{\"id\":\"x-1\",\"title\":\"Fix\",\"status\":\"open\"}]\n\u001d[]\n"
            + "\u001cabc fresh\n\u001fok\n\n\u0007\n\u001d[]\n\u001fok\n";
    private static final long NOW = 100_000_000;

    /** The panel's beads as nextBeadRead sees them: some in the mirror, some kept alone, stores' fingerprints. */
    private static final class Kept implements PanelModel.BeadsKept {
        final Set<String> mirror = new HashSet<>();
        final java.util.Map<String, BeadCache.Entry> cache = new java.util.HashMap<>();
        final java.util.Map<String, String> fps = new java.util.HashMap<>();
        final Set<String> refreshed = new HashSet<>(), confirmed = new HashSet<>();

        @Override public boolean mirrored(String id) { return mirror.contains(id); }
        @Override public String key(String id) { return "h\ns\n" + id; }
        @Override public BeadCache.Entry cached(String key) { return cache.get(key); }
        @Override public String storeFp(String id) { return fps.getOrDefault(id, ""); }

        void keep(String id, String text, long ageMs, String fp) {
            cache.put(key(id), new BeadCache.Entry(text, NOW - ageMs, fp));
        }

        /** The next pick, on a project's Tasks with nothing in flight: "id", "id confirm" or "none". */
        String next(List<String> open, List<String> visible) {
            return next(false, false, false, true, open, visible);
        }

        String next(boolean inFlight, boolean paused, boolean typing, boolean tasks, List<String> open, List<String> visible) {
            PanelModel.BeadRead r = PanelModel.nextBeadRead(inFlight, paused, typing, tasks, open, visible,
                    refreshed, confirmed, this, NOW);
            return r == null ? "none" : r.id + (r.confirm ? " confirm" : "");
        }
    }

    @Test public void aBeadIsReadAloneOneAtATimeNeverInFlightPausedTypingOrOffTasks() {
        List<String> open = Arrays.asList("x-1"), none = Collections.emptyList();
        Kept k = new Kept();
        assertEquals("none", k.next(true, false, false, true, open, none));
        assertEquals("none", k.next(false, true, false, true, open, none));
        assertEquals("while Wolf types", "none", k.next(false, false, true, true, open, none));
        assertEquals("Overview, or the deacon's", "none", k.next(false, false, false, false, open, none));
        assertTrue("nothing was marked while it waited", k.refreshed.isEmpty());
        assertEquals("x-1", k.next(open, none));
    }

    @Test public void openBeadsTheMirrorLacksAreReadWhenStaleOncePerOpenAndAgainWhenTheirStoreMoves() {
        Kept k = new Kept();
        List<String> open = Arrays.asList("m-1", "x-1", "y-1"), none = Collections.emptyList();
        k.mirror.add("m-1");
        k.keep("y-1", READ, 0, "");
        // None kept: read; once its read is kept, the next pick moves on.
        assertEquals("x-1", k.next(open, none));
        k.keep("x-1", READ, 0, "");
        assertEquals("each once", "none", k.next(open, none));
        // Kept but older than a fresh read: read once per open.
        k.keep("y-1", READ, PanelModel.BEAD_FRESH_MS + 1, "");
        assertEquals("y-1", k.next(open, none));
        assertEquals("none", k.next(open, none));
        // Its store moved since: read again, even this open.
        k.keep("y-1", READ, 0, "fp-1");
        k.fps.put("y-1", "fp-2");
        assertEquals("y-1", k.next(open, none));
        // A read that may be stale is confirmed, once per open.
        k.fps.clear();
        k.keep("y-1", READ.replace("abc fresh", "abc maybe"), 0, "");
        assertEquals("y-1 confirm", k.next(open, none));
        assertEquals("none", k.next(open, none));
    }

    @Test public void beadsInViewAreReadAheadAfterTheOpenOnesWhenTheirKeptReadIsOld() {
        Kept k = new Kept();
        List<String> open = Arrays.asList("x-1"), visible = Arrays.asList("m-1", "v-1", "v-2", "v-3");
        k.mirror.add("m-1");
        k.keep("v-1", READ, PanelModel.PREFETCH_MS - 1, "");
        k.keep("v-2", READ, PanelModel.PREFETCH_MS, "");
        assertEquals("an open bead first", "x-1", k.next(open, visible));
        k.keep("x-1", READ, 0, "");
        assertEquals("then one in view whose read is old", "v-2", k.next(open, visible));
        assertEquals("or not kept", "v-3", k.next(open, visible));
        assertEquals("each once per open", "none", k.next(open, visible));
    }

    // Source-text pin: docs/source-pins.md, "panel".
    @Test public void theActivityPlacesThePanelAndRoutesBackTypingAndQuotes() throws IOException {
        String gta = SourceText.terminal();
        assertTrue(gta.contains("if (workPanelBack()) return;"));
        assertTrue(gta.contains("@Override public boolean typing() { return imeShown || (composer != null && composer.busy() != null); }"));
        assertTrue(gta.contains("private void quoteToDraft(String header, String text)"));
        String panel = SourceText.of("WorkPanel");
        // The engine's reads first (it gates them itself), then a bead read alone, as nextBeadRead
        // picks it (tested above), asked with the panel's own flags and sets; never a redraw under
        // a selection.
        assertEquals("        if (agent == null) return;\n"
                + "        sync.select(host.machine(), machine);\n"
                + "        syncReads();\n"
                + "        sync.tick();\n"
                + "        PanelModel.BeadRead next = PanelModel.nextBeadRead(inFlight, paused, host.typing(),\n"
                + "                PanelModel.tab(tab, agent) == PanelModel.Tab.TASKS && !deacon(), open, visible, refreshed, confirmed,\n"
                + "                beadsKept, System.currentTimeMillis());\n"
                + "        if (next != null) readBead(next.id, next.confirm);\n",
                SourceText.section(panel, "    private void step() {\n", "    }\n").substring("    private void step() {\n".length()));
        String kept = SourceText.section(panel, "private final PanelModel.BeadsKept beadsKept = ", "    };\n");
        for (String call : new String[] {"return WorkPanel.this.mirrored(id);", "return beadKey(id);", "return cache.get(key);",
                "return WorkPanel.this.storeFp(id);"}) {
            assertTrue(call, kept.contains(call));
        }
        assertTrue(panel.contains("if (!force && SelectableText.anySelected(body)) { pending = true; return; }"));
        assertTrue(panel.contains("new Thread(task, \"herdr-panel\")"));
    }
}
