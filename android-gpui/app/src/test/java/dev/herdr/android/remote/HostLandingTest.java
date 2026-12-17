package dev.herdr.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** Where a switch lands, against a scripted session and a fake clock (audit PR 12, test gap I). */
public final class HostLandingTest {
    /** A session that answers each poll with the next scripted view (the last one repeats). */
    private static final class Script implements HostLanding.Link, HostLanding.Memory {
        final Deque<JSONObject> views = new ArrayDeque<>();
        final List<String> focused = new ArrayList<>();
        final Map<String, String> remembered = new HashMap<>();
        long now;
        /** What the session shows once a pane is focused: the pane attached, or refused. */
        java.util.function.Function<String, JSONObject> onFocus = pane -> view("ready", pane);
        JSONObject last;

        @Override public JSONObject poll() {
            if (!views.isEmpty()) last = views.poll();
            return last;
        }

        @Override public void focus(String pane) {
            focused.add(pane);
            views.clear();
            views.add(onFocus.apply(pane));
        }

        @Override public String remembered(String host) {
            return remembered.getOrDefault(host, "");
        }

        @Override public void remember(String host, String pane) {
            remembered.put(host, pane);
        }

        HostLanding landing() {
            return new HostLanding(this, this, () -> now, ms -> now += ms);
        }
    }

    private static JSONObject pane(String id, String status) throws Exception {
        return new JSONObject().put("id", id).put("status", status);
    }

    private static JSONObject view(String state, String paneId) {
        try {
            return new JSONObject().put("state", state).put("pane_id", paneId)
                    .put("panes", new JSONArray().put(pane("t1", "idle")).put(pane("t2", "working")).put(pane("t3", "idle")));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test public void anExplicitPickLandsAndIsRemembered() throws Exception {
        Script s = new Script();
        s.views.add(view("connecting", ""));
        s.views.add(view("ready", ""));
        assertEquals("t3", s.landing().await("server", "t3", false, 10_000));
        assertEquals(List.of("t3"), s.focused);
        assertEquals("t3", s.remembered.get("server"));
    }

    /**
     * An on-screen switch to a core that cannot attach a hidden viewer: the hidden candidate parks
     * its pick until it is adopted, so the landing returns that pick at once, never waiting out
     * {@link HostLanding#FOCUS_MS} for an attach that only the adoption can bring.
     */
    @Test public void aSwitchWhosePickWaitsToBeShownReturnsItWithoutWaiting() throws Exception {
        Script s = new Script();
        s.views.add(view("connecting", ""));
        s.views.add(view("ready", ""));
        s.onFocus = pane -> {
            try {
                return view("ready", "").put("parked_pane", pane);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        long began = s.now;
        assertEquals("t3", s.landing().await("server", "t3", false, 10_000));
        assertEquals(List.of("t3"), s.focused);
        assertTrue("waited " + (s.now - began) + " ms", s.now - began <= HostLanding.STEP_MS);
    }

    /** A computer's view with a Deacon (t1) beside t2, and {@code key} set to {@code value} unless null. */
    private static JSONObject withDeacon(String paneId, String key, Object value) {
        try {
            JSONObject v = new JSONObject().put("state", "ready").put("pane_id", paneId)
                    .put("workspaces", new JSONArray())
                    .put("panes", new JSONArray().put(pane("t1", "idle").put("role", "deacon")).put(pane("t2", "working")));
            return key == null ? v : v.put(key, value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Round 6: a switch's pick parked on a core that cannot attach hidden, then refused once the
     * adoption shows it, lands as an ordinary refused switch does: on that computer's Deacon. The
     * refused pick is never remembered, so the next reconnect does not land on it again.
     */
    @Test public void aParkedPickRefusedOnceShownFallsBackToTheDeaconAndIsNeverRemembered() throws Exception {
        Script s = new Script();
        s.views.add(withDeacon("", null, null));
        s.onFocus = pane -> withDeacon("", "parked_pane", pane);
        HostLanding landing = s.landing();
        assertEquals("t2", landing.await("laptop", "t2", true, 10_000));
        assertTrue(landing.parked());
        assertEquals("nothing remembered before it lands", null, s.remembered.get("laptop"));
        // Adopted and shown: herdr-core refuses t2; the Deacon is focused and attaches.
        s.views.clear();
        s.views.add(withDeacon("", "refused", new JSONObject().put("terminal", "t2").put("reason", "t2 has finished")));
        s.onFocus = pane -> withDeacon(pane, null, null);
        assertEquals("t1", landing.settle("laptop", "t2", true));
        assertEquals(List.of("t2", "t1"), s.focused);
        assertEquals("only the pane that attached", "t1", s.remembered.get("laptop"));
        assertTrue("no landing wait", s.now < 1_000);
    }

    /** A parked pick that attaches once shown is remembered then, and nothing else is focused. */
    @Test public void aParkedPickThatAttachesOnceShownIsRememberedThen() throws Exception {
        Script s = new Script();
        s.views.add(withDeacon("", null, null));
        s.onFocus = pane -> withDeacon("", "parked_pane", pane);
        HostLanding landing = s.landing();
        assertEquals("t2", landing.await("laptop", "t2", true, 10_000));
        s.views.clear();
        s.views.add(withDeacon("t2", null, null));
        assertEquals("t2", landing.settle("laptop", "t2", true));
        assertEquals(List.of("t2"), s.focused);
        assertEquals("t2", s.remembered.get("laptop"));
    }

    @Test public void aSpareListsWithoutFocusingAnythingAndLandsOnlyWhenAskedOnThePaneRememberedThen()
            throws Exception {
        Script s = new Script();
        s.views.add(view("connecting", ""));
        s.views.add(view("ready", ""));
        HostLanding landing = s.landing();
        landing.listed(10_000);
        assertTrue("a spare attaches nothing while it races", s.focused.isEmpty());
        // A pane picked with no link while the spare raced is where it lands.
        s.remembered.put("server", "t3");
        assertEquals("t3", landing.land("server", false));
        assertEquals(List.of("t3"), s.focused);
    }

    @Test public void aReconnectLandingRemembersNothingItselfAndOnlyReturnsAnAttachedPane() throws Exception {
        Script s = new Script();
        s.views.add(view("ready", ""));
        s.remembered.put("server", "t3");
        assertEquals("t3", s.landing().land("server", false));
        s.remembered.clear();
        s.views.add(view("ready", ""));
        assertEquals("t2", s.landing().land("server", false));
        assertTrue("nothing written from the candidate's thread", s.remembered.isEmpty());

        Script never = new Script();
        never.views.add(view("ready", ""));
        never.onFocus = pane -> view("ready", "");
        try {
            never.landing().land("server", false);
            fail("landed with nothing attached");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("never attached"));
        }

        Script closes = new Script();
        closes.views.add(view("ready", ""));
        closes.onFocus = pane -> view("closed", "");
        try {
            closes.landing().land("server", false);
            fail("landed on a closed session");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().startsWith("closed"));
        }
    }

    /**
     * Review of PR #135: picks made while the spare attaches are followed, and it lands on the
     * latest one; when they keep coming past {@link HostLanding#PICKS} attaches it fails, never
     * returning a pane it did not attach.
     */
    @Test public void aReconnectLandsOnTheLatestPickOrFailsNeverOnAnUnattachedPane() throws Exception {
        Script follows = new Script();
        follows.views.add(view("ready", ""));
        follows.remembered.put("server", "t1");
        // The user picks t3 while t1 attaches.
        follows.onFocus = pane -> {
            if (pane.equals("t1")) follows.remembered.put("server", "t3");
            return view("ready", pane);
        };
        assertEquals("t3", follows.landing().land("server", false));
        assertEquals(List.of("t1", "t3"), follows.focused);

        Script restless = new Script();
        restless.views.add(view("ready", ""));
        restless.remembered.put("server", "t1");
        // Each attach sees a newer pick: t1 picks t2, t2 picks t3, t3 picks t1 ...
        restless.onFocus = pane -> {
            restless.remembered.put("server", pane.equals("t1") ? "t2" : pane.equals("t2") ? "t3" : "t1");
            return view("ready", pane);
        };
        try {
            String landed = restless.landing().land("server", false);
            fail("returned " + landed + " with the pick still moving");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("pick kept changing"));
        }
        assertEquals(HostLanding.PICKS, restless.focused.size());

        // A switch keeps its permissive answer, but only ever a pane it attached.
        restless.focused.clear();
        restless.remembered.put("server", "t1");
        restless.views.add(view("ready", ""));
        assertEquals("the last pane attached", "t3", restless.landing().await("server", "t1", false, 10_000));
        assertEquals(List.of("t1", "t2", "t3"), restless.focused);
    }

    @Test public void aSpareThatNeverListsGivesUpInItsTime() throws Exception {
        Script s = new Script();
        s.views.add(new JSONObject().put("state", "connecting").put("panes", new JSONArray()));
        try {
            s.landing().listed(6_000);
            fail("listed with no list");
        } catch (IllegalStateException expected) {
            assertTrue(s.now >= 6_000 && s.now < 6_000 + HostLanding.STEP_MS);
        }
    }

    @Test public void withoutAPickItTakesTheRememberedPaneThenOneThatIsWorking() throws Exception {
        Script s = new Script();
        s.views.add(view("ready", ""));
        s.remembered.put("server", "t1");
        assertEquals("t1", s.landing().await("server", null, false, 10_000));
        Script fresh = new Script();
        fresh.views.add(view("ready", ""));
        assertEquals("an idle shell reads as blank: a working pane first", "t2", fresh.landing().await("laptop", "", false, 10_000));
    }

    @Test public void aRefusedPickSaysWhyAtOnceInsteadOfWaiting() throws Exception {
        Script s = new Script();
        s.views.add(view("ready", ""));
        s.onFocus = pane -> {
            JSONObject v = view("ready", "");
            try {
                v.put("refused", new JSONObject().put("terminal", pane).put("reason", "no terminal \"" + pane + "\""));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return v;
        };
        try {
            s.landing().await("macro", "t1", false, 10_000);
            fail("refused");
        } catch (HostLanding.Refused refused) {
            assertEquals("t1", refused.pane);
            assertEquals("no terminal \"t1\"", refused.reason);
        }
        assertTrue("well inside the 20 s landing wait", s.now < 1_000);
    }

    @Test public void aSessionThatNeverListsGivesUpAtItsTimeAndAClosedOneSaysWhy() throws Exception {
        Script silent = new Script();
        silent.views.add(view("connecting", "").put("panes", new JSONArray()));
        try {
            silent.landing().await("server", "t1", false, 5_000);
            fail("no answer");
        } catch (IllegalStateException e) {
            assertEquals("no answer within 5 s", e.getMessage());
        }
        assertTrue(silent.now >= 5_000 && silent.now < 5_500);
        Script closed = new Script();
        closed.views.add(new JSONObject().put("state", "closed").put("status", "host key changed"));
        try {
            closed.landing().await("server", "t1", false, 5_000);
            fail("closed");
        } catch (IllegalStateException e) {
            assertEquals("closed: host key changed", e.getMessage());
        }
    }

    @Test public void aPaneThatNeverAttachesIsBoundedByTheLandingWait() throws Exception {
        Script s = new Script();
        s.views.add(view("ready", ""));
        s.onFocus = pane -> view("connecting", "");
        assertEquals("t3", s.landing().await("server", "t3", false, 1_000));
        assertTrue("one landing wait, not three", s.now <= 1_000 + HostLanding.FOCUS_MS + HostLanding.STEP_MS);
    }

    @Test public void choosingFallsBackInOrder() throws Exception {
        JSONArray panes = new JSONArray().put(pane("a", "unknown")).put(pane("b", "idle"));
        JSONObject state = new JSONObject().put("focused_pane", "a").put("panes", panes);
        assertEquals("a stale pick falls to the daemon's focus (as before the move)", "a", HostLanding.choose(state, panes, "gone", false, ""));
        JSONArray unknown = new JSONArray().put(pane("a", "unknown")).put(pane("c", "unknown"));
        assertEquals("c", HostLanding.choose(new JSONObject().put("focused_pane", "c"), unknown, null, false, ""));
        assertEquals("a", HostLanding.choose(new JSONObject(), unknown, null, false, ""));
    }
}
