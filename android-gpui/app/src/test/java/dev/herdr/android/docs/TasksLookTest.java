package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/** Wolf's Tasks and loading refinements (11-22), without a window. */
public final class TasksLookTest {
    @Test public void aTitleTapOpensAndTheSameTapClosesWithItsBeads() {
        Set<String> open = new HashSet<>(), folded = new HashSet<>();
        assertTrue(PanelModel.toggle("e1", true, open, folded));
        assertTrue(open.contains("e1") && !folded.contains("e1"));
        assertFalse(PanelModel.toggle("e1", true, open, folded));
        assertFalse(open.contains("e1"));
        assertTrue(folded.contains("e1"));
        // Opened again, its beads come back with its plan.
        assertTrue(PanelModel.toggle("e1", true, open, folded));
        assertFalse(folded.contains("e1"));
        // A leaf has nothing to fold.
        PanelModel.toggle("b1", false, open, folded);
        PanelModel.toggle("b1", false, open, folded);
        assertFalse(folded.contains("b1"));
    }

    // Source-text pin: docs/source-pins.md, "docs".
    @Test public void tasksHaveRoundMarkersNoTrianglesAndSmallEqualSides() throws IOException {
        String panel = SourceText.of("WorkPanel");
        String row = panel.substring(panel.indexOf("private View row(PanelModel.Row r, Where at) {"), panel.indexOf("private View plan(PanelModel.Row r, Where at) {"));
        assertFalse(panel.contains("RailDisclosure"));
        assertFalse(row.contains("\"▴\""));
        assertTrue(row.contains("dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);"));
        assertTrue(row.contains("PanelModel.toggle(id, kids, at.open, at.folded)"));
        assertEquals(12, WorkPanel.TASKS_SIDE_DP);
        assertTrue(panel.contains("body.setPadding(side, body.getPaddingTop(), side, body.getPaddingBottom());"));
        // Dense (Wolf: the gaps about 30% of before): a 24 dp row with 2 dp above and below,
        // so a one-line title's gap to the next is about 6 dp, down from about 19.
        assertEquals(24, WorkPanel.TASK_ROW_DP);
        assertEquals(2, WorkPanel.TASK_PAD_DP);
        assertEquals(WorkPanel.MARK_DP + WorkPanel.MARK_GAP_DP, WorkPanel.TITLE_AT_DP);
        assertTrue(panel.contains("box.setPadding(dp(INDENT_DP * r.depth + TITLE_AT_DP)"));
    }

    private static final long NOW = 100_000_000;

    private static PanelSync.Beads beads(BeadsMirror mirror, long atMs, String error) {
        return new PanelSync.Beads("m", mirror, atMs, error, false);
    }

    @Test public void theTasksSkeletonEndsWithTheFirstAnswerAndKeptBeadsSayTheirAge() throws Exception {
        PanelModel.TaskStores t = new PanelModel.TaskStores();
        assertTrue(t.skeleton());
        String waiting = t.signature();
        // Nothing kept and nothing wrong: still loading, so the skeleton stays.
        t.take(beads(BeadsMirror.of(""), 0, null), () -> NOW);
        assertTrue(t.skeleton());
        assertEquals(waiting, t.signature());
        // A read that answers with no stores and no error ends it, and a redraw sees that (t46v).
        t.take(beads(BeadsMirror.of(""), NOW, null), () -> NOW);
        assertFalse(t.skeleton());
        assertTrue(t.map.isEmpty());
        assertFalse(waiting.equals(t.signature()));
        // Kept beads draw at once, saying their age once older than a fresh read would be.
        BeadsMirror kept = BeadsMirror.of(BeadsMirror.merge("", BeadsMirror.parseDump(BeadsMirrorTest.chunk("demo", "11.5", BeadsMirrorTest.EXPORT))));
        long old = NOW - PanelModel.BEADS_AGE_SHOWN_MS - 1;
        t.take(beads(kept, old, null), () -> NOW);
        assertEquals(java.util.Collections.singleton("demo"), t.map.keySet());
        assertEquals(old, t.keptAt);
        String aged = t.signature();
        t.take(beads(kept, NOW - PanelModel.BEADS_AGE_SHOWN_MS, null), () -> NOW);
        assertEquals("young enough says nothing", 0, t.keptAt);
        assertFalse("and the age line goes", aged.equals(t.signature()));
        // A failed read with nothing kept ends the skeleton too, and says why.
        PanelModel.TaskStores failed = new PanelModel.TaskStores();
        failed.take(beads(BeadsMirror.of(""), 0, "unreachable"), () -> NOW);
        assertFalse(failed.skeleton());
        assertEquals("unreachable", failed.error);
        // The signature changes with a store's fingerprint and with the error.
        String fp = t.signature();
        t.take(beads(mirror("11.6"), NOW, null), () -> NOW);
        assertFalse("a store moved", fp.equals(t.signature()));
        String fine = t.signature();
        t.take(beads(mirror("11.6"), NOW, "unreachable"), () -> NOW);
        assertFalse("a read failed", fine.equals(t.signature()));
        // Another machine: back to the skeleton, with no error or age of the last.
        t.take(beads(kept, old, "unreachable"), () -> NOW);
        t.forget();
        assertTrue(t.skeleton());
        assertEquals(null, t.error);
        assertEquals(0, t.keptAt);
        assertEquals(waiting, t.signature());
    }

    private static BeadsMirror mirror(String fp) throws Exception {
        return BeadsMirror.of(BeadsMirror.merge("", BeadsMirror.parseDump(BeadsMirrorTest.chunk("demo", fp, BeadsMirrorTest.EXPORT))));
    }

    @Test public void aLoadingMirrorAfterAnAnswerKeepsTheStoresTheirAgeAndError() throws Exception {
        // The connection goes, or is not yet proven again, on the same machine: the engine's
        // mirror reads as loading, and Tasks keeps what it had rather than "No epics or beads".
        PanelModel.TaskStores t = new PanelModel.TaskStores();
        long old = NOW - PanelModel.BEADS_AGE_SHOWN_MS - 1;
        t.take(beads(mirror("11.5"), old, "unreachable"), () -> NOW);
        String had = t.signature();
        t.take(beads(BeadsMirror.of(""), 0, null), () -> NOW);
        assertFalse(t.skeleton());
        assertEquals(java.util.Collections.singleton("demo"), t.map.keySet());
        assertEquals(old, t.keptAt);
        assertEquals("unreachable", t.error);
        assertEquals(had, t.signature());
        // Even an answer with nothing kept is kept so: an empty store still is not the skeleton.
        PanelModel.TaskStores empty = new PanelModel.TaskStores();
        empty.take(beads(BeadsMirror.of(""), NOW, null), () -> NOW);
        empty.take(beads(BeadsMirror.of(""), 0, null), () -> NOW);
        assertFalse(empty.skeleton());
    }

    @Test public void theAgeIsReadAfterTheStoresAreTakenAndOnlyForAKeptRead() throws Exception {
        long[] clock = {NOW};
        int[] reads = {0};
        PanelModel.TaskStores t = new PanelModel.TaskStores();
        t.take(beads(BeadsMirror.of(""), 0, "unreachable"), () -> { reads[0]++; return clock[0]; });
        assertEquals("a read never kept has no age to say", 0, reads[0]);
        t.take(beads(mirror("11.5"), NOW - PanelModel.BEADS_AGE_SHOWN_MS - 1, null), () -> { reads[0]++; return clock[0]; });
        assertEquals(1, reads[0]);
    }

    // Source-text pin: docs/source-pins.md, "docs". Wiring, needs a device test.
    @Test public void tasksTakesTheKeptMirrorBeforeDrawingAndRedrawsOnIt() {
        String panel = SourceText.of("WorkPanel");
        String tasks = panel.substring(panel.indexOf("private void tasks() {"), panel.indexOf("private static final class Where {"));
        // The engine's kept mirror (factory-9zz.14) before anything is drawn from the stores.
        int sync = tasks.indexOf("syncStores(SyncEngine.Priority.VISIBLE);");
        int projection = tasks.indexOf("BeadsModel.projectBeads(stores.map)");
        assertTrue(sync >= 0 && projection >= 0 && sync < projection);
        assertTrue(tasks.contains("if (stores.skeleton()) { body.addView(new Skeleton(activity, chrome, 6, TASK_SHAPE)); return; }"));
        assertTrue(tasks.contains("if (stores.keptAt > 0) body.addView(dim(\"beads from \" + BeadCache.age(stores.keptAt, System.currentTimeMillis())));"));
        // The priority it is asked, the mirror it keeps for the beads' own reads, and what it takes.
        assertEquals("{\n        PanelSync.Beads b = sync.beads(PanelSync.HERE, priority);\n        beadsNow = b;\n"
                + "        stores.take(b, System::currentTimeMillis);\n    }", SourceText.body(panel, "syncStores"));
        String sig = panel.substring(panel.indexOf("private String signature("), panel.indexOf("private void styleTab("));
        assertTrue(sig.contains("s.append('|').append(stores.signature())"));
        // Forgotten only when the saved host changes (the block is pinned in PanelModelTest).
        assertEquals(1, panel.split("stores\\.forget\\(\\);", -1).length - 1);
        assertTrue(SourceText.body(panel, "select").contains("if (!this.hostId.equals(hostId == null ? \"\" : hostId)) {\n            stores.forget();"));
    }

    // Source-text pin: docs/source-pins.md, "docs".
    @Test public void theDeaconsOtherMachinesNeverWaitOnAReadThatNeverComes() throws IOException {
        String panel = SourceText.of("WorkPanel");
        assertTrue(panel.contains("this::kept, this::beadKey, true);"));
        assertTrue(panel.contains("id -> scope + \"\\n\" + id, false);"));
        assertTrue(panel.contains("box.addView(at.readsAlone ? new Skeleton(activity, chrome, 3, TEXT_SHAPE) : dim("));
        assertFalse(panel.contains("DOC_MS") || panel.contains("STORES_MS"));
    }

    // Source-text pin: docs/source-pins.md, "docs".
    @Test public void loadingIsOneSkeletonNeverDots() throws IOException {
        for (String name : new String[] {"WorkPanel", "UsageView", "UsageModel"}) {
            String s = SourceText.of(name);
            for (String dots : new String[] {"Reading its plan…", "'s beads…", "refreshing…", "\"asking…\"", "· asking…"}) {
                assertFalse(name + " " + dots, s.contains(dots));
            }
        }
        String panel = SourceText.of("WorkPanel");
        assertTrue(panel.contains("new Skeleton(activity, chrome, 6, TASK_SHAPE)"));
        assertTrue(panel.contains("new Skeleton(activity, chrome, 8, TEXT_SHAPE)"));
        assertTrue(panel.contains("new Skeleton(activity, chrome, 3, TEXT_SHAPE)"));
        assertTrue(SourceText.of("UsageView").contains("new Skeleton(activity, chrome, 3, LOADING_SHAPE)"));
        // Sized like what comes: a Tasks row's height and its title's start.
        assertEquals(WorkPanel.TASK_ROW_DP + 2 * WorkPanel.TASK_PAD_DP, WorkPanel.TASK_SHAPE.rowDp);
        assertEquals(WorkPanel.TITLE_AT_DP, WorkPanel.TASK_SHAPE.leadDp);
        assertEquals(WorkPanel.LINE_DP, WorkPanel.TEXT_SHAPE.rowDp);
        // Dark bars on the palette's raised fill, a slow pulse, and TalkBack hears "Loading".
        String skeleton = SourceText.of("Skeleton");
        assertTrue(skeleton.contains("shape.setColor(chrome.raised);"));
        assertTrue(Skeleton.PULSE_MS >= 1000);
        assertTrue(skeleton.contains("setContentDescription(\"Loading\");"));
        assertTrue(skeleton.contains("pulse.cancel();"));
    }
}
