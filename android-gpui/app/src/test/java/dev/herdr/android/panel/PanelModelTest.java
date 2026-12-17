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

    // Source-text pin: docs/source-pins.md, "panel".
    @Test public void theActivityPlacesThePanelAndRoutesBackTypingAndQuotes() throws IOException {
        String gta = SourceText.terminal();
        assertTrue(gta.contains("if (workPanelBack()) return;"));
        assertTrue(gta.contains("@Override public boolean typing() { return imeShown || (composer != null && composer.busy() != null); }"));
        assertTrue(gta.contains("private void quoteToDraft(String header, String text)"));
        String panel = SourceText.of("WorkPanel");
        // The engine's reads first (it gates them itself), then a bead read alone, as BeadReads
        // picks it (BeadReadsTest), asked with the panel's own flags, connection and clocks; its
        // answer goes back to BeadReads; never a redraw under a selection.
        assertEquals("{\n        if (agent == null) return;\n"
                + "        sync.select(host.machine(), machine);\n"
                + "        syncReads();\n"
                + "        sync.tick();\n"
                + "        reads.connection(host.liveConnection());\n"
                + "        BeadReads.Read next = reads.next(paused, host.typing(),\n"
                + "                PanelModel.tab(tab, agent) == PanelModel.Tab.TASKS && !deacon(), open, visible, beadsKept,\n"
                + "                System::currentTimeMillis, SystemClock.elapsedRealtime());\n"
                + "        if (next != null) readBead(next);\n    }", SourceText.body(panel, "step"));
        // What the panel answers BeadReads with, what a read sends, and where its answer goes.
        assertTrue(panel.contains("    private final BeadReads.Kept beadsKept = new BeadReads.Kept() {\n"
                + "        @Override public boolean mirrored(String id) {\n            return WorkPanel.this.mirrored(id);\n        }\n\n"
                + "        @Override public String key(String id) {\n            return beadKey(id);\n        }\n\n"
                + "        @Override public BeadCache.Entry cached(String key) {\n            return cache.get(key);\n        }\n\n"
                + "        @Override public String storeFp(String id) {\n            return WorkPanel.this.storeFp(id);\n        }\n\n"
                + "        @Override public boolean keep(String key, BeadCache.Entry entry) {\n            return cache.put(key, entry, thread);\n        }\n    };\n"));
        assertEquals("{\n        return BeadCache.key(hostId, storeOf(id), id);\n    }", SourceText.body(panel, "beadKey"));
        assertEquals("{\n        BeadsModel.Store store = stores.map.get(storeOf(id));\n"
                + "        return store == null || store.fp == null ? \"\" : store.fp;\n    }", SourceText.body(panel, "storeFp"));
        String read = SourceText.body(panel, "readBead");
        assertTrue(read.startsWith("{\n        JSONObject op = json(\"beads.read\");\n"
                + "        put(op, \"project\", storeOf(read.id));\n        put(op, \"id\", read.id);\n"
                + "        if (read.confirm) put(op, \"confirm\", true);\n"));
        // Sent on the connection it was chosen for, never on whichever is current when it starts.
        assertTrue(read.contains("                reply = new JSONObject(host.opOn(read.connection, json));\n"));
        // No answer (the connection gone, a missing library) reaches done as null; every answer does.
        assertTrue(read.contains("            } catch (HostSwitched gone) {\n                reply = null;\n"));
        assertTrue(read.contains("            } catch (LinkageError e) {\n                reply = null;\n"));
        assertTrue(read.contains("            main.post(() -> {\n"
                + "                reads.done(read, answer, host.liveConnection(), beadsKept, System::currentTimeMillis,\n"
                + "                        SystemClock.elapsedRealtime());\n"
                + "                redraw(false);\n                main.post(tick);\n            });\n"));
        // A saved-host change starts BeadReads over with what the panel read.
        assertTrue(SourceText.body(panel, "select").contains("        if (!this.hostId.equals(hostId == null ? \"\" : hostId)) {\n"
                + "            stores.forget();\n            beadsNow = null;\n            visible.clear();\n"
                + "            reads.machineChanged();\n        }\n"));
        // Opening a bead read alone here asks at once; a mirror-only row's wait is not this panel's;
        // its error is a tap to try again.
        assertTrue(SourceText.body(panel, "opened").contains("        reads.askNow(beadKey(id));\n"));
        // Both ways a bead opens itself go through opened: a worker's own bead, and a doc's link.
        assertTrue(panel.contains("        if (own != null && !own.equals(ownOpened)) {\n            ownOpened = own;\n"
                + "            for (String p : PanelModel.parentsOf(roots, own)) folded.remove(p);\n"
                + "            if (open.add(own)) opened(own);\n"));
        assertTrue(SourceText.body(panel, "openBead").contains("        if (open.add(id)) opened(id);\n        redraw(true);\n"));
        assertTrue(panel.contains("                if (at.readsAlone) reads.askNow(at.key.apply(id));\n"));
        assertTrue(SourceText.body(panel, "plan").contains("            String error = at.readsAlone ? reads.error(key) : null;\n"
                + "            if (error != null) {\n"
                + "                TextView again = warn(\"Can't read it: \" + error + \" \\u00b7 tap to try again\");\n"
                + "                again.setOnClickListener(v -> {\n                    reads.askNow(key);\n                    main.post(tick);\n                });\n"));
        assertTrue(SourceText.terminal().contains("            @Override public long liveConnection() {\n"
                + "                Connection now;\n                synchronized (stateLock) { now = connection; }\n"
                + "                return now == null || now.isClosed() || now.remoteHandle <= 0 ? 0 : now.generation;\n            }"));
        assertTrue(SourceText.terminal().contains("            @Override public String opOn(long expected, String json) {\n"
                + "                Connection now;\n                synchronized (stateLock) { now = connection; }\n"
                + "                if (now == null || now.isClosed() || now.remoteHandle <= 0 || now.generation != expected) {\n"
                + "                    throw new HostSwitched();\n                }\n"
                + "                return RemoteNative.sessionAction(now.remoteHandle, json);\n            }"));
        assertTrue(panel.contains("if (!force && SelectableText.anySelected(body)) { pending = true; return; }"));
        assertTrue(panel.contains("new Thread(task, \"herdr-panel\")"));
    }
}
