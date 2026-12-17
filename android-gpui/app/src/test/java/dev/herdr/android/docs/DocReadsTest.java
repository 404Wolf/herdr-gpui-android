package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.FakeClock;
import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A file on another machine (Wolf 11-22) reads through that machine's session and is kept with
 * that machine (factory-9zz.12), so it opens offline from its copy.
 */
public final class DocReadsTest {
    @Rule public final TemporaryFolder dir = new TemporaryFolder();

    private static final MachineKey A = Machines.of("a");
    private static final MachineKey B = Machines.of("b");
    private final FakeClock clock = new FakeClock(1_000);

    private RefFiles files() {
        RefFiles files = new RefFiles(dir.getRoot(), RefFiles.Budget.PHONE, () -> Long.MAX_VALUE);
        files.start();
        return files;
    }

    private static String file(String path, String text) {
        try {
            return new JSONObject().put("queued", true).put("path", path).put("text", text).put("lines", 1)
                    .put("last", true).toString();
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String text(String reply) throws JSONException {
        return new JSONObject(reply).getString("text");
    }

    @Test public void theMirrorReadsThroughItsFirstPane() throws JSONException {
        JSONArray panes = new JSONArray().put(new JSONObject().put("id", "t4")).put(new JSONObject().put("id", "t9"));
        assertEquals("t4", DocReads.terminal(panes));
        assertEquals("no panes: nothing to read through", "", DocReads.terminal(new JSONArray()));
        assertEquals("", DocReads.terminal(null));
        assertEquals("", DocReads.terminal(new JSONArray().put("not a pane")));
    }

    @Test public void aLiveReadGoesThroughTheMirrorAndIsKeptWithItsMachine() throws JSONException {
        RefFiles files = files();
        List<String> asked = new ArrayList<>();
        BiFunction<String, String, String> live = DocReads.live((terminal, path) -> {
            asked.add(terminal + " " + path);
            return file(path, "B's plan");
        }, B, files, clock);
        assertEquals("B's plan", text(live.apply("t4", "/w/PLAN.md")));
        assertEquals("the mirror's terminal, the doc's path", List.of("t4 /w/PLAN.md"), asked);
        clock.advance(1_000);
        BiFunction<String, String, String> offline = DocReads.kept(B, files, "/w/PLAN.md", clock);
        assertEquals("B's plan", text(offline.apply(DocReads.FILES, "/w/PLAN.md")));
        assertNull("kept with B, not with the machine on screen", DocReads.kept(A, files, "/w/PLAN.md", clock));
    }

    @Test public void anUnboundProfileReadsLiveAndKeepsNothing() throws JSONException {
        RefFiles files = files();
        BiFunction<String, String, String> live = DocReads.live((terminal, path) -> file(path, "x"), null, files, clock);
        assertEquals("x", text(live.apply("t4", "/w/a.md")));
        assertNull(DocReads.kept(null, files, "/w/a.md", clock));
        assertNull(DocReads.kept(B, files, "/w/a.md", clock));
    }

    @Test public void offlineEveryOtherPathOpensFromItsOwnCopyOrSaysNotSaved() throws JSONException {
        RefFiles files = files();
        BiFunction<String, String, String> live = DocReads.live((terminal, path) -> file(path, "read " + path), B,
                files, clock);
        live.apply("t4", "/w/PLAN.md");
        live.apply("t4", "/w/NOTES.md");
        BiFunction<String, String, String> offline = DocReads.kept(B, files, "/w/PLAN.md", clock);
        assertEquals("read /w/PLAN.md", text(offline.apply(DocReads.FILES, "/w/PLAN.md")));
        assertEquals("read /w/NOTES.md", text(offline.apply(DocReads.FILES, "/w/NOTES.md")));
        JSONObject missing = new JSONObject(offline.apply(DocReads.FILES, "/w/OTHER.md"));
        assertEquals("not_saved", missing.getString("error"));
        assertTrue(!missing.getBoolean("queued"));
    }

    @Test public void withNothingKeptThereIsNothingToOpenOffline() {
        assertNull(DocReads.kept(B, files(), "/w/never-read.md", clock));
        assertNull(DocReads.kept(B, null, "/w/never-read.md", clock));
    }

    // Source-text pin: docs/source-pins.md, "docs". Wiring, needs a device test.
    @Test public void theActivityReadsAndKeepsByTheDocsOwnMachine() {
        // The tests above are handed the right reader and machine; this is where the activity
        // picks them: the doc's machine's mirror session, never the one on screen, and its
        // binding by that profile's revision.
        String open = SourceText.section(SourceText.terminal(), "HostSample mirror = hostSamples.get(hostId);",
                "@Override public void openLink(");
        assertTrue(open.contains("String terminal = mirror == null ? \"\" : DocReads.terminal(mirror.panes);"));
        assertTrue(open.contains("SavedRemoteHost source = savedHost(hostId);"));
        assertTrue(open.contains("bindings.machine(source.id, source.connectionRevision);"));
        assertTrue(open.contains("DocReads.kept(docMachine, refFiles, path, System::currentTimeMillis);"));
        assertTrue(open.contains("final long handle = mirror.handle;"));
        assertTrue(open.contains("DocReads.live((t, p) -> readThrough(handle, t, p), docMachine,"));
        assertEquals("one read, through the mirror's handle", 1, open.split("readThrough\\(", -1).length - 1);
    }
}
