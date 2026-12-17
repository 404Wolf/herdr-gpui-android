package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.FakeClock;
import dev.herdr.android.testing.SourceText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** When the usage feed asks, what it keeps, and how it logs a look's time (synthetic accounts). */
public final class UsageFeedTest {
    private static final String REPLY = "{\"queued\":true,\"usage\":{\"schema_version\":1,\"accounts\":[{\"label\":\"demo-a\","
            + "\"provider\":\"claude\",\"active\":true,\"usage_status\":\"ok\",\"windows\":[]}]},"
            + "\"timing\":{\"rpc_ms\":72,\"exec_ms\":60}}";

    private static UsageFeed.Pace watched() {
        UsageFeed.Pace pace = new UsageFeed.Pace();
        pace.online = true;
        pace.watch(UsageFeed.Watch.SHEET, true);
        return pace;
    }

    @Test public void nothingAsksUnlessSomeoneWatchesInFrontAndOnline() {
        UsageFeed.Pace pace = new UsageFeed.Pace();
        pace.online = true;
        assertEquals(-1, pace.delay(0));
        pace.watch(UsageFeed.Watch.RAIL, true);
        assertEquals(0, pace.delay(0));
        pace.paused = true;
        assertEquals(-1, pace.delay(0));
        pace.paused = false;
        pace.online = false;
        assertEquals(-1, pace.delay(0));
        pace.online = true;
        pace.watch(UsageFeed.Watch.RAIL, false);
        assertEquals(-1, pace.delay(0));
    }

    @Test public void oneLookAtATimeThenEveryTenSeconds() {
        UsageFeed.Pace pace = watched();
        assertEquals(0, pace.delay(1_000));
        pace.started();
        assertEquals(-1, pace.delay(1_000));
        // The rail starts watching too while the sheet's look is out: still one look.
        pace.watch(UsageFeed.Watch.RAIL, true);
        assertEquals(-1, pace.delay(1_500));
        pace.ended(UsageFeed.Outcome.DATA, 2_000);
        assertEquals(UsageFeed.Pace.CADENCE_MS, pace.delay(2_000));
        assertEquals(4_000, pace.delay(8_000));
        assertEquals(0, pace.delay(13_000));
        // Closing the sheet and opening it again does not ask early: the rail's look is 3 s old.
        pace.watch(UsageFeed.Watch.SHEET, false);
        pace.watch(UsageFeed.Watch.SHEET, true);
        pace.started();
        pace.ended(UsageFeed.Outcome.DATA, 20_000);
        assertEquals(7_000, pace.delay(23_000));
    }

    @Test public void theRailAloneAsksEveryTwentyFiveSecondsAtMostAndNeverWhileWolfTypes() {
        UsageFeed.Pace pace = new UsageFeed.Pace();
        pace.online = true;
        pace.watch(UsageFeed.Watch.RAIL, true);
        assertEquals(0, pace.delay(0));
        pace.started();
        pace.ended(UsageFeed.Outcome.DATA, 0);
        assertEquals(UsageFeed.Pace.RAIL_CADENCE_MS, pace.delay(0));
        assertEquals(0, pace.delay(25_000));
        // The keyboard up or a draft: no look, only a later check, however overdue.
        pace.typing = true;
        assertEquals(UsageFeed.Pace.RAIL_CADENCE_MS, pace.delay(60_000));
        // Opening the sheet is asking: it asks at once, typing or not, then every ten seconds.
        pace.watch(UsageFeed.Watch.SHEET, true);
        assertEquals(0, pace.delay(60_000));
        pace.started();
        pace.ended(UsageFeed.Outcome.DATA, 60_000);
        assertEquals(UsageFeed.Pace.CADENCE_MS, pace.delay(60_000));
        // A busy machine's longer wait still applies to the rail.
        pace.watch(UsageFeed.Watch.SHEET, false);
        pace.typing = false;
        for (int i = 0; i < 4; i++) { pace.started(); pace.ended(UsageFeed.Outcome.BUSY, 0); }
        assertEquals(60_000, pace.delay(0));
    }

    @Test public void aBusyOrUnreachableMachineIsAskedLessAndLessOften() {
        UsageFeed.Pace pace = watched();
        pace.started();
        pace.ended(UsageFeed.Outcome.BUSY, 0);
        long first = pace.delay(0);
        pace.started();
        pace.ended(UsageFeed.Outcome.BUSY, 0);
        long second = pace.delay(0);
        pace.started();
        pace.ended(UsageFeed.Outcome.UNREACHABLE, 0);
        long third = pace.delay(0);
        assertTrue(first >= UsageFeed.Pace.CADENCE_MS);
        assertTrue(second > first && third > second);
        assertTrue(third <= 60_000);
        // An answer puts it back on the cadence.
        pace.started();
        pace.ended(UsageFeed.Outcome.DATA, 0);
        assertEquals(UsageFeed.Pace.CADENCE_MS, pace.delay(0));
        // So does selecting another machine, which is asked at once.
        pace.started();
        pace.ended(UsageFeed.Outcome.BUSY, 0);
        pace.reset();
        assertEquals(0, pace.delay(0));
    }

    @Test public void keptAnswersSurviveARestartBoundedAndAreDroppedWhenDamaged() {
        Map<String, Object[]> kept = new HashMap<>();
        kept.put("host-a", new Object[] {REPLY, 1_000L});
        Map<String, Object[]> again = UsageFeed.decode(UsageFeed.encode(kept));
        assertEquals(REPLY, again.get("host-a")[0]);
        assertEquals(1_000L, again.get("host-a")[1]);
        assertTrue(UsageFeed.decode("not json").isEmpty());
        assertTrue(UsageFeed.decode("{\"v\":2,\"hosts\":{}}").isEmpty());
        // Only replies that list accounts are kept: never an error, a missing aswap or garbage.
        assertTrue(UsageFeed.decode("{\"v\":1,\"hosts\":{\"h\":{\"at\":5,\"reply\":\"{\\\"queued\\\":true,\\\"missing\\\":true}\"}}}").isEmpty());
        assertTrue(UsageFeed.decode("{\"v\":1,\"hosts\":{\"h\":{\"at\":0,\"reply\":" + org.json.JSONObject.quote(REPLY) + "}}}").isEmpty());
        for (int i = 0; i < UsageFeed.MAX_HOSTS + 4; i++) kept.put("host-" + i, new Object[] {REPLY, 2_000L + i});
        UsageFeed.trim(kept);
        assertEquals(UsageFeed.MAX_HOSTS, kept.size());
        assertFalse(kept.containsKey("host-a"));
        assertFalse(kept.containsKey("host-0"));
        assertTrue(kept.containsKey("host-" + (UsageFeed.MAX_HOSTS + 3)));
    }

    @Test public void aLooksTimeIsSplitIntoWhereItWent() {
        assertEquals("usage.look 915 ms: queued 3 ms, session 840 ms, rpc 72 ms, aswap 60 ms",
                UsageTiming.of(3, 912, REPLY).line());
        assertEquals("usage.look 20 ms: queued 0 ms, call 20 ms", UsageTiming.of(0, 20, null).line());
        assertEquals("usage.look 30 ms: queued 0 ms, session 0 ms, rpc 30 ms",
                UsageTiming.of(0, 30, "{\"timing\":{\"rpc_ms\":30,\"exec_ms\":null}}").line());
        assertEquals("usage.sheet kept rows 0 ms after open", UsageTiming.drawn("kept", 0));
        assertEquals("usage.sheet fresh rows 741 ms after open: the main thread took 560 ms to run it, drawing 30 ms",
                UsageTiming.drawn("fresh", 741) + UsageTiming.onMain(560, 30));
        assertEquals(": drawing 4 ms", UsageTiming.onMain(-1, 4));
    }

    /** A look whose call takes {@code callMs} on the elapsed clock, then answers or throws. */
    private static UsageFeed.Answer ask(FakeClock elapsed, long callMs, java.util.function.Supplier<String> reply,
            List<String> kept) {
        return UsageFeed.asked("laptop", () -> {
            elapsed.advance(callMs);
            return reply.get();
        }, 100, elapsed, () -> 1_795_257_720_000L, (r, at) -> kept.add(at + " " + r));
    }

    @Test public void aLooksAccountsAreDataKeptWithTheirDateAndTimedFromTheQueue() {
        FakeClock elapsed = new FakeClock(103);
        List<String> kept = new ArrayList<>();
        UsageFeed.Answer answer = ask(elapsed, 840, () -> REPLY, kept);
        assertEquals("laptop", answer.hostId);
        assertEquals(UsageFeed.Outcome.DATA, answer.outcome);
        assertEquals(UsageModel.Kind.ACCOUNTS, answer.look.kind);
        assertEquals(1_795_257_720_000L, answer.atMs);
        assertEquals(java.util.Arrays.asList("1795257720000 " + REPLY), kept);
        // Queued at 100, started at 103, answered 840 ms later; the reply's own timing.
        assertEquals(3, answer.timing.queuedMs);
        assertEquals(840, answer.timing.callMs);
        assertEquals(72, answer.timing.rpcMs);
        assertEquals(60, answer.timing.execMs);
        assertFalse("the log line never carries the reply", answer.timing.line().contains("demo-a"));
    }

    @Test public void aReplyWithoutAccountsIsDataButNotKept() {
        List<String> kept = new ArrayList<>();
        UsageFeed.Answer missing = ask(new FakeClock(100), 5, () -> "{\"queued\":true,\"missing\":true}", kept);
        assertEquals(UsageFeed.Outcome.DATA, missing.outcome);
        assertEquals(UsageModel.Kind.MISSING, missing.look.kind);
        UsageFeed.Answer refused = ask(new FakeClock(100), 5, () -> "{\"queued\":false,\"error\":\"no\"}", kept);
        assertEquals(UsageFeed.Outcome.DATA, refused.outcome);
        assertTrue(kept.isEmpty());
    }

    @Test public void aFailedLookIsAnsweredByItsKindAndKeepsNothing() {
        List<String> kept = new ArrayList<>();
        UsageFeed.Answer switched = ask(new FakeClock(100), 5, () -> { throw new HostSwitched(); }, kept);
        assertEquals(UsageFeed.Outcome.SWITCHED, switched.outcome);
        assertNull(switched.look);
        assertEquals(5, switched.timing.callMs);
        assertEquals(UsageFeed.Outcome.BUSY, ask(new FakeClock(100), 5,
                () -> { throw new RemoteError(RemoteError.BUSY, "", "busy"); }, kept).outcome);
        assertEquals("a core out of exec slots is busy too", UsageFeed.Outcome.BUSY, ask(new FakeClock(100), 5,
                () -> { throw new RemoteError(RemoteError.REFUSED, "unavailable", "full"); }, kept).outcome);
        assertEquals(UsageFeed.Outcome.UNREACHABLE, ask(new FakeClock(100), 5,
                () -> { throw new RemoteError(RemoteError.NETWORK, "", "down"); }, kept).outcome);
        assertEquals(UsageFeed.Outcome.UNREACHABLE, ask(new FakeClock(100), 5,
                () -> { throw new IllegalStateException("closed"); }, kept).outcome);
        assertEquals("a missing native library", UsageFeed.Outcome.UNREACHABLE, ask(new FakeClock(100), 5,
                () -> { throw new UnsatisfiedLinkError("no lib"); }, kept).outcome);
        assertTrue(kept.isEmpty());
    }

    // Source-text pin: docs/source-pins.md, "usage". Wiring, needs a device test.
    @Test public void theFeedAsksThroughAskedAndLogsItsTimingNeverItsReply() {
        String feed = SourceText.of("UsageFeed");
        String ask = SourceText.section(feed, "thread.execute(() -> {\n            Answer answer = asked(", "main.post(");
        assertTrue(ask.contains("Answer answer = asked(host, asking, queued, SystemClock::elapsedRealtime, System::currentTimeMillis,\n"
                + "                    (reply, at) -> keep(host, reply, at));"));
        // One line, and only this one: its timing and outcome.
        assertEquals(1, ask.split("Log\\.", -1).length - 1);
        assertTrue(ask.contains("android.util.Log.i(\"herdr-ops\", answer.timing.line() + \" (\"\n"
                + "                    + answer.outcome.name().toLowerCase(java.util.Locale.ROOT) + \")\");"));
        for (String source : new String[] {feed, SourceText.of("UsageView")}) {
            assertFalse(source.contains("log(reply") || source.contains("+ reply"));
        }
    }
}
