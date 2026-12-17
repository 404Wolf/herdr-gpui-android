package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.json.JSONObject;
import org.junit.Test;

/**
 * The Tasks panel's reads of a bead alone, through {@link BeadReads}' selection and completion
 * with a scripted transport and fake clocks: a failing read is never asked back to back.
 */
public final class BeadReadsTest {
    private static final long WALL = 1_000_000_000L;
    private static final String READ = "\u001e[{\"id\":\"x\",\"title\":\"Fix\",\"status\":\"open\"}]\n\u001d[]\n"
            + "\u001cabc fresh\n\u001fok\n\n\u0007\n\u001d[]\n\u001fok\n";

    private static JSONObject ok(String text) {
        try {
            return new JSONObject().put("queued", true).put("text", text);
        } catch (org.json.JSONException e) {
            throw new AssertionError(e);
        }
    }

    private static JSONObject failed(String why) {
        try {
            return new JSONObject().put("error", why);
        } catch (org.json.JSONException e) {
            throw new AssertionError(e);
        }
    }

    /** The panel, as far as its reads go: what is open, kept and mirrored, and a scripted transport. */
    private static final class Panel implements BeadReads.Kept {
        final BeadReads reads = new BeadReads();
        final Map<String, BeadCache.Entry> cache = new HashMap<>();
        final Set<String> mirror = new HashSet<>();
        final List<String> open = new ArrayList<>(), visible = new ArrayList<>();
        /** Each read sent, as "monotonic-ms id". */
        final List<String> sent = new ArrayList<>();
        final Map<String, String> fps = new HashMap<>();
        long mono, wall = WALL, live = 1;
        /** How far each cache lookup moves the wall clock on. */
        long lookupMs;
        boolean typing, paused, tasks = true;
        Function<String, JSONObject> transport = id -> ok(READ);

        @Override public boolean mirrored(String id) { return mirror.contains(id); }
        @Override public String key(String id) { return "h\ns\n" + id; }
        @Override public BeadCache.Entry cached(String key) {
            wall += lookupMs;
            return cache.get(key);
        }
        @Override public String storeFp(String id) { return fps.getOrDefault(id, ""); }

        /** Keeps a read of {@code id} as {@code ageMs} old now. */
        void keepRead(String id, String text, long ageMs, String fp) {
            cache.put(key(id), new BeadCache.Entry(text, wall - ageMs, fp));
        }

        /** The next read and its answer at once: "id", "id confirm" or "none". */
        String pick() {
            BeadReads.Read r = ask();
            if (r == null) return "none";
            answer(r, send(r));
            return r.id + (r.confirm ? " confirm" : "");
        }
        @Override public boolean keep(String key, BeadCache.Entry entry) {
            BeadCache.Entry bounded = BeadCache.bounded(key, entry);
            if (bounded == null) return false;
            cache.put(key, bounded);
            return true;
        }

        /** WorkPanel.step's ask: the read it sends now, or null. */
        BeadReads.Read ask() {
            reads.connection(live);
            BeadReads.Read r = reads.next(paused, typing, tasks, open, visible, this, () -> wall, mono);
            if (r != null) sent.add(mono + " " + r.id);
            return r;
        }

        /** WorkPanel.Host.opOn: sent only on the connection it was chosen for, else no answer. */
        JSONObject send(BeadReads.Read r) {
            return r.connection != live ? null : transport.apply(r.id);
        }

        /** The answer back on the main thread, with the connection on screen then. */
        BeadReads.Outcome answer(BeadReads.Read r, JSONObject reply) {
            return reads.done(r, reply, live, this, () -> wall, mono);
        }

        /** Steps every millisecond until {@code untilMs}, each answer at once: as back to back as the panel can. */
        void runTo(long untilMs) {
            for (; mono < untilMs; mono++, wall++) {
                BeadReads.Read r = ask();
                if (r != null) answer(r, send(r));
            }
        }
    }

    @Test public void aFailingBeadWaitsWhileAnotherIsReadAndIsNeverAskedBackToBack() {
        Panel p = new Panel();
        p.open.addAll(Arrays.asList("x", "y"));
        p.transport = id -> id.equals("x") ? failed("bd: database is locked") : ok(READ);
        p.runTo(20_000);
        assertEquals(Arrays.asList("0 x", "1 y", "2000 x", "6000 x", "14000 x"), p.sent);
        assertEquals("bd: database is locked", p.reads.error("h\ns\nx"));
        assertNull(p.reads.error("h\ns\ny"));
        // A bead only in view is read ahead once while the panel shows this machine, failed or not.
        Panel view = new Panel();
        view.visible.add("x");
        view.transport = id -> failed("bd: database is locked");
        view.runTo(7_000);
        assertEquals(Arrays.asList("0 x"), view.sent);
    }

    @Test public void aDroppedConnectionReadsNothingAndOneLiveAgainAsksAtOnce() {
        Panel p = new Panel();
        p.open.add("x");
        // The connection closes under the read: no answer (HostSwitched on this machine), each time.
        p.transport = id -> null;
        p.runTo(15_000);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x", "14000 x"), p.sent);
        assertEquals("can't reach the machine", p.reads.error("h\ns\nx"));
        // Gone: nothing is asked at all, however long.
        p.live = 0;
        p.runTo(20_000);
        assertEquals(4, p.sent.size());
        // Live again (a new connection), well inside the 16 s wait: asked at once, and kept.
        p.live = 2;
        p.transport = id -> ok(READ);
        p.runTo(60_000);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x", "14000 x", "20000 x"), p.sent);
        assertNull(p.reads.error("h\ns\nx"));
    }

    @Test public void anEmptySuccessEndsTheRetries() {
        Panel p = new Panel();
        p.open.add("x");
        int[] asked = {0};
        p.transport = id -> ++asked[0] < 3 ? failed("busy") : ok("");
        p.runTo(200_000);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x"), p.sent);
        assertTrue(p.cache.containsKey("h\ns\nx"));
        assertNull(p.reads.error("h\ns\nx"));
    }

    @Test public void aPlanTooLargeToKeepWaitsAsAFailureDoes() {
        Panel p = new Panel();
        p.open.add("x");
        StringBuilder huge = new StringBuilder();
        while (huge.length() <= BeadCache.MAX_CHARS) huge.append("plan ");
        p.transport = id -> ok(huge.toString());
        p.runTo(7_000);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x"), p.sent);
        assertEquals(BeadReads.TOO_LARGE, p.reads.error("h\ns\nx"));
    }

    @Test public void anAnswerForAnotherMachineOrConnectionChangesNothing() {
        Panel p = new Panel();
        p.open.add("x");
        // Asked on machine A; the panel goes to B and back to A before the answer comes.
        BeadReads.Read late = p.ask();
        assertNull("one at a time", p.ask());
        p.reads.machineChanged();
        p.reads.machineChanged();
        assertEquals(BeadReads.Outcome.OBSOLETE, p.answer(late, failed("gone")));
        assertNull("its failure is not this connection's", p.reads.error("h\ns\nx"));
        assertEquals("asked again at once", "x", p.ask().id);
        // Asked on one connection, answered after another is live: dropped likewise.
        Panel q = new Panel();
        q.open.add("x");
        BeadReads.Read old = q.ask();
        q.live = 2;
        q.reads.connection(q.live);
        assertEquals(BeadReads.Outcome.OBSOLETE, q.answer(old, null));
        assertEquals("x", q.ask().id);
    }

    @Test public void aReadIsSentAndAnsweredOnlyOnTheConnectionItWasChosenFor() {
        // The activity replaces the connection after a read is chosen and before the panel's
        // thread sends it: it is not sent on the new one, and its no-answer changes nothing.
        Panel p = new Panel();
        p.open.add("x");
        BeadReads.Read queued = p.ask();
        p.live = 2;
        assertNull(p.send(queued));
        assertEquals(BeadReads.Outcome.OBSOLETE, p.answer(queued, p.send(queued)));
        assertNull(p.reads.error("h\ns\nx"));
        // Sent and answered on the old one, the answer reaching the main thread after the
        // replacement and before any step saw it: dropped, nothing kept, asked again at once.
        Panel q = new Panel();
        q.open.add("x");
        BeadReads.Read sent = q.ask();
        JSONObject answer = q.send(sent);
        q.live = 2;
        assertEquals(BeadReads.Outcome.OBSOLETE, q.answer(sent, answer));
        assertFalse(q.cache.containsKey("h\ns\nx"));
        assertEquals("x", q.ask().id);
    }

    @Test public void moreFailingBeadsThanTheWaitsHoldAreNeverAskedInABurst() {
        Panel p = new Panel();
        int n = ReadBackoff.MAX_KEYS + 6;
        for (int i = 0; i < n; i++) p.open.add("b" + i);
        p.transport = id -> failed("busy");
        p.runTo(2_000);
        // Each asked once; the one that found every wait running is deferred with the rest.
        assertEquals(ReadBackoff.MAX_KEYS + 1, p.sent.size());
        p.runTo(180_000);
        Map<String, Long> last = new HashMap<>();
        Map<String, Long> first = new HashMap<>();
        for (String s : p.sent) {
            long at = Long.parseLong(s.substring(0, s.indexOf(' ')));
            String id = s.substring(s.indexOf(' ') + 1);
            Long before = last.put(id, at);
            if (before != null) assertTrue(s + " after " + before, at - before >= ReadBackoff.FIRST_MS);
            first.putIfAbsent(id, at);
        }
        // Every running wait held: the ones asked first kept doubling (0, 2, 6, 14, 30, 62, 122 s).
        assertEquals(Long.valueOf(0), first.get("b0"));
        assertEquals(7, p.sent.stream().filter(s -> s.endsWith(" b0")).count());
        // The one that found no room is asked a full wait later, each time; the rest wait with it
        // while every wait runs (a tap, a reconnect or another machine asks them), never a burst.
        String over = "b" + ReadBackoff.MAX_KEYS;
        assertEquals(Arrays.asList("64 " + over, "60064 " + over, "120064 " + over),
                p.sent.stream().filter(s -> s.endsWith(" " + over)).collect(java.util.stream.Collectors.toList()));
        for (int i = ReadBackoff.MAX_KEYS + 1; i < n; i++) assertNull(first.get("b" + i));
        assertTrue(p.sent.size() < 10 * n);
        // Wolf opening one that waits for room: asked at once.
        Panel q = new Panel();
        for (int i = 0; i < n; i++) q.open.add("b" + i);
        q.transport = id -> failed("busy");
        q.runTo(1_000);
        String deferred = "b" + (n - 1);
        q.reads.askNow("h\ns\n" + deferred);
        q.runTo(1_001);
        assertTrue(q.sent.contains("1000 " + deferred));
    }

    @Test public void aBeadInViewWaitsOnItsOwnFailedConfirmation() {
        Panel p = new Panel();
        p.open.add("x");
        p.visible.add("x");
        p.keepRead("x", READ.replace("abc fresh", "abc maybe"), 0, "");
        p.transport = id -> failed("busy");
        assertEquals("x confirm", p.pick());
        // Its kept read grows old enough to read ahead (or is dropped): it still waits.
        p.wall += BeadReads.PREFETCH_MS + 1;
        p.mono = 1;
        assertNull(p.ask());
        p.cache.clear();
        assertNull(p.ask());
        p.mono = ReadBackoff.FIRST_MS;
        assertEquals("x", p.ask().id);
    }

    @Test public void aReadAtLastStartsTheWaitsOverAt2s() {
        Panel p = new Panel();
        p.open.add("x");
        int[] asked = {0};
        p.transport = id -> ++asked[0] == 3 ? ok(READ) : failed("busy");
        p.runTo(6_001);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x"), p.sent);
        // Its store moves: read again, and a failure now waits 2 s, not the 8 s it was heading for.
        p.fps.put("x", "fp-2");
        p.runTo(9_000);
        assertEquals(Arrays.asList("0 x", "2000 x", "6000 x", "6001 x", "8001 x"), p.sent);
    }

    @Test public void openingABeadOrTappingItsErrorAsksAtOnce() {
        Panel p = new Panel();
        p.open.add("x");
        p.transport = id -> failed("busy");
        p.runTo(500);
        p.reads.askNow("h\ns\nx");
        p.runTo(1_000);
        assertEquals(Arrays.asList("0 x", "500 x"), p.sent);
        // Only its own wait goes.
        p.open.add("y");
        p.runTo(1_200);
        p.reads.askNow("h\ns\nx");
        p.runTo(1_300);
        assertEquals(Arrays.asList("0 x", "500 x", "1000 y", "1200 x"), p.sent);
        assertFalse(p.reads.reading());
    }

    @Test public void aBeadIsReadAloneOneAtATimeNeverPausedTypingOffTasksOrOffline() {
        // An open bead to read, or only one in view: the same gates hold for both.
        for (boolean inView : new boolean[] {false, true}) {
            Panel p = new Panel();
            (inView ? p.visible : p.open).add("x");
            p.paused = true;
            assertNull("paused", p.ask());
            p.paused = false;
            p.typing = true;
            assertNull("while Wolf types", p.ask());
            p.typing = false;
            p.tasks = false;
            assertNull("Overview, or the deacon's", p.ask());
            p.tasks = true;
            p.live = 0;
            assertNull("no usable connection", p.ask());
            p.live = 1;
            BeadReads.Read r = p.ask();
            assertEquals("x", r.id);
            assertNull("one at a time", p.ask());
            assertTrue(p.reads.reading("h\ns\nx"));
        }
    }

    @Test public void eachBeadsAgeIsReadAfterItsLookupsAsThePanelsLoopDid() {
        // A kept read exactly as old as a fresh one is not stale; the lookup takes a millisecond,
        // and the clock read after it finds it stale.
        Panel p = new Panel();
        p.open.add("y");
        p.keepRead("y", READ, BeadReads.BEAD_FRESH_MS, "");
        p.lookupMs = 1;
        assertEquals("y", p.pick());
        // A bead in view a millisecond short of being read ahead, likewise.
        Panel view = new Panel();
        view.visible.add("v");
        view.keepRead("v", READ, BeadReads.PREFETCH_MS - 1, "");
        view.lookupMs = 1;
        assertEquals("v", view.pick());
    }

    @Test public void openBeadsTheMirrorLacksAreReadWhenStaleOnceAndAgainWhenTheirStoreMoves() {
        Panel p = new Panel();
        p.open.addAll(Arrays.asList("m", "x", "y"));
        p.mirror.add("m");
        p.keepRead("y", READ, 0, "");
        // None kept: read, and kept; the next pick moves on.
        assertEquals("x", p.pick());
        assertEquals("each once", "none", p.pick());
        // Kept but older than a fresh read: read once (the panel's sets last until its host changes).
        p.keepRead("y", READ, BeadReads.BEAD_FRESH_MS + 1, "");
        assertEquals("y", p.pick());
        p.keepRead("y", READ, BeadReads.BEAD_FRESH_MS + 1, "");
        assertEquals("none", p.pick());
        // Its store moved since: read again, even though it was read before.
        p.keepRead("y", READ, 0, "fp-1");
        p.fps.put("y", "fp-2");
        assertEquals("y", p.pick());
        // A read that may be stale is confirmed, once.
        p.fps.clear();
        p.keepRead("y", READ.replace("abc fresh", "abc maybe"), 0, "");
        assertEquals("y confirm", p.pick());
        p.keepRead("y", READ.replace("abc fresh", "abc maybe"), 0, "");
        assertEquals("none", p.pick());
        // Another machine: what was read and confirmed is that machine's.
        p.reads.machineChanged();
        assertEquals("y confirm", p.pick());
    }

    @Test public void beadsInViewAreReadAheadAfterTheOpenOnesWhenTheirKeptReadIsOld() {
        Panel p = new Panel();
        p.open.add("x");
        p.visible.addAll(Arrays.asList("m", "v1", "v2", "v3"));
        p.mirror.add("m");
        p.keepRead("v1", READ, BeadReads.PREFETCH_MS - 1, "");
        p.keepRead("v2", READ, BeadReads.PREFETCH_MS, "");
        assertEquals("an open bead first", "x", p.pick());
        assertEquals("then one in view whose read is old", "v2", p.pick());
        assertEquals("or not kept", "v3", p.pick());
        assertEquals("each once", "none", p.pick());
        // Another machine: what was read ahead is that machine's.
        p.keepRead("v2", READ, BeadReads.PREFETCH_MS, "");
        p.reads.machineChanged();
        assertEquals("v2", p.pick());
    }

    @Test public void anotherMachineStartsEveryWaitOver() {
        Panel p = new Panel();
        p.open.addAll(Arrays.asList("x", "y"));
        p.transport = id -> failed("busy");
        p.runTo(1_000);
        assertEquals(Arrays.asList("0 x", "1 y"), p.sent);
        // The panel shows another machine (and then this one again): both are asked at once.
        p.reads.machineChanged();
        p.runTo(1_002);
        assertEquals(Arrays.asList("0 x", "1 y", "1000 x", "1001 y"), p.sent);
    }
}
