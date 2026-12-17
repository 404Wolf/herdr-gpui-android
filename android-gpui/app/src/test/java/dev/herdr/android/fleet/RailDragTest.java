package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.SourceText;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

/** Dragging the rail's groups, repos and PMs (factory-r8f.8), without a window. */
public final class RailDragTest {
    @Test public void theRailScrollsNearItsEdgesFasterNearerThem() {
        int h = 1000, edge = 100, max = 36;
        assertEquals(0f, RailDrag.scrollStep(500, h, edge, max), 0f);
        assertEquals(-max, RailDrag.scrollStep(0, h, edge, max), 1e-3f);
        assertEquals(-max / 2f, RailDrag.scrollStep(50, h, edge, max), 1e-3f);
        assertEquals(max / 2f, RailDrag.scrollStep(950, h, edge, max), 1e-3f);
        assertEquals(max, RailDrag.scrollStep(1200, h, edge, max), 1e-3f);
        assertEquals(0f, RailDrag.scrollStep(10, 0, edge, max), 0f);
    }

    /** The rail's frames while a finger is held still: each frame's landing point, until it stops. */
    private static List<Float> frames(RailDrag.Finger f, int[] scrollY, int height, int end) {
        List<Float> lands = new ArrayList<>();
        for (int frame = 0; frame < 1000; frame++) {
            float step = f.step(height, 100, 18);
            if (step == 0) break;
            int before = scrollY[0];
            scrollY[0] = Math.min(end, Math.max(0, before + Math.round(step)));
            float y = f.scrolled(before, scrollY[0]);
            if (y < 0) break;
            lands.add(y);
        }
        return lands;
    }

    @Test public void aStillFingerAtAnEdgeKeepsScrollingAndTheTargetFollows() {
        // Audit t483: the finger was kept in content terms, so scrolling moved it out of the edge zone.
        int h = 1000, end = 2000;
        RailDrag.Finger f = new RailDrag.Finger();
        assertEquals("not over the rail", 0f, f.step(h, 100, 18), 0f);
        // Scrolled to 1000, the finger 50 px above the viewport's bottom: at half speed, down, every
        // frame to the list's end, and where it lands moves with the rows under it.
        int[] scrollY = {1000};
        f.at(1950, scrollY[0]);
        List<Float> lands = frames(f, scrollY, h, end);
        assertEquals(end, scrollY[0]);
        assertEquals(112, lands.size());
        assertEquals(950f + 1009, lands.get(0), 0f);
        assertEquals(950f + 1018, lands.get(1), 0f);
        assertEquals(950f + end, lands.get(111), 0f);
        // At the end nothing moves: no landing point, so the frames stop.
        assertEquals(-1f, f.scrolled(end, end), 0f);
        // 50 px below the viewport's top, the rows scrolled to 1000: up, to the top.
        f.at(1050, 1000);
        assertEquals(-9f, f.step(h, 100, 18), 1e-3f);
        scrollY[0] = 1000;
        lands = frames(f, scrollY, h, end);
        assertEquals(0, scrollY[0]);
        assertEquals(50f, lands.get(lands.size() - 1), 0f);
        // Exactly at the top: still over the rail, at full speed up; a subpixel above it is not.
        f.at(1000, 1000);
        assertEquals(-18f, f.step(h, 100, 18), 0f);
        f.at(999.6f, 1000);
        assertEquals(0f, f.step(h, 100, 18), 0f);
        // A finger between pixels stays there: its speed and where it lands are not rounded.
        f.at(1950.4f, 1000);
        assertEquals(9.072f, f.step(h, 100, 18), 1e-3f);
        assertEquals(1959.4f, f.scrolled(1000, 1009), 1e-3f);
        // Off the rail: no scroll, nowhere to land.
        f.gone();
        assertEquals(0f, f.step(h, 100, 18), 0f);
        assertEquals(-1f, f.scrolled(0, 100), 0f);
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void theDragAndEachFrameAskTheFinger() throws IOException {
        String drag = SourceText.of("RailDrag");
        // Every drag event of a rail row reaches the finger as it comes, nothing kept from an
        // earlier one to skip it by.
        assertTrue(drag.contains("        rows.setOnDragListener(this::onDrag);\n"));
        assertTrue(SourceText.body(drag, "onDrag").startsWith("{\n        Object state = e.getLocalState();\n"
                + "        if (!(state instanceof Ref)) return false;\n        Ref item = (Ref) state;\n"
                + "        switch (e.getAction()) {\n            case DragEvent.ACTION_DRAG_STARTED:\n                return true;\n"
                + "            case DragEvent.ACTION_DRAG_LOCATION:\n"
                + "                finger.at(e.getY(), scroll.getScrollY());\n"
                + "                dragging = item;\n                show(item, e.getY());\n                autoScroll();\n"));
        assertFalse(drag.contains("lastY"));
        assertEquals(48, RailDrag.EDGE_DP);
        assertEquals(18, RailDrag.MAX_SCROLL_DP);
        assertTrue(drag.contains("            case DragEvent.ACTION_DRAG_EXITED:\n                finger.gone();\n"));
        assertTrue(drag.contains("            case DragEvent.ACTION_DRAG_ENDED:\n                finger.gone();\n"));
        assertEquals("{\n        if (scrolling) return;\n        scrolling = true;\n"
                + "        scroll.postOnAnimation(new Runnable() {\n            @Override public void run() {\n"
                + "                float step = finger.step(scroll.getHeight(), dp(EDGE_DP), dp(MAX_SCROLL_DP));\n"
                + "                if (dragged == null || dragging == null || step == 0) { scrolling = false; return; }\n"
                + "                int before = scroll.getScrollY();\n"
                + "                scroll.scrollBy(0, Math.round(step));\n"
                + "                float y = finger.scrolled(before, scroll.getScrollY());\n"
                + "                if (y < 0) { scrolling = false; return; }\n"
                + "                show(dragging, y);\n"
                + "                scroll.postOnAnimation(this);\n"
                + "            }\n        });\n    }", SourceText.body(drag, "autoScroll"));
    }

    @Test public void aDropIsDrawnAtOnceAsTheCoreWritesIt() throws Exception {
        JSONObject order = new JSONObject("{\"repos\":[\"mono\"],\"projects\":{},\"groups\":[\"herdr\"],\"future\":1}");
        RailOrder.Move m = new RailOrder.Move("groups", "agents", "herdr", false, Arrays.asList("herdr", "agents"));
        JSONObject got = RailOrder.applied(order, m);
        assertEquals("[\"agents\",\"herdr\"]", got.getJSONArray("groups").toString());
        assertEquals(1, got.getInt("future"));
        assertEquals("[\"mono\"]", got.getJSONArray("repos").toString());
        JSONObject inGroup = RailOrder.applied(null, new RailOrder.Move("group:herdr", "b", "a", false, Arrays.asList("a", "b")));
        assertEquals("[\"b\",\"a\"]", inGroup.getJSONObject("grouped").getJSONArray("herdr").toString());
        JSONObject inRepo = RailOrder.applied(null, new RailOrder.Move("repo:", "b", "a", false, Arrays.asList("a", "b")));
        assertEquals("[\"b\",\"a\"]", inRepo.getJSONObject("projects").getJSONArray("").toString());
        // Nothing moves: the order as it was.
        assertTrue(RailOrder.applied(order, new RailOrder.Move("groups", "herdr", "herdr", true, Arrays.asList("herdr"))) == order);
    }

    // Source-text pin: docs/source-pins.md, "fleet".
    @Test public void aLongPressArmsTheDragAndALiftInPlaceStillOpensTheMenu() throws IOException {
        String drag = SourceText.of("RailDrag");
        assertTrue(drag.contains("row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);"));
        assertTrue(drag.contains("row.getParent().requestDisallowInterceptTouchEvent(true);"));
        assertTrue(drag.contains("getScaledTouchSlop()"));
        assertTrue(drag.contains("row.startDragAndDrop(ClipData.newPlainText(\"rail\", \"\"), new View.DragShadowBuilder(row), ref, 0)"));
        // Lifted without moving: the menu, as before.
        int up = drag.indexOf("case MotionEvent.ACTION_UP:");
        assertTrue(drag.substring(up, up + 300).contains("if (menu != null) menu.run();"));
        // Ended without a drop writes nothing and puts the row back.
        int ended = drag.indexOf("case DragEvent.ACTION_DRAG_ENDED:");
        assertTrue(drag.substring(ended, ended + 400).contains("dragged.setAlpha(1f)"));
        assertFalse(drag.substring(ended, ended + 400).contains("planner.drop"));
        String rail = SourceText.of("RailController");
        assertTrue(rail.contains("if (!drag().arm(view, menu)) menu.run();"));
        assertTrue(rail.contains("if (!drag().arm(view, () -> showPaneActions(holder))) showPaneActions(holder);"));
        // Only a reachable machine's rows drag; a refusal is said; the move goes through order.move.
        assertTrue(rail.contains("String place = section.kind == FleetTree.Section.Kind.GROUP ? \"group:\" + section.repo.name\n"
                + "                    : section.kind == FleetTree.Section.Kind.REPO ? \"repo:\" + section.repo.name : null;"));
        assertTrue(rail.contains("if (live && place != null) drag().mark(heading.row, new RailDrag.Ref(host.id, RailOrder.At.section(place)));"));
        assertTrue(rail.contains("a.note(\"Can't move it there: \" + plan.why);"));
        assertTrue(rail.contains(".put(\"op\", \"order.move\")"));
        assertTrue(rail.contains(".put(\"op\", \"group.set\")"));
        assertEquals(20, FleetTree.RAIL_DEPTH_DP);
    }

    @Test public void aPlanOnTheDrawnTreeRefusesAGroupAmongTheRepos() throws Exception {
        FleetTree.PmTree tree = new FleetTree.PmTree();
        assertNull(RailOrder.dropPlan(FleetTree.orderSections(tree), RailOrder.At.section("group:x"),
                RailOrder.At.section("repo:y"), false, null));
    }
}
